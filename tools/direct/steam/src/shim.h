// Runtime of the bionic/glibc libsteam_api.so shim: one unix-socket connection per calling thread.
#pragma once
#include <cstddef>
#include <cstdint>
#include <string>

#include "wire.h"

namespace lanner {

struct Conn;

class Call {
public:
    explicit Call(uint32_t method);
    Writer w;
    Reader r;
    // false: no proxy, the proxy went away, or it refused the call. The caller then returns zero.
    bool invoke();
    void oneway();
    void finish();
    const char *ret_str();
    // a path Steam returned (container view), as the Android process can open it
    const char *ret_path();
    void *ret_pod(size_t n);

private:
    Conn *c_;
    uint32_t method_;
};

void unsupported(uint32_t method);

// Answered in the game process, never sent to Steam (annotations.LOCAL_ANSWERS): logs the first call of each.
void local_answer(uint32_t method);

// Answered in the game process only while a switch is on (annotations.SWITCHED_LOCAL; docs/direct/input-2.md).
// true: the caller returns its local answer; the first such answer of each function is logged with the reason.
enum Switch { kSwitchInputNone = 0, kSwitches = 1 };
bool switched_local(int sw, uint32_t method, const char *why);

// Per-call-site caches (annotations.CACHED); see docs/direct/steam-3.md for why each is correct.
enum CacheSlot { kCacheIsSteamRunning = 0, kCacheHSteamPipe = 1, kCacheSlots = 2 };
struct CacheTicket {
    uint32_t epoch, generation;
};
bool cache_get(int slot, uint64_t *value);
CacheTicket cache_ticket();
void cache_put(int slot, uint64_t value, CacheTicket taken_before_the_call);

// Path translation (src/paths.h) for the functions annotations.PATH_* lists.
class GuestPath {
public:
    GuestPath(const char *android, uint32_t method);
    const char *get() const { return p_; }

private:
    std::string s_;
    const char *p_;
};
void path_out(char *buf, size_t cap, uint32_t method);
void logf(const char *fmt, ...) __attribute__((format(printf, 1, 2)));

extern const uint64_t g_protocol;
extern const uint32_t g_count;
extern const char *const g_names[];
extern const char *const g_local_why[];

}  // namespace lanner
