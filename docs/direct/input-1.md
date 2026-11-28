# Press to screen: where the three to four frames go, and the input design for Lanner Direct (squad D4)

**Question.** On the Pixel 10a a pad press reaches the screen in 81 to 91 ms (p50) in every configuration at a 60
fps cap, and 75 ms at a 120 cap. About 25 ms of that is after the game's frame; the game itself answers on its
third or fourth frame. Where do those frames go, what can our engine build remove without touching the game's
files, and what input path gets Lanner Direct under 50 ms?

**Short answer.**

- **One whole frame is Godot's event buffer, and our engine can remove it.** The game reads the controller in a
  node's per-frame step and re-sends each press to itself as a Godot input event. Godot holds every such event
  until the start of the next iteration. So the press is read in frame A and the focus moves in frame A+1.
  Patch `input_same_frame.py` (switch `input-same-frame`, off by default) delivers those events before frame
  A's draw. Reproduced on the desktop with a test scene and a virtual pad: the frame that answers a press moves
  from the second iteration after it to the first (24.8 → 8.2 ms from press to drawn at 60 fps), and for a game
  that reads Godot's own joypad from the third to the first (41.3 → 10.5 ms).
- **Half a frame is waiting for the game's once-per-frame read.** It cannot be removed at a fixed frame rate; it
  shrinks with the frame time (8.3 ms at 60, 5.8 at 86 fps).
- **About 8 ms on the Mali bridge is gamescope's forced composite** (one 120 Hz refresh), which the open driver
  with `present-dmabuf` does not pay: that is the "3 frames against 4" between the two routes.
- **About 15 to 20 ms is not located by the existing data** and does not scale with frame time. It sits either
  before the game's read (Steam Input, between our 1 kHz report and the state its API hands the game) or between
  the game's present and the compositor. The `key:` arm of the lab request splits it.
- **The game adds no frame of its own after the event arrives**: no physics-step input, no tween or deferred
  frame before the first visible change, single-threaded rendering, present in the same iteration.
- **25 ms from the game's frame to the panel** is Lanner's compositor (2.5 to 5 ms) and Android's own queue (20
  to 27 ms from `vkQueuePresentKHR` to the panel, 2.5 to 3 refreshes at 120 Hz).
- **Expected on the current path:** 88 ms → about 72 ms with `input-same-frame` alone at the 60 cap; 55 to 60 ms
  with the 120 cap on top. Under 50 needs the unlocated 15 to 20 ms or the present path as well.
- **Lanner Direct:** pad and touch events go straight into the engine, the same patch is on, there is no Steam
  Input hop and one queue to the panel: 8 + 1 + 8 + 21 = **about 38 ms at 60 fps, about 31 ms at 120**, before
  any phase alignment (section 6).

No phone or adb was used. Marks: **VERIFIED** = read in the per-press rows of the bench runs
(`~/projects/droiddeck/output/bench/*/latency-*.json`), in Godot 4.5.1-stable's source, in the game's own code
(inspected locally, method names only here), or measured on the desktop; **INFERRED** = reasoned from those.

## 1. The chain, stage by stage

Times are p50 at the 60 cap on the native engine and the Mali bridge unless said otherwise (296 answered presses
in six fight runs).

