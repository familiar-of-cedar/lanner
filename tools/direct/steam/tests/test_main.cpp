// Round-trip, callback, robustness and latency tests of the Steam shim and proxy against the TEST DOUBLE of
// Valve's library (tests/mock*.cpp). Nothing here talks to a real Steam client.
//
//   steam-roundtrip --shim libsteam_api.so --mock libsteam_api_mock.so --proxy lanner-steam-proxy --dir TMP
//                   [--iterations N] [--report FILE.json] [--bench-only]
#include "steam/steam_api.h"
#include "steam/steam_gameserver.h"
#include "steam/steam_api_flat.h"

#include <algorithm>
#include <atomic>
#include <cerrno>
#include <csignal>
#include <functional>
#include <map>
#include <set>
#include <thread>

#include <dlfcn.h>
#include <fcntl.h>
#include <sys/prctl.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/un.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>

#include "harness.h"
#include "mock.h"
#include "paths.h"

namespace lanner {
extern const uint64_t g_protocol;
extern const uint32_t g_count;
extern const char *const g_names[];
extern const char *const g_local_why[];
extern const unsigned char g_kinds[];
}  // namespace lanner
namespace mock {
void record(uint64_t) {}
}  // namespace mock

using lanner::g_count;
using lanner::g_names;

static std::string g_shim_path, g_mock_path, g_proxy_path, g_dir, g_sock, g_trace, g_events, g_control;
static std::string g_probe_path, g_run_path;  // steam-init-probe, lanner-steam-run (optional: their tests are skipped without)
// what the next start_proxy() adds to the proxy's environment and where it writes its log
static std::vector<std::pair<std::string, std::string>> g_proxy_env;
static std::string g_proxy_log_name = "proxy.log";
static void *g_shim, *g_mockh;
static std::vector<void *> g_shim_fn, g_mock_fn;
static int g_pass = 0, g_fail = 0;
static std::string g_report = "{";

static void check(bool ok, const char *what, const std::string &detail = "")
{
    printf("%s %s%s%s\n", ok ? "ok  " : "FAIL", what, detail.empty() ? "" : ": ", detail.c_str());
    fflush(stdout);
    (ok ? g_pass : g_fail)++;
}

static double now_us()
{
    struct timespec t;
    clock_gettime(CLOCK_MONOTONIC, &t);
    return t.tv_sec * 1e6 + t.tv_nsec / 1e3;
}

static void nap_ms(int ms)
{
    struct timespec t = {ms / 1000, (ms % 1000) * 1000000L};
    nanosleep(&t, nullptr);
}

template <class F>
static F shim(const char *name)
{
    void *p = dlsym(g_shim, name);
    if (!p) {
        printf("FAIL the shim does not export %s\n", name);
        exit(1);
    }
    return reinterpret_cast<F>(p);
}
template <class F>
static F mockfn(const char *name)
{
    void *p = dlsym(g_mockh, name);
    if (!p) {
        printf("FAIL the test double does not export %s\n", name);
        exit(1);
    }
    return reinterpret_cast<F>(p);
}

// ---- proxy process -----------------------------------------------------------------------------------

static int raw_connect(const std::string &sock);

static int stop_proxy(pid_t pid, int sig = SIGTERM)
{
    int status = 0;
    kill(pid, sig);
    waitpid(pid, &status, 0);
    return status;
}

static int wait_exit(pid_t pid, int ms)
{
    for (int i = 0; i < ms / 10; i++) {
        int status = 0;
        if (waitpid(pid, &status, WNOHANG) == pid)
            return WIFEXITED(status) ? WEXITSTATUS(status) : 1000 + WTERMSIG(status);
        nap_ms(10);
    }
    return -1;
}

static int raw_connect(const std::string &sock)
{
    struct sockaddr_un a;
    memset(&a, 0, sizeof a);
    a.sun_family = AF_UNIX;
    memcpy(a.sun_path, sock.c_str(), sock.size());
    int fd = socket(AF_UNIX, SOCK_STREAM, 0);
    if (connect(fd, reinterpret_cast<struct sockaddr *>(&a), sizeof a) != 0) {
        close(fd);
        return -1;
    }
    struct timeval tv = {5, 0};
    setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof tv);
    return fd;
}

static bool raw_send(int fd, uint32_t method, uint32_t flags, const std::vector<uint8_t> &payload, uint32_t len_override = 0,
                     bool use_override = false)
{
    lanner::ReqHeader h = {use_override ? len_override : static_cast<uint32_t>(payload.size()), method, flags};
    if (send(fd, &h, sizeof h, MSG_NOSIGNAL) != sizeof h)
        return false;
    return payload.empty() || send(fd, payload.data(), payload.size(), MSG_NOSIGNAL) == static_cast<ssize_t>(payload.size());
}

static int raw_reply(int fd, std::vector<uint8_t> *body = nullptr)
{
    lanner::RespHeader h;
    size_t got = 0;
    while (got < sizeof h) {
        ssize_t k = recv(fd, reinterpret_cast<char *>(&h) + got, sizeof h - got, 0);
        if (k <= 0)
            return -1;
        got += static_cast<size_t>(k);
    }
    std::vector<uint8_t> b(h.len);
    got = 0;
    while (got < h.len) {
        ssize_t k = recv(fd, b.data() + got, h.len - got, 0);
        if (k <= 0)
            return -1;
        got += static_cast<size_t>(k);
    }
    if (body)
        *body = b;
    return static_cast<int>(h.status);
}

static bool raw_hello(int fd, uint64_t proto)
{
    std::vector<uint8_t> p;
    lanner::Writer w(&p);
    w.u64(proto);
    w.u32(lanner::kWireVersion);
    w.u32(0);
    return raw_send(fd, lanner::kOpHello, 0, p) && raw_reply(fd) == lanner::kOk;
}

static pid_t start_proxy(const std::string &sock, bool no_steam, bool trace, const char *wait_ms = nullptr)
{
    unlink(sock.c_str());
    pid_t pid = fork();
    if (pid == 0) {
        if (no_steam)
            setenv("LANNER_MOCK_NO_STEAM", "1", 1);
        if (trace)
            setenv("LANNER_MOCK_TRACE", g_trace.c_str(), 1);
        setenv("LANNER_MOCK_EVENTS", g_events.c_str(), 1);
        setenv("LANNER_MOCK_CONTROL", g_control.c_str(), 1);
        for (auto &kv : g_proxy_env)
            setenv(kv.first.c_str(), kv.second.c_str(), 1);
        int log = open((g_dir + "/" + g_proxy_log_name).c_str(), O_WRONLY | O_CREAT | O_APPEND, 0600);
        dup2(log, 2);
        if (wait_ms)
            execl(g_proxy_path.c_str(), "lanner-steam-proxy", "--socket", sock.c_str(), "--lib", g_mock_path.c_str(),
                  "--wait-ms", wait_ms, static_cast<char *>(nullptr));
        else
            execl(g_proxy_path.c_str(), "lanner-steam-proxy", "--socket", sock.c_str(), "--lib", g_mock_path.c_str(),
                  static_cast<char *>(nullptr));
        _exit(127);
    }
    for (int i = 0; i < 500; i++) {
        int fd = raw_connect(sock);
        if (fd >= 0) {
            close(fd);
            break;
        }
        nap_ms(10);
    }
    return pid;
}

// ---- shared pieces -----------------------------------------------------------------------------------

static uint64_t settle_and_read_trace()
{
    // a synchronous call that is not cached in the shim (IsSteamRunning and GetHSteamPipe are): it comes after every
    // fire-and-forget call on this connection, and the double records it last
    static auto barrier = shim<HSteamUser (*)()>("SteamAPI_GetHSteamUser");
    barrier();
    char line[64] = {0};
    int fd = open(g_trace.c_str(), O_RDONLY);
    if (fd < 0 || pread(fd, line, 33, 0) < 16) {
        if (fd >= 0)
            close(fd);
        return 0;
    }
    close(fd);
    return strtoull(line, nullptr, 16);
}

static uint64_t local_last_hash()
{
    static auto last = mockfn<unsigned long long (*)()>("MockSteam_LastHash");
    return last();
}

static const char kVersions[] = "SteamUser023\0SteamFriends017\0SteamUtils010\0";

static int init_through_shim(std::string *message)
{
    auto init = shim<ESteamAPIInitResult (*)(const char *, SteamErrMsg *)>("SteamInternal_SteamAPI_Init");
    SteamErrMsg msg;
    memset(msg, 0, sizeof msg);
    int r = init(kVersions, &msg);
    if (message)
        *message = msg;
    return r;
}

static void write_control(const std::string &text)
{
    std::string tmp = g_control + ".tmp";
    FILE *f = fopen(tmp.c_str(), "w");
    fputs(text.c_str(), f);
    fclose(f);
    rename(tmp.c_str(), g_control.c_str());
}

static std::vector<uint8_t> posted(unsigned long long seed, unsigned size)
{
    std::vector<uint8_t> d(size);
    mock::H h("post");
    h.in(&seed, sizeof seed);
    h.fill(d.data(), size);
    return d;
}

struct Got {
    int id;
    std::vector<uint8_t> data;
};

static std::vector<Got> drain(void *lib, HSteamPipe pipe, bool run_frame = true)
{
    auto run = reinterpret_cast<void (*)(HSteamPipe)>(dlsym(lib, "SteamAPI_ManualDispatch_RunFrame"));
    auto next = reinterpret_cast<bool (*)(HSteamPipe, CallbackMsg_t *)>(dlsym(lib, "SteamAPI_ManualDispatch_GetNextCallback"));
    auto done = reinterpret_cast<void (*)(HSteamPipe)>(dlsym(lib, "SteamAPI_ManualDispatch_FreeLastCallback"));
    std::vector<Got> all;
    if (run_frame)
        run(pipe);
    CallbackMsg_t m;
    while (next(pipe, &m)) {
        all.push_back({m.m_iCallback, std::vector<uint8_t>(m.m_pubParam, m.m_pubParam + m.m_cubParam)});
        done(pipe);
    }
    return all;
}

class Listener : public CCallbackBase {
public:
    explicit Listener(int size) : size_(size) {}
    void Run(void *p) override
    {
        plain++;
        data.assign(static_cast<uint8_t *>(p), static_cast<uint8_t *>(p) + size_);
    }
    void Run(void *p, bool failed, SteamAPICall_t call) override
    {
        results++;
        last_failed = failed;
        last_call = call;
        if (p)
            data.assign(static_cast<uint8_t *>(p), static_cast<uint8_t *>(p) + size_);
    }
    int GetCallbackSizeBytes() override { return size_; }
    int plain = 0, results = 0;
    bool last_failed = false;
    SteamAPICall_t last_call = 0;
    std::vector<uint8_t> data;

private:
    int size_;
};

// ---- the tests ---------------------------------------------------------------------------------------

static void test_no_proxy()
{
    std::string msg;
    int r = init_through_shim(&msg);
    check(r == k_ESteamAPIInitResult_NoSteamClient && msg.find("not reachable") != std::string::npos,
          "no proxy: init fails with NoSteamClient and says why", msg);
    check(!shim<bool (*)()>("SteamAPI_IsSteamRunning")(), "no proxy: SteamAPI_IsSteamRunning is false");
    check(shim<void *(*)()>("SteamAPI_SteamUser_v023")() == nullptr, "no proxy: an interface accessor returns NULL");
    check(shim<int (*)()>("lanner_steam_status")() == 0, "no proxy: status is never-connected");
}

static void test_steam_absent()
{
    pid_t p = start_proxy(g_sock, true, false);
    std::string msg;
    int r = init_through_shim(&msg);
    check(r == k_ESteamAPIInitResult_NoSteamClient && msg == "mock: no Steam client is running",
          "proxy up, Steam absent: init returns the library's own failure and message", msg);
    stop_proxy(p);
}

static void *test_init(bool quiet = false)
{
    std::string msg, expect;
    int r = init_through_shim(&msg);
    SteamErrMsg direct;
    memset(direct, 0, sizeof direct);
    mockfn<ESteamAPIInitResult (*)(const char *, SteamErrMsg *)>("SteamInternal_SteamAPI_Init")(kVersions, &direct);
    expect = direct;
    void *self = shim<void *(*)()>("SteamAPI_SteamUser_v023")();
    void *self_direct = mockfn<void *(*)()>("SteamAPI_SteamUser_v023")();
    if (!quiet) {
        check(r == k_ESteamAPIInitResult_OK && msg == expect,
              "init: result and message come from the library; the interface version list arrives intact", msg);
        check(self && self == self_direct, "an interface accessor returns the library's pointer as the handle");
    }
    return self;
}

