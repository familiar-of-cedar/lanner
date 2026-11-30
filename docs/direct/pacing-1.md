# Lanner Direct: frame pacing, one frame target, heat, and a frame log (squad "pacing")

Issue #14. Branch `direct/pacing` (from `direct/lab7`). Off-phone work: no adb, no phone, no Steam on the desktop, no game code or game
files here. Everything about the phone is marked **VERIFIED** (read in a log, a source file or a number I ran) or **INFERRED**
(reasoned from source; the phone run in "The lab arms" settles it). Source references: Godot 4.5.1 (`f62fdbde`, the pinned commit),
AOSP `main` (read 2026-11-30), AOSP games-frame-pacing (Swappy) `master`; line numbers are those of the files as fetched.

## Answer in short

1. **Why the 60 limit paces badly** (VERIFIED from the lab's raw data and the sources; the exact cause of two inputs is INFERRED, see 1.4):
   Godot's `max_fps` limiter is a CPU sleep to an absolute time on its own clock, not tied to the panel's refresh. On a 120 Hz panel a
   producer that runs at an average of exactly two refreshes a frame, with jitter of a few milliseconds and a clock that drifts
   against the panel's, puts each frame's arrival at a changing place relative to the 8.33 ms grid, and the panel shows a frame at the
   first refresh after it is ready. Frames therefore land on 2 refreshes most of the time, and on 1 or 3 whenever the arrival crosses a
   refresh boundary, in compensating pairs (a 3 is usually followed by a 1). Swappy did not help because of how Godot configures it
   (1.3). Nothing about this is the fight: the same pattern is in the frame-ready times of arms 1 and 2 alike.
2. **What I built**: the host decides one frame target (Performance 120 while charging, Battery 60 on the battery); the engine delivers
   it (limiter override, Swappy interval, a Choreographer phase-locked pacer that engages only when the display refreshes faster than
   the target); the display is asked for the same rate with four separately switchable requests; a thermal governor steps 120 down to 60
   before throttling; an engine-side frame log writes the bench's `frames.csv` shape. All behind switches (table below), all logged.
3. **What is not known until the phone run**: whether the display requests make the panel (or SurfaceFlinger's frame-rate override) hold
   60, which of the four requests matters, and whether the phase-locked pacer's margin of "half a refresh plus 2 ms" is right. The lab arms
   are exact commands.

## 1. The uneven 60, with evidence

### 1.1 The limiter (VERIFIED, source)

- `Main::iteration` ends with `OS::add_frame_delay` (`main/main.cpp:4909`). In it (`core/os/os.cpp:684-717`): `dynamic_delay = 1000000 / max_fps`
  (microseconds), `target_ticks += dynamic_delay`, then `delay_usec(target_ticks - now)` if `now < target_ticks`, then
  `target_ticks = MIN(MAX(target_ticks, now - dynamic_delay), now + dynamic_delay)`. It is a sleep to an **absolute time that advances by
  16 667 us a frame**, started after the frame's work and present call. Nothing in it knows when the display refreshes.
- The clock is `CLOCK_MONOTONIC_RAW` (`drivers/unix/os_unix.cpp:122`, "a better clock on Linux", which bionic also defines) and the sleep is
  `nanosleep`: a CPU-side sleep with scheduler wake-up jitter, on a clock that is not the display's. Over seconds the two drift against each
  other, so a frame train at exactly two refreshes slides across the refresh grid.
- The game sets its own limit **after** Godot read `--max-fps`: lab 7's `godot.log` has `Project FPS: 60` from the game's `fps_limit`, and
  `droiddeck-game-env`'s `sts2_settings_cap` says the same (the game applies `Engine.MaxFps` and the vsync mode from `settings.save` in
  `NGame.InitializeGraphicsPreferences`).

### 1.2 The swapchain (VERIFIED, source and logs)

- The game asks for `VSync: Adaptive` (every lab-7 `godot.log`: 8 of 8), which Godot maps to `VK_PRESENT_MODE_FIFO_RELAXED_KHR`
  (`rendering_device_driver_vulkan.cpp:3198-3226`). Android's Vulkan loader offers only `FIFO` and `MAILBOX` (AOSP
  `vulkan/libvulkan/swapchain.cpp`, `GetPhysicalDeviceSurfacePresentModesKHR`, 1242-1292), so every log has
  `The requested V-Sync mode Adaptive is not available. Falling back to V-Sync mode Enabled.`: plain FIFO.
