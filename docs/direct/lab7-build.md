# Lanner Direct: the lab 7 build (`direct/lab7`)

One branch with everything the three squads fixed after lab run 6, plus the host wiring they left for "the host or D1". Nothing in it has run on a phone.

| | |
|---|---|
| branch | `direct/lab7`, from `direct/mono-init` with `direct/save-time` and `direct/steam-followups` merged in (history kept; the only conflict was `docs/FRICTION_LOG.md`, every section kept) |
| code head | 5998a7c5d (the docs commits on top do not touch any workflow path) |
| engine build | Direct engine build run 46421586268 (green: save-time regression, Android arm64 engine, host compile and unit tests, desktop proof) |
| other workflows | Direct Steam shim and proxy run 46421586425, Direct pre-init run 46421586299 (both green) |
| APK | Build APK run 46425991165 (green on the second attempt: the first stopped on an apt fetch for libtalloc-dev, `rerun --failed`), `direct_engine_run=46421586268`; artifact `droiddeck-apk` |
| files | `~/projects/droiddeck/output/lab7/ci/` (`apk/app-release.apk`, `steam-arm64/host/` proxy + `lanner-steam-run`, `steam-x86_64/android-arm64/libsteam_api.so` the bionic shim, `engine/`), `SHA256SUMS`, `RUNS.txt` |
| APK sha256 | `4c7c88adb7bf69c8426f685465bd1a1e05479a350a4b3b82c67d79c7ff900735` |

What was checked in the APK (`unzip`, `aapt2 dump badging`, `apksigner verify --print-certs`): `package chat.comb.lanner versionCode 19 versionName 0.7.1`, signer SHA-256 `a40da80a...f5dc` (verifies);
`lib/arm64-v8a/libgodot_android.so` has the same ELF build id (`78de52594bb61633`) as the engine run's library and contains the string `DROIDDECK_DIRECT_CTIME_FLOOR`, which only the
`android_direct_mtime` patch adds (the engine job's step "The save-time patch is in the tree the library was built from" asserts `android_direct_mtime.py` in `drivers/unix/file_access_unix.cpp` before the library is
packed); `assets/direct/kit.zip` holds `Lanner.Direct.PreInit.dll` (sha256 `882ea20e...f756e5`, the file mono-init-1 tested); `assets/direct/managed/Steamworks.NET.dll` (release 2024.8.0, sha256 `7ea3fb92...fcbfc`) with `Steamworks.NET.LICENSE.txt`.
Note the bionic shim is inside the artifact named `direct-steam-x86_64`, at `android-arm64/libsteam_api.so`.

Base for the lab: Lanner 0.7.1, versionCode 19, signing certificate SHA-256 `a40da80a59d170caa950cf15c18c454d47a39b26989d8b640ecd745ba71bf5dc`
(the build on the phone), so `adb install -r` keeps data and sign-in.

## 1. What is in the build

| piece | what | doc |
|---|---|---|
| Mono static-initialisation fix | `Lanner.Direct.PreInit.dll` in the kit, run as a .NET startup hook (`STARTUP_HOOKS=Lanner.Direct.PreInit` in `direct.properties`); reorders the game's model list on Mono so `ModelDb.Init` no longer dies on `ENCHANTMENT.SHARP` | mono-init-1.md |
| true file mtime | engine patch `android_direct_mtime.py`: Godot's Android `FileAccessUnix` stops answering max(mtime, ctime); the Android engine library is rebuilt from a tree with it (the engine job asserts the patch is in the built tree) | save-time-1.md |
| save guard | `DirectSaveGuard` in the host: snapshot of the user folder, alarm (log, `logs/save-guard.txt`, toast) or kill on changes to non-active profiles | save-time-1.md |
| Steam proxy and shim (protocol hash `c0d71612b84539c7`) | client-object fix, cached `IsSteamRunning`/`GetHSteamPipe`, `lanner-steam-run` launcher, path translation, overlay answered locally, UGC argument skew. **Shim and proxy must both come from this branch's CI** | steam-3.md |
| host wiring (new here) | Steam socket and root-prefix defaults, optional proxy start/stop (`DROIDDECK_DIRECT_STEAM_PROXY=auto`, off), abort guard + copied user folder | this file, interfaces.md |