| # | Stage | What happens | Cost | Evidence |
|---|---|---|---|---|
| 1 | On-screen pad → shared ring | The app writes the pad state into an mmap ring when it changes; the probe's clock starts just before | under 1 ms | VERIFIED: `injectUs` 0.3 to 0.8 ms in the rows |
| 2 | Ring → fake Steam Deck report | Our preload in the Steam client samples the ring and sends a HID report every 1 ms ("low latency", the default) | 0 to 1 ms | VERIFIED in `fakeinput_steam.cpp` (`deck_report_thread`, `LOW_LATENCY_REPORT_INTERVAL_US`) |
| 3 | Steam Input | Steam's controller thread reads the report, applies the game's action set (the game ships a Steam Input manifest and Deck, PS5, Switch and Xbox configurations) and publishes action state | **not measured; candidate for the unlocated 15 to 20 ms** | INFERRED. The game synchronises the API itself just before reading (stage 4), so a stale API snapshot is ruled out, VERIFIED |
| 4 | The game reads the pad | Not SDL and not Godot's joypad: `NControllerManager._Process` → `SteamControllerInputStrategy.ProcessInput` calls `SteamInput.RunFrame` and then `GetDigitalActionData` per action, **once per rendered frame** | 0 to 1 frame, **T/2 on average (8.5 ms)** | VERIFIED in the game's code. No class in the game overrides `_PhysicsProcess` (79 `_Process`, 47 `_Input`, 19 `_GuiInput`, 3 `_UnhandledInput`), so there is no physics tick in the path |
| 5 | The game re-sends the press as a Godot event | For a changed action it calls `Input.ParseInputEvent` with an `InputEventAction`. Godot's `Input::parse_input_event` appends it to `buffered_events` (`use_accumulated_input` is on by default and the game never changes it; `agile_event_flushing` is off). The buffer is flushed by `DisplayServerX11::process_events`, which `OS_LinuxBSD::run` calls once, **before** `Main::iteration` | **1 frame (17 ms)** | VERIFIED: game code; `core/input/input.cpp` 1200-1262; `display_server_x11.cpp` 5642; `os_linuxbsd.cpp` 982-992. Reproduced, section 3 |
| 6 | The event is handled | At the next flush the action goes through the viewport; `NInputManager._UnhandledInput` maps it to the game's own action and calls `ParseInputEvent` again. That second event is appended while the flush loop is running and is delivered in the same flush (`while (buffered_events.front())`), so it costs nothing. The viewport's focus navigation moves the focus | 0 | VERIFIED: game code; `input.cpp` 1249-1262; `viewport.cpp` 2300-2340. Reproduced, section 3 |
| 7 | First visible change | `NCardHolder.DoCardHoverEffects` sets the card's scale directly and creates the hover tips in the same call (`NHoverTipSet.CreateAndShow`; the add to the tree may be deferred, and deferred calls run before the draw). No tween, timer or awaited frame precedes the first change; the only tween found is the shrink on losing focus | 0 frames | VERIFIED by the calls each method makes; INFERRED that nothing in the scene files delays it. Consistent with the menu and the fight having the same count |
| 8 | Engine render | Thread model: the project sets none, so Single-Safe: the frame recorded in an iteration is submitted and presented in the same iteration (`RenderingDevice::swap_buffers` → `_execute_frame(true)`). `frame_queue_size` 2 only makes the CPU wait for the frame two back | the frame's work W: 8.1 ms of main-thread CPU, more on the wall if a call blocks | VERIFIED: the game's `project.binary` has no `rendering/driver/threads` key; `rendering_device.cpp` 6279-6562; engine counter in the bench table |
| 9 | Frame cap | `Engine.MaxFps` from the game's settings. The sleep is at the end of the iteration (`add_frame_delay`), so the order is flush, work, present, sleep: the sample-to-present time is W, not T. Nothing to gain by moving the sleep | 0 | VERIFIED: `main/main.cpp` 4909 |
| 10 | Swapchain → gamescope | 3 images, V-Sync "Enabled"; gamescope's WSI layer asks the driver for MAILBOX and latches one commit per 120 Hz vblank. At 60 fps nothing queues | 0 to 8.3 ms, 4 on average | VERIFIED in `present-architecture.md` section 1; the average is INFERRED |
| 11 | gamescope composite (bridge only) | On the bridge the session forces `gamescope_composite_force=1`, so each game frame takes one more gamescope pass before it is handed on | **about 8 ms (one refresh)** | INFERRED from the rows: bridge 63.9 ms and 3.90 frames to the changed frame against 55.6 ms and 3.44 on PanVK + `present-dmabuf`, same T and same game |
| 12 | Lanner's compositor | Receives the frame, blits it, `vkQueuePresentKHR` | **2.5 to 5 ms** | VERIFIED: `presentUs − changeUs` p50 per run (2.5 to 5.1 on the bridge, 1.7 to 2.7 on PanVK) |
| 13 | SurfaceFlinger → panel | FIFO swapchain, `desiredPresentTime` 0 | **20 to 27 ms** (2.5 to 3 refreshes) | VERIFIED: `displayUs − presentUs` p50 per run; the driver's display timing |

Sum on the bridge: 8.5 + 17 + 8 (W) + 4 + 8 + unlocated ≈ 64 ms to the changed frame, + 25 ms = 89 ms. Measured:
63.9 and 88.9.

### What the frame counts say

