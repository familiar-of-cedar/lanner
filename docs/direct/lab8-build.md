# Lanner Direct: the lab 8 build (`direct/lab8`)

One branch with everything the four squads did after lab run 7 (`direct/pad-steam`, `direct/steam-leftovers`, `direct/pacing`, `direct/engine-mem`), plus D4's same-frame input patch, which lab 7's engine did not have.
Nothing in it has run on a phone. The lab-7 documents still hold for everything not mentioned here (`lab7-build.md`).

| | |
|---|---|
| branch | `direct/lab8`, from `direct/lab7` efa8d5c72; the four branches merged with history kept (see section 1) |
| code head | f83a7f679 (engine, shim, host code); 315f12f74 adds only a test fix; the docs commits touch no workflow path |
| Direct engine build | run 46469182396 (green, all five jobs, on f83a7f679) |
| Direct Steam shim and proxy | run 46479408619 (green on 315f12f74; 46469182398 green on f83a7f679) |
| Direct pre-init | run 46469307861 (green, dispatched) |
| Build APK | run 46479409535 with `direct_engine_run=46469182396` (green on 315f12f74); artifact `droiddeck-apk` |
| files | `~/projects/droiddeck/output/lab8/ci/` (`apk/`, `engine/` with `libgodot_android.so` and `godot.syms`, `steam-x86_64/android-arm64/libsteam_api.so` the bionic shim, `steam-arm64/host/` the proxy and `lanner-steam-run`), `SHA256SUMS`, `RUNS.txt` |
| APK | `chat.comb.lanner` versionCode 19 versionName 0.7.1, signer SHA-256 `a40da80a59d170caa950cf15c18c454d47a39b26989d8b640ecd745ba71bf5dc` (installs in place: `adb install -r`), sha256 `dfe807b117f87207ff0524191946ffb8cea14d4c315d203839ceb4f0b1f47692` |
| engine build id | `d0213b7d3daf7213` (the APK's `libgodot_android.so`, the engine artifact's library and the first line of `godot.syms` agree: the stall symbolizer needs exactly these syms) |
| Steam protocol hash | `c0d71612b84539c7`, **unchanged** from lab 7: a lab-7 shim talks to this proxy and the other way round. The **shim changed** (pad-steam: withheld overlay notice, `LANNER_STEAM_INPUT`), the **proxy changed** (pad-steam census, leftovers' `SteamClient023`), `lanner-steam-run` did not. Stage all three from this run's artifacts anyway |
| guest agent | `droiddeck-agent` changed (leftovers: reaps adopted orphans). It is part of the APK's container overlay: the container must be on this APK's overlay for check (vii) |

## 1. What is in the build

| piece | squad / doc | what |
|---|---|---|
| overlay notice withheld | pad-steam, input-2.md | the shim does not hand Steam's `GameOverlayActivated` callback to the game, so the game's controller code runs; every notice logged; `LANNER_STEAM_OVERLAY_NOTICES=pass` is lab 7's behaviour (the A/B). Census in the proxy |
| pad joypad number, probe | pad-steam, input-2.md | `DROIDDECK_DIRECT_PAD_DEVICE`; press-to-screen probe (`direct-latency` agent method, `DirectPadProbeRunner`, bench side on `test/lab-8-prep`) |
| `SteamClient023` served, orphan reaper | steam-leftovers, steam-4.md | the proxy creates the client version the library's flat calls are laid out for (no more `Missing interface adapter`); the guest agent reaps the defunct launcher; PiP, rich presence, playtime notes |
| frame target, display requests, thermal governor, frame log | pacing, pacing-1.md | one frame target (`auto`: 120 plugged, 60 on battery) that also overrides the game's own fps limit; Swappy off by default whenever there is a target; refresh requests; thermal ladder; frame log |
| stall watchdog, timeline, textures | engine-mem, engine-mem-1.md, engine-mem-build.md | dump after 10 s without a frame; load pump candidate fix; ASTC overlay packs and half-size decode; render caches moved out of `user://`; timeline lines |
| **same-frame input** | D4 (`direct/input`), input-1.md, **added here** | `tools/native-engine/patches/input_same_frame.py` is now in the Direct engine (see 1.2) |

### 1.1 Merge conflicts and how they were resolved

| file | between | resolution |
|---|---|---|
| `docs/FRICTION_LOG.md` (three times) | every branch appended a section | every section kept, in merge order |
| `docs/direct/interfaces.md` | pacing, engine-mem | both sections kept |
| `tools/direct/steam/tests/test_main.cpp` | pad-steam (pad tests) against steam-leftovers (overlay-paths tests), both appended after `test_local_answers` | both blocks kept; the leftovers block needed the closing `reset_proxy_env(); }` of the pad block put back before it. `proxy_main.cpp` and `steamgen.py` merged without conflict (different functions) |
| `DirectEngineActivity.kt` | pad-steam (`pad` built in `onCreate` with the joypad number, `probe`) against pacing (`pacing` host) | all kept: `pad`, `probe`, `pacing` fields, both calls in `onDestroy`; order in `onCreate`: environment, Mono preloads, `pad`, **save guard**, `super.onCreate` (engine initialises), pacing host, on-screen pad, probe |
| `DirectLaunchActivity.kt` | pacing against engine-mem (both built `env`) | `DirectEngine.environment(plan, textures.env + extraEnv + pacing.env)`: texture overlay first, the user's `direct_env` over it, the pacing launch (which already resolved the user's pacing switches) last |
| the engine patch set | pacing against engine-mem | no textual conflict and no anchor needed fixing: the complete set, applied to a fresh Godot 4.5.1 (`f62fdbde1`) with `tools/direct/engine/apply_patches.sh` for `android-arm64` and `linux-x86_64`, applied cleanly (alphabetical order: `direct_pacing_env.py` before `direct_pacing_target.py`) |
| `.github/workflows/direct-engine-build.yml`, `direct-steam.yml` | all | merged automatically; every job and step kept |

