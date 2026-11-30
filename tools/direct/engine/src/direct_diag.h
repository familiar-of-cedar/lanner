// Lanner Direct diagnostics, off unless asked for: a start-up timeline and a watchdog that writes every thread's
// native stack when the main loop stops producing frames. Nothing here depends on the engine, so it builds and
// tests alone (tools/direct/engine/tests/diag_test.cpp); patches/direct_diag.py puts it into core/ and adds the calls.
//
//   DROIDDECK_DIRECT_TIMELINE=1|<seconds>   "direct: timeline: +<s since process start> <mark> | <counters>" at each
//                                           engine start-up mark and once a second while frames are drawn, for the
//                                           first 90 s (or the given number of seconds)
//   DROIDDECK_DIRECT_STALL_DUMP=<seconds>   when no frame has finished for this long: thread list, states, CPU time
//                                           and stacks, again after three times as long, and a line when frames resume
//   DROIDDECK_DIRECT_STALL_FILE=<path>      the dump is appended here as well as written to stderr and logcat
//                                           (tag DirectStall)
//   DROIDDECK_DIRECT_STALL_MONO=0           do not ask Mono (mono_pmip_u) for the names of the JIT-compiled frames at the
//                                           end of a dump
//   DROIDDECK_DIRECT_STALL_SIGQUIT=1        Android: after the first dump, SIGQUIT to this process, so the runtime
//                                           writes its own all-thread trace (Java frames too) for a bug report
#pragma once

#include <atomic>
#include <cstdint>

namespace direct_diag {

enum Counter {
	TEX_CONVERT, // a texture the GPU cannot sample, decoded and converted on the CPU
	TEX_UPLOAD, // texture data handed to the GPU
	PIPELINE,
	SHADER,
	LOAD_MAIN, // outermost resource loads on the main thread
	LOAD_OTHER,
	COUNTER_MAX
};

extern std::atomic<bool> counting;
uint64_t now_ns();
void begin(Counter p_counter);
void end(Counter p_counter, uint64_t p_ns, uint64_t p_bytes);
void cancel(Counter p_counter); // a begin() that turned out not to be the counted thing

struct Scope {
	Counter counter;
	uint64_t t0 = 0;
	uint64_t bytes = 0;
	bool on;
	explicit Scope(Counter p_counter, bool p_wanted = true) :
			counter(p_counter), on(p_wanted && counting.load(std::memory_order_relaxed)) {
		if (on) {
			begin(counter);
			t0 = now_ns();
		}
	}
	~Scope() {
		if (on) {
			end(counter, now_ns() - t0, bytes);
		}
	}
};

// Timeline lines go through p_sink (the engine's log); the stall dump never does, a stuck thread may hold its lock.
void start_from_env(void (*p_sink)(const char *));
void mark(const char *p_name);
void frame();
bool timeline_on();
bool stall_on();
// For tests: the counters as the timeline prints them, and one dump now.
void counters_line(char *r_out, int p_size);
void dump_now(const char *p_why);

} // namespace direct_diag
