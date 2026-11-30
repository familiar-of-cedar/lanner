// Lanner Direct: frame target, limiter override, vsync pacer, ADPF. See direct_pacing.h and docs/direct/pacing-1.md.
#include "core/config/direct_pacing.h"

#include "core/config/direct_pacing_math.h"

#include "core/config/engine.h"
#include "core/os/os.h"

#include <atomic>
#include <cerrno>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <mutex>
#include <time.h>

// The frame log is a separate patch (direct_framelog.py); when it is in the tree, the host can flush it through JNI.
#if __has_include("core/config/direct_framelog_hook.h")
#include "core/config/direct_framelog_hook.h"
#define DIRECT_HAS_FRAMELOG 1
#endif

#if defined(ANDROID_ENABLED)
#include <dlfcn.h>
#include <jni.h>
#include <pthread.h>
#include <unistd.h>
#endif

namespace {

using namespace direct_pacing;

enum PacerMode { PACER_SLEEP, PACER_VSYNC, PACER_AUTO };

std::atomic<int> g_target{ 0 };
std::atomic<int> g_game_fps{ 0 };
int g_policy = POLICY_OFF;
int g_pacer = PACER_SLEEP;
int64_t g_margin_ns = 0; // 0 = half a refresh plus 2 ms (the GPU's tail), worked out from the display's period
bool g_swappy_interval_target = false;
bool g_adpf = false;
std::once_flag g_init;
int g_applied_target = -1;

int64_t mono_ns() {
	timespec ts;
	clock_gettime(CLOCK_MONOTONIC, &ts);
	return int64_t(ts.tv_sec) * 1000000000LL + ts.tv_nsec;
}

void say(const char *p_msg) {
	if (OS::get_singleton()) {
		OS::get_singleton()->print("direct: %s\n", p_msg);
	} else {
		fprintf(stderr, "direct: %s\n", p_msg);
	}
}

#if defined(ANDROID_ENABLED)
// ---- Choreographer, through dlsym (the functions are API 29 and the engine builds for 24) --------------------------

typedef void (*FrameCb64)(int64_t, void *);
typedef void (*VsyncCb)(const void *, void *);
typedef void *(*FnGetInstance)();
typedef void (*FnPost64)(void *, FrameCb64, void *);
typedef void (*FnPostVsync)(void *, VsyncCb, void *);
typedef size_t (*FnDataPreferred)(const void *);
typedef int64_t (*FnDataDeadline)(const void *, size_t);
typedef void *(*FnLooperPrepare)(int);
typedef int (*FnPollOnce)(int, int *, int *, void **);

std::mutex g_model_mutex;
VsyncModel g_model; // the refresh grid: frame deadlines (Android 13) or vsync times (Android 10)
std::atomic<int> g_burst{ 0 };
void *g_chor = nullptr;
FnPost64 g_post = nullptr;
FnPostVsync g_post_vsync = nullptr;
FnDataPreferred g_data_preferred = nullptr;
FnDataDeadline g_data_deadline = nullptr;
std::atomic<bool> g_chor_started{ false };

void chor_feed(int64_t p_t) {
	std::lock_guard<std::mutex> lock(g_model_mutex);
	g_model.feed(p_t);
}

void chor_post();

void chor_cb64(int64_t p_frame_time_ns, void *) {
	chor_feed(p_frame_time_ns);
	if (g_burst.fetch_sub(1) > 1) {
		chor_post();
	}
}

// The frame timeline's deadline of the preferred timeline: the time a frame has to be ready by to be shown at the
// refresh it was planned for. It is on the refresh grid, and it is the grid the frames have to beat.
void chor_cb_vsync(const void *p_data, void *) {
	chor_feed(g_data_deadline(p_data, g_data_preferred(p_data)));
	if (g_burst.fetch_sub(1) > 1) {
		chor_post();
	}
}

void chor_post() {
	if (g_post_vsync) {
		g_post_vsync(g_chor, chor_cb_vsync, nullptr);
	} else {
		g_post(g_chor, chor_cb64, nullptr);
	}
}

void *chor_thread(void *) {
	void *lib = dlopen("libandroid.so", RTLD_NOW);
	if (!lib) {
		return nullptr;
	}
	FnGetInstance get = (FnGetInstance)dlsym(lib, "AChoreographer_getInstance");
	g_post = (FnPost64)dlsym(lib, "AChoreographer_postFrameCallback64");
	g_post_vsync = (FnPostVsync)dlsym(lib, "AChoreographer_postVsyncCallback");
	g_data_preferred = (FnDataPreferred)dlsym(lib, "AChoreographerFrameCallbackData_getPreferredFrameTimelineIndex");
	g_data_deadline = (FnDataDeadline)dlsym(lib, "AChoreographerFrameCallbackData_getFrameTimelineDeadlineNanos");
	if (!g_data_preferred || !g_data_deadline) {
		g_post_vsync = nullptr;
	}
	FnLooperPrepare prepare = (FnLooperPrepare)dlsym(lib, "ALooper_prepare");
	FnPollOnce poll = (FnPollOnce)dlsym(lib, "ALooper_pollOnce");
	if (!get || (!g_post && !g_post_vsync) || !prepare || !poll) {
		say("vsync pacer: Choreographer entry points not found (needs Android 10), using the stock limiter");
		return nullptr;
	}
	say(g_post_vsync ? "vsync pacer: Choreographer frame timelines (Android 13), the grid is the frame deadline" : "vsync pacer: Choreographer vsync times (no frame timelines), the grid is the vsync time");
	prepare(0);
	g_chor = get();
	if (!g_chor) {
		return nullptr;
	}
	// A burst of six callbacks every 250 ms keeps the model's phase and period fresh without a wake-up on every refresh.
	for (;;) {
		if (g_burst.load() <= 0) {
			g_burst.store(6);
			chor_post();
		}
		poll(250, nullptr, nullptr, nullptr);
	}
	return nullptr;
}

void start_choreographer() {
	bool expected = false;
	if (g_chor_started.compare_exchange_strong(expected, true)) {
		pthread_t t;
		if (pthread_create(&t, nullptr, chor_thread, nullptr) == 0) {
			pthread_setname_np(t, "direct-vsync");
			pthread_detach(t);
		}
	}
}

// ---- ADPF through dlsym ---------------------------------------------------------------------------------------------

typedef void *(*FnPhGetManager)();
typedef void *(*FnPhCreate)(void *, const int32_t *, size_t, int64_t);
typedef int (*FnPhReport)(void *, int64_t);
typedef int (*FnPhTarget)(void *, int64_t);
FnPhReport g_ph_report = nullptr;
FnPhTarget g_ph_target = nullptr;
void *g_ph_session = nullptr;
bool g_ph_tried = false;
int64_t g_ph_target_ns = 0;

void adpf_frame(int64_t p_work_ns, int64_t p_target_ns) {
	if (!g_ph_tried) {
		g_ph_tried = true;
		void *lib = dlopen("libandroid.so", RTLD_NOW);
		FnPhGetManager getm = lib ? (FnPhGetManager)dlsym(lib, "APerformanceHint_getManager") : nullptr;
		FnPhCreate create = lib ? (FnPhCreate)dlsym(lib, "APerformanceHint_createSession") : nullptr;
		g_ph_report = lib ? (FnPhReport)dlsym(lib, "APerformanceHint_reportActualWorkDuration") : nullptr;
		g_ph_target = lib ? (FnPhTarget)dlsym(lib, "APerformanceHint_updateTargetWorkDuration") : nullptr;
		void *mgr = getm ? getm() : nullptr;
		const int32_t tid = int32_t(gettid());
		if (mgr && create && g_ph_report && g_ph_target) {
			g_ph_session = create(mgr, &tid, 1, p_target_ns);
			g_ph_target_ns = p_target_ns;
		}
		char buf[200];
		if (g_ph_session) {
			snprintf(buf, sizeof(buf), "ADPF: hint session for the main loop thread %d, target %d us (DROIDDECK_DIRECT_ADPF)", int(tid), int(p_target_ns / 1000));
		} else {
			snprintf(buf, sizeof(buf), "ADPF: no hint session (needs Android 13), off");
		}
		say(buf);
	}
	if (g_ph_session) {
		if (p_target_ns != g_ph_target_ns && p_target_ns > 0) {
			g_ph_target(g_ph_session, p_target_ns);
			g_ph_target_ns = p_target_ns;
		}
		g_ph_report(g_ph_session, p_work_ns);
	}
}
#endif // ANDROID_ENABLED

// ---- the vsync pacer's state (main loop thread only) --------------------------------------------------------------

int64_t g_iter_begin = 0;
int64_t g_last_target = 0;
LeadEstimator g_lead;
int g_engaged_n = -1;

void init_once() {
	std::call_once(g_init, [] {
		const char *t = getenv("DROIDDECK_DIRECT_FPS_TARGET");
		const int target = t ? atoi(t) : 0;
		g_target.store(target > 0 && target <= 1000 ? target : 0);
		g_policy = parse_policy(getenv("DROIDDECK_DIRECT_FPS_CLAMP"), g_target.load());
		const char *p = getenv("DROIDDECK_DIRECT_PACER");
		g_pacer = p && !strcmp(p, "vsync") ? PACER_VSYNC : p && !strcmp(p, "auto") ? PACER_AUTO : PACER_SLEEP;
		const char *m = getenv("DROIDDECK_DIRECT_PACER_MARGIN_US");
		if (m && atoi(m) > 0) {
			g_margin_ns = int64_t(atoi(m)) * 1000;
		}
		const char *s = getenv("DROIDDECK_DIRECT_SWAPPY_INTERVAL");
		g_swappy_interval_target = s && !strcmp(s, "target");
		const char *a = getenv("DROIDDECK_DIRECT_ADPF");
		g_adpf = a && (!strcmp(a, "1") || !strcmp(a, "on"));
		if (g_target.load() > 0 || g_pacer != PACER_SLEEP || g_swappy_interval_target || g_adpf) {
			const char *pol = g_policy == POLICY_FORCE ? "force" : g_policy == POLICY_MIN ? "min" : "off";
			char buf[300];
			snprintf(buf, sizeof(buf), "frame pacing: target %d fps, clamp %s, pacer %s, margin %d us (0 = half a refresh + 2 ms), Swappy interval %s, ADPF %s",
					g_target.load(), pol, g_pacer == PACER_VSYNC ? "vsync" : g_pacer == PACER_AUTO ? "auto" : "sleep",
					int(g_margin_ns / 1000), g_swappy_interval_target ? "target" : "stock", g_adpf ? "on" : "off");
			say(buf);
		}
#if defined(ANDROID_ENABLED)
		if (g_pacer != PACER_SLEEP) {
			start_choreographer();
		}
#endif
	});
}

} // namespace