static void test_roundtrips(void *self, int iterations, bool bench_only)
{
    std::map<std::string, std::pair<int, int>> by_class;
    int functions = 0, bad = 0, calls = 0;
    std::string first;
    for (unsigned i = 0; i < g_roundtrip_count && !bench_only; i++) {
        const RoundTrip &t = g_roundtrips[i];
        int failed = 0;
        for (int it = 0; it < iterations; it++) {
            Tc tc;
            tc.seed = 0x1234567ull * (t.mid + 1) + static_cast<uint64_t>(it) * 977;
            tc.self = self;
            tc.shim_fn = g_shim_fn.data();
            tc.mock_fn = g_mock_fn.data();
            tc.name = t.name;
            tc.settle_fn = settle_and_read_trace;
            tc.local_hash_fn = local_last_hash;
            t.fn(tc);
            calls++;
            if (tc.failures && !failed++ && first.empty())
                first = tc.first_failure;
        }
        functions++;
        bad += failed ? 1 : 0;
        std::string classes = t.classes;
        size_t at = 0;
        while (at < classes.size()) {
            size_t sp = classes.find(' ', at);
            std::string c = classes.substr(at, sp == std::string::npos ? std::string::npos : sp - at);
            by_class[c].first++;
            by_class[c].second += failed ? 1 : 0;
            at = sp == std::string::npos ? classes.size() : sp + 1;
        }
    }
    if (bench_only)
        return;
    char line[256];
    snprintf(line, sizeof line, "%d functions x %d random calls each = %d calls; %d functions differ", functions,
             iterations, calls, bad);
    check(bad == 0 && functions == static_cast<int>(g_roundtrip_count),
          "round trip of every generated function (shim -> socket -> proxy -> library) matches a direct call",
          std::string(line) + (first.empty() ? "" : "; first: " + first));
    g_report += "\"roundtrip\":{\"functions\":" + std::to_string(functions) + ",\"calls\":" + std::to_string(calls) +
                ",\"functions_failed\":" + std::to_string(bad) + ",\"classes\":{";
    bool comma = false;
    for (auto &c : by_class) {
        snprintf(line, sizeof line, "  parameter class %-12s %4d functions, %d failed", c.first.c_str(), c.second.first,
                 c.second.second);
        puts(line);
        g_report += std::string(comma ? "," : "") + "\"" + c.first + "\":[" + std::to_string(c.second.first) + "," +
                    std::to_string(c.second.second) + "]";
        comma = true;
    }
    g_report += "}},";
}

static bool same_message(SteamNetworkingMessage_t *a, SteamNetworkingMessage_t *b)
{
    lanner::Pod<SteamNetworkingMessage_t> x, y;
    memcpy(x.b, static_cast<void *>(a), sizeof x.b);
    memcpy(y.b, static_cast<void *>(b), sizeof y.b);
    for (auto *m : {&x.v(), &y.v()}) {
        m->m_pData = nullptr;
        m->m_pfnFreeData = nullptr;
        m->m_pfnRelease = nullptr;
    }
    return memcmp(x.b, y.b, sizeof x.b) == 0 && a->m_cbSize == b->m_cbSize &&
           memcmp(a->m_pData, b->m_pData, static_cast<size_t>(a->m_cbSize)) == 0;
}

static void test_messages(void *self)
{
    typedef int (*recv_fn)(void *, uint32, SteamNetworkingMessage_t **, int);
    const char *names[3] = {"SteamAPI_ISteamNetworkingSockets_ReceiveMessagesOnConnection",
                            "SteamAPI_ISteamNetworkingSockets_ReceiveMessagesOnPollGroup",
                            "SteamAPI_ISteamNetworkingMessages_ReceiveMessagesOnChannel"};
    auto rel_s = shim<void (*)(SteamNetworkingMessage_t *)>("SteamAPI_SteamNetworkingMessage_t_Release");
    auto rel_m = mockfn<void (*)(SteamNetworkingMessage_t *)>("SteamAPI_SteamNetworkingMessage_t_Release");
    bool ok = true;
    int total = 0;
    for (int k = 0; k < 3; k++) {
        auto fs = shim<recv_fn>(names[k]);
        auto fm = mockfn<recv_fn>(names[k]);
        for (uint32 source = 0; source < 40; source++) {
            int max = 1 + static_cast<int>(source % 4);
            SteamNetworkingMessage_t *a[8] = {nullptr}, *b[8] = {nullptr};
            int ns = fs(self, source, a, max), nm = fm(self, source, b, max);
            ok = ok && ns == nm;
            for (int i = 0; i < ns && i < nm; i++) {
                ok = ok && same_message(a[i], b[i]);
                rel_s(a[i]);
                rel_m(b[i]);
                total++;
            }
        }
    }
    check(ok && total > 0, "received network messages: struct, payload and count match; both sides release",
          std::to_string(total) + " messages");
}

static void test_callbacks(void *self)
{
    HSteamPipe pipe = shim<HSteamPipe (*)()>("SteamAPI_GetHSteamPipe")();
    shim<void (*)()>("SteamAPI_ManualDispatch_Init")();
    drain(g_shim, pipe);
    drain(g_mockh, pipe);

    write_control("post 1234 42 64\npost 5678 7 0\npost 91011 9 4096\n");
    std::vector<Got> got = drain(g_shim, pipe);
    bool ok = got.size() == 3 && got[0].id == 1234 && got[0].data == posted(42, 64) && got[1].id == 5678 &&
              got[1].data.empty() && got[2].id == 91011 && got[2].data == posted(9, 4096);
    check(ok, "manual dispatch: callbacks posted by the library arrive in order with their exact bytes",
          std::to_string(got.size()) + " callbacks");

    // a call result: the same asynchronous call through the shim and directly
    typedef SteamAPICall_t (*find_fn)(void *, const char *);
    typedef bool (*res_fn)(HSteamPipe, SteamAPICall_t, void *, int, int, bool *);
    SteamAPICall_t hs = shim<find_fn>("SteamAPI_ISteamUserStats_FindLeaderboard")(self, "daily");
    SteamAPICall_t hm = mockfn<find_fn>("SteamAPI_ISteamUserStats_FindLeaderboard")(self, "daily");
    std::vector<Got> cs = drain(g_shim, pipe), cm = drain(g_mockh, pipe);
    LeaderboardFindResult_t rs, rm;
    memset(&rs, 0, sizeof rs);
    memset(&rm, 0, sizeof rm);
    bool fs = false, fm = false;
    bool gs = shim<res_fn>("SteamAPI_ManualDispatch_GetAPICallResult")(pipe, hs, &rs, sizeof rs,
                                                                       LeaderboardFindResult_t::k_iCallback, &fs);
    bool gm = mockfn<res_fn>("SteamAPI_ManualDispatch_GetAPICallResult")(pipe, hm, &rm, sizeof rm,
                                                                         LeaderboardFindResult_t::k_iCallback, &fm);
    ok = hs == hm && cs.size() == 1 && cm.size() == 1 && cs[0].id == SteamAPICallCompleted_t::k_iCallback &&
         cs[0].data == cm[0].data && gs && gm && fs == fm && memcmp(&rs, &rm, sizeof rs) == 0;
    char detail[160];
    snprintf(detail, sizeof detail, "handles %d, notices %zu/%zu, fetched %d/%d, failed flags %d/%d", hs == hm, cs.size(),
             cm.size(), gs, gm, fs, fm);
    check(ok, "call result: completion notice, result bytes and failure flag match a direct call", detail);
    bool again = shim<res_fn>("SteamAPI_ManualDispatch_GetAPICallResult")(pipe, hs, &rs, sizeof rs,
                                                                          LeaderboardFindResult_t::k_iCallback, &fs);
    check(!again, "call result: a result is handed out once");

    // the registered-callback path (SteamAPI_RunCallbacks with CCallbackBase objects)
    auto reg = shim<void (*)(CCallbackBase *, int)>("SteamAPI_RegisterCallback");
    auto unreg = shim<void (*)(CCallbackBase *)>("SteamAPI_UnregisterCallback");
    auto reg_res = shim<void (*)(CCallbackBase *, SteamAPICall_t)>("SteamAPI_RegisterCallResult");
    auto run = shim<void (*)()>("SteamAPI_RunCallbacks");
    Listener plain(48), result(sizeof(LeaderboardFindResult_t));
    reg(&plain, 4321);
    write_control("post 4321 5 48\npost 4322 6 8\n");
    hs = shim<find_fn>("SteamAPI_ISteamUserStats_FindLeaderboard")(self, "weekly");
    hm = mockfn<find_fn>("SteamAPI_ISteamUserStats_FindLeaderboard")(self, "weekly");
    reg_res(&result, hs);
    run();
    drain(g_mockh, pipe);
    mockfn<res_fn>("SteamAPI_ManualDispatch_GetAPICallResult")(pipe, hm, &rm, sizeof rm,
                                                               LeaderboardFindResult_t::k_iCallback, &fm);
    ok = plain.plain == 1 && plain.data == posted(5, 48) && result.results == 1 && result.last_call == hs &&
         result.last_failed == fm && memcmp(result.data.data(), &rm, sizeof rm) == 0;
    check(ok, "registered callbacks: SteamAPI_RunCallbacks runs the listener and the call-result object");
    unreg(&plain);
    write_control("post 4321 5 48\n");
    run();
    check(plain.plain == 1, "registered callbacks: an unregistered listener is not called");
}

static void test_pump_budget(void *self)
{
    HSteamPipe pipe = shim<HSteamPipe (*)()>("SteamAPI_GetHSteamPipe")();
    auto run = shim<void (*)(HSteamPipe)>("SteamAPI_ManualDispatch_RunFrame");
    auto logged = shim<bool (*)(void *)>("SteamAPI_ISteamUser_BLoggedOn");
    drain(g_shim, pipe);
    write_control("sleep 400\npost 999 1 8\n");
    double t0 = now_us();
    run(pipe);
    double frame_ms = (now_us() - t0) / 1000;
    bool early = !drain(g_shim, pipe, false).empty();
    t0 = now_us();
    logged(self);
    double other_ms = (now_us() - t0) / 1000;
    bool arrived = false;
    double waited = 0;
    for (int i = 0; i < 200 && !arrived; i++) {
        nap_ms(10);
        double f0 = now_us();
        std::vector<Got> g = drain(g_shim, pipe);
        waited = std::max(waited, (now_us() - f0) / 1000);
        arrived = g.size() == 1 && g[0].id == 999 && g[0].data == posted(1, 8);
    }
    char line[200];
    snprintf(line, sizeof line, "library stalls 400 ms; the frame returned in %.1f ms, later frames in at most %.1f ms, "
             "another call took %.2f ms", frame_ms, waited, other_ms);
    check(frame_ms < 100 && waited < 100 && !early && arrived && other_ms < 100,
          "callback pump: a stalled Steam does not hold a frame; the batch arrives on a later frame", line);
}

static void test_threads(void *self)
{
    std::atomic<int> bad{0}, calls{0};
    std::vector<std::thread> ts;
    for (int t = 0; t < 8; t++)
        ts.emplace_back([&, t] {
            for (int i = 0; i < 400; i++) {
                const RoundTrip &rt = g_roundtrips[(static_cast<unsigned>(t) * 7919u + static_cast<unsigned>(i) * 104729u) % g_roundtrip_count];
                if (rt.oneway)
                    continue;
                Tc tc;
                tc.seed = static_cast<uint64_t>(t) * 1000003 + static_cast<uint64_t>(i);
                tc.self = self;
                tc.shim_fn = g_shim_fn.data();
                tc.mock_fn = g_mock_fn.data();
                tc.name = rt.name;
                tc.settle_fn = nullptr;
                tc.local_hash_fn = nullptr;
                rt.fn(tc);
                calls++;
                bad += tc.failures ? 1 : 0;
            }
        });
    for (auto &t : ts)
        t.join();
    check(bad == 0, "8 threads calling at once, each on its own connection",
          std::to_string(calls.load()) + " calls, " + std::to_string(bad.load()) + " differ");
}

