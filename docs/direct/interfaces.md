# Lanner Direct: interfaces between the squads

Each squad appends its own section; merge by keeping every section.

## Engine and host (D1)

Background: `docs/direct/engine-1.md`. Code: `tools/direct/engine/` (build), `app/src/main/java/com/droiddeck/launcher/direct/`
and `app/src/direct/` (host). Everything below is what the engine and the host activity provide or expect; the lab
can check each row from `logcat -s DirectLaunch DirectEngine DirectPad godot` and the engine log
(`<files>/direct/logs/godot.log`).

### The launch folder (one per game)

`<files>` = `/data/user/0/<package>/files` (`Context.getFilesDir()`, the app's own uid; plain files, no proot, no
SAF). `DirectLaunchActivity` rebuilds `<files>/direct/launch/<appid>/dotnet/` whenever one of its inputs changes
(names, sizes and times of the kit, the game's data folder, the AOT folder and the native folder) and the engine is
started with `DROIDDECK_DIRECT_DOTNET_DIR` pointing there. It holds:

| From | What | Notes |
|---|---|---|
| `<files>/direct/kit/` (unpacked from the APK's `assets/direct/kit.zip`) | `libmonosgen-2.0.so`, `libSystem.*.so`, the .NET 9 framework assemblies (Mono flavour), stock `GodotSharp.dll` | Runtime pack `Microsoft.NETCore.App.Runtime.Mono.android-arm64` **9.0.23**; `kit.json` names it |
| the game's `data_sts2_windows_x86_64/` beside the pack | the game's managed assemblies, made portable (PE machine relabelled to arm64, Windows ReadyToRun code dropped so the image is plain IL) | MVIDs are not changed: only PE/COR header fields are written |
| `<files>/direct/aot/<appid>/` | **D2:** every `<Assembly>.dll.so` whose `<Assembly>.dll` is in the folder | hard links where possible |
| `<files>/direct/native/<appid>/` | **D3:** every `*.so`, by its own name | the only way a Steam library gets in |
| the game's `<asm>.runtimeconfig.json` | `direct.properties` (`key=value`), handed to the runtime at start | plus anything the host adds |
| the kit | `Lanner.Direct.PreInit.dll`, our pre-init assembly (GPLv3, no game code; docs/direct/mono-init-1.md) | when it is there, `direct.properties` gets `STARTUP_HOOKS=Lanner.Direct.PreInit` and the runtime runs it before any game code: on Mono it reorders the game's generated model list so `ModelDb.Init` works; on CoreCLR it does nothing. `DROIDDECK_DIRECT_PREINIT=0` in `direct_env` composes an empty `STARTUP_HOOKS` (off), `=dry` only logs. Logcat tag `DirectPreInit` |

### For D2 (ahead-of-time compiled managed code)

- **Runtime:** Mono (`libmonosgen-2.0.so`), the runtime Godot 4.5.1's Android export uses. Not CoreCLR, not
  NativeAOT. Started through Mono's CoreCLR-compatible hosting calls (`coreclr_initialize` /
  `coreclr_create_delegate` exported by libmonosgen) with `TRUSTED_PLATFORM_ASSEMBLIES` = every `*.dll` in the
  launch folder by full path, so every assembly is **mapped from its file** (not fed as bytes).
- **Format:** Mono AOT images, one shared library per assembly, named `<Assembly>.dll.so` (for example
  `sts2.dll.so`, `GodotSharp.dll.so`, `System.Private.CoreLib.dll.so`), produced by the `mono-aot-cross` of the
  **same runtime pack version (9.0.23, android-arm64)**, for `aarch64-linux-android`, linked against bionic
  (`-Wl,-soname` free; no glibc). Mono loads an image only if it was built from the same assembly (MVID match) by
  the same runtime build; a mismatch is skipped silently (falls back to JIT), so check the log.
- **Input to compile:** the assemblies **as they are in the launch folder** (`<files>/direct/launch/<appid>/dotnet/*.dll`),
  i.e. after DirectCompose has made them portable, plus the kit's framework. Building from the desktop copy of the
  same game version gives the same MVIDs (header edits only) and is fine.
- **Where to put them:** `<files>/direct/aot/<appid>/` (for Slay the Spire 2: `<files>/direct/aot/2868840/`). The
  next launch links them into the launch folder.
- **Mode:** default is Mono's normal mode: use an image where there is one, JIT the rest. For full-AOT or
  interpreter experiments set, per launch, `DROIDDECK_DIRECT_MONO_AOT_MODE=<MonoAotMode number>` and
  `DROIDDECK_DIRECT_MONO_OPTIONS="<options for mono_jit_parse_options>"` (through
  `--es direct_env "K=V;K=V"`). Mono's own `MONO_LOG_LEVEL=debug MONO_LOG_MASK=aot` shows which images load.
- **Acceptance:** with `MONO_LOG_MASK=aot`, logcat shows `AOT: image '.../sts2.dll.so' found` (or similar) for each
  image placed, none rejected; `godot.log` shows `direct: starting the runtime with N assemblies`.

### For D3 (Steamworks proxy shim)

- **Library name follows the managed assembly, and the assembly must be the Linux build** (docs/direct/steam-2.md): the
  Windows depot's Steamworks.NET.dll (imports `steam_api64`) packs callback structs to 8 bytes, which Valve's Linux
  library and the shim do not, so callbacks with 64-bit members (leaderboard upload, multiplayer connection state,
  lobby creation, workshop item installed) are misread. Direct therefore composes with Steamworks.NET 2024.8.0's Linux
  build (imports `steam_api`, packs to 4). **That file now ships in the Lanner APK** (Direct builds only, as
  `assets/direct/managed/Steamworks.NET.dll` + `Steamworks.NET.LICENSE.txt` + `managed.json`, MIT, third party): at every
  launch `DirectManaged` copies it to `<files>/direct/managed/<appid>/Steamworks.NET.dll` (replacing any file there), the
  composer replaces the game's own copy with it, and the host refuses to start unless the copy and the composed assembly
  match the sha256 the build recorded (`BuildConfig.DIRECT_STEAMWORKS_NET_SHA256`; release 2024.8.0). Nothing to push for
  the assembly; D3's part is the shim, installed as `libsteam_api.so`. The launch activity refuses to start
  when the composed assembly binds a name for which the native folder has no `lib<name>.so`.
- **Where:** `<files>/direct/native/<appid>/libsteam_api.so` (Slay the Spire 2: `<files>/direct/native/2868840/`;
  `libsteam_api64.so` is still accepted, for the depot's own Windows assembly, which is only good for a first look at the
  Steam dialog). `DirectLaunchActivity` refuses to start without one (the game cannot get past Steam init without one; only
  `--ez direct_allow_no_steam true` starts anyway, to see the game's own Steam error dialog).
- **How it is loaded:** by the .NET runtime's P/Invoke resolution, from `NATIVE_DLL_SEARCH_DIRECTORIES` = the
  launch folder (and `DROIDDECK_DIRECT_NATIVE_DIRS`, colon separated, searched first). It is `dlopen`ed into the
  `:direct` process (uid of the app, untrusted_app SELinux domain, bionic, arm64-v8a; link with `-Wl,-z,max-page-size=16384` so it
  also loads on 16 KB page kernels).
  Symbols are resolved lazily per call: an absent symbol is an `EntryPointNotFoundException` in the game only
  when that function is first called.
- **Symbols:** the flat Steamworks C API that Steamworks.NET binds (`SteamAPI_*`, `SteamInternal_*`,
  `SteamAPI_ISteam*_*`, `SteamAPI_ManualDispatch_*`), with Valve's signatures. The first calls the game makes
  (seen on the desktop proof) are `SteamAPI_IsSteamRunning`, then `SteamInternal_SteamAPI_Init(const char
  *versions, char *err)` (returns `ESteamAPIInitResult`; 0 = OK); on failure it retries twice 100 ms apart and
  shows its "Steam Error!" dialog. Which of the ~965 flat functions the game reaches after that is D3's survey.
- **Environment the engine sets:** `SteamAppId` and `SteamGameId` = the app id. Nothing else of Steam's. **For the shim (steam-3):**
  `LANNER_STEAM_SOCKET=<files>/linuxfs/tmp/lst.sock` (the proxy's socket as Android sees it), `LANNER_STEAM_ROOT_PREFIX=<files>/linuxfs`
  (the container's `/`: Steam's paths in answers, and the game's paths to Steam, are translated through it; `LANNER_STEAM_PATH_MAP=guest=android:...`
  for libraries bound elsewhere), `LANNER_STEAM_CONNECT_WAIT_MS=10000` while the proxy may still be starting. Optional:
  `LANNER_STEAM_CACHE=0`, `LANNER_STEAM_IS_RUNNING_TTL_MS`, `LANNER_STEAM_CALL_TIMEOUT_MS`, `LANNER_STEAM_PUMP_BUDGET_US`.
- **The proxy is started by `lanner-steam-run`, not bare** (steam-3 section 3): `droiddeckctl guest -- /opt/lanner-steam/lanner-steam-run --detach
  --app <id> --socket /tmp/lst.sock --lib /opt/lanner-steam/valve/libsteam_api64.so --proxy /opt/lanner-steam/lanner-steam-proxy --wait-ms 90000
  --log /tmp/lanner-steam-<id>.log` (returns when the proxy listens; the supervisor reaps the proxy and exits with the game; stop early with
  `lanner-steam-run --stop --socket /tmp/lst.sock`; `--watch-pid <engine pid>` ties it to the engine process). A bare detached proxy left a zombie
  that Steam counted as the running game.
- **Threads:** on Android Godot's main loop (and so the game's `_Process` and its Steam calls) runs on the engine's
  render thread started by the Java host, not on the Android UI thread; .NET tasks may call from thread-pool
  threads too (not yet checked). Make the shim thread safe.
- **Never:** no ownership, user, ticket or DLC answers invented by the shim; it proxies the real client.

### For D4 (input)

- **Pad entry point (I2, done):** `PadBridge.setPadSink(DirectPad)`: the merged on-screen/physical pad state goes
  to `GodotLib.joyconnectionchanged / joybutton / joyhat / joyaxis` on the thread the touch arrived on, no queue.
  Device id 15, buttons in Godot's standard indices (Godot's "Default Android Gamepad" mapping applies).
- **Timing hook:** `DirectPad.onEvent(kind, index, value, monotonicNs)` is called with `System.nanoTime()`
  (CLOCK_MONOTONIC, the clock `DROIDDECK_NATIVE_LOG_TIME` prints) immediately before each engine call. Set it from
  `DirectEngineActivity.addPad`. Real touch events on the game's surface go through Godot's own
  `GodotInputHandler` (in the aar); their `MotionEvent.getEventTimeNanos()` is the same clock.
- **I1 (done when D4's branch is merged):** `apply_patches.sh` applies `tools/native-engine/patches/input_same_frame.py`
  whenever it exists, and the host sets `DROIDDECK_NATIVE_INPUT_FLUSH=process`.
- **I3 (done):** the pad's name is `Lanner on-screen pad (Xbox 360 layout)`.
- **I6/I7 (switches present; the pacing squad changed the default, docs/direct/pacing-1.md):** `DROIDDECK_DIRECT_SWAPPY=off|0|1|2`,
  `DROIDDECK_DIRECT_SWAPCHAIN_IMAGES`, `DROIDDECK_DIRECT_FRAME_QUEUE`; each logs `direct: ...` once. With a frame target (the host default) Swappy is `off`
  (the host sets it; `direct_env` wins) because Swappy's swap interval is reset to the refresh period at every swapchain creation and its refresh period is
  the app's render rate, pacing-1.md 1.3. The cap's sleep is still at the end of the iteration, now phase-locked to the refresh grid when the display
  refreshes at least twice as fast as the target (`DROIDDECK_DIRECT_PACER=auto`).
- **I8 (first step, pacing squad, off by default in effect until the lab):** `DROIDDECK_DIRECT_PACER=auto|vsync|sleep`: an `AChoreographer` thread learns the refresh grid
  (frame-timeline deadlines on Android 13+, vsync times before) and the frame start is phase-locked to it; not yet measured on a phone.
- **Open:** I4 (timestamp side channel in the engine; the frame log gives present-call times, not input ages), I5 (`VK_GOOGLE_display_timing`), I8 (Choreographer phase
  lock), I9 (unbuffered dispatch on Godot's view), I10 (focus) are not built yet.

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
| S1 | (**see "Input with Steam present" below: lab 7 showed the game's controller step is gated before this matters**) `ISteamInput` answered by the real client as it is: with no controller attached to Steam in Direct (Lanner does not feed the fake Steam Deck there), `GetConnectedControllers` returns none and the game uses Godot's joypad by itself. Nothing to fake | Removes Steam Input from the press path |
| S2 | If S1 ever returns a controller, the game calls `RunFrame` and one `GetDigitalActionData` per action every frame (about thirty synchronous calls): they must not each cost a socket round trip (batch per `RunFrame`, or answer from a snapshot taken at `RunFrame`) | Main-thread time and one more poll in the press path |
| S3 | **Done in two steps (S4 for the call, input-2 for the callback):** The overlay reports closed (`ISteamUtils::IsOverlayEnabled`, and no `GameOverlayActivated_t` with active set) unless Steam's overlay is really shown | The game stops reading the pad while the platform overlay is open |
| S4 | **Done (steam-3 sections 5 and 6):** the shim answers `IsOverlayEnabled` and `BOverlayNeedsPresent` false, the `ActivateGameOverlay*` calls and the overlay-notification setters do nothing, and the Steam on-screen keyboards report false, all in the game process (17 functions, listed in the doc and in a test). The lab saw `IsOverlayEnabled` true through the proxy | S3, and the game's own fallbacks (open a link, invite) run instead of a Steam panel nobody can see |
| S5 | **Done (steam-3 section 2):** `IsSteamRunning` (250 ms) and `GetHSteamPipe` (per init) are answered from a cache in the shim; the per-frame Steam cost is one callback pump | 2 synchronous round trips per frame removed |
| S6 | **Done (steam-3 section 4):** paths Steam returns (`GetItemInstallInfo`, `GetAppInstallDir`, the Steam Input glyph files, ...) and paths the game gives Steam (`SetInputActionManifestFilePath`, screenshots, UGC upload) are translated between the container's and Android's view through `LANNER_STEAM_ROOT_PREFIX` / `LANNER_STEAM_PATH_MAP`. **D1/the host must set them** | the game's workshop folder and Steam Input glyphs open |
| S7 | **Done (steam-4 section 1):** the game's `ISteamClient` is created by the proxy as `SteamClient023` (the layout of the library's flat `GetISteam*` thunks), whatever version the game asks for; the library's own `SteamClient()` is a 017 and must never be handed out. Nothing to set | the init-time fetches (Music, HTMLSurface, Inventory, Video, ParentalSettings, Parties) run the method they name; no `Missing interface adapter` line |
| S8 | **Lab setting (steam-4 section 3):** the picture-in-picture window over the game is Lanner's own session activity auto-entering Android PiP. To keep it off: "Automatically enter PiP" off and the Steam session's suspend policy "Never", before the session starts. Not coded: the host cannot yet tell whether a session without PiP is suspended under Direct | the window stops covering the fight, if the session stays alive |
| S9 | **Done (steam-4 section 2):** the guest agent reaps the daemons it adopts as a subreaper (the detached launcher supervisor); the launcher cannot. Needs the new APK (the agent is in the container overlay) | no `<defunct>` supervisor until the session stops |

### A Direct launch with Steam: the sequence (lab 7)

Steam lives in the container; the game is an Android process. Two programs have to be up in a fixed order, and three settings connect them
(the host sets two as defaults, `DirectEngine.environment`):

| setting | value | set by |
|---|---|---|
| socket, container side | `lanner-steam-run --socket /tmp/lst.sock` | the launch command below (`DirectEngine.GUEST_STEAM_SOCKET`) |
| `LANNER_STEAM_SOCKET` (engine environment) | `<files>/linuxfs/tmp/lst.sock`, the same file seen from Android | host default when a shim is installed; `direct_env` overrides |
| `LANNER_STEAM_ROOT_PREFIX` (engine environment) | `<files>/linuxfs`, from `Context.getFilesDir()` (on the lab phone `/data/user/0/chat.comb.lanner/files/linuxfs`) | host default when a shim is installed; `direct_env` overrides (an empty value turns translation off) |

By hand (the default; the lab does this):

1. A container session is running (`droiddeckctl start ...`) and Steam is logged in offline as in lab 6; the files of `direct-steam-arm64` are in the
   guest at `/opt/lanner-steam/` (`lanner-steam-run`, `lanner-steam-proxy`, `valve/libsteam_api64.so` with Valve's library beside it) and the
   bionic shim from `direct-steam-x86_64` is `files/direct/native/2868840/libsteam_api.so`.
2. Start the proxy, detached, and wait for it to listen (exit 0, one line with the proxy pid; well under a second):
   `droiddeckctl guest -- /opt/lanner-steam/lanner-steam-run --detach --app 2868840 --socket /tmp/lst.sock --lib /opt/lanner-steam/valve/libsteam_api64.so --proxy /opt/lanner-steam/lanner-steam-proxy --wait-ms 90000 --log /tmp/lanner-steam-2868840.log`.
   (`--watch-pid <engine pid>` is optional; the host does not know the `:direct` pid before it starts, so the by-hand sequence relies on `--wait-ms` and on the proxy stopping
   when the game's connection closes.)
3. Start Direct: `am start -n chat.comb.lanner/.direct.DirectLaunchActivity --es direct_app_id 2868840 --es direct_env "..."`. Nothing about the socket or the path prefix is needed in `direct_env` any more.
4. After the session: `/tmp/lanner-steam-2868840.log` ends with `proxy reaped`; to stop early, `droiddeckctl guest -- /opt/lanner-steam/lanner-steam-run --stop --socket /tmp/lst.sock`.

With the host doing it (`DROIDDECK_DIRECT_STEAM_PROXY=auto` in `direct_env`; default off; **not run on a phone**): `DirectLaunchActivity` (main process, where the
container session and its guest agent are) runs the command of step 2 through the same guest agent `droiddeckctl guest` uses, before it starts the engine, and refuses the
launch with the launcher's reason if the proxy does not come up, if there is no running session, or if Setup > Diagnostics > Debugging tools is off. A watcher thread then
waits for the `chat.comb.lanner:direct` process to appear and to end and runs `--stop`. Layout overrides: `DROIDDECK_DIRECT_STEAM_PROXY_DIR` (default `/opt/lanner-steam`),
`DROIDDECK_DIRECT_STEAM_PROXY_WAIT_MS` (default 90000). The proxy cannot be given the engine's pid this way (it is not known yet); the watcher replaces `--watch-pid`.

### Input with Steam present (input-2, branch `direct/pad-steam`)

Background, evidence and the lab checklist: `docs/direct/input-2.md`. What each side provides and expects:

| who | what | default | switch (`direct_env` unless said) | log line to look for |
|---|---|---|---|---|
| shim | `GameOverlayActivated_t` (callback 331) is **not handed to the game**: Steam sends it about the proxy process, and the game stops reading every controller and hotkey while its flag is set | drop | `LANNER_STEAM_OVERLAY_NOTICES=pass` (lab 7's behaviour) | `lanner-steam: Steam sent GameOverlayActivated_t: active N, ...: not passed to the game` (first 8 and every change) |
| shim | `ISteamInput::GetConnectedControllers` answered 0 in the game process, so the game stays on Godot's joypad even if the container's Steam lists Lanner's virtual controller; every other `ISteamInput` call still goes to Steam | **off** (Steam answers) | `LANNER_STEAM_INPUT=none` | `lanner-steam: SteamAPI_ISteamInput_GetConnectedControllers is answered in this process, not by Steam` |
| shim | the state of both switches, once, at the first init | | | `lanner-steam: Steam Input: as Steam answers; Steam overlay notices: not passed to the game` |
| proxy | callbacks counted by number with the census | with `LANNER_STEAM_CENSUS=1` (launcher `--env`) | | `census: first callback 331 (GameOverlayActivated_t, active N)`, `census: N of callback ID` at exit |
| host | the pad's joypad number (the game names its glyph set after joypad 0 only) | 15 | `DROIDDECK_DIRECT_PAD_DEVICE=0..15` | `DirectPad: on-screen pad connected as joypad N` |
| host | press-to-screen probe: agent method `direct-latency` (main process, Debugging tools on) → in-app broadcast `<package>.direct.PAD_PROBE` → `DirectPadProbeRunner` in `:direct` (`DirectPad.probe`, `PixelCopy` of the game's surface) → answer file `<files>/direct/probe/<id>.json` | idle | request `{"inputs":["pad:down","pad:up"],"region":[x,y,w,h],"count":1..20,"gapMs","holdMs","watchMs","first"}` | `DirectProbe: press id=... n=... input=pad:down t=<CLOCK_MONOTONIC ns>`, `DirectProbe: result ... status=ok change=<us>` |
| bench (`test/lab-8-prep`) | `tools/bench/direct_latency.py` (probe rows + `dumpsys SurfaceFlinger --latency` of the game's layer → `toScreen`), `direct_fight.py --with-latency N`, per-fight `pad` record | | | `latency-<name>.json`, `summary.json` |

Rules kept: the shim still proxies every account-related call; the protocol hash is unchanged (`c0d71612b84539c7`), so shim and proxy of
lab 7 and of this branch mix. **Open for the engine squad:** `tools/native-engine/patches/input_same_frame.py` is not on `direct/lab7`,
so I1 is not in the Direct engine (no `native_compat: input events delivered in their own frame` line in lab 7's log); sticks and
triggers pay one frame until it is merged from `direct/input`. **Open for D3:** if Steam Input end to end is ever wanted (option A),
the proxy needs a focused window in the container session first, then one round trip per `RunFrame` instead of 41.

### What D4 provides

- `tools/native-engine/patches/input_same_frame.py` and its test (`InputSameFramePatchTest`).
- `tools/native-engine/inputtest/`: a scene, a virtual pad and an analysis that show, for any Godot 4.5.1
  binary, which frame answers a press; D1 can run it on the Android build with a real pad or `adb shell input`.
- The lab matrix for the current path (lab request "where the 3-4 frames of input delay go").

## Frame target, display requests, thermal governor, frame log (pacing squad)

Background and evidence: `docs/direct/pacing-1.md`. Contract between the host (Kotlin, `app/.../direct/DirectPacing.kt`, `app/src/direct/.../DirectPacingHost.kt`) and the engine
(`tools/direct/engine/patches/direct_pacing_target.py`, `direct_framelog.py`, sources in `tools/direct/engine/pacing/`).

| Direction | Interface | Notes |
|---|---|---|
| host to engine, at launch | environment `DROIDDECK_DIRECT_FPS_TARGET=<n>` (0 = none), `..._FPS_CLAMP=force\|min\|off`, `..._PACER`, `..._PACER_MARGIN_US`, `..._SWAPPY`, `..._SWAPPY_INTERVAL=target`, `..._ADPF`, `..._FRAMELOG=<folder>`, `..._FRAMELOG_FRAMES`, `..._FRAMELOG_SIGNAL` | `DirectLaunchActivity` resolves the user's `direct_env` and the power state with `DirectPacing.launch`; user-set keys stay theirs, `FPS_TARGET` is always the number |
| host to engine, at run time | JNI `com.droiddeck.launcher.direct.DirectPacingNative.nativeSetTarget(int)` and `nativeFlushFrameLog()`, exported from `libgodot_android.so` (in `direct_pacing.cpp`: a member of a static library nothing references is not linked) | `check_so.sh` checks both exports. The main loop applies a new target at its next frame (limiter, Swappy interval); the display requests are the host's |
| host internal | `DROIDDECK_DIRECT_FPS_PROFILE=auto\|performance\|battery\|fixed\|off`, `..._PERFORMANCE_FPS`, `..._BATTERY_FPS` | set by the launcher for the activity; `fixed` carries its rate in `FPS_TARGET` |
| engine to host | `Engine.MaxFps` reads back the target (the game sees the override); logcat/`godot.log` lines `direct: frame pacing: ...`, `direct: frame target now N fps ...`, `direct: vsync pacer on/off ...`, `direct: frame log on (<folder>)` | |
| host to lab | `<files>/direct/logs/pacing.txt` (every target decision and display request, epoch ms + elapsedRealtime), `<files>/direct/logs/frames/<stamp>/{frames.csv,iterations.csv}` | `frames.csv` is the bench's shape; `tools/direct/engine/framelog_report.py` reads both |
| for D4 (input) | the frame log's present times and the iteration begin/work-end times are on `CLOCK_MONOTONIC`, the clock of `DirectPad.onEvent`'s `monotonicNs` | the starting point for I4's `flush` and `present` ages; the display end (I5) is not there |

## Engine memory, textures and diagnostics (squad engine-mem; docs/direct/engine-mem-1.md)

- **ASTC overlay pack.** `<files>/direct/tex/<appid>/astc-<key>.pck` (+ `.json`), built by `tools/direct/tex/direct_texpack.py build` on the owner's desktop
  or in the phone's rootfs, never published. `<key>` = first 16 hex digits of the SHA-256 of the game pack's directory (`direct_texpack.py key`,
  `DirectTex.packKey`: the two must agree, tests on both sides hold the same fixture). The host mounts it only under that name
  (`DROIDDECK_DIRECT_OVERLAY_PACKS`), so a game update turns it off by itself. `DROIDDECK_DIRECT_TEX=off` ignores it. Anything else that wants a file
  of the game's pack replaced without writing to it can use `DROIDDECK_DIRECT_OVERLAY_PACKS` too (`:` separated, later packs win).
- **Stall dump.** `<files>/direct/logs/stall.txt` and logcat tag `DirectStall`, written by the engine when no frame finishes for
  `DROIDDECK_DIRECT_STALL_DUMP` seconds (host default 10). Name it with `tools/direct/engine/symbolize_stall.py` and the engine artifact's `godot.syms`.
  The dump signals every thread once (a free real-time signal, chosen at start; interrupted calls restart).
- **Timeline.** `direct: timeline: +<s> <mark> | <counters>` lines in `godot.log` (host default on). Other squads can add a mark with
  `direct_diag::mark("...")` or a counter scope with `direct_diag::Scope` (`core/direct_diag.h` in the patched tree).
- **Render caches.** `DROIDDECK_DIRECT_RENDER_CACHE_DIR` (host default `<files>/direct/cache/<appid>/render`): the engine's `shader_cache/` and
  `vulkan/pipelines.*.cache`. Direct no longer writes either into `user://`.
- **Engine patches added** (each its own file under `tools/direct/engine/patches/`): `direct_diag.py` (+ `../src/direct_diag.{h,cpp}`),
  `direct_tex.py`, `direct_overlay_packs.py`, `direct_load_pump.py`, `direct_render_cache_dir.py`. They touch `main/main.cpp` (marks, frame tick),
  `core/io/resource_loader.cpp`, `core/config/project_settings.cpp`, `servers/rendering/rendering_device.cpp`,
  `servers/rendering/renderer_rd/renderer_compositor_rd.{h,cpp}`, `servers/rendering/renderer_rd/storage_rd/texture_storage.cpp` and
  `scene/resources/compressed_texture.cpp`; a patch from another squad with an anchor in the same lines needs a look when the branches meet.
