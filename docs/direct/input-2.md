# The pad with Steam present: why it was dead in lab 7, what Direct does about it, and a latency probe for Direct (input-2)

Lab run 7 (`docs/research/direct-lab-7.md` on `test/lab-7`): with Steam initialised, Lanner's on-screen pad does nothing at the
game's main menu and in fights, although the host logs `DirectPad: on-screen pad connected as joypad 15` and the same pad
worked at the "Steam Error!" dialog in lab 5. Touch works. Branch `direct/pad-steam` (from `direct/lab7`); bench side on
`test/lab-8-prep` (from `test/lab-7`). No phone, no adb, no Steam client was used.

Marks: **VERIFIED** = read in the game's decompiled code (ILSpy output of the owner's installed v0.114.0, kept under
`~/projects/droiddeck/output/direct/mono-init/src`, never in the repository; method names only here), in a lab-7 log, in
Godot 4.5.1's source, or produced by a run named here. **INFERRED** = reasoned from those.

## 1. Short version

- **The lab's inferred cause is wrong.** The game did not read the controller through Steam Input in lab 7: in 139 s it made
  **no** `ISteamInput::RunFrame`, **no** `GetDigitalActionData`, **no** `GetAnalogActionData` call (VERIFIED, census). It was
  not reading any controller at all.
- **Cause.** Every controller and hotkey path of the game is gated by `NGame.IsGameFocusedWindow()` = "the platform overlay
  is not open **and** the window is focused" (VERIFIED). The overlay half is a flag the game sets from Steam's
  `GameOverlayActivated_t` callback. The census shows the game's per-frame controller step stopped within a second of its
  start and never ran again (VERIFIED), and on Android the "window is focused" half is a constant `true` (VERIFIED), so
  the flag must have been set: **Steam told the game "your overlay is open"** (INFERRED: the callback itself was not logged
  in lab 7; the proxy and the shim log it now). Steam says so because the process it tracks as the game is the proxy,
  which has no window; Steam's own interface is what is in front in the container session.
- **Reproduced off-phone with the game's own code** (section 4): in the Direct desktop engine on Mono 9.0.23, with the shim,
  the proxy and the test double, one `GameOverlayActivated_t {active}` makes joypad 15 dead exactly as on the phone (no
  `CONTROLLER DETECTED`, no action events, the Steam Input census stops at one call each); with the callback not handed
  to the game the same press gives the game's own `CONTROLLER DETECTED` line and its `ui_left` action.
- **Fix, on by default:** the shim does not hand `GameOverlayActivated_t` to the game (`LANNER_STEAM_OVERLAY_NOTICES=drop`;
  `pass` gives lab 7's behaviour back for an A/B). It extends the decision steam-3 already took ("the overlay cannot exist
  in this process"); steam-3's sentence "`GameOverlayActivated_t` cannot arrive" was the wrong half of it.
- **With the gate open the game reads Lanner's pad through the engine by itself**, as input-1 designed (D4's S1), **provided
  Steam lists no Steam Input controller.** Lab 7's two `GetConnectedControllers` calls both returned none (VERIFIED), but
  both were in the first second. If Steam later lists the container's virtual controller, the game polls it about 42 times
  a frame through the socket and stops flattening sticks and triggers; buttons and the d-pad still work (section 4, run
  `listed`). For that case there is a second switch, **off by default**: `LANNER_STEAM_INPUT=none` (the shim answers
  `GetConnectedControllers` with 0).
- **Recommended now:** the engine joypad path (option C in the task's list, in its mildest form: nothing about Steam Input is
  answered locally unless lab 8 shows it is needed). **Later:** stay there; real Steam Input end to end (option A) is not
  worth building (section 5).
