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
#include <map>
#include <set>
#include <thread>

#include <dlfcn.h>
#include <fcntl.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/un.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>

#include "harness.h"
#include "mock.h"

namespace lanner {
extern const uint64_t g_protocol;
extern const uint32_t g_count;
extern const char *const g_names[];
extern const unsigned char g_kinds[];
}  // namespace lanner
namespace mock {
void record(uint64_t) {}
}  // namespace mock

using lanner::g_count;
using lanner::g_names;

static std::string g_shim_path, g_mock_path, g_proxy_path, g_dir, g_sock, g_trace, g_events, g_control;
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
        int log = open((g_dir + "/proxy.log").c_str(), O_WRONLY | O_CREAT | O_APPEND, 0600);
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
    static auto running = shim<bool (*)()>("SteamAPI_IsSteamRunning");
    running();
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
        execl("/proc/self/exe", "steam-roundtrip", "--child", g_shim_path.c_str(), sock.c_str(), static_cast<char *>(nullptr));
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
}

int main(int argc, char **argv)
{
    if (argc == 4 && std::string(argv[1]) == "--child") {
        // lifecycle test: a "game" that initialises Steam, makes a call and exits without shutting down
        setenv("LANNER_STEAM_SOCKET", argv[3], 1);
        void *lib = dlopen(argv[2], RTLD_NOW | RTLD_LOCAL);
        if (!lib)
            return 2;
        auto init = reinterpret_cast<ESteamAPIInitResult (*)(const char *, SteamErrMsg *)>(dlsym(lib, "SteamInternal_SteamAPI_Init"));
        if (init(kVersions, nullptr) != k_ESteamAPIInitResult_OK)
            return 3;
        void *user = reinterpret_cast<void *(*)()>(dlsym(lib, "SteamAPI_SteamUser_v023"))();
        reinterpret_cast<bool (*)(void *)>(dlsym(lib, "SteamAPI_ISteamUser_BLoggedOn"))(user);
        return user ? 0 : 4;
    }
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
