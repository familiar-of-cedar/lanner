// Lanner Direct: the engine's own per-frame log (docs/direct/pacing-1.md, "Frame log"). Header only and free of
// engine types, so the engine (core/config/direct_framelog.h, copied by direct_framelog.py) and the off-phone
// overhead test (tools/direct/engine/tests/test_framelog.py) compile the same code.
//
// Two rings, each written by one thread without a lock:
//   presents:   the time just before and just after vkQueuePresentKHR (or Swappy's call) on the render thread
//   iterations: the time Main::iteration began and the time its work ended (the frame limiter's wait follows)
// all in CLOCK_MONOTONIC nanoseconds, the clock of System.nanoTime(), Choreographer and the logger prefix.
//
// DROIDDECK_DIRECT_FRAMELOG=<directory>  turns it on; it writes there
//   frames.csv      the shape tools/bench/benchlib.parse_frames reads: "# ... t0_wall_ms=<epoch ms>" then
//                   "<ms since t0 at the end of the present call>,<microseconds since the previous present>,<call us>,..."
//   iterations.csv  begin_us,work_us,wait_us,frame_us,target_fps (the engine's view of each frame)
// DROIDDECK_DIRECT_FRAMELOG_FRAMES=<n>   ring size, rounded up to a power of two (default 131072: 18 minutes at 120)
// Rows are appended at exit, on SIGUSR2 (or DROIDDECK_DIRECT_FRAMELOG_SIGNAL=<number>), when the host calls
// flush, and by a watcher thread when a ring is three quarters full, so a kill -9 after a SIGUSR2 loses nothing.
#pragma once
#include <atomic>
#include <cerrno>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <mutex>
#include <string>
#include <vector>

#include <pthread.h>
#include <signal.h>
#include <sys/select.h>
#include <time.h>
#include <unistd.h>

namespace direct_framelog {

inline int64_t mono_ns() {
	timespec ts;
	clock_gettime(CLOCK_MONOTONIC, &ts);
	return int64_t(ts.tv_sec) * 1000000000LL + ts.tv_nsec;
}

struct PresentRec {
	int64_t before_ns;
	int64_t after_ns;
};
struct IterRec {
	int64_t begin_ns;
	int64_t work_end_ns;
};

class Log {
public:
	bool enabled = false;
	int target_fps = 0;

	// dir: the folder to write into. frames: ring size. Returns false (and stays off) if the folder is unusable.
	bool start(const std::string &p_dir, uint64_t p_frames, int p_target_fps, int p_signal) {
		if (enabled) {
			return true;
		}
		uint64_t n = 1024;
		while (n < p_frames && n < (1ULL << 24)) {
			n <<= 1;
		}
		dir = p_dir;
		if (!dir.empty() && dir.back() != '/') {
			dir += '/';
		}
		std::string probe = dir + ".framelog-probe";
		FILE *f = fopen(probe.c_str(), "wb");
		if (!f) {
			return false;
		}
		fclose(f);
		remove(probe.c_str());
		presents.assign(n, PresentRec{ 0, 0 });
		iters.assign(n, IterRec{ 0, 0 });
		mask = n - 1;
		target_fps = p_target_fps;
		t0_mono = mono_ns();
		timespec wall;
		clock_gettime(CLOCK_REALTIME, &wall);
		t0_wall_ms = int64_t(wall.tv_sec) * 1000 + wall.tv_nsec / 1000000;
		enabled = true;
		install_watcher(p_signal);
		std::atexit([]() { instance().flush(); });
		return true;
	}

	// Called once per present, by the thread that presents.
	inline void present(int64_t p_before_ns, int64_t p_after_ns) {
		const uint64_t i = present_head.fetch_add(1, std::memory_order_relaxed);
		presents[i & mask] = PresentRec{ p_before_ns, p_after_ns };
		present_pub.store(i + 1, std::memory_order_release);
	}

	inline void iteration_begin(int64_t p_ns) {
		cur_begin = p_ns;
	}

	inline void iteration_work_end(int64_t p_ns) {
		const uint64_t i = iter_head.fetch_add(1, std::memory_order_relaxed);
		iters[i & mask] = IterRec{ cur_begin, p_ns };
		iter_pub.store(i + 1, std::memory_order_release);
	}

	// Appends the rows written since the last flush. Safe from any thread.
	void flush() {
		if (!enabled) {
			return;
		}
		std::lock_guard<std::mutex> lock(flush_mutex);
		flush_presents();
		flush_iters();
	}

	bool backlog_high() const {
		const uint64_t cap = mask + 1;
		return present_pub.load(std::memory_order_acquire) - presents_flushed > cap * 3 / 4 ||
				iter_pub.load(std::memory_order_acquire) - iters_flushed > cap * 3 / 4;
	}

	static Log &instance() {
		static Log l;
		return l;
	}

