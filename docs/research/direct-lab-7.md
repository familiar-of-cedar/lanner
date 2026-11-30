# Direct to the main menu and a measured fight on the Pixel 10a (lab 7, issues #14, #19, #21, #18)

Pixel 10a `$ANDROID_SERIAL`, Android 17, game v0.114.0, 2026-11-30 05:43 to 07:20 PST. Build: Lanner 0.7.1 (versionCode 19) from
`direct/lab7` 5998a7c5d, Build APK run 46425991165, installed in place. Marks: **VERIFIED** = read in a log, hash or
screenshot I looked at; **INFERRED** = reasoned. Artifacts outside the repo: `~/projects/droiddeck/output/lab7/` (`logs/`,
`shots/`, `manifests/`, `bench/<arm>/`, `scripts/`, `ci/`, `apk-prev/`).

## Answer

**Direct reaches the game's real main menu with real Steam (offline), on the copy and on the real save tree, and plays the
bench fight. All three lab-6 blockers are fixed. No fix build was needed (0 of 3 cycles).**

- Mono start-up: the pre-init hook ran and `ModelDb.Init` passed; no `KeyNotFoundException` in any of 18 starts.
- Save time: the local time the game logs is the file's real mtime. A first start copies the 3 files the container path
  also copies, a second start copies 0. The guard never alarmed. On the real tree every save file kept its sha256.
- Steam: init through shim and proxy, the launcher reaps the proxy and Steam stops tracking it at the game's quit or kill.
  Direct wrote to Steam remote storage exactly what the container path writes at a quit (3 files, same bytes).

**It is not playable as shipped, for four new reasons** (none touches saves):

1. **The on-screen pad does nothing once Steam is initialised** (main menu and fight; A held 300 ms, swipe-pad flicks), although
   `DirectPad` logs `connected as joypad 15`. Touch works. INFERRED: with Steam up the game takes controllers from Steam Input
   (`ISteamInput_Init`, `GetConnectedControllers` 2 calls) and does not use the engine's joypad; lab 5 had no Steam and the pad worked.
2. **Save and Quit hangs the game on the way back to the main menu** (2 of 2): a nearly black menu frame, `--print-fps`
   stops, every thread sleeps. Last lines are texture conversions on worker threads. Quit from the main menu works.
3. **Graphics memory: 1.68 GB at the main menu** (`GL mtrack`), MemAvailable 0.6 to 0.9 GB with the Steam session behind it
   (target 2.5 GB). The log has hundreds of `Image format BPTC_RGBA / DXT5 / DXT1 not supported by hardware, converting to
   RGBA8`: the Mali driver has no BC formats, so the Windows depot's textures are expanded to RGBA8. Android's low-memory killer
   killed cached apps during launches. INFERRED that this is also most of the 17 s to the menu.
4. **Launch to menu is 17 to 19 s** (target 10 s).

And one configuration finding: **the game's own 60 fps limit on the 120 Hz panel paces badly** (two thirds of frames at 16.7 ms,
a fifth at 8.3, an eighth at 25), with or without Swappy; **with the limit at 120 and Swappy off the fight runs at 115 fps
with animation p99 16.7 ms**, at +1.05 W and thermal status 3 by the third fight.

## Steps

| Step | Result |
|---|---|
| A preflight, rollback APK, backup, install, container check | done |
| B copy of the save tree | done |
| C Direct with Steam, offline, on the copy, to the menu | done: menu reached; checklist below |
| D fight on Direct | done with changes: touch instead of pad, one launch per fight (so every fight is the first of its launch), arm 3 skipped |
| E one start on the real tree | done: menu, quit, guard OK, every save file hash-identical |
| F `DROIDDECK_DIRECT_STEAM_PROXY=auto` | done: proxy started and stopped by the host, reaped |

