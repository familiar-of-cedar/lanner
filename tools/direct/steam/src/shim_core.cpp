// libsteam_api.so for a process that cannot load Valve's: every call is forwarded over a private unix socket
// to lanner-steam-proxy, which runs Valve's library against the real Steam client. Nothing is answered here
// on Steam's behalf: with no proxy, init fails with k_ESteamAPIInitResult_NoSteamClient and calls return zero,
// which is what Valve's library does with no Steam client.
//
// This file: connections, init/shutdown, callback delivery. The per-function marshalling is generated
// (gen_shim.cpp).
#define STEAM_API_EXPORTS
#include "steam/steam_api.h"
#include "steam/steam_gameserver.h"
#include "steam/steam_api_flat.h"

#include <atomic>
#include <cerrno>
#include <cstdarg>
#include <cstdio>
#include <deque>
#include <map>
#include <memory>
#include <mutex>
#include <string>
#include <unordered_map>

#include <poll.h>
#include <sys/socket.h>
#include <sys/time.h>
#include <sys/un.h>
#include <time.h>
#include <unistd.h>

#ifdef __ANDROID__
#include <android/log.h>
#endif

#include "paths.h"
#include "shim.h"

#define LANNER_EXPORT extern "C" __attribute__((visibility("default")))

namespace lanner {

extern const unsigned char g_kinds[];

void logf(const char *fmt, ...)
{
    char line[1024];
    va_list ap;
    va_start(ap, fmt);
    vsnprintf(line, sizeof line, fmt, ap);
    va_end(ap);
    fprintf(stderr, "lanner-steam: %s\n", line);
#ifdef __ANDROID__
    __android_log_write(ANDROID_LOG_INFO, "lanner-steam", line);
#endif
}

struct Conn {
    int fd = -1;
    uint32_t epoch = 0;
    std::vector<uint8_t> out, in;
    void drop()
    {
        if (fd >= 0)
            close(fd);
        fd = -1;
    }
    ~Conn() { drop(); }
};

namespace {

struct Msg {
    HSteamUser user = 0;
    int id = 0;
    std::vector<uint8_t> data;
};
struct Result {
    int id = 0;
    bool failed = false;
    std::vector<uint8_t> data;
};

std::mutex g_mu;  // the session: path, anchor connection, pump state
std::string g_path;
bool g_path_given = false;
int g_anchor = -1;
bool g_pump_pending = false;
HSteamPipe g_pump_pipe = 0;
int64_t g_last_connect_fail_us = 0;
std::vector<uint8_t> g_anchor_out, g_anchor_in;
std::atomic<bool> g_lost{false};
std::atomic<uint32_t> g_epoch{1};
std::atomic<uint32_t> g_generation{1};
std::atomic<int> g_user_pipe{0}, g_server_pipe{0};

std::mutex g_cb_mu;  // callback queues and registrations
std::map<HSteamPipe, std::deque<Msg>> g_queue;
std::map<HSteamPipe, Msg> g_current;
std::unordered_map<uint64_t, Result> g_results;
std::deque<uint64_t> g_result_order;
std::multimap<int, CCallbackBase *> g_callbacks;
std::multimap<uint64_t, CCallbackBase *> g_call_results;
const size_t kMaxKeptResults = 8192;

thread_local Conn t_conn;
thread_local std::vector<uint8_t> t_scratch;
thread_local std::unordered_map<uint32_t, std::string> t_strings;
thread_local std::unordered_map<uint32_t, std::vector<uint8_t>> t_pods;

int64_t now_us()
{
    struct timespec t;
    clock_gettime(CLOCK_MONOTONIC, &t);
    return t.tv_sec * 1000000LL + t.tv_nsec / 1000;
}

long env_long(const char *name, long fallback)
{
    const char *v = getenv(name);
    if (!v || !*v)
        return fallback;
    char *end;
    long x = strtol(v, &end, 10);
    return *end ? fallback : x;
}

int call_timeout_ms()
{
    static int ms = static_cast<int>(env_long("LANNER_STEAM_CALL_TIMEOUT_MS", 30000));
    return ms;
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

void begin(std::vector<uint8_t> &out)
{
    out.clear();
    out.resize(sizeof(ReqHeader));
}

// One request and its reply. -1: the connection is gone.
int exchange(int fd, uint32_t method, uint32_t flags, std::vector<uint8_t> &out, std::vector<uint8_t> *in)
{
    ReqHeader h = {static_cast<uint32_t>(out.size() - sizeof(ReqHeader)), method, flags};
    memcpy(out.data(), &h, sizeof h);
    if (!send_all(fd, out.data(), out.size()))
        return -1;
    if (!in)
        return kOk;
    RespHeader rh;
    if (!recv_all(fd, reinterpret_cast<uint8_t *>(&rh), sizeof rh) || rh.len > kMaxFrame)
        return -1;
    in->resize(rh.len);
    if (rh.len && !recv_all(fd, in->data(), rh.len))
        return -1;
    return static_cast<int>(rh.status);
}

const std::string &socket_path()
{
    if (!g_path_given) {
        const char *e = getenv("LANNER_STEAM_SOCKET");
        g_path = e ? e : "";
    }
    return g_path;
}

int connect_fd(int *err)
{
    const std::string &path = socket_path();
    struct sockaddr_un a;
    memset(&a, 0, sizeof a);
    a.sun_family = AF_UNIX;
    if (path.empty() || path.size() >= sizeof a.sun_path) {
        *err = path.empty() ? ENOENT : ENAMETOOLONG;
        return -1;
    }
    memcpy(a.sun_path, path.c_str(), path.size());
    int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (fd < 0) {
        *err = errno;
        return -1;
    }
    if (connect(fd, reinterpret_cast<struct sockaddr *>(&a), sizeof a) != 0) {
        *err = errno;
        close(fd);
        return -1;
    }
    struct timeval tv = {call_timeout_ms() / 1000, (call_timeout_ms() % 1000) * 1000};
    setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof tv);
    setsockopt(fd, SOL_SOCKET, SO_SNDTIMEO, &tv, sizeof tv);
    return fd;
}

bool hello(int fd, uint32_t flags, bool announce)
{
    std::vector<uint8_t> out, in;
    begin(out);
    Writer w(&out);
    w.u64(g_protocol);
    w.u32(kWireVersion);
    w.u32(flags);
    int st = exchange(fd, kOpHello, 0, out, &in);
    Reader r(in.data(), in.size());
    uint64_t theirs = r.u64();
    uint32_t pid = r.u32(), resolved = r.u32(), missing = r.u32();
    const char *lib = r.str();
    if (st != kOk || r.bad || theirs != g_protocol) {
        if (st >= 0)
            logf("the proxy speaks another protocol (ours %016llx, theirs %016llx): shim and proxy were generated "
                 "from different SDK versions or generator revisions",
                 static_cast<unsigned long long>(g_protocol), static_cast<unsigned long long>(theirs));
        return false;
    }
    if (announce)
        logf("connected to proxy pid %u (library %s; %u functions resolved, %u not in the library)", pid,
             lib ? lib : "?", resolved, missing);
    return true;
}

// ---- caches (annotations.CACHED) -----------------------------------------------------------------------
// Only non-zero answers are kept (zero is "no Steam" / "no pipe", which must be asked again). An entry is valid
// for one connection epoch and one init generation (do_init and Shutdown bump the generation, a new connection
// bumps the epoch), never while the proxy is lost, and, for IsSteamRunning, for a short time only.
struct CacheEntry {
    bool valid = false;
    uint64_t value = 0;
    int64_t at_us = 0;
    uint32_t epoch = 0, generation = 0;
};
std::mutex g_cache_mu;
CacheEntry g_cache[kCacheSlots];
std::atomic<bool> g_cache_on{true};
std::atomic<int64_t> g_running_ttl_us{250000};
std::once_flag g_cache_env;

void cache_read_env()
{
    std::call_once(g_cache_env, [] {
        if (env_long("LANNER_STEAM_CACHE", 1) == 0)
            g_cache_on = false;
        g_running_ttl_us = 1000 * env_long("LANNER_STEAM_IS_RUNNING_TTL_MS", 250);
    });
}

void cache_clear()
{
    std::lock_guard<std::mutex> lk(g_cache_mu);
    for (CacheEntry &e : g_cache)
        e.valid = false;
}

void mark_lost(const char *what)
{
    cache_clear();
    if (!g_lost.exchange(true))
        logf("lost the Steam proxy (%s): Steam calls now return zero until the game initialises Steam again",
             what);
}

// With g_mu held. The anchor connection lives as long as the process: the proxy exits when it closes.
bool ensure_session_locked(bool unthrottled, int *err)
{
    if (g_anchor >= 0)
        return true;
    int e = 0;
    if (!unthrottled && g_last_connect_fail_us && now_us() - g_last_connect_fail_us < 100000) {
        *err = ECONNREFUSED;
        return false;
    }
    int fd = connect_fd(&e);
    if (fd < 0 || !hello(fd, kHelloAnchor, true)) {
        if (fd >= 0) {
            close(fd);
            e = EPROTO;
        }
        g_last_connect_fail_us = now_us();
        *err = e;
        return false;
    }
    g_anchor = fd;
    g_pump_pending = false;
    g_epoch++;
    return true;
}

Conn *thread_conn()
{
    if (g_lost.load()) {
        t_conn.drop();
        return nullptr;
    }
    if (t_conn.fd >= 0 && t_conn.epoch == g_epoch.load())
        return &t_conn;
    t_conn.drop();
    int err = 0;
    uint32_t epoch;
    {
        std::lock_guard<std::mutex> lk(g_mu);
        if (!ensure_session_locked(false, &err))
            return nullptr;
        epoch = g_epoch.load();
    }
    int fd = connect_fd(&err);
    if (fd < 0)
        return nullptr;
    if (!hello(fd, 0, false)) {
        close(fd);
        return nullptr;
    }
    t_conn.fd = fd;
    t_conn.epoch = epoch;
    return &t_conn;
}

// ---- switches (docs/direct/input-2.md) ---------------------------------------------------------------------
// LANNER_STEAM_INPUT=steam|none            default steam: every ISteamInput call goes to Steam.
//                                          none: GetConnectedControllers answers 0 here (annotations.SWITCHED_LOCAL).
// LANNER_STEAM_OVERLAY_NOTICES=drop|pass   default drop: GameOverlayActivated_t is not handed to the game
//                                          (annotations.DROPPED_CALLBACKS). pass: delivered as Steam sent it.
std::atomic<bool> g_switch[kSwitches];
std::atomic<bool> g_overlay_pass{false};
std::once_flag g_switch_env;

void switches_read_env()
{
    std::call_once(g_switch_env, [] {
        const char *input = getenv("LANNER_STEAM_INPUT"), *overlay = getenv("LANNER_STEAM_OVERLAY_NOTICES");
        if (input && *input && strcmp(input, "steam") != 0 && strcmp(input, "none") != 0)
            logf("LANNER_STEAM_INPUT='%s' is not steam or none; using steam", input);
        if (overlay && *overlay && strcmp(overlay, "drop") != 0 && strcmp(overlay, "pass") != 0)
            logf("LANNER_STEAM_OVERLAY_NOTICES='%s' is not drop or pass; using drop", overlay);
        g_switch[kSwitchInputNone] = input && strcmp(input, "none") == 0;
        g_overlay_pass = overlay && strcmp(overlay, "pass") == 0;
        logf("Steam Input: %s; Steam overlay notices: %s",
             g_switch[kSwitchInputNone].load()
                 ? "none (LANNER_STEAM_INPUT=none: no Steam Input controller is reported to the game)"
                 : "as Steam answers",
             g_overlay_pass.load() ? "passed to the game (LANNER_STEAM_OVERLAY_NOTICES=pass)" : "not passed to the game");
    });
}

// A callback the game does not get (annotations.DROPPED_CALLBACKS). Every arrival is logged while its content
// changes (and the first few regardless), so the lab can read what Steam said whichever way the switch is.
bool drop_callback(int id, const std::vector<uint8_t> &data)
{
    if (id != GameOverlayActivated_t::k_iCallback)
        return false;
    switches_read_env();
    GameOverlayActivated_t n;
    memset(&n, 0, sizeof n);
    memcpy(&n, data.data(), std::min(data.size(), sizeof n));
    static std::atomic<int> said{0}, last{-1};
    const bool pass = g_overlay_pass.load();
    if (last.exchange(n.m_bActive) != n.m_bActive || said.load() < 8) {
        said++;
        logf("Steam sent GameOverlayActivated_t: active %d, user initiated %d, app %u, overlay pid %u (%zu bytes): %s",
             n.m_bActive, n.m_bUserInitiated ? 1 : 0, n.m_nAppID, n.m_dwOverlayPID, data.size(),
             pass ? "passed to the game (LANNER_STEAM_OVERLAY_NOTICES=pass)"
                  : "not passed to the game: it is about the proxy process in the container; this process has no "
                    "Steam overlay (LANNER_STEAM_OVERLAY_NOTICES=pass passes it on)");
    }
    return !pass;
}

void parse_pump_locked(HSteamPipe pipe)
{
    Reader r(g_anchor_in.data(), g_anchor_in.size());
    uint32_t n = r.u32();
    std::lock_guard<std::mutex> lk(g_cb_mu);
    for (uint32_t i = 0; i < n && !r.bad; i++) {
        Msg m;
        m.user = static_cast<HSteamUser>(r.u32());
        m.id = static_cast<int>(r.u32());
        uint32_t len;
        const uint8_t *d = r.view(&len);
        if (d)
            m.data.assign(d, d + len);
        if (r.u32()) {
            uint64_t call = r.u64();
            Result res;
            res.id = static_cast<int>(r.u32());
            bool ok = r.u32() != 0;
            res.failed = r.u32() != 0;
            d = r.view(&len);
            if (d)
                res.data.assign(d, d + len);
            if (ok && !r.bad) {
                if (g_results.emplace(call, std::move(res)).second)
                    g_result_order.push_back(call);
                while (g_result_order.size() > kMaxKeptResults) {
                    g_results.erase(g_result_order.front());
                    g_result_order.pop_front();
                }
            }
        }
        if (!r.bad && !drop_callback(m.id, m.data))
            g_queue[pipe].push_back(std::move(m));
    }
    if (r.bad)
        logf("a callback batch from the proxy was malformed and was dropped from that point");
}

bool read_pump_reply_locked()
{
    RespHeader rh;
    if (!recv_all(g_anchor, reinterpret_cast<uint8_t *>(&rh), sizeof rh) || rh.len > kMaxFrame) {
        mark_lost("callback pump");
        return false;
    }
    g_anchor_in.resize(rh.len);
    if (rh.len && !recv_all(g_anchor, g_anchor_in.data(), rh.len)) {
        mark_lost("callback pump");
        return false;
    }
    g_pump_pending = false;
    if (rh.status == kOk)
        parse_pump_locked(g_pump_pipe);
    return true;
}

// A request on the anchor connection, with g_mu held. A callback batch still in flight is taken in first.
int anchor_exchange_locked(uint32_t op)
{
    if (g_anchor < 0 || g_lost.load())
        return -1;
    if (g_pump_pending && !read_pump_reply_locked())
        return -1;
    int st = exchange(g_anchor, op, 0, g_anchor_out, &g_anchor_in);
    if (st < 0)
        mark_lost("anchor connection");
    return st;
}

// Steam's callbacks for one pipe, fetched in one round trip. It waits at most the frame budget
// (LANNER_STEAM_PUMP_BUDGET_US, default 4000; 0 = wait for the reply): a batch that is not back in time is
// picked up by the next call, so a slow Steam never holds a frame.
void pump(HSteamPipe pipe)
{
    static const long budget_us = env_long("LANNER_STEAM_PUMP_BUDGET_US", 4000);
    std::lock_guard<std::mutex> lk(g_mu);
    if (g_anchor < 0 || g_lost.load())
        return;
    bool fresh = false;
    for (;;) {
        if (!g_pump_pending) {
            if (fresh)
                return;
            begin(g_anchor_out);
            Writer w(&g_anchor_out);
            w.u32(static_cast<uint32_t>(pipe));
            if (exchange(g_anchor, kOpPump, 0, g_anchor_out, nullptr) < 0)
                return mark_lost("callback pump");
            g_pump_pending = true;
            g_pump_pipe = pipe;
            fresh = true;
        }
        if (budget_us > 0) {
            struct pollfd p = {g_anchor, POLLIN, 0};
            struct timespec ts = {budget_us / 1000000, (budget_us % 1000000) * 1000};
            if (ppoll(&p, 1, &ts, nullptr) <= 0)
                return;
        }
        bool was_fresh = fresh;
        if (!read_pump_reply_locked() || was_fresh)
            return;
    }
}

void reset_queues()
{
    std::lock_guard<std::mutex> lk(g_cb_mu);
    g_queue.clear();
    g_current.clear();
    g_results.clear();
    g_result_order.clear();
}

ESteamAPIInitResult do_init(uint32_t kind, const char *versions, SteamErrMsg *err_out)
{
    char msg[k_cchMaxSteamErrMsg];
    memset(msg, 0, sizeof msg);
    ESteamAPIInitResult result = k_ESteamAPIInitResult_NoSteamClient;
    {
        std::unique_lock<std::mutex> lk(g_mu);
        if (g_lost.load()) {
            if (g_anchor >= 0)
                close(g_anchor);
            g_anchor = -1;
            g_pump_pending = false;
            g_lost = false;
        }
        const int64_t deadline = now_us() + 1000 * env_long("LANNER_STEAM_CONNECT_WAIT_MS", 0);
        int err = 0;
        bool up;
        while (!(up = ensure_session_locked(true, &err)) && now_us() < deadline) {
            lk.unlock();
            usleep(20000);
            lk.lock();
        }
        if (!up) {
            snprintf(msg, sizeof msg, "Steam is not reachable: no Steam proxy at '%s' (%s)", socket_path().c_str(),
                     socket_path().empty() ? "LANNER_STEAM_SOCKET is not set" : strerror(err));
        }
        // Two tries: a proxy that was replaced since the last call is only noticed when the old connection fails.
        for (int attempt = 0; up && attempt < 2; attempt++) {
            begin(g_anchor_out);
            Writer w(&g_anchor_out);
            w.u32(kind);
            w.strlist(versions);
            int st = anchor_exchange_locked(kOpInit);
            Reader r(g_anchor_in.data(), g_anchor_in.size());
            uint32_t res = r.u32();
            r.raw(msg, sizeof msg);
            msg[sizeof msg - 1] = 0;
            if (st == kOk && !r.bad) {
                result = static_cast<ESteamAPIInitResult>(res);
                break;
            }
            memset(msg, 0, sizeof msg);
            snprintf(msg, sizeof msg, "Steam is not reachable: the Steam proxy did not answer the init call");
            if (st >= 0)
                break;
            close(g_anchor);
            g_anchor = -1;
            g_pump_pending = false;
            g_lost = false;
            up = ensure_session_locked(true, &err);
        }
    }
    reset_queues();
    g_user_pipe = 0;
    g_server_pipe = 0;
    g_generation++;
    switches_read_env();  // logs the two switches once, at the first init
    logf("SteamAPI init result %d%s%s", static_cast<int>(result), msg[0] ? ": " : "", msg);
    if (err_out)
        memcpy(*err_out, msg, sizeof msg);
    return result;
}

void status_note(uint32_t method, uint32_t status)
{
    static std::atomic<int> shown{0};
    if (shown.fetch_add(1) >= 32)
        return;
    const char *why = status == kUnavailable ? "Valve's library in the proxy does not export it"
                      : status == kBadHandle ? "the interface pointer was not one Steam handed out"
                      : status == kBadRequest ? "the proxy rejected the arguments"
                                              : "the proxy does not know the method";
    logf("%s: not executed, returns zero (%s)", method < g_count ? g_names[method] : "core call", why);
}

}  // namespace

Call::Call(uint32_t method) : w(nullptr), c_(thread_conn()), method_(method)
{
    std::vector<uint8_t> *b = c_ ? &c_->out : &t_scratch;
    begin(*b);
    w.b = b;
}

bool Call::invoke()
{
    if (!c_)
        return false;
    if (w.bad) {
        logf("%s: an argument is too large to send (over %u bytes); not executed",
             method_ < g_count ? g_names[method_] : "core call", kMaxBlock);
        return false;
    }
    int st = exchange(c_->fd, method_, 0, c_->out, &c_->in);
    if (st < 0) {
        c_->drop();
        mark_lost(method_ < g_count ? g_names[method_] : "core call");
        return false;
    }
    if (st != kOk) {
        status_note(method_, static_cast<uint32_t>(st));
        return false;
    }
    r = Reader(c_->in.data(), c_->in.size());
    return true;
}

void Call::oneway()
{
    static const bool enabled = env_long("LANNER_STEAM_ONEWAY", 1) != 0;
    if (!enabled) {
        invoke();
        return;
    }
    if (!c_ || w.bad)
        return;
    if (exchange(c_->fd, method_, kFlagOneway, c_->out, nullptr) < 0) {
        c_->drop();
        mark_lost(method_ < g_count ? g_names[method_] : "core call");
    }
}

void Call::finish()
{
    if (r.bad)
        logf("%s: the proxy's reply did not match the call's shape", method_ < g_count ? g_names[method_] : "core call");
}

const char *Call::ret_str()
{
    const char *s = r.str();
    if (!s)
        return nullptr;
    std::string &slot = t_strings[method_];
    slot.assign(s);
    return slot.c_str();
}

void *Call::ret_pod(size_t n)
{
    uint32_t m;
    const uint8_t *v = r.view(&m);
    if (!v)
        return nullptr;
    if (m != n) {
        r.bad = true;
        return nullptr;
    }
    std::vector<uint8_t> &slot = t_pods[method_];
    slot.assign(v, v + m);
    return slot.data();
}

bool cache_get(int slot, uint64_t *value)
{
    cache_read_env();
    if (!g_cache_on.load() || g_lost.load())
        return false;
    int64_t ttl = slot == kCacheIsSteamRunning ? g_running_ttl_us.load() : 0;
    if (slot == kCacheIsSteamRunning && ttl <= 0)
        return false;
    std::lock_guard<std::mutex> lk(g_cache_mu);
    const CacheEntry &e = g_cache[slot];
    if (!e.valid || e.epoch != g_epoch.load() || e.generation != g_generation.load())
        return false;
    if (ttl > 0 && now_us() - e.at_us > ttl)
        return false;
    *value = e.value;
    return true;
}

CacheTicket cache_ticket()
{
    return {g_epoch.load(), g_generation.load()};
}

void cache_put(int slot, uint64_t value, CacheTicket t)
{
    cache_read_env();
    if (!value || !g_cache_on.load() || g_lost.load())
        return;
    std::lock_guard<std::mutex> lk(g_cache_mu);
    // an answer given by a connection or an init that has been replaced since the call began says nothing about this one
    if (t.epoch != g_epoch.load() || t.generation != g_generation.load())
        return;
    g_cache[slot] = {true, value, now_us(), t.epoch, t.generation};
}

bool switched_local(int sw, uint32_t method, const char *why)
{
    switches_read_env();
    if (sw < 0 || sw >= kSwitches || !g_switch[sw].load())
        return false;
    static std::mutex mu;
    static std::vector<bool> seen;
    std::lock_guard<std::mutex> lk(mu);
    if (seen.size() < g_count)
        seen.resize(g_count);
    if (method < g_count && !seen[method]) {
        seen[method] = true;
        logf("%s is answered in this process, not by Steam: %s", g_names[method], why);
    }
    return true;
}

void local_answer(uint32_t method)
{
    static std::mutex mu;
    static std::vector<bool> seen;
    std::lock_guard<std::mutex> lk(mu);
    if (seen.size() < g_count)
        seen.resize(g_count);
    if (method < g_count && !seen[method]) {
        seen[method] = true;
        logf("%s is answered in this process, not by Steam: %s", g_names[method],
             g_local_why[method] ? g_local_why[method] : "?");
    }
}

// ---- path translation ------------------------------------------------------------------------------------
namespace {
std::mutex g_paths_mu;
std::shared_ptr<const PathMap> g_paths;
std::atomic<bool> g_paths_active{false};
std::once_flag g_paths_env;

void paths_set(const char *root, const char *rules)
{
    auto m = std::make_shared<PathMap>();
    std::vector<std::string> bad;
    m->configure(root, rules, &bad);
    for (const std::string &b : bad)
        logf("path map: ignoring '%s' (a rule is container=android, both absolute; the root prefix is absolute)",
             b.c_str());
    std::lock_guard<std::mutex> lk(g_paths_mu);
    g_paths = m;
    g_paths_active = m->active();
}

std::shared_ptr<const PathMap> paths_get()
{
    std::call_once(g_paths_env, [] {
        const char *root = getenv("LANNER_STEAM_ROOT_PREFIX"), *rules = getenv("LANNER_STEAM_PATH_MAP");
        if ((root && *root) || (rules && *rules)) {
            paths_set(root, rules);
            logf("path translation on: container root at '%s'%s%s", root ? root : "(none)",
                 rules && *rules ? ", extra rules " : "", rules ? rules : "");
        }
    });
    std::lock_guard<std::mutex> lk(g_paths_mu);
    return g_paths;
}

void note_path(uint32_t method, const char *what, const std::string &from, const std::string &to, bool mapped)
{
    static std::mutex mu;
    static std::map<uint32_t, int> told;
    std::lock_guard<std::mutex> lk(mu);
    if (told[method]++ >= 2)
        return;
    if (mapped)
        logf("%s: %s '%s' -> '%s'", method < g_count ? g_names[method] : "?", what, from.c_str(), to.c_str());
    else
        logf("%s: %s '%s' is not under any mapped root; passed on unchanged", method < g_count ? g_names[method] : "?",
             what, from.c_str());
}

// container -> Android for a string Steam returned. Unmapped or relative strings come back as they were.
std::string path_android(const std::string &guest, uint32_t method)
{
    auto m = paths_get();
    if (!g_paths_active.load() || !m || guest.empty() || guest[0] != '/')
        return guest;
    std::string out;
    bool mapped = m->to_android(guest, &out);
    note_path(method, "Steam's path", guest, out, mapped);
    return mapped ? out : guest;
}
}  // namespace

GuestPath::GuestPath(const char *android, uint32_t method) : p_(android)
{
    if (!android)
        return;
    auto m = paths_get();
    if (!g_paths_active.load() || !m || android[0] != '/')
        return;
    if (m->to_guest(android, &s_)) {
        note_path(method, "the game's path", android, s_, true);
        p_ = s_.c_str();
    } else {
        note_path(method, "the game's path", android, "", false);
    }
}

void path_out(char *buf, size_t cap, uint32_t method)
{
    if (!buf || cap == 0)
        return;
    paths_get();
    if (!g_paths_active.load())
        return;
    size_t n = strnlen(buf, cap);
    if (n == cap)
        return;  // not a string: Steam did not write one
    std::string android = path_android(std::string(buf, n), method);
    if (android.size() >= cap) {
        logf("%s: the path in the Android view is %zu bytes, the caller's buffer holds %zu: truncated (as Steam does)",
             method < g_count ? g_names[method] : "?", android.size(), cap);
        android.resize(cap - 1);
    }
    memcpy(buf, android.c_str(), android.size() + 1);
}

const char *Call::ret_path()
{
    const char *s = r.str();
    if (!s)
        return nullptr;
    std::string &slot = t_strings[method_];
    slot = path_android(s, method_);
    return slot.c_str();
}

void unsupported(uint32_t method)
{
    static std::mutex mu;
    static std::vector<bool> seen;
    std::lock_guard<std::mutex> lk(mu);
    if (seen.size() < g_count)
        seen.resize(g_count);
    if (method < g_count && !seen[method]) {
        seen[method] = true;
        logf("%s is not supported across the proxy; it returns zero", g_names[method]);
    }
}

}  // namespace lanner