- Three images, frame queue 2 (Godot's defaults, unchanged by the lab). A FIFO swapchain only pushes back on the producer when all
  images are queued. A producer that makes 60 frames a second into a panel that takes up to 120 never fills the queue, so the display is
  **not** what paces the engine: the limiter's sleep is. The panel shows a frame at the first refresh after the frame is ready.

### 1.3 Why 1, 2 and 3 refreshes, and why Swappy did not fix it

Lab 7 raw data (`output/lab7/bench/*/sf-f*.txt`, recomputed here from the present times, ticks of 8.33 ms):

| arm, fight 2 | frames on 1 / 2 / 3 / 4 refreshes | after a 3: the next is a 1 | after a 1: the next is a 3 | mean run of 2s |
|---|---|---|---|---|
| 1 stock, Swappy on, game limit 60 | 20.2 / 63.9 / 13.2 / 1.3 % | 41 % (fight 3: 49 %) | 22 % | 3.6 frames |
| 2 Swappy off + 120 Hz request, limit 60 | 19.8 / 64.2 / 13.4 / 1.2 % | 47 % (fight 3: 44 %) | 24 % | 3.8 frames |
| 2b the same, game limit 120 | 98.5 / 1.0 / 0 / 0 % | n/a | n/a | n/a |

The pairs are the signature: a frame train whose average is exactly two refreshes cannot gain a refresh without losing one, so a long
frame (3) is followed by a short one (1) 41 to 49 % of the time against 13 % by chance, and the 2s come in runs of about four, which is how
a drifting phase behaves. Arm 2b (limit 120, one refresh a frame) has no such freedom and is 98 % one refresh. I reproduced the shape with a
simulation of the same mechanism (`tools/direct/engine/tests/pacing_math_test.cpp`, run by CI): a limiter that sleeps to `target += 16.667 ms`
with 330 ppm of drift against the panel, 4 ms of work with Gaussian jitter, a 2 ms GPU tail, shown at the first refresh after ready:

```
                                     1 tick  2 ticks 3 ticks
free-running sleep, jitter 0.8 ms     5.2%   89.6%    5.2%
free-running sleep, jitter 1.5 ms     9.6%   80.6%    9.7%
free-running sleep, jitter 2.5 ms    14.7%   70.5%   14.7%
free-running sleep, jitter 3.5 ms    18.8%   62.6%   18.4%     (the lab: 20 / 65 / 12, a fight's frames vary more than a menu's)
phase-locked to the refresh grid, margin P/2+2 ms, jitter 0.8 ms:   0 / 100 / 0 %
phase-locked, jitter 1.5 ms:   1.5 / 97.0 / 1.5 %
```

The model is INFERRED to be the mechanism (it has the right shape and no other free parameter than the jitter), the table above is VERIFIED.

**Swappy, why it stayed out of it** (VERIFIED in source; that it explains arm 1 is INFERRED):

- Godot configures Swappy once per swapchain creation (`rendering_device_driver_vulkan.cpp:3291-3319`): `refresh_duration` comes from
  `SwappyVk_initAndGetRefreshCycleDuration`, which is `Display.getRefreshRate()` through Java (`SwappyCommon.cpp:86-110`; Swappy's
  `vkGetRefreshCycleDurationGOOGLE` result is not used for it, `SwappyVkGoogleDisplayTiming.cpp:50`), then **`SwappyVk_setSwapIntervalNS(...,
  refresh_duration)`** and mode 2 (fixed interval, no auto pipeline). So a fresh swapchain's swap interval is the refresh period, whatever the
  game's `Engine.MaxFps` is. `--max-fps`/`Engine.MaxFps` reaches Swappy only through `swap_chain_set_max_fps` (`:3487`), which Godot calls
  from `Engine::set_max_fps` (`core/config/engine.cpp:70`) and once in `Main` (`main.cpp:3312`), and it computes
  `MAX(refresh_duration, 1/max_fps)`: it can slow the interval, never below the period captured at creation.
- Lab 7's `godot.log` shows the game applying its display settings (`Applying display settings...`, `VSync: Adaptive`, the fallback warning
  at `swap_chain_resize`) and **two more** `Swappy reports a refresh period` lines (three swapchains per launch, in all 4 logs). Each creation
  sets the interval back to the refresh period. If the game's `Engine.MaxFps = 60` came before those (INFERRED order: the log shows `Project
  FPS: 60` only afterwards, but the setting itself is not logged), Swappy ran at an interval of one refresh, i.e. no pacing at all, and arm 1 =
  arm 2, which is what the data says.
- Why it "stays at 60 when 120 is asked" (lab 5): at creation `Display.getRefreshRate()` returns the app's **render rate**, not the panel's
  (`DisplayInfo.getRefreshRate()` returns `refreshRateOverride` when there is one, AOSP `DisplayInfo.java:730`; SurfaceFlinger's per-app
  override, `Scheduler::getVsyncPeriod(uid)`, multiplies the period). An app that has not voted is shown 60 on this panel (lab 5: "renderFrameRate
  60.0"), so Swappy's refresh and interval were 16.667 ms, and Swappy then votes that itself:
  `ANativeWindow_setFrameRate(1/swapDuration, ANATIVEWINDOW_FRAME_RATE_COMPATIBILITY_DEFAULT)` (`SwappyCommon.cpp:822-835`) on the same
  surface as the host's own `Surface.setFrameRate(120)`, so the later call wins. The interval, the Swappy vote and the render rate all say 60;
  nothing is "accidental", it is a fixed point.

### 1.4 What is INFERRED here

The cause of arm 1's 8.333 ms refresh in lab 7 (16.667 in lab 5) is not established: lab 7 injected touches, which in SurfaceFlinger are a
touch signal that lifts the rate for layers that did not vote `ExplicitDefault`, and had the Steam session's own window animating
(`RefreshRateSelector.cpp:910-930`, `1006-1040`); neither is proved the cause. The design below does not depend on it.

## 2. The options for delivering 60

| | what it is | even cadence | latency | risk, cost |
|---|---|---|---|---|
| **(a) ask the display for 60** | window `preferredRefreshRate` + `preferredDisplayModeId` + `Surface.setFrameRate(60, DEFAULT, seamless)` (+ no touch boost) | **VERIFIED in lab 5**: with the render rate at 60 on this panel the presents were 16.66 ms median, p99 16.9, max 17.0 (Swappy-voted, dialog scene). Whether *these* requests give it is INFERRED | a 60 Hz grid is a refresh of 16.7 ms: the same as what a 60 fps game has anyway | lowest power (the panel and SurfaceFlinger run at 60). The mode id is only a base-mode hint (below), so on its own it may not pin the panel |
| **(b) stay on 120 Hz, Swappy with a fixed 16.67 ms interval** | Swappy schedules each present for every second refresh with `VK_GOOGLE_display_timing` and Choreographer | built for it; stock Godot defeats it (1.3). With the interval re-applied after every swapchain creation (`DROIDDECK_DIRECT_SWAPPY_INTERVAL=target`) it should be even: INFERRED | Swappy's pipeline mode (mode 2 leaves it on) holds a frame one swap interval longer: +16.7 ms at 60 | also fixes lab 5's "Swappy on stays at 60 when 120 is asked": the interval then follows the target |
| **(c) phase-locked frame start** | the engine waits for the refresh grid learnt from Choreographer (frame-timeline deadlines on Android 13), not for a free-running period | the simulation: 97 to 100 % one cadence up to 1.5 ms of jitter (1.3), INFERRED on the phone | the lowest of the three: the frame starts `work + half a refresh + 2 ms` before its refresh, not at a random phase | blind code until the phone run; a Choreographer thread wakes six times every 250 ms |

**Picked, as layers that each only matter when the one above failed** (this is the default, switches below):

1. **(a)** whenever there is a target: the display is asked for it. If the panel (or the app's SurfaceFlinger render rate) then holds the target,
   the Choreographer period the pacer sees equals the frame period and the pacer is not engaged: this is lab 5's verified-even case with the stock sleep limiter behind it.
2. **(c)** engages only when the display refreshes at least twice as fast as the target (`DROIDDECK_DIRECT_PACER=auto`): i.e. (a) did not hold, or the
   target was lowered at run time by the thermal governor. It takes over the wait, phase-locked to the refresh grid.
3. **(b)** is kept as a lab arm: Swappy on, mode 2, `DROIDDECK_DIRECT_SWAPPY_INTERVAL=target`.

At the target = the panel's rate (120 on 120 Hz) none of this engages: Swappy off and the stock limiter, the combination lab 7 measured at 98 % one refresh.

The decision rule after the lab run is in "Decision after the arms".

### 2.1 What Android does with a 60 vote on this panel (VERIFIED in source, panel behaviour INFERRED)

- `Surface.setFrameRate(60, COMPATIBILITY_DEFAULT)` is an `ExplicitDefault` layer vote. SurfaceFlinger picks a mode at which 60 is a divisor of
  the refresh rate, prefers the lowest on a tie (INFERRED), and for an app that cannot have the panel at 60 applies a **frame-rate override**
  (`RefreshRateSelector::getFrameRateOverrides`, `RefreshRateSelector.cpp:960-1105`): the app's Choreographer and `Display.getRefreshRate()` then run at 60 on
  a 120 Hz panel. **`ExplicitDefault` votes (games) are not touch-boosted** (`:910-930`: "Only apply touch boost if there are no ExplicitDefault layers"), while
  `FIXED_SOURCE` (`ExplicitExactOrMultiple`) layers are. Hence `DROIDDECK_DIRECT_REFRESH_COMPAT=default` is the default.
- An app layer with a `Max` or `Heuristic` vote in the same uid (for instance a window that animates without voting) switches the override off
  (`hasSkipOverrideLayer`, `:1006-1040`). Lanner's pad overlay is in the same window as the game's SurfaceView in the same process; whether it casts such a
  vote is not known (a lab question: R0 below shows the override in `dumpsys SurfaceFlinger`).
- On the panel's modes: lab 5 found 60 and 120 only (no LTPO continuous range), seamless between them, so `CHANGE_FRAME_RATE_ONLY_IF_SEAMLESS` (the
  default here, `DROIDDECK_DIRECT_REFRESH_STRATEGY=seamless`) is enough and cannot blank the screen; `always` is a switch.

## 3. The three refresh requests, separated (task 3)

Read from AOSP `DisplayModeDirector.AppRequestObserver.setAppRequest` (`DisplayModeDirector.java:1305-1372`), `BaseModeRefreshRateVote`,
`VoteSummary.filterModes/selectBaseMode`, `Scheduler.cpp`, `RefreshRateSelector.cpp`:

| request | what the platform does with it (VERIFIED, source) | verdict |
|---|---|---|
| `preferredDisplayModeId` | becomes `Vote.forBaseModeRefreshRate(mode.refreshRate)` (priority `APP_REQUEST_BASE_MODE_REFRESH_RATE`) and a size vote. `BaseModeRefreshRateVote`'s own comment: "used to **validate** that the summary refresh rate ranges include this value, and are not restricted by a lower priority vote"; `selectBaseMode` uses it to choose the *default* mode. It does not narrow the physical range, so SurfaceFlinger still picks within the allowed modes by layer votes | a hint: sets the starting mode, does not pin it. Redundant with the surface vote once the layer votes |
| `preferredRefreshRate` | only read when `modeId == 0` (`findModeLocked`: `if (modeId != 0) mode = findAppModeByIdLocked else if (requestedRefreshRate != 0 && !mIgnorePreferredRefreshRate) findDefaultModeByRefreshRateLocked`); with a mode id it is **ignored**; with the newer `ignoreAppPreferredRefreshRateRequest` flag it becomes `Vote.forRequestedRefreshRate`, a request that must lie inside the render range | redundant when `mode` is on; the old lab switch set both |
| `Surface.setFrameRate(rate, compat, strategy)` | a layer vote (`ExplicitDefault` for DEFAULT, `ExplicitExactOrMultiple` for FIXED_SOURCE) that SurfaceFlinger scores against the allowed modes and uses for the **frame-rate override**; not touch-boosted when DEFAULT | **the one that moves the panel and the render rate**; the only request that carries information at run time (changes with the target) |
| `Window.setFrameRateBoostOnTouchEnabled(false)` (API 35) | stops the touch signal lifting the rate for the window | useful at 60; reflection (compileSdk is older) |
| `preferredMin/MaxDisplayRefreshRate` | hidden API (`@hide`): not usable, **not implemented** | n/a |

**Minimal correct set (INFERRED): `surface` (+ `touch` at a target below the panel's maximum).** The default asks for **all** (`rate,mode,touch,surface`),
because the combination is what lab 5 and lab 7 verified at 120 and costs nothing; the lab then removes one at a time. Per-request switch:
`DROIDDECK_DIRECT_REFRESH_REQUESTS=all|none|rate,mode,touch,surface` (any subset), `..._REFRESH_STRATEGY=seamless|always`, `..._REFRESH_COMPAT=default|fixed`.
The host logs what it asked and what the display reports (`pacing.txt`, below), so one run per arm separates them.

## 4. One place decides the target (task 2)

The container path has **no plug/unplug switch in code**: lab 4 decided Performance = 120 and Battery = 60 (`docs/research/mali-10a-lab-4.md`), and what exists is
a per-game cap (`DROIDDECK_FPS_CAP`, 60 for Slay the Spire 2), a thermal governor (`session/GamePacing.kt` `Governor`, ladder 60, 40, 30, thresholds tuned on the phone
on 14 Nov) and the ADPF/display votes around them. Direct reuses the **governor class itself** (the tested logic, with a `steps` parameter added) and builds
the profile switch on top.

- `DirectPacing.launch` (`app/.../direct/DirectPacing.kt`, unit-tested) turns `DROIDDECK_DIRECT_FPS_TARGET` (`auto` default, `performance`, `battery`, a number, `off`)
  and the power state at launch into the number the engine reads; `DirectPacingHost` (activity) follows plug and unplug (`ACTION_POWER_CONNECTED/DISCONNECTED`)
  and the thermal governor and, when the target changes, tells the engine (`DirectPacingNative.nativeSetTarget`, JNI) and the display. Switch table in the Kotlin file's header.
- **The game's own `fps_limit`** (task 2): three ways.
  - *Edit settings.save before launch* (what the container path does, `sts2_settings_cap`): not acceptable (the user's file; Steam remote storage and cloud sync
    carry it; lab 7 spent a section on keeping saves untouched).
  - *A launch option of the game's*: **none**. `sts2.dll`'s command-line strings (read off-repo, not copied) are `--headless`, `--fast-mode`, `--scenario`, `--autoslay`, `--seed`,
    `--mode`, `--show-popups`, `--force-steam`; nothing for frame rate. Godot's own `--max-fps` is read first and the game overwrites it.
  - *Leave the game's setting alone and only match the display to it*: cannot deliver Performance (the game says 60, the target is 120) and follows a number the user may change in the
    game's menu (and a `LimitFpsInBackground` setting that sets and restores `Engine.MaxFps` itself, `_savedMaxFps`).
  - **Recommended and implemented: override in the engine.** `Engine::get_max_fps()` returns the host's target (and `Engine::set_max_fps` records what the game set, so
    `Engine.MaxFps` reads back the target and a later target change re-applies); `DROIDDECK_DIRECT_FPS_CLAMP=force` (default with a target: both directions; the
    game's 60 becomes 120, its 120 becomes 60, 0 becomes the target), `min` (a ceiling: the game's lower values stay) or `off`. The game's value is never written anywhere.
  - **VERIFIED on the desktop engine** (headless, the patched template, a script setting `Engine.max_fps` as the game does): game 240, target 40, `force`: reads back 40,
    median iteration 25.00 ms; game 25, target 50, `force`: 20.00 ms; game 25, target 100, `off`: 40.00 ms; `min`: 40.00 ms; game 0, target 60: 16.67 ms. CI runs the same four on the bench
    (`desktop` job).

## 5. Heat (task 4)

Lab 7: 120 costs +1.05 W and ends an arm at thermal status 3. `DirectPacingHost` runs the container path's `GamePacing.Governor` with the ladder `[120, 60]`
(`DirectPacing.thermalGovernor`) on `PowerManager.getThermalHeadroom(10 s forecast)` (through the existing `HeadroomCache`, which keeps the call under its rate limit) and
`currentThermalStatus`: down when headroom is at or above **0.95 for 10 s** (or status severe), up when it is at or below **0.80 for 30 s** and status is below moderate;
a step waits 60 s after the last. The effective target is `min(profile, governor cap)`; a Battery target has no ladder. Switch `DROIDDECK_DIRECT_THERMAL=on|off`
(default on). Logged: every step is a line in logcat (`DirectPacing`, `thermal governor, headroom 0.97, status 2`) and in `<files>/direct/logs/pacing.txt`.
Tested: `DirectPacingTest` (steps down once and not below 60, back up after 30 s cool, a severe status with no headroom reading, the battery target never steps).
ADPF: the engine can report each frame's work to a hint session (`DROIDDECK_DIRECT_ADPF=1`, `APerformanceHint`, Android 13, the main loop thread's own tid), **default off**:
the work it reports includes time blocked in the present call, which would ask for clocks the frame does not need, so its cost has to be measured before it is trusted (arm H2).
The thermal part costs nothing but one `getThermalHeadroom` call every 5 s.

## 6. The frame log (task 5)

Engine side (`tools/direct/engine/patches/direct_framelog.py`, sources in `tools/direct/engine/pacing/`): `DROIDDECK_DIRECT_FRAMELOG=<folder>` (the host turns `1` into
`<files>/direct/logs/frames/<yyyymmdd-HHMMSS>/`). Two lock-free rings of 131 072 rows each (18 minutes at 120):

- `frames.csv`, **the bench's shape**: `# t0_wall_ms=<epoch ms>` header, rows `end_ms,frame_us,call_us,end_us` (ms since t0 at the end of the `vkQueuePresentKHR` / Swappy present
  call on the presenting thread, microseconds since the previous present, the call's own duration, microseconds since t0). `tools/bench/benchlib.parse_frames` reads the first two columns
  unchanged and `benchlib.window_stats(frames, windows)` works on it; the test below uses a copy of that parser. Not display times: when the engine handed the frame over.