Left where it was (e): the component preload (`System.load` of `libmonosgen-2.0.so` and `libmono-component-marshal-ilgen.so`, commit c457afac9) stays in
`DirectEngineActivity`. Moving it into the engine patch would be a C++ change to library loading that only a phone run can prove, and the host path
works as lab 5 showed; it is a candidate for after lab 7.

## 2. Switches (`--es direct_env "K=V;K=V"`, entries separated by `;` or newlines; the value may not contain `;`)

Host and engine (all optional):

| switch | values | effect |
|---|---|---|
| `DROIDDECK_DIRECT_PREINIT` | unset/`1` on; `0`/`off` hook not loaded (lab-6 behaviour); `dry` analyse and log only; `force` act on CoreCLR too | mono-init |
| `DROIDDECK_DIRECT_PREINIT_LOG` | file | copy of the pre-init log lines |
| `DROIDDECK_DIRECT_SAVE_GUARD` | `warn` (default), `abort`, `off`; a typo refuses the launch | save guard. `abort` also refuses the launch when the user folder does not exist (it would run unguarded) |
| `DROIDDECK_DIRECT_SAVE_GUARD_MAX` | count, default 3 | files in non-active profiles tolerated |
| `DROIDDECK_DIRECT_USER_DIR` | absolute path | the engine's `user://` and the folder the guard watches. For the copy run: `cp -a` the real tree to e.g. `<files>/direct/usercopy/2868840/` first; the host uses this folder for the guard and the mod check, and does not create it |
| `DROIDDECK_DIRECT_CTIME_FLOOR` | `1` | engine: the stock max(mtime, ctime) behaviour, diagnosis only |
| `DROIDDECK_DIRECT_STEAM_PROXY` | unset/`off` (the lab starts the proxy by hand), `auto` | the host starts `lanner-steam-run` in the container before the engine and stops it after. Needs a running session and Debugging tools on. **Not run on a phone** |
| `DROIDDECK_DIRECT_STEAM_PROXY_DIR`, `..._WAIT_MS` | default `/opt/lanner-steam`, `90000` | layout of the proxy files in the guest, wait for the game's connection |
| `LANNER_STEAM_SOCKET` | default `<files>/linuxfs/tmp/lst.sock` (set whenever a shim is installed) | override only if the launcher uses another `--socket` |
| `LANNER_STEAM_ROOT_PREFIX` | default `<files>/linuxfs` from the app's real files dir (set whenever a shim is installed); empty value = no translation | container path to Android path |
| `LANNER_STEAM_PATH_MAP` | `container=android:container=android` (`:` not `;`) | other libraries (`/mnt/droiddeck-lib/<id>`) |
| `LANNER_STEAM_CACHE=0`, `LANNER_STEAM_IS_RUNNING_TTL_MS`, `LANNER_STEAM_CALL_TIMEOUT_MS`, `LANNER_STEAM_PUMP_BUDGET_US` | | shim tuning / turning the cache off for comparison |
| `DROIDDECK_DIRECT_MONO_AOT_MODE`, `..._MONO_OPTIONS`, `..._MONO_CENSUS`, `..._REFRESH_HZ`, `..._SWAPPY` | as in the earlier docs | unchanged |

The proxy's own switch is not an engine variable: `LANNER_STEAM_CENSUS=1` goes to the launcher as `--env LANNER_STEAM_CENSUS=1` (by hand; `auto` does not pass it).

Example, the recommended first run (copy of the save tree, abort guard, proxy started by hand):

```
adb shell am start -n chat.comb.lanner/.direct.DirectLaunchActivity --es direct_app_id 2868840 \
  --es direct_env "DROIDDECK_DIRECT_SAVE_GUARD=abort;DROIDDECK_DIRECT_USER_DIR=/data/user/0/chat.comb.lanner/files/direct/usercopy/2868840"
```

