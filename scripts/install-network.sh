#!/bin/sh
# SPDX-License-Identifier: GPL-3.0-or-later

# Puts the network daemon (guest/network, built by scripts/build-network.sh) into the root on
# the device, /usr/libexec/idroid-netd (IDROID_TARGET as for scripts/device.sh). Its launchd
# job is `fwprep job`'s, which scripts/prepare-data.sh runs.
set -e
cd "$(dirname "$0")/.."
. scripts/device.sh
B=build/guest-network/idroid-netd
if [ ! -f "$B" ]; then
  echo "no network daemon: scripts/build-network.sh has not run" >&2
  exit 0
fi
dsh "mkdir -p $D/root/usr/libexec"
dput "$B" "$D/root/usr/libexec/idroid-netd"
