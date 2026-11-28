// Runtime the generated proxy handlers (gen_proxy.cpp) are written against.
#pragma once
#include <cstdint>
#include <vector>

#include "wire.h"

namespace lanner {

// Per-call memory for the arguments handed to Valve's library: aligned, zeroed, freed after the reply is written.
class Arena {
public:
    ~Arena()
    {
        for (void *p : blocks_)
            free(p);
    }
    void *get(size_t n)
    {
        void *p = nullptr;
        size_t rounded = (n + 15) & ~size_t(15);
        if (posix_memalign(&p, 16, rounded ? rounded : 16) != 0)
            abort();
        memset(p, 0, rounded ? rounded : 16);
        blocks_.push_back(p);
        return p;
    }

private:
    std::vector<void *> blocks_;
};

bool handle_known(void *p);
void handle_add(void *p);

struct Ctx {
    Ctx(const uint8_t *req, size_t n, std::vector<uint8_t> *reply) : r(req, n), w(reply) {}
    Reader r;
    Writer w;
    Arena a;
    uint32_t status = kOk;

    void fail(uint32_t s)
    {
        if (status == kOk)
            status = s;
    }
    bool bad()
    {
        if (r.bad || !r.at_end())
            fail(kBadRequest);
        return status != kOk;
    }
    // An interface pointer: only ones Valve's library returned to this proxy are accepted.
    void *handle()
    {
        void *p = reinterpret_cast<void *>(static_cast<uintptr_t>(r.u64()));
        if (!r.bad && !handle_known(p))
            fail(kBadHandle);
        return p;
    }
    void ret_handle(const void *p)
    {
        if (p)
            handle_add(const_cast<void *>(p));
        w.u64(static_cast<uint64_t>(reinterpret_cast<uintptr_t>(p)));
    }
    // Data sent by the game: NULL, or a copy of exactly `expect` bytes.
    void *in(size_t expect)
    {
        uint32_t n;
        const uint8_t *v = r.view(&n);
        if (!v)
            return nullptr;
        if (n != expect)
            return fail(kBadRequest), nullptr;
        void *p = a.get(n);
        if (n)
            memcpy(p, v, n);
        return p;
    }
    void *in_raw(size_t n)
    {
        if (!r.take(n))
            return nullptr;
        void *p = a.get(n);
        r.raw(p, n);
        return p;
    }
    // A buffer only Valve's library writes: NULL, or `expect` zeroed bytes.
    void *out(size_t expect)
    {
        uint32_t n = r.u32();
        if (r.bad || n == kNull)
            return nullptr;
        if (n != expect || expect > kMaxBlock)
            return fail(kBadRequest), nullptr;
        return a.get(expect);
    }
};

typedef void (*Handler)(Ctx &);
extern const Handler g_handlers[];
extern const char *const g_names[];
extern const unsigned char g_kinds[];
extern const uint32_t g_count;
extern const uint64_t g_protocol;
extern void *g_fn[];

}  // namespace lanner
