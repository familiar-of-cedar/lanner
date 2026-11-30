# Lanner Direct, engine 1 (squad D1): Godot 4.5.1 + .NET as an Android process

Issue #14. Branch `direct/engine`. Goal: Slay the Spire 2 (Godot 4.5.1, C#) runs as a real Android process of
Lanner on the Pixel 10a, drawing to its own SurfaceView on the system Mali Vulkan driver, instead of
container + Xwayland + gamescope + Vulkan bridge. No phone was used for anything in this document; every
statement about the phone is marked as not yet checked.

Interfaces for D2 (AOT), D3 (Steamworks proxy) and D4 (input): `docs/direct/interfaces.md`.

## State

| Piece | State | Evidence |
|---|---|---|
| Android arm64 engine library | builds, scripted, local and CI (run 46358768620: engine, aar, kit, host compile + tests, desktop C# run all green) | `libgodot_android.so` 71.6 MB stripped, `check_so.sh` ok (milestone 1 on #14) |
| Godot's Java half (aar) | builds from the same patched tree | `godot-lib.template_release.aar`, FileProvider and `libc++_shared.so` removed |
| .NET kit for android-arm64 | builds (public NuGet packs only) | Mono 9.0.23, 194 files, `kit.json` |
| Host activity in Lanner | written, compiles against the aar, unit tests pass, merges into the APK (no duplicate classes, one `libc++_shared.so`) | `:app:compileDebugKotlin`, `:app:checkDebugDuplicateClasses`, `:app:mergeDebugNativeLibs`, `DirectComposeTest` 9/9, `ExperimentsTest` 12/12 |
| Desktop proof (same source + patches, linux-x86_64) | boots the game's pack to its own "Steam Error!" dialog without Steam | milestone 2 on #14, screenshots under `output/direct/engine/proof/` (outside the repo) |
| Android emulator (x86_64) | engine builds for x86_64 (`check_so` ok); the emulator itself was not usable here | "Emulator result" below |
| Steamworks.NET (Linux build) in the APK | wired (integration squad): asset + licence + recorded sha256, host copies and checks it | "Steamworks.NET asset" below; `DirectManagedTest` 9/9 |
| `direct/steam-packing` (D3's fix A) | merged into this branch (fast-forward) | CI: see "Integration state" below |
| D4's input patch in the Android library | merged on branch `direct/integration` and compiled by CI | "Integration state" below |
| On the phone | nothing yet (phone unreachable during this work) | lab request below |

## Build (deliverable 1)

```
tools/direct/engine/build.sh android-arm64     # libgodot_android.so + godot.syms + libc++_shared.so
tools/direct/engine/build.sh android-x86_64    # the same for the emulator
tools/direct/engine/build.sh aar               # Godot's Java library from the ABIs built before
tools/direct/engine/build_kit.sh android-arm64 # the .NET kit
tools/direct/engine/build.sh linux-x86_64      # desktop template, same source + patches, for the proof
DIRECT_KIT_CORECLR=1 tools/direct/engine/build_kit.sh linux-x64
```

- Godot 4.5.1-stable, commit `f62fdbde15035c5576dad93e586201f4d41ef0cb` (checked), `template_release`,
  `module_mono_enabled=yes`, `swappy=yes` (godot-swappy 2025-01-31 zip), NDK **28.1.13356709**, single compilation
  unit, SCons cache in `$DIRECT_WORK/scons-cache`. Cold arm64 build: 4 min 6 s at 6 jobs on this desktop.
- The library is linked unstripped so `godot.syms` (the map `DROIDDECK_NATIVE_PROF` reads, 133,765 symbols) can be
  written, then stripped, as `native-engine-build.yml` does for the container engine.
- `check_so.sh`: AArch64, dependencies only bionic system libraries + `libc++_shared.so`, JNI entry points
  exported, native_compat, `vkCreateAndroidSurfaceKHR`, Swappy and the Direct switches present.
- CI: `.github/workflows/direct-engine-build.yml`, on pushes to `direct/**` that touch the engine or host, and by
  hand. Job `android` builds the library, aar and kit, uploads one artifact `direct-engine-android-arm64`
  (no game files, no Steam library; the workflow checks), then compiles the host against it and runs the Direct
  unit tests. Job `desktop` builds the linux-x86_64 template and runs a public C# test project
  (`tools/native-engine/bench`) from a composed Direct folder. The existing "Build APK" workflow is unchanged
  unless dispatched with `direct_engine_run=<run id>`, which puts that run's engine and kit into the APK
  (and needs NDK 28 for the app, which `app/build.gradle` checks).

### Which runtime runs C# on Android in Godot 4.5 (for D2)

**Mono.** Godot 4.5.1's Android export loads `libmonosgen-2.0.so` from the APK (by bare name) and starts it through
the CoreCLR-compatible hosting entry points that libmonosgen exports (`coreclr_initialize`,
`coreclr_create_delegate`); it does not use hostfxr. Stock, it feeds every assembly to Mono as bytes read out of
`res://.godot/mono/publish/<arch>/` inside the pack, JIT by default. The kit here is
`Microsoft.NETCore.App.Runtime.Mono.android-arm64` 9.0.23 (the .NET 9 SDK's current one; the game targets .NET 9).

What that means for D2: ahead-of-time code for this runtime is **Mono AOT** (`mono-aot-cross` from the same
runtime pack version), as `<Assembly>.dll.so` images beside the assemblies; CoreCLR ReadyToRun images (what the
game's Windows assemblies carry, and what `native-r2r` builds for the container) are not used by Mono, and
DirectCompose strips that code so the files are plain IL. NativeAOT is not an option with Godot 4.5's loader.
Because stock Godot loads assemblies as bytes (no path), Mono could not find AOT images at all; the Direct patch
`direct_dotnet_dir.py` fixes that by starting the runtime with the assembly files by path.

### Patches: fate of each on Android

Container-engine patches (`tools/native-engine/patches/`, applied in `native-engine-build.yml` order by
`tools/direct/engine/apply_patches.sh`):

| Patch | Android | Why |
|---|---|---|
| `csharp_compat_classes.py` | kept | the game's C# must reach the Spine/FMOD stand-ins as it did the GDExtensions |
| `rd_skip_redundant_set_binds.py` | kept | platform-neutral RenderingDevice saving; same Mali driver cost per bind |
| `rd_pipeline_cache_save.py` | kept, more needed than before | Android kills processes without a clean exit just like the container's SIGKILL |
| `main_rendering_method_env.py` | kept | the host sets `DROIDDECK_NATIVE_RENDERING_METHOD=mobile`; the game asks for Forward+ |
| `logger_time_prefix.py` | kept | `DROIDDECK_NATIVE_LOG_TIME=1`, CLOCK_MONOTONIC, same clock as `System.nanoTime()` |
| `canvas_poly_batch.py`, `canvas_texture_slots.py`, `canvas_quad_merge.py`, `canvas_group_hoist.py`, `canvas_reorder.py` | kept, off by default as in the container | renderer-side, platform-neutral; turned on with the same `DROIDDECK_NATIVE_*` switches through `--es direct_env` |
| `canvas_batch_census.py`, `canvas_trace.py` | kept | diagnostics, off unless switched on |
| `x11_steam_game.py` | **dropped on Android** (kept for the desktop proof) | a gamescope X property; Direct has no X server and no gamescope |
| `input_same_frame.py` (D4, branch `direct/input`) | applied when present | D4's I1; the host sets `DROIDDECK_NATIVE_INPUT_FLUSH=process` |

Direct-only patches (`tools/direct/engine/patches/`):

| Patch | What |
|---|---|
| `direct_dotnet_dir.py` | `DROIDDECK_DIRECT_DOTNET_DIR`: the game's C# from a plain folder, runtime found there (`libcoreclr.so` or `libmonosgen-2.0.so`), started with the full assembly list, native search dirs and `direct.properties`; Mono AOT mode/options switches (host contract: "Host contract for Mono AOT, and mods") |
| `android_direct_files.py` | with `DROIDDECK_DIRECT=1`, absolute paths use plain `FileAccessUnix`/`DirAccessUnix` instead of JNI round trips per read; `DROIDDECK_DIRECT_USER_DIR` / `DROIDDECK_DIRECT_CACHE_DIR` choose user:// and the cache folder |
| `direct_pacing_env.py` | `DROIDDECK_DIRECT_SWAPPY`, `DROIDDECK_DIRECT_SWAPCHAIN_IMAGES`, `DROIDDECK_DIRECT_FRAME_QUEUE` (the pack's settings are desktop ones and not ours to edit) |
| `android_lib_manifest.py` | removes Godot's FileProvider from the library manifest so it merges into Lanner, which has its own |

### native_compat on bionic

The `native_compat` module (`tools/native-engine/modules/native_compat`) is compiled into the library as a custom
module, as in the container engine: the clean-room Spine stand-in (`spine_compat`, `native_skeleton_2d`, `skel/`),
the FMOD stand-in (`fmod_compat`, `native_sound_bank`, `fsb/`), the render census and the `DROIDDECK_NATIVE_PROF`
profiler (`prof/`). It compiled for bionic without source changes. The game's three `.gdextension` entries
(Spine, FMOD, and its Steam extension list) are skipped and the module stands in, exactly as on the desktop proof
(4 FMOD banks read: 2,105 sounds, 620 events). Not yet checked on bionic at run time: the profiler's
`perf_event_open` / signal use under the app's SELinux domain, and FMOD stand-in output through Godot's Android
audio driver (OpenSL ES in 4.5.1, not AAudio).

## Host activity (deliverable 2)

Two activities, both disabled in the manifest unless the build was given the engine
(`@bool/direct_engine_present`), and gated by the experiment `direct-engine` (`Experiments.DIRECT_ENGINE`, off by
default; the guest side ignores it). Proton and the ARM-engine path are untouched.

- `DirectLaunchActivity` (main process, no engine classes; exported behind `android.permission.DUMP` like
  `AgentStartActivity`): checks build + switch, finds the game, refuses without a Steamworks shim (unless
  `--ez direct_allow_no_steam true`), unpacks the kit from `assets/direct/kit.zip` once per installed build,
  builds the launch folder (`DirectCompose`, twin of `compose.py`), then starts:
- `DirectEngineActivity` (`app/src/direct`, compiled only into Direct builds): Godot's own `GodotActivity` in a
  separate process `:direct`, single instance, landscape, `preferMinimalPostProcessing`. It sets the environment
  with `Os.setenv` before `super.onCreate` (fresh process, nothing has read it yet), loads .NET's Android crypto
  library so its `JNI_OnLoad` runs, and lays Lanner's `OnScreenControls` over Godot's view; touches the pad does not
  claim fall through to the game's view.
- Input: `PadBridge` gets a `PadSink` (`DirectPad`); the merged pad state goes to `GodotLib.joybutton/joyhat/joyaxis`
  as joypad 15, named `Lanner on-screen pad (Xbox 360 layout)`, so Godot's default Android mapping and the game's
  Xbox glyphs apply. No fake-input ring, no Steam Input. Physical controllers reach Godot's own input handler.
- Rendering: Godot's own SurfaceView + `vkCreateAndroidSurfaceKHR` on the system `libvulkan.so` (the Mali driver),
  Mobile renderer.

### Where the game's files are, seen from Android

Same uid, plain files, no proot, no Storage Access Framework. `<files>` = `/data/user/0/<package>/files`.

| Guest path (container) | Android path |
|---|---|
| `/root/.local/share/Steam/steamapps/common/Slay the Spire 2/SlayTheSpire2.pck` | `<files>/linuxfs/root/.local/share/Steam/steamapps/common/Slay the Spire 2/SlayTheSpire2.pck` |
| `.../Slay the Spire 2/data_sts2_windows_x86_64/` (assemblies) | the same folder under `<files>/linuxfs/root/...` |
| `/mnt/droiddeck-lib/<id>/steamapps/common/...` (added libraries) | the library's own host path (`SteamLibraries`) |
| `/root/.local/share/SlayTheSpire2/` (user://: saves, settings, pipeline cache) | `<files>/linuxfs/root/.local/share/SlayTheSpire2/` (`DROIDDECK_DIRECT_USER_DIR`) |

The game is found through `steamapps/appmanifest_2868840.acf` (`installdir`). Direct's own files:
`<files>/direct/{kit,launch/<appid>/dotnet,aot/<appid>,native/<appid>,cache/<appid>,logs}`. The engine log is
`<files>/direct/logs/godot.log`. Saves are shared with the container path on purpose (same files); the two must
not run at once (not yet enforced: risk 6).

## Steamworks.NET asset (integration)

The packing decision (`docs/direct/steam-2.md`, fix A) needs Steamworks.NET 2024.8.0's **Linux** managed build in the
launch folder, with the shim as `libsteam_api.so`. Decided: it ships in the APK, not as a first-launch download.

| Step | Where | What |
|---|---|---|
| fetch | `tools/direct/steam/fetch-steamworks-net.sh OUT` | release zip pinned by sha256 `08094d13...f758c`; extracts only `linux-x64/Steamworks.NET.dll`, `windows-x64/Steamworks.NET.dll` (a test input, not shipped), `LICENSE.txt`; pins the Linux DLL too (`7ea3fb92edce2b606f9f8695483e1c20270470a63af3aed1b30a20a1be9fcbfc`); writes `steamworks-net.json` (release tag, both sha256) |
| build | `app/build.gradle`, `-PdirectSteamworksNetDir=OUT`, **required whenever `-PdirectEngineAar` is given** | re-hashes the DLL against `steamworks-net.json` (a mismatch fails the build), adds `assets/direct/managed/{Steamworks.NET.dll, Steamworks.NET.LICENSE.txt, managed.json}` and bakes `BuildConfig.DIRECT_STEAMWORKS_NET_RELEASE` / `_SHA256`; **a plain build gets none of it** (both fields empty, no asset; CI asserts both) |
| launch | `DirectManaged.install` (from `DirectLaunchActivity`) | copies the asset to `<files>/direct/managed/<appid>/Steamworks.NET.dll` (+ the licence beside it) before composing, replacing whatever is there; hashes while copying and refuses (nothing left behind) if the bytes are not the recorded sha256, if the APK lacks the asset or the licence, or if the build recorded no sha256 |
| compose | `DirectCompose.compose(..., managed=...)` (existing `managed=` option) | the copy replaces the game's own assembly of that name; refused if the game has none |
| check | `DirectManaged.verify` | after composing: the copy has the recorded sha256, and the launch folder's `Steamworks.NET.dll` is byte-for-byte what the composer makes of that file (the release is an x86-64 IL image, so the composer relabels its machine field as for every game assembly; the check recomputes that, so a swapped or half-written file is caught); the existing "assembly binds `lib<name>.so`" check stays |

Notices: `docs/third-party/steamworks-net/{NOTICE,LICENSE}` (the repository has no in-app licence screen; `docs/third-party/`
is where notices live), and the licence text travels beside the DLL in the APK and in `<files>`. Not game code; the file
itself is not in git.

Tests: `DirectManagedTest` (9: sha256, install copies assembly and licence, replaces a stale file, leaves a matching one
alone, refuses a wrong asset and leaves nothing, refuses a missing asset / licence / unrecorded hash, verify accepts the
composed pinned file through a real `DirectCompose`, verify refuses a changed copy / changed launch folder / missing files,
verify refuses the depot's own Windows assembly when the override did not happen), with `DirectComposeTest` 12/12 and
`ExperimentsTest` 12/12 unchanged. CI (`host` job) also builds with and without the properties and checks the merged
assets.

## Does Mono accept the swapped Steamworks.NET (integration, closes steam-2's INFERRED point)

Question: the game's `sts2.dll` references `Steamworks.NET, Version=1.0.0.0` (the game's own build is 1.0.0.0, with
`SteamworksNETVersion` 20.2.0); the release we put in its place is 2024.8.0.0, unsigned. Does Mono's loader refuse it?

- **VERIFIED, source (dotnet/runtime v9.0.0 and v9.0.23, `src/mono/mono/mini/monovm.c`, `src/mono/mono/metadata/assembly.c`):**
  the CoreCLR-compatible hosting layer (`monovm_initialize` / `coreclr_initialize`) resolves a reference through
  `mono_core_preload_hook`, which finds the file by **simple name** in the trusted-platform-assembly list and loads it with
  `mono_assembly_candidate_predicate_sn_same_name` = `mono_assembly_check_name_match`: names equal (case-sensitive),
  culture equal, **public key token ignored** (`MONO_ANAME_EQ_IGNORE_PUBKEY`), and the candidate is rejected only if the
  **wanted version is greater than the candidate's** (`assembly_names_compare_versions(wanted, candidate) > 0`). Here
  wanted 1.0.0.0 <= candidate 2024.8.0.0, so it loads; `mono_loader_set_strict_assembly_name_check(TRUE)` (set by monovm)
  does not change that, it only turns off the legacy "any version" fallback. No config switch is needed.
- **VERIFIED, run (desktop Mono, the last Mono runtime pack published for linux-x64, 9.0.0-preview.7, the same line and same
  loader code as Android's 9.0.23):** the game's real `sts2.dll` (Linux depot v0.114.0, read in place) on the Direct desktop
  engine in the network-less sandbox of `proof/run.sh`, launch folder from `compose.py --managed
  <release linux-x64/Steamworks.NET.dll> --native <local test shim that only ever says "Steam is not running">:libsteam_api.so`
  (folder's `Steamworks.NET.dll` sha256 `7ea3fb92...bfcbfc`, `replaced: Steamworks.NET.dll`). The game booted past
  loading, ran `SteamInitializer` through the swapped assembly (`SteamAPI_IsSteamRunning`, `SteamInternal_SteamAPI_Init`
  reached the library by the Linux build's `steam_api` name, got `k_ESteamAPIInitResult_NoSteamClient` back) and showed its
  own Steam error path. No `FileLoadException`, no `BadImageFormatException`. (The one `csharp_interop_is_main_thread`
  EntryPointNotFound line in that log also appears in the earlier proof logs and is unrelated.)
- **INFERRED:** Android's `libmonosgen-2.0.so` 9.0.23 behaves like the desktop one (same source, same hosting entry
  points; the binary itself is not runnable here). The lab's first boot confirms it: godot.log shows the game's Steam
  init messages, not a `Could not load file or assembly 'Steamworks.NET, Version=1.0.0.0'`.
- **Limit to remember:** the rule is one-way. If a future game update references a **higher** version than 2024.8.0.0, the
  loader will refuse this assembly (`FileLoadException`); `steam-2.md`'s re-check (`refs`, constant diff) on every game
  update catches it, and the fix is the matching Steamworks.NET release.

## Integration state

| Branch | Commit | CI run | Result |
|---|---|---|---|
| `direct/steam-packing` | `1ea0a05e9` | 46362435017 (Direct engine build, all jobs), 46362435069 (Direct Steam shim and proxy) | both green |
| `direct/engine` (steam-packing fast-forwarded, then the asset wiring) | `28824b07c` | 46364648151 (Direct engine build) | green: engine, aar, kit, host compile + unit tests + asset assertions, desktop C# run. The run before it (46363648978) failed only on a Maven Central 429 while resolving test dependencies, after the compile and asset checks had passed |
| `direct/integration` (`direct/engine` + `direct/input`) | `49a704b18` | 46363858848 (Direct engine build) | green: the Android library compiled with D4's `input_same_frame.py` applied (engine step, aar, host tests); the desktop job too |

`direct/integration` exists because `direct/input` is not part of `direct/engine`: merging it raised conflicts in
`Experiments.kt`, `ExperimentsTest.kt`, `droiddeck-game-env`, `docs/FRICTION_LOG.md` and `docs/direct/interfaces.md`, all
resolved by keeping both sides (both experiments `direct-engine` and `input-same-frame`, in that order, in the constant, the
switch list, the order list, the test's map and the guest's `EXPERIMENTS` tuple; both squads' docs sections).

## Host contract for Mono AOT, and mods (answers D2b, `docs/direct/aot-2.md` on `direct/aot`; issue #14)

| # | Item | State | How tested |
|---|---|---|---|
| 1 | **Which assemblies the launch folder holds.** `GodotSharp.dll` is **Direct's stock one from the kit** (kit files always win over the game's files of the same name; the game's own `GodotSharp.dll`, `GodotPlugins.dll` and `GodotSharp.xml` are never taken). Everything the kit has (the Mono runtime pack's 169 framework assemblies, `System.Private.CoreLib` included, plus `GodotSharp.dll`) is the kit's, the game's copies of framework files are not used; the game's own are only its 15 others (`sts2`, `0Harmony`, the MonoMod pair, `Sentry`, `Sentry.Godot`, `SmartFormat` x2, `SharpGen` x2, `Vortice` x3, ...) made portable (x64 label to arm64), and `Steamworks.NET.dll` is the Linux release (override). **A manifest is written**: `direct-assemblies.json` in the launch folder (`{format, assemblies:[{name, sha256, size, source: kit\|game\|override}]}`), by `DirectCompose` on the phone and `compose.py` on the desktop; the AOT tool should compile against exactly that list (`--game <composed launch folder>`). Hashes on the owner's v0.114.0 install (desktop compose, arm64 label): stock `GodotSharp.dll` `0e4897ec...a139289` (same bytes as the game's own Linux-depot copy on this install, so here the question is moot, but the kit's is what counts and the manifest says which), `System.Private.CoreLib.dll` `05cd78a7...c48bb`, `sts2.dll` `363be233...babd9249` (relabelled arm64 form; not the depot's bytes), `0Harmony.dll` `ef189832...a206387`. The full per-file list comes from the manifest, not from this document: the composed `sts2.dll` differs from the depot's bytes (relabelled), so hash the composed folder, never the depot. | implemented | `DirectHostSwitchesTest.manifest...`; desktop run of `compose.py` |
| 2 | **Loading AOT images.** Already how the plan was: `compose` hard-links `<files>/direct/aot/<appid>/<Assembly>.dll.so` into the launch folder beside the assembly (only when that assembly is present), and the engine patch starts Mono with the assemblies by path, so Mono opens `<path>.so` itself (aot-2 section 4). **Correction:** images are now linked **only when `DROIDDECK_DIRECT_MONO_AOT_MODE` is set**: unset (or 0) = JIT only, no images in the folder; `1` = normal AOT, JIT fallback; `3` = full AOT, no JIT. Anything else (2 = hybrid, which crashed in D2b's probe, and the interpreter modes) is refused with the reason; mode 3 with no images in the aot folder is refused. The engine patch (`direct_dotnet_dir.py`) calls `mono_jit_set_aot_mode(n)` **before `coreclr_initialize`**, i.e. before the runtime's first call (checked in the patch). Set it with `--es direct_env "DROIDDECK_DIRECT_MONO_AOT_MODE=1"`. | implemented | `DirectHostSwitchesTest` (modes, refusals, images linked only with a mode, mode 3 needs images). Not run on a device |
| 3 | **Mono options and logger.** `MONO_ENV_OPTIONS` is not read on Godot's `coreclr_create_delegate` path (D2b, from `monovm.c`), so `DROIDDECK_DIRECT_MONO_OPTIONS` (space separated) goes to `mono_jit_parse_options` in the engine patch (already there; logs `direct: Mono options: ...`). Debug switch `DROIDDECK_DIRECT_MONO_CENSUS=1` expands to `MONO_LOG_LEVEL=debug` + `MONO_LOG_MASK=aot`. Logger to logcat: Mono 9.0.23's `mono_trace_set_logdest_string` selects the logcat writer when built for Android (`mono-logger.c`, `mono-log-android.c`, v9.0.23) and the shipped `libmonosgen-2.0.so` references `__android_log_write`; the tag is Mono's log domain, so capture without a tag filter: `adb logcat -v epoch -d | grep -E "AOT"` and the census script reads that. `MONO_LOG_LEVEL`/`MASK` are read from the process environment, which `DirectEngineActivity` sets with `Os.setenv` before the engine starts. | implemented (switch, options); logcat routing is INFERRED from source and the binary's imports | `DirectHostSwitchesTest.censusSwitch...`, `environmentPassesTheAotMode...` |
| 4 | **16 KiB page alignment of D1's native libraries.** `readelf -lW`: every `PT_LOAD` has `p_align` 0x4000 in `libgodot_android.so`, `libmonosgen-2.0.so`, the four `libmono-component-*.so`, `libSystem.Native.so`, `libSystem.Globalization.Native.so`, `libSystem.IO.Compression.Native.so`, `libSystem.Security.Cryptography.Native.Android.so` (the 9.0.23 runtime pack) and NDK 28.1's `libc++_shared.so`. **VERIFIED** for these files. Not checked: D3's shim (built by `tools/direct/steam/build.sh`; NDK 28 links 16 KiB aligned by default, to be confirmed by the same `readelf` on the CI artifact). The kit is unpacked from the APK into `<files>`, so what matters is the file's own alignment, not the APK's zip alignment. | verified | `readelf -lW` on the local build outputs (same sources as CI) |
| 5 | **Harmony does not patch on this Mono** even with the JIT (`NotImplementedException` from `HarmonyLib.PatchFunctions.UpdateWrapper`, D2b's probe with the game's own `0Harmony.dll`); in full AOT the same call aborts the process. So **mods do not load in Direct as things stand**: issue #23. Accepted for v1 by the lead; recorded, not solved here. The host (below) tells the user. | documented | n/a |

**Mods warning (accepted v1 limitation, issue #23).** Lanner UI: the `direct-engine` experiment's description now says plainly
that mods do not load in Direct yet and that the standard engine is the one for modded runs (`exp_direct_engine`). At launch
`DirectMods.find` checks for presence only (never reads or copies a mod) of `<game>/mods`, `<user://>/mods` and
`<library>/steamapps/workshop/content/<appid>` with at least one entry; if any exists, `DirectLaunchActivity` logs a warning
(`mods found (...)`, tag `DirectLaunch`) and shows a toast with the same sentence. The folder names are INFERRED from the
game's own strings (mod manifests, `mods_enabled`, "local mods directory" and Steam workshop mods are both loaded by the
game) and the community layout; the lab confirms them on a modded install. Test: `DirectHostSwitchesTest.modsAreDetectedByPresenceOnly`.

## Frame pacing (deliverable 3)

> Superseded in part by `docs/direct/pacing-1.md` (squad "pacing", branch `direct/pacing`): why the 60 limit paces unevenly, the frame target decided by the host,
> the display requests, the phase-locked pacer, the thermal governor and the engine frame log. The text below is the original plan.

What 4.5.1 does on Android today, with the game's pack (desktop project settings, so Godot's Android defaults):
Swappy on, `swappy_mode` 2, which 4.5.1 wires as `SwappyVk_setAutoSwapInterval(false)` +
`SwappyVk_setAutoPipelineMode(false)`, i.e. a fixed swap interval with Swappy's pipeline mode on (one refresh of
extra buffering between present and display); 3 swapchain images, frame queue 2, FIFO. `--max-fps` sets Swappy's
swap interval (`swap_chain_set_max_fps`).

Options, for lowest p99 and latency on the 10a's 60/120 Hz panel:

1. **Swappy off, plain FIFO** (`DROIDDECK_DIRECT_SWAPPY=off`), 2 or 3 images, frame queue 2, `--max-fps` at the
   target; Godot's own frame limiter sleeps at the end of the iteration. Lowest latency if the game holds the
   rate; at 120 Hz a miss shows as a 16.7 ms frame. Simple and what D4's I6/I7 ask for.
2. **Swappy, pipeline off** (mode 1 or 0 with auto pipeline): Swappy keeps choreographer-timed presents
   (`VK_GOOGLE_display_timing`) for even pacing, no extra refresh of buffering when frames are fast.
3. **Swappy as today** (mode 2): smoothest under load, one more refresh of latency. Keep only if 1 and 2 stutter.
4. **Later (I8):** phase-lock the step start to `AChoreographer` vsync / frame-timeline deadlines (Android 13+
   `AChoreographer_postVsyncCallback`, `AChoreographerFrameCallbackData_getFrameTimelineDeadlineNanos`) so present
   lands just before SurfaceFlinger's latch; and `ANativeWindow_setFrameRate` / `Surface.setFrameRate` with the
   chosen cap so the panel runs at 60 when the game is capped at 60 instead of 120 with every frame doubled.

Plan: the lab A/Bs 1, 2, 3 at 60 and 120 with the bench's fight scenario (`--es direct_env
"DROIDDECK_DIRECT_SWAPPY=off"` etc., `--es direct_args "--max-fps 60"`), reading frame times from `--print-fps`
and `dumpsys SurfaceFlinger --latency <layer>` / `dumpsys gfxinfo`; default becomes the best p99 that meets D4's
latency budget. Expected (not measured): 1 at 120 Hz if the fight holds 120, else 1 at 60 with
`setFrameRate(60)`.

## Off-phone proof (deliverable 4)

Desktop (milestone 2 on #14): `tools/direct/engine/proof/run_local.sh` runs the linux-x86_64 build of the same
source and patches on the game's own pack (v0.114.0, read in place), C# loaded through the Direct folder (no
hostfxr), Vulkan Mobile renderer on lavapipe under a headless sway, in `bwrap --unshare-net` with a scratch HOME
(real saves and Steam session untouched). Same result on CoreCLR 9.0.23, CoreCLR + test shim, and Mono (9.0
preview pack, the last Mono published for linux-x64) + test shim: pack mounts, native_compat stands in, the
runtime starts with 186 assemblies, the game's startup C# runs, about 1.0 s to its dialog.

**What the game does without Steamworks:** calls `SteamAPI_IsSteamRunning`, then `SteamInternal_SteamAPI_Init`,
retries twice 100 ms apart, then shows its own "Steam Error! Steam failed to initialize. Make sure you run the game
from Steam." dialog with a Quit button. Its only skip is for editor builds. A clearly labelled local test shim
that only ever says "Steam is not running" (`proof/steam_absent_shim.c`, never ships) gets exactly as far, so **no
honest shim gets a boot to the main menu**; the menu needs D3's proxy to the real client on the phone.

Shows: asset, script, runtime and stand-in loading with these patches; the Direct folder is where the Steamworks
library is looked up; Mono's JIT runs the game's startup code. Does not show: the main menu or a fight, bionic,
Mali, Mono 9.0.23 for Android, AOT images, the host activity.

### Emulator

See "Emulator result" at the end.

## Risks and unknowns, ranked

1. **Steam.** Without D3's proxy the game stops at its Steam dialog; everything past it (menu, saves, cloud) is
   unproven in Direct. Highest.
2. **Mono JIT speed and memory on the 10a.** The game was built for CoreCLR (tiered JIT, ReadyToRun). Mono's JIT
   is slower to warm up and its code slower; until D2's AOT works, startup and first fights may stutter. Mono for
   .NET 9 on Android is well supported (MAUI), but this game has not run on it.
3. **Mali Vulkan with Godot's Mobile renderer, directly.** The container path goes through the bridge to the same
   driver, so the shaders are known to compile; Direct adds Swappy, the Android surface and pre-rotation.
   Pipeline-cache warmth is shared with the container (same user://) only if the driver/cache UUID matches.
4. **Audio.** Godot 4.5.1 on Android uses OpenSL ES; the FMOD stand-in's output path through it is untested.
5. **Process lifetime.** Android may kill `:direct` in the background; `rd_pipeline_cache_save.py` helps, but the
   game's own saves happen on its schedule. Picture-in-picture and Lanner's session UI do not apply to `:direct`.
6. **Both paths at once.** Direct and a container session share the game's save folder; launching one while the
   other runs must be refused (not built yet).
7. **libc++_shared.so.** The app ships one; the engine needs NDK 28's. A Direct APK must be built with NDK 28
   (checked by `app/build.gradle`); Lanner's other native code then also gets NDK 28's libc++.
8. **SELinux / W^X.** Mono's JIT needs anonymous executable memory (allowed for untrusted_app). Lanner targets
   SDK 28, so even `execve` from app data is allowed; `dlopen` of D2's images and D3's shim from
   `<files>/direct/` should load. Not yet seen on this phone's Android 17 build.
9. **16 KB pages.** If the phone's kernel uses 16 KB pages, every native library (engine, Mono, D3's shim) must
   be 16 KB aligned. The engine and Mono from NuGet: not checked.

## First phone integration run (lab)

Prerequisites: a Lanner APK from "Build APK" dispatched with `direct_engine_run=<id of a green Direct engine
build run>` on `direct/engine`; Slay the Spire 2 installed in the container as today; the experiment
`direct-engine` on (Settings, Advanced, Experiments).

```sh
P=chat.comb.lanner   # or the local suffix of the build
adb shell getconf PAGE_SIZE
adb shell am start -n $P/com.droiddeck.launcher.direct.DirectLaunchActivity \
    --es direct_app_id 2868840 --ez direct_allow_no_steam true
adb logcat -d -s DirectLaunch | grep -i "steamworks\|launch folder"
adb shell run-as $P ls -la files/direct/managed/2868840      # Steamworks.NET.dll (+ licence), copied by the app: nothing to push
adb shell run-as $P sha256sum files/direct/managed/2868840/Steamworks.NET.dll   # 7ea3fb92edce2b606f9f8695483e1c20270470a63af3aed1b30a20a1be9fcbfc
adb logcat -d -s DirectLaunch DirectEngine DirectPad godot GodotActivity mono monodroid | tail -200
adb shell run-as $P cat files/direct/logs/godot.log | head -100
adb shell run-as $P ls -la files/direct/launch/2868840/dotnet | head
adb shell dumpsys SurfaceFlinger --list | grep -i direct
adb exec-out screencap -p > direct-steam-dialog.png
adb shell am force-stop $P
```

What it must show, in order: the launch folder built (`launch folder: sts2: ... game assemblies`); `:direct`
process started; `direct: .NET assemblies from ...` and `direct: .NET runtime ... (Mono)` in godot.log; Vulkan on
the Mali device with the Mobile renderer; `direct: frame pacing: Swappy on, mode 2`; `native_compat: module
loaded`; the game's "Steam Error!" dialog on screen, and the on-screen pad's A pressing its Quit button. Then
repeat with `--es direct_env "DROIDDECK_DIRECT_SWAPPY=off"` and `--es direct_args "--max-fps 60"`. If `run-as`
is not available (release build), read the same through the app's existing log share.

Once D3's shim is installed at `files/direct/native/2868840/libsteam_api.so` (the Linux Steamworks.NET binds `steam_api`;
`libsteam_api64.so` goes with the depot's Windows assembly and is only good for a first look): the same launch without
`direct_allow_no_steam`, to the main menu, then the bench fight with the pacing A/B above.

## Emulator result

`tools/direct/engine/build.sh android-x86_64` builds (`libgodot_android.so` 75.1 MB, x86-64, `check_so` ok,
5 min 11 s while another squad was also compiling). Lanner itself is `abiFilters 'arm64-v8a'` and its APK needs
the container runtime inputs, so the emulator test used a throwaway harness APK outside the repository (a
`GodotActivity` subclass that does what `DirectEngineActivity` does minus the pad, the same aar, the x86_64
library, the android-x64 Mono kit, the game's pack and a composed Direct folder copied into its files with
`run-as`).

The emulator (37.3.10, Android 37 google_apis x86_64 image, KVM, headless) never reached a usable state:
with `-gpu host` the host GPU was refused ("Your GPU cannot be used for hardware rendering") and system_server
restarted in a loop; with `-gpu swiftshader_indirect` (with and without `-feature -ReadColorBufferDma`)
SurfaceFlinger itself aborts every ~10 s in the emulator's gralloc mapper (`Assertion failed:
!rcEnc->featureInfo()->hasReadColorBufferDma`, RegionSampling thread), which also resets the package manager
under any app. So the harness never ran: **no emulator boot is shown.** This is an emulator/image problem on this
host, not something the engine reached. An older system image (API 35/36 x86_64) may work; not tried, to keep
the shared desktop's disk and CPU for the builds.

D4's `input_same_frame.py` (from `origin/direct/input`) applies cleanly on top of the Android patch set
(`apply_patches.sh` then the patch, all anchors found); the Android library has not been compiled with it yet.

Lab request for the first phone run: issue #21. "Build APK" already uses NDK 30 (`tools/ci/toolchains.env`),
which meets the NDK 28 floor for the Direct engine's `libc++_shared.so`.