### 1.2 The same-frame input patch

Lab 7's engine log has no "input events delivered in their own frame" line because `tools/native-engine/patches/input_same_frame.py` was on `direct/input` only, and `apply_patches.sh` had `[ -f "$P/input_same_frame.py" ] && run ...`, which silently skipped it. Now:
the patch (and `tools/native-engine/inputtest/`, `docs/direct/input-1.md`, the `InputSameFramePatchTest`) come from `origin/direct/input`; `apply_patches.sh` runs it unconditionally (a missing file fails the build) in the shared part, before the Direct-only patches, as it applied before; the engine job has a new step
"The input, pacing and frame-log patches are in the tree and their switches in the library" that greps `input_same_frame.py` in `main/main.cpp` and `core/input/input.cpp` and the strings `DROIDDECK_NATIVE_INPUT_FLUSH` and `input events delivered in their own frame` in the built `libgodot_android.so` (the same kind of assertion as the save-time one; it also covers the pacing, pacing-env and frame-log patches).
The host already sets `DROIDDECK_NATIVE_INPUT_FLUSH=process`. Expected log line at the first input: `native_compat: input events delivered in their own frame (process)`. With `count` or `off` in `direct_env` the A/B is one launch each. The container-side wiring of the same patch on `direct/input` (`native-engine-build.yml`, the experiment `input-same-frame`) was **not** taken.

### 1.3 Interactions checked

- **Stall watchdog against a deliberate pause.** While the activity is paused (app in the background, screen off) the engine draws nothing, so the watchdog sees "no frame": two dumps (10 s and 30 s, then silence) and a `frames resumed after N s` line. Not a hang. Handled by **documenting and logging**: the host now logs `DirectEngine: activity paused (frames stop; a stall dump inside this interval is not a hang)` and `activity resumed` (new, `DirectEngineActivity`); a dump with an `activity paused` line before it and no `resumed` yet is not a finding. Dumps are rare, cost one signal per thread, and go to `stall.txt` (appended). `DROIDDECK_DIRECT_STALL_DUMP=0` switches them off for pause tests.
- **The pacer never trips it.** The pacer sleeps at most one target period (8 to 100 ms), the watchdog needs 10 s. Swappy being off changes who waits, not whether `Main::iteration` finishes. A frame target of 10 fps (the lowest) is still 100 times under the limit.
- **Pacing's override of the game's fps limit against engine-mem's timeline counters.** No conflict: `direct_diag` (timeline, watchdog) counts frames at the end of `Main::iteration` and reads no `max_fps`; the pacing patches read and replace `Engine::get_max_fps` and add their own hooks at the start of the iteration (`direct_framelog`, `DirectPacing::iteration_begin`). The frame-log hook, the pacing hook and `direct_diag::frame()` sit at different places of the same function; the merged `main/main.cpp` has all three plus D4's flush in the process step. The timeline's "longest frame gap" reads are unaffected by a 60 target on a 120 Hz panel.
- **`DROIDDECK_DIRECT_RENDER_CACHE_DIR` against lab 7's wiring.** Lab 7 set `DROIDDECK_DIRECT_CACHE_DIR` (`<files>/direct/cache/<appid>`, Godot's cache path, `android_direct_files.py`); the render cache default is its subfolder `render/`, so they do not collide, and the engine creates `render/shader_cache` and `render/vulkan` itself (`make_dir_recursive`). The lab-7 `rd_pipeline_cache_save.py` patch and `direct_render_cache_dir.py` both apply and anchor on different lines. The first start of this build compiles into an empty cache (slower menu); the save-tree manifest must stay free of new `shader_cache/` and `vulkan/` files (check x).
- **Probe cost with the frame log.** `PixelCopy` of the engine's `SurfaceView` copies at most 64 px a side, four times for the noise per press, then every few ms for up to 1.6 s per press; each copy is a small GPU readback on the compositor side, the frame log costs 280 ns a frame (measured on the desktop). Fine for latency rows; **do not run the probe during a power or p99 arm** (it perturbs both), and run the probe arms with the frame log on for the pacing evidence only if the arm is about latency.
- **Defaults that arrive together.** Swappy off (pacing, because a target exists), `FRAMELOG` off, stall dump 10 s on, timeline on, render cache dir set, `INPUT_FLUSH=process` set. All can be reverted in `direct_env` (table in section 2).

### 1.4 Tests run for this head

