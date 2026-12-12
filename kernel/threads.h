// SPDX-License-Identifier: GPL-3.0-or-later

// Guest threads: pthreads (bsdthread_create/terminate) and the workqueue
// (workq_kernreturn), each a host thread running guest code natively.
#pragma once
#include <cstdint>
#include <ucontext.h>

#include "trap.h"

namespace idroid::threads {

struct GuestRegs {
  uint64_t x[8];
  uint64_t sp, pc, x18;
};

// Values from bsdthread_register.
struct Registration {
  uint64_t thread_start, wqthread, pthread_size;
  uint32_t tsd_offset;
  uint32_t mach_thread_self_offset;  // the kernel stores the thread port in this TSD slot
};
extern Registration g_reg;

// Starts a host thread that enters guest code with these registers.
void spawn(const GuestRegs& r, uint32_t thread_port);

trap::Sys bsdthread_create(trap::Ctx& c, const uint64_t* a);
trap::Sys bsdthread_terminate(trap::Ctx& c, const uint64_t* a);
trap::Sys workq_kernreturn(trap::Ctx& c, const uint64_t* a);

// In a new process (fork) or after exec: forget the workqueue and workers of
// the old image (their host threads are gone).
void reset_after_fork();
// exec: other guest threads of the process end.
void kill_others();

// The workqueue kqueue has deliverable events: make sure a worker will collect them.
void kevent_request(bool manager);
// A workloop has events or a thread request: make sure a thread will serve it.
void workloop_request(uint64_t id, int32_t qos);

// Workqueue threads run at a Linux nice value that follows the QoS of the request they
// serve. qos_init (first process, before any fork) reads this process's nice value and
// how far RLIMIT_NICE lets a thread lower it again; with `enable` false, or when a thread
// could not return to the base value after being lowered, every thread keeps the base.
void qos_init(bool enable);
// The nice value for QoS class `qos` (1 maintenance .. 6 user interactive; 0 or anything
// else is default) for a process whose threads start at `base` and may go no lower than
// `floor`. Never below floor, never above 19.
int nice_for_qos(uint32_t qos, int base, int floor);

}  // namespace idroid::threads
