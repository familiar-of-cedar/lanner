// lanner-steam-proxy: the process Steam sees as the game. It loads Valve's libsteam_api.so, listens on a private
// unix socket and executes, against the real Steam client, the calls the game process sends through the shim.
// It answers nothing itself: every result is what Valve's library returned.
//
//   lanner-steam-proxy --socket PATH --lib /path/to/libsteam_api.so [--wait-ms N]
//
// It exits when the game's anchor connection closes (after SteamAPI_Shutdown if the game did not call it), so
// Steam sees the game end; with status 3 if no game connected within --wait-ms (default 120000, counted from
// start, whatever else connects meanwhile), 2 if the library could not be loaded, 1 if it cannot listen. Whatever
// Steam is doing, it is gone LANNER_STEAM_SHUTDOWN_GRACE_MS (default 10000) after it decided to exit.
// Run it through lanner-steam-run, which reaps it and ties it to the engine process (docs/direct/steam-3.md).
#include "steam/steam_api.h"
#include "steam/steam_gameserver.h"
#include "steam/steam_api_flat.h"

#include <atomic>
#include <cstdlib>
#include <memory>
#include <cerrno>
#include <csignal>
#include <cstdarg>
#include <cstdio>
#include <map>
#include <mutex>
#include <shared_mutex>
#include <string>
#include <thread>
#include <time.h>
#include <unordered_set>

#include <dlfcn.h>
#include <fcntl.h>
#include <poll.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/un.h>
#include <unistd.h>

#include "proxy.h"