using namespace lanner;

// The friend Valve's CCallbackBase names: registration writes the object's flags and callback number.
class CCallbackMgr {
public:
    static void Register(CCallbackBase *cb, int id)
    {
        std::lock_guard<std::mutex> lk(g_cb_mu);
        cb->m_nCallbackFlags |= CCallbackBase::k_ECallbackFlagsRegistered;
        cb->m_iCallback = id;
        g_callbacks.emplace(id, cb);
    }
    static void Unregister(CCallbackBase *cb)
    {
        std::lock_guard<std::mutex> lk(g_cb_mu);
        cb->m_nCallbackFlags &= static_cast<uint8>(~CCallbackBase::k_ECallbackFlagsRegistered);
        for (auto it = g_callbacks.begin(); it != g_callbacks.end();)
            it = it->second == cb ? g_callbacks.erase(it) : std::next(it);
    }
    static void RegisterResult(CCallbackBase *cb, SteamAPICall_t call)
    {
        std::lock_guard<std::mutex> lk(g_cb_mu);
        g_call_results.emplace(call, cb);
    }
    static void UnregisterResult(CCallbackBase *cb, SteamAPICall_t call)
    {
        std::lock_guard<std::mutex> lk(g_cb_mu);
        auto range = g_call_results.equal_range(call);
        for (auto it = range.first; it != range.second;)
            it = it->second == cb ? g_call_results.erase(it) : std::next(it);
    }
    static bool ForServer(CCallbackBase *cb) { return cb->m_nCallbackFlags & CCallbackBase::k_ECallbackFlagsGameServer; }