### A. Preflight (VERIFIED)
Found: session IDLE, Offline On, game and boot-movie sound Off, volume 0, USB power, 80 %, 25.6 C, MemAvailable 3.6 GB,
`direct-engine` Off, Debugging tools Off (On by a real tap 05:43:38, Off by a real tap 07:20:20), Lanner 0.7.1 from
`direct/lab5-fixes` ee68de596. Rollback APK pulled: `output/lab7/apk-prev/lanner-0.7.1-lab5fixes-ee68de596.apk`, sha256
`4d315451...5429c` (equal to the installed file and to lab 6's copy). Backup `lanner-save-backup-20261130T134358Z`: tar
sha256 `af19696c...25e0` on phone and desktop, the four parts pass `sha256sum -c` on both
(`output/sts2-save-backup-20261130T134358Z`). Manifest `P0-preflight` (444 lines) is byte-identical to lab 6's final one.
Install: `adb install -r` of `4c7c88ad...0735` (signer `a40da80a...f5dc` by `apksigner`), `Success`, versionCode 19,
`apkCommit 5998a7c5d`, first-install time unchanged; manifest after it identical. Container path: offline session
`2026-11-30-08-steam` to READY with the crossed-out icon, stopped.

### B. The copy (VERIFIED)
`cp -a <files>/linuxfs/root/.local/share/SlayTheSpire2 <files>/direct/usercopy/2868840` (283 files, 26 MB; contents equal,
every ctime fresh). Two manifests of my own for this run, with sha256, size, mtime and ctime of every file: `R0-real` (the whole
real user folder, also `logs/`, `shader_cache/`, `vulkan/`) and `C0-copy`. "Real tree identical" below means **the whole
`R0-real` listing is unchanged, ctimes included**.

### C. Direct with Steam on the copy
Staged from `output/lab7/ci` (hashes checked on the phone): `lanner-steam-proxy` `4a39b179`, `lanner-steam-run` `f5c965ca` in
`/opt/lanner-steam/`, the bionic shim `42069349` as `files/direct/native/2868840/libsteam_api.so`. Launcher by hand with
`--env LANNER_STEAM_CENSUS=1`; Direct with `DROIDDECK_DIRECT_SAVE_GUARD=abort;DROIDDECK_DIRECT_USER_DIR=<copy>` and nothing else.
Two launches were refused first (the experiment switch must be On before the session starts, friction log).
Direct was started 18 times in the run; the table is from the first start that reached the menu (`C3-copy`) unless a row says otherwise.

| Checklist item | Result | Evidence |
|---|---|---|
| startup hook ran on Android's Mono | pass | `DirectPreInit: Mono: waiting for sts2` |
| string order check | pass | `"POT_OF" sorts before "POTION_OF" (ICU collation, as on the desktop)` |
| reorder summary | pass | `1867 model types in 20 categories; 13 have a static constructor that reads ModelDb`, `model list reordered for Mono (127 ms)` (127 to 210 ms over the runs; desktop 60 to 75) |
| no `KeyNotFoundException` | pass | 0 in all 19 godot.log pulls (18 starts) |
| `Syncing cloud save files` and copies | pass | first start on the fresh copy: 3 `Copying` lines (`profile.save`, `profile1/saves/progress.save`, `prefs.save`), the container's own three; second start: 0 copies, 8 `Skipping sync ... last modified time matches` |
| local time shown is the real mtime | pass | `Cloud vs local time: 11/14/2026 07:11:13 - 11/30/2026 08:28:10`; `stat -c %Y` of that file was 1796027290 = 11/30 08:28:10 UTC, while the copy's ctime was 05:45 today |
| `DirectSaveGuard` start and exit | pass | `mode abort, baseline: 278 files ...; active profile 1; limit 3 (took 23 ms)`, `OK at exit: 0 files in profiles other than the active one (profile1): 0 created, 0 rewritten, 0 deleted; limit 3; 4 in the active profile, 8 outside any profile folder` |
| proxy serves the library's own client | pass | `SteamClient021 asked for: serving the library's own ISteamClient (SteamClient())` |
| no `Missing interface adapter` | **fail** | 3 lines remain: `STEAMMUSIC_INTERFACE_VERSION001 UGC`, `STEAMHTMLSURFACE_INTERFACE_VERSION_005 AppList`, `SteamParties002 Video` (lab 6 had 4); each is followed by a `steam-bridge: ... serving` line |
| census: `IsSteamRunning`, `GetHSteamPipe` | pass | 485 in 139 s (3.5 a second), 1 (lab 6: 8159 each) |
| census: writes | pass, equal to the container path | 3 `FileWrite` at the quit, of `profile.save` and the active profile's `progress.save` and `prefs.save`, same bytes (hashes unchanged, file times and the index changed). Lab 6's manifests show the container game doing the same three at its quit. No `FileDelete`, `FileForget`, `StoreStats`, achievement or leaderboard call. `RequestCurrentStats` 1, `RequestGlobalStats` 1 (the game logs `Global stats request failed with result k_EResultNoConnection`), `SetRichPresence` 3; Steam's `stats_log`: `CAPIJobRequestUserStats - no connection to Steam`, `CAPIJobStoreUserStats::BInit() - no upload needed`, the baseline's lines; stats cache sha256 unchanged (`3c97ca1c`) |
| launcher: `proxy reaped` at quit | pass | `proxy pid 6169 exited with status 0 after 139.0 s`, `proxy reaped; Steam no longer sees pid 6169 as the game` at 13:56:07Z |
| Steam ends tracking at the quit | pass | `gameprocess_log`: `adding PID 6169` 05:53:52, `no longer tracking PID 6169` 05:56:07, `Remove 2868840 from running list` |
| the same when the engine is killed | pass | `kill -9` of `:direct` at 06:04:00.7; `proxy reaped` 14:04:01Z; Steam `no longer tracking` 06:04:02 |
| no zombie | **partly** | the proxy is gone, but each detached launcher supervisor stays `[lanner-steam-ru] <defunct>` under the guest agent until the session stops. Steam does not track it |
| launcher returns 0 quickly | pass | `proxy is listening on /tmp/lst.sock (102 ms)` |
| socket and prefix defaults | pass | `DirectLaunch: ... environment: ... LANNER_STEAM_SOCKET LANNER_STEAM_ROOT_PREFIX DROIDDECK_DIRECT_SAVE_GUARD`; `lanner-steam: connected to proxy pid 6169` with no `direct_env` entry for either |
| path translation | pass | `path translation on: container root at '/data/user/0/chat.comb.lanner/files/linuxfs'`; two `GetItemInstallInfo: Steam's path '/root/.local/share/Steam/steamapps/workshop/content/2868840/<id>' -> '<files>/linuxfs/root/...'`; the game then reads both folders (`Looking for mods to load from Steam Workshop mod ...`); `Could not open Steam Workshop folder` is gone. A third subscribed item is not installed (`Could not get Steam Workshop item install info for item 3747536911`) |
| overlay answered locally | not exercised | the game never asked (`IsOverlayEnabled` is in neither the census nor the shim log); no link was opened |
| `SetInputActionManifestFilePath`, glyphs | not called | not in the census |
| bionic probe `GetAppID` | pass | app 480, as the app's uid: `GetAppID 480`, `GetAppID matches SteamAppId 480`, exit 0 (it needs the shim path as its argument) |
| offline, no prompt | pass | below |
| `init kind 0: result 0`, game's init lines | pass | `Steamworks initialization succeeded!`, `Steam is enabled, we will write saves to steam storage. Enabled for account: True, app: True` |
| `PREINIT=0`, mistyped `USER_DIR` with `abort` | not run | |

First menu on the copy: `[Startup] Time to main menu: 16,699ms` (17.4 s from `am start`), screenshot `shots/C3-copy.png`,
MemAvailable 0.59 to 0.68 GB, `:direct` PSS 2.40 GB of which `GL mtrack` 1.68 GB. `Swappy reports a refresh period of 8.333 ms`
(lab 5: 16.667). No `avc: denied` for the socket, shim or probe.

Real tree after every Direct run of C: `R0-real` unchanged (283 files, 0 differ). Copy after the first run: the three synced
files and their `.backup`s and `settings.save` have new times, no hash changed, no new `.backup`.

### D. The fight

**Profile 3 in the copy (decision).** The profile choice is `last_profile_id` in `profile.save`, which the game keeps in the user
folder *and* in Steam remote storage and syncs cloud to local at start; the lab profile's saves must also exist in remote
storage or the sync deletes them locally. So the copy alone cannot hold it, but the real user folder is not needed: the parked
Profile 3 was put into **Steam remote storage (files and index, as lab 4 and 6 do) and into the copy only**, not into the real
native or Proton folders (`scripts/unpark-lab7.sh`, session idle). Direct on the copy then showed `Skipping sync` for all three
Profile 3 files, and Profile 3 was selected on the game's own profile screen in Direct (badge, card; screenshots
`D1-profiles`, `D1-after-select`). Profile 1 of the copy was shown at the menu and never entered. The real tree stayed
identical to `R0-real` through all of D.

