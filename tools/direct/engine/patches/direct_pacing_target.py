#!/usr/bin/env python3
"""Lanner Direct: the host decides the frame target, and the engine delivers it (docs/direct/pacing-1.md).

    direct_pacing_target.py GODOT_SRC

Adds core/config/direct_pacing.{h,cpp} and direct_pacing_math.h (sources in tools/direct/engine/pacing/) and four
hooks:

  engine.cpp   Engine::get_max_fps() returns the host's target instead of what the game set (the game sets
               Engine.MaxFps from its own settings.save after Godot read --max-fps; there is no launch option),
               Engine::set_max_fps() remembers the game's value;
  os.cpp       OS::add_frame_delay() asks DirectPacing first: it applies a changed target, reports to ADPF, and with
               DROIDDECK_DIRECT_PACER=vsync|auto waits for a phase-locked frame start instead of a free-running sleep;
  main.cpp     Main::iteration() tells DirectPacing when an iteration begins;
  vulkan       the Swappy swap interval can follow the target (DROIDDECK_DIRECT_SWAPPY_INTERVAL=target) instead of
               being floored at the refresh period captured when the swapchain was created.

Switches (all read from the environment once; unset = stock Godot):
    DROIDDECK_DIRECT_FPS_TARGET=<fps>        the host's target; JNI DirectPacingNative.nativeSetTarget changes it at run time
    DROIDDECK_DIRECT_FPS_CLAMP=force|min|off force (default with a target): always the target; min: a ceiling;
                                             off: the game's own value (the target still drives the pacer and the display)
    DROIDDECK_DIRECT_PACER=sleep|vsync|auto  sleep (default): Godot's limiter; vsync: Choreographer phase lock;
                                             auto: phase lock only when the display refreshes faster than the target
    DROIDDECK_DIRECT_PACER_MARGIN_US=<us>    extra lead before a refresh (default 1500)
    DROIDDECK_DIRECT_SWAPPY_INTERVAL=target  Swappy's swap interval is 1/target, not max(refresh, 1/max_fps)
    DROIDDECK_DIRECT_ADPF=1                  report each frame's work to an ADPF hint session (Android 13)

Fails unless each anchor is found exactly once. Must run after direct_pacing_env.py (it rewrites the Swappy interval line that
patch anchors on); apply_patches.sh applies the folder's *.py in name order, which is that order (tests/test_pacing_patch.py checks).
"""
import os
import shutil
import sys

MARK = "// Lanner Direct (direct_pacing_target.py)"
HERE = os.path.dirname(os.path.abspath(__file__))
SRC = os.path.join(HERE, "..", "pacing")


def sub(src, old, new, what):
    if src.count(old) != 1:
        raise SystemExit("direct_pacing_target: expected %s exactly once, found %d" % (what, src.count(old)))
    return src.replace(old, new)


def rw(path, fn):
    with open(path, encoding="utf-8") as f:
        text = f.read()
    if MARK in text:
        raise SystemExit("direct_pacing_target: already applied to " + path)
    text = fn(text)
    with open(path, "w", encoding="utf-8") as f:
        f.write(text)


def engine(t):
    t = sub(t, '#include "core/authors.gen.h"\n', '#include "core/authors.gen.h"\n#include "core/config/direct_pacing.h" ' + MARK + "\n", "the first include")
    t = sub(t, "void Engine::set_max_fps(int p_fps) {\n\t_max_fps = p_fps > 0 ? p_fps : 0;\n",
            "void Engine::set_max_fps(int p_fps) {\n\t_max_fps = p_fps > 0 ? p_fps : 0;\n\tDirectPacing::note_game_fps(_max_fps);\n", "set_max_fps")
    t = sub(t, "\t\trd->_set_max_fps(_max_fps);\n", "\t\trd->_set_max_fps(get_max_fps());\n", "the swap chain call")
    t = sub(t, "int Engine::get_max_fps() const {\n\treturn _max_fps;\n}", "int Engine::get_max_fps() const {\n\treturn DirectPacing::resolve(_max_fps);\n}", "get_max_fps")
    return t


def os_cpp(t):
    t = sub(t, '#include "os.h"\n', '#include "os.h"\n\n#include "core/config/direct_pacing.h" ' + MARK + "\n", "the os.h include")
    t = sub(t, "\tif (dynamic_delay > 0) {\n\t\ttarget_ticks += dynamic_delay;\n",
            "\t" + MARK + "\n\tif (DirectPacing::frame_delay(target_ticks, dynamic_delay, max_fps)) {\n\t\treturn;\n\t}\n\n"
            "\tif (dynamic_delay > 0) {\n\t\ttarget_ticks += dynamic_delay;\n", "the dynamic delay")
    return t


def main_cpp(t):
    t = sub(t, "\tmain_timer_sync.set_cpu_ticks_usec(ticks);\n",
            "\tmain_timer_sync.set_cpu_ticks_usec(ticks);\n\tDirectPacing::iteration_begin(); " + MARK + "\n", "the cpu ticks")
    t = sub(t, '#include "main.h"\n', '#include "main.h"\n\n#include "core/config/direct_pacing.h" ' + MARK + "\n", "the main.h include")
    return t


def vulkan(t):
    t = sub(t, '#include "core/config/project_settings.h"\n', '#include "core/config/direct_pacing.h" ' + MARK + '\n#include "core/config/engine.h"\n#include "core/config/project_settings.h"\n', "the project_settings include")
    t = sub(t, "SwappyVk_setSwapIntervalNS(vk_device, swap_chain->vk_swapchain, swap_chain->refresh_duration);",
            "SwappyVk_setSwapIntervalNS(vk_device, swap_chain->vk_swapchain, DirectPacing::swappy_interval_create(swap_chain->refresh_duration, Engine::get_singleton()->get_max_fps())); " + MARK, "the Swappy swap interval at creation")
    t = sub(t, "SwappyVk_setSwapIntervalNS(vk_device, swap_chain->vk_swapchain, MAX(swap_chain->refresh_duration, max_time));",
            "SwappyVk_setSwapIntervalNS(vk_device, swap_chain->vk_swapchain, DirectPacing::swappy_interval_set(swap_chain->refresh_duration, max_time)); " + MARK, "the Swappy swap interval from max_fps")
    return t


def main():
    if len(sys.argv) != 2:
        raise SystemExit(__doc__)
    g = sys.argv[1]
    cfg = os.path.join(g, "core", "config")
    rw(os.path.join(g, "core", "config", "engine.cpp"), engine)
    rw(os.path.join(g, "core", "os", "os.cpp"), os_cpp)
    rw(os.path.join(g, "main", "main.cpp"), main_cpp)
    rw(os.path.join(g, "drivers", "vulkan", "rendering_device_driver_vulkan.cpp"), vulkan)
    for name in ("direct_pacing.h", "direct_pacing.cpp", "direct_pacing_math.h"):
        shutil.copyfile(os.path.join(SRC, name), os.path.join(cfg, name))
    print("direct_pacing_target: patched", g)


if __name__ == "__main__":
    main()