- **Latency probe for Direct:** a `direct-latency` agent method (press through `DirectPad`, watch the game's own surface) and
  `tools/bench/direct_latency.py` on `test/lab-8-prep`, which joins it with SurfaceFlinger's present times (section 7).
- **Also found:** D4's same-frame input patch (`input_same_frame.py`) is not in the Direct engine the lab ran: the file is
  only on `direct/input`, `apply_patches.sh` applies it "when present", and lab 7's engine log has no
  `native_compat: input events delivered in their own frame` line (VERIFIED). Buttons and the d-pad do not need it on this
  path; sticks and triggers lose one frame without it (section 6).

## 2. How the game decides (VERIFIED in the decompiled code unless marked)

1. `NInputManager._Ready` calls `NControllerManager.Init`, which always creates a `SteamControllerInputStrategy`; that class
   holds a `GodotControllerInputStrategy` as its fallback. There is no other strategy and no setting that picks one.
2. `SteamControllerInputStrategy.Init`: if Steam is initialised, `SteamInput.Init(false)` (the result is ignored), then
   `UpdateControllerConnections`, then `GetAnalogActionHandle("Joystick")`. `SetInputActionManifestFilePath` is called only
   under `OS.HasFeature("editor")`, which is why no census has it. Then the fallback's `Init`.
3. `UpdateControllerConnections`: `GetConnectedControllers` into 16 handles; `UpdateActiveControllerHandle`;
   `GetActionSetHandle("Controls")`; `ActivateActionSet`. With **zero** handles the active controller is cleared and the
   glyph set defaults to the Steam Deck one. With one or more, `GetInputTypeForHandle` is called for the active one.
4. `NControllerManager._Process` (once per rendered frame): `if (NGame.IsGameFocusedWindow()) strategy.ProcessInput()`.
5. `SteamControllerInputStrategy.ProcessInput`: Steam not initialised → fallback. Otherwise, **once a second**,
   `UpdateControllerConnections`. Then: no active Steam controller → `fallback.ProcessInput()`; else `RunFrame`, every
   digital action (19 in the action map, read once to find the active controller and once to act: about 2 x 19), the
   joystick action, and `Input.ParseInputEvent` for each change.
6. The fallback, `GodotControllerInputStrategy.ProcessInput`, only flattens analog inputs: it asks
   `Input.IsActionJustPressed` for the raw stick and trigger actions and re-sends them as `controller_*` actions. Buttons
   and the d-pad need nothing from it: the project's input map binds `controller_*` actions to joypad buttons of **any
   device** (device -1 in `project.binary`), so Godot's own joypad events already are those actions.
7. `NControllerManager._Input` (switch to controller mode, log `CONTROLLER DETECTED: <name>`) and
   `NInputManager._UnhandledInput` (turn a `controller_*` action into the game's action with a second
   `ParseInputEvent`) both begin with the same test: `NGame.IsGameFocusedWindow()`. So does `NHotkeyManager`.
8. `NGame.IsGameFocusedWindow()` = `!PlatformUtil.IsPlatformOverlayOpen() && DisplayServer.WindowIsFocused()`. With Steam
   initialised the first is `SteamPlatformUtilStrategy`'s flag, written only by its `Callback<GameOverlayActivated_t>`
   (`m_bActive == 1`); without Steam it is the null strategy's constant false.
9. **Godot's joypad handling is never switched off.** With Steam Input active the game simply does not run the fallback's
   analog flattening; joypad button events still reach `_Input` and `_UnhandledInput`.
10. Glyphs: with no active Steam controller, `GetHotkeyIcon` uses the fallback's set, chosen from the **name of joypad 0**
    (`Input.GetJoyName(0)`: "Xbox 360", "XInput", "PS4", ...; anything else, including no joypad 0, the Steam Deck set).
    Lanner's pad is joypad 15, so the game shows the Steam Deck glyphs (A/B/X/Y in the same places as the on-screen pad's
    letters). input-1's I3 ("the name contains Xbox 360") only takes effect on joypad 0: `DROIDDECK_DIRECT_PAD_DEVICE=0`.
11. `ShouldAllowControllerRebinding` is false whenever Steam is initialised, fallback or not.

Engine side (VERIFIED, Godot 4.5.1-stable, `platform/android/display_server_android.cpp`):
`DisplayServerAndroid::window_is_focused` is `return true;`. No Direct or native-engine patch touches it.

## 3. Lab 7's census against that code

`~/projects/droiddeck/output/lab7/logs/C3-copy.proxy.log`, the first start that reached the menu, 139 s from proxy start
to quit, about 120 s of it at the menu (VERIFIED):

