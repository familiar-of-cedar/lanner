# Direct with real Steam on the Pixel 10a (lab 6, issues #19 and #14)

Pixel 10a `$ANDROID_SERIAL`, Android 17, Lanner 0.7.1 from `direct/lab5-fixes` ee68de596 (not reinstalled), game v0.114.0,
2026-11-30 01:48 to 02:09 PST. Marks: **VERIFIED** = read in a log, hash or screenshot I looked at; **INFERRED** = reasoned.
Artifacts outside the repo: `~/projects/droiddeck/output/lab6/` (`logs/`, `shots/`, `manifests/`, `ci/`, `scripts/`).

## Answer

**The Steam side works: the game's own Steamworks init succeeds in the Android process through D3's shim, the unix socket
and the proxy, against the phone's real Steam client in offline mode. The game still does not reach the main menu, for two
reasons that are not Steam's, and the run stopped there on a save rule.**

1. **Start-up dies in the game's model database on Mono**: `KeyNotFoundException: The given key 'ENCHANTMENT.SHARP' was not
   present in the dictionary` in `BlitzRunModel..cctor`, called from `ModelDb.Init` → `Activator.CreateInstance`; the game
   shows its "Fatal Error! There was a problem starting the game." dialog (`shots/D2-menu.png`). INFERRED cause: static
   constructor timing. `ModelDb.Init` creates one instance of every model type; on Mono creating a `BlitzRunModel` runs its
   static constructor at once, which looks up a model that is registered later; CoreCLR runs such a constructor lazily
   (first static field access), after the database is full. Needs D1/D2 (a runtime switch, an AOT/JIT option for
   before-field-init types, or an ordering fix), not a host change I could make in this run.
2. **Direct reads the wrong local file time in the game's cloud-to-local save sync, so it rewrote every local save copy**
   (the STOP condition). At start the game compares each Steam remote-storage file's time with the local copy's and copies
   cloud to local when they differ. The container engine copies 3 files per launch; Direct copied all 108, Profile 1's 100 run
   histories included, leaving a `.backup` beside each (102 new files in the local mirror). The log shows why: for
   `profile1/saves/history/1794677745.run` Direct logged local time `11/28/2026 05:11:54` while the file's modification time
   was `2026-11-14 17:46:23` (= the cloud time; from the backup taken an hour earlier). VERIFIED that the time Direct used
   is not the modification time; INFERRED that it is the inode change time (the value matches when the container last
   rewrote those files, and after Direct's copy the change time is the copy's time, so every Direct launch would copy
   everything again). Where the engine gets it (Godot's Android file access under `user://`, or the `DROIDDECK_DIRECT`
   plain-file path) was not located. Content was not damaged: every existing file kept its sha256, Steam remote storage was
   not written (census below), and the tree was put back from the verified backup.

Steps E (fight) and F (JIT hitches) were **not reached**. No numbers table: nothing past the error dialog was measured.

## Step by step

| Step | Result |
|---|---|
| A preflight, backup | done |
| B proxy against real offline Steam, app 480; depot file check | done, pass (one probe artifact, below) |
| C socket path, permissions, SELinux, bionic probe as the app's uid | done, pass |
| D Direct with the shim, app 2868840 | **stopped**: Steam init OK; game start-up error on Mono; unexpected local save rewrites |
| E fight, F hitches | not reached |

### A. Preflight (VERIFIED)
Session IDLE, Offline On, game sound Off, boot-movie sound Off, media volume 0, USB power, 80 %, 28.5 C, MemAvailable 3.5 GB,
`direct-engine` Off, Debugging tools Off (On by a real tap 01:49:14, Off by a real tap 02:09:02), PAGE_SIZE 4096. Installed APK
pulled to `output/lab6/apk-prev/` (sha256 `4d315451...5429c` = lab 5's build; lab 5's rollback APK is still in `output/lab5/apk-prev`).
Backup `lanner-save-backup-20261130T094936Z`: tar sha256 `a201646a...2b0d` on phone and desktop, all four parts pass
`sha256sum -c` on both. Manifest `P0-preflight` (444 lines) is identical to lab 5's final one.

### B. Proxy + bridge + Valve's library against the real client, offline, app 480 (VERIFIED)
Artifacts: run 46366032809 (`direct/engine` a596b95d, green): `direct-steam-arm64` (`host/lanner-steam-proxy` `d4625c40...`,
`host/steam-init-probe`, `host/libsteam_api.so` glibc shim) and `direct-steam-x86_64` (`android-arm64/libsteam_api.so`
`dd72902a...`, `android-arm64/steam-init-probe`). Staged in the guest at `/opt/lanner-steam/` with Valve's library
(`6010ff50...`) and the bridge in `/opt/lanner-steam/valve/`. Commands as in #19 but with `droiddeckctl guest` (`run` starts a
gamescope program session, friction log).