**What had to change against lab 4's method.**
- Input: touch (`input swipe` drags of the same nine cards, taps on End Turn), with `--ez direct_on_screen_pad false`,
  because the pad is dead (answer 1) and its tiles eat touches. The Steam session's picture-in-picture window covers the
  enemy and End Turn and is dragged to the top left after each launch. The health checks are lab 4's (45, 39, 33, 27, 14, 8 of 45).
- One launch per fight, engine killed after it, because Save and Quit hangs (answer 2). **Every Direct fight is therefore the
  first fight of its launch, with nothing compiled yet**; lab 4 found the first fight of a container launch 4 to 6 % high in p99
  and excluded it. The arms below report fights 2 to 4 (the first excluded as lab 4 did) but none of them is "warm".
- Frames: `dumpsys SurfaceFlinger --latency` on the game's SurfaceView layer, read every 0.3 s through the fight and merged
  (2450 presents a fight, no gaps). It measures **when frames reached the screen**; a frame the engine drew late or dropped
  shows as a longer interval. It does not measure engine frame time, and values come in display ticks of 8.33 ms, so p99 is
  quantised (41.7 = 5 ticks). The container bench's `frames.csv` is gamescope's commits, the same kind of quantity.
  Animation windows are run.py's (from the press to the settle time after it; a drag is 400 ms).