    // The registered-callback path (SteamAPI_RunCallbacks): the same batch the manual path hands out.
    static void Dispatch(HSteamPipe pipe, bool server)
    {
        pump(pipe);
        for (;;) {
            Msg m;
            std::vector<CCallbackBase *> listeners, waiters;
            Result res;
            bool have_result = false;
            uint64_t call = 0;
            {
                std::lock_guard<std::mutex> lk(g_cb_mu);
                auto &q = g_queue[pipe];
                if (q.empty())
                    return;
                m = std::move(q.front());
                q.pop_front();
                auto range = g_callbacks.equal_range(m.id);
                for (auto it = range.first; it != range.second; ++it)
                    if (ForServer(it->second) == server)
                        listeners.push_back(it->second);
                if (m.id == SteamAPICallCompleted_t::k_iCallback && m.data.size() >= sizeof(SteamAPICallCompleted_t)) {
                    SteamAPICallCompleted_t done;
                    memcpy(&done, m.data.data(), sizeof done);
                    call = done.m_hAsyncCall;
                    auto waiting = g_call_results.equal_range(call);
                    for (auto it = waiting.first; it != waiting.second; ++it)
                        waiters.push_back(it->second);
                    g_call_results.erase(waiting.first, waiting.second);
                    auto found = g_results.find(call);
                    if (found != g_results.end() && !waiters.empty()) {
                        res = std::move(found->second);
                        g_results.erase(found);
                        have_result = true;
                    }
                }
            }
            for (CCallbackBase *cb : waiters) {
                if (have_result && static_cast<int>(res.data.size()) >= cb->GetCallbackSizeBytes())
                    cb->Run(res.data.data(), res.failed, call);
                else
                    cb->Run(nullptr, true, call);
            }
            for (CCallbackBase *cb : listeners)
                cb->Run(m.data.data());
        }
    }
};