`framesToChange` counts game frames the compositor received from the press up to the changed one. If the press is
read by the first process step after it and answered in the same frame, the expected count is
`2 + j + (s + D) / T`: `j` whole frames of delay inside the game, `s` any fixed delay before the game's read, `D`
the time from that frame's flush to the compositor receiving it (W plus stages 10 and 11). The same terms give
the time: `toChangedFrame = T/2 + s + (1 + j)·T + D` once stage 5's frame is counted separately as the `1`.

| Configuration | T ms | To changed frame p50 | Frames (mean) | Minus 1.5·T | Minus W too |
|---|---|---|---|---|---|
| Bridge, 60 cap, fight (296 presses) | 17.1 | 63.9 | 3.90 | 38.3 | 30.2 |
| Bridge, 120 cap, fight (67) | 11.7 | 51.6 | 4.48 | 34.1 | 27.8 |
| Bridge, menu (100) | 16.7 | 56.9 | 3.66 | 31.9 | |
| PanVK + `present-dmabuf`, fight (230) | 16.8 | 55.6 | 3.44 | 30.5 | 24.1 |
| PanVK, software present, fight (180) | 28.4 | 83.4 | 3.28 | 40.8 | 12.4 (W = T there: the present blocks) |
| Venus, fight (60) | 19.7 | 57.4 | 3.65 | 27.8 | 23.3 |

- **The delay is quantised in game frames** (the count is 3, 4 or 5 in 1737 of 1760 answered presses) **and partly scales with
  frame time.** VERIFIED.
- **Two-point fit, 60 against 120 cap on the bridge:** `toChangedFrame = a·T + b` gives a = 2.3 frames and b =
  25 ms; for `toScreen`, a = 2.5 and b = 45 ms. Each point has 3 ms of run-to-run noise, so a is 2.3 ± 0.8. The
  code gives a = 1.5 (stages 4 and 5) plus the part of W that shrinks with the cap (8.0 → 6.3 ms), 1.8 in all:
  inside the fit's error. So **1.5 frames scale with frame time and 25 to 30 ms do not.** INFERRED.
- **There is no second whole frame inside the game** (`j` = 0). With `j` = 1 the software-present run, whose
  frame is 28.4 ms from flush to present, would need 2.5·28.4 + 28.4 + 4 = 103 ms; it measured 83. VERIFIED
  arithmetic on VERIFIED rows.
- **The remainder** (last column) is 24 to 30 ms where the present does not block. Stages 10 and 11 explain 4
  ms of it on PanVK and 12 on the bridge. **15 to 20 ms is left** and is about the same at the menu, in the
  fight and at both caps: a fixed time, not a frame. It is `s` (Steam Input, stage 3), wall time in the frame
  that the CPU figure W does not show, or both. Not separable from these rows.
- Menu against fight: 56.9 against 63.9 ms at the same cap; the lighter menu frame (W) and the tooltip's size
  account for it. The probe's threshold is not hiding a frame: a hidden frame would be 17 ms. INFERRED.
- Proton on the bridge is the same game code on Wine and has the same count (3.70 at T 19.4): the delay is the
  game's and Godot's, not our engine build's. VERIFIED rows.

`godot-render-thread` (`--render-thread separate`) has no latency run: no bench run had it on. In
`mali-10a-gpu-1.md` it left the menu's frame rate on PanVK where it was. It hands the draw to another thread,
which can only add time between the process step and the present; it is not a latency fix. INFERRED.

## 2. What the game does with a press (local inspection, v0.114.0)

The game's assemblies were read on the owner's desktop copy with a small metadata reader; nothing from them is
in this repository. Findings that the fixes rest on:

1. `NControllerManager._Process` runs the controller strategy once per frame, and only while
   `NGame.IsGameFocusedWindow` holds (the window is focused and the platform overlay is closed).
2. With Steam initialised and a controller known to Steam Input, `SteamControllerInputStrategy` is used: it
   calls `SteamInput.RunFrame`, reads every digital action, and for each change calls `Input.ParseInputEvent`
   with an action event. With Steam absent or no controller connected it hands over to
   `GodotControllerInputStrategy`, which asks `Input.IsActionJustPressed` for raw joypad actions and re-sends
   them the same way. **Both strategies pay stage 5's frame.** The second also depends on when Godot delivers
   joypad events, which on Linux is one frame late (section 3).
3. `NInputManager._UnhandledInput` turns the controller action into the game's action with a second
   `ParseInputEvent`; keyboard hotkeys go through `_UnhandledKeyInput` the same way. Both happen inside a flush
   and cost no frame.
