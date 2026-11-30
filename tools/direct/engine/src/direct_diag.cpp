#include "direct_diag.h"

#if defined(__linux__)

#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <pthread.h>
#include <semaphore.h>
#include <signal.h>
#include <stdarg.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/syscall.h>
#include <sys/uio.h>
#include <time.h>
#include <ucontext.h>
#include <unistd.h>

#if defined(__ANDROID__)
#include <android/log.h>
#else
#include <execinfo.h>
#endif

namespace direct_diag {

std::atomic<bool> counting{ false };

namespace {

const char *const COUNTER_NAMES[COUNTER_MAX] = { "tex convert", "tex upload", "pipelines", "shaders", "loads main", "loads other" };
std::atomic<uint64_t> totals[COUNTER_MAX], total_ns[COUNTER_MAX], total_bytes[COUNTER_MAX];
std::atomic<int> in_flight[COUNTER_MAX];

void (*sink)(const char *) = nullptr;
bool timeline = false;
double timeline_secs = 90.0;
double stall_secs = 0.0;
bool stall_sigquit = false;
char stall_file[512];
double process_start_boot_s = 0.0;

std::atomic<uint64_t> frames{ 0 };
std::atomic<uint64_t> last_frame_ns{ 0 };
uint64_t last_line_ns = 0;
uint64_t longest_gap_ns = 0;

double boot_s() {
	timespec ts;
	clock_gettime(CLOCK_BOOTTIME, &ts);
	return double(ts.tv_sec) + double(ts.tv_nsec) / 1e9;
}

// Seconds after boot at which this process started (field 22 of /proc/self/stat), so "+s" counts from the fork.
double read_process_start() {
	char buf[1024];
	const int fd = open("/proc/self/stat", O_RDONLY | O_CLOEXEC);
	if (fd < 0) {
		return boot_s();
	}
	const ssize_t n = read(fd, buf, sizeof(buf) - 1);
	close(fd);
	if (n <= 0) {
		return boot_s();
	}
	buf[n] = 0;
	const char *p = strrchr(buf, ')');
	if (!p) {
		return boot_s();
	}
	p++;
	for (int field = 3; field < 22 && p; field++) {
		p = strchr(p + 1, ' ');
	}
	if (!p) {
		return boot_s();
	}
	return double(strtoull(p + 1, nullptr, 10)) / double(sysconf(_SC_CLK_TCK));
}

// --- Stall dump -------------------------------------------------------------------------------------------

constexpr int MAX_THREADS = 256;
constexpr int MAX_FRAMES = 64;

struct ThreadDump {
	pid_t tid;
	char name[24];
	char state;
	unsigned long long cpu_ticks;
	bool answered;
	bool blocked;
	int n;
	uintptr_t pc[MAX_FRAMES];
};
ThreadDump dumps[MAX_THREADS];

int dump_signal = 0;
std::atomic<pid_t> target_tid{ 0 };
ThreadDump *target = nullptr;
sem_t answered;
std::atomic<bool> safe_read_works{ true };
pthread_mutex_t dump_mutex = PTHREAD_MUTEX_INITIALIZER;
int stall_fd = -1;

bool read_words(uintptr_t p_at, uintptr_t *r_out, int p_count, uintptr_t p_sp) {
	if (safe_read_works.load(std::memory_order_relaxed)) {
		iovec local = { r_out, sizeof(uintptr_t) * p_count };
		iovec remote = { reinterpret_cast<void *>(p_at), sizeof(uintptr_t) * p_count };
		const ssize_t got = syscall(SYS_process_vm_readv, getpid(), &local, 1, &remote, 1, 0);
		if (got == ssize_t(sizeof(uintptr_t) * p_count)) {
			return true;
		}
		if (errno != ENOSYS && errno != EPERM) {
			return false;
		}
		safe_read_works.store(false, std::memory_order_relaxed);
	}
	// Without the checked read: only addresses just above the stack pointer, on the stack in every sane case.
	if (p_at < p_sp || p_at > p_sp + (8u << 20) || (p_at & 7)) {
		return false;
	}
	memcpy(r_out, reinterpret_cast<const void *>(p_at), sizeof(uintptr_t) * p_count);
	return true;
}

void on_dump_signal(int, siginfo_t *, void *p_uc) {
	const int saved = errno;
	if (pid_t(syscall(SYS_gettid)) != target_tid.load(std::memory_order_acquire) || !target) {
		errno = saved;
		return;
	}
	ThreadDump &d = *target;
#if defined(__aarch64__)
	const ucontext_t *uc = static_cast<const ucontext_t *>(p_uc);
	const uintptr_t sp = uintptr_t(uc->uc_mcontext.sp);
	uintptr_t fp = uintptr_t(uc->uc_mcontext.regs[29]);
	d.pc[d.n++] = uintptr_t(uc->uc_mcontext.pc);
	// A leaf (a system call stub) has not pushed its frame yet: the link register is its caller.
	d.pc[d.n++] = uintptr_t(uc->uc_mcontext.regs[30]);
	while (d.n < MAX_FRAMES && fp && !(fp & 7)) {
		uintptr_t frame[2];
		if (!read_words(fp, frame, 2, sp)) {
			break;
		}
		if (frame[1]) {
			d.pc[d.n++] = frame[1];
		}
		if (frame[0] <= fp) {
			break;
		}
		fp = frame[0];
	}
#elif !defined(__ANDROID__)
	(void)p_uc;
	void *raw[MAX_FRAMES];
	const int got = backtrace(raw, MAX_FRAMES);
	for (int i = 0; i < got; i++) {
		d.pc[d.n++] = uintptr_t(raw[i]);
	}
#else
	(void)p_uc;
#endif
	d.answered = true;
	target_tid.store(0, std::memory_order_release);
	sem_post(&answered);
	errno = saved;
}

void out(const char *p_fmt, ...) __attribute__((format(printf, 1, 2)));
void out(const char *p_fmt, ...) {
	char line[700];
	va_list ap;
	va_start(ap, p_fmt);
	int n = vsnprintf(line, sizeof(line) - 1, p_fmt, ap);
	va_end(ap);
	if (n < 0) {
		return;
	}
	if (n > int(sizeof(line)) - 2) {
		n = int(sizeof(line)) - 2;
	}
#if defined(__ANDROID__)
	__android_log_write(ANDROID_LOG_ERROR, "DirectStall", line);
#endif
	line[n] = '\n';
	ssize_t unused = write(STDERR_FILENO, line, n + 1);
	if (stall_fd >= 0) {
		unused = write(stall_fd, line, n + 1);
	}
	(void)unused;
}

bool read_small(const char *p_path, char *r_buf, int p_size) {
	const int fd = open(p_path, O_RDONLY | O_CLOEXEC);
	if (fd < 0) {
		return false;
	}
	const ssize_t n = read(fd, r_buf, p_size - 1);
	close(fd);
	if (n <= 0) {
		return false;
	}
	r_buf[n] = 0;
	return true;
}

int list_threads() {
	int count = 0;
	const int fd = open("/proc/self/task", O_RDONLY | O_DIRECTORY | O_CLOEXEC);
	if (fd < 0) {
		return 0;
	}
	struct Entry {
		uint64_t ino;
		int64_t off;
		unsigned short reclen;
		unsigned char type;
		char name[1];
	};
	char buf[8192];
	for (;;) {
		const long n = syscall(SYS_getdents64, fd, buf, sizeof(buf));
		if (n <= 0) {
			break;
		}
		for (long at = 0; at < n;) {
			const Entry *e = reinterpret_cast<const Entry *>(buf + at);
			at += e->reclen;
			if (e->name[0] < '0' || e->name[0] > '9' || count >= MAX_THREADS) {
				continue;
			}
			ThreadDump &d = dumps[count++];
			memset(&d, 0, sizeof(d));
			d.tid = pid_t(atoi(e->name));
			d.state = '?';
		}
	}
	close(fd);
	return count;
}

void read_thread_stat(ThreadDump &r_d) {
	char path[64], buf[600];
	snprintf(path, sizeof(path), "/proc/self/task/%d/stat", int(r_d.tid));
	if (!read_small(path, buf, sizeof(buf))) {
		return;
	}
	const char *open_paren = strchr(buf, '(');
	const char *close_paren = strrchr(buf, ')');
	if (!open_paren || !close_paren || close_paren < open_paren) {
		return;
	}
	size_t len = size_t(close_paren - open_paren - 1);
	if (len > sizeof(r_d.name) - 1) {
		len = sizeof(r_d.name) - 1;
	}
	memcpy(r_d.name, open_paren + 1, len);
	r_d.name[len] = 0;
	const char *p = close_paren + 1;
	if (p[0] == ' ' && p[1]) {
		r_d.state = p[1];
	}
	// utime and stime are fields 14 and 15; the state is field 3.
	for (int field = 3; field < 14 && p; field++) {
		p = strchr(p + 1, ' ');
	}
	if (p) {
		unsigned long long utime = 0, stime = 0;
		if (sscanf(p + 1, "%llu %llu", &utime, &stime) == 2) {
			r_d.cpu_ticks = utime + stime;
		}
	}
}

// Driver threads often block every signal; asking them would only cost the wait.
bool blocks_signal(pid_t p_tid, int p_signal) {
	char path[64], buf[2048];
	snprintf(path, sizeof(path), "/proc/self/task/%d/status", int(p_tid));
	if (!read_small(path, buf, sizeof(buf))) {
		return false;
	}
	const char *line = strstr(buf, "SigBlk:");
	if (!line) {
		return false;
	}
	const unsigned long long mask = strtoull(line + 7, nullptr, 16);
	return (mask >> (p_signal - 1)) & 1;
}

struct Place {
	uintptr_t pc;
	uintptr_t rel;
	bool in_file;
	char module[56];
};
char mono_path[300];
bool stall_mono = true;
constexpr int MAX_PLACES = 4096;
Place places[MAX_PLACES];
int place_count = 0;

// One pass over /proc/self/maps, no allocation: where each collected address lies, as module + offset from the
// module's load address (what nm and godot.syms print).
void place_addresses(int p_threads) {
	place_count = 0;
	for (int t = 0; t < p_threads; t++) {
		for (int i = 0; i < dumps[t].n && place_count < MAX_PLACES; i++) {
			bool seen = false;
			for (int k = 0; k < place_count && !seen; k++) {
				seen = places[k].pc == dumps[t].pc[i];
			}
			if (!seen) {
				places[place_count].pc = dumps[t].pc[i];
				places[place_count].rel = dumps[t].pc[i];
				places[place_count].module[0] = 0;
				places[place_count].in_file = false;
				place_count++;
			}
		}
	}
	const int fd = open("/proc/self/maps", O_RDONLY | O_CLOEXEC);
	if (fd < 0) {
		return;
	}
	static char buf[1 << 16];
	size_t have = 0;
	char group_path[300] = "";
	uintptr_t group_base = 0;
	for (;;) {
		const ssize_t n = read(fd, buf + have, sizeof(buf) - 1 - have);
		if (n <= 0 && have == 0) {
			break;
		}
		if (n > 0) {
			have += size_t(n);
		}
		buf[have] = 0;
		char *line = buf;
		for (;;) {
			char *nl = strchr(line, '\n');
			if (!nl) {
				if (n <= 0 && *line) {
					nl = line + strlen(line);
				} else {
					break;
				}
			}
			const bool last = *nl == 0;
			*nl = 0;
			unsigned long long start = 0, end = 0, offset = 0;
			char perms[8] = "";
			int path_at = 0;
			if (sscanf(line, "%llx-%llx %7s %llx %*s %*s %n", &start, &end, perms, &offset, &path_at) >= 4) {
				const char *path = path_at ? line + path_at : "";
				if (!mono_path[0] && strstr(path, "/libmonosgen-2.0.so")) {
					snprintf(mono_path, sizeof(mono_path), "%s", path);
				}
				// A library mapped straight out of an APK shares its path with its neighbours: its ELF header starts it.
				uintptr_t head = 0;
				const bool elf = perms[0] == 'r' && safe_read_works.load(std::memory_order_relaxed) && read_words(uintptr_t(start), &head, 1, 0) && (head & 0xffffffffu) == 0x464c457fu;
				if (strcmp(path, group_path) != 0 || elf) {
					snprintf(group_path, sizeof(group_path), "%s", path);
					group_base = uintptr_t(start);
				}
				for (int k = 0; k < place_count; k++) {
					if (places[k].pc >= start && places[k].pc < end) {
						const char *base = strrchr(path, '/');
						base = base ? base + 1 : path;
						snprintf(places[k].module, sizeof(places[k].module), "%s", *base ? base : "[anon]");
						// Anonymous memory (JIT code) keeps its address: offsets would collide between regions.
						places[k].rel = *path == '/' ? places[k].pc - group_base : places[k].pc;
						places[k].in_file = *path == '/';
					}
				}
			}
			if (last) {
				line = nl;
				break;
			}
			line = nl + 1;
		}
		have = strlen(line);
		memmove(buf, line, have);
		if (n <= 0) {
			break;
		}
	}
	close(fd);
}

const Place *place_of(uintptr_t p_pc) {
	for (int k = 0; k < place_count; k++) {
		if (places[k].pc == p_pc) {
			return &places[k];
		}
	}
	return nullptr;
}

void counters_text(char *r_out, int p_size) {
	int at = 0;
	for (int c = 0; c < COUNTER_MAX && at < p_size - 1; c++) {
		at += snprintf(r_out + at, size_t(p_size - at), "%s%s %llu (%.0f ms", c ? " | " : "", COUNTER_NAMES[c],
				(unsigned long long)totals[c].load(), double(total_ns[c].load()) / 1e6);
		if (at < p_size - 1 && total_bytes[c].load()) {
			at += snprintf(r_out + at, size_t(p_size - at), ", %.1f MB", double(total_bytes[c].load()) / 1048576.0);
		}
		if (at < p_size - 1 && in_flight[c].load()) {
			at += snprintf(r_out + at, size_t(p_size - at), ", %d running", in_flight[c].load());
		}
		if (at < p_size - 1) {
			at += snprintf(r_out + at, size_t(p_size - at), ")");
		}
	}
}

void dump(const char *p_why) {
	pthread_mutex_lock(&dump_mutex);
	if (stall_file[0] && stall_fd < 0) {
		stall_fd = open(stall_file, O_WRONLY | O_CREAT | O_APPEND | O_CLOEXEC, 0644);
	}
	const pid_t self = pid_t(syscall(SYS_gettid));
	const int count = list_threads();
	char counters[600];
	counters_text(counters, sizeof(counters));
	out("direct: stall: %s; +%.3f s; %llu frames so far; %d threads; pid %d", p_why, boot_s() - process_start_boot_s,
			(unsigned long long)frames.load(), count, int(getpid()));
	out("direct: stall: counters: %s", counters);
	for (int t = 0; t < count; t++) {
		ThreadDump &d = dumps[t];
		read_thread_stat(d);
		if (d.tid == self || !dump_signal) {
			continue;
		}
		if (blocks_signal(d.tid, dump_signal)) {
			d.blocked = true;
			continue;
		}
		target = &d;
		target_tid.store(d.tid, std::memory_order_release);
		if (syscall(SYS_tgkill, getpid(), d.tid, dump_signal) != 0) {
			target_tid.store(0, std::memory_order_release);
			continue;
		}
		timespec until;
		clock_gettime(CLOCK_REALTIME, &until);
		until.tv_nsec += 300 * 1000000;
		if (until.tv_nsec >= 1000000000) {
			until.tv_sec++;
			until.tv_nsec -= 1000000000;
		}
		while (sem_timedwait(&answered, &until) != 0 && errno == EINTR) {
		}
		if (!d.answered) {
			// A thread that blocks the signal: stop it from writing into the slot later.
			target_tid.store(0, std::memory_order_release);
			timespec settle = { 0, 20 * 1000000 };
			nanosleep(&settle, nullptr);
		}
	}
	target = nullptr;
	place_addresses(count);
	for (int t = 0; t < count; t++) {
		const ThreadDump &d = dumps[t];
		out("direct: stall: thread %d \"%s\" state %c cpu %llu ticks%s", int(d.tid), d.name, d.state, d.cpu_ticks,
				d.tid == self ? " (the watchdog)" : (d.answered ? "" : (d.blocked ? " (no stack: the thread blocks signals)" : " (no stack: the thread did not answer the signal)")));
		for (int i = 0; i < d.n; i++) {
			const Place *p = place_of(d.pc[i]);
			if (p && p->module[0]) {
				out("direct: stall:   %d #%02d %s+0x%llx", int(d.tid), i, p->module, (unsigned long long)p->rel);
			} else {
				out("direct: stall:   %d #%02d 0x%llx", int(d.tid), i, (unsigned long long)d.pc[i]);
			}
		}
	}
	out("direct: stall: end of stacks (%d places); exported names follow", place_count);
	// Last, because the dynamic linker's lock may be held by a stuck thread: everything above is already written.
	for (int k = 0; k < place_count; k++) {
		Dl_info info;
		if (places[k].module[0] && dladdr(reinterpret_cast<void *>(places[k].pc), &info) && info.dli_sname) {
			out("direct: stall: name %s+0x%llx = %s+0x%llx", places[k].module, (unsigned long long)places[k].rel, info.dli_sname,
					(unsigned long long)(places[k].pc - uintptr_t(info.dli_saddr)));
		}
	}
	// Mono's own lookup for code it compiled (frames in anonymous memory). After everything else: it runs runtime code
	// on this thread, and only once the runtime is up. mono_pmip_u, not mono_pmip: the latter enters a GC-unsafe region,
	// which aborts on a thread the runtime does not know.
	if (stall_mono && mono_path[0]) {
		void *mono = dlopen(mono_path, RTLD_NOW | RTLD_NOLOAD);
		void *(*root_domain)() = mono ? reinterpret_cast<void *(*)()>(dlsym(mono, "mono_get_root_domain")) : nullptr;
		char *(*pmip)(void *) = mono ? reinterpret_cast<char *(*)(void *)>(dlsym(mono, "mono_pmip_u")) : nullptr;
		if (root_domain && pmip && root_domain()) {
			out("direct: stall: managed names follow (mono_pmip_u)");
			for (int k = 0; k < place_count; k++) {
				if (places[k].in_file || !places[k].module[0]) {
					continue;
				}
				const char *name = pmip(reinterpret_cast<void *>(places[k].pc));
				if (name) {
					out("direct: stall: name %s+0x%llx = %s", places[k].module, (unsigned long long)places[k].rel, name);
				}
			}
		} else {
			out("direct: stall: no managed names (%s)", !mono ? "the runtime library could not be reopened" : (!pmip || !root_domain ? "no mono_pmip_u in it" : "the runtime is not up yet"));
		}
	}
	out("direct: stall: end of dump");
	pthread_mutex_unlock(&dump_mutex);
}

void *watchdog(void *) {
#if defined(__ANDROID__) || defined(__GLIBC__)
	pthread_setname_np(pthread_self(), "direct-stall");
#endif
	int dumped = 0;
	uint64_t seen_frame_ns = 0;
	for (;;) {
		timespec nap = { 0, 250 * 1000000 };
		nanosleep(&nap, nullptr);
		const uint64_t last = last_frame_ns.load(std::memory_order_relaxed);
		const uint64_t now = now_ns();
		if (last != seen_frame_ns) {
			if (dumped) {
				out("direct: stall: frames resumed after %.1f s without one", double(last - seen_frame_ns) / 1e9);
			}
			seen_frame_ns = last;
			dumped = 0;
			continue;
		}
		const double quiet = double(now - last) / 1e9;
		if ((dumped == 0 && quiet >= stall_secs) || (dumped == 1 && quiet >= stall_secs * 3.0)) {
			char why[96];
			snprintf(why, sizeof(why), "no frame for %.1f s (dump %d of 2)", quiet, dumped + 1);
			dump(why);
			dumped++;
#if defined(__ANDROID__)
			if (dumped == 1 && stall_sigquit) {
				out("direct: stall: sending SIGQUIT to this process for the runtime's own trace");
				kill(getpid(), SIGQUIT);
			}
#endif
		}
	}
	return nullptr;
}

void start_watchdog() {
	sem_init(&answered, 0, 0);
	for (int sig = SIGRTMAX - 1; sig > SIGRTMIN + 8; sig--) {
		struct sigaction old;
		if (sigaction(sig, nullptr, &old) == 0 && !(old.sa_flags & SA_SIGINFO) && old.sa_handler == SIG_DFL) {
			struct sigaction sa;
			memset(&sa, 0, sizeof(sa));
			sa.sa_sigaction = on_dump_signal;
			sa.sa_flags = SA_SIGINFO | SA_RESTART;
			sigemptyset(&sa.sa_mask);
			if (sigaction(sig, &sa, nullptr) == 0) {
				dump_signal = sig;
				break;
			}
		}
	}
#if !defined(__ANDROID__) && !defined(__aarch64__)
	// The first backtrace() loads the unwinder; not something to do inside a signal handler.
	void *warm[2];
	backtrace(warm, 2);
#endif
	last_frame_ns.store(now_ns());
	pthread_t thread;
	pthread_attr_t attr;
	pthread_attr_init(&attr);
	pthread_attr_setdetachstate(&attr, PTHREAD_CREATE_DETACHED);
	pthread_create(&thread, &attr, watchdog, nullptr);
	pthread_attr_destroy(&attr);
}

void say(const char *p_line) {
	if (sink) {
		sink(p_line);
	} else {
		fprintf(stderr, "%s\n", p_line);
	}
}

} // namespace

uint64_t now_ns() {
	timespec ts;
	clock_gettime(CLOCK_MONOTONIC, &ts);
	return uint64_t(ts.tv_sec) * 1000000000ull + uint64_t(ts.tv_nsec);
}

void begin(Counter p_counter) {
	in_flight[p_counter].fetch_add(1, std::memory_order_relaxed);
}

void end(Counter p_counter, uint64_t p_ns, uint64_t p_bytes) {
	in_flight[p_counter].fetch_sub(1, std::memory_order_relaxed);
	totals[p_counter].fetch_add(1, std::memory_order_relaxed);
	total_ns[p_counter].fetch_add(p_ns, std::memory_order_relaxed);
	total_bytes[p_counter].fetch_add(p_bytes, std::memory_order_relaxed);
}

void cancel(Counter p_counter) {
	in_flight[p_counter].fetch_sub(1, std::memory_order_relaxed);
}

bool timeline_on() {
	return timeline;
}

bool stall_on() {
	return stall_secs > 0.0;
}

void counters_line(char *r_out, int p_size) {
	counters_text(r_out, p_size);
}

void dump_now(const char *p_why) {
	dump(p_why);
}

void start_from_env(void (*p_sink)(const char *)) {
	sink = p_sink;
	process_start_boot_s = read_process_start();
	const char *t = getenv("DROIDDECK_DIRECT_TIMELINE");
	if (t && *t && strcmp(t, "0") != 0) {
		timeline = true;
		const double secs = atof(t);
		if (secs > 1.0) {
			timeline_secs = secs;
		}
	}
	const char *s = getenv("DROIDDECK_DIRECT_STALL_DUMP");
	if (s && atof(s) >= 0.5) {
		stall_secs = atof(s);
		const char *f = getenv("DROIDDECK_DIRECT_STALL_FILE");
		snprintf(stall_file, sizeof(stall_file), "%s", f ? f : "");
		const char *q = getenv("DROIDDECK_DIRECT_STALL_SIGQUIT");
		stall_sigquit = q && q[0] == '1';
		const char *m = getenv("DROIDDECK_DIRECT_STALL_MONO");
		stall_mono = !(m && m[0] == '0');
	}
	if (!timeline && !stall_on()) {
		return;
	}
	counting.store(true);
	if (stall_on()) {
		start_watchdog();
		char line[700];
		snprintf(line, sizeof(line), "direct: stall watchdog: dump after %.1f s without a frame (signal %d%s%s%s)", stall_secs, dump_signal,
				stall_file[0] ? ", file " : "", stall_file, stall_sigquit ? ", then SIGQUIT" : "");
		say(line);
	}
	mark("engine start");
}

void mark(const char *p_name) {
	if (!timeline) {
		return;
	}
	char counters[600], line[900];
	counters_text(counters, sizeof(counters));
	snprintf(line, sizeof(line), "direct: timeline : +%.3f s %s | frames %llu | %s", boot_s() - process_start_boot_s, p_name,
			(unsigned long long)frames.load(), counters);
	say(line);
}

void frame() {
	if (!counting.load(std::memory_order_relaxed)) {
		return;
	}
	const uint64_t now = now_ns();
	const uint64_t before = last_frame_ns.exchange(now, std::memory_order_relaxed);
	const uint64_t n = frames.fetch_add(1, std::memory_order_relaxed) + 1;
	if (!timeline) {
		return;
	}
	if (before && now - before > longest_gap_ns) {
		longest_gap_ns = now - before;
	}
	if (n == 1 || (now - last_line_ns >= 1000000000ull && boot_s() - process_start_boot_s < timeline_secs)) {
		char name[96];
		if (n == 1) {
			snprintf(name, sizeof(name), "first frame done");
		} else {
			snprintf(name, sizeof(name), "frame %llu (longest gap since the last line %.0f ms)", (unsigned long long)n, double(longest_gap_ns) / 1e6);
		}
		last_line_ns = now;
		longest_gap_ns = 0;
		mark(name);
	}
}

} // namespace direct_diag

#else // not Linux: the calls exist and do nothing.

namespace direct_diag {
std::atomic<bool> counting{ false };
uint64_t now_ns() { return 0; }
void begin(Counter) {}
void end(Counter, uint64_t, uint64_t) {}
void cancel(Counter) {}
void start_from_env(void (*)(const char *)) {}
void mark(const char *) {}
void frame() {}
bool timeline_on() { return false; }
bool stall_on() { return false; }
void counters_line(char *r_out, int p_size) {
	if (p_size > 0) {
		r_out[0] = 0;
	}
}
void dump_now(const char *) {}
} // namespace direct_diag

#endif
