// Off-phone test of tools/direct/engine/pacing/direct_pacing_math.h, plus a small simulation of why a free-running
// 60 fps limiter on a 120 Hz panel lands frames on 1, 2 and 3 refreshes, and what the phase-locked pacer does with
// the same jitter. Prints tables (docs/direct/pacing-1.md quotes them); exits non-zero on a failed check.
#include "direct_pacing_math.h"

#include <algorithm>
#include <cmath>
#include <cstdio>
#include <map>
#include <random>
#include <vector>

using namespace direct_pacing;

static int failures = 0;
#define CHECK(c)                                                         \
	do {                                                                 \
		if (!(c)) {                                                      \
			printf("FAIL %s:%d  %s\n", __FILE__, __LINE__, #c);          \
			failures++;                                                  \
		}                                                                \
	} while (0)

static void policy_tests() {
	CHECK(parse_policy(nullptr, 60) == POLICY_FORCE);
	CHECK(parse_policy("", 0) == POLICY_OFF);
	CHECK(parse_policy("FORCE", 0) == POLICY_FORCE);
	CHECK(parse_policy("min", 120) == POLICY_MIN);
	CHECK(parse_policy("off", 120) == POLICY_OFF);
	CHECK(parse_policy("banana", 120) == POLICY_OFF);
	// Performance: the game's 60 must not hold the target at 60
	CHECK(resolve_fps(60, 120, POLICY_FORCE) == 120);
	// Battery: the game's 120 must not run the panel hot
	CHECK(resolve_fps(120, 60, POLICY_FORCE) == 60);
	CHECK(resolve_fps(0, 60, POLICY_FORCE) == 60); // unlimited becomes the target
	CHECK(resolve_fps(60, 0, POLICY_FORCE) == 60); // no target: the game's value
	CHECK(resolve_fps(60, 120, POLICY_OFF) == 60);
	// min: a ceiling only
	CHECK(resolve_fps(30, 60, POLICY_MIN) == 30);
	CHECK(resolve_fps(120, 60, POLICY_MIN) == 60);
	CHECK(resolve_fps(0, 60, POLICY_MIN) == 60);
	CHECK(resolve_fps(60, 120, POLICY_MIN) == 60);
}

static void ratio_tests() {
	const int64_t p120 = 8333333, p60 = 16666667;
	CHECK(vsyncs_per_frame(p120, 120) == 1);
	CHECK(vsyncs_per_frame(p120, 60) == 2);
	CHECK(vsyncs_per_frame(p120, 40) == 3);
	CHECK(vsyncs_per_frame(p120, 30) == 4);
	CHECK(vsyncs_per_frame(p60, 60) == 1);
	CHECK(vsyncs_per_frame(p60, 30) == 2);
	CHECK(vsyncs_per_frame(p120, 45) == 0); // 2.67 refreshes: no grid
	CHECK(vsyncs_per_frame(p120, 100) == 0);
	CHECK(vsyncs_per_frame(0, 60) == 0);
	CHECK(vsyncs_per_frame(p60, 120) == 0 || vsyncs_per_frame(p60, 120) == 1); // faster than the display: one per refresh at most
}

static void model_tests() {
	VsyncModel m;
	std::mt19937_64 rng(1);
	std::normal_distribution<double> noise(0, 30000); // 30 us of callback jitter
	const double P = 8333333.0 * 1.0004; // the panel is not exactly 120.000 Hz
	int64_t t = 1000000000LL;
	for (int i = 0; i < 6; i++) {
		m.feed(int64_t(t + noise(rng)));
		t += int64_t(P);
	}
	CHECK(m.valid(t));
	CHECK(std::llabs(m.period - int64_t(P)) < 40000);
	// a skipped refresh counts as two periods, not as a new period
	const int64_t before = m.period;
	m.feed(t + int64_t(P)); // skipped one
	CHECK(std::llabs(m.period - before) < 40000);
	// stale model
	CHECK(!m.valid(t + 5000000000LL));
	// grid queries
	const int64_t a = m.anchor;
	CHECK(m.nearest(a + m.period * 3 + 1000) == a + m.period * 3);
	CHECK(m.nearest(a + m.period * 3 - m.period / 2 + 10) == a + m.period * 3);
	CHECK(m.at_or_after(a + 1) == a + m.period);
	CHECK(m.at_or_after(a) == a);
	CHECK(m.nearest(a - m.period * 2 + 5) == a - m.period * 2);
	// a wild gap is not an interval
	VsyncModel w;
	w.feed(1000000000LL);
	w.feed(1000000000LL + 1000000); // 1 ms
	w.feed(1000000000LL + 500000000); // 0.5 s
	CHECK(w.period == 0 && w.samples == 0);
}

static void lead_tests() {
	LeadEstimator l;
	for (int i = 0; i < 100; i++) {
		l.add(4000000 + (i % 2 ? 300000 : -300000));
	}
	const int64_t lead = l.lead(1500000, 16666667);
	CHECK(lead > 4000000 + 1500000 - 200000 && lead < 4000000 + 1500000 + 200000);
	// a runaway work time is capped at 80 % of the frame
	LeadEstimator big;
	for (int i = 0; i < 50; i++) {
		big.add(40000000);
	}
	CHECK(big.lead(1500000, 16666667) == 16666667 * 8 / 10);
	// never below 1 ms
	LeadEstimator tiny;
	tiny.add(0);
	CHECK(tiny.lead(0, 16666667) == 1000000);
}

static void target_tests() {
	VsyncModel m;
	int64_t t = 1000000000LL;
	for (int i = 0; i < 5; i++, t += 8333333) {
		m.feed(t);
	}
	const int64_t lead = 6000000;
	int64_t now = m.anchor + 100000000;
	int64_t first = next_present_target(now, 0, m, 2, lead);
	CHECK(first >= now + lead && first < now + lead + m.period);
	CHECK((first - m.anchor) % m.period < 1000 || m.period - (first - m.anchor) % m.period < 1000);
	// on time: the next frame is exactly one frame (two refreshes) later
	int64_t second = next_present_target(first - lead + 7000000, first, m, 2, lead);
	CHECK(second == first + 2 * m.period);
	// late by more than a frame: skip whole frames, stay on the grid and on the phase
	int64_t late = next_present_target(first + 40000000, first, m, 2, lead);
	CHECK(late > first + 40000000 + lead - 2 * m.period);
	CHECK((late - first) % (2 * m.period) == 0);
}

// --- the simulation -----------------------------------------------------------------------------------------------

struct Dist {
	std::map<int, int> ticks;
	int n = 0;
	void add(int t) {
		ticks[t]++;
		n++;
	}
	double pct(int t) const {
		auto it = ticks.find(t);
		return it == ticks.end() ? 0.0 : 100.0 * it->second / n;
	}
};

// Display: first refresh at or after the frame is ready (FIFO, one new image latched per refresh at most).
static int64_t display_at(int64_t ready, int64_t grid0, int64_t P, int64_t last_shown) {
	int64_t k = (ready - grid0 + P - 1) / P;
	int64_t t = grid0 + k * P;
	if (t <= last_shown) {
		t = last_shown + P; // one image per refresh
	}
	return t;
}

static Dist run_free(int fps, int64_t P, double sigma_ms, uint64_t seed, int frames = 20000) {
	std::mt19937_64 rng(seed);
	std::normal_distribution<double> work(4.0, sigma_ms);
	const int64_t F = period_ns(fps);
	Dist d;
	int64_t last = 0, wake = 123456789;
	int64_t shown_prev = 0;
	for (int i = 0; i < frames; i++) {
		double w = std::max(1.0, work(rng));
		int64_t ready = wake + int64_t(w * 1e6) + 2000000; // CPU work and the GPU's tail
		int64_t shown = display_at(ready, 0, P, last);
		last = shown;
		if (shown_prev && i > 100) {
			d.add(int((shown - shown_prev + P / 2) / P));
		}
		shown_prev = shown;
		wake += F + F / 3000; // Godot's limiter sleeps to target_ticks += period on its own clock: against the panel's it drifts, here by 330 ppm (a beat every few seconds)
	}
	return d;
}

static Dist run_locked(int fps, int64_t P, double sigma_ms, uint64_t seed, int64_t margin, int frames = 20000) {
	std::mt19937_64 rng(seed);
	std::normal_distribution<double> work(4.0, sigma_ms);
	VsyncModel m;
	for (int i = 0; i < 8; i++) {
		m.feed(int64_t(i) * P + 777);
	}
	const int n = vsyncs_per_frame(P, fps);
	LeadEstimator est;
	Dist d;
	int64_t last = 0, now = 5000000000LL, target = 0, shown_prev = 0;
	for (int i = 0; i < frames; i++) {
		// keep the model's anchor near now, as the burst of Choreographer callbacks does
		while (m.anchor + 20 * P < now) {
			m.feed(m.anchor + P);
		}
		double w = std::max(1.0, work(rng));
		est.add(int64_t(w * 1e6));
		int64_t lead = est.lead(margin, period_ns(fps));
		target = next_present_target(now, target, m, n, lead);
		int64_t wake = target - lead;
		if (wake < now) {
			wake = now;
		}
		int64_t ready = wake + int64_t(w * 1e6) + 2000000;
		// the display's grid is the model's grid shifted by 1.3 ms the app knows nothing about (SurfaceFlinger's offset)
		int64_t shown = display_at(ready, 777 - 1300000, P, last);
		last = shown;
		if (shown_prev && i > 100) {
			d.add(int((shown - shown_prev + P / 2) / P));
		}
		shown_prev = shown;
		now = ready;
	}
	return d;
}

static void simulation() {
	const int64_t p120 = 8333333;
	printf("simulation, 60 fps target on a 120 Hz panel, 4 ms of work (sd = jitter), 2 ms GPU tail\n");
	printf("  %-34s %7s %7s %7s %7s\n", "", "1 tick", "2 ticks", "3 ticks", "other");
	for (double s : { 0.3, 0.8, 1.5, 2.5, 3.5 }) {
		Dist f = run_free(60, p120, s, 7);
		printf("  free-running sleep, jitter %.1f ms  %6.1f%% %6.1f%% %6.1f%% %6.1f%%\n", s, f.pct(1), f.pct(2), f.pct(3), 100 - f.pct(1) - f.pct(2) - f.pct(3));
		if (s == 1.5) {
			CHECK(f.pct(2) < 90 && f.pct(1) > 5 && f.pct(3) > 5); // the shape the lab measured: 20 / 65 / 12 %
		}
	}
	for (double s : { 0.3, 0.8, 1.5, 2.5 }) {
		Dist l = run_locked(60, p120, s, 7, p120 / 2 + 2000000);
		printf("  phase-locked, margin P/2+2 ms, jitter %.1f %6.1f%% %6.1f%% %6.1f%% %6.1f%%\n", s, l.pct(1), l.pct(2), l.pct(3), 100 - l.pct(1) - l.pct(2) - l.pct(3));
		if (s <= 1.5) {
			CHECK(l.pct(2) > 96.0);
		}
	}
	Dist small = run_locked(60, p120, 0.8, 7, p120 / 2 + 2000000 - 5000000);
	printf("  phase-locked, aimed 5 ms late, 0.8%6.1f%% %6.1f%% %6.1f%% %6.1f%%   (a constant lateness shows each frame one refresh later: even, but a refresh slower)\n", small.pct(1), small.pct(2), small.pct(3), 100 - small.pct(1) - small.pct(2) - small.pct(3));
	Dist f120 = run_free(120, p120, 0.8, 7);
	printf("  120 fps on 120 Hz, free-running    %6.1f%% %6.1f%% %6.1f%% %6.1f%%   (the lab's 98 %% at one tick)\n", f120.pct(1), f120.pct(2), f120.pct(3), 100 - f120.pct(1) - f120.pct(2) - f120.pct(3));
	Dist p60 = run_free(60, 16666667, 1.5, 7);
	printf("  60 fps on 60 Hz, free-running      %6.1f%% (1 tick)\n", p60.pct(1));
}

int main() {
	policy_tests();
	ratio_tests();
	model_tests();
	lead_tests();
	target_tests();
	simulation();
	if (failures) {
		printf("%d check(s) failed\n", failures);
		return 1;
	}
	printf("pacing math: all checks passed\n");
	return 0;
}
