// TEST DOUBLE of Valve's libsteam_api.so: the hand-written part (init, shutdown, manual dispatch, received
// messages). Used only by the test suite; never built into the app, the shim or the proxy.
//
// Controlled by the test through the environment of the proxy that loads it:
//   LANNER_MOCK_NO_STEAM=1   init answers k_ESteamAPIInitResult_NoSteamClient, like Valve's library without Steam
//   LANNER_MOCK_TRACE=FILE   after each call: "<previous call hash> <last call hash>"
//   LANNER_MOCK_EVENTS=FILE  appended: init / shutdown
//   LANNER_MOCK_PATH=PATH    path-returning functions return PATH (tests of the shim's path translation)
//   LANNER_MOCK_SHUTDOWN_STALL_MS=N   SteamAPI_Shutdown takes N ms (a Steam that does not let go)
//   LANNER_MOCK_ANSWERS=F=N,F=N   those functions return the number N (mock.h, scripted)
//   LANNER_MOCK_CONTROL=FILE read and removed at each callback frame: "post ID SEED SIZE", "postbytes ID HEX",
//                            "sleep MS", "crash"
#define STEAM_API_EXPORTS
#include "steam/steam_api.h"
#include "steam/steam_gameserver.h"
#include "steam/steam_api_flat.h"

#include <cctype>
#include <cstdio>
#include <cstring>
#include <deque>
#include <map>
#include <mutex>
#include <string>
#include <utility>
#include <vector>

#include <fcntl.h>
#include <unistd.h>

#include "mock.h"

#define MOCK_EXPORT extern "C" __attribute__((visibility("default")))

