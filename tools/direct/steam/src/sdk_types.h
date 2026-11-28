// The two SDK types that cannot cross as their bytes because they hold pointers to strings.
// Include after the SDK headers.
#pragma once
#include "wire.h"

namespace lanner {

constexpr uint32_t kMaxStrings = 1u << 16;
constexpr uint32_t kMaxOptions = 1u << 12;

inline void put_strarray(Writer &w, const SteamParamStringArray_t *a)
{
    if (!a)
        return w.u32(kNull);
    size_t n = a->m_ppStrings ? cnt(a->m_nNumStrings) : 0;
    if (n > kMaxStrings) {
        w.bad = true;
        return;
    }
    w.u32(static_cast<uint32_t>(n));
    for (size_t i = 0; i < n; i++)
        w.str(a->m_ppStrings[i]);
}

template <class C>
SteamParamStringArray_t *get_strarray(C &c)
{
    uint32_t n = c.r.u32();
    if (c.r.bad || n == kNull)
        return nullptr;
    if (n > kMaxStrings)
        return c.fail(kBadRequest), nullptr;
    auto *a = static_cast<SteamParamStringArray_t *>(c.a.get(sizeof(SteamParamStringArray_t)));
    auto **v = static_cast<const char **>(c.a.get(sizeof(char *) * (n ? n : 1)));
    for (uint32_t i = 0; i < n; i++)
        v[i] = c.r.str();
    a->m_ppStrings = v;
    a->m_nNumStrings = static_cast<int32>(n);
    return a;
}

// Connection options: integers, floats and strings cross; a pointer-typed option (a callback function in the
// game) cannot, and fails the call on the game side.
inline void put_cfgvals(Writer &w, const SteamNetworkingConfigValue_t *p, size_t n)
{
    if (!p)
        return w.u32(kNull);
    if (n > kMaxOptions) {
        w.bad = true;
        return;
    }
    w.u32(static_cast<uint32_t>(n));
    for (size_t i = 0; i < n; i++) {
        w.u32(static_cast<uint32_t>(p[i].m_eValue));
        w.u32(static_cast<uint32_t>(p[i].m_eDataType));
        switch (p[i].m_eDataType) {
        case k_ESteamNetworkingConfig_Int32:
            w.raw(&p[i].m_val.m_int32, 4);
            break;
        case k_ESteamNetworkingConfig_Int64:
            w.raw(&p[i].m_val.m_int64, 8);
            break;
        case k_ESteamNetworkingConfig_Float:
            w.raw(&p[i].m_val.m_float, 4);
            break;
        case k_ESteamNetworkingConfig_String:
            w.str(p[i].m_val.m_string);
            break;
        default:
            w.bad = true;
        }
    }
}

template <class C>
SteamNetworkingConfigValue_t *get_cfgvals(C &c, size_t expect)
{
    uint32_t n = c.r.u32();
    if (c.r.bad || n == kNull)
        return nullptr;
    if (n != expect || n > kMaxOptions)
        return c.fail(kBadRequest), nullptr;
    auto *v = static_cast<SteamNetworkingConfigValue_t *>(c.a.get(sizeof(SteamNetworkingConfigValue_t) * (n ? n : 1)));
    for (uint32_t i = 0; i < n && !c.r.bad; i++) {
        v[i].m_eValue = static_cast<ESteamNetworkingConfigValue>(c.r.u32());
        uint32_t type = c.r.u32();
        v[i].m_eDataType = static_cast<ESteamNetworkingConfigDataType>(type);
        switch (type) {
        case k_ESteamNetworkingConfig_Int32:
            c.r.raw(&v[i].m_val.m_int32, 4);
            break;
        case k_ESteamNetworkingConfig_Int64:
            c.r.raw(&v[i].m_val.m_int64, 8);
            break;
        case k_ESteamNetworkingConfig_Float:
            c.r.raw(&v[i].m_val.m_float, 4);
            break;
        case k_ESteamNetworkingConfig_String:
            v[i].m_val.m_string = c.r.str();
            break;
        default:
            return c.fail(kBadRequest), nullptr;
        }
    }
    return v;
}

}  // namespace lanner