static HSteamPipe cached_pipe(std::atomic<int> &slot, HSteamPipe (*get)())
{
    int p = slot.load();
    if (!p) {
        p = get();
        slot = p;
    }
    return p;
}

// ---- library entry points -----------------------------------------------------------------------------

LANNER_EXPORT void lanner_steam_set_socket(const char *path)
{
    std::lock_guard<std::mutex> lk(g_mu);
    g_path = path ? path : "";
    g_path_given = true;
}

// Test and lab hooks: the same settings the environment gives (LANNER_STEAM_ROOT_PREFIX, LANNER_STEAM_PATH_MAP,
// LANNER_STEAM_CACHE, LANNER_STEAM_IS_RUNNING_TTL_MS).
LANNER_EXPORT void lanner_steam_set_path_map(const char *root, const char *rules)
{
    paths_get();  // the environment is read once, before this replaces it
    paths_set(root, rules);
}

LANNER_EXPORT void lanner_steam_set_cache(int enabled, long is_running_ttl_ms)
{
    cache_read_env();
    g_cache_on = enabled != 0;
    g_running_ttl_us = 1000 * is_running_ttl_ms;
    cache_clear();
}

// input_none: 1 = LANNER_STEAM_INPUT=none, 0 = steam. overlay_pass: 1 = LANNER_STEAM_OVERLAY_NOTICES=pass, 0 = drop.
LANNER_EXPORT void lanner_steam_set_switches(int input_none, int overlay_pass)
{
    switches_read_env();  // the environment is read once, before this replaces it
    g_switch[kSwitchInputNone] = input_none != 0;
    g_overlay_pass = overlay_pass != 0;
}