static void test_fuzz(pid_t proxy)
{
    uint64_t s = 0xfeedfaceull;
    auto rnd = [&s] {
        s ^= s << 13;
        s ^= s >> 7;
        s ^= s << 17;
        return s;
    };
    int fd = raw_connect(g_sock);
    std::vector<uint8_t> junk(24, 7);
    bool ok = raw_send(fd, 5, 0, junk) && raw_reply(fd) == lanner::kBadRequest;
    check(ok, "robustness: a call before the handshake is refused");
    ok = !raw_hello(fd, lanner::g_protocol ^ 1);
    check(ok, "robustness: a client generated from another SDK or generator revision is refused");
    close(fd);

    fd = raw_connect(g_sock);
    ok = raw_hello(fd, lanner::g_protocol);
    int replies = 0, statuses[5] = {0};
    for (int i = 0; i < 20000 && ok; i++) {
        uint32_t method;
        switch (rnd() % 8) {
        case 0:
            method = static_cast<uint32_t>(rnd());
            break;
        case 1:
            method = 0xFFFF0000u + static_cast<uint32_t>(rnd() % 8);
            break;
        default:
            method = static_cast<uint32_t>(rnd() % g_count);
        }
        if (method == lanner::kOpHello)
            method = 3;
        std::vector<uint8_t> p(rnd() % 3 == 0 ? rnd() % 16 : rnd() % 400);
        for (auto &b : p)
            b = static_cast<uint8_t>(rnd() % 5 == 0 ? 0xff : rnd());
        bool oneway = rnd() % 8 == 0;
        ok = raw_send(fd, method, oneway ? lanner::kFlagOneway : 0, p);
        if (ok && !oneway) {
            int st = raw_reply(fd);
            ok = st >= 0 && st <= 4;
            if (ok)
                statuses[st]++;
            replies++;
        }
    }
    char line[200];
    snprintf(line, sizeof line, "%d replies: %d executed, %d unavailable, %d bad request, %d bad handle, %d unknown method",
             replies, statuses[0], statuses[1], statuses[2], statuses[3], statuses[4]);
    check(ok && kill(proxy, 0) == 0, "robustness: 20000 random frames, every one answered, the proxy stays up", line);
    close(fd);

    fd = raw_connect(g_sock);
    raw_hello(fd, lanner::g_protocol);
    raw_send(fd, 3, 0, {}, 0xF0000000u, true);
    bool closed = raw_reply(fd) == -1;
    close(fd);
    fd = raw_connect(g_sock);
    raw_hello(fd, lanner::g_protocol);
    raw_send(fd, 3, 0, std::vector<uint8_t>(10, 1), 5000, true);
    close(fd);
    nap_ms(50);
    check(closed && kill(proxy, 0) == 0,
          "robustness: an oversized length closes that connection; a truncated frame and a hang-up do no harm");
}

static void test_disconnect()
{
    auto logged = shim<bool (*)(void *)>("SteamAPI_ISteamUser_BLoggedOn");
    auto status = shim<int (*)()>("lanner_steam_status");
    pid_t p = start_proxy(g_sock, false, false);
    void *self = test_init(true);
    std::atomic<bool> stop{false};
    std::atomic<long> n{0};
    std::thread hammer([&] {
        while (!stop) {
            logged(self);
            n++;
        }
    });
    nap_ms(100);
    long before = n;
    stop_proxy(p, SIGKILL);
    nap_ms(200);
    long after_kill = n;
    double t0 = now_us();
    for (int i = 0; i < 10000; i++)
        logged(self);
    double per_call = (now_us() - t0) / 10000;
    stop = true;
    hammer.join();
    char line[200];
    snprintf(line, sizeof line, "%ld calls before the kill, %ld more after it; a call on a lost proxy takes %.2f us",
             before, after_kill - before, per_call);
    check(before > 0 && after_kill > before && status() == 2 && per_call < 50 &&
              !shim<bool (*)()>("SteamAPI_IsSteamRunning")(),
          "disconnect: the proxy is killed mid-call; calls return zero at once, nothing hangs or crashes", line);
    HSteamPipe pipe = 1;
    shim<void (*)(HSteamPipe)>("SteamAPI_ManualDispatch_RunFrame")(pipe);
    shim<void (*)()>("SteamAPI_RunCallbacks")();
    check(true, "disconnect: RunCallbacks on a lost proxy returns");

    p = start_proxy(g_sock, false, false);
    self = test_init(true);
    check(self && status() == 1 && (logged(self), true), "disconnect: a new proxy and a new init bring Steam back");
    stop_proxy(p);
}

static void test_lifecycle()
{
    std::string sock = g_dir + "/life.sock";
    unlink(g_events.c_str());
    pid_t p = start_proxy(sock, false, false);
    pid_t child = fork();
    if (child == 0) {
        execl("/proc/self/exe", "steam-roundtrip", "--child", "quit", g_shim_path.c_str(), sock.c_str(), static_cast<char *>(nullptr));
        _exit(127);
    }
    int child_status = 0;
    waitpid(child, &child_status, 0);
    int code = wait_exit(p, 5000);
    std::string events;
    FILE *f = fopen(g_events.c_str(), "r");
    char line[64];
    while (f && fgets(line, sizeof line, f))
        events += line;
    if (f)
        fclose(f);
    struct stat st;
    check(WIFEXITED(child_status) && WEXITSTATUS(child_status) == 0 && code == 0 && events == "init\nshutdown\n" &&
              stat(sock.c_str(), &st) != 0,
          "lifecycle: the game exits without SteamAPI_Shutdown; the proxy shuts Steam down, removes its socket and exits 0",
          "proxy exit " + std::to_string(code));
    if (code == -1)
        stop_proxy(p, SIGKILL);

    p = start_proxy(g_dir + "/idle.sock", false, false, "300");
    code = wait_exit(p, 5000);
    check(code == 3, "lifecycle: a proxy no game connects to exits with status 3", "exit " + std::to_string(code));
    if (code == -1)
        stop_proxy(p, SIGKILL);
}


// ---- more helpers ------------------------------------------------------------------------------------

static std::string read_file(const std::string &path)
{
    std::string out;
    FILE *f = fopen(path.c_str(), "r");
    char buf[4096];
    size_t n;
    while (f && (n = fread(buf, 1, sizeof buf, f)) > 0)
        out.append(buf, n);
    if (f)
        fclose(f);
    return out;
}

// "lanner-steam-proxy: census: 8159 SteamAPI_GetHSteamPipe" -> 8159 (0 if the method never appears)
static long census(const std::string &log, const std::string &method)
{
    size_t at = 0;
    while ((at = log.find("census: ", at)) != std::string::npos) {
        at += 8;
        char *end;
        long n = strtol(log.c_str() + at, &end, 10);
        if (end != log.c_str() + at && *end == ' ' && log.compare(end - log.c_str() + 1, method.size(), method) == 0 &&
            (log.size() == end - log.c_str() + 1 + method.size() || log[end - log.c_str() + 1 + method.size()] == '\n'))
            return n;
    }
    return 0;
}

static bool socket_ready(const std::string &sock)
{
    int fd = raw_connect(sock);
    if (fd < 0)
        return false;
    close(fd);
    return true;
}

static bool pid_gone(pid_t pid)
{
    char path[64];
    snprintf(path, sizeof path, "/proc/%ld/stat", static_cast<long>(pid));
    std::string st = read_file(path);
    if (st.empty())
        return true;
    size_t close_paren = st.rfind(')');
    return close_paren != std::string::npos && st.size() > close_paren + 2 && st[close_paren + 2] == 'Z';
}

static bool pid_absent(pid_t pid)  // not even a zombie: reaped
{
    char path[64];
    snprintf(path, sizeof path, "/proc/%ld/stat", static_cast<long>(pid));
    return access(path, F_OK) != 0;
}

static void reset_proxy_env(const char *log = "proxy.log")
{
    g_proxy_env.clear();
    g_proxy_log_name = log;
}

// ---- item 1: interfaces fetched the way Steamworks.NET fetches them --------------------------------------

static void test_probe_interfaces()
{
    if (g_probe_path.empty())
        return;
    g_proxy_env = {{"LANNER_STEAM_CENSUS", "1"}};
    g_proxy_log_name = "probe-proxy.log";
    unlink((g_dir + "/probe-proxy.log").c_str());
    std::string sock = g_dir + "/probe.sock";
    pid_t proxy = start_proxy(sock, false, false);
    pid_t child = fork();
    if (child == 0) {
        setenv("LANNER_STEAM_SOCKET", sock.c_str(), 1);
        unsetenv("SteamAppId");
        int out = open((g_dir + "/probe.out").c_str(), O_WRONLY | O_CREAT | O_TRUNC, 0600);
        dup2(out, 1);
        execl(g_probe_path.c_str(), "steam-init-probe", g_shim_path.c_str(), static_cast<char *>(nullptr));
        _exit(127);
    }
    int st = 0;
    waitpid(child, &st, 0);
    int code = wait_exit(proxy, 5000);
    std::string log = read_file(g_dir + "/probe-proxy.log"), out = read_file(g_dir + "/probe.out");
    long fetched_the_game_way = census(log, "SteamAPI_ISteamClient_GetISteamUtils") +
                                census(log, "SteamAPI_ISteamClient_GetISteamUser") +
                                census(log, "SteamAPI_ISteamClient_GetISteamApps") +
                                census(log, "SteamAPI_ISteamClient_GetISteamRemoteStorage");
    long wrong = census(log, "SteamInternal_FindOrCreateUserInterface");
    check(WIFEXITED(st) && WEXITSTATUS(st) == 0 && code == 0 && out.find("GetAppID") != std::string::npos &&
              census(log, "SteamInternal_CreateInterface") == 1 && fetched_the_game_way == 4 && wrong == 0,
          "probe: it gets its four interfaces through ISteamClient_GetISteam* off SteamInternal_CreateInterface, as "
          "Steamworks.NET does, and never through FindOrCreateUserInterface (the lab-6 wrong-slot mistake)",
          "GetISteam* x" + std::to_string(fetched_the_game_way) + ", FindOrCreateUserInterface x" + std::to_string(wrong) +
              ", probe exit " + std::to_string(WEXITSTATUS(st)));
    if (code == -1)
        stop_proxy(proxy, SIGKILL);
    reset_proxy_env();
}

// The ISteamClient the game gets must be laid out for the library's flat GetISteam* functions (SteamClient023): those are thunks
// through the 023 vtable slot of the method, and the real client serves the version it is asked for. The test double's client
// objects have the real layouts of 017, 021 and 023 (LANNER_MOCK_CLIENT_LAYOUT) and report which method each flat call ran.
// Lab 7: the proxy handed out the library's own SteamClient(), a 017 object, and three init-time fetches ran another method.
struct ClientRun {
    std::string events;
    int ok = 0, wrong = 0;
    std::vector<std::string> wrong_lines;
};

static ClientRun run_client_fetches(const char *label, const char *forced_version)
{
    g_proxy_env = {{"LANNER_MOCK_CLIENT_LAYOUT", "1"}};
    if (forced_version)
        g_proxy_env.push_back({"LANNER_STEAM_CLIENT_VERSION", forced_version});
    g_proxy_log_name = std::string("client-") + label + ".log";
    unlink((g_dir + "/" + g_proxy_log_name).c_str());
    unlink(g_events.c_str());
    pid_t p = start_proxy(g_sock, false, false);
    test_init(true);
    typedef void *(*get_fn)(void *, HSteamUser, HSteamPipe, const char *);
    typedef void *(*utils_fn)(void *, HSteamPipe, const char *);
    auto create = shim<void *(*)(const char *)>("SteamInternal_CreateInterface");
    void *client = create("SteamClient021");  // what Steamworks.NET 2024.8.0 asks for
    static const char *const names[] = {"User", "Friends", "Matchmaking", "MatchmakingServers", "UserStats", "Apps",
                                        "Networking", "RemoteStorage", "Screenshots", "HTTP", "UGC", "Music", "HTMLSurface",
                                        "Inventory", "Video", "ParentalSettings", "Input", "Parties", "RemotePlay"};
    for (const char *n : names)
        shim<get_fn>((std::string("SteamAPI_ISteamClient_GetISteam") + n).c_str())(client, 1, 1, "x");
    shim<utils_fn>("SteamAPI_ISteamClient_GetISteamUtils")(client, 1, "x");
    stop_proxy(p);
    ClientRun r;
    r.events = read_file(g_events);
    size_t at = 0;
    while (at < r.events.size()) {
        size_t nl = r.events.find('\n', at);
        std::string line = r.events.substr(at, nl == std::string::npos ? std::string::npos : nl - at);
        at = nl == std::string::npos ? r.events.size() : nl + 1;
        if (line.rfind("client-get ", 0) != 0)
            continue;
        (line.size() > 3 && line.compare(line.size() - 3, 3, " ok") == 0 ? r.ok : r.wrong)++;
        if (line.compare(line.size() - 3, 3, " ok") != 0)
            r.wrong_lines.push_back(line);
    }
    reset_proxy_env();
    return r;
}

static bool has_line(const ClientRun &r, const std::string &s)
{
    for (auto &l : r.wrong_lines)
        if (l.find(s) != std::string::npos)
            return true;
    return false;
}

