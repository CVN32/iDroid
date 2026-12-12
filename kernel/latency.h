// SPDX-License-Identifier: GPL-3.0-or-later

// A count of timed events with a power-of-two histogram of their durations, for the
// diagnostic counters of --log frames (kernel/gpu.cpp) and gpu-host's SIGUSR1 report.
// Header only and C++17, since gpu-host includes it too. Not thread safe: callers lock.
#pragma once
#include <cstdint>

namespace idroid {

struct LatencyStats {
  uint64_t count = 0, total_us = 0, max_us = 0;
  // hist[b]: durations below 2^b microseconds and at least 2^(b-1) (hist[0]: 0 us).
  uint32_t hist[40] = {};

  void add(uint64_t us) {
    ++count;
    total_us += us;
    if (us > max_us) max_us = us;
    int b = 0;
    while (b < 39 && (us >> b) != 0) ++b;
    ++hist[b];
  }
  // The duration that fraction p (0..1) of the events stayed under, as the power of two
  // that bounds its bucket (an upper bound, at most twice the true value).
  uint64_t percentile_us(double p) const {
    if (!count) return 0;
    const uint64_t want = static_cast<uint64_t>(p * static_cast<double>(count) + 0.999999);
    uint64_t seen = 0;
    for (int b = 0; b < 40; ++b) {
      seen += hist[b];
      if (seen >= want) {
        const uint64_t bound = b == 0 ? 0 : (uint64_t{1} << b);
        return bound < max_us ? bound : max_us;
      }
    }
    return max_us;
  }
  void clear() { *this = LatencyStats(); }
};

}  // namespace idroid