namespace mock {

namespace {
struct Msg {
    int id = 0;
    std::vector<uint8_t> data;
};
struct Result {
    int id = 0;
    bool failed = false;
    std::vector<uint8_t> data;
};
std::mutex g_mu;
std::deque<Msg> g_queue;
Msg g_current;
std::map<uint64_t, Result> g_results;
std::deque<uint64_t> g_result_order;
uint64_t g_prev = 0, g_last = 0;
int g_trace = -2;
long g_released = 0;
thread_local std::string t_str;
thread_local std::vector<uint8_t> t_pod;

void event(const char *what)
{
    const char *path = getenv("LANNER_MOCK_EVENTS");
    if (!path)
        return;
    FILE *f = fopen(path, "a");
    if (f) {
        fprintf(f, "%s\n", what);
        fclose(f);
    }
}
}  // namespace

void record(uint64_t call_hash)
{
    std::lock_guard<std::mutex> lk(g_mu);
    g_prev = g_last;
    g_last = call_hash;
    if (g_trace == -2) {
        const char *path = getenv("LANNER_MOCK_TRACE");
        g_trace = path ? open(path, O_WRONLY | O_CREAT | O_CLOEXEC, 0600) : -1;
    }
    if (g_trace >= 0) {
        char line[40];
        int n = snprintf(line, sizeof line, "%016llx %016llx\n", static_cast<unsigned long long>(g_prev),
                         static_cast<unsigned long long>(g_last));
        if (pwrite(g_trace, line, static_cast<size_t>(n), 0) < 0) {
        }
    }
}

const char *H::cstr()
{
    if (next() % 8 == 0)
        return nullptr;
    size_t n = next() % 48;
    t_str.clear();
    for (size_t i = 0; i < n; i++)
        t_str.push_back(static_cast<char>(' ' + next() % 95));
    return t_str.c_str();
}

void *H::podptr(size_t n)
{
    if (next() % 4 == 0)
        return nullptr;
    t_pod.resize(n);
    fill(t_pod.data(), n);
    return t_pod.data();
}

void path_fill(char *buf, size_t cap)
{
    const char *path = getenv("LANNER_MOCK_PATH");
    if (!path || !buf || cap == 0)
        return;
    snprintf(buf, cap, "%s", path);
}

const char *path_ret(H &h)
{
    const char *path = getenv("LANNER_MOCK_PATH");
    return path ? path : h.cstr();
}

bool scripted(const char *name, long long *value)
{
    static const std::map<std::string, long long> *answers = [] {
        auto *m = new std::map<std::string, long long>;
        const char *env = getenv("LANNER_MOCK_ANSWERS");
        std::string text = env ? env : "";
        for (size_t at = 0; at < text.size();) {
            size_t end = text.find(',', at);
            if (end == std::string::npos)
                end = text.size();
            size_t eq = text.find('=', at);
            if (eq != std::string::npos && eq < end)
                (*m)[text.substr(at, eq - at)] = atoll(text.c_str() + eq + 1);
            at = end + 1;
        }
        return m;
    }();
    if (answers->empty())
        return false;
    auto it = answers->find(name);
    if (it == answers->end())
        return false;
    *value = it->second;
    return true;
}

void complete(uint64_t call, int callback_id, size_t size, H &h)
{
    Result r;
    r.id = callback_id;
    r.data.resize(size);
    h.fill(r.data.data(), size);
    r.failed = h.next() & 1;
    SteamAPICallCompleted_t done;
    memset(&done, 0, sizeof done);
    done.m_hAsyncCall = call;
    done.m_iCallback = callback_id;
    done.m_cubParam = static_cast<uint32>(size);
    Msg m;
    m.id = SteamAPICallCompleted_t::k_iCallback;
    m.data.assign(reinterpret_cast<uint8_t *>(&done), reinterpret_cast<uint8_t *>(&done) + sizeof done);
    std::lock_guard<std::mutex> lk(g_mu);
    if (!g_results.count(call))
        g_result_order.push_back(call);
    g_results[call] = std::move(r);
    g_queue.push_back(std::move(m));
    while (g_queue.size() > 256)
        g_queue.pop_front();
    while (g_result_order.size() > 1024) {
        g_results.erase(g_result_order.front());
        g_result_order.pop_front();
    }
}

static void control()
{
    const char *path = getenv("LANNER_MOCK_CONTROL");
    if (!path)
        return;
    FILE *f = fopen(path, "r");
    if (!f)
        return;
    std::string line;
    std::vector<std::string> lines;
    for (int c; (c = fgetc(f)) != EOF;) {  // lines of any length ("postbytes" carries a whole struct as hex)
        line += static_cast<char>(c);
        if (c == '\n') {
            lines.push_back(line);
            line.clear();
        }
    }
    if (!line.empty())
        lines.push_back(line);
    fclose(f);
    unlink(path);
    for (const std::string &l : lines) {
        int id;
        unsigned long long seed;
        unsigned size, ms;
        if (sscanf(l.c_str(), "post %d %llu %u", &id, &seed, &size) == 3) {
            Msg m;
            m.id = id;
            m.data.resize(size);
            H h("post");
            h.in(&seed, sizeof seed);
            h.fill(m.data.data(), size);
            std::lock_guard<std::mutex> lk(g_mu);
            g_queue.push_back(std::move(m));
        } else if (l.compare(0, 10, "postbytes ") == 0) {
            // exact bytes, as Valve's library lays the callback out (the managed packing tests build them)
            Msg m;
            m.id = atoi(l.c_str() + 10);
            const char *hex = strchr(l.c_str() + 10, ' ');
            for (; hex && hex[1] && hex[2] && isxdigit(static_cast<unsigned char>(hex[1])) &&
                   isxdigit(static_cast<unsigned char>(hex[2]));
                 hex += 2) {
                unsigned v;
                sscanf(hex + 1, "%2x", &v);
                m.data.push_back(static_cast<uint8_t>(v));
            }
            std::lock_guard<std::mutex> lk(g_mu);
            g_queue.push_back(std::move(m));
        } else if (sscanf(l.c_str(), "sleep %u", &ms) == 1) {
            usleep(ms * 1000);
        } else if (l.compare(0, 5, "crash") == 0) {
            abort();
        }
    }
}

}  // namespace mock