namespace lanner {

namespace {

std::shared_mutex g_handles_mu;
std::unordered_set<void *> g_handles;

std::mutex g_core_mu;  // init, shutdown and the callback pump: one at a time
bool g_inited = false;
std::atomic<int> g_anchors{0};
std::atomic<bool> g_had_anchor{false};
std::string g_socket, g_lib;
uint32_t g_resolved = 0, g_missing = 0;
int g_wake[2] = {-1, -1};
std::atomic<uint32_t> *g_census = nullptr;  // LANNER_STEAM_CENSUS=1: calls per method, for the lab
std::map<int, uint32_t> g_callback_census;  // the same for callbacks Steam posted, by number; g_core_mu

typedef ESteamAPIInitResult (*init_internal_fn)(const char *, SteamErrMsg *);
typedef ESteamAPIInitResult (*init_flat_fn)(SteamErrMsg *);
typedef bool (*bool_fn)();
typedef void (*void_fn)();
typedef void (*pipe_fn)(HSteamPipe);
typedef bool (*next_fn)(HSteamPipe, CallbackMsg_t *);
typedef bool (*result_fn)(HSteamPipe, SteamAPICall_t, void *, int, int, bool *);

struct Core {
    init_internal_fn init_internal;
    init_flat_fn init_flat;
    bool_fn init_safe, init_anonymous;
    void_fn shutdown, manual_init;
    pipe_fn run_frame, free_last;
    next_fn next;
    result_fn result;
} g_core;

void say(const char *fmt, ...)
{
    char line[2048];
    va_list ap;
    va_start(ap, fmt);
    vsnprintf(line, sizeof line, fmt, ap);
    va_end(ap);
    fprintf(stderr, "lanner-steam-proxy: %s\n", line);
    fflush(stderr);
}

bool send_all(int fd, const uint8_t *p, size_t n)
{
    while (n) {
        ssize_t k = send(fd, p, n, MSG_NOSIGNAL);
        if (k < 0 && errno == EINTR)
            continue;
        if (k <= 0)
            return false;
        p += k;
        n -= static_cast<size_t>(k);
    }
    return true;
}

bool recv_all(int fd, uint8_t *p, size_t n)
{
    while (n) {
        ssize_t k = recv(fd, p, n, 0);
        if (k < 0 && errno == EINTR)
            continue;
        if (k <= 0)
            return false;
        p += k;
        n -= static_cast<size_t>(k);
    }
    return true;
}

int method_index(const char *name)
{
    for (uint32_t i = 0; i < g_count; i++)
        if (strcmp(g_names[i], name) == 0)
            return static_cast<int>(i);
    return -1;
}

void shutdown_steam_locked()
{
    if (g_inited && g_core.shutdown) {
        g_core.shutdown();
        say("SteamAPI_Shutdown done");
    }
    g_inited = false;
    std::unique_lock<std::shared_mutex> lk(g_handles_mu);
    g_handles.clear();
}

int64_t now_ms()
{
    struct timespec t;
    clock_gettime(CLOCK_MONOTONIC, &t);
    return t.tv_sec * 1000LL + t.tv_nsec / 1000000;
}

[[noreturn]] void finish(int code, const char *why)
{
    // Steam's shutdown, or a library call another thread is stuck in (the lock below), must not keep this process,
    // which Steam counts as the running game, alive: after the grace period it goes anyway.
    long grace = 10000;
    if (const char *e = getenv("LANNER_STEAM_SHUTDOWN_GRACE_MS"); e && *e)
        grace = atol(e);
    std::string sock = g_socket;
    std::thread([code, grace, sock] {
        struct timespec ts = {grace / 1000, (grace % 1000) * 1000000L};
        nanosleep(&ts, nullptr);
        unlink(sock.c_str());
        say("Steam did not finish shutting down within %ld ms; exiting anyway", grace);
        say("exit %d (forced)", code);
        _exit(code);
    }).detach();
    {
        std::lock_guard<std::mutex> lk(g_core_mu);
        shutdown_steam_locked();
    }
    unlink(g_socket.c_str());
    if (g_census) {
        for (uint32_t i = 0; i < g_count; i++)
            if (uint32_t n = g_census[i].load())
                say("census: %u %s", n, g_names[i]);
        std::lock_guard<std::mutex> lk(g_core_mu);
        for (const auto &kv : g_callback_census)
            say("census: %u of callback %d", kv.second, kv.first);
    }
    say("exit %d (%s)", code, why);
    _exit(code);
}

void op_hello(Ctx &c, bool *greeted, bool *anchor)
{
    uint64_t theirs = c.r.u64();
    uint32_t wire = c.r.u32(), flags = c.r.u32();
    c.w.u64(g_protocol);
    c.w.u32(static_cast<uint32_t>(getpid()));
    c.w.u32(g_resolved);
    c.w.u32(g_missing);
    c.w.str(g_lib.c_str());
    if (c.bad())
        return;
    if (theirs != g_protocol || wire != kWireVersion) {
        say("a client with another protocol was refused (ours %016llx, theirs %016llx)",
            static_cast<unsigned long long>(g_protocol), static_cast<unsigned long long>(theirs));
        return c.fail(kBadRequest);
    }
    *greeted = true;
    if ((flags & kHelloAnchor) && !*anchor) {
        *anchor = true;
        g_anchors++;
        g_had_anchor = true;
        char b = 'a';
        if (write(g_wake[1], &b, 1) < 0) {
        }
    }
}

void op_init(Ctx &c)
{
    uint32_t kind = c.r.u32();
    const char *versions = c.r.strlist();
    if (c.bad())
        return;
    SteamErrMsg msg;
    memset(msg, 0, sizeof msg);
    ESteamAPIInitResult res = k_ESteamAPIInitResult_FailedGeneric;
    std::lock_guard<std::mutex> lk(g_core_mu);
    if (g_inited) {
        res = k_ESteamAPIInitResult_OK;
    } else if (kind == kInitInternal && g_core.init_internal) {
        res = g_core.init_internal(versions, &msg);
    } else if (kind == kInitFlat && g_core.init_flat) {
        res = g_core.init_flat(&msg);
    } else if (kind == kInitSafe && g_core.init_safe) {
        res = g_core.init_safe() ? k_ESteamAPIInitResult_OK : k_ESteamAPIInitResult_FailedGeneric;
    } else if (kind == kInitAnonymous && g_core.init_anonymous) {
        res = g_core.init_anonymous() ? k_ESteamAPIInitResult_OK : k_ESteamAPIInitResult_FailedGeneric;
    } else {
        snprintf(msg, sizeof msg, "Valve's library has no entry point for this kind of init (%u)", kind);
    }
    msg[sizeof msg - 1] = 0;
    if (res == k_ESteamAPIInitResult_OK && !g_inited) {
        g_inited = true;
        // Callbacks are pulled by the game's RunCallbacks through the pump below, never pushed.
        if (g_core.manual_init)
            g_core.manual_init();
    }
    say("init kind %u: result %d%s%s", kind, static_cast<int>(res), msg[0] ? ": " : "", msg);
    c.w.u32(static_cast<uint32_t>(res));
    c.w.raw(msg, sizeof msg);
}

void op_shutdown(Ctx &c)
{
    if (c.bad())
        return;
    std::lock_guard<std::mutex> lk(g_core_mu);
    shutdown_steam_locked();
}

// One frame of Steam's callback queue for a pipe, each call result fetched with its completion notice.
void op_pump(Ctx &c)
{
    HSteamPipe pipe = static_cast<HSteamPipe>(c.r.u32());
    if (c.bad())
        return;
    std::lock_guard<std::mutex> lk(g_core_mu);
    size_t count_at = c.w.b->size();
    c.w.u32(0);
    uint32_t count = 0;
    if (!g_inited || !g_core.run_frame || !g_core.next || !g_core.free_last) {
        return;
    }
    g_core.run_frame(pipe);
    CallbackMsg_t m;
    while (g_core.next(pipe, &m)) {
        c.w.u32(static_cast<uint32_t>(m.m_hSteamUser));
        c.w.u32(static_cast<uint32_t>(m.m_iCallback));
        c.w.opt(m.m_pubParam, m.m_cubParam > 0 ? static_cast<size_t>(m.m_cubParam) : 0);
        bool has = m.m_iCallback == SteamAPICallCompleted_t::k_iCallback && g_core.result &&
                   static_cast<size_t>(m.m_cubParam) >= sizeof(SteamAPICallCompleted_t);
        c.w.u32(has ? 1 : 0);
        if (has) {
            SteamAPICallCompleted_t done;
            memcpy(&done, m.m_pubParam, sizeof done);
            std::vector<uint8_t> buf(done.m_cubParam ? done.m_cubParam : 1);
            bool failed = false;
            bool ok = done.m_cubParam <= kMaxBlock &&
                      g_core.result(pipe, done.m_hAsyncCall, buf.data(), static_cast<int>(done.m_cubParam),
                                    done.m_iCallback, &failed);
            c.w.u64(done.m_hAsyncCall);
            c.w.u32(static_cast<uint32_t>(done.m_iCallback));
            c.w.u32(ok ? 1 : 0);
            c.w.u32(failed ? 1 : 0);
            c.w.opt(buf.data(), ok ? done.m_cubParam : 0);
        }
        if (g_census && g_callback_census[m.m_iCallback]++ == 0) {
            // GameOverlayActivated_t decides whether the game reads its controllers (docs/direct/input-2.md): say what it said
            if (m.m_iCallback == GameOverlayActivated_t::k_iCallback && m.m_cubParam >= 1)
                say("census: first callback %d (GameOverlayActivated_t, active %d)", m.m_iCallback, m.m_pubParam[0]);
            else
                say("census: first callback %d (%d bytes)", m.m_iCallback, m.m_cubParam);
        }
        g_core.free_last(pipe);
        count++;
    }
    memcpy(c.w.b->data() + count_at, &count, 4);
}

// SteamInternal_CreateInterface("SteamClient0NN"): the game's Steamworks.NET (SDK 1.60) asks for SteamClient021. The library
// (SDK 1.65)'s flat ISteamClient functions (SteamAPI_ISteamClient_GetISteamHTTP, ...) are thunks that call through the vtable
// of SteamClient023 whatever object they are given, so the object must be a real 023 one. A 021 object has three more slots
// before GetISteamInventory (GameSearch, MusicRemote and the deprecated AppList: lab 6's "Missing interface adapter" lines).
// The library's own SteamClient() is no help: SteamAPI_Init creates it with CreateInterface("SteamClient017") (lab 7: the same
// lines came back, Music -> UGC, HTMLSurface -> AppList, Parties -> Video, exactly the 017 layout), and keeps a second,
// internal one for "SteamClient023". So the client the game gets is created here with the version the library is built for
// (LANNER_LIB_CLIENT_VERSION, the STEAMCLIENT_INTERFACE_VERSION of the library's SDK headers, set by build.sh), whatever the
// game asked for. Every other interface goes to Valve's function as asked. docs/direct/steam-4.md, item 1.
#if __has_include("client_version.h")
#include "client_version.h"
#endif
#ifndef LANNER_LIB_CLIENT_VERSION
#define LANNER_LIB_CLIENT_VERSION "SteamClient023"
#endif

void op_create_interface(Ctx &c)
{
    static const int create_idx = method_index("SteamInternal_CreateInterface"), client_idx = method_index("SteamClient");
    const char *version = c.r.str();
    if (c.bad())
        return;
    void *create = create_idx >= 0 ? g_fn[create_idx] : nullptr, *client = client_idx >= 0 ? g_fn[client_idx] : nullptr;
    if (!create)
        return c.fail(kUnavailable);
    auto create_fn = reinterpret_cast<void *(*)(const char *)>(create);
    void *p;
    if (version && strncmp(version, "SteamClient", 11) == 0) {
        static const char *lib_version = [] {
            const char *e = getenv("LANNER_STEAM_CLIENT_VERSION");
            return e && *e ? e : LANNER_LIB_CLIENT_VERSION;
        }();
        static std::atomic<bool> said{false};
        p = create_fn(lib_version);
        const char *how = "served";
        if (!p && client) {
            p = reinterpret_cast<void *(*)()>(client)();
            how = "NOT SERVED by this Steam client, so the library's own SteamClient() (a SteamClient017 object) stands in; flat GetISteam* calls will land on wrong slots";
        }
        if (!said.exchange(true))
            say("%s asked for: creating %s instead, the version the library's flat functions are laid out for (%s)", version,
                lib_version, how);
    } else {
        p = create_fn(version);
    }
    c.ret_handle(p);
}

void op_receive(Ctx &c)
{
    static const int idx[3] = {method_index("SteamAPI_ISteamNetworkingSockets_ReceiveMessagesOnConnection"),
                               method_index("SteamAPI_ISteamNetworkingSockets_ReceiveMessagesOnPollGroup"),
                               method_index("SteamAPI_ISteamNetworkingMessages_ReceiveMessagesOnChannel")};
    uint32_t kind = c.r.u32();
    void *self = c.handle();
    uint64_t source = c.r.u64();
    uint32_t max = c.r.u32();
    if (c.bad())
        return;
    if (kind > 2 || max == 0 || max > 4096)
        return c.fail(kBadRequest);
    void *fn = idx[kind] >= 0 ? g_fn[idx[kind]] : nullptr;
    if (!fn)
        return c.fail(kUnavailable);
    auto **msgs = static_cast<SteamNetworkingMessage_t **>(c.a.get(sizeof(void *) * max));
    int ret;
    if (kind == kRecvChannel)
        ret = reinterpret_cast<int (*)(ISteamNetworkingMessages *, int, SteamNetworkingMessage_t **, int)>(fn)(
            static_cast<ISteamNetworkingMessages *>(self), static_cast<int>(static_cast<int64_t>(source)), msgs,
            static_cast<int>(max));
    else
        ret = reinterpret_cast<int (*)(ISteamNetworkingSockets *, uint32, SteamNetworkingMessage_t **, int)>(fn)(
            static_cast<ISteamNetworkingSockets *>(self), static_cast<uint32>(source), msgs, static_cast<int>(max));
    uint32_t n = ret > 0 ? std::min(static_cast<uint32_t>(ret), max) : 0;
    c.w.u32(static_cast<uint32_t>(ret));
    c.w.u32(n);
    for (uint32_t i = 0; i < n; i++) {
        SteamNetworkingMessage_t *m = msgs[i];
        Pod<SteamNetworkingMessage_t> copy;
        memcpy(copy.b, static_cast<void *>(m), sizeof copy.b);
        copy.v().m_pData = nullptr;
        copy.v().m_pfnFreeData = nullptr;
        copy.v().m_pfnRelease = nullptr;
        c.w.raw(copy.b, sizeof copy.b);
        c.w.opt(m->m_pData ? m->m_pData : "", m->m_pData && m->m_cbSize > 0 ? static_cast<size_t>(m->m_cbSize) : 0);
        m->Release();
    }
}

int create_interface_method()
{
    static const int idx = method_index("SteamInternal_CreateInterface");
    return idx;
}

// What the game's anchor connection looks like to the rest of the process. The thread serving it can be stuck inside
// a library call (a Steam that does not answer) when the game dies; a second thread watches the same socket for the
// hang-up, so the proxy still notices the game is gone. Whichever sees it first ends the proxy, once.
struct AnchorState {
    std::atomic<bool> gone{false};
    std::atomic<bool> stop_watching{false};
};

void anchor_gone(AnchorState &a, const char *how)
{
    if (a.gone.exchange(true))
        return;
    if (--g_anchors == 0) {
        say("the game's connection closed (%s)", how);
        finish(0, "the game disconnected");
    }
}

void watch_anchor(int dup_fd, std::shared_ptr<AnchorState> a)
{
    while (!a->stop_watching.load()) {
        struct pollfd p = {dup_fd, POLLRDHUP, 0};  // no POLLIN: requests the serving thread has not read yet do not wake us
        int n = poll(&p, 1, 250);
        if (n > 0 && (p.revents & (POLLRDHUP | POLLHUP | POLLERR))) {
            close(dup_fd);
            anchor_gone(*a, "hang-up seen while a call may still be running");
            return;
        }
    }
    close(dup_fd);
}

void serve(int fd)
{
    std::vector<uint8_t> req, reply;
    bool greeted = false, anchor = false, watching = false;
    auto state = std::make_shared<AnchorState>();
    for (;;) {
        ReqHeader h;
        if (!recv_all(fd, reinterpret_cast<uint8_t *>(&h), sizeof h) || h.len > kMaxFrame)
            break;
        req.resize(h.len);
        if (h.len && !recv_all(fd, req.data(), h.len))
            break;
        if (g_census && h.method < g_count && g_census[h.method].fetch_add(1) == 0)
            say("census: first call of %s", g_names[h.method]);
        reply.clear();
        reply.resize(sizeof(RespHeader));
        uint32_t status;
        {
            Ctx c(req.data(), req.size(), &reply);
            if (h.method == kOpHello)
                op_hello(c, &greeted, &anchor);
            else if (!greeted)
                c.fail(kBadRequest);
            else if (h.method == kOpInit)
                op_init(c);
            else if (h.method == kOpShutdown)
                op_shutdown(c);
            else if (h.method == kOpPump)
                op_pump(c);
            else if (h.method == kOpReceiveMessages)
                op_receive(c);
            else if (static_cast<int>(h.method) == create_interface_method())
                op_create_interface(c);
            else if (h.method < g_count && g_handlers[h.method])
                g_handlers[h.method](c);
            else
                c.fail(kUnknownMethod);
            if (c.w.bad)
                c.fail(kBadRequest);
            status = c.status;
        }
        if (anchor && !watching) {
            watching = true;
            int d = dup(fd);
            if (d >= 0)
                std::thread(watch_anchor, d, state).detach();
        }
        if (h.flags & kFlagOneway)
            continue;
        if (status != kOk)
            reply.resize(sizeof(RespHeader));
        RespHeader rh = {static_cast<uint32_t>(reply.size() - sizeof(RespHeader)), status};
        memcpy(reply.data(), &rh, sizeof rh);
        if (!send_all(fd, reply.data(), reply.size()))
            break;
    }
    close(fd);
    state->stop_watching = true;
    if (anchor)
        anchor_gone(*state, "read side");
}

// This process's uid as SO_PEERCRED reports it. Asked the same way as for a client, so a container that shows
// its processes another uid (proot -0) cannot make the two disagree.
uid_t own_peer_uid()
{
    int sv[2];
    struct ucred cred;
    socklen_t len = sizeof cred;
    if (socketpair(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0, sv) != 0)
        return getuid();
    uid_t uid = getsockopt(sv[0], SOL_SOCKET, SO_PEERCRED, &cred, &len) == 0 ? cred.uid : getuid();
    close(sv[0]);
    close(sv[1]);
    return uid;
}

void on_signal(int)
{
    char b = 's';
    if (write(g_wake[1], &b, 1) < 0) {
    }
}

}  // namespace

bool handle_known(void *p)
{
    std::shared_lock<std::shared_mutex> lk(g_handles_mu);
    return p && g_handles.count(p) != 0;
}

void handle_add(void *p)
{
    std::unique_lock<std::shared_mutex> lk(g_handles_mu);
    g_handles.insert(p);
}

}  // namespace lanner