// 0 never connected, 1 connected, 2 lost.
LANNER_EXPORT int lanner_steam_status()
{
    std::lock_guard<std::mutex> lk(g_mu);
    return g_lost.load() ? 2 : g_anchor >= 0 ? 1 : 0;
}

S_API ESteamAPIInitResult S_CALLTYPE SteamInternal_SteamAPI_Init(const char *pszInternalCheckInterfaceVersions,
                                                                 SteamErrMsg *pOutErrMsg)
{
    return do_init(kInitInternal, pszInternalCheckInterfaceVersions, pOutErrMsg);
}

S_API ESteamAPIInitResult S_CALLTYPE SteamAPI_InitFlat(SteamErrMsg *pOutErrMsg)
{
    return do_init(kInitFlat, nullptr, pOutErrMsg);
}

S_API bool S_CALLTYPE SteamAPI_InitSafe()
{
    return do_init(kInitSafe, nullptr, nullptr) == k_ESteamAPIInitResult_OK;
}

LANNER_EXPORT bool SteamAPI_InitAnonymousUser()
{
    return do_init(kInitAnonymous, nullptr, nullptr) == k_ESteamAPIInitResult_OK;
}

S_API void S_CALLTYPE SteamAPI_Shutdown()
{
    {
        std::lock_guard<std::mutex> lk(g_mu);
        begin(g_anchor_out);
        anchor_exchange_locked(kOpShutdown);
    }
    reset_queues();
    g_user_pipe = 0;
    g_server_pipe = 0;
    g_generation++;
}

