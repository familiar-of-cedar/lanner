// TEST DOUBLE of Valve's libsteam_api.so. Used only by the test suite (tests/run.sh); never built into the app,
// the shim or the proxy. Every function hashes exactly what it was called with and derives its outputs from that
// hash, so "the call arrived unchanged and its results came back unchanged" is one comparison against a direct
// in-process call.
#pragma once
#include <cstdint>
#include <cstring>
#include <string>
#include <type_traits>
#include <vector>

#include "wire.h"

namespace mock {

void record(uint64_t call_hash);

// LANNER_MOCK_CLIENT_LAYOUT=1: the test double's ISteamClient objects have the vtable layout of the real Steam client's
// SteamClient017 / 021 / 023, and the library's flat SteamAPI_ISteamClient_GetISteam* functions are thunks through the
// 023 slot of the method, as Valve's are. Which method each flat call really ran is written to LANNER_MOCK_EVENTS
// ("client-get <object version> <method wanted> landed <method run> ok|WRONG"). Off, all four return nullptr/false
// and the generated hash-based answers apply.
void *client_create(const char *version);
void *client_default();
bool client_get(const char *method, void *self, void **out);

struct H {
    uint64_t h = 1469598103934665603ull;
    uint64_t stream = 0;
    bool sealed = false;

    explicit H(const char *name) { str(name); }
    ~H() { seal(); }

    void in(const void *p, size_t n)
    {
        const unsigned char *b = static_cast<const unsigned char *>(p);
        for (size_t i = 0; i < n; i++)
            h = (h ^ b[i]) * 1099511628211ull;
        h = (h ^ 0xff) * 1099511628211ull;
    }
    void flag(bool x)
    {
        unsigned char b = x ? 1 : 0;
        in(&b, 1);
    }
    void ptr(const void *p)
    {
        uint64_t v = reinterpret_cast<uintptr_t>(p);
        in(&v, sizeof v);
    }
    void opt(const void *p, size_t n)
    {
        flag(p != nullptr);
        if (p) {
            in(&n, sizeof n);
            in(p, n);
        }
    }
    void str(const char *s) { opt(s, s ? strlen(s) : 0); }
    void strlist(const char *s)
    {
        size_t n = 0;
        if (s) {
            while (s[n])
                n += strlen(s + n) + 1;
            n++;
        }
        opt(s, n);
    }

    void seal()
    {
        if (sealed)
            return;
        sealed = true;
        stream = h;
        record(h);
    }
    uint64_t next()
    {
        seal();
        uint64_t z = (stream += 0x9e3779b97f4a7c15ull);
        z = (z ^ (z >> 30)) * 0xbf58476d1ce4e5b9ull;
        z = (z ^ (z >> 27)) * 0x94d049bb133111ebull;
        return z ^ (z >> 31);
    }
    void fill(void *p, size_t n)
    {
        seal();
        if (!p)
            return;
        unsigned char *b = static_cast<unsigned char *>(p);
        for (size_t i = 0; i < n; i++)
            b[i] = static_cast<unsigned char>(next());
    }
    template <class R>
    R ret()
    {
        lanner::Pod<R> v;
        fill(v.b, sizeof v.b);
        return v.v();
    }
    // Interface pointers are fixed numbers, the same in every process that loads the double.
    void *handle() { return reinterpret_cast<void *>(static_cast<uintptr_t>(0x5ea7000000ull + ((next() & 0xfff) << 4))); }
    const char *cstr();
    void *podptr(size_t n);
};

template <>
inline bool H::ret<bool>()
{
    return next() & 1;
}

// Paths. With LANNER_MOCK_PATH set in the proxy's environment the double "returns" that path from every function
// that fills a buffer with one or returns one (annotations.PATH_OUT/PATH_RET); unset, the random bytes of the other
// functions. The test then checks what the Android side gets after translation.
void path_fill(char *buf, size_t cap);
const char *path_ret(H &h);

// LANNER_MOCK_ANSWERS="Function=number,Function=number": those functions return that number instead of the hash-derived
// value (numbers, bools and enums only; everything else about the call is unchanged). For tests that run a real caller
// against the double and need a fixed world, e.g. "Steam is running, no Steam Input controller" (tests/pad_engine.sh).
bool scripted(const char *name, long long *value);
template <class T>
void script(const char *name, T &v)
{
    if constexpr (std::is_arithmetic<T>::value || std::is_enum<T>::value) {
        long long s;
        if (scripted(name, &s))
            v = static_cast<T>(s);
    }
}

// A call result that the next callback frame announces (SteamAPICallCompleted_t) and hands out.
void complete(uint64_t call, int callback_id, size_t size, H &h);

template <class A>
void hash_strarray(H &h, const A *a)
{
    h.flag(a != nullptr);
    if (!a)
        return;
    size_t n = a->m_ppStrings ? lanner::cnt(a->m_nNumStrings) : 0;
    h.in(&n, sizeof n);
    for (size_t i = 0; i < n; i++)
        h.str(a->m_ppStrings[i]);
}

template <class V>
void hash_cfgvals(H &h, const V *v, size_t n)
{
    h.flag(v != nullptr);
    if (!v)
        return;
    h.in(&n, sizeof n);
    for (size_t i = 0; i < n; i++) {
        h.in(&v[i].m_eValue, sizeof v[i].m_eValue);
        h.in(&v[i].m_eDataType, sizeof v[i].m_eDataType);
        switch (static_cast<int>(v[i].m_eDataType)) {
        case 1:
            h.in(&v[i].m_val.m_int32, 4);
            break;
        case 2:
            h.in(&v[i].m_val.m_int64, 8);
            break;
        case 3:
            h.in(&v[i].m_val.m_float, 4);
            break;
        case 4:
            h.str(v[i].m_val.m_string);
            break;
        }
    }
}

}  // namespace mock
