// SPDX-License-Identifier: GPL-3.0-or-later

// Host test of shm::Lock (built for Android, run on the device): mutual exclusion across
// processes, and recovery of a lock whose owner was killed while holding it.
//   scripts/test-host.sh
#include <signal.h>
#include <sys/wait.h>
#include <unistd.h>

#include <cstdarg>
#include <cstdio>
#include <cstdlib>
#include <ctime>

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

struct Shared {
  shm::Lock lock;
  shm::LockStats stats;
  uint64_t counter;
  std::atomic<uint32_t> held;
};

static double now() {
  struct timespec ts;
  clock_gettime(CLOCK_MONOTONIC, &ts);
  return ts.tv_sec + ts.tv_nsec / 1e9;
}

int main() {
  shm::init();
  Shared* s = shm::make<Shared>();
  int failures = 0;

  // 1. Eight processes add to a counter under the lock.
  constexpr int kProcs = 8, kRounds = 200000;
  for (int p = 0; p < kProcs; ++p)
    if (fork() == 0) {
      for (int i = 0; i < kRounds; ++i) {
        shm::Hold h(s->lock);
        s->counter++;
      }
      _exit(0);
    }
  while (wait(nullptr) > 0) {}
  printf("exclusion: counter %llu of %d\n", (unsigned long long)s->counter, kProcs * kRounds);
  failures += s->counter != static_cast<uint64_t>(kProcs) * kRounds;

  // 2. The owner is killed holding the lock; three lockers wait for it.
  pid_t owner = fork();
  if (owner == 0) {
    s->lock.lock();
    s->held.store(1);
    pause();
    _exit(0);
  }
  while (!s->held.load()) usleep(1000);
  s->counter = 0;
  pid_t waiters[3];
  for (pid_t& w : waiters)
    if ((w = fork()) == 0) {
      {
        shm::Hold h(s->lock);
        s->counter++;
      }
      _exit(0);
    }
  usleep(300 * 1000);
  printf("while the owner lives: %llu lockers got in\n", (unsigned long long)s->counter);
  failures += s->counter != 0;
  double t = now();
  kill(owner, SIGKILL);  // not reaped yet: a zombie holds nothing either
  for (pid_t w : waiters) {
    int st;
    waitpid(w, &st, 0);
  }
  printf("after the owner is killed: %llu of 3 lockers got in, %.2f s\n", (unsigned long long)s->counter, now() - t);
  failures += s->counter != 3;
  waitpid(owner, nullptr, 0);

  // 3. And the lock works afterwards.
  s->lock.lock();
  s->lock.unlock();

  // 4. --log locks: the counted lock and unlock count every taking, the ones that found the
  // lock held, and the times (set before the forks, as ikernel does).
  shm::set_stats(true);
  s->counter = 0;
  constexpr int kCounted = 50000;
  for (int p = 0; p < 4; ++p)
    if (fork() == 0) {
      for (int i = 0; i < kCounted; ++i) {
        uint64_t at = shm::lock_counted(s->lock, s->stats);
        s->counter++;
        shm::unlock_counted(s->lock, s->stats, at);
      }
      _exit(0);
    }
  while (wait(nullptr) > 0) {}
  shm::LockStats::Snapshot st = s->stats.take();
  printf("counted: %llu taken (counter %llu), %llu found it held, held %llu ticks, longest %llu\n",
         (unsigned long long)st.taken, (unsigned long long)s->counter, (unsigned long long)st.contended,
         (unsigned long long)st.hold, (unsigned long long)st.hold_max);
  failures += st.taken != 4ull * kCounted || s->counter != 4ull * kCounted || st.hold_max > st.hold ||
              st.wait_max > st.wait || st.contended > st.taken;
  shm::LockStats::Snapshot again = s->stats.take();
  failures += again.taken != 0;  // taken out: the next period starts from nothing
  shm::ArenaStats a;
  shm::arena_stats(&a);
  printf("arena: bump %llu, live %llu, %llu allocs\n", (unsigned long long)a.bump, (unsigned long long)a.live,
         (unsigned long long)a.allocs);
  failures += a.allocs != 1 || a.live == 0;  // the one Shared block
  printf(failures ? "FAILED\n" : "done\n");
  return failures != 0;
}
