// SPDX-License-Identifier: GPL-3.0-or-later

// Host test of the shared arena (kernel/shm.cpp): blocks come back zeroed, freed blocks of
// 16 KiB and up give their pages back, large blocks are reused best fit and merged, and
// several processes allocating at once keep their blocks to themselves.
//   scripts/test-host.sh
#include <sys/mman.h>
#include <sys/wait.h>
#include <unistd.h>

#include <cstdarg>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <initializer_list>

#include "../../kernel/shm.h"

namespace idroid {
void logf(const char* fmt, ...) {
  va_list ap;
  va_start(ap, fmt);
  vfprintf(stderr, fmt, ap);
  va_end(ap);
  fputc('\n', stderr);
}
[[noreturn]] void fatal(const char* fmt, ...) {
  va_list ap;
  va_start(ap, fmt);
  vfprintf(stderr, fmt, ap);
  va_end(ap);
  fputc('\n', stderr);
  abort();
}
}  // namespace idroid

using namespace idroid;

static int failures = 0;
#define CHECK(c) do { if (!(c)) { printf("  FAILED line %d: %s\n", __LINE__, #c); ++failures; } } while (0)

static shm::ArenaStats stats() {
  shm::ArenaStats a;
  shm::arena_stats(&a);
  return a;
}

static bool all_zero(const void* p, size_t n) {
  const uint8_t* b = static_cast<const uint8_t*>(p);
  for (size_t i = 0; i < n; ++i)
    if (b[i]) return false;
  return true;
}

// Pages of [p, p + n) in memory (the memfd's).
static size_t resident_pages(void* p, size_t n) {
  uintptr_t a = reinterpret_cast<uintptr_t>(p) & ~uintptr_t{4095};
  uintptr_t e = (reinterpret_cast<uintptr_t>(p) + n + 4095) & ~uintptr_t{4095};
  size_t pages = (e - a) / 4096, in = 0;
  unsigned char* v = new unsigned char[pages];
  if (mincore(reinterpret_cast<void*>(a), e - a, v) == 0)
    for (size_t i = 0; i < pages; ++i) in += v[i] & 1;
  delete[] v;
  return in;
}

// Does MADV_REMOVE give pages back here? (qemu's user mode takes it and does nothing.)
static bool remove_works() {
  void* p = mmap(nullptr, 4096, PROT_READ | PROT_WRITE, MAP_SHARED | MAP_ANONYMOUS, -1, 0);
  if (p == MAP_FAILED) return false;
  memset(p, 1, 4096);
  bool ok = madvise(p, 4096, MADV_REMOVE) == 0 && all_zero(p, 4096);
  munmap(p, 4096);
  return ok;
}

int main() {
  setvbuf(stdout, nullptr, _IONBF, 0);
  const bool removes = remove_works();
  if (!removes) printf("MADV_REMOVE does nothing here (an emulator?): pages given back are not checked\n");
  shm::init();

  printf("small blocks come back zeroed:\n");
  for (size_t n : {16, 100, 1000, 4000, 9000, 20000, 70000, 300000, 1000000}) {
    void* p = shm::alloc(n);
    memset(p, 0xa5, n);
    shm::free(p);
    void* q = shm::alloc(n);
    CHECK(q == p);  // the same class, the block just freed
    CHECK(all_zero(q, n));
    shm::free(q);
  }

  printf("a freed 64 KiB block gives its pages back:\n");
  {
    uint8_t* p = static_cast<uint8_t*>(shm::alloc(60000));
    memset(p, 1, 60000);
    size_t before = resident_pages(p, 60000);
    shm::free(p);
    size_t after = resident_pages(p, 60000);
    printf("  %zu pages resident, %zu after free\n", before, after);
    if (removes) CHECK(before >= 14 && after <= 2);  // only the header's page stays
    uint8_t* q = static_cast<uint8_t*>(shm::alloc(60000));
    CHECK(q == p);
    if (removes) CHECK(resident_pages(q, 60000) <= 2);  // not touched to clear it
    CHECK(all_zero(q, 60000));
    shm::free(q);
  }

  printf("large blocks: best fit, split, merged:\n");
  {
    const size_t M = 1 << 20;
    uint8_t* a = static_cast<uint8_t*>(shm::alloc(4 * M));
    uint8_t* b = static_cast<uint8_t*>(shm::alloc(2 * M));
    uint8_t* c = static_cast<uint8_t*>(shm::alloc(3 * M));  // keeps b from the bump pointer's end
    memset(a, 1, 4 * M);
    memset(b, 2, 2 * M);
    uint64_t bump = stats().bump;
    shm::free(a);
    shm::free(b);  // right after a: merged into one free run
    shm::ArenaStats s = stats();
    CHECK(s.free_large == 1);
    CHECK(s.free_large_bytes >= 6 * M);
    uint8_t* d = static_cast<uint8_t*>(shm::alloc(6 * M - 64));  // the whole run again
    CHECK(d == a && all_zero(d, 6 * M - 64));
    CHECK(stats().bump == bump);
    shm::free(d);
    uint8_t* e = static_cast<uint8_t*>(shm::alloc(2 * M));  // a part: the rest stays free
    CHECK(e == a && all_zero(e, 2 * M));
    uint8_t* f = static_cast<uint8_t*>(shm::alloc(3 * M));
    CHECK(f == a + ((2 * M + 16 + 4095) & ~size_t{4095}) && all_zero(f, 3 * M));
    CHECK(stats().bump == bump);
    shm::free(e);
    shm::free(f);
    shm::free(c);
    s = stats();
    CHECK(s.free_large == 1);  // e, f, the rest and c: one run
  }

  printf("four processes at once:\n");
  {
    uint64_t live = stats().live;
    constexpr int kProcs = 4, kRounds = 4000, kHeld = 64;
    for (int pr = 0; pr < kProcs; ++pr)
      if (fork() == 0) {
        uint32_t seed = 12345u + pr * 7919u;
        auto rnd = [&] { seed = seed * 1103515245u + 12345u; return seed >> 8; };
        void* held[kHeld] = {};
        size_t size[kHeld] = {};
        int bad = 0;
        for (int i = 0; i < kRounds; ++i) {
          int k = static_cast<int>(rnd() % kHeld);
          if (held[k]) {
            const uint8_t* b = static_cast<const uint8_t*>(held[k]);
            for (size_t j = 0; j < size[k]; j += 61) bad += b[j] != static_cast<uint8_t>(pr * 31 + k);
            shm::free(held[k]);
            held[k] = nullptr;
          } else {
            uint32_t r = rnd();
            size[k] = r % 8 == 0 ? (1 << 20) + r % (3 << 20) : 16 + r % 70000;
            held[k] = shm::alloc(size[k]);
            bad += !all_zero(held[k], size[k]);
            memset(held[k], pr * 31 + k, size[k]);
          }
        }
        for (int k = 0; k < kHeld; ++k) shm::free(held[k]);
        _exit(bad ? 1 : 0);
      }
    int status, bad = 0;
    while (wait(&status) > 0) bad += !WIFEXITED(status) || WEXITSTATUS(status) != 0;
    CHECK(bad == 0);
    shm::ArenaStats s = stats();
    printf("  live %llu (was %llu), peak %llu, bump %llu, %u large free (%.1f MiB)\n",
           (unsigned long long)s.live, (unsigned long long)live, (unsigned long long)s.peak,
           (unsigned long long)s.bump, s.free_large, s.free_large_bytes / 1048576.0);
    CHECK(s.live == live);
  }

  printf(failures ? "arenatest: %d failed\n" : "arenatest: all ok\n", failures);
  return failures != 0;
}