	void request_flush_from_signal() {
		if (signal_pipe[1] >= 0) {
			const char c = 'f';
			ssize_t r = write(signal_pipe[1], &c, 1);
			(void)r;
		}
	}

private:
	std::string dir;
	std::vector<PresentRec> presents;
	std::vector<IterRec> iters;
	uint64_t mask = 0;
	std::atomic<uint64_t> present_head{ 0 }, present_pub{ 0 }, iter_head{ 0 }, iter_pub{ 0 };
	uint64_t presents_flushed = 0, iters_flushed = 0;
	int64_t t0_mono = 0, t0_wall_ms = 0;
	int64_t cur_begin = 0;
	std::mutex flush_mutex;
	bool frames_header = false, iters_header = false;
	int signal_pipe[2] = { -1, -1 };

	static void on_signal(int) {
		instance().request_flush_from_signal();
	}

	// The watcher thread flushes when the signal handler pokes the pipe and when a ring is filling up.
	void install_watcher(int p_sig) {
		if (pipe(signal_pipe) != 0) {
			signal_pipe[0] = signal_pipe[1] = -1;
			return;
		}
		if (p_sig > 0) {
			struct sigaction sa;
			memset(&sa, 0, sizeof(sa));
			sa.sa_handler = &Log::on_signal;
			sigemptyset(&sa.sa_mask);
			sa.sa_flags = SA_RESTART;
			sigaction(p_sig, &sa, nullptr);
		}
		pthread_t t;
		if (pthread_create(&t, nullptr, &Log::watch, nullptr) == 0) {
			pthread_detach(t);
		}
	}

	// Waits on the pipe the signal handler writes to (the only async-signal-safe thing it does), with a timeout so it
	// also notices a ring filling up.
	static void *watch(void *) {
		Log &l = instance();
		for (;;) {
			fd_set set;
			FD_ZERO(&set);
			FD_SET(l.signal_pipe[0], &set);
			timeval tv;
			tv.tv_sec = 2;
			tv.tv_usec = 0;
			int r = select(l.signal_pipe[0] + 1, &set, nullptr, nullptr, &tv);
			if (r > 0) {
				char buf[16];
				ssize_t k = read(l.signal_pipe[0], buf, sizeof(buf));
				(void)k;
				l.flush();
			} else if (l.backlog_high()) {
				l.flush();
			}
		}
		return nullptr;
	}

	static FILE *open_append(const std::string &p_path) {
		return fopen(p_path.c_str(), "ab");
	}

	void flush_presents() {
		const uint64_t end = present_pub.load(std::memory_order_acquire);
		uint64_t from = presents_flushed;
		if (end - from > mask + 1) {
			from = end - (mask + 1); // the ring wrapped: the oldest rows are gone
		}
		if (from >= end) {
			return;
		}
		FILE *f = open_append(dir + "frames.csv");
		if (!f) {
			return;
		}
		if (!frames_header) {
			fprintf(f, "# Lanner Direct frame log v1: vkQueuePresentKHR on the engine's render thread, CLOCK_MONOTONIC\n");
			fprintf(f, "# t0_wall_ms=%lld t0_mono_ns=%lld target_fps=%d\n", (long long)t0_wall_ms, (long long)t0_mono, target_fps);
			fprintf(f, "# columns: end_ms,frame_us,call_us,end_us   (end_ms: end of the present call, ms after t0; frame_us: since the previous present)\n");
			frames_header = true;
		}
		for (uint64_t i = from; i < end; i++) {
			const PresentRec &r = presents[i & mask];
			if (i == 0) {
				continue; // no previous present to measure from
			}
			const PresentRec &p = presents[(i - 1) & mask];
			const long long end_us = (long long)((r.after_ns - t0_mono) / 1000);
			fprintf(f, "%lld,%lld,%lld,%lld\n", end_us / 1000, (long long)((r.after_ns - p.after_ns) / 1000),
					(long long)((r.after_ns - r.before_ns) / 1000), end_us);
		}
		fclose(f);
		presents_flushed = end;
	}

	void flush_iters() {
		const uint64_t end = iter_pub.load(std::memory_order_acquire);
		uint64_t from = iters_flushed;
		if (end - from > mask + 1) {
			from = end - (mask + 1);
		}
		if (from + 1 >= end) {
			return; // a row needs the next iteration's begin: the newest one waits for the next flush
		}
		FILE *f = open_append(dir + "iterations.csv");
		if (!f) {
			return;
		}
		if (!iters_header) {
			fprintf(f, "# Lanner Direct iteration log v1: Main::iteration on the engine's main loop thread, CLOCK_MONOTONIC\n");
			fprintf(f, "# t0_wall_ms=%lld t0_mono_ns=%lld target_fps=%d\n", (long long)t0_wall_ms, (long long)t0_mono, target_fps);
			fprintf(f, "begin_us,work_us,wait_us,frame_us,target_fps\n");
			iters_header = true;
		}
		for (uint64_t i = from; i + 1 < end; i++) {
			const IterRec &r = iters[i & mask];
			const IterRec &n = iters[(i + 1) & mask];
			fprintf(f, "%lld,%lld,%lld,%lld,%d\n", (long long)((r.begin_ns - t0_mono) / 1000),
					(long long)((r.work_end_ns - r.begin_ns) / 1000), (long long)((n.begin_ns - r.work_end_ns) / 1000),
					(long long)((n.begin_ns - r.begin_ns) / 1000), target_fps);
		}
		fclose(f);
		iters_flushed = end - 1;
	}
};

} // namespace direct_framelog
