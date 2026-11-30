// Test for src/direct_diag.cpp, alone: g++ -std=c++17 -O1 -fno-omit-frame-pointer -pthread -I../src diag_test.cpp ../src/direct_diag.cpp
#include "direct_diag.h"

#include <condition_variable>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <fstream>
#include <mutex>
#include <sstream>
#include <string>
#include <thread>
#include <unistd.h>
#include <vector>

static std::vector<std::string> lines;
static void sink(const char *p_line) {
	lines.push_back(p_line);
}

static int fails = 0;
static void check(bool p_ok, const char *p_what) {
	printf("%s: %s\n", p_ok ? "ok" : "FAIL", p_what);
	fails += p_ok ? 0 : 1;
}

static std::string slurp(const char *p_path) {
	std::ifstream f(p_path);
	std::stringstream s;
	s << f.rdbuf();
	return s.str();
}

// The dump's signal cuts a sleep short, as it would any interruptible call in the engine.
static void nap(double p_seconds) {
	const uint64_t until = direct_diag::now_ns() + uint64_t(p_seconds * 1e9);
	while (direct_diag::now_ns() < until) {
		usleep(10000);
	}
}

static std::mutex held;
static std::condition_variable never;
__attribute__((noinline)) static void wait_forever_for_the_test() {
	std::unique_lock<std::mutex> lock(held);
	never.wait(lock);
}

int main(int, char **argv) {
	const std::string file = std::string(argv[1]) + "/stall.txt";
	unlink(file.c_str());
	setenv("DROIDDECK_DIRECT_TIMELINE", "1", 1);
	setenv("DROIDDECK_DIRECT_STALL_DUMP", "0.6", 1);
	setenv("DROIDDECK_DIRECT_STALL_FILE", file.c_str(), 1);
	direct_diag::start_from_env(sink);
	check(direct_diag::timeline_on() && direct_diag::stall_on(), "both switches read");
	check(lines.size() == 2 && lines[0].find("stall watchdog: dump after 0.6 s") != std::string::npos && lines[1].find("timeline: +") != std::string::npos && lines[1].find("engine start") != std::string::npos, "start lines");

	{
		direct_diag::Scope s(direct_diag::TEX_CONVERT);
		s.bytes = 3 << 20;
		nap(0.02);
	}
	char counters[600];
	direct_diag::counters_line(counters, sizeof(counters));
	check(strstr(counters, "tex convert 1 (") && strstr(counters, "3.0 MB") && strstr(counters, "pipelines 0 (0 ms)"), "a scope is counted with its bytes");

	std::thread([] {
		pthread_setname_np(pthread_self(), "stuck-loader");
		direct_diag::Scope s(direct_diag::TEX_UPLOAD);
		wait_forever_for_the_test();
	}).detach();

	for (int i = 0; i < 3; i++) {
		direct_diag::frame();
		nap(0.1);
	}
	check(lines.size() == 3 && lines[2].find("first frame done") != std::string::npos, "one line for the first frame, none for frames within a second");
	check(slurp(file.c_str()).empty(), "no dump while frames are drawn");
	nap(1.2);
	std::string dump = slurp(file.c_str());
	check(dump.find("no frame for") != std::string::npos && dump.find("(dump 1 of 2)") != std::string::npos, "a dump after the limit");
	check(dump.find("\"stuck-loader\" state S") != std::string::npos, "the sleeping thread is listed by name and state");
	check(dump.find("tex upload 0 (0 ms, 1 running)") != std::string::npos, "the dump shows work in flight");
	check(dump.find("end of dump") != std::string::npos, "the dump is complete");
	const size_t at = dump.find("\"stuck-loader\"");
	const size_t next = dump.find("direct: stall: thread", at + 1);
	const std::string stack = dump.substr(at, next == std::string::npos ? std::string::npos : next - at);
	int frames_in_stack = 0;
	for (size_t p = stack.find(" #"); p != std::string::npos; p = stack.find(" #", p + 1)) {
		frames_in_stack++;
	}
	check(frames_in_stack >= 3, "the stuck thread has a stack");
	check(stack.find("diag_test+0x") != std::string::npos, "its frames are placed in the test binary by offset");
	check(dump.find(" = pthread_cond_wait") != std::string::npos || dump.find("cond_wait") != std::string::npos || dump.find(" = __futex") != std::string::npos || dump.find("name libc") != std::string::npos, "exported names are resolved");
	nap(1.5);
	dump = slurp(file.c_str());
	check(dump.find("(dump 2 of 2)") != std::string::npos, "a second dump after three times the limit");
	direct_diag::frame();
	nap(0.6);
	dump = slurp(file.c_str());
	check(dump.find("frames resumed after") != std::string::npos, "resumption is noted");
	int dumps = 0;
	for (size_t p = dump.find("end of dump"); p != std::string::npos; p = dump.find("end of dump", p + 1)) {
		dumps++;
	}
	check(dumps == 2, "two dumps per stall, no more");
	printf("%s\n", fails ? "diag_test: FAILED" : "diag_test: all passed");
	fflush(stdout);
	_exit(fails ? 1 : 0);
}