With the host starting the proxy: add `;DROIDDECK_DIRECT_STEAM_PROXY=auto`.

## 3. Launch sequence with Steam

Full table in `interfaces.md` ("A Direct launch with Steam"). Short:

1. APK installed in place (`adb install -r`); the new bionic shim `libsteam_api.so` (artifact `direct-steam-x86_64`) in `files/direct/native/2868840/`; `/opt/lanner-steam/` in the guest holds `lanner-steam-run`, `lanner-steam-proxy` (artifact `direct-steam-arm64`, `host/`) and Valve's library (`valve/libsteam_api64.so`, with `libsteam_api.so` beside it). The Steamworks.NET the game uses is the APK's asset (pinned by sha256).
2. Container session up, Steam offline-logged in. For the copy run: `cp -a` the user folder.
3. Proxy: `droiddeckctl guest -- /opt/lanner-steam/lanner-steam-run --detach --app 2868840 --socket /tmp/lst.sock --lib /opt/lanner-steam/valve/libsteam_api64.so --proxy /opt/lanner-steam/lanner-steam-proxy --wait-ms 90000 --log /tmp/lanner-steam-2868840.log` (skip with `auto`).
4. Start Direct (the `am start` above). Socket and path prefix need no `direct_env` entry now.
5. End: the log shows `proxy reaped`; `--stop --socket /tmp/lst.sock` ends it early.

## 4. Checklist for the phone run (consolidated from mono-init-1, save-time-1, steam-3 and their issue comments; nothing dropped)

**Before anything**
- [ ] Back up the save tree and Steam's `remote/` (fresh), and take the save manifest (sha256 of every file, `.backup` list) before the run.
- [ ] Install the APK in place; check `dumpsys package chat.comb.lanner`: versionCode 19 (0.7.1) and the signer above.
- [ ] Shim and proxy are from this branch's artifacts (a mismatched pair refuses to talk, by design).

