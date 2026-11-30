// lanner-steam-run: starts lanner-steam-proxy for one app id in the container and looks after it.
//
// Why it exists (lab 6, docs/research/direct-steam-on-phone-1.md): a proxy started detached under the guest agent
// exited when the game quit but stayed an unreaped zombie, and Steam, which tracks the proxy's pid as "the game",
// kept counting play time until the session stopped. This program is the proxy's parent. It waits for it
// (so the proxy is reaped the moment it exits), ties its life to the engine process, bounds every wait, and says in
// a log what happened.
//
//   lanner-steam-run --app ID --socket PATH --lib LIBSTEAM_API.so [options]
//   lanner-steam-run --stop --socket PATH
//
//   --app ID              Steam app id: becomes SteamAppId and SteamGameId in the proxy's environment
//   --socket PATH         the unix socket the proxy listens on (the shim finds it by LANNER_STEAM_SOCKET)
//   --lib FILE            the library the proxy loads: Valve's with the native engine's steam bridge in front (the
//                         bridge as libsteam_api64.so). A library without the bridge is refused: the game asks for
//                         older interface versions than the library is built for, and the real Steam client serves
//                         those, so calls would land on the wrong vtable slots (docs/direct/steam-3.md)
//   --allow-plain-library accept it anyway (test doubles, Valve's SDK-1.60 library under FEX)
//   --proxy FILE          the proxy binary (default: lanner-steam-proxy beside this program)
//   --wait-ms N           the proxy gives up if no game connects in N ms (default 120000; exit status 3)
//   --watch-pid PID       stop the proxy when this process is gone (the Direct engine's pid; start time checked)
//   --grace-ms N          after asking the proxy to stop (SIGTERM), SIGKILL it N ms later (default 15000)
//   --log FILE            append this program's and the proxy's output here (default: stderr)
//   --pidfile FILE        the supervisor's pid (default: SOCKET.pid); removed at exit
//   --detach              return once the proxy accepts connections; the supervisor carries on in the background
//   --env K=V             another variable for the proxy (repeatable)
//
// Exit status of the supervisor (and of the front process without --detach): the proxy's own (0 the game
// disconnected or Steam was told to stop, 1 it cannot listen, 2 the library cannot be loaded, 3 no game connected
// in --wait-ms), 4 the engine process vanished and the proxy was stopped, 5 the proxy had to be killed, 64 usage,
// 65 the library has no steam bridge, 66 the proxy could not be started. With --detach the front process exits 0
// when the proxy is listening, and with the supervisor's status if it ended before that.
#include <cerrno>
#include <csignal>
#include <cstdarg>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <string>
#include <vector>

#include <fcntl.h>
#include <poll.h>
#include <sys/prctl.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/un.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>

