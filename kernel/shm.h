// SPDX-License-Identifier: GPL-3.0-or-later

// Kernel memory shared by every guest process: one memfd mapped by the first ikernel
// process before anything else and inherited by fork at the same address, so pointers
// into it are valid in every process. Holds the IPC tables, messages and the process
// table. Locks and futexes in it are process-shared.
#pragma once
#include <cstddef>
#include <cstdint>

#include <atomic>

namespace idroid::shm {

// Maps the arena (call once, in the first process).
void init();

// Allocation from the arena (zeroed). Thread- and process-safe.
void* alloc(size_t size);
void free(void* p);
// Zeroes [p, p+len) of arena memory, giving whole pages back to the system.
void zero(void* p, size_t len);
template <typename T>
T* make(size_t count = 1) { return static_cast<T*>(alloc(sizeof(T) * count)); }

// A futex lock that works across processes (shared, not private, futexes). The word
// holds the owner's thread id: if a process dies holding the lock (SIGKILL from launchd,
// a crash inside the kernel), a locker that has waited a while finds the owner gone and
// takes it. (Not Linux's robust futex list: Android's seccomp filter for app processes
// rejects set_robust_list.)
class Lock {
 public:
  void lock();
  // Takes the lock only if it is free right now.
  bool try_lock();
  void unlock();

  std::atomic<uint32_t> s_{0};
};

struct Hold {
  explicit Hold(Lock& l) : l_(l) { l_.lock(); }
  ~Hold() { l_.unlock(); }
  Hold(const Hold&) = delete;
  Hold& operator=(const Hold&) = delete;
  Lock& l_;
};

// How long a lock is waited for and held (--log locks). Kept in the arena beside the lock it
// counts, so every process adds to the same numbers; times in counter ticks (tick_rate() a
// second). Nothing is counted unless set_stats(true) was called before the guest started.
struct LockStats {
  std::atomic<uint64_t> taken{0};      // acquisitions
  std::atomic<uint64_t> contended{0};  // of them, ones that found the lock taken
  std::atomic<uint64_t> wait{0}, wait_max{0};
  std::atomic<uint64_t> hold{0}, hold_max{0};
  // Moves the counts out (and zeroes them): one reader a period.
  struct Snapshot { uint64_t taken, contended, wait, wait_max, hold, hold_max; };
  Snapshot take();
};
void set_stats(bool on);
bool stats_on();
uint64_t ticks();
uint64_t tick_rate();
// lock()/unlock() that count into `st` when stats are on. lock_counted returns the tick at
// which the lock was taken, for unlock_counted's hold time.
uint64_t lock_counted(Lock& l, LockStats& st);
void unlock_counted(Lock& l, LockStats& st, uint64_t taken_at);
void note_max(std::atomic<uint64_t>& max, uint64_t v);

// The arena's use, for diagnosis: its bump pointer, the bytes handed out and not yet freed
// (and their highest point), and how many blocks wait on each free list. Walks the free
// lists under their locks: not for a hot path. arena_lock_stats counts all of the arena's
// locks together (one per size class, one for large blocks).
struct ArenaStats {
  uint64_t bump, live, peak, allocs, frees;
  uint32_t free_class[16];
  uint32_t free_large;
  uint64_t free_large_bytes;
};
void arena_stats(ArenaStats* out);
LockStats& arena_lock_stats();

// Shared futex helpers.
void wake_all(std::atomic<uint32_t>* word);
// Wakes waiters on *word without modifying *word (for unlock-before-wake after incrementing under lock).
void futex_wake_one(std::atomic<uint32_t>* word);
void futex_wake_all(std::atomic<uint32_t>* word);
// Waits while *word == expect; timeout_ns < 0: forever. Returns false on timeout.
bool wait(std::atomic<uint32_t>* word, uint32_t expect, int64_t timeout_ns);

}  // namespace idroid::shm