int DirectPacing::resolve(int p_game_fps) {
	init_once();
	return resolve_fps(p_game_fps, g_target.load(std::memory_order_relaxed), g_policy);
}

void DirectPacing::note_game_fps(int p_fps) {
	init_once();
	g_game_fps.store(p_fps);
}

void DirectPacing::set_target(int p_fps) {
	init_once();
	if (p_fps < 0 || p_fps > 1000) {
		p_fps = 0;
	}
	g_target.store(p_fps);
}

int DirectPacing::get_target() {
	return g_target.load();
}

void DirectPacing::iteration_begin() {
	init_once();
	g_iter_begin = mono_ns();
}

bool DirectPacing::frame_delay(uint64_t &r_target_ticks, uint64_t p_dynamic_delay_usec, int p_max_fps) {
	init_once();
	const int target = g_target.load(std::memory_order_relaxed);
	if (target != g_applied_target) {
		// The host changed the target (or this is the first frame): the limiter and Swappy's interval follow it.
		if (g_applied_target >= 0 && Engine::get_singleton()) {
			Engine::get_singleton()->set_max_fps(g_game_fps.load());
			p_max_fps = Engine::get_singleton()->get_max_fps();
			char buf[120];
			snprintf(buf, sizeof(buf), "frame target now %d fps (limiter %d)", target, p_max_fps);
			say(buf);
		}
		g_applied_target = target;
		g_last_target = 0;
	}
	const int64_t now = mono_ns();
	const int64_t work = g_iter_begin ? now - g_iter_begin : 0;
#if defined(ANDROID_ENABLED)
	if (g_adpf && p_max_fps > 0) {
		adpf_frame(work, period_ns(p_max_fps));
	}
	if (g_pacer != PACER_SLEEP && p_max_fps > 0 && p_dynamic_delay_usec > 0) {
		VsyncModel model;
		{
			std::lock_guard<std::mutex> lock(g_model_mutex);
			model = g_model;
		}
		const int n = model.valid(now) ? vsyncs_per_frame(model.period, p_max_fps) : 0;
		const bool engage = n >= (g_pacer == PACER_VSYNC ? 1 : 2);
		if (engage != (g_engaged_n > 0) || (engage && n != g_engaged_n)) {
			g_engaged_n = engage ? n : 0;
			g_last_target = 0;
			char buf[200];
			if (engage) {
				snprintf(buf, sizeof(buf), "vsync pacer on: refresh %.3f ms, %d refresh(es) per frame at %d fps", model.period / 1e6, n, p_max_fps);
			} else {
				snprintf(buf, sizeof(buf), "vsync pacer off (refreshes per frame %d), stock limiter", n);
			}
			say(buf);
		}
		if (engage) {
			g_lead.add(work);
			const int64_t margin = g_margin_ns > 0 ? g_margin_ns : model.period / 2 + 2000000;
			const int64_t lead = g_lead.lead(margin, period_ns(p_max_fps));
			const int64_t present_at = next_present_target(now, g_last_target, model, n, lead);
			const int64_t wake = present_at - lead;
			g_last_target = present_at;
			if (wake > now) {
				timespec ts;
				ts.tv_sec = time_t(wake / 1000000000LL);
				ts.tv_nsec = long(wake % 1000000000LL);
				while (clock_nanosleep(CLOCK_MONOTONIC, TIMER_ABSTIME, &ts, nullptr) == EINTR) {
				}
			}
			r_target_ticks = OS::get_singleton()->get_ticks_usec();
			return true;
		}
	}
#endif
	(void)r_target_ticks;
	(void)p_dynamic_delay_usec;
	(void)work;
	return false;
}