**Mono static initialisation (mono-init-1, issue #14 comment)**
- [ ] `adb logcat -s DirectPreInit`: `Mono: waiting for sts2`, a `string order check` line, `13 have a static constructor that reads ModelDb`, `model list reordered for Mono (N ms)`; `direct.properties` of the launch folder has `STARTUP_HOOKS=Lanner.Direct.PreInit`.
- [ ] The `string order check` line should say "ICU collation, as on the desktop" (without ICU relic/potion lists order differently from a desktop; seeded picks could differ). Report it either way.
- [ ] If the game still dies in `ModelDb.Init`: the type in the `TypeInitializationException` and the `DirectPreInit` lines (none = hook did not run; lines + another type = an initialiser the scan does not see).
- [ ] `DROIDDECK_DIRECT_PREINIT=0` restores the lab-6 failure; `=dry` logs only (use to compare if needed).
- [ ] The cost on the phone (60 to 75 ms on the desktop); anything after essential initialisation that needs Steam (the main menu itself) is unverified; the Android build of Mono 9.0.23 and the Windows depot's `sts2.dll` are unverified.

**Save time and guard (save-time-1)**
- [ ] First session on a copy of the user folder (`cp -a`, all ctimes fresh, the worst case for the old bug) with the guard in `abort`; then the real tree.
- [ ] `godot.log`: after `Syncing cloud save files to the local save directory`, no `Copying ... from cloud to local` for untouched files (expected: the container's own 3, or 0). Count the `Copying` lines (Info level); `Skipping sync` lines (Debug) may not print. For any `Copying` line the "Cloud vs local time" local value must be the file's real mtime (`stat -c %Y`), not a recent time.
- [ ] Save manifest after the run: no new `.backup` files outside the active profile, every sha256 unchanged.
- [ ] `adb logcat -s DirectSaveGuard`: at start `mode abort (or warn), baseline: N files ...; active profile 3; limit 3`; at a clean exit `OK at exit: 0 files in profiles other than the active one`; or the ALARM block and `files/direct/logs/save-guard.txt`. With `abort` the kill is not a clean game exit and leaves no exit line.
- [ ] Before any online run: Proxy census shows no `FileWrite`/`FileDelete`/`FileForget` from the sync phase (look for a burst of `FileWrite` at start; no `OverwriteCloudWithLocal`); Steam's `cloud_log.txt` for the app shows no start-up upload. Caveat: a local file genuinely newer than its cloud copy is overwritten by the cloud bytes at start on both paths (the game's design; `.backup` is the net).
- [ ] The phone's own file time: the engine log line that shows the time the game used; whether Mono's `File.SetLastWriteTimeUtc` keeps second precision exactly (a 1 s skew on a file the container wrote is the container's normal skew). The `Os.lstat` stat and the toast/kill paths in `DirectEngineActivity` have only been compiled, not run.

**Steam proxy and shim (steam-3 section 7; issue #19 and #14 comments)**
- [ ] Launcher: starts and returns 0 with a proxy pid in well under a second; `/tmp/lanner-steam-2868840.log` shows `started proxy pid`, `listening`, then at the game's quit **`proxy reaped`**; `ps` shows no zombie and no `lanner-steam-*` process; Steam's `gameprocess_log` shows `no longer tracking PID` at the game's quit, not at the session stop. Repeat with `am force-stop` of the engine: same within a few seconds. The proxy's pid is not in the guest's process list afterwards. (INFERRED, to confirm: with `--detach` the supervisor outlives the `droiddeckctl guest` command.)
- [ ] Proxy log at start: `SteamClient021 asked for: serving the library's own ISteamClient (SteamClient())` and **no** `Missing interface adapter ...` line; the `steam-bridge:` lines for the other fetches as in lab 6.
- [ ] `LANNER_STEAM_CENSUS=1` (launcher `--env`): `IsSteamRunning` about 4 a second, `GetHSteamPipe` one or a few (lab 6: 8159 each); the latency of a `RunCallbacks` frame from the `lanner-steam:` logs or `dumpsys gfxinfo` (never measured on the phone).
- [ ] Overlay: logs `IsOverlayEnabled is answered in this process`; the proxy census has no `IsOverlayEnabled`; what `OpenUrl` does (a credits link) through the game's own fallback: observe and report it.
- [ ] Paths: shim logs `path translation on` (the prefix is now the host's default; check it is the real files dir) and, for `GetItemInstallInfo`, `Steam's path '/root/.local/share/Steam/steamapps/workshop/content/...' -> '<files>/linuxfs/root/...'`; the game's `Could not open Steam Workshop folder` line is gone (or no workshop item is subscribed). `SetInputActionManifestFilePath`: what path the game gives (a `<files>/linuxfs/...` one is translated; others log "not under any mapped root"), and whether the glyph SVG the game gets back opens.
- [ ] The bionic probe as the app's uid: `GetAppID` equals the app id (`SteamAppId=480 steam-init-probe ...` exits 101 otherwise).
- [ ] Steam still offline with no login prompt; `init kind 0: result 0`; `Steamworks initialization succeeded!`; `Steam is enabled, we will write saves to steam storage`.
- [ ] Not tested anywhere yet: the guest agent against the launcher (no phone), the latency on the phone, the `GetHSteamUser` cache (not hot), and **the host's `DROIDDECK_DIRECT_STEAM_PROXY=auto`** (new here; try it once after one successful by-hand run; look for `DirectSteamProxy` in logcat).

**Host wiring added in lab 7**
- [ ] In logcat `DirectLaunch`: `environment:` lists `LANNER_STEAM_SOCKET` and `LANNER_STEAM_ROOT_PREFIX` when the shim is installed; with them, the shim connects without a `direct_env` entry (`lanner-steam: connected to proxy pid ...`).
- [ ] `abort` with a mistyped `DROIDDECK_DIRECT_USER_DIR` must refuse the launch with a message, not start.
