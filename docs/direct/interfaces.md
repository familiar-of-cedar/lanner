# Lanner Direct: interfaces between the squads

Each squad appends its own section; merge by keeping every section.

## Input (D4)

Background and budget: `docs/direct/input-1.md`. What D4 needs from the engine build (D1) and the Steamworks
proxy (D3) so that a pad press reaches the panel in under 50 ms.

### From D1 (engine for Android)

| # | Hook | Why | Acceptance |
|---|---|---|---|
| I1 | Apply `tools/native-engine/patches/input_same_frame.py` to the Android build and turn its `process` part on for Direct (set `DROIDDECK_NATIVE_INPUT_FLUSH=process` in the engine's environment before `Main::setup`, or compile that default in). The `main/main.cpp` and `core/input/input.cpp` parts are platform-neutral; the `os_linuxbsd.cpp` part does not apply and is not needed on Android | The game re-sends every pad press as an action event from its per-frame step; without this each press waits one frame (16.7 ms at 60 fps) | Engine log has `native_compat: input events delivered in their own frame (process)`; with the pad in use, `native_compat: input: N events parsed in the process step …, delivered before that frame's draw` every 10 s |
| I2 | A pad entry point Lanner can call from Kotlin on the thread the Android event arrived on: connect (`device`, name, standard mapping), button (`device`, Godot `JoyButton`, pressed, `eventTimeNanos`), axis (`device`, Godot `JoyAxis`, value, `eventTimeNanos`). Godot's `GodotLib.joyconnectionchanged` / `joybutton` / `joyaxis` are enough if the time is carried beside them (I4). No queue, Handler or polling thread in between | Today's path is ring → 1 kHz report → Steam Input → API poll; Direct should be one call | A press logged by Lanner and the engine's `joy_button` are under 1 ms apart |
| I3 | The virtual pad's name contains `Xbox 360` (the game's fallback strategy picks glyphs from the joypad name: Xbox, XInput, PS4, PS5, DualSense, Switch) and its buttons arrive already in Godot's standard indices | Glyphs match the letters on Lanner's on-screen pad; no mapping-database lookup that could mis-map | The game shows Xbox glyphs; A/B/X/Y do what the on-screen letters say |
| I4 | A timestamp side channel: the pad and touch entry points record `(eventTimeNanos, kind)`; the engine notes, for the newest event delivered by each flush, its age at the flush, at that frame's `vkQueuePresentKHR`, and at the panel (I5), and prints p50 / p95 per 10 s as `native_compat: input age ms: flush … present … display …`; the last 256 rows are readable by `droiddeckctl` (file or socket, D1's choice) | Godot's events carry no time, and in Direct Lanner's compositor no longer sees the game's frames, so the existing `droiddeckctl latency` probe cannot time them | The line appears while the pad is used; rows agree with a 240 fps camera to within a refresh |
| I5 | `VK_GOOGLE_display_timing` on the game's swapchain (or `ASurfaceControl` transaction-complete callbacks) so each present id has an actual present time | The end of the measurement in I4 | `display` ages present in I4's line |
| I6 | Pacing: no Swappy pipeline mode and no automatic swap interval (Godot's Android default is `auto_fps_auto_pipeline`): either `display/window/frame_pacing/android/enable_frame_pacing=false` or pipeline off with the interval fixed to the cap, set from our side (an `override.cfg` beside the pack or an engine switch), never by editing the game's pack. The cap's sleep stays at the end of the iteration (Godot's `add_frame_delay`), so the order is flush → process → flush → draw → present → sleep | Pipeline mode holds each frame one swap interval (16.7 ms at 60); the automatic interval can halve the frame rate; a pacer that blocks in present and then starts the next step at once samples input a whole period early | I4's `present` age p50 is about T/2 + frame work (about 15 ms at 60 fps), not T + frame work |
| I7 | Swapchain: FIFO, the surface's minimum image count plus one, cap at or below the refresh rate so no image waits behind another; report the mode and count in the log | Each queued image is one refresh (8.3 ms) | Log line; I4's `display − present` p50 at or under 25 ms |
| I8 | (second step) The vsync and frame-timeline deadline times from `AChoreographer` available to the engine's frame delay, so the step start can be phase-locked to land the present just before SurfaceFlinger's latch | About 8 ms at 120 Hz against presenting at a random phase | `display − present` p50 at or under 17 ms |
| I9 | Touch on the game's surface delivered unbuffered (`requestUnbufferedDispatch` for touchscreen and joystick sources on the Direct activity's view) and passed to the engine as screen touch with Godot's mouse emulation; no long-press hold-back on the game's surface | Touch needs no re-send in the game and is flushed at step start | A tap's `flush` age p50 is T/2 |
| I10 | `DisplayServer.window_is_focused()` true while the activity is resumed | The game ignores the pad while its window is unfocused | Pad works after returning from the background |

### From D3 (Steamworks proxy)

| # | Need | Why |
|---|---|---|
| S1 | `ISteamInput` answered by the real client as it is: with no controller attached to Steam in Direct (Lanner does not feed the fake Steam Deck there), `GetConnectedControllers` returns none and the game uses Godot's joypad by itself. Nothing to fake | Removes Steam Input from the press path |
| S2 | If S1 ever returns a controller, the game calls `RunFrame` and one `GetDigitalActionData` per action every frame (about thirty synchronous calls): they must not each cost a socket round trip (batch per `RunFrame`, or answer from a snapshot taken at `RunFrame`) | Main-thread time and one more poll in the press path |
| S3 | The overlay reports closed (`ISteamUtils::IsOverlayEnabled`, and no `GameOverlayActivated_t` with active set) unless Steam's overlay is really shown | The game stops reading the pad while the platform overlay is open |

### What D4 provides

- `tools/native-engine/patches/input_same_frame.py` and its test (`InputSameFramePatchTest`).
- `tools/native-engine/inputtest/`: a scene, a virtual pad and an analysis that show, for any Godot 4.5.1
  binary, which frame answers a press; D1 can run it on the Android build with a real pad or `adb shell input`.
- The lab matrix for the current path (lab request "where the 3-4 frames of input delay go").