// ---- the layout-faithful ISteamClient (LANNER_MOCK_CLIENT_LAYOUT=1) ------------------------------------------
// The method order of the real ISteamClient, per version. 021 and 023 are checked against the SDK headers by
// tests/ifaces_check.py (it reads the lists below); 017 is the layout the library's SteamClient() has: INFERRED from the
// three "Missing interface adapter" pairs of lab 7 (UGC at slot 26, AppList at 27, Video at 35), which it reproduces.
namespace mock {
namespace {
const char *const k_head[] = {"CreateSteamPipe", "BReleaseSteamPipe", "ConnectToGlobalUser", "CreateLocalUser", "ReleaseUser",
                              "GetISteamUser", "GetISteamGameServer", "SetLocalIPBinding", "GetISteamFriends",
                              "GetISteamUtils", "GetISteamMatchmaking", "GetISteamMatchmakingServers",
                              "GetISteamGenericInterface", "GetISteamUserStats", "GetISteamGameServerStats",
                              "GetISteamApps", "GetISteamNetworking", "GetISteamRemoteStorage", "GetISteamScreenshots"};
const char *const k_tail017[] = {"RunFrame", "GetIPCCallCount", "SetWarningMessageHook", "BShutdownIfAllPipesClosed",
                                 "GetISteamHTTP", "DEPRECATED_GetISteamUnifiedMessages", "GetISteamController",
                                 "GetISteamUGC", "GetISteamAppList", "GetISteamMusic", "GetISteamMusicRemote",
                                 "GetISteamHTMLSurface", "DEPRECATED_Set_SteamAPI_CPostAPIResultInProcess",
                                 "DEPRECATED_Remove_SteamAPI_CPostAPIResultInProcess",
                                 "Set_SteamAPI_CCheckCallbackRegisteredInProcess", "GetISteamInventory", "GetISteamVideo",
                                 "GetISteamParentalSettings"};
const char *const k_tail021[] = {"GetISteamGameSearch", "RunFrame", "GetIPCCallCount", "SetWarningMessageHook",
                                 "BShutdownIfAllPipesClosed", "GetISteamHTTP", "GetISteamController", "GetISteamUGC",
                                 "GetISteamMusic", "GetISteamMusicRemote", "GetISteamHTMLSurface",
                                 "DEPRECATED_Set_SteamAPI_CPostAPIResultInProcess",
                                 "DEPRECATED_Remove_SteamAPI_CPostAPIResultInProcess",
                                 "Set_SteamAPI_CCheckCallbackRegisteredInProcess", "GetISteamInventory", "GetISteamVideo",
                                 "GetISteamParentalSettings", "GetISteamInput", "GetISteamParties", "GetISteamRemotePlay",
                                 "DestroyAllInterfaces"};
const char *const k_tail023[] = {"RunFrame", "GetIPCCallCount", "SetWarningMessageHook", "BShutdownIfAllPipesClosed",
                                 "GetISteamHTTP", "GetISteamController", "GetISteamUGC", "GetISteamMusic",
                                 "GetISteamHTMLSurface", "DEPRECATED_Set_SteamAPI_CPostAPIResultInProcess",
                                 "DEPRECATED_Remove_SteamAPI_CPostAPIResultInProcess",
                                 "Set_SteamAPI_CCheckCallbackRegisteredInProcess", "GetISteamInventory", "GetISteamVideo",
                                 "GetISteamParentalSettings", "GetISteamInput", "GetISteamParties", "GetISteamRemotePlay",
                                 "DestroyAllInterfaces"};

constexpr int kVersions = 3, kSlots = 48;
const int k_numbers[kVersions] = {17, 21, 23};
char g_tags[kVersions][kSlots];
void *g_vt[kVersions][kSlots];
void *g_obj[kVersions];  // each object is a pointer to its vtable
std::vector<std::string> g_names[kVersions];

template <int V, int N>
void *slot_fn(void *, long, long, const char *)
{
    return &g_tags[V][N];
}

template <int V, int... N>
void fill_vtable(std::integer_sequence<int, N...>)
{
    ((g_vt[V][N] = reinterpret_cast<void *>(&slot_fn<V, N>)), ...);
}

void build_layouts()
{
    static std::once_flag once;
    std::call_once(once, [] {
        auto names = [](int v, const char *const *tail, size_t n) {
            for (const char *h : k_head)
                g_names[v].push_back(h);
            for (size_t i = 0; i < n; i++)
                g_names[v].push_back(tail[i]);
        };
        names(0, k_tail017, sizeof k_tail017 / sizeof *k_tail017);
        names(1, k_tail021, sizeof k_tail021 / sizeof *k_tail021);
        names(2, k_tail023, sizeof k_tail023 / sizeof *k_tail023);
        fill_vtable<0>(std::make_integer_sequence<int, kSlots>());
        fill_vtable<1>(std::make_integer_sequence<int, kSlots>());
        fill_vtable<2>(std::make_integer_sequence<int, kSlots>());
        for (int v = 0; v < kVersions; v++)
            g_obj[v] = g_vt[v];
    });
}

int version_index(const char *version)
{
    if (!version || strncmp(version, "SteamClient", 11) != 0)
        return -1;
    int n = atoi(version + 11);
    for (int v = 0; v < kVersions; v++)
        if (k_numbers[v] == n)
            return v;
    return -1;
}
}  // namespace

void *client_create(const char *version)
{
    if (!getenv("LANNER_MOCK_CLIENT_LAYOUT") || !version || strncmp(version, "SteamClient", 11) != 0)
        return nullptr;
    build_layouts();
    event((std::string("client-create ") + version).c_str());
    int v = version_index(version);
    return v < 0 ? nullptr : static_cast<void *>(&g_obj[v]);
}

// The library's own SteamClient(): created by SteamAPI_Init with "SteamClient017" (lab 7, read from the real library).
void *client_default()
{
    if (!getenv("LANNER_MOCK_CLIENT_LAYOUT"))
        return nullptr;
    build_layouts();
    return &g_obj[0];
}

bool client_get(const char *method, void *self, void **out)
{
    if (!getenv("LANNER_MOCK_CLIENT_LAYOUT"))
        return false;
    build_layouts();
    int obj = -1;
    for (int v = 0; v < kVersions; v++)
        if (self == &g_obj[v])
            obj = v;
    if (obj < 0)
        return false;
    int slot = -1;
    for (size_t i = 0; i < g_names[2].size(); i++)
        if (g_names[2][i] == method)
            slot = static_cast<int>(i);
    if (slot < 0)
        return false;
    auto fn = reinterpret_cast<void *(*)(void *, long, long, const char *)>((*static_cast<void ***>(self))[slot]);
    void *tag = fn(self, 0, 0, "");
    int landed = static_cast<int>(static_cast<char *>(tag) - &g_tags[obj][0]);
    const std::string &ran = landed >= 0 && landed < static_cast<int>(g_names[obj].size()) ? g_names[obj][landed] : "?";
    event(("client-get SteamClient" + std::to_string(k_numbers[obj]) + " " + method + " landed " + ran +
           (ran == method ? " ok" : " WRONG")).c_str());
    *out = tag;
    return true;
}
}  // namespace mock

