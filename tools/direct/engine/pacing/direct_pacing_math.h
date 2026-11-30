// Lanner Direct: the arithmetic of frame pacing, with no engine or Android dependency, so the same header is
// compiled into the engine (core/config/direct_pacing_math.h, copied by direct_pacing_target.py) and by the
// off-phone tests (tools/direct/engine/tests/test_pacing_math.py). docs/direct/pacing-1.md explains each piece.
#pragma once
#include <cstdint>

namespace direct_pacing {

// ---- which frame rate the engine runs with -------------------------------------------------------------------

enum Policy {
	POLICY_OFF = 0, // the game's Engine.MaxFps is what runs (stock)
	POLICY_FORCE = 1, // the host's target replaces whatever the game sets, in both directions
	POLICY_MIN = 2, // the host's target is a ceiling: lower game values stay, higher ones and 0 (unlimited) become the target
};

// Policy from DROIDDECK_DIRECT_FPS_CLAMP. Unset: force when there is a target, else off. Unknown text: off.
inline int parse_policy(const char *p_text, int p_target) {
	if (p_text == nullptr || p_text[0] == 0) {
		return p_target > 0 ? POLICY_FORCE : POLICY_OFF;
	}
	const char *t = p_text;
	auto eq = [](const char *a, const char *b) {
		while (*a && *b) {
			char x = *a >= 'A' && *a <= 'Z' ? char(*a + 32) : *a;
			if (x != *b) {
				return false;
			}
			a++;
			b++;
		}
		return *a == 0 && *b == 0;
	};
	if (eq(t, "force")) {
		return POLICY_FORCE;
	}
	if (eq(t, "min")) {
		return POLICY_MIN;
	}
	return POLICY_OFF;
}

// The max_fps the limiter and the swap interval use, given what the game asked for (0 = unlimited).
inline int resolve_fps(int p_game_fps, int p_target_fps, int p_policy) {
	if (p_target_fps <= 0 || p_policy == POLICY_OFF) {
		return p_game_fps;
	}
	if (p_policy == POLICY_FORCE) {
		return p_target_fps;
	}
	if (p_game_fps <= 0) {
		return p_target_fps;
	}
	return p_game_fps < p_target_fps ? p_game_fps : p_target_fps;
}

inline int64_t period_ns(int p_fps) {
	return p_fps > 0 ? 1000000000LL / p_fps : 0;
}

// How many display refreshes one frame of the target rate takes: 1 at 120 on 120 Hz, 2 at 60 on 120 Hz.
// 0 when the target is not a whole number of refreshes (within 3 %): then there is no grid to lock to.
inline int vsyncs_per_frame(int64_t p_vsync_period_ns, int p_fps) {
	if (p_vsync_period_ns <= 0 || p_fps <= 0) {
		return 0;
	}
	const int64_t f = period_ns(p_fps);
	int64_t n = (f + p_vsync_period_ns / 2) / p_vsync_period_ns;
	if (n < 1) {
		n = 1;
	}
	const int64_t err = f - n * p_vsync_period_ns;
	const int64_t tol = f * 3 / 100;
	return (err <= tol && -err <= tol) ? int(n) : 0;
}

// ---- the display's refresh grid, learnt from Choreographer vsync times ----------------------------------------------

struct VsyncModel {
	int64_t anchor = 0; // a vsync time (CLOCK_MONOTONIC ns), the newest sample
	int64_t period = 0; // ns between refreshes as the app's Choreographer sees them
	int64_t last_sample = 0;
	int samples = 0;

	// One vsync timestamp from AChoreographer_postFrameCallback64. Callbacks may skip refreshes; a gap of k periods
	// counts as k. A gap of less than 3 ms or more than 70 ms is not a refresh interval (a stale callback): it
	// re-anchors without changing the period.
	void feed(int64_t p_t) {
		if (last_sample != 0 && p_t > last_sample) {
			const int64_t d = p_t - last_sample;
			if (d >= 3000000 && d <= 70000000) {
				if (period == 0) {
					period = d;
				} else {
					int64_t k = (d + period / 2) / period;
					if (k < 1) {
						k = 1;
					}
					const int64_t p = d / k;
					const int64_t diff = p > period ? p - period : period - p;
					if (diff * 100 < period * 3) {
						period += (p - period) / 4;
					}
				}
				samples++;
			}
		}
		last_sample = p_t;
		anchor = p_t;
	}

	bool valid(int64_t p_now, int64_t p_max_age = 1000000000LL) const {
		return period > 0 && samples >= 3 && p_now - last_sample <= p_max_age;
	}

	// The refresh time nearest to p_t.
	int64_t nearest(int64_t p_t) const {
		int64_t k = floor_div(p_t - anchor + period / 2, period);
		return anchor + k * period;
	}

	// The first refresh at or after p_t.
	int64_t at_or_after(int64_t p_t) const {
		int64_t k = floor_div(p_t - anchor + period - 1, period);
		return anchor + k * period;
	}

	static int64_t floor_div(int64_t a, int64_t b) {
		int64_t q = a / b;
		if ((a % b != 0) && ((a < 0) != (b < 0))) {
			q--;
		}
		return q;
	}
};

// ---- how early to start a frame -------------------------------------------------------------------------------------

// Mean (and mean deviation, kept for the log) of the time one iteration of the engine takes on the CPU. The lead is the
// mean plus the margin, held between 1 ms and 80 % of the frame. No deviation term: a frame is shown at the refresh
// whose window (one refresh wide, ending at that refresh's deadline) its buffer is ready in, so the best aim is the
// middle of the window, margin = half a refresh plus the GPU's tail; jitter then has half a refresh to spend on
// either side, and a 3-deviation term would only push frames towards the early edge.
struct LeadEstimator {
	int64_t mean = 0;
	int64_t dev = 0;
	bool seeded = false;

	void add(int64_t p_work_ns) {
		if (p_work_ns < 0) {
			p_work_ns = 0;
		}
		if (!seeded) {
			mean = p_work_ns;
			dev = p_work_ns / 2;
			seeded = true;
			return;
		}
		const int64_t err = p_work_ns - mean;
		mean += err / 8;
		const int64_t a = err < 0 ? -err : err;
		dev += (a - dev) / 4;
	}

	int64_t lead(int64_t p_margin_ns, int64_t p_frame_ns) const {
		int64_t l = mean + p_margin_ns;
		const int64_t floor_ns = 1000000;
		const int64_t cap = p_frame_ns * 8 / 10;
		if (l > cap) {
			l = cap;
		}
		if (l < floor_ns) {
			l = floor_ns;
		}
		return l;
	}
};

// The refresh at which the next frame should reach the screen: the previous one's plus a whole number of frames,
// as many as it takes for the frame to be startable now (start = refresh - lead >= now), snapped to the refresh
// grid. With no previous frame, the first refresh a lead after now. The start time is the result minus lead.
inline int64_t next_present_target(int64_t p_now, int64_t p_last_target, const VsyncModel &p_model, int p_n, int64_t p_lead) {
	if (p_last_target == 0) {
		return p_model.at_or_after(p_now + p_lead);
	}
	const int64_t frame = p_model.period * p_n;
	int64_t m = 1;
	const int64_t need = p_now + p_lead - p_last_target;
	if (need > frame) {
		m = (need + frame - 1) / frame;
	}
	return p_model.nearest(p_last_target + m * frame);
}

} // namespace direct_pacing
