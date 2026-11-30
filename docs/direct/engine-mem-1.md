# Lanner Direct: the hang after Save and Quit, texture memory, launch time (squad engine-mem, issue #14)

Branch `direct/engine-mem`, from `direct/lab7` efa8d5c72. Nothing here ran on a phone. Marks: **VERIFIED** = read in a log, in the
engine source at the pinned commit (Godot 4.5.1 f62fdbde), or measured on this desktop; **INFERRED** = reasoned. Local files
(never in git): `~/projects/droiddeck/output/direct/engine-mem/` (`census/`, `timeline/`, `overlay/`, `textest-run/`, `stress*/`, `work/`).

## Answers

| | Finding | What is in the build |
|---|---|---|
| A hang | Not reproduced off-phone and no native stack exists, so the cause is **not proven**. Best evidence: the hang is the only run of 24 in which the main thread loads resources itself (`main_menu.tscn`, 13 textures) while a threaded preload is open; the engine has a wait in exactly that path that a loader thread can never satisfy (below). | A watchdog that writes every thread's native stack after 10 s without a frame, on by default; a candidate fix behind `DROIDDECK_DIRECT_LOAD_PUMP=1`; two more switches to split the other suspects |
| B textures | The pack has 1572 BC textures (3994 MiB as RGBA8, 998 MiB as BC or ASTC 4x4) and 2456 lossless ones that are RGBA8 on every platform (3715 MiB). The container path never expands BC: its bridge transcodes BC to ASTC/ETC2 on the GPU. | An ASTC 4x4 overlay pack built locally from the owner's copy, mounted over the game's pack; a no-cache stopgap (half-size decode); a test switch that makes a desktop GPU take the phone's path |
| C launch | **Textures are not the launch time**: 25 to 29 of about 220 conversions happen before the menu, under 1 s in total. 10 of the 17 s are the game's own logo phase at 60 fps; 3 to 4 s are C# start-up under the JIT. | A start-up timeline with counters, on by default |
| D cheap differences | Direct wrote its shader cache into the save folder it shares with the container engine; the pipeline cache files do not collide today only because the two engines use different rendering methods. | Both caches moved to Direct's own cache folder |

## A. The hang

### What the logs show (VERIFIED, `output/lab7/logs/D2-touch.hang.logcat`; only this hang was captured, D3's log ends before it)

Times are seconds before the last engine line.

| t | Thread | Line |
|---|---|---|
| -2.35 | adb | tap on Save and Quit |
| -1.345 | main | `Preloading 'Common' assets... count=111 vfx=1` (a threaded preload opens) |
| -1.19 to -1.06 | main | 12 texture conversions, each from `ResourceLoader.Load` under `AssetCache.GetScene` under `NMainMenu.Create` under `NGame.LoadMainMenu` |
| -1.048 | main | `Asset not cached: res://scenes/screens/main_menu.tscn` (the menu scene is loaded by the main thread itself) |
| -0.818 | main | `Time to main menu (Godot ticks)` |
| -0.101 | main | `Project FPS: 29`: its last line |
| -0.096 to 0 | workers `Thread-11`, `Thread-8` | 18 conversions in 96 ms, then nothing; the preload is not finished |

