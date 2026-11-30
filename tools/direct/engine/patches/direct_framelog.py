#!/usr/bin/env python3
"""Lanner Direct: an engine-side frame log, in the CSV shape the container bench reads (docs/direct/pacing-1.md).

    direct_framelog.py GODOT_SRC

Adds core/config/direct_framelog.h and direct_framelog_hook.h (sources in tools/direct/engine/pacing/) and hooks:
Main::iteration (begin), OS::add_frame_delay (end of the frame's work, before the limiter waits) and the Vulkan
driver's present call (time before and after vkQueuePresentKHR / SwappyVk_queuePresent, on whichever thread presents).

    DROIDDECK_DIRECT_FRAMELOG=<directory>    on; frames.csv (the bench's frames.csv shape) and iterations.csv go there
    DROIDDECK_DIRECT_FRAMELOG_FRAMES=<n>     ring size (default 131072 rows each)
    DROIDDECK_DIRECT_FRAMELOG_SIGNAL=<n>     the signal that flushes (default SIGUSR2)

Off, a frame costs one well-predicted branch per hook. Fails unless each anchor is found exactly once.
"""
import os
import shutil
import sys

MARK = "// Lanner Direct (direct_framelog.py)"
HERE = os.path.dirname(os.path.abspath(__file__))
SRC = os.path.join(HERE, "..", "pacing")


def sub(src, old, new, what):
    if src.count(old) != 1:
        raise SystemExit("direct_framelog: expected %s exactly once, found %d" % (what, src.count(old)))
    return src.replace(old, new)


def rw(path, fn):
    with open(path, encoding="utf-8") as f:
        text = f.read()
    if MARK in text:
        raise SystemExit("direct_framelog: already applied to " + path)
    text = fn(text)
    with open(path, "w", encoding="utf-8") as f:
        f.write(text)


INC = '#include "core/config/direct_framelog_hook.h" ' + MARK + "\n"


def os_cpp(t):
    t = sub(t, '#include "os.h"\n', '#include "os.h"\n\n' + INC, "the os.h include")
    t = sub(t, "void OS::add_frame_delay(bool p_can_draw, bool p_wake_for_events) {\n",
            "void OS::add_frame_delay(bool p_can_draw, bool p_wake_for_events) {\n\tdirect_fl::work_end(); " + MARK + "\n", "add_frame_delay")
    return t


def main_cpp(t):
    t = sub(t, '#include "main.h"\n', '#include "main.h"\n\n' + INC, "the main.h include")
    t = sub(t, "\tEngine::get_singleton()->_frame_ticks = ticks;\n",
            "\tEngine::get_singleton()->_frame_ticks = ticks;\n\tdirect_fl::iteration_begin(); " + MARK + "\n", "the frame ticks")
    return t


def vulkan(t):
    t = sub(t, '#include "core/config/project_settings.h"\n', INC + '#include "core/config/project_settings.h"\n', "the project_settings include")
    t = sub(t, "\t\tdevice_queue.submit_mutex.lock();\n#if defined(SWAPPY_FRAME_PACING_ENABLED)\n\t\tif (swappy_frame_pacer_enable) {\n\t\t\terr = SwappyVk_queuePresent",
            "\t\tconst int64_t direct_present_t0 = direct_fl::present_before(); " + MARK + "\n"
            "\t\tdevice_queue.submit_mutex.lock();\n#if defined(SWAPPY_FRAME_PACING_ENABLED)\n\t\tif (swappy_frame_pacer_enable) {\n\t\t\terr = SwappyVk_queuePresent", "the present lock")
    t = sub(t, "\t\tdevice_queue.submit_mutex.unlock();\n\n\t\t// Set the index to an invalid value.",
            "\t\tdevice_queue.submit_mutex.unlock();\n\t\tdirect_fl::present_after(direct_present_t0); " + MARK + "\n\n\t\t// Set the index to an invalid value.", "the present unlock")
    return t


def main():
    if len(sys.argv) != 2:
        raise SystemExit(__doc__)
    g = sys.argv[1]
    cfg = os.path.join(g, "core", "config")
    rw(os.path.join(g, "core", "os", "os.cpp"), os_cpp)
    rw(os.path.join(g, "main", "main.cpp"), main_cpp)
    rw(os.path.join(g, "drivers", "vulkan", "rendering_device_driver_vulkan.cpp"), vulkan)
    for name in ("direct_framelog.h", "direct_framelog_hook.h"):
        shutil.copyfile(os.path.join(SRC, name), os.path.join(cfg, name))
    print("direct_framelog: patched", g)


if __name__ == "__main__":
    main()