S_API void S_CALLTYPE SteamAPI_ManualDispatch_Init() {}

S_API void S_CALLTYPE SteamAPI_ManualDispatch_RunFrame(HSteamPipe hSteamPipe)
{
    pump(hSteamPipe);
}

S_API bool S_CALLTYPE SteamAPI_ManualDispatch_GetNextCallback(HSteamPipe hSteamPipe, CallbackMsg_t *pCallbackMsg)
{
    std::lock_guard<std::mutex> lk(g_cb_mu);
    auto &q = g_queue[hSteamPipe];
    if (q.empty() || !pCallbackMsg)
        return false;
    Msg &cur = g_current[hSteamPipe];
    cur = std::move(q.front());
    q.pop_front();
    pCallbackMsg->m_hSteamUser = cur.user;
    pCallbackMsg->m_iCallback = cur.id;
    pCallbackMsg->m_pubParam = cur.data.data();
    pCallbackMsg->m_cubParam = static_cast<int>(cur.data.size());
    return true;
}

S_API void S_CALLTYPE SteamAPI_ManualDispatch_FreeLastCallback(HSteamPipe hSteamPipe)
{
    std::lock_guard<std::mutex> lk(g_cb_mu);
    g_current.erase(hSteamPipe);
}

S_API bool S_CALLTYPE SteamAPI_ManualDispatch_GetAPICallResult(HSteamPipe hSteamPipe, SteamAPICall_t hSteamAPICall,
                                                               void *pCallback, int cubCallback,
                                                               int iCallbackExpected, bool *pbFailed)
{
    (void)hSteamPipe;
    std::lock_guard<std::mutex> lk(g_cb_mu);
    auto it = g_results.find(hSteamAPICall);
    if (it == g_results.end() || it->second.id != iCallbackExpected || !pCallback || cubCallback < 0)
        return false;
    size_t n = std::min(static_cast<size_t>(cubCallback), it->second.data.size());
    memcpy(pCallback, it->second.data.data(), n);
    if (pbFailed)
        *pbFailed = it->second.failed;
    g_results.erase(it);
    return true;
}