static void test_client_interface()
{
    ClientRun good = run_client_fetches("default", nullptr);
    check(good.ok == 20 && good.wrong == 0 && good.events.find("client-create SteamClient023") != std::string::npos &&
              good.events.find("client-create SteamClient021") == std::string::npos &&
              good.events.find("client-create SteamClient017") == std::string::npos,
          "client: the game asks for SteamClient021; the proxy creates SteamClient023 (the library's flat functions' layout) and all "
          "20 GetISteam* fetches run the method they name",
          std::to_string(good.ok) + " ok, " + std::to_string(good.wrong) + " wrong");

    // teeth 1: the lab-7 behaviour, the library's own SteamClient() (a 017 object)
    ClientRun old17 = run_client_fetches("v017", "SteamClient017");
    check(old17.wrong > 0 && has_line(old17, "GetISteamMusic landed GetISteamUGC") &&
              has_line(old17, "GetISteamHTMLSurface landed GetISteamAppList") &&
              has_line(old17, "GetISteamParties landed GetISteamVideo"),
          "client: on a SteamClient017 object (what the library's SteamClient() is) the same fetches run other methods: Music -> UGC, "
          "HTMLSurface -> AppList, Parties -> Video, the three \"Missing interface adapter\" lines of lab 7 (so this test has teeth)",
          std::to_string(old17.wrong) + " wrong");
    // teeth 2: lab 6, the game's own SteamClient021
    ClientRun old21 = run_client_fetches("v021", "SteamClient021");
    check(old21.wrong > 0 && has_line(old21, "GetISteamHTMLSurface landed GetISteamMusic") &&
              has_line(old21, "GetISteamHTTP landed BShutdownIfAllPipesClosed"),
          "client: on a SteamClient021 object the fetches run other methods too (lab 6: Music, HTMLSurface, HTTP, Inventory, ...)",
          std::to_string(old21.wrong) + " wrong");

    // other versions go to the library's CreateInterface as asked
    pid_t p = start_proxy(g_sock, false, false);
    test_init(true);
    auto create = shim<void *(*)(const char *)>("SteamInternal_CreateInterface");
    auto create_m = mockfn<void *(*)(const char *)>("SteamInternal_CreateInterface");
    void *utils = create("SteamUtils010");
    check(utils && utils == create_m("SteamUtils010"), "client: any other version string goes to the library's CreateInterface as asked");
    stop_proxy(p);
}

// ---- item 2: the shim's caches -------------------------------------------------------------------------

static void test_cache()
{
    auto running = shim<bool (*)()>("SteamAPI_IsSteamRunning");
    auto pipe_fn = shim<HSteamPipe (*)()>("SteamAPI_GetHSteamPipe");
    auto set_cache = shim<void (*)(int, long)>("lanner_steam_set_cache");
    auto shutdown = shim<void (*)()>("SteamAPI_Shutdown");
    auto status = shim<int (*)()>("lanner_steam_status");
    auto run_callbacks = shim<void (*)()>("SteamAPI_RunCallbacks");
    g_proxy_env = {{"LANNER_STEAM_CENSUS", "1"}};
    g_proxy_log_name = "cache-proxy.log";
    unlink((g_dir + "/cache-proxy.log").c_str());
    pid_t p = start_proxy(g_sock, false, false);
    set_cache(1, 250);
    test_init(true);
    HSteamPipe first_pipe = pipe_fn();
    int same = 0, truth = 0;
    for (int i = 0; i < 1000; i++) {
        same += pipe_fn() == first_pipe;
        truth += running();
    }
    check(same == 1000 && truth == 1000 && first_pipe != 0,
          "cache: 1000 GetHSteamPipe and IsSteamRunning calls return what Steam answered");
    nap_ms(320);  // longer than the 250 ms life of an IsSteamRunning answer
    running();
    shutdown();
    test_init(true);  // a new init is a new pipe: the old answer must not be served
    pipe_fn();
    for (int i = 0; i < 100; i++) {
        pipe_fn();
        running();
    }
    // proxy death: the next callback pump notices, and nothing cached outlives the connection
    nap_ms(10);
    kill(p, SIGKILL);
    waitpid(p, nullptr, 0);
    run_callbacks();
    bool lost_ok = status() == 2 && !running() && pipe_fn() == 0;
    check(lost_ok, "cache: after the proxy is gone, a callback pump drops every cached answer (IsSteamRunning false, pipe 0)");
    // a replacement proxy and a new init: asked again, answered again
    p = start_proxy(g_sock, false, false);
    test_init(true);
    check(status() == 1 && running() && pipe_fn() == first_pipe, "cache: a new proxy and init are asked afresh");
    stop_proxy(p);
    std::string log = read_file(g_dir + "/cache-proxy.log");
    long n_run = census(log, "SteamAPI_IsSteamRunning"), n_pipe = census(log, "SteamAPI_GetHSteamPipe");
    check(n_run == 1 && n_pipe == 1, "cache: the replacement proxy is asked once for each, not once per call",
          "IsSteamRunning " + std::to_string(n_run) + ", GetHSteamPipe " + std::to_string(n_pipe) + " round trips");
    reset_proxy_env();
}

// the same loop with the caches off and on, for the benchmark and for the invalidation proof by counting
static void test_cache_counts()
{
    auto running = shim<bool (*)()>("SteamAPI_IsSteamRunning");
    auto pipe_fn = shim<HSteamPipe (*)()>("SteamAPI_GetHSteamPipe");
    auto set_cache = shim<void (*)(int, long)>("lanner_steam_set_cache");
    auto shutdown = shim<void (*)()>("SteamAPI_Shutdown");
    g_proxy_env = {{"LANNER_STEAM_CENSUS", "1"}};
    g_proxy_log_name = "cache2-proxy.log";
    unlink((g_dir + "/cache2-proxy.log").c_str());
    std::string sock = g_dir + "/cache2.sock";
    pid_t p = start_proxy(g_sock, false, false);
    set_cache(1, 250);
    test_init(true);
    for (int i = 0; i < 1000; i++) {
        pipe_fn();
        running();
    }
    nap_ms(320);
    running();
    shutdown();
    test_init(true);
    for (int i = 0; i < 1000; i++) {
        pipe_fn();
        running();
    }
    set_cache(0, 0);  // off: every call goes to Steam
    for (int i = 0; i < 50; i++) {
        pipe_fn();
        running();
    }
    set_cache(1, 250);
    shutdown();
    stop_proxy(p);
    std::string log = read_file(g_dir + "/cache2-proxy.log");
    long n_run = census(log, "SteamAPI_IsSteamRunning"), n_pipe = census(log, "SteamAPI_GetHSteamPipe");
    // IsSteamRunning: 1 (first) + 1 (after the TTL) + 1 (after the re-init) + 50 (cache off) = 53
    // GetHSteamPipe:  1 (first) + 1 (after the re-init) + 50 (cache off) = 52
    check(n_run == 53 && n_pipe == 52,
          "cache: exactly one Steam round trip per answer's life: first call, after the 250 ms TTL, after a re-init; "
          "all 100 calls with the cache off go through",
          "IsSteamRunning " + std::to_string(n_run) + " (want 53), GetHSteamPipe " + std::to_string(n_pipe) + " (want 52)");
    reset_proxy_env();
}

// ---- item 5: what the shim answers itself ----------------------------------------------------------------

static void test_local_answers()
{
    // The explicit list. Adding a function to annotations.LOCAL_ANSWERS (or LOCAL_ONLY) without adding it here fails.
    static const char *expected[] = {
        "SteamAPI_ISteamFriends_ActivateGameOverlay",
        "SteamAPI_ISteamFriends_ActivateGameOverlayInviteDialog",
        "SteamAPI_ISteamFriends_ActivateGameOverlayInviteDialogConnectString",
        "SteamAPI_ISteamFriends_ActivateGameOverlayRemotePlayTogetherInviteDialog",
        "SteamAPI_ISteamFriends_ActivateGameOverlayToStore",
        "SteamAPI_ISteamFriends_ActivateGameOverlayToUser",
        "SteamAPI_ISteamFriends_ActivateGameOverlayToWebPage",
        "SteamAPI_ISteamUtils_BOverlayNeedsPresent",
        "SteamAPI_ISteamUtils_DismissFloatingGamepadTextInput",
        "SteamAPI_ISteamUtils_DismissGamepadTextInput",
        "SteamAPI_ISteamUtils_IsOverlayEnabled",
        "SteamAPI_ISteamUtils_SetOverlayNotificationInset",
        "SteamAPI_ISteamUtils_SetOverlayNotificationPosition",
        "SteamAPI_ISteamUtils_ShowFloatingGamepadTextInput",
        "SteamAPI_ISteamUtils_ShowGamepadTextInput",
        "SteamAPI_UseBreakpadCrashHandler",
        "SteamAPI_WriteMiniDump",
    };
    std::set<std::string> want(std::begin(expected), std::end(expected)), have;
    for (uint32_t i = 0; i < g_count; i++)
        if (lanner::g_local_why[i])
            have.insert(g_names[i]);
    std::string diff;
    for (auto &n : have)
        if (!want.count(n))
            diff += " unexpected:" + n;
    for (auto &n : want)
        if (!have.count(n))
            diff += " missing:" + n;
    check(have == want, "local answers: the functions the shim answers itself are exactly the documented list of 17", diff);

    g_proxy_env = {{"LANNER_STEAM_CENSUS", "1"}};
    g_proxy_log_name = "local-proxy.log";
    unlink((g_dir + "/local-proxy.log").c_str());
    pid_t p = start_proxy(g_sock, false, false);
    void *self = test_init(true);
    auto overlay = shim<bool (*)(void *)>("SteamAPI_ISteamUtils_IsOverlayEnabled");
    auto needs = shim<bool (*)(void *)>("SteamAPI_ISteamUtils_BOverlayNeedsPresent");
    auto page = shim<void (*)(void *, const char *, int)>("SteamAPI_ISteamFriends_ActivateGameOverlayToWebPage");
    auto invite = shim<void (*)(void *, uint64)>("SteamAPI_ISteamFriends_ActivateGameOverlayInviteDialog");
    auto keyboard = shim<bool (*)(void *, int, int, int, int, int)>("SteamAPI_ISteamUtils_ShowFloatingGamepadTextInput");
    auto big = shim<bool (*)(void *)>("SteamAPI_ISteamUtils_IsSteamInBigPictureMode");
    bool answered = !overlay(self) && !needs(self) && !keyboard(self, 0, 0, 0, 10, 10);
    page(self, "https://example.invalid/", 0);
    invite(self, 0x110000100000001ull);
    big(self);  // a question about the Steam client, not about this process: it is asked
    stop_proxy(p);
    std::string log = read_file(g_dir + "/local-proxy.log");
    long leaked = census(log, "SteamAPI_ISteamUtils_IsOverlayEnabled") + census(log, "SteamAPI_ISteamUtils_BOverlayNeedsPresent") +
                  census(log, "SteamAPI_ISteamFriends_ActivateGameOverlayToWebPage") +
                  census(log, "SteamAPI_ISteamFriends_ActivateGameOverlayInviteDialog") +
                  census(log, "SteamAPI_ISteamUtils_ShowFloatingGamepadTextInput");
    check(answered && leaked == 0 && census(log, "SteamAPI_ISteamUtils_IsSteamInBigPictureMode") == 1,
          "local answers: IsOverlayEnabled, BOverlayNeedsPresent and the keyboards say no, the ActivateGameOverlay* calls do "
          "nothing, none of them reaches Steam; a Steam-client question (Big Picture) still does",
          "forwarded " + std::to_string(leaked));
    reset_proxy_env();
}

// ---- the pad with Steam present (docs/direct/input-2.md) -----------------------------------------------------

static std::string hex_of(const void *p, size_t n)
{
    std::string out;
    char b[3];
    for (size_t i = 0; i < n; i++) {
        snprintf(b, sizeof b, "%02x", static_cast<const unsigned char *>(p)[i]);
        out += b;
    }
    return out;
}

