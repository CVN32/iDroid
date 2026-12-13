// SPDX-License-Identifier: GPL-3.0-or-later

// The phone's network connection as iOS's network configuration has it. iOS's sockets go out
// through Android's network, but iOS's own configuration daemon (configd) learns of a
// connection only from the daemons that bring one up: wifid with IPConfiguration on a Wi-Fi
// chip, CommCenter on a modem, neither of which there is here. Without a connection there,
// iOS has no primary service (State:/Network/Global/IPv4), and what reads its reachability
// from that (SCNetworkReachability, the network information it publishes) says there is no
// Internet, whatever Network.framework's paths say.
//
// This daemon is that one connection's source: it reads the network ikernel has from the
// app (sysctl net.idroid.network, kernel/bsd_net.cpp: en0 for Wi-Fi or Ethernet, pdp_ip0 for
// cellular, with the network's address, gateway and DNS servers) and keeps it in configd's
// store as one service, as IPConfiguration would after a DHCP lease. configd's IPMonitor
// then makes it the primary service and publishes the rest.
#include <CoreFoundation/CoreFoundation.h>
#include <arpa/inet.h>
#include <dlfcn.h>
#include <errno.h>
#include <os/log.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>
#include <sys/sysctl.h>
#include <unistd.h>

// kernel/bsd_net.cpp's network_info. Addresses in network byte order, 0: none.
struct NetworkInfo {
  uint32_t generation;  // changes with the network; 0 while the app has not said
  int32_t up;
  int32_t transport;    // 1 Wi-Fi, 2 cellular, 3 Ethernet, 4 other
  int32_t expensive;
  char ifname[8];
  uint32_t address, mask, router, dns[2];
};
_Static_assert(sizeof(struct NetworkInfo) == 44, "net.idroid.network's layout");

// SystemConfiguration's store (SCDynamicStore.h; the iOS SDK leaves these out of its headers).
typedef const struct __SCDynamicStore* StoreRef;
static StoreRef (*store_create)(CFAllocatorRef, CFStringRef, void*, void*);
static Boolean (*store_set_multiple)(StoreRef, CFDictionaryRef, CFArrayRef, CFArrayRef);

// The one service: a fixed id, so that a restart replaces what the last one wrote.
#define SERVICE "7D1C1D0A-1D20-4E7B-9C5A-69447264FA11"
static os_log_t g_log;

static CFStringRef str(const char* s) {
  return CFStringCreateWithCString(NULL, s, kCFStringEncodingUTF8);
}

static CFStringRef ip(uint32_t a) {
  char b[INET_ADDRSTRLEN];
  inet_ntop(AF_INET, &a, b, sizeof b);
  return str(b);
}

static CFArrayRef one(CFStringRef v) {
  const void* values[1] = {v};
  CFArrayRef a = CFArrayCreate(NULL, values, 1, &kCFTypeArrayCallBacks);
  CFRelease(v);
  return a;
}

// Sets d[key] to `value`, which it takes.
static void put(CFMutableDictionaryRef d, const char* key, CFTypeRef value) {
  CFStringRef k = str(key);
  CFDictionarySetValue(d, k, value);
  CFRelease(k);
  CFRelease(value);
}

static CFMutableDictionaryRef dict(void) {
  return CFDictionaryCreateMutable(NULL, 0, &kCFTypeDictionaryKeyCallBacks, &kCFTypeDictionaryValueCallBacks);
}

static CFStringRef key(const char* fmt, const char* arg) {
  char b[160];
  snprintf(b, sizeof b, fmt, arg);
  return str(b);
}

static void add(CFMutableArrayRef a, CFStringRef v) {
  CFArrayAppendValue(a, v);
  CFRelease(v);
}