- No `ERROR:` line in the last 30 s, no line from Mono, libc, the Vulkan loader, the Mali driver or lmkd near the stop. Every thread but `AudioTrack` is in state S.
- In 23 good logs (6 launches, 4 exits, 11 bench launches with fights, D2's own launch) the main thread never loads anything while a threaded preload is open; in the hang it does 14 times. In a good launch the order is the other way round: the menu is built first and `Preloading 'Common'` opens 1.8 s later.
- After a good menu build the game logs `Time to main menu:`, `Resource stats` and starts the menu music within 0.02 to 0.43 s. In the hang none of them came in 0.82 s.

### What the engine does in that situation (VERIFIED in source)

- `ResourceLoader::load()` on the main thread, for a path a `WorkerThreadPool` task is already loading, ends in `_load_complete_inner` and blocks in `WorkerThreadPool::wait_for_task_completion` (`core/io/resource_loader.cpp:818-826`). Nothing is pumped while it waits.
- A loader thread that makes a rendering-server call which returns a value goes through `command_queue.push_and_ret` and waits until the server thread, which is the main thread here, flushes the queue (`servers/server_wrap_mt_common.h`, `FUNC*RC`). Texture creation itself does not wait (`can_create_resources_async`), which is why the conversion warnings come from the workers.
- The engine knows this: `load_threaded_get()` and `load_threaded_get_status()` call `_ensure_load_progress()` (`RenderingServer::sync()`) while they wait (`resource_loader.cpp:720, 747-757, 922-930`). The plain `load()` path does not.
- So "main thread in `load()` on a resource a worker is loading" + "that worker, or one it waits for, needs the rendering server" = every thread asleep, no error. **INFERRED that this is the hang**; which call the loader makes is not known.

Why it would show on Direct and not on the container path (INFERRED): the container's engine never converts (BC is "supported" through the bridge), so loads are short; on Direct each worker load of a large texture decodes and expands it (medians 3 to 17 ms, p90 80 to 280 ms per texture), so the main thread far more often asks for something that is still in flight.

### Other suspects, and how the build separates them

| Suspect | Switch that removes it | Stack that would show it |
|---|---|---|
| main-thread `load()` waiting unpumped (above) | `DROIDDECK_DIRECT_LOAD_PUMP=1` | main: `WorkerThreadPool::wait_for_task_completion` under `ResourceLoader::_load_complete_inner`; a worker: `CommandQueueMT` wait under a `RenderingServerDefault` call |
| upload from loader threads (RenderingDevice transfer workers, their mutexes and fences) | `DROIDDECK_DIRECT_TEX_QUEUE=1` (uploads happen on the main thread) | main: `RenderingDevice::_submit_transfer_workers` or `_wait_for_transfer_workers`; workers: `_acquire_transfer_worker`, `fence_wait` |
| C# stack capture for each warning (every warning calls into Mono, from worker threads too, which attaches them to the runtime) | `DROIDDECK_DIRECT_TEX_WARN=0` | workers or main inside `libmonosgen-2.0.so` under `_err_print_error` |
| a lock in the game's or Godot's C# (script bridge, type initialisers) between a worker loading a scene with scripts and the main thread | none | main and a worker both under `libmonosgen-2.0.so` / JIT frames (anonymous memory) with a `ResourceLoader` frame below one of them |
| the conversion itself | the ASTC overlay (B) removes the conversions; if the hang goes away only with it, it is timing, not a fix | |

### Reproduction attempts on the desktop (VERIFIED, no hang)

Same engine source and patches, linux-x86_64, lavapipe, with `DROIDDECK_DIRECT_FORCE_NO_BC=1` so every BC texture takes the phone's path:
- 240 BC textures of 1024 and 2048 px: threaded requests for all, main-thread `load()` of every third at the same time, free, repeat: 150 cycles, no stall.
- The same with 120 shader materials and 120 scenes (sprite, GPU particles) that use the textures: 60 cycles, no stall.
- The game's own pack to its Steam dialog (no Steam, sandboxed): 3 conversions, no stall.

GDScript only; the game's C# preloader and scenes cannot be run without Steam, so this does not clear the engine.

### The watchdog (VERIFIED on the desktop, compiled for bionic, not run on a phone)

`tools/direct/engine/src/direct_diag.{h,cpp}`, put into `core/` by `patches/direct_diag.py`. A side thread; when `Main::iteration` has not finished for `DROIDDECK_DIRECT_STALL_DUMP` seconds (the host sets 10; `0` = off) it writes, to logcat tag `DirectStall`, to stderr and to `<files>/direct/logs/stall.txt`:
- a header (seconds since process start, frames so far, thread count) and the counters, including work in flight (`tex convert ... 2 running`);
- for every thread: tid, name, state, CPU ticks and its stack as `module+0xoffset` (the thread is signalled and walks its own frame pointers on arm64; `process_vm_readv` keeps a bad pointer from faulting). Threads that block signals (driver threads) are listed without a stack;
- exported names for the addresses (`dladdr`), last, because the linker's lock could be held;
- a second dump after three times the limit (CPU ticks show whether anything moved), and `frames resumed after N s` if it was only slow.

It uses no engine lock and no heap. `tools/direct/engine/symbolize_stall.py stall.txt godot.syms` adds function names for the stripped engine library and prints one line per thread. Tested: `tests/diag_test.cpp` (15 checks), and in `tools/direct/tex/tests/run_textest.sh` against the real engine binary (a main thread blocked 5 s: one dump, `OS_Unix::delay_usec` under `Main::iteration` after naming). It also caught a real start-up hang during this work: the engine sitting in `OS_LinuxBSD::alert` under `GDMono::initialize` (my launch folder was missing).

JIT-compiled C# frames are addresses in anonymous memory; at the very end of a dump the watchdog asks Mono for their method names (`mono_pmip_u`, exported by the kit's `libmonosgen-2.0.so`; `DROIDDECK_DIRECT_STALL_MONO=0` turns that off). This last step runs runtime code on a thread Mono does not know and has **not been run anywhere** (no desktop Mono with JIT frames to walk: the x86-64 build unwinds with `backtrace()`, which stops at JIT code); if it crashes, the dump before it is already written.

Limits: the engine draws no frames while the activity is paused, so leaving the app for more than 10 s also writes a dump (two at most per pause; the header's frame count and the main thread's stack in the render-thread wait tell it apart); frames inside the Mali driver appear as `libGLES_mali.so+offset` or similar; a main-thread load longer than 10 s would also produce a dump (lab 7's longest gap was 1.7 s).

From Java (INFERRED from Android's documented behaviour, not run): `DROIDDECK_DIRECT_STALL_SIGQUIT=1` makes the watchdog send SIGQUIT to its own process after the first dump, so ART writes its all-thread trace (Java and native frames, system library names) to `/data/anr`, which only `adb bugreport` can read on a user build. Without the switch the same is `kill -3 <pid>` from the rootfs shell (it has the app's uid).

## B. Textures

### Census of the owner's pack (VERIFIED: desktop copy, v0.114.0, 2,156,539,801 bytes, sha256 `d55520ce...9c34`, pack key `3bade25e6e5f84ec`)

| Stored as | Count | Megapixels | Stored MiB | RGBA8 MiB (the phone today) | ASTC 4x4 | 6x6 | 8x8 |
|---|---|---|---|---|---|---|---|
| BPTC (BC7) | 975 | 847.0 | 808 | 3231 | 808 | 360 | 202 |
| DXT5 | 542 | 174.8 | 167 | 667 | 167 | 74 | 42 |
| DXT1 | 55 | 25.1 | 12 | 96 | 24 | 11 | 6 |
| **BC total** | **1572** | 1046.9 | 987 | **3994** | **998** | 445 | 250 |
| lossless WebP in `.ctex` (RGBA8 on every platform) | 2455 | 973.5 | 281 | 3714 | 929 | 415 | 233 |
| RGBAH | 1 | 0.26 | 2 | 1 | | | |

- 11 textures have mipmaps, so dropping top mips saves nothing. 211 textures are 2048 px or more on a side and are 46 % of all RGBA8 bytes.
- All 4028 are reached through `.import` remaps; the `.bptc.ctex` / `.s3tc.ctex` suffix is only a name, the format comes from the file's header. Spine atlases and TexturePacker sheets resolve to the same imported textures.
- Godot 4.5.1 has image formats for ASTC 4x4 and 8x8 only; 5x5 and 6x6 would need an engine patch.
- What is loaded at the menu is a small part: the bridge's own count for the container game is 174 MB of BC at the menu and 122 MB in a fight (VERIFIED, lab 3 server log). Expanded that is about 700 MB, so **about 0.5 GB of the 1.68 GB at the menu is the expansion** (INFERRED; it matches Direct's 1.68 GB against the container game's 1.08 to 1.34 GB).

### Encoding (VERIFIED on the desktop, a Ryzen 7 7800X3D with another build running; estimated for the phone)

| Whole BC set, `droiddeck-ctex-astc` | 8 threads wall | per CPU-second |
|---|---|---|
| 4x4 medium (effort 60) | 17 to 20 s | 6.8 to 8.1 Mpx |
| 4x4 fastest | 7 s | 20.6 Mpx |
| 6x6 medium (patched copy, not in the tree) | 24 s | 5.9 Mpx |

- Phone estimate for 4x4 medium (INFERRED, per-core ratios assumed): 3 to 6 minutes on one core, 1 to 2 minutes on the four big cores before thermal limits. The one real figure, the container experiment's "about 4 minutes, one core" for 921 MB, is 3.9 Mpx/s and fits.
- Quality, PSNR of the ASTC decode against the BC decode, median over the 1572: 4x4 medium 55.5 dB colour / 53.3 alpha (minimum 35.8 / 33.1); 6x6 43.8 / 42.4 (minimum 26.4); 8x8 39.3 / 38.0 (minimum 22.8). Atlases are the weak spot at larger blocks (`card_atlas_0`: 44.2, 35.0, 30.9 dB). Medium is 1 to 2 dB better than fastest. **4x4 is the choice.**
- Storage: 1,047 MB for the BC set at 4x4 (measured: the overlay built here is 1,047,186,180 bytes, 19.7 s).

### Routes

| Route | Verdict |
|---|---|
| (1) transcode on the phone into a cache keyed by the pack | The same tool runs in the phone's rootfs (`/usr/local/bin/droiddeck-ctex-astc` is there for the container's `tex-astc` experiment; `direct_texpack.py` needs only python). Works today by hand (lab step). Making the host start it in the background on first launch is the follow-up. |
| (2) build on the owner's desktop and push | **Implemented and used first**: 20 s on the desktop, one push of 1.05 GB. Valid only if the phone's pack has the same key. |
| (3) engine side | The pack has no ASTC or ETC2 variants (the developers build them, `imported_formats` says so, but this depot has none). Mipmaps: 11 textures. Implemented as stopgap: `DROIDDECK_DIRECT_TEX_HALF_ABOVE=<px>` decodes large unsupported BC textures at half size (the bytes of BC, a quarter of RGBA8) and keeps the logical size; no cache, but the decode time stays and sharpness drops. |
| (4) what the container does | The bridge reports BC as supported and transcodes each upload on the GPU to ASTC 4x4 / ETC2 / EAC of the same block size, with no decoded copy (VERIFIED, `MaliBridge/server/server_emu_bcn.c`, lab 3 logs: `texture formats on gpu: s3tc yes, bptc yes`, 0 conversion warnings in 21 runs). Direct has no bridge; the equivalent would be a compute transcode inside the engine at upload, a larger patch than the overlay, and it would not shorten loading. Not done. |

### What is implemented

- **Tool** `tools/direct/tex/direct_texpack.py` (`key`, `build`, `check`): reads the game's pack, feeds every `.ctex` to `droiddeck-ctex-astc`, writes `astc-<key>.pck` holding only the converted textures under their own `res://` paths, plus `astc-<key>.json`. `<key>` = first 16 hex digits of the SHA-256 of the pack's directory (every path, size and md5). It writes under a temporary name and renames; the game's pack is opened read-only. The overlay is derived from game files: it lives under `output/` on the desktop and in the app's files on the phone, nowhere else.
- **Engine** `patches/direct_overlay_packs.py`: `DROIDDECK_DIRECT_OVERLAY_PACKS=<pack>[:<pack>]`, each mounted after the main pack with "replace files". A pack that cannot be opened is logged and skipped.
- **Host** `DirectTex.kt`: computes the installed pack's key, and if `<files>/direct/tex/<appid>/astc-<key>.pck` exists sets the variable. `DROIDDECK_DIRECT_TEX=off` ignores it. After a game update the key changes and the old overlay is not used (the log names it). Logcat `DirectLaunch`: `textures: ASTC overlay ... mounted over ...` or `textures: no ASTC overlay for pack key <key> ...`.
- **Test switch** `DROIDDECK_DIRECT_FORCE_NO_BC=1`: the device reports no BC format.

### Tests (synthetic textures only; VERIFIED locally, CI runs the same)

- `tools/direct/tex/tests/test_texpack.py` (7): key equal to the host's (`DirectTexTest.kt` holds the same bytes and key), pack round trip, overlay holds only converted textures under their own paths with the logical size kept, the game's pack unchanged byte for byte, `check` refuses another pack's or a damaged overlay, a failed converter leaves nothing.
- `DirectTexTest.kt` (5): key, key changes with any directory byte, matching overlay mounted, another version's not, truncated not, `off`, typo refused, defaults overridable.
- `run_textest.sh` on the desktop engine under Xvfb + lavapipe, 48 BC3/BC7 textures, load / free / reload cycles: texture memory 21 MB sampled as BC, 72 to 78 MB with no BC (the phone's path), 45 MB with half size above 1024; with the overlay the engine reads ASTC from the overlay and BC from nowhere, a file in a later overlay wins, a missing overlay is skipped, and the centre pixel is the same in every arm. lavapipe here cannot sample ASTC either, so **ASTC staying compressed on the GPU is not shown on the desktop**; the script checks it only on a driver that can.
- The game's own pack on the desktop engine to its Steam dialog (local only): without the overlay 3 BC conversions, with the real overlay 0 BC and 3 ASTC ones (so the game's textures come from the overlay), the dialog comes up in both; with half size 24.7 MB uploaded against 63.2 MB.

### Not done

- The 2455 lossless textures stay RGBA8 (as on every platform). Converting them too would take what is loaded of them to a quarter (3714 to 929 MiB if all were loaded); it needs a WebP decoder in the converter, costs about twice the encode time per pixel, makes the overlay 2 GB, and trades the developers' lossless choice for 53 dB. Card portraits are 2437 MiB of it.
- The memory target of 2.5 GB available is not reachable by textures: in lab 7 the whole Steam container session sat behind Direct (its interface alone holds about 1.4 GB of GPU memory, lab memory-1).

## C. Launch time (VERIFIED from lab 7's logcat timestamps, 17 starts; ranges)

| Phase | Seconds | What |
|---|---|---|
| `am start` to engine banner | 0.6 to 1.0 | activity, launch folder (0.03; 0.4 on the first start), process, native setup |
| Vulkan device, Mono start, pre-init | 0.5 to 0.9 | pre-init 0.16 to 0.27 |
| to `OnGodotSetupCompleted` | 0.75 to 1.2 | silent; assembly load and JIT (INFERRED) |
| Steam init | 0.10 to 0.26 | (not 1.35 s) |
| to main loop, locale, ModelDb, saves, up to the logo preload | 2.9 to 3.8 | mostly silent C# on the main thread, 5 conversions |
| **subtotal to the logo preload** | **5.6 to 7.4** | |
| logo and `MainMenuEssentials` preloads | 0.6 to 1.0 | 18 conversions on workers; frames already shown |
| **`MainMenuEssentials` complete to the menu** | **9.9 to 10.4** | 60 fps with no conversion at all for about 8.5 s (the intro logo, INFERRED), then 1.4 to 1.7 s without a frame (the menu scene load) |
| **total** | **16.2 to 18.8** | the game's own figure, 15.8 to 18.2, starts 0.4 to 0.8 s later |

- Conversions before the menu: 25 to 29 of about 220; windows that contain any texture load add up to 1.0 to 1.5 s, file reads included. **B removes a few tenths of a second before the menu** (INFERRED), plus part of the 1.8 to 2.3 s freeze right after the menu (9 atlas loads on the main thread) and of the 4.5 to 8.6 s `Common` preload behind it.
- **Next biggest item: the 10 s logo phase.** It is the game's own, it is the same length when the phone is hot, and no input was sent during any launch, so whether a tap skips it is unknown. Proposal: the lab taps once during the logo; if it skips, the host can send that tap (or the pad's A) once the first frames are up. If it does not, 10 s to the menu is out of reach without changing game behaviour.
- After that: the 2.9 to 3.8 s of C# start-up (these starts had 0 ahead-of-time images; D2's images are the lever), then the 1.4 to 1.7 s menu load.
- Like with like against the container: the container game's own line is 13.0 to 14.1 s (lab 3 and 4 logs), Direct's 15.8 to 18.2 s. Lab 3's "engine up 2.9 to 4.1 s" is the launch script choosing the engine, before any engine code; its "28 s game to menu" is a screenshot poll every 5 s. From request to the menu line both paths take 16 to 19 s (INFERRED for the container, its log has no timestamps).
- The logs could not say what the silent gaps are. `DROIDDECK_NATIVE_LOG_TIME` does nothing on Android (the patch covers the stdout logger only). So: `DROIDDECK_DIRECT_TIMELINE=1` (host default): `direct: timeline: +<s since the process started> <mark> | frames N | tex convert N (ms, MB) | tex upload ... | pipelines N (ms) | shaders N (ms) | loads main N (ms) | loads other N (ms)` at engine start, pack mounted, rendering server ready, script languages before and after (the Mono start), `Main::start`, main scene before and after, first frame, then once a second while frames are drawn for 90 s, with the longest frame gap since the last line. The next lab log gives pipeline and shader time, main-thread load time and conversion time per phase.