// Steam tells the game "your overlay is open" (GameOverlayActivated_t, active 1) about the proxy process. The game
// then stops reading every controller and hotkey. By default the shim does not hand that callback on; with
// LANNER_STEAM_OVERLAY_NOTICES=pass it arrives byte for byte. Nothing else is filtered.
static void test_overlay_notices()
{
    // The explicit list (annotations.DROPPED_CALLBACKS): one callback.
    check(GameOverlayActivated_t::k_iCallback == 331, "overlay notices: GameOverlayActivated_t is callback 331");
    g_proxy_env = {{"LANNER_STEAM_CENSUS", "1"}};
    g_proxy_log_name = "overlay-proxy.log";
    unlink((g_dir + "/overlay-proxy.log").c_str());
    pid_t p = start_proxy(g_sock, false, false);
    test_init(true);
    auto set = reinterpret_cast<void (*)(int, int)>(dlsym(g_shim, "lanner_steam_set_switches"));
    auto reg = shim<void (*)(CCallbackBase *, int)>("SteamAPI_RegisterCallback");
    auto unreg = shim<void (*)(CCallbackBase *)>("SteamAPI_UnregisterCallback");
    auto run = shim<void (*)()>("SteamAPI_RunCallbacks");
    HSteamPipe pipe = shim<HSteamPipe (*)()>("SteamAPI_GetHSteamPipe")();
    shim<void (*)()>("SteamAPI_ManualDispatch_Init")();
    drain(g_shim, pipe);

    GameOverlayActivated_t on, off;
    memset(&on, 0, sizeof on);
    on.m_bActive = 1;
    on.m_nAppID = 2868840;
    on.m_dwOverlayPID = 4242;
    off = on;
    off.m_bActive = 0;
    const std::string post_on = "postbytes 331 " + hex_of(&on, sizeof on) + "\n",
                      post_off = "postbytes 331 " + hex_of(&off, sizeof off) + "\n";

    // default: dropped, on both delivery paths; its neighbours arrive untouched and in order
    set(0, 0);
    write_control("post 1234 42 64\n" + post_on + "post 5678 7 16\n" + post_off + post_on);
    std::vector<Got> got = drain(g_shim, pipe);
    bool manual_drop = got.size() == 2 && got[0].id == 1234 && got[0].data == posted(42, 64) && got[1].id == 5678 &&
                       got[1].data == posted(7, 16);
    Listener overlay(sizeof(GameOverlayActivated_t)), other(48);
    reg(&overlay, GameOverlayActivated_t::k_iCallback);
    reg(&other, 4321);
    write_control(post_on + "post 4321 5 48\n");
    run();
    bool registered_drop = overlay.plain == 0 && other.plain == 1 && other.data == posted(5, 48);
    check(manual_drop && registered_drop,
          "overlay notices: by default GameOverlayActivated_t never reaches the game (manual dispatch and registered "
          "listeners); the callbacks around it arrive in order with their exact bytes",
          "manual " + std::to_string(got.size()) + " callbacks, overlay listener ran " + std::to_string(overlay.plain));

    // pass: delivered as Steam sent it
    set(0, 1);
    write_control(post_on + "post 1234 42 64\n" + post_off);
    got = drain(g_shim, pipe);
    bool manual_pass = got.size() == 3 && got[0].id == 331 && got[0].data.size() == sizeof on &&
                       memcmp(got[0].data.data(), &on, sizeof on) == 0 && got[1].id == 1234 && got[2].id == 331 &&
                       memcmp(got[2].data.data(), &off, sizeof off) == 0;
    write_control(post_on);
    run();
    bool registered_pass = overlay.plain == 1 && overlay.data.size() == sizeof on && memcmp(overlay.data.data(), &on, sizeof on) == 0;
    check(manual_pass && registered_pass,
          "overlay notices: with LANNER_STEAM_OVERLAY_NOTICES=pass the callback arrives byte for byte on both paths",
          "manual " + std::to_string(got.size()) + ", listener ran " + std::to_string(overlay.plain));
    unreg(&overlay);
    unreg(&other);
    set(0, 0);
    stop_proxy(p);
    // the proxy's census names what Steam posted, whatever the shim did with it: 4 + 3 overlay notices, first one active
    std::string log = read_file(g_dir + "/overlay-proxy.log");
    check(log.find("census: first callback 331 (GameOverlayActivated_t, active 1)") != std::string::npos &&
              log.find("census: 7 of callback 331") != std::string::npos,
          "overlay notices: the proxy's census records every GameOverlayActivated_t Steam posted (7, the first active)");
    reset_proxy_env();
}

// LANNER_STEAM_INPUT: steam (default) forwards every ISteamInput call; none answers GetConnectedControllers with 0 in
// the game process and forwards the rest.
static void test_input_switch()
{
    g_proxy_env = {{"LANNER_STEAM_CENSUS", "1"}};
    g_proxy_log_name = "input-proxy.log";
    unlink((g_dir + "/input-proxy.log").c_str());
    pid_t p = start_proxy(g_sock, false, false);
    void *self = test_init(true);
    auto set = reinterpret_cast<void (*)(int, int)>(dlsym(g_shim, "lanner_steam_set_switches"));
    typedef int (*connected_fn)(void *, InputHandle_t *);
    auto connected = shim<connected_fn>("SteamAPI_ISteamInput_GetConnectedControllers");
    auto connected_direct = mockfn<connected_fn>("SteamAPI_ISteamInput_GetConnectedControllers");
    auto set_handle = shim<InputActionSetHandle_t (*)(void *, const char *)>("SteamAPI_ISteamInput_GetActionSetHandle");
    auto run_frame = shim<void (*)(void *, bool)>("SteamAPI_ISteamInput_RunFrame");

    InputHandle_t a[STEAM_INPUT_MAX_COUNT], b[STEAM_INPUT_MAX_COUNT];
    set(0, 0);
    memset(a, 0, sizeof a);
    memset(b, 0, sizeof b);
    int ns = connected(self, a), nm = connected_direct(self, b);
    bool forwarded = ns == nm && memcmp(a, b, sizeof a) == 0;

    set(1, 0);
    memset(a, 0x5a, sizeof a);
    memset(b, 0x5a, sizeof b);
    int none = 0;
    for (int i = 0; i < 50; i++)
        none |= connected(self, a);
    bool untouched = memcmp(a, b, sizeof a) == 0;
    set_handle(self, "Controls");  // the rest of Steam Input is still Steam's
    run_frame(self, false);
    set(0, 0);
    int back = connected(self, a);
    stop_proxy(p);
    std::string log = read_file(g_dir + "/input-proxy.log");
    long n_connected = census(log, "SteamAPI_ISteamInput_GetConnectedControllers"),
         n_handle = census(log, "SteamAPI_ISteamInput_GetActionSetHandle"), n_frame = census(log, "SteamAPI_ISteamInput_RunFrame");
    check(forwarded && back == nm && n_connected == 2,
          "steam input: by default GetConnectedControllers is Steam's answer (count and handles equal a direct call)",
          "shim " + std::to_string(ns) + ", direct " + std::to_string(nm) + ", round trips " + std::to_string(n_connected) + " (want 2)");
    check(none == 0 && untouched && n_handle == 1 && n_frame == 1,
          "steam input: with LANNER_STEAM_INPUT=none GetConnectedControllers answers 0 in the game process (50 calls, no "
          "round trip, the caller's array untouched); GetActionSetHandle and RunFrame still go to Steam",
          "answer " + std::to_string(none) + ", GetActionSetHandle " + std::to_string(n_handle) + ", RunFrame " + std::to_string(n_frame));
    reset_proxy_env();
}

// Lab 7 never exercised the overlay answers (the game never asked: no link was opened). The game's OpenUrl is
// `SteamUtils.IsOverlayEnabled() ? SteamFriends.ActivateGameOverlayToWebPage(url, 0) : OS.ShellOpen(url)` (IL of
// SteamPlatformUtilStrategy.OpenUrl), so what matters is that the first answer is false and that nothing else reaches Steam.
static void test_overlay_paths()
{
    if (g_probe_path.empty())
        return;
    g_proxy_env = {{"LANNER_STEAM_CENSUS", "1"}};
    g_proxy_log_name = "overlay-proxy.log";
    unlink((g_dir + "/overlay-proxy.log").c_str());
    std::string sock = g_dir + "/overlay.sock";
    pid_t proxy = start_proxy(sock, false, false);
    std::string childlog = g_dir + "/overlay-child.log";
    unlink(childlog.c_str());
    pid_t child = fork();
    if (child == 0) {
        int fd = open(childlog.c_str(), O_WRONLY | O_CREAT | O_TRUNC, 0600);
        dup2(fd, 2);
        execl("/proc/self/exe", "steam-roundtrip", "--child", "local", g_shim_path.c_str(), sock.c_str(), static_cast<char *>(nullptr));
        _exit(127);
    }
    int st = 0;
    waitpid(child, &st, 0);
    wait_exit(proxy, 5000);
    std::string shim_log = read_file(childlog), proxy_log = read_file(g_dir + "/overlay-proxy.log");
    static const char *const local[] = {
        "SteamAPI_ISteamUtils_IsOverlayEnabled", "SteamAPI_ISteamUtils_BOverlayNeedsPresent",
        "SteamAPI_ISteamUtils_SetOverlayNotificationPosition", "SteamAPI_ISteamUtils_SetOverlayNotificationInset",
        "SteamAPI_ISteamFriends_ActivateGameOverlay", "SteamAPI_ISteamFriends_ActivateGameOverlayToUser",
        "SteamAPI_ISteamFriends_ActivateGameOverlayToWebPage", "SteamAPI_ISteamFriends_ActivateGameOverlayToStore",
        "SteamAPI_ISteamFriends_ActivateGameOverlayInviteDialog",
        "SteamAPI_ISteamFriends_ActivateGameOverlayInviteDialogConnectString",
        "SteamAPI_ISteamFriends_ActivateGameOverlayRemotePlayTogetherInviteDialog", "SteamAPI_ISteamUtils_ShowGamepadTextInput",
        "SteamAPI_ISteamUtils_ShowFloatingGamepadTextInput", "SteamAPI_ISteamUtils_DismissGamepadTextInput",
        "SteamAPI_ISteamUtils_DismissFloatingGamepadTextInput"};
    int logged_once = 0;
    long leaked = 0;
    std::string missing;
    for (const char *n : local) {
        std::string line = std::string(n) + " is answered in this process";
        size_t first = shim_log.find(line);
        if (first != std::string::npos && shim_log.find(line, first + 1) == std::string::npos)
            logged_once++;
        else
            missing += std::string(" ") + n;
        leaked += census(proxy_log, n);
    }
    check(WIFEXITED(st) && WEXITSTATUS(st) == 0 && logged_once == 15 && leaked == 0,
          "overlay: all 15 overlay and keyboard functions are answered in the game's process (every boolean false, so the game's "
          "OpenUrl takes its OS.ShellOpen fallback), each says so once in the shim log, none reaches Steam",
          "child exit " + std::to_string(WIFEXITED(st) ? WEXITSTATUS(st) : -1) + ", logged once " + std::to_string(logged_once) +
              ", reached Steam " + std::to_string(leaked) + missing);
    reset_proxy_env();
}

// ---- item 4: path translation ------------------------------------------------------------------------

static void test_path_map_logic()
{
    lanner::PathMap m;
    std::vector<std::string> bad;
    m.configure("/data/user/0/chat.comb.lanner/files/linuxfs/", "/mnt/droiddeck-lib/1=/storage/emulated/0/Games:/mnt/droiddeck-lib/1/sub=/elsewhere:relative=/x:/ok", &bad);
    std::string out;
    bool ok = true;
    auto g2a = [&](const char *in, const char *want) {
        bool hit = m.to_android(in, &out);
        if (want ? (!hit || out != want) : hit) {
            ok = false;
            printf("     to_android(%s) = %s%s, wanted %s\n", in, hit ? "" : "(no rule) ", out.c_str(), want ? want : "(no rule)");
        }
    };
    auto a2g = [&](const char *in, const char *want) {
        bool hit = m.to_guest(in, &out);
        if (want ? (!hit || out != want) : hit) {
            ok = false;
            printf("     to_guest(%s) = %s%s, wanted %s\n", in, hit ? "" : "(no rule) ", out.c_str(), want ? want : "(no rule)");
        }
    };
    const char *L = "/data/user/0/chat.comb.lanner/files/linuxfs";
    g2a("/root/.local/share/Steam", (std::string(L) + "/root/.local/share/Steam").c_str());
    g2a("/", (std::string(L) + "/").c_str());
    g2a("/mnt/droiddeck-lib/1/steamapps/common/x", "/storage/emulated/0/Games/steamapps/common/x");
    g2a("/mnt/droiddeck-lib/1/sub/y", "/elsewhere/y");               // the longer rule wins
    g2a("/mnt/droiddeck-lib/10/steamapps", (std::string(L) + "/mnt/droiddeck-lib/10/steamapps").c_str());  // not a prefix on a component boundary
    g2a("relative/path", nullptr);
    a2g((std::string(L) + "/root/a b/c").c_str(), "/root/a b/c");
    a2g(L, "/");
    a2g("/storage/emulated/0/Games/steamapps/z", "/mnt/droiddeck-lib/1/steamapps/z");
    a2g("/storage/emulated/0/GamesX/z", nullptr);
    a2g("/data/user/0/chat.comb.lanner/filesX", nullptr);
    // the round trip for what a container path maps to
    for (const char *g : {"/root/x", "/mnt/droiddeck-lib/1/a", "/mnt/droiddeck-lib/1/sub/b", "/tmp/lst.sock"}) {
        std::string a, back;
        if (!m.to_android(g, &a) || !m.to_guest(a, &back) || back != g) {
            ok = false;
            printf("     %s does not survive the round trip (%s -> %s)\n", g, a.c_str(), back.c_str());
        }
    }
    lanner::PathMap none;
    none.configure(nullptr, nullptr);
    check(ok && !none.active() && bad.size() == 2 && bad[0] == "relative=/x" && bad[1] == "/ok",
          "paths: container<->Android translation: longest prefix, component boundaries, round trip, relative and unmapped left alone",
          std::to_string(bad.size()) + " rules refused");
}

