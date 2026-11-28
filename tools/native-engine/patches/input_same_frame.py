#!/usr/bin/env python3
"""Deliver input events in the frame that produced them, behind a switch (docs/direct/input-1.md).

    input_same_frame.py GODOT_SRC

Godot buffers every Input.parse_input_event() until the display server's next process_events(), which runs once
per iteration, before the scene's process step. Two kinds of event therefore wait a whole frame:

1. Events a game creates inside _process. Slay the Spire 2 reads Steam Input (or, without it, Godot's joypad
   actions) in a node's _process and re-sends each press as an InputEventAction with Input.parse_input_event().
   The focus change that answers a d-pad press is drawn one frame after the frame that read the press.
2. Joypad events on Linux. OS_LinuxBSD::run() polls SDL after DisplayServer::process_events(), so a button read
   at the start of iteration N is delivered at the start of iteration N+1.

With the switch on:

- "process": after the process step and its deferred calls, and before the draw, the buffered events are flushed
  and deferred calls run once more. While they are delivered the process frame counter reads as it will in the
  next iteration, where stock Godot would have delivered them, so is_action_just_pressed() (which the viewport's
  focus navigation also asks) answers as before, in the handlers and in the next _process.
- "joypad": the events SDL just produced are flushed before the iteration starts.

Switch: DROIDDECK_NATIVE_INPUT_FLUSH = all | process | joypad | count | off; unset, DROIDDECK_EXP_INPUT_SAME_FRAME=1
(the app's experiment "input-same-frame") means all. Unset or off changes nothing. One line names the choice.
"count" delivers nothing early: like all and process it reports, every 10 s in which there were any, how many
events the main thread parsed during the process step ("native_compat: input: N events parsed in the process
step in 10.0 s, ..."), which is the evidence that a game re-sends its input there.

Measured on a desktop (tools/native-engine/inputtest, uinput pad, X11, stock 4.5.1 against this patch): see
docs/direct/input-1.md, section 3.
"""
import os
import sys

MARK = "// Kestrel (input_same_frame.py)"

HELPER = """
""" + MARK + """: which buffered input events are delivered early. Bit 1: those parsed during the process
// step, before the draw. Bit 2: joypad events, right after they are polled. Bit 4: report how many there were.
extern bool droiddeck_input_in_process_step;
extern uint64_t droiddeck_input_parsed_in_process_step;

int droiddeck_input_flush_mode() {
	static int mode = -1;
	if (mode < 0) {
		const char *flush = getenv("DROIDDECK_NATIVE_INPUT_FLUSH");
		const char *experiment = getenv("DROIDDECK_EXP_INPUT_SAME_FRAME");
		String choice = flush && *flush ? String(flush) : String(experiment && String(experiment) == "1" ? "all" : "off");
		if (choice == "all" || choice == "1") {
			mode = 7;
		} else if (choice == "process") {
			mode = 5;
		} else if (choice == "joypad") {
			mode = 2;
		} else if (choice == "count") {
			mode = 4;
		} else {
			if (choice != "off" && choice != "0") {
				OS::get_singleton()->print("native_compat: DROIDDECK_NATIVE_INPUT_FLUSH=%s ignored (all, process, joypad, count or off)\\n", choice.utf8().get_data());
			}
			mode = 0;
		}
		if (mode & 3) {
			OS::get_singleton()->print("native_compat: input events delivered in their own frame (%s)\\n", (mode & 3) == 3 ? "process and joypad" : ((mode & 1) ? "process" : "joypad"));
		} else if (mode) {
			OS::get_singleton()->print("native_compat: input events parsed in the process step are counted, not delivered early\\n");
		}
	}
	return mode;
}

static void droiddeck_input_report(int p_mode) {
	static uint64_t since = 0;
	static uint64_t reported = 0;
	const uint64_t now = OS::get_singleton()->get_ticks_usec();
	if (since == 0) {
		since = now;
	}
	if (now - since < 10000000) {
		return;
	}
	const uint64_t parsed = droiddeck_input_parsed_in_process_step - reported;
	if (parsed) {
		OS::get_singleton()->print("native_compat: input: %d events parsed in the process step in %.1f s, %s\\n", int(parsed), (now - since) / 1000000.0,
				(p_mode & 1) ? "delivered before that frame's draw" : "each delivered one frame later");
	}
	reported = droiddeck_input_parsed_in_process_step;
	since = now;
}
"""

