// SPDX-License-Identifier: GPL-3.0-or-later

// Times the kernel's basic operations, to compare places ikernel runs (as adb's shell
// user, inside the Android app) and builds of it (scripts/bench-compare.py): milliseconds
// for a fixed count of each. The Mach messaging part: a round trip between two processes,
// out-of-line data of three sizes, several pairs of processes at once (they share the
// kernel's IPC tables), a receive on a port set, and the CPU time 1000 timers cost.
#include <fcntl.h>
#include <mach/mach.h>
#include <mach/mach_time.h>
#include <pthread.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/event.h>
#include <sys/mman.h>
#include <sys/resource.h>
#include <sys/stat.h>
#include <sys/wait.h>
#include <unistd.h>

static double now_ms(void) {
  static mach_timebase_info_data_t tb;
  if (!tb.denom) mach_timebase_info(&tb);
  return (double)mach_absolute_time() * tb.numer / tb.denom / 1e6;
}
static void* nothing(void* a) { return a; }

static double cpu_ms(void) {
  struct rusage ru;
  getrusage(RUSAGE_SELF, &ru);
  return ru.ru_utime.tv_sec * 1e3 + ru.ru_utime.tv_usec / 1e3 + ru.ru_stime.tv_sec * 1e3 +
         ru.ru_stime.tv_usec / 1e3;
}
// A workload that fails returns sooner than one that works: no timing is printed for it, and
// no "done" (scripts/bench-compare.py takes neither for a result).
static void must(int ok, const char* what, int i) {
  if (ok) return;
  printf("FAILED %s (round %d)\n", what, i);
  exit(1);
}

// ---- Mach messages -------------------------------------------------------------------------

typedef struct {
  mach_msg_header_t h;
  char body[64];
} small_msg;
typedef struct {
  mach_msg_header_t h;
  char body[64];
  mach_msg_max_trailer_t t;
} small_rcv;

static mach_port_t new_port(void) {
  mach_port_t p = MACH_PORT_NULL;
  if (mach_port_allocate(mach_task_self(), MACH_PORT_RIGHT_RECEIVE, &p) != KERN_SUCCESS ||
      mach_port_insert_right(mach_task_self(), p, p, MACH_MSG_TYPE_MAKE_SEND) != KERN_SUCCESS)
    return MACH_PORT_NULL;
  return p;
}

// The client's side of a round trip: `rounds` requests to `server`, each waiting for the
// reply on the client's own port. 0 when every reply came.
static int client_rounds(mach_port_t server, int rounds) {
  mach_port_t reply = new_port();
  if (!reply) return 1;
  for (int i = 0; i < rounds; ++i) {
    small_msg m;
    memset(&m, 0, sizeof m);
    m.h.msgh_bits = MACH_MSGH_BITS(MACH_MSG_TYPE_COPY_SEND, MACH_MSG_TYPE_MAKE_SEND_ONCE);
    m.h.msgh_size = sizeof m;
    m.h.msgh_remote_port = server;
    m.h.msgh_local_port = reply;
    m.h.msgh_id = 100;
    small_rcv r;
    if (mach_msg(&m.h, MACH_SEND_MSG | MACH_RCV_MSG | MACH_RCV_TIMEOUT, sizeof m, sizeof r, reply, 10000,
                 MACH_PORT_NULL) != KERN_SUCCESS)
      return 1;
    (void)r;
  }
  return 0;
}

// The server's side: answers `rounds` requests on `server`. 0 when all were answered.
static int server_rounds(mach_port_t server, int rounds) {
  for (int i = 0; i < rounds; ++i) {
    small_rcv r;
    if (mach_msg(&r.h, MACH_RCV_MSG | MACH_RCV_TIMEOUT, 0, sizeof r, server, 10000, MACH_PORT_NULL) != KERN_SUCCESS)
      return 1;
    small_msg m;
    memset(&m, 0, sizeof m);
    m.h.msgh_bits = MACH_MSGH_BITS(MACH_MSG_TYPE_MOVE_SEND_ONCE, 0);
    m.h.msgh_size = sizeof m;
    m.h.msgh_remote_port = r.h.msgh_remote_port;
    m.h.msgh_id = 200;
    if (mach_msg(&m.h, MACH_SEND_MSG, sizeof m, 0, MACH_PORT_NULL, 0, MACH_PORT_NULL) != KERN_SUCCESS) return 1;
  }
  return 0;
}