| call | count | what the code predicts if the per-frame step runs | reading |
|---|---|---|---|
| `ISteamInput_Init` | 1 | 1 | `Init` ran once |
| `GetConnectedControllers` | **2** | **1 + one per second: about 120** | the step ran inside one second, then never |
| `GetActionSetHandle`, `ActivateActionSet` | 2, 2 | the same as above | same |
| `GetAnalogActionHandle` | 1 | 1 | |
| `GetInputTypeForHandle` | **0** | one per call that returned a controller | both `GetConnectedControllers` calls returned **zero controllers** |
| `RunFrame`, `GetDigitalActionData`, `GetAnalogActionData`, `GetDigitalActionHandle` | **0** | thousands if Steam Input were the input path | Steam Input was never polled |
| `SetInputActionManifestFilePath`, glyph calls | 0 | 0 outside the editor / without an active Steam controller | as the code says |
| `IsSteamRunning` (cached 250 ms in the shim) | 485 | up to 4 a second | the game's frame loop and callback pump ran the whole time |

- The shim caches none of the `ISteamInput` calls (VERIFIED, `annotations.CACHED`), so the proxy's counts are the game's.
- So `ProcessInput` ran for under a second after `Init` and not again, while frames kept coming. The only condition in
  front of it is `IsGameFocusedWindow()`; its window half cannot be false on Android. **The overlay flag was true from the
  first second on** (deduced from VERIFIED parts; the callback delivery itself is INFERRED, because lab 7 logged no
  callbacks). The alternative that would fit the census equally is that `NControllerManager._Process` stopped being called;
  nothing in the code does that, and section 4 reproduces the census without it.
- The same gate explains the rest of the lab's observations: touch works (mouse events go to the controls, not through
  these three methods); the pad worked at lab 5's "Steam Error!" dialog (no Steam: the null strategy's flag is false); in
  lab 6 the pad's A did not press Quit on the "Fatal Error!" dialog (Steam was initialised there).
- Why Steam sends it (INFERRED): in the container session Steam runs in its Big Picture / gamescope mode, where "the overlay"
  is Steam's own interface and `GameOverlayActivated_t` reports whether that interface, not the game, has the focus. The
  process Steam tracks as the game is `lanner-steam-proxy`, which never opens a window. steam-3 already saw the other half:
  through the proxy `IsOverlayEnabled` answered true.

## 4. Off-phone proof: the game's own controller code in the Direct desktop engine