static void test_path_translation()
{
    if (g_probe_path.empty())
        return;
    const std::string guest_dir = "/root/.local/share/Steam/steamapps/workshop/content/2868840/3012345";
    const std::string root = "/data/user/0/chat.comb.lanner/files/linuxfs";
    g_proxy_env = {{"LANNER_MOCK_PATH", guest_dir}};
    g_proxy_log_name = "path-proxy.log";
    unlink((g_dir + "/path-proxy.log").c_str());
    pid_t p = start_proxy(g_sock, false, true);
    void *self = test_init(true);
    auto set_map = shim<void (*)(const char *, const char *)>("lanner_steam_set_path_map");
    auto install_info = shim<bool (*)(void *, PublishedFileId_t, uint64 *, char *, uint32, uint32 *)>("SteamAPI_ISteamUGC_GetItemInstallInfo");
    auto app_dir = shim<uint32 (*)(void *, AppId_t, char *, uint32)>("SteamAPI_ISteamApps_GetAppInstallDir");
    auto data_dir = shim<bool (*)(void *, char *, int)>("SteamAPI_ISteamUser_GetUserDataFolder");
    auto glyph = shim<const char *(*)(void *, int, uint32)>("SteamAPI_ISteamInput_GetGlyphSVGForActionOrigin");
    auto install_path = shim<const char *(*)()>("SteamAPI_GetSteamInstallPath");
    auto manifest = shim<bool (*)(void *, const char *)>("SteamAPI_ISteamInput_SetInputActionManifestFilePath");
    auto manifest_direct = mockfn<bool (*)(void *, const char *)>("SteamAPI_ISteamInput_SetInputActionManifestFilePath");

    char buf[512];
    uint64 size = 0;
    uint32 stamp = 0;
    // identity with no map configured
    set_map(nullptr, nullptr);
    memset(buf, 0, sizeof buf);
    install_info(self, 1, &size, buf, sizeof buf, &stamp);
    check(guest_dir == buf, "paths: with no map configured, Steam's path comes back as it is", buf);

    set_map(root.c_str(), "/mnt/droiddeck-lib/1=/storage/emulated/0/Games");
    memset(buf, 0, sizeof buf);
    install_info(self, 1, &size, buf, sizeof buf, &stamp);
    check(root + guest_dir == buf, "paths: GetItemInstallInfo's folder is opened through the Android view", buf);
    memset(buf, 0, sizeof buf);
    app_dir(self, 2868840, buf, sizeof buf);
    bool a = root + guest_dir == buf;
    memset(buf, 0, sizeof buf);
    data_dir(self, buf, sizeof buf);
    bool b = root + guest_dir == buf;
    const char *g = glyph(self, 1, 0);
    bool c = g && root + guest_dir == g;
    const char *ip = install_path();
    bool d = ip && root + guest_dir == ip;
    check(a && b && c && d, "paths: GetAppInstallDir, GetUserDataFolder, the Steam Input glyph file and the Steam install path are translated too");
    char small[20];
    memset(small, 'x', sizeof small);
    install_info(self, 1, &size, small, sizeof small, &stamp);
    check(small[19] == 0 && strlen(small) == 19 && std::string(small) == (root + guest_dir).substr(0, 19),
          "paths: a buffer too small for the Android path is truncated and terminated, as Steam truncates", small);

    // the other direction: a path the game gives Steam is turned into the container's
    manifest(self, (root + "/root/.local/share/Steam/steamapps/common/Slay the Spire 2/steam_input_manifest.vdf").c_str());
    uint64_t sent = settle_and_read_trace();
    manifest_direct(self, "/root/.local/share/Steam/steamapps/common/Slay the Spire 2/steam_input_manifest.vdf");
    check(sent != 0 && sent == local_last_hash(),
          "paths: SetInputActionManifestFilePath(Android path) reaches Steam with the container's path");
    manifest(self, "/some/other/place/manifest.vdf");
    sent = settle_and_read_trace();
    manifest_direct(self, "/some/other/place/manifest.vdf");
    check(sent != 0 && sent == local_last_hash(), "paths: a path under no mapped root is passed on unchanged");

    // Lab 7 never reached SetInputActionManifestFilePath; its edges must not be the phone's first run of them
    manifest(self, nullptr);
    sent = settle_and_read_trace();
    manifest_direct(self, nullptr);
    check(sent != 0 && sent == local_last_hash(), "paths: SetInputActionManifestFilePath(NULL) reaches Steam as NULL");
    manifest(self, "");
    sent = settle_and_read_trace();
    manifest_direct(self, "");
    check(sent != 0 && sent == local_last_hash(), "paths: SetInputActionManifestFilePath(\"\") reaches Steam unchanged");
    manifest(self, root.c_str());
    sent = settle_and_read_trace();
    manifest_direct(self, "/");
    check(sent != 0 && sent == local_last_hash(), "paths: the container root itself maps to \"/\"");

    set_map(nullptr, nullptr);
    stop_proxy(p);
    reset_proxy_env();
}

// ---- item 3: proxy lifecycle ----------------------------------------------------------------------------

// a "game" for the lifecycle tests: connects, then does what the mode says
//   quit        a call, then exit without SteamAPI_Shutdown
//   shutdown    a call, SteamAPI_Shutdown, then exit
//   hold        a call, then wait for a signal (or 60 s)
//   stall       SteamAPI_Shutdown (the library stalls in it)
static int child_main(const char *mode, const char *shim_path, const char *sock)
{
    setenv("LANNER_STEAM_SOCKET", sock, 1);
    void *lib = dlopen(shim_path, RTLD_NOW | RTLD_LOCAL);
    if (!lib)
        return 2;
    auto init = reinterpret_cast<ESteamAPIInitResult (*)(const char *, SteamErrMsg *)>(dlsym(lib, "SteamInternal_SteamAPI_Init"));
    if (init(kVersions, nullptr) != k_ESteamAPIInitResult_OK)
        return 3;
    void *user = reinterpret_cast<void *(*)()>(dlsym(lib, "SteamAPI_SteamUser_v023"))();
    reinterpret_cast<bool (*)(void *)>(dlsym(lib, "SteamAPI_ISteamUser_BLoggedOn"))(user);
    std::string m = mode;
    auto shutdown = reinterpret_cast<void (*)()>(dlsym(lib, "SteamAPI_Shutdown"));
    if (m == "shutdown")
        shutdown();
    else if (m == "hold")
        sleep(60);
    else if (m == "stall")
        shutdown();
    else if (m == "local") {
        // every function the shim answers itself, twice (the log line must come once), with the arguments Steamworks.NET passes
        void *utils = reinterpret_cast<void *(*)()>(dlsym(lib, "SteamAPI_SteamUtils_v010"))();
        void *friends = reinterpret_cast<void *(*)()>(dlsym(lib, "SteamAPI_SteamFriends_v017"))();
        auto f = [&](const char *name) { return dlsym(lib, name); };
        for (int round = 0; round < 2; round++) {
            bool any = false;
            any |= reinterpret_cast<bool (*)(void *)>(f("SteamAPI_ISteamUtils_IsOverlayEnabled"))(utils);
            any |= reinterpret_cast<bool (*)(void *)>(f("SteamAPI_ISteamUtils_BOverlayNeedsPresent"))(utils);
            reinterpret_cast<void (*)(void *, int)>(f("SteamAPI_ISteamUtils_SetOverlayNotificationPosition"))(utils, 1);
            reinterpret_cast<void (*)(void *, int, int)>(f("SteamAPI_ISteamUtils_SetOverlayNotificationInset"))(utils, 10, 10);
            reinterpret_cast<void (*)(void *, const char *)>(f("SteamAPI_ISteamFriends_ActivateGameOverlay"))(friends, "Friends");
            reinterpret_cast<void (*)(void *, const char *, uint64)>(f("SteamAPI_ISteamFriends_ActivateGameOverlayToUser"))(friends, "steamid", 1);
            reinterpret_cast<void (*)(void *, const char *, int)>(f("SteamAPI_ISteamFriends_ActivateGameOverlayToWebPage"))(friends, "https://example.invalid/", 0);
            reinterpret_cast<void (*)(void *, uint32, int)>(f("SteamAPI_ISteamFriends_ActivateGameOverlayToStore"))(friends, 2868840, 0);
            reinterpret_cast<void (*)(void *, uint64)>(f("SteamAPI_ISteamFriends_ActivateGameOverlayInviteDialog"))(friends, 1);
            reinterpret_cast<void (*)(void *, const char *)>(f("SteamAPI_ISteamFriends_ActivateGameOverlayInviteDialogConnectString"))(friends, "+connect x");
            reinterpret_cast<void (*)(void *)>(f("SteamAPI_ISteamFriends_ActivateGameOverlayRemotePlayTogetherInviteDialog"))(friends);
            any |= reinterpret_cast<bool (*)(void *, int, int, const char *, uint32, const char *)>(f("SteamAPI_ISteamUtils_ShowGamepadTextInput"))(utils, 0, 0, "d", 10, "");
            any |= reinterpret_cast<bool (*)(void *, int, int, int, int, int)>(f("SteamAPI_ISteamUtils_ShowFloatingGamepadTextInput"))(utils, 0, 0, 0, 10, 10);
            any |= reinterpret_cast<bool (*)(void *)>(f("SteamAPI_ISteamUtils_DismissGamepadTextInput"))(utils);
            any |= reinterpret_cast<bool (*)(void *)>(f("SteamAPI_ISteamUtils_DismissFloatingGamepadTextInput"))(utils);
            if (any)
                return 5;
        }
    }
    return user ? 0 : 4;
}

static pid_t spawn_child(const char *mode, const std::string &sock)
{
    pid_t child = fork();
    if (child == 0) {
        execl("/proc/self/exe", "steam-roundtrip", "--child", mode, g_shim_path.c_str(), sock.c_str(), static_cast<char *>(nullptr));
        _exit(127);
    }
    return child;
}

static void test_proxy_lifecycle()
{
    // (a) the game calls SteamAPI_Shutdown, then goes away: the proxy follows at once
    std::string sock = g_dir + "/life2.sock";
    unlink(g_events.c_str());
    pid_t p = start_proxy(sock, false, false);
    double t0 = now_us();
    pid_t child = spawn_child("shutdown", sock);
    waitpid(child, nullptr, 0);
    int code = wait_exit(p, 5000);
    double took = (now_us() - t0) / 1000;
    check(code == 0 && read_file(g_events) == "init\nshutdown\n" && took < 2000,
          "proxy lifecycle: the game shuts Steam down and exits; the proxy exits 0 at once, Steam shut down once",
          "exit " + std::to_string(code) + " after " + std::to_string(static_cast<int>(took)) + " ms");
    if (code == -1)
        stop_proxy(p, SIGKILL);

    // (b) the game is killed (SIGKILL) while it holds the connection
    unlink(g_events.c_str());
    p = start_proxy(sock, false, false);
    child = spawn_child("hold", sock);
    nap_ms(400);
    t0 = now_us();
    kill(child, SIGKILL);
    waitpid(child, nullptr, 0);
    code = wait_exit(p, 5000);
    took = (now_us() - t0) / 1000;
    check(code == 0 && read_file(g_events) == "init\nshutdown\n" && took < 1500,
          "proxy lifecycle: the game is killed; the proxy shuts Steam down and exits 0 within 1.5 s",
          "exit " + std::to_string(code) + " after " + std::to_string(static_cast<int>(took)) + " ms");
    if (code == -1)
        stop_proxy(p, SIGKILL);

    // (c) clients that connect and are not the game do not extend the wait for one
    p = start_proxy(sock, false, false, "700");
    t0 = now_us();
    code = -1;
    while (code == -1 && now_us() - t0 < 6e6) {
        int fd = raw_connect(sock);  // a probe: greets without the anchor flag, then leaves
        if (fd >= 0) {
            raw_hello(fd, lanner::g_protocol);
            close(fd);
        }
        nap_ms(100);
        int ws = 0;
        if (waitpid(p, &ws, WNOHANG) == p)
            code = WIFEXITED(ws) ? WEXITSTATUS(ws) : 1000 + WTERMSIG(ws);
    }
    took = (now_us() - t0) / 1000;
    check(code == 3 && took < 3000,
          "proxy lifecycle: a stream of non-game connections does not postpone the 'no game connected' exit (status 3)",
          "exit " + std::to_string(code) + " after " + std::to_string(static_cast<int>(took)) + " ms");
    if (code == -1)
        stop_proxy(p, SIGKILL);

    // (d) Steam does not let go: the game dies while the library is stuck in SteamAPI_Shutdown. The proxy still
    //     exits, within the grace period, because Steam counts its pid as the game
    g_proxy_env = {{"LANNER_MOCK_SHUTDOWN_STALL_MS", "20000"}, {"LANNER_STEAM_SHUTDOWN_GRACE_MS", "600"}};
    g_proxy_log_name = "stall-proxy.log";
    unlink((g_dir + "/stall-proxy.log").c_str());
    p = start_proxy(sock, false, false);
    child = spawn_child("stall", sock);
    nap_ms(500);  // the child is now blocked in Shutdown, and so is the proxy's thread serving it
    t0 = now_us();
    kill(child, SIGKILL);
    waitpid(child, nullptr, 0);
    code = wait_exit(p, 8000);
    took = (now_us() - t0) / 1000;
    std::string log = read_file(g_dir + "/stall-proxy.log");
    check(code == 0 && took < 3000 && log.find("exiting anyway") != std::string::npos,
          "proxy lifecycle: the game dies while Steam is stuck in SteamAPI_Shutdown; the proxy still exits after the grace period",
          "exit " + std::to_string(code) + " after " + std::to_string(static_cast<int>(took)) + " ms");
    if (code == -1)
        stop_proxy(p, SIGKILL);
    reset_proxy_env();
}