S_API void S_CALLTYPE SteamAPI_RunCallbacks()
{
    if (lanner_steam_status() == 1)
        CCallbackMgr::Dispatch(cached_pipe(g_user_pipe, SteamAPI_GetHSteamPipe), false);
}

S_API void S_CALLTYPE SteamGameServer_RunCallbacks()
{
    if (lanner_steam_status() == 1)
        CCallbackMgr::Dispatch(cached_pipe(g_server_pipe, SteamGameServer_GetHSteamPipe), true);
}

S_API void S_CALLTYPE SteamAPI_RegisterCallback(class CCallbackBase *pCallback, int iCallback)
{
    CCallbackMgr::Register(pCallback, iCallback);
}

S_API void S_CALLTYPE SteamAPI_UnregisterCallback(class CCallbackBase *pCallback)
{
    CCallbackMgr::Unregister(pCallback);
}

S_API void S_CALLTYPE SteamAPI_RegisterCallResult(class CCallbackBase *pCallback, SteamAPICall_t hAPICall)
{
    CCallbackMgr::RegisterResult(pCallback, hAPICall);
}

S_API void S_CALLTYPE SteamAPI_UnregisterCallResult(class CCallbackBase *pCallback, SteamAPICall_t hAPICall)
{
    CCallbackMgr::UnregisterResult(pCallback, hAPICall);
}