using namespace mock;

MOCK_EXPORT unsigned long long MockSteam_LastHash()
{
    std::lock_guard<std::mutex> lk(g_mu);
    return g_last;
}

MOCK_EXPORT long MockSteam_ReleasedMessages()
{
    std::lock_guard<std::mutex> lk(g_mu);
    return g_released;
}

static ESteamAPIInitResult mock_init(const char *kind, const char *versions, SteamErrMsg *msg)
{
    H h(kind);
    h.strlist(versions);
    if (getenv("LANNER_MOCK_NO_STEAM")) {
        if (msg)
            snprintf(*msg, sizeof *msg, "mock: no Steam client is running");
        return k_ESteamAPIInitResult_NoSteamClient;
    }
    if (msg)
        snprintf(*msg, sizeof *msg, "mock-ok:%016llx", static_cast<unsigned long long>(h.h));
    event("init");
    return k_ESteamAPIInitResult_OK;
}

S_API ESteamAPIInitResult S_CALLTYPE SteamInternal_SteamAPI_Init(const char *pszInternalCheckInterfaceVersions,
                                                                 SteamErrMsg *pOutErrMsg)
{
    return mock_init("internal", pszInternalCheckInterfaceVersions, pOutErrMsg);
}
S_API ESteamAPIInitResult S_CALLTYPE SteamAPI_InitFlat(SteamErrMsg *pOutErrMsg)
{
    return mock_init("flat", nullptr, pOutErrMsg);
}
S_API bool S_CALLTYPE SteamAPI_InitSafe()
{
    return mock_init("safe", nullptr, nullptr) == k_ESteamAPIInitResult_OK;
}
MOCK_EXPORT bool SteamAPI_InitAnonymousUser()
{
    return mock_init("anonymous", nullptr, nullptr) == k_ESteamAPIInitResult_OK;
}
S_API void S_CALLTYPE SteamAPI_Shutdown()
{
    event("shutdown");
    if (const char *stall = getenv("LANNER_MOCK_SHUTDOWN_STALL_MS"))
        usleep(static_cast<useconds_t>(atol(stall)) * 1000);
    std::lock_guard<std::mutex> lk(g_mu);
    g_queue.clear();
    g_results.clear();
}