4. No `_PhysicsProcess` anywhere; `Input.UseAccumulatedInput` is never set; the frame cap is `Engine.MaxFps`.
5. The fallback strategy picks its glyphs from the joypad's name ("Xbox", "XInput", "PS4", "PS5", "DualSense",
   "Switch").

## 3. Desktop reproduction

`tools/native-engine/inputtest/` is a 100-line Godot scene (ours, no game files) with two buttons whose focus a
d-pad press moves, three ways of getting the press to the focus, and a virtual Xbox pad on `/dev/uinput`
(`pad.py`) that writes the time of each press. `run.sh BINARY` runs every arm at once against the same 40
presses and prints, per arm, how many iterations after the first process step that could have seen the press the
focus changed (0 is the best a once-per-frame reader can do).

Binary: Godot 4.5.1-stable, x86-64 `template_release`, built here with `main_rendering_method_env.py` and
`input_same_frame.py` applied; "stock" is that binary with the switch unset, which runs the unpatched code path.
60 fps cap, Single-Safe rendering. Run A: `--headless` (same main loop and flush points, no window). Run B: the
X11 display server with Vulkan Forward+ on lavapipe, in an Xwayland under a headless compositor, so nothing
appeared on the desktop's screen; "ms" there is from the press to the end of the answering iteration's draw and
present call (`RenderingServer.frame_post_draw`).

