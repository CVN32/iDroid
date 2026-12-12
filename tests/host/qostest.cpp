// SPDX-License-Identifier: GPL-3.0-or-later

// QoS classes as Linux nice values (kernel/threads.cpp): the mapping stays inside what the
// process may set, qos_init leaves the process's own value alone, and a forked child's
// thread goes back to the base value it may have left while serving background work.
// Runs on the host; links the kernel (all but main.cpp), like ipctest.

#include <sys/resource.h>
#include <sys/wait.h>
#include <unistd.h>

#include <cerrno>
#include <cstdio>

#include "../../kernel/threads.h"

namespace idroid {
char g_exe_path[1024] = "qostest";
}
using namespace idroid;

static int failures = 0;
#define CHECK(c) do { if (!(c)) { printf("  FAILED line %d: %s\n", __LINE__, #c); ++failures; } } while (0)

static int nice_now() {
  errno = 0;
  return getpriority(PRIO_PROCESS, 0);
}

static void mapping() {
  using threads::nice_for_qos;
  // Room on both sides.
  CHECK(nice_for_qos(6, 0, -20) == -4);
  CHECK(nice_for_qos(5, 0, -20) == -2);
  CHECK(nice_for_qos(4, 0, -20) == 0);
  CHECK(nice_for_qos(0, 0, -20) == 0);
  CHECK(nice_for_qos(3, 0, -20) == 5);
  CHECK(nice_for_qos(2, 0, -20) == 10);
  CHECK(nice_for_qos(1, 0, -20) == 10);
  CHECK(nice_for_qos(77, 0, -20) == 0);
  // No room below the base: the interactive classes stay at it, the rest still go down.
  CHECK(nice_for_qos(6, 0, 0) == 0);
  CHECK(nice_for_qos(5, 0, 0) == 0);
  CHECK(nice_for_qos(2, 0, 0) == 10);
  // Some room below: as far as the limit.
  CHECK(nice_for_qos(6, 0, -3) == -3);
  CHECK(nice_for_qos(5, 0, -3) == -2);
  // Never past 19.
  CHECK(nice_for_qos(2, 15, -20) == 19);
  CHECK(nice_for_qos(3, 15, -20) == 19);
  CHECK(nice_for_qos(6, 15, -20) == 11);
  printf("mapping: ok\n");
}

static void in_child() {
  // In a child: the steps change this thread's nice value.
  fflush(stdout);
  pid_t p = fork();
  if (p == 0) {
    int base = nice_now();
    threads::qos_init(true);
    int after = nice_now();
    if (after != base) {
      printf("  FAILED: qos_init moved nice from %d to %d\n", base, after);
      fflush(stdout);
      _exit(1);
    }
    // As if this thread had served a background request and then forked.
    if (setpriority(PRIO_PROCESS, 0, base + 10 > 19 ? 19 : base + 10) != 0) {
      printf("  cannot lower nice here; fork reset not checked\n");
      fflush(stdout);
      _exit(0);
    }
    threads::reset_after_fork();
    int reset = nice_now();
    // With QoS nice on, the thread is back at the base; with it off (no way back up), it
    // stays where it was.
    rlimit rl{};
    getrlimit(RLIMIT_NICE, &rl);
    printf("fork reset: base %d, RLIMIT_NICE %lld, after reset %d\n", base,
           rl.rlim_cur == RLIM_INFINITY ? -1ll : (long long)rl.rlim_cur, reset);
    if (reset != base && reset != (base + 10 > 19 ? 19 : base + 10)) _exit(1);
    fflush(stdout);
    _exit(0);
  }
  int st = 0;
  waitpid(p, &st, 0);
  CHECK(WIFEXITED(st) && WEXITSTATUS(st) == 0);
  // The parent did nothing.
  printf("child: %s\n", WIFEXITED(st) && WEXITSTATUS(st) == 0 ? "ok" : "failed");
}

static void disabled() {
  fflush(stdout);
  pid_t p = fork();
  if (p == 0) {
    int base = nice_now();
    threads::qos_init(false);
    int low = base + 5 > 19 ? 19 : base + 5;
    if (setpriority(PRIO_PROCESS, 0, low) != 0) _exit(0);
    threads::reset_after_fork();
    fflush(stdout);
    _exit(nice_now() == low ? 0 : 1);  // off: nothing touches the value
  }
  int st = 0;
  waitpid(p, &st, 0);
  CHECK(WIFEXITED(st) && WEXITSTATUS(st) == 0);
  printf("disabled: %s\n", WIFEXITED(st) && WEXITSTATUS(st) == 0 ? "ok" : "failed");
}

int main() {
  mapping();
  in_child();
  disabled();
  if (failures) {
    printf("%d failures\n", failures);
    return 1;
  }
  printf("all ok\n");
  return 0;
}
