#!/bin/sh
# SPDX-License-Identifier: GPL-3.0-or-later

# Puts the location daemon (guest/location, built by scripts/build-location.sh) into
# the root on the device, /usr/libexec/idroid-locationd (IDROID_TARGET as for
# scripts/device.sh). Its launchd job is `fwprep job`'s, which scripts/prepare-data.sh runs.
set -e
cd "$(dirname "$0")/.."
. scripts/device.sh
B=build/guest-location/idroid-locationd
if [ ! -f "$B" ]; then
  echo "no location daemon: scripts/build-location.sh has not run" >&2
  exit 0
fi
dsh "mkdir -p $D/root/usr/libexec"
dput "$B" "$D/root/usr/libexec/idroid-locationd"