`tools/direct/steam/tests/pad_engine.sh` (local only: needs the owner's installed game) with the test-only startup hook
`tools/direct/steam/tests/managed/padprobe/` (ours, no game code, never packaged). Engine: the Direct desktop build
(`output/direct/engine/out/linux-x86_64/godot`, headless), runtime **Mono 9.0.23** (the kit mono-init built), game v0.114.0
Linux depot read in place, sandboxed without network, real `~/.steam` and saves hidden.

1. The game starts with the shim in its launch folder and **no proxy**: its own Steam init fails three times, it shows its
   own Steam dialog (`Cannot initialize Steam Input because Steamworks is not initialized. Falling back to standard input.`).
2. The script starts `lanner-steam-proxy` with the **test double** as "the library" (never Valve's, never a Steam client),
   scripted to answer `IsSteamRunning` 1 and `GetConnectedControllers` N, and to post one `GameOverlayActivated_t
   {active 1, app 2868840}` at the first callback frame.
3. The hook calls, on the engine's main thread, the game's own `SteamInitializer.InitializeInternal` (so `SteamAPI.InitEx`
   goes shim → socket → proxy), starts the game's own callback loop, and calls the game's own `NControllerManager.Init`.
   From then on the game's `_Process`, `_Input` and `_UnhandledInput` run every frame, unmodified.
4. It sends joypad **15** events with `Input.ParseInputEvent`: d-pad left twice, then the left stick. That is the function
   Godot's joypad entry points (`Input::joy_button` / `joy_axis`, which `GodotLib.joybutton` calls on Android) end in.
5. It logs every event the game's window receives, and the script prints the proxy's census.

Results (VERIFIED, 2026-11-30, `output/direct/pad-steam/engine/run4.txt`; about 870 frames in 6 s each):

| run | double: overlay notice / controllers | shim switches | the game's overlay flag, `IsGameFocusedWindow` | d-pad press | stick | census after about 7 s |
|---|---|---|---|---|---|---|
| `lab7` | posted / 0 | `LANNER_STEAM_OVERLAY_NOTICES=pass` | **True, False** | **nothing**: no `CONTROLLER DETECTED`, 0 action events, input type stays MouseAndKeyboard | 0 action events | `GetConnectedControllers` **1**, `GetActionSetHandle` 1, `ActivateActionSet` 1, `Init` 1, no `RunFrame`: lab 7's shape |
| `fix` | posted / 0 | defaults (drop) | False, True | the game logs **`CONTROLLER DETECTED: NONE`**; second press: the game's action **`ui_left` pressed / released** | `controller_d_pad_left`, `controller_l_stick_left`, `ui_left` pressed and released (6 events) | `GetConnectedControllers` 8 (one a second), no `RunFrame` |
| `listed` | posted / **1** | defaults | False, True | detected (as controller `367442240`: the double's random data), actions arrive | **0 action events** | `RunFrame` 948, `GetDigitalActionData` 36 157, `GetAnalogActionData` 948, `GetInputTypeForHandle` 958: **41 round trips a frame** |
| `none` | posted / 1 | `LANNER_STEAM_INPUT=none` | False, True | as `fix` | as `fix` (6 events) | `GetConnectedControllers` **0** (answered in the shim), no `RunFrame` |

In every run the shim logs what Steam sent: `Steam sent GameOverlayActivated_t: active 1, user initiated 0, app 2868840 ...:
not passed to the game ...` (or `passed to the game`), and the proxy's census has `1 of callback 331`.

The game spends the first pad press on switching to controller mode (it marks that event handled): lab 5's "the first press
only reveals the focus glyph" is the game's own rule.

**What this proves:** the game's real controller code, on the phone's Mono version, through the real shim, socket and
proxy: (a) one `GameOverlayActivated_t {active}` produces lab 7's symptom and lab 7's census shape; (b) with the shim's
default the same press reaches the game's handler and comes back as the game's own action, for buttons and for sticks;
(c) with a Steam Input controller listed the game polls it every frame and the stick path is dead; (d) the second switch
restores the engine path without a single per-frame call.

**What it does not prove:** that the phone's Steam sends that callback (INFERRED, section 3); whether the phone's Steam lists
a controller once the game polls for longer than a second; Android's joypad entry (`GodotLib.joybutton` → the event) and
the arm64 build; the real main menu and a fight (the game sits at its Steam dialog here; the gate and the three methods are
the same code, but screens can add their own conditions); anything about time. The double's random answers make run
`listed` noisy (random "presses"); its call counts and its dead stick are what it is cited for.

Suite tests on every push (`tools/direct/steam/tests/test_main.cpp`, 66 checks, 6 new): the callback is dropped on both
delivery paths with its neighbours intact and in order; `pass` delivers it byte for byte; the proxy's census counts every
notice; `GetConnectedControllers` is Steam's answer by default and a local 0 with `none` (50 calls, no round trip, the
caller's array untouched) while `GetActionSetHandle` and `RunFrame` still go to Steam.

## 5. The options

Latency reference: input-1's budget for Direct's engine path is about 38 ms at 60 fps (T/2 wait + under 1 ms + frame work +
21 ms to the panel), about 31 ms at 120; the container path measured 81 to 91 ms. Nothing here is measured on the phone.

| | what | rules | cost and latency | verdict |
|---|---|---|---|---|
| **A** real Steam Input end to end | Lanner writes the pad into the container's virtual controller while Direct runs; Steam delivers actions; the game polls them through the proxy | honest (the user's Steam Input bindings and Steam glyphs stay) | **It does not work as stated** (INFERRED): Steam believes its own interface is in front (that is what the overlay notice says), so it gives the controller to its interface, not to the game's action set: the pad would steer Steam's UI behind the game. A needs the proxy to own a focused window in the container session first (a window, a composite, GPU work Direct exists to avoid). Then per frame: 41 to 42 synchronous round trips (VERIFIED count; about 8 us each on this desktop in the `steam-roundtrip` bench, so 0.3 ms; about 1 ms on the phone INFERRED) on the game's main thread, batchable to one with a snapshot at `RunFrame` (not built). Latency: the container path's input chain again (ring → 1 kHz report → Steam Input, where input-1 suspects 15 to 20 ms → poll), plus one frame because the game re-sends polled presses from `_Process` (55 ms by input-1's table before Steam Input's share): **over the 50 ms target** | not now; not later unless the owner wants Steam-side rebinding for Direct enough to pay for it |
| **B** answer Steam Input in the shim from the Android pad | the shim would implement `RunFrame`, action handles, digital and analog data, origins, glyphs | see below | 0 round trips, but a private re-implementation of Steam's action layer that has to match the game's action map by name and gains nothing: the game already has a complete non-Steam path, and B would still pay the `_Process` frame | **no** |
| **C** the game's own engine path | the game's fallback reads Godot's joypad; Lanner's pad is joypad 15 | see below | 0 round trips a frame (two a second for `GetConnectedControllers` and the action set); input-1's 38 ms budget; buttons and d-pad in the frame that reads them | **now and later** |
| **D** make the notice untrue at its source | the proxy maps a window in the container session so that Steam sees the game focused and sends `active 0` itself | the most literal answer: nothing dropped | a window and a composite in the container; needed for A anyway | later, only together with A |

### Is C honest? Both ways, for the lead

What is implemented has two parts, and they are not equally weighty.

**Part 1, on by default: `GameOverlayActivated_t` is not handed to the game.**

- *For:* it is a statement about a capability of the calling process, the class steam-3 decided the shim may answer: the
  Steam overlay hooks a process's renderer, the game's renderer is an Android process nothing can hook, and the shim
  already answers `IsOverlayEnabled` false for that reason. The notice is about the proxy (no window) and is untrue of what
  the player sees: the game is in front; Steam's interface is a small picture-in-picture window or hidden. It carries no
  account data: no ownership, licence, ticket, stats, achievement, cloud or presence. Nothing is sent to Steam in its
  place; Steam's state is untouched. The game uses the flag for one thing (the input gate, section 2 item 8).
- *Against:* it is the first **callback** the shim withholds; until now it only answered calls. Steam did say it, and a
  reader of "nothing faked on the Steam side" may hold that the shim should pass on everything Steam says. If the player
  really is in Steam's interface (taps the picture-in-picture window), the game is not told by Steam; Android pauses the
  activity in that case, which is the honest signal for this process.
- *If the lead says no:* set the default to `pass`; the pad stays dead with Steam until D exists.

**Part 2, off by default: `LANNER_STEAM_INPUT=none`, `GetConnectedControllers` answers 0 in the shim.**

- *For:* it is true that no Steam Input controller exists in the Android process, and the only device the container's
  Steam can ever list is Lanner's own virtual one (every physical pad reaches Steam through `PadBridge` and that device),
  which nothing feeds while Direct runs: listing it would hand the game a dead device. No account data.
- *Against:* unlike part 1 this replaces an answer about **Steam's own state** ("which controllers do you have") with ours,
  which is exactly what steam-3 said the shim does not do (`IsSteamInBigPictureMode` is still asked). It also removes
  Steam's input layer for the game: bindings made in Steam do not apply, Steam's glyph files are never asked for.
  A cleaner way to the same end, if it is ever needed for good, is to make it true: have Lanner unplug its virtual
  controller from the container's Steam while a Direct game runs (not built; it touches the session's Steam UI navigation).
- *Why it is off:* lab 7's two answers from the real Steam were "none". If that holds for a whole session, nothing needs
  answering locally and C is free of any Steam Input substitution.

**What the player loses with C either way** (VERIFIED from the code): rebinding in Steam Input has no effect on a Direct
game; the game's own controller rebinding screen is unavailable while Steam is initialised (item 11); glyphs are the game's
Steam Deck set, not Steam's glyph files (the game asks Steam for glyph files only for origins it has no icon for). Lanner's
own input profiles (`Sts2Pad`, the layout editor) keep working and are where remapping lives. On the container path the
player sees the same Steam Deck glyphs today.

`ISteamInput.Init` failing would change nothing: the game ignores its result and asks `GetConnectedControllers` anyway.

## 6. What is implemented (branch `direct/pad-steam`)

| piece | where | default | A/B |
|---|---|---|---|
| overlay notice not handed to the game; every notice logged with its fields | shim: `src/shim_core.cpp` (`drop_callback`), `annotations.DROPPED_CALLBACKS` | **drop** | `LANNER_STEAM_OVERLAY_NOTICES=pass` in `direct_env` |
| `GetConnectedControllers` answered 0 in the game process | shim: `annotations.SWITCHED_LOCAL`, generated | **off** (`steam`) | `LANNER_STEAM_INPUT=none` |
| callback census | proxy (`LANNER_STEAM_CENSUS=1`): `census: first callback 331 (GameOverlayActivated_t, active N)`, `census: N of callback ID` at exit | with the census | |
| the pad's joypad number | host: `DROIDDECK_DIRECT_PAD_DEVICE=0..15` | 15 | `0` for the Xbox 360 glyph set |
| scripted answers in the test double | `tests/mock.h` (`LANNER_MOCK_ANSWERS`), test only | | |
| press-to-screen probe | host: `DirectPadProbe` (tested), `DirectPadProbeRunner`, `DirectPad.probe`, agent method `direct-latency` | idle until asked; needs Debugging tools | section 7 |

The wire protocol is unchanged (`c0d71612b84539c7`): a new shim works with lab 7's proxy and the other way round. For the
callback census the proxy has to be the new one. The shim logs one line at the first init:
`lanner-steam: Steam Input: as Steam answers; Steam overlay notices: not passed to the game`.

**Same-frame input (not changed here, needs an engine build):** `tools/native-engine/patches/input_same_frame.py` is not on
`direct/lab7`, so the Direct engine has no `process` flush although the host sets `DROIDDECK_NATIVE_INPUT_FLUSH=process`.
On the engine path this costs nothing for buttons and the d-pad (their events arrive in the flush at the start of the
step, and the game's re-send inside `_UnhandledInput` is delivered in the same flush: input-1 stage 6) and one frame for
sticks and triggers (re-sent from `_Process`). Merging `direct/input`'s patch into the Direct engine removes that frame.

## 7. Latency probe for Direct

Lab 7 could not measure press-to-screen: `droiddeckctl latency` presses the container session's pad and follows frames in
Lanner's compositor, and a Direct game has neither.

- **Host hook** (this branch). Agent method `direct-latency` (`AgentDirectLatency`, main process, behind Debugging tools like
  `latency`) sends an in-app broadcast to the `:direct` process (`setPackage`, not-exported receiver) and waits for the
  answer file under `<files>/direct/probe/`. There `DirectPadProbeRunner`, per press: copies the watched region of the
  game's `SurfaceView` (`PixelCopy`, at most 64 px a side, so the on-screen pad is not in the picture) four times to learn
  the noise; takes `System.nanoTime()`; calls `DirectPad.probe`, which fires the same timing hook and the same
  `GodotLib.joybutton` / `joyhat` as a real pad change; logs `DirectProbe: press id=... n=... input=pad:down t=<ns>`; copies
  until the region differs from the still picture by more than three times the noise; logs
  `DirectProbe: result ... change=<us> ...`. Request: `{"inputs":["pad:down","pad:up"],"region":[x,y,w,h],"count":10,
  "gapMs":400,"holdMs":60,"watchMs":1600}`. Row: `eventNs`, `injectUs`, `lastSameUs`, `changeUs`, `samples`, `noise`, `delta`,
  `status` (`ok`, `no-change`, `unreadable`, `pad-not-connected`).
- **Bench side** (`test/lab-8-prep`): `tools/bench/direct_latency.py` samples `dumpsys SurfaceFlinger --latency <game layer>`
  while the presses run and takes, per press, the actual present time of the first frame that became ready between
  `lastSameUs` and `changeUs`: same clock, so `toScreen` ends at the panel. `direct_fight.py --with-latency N` runs it at the
  menu and at each fight's start and records the pad evidence of section 8 per fight. `docs/bench/README.md` ("Direct") on
  that branch has the method and its limits.
- **What it measures and what not** (INFERRED until a phone run): the press starts at the engine call, so touch dispatch and
  `PadBridge` (under 1 ms by input-1) are not in it; the changed frame is known to one copy interval (a few ms) and the
  panel time to one display tick; a region that animates by itself gives `no-change` or false changes (the row carries
  `noise` and `delta`). Not run on a phone; `PixelCopy` of the engine's Vulkan `SurfaceView` is expected to work (it reads
  the last queued buffer) but that is the first thing to check.

## 8. What lab 8 must check

Staging: the new bionic shim (artifact `direct-steam-x86_64`, `android-arm64/libsteam_api.so`) and, for the callback census,
the new proxy (artifact `direct-steam-arm64`); the APK from this branch for the probe and the pad-device switch. On the copy
of the save tree, proxy with `--env LANNER_STEAM_CENSUS=1`, on-screen pad on.

| # | check | expected | if not |
|---|---|---|---|
| 1 | logcat `lanner-steam: Steam sent GameOverlayActivated_t: active 1 ...: not passed to the game`; proxy log `census: first callback 331 (GameOverlayActivated_t, active 1)` | present within seconds of the game's Steam init: **this is the INFERRED step** | no such line and the pad still dead: the cause is elsewhere; send `godot.log`, the census and `logcat -s lanner-steam DirectPad godot` |
| 2 | the pad at the main menu: flick the swipe pad twice, press A | `godot.log`: `CONTROLLER DETECTED: NONE`; the focus moves; A activates | |
| 3 | census at quit: `GetConnectedControllers` | about one per second of session; **`RunFrame` absent** | `RunFrame` in the thousands: Steam lists a controller → check 4 |
| 4 | only if 3 failed: `direct_env` `LANNER_STEAM_INPUT=none` | `lanner-steam: SteamAPI_ISteamInput_GetConnectedControllers is answered in this process`; census without `RunFrame`; sticks navigate | |
| 5 | A/B: `LANNER_STEAM_OVERLAY_NOTICES=pass` | lab 7 again: pad dead, `GetConnectedControllers` 2 | pad alive with `pass`: the notice is not the cause |
| 6 | a fight with the pad (select a card with the swipe pad, A, target, A; End Turn) | playable | |
| 7 | does Steam's own interface (the picture-in-picture window) react to the on-screen pad while Direct is in front? | no (the session's ring is not written by the `:direct` process) | |
| 8 | glyphs | Steam Deck set; with `DROIDDECK_DIRECT_PAD_DEVICE=0` the Xbox 360 set | |
| 9 | `tools/bench/direct_latency.py --region 0.36,0.655,0.13,0.09 --input pad:down --input pad:up --count 50` at the menu, then `direct_fight.py --with-latency 50` | rows `ok`; `toScreen` p50 against the 50 ms target and input-1's 38 ms budget | `unreadable`: PixelCopy cannot read the surface → tell D1 |
| 10 | touch still works with the pad shown; returning from the background, the pad still works | | |

