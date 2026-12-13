#!/bin/sh
# SPDX-License-Identifier: GPL-3.0-or-later

# Builds the network daemon (guest/network, arm64e, iOS SDK) into build/guest-network/idroid-netd,
# ad hoc signed with its entitlements. The app puts it into the root's /usr/libexec at every
# boot (GuestFiles); scripts/install-network.sh does from a computer.
set -e
cd "$(dirname "$0")/.."
O=build/guest-network
mkdir -p "$O"
xcrun -sdk iphoneos clang -arch arm64e -miphoneos-version-min=27.0 -O1 -g -Wall \
  -framework CoreFoundation guest/network/idroid-netd.c -o "$O/idroid-netd"
rm -rf "$O/idroid-netd.dSYM"
codesign -f -s - --entitlements guest/network/entitlements.plist "$O/idroid-netd" 2>/dev/null
ls -l "$O/idroid-netd"