using namespace lanner;

int main(int argc, char **argv)
{
    long wait_ms = 120000;
    for (int i = 1; i < argc; i++) {
        std::string a = argv[i];
        if (a == "--socket" && i + 1 < argc)
            g_socket = argv[++i];
        else if (a == "--lib" && i + 1 < argc)
            g_lib = argv[++i];
        else if (a == "--wait-ms" && i + 1 < argc)
            wait_ms = atol(argv[++i]);
        else {
            fprintf(stderr, "usage: %s --socket PATH --lib LIBSTEAM_API_SO [--wait-ms N]\n", argv[0]);
            return 64;
        }
    }
    struct sockaddr_un addr;
    memset(&addr, 0, sizeof addr);
    addr.sun_family = AF_UNIX;
    if (g_socket.empty() || g_lib.empty() || g_socket.size() >= sizeof addr.sun_path) {
        fprintf(stderr, "usage: %s --socket PATH --lib LIBSTEAM_API_SO [--wait-ms N]\n", argv[0]);
        return 64;
    }
    signal(SIGPIPE, SIG_IGN);
    if (const char *census = getenv("LANNER_STEAM_CENSUS"); census && *census && *census != '0')
        g_census = new std::atomic<uint32_t>[g_count]();

    void *lib = dlopen(g_lib.c_str(), RTLD_NOW | RTLD_GLOBAL);
    if (!lib) {
        say("cannot load %s: %s", g_lib.c_str(), dlerror());
        return 2;
    }
    std::string missing;
    for (uint32_t i = 0; i < g_count; i++) {
        g_fn[i] = g_kinds[i] <= 1 ? dlsym(lib, g_names[i]) : nullptr;
        if (g_kinds[i] > 1)
            continue;
        if (g_fn[i]) {
            g_resolved++;
        } else {
            if (g_missing < 12)
                missing += std::string(g_missing ? ", " : "") + g_names[i];
            g_missing++;
        }
    }
    g_core.init_internal = reinterpret_cast<init_internal_fn>(dlsym(lib, "SteamInternal_SteamAPI_Init"));
    g_core.init_flat = reinterpret_cast<init_flat_fn>(dlsym(lib, "SteamAPI_InitFlat"));
    g_core.init_safe = reinterpret_cast<bool_fn>(dlsym(lib, "SteamAPI_InitSafe"));
    g_core.init_anonymous = reinterpret_cast<bool_fn>(dlsym(lib, "SteamAPI_InitAnonymousUser"));
    g_core.shutdown = reinterpret_cast<void_fn>(dlsym(lib, "SteamAPI_Shutdown"));
    g_core.manual_init = reinterpret_cast<void_fn>(dlsym(lib, "SteamAPI_ManualDispatch_Init"));
    g_core.run_frame = reinterpret_cast<pipe_fn>(dlsym(lib, "SteamAPI_ManualDispatch_RunFrame"));
    g_core.free_last = reinterpret_cast<pipe_fn>(dlsym(lib, "SteamAPI_ManualDispatch_FreeLastCallback"));
    g_core.next = reinterpret_cast<next_fn>(dlsym(lib, "SteamAPI_ManualDispatch_GetNextCallback"));
    g_core.result = reinterpret_cast<result_fn>(dlsym(lib, "SteamAPI_ManualDispatch_GetAPICallResult"));
    if (!g_core.shutdown || !g_core.run_frame || !g_core.next || !g_core.free_last || !g_core.result ||
        !(g_core.init_internal || g_core.init_flat)) {
        say("%s is not a Steamworks library this proxy can drive (no init or manual-dispatch entry points)",
            g_lib.c_str());
        return 2;
    }

    int ls = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    memcpy(addr.sun_path, g_socket.c_str(), g_socket.size());
    struct stat st;
    if (lstat(g_socket.c_str(), &st) == 0 && S_ISSOCK(st.st_mode)) {
        int probe = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
        if (connect(probe, reinterpret_cast<struct sockaddr *>(&addr), sizeof addr) == 0) {
            say("another proxy is already serving %s", g_socket.c_str());
            return 1;
        }
        close(probe);
        unlink(g_socket.c_str());
    }
    mode_t old = umask(0177);
    int bound = bind(ls, reinterpret_cast<struct sockaddr *>(&addr), sizeof addr);
    umask(old);
    if (ls < 0 || bound != 0 || listen(ls, 64) != 0) {
        say("cannot listen on %s: %s", g_socket.c_str(), strerror(errno));
        return 1;
    }
    if (pipe2(g_wake, O_CLOEXEC) != 0)
        return 1;
    signal(SIGTERM, on_signal);
    signal(SIGINT, on_signal);
    const uid_t own_uid = own_peer_uid();
    const char *app = getenv("SteamAppId");
    say("listening on %s; library %s; %u functions resolved, %u not in the library%s%s; SteamAppId=%s; protocol %016llx",
        g_socket.c_str(), g_lib.c_str(), g_resolved, g_missing, g_missing ? ": " : "", missing.c_str(),
        app ? app : "(unset)", static_cast<unsigned long long>(g_protocol));

    const int64_t deadline = now_ms() + wait_ms;
    for (;;) {
        // the wait for a game is one deadline from the start: clients that connect and are not the game do not extend it
        int64_t left = deadline - now_ms();
        struct pollfd p[2] = {{ls, POLLIN, 0}, {g_wake[0], POLLIN, 0}};
        int n = poll(p, 2, g_had_anchor.load() ? -1 : static_cast<int>(left < 0 ? 0 : left));
        if (n < 0 && errno == EINTR)
            continue;
        if (!g_had_anchor.load() && now_ms() >= deadline)
            finish(3, "no game connected in time");
        if (p[1].revents & POLLIN) {
            char b = 0;
            if (read(g_wake[0], &b, 1) == 1 && b == 's')
                finish(0, "signal");
        }
        if (!(p[0].revents & POLLIN))
            continue;
        int fd = accept4(ls, nullptr, nullptr, SOCK_CLOEXEC);
        if (fd < 0)
            continue;
        struct ucred cred;
        socklen_t len = sizeof cred;
        if (getsockopt(fd, SOL_SOCKET, SO_PEERCRED, &cred, &len) != 0 || cred.uid != own_uid) {
            say("refused a connection from another user");
            close(fd);
            continue;
        }
        std::thread(serve, fd).detach();
    }
}
