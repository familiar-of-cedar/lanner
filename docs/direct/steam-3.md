# Lanner Direct, squad D3: what lab 6 found, and what changed (steam-3)

Branch `direct/steam-followups` (from `direct/lab6-fixes` a4346f7a1). Source of the findings:
`docs/research/direct-steam-on-phone-1.md` on `test/lab-6` and its raw logs. Labels as in steam-1: **VERIFIED** = observed
(a command in this doc, a test in the suite, or a lab log line quoted); **INFERRED** = reasoned, not observed. Nothing here
was run on the phone or against a live Steam client; everything below runs off-phone, against the test double or against
Valve's real library with no Steam client reachable.

| # | Lab finding | Result |
|---|---|---|
| 1 | the probe fetched `SteamUtils010` through `FindOrCreateUserInterface`: wrong slot, `GetAppID 255` | **fixed** (probe), and the same hazard **found one level up and fixed in the proxy** (the client object), see 1.3 |
| 2 | `IsSteamRunning` and `GetHSteamPipe`: 8159 round trips each | **fixed**: cached in the shim, 14.4 us per frame to 0.05 us |
| 3 | proxy left as a zombie, Steam counted the game as running | **fixed**: `lanner-steam-run`, plus proxy exits that cannot be blocked |
| 4 | Steam's paths are container paths | **fixed**: translation in the shim, 11 inputs, 3 buffers, 7 returns |
| 5 | `IsOverlayEnabled` was true | **decided and implemented**: 17 functions answered in the process, listed in 6 |
| 6 | other | UGC argument skew fixed; four unexplained Steam log lines explained; list in 7 |

## 1. Wrong vtable slots

### 1.1 The probe (VERIFIED)
Lab 6's probe fetched Utils, User, Apps and RemoteStorage with `SteamInternal_FindOrCreateUserInterface`. The steam bridge
maps that entry point for four families only (Timeline, NetworkingMessages/Sockets/Utils); for the rest the real client
serves the version asked for (SteamUtils010), the library's flat `GetAppID` is laid out for 011, and the call lands one slot
early on `GetCurrentBatteryPower` (255 on external power). `tests/init_probe.cpp` now fetches the way Steamworks.NET does
(1.2) and, if `SteamAppId` is set, fails (exit 101) when `GetAppID` disagrees. The suite runs the probe through shim, proxy and
test double and reads the proxy's call census: four `ISteamClient_GetISteam*` calls off one `SteamInternal_CreateInterface`, zero
`FindOrCreateUserInterface`. Run against the lab's old probe the same test fails
(`GetISteam* x0, FindOrCreateUserInterface x4`), so it has teeth. Every other interface fetch in the repo: the round-trip tests
use the flat accessor `SteamAPI_SteamUser_v023` (a handle from the test double, no Steam semantics); `PackTest` and the
other managed tests go through Steamworks.NET itself; `real_library.sh` stops at the failed init. Nothing else fetches by hand.

### 1.2 How Steamworks.NET 2024.8.0 obtains each interface (VERIFIED, `asmdump ifaces`, IL read, nothing run)
`tests/ifaces.sh` walks the IL of `CSteamAPIContext.Init` in the 2024.8.0 Linux build (the assembly Direct composes) and
lists every interface-handing call with the version string beside it. The same list comes out of the owner's own
`Steamworks.NET.dll` (the only difference: one extra game-server fallback), and the game's own `sts2.dll` names no accessor
at all (its only hit is `SteamUserStats.FindOrCreateLeaderboard`, a leaderboard call). So the game's interfaces are exactly
these 27 fetches (CI artifact `out/host/ifaces-output.txt` has the full table):

* the client: `SteamInternal_CreateInterface("SteamClient021")`;
* 22 interfaces: `SteamClient.GetISteam<Name>(user, pipe, "<Name>NNN")`, i.e. the flat `SteamAPI_ISteamClient_GetISteam*`;
* 4 interfaces: `SteamInternal_FindOrCreateUserInterface(user, "...")`: Timeline V001, NetworkingMessages 002,
  NetworkingSockets 012, NetworkingUtils 004.