namespace {

struct Options {
    std::string app, socket, lib, proxy, log, pidfile;
    long wait_ms = 120000, grace_ms = 15000;
    long watch_pid = 0;
    bool detach = false, stop = false, allow_plain = false;
    std::vector<std::string> env;
};

volatile sig_atomic_t g_term = 0;
int g_selfpipe[2] = {-1, -1};

void on_signal(int)
{
    g_term = 1;
    char b = 's';
    if (write(g_selfpipe[1], &b, 1) < 0) {
    }
}

int64_t now_ms()
{
    struct timespec t;
    clock_gettime(CLOCK_MONOTONIC, &t);
    return t.tv_sec * 1000LL + t.tv_nsec / 1000000;
}

void say(const char *fmt, ...) __attribute__((format(printf, 1, 2)));
void say(const char *fmt, ...)
{
    char body[2048];
    va_list ap;
    va_start(ap, fmt);
    vsnprintf(body, sizeof body, fmt, ap);
    va_end(ap);
    char stamp[40];
    time_t now = time(nullptr);
    struct tm tm;
    gmtime_r(&now, &tm);
    strftime(stamp, sizeof stamp, "%Y-%m-%dT%H:%M:%SZ", &tm);
    fprintf(stderr, "%s lanner-steam-run: %s\n", stamp, body);
    fflush(stderr);
}

[[noreturn]] void usage(const char *why)
{
    if (why)
        fprintf(stderr, "lanner-steam-run: %s\n", why);
    fprintf(stderr,
            "usage: lanner-steam-run --app ID --socket PATH --lib LIBSTEAM_API.so [--proxy FILE] [--wait-ms N]\n"
            "         [--watch-pid PID] [--grace-ms N] [--log FILE] [--pidfile FILE] [--detach] [--env K=V]\n"
            "         [--allow-plain-library]\n"
            "       lanner-steam-run --stop --socket PATH\n");
    exit(64);
}

std::string exe_dir()
{
    char buf[4096];
    ssize_t n = readlink("/proc/self/exe", buf, sizeof buf - 1);
    if (n <= 0)
        return ".";
    buf[n] = 0;
    std::string s = buf;
    size_t slash = s.rfind('/');
    return slash == std::string::npos ? "." : s.substr(0, slash);
}

// The bridge writes "steam-bridge: " in front of every line it logs; a library that has it in front is the bridge.
bool has_bridge(const std::string &path)
{
    static const char marker[] = "steam-bridge: ";
    FILE *f = fopen(path.c_str(), "rb");
    if (!f)
        return false;
    std::string carry;
    char buf[1 << 16];
    bool found = false;
    size_t n;
    while (!found && (n = fread(buf, 1, sizeof buf, f)) > 0) {
        std::string chunk = carry + std::string(buf, n);
        found = chunk.find(marker) != std::string::npos;
        carry = chunk.size() >= sizeof marker ? chunk.substr(chunk.size() - (sizeof marker - 1)) : chunk;
    }
    fclose(f);
    return found;
}

// A process by pid and start time (field 22 of /proc/PID/stat), so a reused pid is not mistaken for the engine.
bool process_start(long pid, unsigned long long *start, char *state)
{
    char path[64], line[1024];
    snprintf(path, sizeof path, "/proc/%ld/stat", pid);
    FILE *f = fopen(path, "r");
    if (!f)
        return false;
    bool ok = fgets(line, sizeof line, f) != nullptr;
    fclose(f);
    if (!ok)
        return false;
    const char *close_paren = strrchr(line, ')');
    if (!close_paren)
        return false;
    // after "(comm) ": state is field 3, starttime field 22
    char st = 0;
    unsigned long long v = 0;
    int field = 3;
    const char *p = close_paren + 2;
    st = *p;
    while (*p && field < 22) {
        p = strchr(p, ' ');
        if (!p)
            return false;
        p++;
        field++;
    }
    if (field != 22)
        return false;
    v = strtoull(p, nullptr, 10);
    if (start)
        *start = v;
    if (state)
        *state = st;
    return true;
}

const char *describe_status(int code)
{
    switch (code) {
    case 0: return "the game disconnected (or Steam was told to stop)";
    case 1: return "the proxy could not listen on its socket";
    case 2: return "the proxy could not load the library";
    case 3: return "no game connected in time";
    case 4: return "the engine process vanished";
    case 5: return "the proxy had to be killed";
    case 64: return "bad arguments";
    default: return "unexpected";
    }
}

bool socket_accepts(const std::string &path)
{
    struct sockaddr_un a;
    memset(&a, 0, sizeof a);
    a.sun_family = AF_UNIX;
    if (path.size() >= sizeof a.sun_path)
        return false;
    memcpy(a.sun_path, path.c_str(), path.size());
    int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (fd < 0)
        return false;
    bool ok = connect(fd, reinterpret_cast<struct sockaddr *>(&a), sizeof a) == 0;
    close(fd);
    return ok;
}

void write_pidfile(const std::string &path)
{
    std::string tmp = path + ".tmp";
    FILE *f = fopen(tmp.c_str(), "w");
    if (!f)
        return;
    fprintf(f, "%ld\n", static_cast<long>(getpid()));
    fclose(f);
    rename(tmp.c_str(), path.c_str());
}

// The supervisor. ready_fd >= 0: tell the front process ("ready <proxy pid>" or "failed <status>").
int supervise(const Options &o, int ready_fd)
{
    if (!o.log.empty()) {
        int fd = open(o.log.c_str(), O_WRONLY | O_CREAT | O_APPEND | O_CLOEXEC, 0600);
        if (fd < 0)
            fprintf(stderr, "lanner-steam-run: cannot open the log %s: %s\n", o.log.c_str(), strerror(errno));
        else {
            dup2(fd, 2);
            if (o.detach)
                dup2(fd, 1);
            close(fd);
        }
    }
    auto tell = [&](const char *fmt, long v) {
        if (ready_fd < 0)
            return;
        char line[80];
        int n = snprintf(line, sizeof line, fmt, v);
        if (write(ready_fd, line, static_cast<size_t>(n)) < 0) {
        }
        close(ready_fd);
        ready_fd = -1;
    };
    if (pipe2(g_selfpipe, O_CLOEXEC | O_NONBLOCK) != 0)
        return 66;
    struct sigaction sa;
    memset(&sa, 0, sizeof sa);
    sa.sa_handler = on_signal;
    sigaction(SIGTERM, &sa, nullptr);
    sigaction(SIGINT, &sa, nullptr);
    sigaction(SIGHUP, &sa, nullptr);
    signal(SIGPIPE, SIG_IGN);
    write_pidfile(o.pidfile);

    unsigned long long watch_start = 0;
    if (o.watch_pid > 0 && !process_start(o.watch_pid, &watch_start, nullptr)) {
        say("engine process %ld is not running: nothing to start the proxy for", o.watch_pid);
        tell("failed %ld\n", 4);
        unlink(o.pidfile.c_str());
        return 4;
    }

    pid_t proxy = fork();
    if (proxy < 0) {
        say("fork failed: %s", strerror(errno));
        tell("failed %ld\n", 66);
        unlink(o.pidfile.c_str());
        return 66;
    }
    if (proxy == 0) {
        prctl(PR_SET_PDEATHSIG, SIGTERM);  // the supervisor killed (not stopped): the proxy still shuts Steam down
        signal(SIGTERM, SIG_DFL);
        signal(SIGINT, SIG_DFL);
        signal(SIGHUP, SIG_DFL);
        setenv("SteamAppId", o.app.c_str(), 1);
        setenv("SteamGameId", o.app.c_str(), 1);
        for (const std::string &kv : o.env) {
            size_t eq = kv.find('=');
            setenv(kv.substr(0, eq).c_str(), kv.substr(eq + 1).c_str(), 1);
        }
        std::string wait = std::to_string(o.wait_ms);
        execl(o.proxy.c_str(), "lanner-steam-proxy", "--socket", o.socket.c_str(), "--lib", o.lib.c_str(), "--wait-ms",
              wait.c_str(), static_cast<char *>(nullptr));
        fprintf(stderr, "lanner-steam-run: cannot execute %s: %s\n", o.proxy.c_str(), strerror(errno));
        _exit(66);
    }
    const int64_t started = now_ms();
    say("started proxy pid %ld for app %s (socket %s, library %s, waits %ld ms for a game%s)", static_cast<long>(proxy),
        o.app.c_str(), o.socket.c_str(), o.lib.c_str(), o.wait_ms,
        o.watch_pid > 0 ? (", tied to engine process " + std::to_string(o.watch_pid)).c_str() : "");

    bool ready = false, stopping = false, killed = false, engine_gone = false;
    int64_t stop_at = 0;
    int status = 0;
    int exit_code = 0;
    for (;;) {
        pid_t r = waitpid(proxy, &status, WNOHANG);
        if (r == proxy)
            break;
        if (r < 0 && errno != EINTR) {
            say("waitpid failed: %s", strerror(errno));
            status = 0;
            break;
        }
        const int64_t now = now_ms();
        if (!ready && socket_accepts(o.socket)) {
            ready = true;
            say("proxy is listening on %s (%lld ms)", o.socket.c_str(), static_cast<long long>(now - started));
            tell("ready %ld\n", static_cast<long>(proxy));
        }
        if (!stopping && g_term) {
            say("asked to stop: telling the proxy to shut Steam down");
            kill(proxy, SIGTERM);
            stopping = true;
            stop_at = now;
        }
        if (!stopping && o.watch_pid > 0) {
            unsigned long long start = 0;
            char state = 0;
            if (!process_start(o.watch_pid, &start, &state) || start != watch_start || state == 'Z' || state == 'X') {
                say("engine process %ld is gone: telling the proxy to shut Steam down", o.watch_pid);
                kill(proxy, SIGTERM);
                stopping = engine_gone = true;
                stop_at = now;
            }
        }
        if (stopping && !killed && now - stop_at > o.grace_ms) {
            say("the proxy did not exit within %ld ms of being asked: killing it", o.grace_ms);
            kill(proxy, SIGKILL);
            killed = true;
        }
        struct pollfd p = {g_selfpipe[0], POLLIN, 0};
        poll(&p, 1, 100);
        char drain[16];
        while (read(g_selfpipe[0], drain, sizeof drain) > 0) {
        }
    }
    const double secs = static_cast<double>(now_ms() - started) / 1000.0;
    if (WIFEXITED(status))
        exit_code = WEXITSTATUS(status);
    else if (WIFSIGNALED(status))
        exit_code = 128 + WTERMSIG(status);
    if (killed)
        exit_code = 5;
    else if (engine_gone && exit_code == 0)
        exit_code = 4;
    if (WIFSIGNALED(status))
        say("proxy pid %ld was killed by signal %d after %.1f s", static_cast<long>(proxy), WTERMSIG(status), secs);
    else
        say("proxy pid %ld exited with status %d after %.1f s: %s", static_cast<long>(proxy), WEXITSTATUS(status), secs,
            describe_status(WEXITSTATUS(status)));
    say("proxy reaped; Steam no longer sees pid %ld as the game", static_cast<long>(proxy));
    unlink(o.socket.c_str());
    unlink(o.pidfile.c_str());
    tell("failed %ld\n", exit_code ? exit_code : 1);
    return exit_code;
}

int do_stop(const Options &o)
{
    FILE *f = fopen(o.pidfile.c_str(), "r");
    long pid = 0;
    if (!f || fscanf(f, "%ld", &pid) != 1 || pid <= 0) {
        if (f)
            fclose(f);
        fprintf(stderr, "lanner-steam-run: no supervisor recorded in %s: nothing to stop\n", o.pidfile.c_str());
        return 0;
    }
    fclose(f);
    if (kill(static_cast<pid_t>(pid), SIGTERM) != 0 && errno == ESRCH) {
        fprintf(stderr, "lanner-steam-run: supervisor %ld is already gone\n", pid);
        unlink(o.pidfile.c_str());
        return 0;
    }
    for (int i = 0; i < 300; i++) {
        unsigned long long start;
        char state = 0;
        if (kill(static_cast<pid_t>(pid), 0) != 0 || !process_start(pid, &start, &state) || state == 'Z') {
            printf("lanner-steam-run: supervisor %ld stopped\n", pid);
            return 0;
        }
        struct timespec ts = {0, 100000000};
        nanosleep(&ts, nullptr);
    }
    fprintf(stderr, "lanner-steam-run: supervisor %ld did not stop within 30 s\n", pid);
    return 1;
}

}  // namespace