// ---- item 3: lanner-steam-run --------------------------------------------------------------------------

struct Run {
    pid_t pid = -1;
    std::string log, pidfile, sock;
    pid_t proxy_pid() const
    {
        std::string l = read_file(log);
        size_t at = l.find("started proxy pid ");
        return at == std::string::npos ? -1 : static_cast<pid_t>(atol(l.c_str() + at + 18));
    }
};

// args after the common ones; the launcher's own stdout/stderr go to <log>.out
static Run start_run(const char *name, std::vector<std::string> args, const char *lib_override = nullptr)
{
    Run r;
    r.log = g_dir + "/" + name + ".log";
    r.pidfile = g_dir + "/" + name + ".pid";
    r.sock = g_dir + "/" + name + ".sock";
    unlink(r.log.c_str());
    unlink(r.pidfile.c_str());
    unlink(r.sock.c_str());
    std::vector<std::string> argv = {"lanner-steam-run", "--app", "480", "--socket", r.sock, "--lib",
                                     lib_override ? lib_override : g_mock_path, "--proxy", g_proxy_path, "--log", r.log,
                                     "--pidfile", r.pidfile};
    if (!lib_override)
        argv.push_back("--allow-plain-library");
    for (auto &a : args)
        argv.push_back(a);
    r.pid = fork();
    if (r.pid == 0) {
        setenv("LANNER_MOCK_EVENTS", g_events.c_str(), 1);
        int out = open((r.log + ".out").c_str(), O_WRONLY | O_CREAT | O_TRUNC, 0600);
        dup2(out, 1);
        dup2(out, 2);
        std::vector<char *> v;
        for (auto &a : argv)
            v.push_back(const_cast<char *>(a.c_str()));
        v.push_back(nullptr);
        execv(g_run_path.c_str(), v.data());
        _exit(127);
    }
    return r;
}

static bool wait_for(const std::function<bool()> &cond, int ms)
{
    for (int i = 0; i < ms / 20; i++) {
        if (cond())
            return true;
        nap_ms(20);
    }
    return cond();
}

static void test_run_wrapper()
{
    if (g_run_path.empty())
        return;
    prctl(PR_SET_CHILD_SUBREAPER, 1);  // orphans (the detached supervisor, a proxy whose supervisor was killed) come to us to reap
    unlink(g_events.c_str());

    // 1. a normal session: the game connects, plays, exits without shutting Steam down
    Run r = start_run("run1", {"--wait-ms", "20000"});
    check(wait_for([&] { return socket_ready(r.sock); }, 5000), "launcher: the proxy it starts listens on the socket");
    pid_t proxy = r.proxy_pid();
    pid_t game = spawn_child("quit", r.sock);
    waitpid(game, nullptr, 0);
    int st = 0;
    bool exited = wait_for([&] { return waitpid(r.pid, &st, WNOHANG) == r.pid; }, 6000);
    std::string log = read_file(r.log);
    struct stat sb;
    check(exited && WIFEXITED(st) && WEXITSTATUS(st) == 0 && proxy > 0 && pid_absent(proxy) &&
              log.find("exited with status 0") != std::string::npos && log.find("proxy reaped") != std::string::npos &&
              stat(r.sock.c_str(), &sb) != 0 && access(r.pidfile.c_str(), F_OK) != 0,
          "launcher: when the game disconnects the proxy exits, is reaped (no zombie left), the socket and pid file are gone, "
          "the log says so",
          "launcher exit " + std::to_string(exited ? WEXITSTATUS(st) : -1) + ", proxy pid " + std::to_string(proxy) +
              (pid_absent(proxy) ? " reaped" : " STILL THERE"));
    if (!exited)
        kill(r.pid, SIGKILL), waitpid(r.pid, nullptr, 0);

    // 2. no game ever connects
    unlink(g_events.c_str());
    double t0 = now_us();
    r = start_run("run2", {"--wait-ms", "500"});
    exited = wait_for([&] { return waitpid(r.pid, &st, WNOHANG) == r.pid; }, 8000);
    log = read_file(r.log);
    check(exited && WEXITSTATUS(st) == 3 && (now_us() - t0) < 5e6 && log.find("no game connected in time") != std::string::npos &&
              read_file(g_events).empty(),
          "launcher: if no game connects within --wait-ms, the proxy gives up and the launcher exits 3, with the reason logged; "
          "SteamAPI_Init was never called (Steam tracks the proxy as the game from its init, so a wait with no game is never playtime)",
          "exit " + std::to_string(exited ? WEXITSTATUS(st) : -1));
    if (!exited)
        kill(r.pid, SIGKILL), waitpid(r.pid, nullptr, 0);

    // 3. tied to the engine process: it dies, the proxy is told to stop and Steam shut down
    unlink(g_events.c_str());
    pid_t engine = fork();
    if (engine == 0) {
        pause();
        _exit(0);
    }
    r = start_run("run3", {"--wait-ms", "60000", "--watch-pid", std::to_string(engine)});
    wait_for([&] { return socket_ready(r.sock); }, 5000);
    pid_t game3 = spawn_child("hold", r.sock);
    nap_ms(400);
    t0 = now_us();
    kill(engine, SIGKILL);
    waitpid(engine, nullptr, 0);
    exited = wait_for([&] { return waitpid(r.pid, &st, WNOHANG) == r.pid; }, 8000);
    double took = (now_us() - t0) / 1000;
    log = read_file(r.log);
    proxy = r.proxy_pid();
    check(exited && WEXITSTATUS(st) == 4 && took < 3000 && log.find("is gone: telling the proxy") != std::string::npos &&
              pid_absent(proxy) && read_file(g_events) == "init\nshutdown\n",
          "launcher: --watch-pid: the engine process dies, the proxy is stopped within 3 s with Steam shut down, the launcher exits 4",
          "exit " + std::to_string(exited ? WEXITSTATUS(st) : -1) + " after " + std::to_string(static_cast<int>(took)) + " ms");
    kill(game3, SIGKILL);
    waitpid(game3, nullptr, 0);
    if (!exited)
        kill(r.pid, SIGKILL), waitpid(r.pid, nullptr, 0);

    // 4. asked to stop (SIGTERM) while a game is connected
    unlink(g_events.c_str());
    r = start_run("run4", {"--wait-ms", "60000"});
    wait_for([&] { return socket_ready(r.sock); }, 5000);
    pid_t game4 = spawn_child("hold", r.sock);
    nap_ms(400);
    proxy = r.proxy_pid();
    kill(r.pid, SIGTERM);
    exited = wait_for([&] { return waitpid(r.pid, &st, WNOHANG) == r.pid; }, 5000);
    check(exited && pid_absent(proxy) && read_file(g_events) == "init\nshutdown\n",
          "launcher: SIGTERM stops the proxy gracefully (Steam shut down once) and the launcher after it",
          "exit " + std::to_string(exited ? WEXITSTATUS(st) : -1));
    kill(game4, SIGKILL);
    waitpid(game4, nullptr, 0);

    // 5. detached, the way the Direct host starts it
    unlink(g_events.c_str());
    r = start_run("run5", {"--wait-ms", "60000", "--detach"});
    t0 = now_us();
    exited = wait_for([&] { return waitpid(r.pid, &st, WNOHANG) == r.pid; }, 8000);
    took = (now_us() - t0) / 1000;
    std::string front = read_file(r.log + ".out");
    pid_t sup = static_cast<pid_t>(atol(read_file(r.pidfile).c_str()));
    proxy = r.proxy_pid();
    check(exited && WEXITSTATUS(st) == 0 && took < 4000 && front.find("ready") != std::string::npos && sup > 0 && !pid_gone(sup) &&
              socket_ready(r.sock),
          "launcher --detach: returns 0 once the proxy is listening, leaving a supervisor running",
          "front exit " + std::to_string(exited ? WEXITSTATUS(st) : -1) + " after " + std::to_string(static_cast<int>(took)) + " ms");
    pid_t game5 = spawn_child("quit", r.sock);
    waitpid(game5, nullptr, 0);
    bool sup_gone = wait_for([&] { return access(r.pidfile.c_str(), F_OK) != 0; }, 6000);
    // The detached supervisor is adopted by the nearest subreaper, which in the container is the guest agent. Nobody here
    // waits for it yet: it must be the only thing left (a zombie of the adopter); the proxy and the front process are
    // reaped already. Whether the adopter then reaps it is the agent's job (reap_adopted_orphans, tools/tests/test_droiddeck_agent.py).
    bool sup_defunct = wait_for([&] { return sup > 0 && pid_gone(sup) && !pid_absent(sup); }, 3000);
    check(sup_gone && sup_defunct && pid_absent(proxy) && pid_absent(r.pid),
          "launcher --detach: with an adopter that never reaps, the supervisor is the only process left (defunct, adopted); the proxy "
          "and the front process are reaped (so reaping adopted orphans belongs to the guest agent)");
    int sst = 0;
    bool reaped_by_us = sup > 0 && waitpid(sup, &sst, 0) == sup;  // we are the subreaper
    check(sup_gone && reaped_by_us && WIFEXITED(sst) && WEXITSTATUS(sst) == 0 && pid_absent(proxy),
          "launcher --detach: the detached supervisor ends with the game, reaping the proxy first (no zombie proxy)",
          "supervisor " + std::to_string(sup) + (reaped_by_us ? " exited " + std::to_string(WEXITSTATUS(sst)) : " not reaped"));

    // 6. the stop command
    r = start_run("run6", {"--wait-ms", "60000", "--detach"});
    wait_for([&] { return waitpid(r.pid, &st, WNOHANG) == r.pid; }, 8000);
    sup = static_cast<pid_t>(atol(read_file(r.pidfile).c_str()));
    pid_t stopper = fork();
    if (stopper == 0) {
        execl(g_run_path.c_str(), "lanner-steam-run", "--stop", "--socket", r.sock.c_str(), "--pidfile", r.pidfile.c_str(),
              static_cast<char *>(nullptr));
        _exit(127);
    }
    int stop_status = 0;
    waitpid(stopper, &stop_status, 0);
    bool reaped = sup > 0 && waitpid(sup, &sst, 0) == sup;
    check(WIFEXITED(stop_status) && WEXITSTATUS(stop_status) == 0 && reaped && access(r.pidfile.c_str(), F_OK) != 0,
          "launcher --stop: stops a supervisor that no game ever connected to; its pid file is removed");

    // 7. the supervisor is killed hard: the proxy still shuts Steam down (parent-death signal)
    unlink(g_events.c_str());
    r = start_run("run7", {"--wait-ms", "60000", "--detach"});
    wait_for([&] { return waitpid(r.pid, &st, WNOHANG) == r.pid; }, 8000);
    sup = static_cast<pid_t>(atol(read_file(r.pidfile).c_str()));
    proxy = r.proxy_pid();
    pid_t game7 = spawn_child("hold", r.sock);
    nap_ms(400);
    kill(sup, SIGKILL);
    waitpid(sup, nullptr, 0);
    bool proxy_gone = wait_for([&] { int s2; return waitpid(proxy, &s2, WNOHANG) == proxy || pid_absent(proxy); }, 4000);
    check(proxy_gone && read_file(g_events) == "init\nshutdown\n",
          "launcher: if the supervisor itself is killed, the proxy is told to stop and shuts Steam down");
    kill(game7, SIGKILL);
    waitpid(game7, nullptr, 0);

    // 8. refusals: a library with no steam bridge in front, and the bridge check passing
    std::string plain = g_dir + "/plain.so", bridged = g_dir + "/bridged.so";
    FILE *f = fopen(plain.c_str(), "w");
    fputs("not a bridge", f);
    fclose(f);
    f = fopen(bridged.c_str(), "w");
    fputs("junk steam-bridge: junk", f);
    fclose(f);
    r = start_run("run8", {"--wait-ms", "2000"}, plain.c_str());
    waitpid(r.pid, &st, 0);
    int refused = WEXITSTATUS(st);
    std::string why = read_file(r.log + ".out");
    r = start_run("run9", {"--wait-ms", "2000"}, bridged.c_str());
    waitpid(r.pid, &st, 0);
    int past_check = WEXITSTATUS(st);  // the proxy then fails to load a file that is not a library: 2
    check(refused == 65 && why.find("no steam bridge") != std::string::npos && past_check == 2,
          "launcher: a library without the steam bridge is refused (65) with the reason; with the bridge's marker it goes on",
          "refused " + std::to_string(refused) + ", marked " + std::to_string(past_check));

    // 9. Steam stuck at shutdown when the game dies: bounded by the proxy's grace, the launcher follows
    unlink(g_events.c_str());
    r = start_run("run10", {"--wait-ms", "60000", "--env", "LANNER_MOCK_SHUTDOWN_STALL_MS=20000", "--env",
                            "LANNER_STEAM_SHUTDOWN_GRACE_MS=600"});
    wait_for([&] { return socket_ready(r.sock); }, 5000);
    pid_t game10 = spawn_child("stall", r.sock);
    nap_ms(500);
    t0 = now_us();
    kill(game10, SIGKILL);
    waitpid(game10, nullptr, 0);
    exited = wait_for([&] { return waitpid(r.pid, &st, WNOHANG) == r.pid; }, 8000);
    took = (now_us() - t0) / 1000;
    check(exited && took < 3500 && pid_absent(r.proxy_pid()),
          "launcher: Steam stuck in shutdown when the game dies; the proxy is gone within the grace period and reaped",
          "launcher exit " + std::to_string(exited ? WEXITSTATUS(st) : -1) + " after " + std::to_string(static_cast<int>(took)) + " ms");
    if (!exited)
        kill(r.pid, SIGKILL), waitpid(r.pid, nullptr, 0);
    while (waitpid(-1, nullptr, WNOHANG) > 0) {
    }
}

