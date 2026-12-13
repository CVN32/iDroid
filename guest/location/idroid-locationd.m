// SPDX-License-Identifier: GPL-3.0-or-later

// The phone's location for iOS: what Android's location services find goes to locationd, so
// that apps get it through Core Location as on an iPhone, behind iOS's own authorization.
//
// The app (app/src/.../LocationLink.java) listens while it is on the screen. This daemon opens
// /dev/idroid-location, which ikernel connects to the app's socket (open_location in
// kernel/bsd.cpp, for this program alone), and reads a record for each fix: the layout below,
// little-endian. It writes lines back that the app keeps in files/location.log.
//
// How a fix gets to locationd: the phone has no GNSS chip iOS can drive, so the fix goes in
// the way Xcode's location simulation puts one in, through CoreLocation's
// CLSimulationManager (its methods are the ones Xcode's tools are seen to call). locationd
// then gives it to every client as the device's location. CLLocation's sourceInformation
// says such a location is simulated by software: an app that checks it can refuse it.
#import <CoreLocation/CoreLocation.h>
#import <Foundation/Foundation.h>
#include <dispatch/dispatch.h>
#include <errno.h>
#include <math.h>
#include <pthread.h>
#include <time.h>
#include <fcntl.h>
#include <signal.h>
#include <stdarg.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>
#include <unistd.h>

static const char kDevice[] = "/dev/idroid-location";

// One fix, as the app sends it (LocationLink.RECORD). Accuracies, course and speed are
// negative where Android has none, as CLLocation takes them.
enum { kRecordSize = 80, kMagic = 0x434c4449 /* "IDLC" */, kHasAltitude = 1 };
struct Record {
  uint32_t magic, flags;
  double latitude, longitude, altitude;  // degrees, degrees, metres above mean sea level
  double horizontal, vertical;           // accuracies, metres
  double course, courseAccuracy;         // degrees from true north
  double speed;                          // metres a second
  int64_t timeMs;                        // the fix's time, ms since 1970 (UTC)
};
_Static_assert(sizeof(struct Record) == kRecordSize, "record layout");

// CLSimulationManager is CoreLocation's, not in the SDK's headers.
@protocol IDSimulation <NSObject>
- (void)stopLocationSimulation;
- (void)clearSimulatedLocations;
- (void)appendSimulatedLocation:(CLLocation*)location;
- (void)flush;
- (void)startLocationSimulation;
@end

// A status line to the app (and to the system log).
static void say(int fd, const char* format, ...) __attribute__((format(printf, 2, 3)));
static void say(int fd, const char* format, ...) {
  char line[256];
  va_list ap;
  va_start(ap, format);
  int n = vsnprintf(line, sizeof line - 1, format, ap);
  va_end(ap);
  if (n < 0) return;
  if (n > (int)sizeof line - 2) n = sizeof line - 2;
  NSLog(@"%s", line);
  line[n++] = '\n';
  if (fd >= 0) (void)write(fd, line, (size_t)n);
}

static bool readWhole(int fd, void* buffer, size_t size) {
  uint8_t* p = buffer;
  while (size) {
    ssize_t n = read(fd, p, size);
    if (n < 0 && errno == EINTR) continue;
    if (n <= 0) return false;
    p += n;
    size -= (size_t)n;
  }
  return true;
}

static CLLocation* locationOf(const struct Record* r) {
  CLLocationCoordinate2D where = CLLocationCoordinate2DMake(r->latitude, r->longitude);
  if (!CLLocationCoordinate2DIsValid(where) || !(r->horizontal >= 0)) return nil;
  NSDate* when = [NSDate dateWithTimeIntervalSince1970:r->timeMs / 1000.0];
  bool altitude = r->flags & kHasAltitude;
  return [[CLLocation alloc] initWithCoordinate:where
                                       altitude:altitude ? r->altitude : 0
                             horizontalAccuracy:r->horizontal
                               verticalAccuracy:altitude ? r->vertical : -1
                                         course:r->course
                                 courseAccuracy:r->courseAccuracy
                                          speed:r->speed
                                  speedAccuracy:-1
                                      timestamp:when];
}

// locationd's location from now on: the one fix, held until the next. On the main thread.
static void deliver(id<IDSimulation> sim, CLLocation* location) {
  [sim stopLocationSimulation];
  [sim clearSimulatedLocations];
  [sim appendSimulatedLocation:location];
  [sim flush];
  [sim startLocationSimulation];
}

static id<IDSimulation> gSim;  // made and used on the main thread