int main(int argc, char **argv)
{
    Options o;
    for (int i = 1; i < argc; i++) {
        std::string a = argv[i];
        auto next = [&]() -> const char * {
            if (i + 1 >= argc)
                usage(("missing value for " + a).c_str());
            return argv[++i];
        };
        if (a == "--app")
            o.app = next();
        else if (a == "--socket")
            o.socket = next();
        else if (a == "--lib")
            o.lib = next();
        else if (a == "--proxy")
            o.proxy = next();
        else if (a == "--log")
            o.log = next();
        else if (a == "--pidfile")
            o.pidfile = next();
        else if (a == "--wait-ms")
            o.wait_ms = atol(next());
        else if (a == "--grace-ms")
            o.grace_ms = atol(next());
        else if (a == "--watch-pid")
            o.watch_pid = atol(next());
        else if (a == "--env") {
            std::string kv = next();
            if (kv.find('=') == std::string::npos || kv[0] == '=')
                usage("--env wants K=V");
            o.env.push_back(kv);
        } else if (a == "--detach")
            o.detach = true;
        else if (a == "--stop")
            o.stop = true;
        else if (a == "--allow-plain-library")
            o.allow_plain = true;
        else
            usage(("unknown argument " + a).c_str());
    }
    if (o.socket.empty())
        usage("--socket is required");
    if (o.pidfile.empty())
        o.pidfile = o.socket + ".pid";
    if (o.stop)
        return do_stop(o);
    if (o.app.empty() || o.lib.empty())
        usage("--app and --lib are required");
    if (o.app.find_first_not_of("0123456789") != std::string::npos || o.app == "0")
        usage("--app must be a Steam app id (digits)");
    if (o.socket.size() >= sizeof(sockaddr_un::sun_path))
        usage("--socket is too long for a unix socket path");
    if (o.wait_ms <= 0 || o.grace_ms <= 0)
        usage("--wait-ms and --grace-ms must be positive");
    if (o.proxy.empty())
        o.proxy = exe_dir() + "/lanner-steam-proxy";
    if (access(o.lib.c_str(), R_OK) != 0) {
        fprintf(stderr, "lanner-steam-run: cannot read the library %s: %s\n", o.lib.c_str(), strerror(errno));
        return 66;
    }
    if (access(o.proxy.c_str(), X_OK) != 0) {
        fprintf(stderr, "lanner-steam-run: cannot execute the proxy %s: %s\n", o.proxy.c_str(), strerror(errno));
        return 66;
    }
    if (!o.allow_plain && !has_bridge(o.lib)) {
        fprintf(stderr,
                "lanner-steam-run: %s has no steam bridge in front of it (no \"steam-bridge: \" in the file).\n"
                "The game asks for older interface versions than Valve's library is built for, and the Steam client\n"
                "serves exactly those, so the library's functions would run on the wrong vtable slots (GetAppID read\n"
                "the battery level in lab 6). Use the bridge (tools/native-engine/steam-bridge) as the library, or\n"
                "--allow-plain-library if you know the library matches the game's SDK.\n",
                o.lib.c_str());
        return 65;
    }

    if (!o.detach)
        return supervise(o, -1);

    int ready[2];
    if (pipe2(ready, O_CLOEXEC) != 0)
        return 66;
    pid_t first = fork();
    if (first < 0)
        return 66;
    if (first == 0) {
        setsid();
        pid_t second = fork();
        if (second != 0)
            _exit(second < 0 ? 66 : 0);
        close(ready[0]);
        int null = open("/dev/null", O_RDWR);
        dup2(null, 0);
        if (o.log.empty())
            dup2(null, 2);
        dup2(null, 1);
        _exit(supervise(o, ready[1]));
    }
    close(ready[1]);
    int st = 0;
    waitpid(first, &st, 0);
    char line[80] = {0};
    struct pollfd p = {ready[0], POLLIN, 0};
    if (poll(&p, 1, 20000) <= 0) {
        fprintf(stderr, "lanner-steam-run: the proxy was not listening after 20 s (see %s)\n",
                o.log.empty() ? "its output" : o.log.c_str());
        return 66;
    }
    ssize_t n = read(ready[0], line, sizeof line - 1);
    long v = 0;
    if (n > 0 && sscanf(line, "ready %ld", &v) == 1) {
        printf("lanner-steam-run: ready; supervisor pid file %s, proxy pid %ld, socket %s%s%s\n", o.pidfile.c_str(), v,
               o.socket.c_str(), o.log.empty() ? "" : ", log ", o.log.c_str());
        return 0;
    }
    int code = 66;
    if (n > 0 && sscanf(line, "failed %ld", &v) == 1)
        code = static_cast<int>(v);
    fprintf(stderr, "lanner-steam-run: the proxy ended before it was listening (status %d: %s); see %s\n", code,
            describe_status(code), o.log.empty() ? "stderr" : o.log.c_str());
    return code;
}