// A server here and a client in a child process (which gets the server's send right as its
// bootstrap port: fork passes a task's special ports on), `rounds` round trips. 0 when all
// went through.
static int round_trips(int rounds) {
  mach_port_t server = new_port(), saved = MACH_PORT_NULL;
  if (!server) return 1;
  task_get_special_port(mach_task_self(), TASK_BOOTSTRAP_PORT, &saved);
  if (task_set_special_port(mach_task_self(), TASK_BOOTSTRAP_PORT, server) != KERN_SUCCESS) return 1;
  pid_t pid = fork();
  if (pid == 0) {
    mach_port_t s = MACH_PORT_NULL;
    if (task_get_special_port(mach_task_self(), TASK_BOOTSTRAP_PORT, &s) != KERN_SUCCESS) _exit(1);
    _exit(client_rounds(s, rounds));
  }
  task_set_special_port(mach_task_self(), TASK_BOOTSTRAP_PORT, saved);
  if (pid < 0) return 1;
  int bad = server_rounds(server, rounds), st = -1;
  if (waitpid(pid, &st, 0) != pid || !WIFEXITED(st) || WEXITSTATUS(st) != 0) bad = 1;
  mach_port_destruct(mach_task_self(), server, -1, 0);
  return bad;
}

// `pairs` such client and server pairs at once, each in processes of its own. 0 when all
// went through.
static int round_trips_at_once(int pairs, int rounds) {
  pid_t pids[16];
  for (int i = 0; i < pairs; ++i) {
    pids[i] = fork();
    if (pids[i] == 0) _exit(round_trips(rounds));
    if (pids[i] < 0) return 1;
  }
  int bad = 0;
  for (int i = 0; i < pairs; ++i) {
    int st = -1;
    if (waitpid(pids[i], &st, 0) != pids[i] || !WIFEXITED(st) || WEXITSTATUS(st) != 0) bad = 1;
  }
  return bad;
}

typedef struct {
  mach_msg_header_t h;
  mach_msg_body_t b;
  mach_msg_ool_descriptor_t d;
} ool_msg;
typedef struct {
  mach_msg_header_t h;
  mach_msg_body_t b;
  mach_msg_ool_descriptor_t d;
  mach_msg_max_trailer_t t;
} ool_rcv;

// `rounds` messages, each carrying `size` bytes out of line, sent to a port of this task and
// received from it (the kernel copies the bytes in and out); the received copy is given back.
static int ool_rounds(size_t size, int rounds) {
  mach_port_t p = new_port();
  if (!p) return 1;
  char* data = malloc(size);
  if (!data) return 1;
  memset(data, 0x5a, size);
  int bad = 0;
  for (int i = 0; i < rounds && !bad; ++i) {
    ool_msg m;
    memset(&m, 0, sizeof m);
    m.h.msgh_bits = MACH_MSGH_BITS(MACH_MSG_TYPE_MAKE_SEND, 0) | MACH_MSGH_BITS_COMPLEX;
    m.h.msgh_size = sizeof m;
    m.h.msgh_remote_port = p;
    m.h.msgh_id = 300;
    m.b.msgh_descriptor_count = 1;
    m.d.address = data;
    m.d.size = (mach_msg_size_t)size;
    m.d.deallocate = 0;
    m.d.copy = MACH_MSG_VIRTUAL_COPY;
    m.d.type = MACH_MSG_OOL_DESCRIPTOR;
    ool_rcv r;
    if (mach_msg(&m.h, MACH_SEND_MSG, sizeof m, 0, MACH_PORT_NULL, 0, MACH_PORT_NULL) != KERN_SUCCESS ||
        mach_msg(&r.h, MACH_RCV_MSG | MACH_RCV_TIMEOUT, 0, sizeof r, p, 10000, MACH_PORT_NULL) != KERN_SUCCESS ||
        r.d.size != size || ((char*)r.d.address)[size - 1] != 0x5a) {
      bad = 1;
      break;
    }
    vm_deallocate(mach_task_self(), (vm_address_t)r.d.address, size);
  }
  free(data);
  mach_port_destruct(mach_task_self(), p, -1, 0);
  return bad;
}