- Proxy: `listening on /tmp/lst.sock; ... 988 functions resolved, 15 not in the library ...; SteamAppId=480; protocol f92b2008d9f3ecfd`,
  `[S_API] SteamAPI_Init(): Loaded '/root/.local/share/Steam/linuxarm64/steamclient.so' OK.`, `init kind 1: result 0`,
  `SteamAPI_Shutdown done`, `exit 0 (the game disconnected)`.
- Probe: `SteamAPI_InitFlat: 0 ""` and `BLoggedOn 0; GetAppID 255; universe 1; BIsSubscribed 1; IsCloudEnabledForApp 1; cloud files 0`.
- **`GetAppID 255` and no `steam-bridge:` lines are a fault of the probe, not of the path.** The probe fetches `SteamUtils010`
  with `SteamInternal_FindOrCreateUserInterface`, which the bridge maps only for four interface families; the game's
  Steamworks.NET fetches through `SteamAPI_ISteamClient_GetISteam*`, which the bridge maps. Valve's 1.65 flat `GetAppID` on a
  v010 object lands one slot early (v010 still has `GetCSERIPPort`), on `GetCurrentBatteryPower`, which is 255 on external
  power (VERIFIED in the two SDK headers). A second read-only probe that fetches the game's way (`scripts/gameway_probe.py`,
  ctypes, through the same shim and proxy) printed `GetAppID 480 ; universe 1 ; IsOverlayEnabled True ; BLoggedOn False ;
  SteamID set True ; BIsSubscribed True ; IsCloudEnabledForAccount True ; IsCloudEnabledForApp True ; cloud files 0`, and the
  proxy log then has `steam-bridge: SteamUtils010: serving SteamAPI_SteamUtils_v011`, `STEAMAPPS_INTERFACE_VERSION008: serving
  SteamAPI_SteamApps_v009` and so on. D3 should change the probe. Note `IsOverlayEnabled True` (interfaces.md S3 expected false).
- Three inits on app 480 in all (issue probe, game-way probe, bionic probe), each under a second. Steam's logs for them:
  `[AppID 480] Starting sync (init,)`, `AC Exit,Sync Disabled`, `CAPIJobStoreUserStats::BInit() - no stats found, aborting`.
- Offline evidence: setting On, crossed-out icon in the header crop of each session start, `Start offline - 1`, connection log
  `[Logged Off...] LogOff()`, cloud log `[login=false][offlineMode=true]`, and **no `LogOnResponse` dated 2026-11-30** at the
  end of the run. No login or Steam Guard prompt appeared. (`User is offline` is written at a game launch through Steam, not
  at client start: there is none for sessions without one.)
- **Depot file check (the premise of #22 holds):** the phone's Windows-depot `Steamworks.NET.dll` (sha256 `e1cd0bf2...fcf0`,
  387,584 bytes, kept on the lab host only):

      identity  Steamworks.NET, Version=1.0.0.0, Culture=neutral, PublicKeyToken=null, publickey=none
      mvid      dc8f62f2-e79c-41cd-acdd-33bda6a9d7e2  machine Amd64
      types     503, methods 3078, P/Invokes 963
      pinvoke   steam_api64 x952
      pinvoke   sdkencryptedappticket64 x11
      ClassLayout Pack=0: 1 types / Pack=1: 8 types / Pack=4: 16 types / Pack=8: 213 types

