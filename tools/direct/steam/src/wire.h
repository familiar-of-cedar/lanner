// Wire format shared by the shim (game side) and the proxy (Steam side). One request, one reply, both
// length-prefixed, native little-endian, no padding. Both ends are LP64 little-endian builds of the same SDK
// headers, so plain-data structs cross as their bytes (the generated layout check proves the layouts match).
#pragma once
#include <cstddef>
#include <cstdint>
#include <cstdlib>
#include <cstring>
#include <type_traits>
#include <vector>

namespace lanner {

constexpr uint32_t kWireVersion = 1;
constexpr uint32_t kNull = 0xFFFFFFFFu;
constexpr uint32_t kMaxBlock = 1u << 28;
constexpr uint32_t kMaxFrame = 3u << 28;
constexpr uint32_t kFlagOneway = 1;

enum Status : uint32_t { kOk = 0, kUnavailable = 1, kBadRequest = 2, kBadHandle = 3, kUnknownMethod = 4 };
enum CoreOp : uint32_t {
    kOpHello = 0xFFFF0001u,
    kOpInit = 0xFFFF0002u,
    kOpShutdown = 0xFFFF0003u,
    kOpPump = 0xFFFF0004u,
    kOpReceiveMessages = 0xFFFF0005u,
};
enum InitKind : uint32_t { kInitInternal = 0, kInitFlat = 1, kInitSafe = 2, kInitAnonymous = 3 };
enum HelloFlags : uint32_t { kHelloAnchor = 1 };
enum ReceiveKind : uint32_t { kRecvConnection = 0, kRecvPollGroup = 1, kRecvChannel = 2 };

struct ReqHeader {
    uint32_t len, method, flags;
};
struct RespHeader {
    uint32_t len, status;
};

template <class T>
struct Pod {
    alignas(T) unsigned char b[sizeof(T)];
    Pod() { memset(b, 0, sizeof b); }
    T &v() { return *reinterpret_cast<T *>(b); }
};

template <class T>
constexpr bool val_ok =
    std::is_trivially_copyable<T>::value && (!std::is_pointer<T>::value || std::is_same<T, void *>::value);

template <class T>
inline size_t cnt(T x)
{
    if (std::is_signed<T>::value && x < 0)
        return 0;
    return static_cast<uint64_t>(x) > kMaxBlock ? size_t(kMaxBlock) + 1 : static_cast<size_t>(x);
}
template <class T>
inline size_t cntp(const T *p)
{
    return p ? cnt(*p) : 0;
}
template <class T>
constexpr size_t esz(T *)
{
    return sizeof(T);
}
constexpr size_t esz(void *)
{
    return 1;
}
constexpr size_t esz(const void *)
{
    return 1;
}

class Writer {
public:
    explicit Writer(std::vector<uint8_t> *buf) : b(buf) {}
    std::vector<uint8_t> *b;
    bool bad = false;

    void raw(const void *p, size_t n)
    {
        if (n > kMaxBlock || b->size() + n > kMaxFrame) {
            bad = true;
            return;
        }
        if (n)
            b->insert(b->end(), static_cast<const uint8_t *>(p), static_cast<const uint8_t *>(p) + n);
    }
    void u32(uint32_t v) { raw(&v, 4); }
    void u64(uint64_t v) { raw(&v, 8); }
    // data the other side reads: absent, or its length and bytes
    void opt(const void *p, size_t n)
    {
        if (!p)
            return u32(kNull);
        if (n > kMaxBlock) {
            bad = true;
            return;
        }
        u32(static_cast<uint32_t>(n));
        raw(p, n);
    }
    // a buffer the other side only writes: absent, or its length
    void announce(const void *p, size_t n)
    {
        if (p && n > kMaxBlock)
            bad = true;
        u32(p ? static_cast<uint32_t>(n) : kNull);
    }
    void str(const char *s) { opt(s, s ? strlen(s) + 1 : 0); }
    // "a\0b\0\0": entries each ended by NUL, then one more NUL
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
};

class Reader {
public:
    Reader() : p(nullptr), e(nullptr) {}
    Reader(const uint8_t *begin, size_t n) : p(begin), e(begin + n) {}
    const uint8_t *p, *e;
    bool bad = false;

    bool take(size_t n)
    {
        if (bad || static_cast<size_t>(e - p) < n) {
            bad = true;
            return false;
        }
        return true;
    }
    void raw(void *dst, size_t n)
    {
        if (!take(n))
            return;
        if (n)
            memcpy(dst, p, n);
        p += n;
    }
    uint32_t u32()
    {
        uint32_t v = 0;
        raw(&v, 4);
        return v;
    }
    uint64_t u64()
    {
        uint64_t v = 0;
        raw(&v, 8);
        return v;
    }
    // the reply to opt()/announce(): copied into the caller's buffer, which must be the announced size
    void out(void *dst, size_t n)
    {
        uint32_t m = u32();
        if (bad || m == kNull)
            return;
        if (m != n || (!dst && n)) {
            bad = true;
            return;
        }
        raw(dst, n);
    }
    // a view of opt() data; *n receives the length
    const uint8_t *view(uint32_t *n)
    {
        uint32_t m = u32();
        *n = 0;
        if (bad || m == kNull)
            return nullptr;
        if (m > kMaxBlock || !take(m))
            return (bad = true), nullptr;
        const uint8_t *at = p;
        p += m;
        *n = m;
        return at;
    }
    const char *str()
    {
        uint32_t n;
        const uint8_t *s = view(&n);
        if (!s)
            return nullptr;
        if (n == 0 || s[n - 1] != 0)
            return (bad = true), nullptr;
        return reinterpret_cast<const char *>(s);
    }
    const char *strlist()
    {
        uint32_t n;
        const uint8_t *s = view(&n);
        if (!s)
            return nullptr;
        if (n == 0 || s[n - 1] != 0 || (n > 1 && s[n - 2] != 0))
            return (bad = true), nullptr;
        return reinterpret_cast<const char *>(s);
    }
    bool at_end() const { return !bad && p == e; }
};

}  // namespace lanner
