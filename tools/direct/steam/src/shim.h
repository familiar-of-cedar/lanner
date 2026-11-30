// Runtime of the bionic/glibc libsteam_api.so shim: one unix-socket connection per calling thread.
#pragma once
#include <cstdint>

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
    void *ret_pod(size_t n);

private:
    Conn *c_;
    uint32_t method_;
};

void unsupported(uint32_t method);
void logf(const char *fmt, ...) __attribute__((format(printf, 1, 2)));

extern const uint64_t g_protocol;
extern const uint32_t g_count;
extern const char *const g_names[];

}  // namespace lanner
