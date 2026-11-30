// Lanner Direct: the engine side of the frame log (direct_framelog.h). Inline, so a build with the log off pays one
// predictable branch per call. Copied to core/config/ by direct_framelog.py.
#pragma once
#include "core/config/direct_framelog.h"

#include <cstdlib>

namespace direct_fl {

inline direct_framelog::Log &log() {
	static direct_framelog::Log &l = [] () -> direct_framelog::Log & {
		direct_framelog::Log &lg = direct_framelog::Log::instance();
		const char *dir = getenv("DROIDDECK_DIRECT_FRAMELOG");
		if (dir && dir[0]) {
			const char *frames = getenv("DROIDDECK_DIRECT_FRAMELOG_FRAMES");
			const char *sig = getenv("DROIDDECK_DIRECT_FRAMELOG_SIGNAL");
			const char *tgt = getenv("DROIDDECK_DIRECT_FPS_TARGET");
			const bool ok = lg.start(dir, frames && atoll(frames) > 0 ? uint64_t(atoll(frames)) : 131072ULL, tgt ? atoi(tgt) : 0,
					sig && sig[0] ? atoi(sig) : SIGUSR2);
			fprintf(stderr, "direct: frame log %s (%s)\n", ok ? "on" : "NOT started, cannot write", dir);
		}
		return lg;
	}();
	return l;
}

inline void iteration_begin() {
	direct_framelog::Log &l = log();
	if (l.enabled) {
		l.iteration_begin(direct_framelog::mono_ns());
	}
}

inline void work_end() {
	direct_framelog::Log &l = log();
	if (l.enabled) {
		l.iteration_work_end(direct_framelog::mono_ns());
	}
}

inline int64_t present_before() {
	return log().enabled ? direct_framelog::mono_ns() : 0;
}

inline void present_after(int64_t p_before) {
	direct_framelog::Log &l = log();
	if (l.enabled) {
		l.present(p_before, direct_framelog::mono_ns());
	}
}

inline void flush() {
	log().flush();
}

} // namespace direct_fl