uint64_t DirectPacing::swappy_interval_create(uint64_t p_refresh_ns, int p_max_fps) {
	init_once();
	if (g_swappy_interval_target && p_max_fps > 0) {
		return uint64_t(period_ns(p_max_fps));
	}
	return p_refresh_ns;
}

uint64_t DirectPacing::swappy_interval_set(uint64_t p_refresh_ns, uint64_t p_max_time_ns) {
	init_once();
	if (g_swappy_interval_target) {
		return p_max_time_ns > 0 ? p_max_time_ns : p_refresh_ns;
	}
	return p_refresh_ns > p_max_time_ns ? p_refresh_ns : p_max_time_ns;
}

#if defined(ANDROID_ENABLED)
extern "C" {
JNIEXPORT void JNICALL Java_com_droiddeck_launcher_direct_DirectPacingNative_nativeSetTarget(JNIEnv *, jclass, jint p_fps) {
	DirectPacing::set_target(int(p_fps));
}

// In this file because a member of a static library that nothing references is not linked, and the JNI entry
// point has to be in the library.
JNIEXPORT void JNICALL Java_com_droiddeck_launcher_direct_DirectPacingNative_nativeFlushFrameLog(JNIEnv *, jclass) {
#if defined(DIRECT_HAS_FRAMELOG)
	direct_fl::flush();
#endif
}
}
#endif