S_API void S_CALLTYPE SteamAPI_ManualDispatch_Init() {}
S_API void S_CALLTYPE SteamAPI_ManualDispatch_RunFrame(HSteamPipe) { control(); }
S_API bool S_CALLTYPE SteamAPI_ManualDispatch_GetNextCallback(HSteamPipe, CallbackMsg_t *pCallbackMsg)
{
    std::lock_guard<std::mutex> lk(g_mu);
    if (g_queue.empty())
        return false;
    g_current = std::move(g_queue.front());
    g_queue.pop_front();
    pCallbackMsg->m_hSteamUser = 1;
    pCallbackMsg->m_iCallback = g_current.id;
    pCallbackMsg->m_pubParam = g_current.data.data();
    pCallbackMsg->m_cubParam = static_cast<int>(g_current.data.size());
    return true;
}
S_API void S_CALLTYPE SteamAPI_ManualDispatch_FreeLastCallback(HSteamPipe)
{
    std::lock_guard<std::mutex> lk(g_mu);
    g_current = Msg();
}
S_API bool S_CALLTYPE SteamAPI_ManualDispatch_GetAPICallResult(HSteamPipe, SteamAPICall_t hSteamAPICall,
                                                               void *pCallback, int cubCallback,
                                                               int iCallbackExpected, bool *pbFailed)
{
    std::lock_guard<std::mutex> lk(g_mu);
    auto it = g_results.find(hSteamAPICall);
    if (it == g_results.end() || it->second.id != iCallbackExpected)
        return false;
    memcpy(pCallback, it->second.data.data(), std::min(static_cast<size_t>(cubCallback), it->second.data.size()));
    *pbFailed = it->second.failed;
    g_results.erase(it);
    return true;
}

static void mock_release(SteamNetworkingMessage_t *m)
{
    free(m->m_pData);
    free(m);
    std::lock_guard<std::mutex> lk(g_mu);
    g_released++;
}

static int mock_receive(const char *what, const void *self, uint64_t source, SteamNetworkingMessage_t **out, int max)
{
    H h(what);
    h.ptr(self);
    h.in(&source, sizeof source);
    int n = static_cast<int>(source % 5);
    if (n > max)
        n = max;
    for (int i = 0; i < n; i++) {
        auto *m = static_cast<SteamNetworkingMessage_t *>(malloc(sizeof(SteamNetworkingMessage_t)));
        h.fill(static_cast<void *>(m), sizeof *m);
        size_t size = 1 + h.next() % 300;
        m->m_pData = malloc(size);
        h.fill(m->m_pData, size);
        m->m_cbSize = static_cast<int>(size);
        m->m_pfnFreeData = nullptr;
        m->m_pfnRelease = mock_release;
        out[i] = m;
    }
    return n;
}

S_API int SteamAPI_ISteamNetworkingSockets_ReceiveMessagesOnConnection(ISteamNetworkingSockets *self,
                                                                       HSteamNetConnection hConn,
                                                                       SteamNetworkingMessage_t **ppOutMessages,
                                                                       int nMaxMessages)
{
    return mock_receive("connection", self, hConn, ppOutMessages, nMaxMessages);
}
S_API int SteamAPI_ISteamNetworkingSockets_ReceiveMessagesOnPollGroup(ISteamNetworkingSockets *self,
                                                                      HSteamNetPollGroup hPollGroup,
                                                                      SteamNetworkingMessage_t **ppOutMessages,
                                                                      int nMaxMessages)
{
    return mock_receive("pollgroup", self, hPollGroup, ppOutMessages, nMaxMessages);
}
S_API int SteamAPI_ISteamNetworkingMessages_ReceiveMessagesOnChannel(ISteamNetworkingMessages *self, int nLocalChannel,
                                                                     SteamNetworkingMessage_t **ppOutMessages,
                                                                     int nMaxMessages)
{
    return mock_receive("channel", self, static_cast<uint64_t>(static_cast<int64_t>(nLocalChannel)), ppOutMessages,
                        nMaxMessages);
}
S_API void SteamAPI_SteamNetworkingMessage_t_Release(SteamNetworkingMessage_t *self)
{
    self->m_pfnRelease(self);
}
