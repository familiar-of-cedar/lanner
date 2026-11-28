// What the generated round-trip tests (gen_test.cpp) are written against. Include after the SDK headers.
#pragma once
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <string>
#include <type_traits>
#include <vector>

#include "wire.h"

struct Pair {
    void *a;  // handed to the shim (goes through the socket and the proxy)
    void *b;  // handed to the test double directly
    size_t n;
};

struct Tc {
    uint64_t seed;
    void *self;
    void **shim_fn;
    void **mock_fn;
    const char *name;
    uint64_t (*settle_fn)();
    uint64_t (*local_hash_fn)();
    int failures = 0;
    std::string first_failure;
    std::vector<void *> allocs;

    ~Tc()
    {
        for (void *p : allocs)
            free(p);
    }
    void *shim(uint32_t mid) { return shim_fn[mid]; }
    void *mock(uint32_t mid) { return mock_fn[mid]; }

    uint64_t next()
    {
        uint64_t z = (seed += 0x9e3779b97f4a7c15ull);
        z = (z ^ (z >> 30)) * 0xbf58476d1ce4e5b9ull;
        z = (z ^ (z >> 27)) * 0x94d049bb133111ebull;
        return z ^ (z >> 31);
    }
    void *alloc(size_t n)
    {
        void *p = calloc(1, n + 16);
        allocs.push_back(p);
        return p;
    }
    void bytes(void *p, size_t n)
    {
        unsigned char *b = static_cast<unsigned char *>(p);
        for (size_t i = 0; i < n; i++)
            b[i] = static_cast<unsigned char>(next());
    }
    void fail(const char *what)
    {
        if (!failures++)
            first_failure = std::string(name) + ": " + what + " differs";
    }

    template <class V>
    void val(V &v)
    {
        if (std::is_same<V, bool>::value) {
            unsigned char b = next() & 1;
            memcpy(static_cast<void *>(&v), &b, 1);
        } else {
            bytes(static_cast<void *>(&v), sizeof v);
        }
    }
    // a parameter that sizes a buffer: small, sometimes zero, sometimes negative where it can be
    template <class V>
    void count(V &v)
    {
        uint64_t r = next();
        v = static_cast<V>(r % 49);
        if (std::is_signed<V>::value && r % 23 == 0)
            v = static_cast<V>(-1);
    }
    void *input(size_t n, bool nullable)
    {
        if (nullable && next() % 8 == 0)
            return nullptr;
        void *p = alloc(n);
        bytes(p, n);
        return p;
    }
    Pair pair(size_t n, bool nullable)
    {
        Pair q = {nullptr, nullptr, n};
        if (nullable && next() % 8 == 0)
            return q;
        if (n > lanner::kMaxBlock)
            n = 0;
        q.a = alloc(n);
        q.b = alloc(n);
        bytes(q.a, n);
        memcpy(q.b, q.a, n);
        return q;
    }
    template <class V>
    Pair pair_count()
    {
        Pair q = {nullptr, nullptr, sizeof(V)};
        if (next() % 8 == 0)
            return q;
        q.a = alloc(sizeof(V));
        q.b = alloc(sizeof(V));
        V v;
        count(v);
        memcpy(q.a, &v, sizeof v);
        memcpy(q.b, &v, sizeof v);
        return q;
    }
    const char *str()
    {
        uint64_t r = next();
        if (r % 8 == 0)
            return nullptr;
        size_t n = (r >> 8) % 40;
        char *s = static_cast<char *>(alloc(n + 1));
        for (size_t i = 0; i < n; i++)
            s[i] = static_cast<char>(1 + next() % 255);
        return s;
    }
    const char *strlist()
    {
        uint64_t r = next();
        if (r % 8 == 0)
            return nullptr;
        std::string all;
        for (uint64_t i = 0; i < (r >> 8) % 6; i++) {
            size_t n = 1 + next() % 30;
            for (size_t k = 0; k < n; k++)
                all.push_back(static_cast<char>('A' + next() % 50));
            all.push_back('\0');
        }
        all.push_back('\0');
        char *s = static_cast<char *>(alloc(all.size()));
        memcpy(s, all.data(), all.size());
        return s;
    }
    SteamParamStringArray_t *strarray()
    {
        uint64_t r = next();
        if (r % 8 == 0)
            return nullptr;
        auto *a = static_cast<SteamParamStringArray_t *>(alloc(sizeof(SteamParamStringArray_t)));
        int n = static_cast<int>((r >> 8) % 7);
        auto **v = static_cast<const char **>(alloc(sizeof(char *) * (n + 1)));
        for (int i = 0; i < n; i++)
            v[i] = str();
        a->m_ppStrings = v;
        a->m_nNumStrings = n;
        return a;
    }
    SteamNetworkingConfigValue_t *cfgvals(size_t n)
    {
        if (next() % 8 == 0)
            return nullptr;
        auto *v = static_cast<SteamNetworkingConfigValue_t *>(alloc(sizeof(SteamNetworkingConfigValue_t) * (n + 1)));
        for (size_t i = 0; i < n; i++) {
            val(v[i].m_eValue);
            switch (next() % 4) {
            case 0:
                v[i].m_eDataType = k_ESteamNetworkingConfig_Int32;
                val(v[i].m_val.m_int32);
                break;
            case 1:
                v[i].m_eDataType = k_ESteamNetworkingConfig_Int64;
                val(v[i].m_val.m_int64);
                break;
            case 2:
                v[i].m_eDataType = k_ESteamNetworkingConfig_Float;
                val(v[i].m_val.m_float);
                break;
            default:
                v[i].m_eDataType = k_ESteamNetworkingConfig_String;
                v[i].m_val.m_string = str();
            }
        }
        return v;
    }

    void same_bytes(const void *x, const void *y, size_t n, const char *what)
    {
        if (n && memcmp(x, y, n) != 0)
            fail(what);
    }
    void same(const Pair &q, const char *what)
    {
        if (q.a && q.n <= lanner::kMaxBlock)
            same_bytes(q.a, q.b, q.n, what);
    }
    void same_str(const char *x, const char *y)
    {
        if (!x != !y || (x && strcmp(x, y) != 0))
            fail("returned string");
    }
    void same_ptr(const void *x, const void *y, size_t n)
    {
        if (!x != !y || (x && memcmp(x, y, n) != 0))
            fail("returned object");
    }
    uint64_t settle() { return settle_fn(); }
    void same_call(uint64_t remote)
    {
        if (remote != local_hash_fn())
            fail("what the library was called with");
    }
};

struct RoundTrip {
    uint32_t mid;
    const char *name;
    void (*fn)(Tc &);
    const char *classes;
    bool oneway;
};
extern const RoundTrip g_roundtrips[];
extern const unsigned g_roundtrip_count;