MAIN_ANCHOR_HELPER = """bool Main::iteration() {
"""

MAIN_ANCHOR = """	if (OS::get_singleton()->get_main_loop()->process(process_step * time_scale)) {
		exit = true;
	}
	message_queue->flush();
"""

MAIN_PATCHED = """	droiddeck_input_in_process_step = true;
""" + MAIN_ANCHOR + """	droiddeck_input_in_process_step = false;

	""" + MARK + """: events parsed during the process step go out before the draw, stamped with the process
	// frame they would have had at the start of the next iteration.
	if (droiddeck_input_flush_mode() & 1) {
		Engine::get_singleton()->_process_frames++;
		Input::get_singleton()->flush_buffered_events();
		Engine::get_singleton()->_process_frames--;
		message_queue->flush();
	}
	if (droiddeck_input_flush_mode() & 4) {
		droiddeck_input_report(droiddeck_input_flush_mode());
	}
"""

INPUT_ANCHOR = """void Input::parse_input_event(const Ref<InputEvent> &p_event) {
	_THREAD_SAFE_METHOD_

	ERR_FAIL_COND(p_event.is_null());
"""

INPUT_PATCHED = MARK + """: set by Main around the scene's process step; counts what the main thread parses there.
bool droiddeck_input_in_process_step = false;
uint64_t droiddeck_input_parsed_in_process_step = 0;

""" + INPUT_ANCHOR + """
	if (droiddeck_input_in_process_step && Thread::is_main_thread()) {
		droiddeck_input_parsed_in_process_step++;
	}
"""

OS_ANCHOR = """		if (joypad_sdl) {
			joypad_sdl->process_events();
		}
#endif
		if (Main::iteration()) {
"""

OS_PATCHED = """		if (joypad_sdl) {
			joypad_sdl->process_events();
			""" + MARK + """: SDL is polled after the display server flushed its events.
			if (droiddeck_input_flush_mode() & 2) {
				Input::get_singleton()->flush_buffered_events();
			}
		}
#endif
		if (Main::iteration()) {
"""

OS_DECL = """
""" + MARK + """
int droiddeck_input_flush_mode();

void OS_LinuxBSD::run() {
"""


def once(source, anchor, patched, what):
    if source.count(anchor) != 1:
        raise SystemExit("input_same_frame: expected %s exactly once" % what)
    return source.replace(anchor, patched)


def patch_main(source):
    if MARK in source:
        raise SystemExit("input_same_frame: already applied")
    out = once(source, MAIN_ANCHOR, MAIN_PATCHED, "the process step in Main::iteration")
    out = once(out, MAIN_ANCHOR_HELPER, HELPER.lstrip("\n") + "\n" + MAIN_ANCHOR_HELPER, "Main::iteration")
    if "#include <stdlib.h>" not in out:
        out = out.replace('#include "main.h"\n', '#include "main.h"\n\n#include <stdlib.h>\n', 1)
    return out


def patch_input(source):
    if MARK in source:
        raise SystemExit("input_same_frame: already applied")
    return once(source, INPUT_ANCHOR, INPUT_PATCHED, "Input::parse_input_event")


def patch_os(source):
    if MARK in source:
        raise SystemExit("input_same_frame: already applied")
    out = once(source, OS_ANCHOR, OS_PATCHED, "the SDL joypad poll in OS_LinuxBSD::run")
    out = once(out, "\nvoid OS_LinuxBSD::run() {\n", OS_DECL, "OS_LinuxBSD::run")
    if '#include "core/input/input.h"' not in out:
        out = out.replace('#include "os_linuxbsd.h"\n', '#include "os_linuxbsd.h"\n\n#include "core/input/input.h"\n', 1)
    return out


def main():
    if len(sys.argv) != 2:
        raise SystemExit(__doc__)
    for rel, fn in (("main/main.cpp", patch_main), ("core/input/input.cpp", patch_input),
                    ("platform/linuxbsd/os_linuxbsd.cpp", patch_os)):
        path = os.path.join(sys.argv[1], *rel.split("/"))
        with open(path, encoding="utf-8") as f:
            src = f.read()
        with open(path, "w", encoding="utf-8") as f:
            f.write(fn(src))
        print("input_same_frame: patched", path)


if __name__ == "__main__":
    main()
