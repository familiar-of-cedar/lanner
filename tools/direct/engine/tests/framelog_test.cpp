// Off-phone test and overhead measurement of tools/direct/engine/pacing/direct_framelog.h.
// usage: framelog_test DIR   (writes DIR/frames.csv and DIR/iterations.csv, prints "key value" lines)
#include "direct_framelog.h"

#include <chrono>
#include <cstdio>
#include <thread>

using namespace direct_framelog;

int main(int argc, char **argv) {
	if (argc < 2) {
		return 2;
	}
	Log &l = Log::instance();
	if (!l.start(argv[1], 4096, 120, SIGUSR2)) {
		printf("start failed\n");
		return 1;
	}
	// 1. cost of the calls the engine makes per frame: iteration begin + work end + present before/after
	const int N = 2000000;
	int64_t t0 = mono_ns();
	for (int i = 0; i < N; i++) {
		l.iteration_begin(mono_ns());
		l.iteration_work_end(mono_ns());
		int64_t b = mono_ns();
		l.present(b, mono_ns());
		if ((i & 1023) == 1023) {
			l.flush(); // the ring is 4096: flush so it never wraps in this part
		}
	}
	int64_t t1 = mono_ns();
	printf("per_frame_ns %.1f\n", double(t1 - t0) / N);
	// 2. the part that is only the ring stores (no clock reads of its own beyond the three the engine hooks make)
	{
		Log &k = l;
		int64_t a = mono_ns();
		const int64_t synth = a;
		for (int i = 0; i < N; i++) {
			k.present(synth + i, synth + i + 1);
			if ((i & 1023) == 1023) {
				k.flush();
			}
		}
		int64_t b = mono_ns();
		printf("present_store_ns %.1f\n", double(b - a) / N);
	}
	// 3. a known sequence, so the test can check the rows: 5 presents 8 ms apart, then a gap
	const int64_t base = mono_ns();
	const int64_t P = 8000000;
	for (int i = 0; i < 5; i++) {
		l.present(base + i * P - 100000, base + i * P);
	}
	l.present(base + 5 * P + 30000000 - 100000, base + 5 * P + 30000000);
	// 4. flush by signal (the way the lab does it before kill -9) and give the watcher thread a moment
	raise(SIGUSR2);
	std::this_thread::sleep_for(std::chrono::milliseconds(300));
	printf("done\n");
	// the atexit flush runs at return
	return 0;
}
