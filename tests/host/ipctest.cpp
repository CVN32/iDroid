// SPDX-License-Identifier: GPL-3.0-or-later

// Host test of Mach messaging in ikernel's IPC (ipc.cpp), with the whole kernel linked in but
// no guest: one task in this process, messages sent to its own ports from several threads.
// Checks what a send does with the rights and memory a message carries when it goes through
// and when it fails, and that the shared arena gets every byte back.
//   scripts/test-host.sh
#include <pthread.h>
#include <signal.h>
#include <sys/wait.h>
#include <unistd.h>

#include <cstdio>
#include <cstdlib>
#include <cstring>

#include "../../kernel/commpage.h"
#include "../../kernel/ipc.h"
#include "../../kernel/proc.h"
#include "../../kernel/shm.h"
#include "../../kernel/vm.h"

using namespace idroid;

namespace idroid {
char g_exe_path[1024];  // main.cpp's, which this test replaces
}

namespace {

int g_failures = 0;
#define CHECK(cond)                                                          \
  do {                                                                       \
    if (!(cond)) {                                                           \
      printf("FAILED line %d: %s\n", __LINE__, #cond);                       \
      ++g_failures;                                                          \
    }                                                                        \
  } while (0)

constexpr uint32_t kMoveReceive = 16, kMoveSend = 17, kCopySend = 19, kMakeSend = 20, kMakeSendOnce = 21;
constexpr uint32_t kComplex = 0x80000000u;

uint64_t live() {
  shm::ArenaStats a;
  shm::arena_stats(&a);
  return a.live;
}

uint32_t new_port() {
  uint32_t p = ipc::port_allocate(1);
  ipc::port_insert_right(p, p, kMakeSend);
  return p;
}

uint32_t refs(uint32_t name, uint32_t right) {
  uint32_t r = 0;
  ipc::port_get_refs(ipc::current_task(), name, right, &r);
  return r;
}

// A message as the guest lays it out: header, then (complex) a count and descriptors, then
// the body. Descriptors: port (12 bytes) and out-of-line (16 bytes).
struct Builder {
  uint8_t buf[512] = {};
  uint32_t n = 28;  // header + descriptor count
  uint32_t ndesc = 0;
  void port(uint32_t name, uint8_t disp) {
    memcpy(buf + n, &name, 4);
    buf[n + 10] = disp;
    buf[n + 11] = 0;
    n += 12;
    ++ndesc;
  }
  void ool(const void* addr, uint32_t size, bool dealloc, uint8_t type = 1) {
    uint64_t a = reinterpret_cast<uint64_t>(addr);
    memcpy(buf + n, &a, 8);
    buf[n + 8] = dealloc;
    buf[n + 9] = 1;  // virtual copy
    buf[n + 11] = type;
    memcpy(buf + n + 12, &size, 4);
    n += 16;
    ++ndesc;
  }
  void body(const char* s) {
    memcpy(buf + n, s, strlen(s));
    n += static_cast<uint32_t>(strlen(s));
  }
  uint64_t send(uint32_t dest, uint32_t disp, bool complex, uint32_t local = 0, uint32_t local_disp = 0) {
    memcpy(buf + 24, &ndesc, 4);
    uint32_t size = complex ? n : n - 4;
    if (!complex) memmove(buf + 24, buf + 28, n - 28);
    ipc::MsgArgs a{};
    a.options = 1;
    a.bits = disp | (local_disp << 8) | (complex ? kComplex : 0);
    a.send_size = size;
    a.remote = dest;
    a.local = local;
    a.id = 1234;
    a.buf = reinterpret_cast<uint64_t>(buf);
    trap::Ctx c{};
    return ipc::mach_msg(c, a);
  }
};

uint64_t receive(uint32_t name, uint8_t* out, uint32_t cap, uint64_t timeout_ms = 1000) {
  ipc::MsgArgs a{};
  a.options = 2 | 0x100;
  a.buf = reinterpret_cast<uint64_t>(out);
  a.rcv_size = cap;
  a.rcv_name = name;
  a.timeout_ms = timeout_ms;
  trap::Ctx c{};
  return ipc::mach_msg(c, a);
}

uint64_t guest_alloc(uint64_t size) {
  uint64_t addr = 0;
  return vm::map_anon(&addr, size, 0, 1, 3) == 0 ? addr : 0;
}

void inline_message() {
  const uint64_t before = live();
  uint32_t p = new_port();
  Builder b;
  b.body("hello, port");
  CHECK(b.send(p, kCopySend, false) == 0);
  uint8_t out[256] = {};
  CHECK(receive(p, out, sizeof out) == 0);
  uint32_t size, id;
  memcpy(&size, out + 4, 4);
  memcpy(&id, out + 20, 4);
  CHECK(size == 24 + 11);
  CHECK(id == 1234);
  CHECK(memcmp(out + 24, "hello, port", 11) == 0);
  ipc::port_destruct(p, -1, 0);
  CHECK(live() == before);
  printf("inline message: ok\n");
}

void ool_message() {
  const uint64_t before = live();
  uint32_t p = new_port();
  constexpr uint32_t kSize = 1 << 20;
  uint64_t src = guest_alloc(kSize);
  CHECK(src != 0);
  memset(reinterpret_cast<void*>(src), 0x5a, kSize);
  Builder b;
  b.ool(reinterpret_cast<void*>(src), kSize, true);
  b.body("tail");
  CHECK(b.send(p, kCopySend, true) == 0);
  CHECK(vm::is_free(src, kSize));  // deallocated in the sender, as it asked
  uint8_t out[256] = {};
  CHECK(receive(p, out, sizeof out) == 0);
  uint64_t addr;
  uint32_t sz;
  memcpy(&addr, out + 28, 8);
  memcpy(&sz, out + 40, 4);
  CHECK(sz == kSize);
  CHECK(addr && reinterpret_cast<uint8_t*>(addr)[0] == 0x5a && reinterpret_cast<uint8_t*>(addr)[kSize - 1] == 0x5a);
  CHECK(memcmp(out + 44, "tail", 4) == 0);
  vm::deallocate(addr, kSize);
  ipc::port_destruct(p, -1, 0);
  CHECK(live() == before);
  printf("out-of-line message: ok\n");
}

void carried_right() {
  const uint64_t before = live();
  uint32_t p = new_port(), carried = ipc::port_allocate(1);
  Builder b;
  b.port(carried, kMoveReceive);
  CHECK(b.send(p, kCopySend, true) == 0);
  uint32_t type = 0;
  CHECK(ipc::port_type(carried, &type) != 0 || type == 0);  // gone from the sender's space
  uint8_t out[256] = {};
  CHECK(receive(p, out, sizeof out) == 0);
  uint32_t name;
  memcpy(&name, out + 28, 4);
  CHECK(ipc::port_type(name, &type) == 0 && (type & ipc::TYPE_RECEIVE));
  ipc::port_destruct(name, 0, 0);
  ipc::port_destruct(p, -1, 0);
  CHECK(live() == before);
  printf("carried receive right: ok\n");
}

// A bad right in the second descriptor: the send fails, the first descriptor's right (taken
// before it) is destroyed with the message, the reply right too, and memory to deallocate after
// the bad descriptor stays the sender's.
void bad_right() {
  const uint64_t before = live();
  uint32_t p = new_port(), x = new_port(), reply = new_port();
  CHECK(refs(x, 0) == 1);  // MACH_PORT_RIGHT_SEND: one user reference
  uint64_t src = guest_alloc(8192);
  Builder b;
  b.port(x, kMoveSend);
  b.port(0x7fff03, kCopySend);  // no such name
  b.ool(reinterpret_cast<void*>(src), 8192, true);
  CHECK(b.send(p, kCopySend, true, reply, kMakeSendOnce) == ipc::MACH_SEND_INVALID_RIGHT);
  CHECK(refs(x, 0) == 0);        // moved into the message, destroyed with it
  CHECK(!vm::is_free(src, 8192));  // never reached
  uint8_t out[256];
  CHECK(receive(p, out, sizeof out, 0) == ipc::MACH_RCV_TIMED_OUT);
  vm::deallocate(src, 8192);
  ipc::port_destruct(x, 0, 0);
  ipc::port_destruct(reply, -1, 0);
  ipc::port_destruct(p, -1, 0);
  CHECK(live() == before);
  printf("bad right in a descriptor: ok\n");
}

// A descriptor of no known type after a good one: invalid data, and what came before it is
// taken and destroyed as with a bad right.
void bad_descriptor() {
  const uint64_t before = live();
  uint32_t p = new_port(), x = new_port();
  uint64_t src = guest_alloc(4096);
  Builder b;
  b.ool(reinterpret_cast<void*>(src), 4096, true);
  b.port(x, kMoveSend);
  b.ool(reinterpret_cast<void*>(src), 16, false, 7);  // type 7: none
  CHECK(b.send(p, kCopySend, true) == ipc::MACH_SEND_INVALID_DATA);
  CHECK(refs(x, 0) == 0);
  CHECK(vm::is_free(src, 4096));  // the first descriptor was processed: deallocated
  ipc::port_destruct(x, 0, 0);
  ipc::port_destruct(p, -1, 0);
  CHECK(live() == before);
  printf("unknown descriptor type: ok\n");
}

// A bad destination: nothing of the message is taken, nothing deallocated.
void bad_destination() {
  const uint64_t before = live();
  uint32_t x = new_port();
  uint64_t src = guest_alloc(4096);
  Builder b;
  b.port(x, kMoveSend);
  b.ool(reinterpret_cast<void*>(src), 4096, true);
  CHECK(b.send(0x7ffe03, kCopySend, true) == ipc::MACH_SEND_INVALID_DEST);
  CHECK(refs(x, 0) == 1);
  CHECK(!vm::is_free(src, 4096));
  vm::deallocate(src, 4096);
  ipc::port_destruct(x, -1, 0);
  CHECK(live() == before);
  printf("bad destination: ok\n");
}

// A body that ends before its descriptors do: invalid data after every descriptor's rights.
void short_message() {
  const uint64_t before = live();
  uint32_t p = new_port(), x = new_port();
  Builder b;
  b.port(x, kMoveSend);
  memcpy(b.buf + 24, &b.ndesc, 4);
  ipc::MsgArgs a{};
  a.options = 1;
  a.bits = kCopySend | kComplex;
  a.send_size = 28 + 4;  // the descriptor is cut off
  a.remote = p;
  a.buf = reinterpret_cast<uint64_t>(b.buf);
  trap::Ctx c{};
  CHECK(ipc::mach_msg(c, a) == ipc::MACH_SEND_INVALID_DATA);
  CHECK(refs(x, 0) == 0);
  ipc::port_destruct(x, 0, 0);
  ipc::port_destruct(p, -1, 0);
  CHECK(live() == before);
  printf("short message: ok\n");
}

void port_set() {
  const uint64_t before = live();
  uint32_t set = ipc::port_allocate(3), m[4];
  for (uint32_t& x : m) {
    x = new_port();
    CHECK(ipc::port_insert_member(x, set) == 0);
  }
  for (int i = 0; i < 100; ++i) {
    Builder b;
    b.body("set");
    CHECK(b.send(m[i % 4], kCopySend, false) == 0);
    uint8_t out[256];
    CHECK(receive(set, out, sizeof out) == 0);
    uint32_t local;
    memcpy(&local, out + 12, 4);
    CHECK(local == m[i % 4]);
  }
  for (uint32_t x : m) ipc::port_destruct(x, -1, 0);
  CHECK(ipc::port_mod_refs(set, 3, -1) == 0);  // MACH_PORT_RIGHT_PORT_SET
  CHECK(live() == before);
  printf("port set: ok\n");
}

// Threads that send and receive out-of-line messages on ports of their own at once: every
// message arrives whole, and the arena gets everything back.
void* sender_thread(void* arg) {
  const int seed = static_cast<int>(reinterpret_cast<intptr_t>(arg));
  uint32_t p = new_port();
  int bad = 0;
  for (int i = 0; i < 300; ++i) {
    const uint32_t size = 1024u << (i % 8);
    uint8_t* data = static_cast<uint8_t*>(malloc(size));
    memset(data, seed + i, size);
    Builder b;
    b.ool(data, size, false);
    if (b.send(p, kCopySend, true) != 0) ++bad;
    uint8_t out[256];
    if (receive(p, out, sizeof out) != 0) {
      ++bad;
    } else {
      uint64_t addr;
      uint32_t sz;
      memcpy(&addr, out + 28, 8);
      memcpy(&sz, out + 40, 4);
      if (sz != size || memcmp(reinterpret_cast<void*>(addr), data, size) != 0) ++bad;
      vm::deallocate(addr, sz);
    }
    free(data);
  }
  ipc::port_destruct(p, -1, 0);
  return reinterpret_cast<void*>(static_cast<intptr_t>(bad));
}

void threads() {
  const uint64_t before = live();
  pthread_t t[6];
  for (int i = 0; i < 6; ++i) pthread_create(&t[i], nullptr, sender_thread, reinterpret_cast<void*>(static_cast<intptr_t>(i * 16)));
  intptr_t bad = 0;
  for (pthread_t x : t) {
    void* r;
    pthread_join(x, &r);
    bad += reinterpret_cast<intptr_t>(r);
  }
  CHECK(bad == 0);
  CHECK(live() == before);
  printf("threads at once: %ld bad\n", static_cast<long>(bad));
}

// mk_timer: past the 256 timers the old list kept, armed, cancelled and armed again.
void timers() {
  const uint64_t before = live();
  constexpr int kTimers = 400;
  uint32_t t[kTimers];
  const uint64_t ms = commpage::frequency() / 1000, now = commpage::absolute_time();
  for (int i = 0; i < kTimers; ++i) t[i] = ipc::mk_timer_create();
  for (int i = 0; i < 300; ++i) CHECK(ipc::mk_timer_arm(t[i], now + (40 + i % 30) * ms) == 0);
  for (int i = 0; i < 50; ++i) {
    uint64_t was = 0;
    CHECK(ipc::mk_timer_cancel(t[i], &was) == 0 && was == now + (40 + i % 30) * ms);
  }
  for (int i = 50; i < 100; ++i) CHECK(ipc::mk_timer_arm(t[i], now + 10000 * ms) == 0);
  usleep(250000);
  int fired = 0, wrong = 0;
  uint8_t out[256];
  for (int i = 0; i < kTimers; ++i) {
    bool got = receive(t[i], out, sizeof out, 0) == 0;
    bool want = i >= 100 && i < 300;
    fired += got;
    wrong += got != want;
  }
  printf("timers: %d of 200 fired, %d wrong\n", fired, wrong);
  CHECK(fired == 200 && wrong == 0);
  for (int i = 0; i < kTimers; ++i) CHECK(ipc::mk_timer_destroy(t[i]) == 0);
  CHECK(live() == before);
}


// Port exhaustion fails soft: a task at its limits gets refusals (the rest of the system
// keeps working), and one that keeps asking is killed alone. Each case runs in a forked
// process as a task of its own, as a spawned guest process would.
void limits() {
  // Ports: refused at the per-task limit, then killed after asking on.
  const int t = ipc::task_create_for_spawn(201, ipc::current_task());
  CHECK(t >= 0);
  pid_t p = fork();
  if (p == 0) {
    ipc::become_task(t);
    int made = 0;
    while (ipc::port_allocate(1)) ++made;
    printf("limits: %d ports made before the first refusal, full %d\n", made, ipc::port_space_full());
    if (made != 16384 || !ipc::port_space_full()) _exit(2);
    for (int i = 0; i < 100000; ++i) ipc::port_allocate(1);
    _exit(3);  // should have been killed
  }
  int st = 0;
  waitpid(p, &st, 0);
  CHECK(WIFSIGNALED(st) && WTERMSIG(st) == SIGKILL);
  printf("limits: port hog %s\n", WIFSIGNALED(st) && WTERMSIG(st) == SIGKILL ? "killed alone" : "NOT killed");
  ipc::task_destroy(t);
  // The table is usable again: this task can make and free ports.
  uint32_t a = ipc::port_allocate(1);
  CHECK(a != 0);
  CHECK(ipc::port_destruct(a, 0, 0) == 0);

  // Names: dead names count against the name limit but make no ports.
  const int t2 = ipc::task_create_for_spawn(202, ipc::current_task());
  p = fork();
  if (p == 0) {
    ipc::become_task(t2);
    int n = 0;
    uint32_t last = 0;
    while (uint32_t name = ipc::port_allocate(4)) { last = name; ++n; }
    printf("limits: %d dead names before the first refusal\n", n);
    if (n < 60000 || !ipc::port_space_full()) _exit(2);
    // A freed name makes room for one more.
    if (ipc::port_deallocate(last) != 0) _exit(4);
    if (!ipc::port_allocate(4) || ipc::port_allocate(4)) _exit(5);
    _exit(0);
  }
  waitpid(p, &st, 0);
  CHECK(WIFEXITED(st) && WEXITSTATUS(st) == 0);
  if (!WIFEXITED(st) || WEXITSTATUS(st)) printf("limits: names child status %#x\n", st);
  ipc::task_destroy(t2);
}

}  // namespace

int main() {
  setvbuf(stdout, nullptr, _IONBF, 0);
  shm::init();
  ipc::init(100);
  proc::init_first(100);
  vm::reserve_all();
  inline_message();
  ool_message();
  carried_right();
  bad_right();
  bad_descriptor();
  bad_destination();
  short_message();
  port_set();
  threads();
  timers();
  limits();
  printf(g_failures ? "FAILED\n" : "done\n");
  return g_failures != 0;
}