## D. Cheap differences from the container path

- **Shader cache: was shared, now separate.** Direct added 3 files to the 162 in `user://shader_cache` (lab 7 manifests). The files are keyed by shader source and engine build, so a collision is unlikely (INFERRED), but the two engines differ in patches and the folder is the save tree the lab compares byte for byte. `patches/direct_render_cache_dir.py` + host default `DROIDDECK_DIRECT_RENDER_CACHE_DIR=<files>/direct/cache/<appid>/render`: `shader_cache/` and `vulkan/pipelines.*.cache` live there. Empty value in `direct_env` = stock. Tested in `run_textest.sh` (cache in the folder, none in `user://`). Cost: the first start with this build compiles into an empty cache.
- **Pipeline cache: was not shared.** The file name carries the rendering method: the container engine writes `pipelines.forward_plus.mali-g715.cache` (4.3 MB), Direct `pipelines.mobile.mali-g715.cache` (0.24 to 0.66 MB); the container's file kept its hash through lab 7 (VERIFIED, manifests). Had both used one method they would have shared a file whose header check depends on what the bridge reports (Vulkan 1.4.341 against the driver's 1.4.343): not safe to rely on, now moot.
- Direct has no equivalent of the bridge's own driver-level pipeline cache (`vkbridge-pipelines/*.vkpc`, 4.4 MB loaded); the timeline's pipeline counter will show whether that matters.
- The per-texture warning with a C# stack capture (12 logcat lines each on the main thread) goes away with the overlay; `DROIDDECK_DIRECT_TEX_WARN=0` removes it without.

