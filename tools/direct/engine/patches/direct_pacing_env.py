#!/usr/bin/env python3
"""Lanner Direct: choose the frame pacer, the swapchain depth and the frame queue from the environment.

    direct_pacing_env.py GODOT_SRC

The game's pack carries desktop project settings, so on Android the engine runs on Godot's defaults for
everything that decides latency: Swappy on in mode 2 (which, as 4.5.1 wires it, is auto swap interval off and
auto pipeline off, so Swappy's pipeline stays on: one more refresh between the engine's present and the
screen), three swapchain images and a frame queue of two. There is no command-line switch for any of them, and
the pack is not ours to edit. These let the lab A/B them per launch:

    DROIDDECK_DIRECT_SWAPPY=off|0|1|2      off = plain vkQueuePresentKHR (FIFO); 0, 1, 2 = Godot's swappy_mode
                                           (0: auto swap interval + auto pipeline, 1: auto swap interval,
                                           pipeline on, 2: fixed interval, pipeline on)
    DROIDDECK_DIRECT_SWAPCHAIN_IMAGES=2..4 rendering/rendering_device/vsync/swapchain_image_count
    DROIDDECK_DIRECT_FRAME_QUEUE=2..3      rendering/rendering_device/vsync/frame_queue_size

Each one that takes effect is logged once ("direct: ..."). Unset changes nothing. The swap interval itself follows
--max-fps (stock: swap_chain_set_max_fps), so 60 on the 120 Hz panel is `--max-fps 60`.
Fails unless each anchor is found exactly once.
"""
import os
import sys

MARK = "// Lanner Direct (direct_pacing_env.py)"


def sub(src, old, new, what):
    if src.count(old) != 1:
        raise SystemExit("direct_pacing_env: expected %s exactly once, found %d" % (what, src.count(old)))
    return src.replace(old, new)


SWAPPY_OLD = """	swappy_mode = GLOBAL_GET("display/window/frame_pacing/android/swappy_mode");
"""
SWAPPY_NEW = SWAPPY_OLD + """	{
		""" + MARK + """
		const String direct_swappy = OS::get_singleton()->get_environment("DROIDDECK_DIRECT_SWAPPY");
		if (direct_swappy == "off") {
			swappy_frame_pacer_enable = false;
		} else if (direct_swappy == "0" || direct_swappy == "1" || direct_swappy == "2") {
			swappy_frame_pacer_enable = true;
			swappy_mode = direct_swappy.to_int();
		}
		OS::get_singleton()->print("direct: frame pacing: Swappy %s, mode %d%s\\n", swappy_frame_pacer_enable ? "on" : "off", int(swappy_mode),
				direct_swappy.is_empty() ? "" : " (DROIDDECK_DIRECT_SWAPPY)");
	}
"""

REFRESH_OLD = """		SwappyVk_setSwapIntervalNS(vk_device, swap_chain->vk_swapchain, swap_chain->refresh_duration);

		enum SwappyModes {"""
REFRESH_NEW = """		SwappyVk_setSwapIntervalNS(vk_device, swap_chain->vk_swapchain, swap_chain->refresh_duration);
		OS::get_singleton()->print("direct: Swappy reports a refresh period of %.3f ms\\n", double(swap_chain->refresh_duration) / 1e6); """ + MARK + """

		enum SwappyModes {"""

IMAGES_OLD = """	return MAX(2U, uint32_t(GLOBAL_GET_CACHED(uint32_t, "rendering/rendering_device/vsync/swapchain_image_count")));
"""
IMAGES_NEW = """	""" + MARK + """
	static int direct_images = -1;
	if (direct_images < 0) {
		direct_images = OS::get_singleton()->get_environment("DROIDDECK_DIRECT_SWAPCHAIN_IMAGES").to_int();
		if (direct_images < 2 || direct_images > 4) {
			direct_images = 0;
		} else {
			OS::get_singleton()->print("direct: %d swapchain images asked for (DROIDDECK_DIRECT_SWAPCHAIN_IMAGES)\\n", direct_images);
		}
	}
	if (direct_images > 0) {
		return uint32_t(direct_images);
	}
""" + IMAGES_OLD

QUEUE_OLD = """		frame_count = MAX(2U, uint32_t(GLOBAL_GET("rendering/rendering_device/vsync/frame_queue_size")));
"""
QUEUE_NEW = QUEUE_OLD + """		{
			""" + MARK + """
			const int direct_queue = OS::get_singleton()->get_environment("DROIDDECK_DIRECT_FRAME_QUEUE").to_int();
			if (direct_queue >= 2 && direct_queue <= 3) {
				frame_count = uint32_t(direct_queue);
				OS::get_singleton()->print("direct: frame queue of %d (DROIDDECK_DIRECT_FRAME_QUEUE)\\n", direct_queue);
			}
		}
"""


def main():
    if len(sys.argv) != 2:
        raise SystemExit(__doc__)
    root = sys.argv[1]
    vk = os.path.join(root, "drivers", "vulkan", "rendering_device_driver_vulkan.cpp")
    rd = os.path.join(root, "servers", "rendering", "rendering_device.cpp")
    with open(vk, encoding="utf-8") as f:
        v = f.read()
    with open(rd, encoding="utf-8") as f:
        r = f.read()
    if MARK in v or MARK in r:
        raise SystemExit("direct_pacing_env: already applied")
    v = sub(v, SWAPPY_OLD, SWAPPY_NEW, "the swappy_mode setting")
    v = sub(v, REFRESH_OLD, REFRESH_NEW, "the Swappy swap interval call")
    r = sub(r, IMAGES_OLD, IMAGES_NEW, "the swapchain image count")
    r = sub(r, QUEUE_OLD, QUEUE_NEW, "the frame queue size")
    with open(vk, "w", encoding="utf-8") as f:
        f.write(v)
    with open(rd, "w", encoding="utf-8") as f:
        f.write(r)
    print("direct_pacing_env: patched", vk, rd)


if __name__ == "__main__":
    main()
