// SPDX-License-Identifier: GPL-3.0-or-later

#include "netstate.h"

#include <cstring>
#include <new>

#include "log.h"
#include "shm.h"

namespace idroid::netstate {
namespace {

// The state, in the shared arena. `generation` counts changes: a process with NECP clients
// waits on it (kernel/bsd_net.cpp).
struct Shared {
  shm::Lock lock;
  std::atomic<uint32_t> generation{0};
  Report report{};
};
Shared* g_shared = nullptr;
bool g_ignore = false;  // --no-network-link; set before the first fork

const char* transport_name(int32_t t) {
  switch (t) {
    case kWifi: return "Wi-Fi";
    case kCellular: return "cellular";
    case kEthernet: return "Ethernet";
    case kOther: return "other";
    default: return "none";
  }
}

bool same(const Report& a, const Report& b) {
  return a.connected == b.connected && a.transport == b.transport && a.metered == b.metered &&
         a.validated == b.validated;
}

}  // namespace

void init() {
  g_shared = new (shm::alloc(sizeof(Shared))) Shared();
}

void ignore_reports() { g_ignore = true; }

void report(const Report& in) {
  if (g_ignore || !g_shared) return;
  Report r{};
  r.connected = in.connected ? 1 : 0;
  r.transport = r.connected && in.transport >= kNone && in.transport <= kOther ? in.transport : kNone;
  if (r.transport == kNone) r.connected = 0;
  r.metered = in.metered ? 1 : 0;
  r.validated = in.validated ? 1 : 0;
  uint32_t now;
  {
    shm::Hold hold(g_shared->lock);
    const uint32_t gen = g_shared->generation.load(std::memory_order_relaxed);
    if (gen != 0 && same(g_shared->report, r)) return;
    g_shared->report = r;
    now = gen + 1;
    if (now == 0) now = 1;  // 0 means "no report yet"
    g_shared->generation.store(now, std::memory_order_release);
  }
  shm::futex_wake_all(&g_shared->generation);
  logf("ikernel: network: %s%s%s", r.connected ? transport_name(r.transport) : "no connection",
       r.connected && r.metered ? ", metered" : "", r.connected && !r.validated ? ", not validated" : "");
}

uint32_t current(Report* out) {
  if (g_ignore || !g_shared) return 0;
  shm::Hold hold(g_shared->lock);
  const uint32_t gen = g_shared->generation.load(std::memory_order_relaxed);
  if (gen) *out = g_shared->report;
  return gen;
}

void wait_change(uint32_t seen, int64_t timeout_ns) {
  // Ignored reports never move the generation: a waiter waits for good.
  if (!g_shared) return;
  if (g_shared->generation.load(std::memory_order_acquire) != seen) return;
  shm::wait(&g_shared->generation, seen, timeout_ns);
}

}  // namespace idroid::netstate