| Input path (what it models) | Switch | Iterations late (A and B agree) | Press to drawn, run B, p50 / p95 ms |
|---|---|---|---|
| `api`: a datagram read in `_process`, re-sent with `Input.parse_input_event`, mapped again in `_unhandled_input` (the game's Steam Input strategy) | unset (stock) | **1** | 24.8 / 34.0 |
| | `joypad` | 1 | 24.9 / 33.6 |
| | `process` | **0** | 8.2 / 17.0 |
| | `all` | **0** | 11.2 / 16.3 |
| `poll`: `Input.is_action_just_pressed` on a raw joypad action in `_process`, re-sent the same way (the game's fallback strategy) | unset (stock) | **2** | 41.3 / 50.5 |
| | `joypad` | 1 | 27.4 / 33.2 |
| | `process` | 1 | 28.3 / 33.8 |
| | `all` | **0** | 10.5 / 17.0 |
| `direct`: Godot's built-in `ui_left` / `ui_right` joypad bindings (a plain Godot game) | unset (stock) | **1** | 28.2 / 33.3 |
| | `joypad` or `all` | **0** | 8.7 / 16.5, 7.3 / 16.8 |

40 of 40 presses answered in every arm; one press in a few arms landed a frame later (a press within
microseconds of the step). At a 120 fps cap (headless) the counts are the same. VERIFIED on the desktop.

What it shows:

1. **Stock Godot 4.5.1 delivers an event parsed in `_process` one iteration late**, and delivers the second,
   nested re-send in the same flush. That is stage 5 and stage 6 as read in the source. The switch's `process`
   part removes exactly that iteration: 16.6 ms at 60 fps.
2. **Stock Godot 4.5.1 on Linux delivers joypad events one iteration late** (SDL is polled after the display
   server's flush). The game does not use that path on the phone today (it reads Steam Input), so `joypad`
   changes nothing there; it matters wherever the game falls back to Godot's joypad, where stock is two
   iterations late and the switch brings it to none. Android's display server has no such ordering: joypad
   events arrive from the Java side and are flushed at the start of the step.
3. With the switch on, `Input`'s polled state still changes at the next step's start for an event delivered by
   the `process` flush (column "state" in the tool's output): the patch moves the event handlers, not the
   polling contract.
4. `--render-thread separate`: the iteration counts are the same; this scene cannot time its draw there (the
   post-draw signal is delivered on the next message-queue flush), so no number is claimed.
5. `DROIDDECK_NATIVE_INPUT_FLUSH=count` logged `input: 35 events parsed in the process step in 10.0 s`, matching
   the presses and releases sent.

Not reproduced here: Steam Input itself, gamescope, the phone's present path. The desktop has no Xvfb; the
headless-compositor route is in `run.sh`'s header.

## 4. Fixes on the current path

| Fix | What | Expected | Risk | Verify |
|---|---|---|---|---|
| **`input-same-frame`** (built here) | Engine patch `tools/native-engine/patches/input_same_frame.py`, read at start from `DROIDDECK_EXP_INPUT_SAME_FRAME=1` (the experiment) or `DROIDDECK_NATIVE_INPUT_FLUSH=all\|process\|joypad\|count`. "process": after the process step and its deferred calls, flush the event buffer and run deferred calls again, before the draw. "joypad": flush right after SDL's poll. Unset: stock behaviour | **−1 frame: 16.7 ms at 60, 11.7 at the 120 cap.** Bridge fight: `toChangedFrame` 64 → 47, `toScreen` 89 → 72, `framesToChange` 4 → 3 | Low. The handlers run after this frame's process step instead of before the next one's; nothing else runs between those two points except the draw and the cap's sleep. `is_action_just_pressed` answers as before because the events are stamped with the next process frame. Events from the X server are not touched | Lab request, arms A and C: pad arm with the switch off and on; `native-engine.log` has `native_compat: input events delivered in their own frame (process and joypad)` and, every 10 s with presses, `native_compat: input: N events parsed in the process step …` |
| `count` mode (built here) | `DROIDDECK_NATIVE_INPUT_FLUSH=count` changes nothing and reports how many events the game parsed inside its process step | evidence only | none | Arm B: the count is non-zero while the pad is used and zero while only the keyboard or touch is |
| Frame cap 120 | The game's own setting; already measured (75 ms) | −5 ms from stage 4, −5 ms from stage 5 (none of it once the patch is on), and shorter W | Heat and battery (`mali-10a-fight-1.md` section 6) | Arm E |
| No forced composite on the bridge | Session: stop forcing `gamescope_composite_force` once the Steam UI flicker has a cause (`own-overhead-1.md` section 5) | −8 ms | Steam UI flicker | The present track's; `framesToChange` falls to the PanVK value |
| The unlocated 15 to 20 ms | First find it: arms A (`key:` against `pad:`) and D (Steam Input off for the game, where the game falls back to Godot's joypad). If it is Steam Input, the engine-side way around it is a pad the game reads without Steam: only in Lanner Direct (section 6) is that free of side effects, because turning Steam Input off also changes the glyphs and the Steam button's behaviour | up to −15 to −20 ms | Unknown until located | Arms A and D |
| Late latch / frame start aligned to vsync | The cap's sleep already sits before the input flush, so the sample-to-present time is W. Aligning the game's frame start to gamescope's vblank would remove stage 10's 4 ms average and nothing else; three clocks would have to agree (game, gamescope, Lanner) | −4 ms | Pacing code in three places | Not built; Direct has one clock (section 6) |
| Swapchain depth, present mode | Already minimal for the game (3 images, nothing queued at 60 fps into a 120 Hz latch). Stage 13's 20 to 27 ms is Android's queue behind Lanner's FIFO swapchain with present time "now" | none found on the game side | | `vk-count`'s swapchain line |
| `godot-render-thread` | Adds a hand-over between the process step and the present | none or negative | | not proposed |

Expected totals at the 60 cap on the bridge (p50, `toScreen`): 89 now → **72** with `input-same-frame` → 64
without the forced composite → 45 to 50 if the unlocated part is removable. At the 120 cap: 75 → **63** → 55 →
35 to 40.

## 5. How a patched engine is built and chosen

- `native-engine-build.yml` applies every script in `tools/native-engine/patches/` to Godot 4.5.1-stable and
  builds the arm64 mono template; this branch adds `input_same_frame.py` to that list. The patch is inert unless
  the environment asks, so an engine built with it **is** the default engine with one more switch: nothing has
  to be replaced or selected at install time.
- A run of that workflow on `direct/input` without `publish` builds the component as an artifact and runs the
  startup gate; with `publish` it becomes `native-engine-N`, which the next app build embeds
  (`resolve_component.py` takes the highest gated N). Publishing is the owner's or the lab's step, not done here.
- The app's experiment `input-same-frame` (Settings > Advanced > Experiments) reaches the engine as
  `DROIDDECK_EXP_INPUT_SAME_FRAME=1` through `droiddeck-game-env`; it is a start-time variable, so the wrapper's
  prestart check starts a fresh engine when it changes. With an engine that lacks the patch the switch does
  nothing and the log line is absent.

## 6. Lanner Direct: the input design

**Path.** Touch on the on-screen pad or a real controller → Android input dispatch with the event's own time →
Lanner's pad logic (the same `PadBridge` mapping as today, so the pad behaves the same) → **a JNI call into the
engine**, on the thread the event arrived on → `Input::joy_button` / `joy_axis` (thread-safe; buffered) → flushed
by `DisplayServerAndroid::process_events` at the start of the engine's next step → the game's
`GodotControllerInputStrategy` in `_Process` → `ParseInputEvent` → **`input_same_frame`'s process flush** →
focus change → draw → present → SurfaceFlinger → panel.

**Why the fallback strategy.** In Direct the pad is not a Steam device: Lanner does not feed the fake Deck, the
real Steam client behind D3's proxy reports no connected controller, and the game hands over to Godot's joypad
by itself (section 2, item 2). Nothing is faked. It also saves the per-frame Steam Input calls (one `RunFrame`
and one call per action, about thirty synchronous round trips a frame through the proxy).

**Budget at 60 fps on the 120 Hz panel (p50).**

| Stage | ms | Basis |
|---|---|---|
| Wait for the engine's next step | 8.3 (T/2) | stage 4 |
| Dispatch and JNI | under 1 | unbuffered dispatch, no ring, no poll |
| Event buffer | 0 with the patch (16.7 without) | section 3 |
| Frame work to `vkQueuePresentKHR` | 6 to 8 | the bridge and PanVK figures; expected lower on the phone's driver without the bridge |
| Present to panel | 20 to 27 unaligned; about 12 to 17 aligned to the frame timeline | stage 13 measured on this phone for a FIFO swapchain presenting "now" |
| **Total** | **about 38 (35 to 44); about 30 aligned** | |

At 120 fps: 4 + 1 + 6 + 21 = about 31 ms. **Without the patch the 60 fps figure is 55 ms: the patch is required
for the 50 ms target.**

**Rules.**

1. **Deliver on arrival.** `requestUnbufferedDispatch` for touch and joystick sources on the Direct activity's
   view (as `SessionActivity` does today); no Handler hop, no ring, no polling thread between the event and the
   JNI call.
2. **Carry the hardware timestamp.** Godot's events have no time field, so the JNI entry also records
   `(eventTimeNanos, arrival time)`; the engine logs, per 10 s, the age of pad events at the flush that
   delivered them and at that frame's present call, and with display timing the age at the panel. That is the
   press-to-screen probe for Direct, where Lanner's compositor no longer sees the game's frames.
3. **Sample at step start, as late as the frame allows.** The step order is already flush → process → flush
   again (patch) → draw → present → sleep. Keep Godot's own cap for the sleep; do not let a pacer block inside
   the present and then start the next step at once, because that samples a whole period before the frame is
   shown.
4. **Pacing.** Godot's Android default is Swappy in `auto_fps_auto_pipeline` mode. Swappy's pipeline mode holds
   each frame for one swap interval (16.7 ms at 60) and its automatic interval can drop the game to 30. For
   Direct: frame pacing off or pipeline off with a fixed interval, set from our side (an `override.cfg` beside
   the pack or an engine switch; not the game's files). Second step, worth about 8 ms: phase-lock the step start
   to the frame timeline (`AChoreographer` vsync and deadline times handed to the engine's frame delay) so the
   present lands just before SurfaceFlinger's latch instead of at a random phase.
5. **Swapchain.** FIFO, the surface's minimum image count plus one, and never more than one frame queued: the
   cap must be at or below the refresh rate so the queue stays empty; each queued image is 8.3 ms.
6. **Touch.** The game takes mouse and touch itself; Android touch goes to the engine as screen touch with
   mouse emulation, is flushed at step start and needs no re-send, so it is one frame faster than the pad even
   without the patch. `DirectTouchHold`'s hold-back of a press belongs to Steam's UI, not to the game's surface.
7. **Focus.** The game ignores the pad while its window is not focused or the platform overlay is open: the
   Android display server must report focus while the activity is resumed, and the proxy must report the
   overlay closed.

The hooks D1 and D3 are asked for are in `docs/direct/interfaces.md`, section "Input (D4)".

## 7. Not done

- Nothing was run on the phone. Every expected saving is a prediction for the lab request.
- The unlocated 15 to 20 ms is not located.
- The game was not started on the desktop; its behaviour is from its code and from the phone's rows.
- A .NET decompiler could not be installed here (the install command was refused); the game's code was read with
  a call-level metadata reader instead, so statements about it are about which methods call which, not about
  branch conditions.
- No arm64 engine was built locally; the patch is applied and compiled for x86-64 here and for arm64 by CI.