// The newest fix not yet handed to locationd; the main thread takes it (older ones are dropped:
// locationd wants where the phone is now).
static pthread_mutex_t gLock = PTHREAD_MUTEX_INITIALIZER;
static CLLocation* gPending;  // guarded by gLock
static int gStatusFd = -1;    // the connection, for the main thread's lines; guarded by gLock

static void sayMain(const char* format, ...) __attribute__((format(printf, 1, 2)));
static void sayMain(const char* format, ...) {
  char line[200];
  va_list ap;
  va_start(ap, format);
  vsnprintf(line, sizeof line, format, ap);
  va_end(ap);
  pthread_mutex_lock(&gLock);  // held while writing: the reading thread closes the fd after it
  say(gStatusFd, "%s", line);
  pthread_mutex_unlock(&gLock);
}

static unsigned long gDelivered;  // main thread
static time_t gReported;          // main thread

static void takePending(void) {
  pthread_mutex_lock(&gLock);
  CLLocation* location = gPending;
  gPending = nil;
  pthread_mutex_unlock(&gLock);
  if (!location) return;
  @try {
    deliver(gSim, location);
  } @catch (NSException* e) {
    sayMain("locationd refused the fix: %s", e.reason.UTF8String ?: "?");
    return;
  }
  // Where, to a tenth of a degree (about 10 km): enough to tell a real place from 0,0.
  time_t now = time(NULL);
  if (gDelivered++ == 0 || now - gReported >= 60) {
    gReported = now;
    sayMain("%s fix %lu to locationd: near %.1f, %.1f, accuracy %.0f m, %.0f s old",
            gDelivered == 1 ? "first" : "latest", gDelivered, round(location.coordinate.latitude * 10) / 10,
            round(location.coordinate.longitude * 10) / 10, location.horizontalAccuracy,
            -location.timestamp.timeIntervalSinceNow);
  }
}

// One connection to the app: its fixes until it goes. On the reading thread.
static void serve(int fd) {
  pthread_mutex_lock(&gLock);
  gStatusFd = fd;
  pthread_mutex_unlock(&gLock);
  say(fd, "connected; Location Services %s", [CLLocationManager locationServicesEnabled] ? "on" : "off");
  struct Record r;
  unsigned long received = 0;
  while (readWhole(fd, &r, sizeof r)) {
    if (r.magic != kMagic) {
      say(fd, "bad record (magic %08x): connection dropped", r.magic);
      break;
    }
    @autoreleasepool {
      CLLocation* location = locationOf(&r);
      if (!location) {
        say(fd, "record %lu has no usable position: skipped", received);
        continue;
      }
      received++;
      pthread_mutex_lock(&gLock);
      bool waiting = gPending != nil;
      gPending = location;
      pthread_mutex_unlock(&gLock);
      if (!waiting) dispatch_async(dispatch_get_main_queue(), ^{ takePending(); });
    }
  }
  pthread_mutex_lock(&gLock);
  gStatusFd = -1;
  pthread_mutex_unlock(&gLock);
  NSLog(@"connection ended after %lu fixes", received);
}

static void* connections(void* unused) {
  (void)unused;
  for (;;) {
    int fd = open(kDevice, O_RDWR | O_CLOEXEC);
    if (fd < 0) {  // the app is not on the screen
      sleep(3);
      continue;
    }
    if (gSim)
      serve(fd);
    else {
      say(fd, "CoreLocation has no usable CLSimulationManager: no location for iOS");
      char c;
      while (read(fd, &c, 1) > 0) { }
    }
    close(fd);
    sleep(1);
  }
  return NULL;
}

int main(void) {
  signal(SIGPIPE, SIG_IGN);
  @autoreleasepool {
    Class simulation = NSClassFromString(@"CLSimulationManager");
    SEL needed[] = {@selector(stopLocationSimulation), @selector(clearSimulatedLocations),
                    @selector(appendSimulatedLocation:), @selector(flush), @selector(startLocationSimulation)};
    bool usable = simulation != Nil;
    for (size_t i = 0; usable && i < sizeof needed / sizeof *needed; i++)
      usable = [simulation instancesRespondToSelector:needed[i]];
    gSim = usable ? (id<IDSimulation>)[[simulation alloc] init] : nil;
    NSLog(@"CLSimulationManager %s", gSim ? "ready" : "missing");
  }
  // launchd keeps this daemon alive: one that cannot work waits rather than coming back every
  // ten seconds, and tells the app why each time it is there to hear it.
  pthread_t reader;
  if (pthread_create(&reader, NULL, connections, NULL) != 0) {
    NSLog(@"cannot start the reading thread");
    return 1;
  }
  CFRunLoopRun();
  return 0;
}