- `iterations.csv`: `begin_us,work_us,wait_us,frame_us,target_fps` per `Main::iteration` (the engine's view, including the limiter's wait).
- Flushed (appended) at exit, on **`SIGUSR2`** (`kill -USR2 <engine pid>` from the app's uid, before the lab's `kill -9`; `DROIDDECK_DIRECT_FRAMELOG_SIGNAL=<n>` changes it), by
  `DirectPacingNative.nativeFlushFrameLog()` (the host calls it when the activity stops) and by a watcher thread when a ring is three quarters full.
  The signal handler only writes one byte to a pipe; the file is written by a thread.
- `tools/direct/engine/framelog_report.py FOLDER --hz 120 [--window START_MS END_MS ...] [--json]` prints fps, p50/p95/p99, frames over 33 and 50 ms a minute, the share of frames on
  1, 2, 3, 4+ refreshes, judder, the present call time and the iteration work and wait; windows are epoch ms (the bench's `window_ms`).
- **Overhead, measured** (`test_framelog.py`, this desktop, g++ -O2): **280 ns per frame** for the whole engine-side cost (iteration begin, work end, present before and after: five
  `clock_gettime` calls and four ring stores, with the flush to disk amortised in), 98 ns for the present's part. At 120 fps that is 0.003 % of a frame. On the phone the
  figure is the same order (`clock_gettime` is a vDSO call on arm64); arm F in the lab arms measures it for real. Off: one branch per hook.
- **VERIFIED on the desktop engine**: the flush by `SIGUSR2` (236 rows in the file one second after the signal at 4 s, the rest at exit), and the iteration rows' medians above.

## 7. The switches (all per launch in `--es direct_env "K=V;K=V"`)

| switch | values | default | what |
|---|---|---|---|
| `DROIDDECK_DIRECT_FPS_TARGET` | `auto` `performance` `battery` `<n>` `off` | `auto` | the host's frame target; `auto` = 120 plugged, 60 on the battery, also while running |
| `..._PERFORMANCE_FPS`, `..._BATTERY_FPS` | 10..240 | 120, 60 | the two profiles |
| `..._FPS_CLAMP` | `force` `min` `off` | `force` | what the target does to the game's `Engine.MaxFps` (engine) |
| `..._PACER` | `auto` `sleep` `vsync` | `auto` | `sleep`: Godot's limiter; `vsync`: phase lock always; `auto`: phase lock only when the display is at least twice the target |
| `..._PACER_MARGIN_US` | µs | 0 = half a refresh + 2000 | the pacer's aim before the refresh's deadline |
| `..._SWAPPY` | `off` `0` `1` `2` | `off` | Swappy (pre-existing); the target default turns it off |
| `..._SWAPPY_INTERVAL` | `target` | stock | Swappy's swap interval follows the target and survives swapchain re-creation |
| `..._REFRESH_REQUESTS` | `all` `none` `rate,mode,touch,surface` | `all` | which display requests are made |
| `..._REFRESH_STRATEGY`, `..._REFRESH_COMPAT` | `seamless`/`always`, `default`/`fixed` | `seamless`, `default` | `Surface.setFrameRate` arguments |
| `..._THERMAL` | `on` `off` | `on` | the governor |
| `..._ADPF` | `1` | off | engine-side hint session |
| `..._FRAMELOG`, `..._FRAMELOG_FRAMES`, `..._FRAMELOG_SIGNAL` | `1` or a folder, rows, signal number | off | the frame log |
| `..._REFRESH_HZ` | number | unset | the old lab switch: the same as `FPS_TARGET=<n>` with `FPS_CLAMP=off` and the game's limit left alone |

A bad value refuses the launch with the reason (`DirectPacingTest`). The engine logs `direct: frame pacing: target ..., clamp ..., pacer ..., ...` once; the host logs
`DirectPacing: ...` in logcat and `<files>/direct/logs/pacing.txt` (every decision, with `display: asked for N Hz with <requests> ...; the panel is on X Hz, modes ...`).

## 8. How each piece is tested

| piece | test | where it runs | status |
|---|---|---|---|
| arithmetic: policy, refreshes per frame, vsync model, lead, next present, the simulation | `tools/direct/engine/tests/test_pacing_math.py` (+ `pacing_math_test.cpp`) | CI job `pacing-tests`, g++ | passes here |
| frame log: rows in the bench's shape read by the bench's parser, the signal flush, cost | `test_framelog.py` (+ `framelog_test.cpp`) | same | passes here, 280 ns a frame |
| report script | `test_framelog_report.py` | same | passes here |
| the patches' anchors on Godot 4.5.1's own files, order with `direct_pacing_env.py`, drift refused | `test_pacing_patch.py` | same (fetches the pinned files) | passes here |
| limiter override and the frame log in the real engine | the desktop build, a script that sets `Engine.max_fps`; CI repeats it on the bench (`BENCH_GAME_MAX_FPS`, four cases) | the engine workflow's `desktop` job | **VERIFIED here** on the local build, same patches; CI result in section 11 (engine run 46458147413, `desktop` job green: the four `BENCH_GAME_MAX_FPS` cases pass) |
| host: switches, profiles, governor, mode choice, launch environment | `DirectPacingTest` (15 tests) | CI `host` job; run here with JDK 17 + `ANDROID_HOME=~/Android/Sdk` | passes here |
| host Kotlin against the aar (activity, JNI object) | `:app:compileDebugKotlin` with the real aar built here (fake kit folder with `GodotSharp.dll` and an empty jar) | CI `host` job; here | compiles here |
| the Android engine library | `build.sh android-arm64` + `check_so.sh` (now also checks the two JNI exports and four strings) | CI `android` job; here | builds and passes `check_so` here |
| on the phone | none yet | | the lab arms |

## 9. VERIFIED and INFERRED, in one place

VERIFIED: the limiter, FIFO fallback, Swappy configuration and interval reset in the sources; the lab-7 distribution and its compensating-pair structure (recomputed from the raw present times);
`Adaptive` falls back in 8 of 8 logs and the swapchain is created three times a launch; the platform's treatment of the three requests (source); the game has no frame-rate launch option;
the engine override and the log's signal flush on the desktop engine; the arithmetic, the log's cost and the report (off-phone tests).
INFERRED: that the free-running limiter, not the fight, makes the 1/2/3 pattern (the simulation fits, no experiment isolates it); that a 60 vote leaves the panel or the app's render rate at 60 on
this phone with this window; that arm 1's Swappy ran at an interval of one refresh; that the phase-locked pacer's default margin lands frames mid-window; that the Choreographer deadline grid is the grid the display
actually latches on (the margin absorbs a constant offset, not a drift); the latency ordering (c) < (a) = (b); that the thermal thresholds suit Direct (they are the container path's).

## 10. The lab arms

Setup as lab 7 (offline Steam, the copy of the save tree, `DROIDDECK_DIRECT_SAVE_GUARD=abort;DROIDDECK_DIRECT_USER_DIR=<copy>`), **the game's `settings.save` left at `fps_limit` 60 for every arm**
(the override is the thing under test; no hand edit). Add to every `direct_env` below `DROIDDECK_DIRECT_FRAMELOG=1`. Per fight: before the kill, `run-as chat.comb.lanner kill -USR2 <pid of :direct>`, then
pull `files/direct/logs/frames/<stamp>/` and `files/direct/logs/pacing.txt`; `framelog_report.py <folder> --hz <panel Hz> --window <fight's animation windows>`. Pace-relevant panel state per fight:
`dumpsys SurfaceFlinger | grep -iE "active(Mode| display mode)|refresh rate|frame rate override|renderFrameRate"` and `dumpsys display | grep -iE "mActiveModeId|renderFrameRate|refreshRateOverride"`.
Keep lab 7's fight and discipline (one launch a fight, first fight of a launch excluded, thermal status at arm end, power trace). Arms are 4 fights; cool the phone between arms.

**Group R, which request matters (one run; menu idle 90 s per arm, touch injected like lab 7's swipes for the last 30 s, target 60 then 120)**

| arm | `direct_env` (add `DROIDDECK_DIRECT_FPS_TARGET=60` or `=120`, `DROIDDECK_DIRECT_PACER=sleep`) |
|---|---|
| R0 | `DROIDDECK_DIRECT_REFRESH_REQUESTS=none` |
| R1 | `...=rate` |
| R2 | `...=mode` |
| R3 | `...=touch` |
| R4 | `...=surface` |
| R5 | `...=all` |

Read per arm: the panel's active mode, the app's render rate or override, `frames.csv` ticks and p99, with and without touch. The smallest set that gives 60 (or 120) with and without touch is the minimal correct set.

**Group B, Battery 60 (fights)**

| arm | `direct_env` extras |
|---|---|
| B0 control | `DROIDDECK_DIRECT_FPS_TARGET=off;DROIDDECK_DIRECT_SWAPPY=2` (lab 7 arm 1) |
| B1 default | `DROIDDECK_DIRECT_FPS_TARGET=60` |
| B2 (a) only | `...=60;DROIDDECK_DIRECT_PACER=sleep` |
| B3 (b) | `...=60;DROIDDECK_DIRECT_SWAPPY=2;DROIDDECK_DIRECT_SWAPPY_INTERVAL=target;DROIDDECK_DIRECT_PACER=sleep;DROIDDECK_DIRECT_REFRESH_REQUESTS=none` (and a repeat with all requests) |
| B4 (c) alone | `...=60;DROIDDECK_DIRECT_PACER=vsync;DROIDDECK_DIRECT_REFRESH_REQUESTS=none` |
| B5 (c) + display | `...=60;DROIDDECK_DIRECT_PACER=vsync` |
| B6a, B6b, B6c | B5 with `DROIDDECK_DIRECT_PACER_MARGIN_US=3000`, `6000`, `9000` (the plateau's middle is the margin) |

**Group P, Performance 120**: P1 `DROIDDECK_DIRECT_FPS_TARGET=120` (default); P2 `...=120;DROIDDECK_DIRECT_SWAPPY=2;DROIDDECK_DIRECT_SWAPPY_INTERVAL=target;DROIDDECK_DIRECT_PACER=sleep` (does Swappy hold 120 once its interval follows the target); P3 the lab-7 arm 2b for comparison is no longer needed (P1 is it without editing `settings.save`).

**Group T, heat** (plugged, 10 minutes of fights or menu idle with the fight's scene): T1 `DROIDDECK_DIRECT_FPS_TARGET=120` (governor on); T2 the same with `DROIDDECK_DIRECT_THERMAL=off`. Read `pacing.txt` for the step lines, battery temperature and thermal status at the end, power trace. Expect: the governor steps to 60 before status 3, back up after the phone cools; T2 reproduces lab 7's status 3.

**Group U, plug and unplug** (default `auto`): start plugged, 60 s, `adb shell cmd battery unplug`, 60 s, `adb shell cmd battery reset`. `pacing.txt` shows 120 then 60 then 120, `display: asked for ...` after each, the engine's `direct: frame target now N fps`.

**Group F, frame log cost**: B1 with and without `DROIDDECK_DIRECT_FRAMELOG=1`: p99, power, and `iterations.csv` work p50.

**Group H, ADPF** (optional): B1 with `DROIDDECK_DIRECT_ADPF=1`: power (a rise means the report asks for clocks it does not need), p99, thermal.

### Decision after the arms

- 60 default = the first of B2, B5, B3 with p99 at or below 20 ms and at least 95 % of frames on exactly two refreshes (or one at a 60 Hz panel) across the fight, at power at or below B0's; ties go to the lower press-to-screen age when it is measured (not built: interfaces I4).
- If R shows `surface` alone is enough, the default requests become `surface,touch`.
- The thermal thresholds stay the container path's unless T1 steps late (status 3 before a step) or early (a step at status 1).

## 11. CI and runs

Branch `direct/pacing`, head `74cf1081b`.

| workflow | run | result |
|---|---|---|
| Direct engine build | 46458147413 | **green**, all five jobs: save-file time regression; frame pacing arithmetic, frame log and patch anchors (`pacing-tests`); Android arm64 engine, aar and kit (with `check_so.sh`); host compile and unit tests (`DirectPacingTest` and the rest of `direct.*`); desktop (same patches on the desktop engine, the four limiter cases of section 8 and the frame log read back by `check_framelog_run.py`) |
| Build APK (`direct_engine_run=46458147413`) | 46462793029 | **failed in an infrastructure step, not in this branch's code**: "Prepare verified components / Fetch the Debian image the preloads build in" got `toomanyrequests: Data limit exceeded` from `public.ecr.aws` five times; "Compile and test APK" then failed only because it requires that job. Every native-startup-gate job and the Python and native regression tests were green. The APK for these patches was built on `direct/lab8` instead (docs/direct/lab8-build.md lists the run) |

The merged tree (this branch together with pad-steam, steam-leftovers and engine-mem) is `direct/lab8`; its runs are in `docs/direct/lab8-build.md`.