// The C++ accessors (SteamUser() and friends) fetch interface pointers through this and call their virtual
// methods. The interfaces live in the proxy; what the shim hands out are handles for the flat API, not objects
// with vtables. So the accessors get NULL, and the log says why.
S_API void *S_CALLTYPE SteamInternal_ContextInit(void *pContextInitData)
{
    static std::atomic<bool> said{false};
    static void *none = nullptr;
    (void)pContextInitData;
    if (!said.exchange(true))
        logf("the C++ interface accessors (SteamUser() etc.) are not available through the proxy: use the flat "
             "API (SteamAPI_ISteam*), as Steamworks.NET does");
    return &none;
}

S_API void S_CALLTYPE SteamAPI_UseBreakpadCrashHandler(char const *pchVersion, char const *pchDate, char const *pchTime,
                                                       bool bFullMemoryDumps, void *pvContext,
                                                       PFNPreMinidumpCallback m_pfnPreMinidumpCallback)
{
    (void)pchVersion, (void)pchDate, (void)pchTime, (void)bFullMemoryDumps, (void)pvContext, (void)m_pfnPreMinidumpCallback;
    logf("SteamAPI_UseBreakpadCrashHandler: Steam's crash handler cannot watch this process from the proxy; ignored");
}

S_API void S_CALLTYPE SteamAPI_WriteMiniDump(uint32 uStructuredExceptionCode, void *pvExceptionInfo, uint32 uBuildID)
{
    (void)uStructuredExceptionCode, (void)pvExceptionInfo, (void)uBuildID;
    logf("SteamAPI_WriteMiniDump: Steam cannot write a minidump of this process from the proxy; ignored");
}

// ---- received network messages ------------------------------------------------------------------------
// Valve's library hands out message objects it owns. The proxy copies each one out and releases it there;
// the game gets a copy it releases here.

static void release_local_message(SteamNetworkingMessage_t *m)
{
    free(m->m_pData);
    free(m);
}

static int receive_messages(uint32_t kind, void *self, uint64_t source, SteamNetworkingMessage_t **out, int max)
{
    if (!out || max <= 0)
        return 0;
    Call c(kOpReceiveMessages);
    c.w.u32(kind);
    c.w.u64(static_cast<uint64_t>(reinterpret_cast<uintptr_t>(self)));
    c.w.u64(source);
    c.w.u32(static_cast<uint32_t>(max));
    if (!c.invoke())
        return 0;
    int ret = static_cast<int>(c.r.u32());
    uint32_t n = c.r.u32();
    int got = 0;
    for (uint32_t i = 0; i < n && !c.r.bad && got < max; i++) {
        auto *m = static_cast<SteamNetworkingMessage_t *>(malloc(sizeof(SteamNetworkingMessage_t)));
        c.r.raw(static_cast<void *>(m), sizeof *m);
        uint32_t len;
        const uint8_t *d = c.r.view(&len);
        if (c.r.bad) {
            free(m);
            break;
        }
        m->m_pData = malloc(len ? len : 1);
        if (len)
            memcpy(m->m_pData, d, len);
        m->m_cbSize = static_cast<int>(len);
        m->m_pfnFreeData = nullptr;
        m->m_pfnRelease = release_local_message;
        out[got++] = m;
    }
    c.finish();
    return ret < 0 ? ret : got;
}

S_API int SteamAPI_ISteamNetworkingSockets_ReceiveMessagesOnConnection(ISteamNetworkingSockets *self,
                                                                       HSteamNetConnection hConn,
                                                                       SteamNetworkingMessage_t **ppOutMessages,
                                                                       int nMaxMessages)
{
    return receive_messages(kRecvConnection, self, hConn, ppOutMessages, nMaxMessages);
}

S_API int SteamAPI_ISteamNetworkingSockets_ReceiveMessagesOnPollGroup(ISteamNetworkingSockets *self,
                                                                      HSteamNetPollGroup hPollGroup,
                                                                      SteamNetworkingMessage_t **ppOutMessages,
                                                                      int nMaxMessages)
{
    return receive_messages(kRecvPollGroup, self, hPollGroup, ppOutMessages, nMaxMessages);
}

S_API int SteamAPI_ISteamNetworkingMessages_ReceiveMessagesOnChannel(ISteamNetworkingMessages *self, int nLocalChannel,
                                                                     SteamNetworkingMessage_t **ppOutMessages,
                                                                     int nMaxMessages)
{
    return receive_messages(kRecvChannel, self, static_cast<uint64_t>(static_cast<int64_t>(nLocalChannel)),
                            ppOutMessages, nMaxMessages);
}

S_API void SteamAPI_SteamNetworkingMessage_t_Release(SteamNetworkingMessage_t *self)
{
    if (self && self->m_pfnRelease)
        self->m_pfnRelease(self);
}