// `rounds` messages sent to one of 8 ports in a port set and received from the set.
static int port_set_rounds(int rounds) {
  mach_port_t set = MACH_PORT_NULL, members[8];
  if (mach_port_allocate(mach_task_self(), MACH_PORT_RIGHT_PORT_SET, &set) != KERN_SUCCESS) return 1;
  for (int k = 0; k < 8; ++k) {
    members[k] = new_port();
    if (!members[k] || mach_port_insert_member(mach_task_self(), members[k], set) != KERN_SUCCESS) return 1;
  }
  for (int i = 0; i < rounds; ++i) {
    small_msg m;
    memset(&m, 0, sizeof m);
    m.h.msgh_bits = MACH_MSGH_BITS(MACH_MSG_TYPE_MAKE_SEND, 0);
    m.h.msgh_size = sizeof m;
    m.h.msgh_remote_port = members[i % 8];
    m.h.msgh_id = 400;
    small_rcv r;
    if (mach_msg(&m.h, MACH_SEND_MSG, sizeof m, 0, MACH_PORT_NULL, 0, MACH_PORT_NULL) != KERN_SUCCESS ||
        mach_msg(&r.h, MACH_RCV_MSG | MACH_RCV_TIMEOUT, 0, sizeof r, set, 10000, MACH_PORT_NULL) != KERN_SUCCESS ||
        r.h.msgh_local_port != members[i % 8])
      return 1;
  }
  for (int k = 0; k < 8; ++k) mach_port_destruct(mach_task_self(), members[k], -1, 0);
  mach_port_mod_refs(mach_task_self(), set, MACH_PORT_RIGHT_PORT_SET, -1);
  return 0;
}

// 1000 timers of 20 ms on one kqueue, their events taken for a second: the CPU time this
// process spent (the kernel's timer thread is part of it), not the wall time, which is the
// second. Returns -1 when the timers did not fire.
static double timer_cpu_ms(void) {
  int kq = kqueue();
  if (kq < 0) return -1;
  struct kevent ev[1000];
  for (int i = 0; i < 1000; ++i) EV_SET(&ev[i], i + 1, EVFILT_TIMER, EV_ADD, 0, 20, NULL);
  if (kevent(kq, ev, 1000, NULL, 0, NULL) != 0) return -1;
  double c0 = cpu_ms(), t0 = now_ms();
  long got = 0;
  while (now_ms() - t0 < 1000) {
    struct timespec to = {0, 100 * 1000 * 1000};
    int n = kevent(kq, NULL, 0, ev, 1000, &to);
    if (n < 0) return -1;
    got += n;
  }
  double c = cpu_ms() - c0;
  close(kq);
  // 1000 timers firing every 20 ms for a second: some 50000 expirations, coalesced into
  // fewer events (one per timer per take); far fewer means they did not run.
  return got >= 1000 ? c : -1;
}