## 9. Build and CI

| | |
|---|---|
| branch | `direct/pad-steam` from `direct/lab7` efa8d5c72; code head 5c4c4db43 (ed180355a plus a test-script change) |
| Direct Steam shim and proxy | run **46457399717**, green on x86_64 and arm64 (the first run, 46456845168, failed in the packing test, which delivers every callback and now asks for the overlay notice to be passed on) |
| Direct engine build | run **46456845179**, green: engine, aar, **host compile against the aar and its unit tests**, desktop proof (the engine itself is unchanged) |
| Build APK | run **46456928343** on ed180355a with `direct_engine_run=46421586268` (lab 7's engine), green; `app-release.apk` sha256 `757b8112...350a85`, versionCode 19 as on the phone |
| bench branch | `test/lab-8-prep` 9d8c33134, Build APK run **46456869960** green (its Python test job runs every `tools/tests/test_*.py`) |
| files for the lab | artifact `direct-steam-x86_64` → `android-arm64/libsteam_api.so` (sha256 `847326b2...5bab56`), artifact `direct-steam-arm64` → `host/lanner-steam-proxy` (`14ca7439...48abbb`), `host/lanner-steam-run` (unchanged, `f5c965ca`); local copies under `~/projects/droiddeck/output/direct/pad-steam/ci/` |

Local runs (this desktop): `tests/run.sh` 66 passed; `packing.sh` and `ifaces.sh` pass; `./gradlew :app:testDebugUnitTest --tests
'com.droiddeck.launcher.direct.*'` with the Direct sources compiled in: 64 tests, 0 failures; `pad_engine.sh` four runs (section 4).

## 10. Not done

- Nothing was run on the phone; section 3's callback is INFERRED until check 1.
- Option A's batching (one round trip per `RunFrame`) and option D's proxy window are not built.
- The same-frame patch was not merged into the Direct engine by this branch; `direct/lab8` has it (docs/direct/lab8-build.md section 1.2).
- `droiddeckctl` has no `direct-latency` subcommand; the bench script calls the agent provider itself.
- The probe was compiled and its pure parts unit tested; the runner (PixelCopy, the broadcast) has not run anywhere.