| | result |
|---|---|
| Steam round-trip suite (`tests/run.sh`, whole merged tree, host x86_64) | **73 passed, 0 failed** (pad-steam alone had 66; leftovers' additions on top) |
| host unit tests (`:app:testDebugUnitTest --tests 'com.droiddeck.launcher.direct.*' --tests ExperimentsTest`, JDK 17, the Direct sources compiled in against lab 7's aar) | **96 tests, 0 failures**, 9 classes (`DirectComposeTest`, `DirectHostSwitchesTest`, `DirectLab7Test`, `DirectManagedTest`, `DirectPacingTest`, `DirectPadProbeTest`, `DirectSaveGuardTest`, `DirectTexTest`, `ExperimentsTest`) |
| engine python tests (`test_save_time`, `test_pacing_math`, `test_framelog`, `test_pacing_patch`, `test_framelog_report`), `InputSameFramePatchTest`, `test_droiddeck_agent -k adopted` | all pass |
| CI | section 5 |

## 2. Every switch

Syntax: `--es direct_env "K=V;K=V"` on the `am start` of `chat.comb.lanner/.direct.DirectLaunchActivity` (entries separated by `;` or newlines; a value may not contain `;`; quote the whole string for the adb shell).
**Shim-side `LANNER_STEAM_*` variables also travel through `direct_env`** (they are read in the game process by the shim). **Proxy-side ones** (`LANNER_STEAM_CENSUS`, `LANNER_STEAM_CLIENT_VERSION`, `LANNER_STEAM_SHUTDOWN_GRACE_MS`) go to the launcher with `--env K=V` on `lanner-steam-run` (`DROIDDECK_DIRECT_STEAM_PROXY=auto` starts the launcher without them). Defaults below are what the host/engine does when the entry is absent. "host" = set by the launcher for every start.
Example, first run (copy of the save tree, abort guard, pad probe-ready, frame log on):
`--es direct_env "DROIDDECK_DIRECT_SAVE_GUARD=abort;DROIDDECK_DIRECT_USER_DIR=/data/user/0/chat.comb.lanner/files/direct/usercopy/2868840;DROIDDECK_DIRECT_FRAMELOG=1"`

| switch | default | values / effect | squad |
|---|---|---|---|
| `DROIDDECK_DIRECT_SAVE_GUARD` | `warn` | `warn`, `abort`, `off`; a typo refuses the launch; `abort` also refuses when the user folder does not exist | lab 7 |
| `DROIDDECK_DIRECT_SAVE_GUARD_MAX` | 3 | files tolerated in non-active profiles | lab 7 |
| `DROIDDECK_DIRECT_USER_DIR` | the game's own folder | absolute path = the engine's `user://` and what the guard watches (the copy run) | lab 7 |
| `DROIDDECK_DIRECT_CTIME_FLOOR` | unset | `1`: stock max(mtime, ctime), diagnosis only | save-time |
| `DROIDDECK_DIRECT_PREINIT` | on | `0`/`off` hook not loaded (lab 6 behaviour), `dry` analyse only, `force` act on CoreCLR too | mono-init |
| `DROIDDECK_DIRECT_PREINIT_LOG` | unset | file receiving a copy of the pre-init lines | mono-init |
| `DROIDDECK_DIRECT_MONO_AOT_MODE`, `..._MONO_OPTIONS`, `..._MONO_CENSUS` | unset | as in the earlier docs (AOT images, Mono options, census) | earlier |
| `DROIDDECK_DIRECT_STEAM_PROXY` | `off` | `auto`: the host starts and stops the launcher (needs a running session and Debugging tools) | lab 7 |
| `DROIDDECK_DIRECT_STEAM_PROXY_DIR`, `..._WAIT_MS` | `/opt/lanner-steam`, 90000 | guest folder of the proxy files; wait for the game's connection | lab 7 |
| `LANNER_STEAM_SOCKET`, `LANNER_STEAM_ROOT_PREFIX` | host (set whenever a shim is installed) | `<files>/linuxfs/tmp/lst.sock`, `<files>/linuxfs`; an empty prefix turns path translation off | lab 7 |
| `LANNER_STEAM_PATH_MAP` | unset | `container=android:container=android` (a `:` between pairs, never `;`) | lab 7 |
| `LANNER_STEAM_CACHE`, `..._IS_RUNNING_TTL_MS`, `..._CALL_TIMEOUT_MS`, `..._PUMP_BUDGET_US`, `..._ONEWAY`, `..._CONNECT_WAIT_MS` | shim defaults | shim tuning (`CACHE=0` turns the per-frame cache off for comparison; `ONEWAY=0` makes fire-and-forget calls synchronous) | steam |
| **`LANNER_STEAM_OVERLAY_NOTICES`** | `drop` | `pass` = lab 7's behaviour (A/B for the pad) | pad-steam |
| **`LANNER_STEAM_INPUT`** | `steam` | `none`: `GetConnectedControllers` answered 0 in the game process (only if check i-3 shows `RunFrame` in the census) | pad-steam |
| `LANNER_STEAM_CENSUS` (**proxy**, `--env`) | off | `1`: call census, with the first `GameOverlayActivated` and the callback counts at exit | steam / pad-steam |
| `LANNER_STEAM_CLIENT_VERSION` (**proxy**, `--env`) | `SteamClient023` | the client version the proxy creates (a library mismatch shows as `NOT SERVED`) | leftovers |
| `LANNER_STEAM_SHUTDOWN_GRACE_MS` (**proxy**, `--env`) | 10000 | grace before the proxy exits after Steam decided to | steam |
| **`DROIDDECK_DIRECT_PAD_DEVICE`** | 15 | `0`..`15`: the joypad number Lanner's pad takes (`0` = the Xbox 360 glyph set; a real controller would share the number) | pad-steam |
| `DROIDDECK_NATIVE_INPUT_FLUSH` | `process` (host) | `all`, `process`, `joypad`, `count` (count, deliver nothing early), `off`; needs the engine patch (now present) | D4 |
| **`DROIDDECK_DIRECT_FPS_TARGET`** | `auto` | `auto` (120 plugged, 60 on battery, followed while running), `performance`, `battery`, `<n>` (10..240), `off`; resolved by the host into the engine's number; **overrides the game's own fps limit** unless `FPS_CLAMP` says otherwise | pacing |
| `DROIDDECK_DIRECT_PERFORMANCE_FPS`, `..._BATTERY_FPS` | 120, 60 | the two profiles | pacing |
| `DROIDDECK_DIRECT_FPS_CLAMP` | `force` | `force` (target replaces the game's limit), `min` (target is a ceiling), `off` (game's limit stays) | pacing |
| `DROIDDECK_DIRECT_PACER` | `auto` | `sleep` (Godot's limiter), `vsync` (phase lock), `auto` (phase lock only when the panel is at least twice the target) | pacing |
| `DROIDDECK_DIRECT_PACER_MARGIN_US` | 0 = half a refresh + 2000 | the pacer's aim before the refresh deadline | pacing |
| `DROIDDECK_DIRECT_SWAPPY` | `off` **when a target exists**, else the engine's stock (mode 2) | `off`, `0`, `1`, `2` | pacing |
| `DROIDDECK_DIRECT_SWAPPY_INTERVAL` | stock | `target`: Swappy's interval follows the target and survives swapchain re-creation | pacing |
| `DROIDDECK_DIRECT_SWAPCHAIN_IMAGES`, `..._FRAME_QUEUE` | engine defaults (3, 2) | 2..4, 2..3 | pacing |
| `DROIDDECK_DIRECT_REFRESH_REQUESTS` | `all` | `all`, `none`, or a list of `rate,mode,touch,surface` | pacing |
| `DROIDDECK_DIRECT_REFRESH_STRATEGY`, `..._REFRESH_COMPAT` | `seamless`, `default` | `seamless`/`always`; `default`/`fixed` (`Surface.setFrameRate` arguments) | pacing |
| `DROIDDECK_DIRECT_THERMAL` | `on` | `off`: no governor | pacing |
| `DROIDDECK_DIRECT_ADPF` | off | `1`: engine-side hint session | pacing |
| `DROIDDECK_DIRECT_FRAMELOG` | off | `1` (folder `<files>/direct/logs/frames/<stamp>`) or a folder; `..._FRAMELOG_FRAMES` rows, `..._FRAMELOG_SIGNAL` signal number (dump with `run-as chat.comb.lanner kill -USR2 <pid of :direct>`) | pacing |
| `DROIDDECK_DIRECT_REFRESH_HZ` | unset | the old lab switch = `FPS_TARGET=<n>` with `FPS_CLAMP=off` | lab 6 |
| **`DROIDDECK_DIRECT_STALL_DUMP`** | 10 (host) | seconds without a frame before the dump (second dump at three times that); `0` off | engine-mem |
| `DROIDDECK_DIRECT_STALL_FILE` | `<files>/direct/logs/stall.txt` (host) | appended | engine-mem |
| `DROIDDECK_DIRECT_STALL_SIGQUIT`, `..._STALL_MONO` | unset, on | `1`: SIGQUIT after the first dump; `0`: no managed names | engine-mem |
| `DROIDDECK_DIRECT_TIMELINE` | `1` (host) | `0` off; a number = seconds of per-second lines | engine-mem |
| `DROIDDECK_DIRECT_LOAD_PUMP` | unset | `1`: candidate fix for the Save and Quit hang | engine-mem |
| `DROIDDECK_DIRECT_TEX_QUEUE` | unset | `1`: textures created off the main thread are uploaded on it | engine-mem |
| `DROIDDECK_DIRECT_TEX_WARN` | unset (warn) | `0`: no warning per converted texture | engine-mem |
| `DROIDDECK_DIRECT_TEX` | `auto` | `off`: mount no overlay | engine-mem |
| `DROIDDECK_DIRECT_OVERLAY_PACKS` | host, when `astc-<key>.pck` matches | packs mounted over the game's, `:` separated (later wins) | engine-mem |
| `DROIDDECK_DIRECT_TEX_HALF_ABOVE` | unset | px: half-size decode of larger unsupported BC textures (the stopgap) | engine-mem |
| `DROIDDECK_DIRECT_RENDER_CACHE_DIR` | `<files>/direct/cache/<appid>/render` (host) | an empty value = caches in `user://` as before | engine-mem |
| `DROIDDECK_DIRECT_FORCE_NO_BC` | unset | desktop test only; do not set on the phone | engine-mem |

A bad value in a host-parsed switch (save guard, pacing, pad device is clamped instead) refuses the launch with the reason.

## 3. Launch sequence

As lab 7 section 3, with these changes:

1. `adb install -r` the APK (same signer). The new guest agent is in its container overlay: the container session must be (re)started on this APK so `droiddeck-agent` is the new one (check vii-2).
2. Stage the three Steam files from this run: bionic shim `libsteam_api.so` (artifact `direct-steam-x86_64`, `android-arm64/libsteam_api.so`) into `files/direct/native/2868840/`; `lanner-steam-run` and `lanner-steam-proxy` (artifact `direct-steam-arm64`, `host/`) into `/opt/lanner-steam/` of the guest; Valve's library as in lab 7.
3. Container session up, Steam logged in **offline**. Copy the save tree (`cp -a`) to `files/direct/usercopy/2868840/` for the copy run.
4. Proxy by hand: `droiddeckctl guest -- /opt/lanner-steam/lanner-steam-run --detach --app 2868840 --socket /tmp/lst.sock --lib /opt/lanner-steam/valve/libsteam_api64.so --proxy /opt/lanner-steam/lanner-steam-proxy --wait-ms 90000 --log /tmp/lanner-steam-2868840.log --env LANNER_STEAM_CENSUS=1` (or `DROIDDECK_DIRECT_STEAM_PROXY=auto`, without the census).
5. Start Direct: the `am start` above. Inside the host the order is: parse and refuse bad switches, pacing decision (`DirectLaunch: pacing: ...`), texture overlay choice (`textures: ...`), build the launch folder, start the proxy (auto), start `DirectEngineActivity`: environment set, Mono preloads, **save guard starts**, `super.onCreate` initialises the engine, pacing host starts, on-screen pad, probe receiver. The guard therefore starts before the engine initialises.
6. Keep per start: `adb logcat -b all -v epoch` to a file; pull `files/direct/logs/` (`godot.log`, `stall.txt`, `pacing.txt`, `frames/`, `save-guard.txt`) afterwards.

## 4. The lab 8 plan (one ordered list; nothing from the squads' lists is dropped)

**Safety, unchanged from lab 7.** Back up the save tree and Steam's `remote/` and take the save manifest (sha256 of every file, the `.backup` list) first. Every first start of a new arm is on the **copy** of the save tree with `DROIDDECK_DIRECT_SAVE_GUARD=abort;DROIDDECK_DIRECT_USER_DIR=<copy>`; the real tree is used for **one quiet start** only (check x). Steam offline, always; never online. Install the APK in place and check `dumpsys package chat.comb.lanner` (versionCode 19, the signer above). Shim and proxy from this run only (a mismatched pair refuses to talk, by design). Sound off, other apps closed, thermal status and battery temperature noted at the start of every arm. Lab 7's checklist (`lab7-build.md` section 4: mono-init, save time and guard, proxy and shim, host wiring) stays in force for what it covered; this plan adds to it.

Cheap and decisive checks first; a failed step names what to do next.

### (i) The pad (input-2.md section 8, items 1 to 10, except 9)

1. At the game's Steam init: logcat `lanner-steam: Steam sent GameOverlayActivated_t: active 1 ...: not passed to the game` and the proxy log `census: first callback 331 (GameOverlayActivated_t, active 1)` within seconds. **This is the INFERRED step.** Absent and the pad still dead: the cause is elsewhere; send `godot.log`, the census and `logcat -s lanner-steam DirectPad godot`. Also the shim's one line `lanner-steam: Steam Input: as Steam answers; Steam overlay notices: not passed to the game`.
2. The pad at the main menu: flick the swipe pad twice, press A: `godot.log` `CONTROLLER DETECTED: NONE`, the focus moves, A activates. Also the first input shows `native_compat: input events delivered in their own frame (process)` in `godot.log` (the same-frame patch is in this engine).
3. The census at quit: `GetConnectedControllers` about one a second; **`RunFrame` absent**. `RunFrame` in the thousands = Steam lists a controller: do 4.
4. Only if 3 failed: `LANNER_STEAM_INPUT=none` in `direct_env`: `lanner-steam: SteamAPI_ISteamInput_GetConnectedControllers is answered in this process`, census without `RunFrame`, sticks navigate.
5. A/B: `LANNER_STEAM_OVERLAY_NOTICES=pass`: lab 7 again (pad dead, `GetConnectedControllers` 2). A live pad with `pass` means the notice is not the cause.
6. A fight with the pad (select a card with the swipe pad, A, target, A; End Turn): playable. Sticks and triggers: the same-frame patch should remove one frame (input-2 section 6); note if they feel different from the d-pad.
7. Does Steam's own interface (the picture-in-picture window) react to the on-screen pad while Direct is in front? Expected: no.
8. Glyphs: the Steam Deck set; with `DROIDDECK_DIRECT_PAD_DEVICE=0` the Xbox 360 set.
9. Touch still works with the pad shown; returning from the background the pad still works (and the log shows `activity paused` / `resumed`).

### (ii) Save and Quit hang (engine-mem-1.md, "What the lab must do", items 1 to 3 and 8)

1. **Stock.** In a fight, Save and Quit, wait 45 s (two dumps: 10 s and 30 s). Capture `adb logcat -d -s DirectStall`, `stall.txt`, `ps -T`. On the desktop: `python3 tools/direct/engine/symbolize_stall.py stall.txt <engine>/godot.syms` with the syms from this run (build id above). Post the `== threads ==` summary and the full named stacks of the main thread (`VkThread`, most CPU ticks) and every `Thread-N`. If `stall.txt` is empty or missing, say so; `kill -3 <pid>` from the rootfs shell, `adb bugreport`, take `FS/data/anr/`. Read dumps against the `activity paused` lines (section 1.3).
2. `DROIDDECK_DIRECT_LOAD_PUMP=1`, three Save and Quit round trips: hang or not; if it hangs, the dump again.
3. If 2 still hangs: `DROIDDECK_DIRECT_TEX_QUEUE=1`, then (separately) `DROIDDECK_DIRECT_TEX_WARN=0`, one at a time, same capture.
4. With the hang gone (by 2, by 3, or by the overlay in (iii)): lab 4's warm-fight discipline, which lab 7 could not run (feeds (viii)).

### (iii) Textures and memory (engine-mem-1.md items 4 and 5)

1. Read the pack key in logcat `DirectLaunch` (`textures: no ASTC overlay for pack key <key>`).
2. Key `3bade25e6e5f84ec`: push `~/projects/droiddeck/output/direct/engine-mem/overlay/astc-3bade25e6e5f84ec.pck` (sha256 `7dab0eb544684be219c02c54ee226b095ba45a78eabbf808c9475c367bacee33`, 1,047,186,180 bytes) to `<files>/direct/tex/2868840/` through the app's external files folder and the rootfs shell (mode 644), check the sha256 on the phone. **The overlay is local only: never commit, upload or attach it.** Another key: build on the phone with the session idle, from the rootfs shell: `python3 direct_texpack.py build --pack "<game>/SlayTheSpire2.pck" --out-dir <files>/direct/tex/2868840 --threads 4` (push the script; the converter is `/usr/local/bin/droiddeck-ctex-astc`; if it is missing, say so). Record the seconds it prints, battery temperature before and after, and free storage.
3. Start Direct. Capture the `textures: ASTC overlay ...` line, `direct: overlay pack ... mounted`, the count of `converting to RGBA8` lines (expected 0 for BPTC/DXT; any `ASTC_4x4 not supported` line = the driver refused ASTC: stop and report), `dumpsys meminfo` of `:direct` at the menu (`GL mtrack`, PSS), MemAvailable at the menu and its minimum in one fight, screenshots (menu, a card reward screen, a fight) for a visual check against lab 7's.
4. Repeat Save and Quit with the overlay and no other switch (hang or not).
5. **The half-size comparison arm** (overlay off): `DROIDDECK_DIRECT_TEX=off;DROIDDECK_DIRECT_TEX_HALF_ABOVE=1024`: the same memory figures and screenshots.

### (iv) Launch timeline and the logo (engine-mem-1.md item 6)

1. From any start to the menu: all `direct: timeline:` lines from `godot.log`.
2. One start where the screen is tapped once about 2 s after the first frames (during the logo): does the menu come earlier, and by how much? (If it does, the host can send that tap.)
3. Note the first start's time to the menu against the second (the render cache starts empty: check x).

### (v) Pacing arms (pacing-1.md section 10; `settings.save` left at `fps_limit` 60 for every arm; add `DROIDDECK_DIRECT_FRAMELOG=1` to every arm)

Per fight: before the kill `run-as chat.comb.lanner kill -USR2 <pid of :direct>`, pull `files/direct/logs/frames/<stamp>/` and `pacing.txt`; `framelog_report.py <folder> --hz <panel Hz> --window <fight's animation windows>`. Panel state per fight: `dumpsys SurfaceFlinger | grep -iE "active(Mode| display mode)|refresh rate|frame rate override|renderFrameRate"` and `dumpsys display | grep -iE "mActiveModeId|renderFrameRate|refreshRateOverride"`. Lab 7's fight and discipline: one launch a fight, the first fight of a launch excluded, thermal status at arm end, power trace; arms of 4 fights, cool the phone between arms. **No probe during these arms.**

- **R (which request matters; one run; menu idle 90 s per arm, touch injected like lab 7's swipes for the last 30 s; target 60 then 120)**: add `DROIDDECK_DIRECT_FPS_TARGET=60` (then `=120`) and `DROIDDECK_DIRECT_PACER=sleep`, with `DROIDDECK_DIRECT_REFRESH_REQUESTS=` R0 `none`, R1 `rate`, R2 `mode`, R3 `touch`, R4 `surface`, R5 `all`. Read the panel's active mode, the app's render rate or override, `frames.csv` ticks and p99, with and without touch. The smallest set that gives 60 (or 120) with and without touch is the minimal correct set; if `surface` alone is enough, the default requests become `surface,touch`.
- **B (battery 60, fights)**: B0 control `FPS_TARGET=off;DROIDDECK_DIRECT_SWAPPY=2` (lab 7 arm 1); B1 default `FPS_TARGET=60`; B2 `=60;PACER=sleep`; B3 `=60;SWAPPY=2;SWAPPY_INTERVAL=target;PACER=sleep;REFRESH_REQUESTS=none` (and a repeat with all requests); B4 `=60;PACER=vsync;REFRESH_REQUESTS=none`; B5 `=60;PACER=vsync`; B6a, b, c: B5 with `PACER_MARGIN_US=3000`, `6000`, `9000`.
- **P (performance 120)**: P1 `FPS_TARGET=120` (default); P2 `=120;SWAPPY=2;SWAPPY_INTERVAL=target;PACER=sleep`.
- **T (heat; plugged, 10 minutes of fights or menu idle with the fight's scene)**: T1 `FPS_TARGET=120` (governor on); T2 the same with `DROIDDECK_DIRECT_THERMAL=off`. Read `pacing.txt` step lines, battery temperature and thermal status at the end, the power trace. Expect the governor to step to 60 before status 3 and back up after cooling; T2 reproduces lab 7's status 3.
- **U (plug and unplug, default `auto`)**: start plugged, 60 s, `adb shell cmd battery unplug`, 60 s, `adb shell cmd battery reset`: `pacing.txt` shows 120, 60, 120, a `display: asked for ...` after each, and the engine's `direct: frame target now N fps`.
- **F (frame log cost)**: B1 with and without `FRAMELOG=1`: p99, power, `iterations.csv` work p50.
- **H (ADPF, optional)**: B1 with `DROIDDECK_DIRECT_ADPF=1`: power (a rise means the report asks for clocks it does not need), p99, thermal.

**Decision rule.** 60 default = the first of B2, B5, B3 with p99 at or below 20 ms and at least 95 % of frames on exactly two refreshes (one at a 60 Hz panel) across the fight, at power at or below B0's; ties go to the lower press-to-screen age when measured (vi). If R shows `surface` alone is enough, the default requests become `surface,touch`. The thermal thresholds stay the container path's unless T1 steps late (status 3 before a step) or early (a step at status 1).

### (vi) Press-to-screen with the new probe (input-2.md item 9; bench branch `test/lab-8-prep`)

1. At the menu: `tools/bench/direct_latency.py --serial S --out DIR --region 0.36,0.655,0.13,0.09 --input pad:down --input pad:up --count 50`; then `tools/bench/direct_fight.py --with-latency 50` (menu and each fight's start). Debugging tools must be on. Rows `ok`; `toScreen` p50 against the 50 ms target and input-1's 38 ms budget; with the same-frame patch present, and again with `DROIDDECK_NATIVE_INPUT_FLUSH=off` for the one-frame difference. `unreadable` = PixelCopy cannot read the surface: tell D1. `no-change` or false changes: the region animates by itself (see `noise`, `delta`). Values are quantised to display ticks.
2. The probe is the first thing in this build that has never run anywhere (PixelCopy of the Vulkan surface, the broadcast); a failure here is not a failure of the pad.

### (vii) Proxy checks (steam-4.md section 8, items 1 to 6)

1. Proxy log near the top: `SteamClient021 asked for: creating SteamClient023 instead ... (served)`. **No** `Missing interface adapter` line anywhere (lab 7 had three) and no `NOT SERVED` line (if present: the container's Steam does not serve `SteamClient023`; report it, nothing else of this change applies). `STEAMINVENTORY_INTERFACE_V003`, `STEAMVIDEO_INTERFACE_V007` and `STEAMPARENTALSETTINGS_INTERFACE_VERSION001` say `serving the client's, as asked`. Init unchanged (`init kind 0: result 0`).
2. After a game quit: `droiddeckctl guest -- ls /proc` shows **no** `[lanner-steam-ru] <defunct>` within 2 s of the supervisor ending (the agent logs `== agent: reaped adopted orphan pid N`); `proxy reaped` in the launcher log; Steam's `no longer tracking` at the quit (not at the session stop); same after `am force-stop` of the engine.
3. PiP: set PiP auto-enter off and the suspend policy to Never (steam-4 section 3), launch Direct, report whether the window is gone **and whether Steam stayed alive**; separately whether `IsSteamRunning` kept answering.
4. Click a link (credits has one): `IsOverlayEnabled is answered in this process`, the page opens through the engine, no `IsOverlayEnabled` in the proxy census (this is also the overlay/OpenUrl check of (ix)).
5. `SteamAppId=480 steam-init-probe <files>/direct/native/2868840/libsteam_api.so` as the app's uid: `GetAppID 480`, exit 0.
6. Steam offline with no prompt; `proxy reaped` and `no longer tracking` within a second at the quit. `IsSteamInBigPictureMode` is asked (probably answered true by the container's Big Picture Steam): note if the game shows controller prompts.
7. Lab 7's open items stay open: `DROIDDECK_DIRECT_STEAM_PROXY=auto` once after one successful by-hand run (`DirectSteamProxy` in logcat); the census numbers (`IsSteamRunning` about 4 a second); path translation lines; the Mono pre-init lines (`DirectPreInit`).

### (viii) The fair efficiency comparison the owner asked for: Direct against the container, same session

Same session (back to back, same day, same room), same scripted fight (`direct_fight.py` against `run.py`'s `fight` scenario, same seed and card sequence), **the game's fps limit 60 on both** (Direct: `settings.save` at 60 and `FPS_TARGET=60`; Direct may also run `FPS_TARGET=120` as an extra arm, **Direct only: the container's output is fixed at 60 Hz**, so the 120 arm has no container counterpart and must be labelled so). **Panel mode matched**: record the active display mode of each run (`dumpsys SurfaceFlinger`); if Direct's requests put the panel at a different mode from the container's, pin both (`settings put system min_refresh_rate` and `peak_refresh_rate` to the same value, reset afterwards) and say so. **Warm** on both if Save and Quit works ((ii) done): the second fight in one launch, lab 4's discipline. If it does not, compare the **first fight of a fresh launch** on both paths, **three launches each, alternating Direct and container**, and label every number "cold". **Same starting skin temperature** (wait until the battery/skin temperature is within 1 degree of the target; write it down per run). Report per path: watts (power trace), temperature rise over the fight, p99 frame time inside the animation windows, plus p50 and memory; press-to-screen if (vi) works. Direct with the winning pacing arm of (v), with the overlay of (iii) if it passed, and no probe or frame log running (frame log only in the separate F arm).

### (ix) Switches lab 7 did not run

- `DROIDDECK_DIRECT_PREINIT=0`: restores the lab-6 `ModelDb.Init` failure (`=dry` logs only).
- A mistyped `DROIDDECK_DIRECT_USER_DIR` with `DROIDDECK_DIRECT_SAVE_GUARD=abort`: the launch is refused with a message and does not start.
- The overlay / `OpenUrl` credits link (with (vii)-4).
- `DROIDDECK_DIRECT_STEAM_PROXY=auto` (with (vii)-7).

### (x) The save tree afterwards

After one quiet start on the real tree (the only one), compare the save-tree manifest: every sha256 unchanged, no new `.backup` outside the active profile, and **no new files under `shader_cache/` or `vulkan/`** (they live in `<files>/direct/cache/2868840/render/` now, which should hold both). `DirectSaveGuard` at exit: `OK at exit: 0 files in profiles other than the active one`.

## 5. Build and CI

| workflow | run | result |
|---|---|---|
| Direct engine build | 46469182396 (f83a7f679) | green: save-time regression, pacing tests, Android arm64 engine + aar + kit (with the new input/pacing/frame-log assertions), host compile and 96 unit tests, desktop (stall/timeline, texture path, C# game from the Direct folder, pacing limiter cases) |
| Direct Steam shim and proxy | 46469182398 (f83a7f679), 46479408619 (315f12f74) | green on x86_64 and arm64 both times |
| Direct pre-init | 46469307861 | green (workflow_dispatch; its paths are not touched by this branch) |
| Native engine bench | 46469182276 | green (triggered by the new `tools/native-engine/inputtest` and patch files) |
| Build APK, first try | 46474355419 (0a77da54c) | **failed in "Python and native regression tests"**: `test_pipewire_helper.test_start_waits_for_the_socket_and_stop_ends_both_daemons`, twice. Cause: the leftovers' `test_adopted_orphans_are_reaped...` sets `PR_SET_CHILD_SUBREAPER` on the test process and never clears it; a later test in the same process then has its daemons adopted by the test process and left as zombies (`kill -0` still succeeds). Reproduced locally (`test_droiddeck_agent` before `test_pipewire_helper`: error; the other order: ok). Fixed in 315f12f74 (`addCleanup` clears the flag). Not an infrastructure flake |
| Build APK | **46479409535** (315f12f74), `direct_engine_run=46469182396` | **green** |

APK checks: `package chat.comb.lanner versionCode 19 versionName 0.7.1`; signer SHA-256 `a40da80a59d170caa950cf15c18c454d47a39b26989d8b640ecd745ba71bf5dc`; `lib/arm64-v8a/libgodot_android.so` has build id `d0213b7d3daf7213`, the engine run's library and the first line of `godot.syms`; strings present in it: `DROIDDECK_DIRECT_CTIME_FLOOR`, `DROIDDECK_DIRECT_FPS_TARGET`, `DROIDDECK_DIRECT_FRAMELOG`, `DROIDDECK_DIRECT_SWAPPY_INTERVAL`, `DROIDDECK_DIRECT_STALL_DUMP`, `DROIDDECK_DIRECT_OVERLAY_PACKS`, `DROIDDECK_DIRECT_LOAD_PUMP`, `DROIDDECK_DIRECT_RENDER_CACHE_DIR`, `DROIDDECK_NATIVE_INPUT_FLUSH` and **`input events delivered in their own frame`** (the same-frame patch's marker); `assets/direct/kit.zip` holds `Lanner.Direct.PreInit.dll`; `assets/direct/managed/` has `Steamworks.NET.dll`, `Steamworks.NET.LICENSE.txt`, `managed.json`.

Hashes (`~/projects/droiddeck/output/lab8/ci/SHA256SUMS`): bionic shim `847326b2dfe9...5bab56` (lab 7: `42069349...57e3`, **changed**, protocol hash the same), proxy `ea217b07bc54...17465f` (lab 7: `4a39b179...cc06`, changed), `lanner-steam-run` `f5c965cace3e...9143b6` (unchanged), `libgodot_android.so` `b2ab9aec2198...f9aa`; full values in the file.

## 6. Not done / known

- Nothing in this build has run on a phone. The stall watchdog's Mono step (`mono_pmip_u` from a thread Mono does not know), the probe's `PixelCopy`, the host-started proxy, the pacing arms and the overlay on the phone's GPU are unverified.
- The ASTC overlay under `~/projects/droiddeck/output/direct/engine-mem/overlay/` is local and stays so.
- The container-side wiring of D4's same-frame patch (`native-engine-build.yml`, `Experiments.kt`, `droiddeck-game-env`) is still on `direct/input` only.