int main(int argc, char** argv) {
  if (argc > 1) {  // bench N: only N kernel entries (to profile the trap path)
    long n = atol(argv[1]);
    double t0 = now_ms();
    for (long i = 0; i < n; ++i) getppid();
    printf("getppid x%ld: %.0f ms, %.2f us each\ndone\n", n, now_ms() - t0, (now_ms() - t0) * 1000 / n);
    return 0;
  }
  double t = now_ms();
  for (int i = 0; i < 200000; ++i) getppid();
  printf("%-26s %10.2f ms\n", "getppid x200000", now_ms() - t);

  t = now_ms();
  for (int i = 0; i < 50000; ++i) {
    mach_port_t p = MACH_PORT_NULL;
    must(mach_port_allocate(mach_task_self(), MACH_PORT_RIGHT_RECEIVE, &p) == KERN_SUCCESS, "mach_port_allocate", i);
    // Not mach_port_destroy: ikernel does not answer that call (MIG 3205) yet, so it timed
    // an error and left every port behind.
    must(mach_port_destruct(mach_task_self(), p, 0, 0) == KERN_SUCCESS, "mach_port_destruct", i);
  }
  printf("%-26s %10.2f ms\n", "port alloc+destruct x50000", now_ms() - t);

  t = now_ms();
  for (int i = 0; i < 20000; ++i) {
    struct stat st;
    must(stat("/usr/lib/dyld", &st) == 0, "stat", i);
    int fd = open("/usr/lib/dyld", O_RDONLY);
    must(fd >= 0, "open", i);
    must(close(fd) == 0, "close", i);
  }
  printf("%-26s %10.2f ms\n", "stat+open+close x20000", now_ms() - t);

  t = now_ms();
  for (int i = 0; i < 20000; ++i) {
    void* m = mmap(NULL, 1 << 16, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANON, -1, 0);
    must(m != MAP_FAILED, "mmap", i);
    *(char*)m = 1;
    must(munmap(m, 1 << 16) == 0, "munmap", i);
  }
  printf("%-26s %10.2f ms\n", "mmap+touch+munmap x20000", now_ms() - t);

  t = now_ms();
  for (int i = 0; i < 3000; ++i) {
    pthread_t th;
    must(pthread_create(&th, NULL, nothing, NULL) == 0, "pthread_create", i);
    must(pthread_join(th, NULL) == 0, "pthread_join", i);
  }
  printf("%-26s %10.2f ms\n", "thread create+join x3000", now_ms() - t);

  t = now_ms();
  for (int i = 0; i < 200; ++i) {
    pid_t pid = fork();
    if (pid == 0) _exit(0);
    must(pid > 0, "fork", i);
    int st = -1;
    must(waitpid(pid, &st, 0) == pid && WIFEXITED(st) && WEXITSTATUS(st) == 0, "waitpid", i);
  }
  printf("%-26s %10.2f ms\n", "fork+exit+wait x200", now_ms() - t);

  t = now_ms();
  must(round_trips(20000) == 0, "mach_msg round trip", 0);
  printf("%-26s %10.2f ms\n", "msg round trip x20000", now_ms() - t);

  t = now_ms();
  must(round_trips_at_once(4, 5000) == 0, "mach_msg round trips at once", 0);
  printf("%-26s %10.2f ms\n", "4 pairs round trip x5000", now_ms() - t);

  t = now_ms();
  must(ool_rounds(4096, 10000) == 0, "OOL 4 KiB", 0);
  printf("%-26s %10.2f ms\n", "OOL 4KiB send+recv x10000", now_ms() - t);

  t = now_ms();
  must(ool_rounds(1 << 20, 300) == 0, "OOL 1 MiB", 0);
  printf("%-26s %10.2f ms\n", "OOL 1MiB send+recv x300", now_ms() - t);

  t = now_ms();
  must(ool_rounds(16 << 20, 20) == 0, "OOL 16 MiB", 0);
  printf("%-26s %10.2f ms\n", "OOL 16MiB send+recv x20", now_ms() - t);

  t = now_ms();
  must(port_set_rounds(20000) == 0, "port set receive", 0);
  printf("%-26s %10.2f ms\n", "port set send+recv x20000", now_ms() - t);

  double c = timer_cpu_ms();
  must(c >= 0, "kevent timers", 0);
  printf("%-26s %10.2f ms\n", "1000 timers 1s, CPU", c);
  printf("done\n");
  return 0;
}
