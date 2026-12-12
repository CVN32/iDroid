// SPDX-License-Identifier: GPL-3.0-or-later

// A process that leaks ports is cut off alone: past its limit mach_port_allocate fails
// with KERN_RESOURCE_SHORTAGE, a process that keeps asking is killed, and the rest of the
// system (this parent) goes on making ports once it is gone.
#include <mach/mach.h>
#include <signal.h>
#include <spawn.h>
#include <stdio.h>
#include <string.h>
#include <sys/wait.h>
#include <unistd.h>

extern char** environ;

static int child_main(void) {
  mach_port_t p;
  int made = 0;
  kern_return_t kr;
  while ((kr = mach_port_allocate(mach_task_self(), MACH_PORT_RIGHT_RECEIVE, &p)) == KERN_SUCCESS) ++made;
  printf("child: %d ports, then kr %d\n", made, kr);
  fflush(stdout);
  if (kr != KERN_RESOURCE_SHORTAGE) return 2;
  for (int i = 0; i < 100000; ++i) mach_port_allocate(mach_task_self(), MACH_PORT_RIGHT_RECEIVE, &p);
  return 3;  // still alive: not cut off
}

int main(int argc, char** argv) {
  if (argc > 1 && !strcmp(argv[1], "child")) return child_main();
  int bad = 0;
  pid_t pid = 0;
  char* args[] = {argv[0], "child", NULL};
  if (posix_spawn(&pid, argv[0], NULL, NULL, args, environ) != 0) { printf("spawn failed\nFAILED\n"); return 0; }
  int st = 0;
  pid_t r = waitpid(pid, &st, 0);
  printf("child: %s\n", r == pid && WIFSIGNALED(st) ? "killed" : WIFEXITED(st) ? "exited" : "?");
  bad += !(r == pid && WIFSIGNALED(st) && WTERMSIG(st) == SIGKILL);

  // The table has room again for everyone else.
  enum { kMine = 2000 };
  int mine = 0;
  for (int i = 0; i < kMine; ++i) {
    mach_port_t p;
    if (mach_port_allocate(mach_task_self(), MACH_PORT_RIGHT_RECEIVE, &p) == KERN_SUCCESS) {
      ++mine;
      mach_port_mod_refs(mach_task_self(), p, MACH_PORT_RIGHT_RECEIVE, -1);
    }
  }
  printf("parent: %d of %d ports\n", mine, kMine);
  bad += mine != kMine;
  printf(bad ? "FAILED\n" : "done\n");
  return 0;
}