Against the library the proxy loads (SDK 1.65), ten ask for a version the library is not built for: Apps 008 (009), Friends
017 (018), Input 006 (007), MatchmakingServers 002 (003), RemotePlay 002 (004), UGC 020 (021), UserStats 012 (013), Utils
010 (011), Timeline 001 (004), NetworkingSockets 012 (013). The bridge maps every one (the check reads `steam_bridge.c`,
requires that the number it serves equals the library's, and fails on any unmapped fetch with a different version).
GameSearch and MusicRemote do not exist in 1.65; the bridge hands out a placeholder and no flat function exists to call
(the game uses neither). `--selftest` removes the bridge's Friends, Utils or NetworkingSockets mapping in memory and demands
the check then fail (it does).

### 1.3 Could the game hit a wrong slot? Yes, one level up (VERIFIED: the header layouts, four lab log lines and the tests; INFERRED: which method each of the three silent cases ran)

> **Correction (steam-4, lab 7):** the fix described at the end of this section handed the game the library's own `SteamClient()`; that object is a `SteamClient017`, not the 023 the flat functions are laid out for, and three of the log lines survived. The proxy now creates `SteamClient023` itself: see steam-4.md section 1. The slot analysis of the 021 object below stands.
The interface *versions* are covered. The *client object* was not: the game creates `SteamClient021`, but the library's flat
`SteamAPI_ISteamClient_GetISteam*` functions call through the vtable of `SteamClient023`, and 023 has two slots fewer after
`GetISteamScreenshots` (`GetISteamGameSearch` and `GetISteamMusicRemote` are gone). The check computes the slot of every
method from both `isteamclient.h` files: twelve `GetISteam*` slots differ. On a 021 object, the bridge's "serve what the client
returns when the version matches" path ran the wrong `ISteamClient` method for **seven init-time fetches that are not
used afterwards** (HTTP, Music, HTMLSurface, Inventory, Video, ParentalSettings, Parties):

| game fetches | lands on (021 slot the 023 index hits) | lab-6 proxy log |
|---|---|---|
| Music | `GetISteamUGC` | `Missing interface adapter for STEAMMUSIC_INTERFACE_VERSION001 UGC` |
| HTMLSurface | `GetISteamMusic` | `Missing interface adapter for STEAMHTMLSURFACE_INTERFACE_VERSION_005 Music` |
| ParentalSettings | `GetISteamInventory` | `Missing interface adapter for STEAMPARENTALSETTINGS_INTERFACE_VERSION001 Inventory` |
| Parties | `GetISteamParentalSettings` | `Missing interface adapter for SteamParties002 ParentalSettings` |
| HTTP | `BShutdownIfAllPipesClosed` (false while a pipe is open) | none (returns NULL) |
| Inventory | `DEPRECATED_Remove_SteamAPI_CPostAPIResultInProcess` (void) | none; **returned a non-NULL garbage pointer** ("serving the client's, as asked") |
| Video | `Set_SteamAPI_CCheckCallbackRegisteredInProcess` (stores the user handle as a function pointer in the client) | none (NULL) |

The four log lines are the Steam client rejecting a request whose version string and method disagree; the layout analysis
predicted them before I read the log, and predicts the three silent ones as well. The bridge's fallback to the library's own
accessors (`SteamAPI_SteamHTTP_v003()` and so on, which do not use `self`) rescued every case that returned NULL, which is why
init succeeded. The game itself was never hurt: of the interfaces it uses, Apps, Friends, Matchmaking, RemoteStorage,
Screenshots, User, UserStats and Utils sit before the shifted slots, and UGC, Input, Timeline and RemotePlay are the
differing-version ones the bridge serves from the library's accessors without touching the client. But a hazard that is
neutralised by accident is a hazard.

**Fix, in the proxy (the native engine's bridge is untouched, so the container path stays as proven):** for
`SteamInternal_CreateInterface("SteamClient...")` the proxy hands out the library's own `SteamClient()`, the object its flat
functions are laid out for, and logs it once. Every other version string goes to Valve's function as asked.
Tests: `client: ...` (the shim's answer equals the library's `SteamClient()`, not the library's `CreateInterface("SteamClient021")`;
other versions pass through), and `ifaces_check.py` (fails if any shifted slot is fetched through an unfixed client). The
proxy built from the old source fails the first test. With the 1.60 library (option B in steam-1) `SteamClient()` is a 021 object
and nothing changes.

The launcher (section 3) refuses a library with no bridge in front: without it every differing-version fetch lands on the wrong
slot silently (lab 6's `GetAppID 255`).

## 2. Per-frame cost (VERIFIED, tests and numbers on this machine)

The census showed one `IsSteamRunning` and one `GetHSteamPipe` per frame (8159 each in 3.5 minutes): two synchronous round
trips: 14 us on this machine (0.1 % of a 16.6 ms frame; a unix-socket round trip on the phone will cost several times that, and each
one wakes the proxy), spent on values that do not change. Everything else in the census is start-up (108 cloud files read once, 342 `GetFileNameAndSize`, 217 `FileExists`, 216
`GetFileTimestamp`, 219 `GetFileSize`, the interface fetches) or a handful of calls; none is hot. The remote-storage reads
are deliberately not cached: cloud state is exactly what must be asked live, and 1,300 calls at 8 us are 10 ms once.

| call | cached how | why that is correct |
|---|---|---|
| `SteamAPI_GetHSteamPipe` | until the next init, shutdown, new connection or loss | INFERRED from Valve's API (the pipe is created by `SteamAPI_Init`, released by `SteamAPI_Shutdown`; nothing else changes it) and already assumed by the shim, which cached it for `RunCallbacks` (`cached_pipe`). A proxy or Steam that restarts needs a new init, which bumps the generation. Only non-zero answers are stored |
| `SteamAPI_IsSteamRunning` | at most 250 ms, `true` answers only | it is a liveness probe: Steam may exit while the game runs, so the cache must expire. 250 ms bounds how late the game learns that (the real call is itself racy at that scale); a `false` is never kept, so a Steam that appears is seen at once; and a lost proxy (the next callback pump or any failed call) drops it immediately |

Invalidation (`src/shim_core.cpp`): an entry is valid for one connection epoch and one init generation; `do_init` and `SteamAPI_Shutdown`
bump the generation, a new connection bumps the epoch, `mark_lost` clears everything, and an answer is stored only if the
epoch and generation are unchanged since *before* the call began (a reply from a replaced connection cannot be stored for the
new one). `LANNER_STEAM_CACHE=0` turns it off, `LANNER_STEAM_IS_RUNNING_TTL_MS` sets the 250 ms.
Not cached, considered: `GetHSteamUser` (called once; its value can differ per thread in Valve's library, which I could not
rule out), `ISteamUser_GetSteamID` (4 calls).

Tests: `cache: ...` (1000 calls return what Steam answered; after the proxy is killed one callback pump drops every cached answer
and `IsSteamRunning` is false, pipe 0; a new proxy is asked afresh; **exactly 53 and 52 round trips** for the sequence
first call, after the TTL, after a re-init, then 100 calls with the cache off, counted by the proxy's census).

| (this desktop, test double, one thread, p50 of 20000) | before | after |
|---|---|---|
| the game's per-frame pair: the old shim built from `direct/lab6-fixes` vs the new one (a stand-alone loop, 30000 pairs, two runs) | **14.3 and 14.6 us** | **0.05 us** |
| the same pair, the new shim with the cache off / on (`steam-roundtrip` row) | 13.8 us | **0.05 to 0.1 us** |

Fire-and-forget and the callback pump are unchanged (7 to 9 us a synchronous call, 12 us for an empty pump). The bench rows
are in `test-output.txt` of every CI run. On the phone the absolute numbers will differ; the ratio (two round trips per frame to none)
will not.

## 3. The launcher: `lanner-steam-run` (VERIFIED, the `launcher` and `proxy lifecycle` tests)

Lab 6: a detached proxy exited at the game's quit but stayed a zombie under the guest agent (nobody `wait`ed for it), and Steam,
which tracks the proxy's pid as the game (`AppID 2868840 adding PID 5436 as a tracked process`), kept counting play time until
the session stopped. `lanner-steam-run` is the proxy's parent: it `waitpid`s it, so the pid is gone the moment the proxy exits.

```
lanner-steam-run --app ID --socket PATH --lib LIBSTEAM_API.so [--proxy FILE] [--wait-ms N] [--watch-pid PID]
                 [--grace-ms N] [--log FILE] [--pidfile FILE] [--detach] [--env K=V] [--allow-plain-library]
lanner-steam-run --stop --socket PATH
```

**The command the Direct host runs in the container** (the lab found `droiddeckctl guest --env K=V -- argv` is the right form,
and that `guest` refuses a timeout over 600 s, which is why the launcher detaches instead of being waited for):

```
droiddeckctl guest -- /opt/lanner-steam/lanner-steam-run --detach --app 2868840 \
    --socket /tmp/lst.sock --lib /opt/lanner-steam/valve/libsteam_api64.so \
    --proxy /opt/lanner-steam/lanner-steam-proxy --wait-ms 90000 --log /tmp/lanner-steam-2868840.log
```

It returns once the proxy is accepting connections (exit 0, one line with the proxy pid; `droiddeckctl guest` then ends well
inside its limit), or with the supervisor's status if the proxy died first. Then the host starts the engine with
`LANNER_STEAM_SOCKET=<files>/linuxfs/tmp/lst.sock` and `LANNER_STEAM_ROOT_PREFIX=<files>/linuxfs` (section 4). To stop it early
(the user cancels before the engine connects): `droiddeckctl guest -- /opt/lanner-steam/lanner-steam-run --stop --socket /tmp/lst.sock`.
Optional `--watch-pid <engine's Android pid>` when the host knows it (the container sees same-uid Android pids; the start time is
checked so a reused pid is not mistaken for the engine). `--lib` is the native engine's bridge (`libsteam_api64.so`) with Valve's
library beside it as `libsteam_api.so`.

| case | what happens | test |
|---|---|---|
| the game quits, with or without `SteamAPI_Shutdown`, or is killed | the anchor connection closes; the proxy shuts Steam down (once), removes its socket and exits 0; the launcher reaps it, removes the pid file and exits 0 | `launcher:` 1, `proxy lifecycle:` a, b |
| no game connects within `--wait-ms` | the proxy exits 3; the launcher exits 3 and logs `no game connected in time` | `launcher:` 2 |
| the engine process dies before or without connecting (`--watch-pid`) | within 0.2 to 3 s the proxy is told to stop and shuts Steam down; launcher exit 4 | `launcher: --watch-pid` |
| `SIGTERM` to the launcher, or `--stop` | the same graceful stop | `launcher: SIGTERM`, `--stop` |
| the launcher itself is killed (`SIGKILL`) | the proxy has a parent-death signal: it still shuts Steam down | `launcher:` 7 |
| Steam is stuck in `SteamAPI_Shutdown` (or any library call) when the game dies | the proxy's thread serving the game may be stuck in the library; a second thread watches the same socket for the hang-up, and after `LANNER_STEAM_SHUTDOWN_GRACE_MS` (10 s) the proxy exits anyway. The launcher SIGKILLs a proxy that ignores a stop for `--grace-ms` (15 s) | `proxy lifecycle:` d, `launcher:` 9 (grace 0.6 s: gone in 0.6 s) |
| clients that connect and are not the game (probes) | they no longer postpone the "no game connected" exit (the wait was a fresh timeout per accept) | `proxy lifecycle:` c; the old proxy fails it |
| a library without the steam bridge | refused, exit 65, with the reason; `--allow-plain-library` overrides | `launcher:` 8; `real_library.sh` against Valve's file and, on arm64, the real bridge |

The log (`--log`, appended; the proxy's own lines go to the same file) has a timestamped line for each of: proxy started (pid,
app, socket, library, wait), listening, asked to stop / engine gone, proxy exited with its status and what that means, "proxy
reaped; Steam no longer sees pid N as the game". When detached, the supervisor is a double-forked child; whoever
adopts it need not reap it for Steam's sake, because Steam tracks the proxy, which the supervisor reaped. Without `--detach` the
launcher stays in the foreground (useful from a shell and in tests).

Zombies: the test process takes the subreaper role and checks `/proc/<proxy pid>` is absent (not merely a zombie) after each case.
Not tested here: the guest agent itself (no phone). INFERRED: with `--detach` the supervisor outlives the `droiddeckctl guest`
command (the lab's detached proxy did).

## 4. Paths (VERIFIED, `paths:` tests; the lab did not exercise any of this beyond `GetItemInstallInfo`)

Steam runs in the container and speaks container paths; the game is an Android process that sees the container's files under
`<files>/linuxfs/...` (engine-1: `/root/.local/share/...` is `<files>/linuxfs/root/.local/share/...`; libraries bound elsewhere,
`/mnt/droiddeck-lib/<id>`, are the library's own host path). `src/paths.h` translates; the shim applies it to the functions
below, enumerated from `steam_api.json` by looking at every `const char *`/`char *` parameter and return whose name or
documentation is a path, then reading the header comment of each.

Configuration (environment of the engine, the same way `LANNER_STEAM_SOCKET` is set):
`LANNER_STEAM_ROOT_PREFIX=<files>/linuxfs` (the container's `/` as Android sees it) and, for added libraries,
`LANNER_STEAM_PATH_MAP=/mnt/droiddeck-lib/1=/storage/emulated/0/Games:/mnt/droiddeck-lib/2=...` (`container=android`, separated by `:`
because `direct_env` already uses `;`). Longest prefix wins, on path-component boundaries. With neither set nothing is translated.
Not under any mapped root: passed on unchanged, and logged once. Android's `/data/user/0` and `/data/data` are the same
directory: give the one the game uses (or both, as two rules).

| direction | function (parameter) | notes |
|---|---|---|
| **Steam to game** (container to Android) | `ISteamUGC_GetItemInstallInfo` (`pchFolder`) | the lab's `Could not open Steam Workshop folder: /root/.local/share/Steam/steamapps/workshop/content/2868840/...` |
| | `ISteamApps_GetAppInstallDir` (`pchFolder`), `ISteamUser_GetUserDataFolder` (`pchBuffer`) | |
| | `ISteamInput_GetGlyphPNGForActionOrigin`, `GetGlyphSVGForActionOrigin` (**the game calls the SVG one**), `GetGlyphForActionOrigin_Legacy`, `GetGlyphForXboxOrigin`; `ISteamController_GetGlyphForActionOrigin`, `GetGlyphForXboxOrigin`; `SteamAPI_GetSteamInstallPath` | return a path |
| **game to Steam** (Android to container) | `ISteamInput_SetInputActionManifestFilePath` (**the game calls it**) | Steam in the container must open the file |
| | `ISteamScreenshots_AddScreenshotToLibrary` (two), `AddVRScreenshotToLibrary` (two) | the game uses `WriteScreenshot` (pixels), not these |
| | `ISteamRemoteStorage_UGCDownloadToLocation`; `ISteamUGC_SetItemContent`, `SetItemPreview`, `AddItemPreviewFile`, `UpdateItemPreviewFile`, `BInitWorkshopForGameServer` | |

Buffers are translated in place; a path longer than the caller's buffer is truncated and terminated, as Steam truncates (logged).
Examined and not paths: every `ISteamRemoteStorage` file argument (names in Steam's cloud: `profile1/saves/...`), `ISteamApps_GetFileDetails`
(depot-relative name), `ISteamUtils_CheckFileSignature`, `ISteamTimeline_AddTimelineEvent`'s icon (a name), `ISteamUGC_GetQueryUGCAdditionalPreview`'s
original file name, the HTML surface's cookie path (a URL path), and no callback struct carries a path the game can use.
What cannot work: a path inside the container that the Android side cannot read at all (a tmpfs the proot does not expose).
`tests/test_main.cpp` covers: the map logic (boundaries, longest prefix, round trip), identity without a map, every output class (buffer,
return, truncation), and both input directions by comparing what the test double received with a direct call.

## 5. The overlay (decision; VERIFIED in the tests, INFERRED where marked)

The game asks `IsOverlayEnabled` in exactly two places (`SteamPlatformUtilStrategy.OpenUrl` and `TryOpenInviteDialog`) and, if
true, calls `ActivateGameOverlayToWebPage` / `ActivateGameOverlayInviteDialog`. Through the proxy the real client answered *true*,
because the Steam client in the container has an overlay for the proxy process; but the proxy has no window and the game's
renderer is an Android process nothing can hook, so the game would have asked a Steam, in the container, to open a browser or an
invite panel nobody can see, and never reached its own fallback (INFERRED that it has one: the structure is "overlay if enabled, else
something else"; not read to the end). The honest answer about **this process** is: no overlay.

Decision: the shim answers, locally, the functions that are about a capability of the calling process and do nothing else. This
is not faking Steam: no ownership, licence, DLC, ticket, auth, stats, achievement, cloud or rich-presence answer is among them,
and Steam is not asked a question about its own state in place of the real answer (a question about the Steam *client*, such as
`IsSteamInBigPictureMode` or `IsSteamRunningOnSteamDeck`, is still asked and still answered by Steam). `GameOverlayActivated_t`
cannot arrive (there is no overlay to toggle), so no callback is filtered.

**Corrected after lab 7 (docs/direct/input-2.md):** that last sentence was wrong. Lab 7's census is only explained by Steam having
sent `GameOverlayActivated_t` with active set (about the proxy process), which made the game ignore every controller. The shim now
does not hand that one callback to the game (`LANNER_STEAM_OVERLAY_NOTICES=drop`, the default; `pass` delivers it) and logs each one.

The explicit list (17; `annotations.LOCAL_ANSWERS` plus two crash-handler hooks; the suite holds its own copy of the list and fails on any difference):

| function | answer | why |
|---|---|---|
| `ISteamUtils_IsOverlayEnabled`, `BOverlayNeedsPresent` | false | no overlay in this process |
| `ISteamUtils_SetOverlayNotificationPosition`, `SetOverlayNotificationInset` | nothing | there is no overlay to place |
| `ISteamFriends_ActivateGameOverlay`, `...ToUser`, `...ToWebPage`, `...ToStore`, `...InviteDialog`, `...InviteDialogConnectString`, `...RemotePlayTogetherInviteDialog` | nothing | would open a panel for a process that has no overlay (the game checks `IsOverlayEnabled` first and takes its own path when it is false) |
| `ISteamUtils_ShowGamepadTextInput`, `ShowFloatingGamepadTextInput`, `DismissGamepadTextInput`, `DismissFloatingGamepadTextInput` | false | Steam's on-screen keyboard is an overlay panel of the calling process; false is what Steam answers when it cannot show one, and the game then uses its own keyboard (INFERRED: `OpenVirtualKeyboard` callers handle false) |
| `SteamAPI_UseBreakpadCrashHandler`, `SteamAPI_WriteMiniDump` | nothing, logged | Steam cannot watch or dump the game process from the proxy (unchanged from steam-1) |

Each logs once: `<function> is answered in this process, not by Steam: <reason>`. Test: `local answers:` (list equality; none of
the five checked functions reaches the proxy, counted by its census; `IsSteamInBigPictureMode` still does). This closes S3 of
`interfaces.md` the way D4 asked: the overlay reports closed.

## 6. Everything else (item 6)

* **`ISteamUGC_GetNumSubscribedItems` / `GetSubscribedItems` (R3 of steam-1, fixed).** The library (1.65) takes a trailing
  `bIncludeLocallyDisabled` that the game's 1.60 call does not pass, so the library read an undefined register. The proxy now
  calls the library's own signature with `false` (the 1.65 header's default: items the user switched off in Steam are not
  listed; 1.60 had no such state, and a 1.65 build of the game gets `false` unless it asks otherwise). Generated from
  `annotations.TRAILING_ARGS`; the test double has the 1.65 signature and hashes the argument, so the round trip proves it is
  passed (the test would fail on garbage). The other four signature changes in the skew report (`Apps_GetBetaInfo`, `GetNumBetas`,
  `SetActiveBeta`, `NetworkingSockets_CreateSocketPair`) are functions the game does not call.
* **The four `Missing interface adapter` lines in the lab log** are the wrong-slot calls of 1.3 (the Steam client's complaint),
  not a fault of Steam or of the lab.
* **`IsOverlayEnabled True`**: section 5. `BLoggedOn False` and `SteamID set True` in the lab's game-way probe are Steam's honest
  offline answers (steam-1 section 9 expected them).
* **The lab's STOP condition (the whole local save mirror rewritten, the inode change time used as the local time)** and the
  `ENCHANTMENT.SHARP` Mono start-up error are D1/D2's; nothing in the shim, proxy or bridge is involved (Steam remote storage was
  not written: the census has no `FileWrite`).
* **The container path is unchanged.** The bridge was not modified; every change is in `tools/direct/steam/`, so
  the native engine, which loads the bridge directly, is untouched.
* **Not done:** a guest-agent test of the launcher (no phone); a latency measurement on the phone; the `GetHSteamUser` cache (not hot).

## 7. What the next phone run must check (D3's part of #19 / #14)

Setup as lab 6 (`/opt/lanner-steam/` with the proxy, the launcher, Valve's library and the bridge; the bionic shim in
`files/direct/native/2868840/libsteam_api.so`); the new files are `lanner-steam-run` (artifact `direct-steam-arm64`, `host/`) and the new proxy
and shim (the protocol hash changed: `c0d71612b84539c7`; a mismatched pair refuses to talk, by design).

1. Launcher: `droiddeckctl guest -- /opt/lanner-steam/lanner-steam-run --detach ...` (section 3) returns 0 with a proxy pid in well under a second;
   `/tmp/lanner-steam-2868840.log` shows `started proxy pid`, `listening`, then after the game quits **`proxy reaped`**;
   `ps` shows neither a zombie nor a `lanner-steam-*` process; Steam's `gameprocess_log` shows `no longer tracking PID` **at the
   game's quit, not at the session stop**; and the proxy's pid is not in the guest's process list. Also quit the engine by force
   (`am force-stop`) and see the same within a few seconds.
2. Proxy log at start: `SteamClient021 asked for: serving the library's own ISteamClient (SteamClient())`, and **no**
   `Missing interface adapter ...` line anywhere (they were the wrong-slot symptom). `steam-bridge:` lines for the other fetches as in lab 6.
3. `LANNER_STEAM_CENSUS=1`: `IsSteamRunning` about four a second (hundreds for a session of minutes) and `GetHSteamPipe` one or a few, not
   thousands each. Latency of a `RunCallbacks` frame from `lanner-steam:` logs / `dumpsys gfxinfo`, which lab 6 never measured.
4. Overlay: log lines `IsOverlayEnabled is answered in this process`; the proxy census has no `IsOverlayEnabled`; `OpenUrl`
   (e.g. a link in the game's credits) must open through the game's own fallback, not do nothing: **observe what it does and report it**.
5. Paths: start Direct with `LANNER_STEAM_ROOT_PREFIX=/data/user/0/chat.comb.lanner/files/linuxfs`; the shim logs
   `path translation on` and, for `GetItemInstallInfo`, `Steam's path '/root/.local/share/Steam/steamapps/workshop/content/...' -> '<files>/linuxfs/root/...'`;
   the game's `Could not open Steam Workshop folder` line must be gone (or, if no workshop item is subscribed, there is nothing to translate). Also
   `SetInputActionManifestFilePath`: what path the game gives (a `<files>/linuxfs/...` one is translated; others are logged as "not under any
   mapped root"), and whether the glyph SVG the game gets back opens.
6. The probe on the phone, as the app's uid: `GetAppID` must now equal the app id (`SteamAppId=480 steam-init-probe ...`; it exits 101 otherwise).
7. Steam still offline with no login prompt; `init kind 0: result 0`; the game's `Steamworks initialization succeeded!`.