## Switches added (`--es direct_env "K=V;K=V"`)

| Switch | Default from the host | Effect |
|---|---|---|
| `DROIDDECK_DIRECT_STALL_DUMP` | `10` | seconds without a frame before the dump; `0` off |
| `DROIDDECK_DIRECT_STALL_FILE` | `<files>/direct/logs/stall.txt` | appended |
| `DROIDDECK_DIRECT_STALL_SIGQUIT` | unset | `1`: SIGQUIT to itself after the first dump |
| `DROIDDECK_DIRECT_STALL_MONO` | unset (on) | `0`: no managed names at the end of a dump |
| `DROIDDECK_DIRECT_TIMELINE` | `1` | `0` off; a number = seconds of per-second lines |
| `DROIDDECK_DIRECT_TEX` | unset (`auto`) | `off`: do not mount an overlay |
| `DROIDDECK_DIRECT_OVERLAY_PACKS` | set by the host when an overlay matches | packs mounted over the game's, `:` separated |
| `DROIDDECK_DIRECT_TEX_HALF_ABOVE` | unset | px; stopgap half-size decode |
| `DROIDDECK_DIRECT_TEX_WARN` | unset | `0`: no warning per converted texture |
| `DROIDDECK_DIRECT_TEX_QUEUE` | unset | `1`: textures created off the main thread are uploaded on it |
| `DROIDDECK_DIRECT_LOAD_PUMP` | unset | `1`: candidate fix for the hang |
| `DROIDDECK_DIRECT_RENDER_CACHE_DIR` | `<files>/direct/cache/<appid>/render` | empty = caches in `user://` as before |
| `DROIDDECK_DIRECT_FORCE_NO_BC` | unset | desktop test only |

