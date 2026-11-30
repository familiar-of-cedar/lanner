// Lanner Direct: the engine side of the frame target (docs/direct/pacing-1.md). Copied to core/config/ by
// direct_pacing_target.py together with direct_pacing_math.h; the hooks it adds call into this class.
#pragma once
#include <cstdint>

class DirectPacing {
public:
	// Engine::get_max_fps(): what the game set, replaced by the host's target as DROIDDECK_DIRECT_FPS_CLAMP says.
	static int resolve(int p_game_fps);
	// Engine::set_max_fps(): remember what the game asked for, so a later target change can re-apply it.
	static void note_game_fps(int p_fps);

	// The host's target (0 = none). DROIDDECK_DIRECT_FPS_TARGET sets the first one; the host changes it at run time
	// through JNI (DirectPacingNative.nativeSetTarget) from any thread; the main loop applies it at its next frame.
	static void set_target(int p_fps);
	static int get_target();

	// Main::iteration, first thing.
	static void iteration_begin();
	// OS::add_frame_delay, after the frame's work: apply a changed target, report to ADPF, and wait for the next
	// frame start. Returns true when the wait was done here (vsync pacer), false to let the stock limiter sleep.
	// r_target_ticks is OS::target_ticks (microseconds on Godot's clock), kept consistent when the wait was done here.
	static bool frame_delay(uint64_t &r_target_ticks, uint64_t p_dynamic_delay_usec, int p_max_fps);

	// The Vulkan driver's Swappy swap interval (ns). Stock: the refresh period captured at swapchain creation, raised by
	// --max-fps / Engine.MaxFps but never lowered below it. With DROIDDECK_DIRECT_SWAPPY_INTERVAL=target the frame
	// target alone decides.
	static uint64_t swappy_interval_create(uint64_t p_refresh_ns, int p_max_fps);
	static uint64_t swappy_interval_set(uint64_t p_refresh_ns, uint64_t p_max_time_ns);
};
