// SPDX-License-Identifier: GPL-3.0-or-later

#include "shm.h"

#include <fcntl.h>
#include <linux/futex.h>
#include <sys/mman.h>
#include <sys/syscall.h>
#include <unistd.h>

#include <cerrno>
#include <cstdio>
#include <cstddef>
#include <climits>
#include <cstring>
#include <new>
#include <ctime>

#include "log.h"

namespace idroid::shm {
namespace {

// Arena: a header, then memory handed out in size classes (powers of two from 32 bytes to
// 1 MiB, each with a free list and a lock of its own) and, above that, whole runs of pages
// (large blocks, on one list in address order under their own lock: taken best fit, split,
// and merged with their neighbours when freed). Both take new memory from a shared bump
// pointer, moved without a lock.
constexpr uint64_t kArenaSize = 8ull << 30;  // virtual; pages are allocated on touch
constexpr int kClasses = 16;                 // 32 << 0 .. 32 << 15 (1 MiB)
// From this class up (16 KiB) a freed block's whole pages go back to the memfd.
constexpr int kReturnClass = 9;
constexpr uint64_t kPage = 4096;

struct Block {  // header in front of every allocation
  uint64_t size;  // class size or page-run size; kZeroed: its whole pages after the header
                  // were given back while it was free (they read as zero)
  Block* next;    // free list link
};
constexpr uint64_t kZeroed = 1;  // in Block::size (sizes are multiples of 32)

struct Header {
  std::atomic<uint64_t> bump;  // offset of the first unused byte
  Lock class_lock[kClasses];
  Block* free_class[kClasses];
  Lock large_lock;
  Block* free_large;  // by address
  // Diagnosis (arena_stats), whatever set_stats says (a few relaxed adds).
  std::atomic<uint64_t> live, peak, allocs, frees;
  LockStats lock_stats;  // all of the arena's locks together
};

bool g_stats = false;  // set before the first fork: every process has the same

// One of the arena's locks, counted when stats are on.
struct ArenaHold {
  ArenaHold(Header* h, Lock& l) : h_(h), l_(l) { at_ = lock_counted(l_, h_->lock_stats); }
  ~ArenaHold() { unlock_counted(l_, h_->lock_stats, at_); }
  ArenaHold(const ArenaHold&) = delete;
  ArenaHold& operator=(const ArenaHold&) = delete;
  Header* h_;
  Lock& l_;
  uint64_t at_;
};

Header* g_hdr;
uint8_t* g_base;

// New memory: `size` bytes from the bump pointer, aligned to `align`.
Block* bump(uint64_t size, uint64_t align) {
  uint64_t at = g_hdr->bump.load(std::memory_order_relaxed), start;
  do {
    start = (at + align - 1) & ~(align - 1);
    if (start + size > kArenaSize) fatal("shared arena exhausted");
  } while (!g_hdr->bump.compare_exchange_weak(at, start + size, std::memory_order_relaxed));
  return reinterpret_cast<Block*>(g_base + start);
}

// The whole pages of a block after its header, which give its memory back.
void page_span(Block* b, uint64_t size, uintptr_t* pa, uintptr_t* pe) {
  uintptr_t a = reinterpret_cast<uintptr_t>(b + 1), e = reinterpret_cast<uintptr_t>(b) + size;
  *pa = (a + kPage - 1) & ~uintptr_t{kPage - 1};
  *pe = e & ~uintptr_t{kPage - 1};
  if (*pe < *pa) *pe = *pa;
}

// Whether MADV_REMOVE leaves zeros behind here (init looks once): an emulator's user mode
// can take it and do nothing, and a block taken for zero would then hold old bytes.
bool g_remove_zeroes = false;

bool probe_remove() {
  void* p = mmap(nullptr, kPage, PROT_READ | PROT_WRITE, MAP_SHARED | MAP_ANONYMOUS, -1, 0);
  if (p == MAP_FAILED) return false;
  memset(p, 0x5a, kPage);
  bool ok = madvise(p, kPage, MADV_REMOVE) == 0;
  for (uint64_t i = 0; ok && i < kPage; i += 64) ok = static_cast<uint8_t*>(p)[i] == 0;
  munmap(p, kPage);
  return ok;
}

bool give_back(Block* b, uint64_t size) {
  uintptr_t pa, pe;
  page_span(b, size, &pa, &pe);
  return pe > pa && madvise(reinterpret_cast<void*>(pa), pe - pa, MADV_REMOVE) == 0 && g_remove_zeroes;
}

void count_alloc(uint64_t size) {
  uint64_t live = g_hdr->live.fetch_add(size, std::memory_order_relaxed) + size;
  uint64_t peak = g_hdr->peak.load(std::memory_order_relaxed);
  while (live > peak && !g_hdr->peak.compare_exchange_weak(peak, live, std::memory_order_relaxed)) {}
  g_hdr->allocs.fetch_add(1, std::memory_order_relaxed);
}

int class_of(size_t n) {
  size_t c = 32;
  for (int i = 0; i < kClasses; ++i, c <<= 1)
    if (n <= c) return i;
  return -1;
}

}  // namespace

namespace {

constexpr uint32_t kWaiters = FUTEX_WAITERS, kTid = FUTEX_TID_MASK;
// How long a locker sleeps before it looks whether the owner still exists.
constexpr long kOwnerCheckNs = 100 * 1000 * 1000;
constexpr uint64_t kLookUs = 4;  // brief spin for short critical sections without starving preempted holders


// Does thread `tid` (of any process) still run? /proc/<tid>/stat: "pid (comm) state ...";
// a zombie (a main thread that ended, a process nobody has reaped yet) holds nothing.
bool thread_alive(uint32_t tid) {
  char path[40], buf[256];
  snprintf(path, sizeof path, "/proc/%u/stat", tid);
  int fd = open(path, O_RDONLY | O_CLOEXEC);
  if (fd < 0) return errno != ENOENT && errno != ESRCH;  // cannot tell: assume it runs
  ssize_t n = read(fd, buf, sizeof buf - 1);
  close(fd);
  if (n <= 0) return false;
  buf[n] = 0;
  const char* paren = strrchr(buf, ')');
  return !(paren && paren[1] == ' ' && (paren[2] == 'Z' || paren[2] == 'X'));
}

}  // namespace

uint64_t ticks() {
  uint64_t t;
  asm volatile("mrs %0, cntvct_el0" : "=r"(t));
  return t;
}
uint64_t tick_rate() {
  uint64_t f;
  asm volatile("mrs %0, cntfrq_el0" : "=r"(f));
  return f;
}

bool Lock::try_lock() {
  uint32_t v = s_.load(std::memory_order_relaxed);
  if (v & kTid) return false;
  return s_.compare_exchange_strong(v, static_cast<uint32_t>(gettid()) | (v & kWaiters), std::memory_order_acquire);
}

void set_stats(bool on) { g_stats = on; }
bool stats_on() { return g_stats; }

void note_max(std::atomic<uint64_t>& max, uint64_t v) {
  uint64_t m = max.load(std::memory_order_relaxed);
  while (v > m && !max.compare_exchange_weak(m, v, std::memory_order_relaxed)) {}
}

uint64_t lock_counted(Lock& l, LockStats& st) {
  if (!g_stats) {
    l.lock();
    return 0;
  }
  if (l.try_lock()) {
    const uint64_t t = ticks();
    st.taken.fetch_add(1, std::memory_order_relaxed);
    return t;
  }
  const uint64_t t0 = ticks();
  l.lock();
  const uint64_t t1 = ticks();
  st.taken.fetch_add(1, std::memory_order_relaxed);
  st.contended.fetch_add(1, std::memory_order_relaxed);
  st.wait.fetch_add(t1 - t0, std::memory_order_relaxed);
  note_max(st.wait_max, t1 - t0);
  return t1;
}

void unlock_counted(Lock& l, LockStats& st, uint64_t taken_at) {
  if (g_stats && taken_at) {
    const uint64_t d = ticks() - taken_at;
    st.hold.fetch_add(d, std::memory_order_relaxed);
    note_max(st.hold_max, d);
  }
  l.unlock();
}

LockStats::Snapshot LockStats::take() {
  Snapshot s;
  s.taken = taken.exchange(0, std::memory_order_relaxed);
  s.contended = contended.exchange(0, std::memory_order_relaxed);
  s.wait = wait.exchange(0, std::memory_order_relaxed);
  s.wait_max = wait_max.exchange(0, std::memory_order_relaxed);
  s.hold = hold.exchange(0, std::memory_order_relaxed);
  s.hold_max = hold_max.exchange(0, std::memory_order_relaxed);
  return s;
}

void Lock::lock() {
  uint32_t tid = static_cast<uint32_t>(gettid());
  bool waited = false, looked = false;
  while (true) {
    uint32_t v = s_.load(std::memory_order_relaxed);
    if ((v & kTid) == 0) {
      // Free: take it. After a wait keep the waiters bit, others may still sleep on it.
      uint32_t nv = tid | (waited || (v & kWaiters) ? kWaiters : 0);
      if (s_.compare_exchange_weak(v, nv, std::memory_order_acquire)) return;
      continue;
    }
    if (!looked) {
      // Short spin for uncontended-microsecond critical sections; sleep quickly if the
      // holder is preempted or doing heavier work.
      looked = true;
      static const uint64_t kLimit = [] {
        uint64_t l = tick_rate() * kLookUs / 1000000;
        return l ? l : 1;
      }();
      uint64_t t0 = ticks();
      do {
        asm volatile("yield");
        v = s_.load(std::memory_order_relaxed);
      } while ((v & kTid) != 0 && ticks() - t0 < kLimit);
      continue;
    }
    if (!(v & kWaiters)) {
      if (!s_.compare_exchange_weak(v, v | kWaiters, std::memory_order_relaxed)) continue;
      v |= kWaiters;
    }
    struct timespec ts = {0, kOwnerCheckNs};
    long r = syscall(SYS_futex, &s_, FUTEX_WAIT, v, &ts, nullptr, 0);
    waited = true;
    if (r < 0 && errno == ETIMEDOUT && !thread_alive(v & kTid)) {
      // The owner died holding it (SIGKILL from launchd, a crash inside the kernel):
      // whoever replaces the dead owner's word has the lock.
      if (s_.compare_exchange_strong(v, tid | kWaiters, std::memory_order_acquire)) {
        logf("ikernel: recovered a lock whose owner (thread %u) died", v & kTid);
        return;
      }
    }
  }
}

void Lock::unlock() {
  uint32_t v = s_.exchange(0, std::memory_order_release);
  if (v & kWaiters) syscall(SYS_futex, &s_, FUTEX_WAKE, 1, nullptr, nullptr, 0);
}

void futex_wake_one(std::atomic<uint32_t>* w) {
  syscall(SYS_futex, w, FUTEX_WAKE, 1, nullptr, nullptr, 0);
}

void futex_wake_all(std::atomic<uint32_t>* w) {
  syscall(SYS_futex, w, FUTEX_WAKE, INT_MAX, nullptr, nullptr, 0);
}

void wake_all(std::atomic<uint32_t>* w) {
  w->fetch_add(1, std::memory_order_release);
  futex_wake_all(w);
}

bool wait(std::atomic<uint32_t>* w, uint32_t expect, int64_t timeout_ns) {
  struct timespec ts, *tp = nullptr;
  if (timeout_ns >= 0) {
    ts = {static_cast<time_t>(timeout_ns / 1000000000), static_cast<long>(timeout_ns % 1000000000)};
    tp = &ts;
  }
  long r = syscall(SYS_futex, w, FUTEX_WAIT, expect, tp, nullptr, 0);
  return !(r < 0 && errno == ETIMEDOUT);
}

void init() {
  int fd = static_cast<int>(syscall(SYS_memfd_create, "ikernel-shared", 1 /*MFD_CLOEXEC*/));
  if (fd < 0 || ftruncate(fd, static_cast<off_t>(kArenaSize)) != 0) fatal("shared arena: memfd");
  void* p = mmap(nullptr, kArenaSize, PROT_READ | PROT_WRITE, MAP_SHARED | MAP_NORESERVE, fd, 0);
  if (p == MAP_FAILED) fatal("shared arena: mmap");
  close(fd);
  g_base = static_cast<uint8_t*>(p);
  g_hdr = reinterpret_cast<Header*>(g_base);
  new (g_hdr) Header();
  g_hdr->bump.store((sizeof(Header) + 63) & ~63ull, std::memory_order_relaxed);
  g_remove_zeroes = probe_remove();
  if (!g_remove_zeroes) logf("ikernel: MADV_REMOVE leaves the bytes: freed arena memory is cleared by hand");
}

void* alloc(size_t n) {
  int c = class_of(n + sizeof(Block));
  Block* b = nullptr;
  bool fresh = false;   // fresh arena memory is already zero (memfd pages)
  bool zeroed = false;  // its whole pages were given back: they read as zero
  uint64_t size;
  if (c >= 0) {
    size = 32ull << c;
    {
      ArenaHold h(g_hdr, g_hdr->class_lock[c]);
      if ((b = g_hdr->free_class[c])) g_hdr->free_class[c] = b->next;
    }
    if (!b) {
      fresh = true;
      b = bump(size, 32);
    }
  } else {
    size = (n + sizeof(Block) + kPage - 1) & ~(kPage - 1);
    {
      // Best fit; what is left over stays free (its pages were given back with it).
      ArenaHold h(g_hdr, g_hdr->large_lock);
      Block** best = nullptr;
      for (Block** at = &g_hdr->free_large; *at; at = &(*at)->next) {
        uint64_t have = (*at)->size & ~kZeroed;
        if (have >= size && (!best || have < ((*best)->size & ~kZeroed))) {
          best = at;
          if (have == size) break;
        }
      }
      if (best) {
        b = *best;
        uint64_t have = b->size & ~kZeroed;
        zeroed = b->size & kZeroed;
        if (have > size) {
          Block* rest = reinterpret_cast<Block*>(reinterpret_cast<uint8_t*>(b) + size);
          // Its first page was one of b's given-back pages, if b's were given back: zero.
          rest->size = (have - size) | (zeroed ? kZeroed : 0);
          rest->next = b->next;
          *best = rest;
        } else {
          *best = b->next;
        }
      }
    }
    if (!b) {
      fresh = true;
      b = bump(size, kPage);
    }
  }
  if (!fresh && !zeroed && c >= kReturnClass) zeroed = b->size & kZeroed;
  b->size = size;
  count_alloc(size);
  // The block is the caller's alone by now: cleared without a lock.
  b->next = nullptr;
  void* r = b + 1;
  if (fresh) return r;
  if (zeroed) {
    uintptr_t pa, pe;
    page_span(b, size, &pa, &pe);
    uint8_t* end = reinterpret_cast<uint8_t*>(b) + size;
    memset(r, 0, pa - reinterpret_cast<uintptr_t>(r));
    memset(reinterpret_cast<void*>(pe), 0, static_cast<size_t>(end - reinterpret_cast<uint8_t*>(pe)));
  } else {
    memset(r, 0, size - sizeof(Block));
  }
  return r;
}

void zero(void* p, size_t len) {
  uintptr_t a = reinterpret_cast<uintptr_t>(p), e = a + len;
  uintptr_t pa = (a + 4095) & ~uintptr_t{4095}, pe = e & ~uintptr_t{4095};
  if (pe <= pa) { memset(p, 0, len); return; }
  memset(p, 0, pa - a);
  if (!g_remove_zeroes || madvise(reinterpret_cast<void*>(pa), pe - pa, MADV_REMOVE) != 0)
    memset(reinterpret_cast<void*>(pa), 0, pe - pa);
  memset(reinterpret_cast<void*>(pe), 0, e - pe);
}

void free(void* p) {
  if (!p) return;
  Block* b = static_cast<Block*>(p) - 1;
  const uint64_t size = b->size;
  int c = class_of(size);
  const bool small = c >= 0 && (32ull << c) == size;
  // Give the pages back to the memfd before the lock: the block is still the caller's alone.
  // A small block keeps the page its header is on.
  const bool zeroed = (!small || c >= kReturnClass) && give_back(b, size);
  g_hdr->live.fetch_sub(size, std::memory_order_relaxed);
  g_hdr->frees.fetch_add(1, std::memory_order_relaxed);
  if (small) {
    b->size = size | (zeroed ? kZeroed : 0);
    ArenaHold h(g_hdr, g_hdr->class_lock[c]);
    b->next = g_hdr->free_class[c];
    g_hdr->free_class[c] = b;
    return;
  }
  // In address order, merged with the free blocks right before and after it.
  ArenaHold h(g_hdr, g_hdr->large_lock);
  Block* prev = nullptr;
  Block* next = g_hdr->free_large;
  while (next && next < b) {
    prev = next;
    next = next->next;
  }
  uint64_t bsize = size | (zeroed ? kZeroed : 0);
  auto end_of = [](Block* x) { return reinterpret_cast<uint8_t*>(x) + (x->size & ~kZeroed); };
  if (next && end_of(b) == reinterpret_cast<uint8_t*>(next)) {
    // next's header page is not given back: whether all is zero is no longer known
    bsize = (bsize & ~kZeroed) + (next->size & ~kZeroed);
    next = next->next;
  }
  if (prev && end_of(prev) == reinterpret_cast<uint8_t*>(b)) {
    prev->size = (prev->size & ~kZeroed) + (bsize & ~kZeroed);
    prev->next = next;
    return;
  }
  b->size = bsize;
  b->next = next;
  if (prev) prev->next = b; else g_hdr->free_large = b;
}

LockStats& arena_lock_stats() { return g_hdr->lock_stats; }

void arena_stats(ArenaStats* out) {
  *out = ArenaStats{};
  out->bump = g_hdr->bump.load(std::memory_order_relaxed);
  out->live = g_hdr->live.load(std::memory_order_relaxed);
  out->peak = g_hdr->peak.load(std::memory_order_relaxed);
  out->allocs = g_hdr->allocs.load(std::memory_order_relaxed);
  out->frees = g_hdr->frees.load(std::memory_order_relaxed);
  for (int c = 0; c < kClasses; ++c) {
    ArenaHold h(g_hdr, g_hdr->class_lock[c]);
    for (Block* b = g_hdr->free_class[c]; b; b = b->next) ++out->free_class[c];
  }
  ArenaHold h(g_hdr, g_hdr->large_lock);
  for (Block* b = g_hdr->free_large; b; b = b->next) {
    ++out->free_large;
    out->free_large_bytes += b->size & ~kZeroed;
  }
}

}  // namespace idroid::shm