- Press-to-screen: **not measured.** The probe injects into the container session's pad, which Direct does not have.
- Arm 3 (container control) **skipped**: it needs Profile 3 unparked into the real folders and selected there, which would
  have changed the real tree before step E, and each arm ended at thermal status 2 or 3. Reference from lab 4, the day before,
  same phone, warm fights at cap 60: p99 33.5 ms, 59.0 fps, 1.8 frames over 50 ms a minute, 2.50 W, 38.0 C (first fight of a launch about 36 ms).

`tools/bench/direct_fight.py` (this branch) does all of it; per fight it also checks the guard, counts cloud copies and
compares the real tree with `R0-real`.

| Arm (JIT only, no AOT images) | fps | Animation p99 ms (each fight) | Frames over 50 ms / min | Frames at 1 / 2 / 3 ticks % | Watts | Battery C at arm end, status | MemAvailable min MB | Launch to menu s |
|---|---|---|---|---|---|---|---|---|
| 1 Direct stock (Swappy on; the game's limit 60) | 58.9 | 44.5 (41.7, 50.0, 41.7, 41.7) | 29.8 | 20 / 65 / 12 | 3.47 | 40.5, 2 | 712 | 17.8 |
| 2 Swappy off + `REFRESH_HZ=120` (limit still 60) | 59.0 | 41.7 (41.7 x4) | 28.4 | 21 / 62 / 14 | 3.48 | 40.3, 2 | 671 | 18.0 |
| 2b as 2, and `fps_limit` 120 in the copy's `settings.save` (3 fights) | 115.0 | 16.7 (16.7 x3) | 14.5 | 98 / 1.2 / 0.3 | 4.52 | 41.2, 3 | 448 (first fight), 740 | 17.8 |
| lab 4 container, cap 60, warm (reference, not same day) | 59.0 | 33.5 | 1.8 | n/a | 2.50 | 38.0, 1 | 800 to 1200 | 28 (game to menu) |

Targets: p99 20 ms: met only by 2b. MemAvailable 2.5 GB: missed by 1.8 GB in every arm. Launch 10 s: missed by 8 s. Press-to-screen: not measured.

What the numbers say (VERIFIED from the per-fight records unless marked):
- **Arm 2 did not give 120**: the game applies its own settings at the real menu (`VSync: Adaptive`, `fps_limit` 60, `Project FPS: 60`).
  Lab 5's 120 was at the Steam error dialog, before settings load. The window did ask (`asked the window for 120.0 Hz, mode 2`).
- **At the limit of 60 the pacing is uneven in both arms**: the panel runs at 120 Hz now (`Swappy reports a refresh period of
  8.333 ms`; lab 5 saw 16.667), and a 60 fps limiter that is not tied to it lands frames at 1, 2 or 3 ticks. That, not the
  fight, is the p99 of 41.7: 10 % of frames are over 25 ms. INFERRED fix: either hold the surface at 60 Hz when the limit is 60 or run at 120.
- **Frames over 50 ms cluster at first use.** In every fight of arms 1 and 2 the first Strike has 5 or 6 of the fight's 17 to 26
  (a 150 ms frame 200 ms after the release, 108 to 125 ms ones around it); the three enemy turns have 1 to 4 each (108 to 150 ms,
  2.1 s and 3.4 s after End Turn); the eight later card plays share the rest, 0 to 2 each. Arm 2b: 7 to 10 a fight, 3 to 5 in
  the first Strike, 1 or 2 per enemy turn, 0 or 1 elsewhere. The same pattern in every launch, as cold JIT would give
  (INFERRED cause; no AOT arm was run to prove it).
- Power: arm 1 against lab 4's container at cap 60 is +0.97 W (INFERRED part of it: the Steam session still runs behind Direct, and
  the PiP window is composited). 2b costs +1.05 W over arm 1 (GPU rail 0.40 to 0.71 W, CPU rails 1.4 to 1.7 W).
