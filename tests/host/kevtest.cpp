// SPDX-License-Identifier: GPL-3.0-or-later

// kevent timers (kernel/kevent.cpp) on the host: one-shot timers fire once, repeating ones
// keep firing and count what they missed, timers set again or deleted do not fire at their
// old deadline, and many idle timers cost the timer thread little.
// Runs on the host; links the kernel (all but main.cpp), like ipctest.

#include <sys/resource.h>
#include <unistd.h>

#include <cstdint>
#include <cstdio>
#include <cstring>
#include <ctime>
#include <vector>

#include "../../kernel/kevent.h"
#include "../../kernel/trap.h"

namespace idroid {
char g_exe_path[1024] = "kevtest";
}
using namespace idroid;

static int failures = 0;
#define CHECK(c) do { if (!(c)) { printf("  FAILED line %d: %s\n", __LINE__, #c); ++failures; } } while (0)

struct KeventS {  // struct kevent (Darwin, 64-bit)
  uint64_t ident;
  int16_t filter;
  uint16_t flags;
  uint32_t fflags;
  int64_t data;
  uint64_t udata;
};
static_assert(sizeof(KeventS) == 32);
constexpr int16_t kTimer = -7;
constexpr uint16_t kAdd = 0x1, kDelete = 0x2, kOneshot = 0x10;
constexpr uint32_t kUsec = 0x2;

static trap::Ctx g_ctx{};

static int change(int kq, std::vector<KeventS>& ch) {
  uint64_t a[6] = {static_cast<uint64_t>(kq), reinterpret_cast<uint64_t>(ch.data()), ch.size(), 0, 0, 0};
  trap::Sys r = kevent::kevent(g_ctx, 363, a);
  return r.err;
}

// Events within `ms`, by ident: how many deliveries and the sum of their data.
static void collect(int kq, int ms, std::vector<int>& count, std::vector<int64_t>& sum) {
  timespec start;
  clock_gettime(CLOCK_MONOTONIC, &start);
  KeventS evs[64];
  while (true) {
    timespec now;
    clock_gettime(CLOCK_MONOTONIC, &now);
    int64_t left = ms * 1000000ll - ((now.tv_sec - start.tv_sec) * 1000000000ll + (now.tv_nsec - start.tv_nsec));
    if (left <= 0) break;
    int64_t ts[2] = {left / 1000000000, left % 1000000000};
    uint64_t a[6] = {static_cast<uint64_t>(kq), 0, 0, reinterpret_cast<uint64_t>(evs), 64, reinterpret_cast<uint64_t>(ts)};
    trap::Sys r = kevent::kevent(g_ctx, 363, a);
    if (r.err) { printf("  kevent: errno %d\n", r.err); ++failures; return; }
    for (uint64_t i = 0; i < r.v0; ++i) {
      if (evs[i].ident < count.size()) {
        count[evs[i].ident]++;
        sum[evs[i].ident] += evs[i].data;
      }
    }
  }
}

static double cpu_seconds() {
  rusage u;
  getrusage(RUSAGE_SELF, &u);
  return u.ru_utime.tv_sec + u.ru_utime.tv_usec / 1e6 + u.ru_stime.tv_sec + u.ru_stime.tv_usec / 1e6;
}

int main() {
  setvbuf(stdout, nullptr, _IONBF, 0);
  int kq = static_cast<int>(kevent::kqueue_create().v0);

  printf("one-shot, repeating, set again, deleted:\n");
  {
    std::vector<KeventS> ch;
    for (int i = 0; i < 1000; ++i)  // one-shot, 1 to 51 ms
      ch.push_back({static_cast<uint64_t>(i), kTimer, static_cast<uint16_t>(kAdd | kOneshot), kUsec, 1000 + i * 50, 0});
    for (int j = 0; j < 10; ++j)  // every 5 ms
      ch.push_back({static_cast<uint64_t>(1000 + j), kTimer, kAdd, kUsec, 5000, 0});
    for (int j = 0; j < 200; ++j)  // 30 ms, then set again to 10 s
      ch.push_back({static_cast<uint64_t>(1100 + j), kTimer, kAdd, kUsec, 30000, 0});
    for (int j = 0; j < 100; ++j)  // 30 ms, then deleted
      ch.push_back({static_cast<uint64_t>(1300 + j), kTimer, kAdd, kUsec, 30000, 0});
    CHECK(change(kq, ch) == 0);
    ch.clear();
    for (int j = 0; j < 200; ++j)
      ch.push_back({static_cast<uint64_t>(1100 + j), kTimer, kAdd, kUsec, 10000000, 0});
    for (int j = 0; j < 100; ++j)
      ch.push_back({static_cast<uint64_t>(1300 + j), kTimer, kDelete, 0, 0, 0});
    CHECK(change(kq, ch) == 0);
    std::vector<int> count(1400);
    std::vector<int64_t> sum(1400);
    collect(kq, 200, count, sum);
    int once = 0, again = 0, deleted = 0;
    for (int i = 0; i < 1000; ++i) once += count[i] == 1 && sum[i] == 1;
    for (int j = 0; j < 200; ++j) again += count[1100 + j];
    for (int j = 0; j < 100; ++j) deleted += count[1300 + j];
    int64_t repeats = 0;
    for (int j = 0; j < 10; ++j) repeats += sum[1000 + j];
    printf("  %d of 1000 one-shot fired once; repeating: %lld expirations in 200 ms (10 timers, 5 ms)\n",
           once, (long long)repeats);
    CHECK(once == 1000);
    CHECK(again == 0);
    CHECK(deleted == 0);
    CHECK(repeats >= 10 * 30 && repeats <= 10 * 41);  // 40 each, counting the ones missed
    ch.clear();
    for (int j = 0; j < 10; ++j) ch.push_back({static_cast<uint64_t>(1000 + j), kTimer, kDelete, 0, 0, 0});
    for (int j = 0; j < 200; ++j) ch.push_back({static_cast<uint64_t>(1100 + j), kTimer, kDelete, 0, 0, 0});
    CHECK(change(kq, ch) == 0);
  }

  printf("one timer set again 100000 times:\n");
  {
    std::vector<KeventS> ch(1);
    for (int i = 0; i < 100000; ++i) {
      ch[0] = {2000, kTimer, static_cast<uint16_t>(kAdd | kOneshot), kUsec, 1000000 + i, 0};
      change(kq, ch);
    }
    ch[0] = {2000, kTimer, static_cast<uint16_t>(kAdd | kOneshot), kUsec, 3000, 0};
    CHECK(change(kq, ch) == 0);
    std::vector<int> count(2001);
    std::vector<int64_t> sum(2001);
    collect(kq, 50, count, sum);
    CHECK(count[2000] == 1);
  }

  printf("10000 idle timers beside one every millisecond:\n");
  {
    std::vector<KeventS> ch;
    for (int i = 0; i < 10000; ++i)
      ch.push_back({static_cast<uint64_t>(3000 + i), kTimer, kAdd, kUsec, 100000000, 0});  // 100 s
    ch.push_back({2999, kTimer, kAdd, kUsec, 1000, 0});
    CHECK(change(kq, ch) == 0);
    std::vector<int> count(3000);
    std::vector<int64_t> sum(3000);
    double before = cpu_seconds();
    collect(kq, 1000, count, sum);
    double used = cpu_seconds() - before;
    printf("  %lld expirations, %.3f s of CPU in 1 s\n", (long long)sum[2999], used);
    CHECK(sum[2999] >= 900);
  }

  printf(failures ? "kevtest: %d failed\n" : "kevtest: all ok\n", failures);
  return failures != 0;
}