// What the store should hold for `n`; the keys it should not hold go into `remove`.
static CFDictionaryRef wanted(const struct NetworkInfo* n, CFMutableArrayRef remove) {
  CFMutableDictionaryRef set = dict();
  static const char* const kInterfaces[] = {"en0", "pdp_ip0"};
  const int up = n->up && n->address;
  for (int i = 0; i < 2; ++i) {
    const int current = up && !strcmp(n->ifname, kInterfaces[i]);
    // Link: whether the interface's link is up, as the kernel event monitor puts it. en0 is
    // always there (kernel/bsd_net.cpp lists it), pdp_ip0 only while it carries traffic.
    CFStringRef link_key = key("State:/Network/Interface/%s/Link", kInterfaces[i]);
    if (current || i == 0) {
      CFMutableDictionaryRef link = dict();
      put(link, "Active", CFRetain(current ? kCFBooleanTrue : kCFBooleanFalse));
      CFDictionarySetValue(set, link_key, link);
      CFRelease(link);
    } else {
      CFArrayAppendValue(remove, link_key);
    }
    CFRelease(link_key);
    CFStringRef v4 = key("State:/Network/Interface/%s/IPv4", kInterfaces[i]);
    if (current) {
      CFMutableDictionaryRef addr = dict();
      put(addr, "Addresses", one(ip(n->address)));
      put(addr, "SubnetMasks", one(ip(n->mask)));
      CFDictionarySetValue(set, v4, addr);
      CFRelease(addr);
    } else {
      CFArrayAppendValue(remove, v4);
    }
    CFRelease(v4);
  }
  CFStringRef service_v4 = str("State:/Network/Service/" SERVICE "/IPv4");
  CFStringRef service_dns = str("State:/Network/Service/" SERVICE "/DNS");
  if (up) {
    CFMutableDictionaryRef v4 = dict();
    put(v4, "Addresses", one(ip(n->address)));
    put(v4, "SubnetMasks", one(ip(n->mask)));
    put(v4, "InterfaceName", str(n->ifname));
    // A point-to-point link (cellular) has no gateway of its own: its peer is the way out.
    put(v4, "Router", ip(n->router ? n->router : n->address));
    CFDictionarySetValue(set, service_v4, v4);
    CFRelease(v4);
    if (n->dns[0]) {
      CFMutableArrayRef servers = CFArrayCreateMutable(NULL, 0, &kCFTypeArrayCallBacks);
      for (int i = 0; i < 2; ++i)
        if (n->dns[i]) add(servers, ip(n->dns[i]));
      CFMutableDictionaryRef dns = dict();
      put(dns, "ServerAddresses", servers);
      CFDictionarySetValue(set, service_dns, dns);
      CFRelease(dns);
    } else {
      CFArrayAppendValue(remove, service_dns);
    }
  } else {
    CFArrayAppendValue(remove, service_v4);
    CFArrayAppendValue(remove, service_dns);
  }
  CFRelease(service_v4);
  CFRelease(service_dns);
  return set;
}

static int same(const struct NetworkInfo* a, const struct NetworkInfo* b) {
  return a->up == b->up && !strcmp(a->ifname, b->ifname) && a->address == b->address && a->mask == b->mask &&
         a->router == b->router && a->dns[0] == b->dns[0] && a->dns[1] == b->dns[1];
}

int main(void) {
  g_log = os_log_create("dev.idroid.netd", "network");
  void* sc = dlopen("/System/Library/Frameworks/SystemConfiguration.framework/SystemConfiguration", RTLD_NOW);
  store_create = sc ? (StoreRef (*)(CFAllocatorRef, CFStringRef, void*, void*))dlsym(sc, "SCDynamicStoreCreate") : NULL;
  store_set_multiple =
      sc ? (Boolean (*)(StoreRef, CFDictionaryRef, CFArrayRef, CFArrayRef))dlsym(sc, "SCDynamicStoreSetMultiple") : NULL;
  if (!store_create || !store_set_multiple) {
    os_log_error(g_log, "no SystemConfiguration store functions");
    return 1;
  }
  StoreRef store = NULL;
  struct NetworkInfo last;
  memset(&last, 0, sizeof last);
  int published = 0, rounds = 0;
  uint32_t seen = 0;
  int first = 1;
  for (;;) {
    struct NetworkInfo n;
    size_t len = sizeof n;
    // After the first answer, the call waits for the network to change (or 10 seconds).
    if (sysctlbyname("net.idroid.network", &n, &len, first ? NULL : &seen, first ? 0 : sizeof seen) || len != sizeof n) {
      os_log_error(g_log, "net.idroid.network: %{darwin.errno}d", errno);
      sleep(10);
      continue;
    }
    first = 0;
    seen = n.generation;
    n.ifname[sizeof n.ifname - 1] = 0;
    // Again now and then, as configd keeps its store only for as long as it runs.
    if (published && same(&n, &last) && ++rounds < 6) continue;
    rounds = 0;
    if (!store) store = store_create(NULL, CFSTR("idroid-netd"), NULL, NULL);
    if (!store) {
      os_log_error(g_log, "no SystemConfiguration store yet");
      sleep(2);
      first = 1;
      continue;
    }
    CFMutableArrayRef remove = CFArrayCreateMutable(NULL, 0, &kCFTypeArrayCallBacks);
    CFDictionaryRef set = wanted(&n, remove);
    Boolean ok = store_set_multiple(store, set, remove, NULL);
    CFRelease(set);
    CFRelease(remove);
    if (!ok) {
      // configd went away with the session: a new one next time.
      os_log_error(g_log, "the store refused the network");
      CFRelease(store);
      store = NULL;
      published = 0;
      sleep(2);
      first = 1;
      continue;
    }
    if (!published || !same(&n, &last)) {
      char a[INET_ADDRSTRLEN] = "";
      inet_ntop(AF_INET, &n.address, a, sizeof a);
      os_log(g_log, "network: %{public}s %{public}s %{public}s", n.up && n.address ? "up" : "down", n.ifname, a);
    }
    last = n;
    published = 1;
  }
}