### C. The socket through the container (VERIFIED)
- The session's guest programs are not under ptrace (`TracerPid 0`) and have the app's real uid 10583. The proxy's
  `/tmp/lst.sock` is, on the Android side, **`/data/user/0/chat.comb.lanner/files/linuxfs/tmp/lst.sock`** (`srw-------`, the
  app's uid), 56 bytes, well under the 107 limit.
- Bionic probe as the app's uid: `run-as` is refused on this build, but the rootfs shell of `droiddeckctl native` is a child of
  the app (uid 10583, `u:r:untrusted_app_27:s0:c71,c258,c512,c768`, the domain `:direct` has) and can exec a bionic binary from
  `files/direct/lab6/` (with `env -u LD_PRELOAD -u LD_LIBRARY_PATH`). With `LANNER_STEAM_SOCKET=<that path>`:
  `SteamAPI_InitFlat: 0 ""` and the same second line; logcat `lanner-steam: connected to proxy pid 29053 (...)`,
  `lanner-steam: SteamAPI init result 0`. The proxy accepted the peer (same uid by `SO_PEERCRED`).
- SELinux: no `avc: denied` for the socket, the shim or the probe in the logcat of that run (the denials present are the
  session's usual ones: `/proc/N/cmdline` ioctl, tracefs, `proc_pressure_mem`). No host change was needed.

### D. Direct, app 2868840, Steam offline, no `direct_allow_no_steam`
Procedure as lab 4: Profile 3 unparked from `/root/lab4-parked-profile3-v0114/` with the session idle, selected on the game's
profile screen on the container path (badge, card, Quit, Yes; Profile 1 never entered), then Direct. Shim installed as
`files/direct/native/2868840/libsteam_api.so`. Proxy from run 46395204120 (`direct/lab6-fixes` with the census switch) started
in the session with `SteamAppId=2868840 SteamGameId=2868840 LANNER_STEAM_CENSUS=1`; Direct started with
`--es direct_env "LANNER_STEAM_SOCKET=/data/user/0/chat.comb.lanner/files/linuxfs/tmp/lst.sock;LANNER_STEAM_CONNECT_WAIT_MS=10000"`.

- First attempt, by my mistake without a proxy (the guest command was refused for a timeout over 600 s): the honest failure.
  `lanner-steam: SteamAPI init result 2: Steam is not reachable: no Steam proxy at '...lst.sock' (No such file or directory)`,
  twice, and the game's Steam error dialog. Save manifest unchanged by it.
- Second attempt (VERIFIED): `DirectLaunch: launch folder: ... native libsteam_api.so, replaced Steamworks.NET.dll in 369 ms`;
  `lanner-steam: connected to proxy pid 5436`, `SteamAPI init result 0` 1.35 s after the engine activity started; godot.log
  `Steamworks initialization succeeded!`, `Steam is enabled, we will write saves to steam storage. Enabled for account: True,
  app: True`; proxy `init kind 0: result 0` and a `steam-bridge:` line per interface. Then the cloud-to-local sync (108 files),
  then the model-database exception and the Fatal Error dialog. 60 fps on the dialog. MemAvailable 2.35 GB with Steam's
  session behind it, 32.7 C, thermal status 0.
- **Everything the game asked Steam** (proxy census, whole session, `logs/D2-menu.proxy-final.log`): interface fetches;
  `IsSteamRunning` 8159 and `GetHSteamPipe` 8159 (one of each per frame: two synchronous round trips every frame, for D3);
  `ISteamUser_GetSteamID` 4; remote storage reads only (`GetFileCount` 4, `GetFileNameAndSize` 342, `FileExists` 217,
  `GetFileTimestamp` 216, `GetFileSize` 219, `FileReadAsync` 108, `FileReadAsyncComplete` 108, `FileRead` 3, cloud-enabled 2+2);
  UGC `GetNumSubscribedItems` 1, `GetSubscribedItems` 1, `GetItemInstallInfo` 3; `GetCurrentBetaName` 1; Steam Input `Init` 1,
  `GetConnectedControllers` 2, `GetActionSetHandle` 2, `ActivateActionSet` 2, `GetAnalogActionHandle` 1 (no per-frame Steam
  Input reads: the pad is Godot's); `InitRelayNetworkAccess` 1. **No `FileWrite`, `FileDelete`, stats, achievement, leaderboard or
  rich-presence call.** Steam's own logs agree: nothing for 2868840 in `stats_log.txt` or `cloud_log.txt` during the Direct
  session; the stats cache file kept its sha256 (`3c97ca1c...`); `remotecache.vdf` unchanged by it. The container path's
  baseline for comparison (same morning, and 93 earlier lab exits): `Loading stats from disk...success`,
  `CAPIJobRequestUserStats - no connection to Steam`, and at exit `CAPIJobStoreUserStats::BInit() - no upload needed`. Direct
  did less than that, because it never got as far as the game's stats request.
- Steam saw the proxy as the game: `gameprocess_log`: `AppID 2868840 adding PID 5436 as a tracked process` 02:02:20,
  `Game 2868840 going away; no longer tracking PID 5436` 02:05:50 (at the session stop: the proxy had exited at the game's
  quit but stayed a zombie under the guest agent, which does not reap a detached child; Steam showed its launch spinner with
  "Abort game" meanwhile). So Steam counted about 3.5 minutes of offline play of the game, as it does for any offline lab session.
- Mods: `Could not open Steam Workshop folder: /root/.local/share/Steam/steamapps/workshop/content/2868840/...` (the path Steam
  reports is the guest path, which does not exist for an Android process). Harmless here, but any path Steam returns is a guest path.
- The dialog's Quit did not react to the pad's A (three 300 ms presses); a touch on the button quit the game, the anchor
  closed, the proxy logged `SteamAPI_Shutdown done`, `exit 0 (the game disconnected)`.

**Save comparison (VERIFIED, `manifests/`):**

| Point | Against | Result |
|---|---|---|
| after the app-480 probes | preflight | 332 files, 0 differ |
| Profile 3 unparked | preflight | the expected 17 new Profile 3 files and the index |
| Profile 3 selected on the container path | unparked | `profile.save` (local mirror, its `.backup`, remote storage) and the index: the expected 4 |
| Direct without proxy | before | 0 differ |
| **Direct at the Fatal Error dialog** | before | **102 new files** (100 `profile1/saves/history/*.run.backup`, `profile2/saves/{prefs,progress}.save.backup`) and `profile3/saves/current_run.save.backup` changed, all in the native local mirror; **no existing Profile 1 file changed hash; Steam remote storage and the Proton mirror: 0 differ** |
| after quit, after session stop | the dialog | 0 differ |
| after the restore | preflight | 0 differ |
| end of run | preflight | **byte-identical manifest** (444 lines, hashes, sizes and times) |

Restore (`scripts/restore-lab6.sh`, session idle): the native mirror's `steam/` moved aside to `/root/lab6-direct-aftermath/`
and replaced by the backup's copy (`cp -a`); the live Profile 3 copies checked equal to the parked ones (`diff -r`) and moved
aside; `remote/profile.save` and `remotecache.vdf` put back from the backup; all three trees pass `sha256sum -c` against the
backup lists with no extra or missing file; `last_profile_id` 1. The parked Profile 3 in `/root/lab4-parked-profile3-v0114/`
is untouched and still the one to unpark. After the closing Steam session rewrote the index with identical bytes, its file
time was set back from the backup copy.

## Fixes
- `direct/lab6-fixes` a4346f7a1: `LANNER_STEAM_CENSUS=1`: the proxy logs each method's first call and the call counts at exit
  (unset = unchanged). CI "Direct Steam shim and proxy" run 46395204120 green. No APK build was made (0 of 3 cycles used).

## Phone left in (VERIFIED)
Lanner 0.7.1 versionCode 19 from `direct/lab5-fixes` ee68de596 (Build APK run 46388704503), unchanged. Session IDLE, Lanner in
front, Offline On, game and boot-movie sound Off, media volume 0, `direct-engine` Off, Debugging tools Off, no env lines,
Profile 1 selected, Profile 3 parked, save manifest identical to the preflight one. Container path proven after the restore:
offline Steam session `2026-11-30-07-steam` to READY with the crossed-out icon, then stopped. Left behind on purpose:
`/opt/lanner-steam/` in the guest (proxy, census proxy, glibc shim, probes, Valve's library and the bridge),
`files/direct/lab6/` (bionic shim and probe; **not** in `files/direct/native/`, so Direct refuses to start without the flag),
`/root/lab6-direct-aftermath/` (what Direct left, for inspection), the new backup.

## For the next run
1. D1: find why the game's local file time is not the modification time in Direct, fix it, and prove it off-phone with the
   game's sync log line (cloud vs local time equal for an untouched file). Until then every Direct start rewrites the whole
   local save mirror.
2. D1/D2: the `BlitzRunModel` static-constructor order on Mono (try the desktop Mono proof with a Steam double that lets
   start-up pass init, to reproduce `ENCHANTMENT.SHARP` off-phone; INFERRED: the earlier desktop Mono boot stopped at the Steam dialog, before `ModelDb.Init`).
3. D3: the probe's interface fetch; cache `IsSteamRunning` / `GetHSteamPipe` (2 round trips per frame); a wrapper that reaps
   the proxy; guest paths in Steam's answers (`GetItemInstallInfo`); `IsOverlayEnabled` is true in the session.
4. Then repeat step D from the same state (unpark, select Profile 3 on the container path, proxy with the census, Direct),
   and E/F as planned. Run the game's first Direct start on a copy of the user folder if D1 can offer a switch for it.
