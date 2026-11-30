# Direct first boot on the Pixel 10a (lab 5, issue #21)

Pixel 10a `$ANDROID_SERIAL`, Android 17 (sdk 37), 2026-11-30 00:40 to 01:45 PST. Marks: **VERIFIED** = read in a log, hash or
screenshot I looked at; **INFERRED** = reasoned. Artifacts outside the repo: `~/projects/droiddeck/output/lab5/` (`logs/`,
`shots/`, `manifests/`, `apk-*`, helper scripts `run.sh arm.sh lat.sh quit.sh`).

## Answer

**Direct boots to the game's own "Steam Error!" dialog on the 10a, on Mono, on the Mali driver, after one host fix.** The unmodified
`direct/engine` APK (run 46374941086) died in the .NET start-up (see Failure). With the fix (`direct/lab5-fixes`, Build APK run
46388704503) every pass line of #21 is met, the on-screen pad's A button presses Quit and `:direct` exits. **Direct can run at
120 Hz**, but not by default: stock (Swappy on, mode 2) and every Swappy mode present at 60 Hz; Swappy off plus a refresh-rate
request (new lab switch) presents at 8.33 ms.

## Preflight and install (VERIFIED)

- Found: Lanner 0.7.1 (versionCode 19) build `test/lab-3` d1ddd2b, session IDLE, Offline On, game sound Off, media volume 0, battery 80 %
  33 C, MemAvailable 3.8 GB, Debugging tools Off (turned On by a real tap at 00:41, Off by a real tap at 01:44:46), `getconf PAGE_SIZE` = **4096**.
- Saves: backup `lanner-save-backup-20261130T084204Z` (tar sha256 `f7198aae...088e` identical on phone and desktop; the four parts pass
  `sha256sum -c`; desktop copy in `output/sts2-save-backup-20261130T084204Z`). Manifest of 444 lines (hashes + sizes) at the start, after the
  Direct runs and at the end: **hash-identical** (`manifests/P0-preflight`, `P1-after-direct-runs`, `P2-final`), also identical to lab 4's final manifest.
- Install: the Direct APK has the same package (`chat.comb.lanner`), versionCode 19 and signing certificate (SHA-256 `a40da80a...f5dc`,
  `apksigner`) as the installed one, so `adb install -r` is an in-place update that keeps data; it succeeded and the container, Steam
  install, saves and settings were untouched (`droiddeckctl state` after: IDLE, `apkCommit` 166e9ba; Steam session later started normally). No uninstall.
  Rollback = `adb -s $ANDROID_SERIAL install -r output/lab5/apk-prev/lanner-0.7.1-d1ddd2b.apk` (pulled before the install; sha256 `c1bf8769...47cd`).
- Direct APK facts: a release build (`run-as` refused), `:direct` process, task affinity `chat.comb.lanner.direct`, arm64 only.

## Pass lines of #21 (first APK, 00:42, `run1.logcat`; fixed APK, `run2.logcat`)

| # | Line | Result |
|---|---|---|
| 1 | `DirectLaunch: launch folder: sts2: 180 kit files, 16 game assemblies (2 made portable), 0 ahead-of-time images, native none, replaced Steamworks.NET.dll in 325 ms` | VERIFIED (both runs) |
| 2 | a `:direct` process | VERIFIED (run 1: started, died after 1.7 s; fixed: alive, pid 30025) |
| 3 | godot.log `direct: .NET assemblies from ...`, `.NET runtime ...libmonosgen-2.0.so (Mono)`, `starting the runtime with 186 assemblies` | VERIFIED (both) |
| 4 | `Vulkan 1.4.343 - Forward Mobile - Using Device #0: ARM - Mali-G715`, `direct: frame pacing: Swappy on, mode 2`, `native_compat: rendering method mobile` | VERIFIED (both). `native_compat: module loaded` is not a line this build prints; the `native_compat: rendering method mobile` line is its only output |
| 5 | Steamworks init lines and retries (`Steamworks: attempting initialization...`, retry attempt 1 and 2, `Failed to initialize Steam!`), dialog on screen | VERIFIED with the fix; screenshot `shots/run2.png` shows "Steam Error! ... Details: steam_api" with Quit, the on-screen pad (LT, LB, X, Y, A, B, RB, RT, swipe area) over it |
| 6 | A button presses Quit, `:direct` exits, Lanner works | VERIFIED: the first press only makes the dialog show controller focus (an A glyph appears beside Quit), the second press (held 300 ms; a 30 ms `input tap` did not register) logs `DirectEngine: engine asked to quit`, the process is gone, `MainActivity` is focused, `droiddeckctl state` IDLE |