// ---- latency -----------------------------------------------------------------------------------------

struct Stat {
    double p50, p99, mean;
};

template <class F>
static Stat measure(int n, F f)
{
    std::vector<double> t(static_cast<size_t>(n));
    for (int i = 0; i < n / 10 + 1; i++)
        f();
    for (int i = 0; i < n; i++) {
        double t0 = now_us();
        f();
        t[static_cast<size_t>(i)] = now_us() - t0;
    }
    std::sort(t.begin(), t.end());
    double sum = 0;
    for (double x : t)
        sum += x;
    return {t[t.size() / 2], t[t.size() * 99 / 100], sum / n};
}

static void bench(void *self)
{
    auto logged_s = shim<bool (*)(void *)>("SteamAPI_ISteamUser_BLoggedOn");
    auto logged_m = mockfn<bool (*)(void *)>("SteamAPI_ISteamUser_BLoggedOn");
    auto run_input = shim<void (*)(void *, bool)>("SteamAPI_ISteamInput_RunFrame");
    auto digital = shim<InputDigitalActionData_t (*)(void *, InputHandle_t, InputDigitalActionHandle_t)>("SteamAPI_ISteamInput_GetDigitalActionData");
    auto analog = shim<InputAnalogActionData_t (*)(void *, InputHandle_t, InputAnalogActionHandle_t)>("SteamAPI_ISteamInput_GetAnalogActionData");
    auto name = shim<const char *(*)(void *)>("SteamAPI_ISteamFriends_GetPersonaName");
    auto write = shim<bool (*)(void *, const char *, const void *, int32)>("SteamAPI_ISteamRemoteStorage_FileWrite");
    auto read = shim<int32 (*)(void *, const char *, void *, int32)>("SteamAPI_ISteamRemoteStorage_FileRead");
    auto frame = shim<void (*)(HSteamPipe)>("SteamAPI_ManualDispatch_RunFrame");
    auto running = shim<bool (*)()>("SteamAPI_IsSteamRunning");
    HSteamPipe pipe = shim<HSteamPipe (*)()>("SteamAPI_GetHSteamPipe")();
    std::vector<uint8_t> big(1 << 20, 0x5a);
    struct Row {
        const char *what;
        Stat s;
    };
    std::vector<Row> rows;
    rows.push_back({"direct call into the test double (no shim)", measure(20000, [&] { logged_m(self); })});
    rows.push_back({"call, no arguments, bool back (ISteamUser_BLoggedOn)", measure(20000, [&] { logged_s(self); })});
    rows.push_back({"call, struct back (ISteamInput_GetDigitalActionData)", measure(20000, [&] { digital(self, 1, 2); })});
    rows.push_back({"call, string back (ISteamFriends_GetPersonaName)", measure(20000, [&] { name(self); })});
    rows.push_back({"fire-and-forget call (ISteamInput_RunFrame)", measure(20000, [&] { run_input(self, false); })});
    running();
    rows.push_back({"RemoteStorage_FileWrite 4 KiB", measure(5000, [&] { write(self, "save", big.data(), 4096); })});
    rows.push_back({"RemoteStorage_FileWrite 1 MiB", measure(300, [&] { write(self, "save", big.data(), 1 << 20); })});
    rows.push_back({"RemoteStorage_FileRead 1 MiB", measure(300, [&] { read(self, "save", big.data(), 1 << 20); })});
    rows.push_back({"callback pump, nothing queued (ManualDispatch_RunFrame)", measure(20000, [&] { frame(pipe); })});
    rows.push_back({"a frame as the game's Steam Input path makes it: RunFrame + 24 digital + 2 analog + pump",
                    measure(3000, [&] {
                        run_input(self, false);
                        for (int i = 0; i < 24; i++)
                            digital(self, 1, static_cast<InputDigitalActionHandle_t>(i));
                        for (int i = 0; i < 2; i++)
                            analog(self, 1, static_cast<InputAnalogActionHandle_t>(i));
                        frame(pipe);
                    })});
    // item 2: what the game's frame loop asks Steam every frame (lab 6 census: IsSteamRunning and GetHSteamPipe, 8159 times each)
    auto set_cache = shim<void (*)(int, long)>("lanner_steam_set_cache");
    auto pipe_fn = shim<HSteamPipe (*)()>("SteamAPI_GetHSteamPipe");
    set_cache(0, 0);
    Stat uncached = measure(20000, [&] {
        running();
        pipe_fn();
    });
    set_cache(1, 250);
    Stat cached = measure(20000, [&] {
        running();
        pipe_fn();
    });
    rows.push_back({"the game's per-frame pair IsSteamRunning + GetHSteamPipe, every call to Steam (before)", uncached});
    rows.push_back({"the same pair with the shim's caches (after)", cached});
    puts("latency over the unix socket, microseconds (this machine, test double as the library):");
    g_report += "\"latency_us\":[";
    for (size_t i = 0; i < rows.size(); i++) {
        printf("  %-88s p50 %8.1f  p99 %8.1f  mean %8.1f\n", rows[i].what, rows[i].s.p50, rows[i].s.p99, rows[i].s.mean);
        char line[400];
        snprintf(line, sizeof line, "%s{\"what\":\"%s\",\"p50\":%.2f,\"p99\":%.2f,\"mean\":%.2f}", i ? "," : "", rows[i].what,
                 rows[i].s.p50, rows[i].s.p99, rows[i].s.mean);
        g_report += line;
    }
    g_report += "],";
    double t0 = now_us();
    long n = 0;
    while (now_us() - t0 < 1e6) {
        logged_s(self);
        n++;
    }
    printf("  throughput, one thread, synchronous calls: %ld calls/s\n", n);
    g_report += "\"sync_calls_per_second\":" + std::to_string(n) + ",";
    check(rows[1].s.p50 < 1000, "latency: a synchronous call's median is under 1 ms on this machine");
    char pair[200];
    snprintf(pair, sizeof pair, "per frame: %.2f us before (2 round trips), %.3f us after", uncached.p50, cached.p50);
    check(cached.p50 * 10 < uncached.p50,
          "latency: the cached per-frame pair costs under a tenth of the two round trips it replaces", pair);
}

int main(int argc, char **argv)
{
    if (argc == 5 && std::string(argv[1]) == "--child")
        return child_main(argv[2], argv[3], argv[4]);  // lifecycle tests: a "game" (see child_main)
    int iterations = 25;
    bool bench_only = false;
    std::string report;
    for (int i = 1; i < argc; i++) {
        std::string a = argv[i];
        if (a == "--shim" && i + 1 < argc)
            g_shim_path = argv[++i];
        else if (a == "--mock" && i + 1 < argc)
            g_mock_path = argv[++i];
        else if (a == "--proxy" && i + 1 < argc)
            g_proxy_path = argv[++i];
        else if (a == "--dir" && i + 1 < argc)
            g_dir = argv[++i];
        else if (a == "--iterations" && i + 1 < argc)
            iterations = atoi(argv[++i]);
        else if (a == "--report" && i + 1 < argc)
            report = argv[++i];
        else if (a == "--probe" && i + 1 < argc)
            g_probe_path = argv[++i];
        else if (a == "--run" && i + 1 < argc)
            g_run_path = argv[++i];
        else if (a == "--bench-only")
            bench_only = true;
        else
            return fprintf(stderr, "unknown argument %s\n", a.c_str()), 64;
    }
    if (g_shim_path.empty() || g_mock_path.empty() || g_proxy_path.empty() || g_dir.empty())
        return fprintf(stderr, "usage: %s --shim SO --mock SO --proxy BIN --dir TMP\n", argv[0]), 64;
    signal(SIGPIPE, SIG_IGN);
    if (g_dir.size() > 80)
        return fprintf(stderr, "--dir is too long for a unix socket path\n"), 64;
    g_sock = g_dir + "/steam.sock";
    g_trace = g_dir + "/trace";
    g_events = g_dir + "/events";
    g_control = g_dir + "/control";
    setenv("LANNER_STEAM_SOCKET", g_sock.c_str(), 1);
    g_shim = dlopen(g_shim_path.c_str(), RTLD_NOW | RTLD_LOCAL);
    g_mockh = dlopen(g_mock_path.c_str(), RTLD_NOW | RTLD_LOCAL);
    if (!g_shim || !g_mockh)
        return fprintf(stderr, "cannot load: %s\n", dlerror()), 1;
    int unexported = 0;
    for (uint32_t i = 0; i < g_count; i++) {
        g_shim_fn.push_back(dlsym(g_shim, g_names[i]));
        g_mock_fn.push_back(dlsym(g_mockh, g_names[i]));
        if (!g_shim_fn.back()) {
            if (!unexported++)
                printf("     not exported: %s\n", g_names[i]);
        }
    }
    check(unexported == 0, "the shim exports every function of the generated table",
          std::to_string(g_count) + " names, " + std::to_string(unexported) + " missing");

    if (!bench_only) {
        test_no_proxy();
        test_steam_absent();
    }
    pid_t proxy = start_proxy(g_sock, false, true);
    void *self = test_init(bench_only);
    if (!bench_only) {
        test_roundtrips(self, iterations, false);
        test_messages(self);
        test_callbacks(self);
        test_pump_budget(self);
        test_threads(self);
        test_fuzz(proxy);
    }
    stop_proxy(proxy);
    if (!bench_only) {
        test_disconnect();
        test_lifecycle();
        test_proxy_lifecycle();
        test_run_wrapper();
        test_probe_interfaces();
        test_client_interface();
        test_overlay_paths();
        test_cache();
        test_cache_counts();
        test_local_answers();
        test_overlay_notices();
        test_input_switch();
        test_path_map_logic();
        test_path_translation();
    }
    // latency: a proxy whose test double does not write its trace file
    proxy = start_proxy(g_sock, false, false);
    self = test_init(true);
    if (self)
        bench(self);
    else
        check(false, "latency: init for the benchmark");
    stop_proxy(proxy);

    printf("\n%d passed, %d failed\n", g_pass, g_fail);
    if (!report.empty()) {
        g_report += "\"passed\":" + std::to_string(g_pass) + ",\"failed\":" + std::to_string(g_fail) + "}\n";
        FILE *f = fopen(report.c_str(), "w");
        fputs(g_report.c_str(), f);
        fclose(f);
    }
    return g_fail ? 1 : 0;
}
