// SPDX-License-Identifier: GPL-3.0-or-later

// The phone's network connection, as Android has it. Android's ConnectivityManager says
// which network carries the app's traffic (Wi-Fi, cellular, Ethernet, or none) and the
// host link (hostlink.h) brings it here. What iOS asks of the network (Network.framework's
// NECP path results, kernel/bsd_net.cpp) answers from it: no connection is no path, a
// cellular one is an expensive path over pdp_ip0, Wi-Fi is en0. Every guest process reads
// the same state, as the phone has one connection.
#pragma once
#include <cstdint>

namespace idroid::netstate {

// The network that carries the app's traffic.
enum Transport : int32_t { kNone = 0, kWifi = 1, kCellular = 2, kEthernet = 3, kOther = 4 };

// A report, as the host link carries it (after its magic).
struct Report {
  int32_t connected;  // 1: a network with Internet access is up
  int32_t transport;  // Transport
  int32_t metered;    // 1: Android counts its data (a phone's hotspot, cellular)
  int32_t validated;  // 1: Android reached the Internet over it (no captive portal)
  int32_t reserved[5];
};
static_assert(sizeof(Report) == 36);

// The state every process shares: made once, before the first fork.
void init();

// A new report (the host link's thread). Reports that change nothing are dropped.
void report(const Report& r);

// The last report and its generation (1 on the first report); 0 before any, or when
// --no-network-link turned the host's reports off.
uint32_t current(Report* out);

// Waits until the generation is no longer `seen` (or `timeout_ns` passes, -1: no limit).
void wait_change(uint32_t seen, int64_t timeout_ns);

// --no-network-link: iOS sees the network as before this link (a path wherever the host
// has an IPv4 route), whatever the host reports.
void ignore_reports();

}  // namespace idroid::netstate