## Build

See "CI" at the end of this file for run ids and the APK.

## What the lab must do and capture

Base: the lab 7 state (shim, proxy and launcher unchanged: this branch does not touch `tools/direct/steam`). Install the APK in place. Use the copy of the save tree and the abort guard as in lab 7. For every start keep the full logcat (`-b all -v epoch`) and pull `<files>/direct/logs/godot.log` and `stall.txt`.

1. **The hang, stock.** Fight, Save and Quit, wait 45 s (two dumps: at 10 s and 30 s). Capture `adb logcat -d -s DirectStall` and `stall.txt`; `ps -T` as before. Then on the desktop: `tools/direct/engine/symbolize_stall.py stall.txt <engine artifact>/godot.syms`. Post the `== threads ==` summary and the full named stacks of the main thread (`VkThread`, the one with the most CPU ticks) and of every `Thread-N`. If `stall.txt` is empty or missing, say so and send `kill -3 <pid>` from the rootfs shell, then `adb bugreport` and take `FS/data/anr/`.
2. **The candidate fix.** Same with `DROIDDECK_DIRECT_LOAD_PUMP=1`, three Save and Quit round trips. Hang or not; if it still hangs, the dump again.
3. If 2 still hangs: `DROIDDECK_DIRECT_TEX_QUEUE=1`, then `DROIDDECK_DIRECT_TEX_WARN=0`, one at a time, same capture.
4. **Overlay.** Read the key in logcat `DirectLaunch` (`textures: no ASTC overlay for pack key <key>`).
   - Key `3bade25e6e5f84ec`: push `~/projects/droiddeck/output/direct/engine-mem/overlay/astc-3bade25e6e5f84ec.pck` (sha256 `7dab0eb5...ee33`, 1,047,186,180 bytes) to `<files>/direct/tex/2868840/` (through the app's external files folder and the rootfs shell, mode 644), check the sha256 on the phone.
   - Another key: build on the phone, session idle, from the rootfs shell: `python3 direct_texpack.py build --pack "<game>/SlayTheSpire2.pck" --out-dir <files>/direct/tex/2868840 --threads 4` (push the script; the converter is `/usr/local/bin/droiddeck-ctex-astc`; if it is not there, say so). Record the seconds it prints, the battery temperature before and after, and free storage.
   - Start Direct. Capture: the `textures: ASTC overlay ...` line, `direct: overlay pack ... mounted`, the count of `converting to RGBA8` lines (expected 0 for BPTC/DXT; any `ASTC_4x4 not supported` line means the driver refused ASTC: stop and report), `dumpsys meminfo` of `:direct` at the menu (`GL mtrack`, PSS), MemAvailable at the menu and the minimum in one fight, screenshots of the menu, a card reward screen and a fight for a visual check against lab 7's.
   - Repeat Save and Quit with the overlay and no other switch: hang or not.
5. **Stopgap for comparison** (overlay off: `DROIDDECK_DIRECT_TEX=off;DROIDDECK_DIRECT_TEX_HALF_ABOVE=1024`): the same memory figures and screenshots.
6. **Timeline.** From any start to the menu: all `direct: timeline:` lines from `godot.log`. Then one start where the screen is tapped once about 2 s after the first frames (during the logo): does the menu come earlier, and by how much.
7. **Caches.** After one start on the real tree: the save-tree manifest must show no change under `shader_cache/` and `vulkan/`; `<files>/direct/cache/2868840/render/` holds both. Note the first start's time to the menu against the second (empty against warm cache).
8. With the hang gone (by 2, or by the overlay): lab 4's warm-fight discipline, which lab 7 could not run.

## CI

| | |
|---|---|
| Direct engine build | the run on the last code commit of this branch; id, result and the APK run are in the issue #14 comment and in `docs/direct/engine-mem-build.md` |