Extra checks asked for:
- `replaced Steamworks.NET.dll` log line: present (above).
- Managed copy `files/direct/managed/2868840/Steamworks.NET.dll` sha256 `7ea3fb92edce2b606f9f8695483e1c20270470a63af3aed1b30a20a1be9fcbfc` = the recorded one, 387,584 bytes (read through `droiddeckctl native`; `run-as` is refused on this release build); the launch folder's copy is the same size (relabelled machine field).
- `direct-assemblies.json`: present, 29,061 bytes, format 1, entries with sha256/size/source (`GodotSharp.dll` source kit `0e4897ec...`).
- **No `FileLoadException`, no `Could not load file or assembly`** in the whole logcat of the fixed run (grep count 0): Android's Mono 9.0.23 accepts the swapped 2024.8.0 `Steamworks.NET` for the game's 1.0.0.0 reference. The game's `SteamInitializer` ran through the swapped assembly and failed with `System.DllNotFoundException: steam_api` (no shim, expected). VERIFIED.
- Mods toast: the `DirectLaunch` warning is logged (`mods found (.../steamapps/workshop/content/2868840)`); I did not look at the toast on screen. The workshop folder exists on this install although no mod is enabled (INFERRED: it holds only the folder, so the check fires on presence of an entry; #23 should say what counts as installed).
- Timing from the activity start (VERIFIED, `run2.logcat`): launch folder 0.3 s before the engine activity; Vulkan device up +0.34 s; Mono runtime start +0.64 s; the Steam failure that raises the dialog +1.83 s; `engine main loop started` +2.57 s; pad connected as joypad 15 +2.66 s. No frame-time series exists for "first frame" (godot's `--print-fps` is one line per second), so the dialog at about 1.9 s is the first game frame.
- Benign noise in the log: `Can't open GDExtension ... fmod / sentry / spine` (no android libraries for these), `Sentry.Godot ... csharp_interop_is_main_thread EntryPointNotFound`, `RootSpawner: Address already in use` (the `:direct` process runs `App.onCreate`).

## Failure of the unmodified APK and the fix (VERIFIED cause, one build)

Run 1 logcat: after `direct: starting the runtime with 186 assemblies`, `System.ApplicationException: Cannot marshal nonblittlable types without marshal-ilgen.` at `Godot.Bridge.ScriptManagerBridge.LookupScriptsInAssembly`, then `mono-rt: FATAL UNHANDLED EXCEPTION`, godot `BUG: Unreferenced static string`, `libc: FORTIFY: pthread_mutex_lock called on a destroyed mutex`, process gone. No tombstone was written (`/data/tombstones` holds only old voice-app ones).
Cause: `libmono-component-marshal-ilgen.so` is in the launch folder, but Mono 9.0.23's `components.c` (`load_component`) skips the runtime directory under `HOST_ANDROID` and `dlopen`s the bare name, which only succeeds if the library is already in the process; it never was. Fix (`direct/lab5-fixes` c457afac9, `DirectEngineActivity`): `System.load` of `libmonosgen-2.0.so` then the marshal-ilgen component, by path, before the engine starts (the component NEEDs the runtime by soname). The log shows `preloaded libmonosgen-2.0.so` and `preloaded libmono-component-marshal-ilgen.so`, and the game boots. The same could be done in the engine patch (`direct_dotnet_dir.py`) right after its `dlopen` of the runtime; that would also cover non-Android hosts. The other three components (debugger, tracing, hot reload) stay unloaded (stubs).

## Refresh rate and pacing (VERIFIED; dialog only, so this checks the switches, not a fight)

Panel: modes 60 and 120 Hz, SurfaceFlinger active mode 120 Hz (default mode id 2). Method: fresh launch per arm, 25 s, then `dumpsys SurfaceFlinger --latency` of the game's SurfaceView layer for 10 s (the ring held 63 presents in every arm, about 1 s of presents; intervals below are over those), and godot's `--print-fps` line average. Arms cannot overlap (`am force-stop <pkg>:direct` does nothing; the engine is quit with two A presses).

| Arm | Present interval median / p99 / max (ms) | godot fps | Layer frame-rate vote |
|---|---|---|---|
| stock (Swappy on, mode 2) | 16.66 / 16.9 / 17.0 | 60 | 60 Hz (Swappy) |
| Swappy off | 16.66 / 16.75 / 16.77 | 60 | none |
| Swappy mode 0 (auto interval + auto pipeline) | 16.66 / 16.71 / 16.71 | 60 | n/a |
| Swappy mode 1 | 16.66 / 16.86 / 16.91 | 60 | n/a |
| stock + `REFRESH_HZ=120` | 16.64 / 16.75 / 16.78 | 60 | 120 Hz (my switch) |
| Swappy mode 0 + `REFRESH_HZ=120` | 16.65 / 16.85 / 16.87 | 60 | n/a |
| **Swappy off + `REFRESH_HZ=120`** | **8.33 / 8.46 / 8.50** | **120** | 120 Hz |
| Swappy off + `REFRESH_HZ=120` + `--max-fps 120` | 8.33 / 8.42 / 8.43 | 120 | 120 Hz |
| integration APK (D4 patch), Swappy off + `REFRESH_HZ=120` | 8.33 / 8.37 / 8.51 | 120 | 120 Hz |
| integration APK, stock | 16.65 / 16.85 / 16.87 | 60 | n/a |

Answer: **Direct's surface runs at 60 Hz as shipped, on a 120 Hz panel** (also with `--max-fps 120` and with Swappy off): the app is shown a 60 Hz render rate (Android's default for an app that does not vote; the app display info of Lanner's own process says `renderFrameRate 60.0`), and FIFO presents are throttled to it. What lifts it: the window's `preferredRefreshRate` plus `preferredDisplayModeId` and `Surface.setFrameRate(120)` on the game surface (new switch `DROIDDECK_DIRECT_REFRESH_HZ=120`, `--es direct_env`), **and** Swappy off: with Swappy on, `Swappy reports a refresh period of 16.667 ms` even after the vote and its fixed interval keeps 60. Which of the three requests (window rate, mode id, surface vote) is needed was not separated (INFERRED: the surface vote, as the layer then shows 120 Hz; one more build would tell). Not measured: tail and latency in a fight, power at 120, thermals (status 0 throughout, the dialog is a light scene).

## Phone left in (VERIFIED)

Installed: Lanner 0.7.1 versionCode 19 from `direct/lab5-fixes` ee68de596 (Build APK run 46388704503, sha256 `4d315451...5429c`): a Direct build with the preload fix and the refresh switch; the container path was proven afterwards (offline Steam session started to READY with the Offline crossed-out icon visible in the screenshot, then stopped to IDLE). Experiment `direct-engine` set back to Off, Debugging tools Off, sound Off, volume 0, Offline On, session IDLE, saves manifest unchanged. Rollback to the previous build: command above.

## Not done / for the next run

AOT images, the Steam shim, fights. Next: D3's shim into `files/direct/native/2868840/libsteam_api.so` and the same launch without `direct_allow_no_steam`, to the menu and the bench fight, with Swappy off + `REFRESH_HZ=120` against stock; decide which of the three refresh requests is the one that matters; move the component preload into the engine patch and make 120 Hz a default after a fight shows the tail is no worse.