- Heat: each arm of 6 to 8 minutes took the battery from 35.5 C to 40 to 41 C; cooling back needed the session stopped for 8 minutes.

### E. One start on the real tree (VERIFIED)
Steam remote storage was first put back to the preflight state (below) and checked. Then one Direct start with
`DROIDDECK_DIRECT_USER_DIR=<real folder>`, guard `abort`, to the menu (17.4 s, Profile 1 shown, `shots/E1-menu.png`), Quit, Yes.

- Sync: the same 3 `Copying` lines as the first start on the copy, local time `11/30/2026 08:28:10` = the files' mtime; `Skipping sync` for Profile 2; nothing for the 100 run histories (their mtime and ctime are unchanged in the manifest, so they were not rewritten).
- Guard: `mode abort, baseline: 278 files ...; active profile 1; limit 3`, `OK at exit: 0 files in profiles other than the active one (profile1) ... 4 in the active profile, 8 outside any profile folder`.
- Real tree against `R0-real`: **no save file changed hash, none added, none removed.** New times on `profile.save`, `profile1/saves/{progress,prefs}.save`, `settings.save` and the `.backup` of each (the game rewrote the same bytes, as the container game does at each launch and quit). Outside the saves: 3 new `shader_cache/.../*.vulkan.cache` files and a changed `vulkan/pipelines.mobile.mali-g715.cache` (Direct shares the engine's cache folder with the container engine; INFERRED harmless, the cache is keyed by driver; not tested with a container game launch).
- Lab manifest (hashes of remote storage, Proton and native folders): 332 files, 0 differ at the menu; after the quit only `remotecache.vdf` differs (the index, new times for the three files Direct wrote through `FileWrite`, same bytes).
- Census: 3 `FileWrite`, 2 `FileRead`, 3 `FileReadAsync`, reads otherwise; Steam `cloud_log`: `AC Exit,Sync Disabled [login=false][offlineMode=true]`; `stats_log`: `no upload needed`. Proxy reaped at 15:16:23Z, Steam `no longer tracking` 07:16:23.

### F. `DROIDDECK_DIRECT_STEAM_PROXY=auto` (VERIFIED, on the copy)
No launcher by hand. `DirectSteamProxy: start: ok lanner-steam-run: ready; supervisor pid file /tmp/lst.sock.pid, proxy pid 15885`,
`DirectLaunch: steam proxy started: ...`, `lanner-steam: connected to proxy pid 15885`, menu, Quit; `DirectSaveGuard: OK at exit`,
`DirectSteamProxy: stop: ok`, launcher log `proxy reaped` 14:49:37Z, Steam `no longer tracking PID 15885` 06:49:37. `auto` passes no census switch.

## Rule-relevant events

- **Steam was offline throughout.** Nine sessions; each start read Offline On, sound Off, volume 0; I looked at the crossed-out icon
  in four header crops (S1, S2, S5, S9); `Start offline - 1` for each session; the newest `LogOnResponse` in
  `connection_log` is 2026-11-28 02:41:53 at the end of the run; cloud log `[login=false][offlineMode=true]`. No login or Steam
  Guard prompt appeared. Direct never ran with Steam online.
- **What touched Steam**: the proxy, as the game's process, 18 times for app 2868840 (33 minutes tracked in all, offline) and once for
  app 480 (one probe init of 17 s; the phone's Steam now lists "Spacewar" first in recent games, as after lab 6). Remote
  storage: reads, and at each clean quit 3 `FileWrite`s of unchanged bytes. During D the lab profile's own files and
  `profile.save` (`last_profile_id` 3) were in remote storage, by the lab's unpark and the game's profile screen.
- **Saves at the end**: lab manifest `P9-final` is **byte-identical to `P0-preflight`** (444 lines: hashes of all 332 files of
  remote storage, Proton and native folders, sizes and times of remote storage). Restores done by hand, session idle
  (`scripts/restore-lab7.sh`, twice: before E and after it): `remote/profile3` moved to `/root/lab7-direct-aftermath/`,
  `remote/profile.save` and `remotecache.vdf` put back from the fresh backup (`cp -a`), the times of `remote/profile.save` and
  `remote/profile1/saves/{progress,prefs}.save` set back to the index's (content never differed); `sha256sum -c` of remote
  storage against the backup list rc 0, no extra or missing file. The real native folder was **not** touched by hand: it
  differs from the start only by what step E's game run did (times of 8 files, the engine's caches). `last_profile_id` 1.
  Parked Profile 3 in `/root/lab4-parked-profile3-v0114/` untouched.
- **Mishaps**: two refused launches (experiment frozen at session start), each leaving a waiting proxy that I stopped with
  `--stop` within a minute; Steam never tracked them (`gameprocess_log` has no entry: the proxy initialises Steam only when a game connects). A sampler loop and a power trace were left running for a minute after an
  aborted trial fight (my health-bar reader) and were stopped. Engine kills (`kill -9` from the app's own uid): one as the checklist's forced-quit test, two hung games, one aborted trial, and by design after each of the 11 bench fights.
- Android's low-memory killer killed cached apps of other packages during Direct launches (`com.google.android.setupwizard`, `io.heckel.ntfy`, others).
- No second adb client acted: Lanner or Direct was in front at every check, no unexpected input.
- Thermal: status 2 at the end of arms 1 and 2, status 3 (41.2 C) at the end of arm 2b; I stopped measuring there.

## Fixes
None built. `tools/bench/direct_fight.py` on `test/lab-7` is the only code. `direct/lab7-fixes` was not created.

## Phone left in (VERIFIED)
Lanner 0.7.1 versionCode 19 from `direct/lab7` 5998a7c5d (Build APK run 46425991165, sha256 `4c7c88ad...0735`). Rollback:
`adb -s $ANDROID_SERIAL install -r ~/projects/droiddeck/output/lab7/apk-prev/lanner-0.7.1-lab5fixes-ee68de596.apk`.
Session IDLE, Lanner's home in front, Offline On, game and boot-movie sound Off, media volume 0, `direct-engine` Off, Debugging
tools Off, Profile 1 selected, Profile 3 parked, lab manifest identical to the preflight one. Container path proven at the end:
offline session `2026-11-30-16-steam` to READY with the crossed-out icon, stopped. Left on purpose: `/opt/lanner-steam/` (new
proxy and launcher; lab 6's proxy as `lanner-steam-proxy.lab6`), `files/direct/lab7/` (shim and probe; the shim is **not**
in `files/direct/native/`, so Direct refuses to start), `files/direct/usercopy/2868840` (the copy, with the lab profile selected,
29 MB), `/root/lab7-direct-aftermath/`, the new backup. Battery 80 %, 38 C.

## For the next run
1. D4/D3: the pad with Steam present (answer 1). Decide whether Direct feeds the pad through Steam Input or makes the game use the engine's joypad.
2. D1: the hang after Save and Quit (answer 2); reproduce on the desktop Direct engine with a GPU without BC formats, or get a native stack from the phone (a debuggable engine build).
3. D1: textures. Transcode BC to ASTC (the container path's `tex-astc` experiment exists) so graphics memory and load time drop; re-measure memory and launch time.
4. D1: pacing. At a 60 limit hold the display at 60 Hz or pace to vsync; offer 120 by setting the game's limit, and measure it with AOT images (D2) to see how many of the first-use frames go away.
5. D3: the three remaining `Missing interface adapter` lines; the supervisor zombie under the guest agent; the PiP window over the game.
6. Lab: with the hang fixed, run lab 4's warm-fight discipline and a same-day container control; with the pad fixed, the latency probe.
