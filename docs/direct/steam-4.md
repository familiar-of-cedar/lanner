# Lanner Direct, squad D3: what lab 7 left, and what changed (steam-4)

Branch `direct/steam-leftovers` (from `direct/lab7` efa8d5c72). Sources: `docs/research/direct-lab-7.md`, `docs/FRICTION_LOG.md` and the comment on
#19 on `test/lab-7`, and the raw logs and census in `~/projects/droiddeck/output/lab7/`. Labels as in steam-1: **VERIFIED** = observed (a command in
this doc, a test in the suite, a CI step, or a lab log line quoted); **INFERRED** = reasoned. Nothing here ran on the phone or against a live Steam
client; the only Valve code that ran is the public Steamworks.NET package's `libsteam_api.so` (x86-64 here, x86-64 and arm64 in CI) with no Steam
client, and a test double of `steamclient.so` that returns nothing.

| # | Lab 7 finding | Result |
|---|---|---|
| 1 | three `Missing interface adapter` lines remain | **fixed**: the proxy handed out the library's `SteamClient()`, which `SteamAPI_Init` creates as **SteamClient017**, not 023. The proxy now creates `SteamClient023` for the game. Tests with teeth in the suite and a new check against Valve's real library |
| 2 | detached supervisor stays `<defunct>` under the guest agent | **fixed in the guest agent** (it is the subreaper that never waits); the launcher cannot avoid it. Test in the suite (the leftover is exactly one zombie) and in `test_droiddeck_agent.py` (the agent reaps it, never its own children) |
| 3 | Steam's picture-in-picture window over the fight | **explained, documented**: it is Lanner's own session activity in Android PiP (auto-enter), not Steam. The lab setting is below; no code change, because it trades against session suspension and needs a phone to prove |
| 4 | `SetRichPresence` 3 times | **confirmed harmless**: one call of the game's wrapper for `MAIN_MENU` (3 keys). Identical on the container path (same game code) |
| 5 | 33 minutes of playtime over 18 sessions | **confirmed correct** from `gameprocess_log`: tracking starts at the game's init (3 to 4 s after the launcher), ends at the reap, never spans a wait; suite assertion added |
| 6 | overlay and `SetInputActionManifestFilePath` never exercised | **tests added** for all 15 overlay/keyboard answers, their log lines, and the manifest path's edges |
| 7 | other | see section 7 |

## 1. The three remaining `Missing interface adapter` lines

### 1.1 What the library does (VERIFIED, on the real library, both architectures)
Steam-3 assumed the library's own `SteamClient()` is the `SteamClient023` object its flat `GetISteam*` functions are laid out for, and handed it
to the game. It is not. `tests/client_layout.sh` puts a fake `steamclient.so` where Valve's library looks for it (the path comes from the library's
own error message), runs `SteamAPI_InitFlat`, and records every `CreateInterface` version string:

```
SteamAPI_Init asked the Steam client for, in order: SteamClient017, SteamClient023
```

x86-64 and arm64 (CI run 46454785449, jobs 141974673336 and 141974673852, the packages pinned by sha256) print the same. The first is what
`SteamClient()` returns (disassembly of the 1.65 x86-64 build: `SteamAPI_Init` stores the result of `CreateInterface("SteamClient017")` in the global
`SteamClient()` reads; the second object is internal). The flat functions are thunks, `jmp *offset(%rax)` on whatever object they are given;
`steam-client-layout` calls each with a fake client whose slot N returns N and reads the slot:

| flat function | slot in the library | same slot in the 1.65 header (`SteamClient023`) |
|---|---|---|
| `GetISteamUser` 5, `Friends` 8, `Utils` 9, `Matchmaking` 10, `MatchmakingServers` 11, `UserStats` 13, `Apps` 15, `Networking` 16, `RemoteStorage` 17, `Screenshots` 18 | as listed | yes (all 24 exported functions agree, CI step "Valve's real library - which vtable slot ...") |
| `HTTP` 23, `Controller` 24, `UGC` 25, `Music` 26, `HTMLSurface` 27, `Inventory` 31, `Video` 32, `ParentalSettings` 33, `Input` 34, `Parties` 35, `RemotePlay` 36 | as listed | yes |
| `GetISteamGameSearch`, `GetISteamMusicRemote` | not exported by the library | not in the 023 header |

### 1.2 Which calls landed wrong, and why exactly these three lines (VERIFIED for the model against lab 7's three lines; INFERRED for the silent ones)
A `SteamClient017` object has `GetISteamUnifiedMessages` (deprecated) and `GetISteamAppList` that 023 dropped, plus `GetISteamMusicRemote`. The 017
order after `GetISteamScreenshots` (slot 18) is: RunFrame 19, IPC 20, warning hook 21, shutdown 22, HTTP 23, UnifiedMessages 24, Controller 25, UGC 26, AppList 27,
Music 28, MusicRemote 29, HTMLSurface 30, three private slots 31 to 33, Inventory 34, Video 35, ParentalSettings 36. (The 017 order is INFERRED from lab 7's
three lines, which fix UGC at 26, AppList at 27 and Video at 35, and from the 020 header's order; the test double carries it and the check
requires that it reproduces the three lines.) A flat `GetISteam<X>` on that object runs the 017 method at the 023 slot:

| game fetches | 023 slot | runs on a 017 object | seen in lab 7 |
|---|---|---|---|
| Music | 26 | `GetISteamUGC` | `Missing interface adapter for STEAMMUSIC_INTERFACE_VERSION001 UGC` |
| HTMLSurface | 27 | `GetISteamAppList` | `... STEAMHTMLSURFACE_INTERFACE_VERSION_005 AppList` |
| Parties | 35 | `GetISteamVideo` | `... SteamParties002 Video` |
| Inventory | 31 | the first private slot (`DEPRECATED_Set_SteamAPI_CPostAPIResultInProcess`, a void function) | none; the bridge logged "serving the client's, as asked": **a garbage pointer** (the bridge takes whatever the void call left in the return register) |
| Video | 32 | the second private slot (`DEPRECATED_Remove_...`, void) | same: "serving the client's, as asked" |
| ParentalSettings | 33 | `Set_SteamAPI_CCheckCallbackRegisteredInProcess(func = the user handle)`: **stores a small integer as a function pointer in the client** | none (NULL back, the bridge fell through to the library's accessor) |
| HTTP | 23 | `GetISteamHTTP` (right, by coincidence) | none |
| UGC, Input, RemotePlay | 25, 34, 36 | other methods, but the versions differ from the library's, so the bridge serves the library's accessor and never asks the client | none |

The Steam client prints the "Missing interface adapter" line only when the method that ran is a `GetISteam*` one given a version string of another interface
(Music/UGC, HTMLSurface/AppList, Parties/Video); the three silent cases hit void or private methods. The game was not hurt in lab 7 (it uses none of these
seven), but two of them wrote through bogus values into the Steam client's process and a third handed the game an invalid interface pointer.

### 1.3 Why the CI check did not catch it
`ifaces_check.py` computed the 023 slots from the public header (correct: section 1.1 now shows the binary agrees) and the 021 slots from the game's
header, and required that the proxy serve "the library's own client" wherever they differ. It never asked what version the library's own client is: it read
`STEAMCLIENT_INTERFACE_VERSION` from the header and trusted that `SteamClient()` was that. And the test double's `SteamClient()` was a hash handle with no
vtable, so no test could see which method a flat call ran. The check was consistent with itself and wrong about the world.

### 1.4 The fix, and what now would catch it
* **Proxy** (`op_create_interface`): for any `SteamClient0NN` the game asks for, `SteamInternal_CreateInterface(LANNER_LIB_CLIENT_VERSION)` is called. The macro
  is `STEAMCLIENT_INTERFACE_VERSION` of the library's SDK headers, written by `build.sh` into `gen/client_version.h` (default `SteamClient023`);
  `LANNER_STEAM_CLIENT_VERSION` overrides it at run time. If the Steam client does not serve it, the proxy logs that loudly and falls back to `SteamClient()`
  (the old behaviour) rather than failing the game's init. The proxy logs once: `SteamClient021 asked for: creating SteamClient023 instead ... (served)`.
  The bridge is untouched.
* **Test double**: with `LANNER_MOCK_CLIENT_LAYOUT=1` its client objects have the real vtable layouts of 017, 021 and 023, its flat `GetISteam*` functions are thunks
  through the 023 slot, and it records which method ran (`client-get SteamClient017 GetISteamMusic landed GetISteamUGC WRONG`).
* **Suite** (`client: ...`, 4 checks): default, all 20 fetches run the method they name and only `SteamClient023` was created; forced `SteamClient017`
  (`LANNER_STEAM_CLIENT_VERSION`): 9 wrong, including exactly Music to UGC, HTMLSurface to AppList and Parties to Video (the lab's three lines); forced `SteamClient021`: 10 wrong
  (lab 6's).
  The two forced runs are the old proxy's behaviour, so the test fails against the old source.
* **Real library** (`tests/client_layout.sh`, CI on both architectures, new step): every flat `GetISteam*` calls the slot the header says, init creates the header's version, and
  the proxy's default constant equals it.
* **`ifaces_check.py`**: models 017, 021 and 023 (the double's tables, themselves compared with the two headers), lists what each fetch runs on each, fails if the proxy
  does not create the library's version (`--selftest` checks that it fails for a proxy that does not).

### 1.5 The 27 fetches after the fix (VERIFIED by the check, `out/host/ifaces-output.txt`; "the client's own object" = Steam's answer for the version string the game asked)
Rows that say "the client's own object" are answered by the `SteamClient023` object the proxy now hands out (the slot is shown); rows that name a library accessor never ask the client; the game-search, music-remote and the two `FindOrCreateUserInterface` same-version rows go through slot 12, `GetISteamGenericInterface`, which every client version has at the same place.

| # | interface | game asks for | through | resolves to |
|---|---|---|---|---|
| 1 | Apps | `STEAMAPPS_INTERFACE_VERSION008` | GetISteamApps | SteamAPI_SteamApps_v009 (built for STEAMAPPS_INTERFACE_VERSION009); the client is not asked |
| 2 | Friends | `SteamFriends017` | GetISteamFriends | SteamAPI_SteamFriends_v018 (built for SteamFriends018); the client is not asked |
| 3 | GameSearch | `SteamMatchGameSearch001` | GetISteamGameSearch | GetISteamGenericInterface (slot 12 of every client) if the client serves it, else a placeholder pointer |
| 4 | HTMLSurface | `STEAMHTMLSURFACE_INTERFACE_VERSION_005` | GetISteamHTMLSurface | the client's own object via GetISteamHTMLSurface, slot 27 of the SteamClient023 client |
| 5 | HTTP | `STEAMHTTP_INTERFACE_VERSION003` | GetISteamHTTP | the client's own object via GetISteamHTTP, slot 23 of the SteamClient023 client |
| 6 | Input | `SteamInput006` | GetISteamInput | SteamAPI_SteamInput_v007 (built for SteamInput007); the client is not asked |
| 7 | Inventory | `STEAMINVENTORY_INTERFACE_V003` | GetISteamInventory | the client's own object via GetISteamInventory, slot 31 of the SteamClient023 client |
| 8 | Matchmaking | `SteamMatchMaking009` | GetISteamMatchmaking | the client's own object via GetISteamMatchmaking, slot 10 of the SteamClient023 client |
| 9 | MatchmakingServers | `SteamMatchMakingServers002` | GetISteamMatchmakingServers | SteamAPI_SteamMatchmakingServers_v003 (built for SteamMatchMakingServers003); the client is not asked |
| 10 | Music | `STEAMMUSIC_INTERFACE_VERSION001` | GetISteamMusic | the client's own object via GetISteamMusic, slot 26 of the SteamClient023 client |
| 11 | MusicRemote | `STEAMMUSICREMOTE_INTERFACE_VERSION001` | GetISteamMusicRemote | GetISteamGenericInterface (slot 12 of every client) if the client serves it, else a placeholder pointer |
| 12 | Networking | `SteamNetworking006` | GetISteamNetworking | the client's own object via GetISteamNetworking, slot 16 of the SteamClient023 client |
| 13 | ParentalSettings | `STEAMPARENTALSETTINGS_INTERFACE_VERSION001` | GetISteamParentalSettings | the client's own object via GetISteamParentalSettings, slot 33 of the SteamClient023 client |
| 14 | Parties | `SteamParties002` | GetISteamParties | the client's own object via GetISteamParties, slot 35 of the SteamClient023 client |
| 15 | RemotePlay | `STEAMREMOTEPLAY_INTERFACE_VERSION002` | GetISteamRemotePlay | SteamAPI_SteamRemotePlay_v004 (built for STEAMREMOTEPLAY_INTERFACE_VERSION004); the client is not asked |
| 16 | RemoteStorage | `STEAMREMOTESTORAGE_INTERFACE_VERSION016` | GetISteamRemoteStorage | the client's own object via GetISteamRemoteStorage, slot 17 of the SteamClient023 client |
| 17 | Screenshots | `STEAMSCREENSHOTS_INTERFACE_VERSION003` | GetISteamScreenshots | the client's own object via GetISteamScreenshots, slot 18 of the SteamClient023 client |
| 18 | UGC | `STEAMUGC_INTERFACE_VERSION020` | GetISteamUGC | SteamAPI_SteamUGC_v021 (built for STEAMUGC_INTERFACE_VERSION021); the client is not asked |
| 19 | User | `SteamUser023` | GetISteamUser | the client's own object via GetISteamUser, slot 5 of the SteamClient023 client |
| 20 | UserStats | `STEAMUSERSTATS_INTERFACE_VERSION012` | GetISteamUserStats | SteamAPI_SteamUserStats_v013 (built for STEAMUSERSTATS_INTERFACE_VERSION013); the client is not asked |
| 21 | Utils | `SteamUtils010` | GetISteamUtils | SteamAPI_SteamUtils_v011 (built for SteamUtils011); the client is not asked |
| 22 | Video | `STEAMVIDEO_INTERFACE_V007` | GetISteamVideo | the client's own object via GetISteamVideo, slot 32 of the SteamClient023 client |
| 23 | SteamClient | `SteamClient021` | CreateInterface | creates SteamClient023 (any SteamClient0NN asked for) |
| 24 | Timeline | `STEAMTIMELINE_INTERFACE_V001` | FindOrCreateUserInterface | SteamAPI_SteamTimeline_v004 (built for STEAMTIMELINE_INTERFACE_V004); the client is not asked |
| 25 | NetworkingMessages | `SteamNetworkingMessages002` | FindOrCreateUserInterface | the library's FindOrCreateUserInterface (GetISteamGenericInterface, slot 12) |
| 26 | NetworkingSockets | `SteamNetworkingSockets012` | FindOrCreateUserInterface | SteamAPI_SteamNetworkingSockets_SteamAPI_v013 (built for SteamNetworkingSockets013); the client is not asked |
| 27 | NetworkingUtils | `SteamNetworkingUtils004` | FindOrCreateUserInterface | the library's FindOrCreateUserInterface (GetISteamGenericInterface, slot 12) |

Nothing about the game's *used* interfaces changes: the ones it calls after init (Apps, Friends, RemoteStorage, UserStats, Utils, User, UGC, Input, Matchmaking) were
right on the 017 object too (slots below 19, or the library's accessor), which is why lab 7 played. What changes is that the seven init-time fetches above now run the
method they name, and the three log lines, the two garbage pointers and the stray write into the client are gone.

**Container path (INFERRED, not changed):** the native engine's game creates `SteamClient021` through the library directly, and the bridge in front of Valve's library hands
those same 021 objects to the flat functions, so the same seven fetches run on wrong slots there too (a 021 object: Music runs `GetISteamUGC`, HTMLSurface runs `GetISteamMusic`, HTTP
runs `BShutdownIfAllPipesClosed`, and so on: the suite's `SteamClient021` run lists ten). Lab 4 to 6's container logs do not carry the bridge's stderr, so it is not observed. The
cure would be the same, in the bridge (`SteamInternal_CreateInterface("SteamClient0NN")` creates 023). I left the bridge alone because the container path is the proven one and no
phone is available to check it; the next lab run can grep the game's stderr for `Missing interface adapter` on the container path first.

## 2. The detached supervisor stays `<defunct>`

**Who reaps (VERIFIED from the repository):** every process that loads `libblsession.so` is made a child subreaper (`tools/linuxfs/preload/subreaper.c`, for the compositor's
Xwayland double fork), the guest agent (`droiddeck-agent`, a Python program) included. `lanner-steam-run --detach` double-forks (`fork`, `setsid`, `fork`; the first child exits at once and
the front process waits for it), so the supervisor is an orphan and is adopted by the nearest subreaper, the agent. The agent only waits for its own `Popen` children and never for adopted
ones, so the supervisor stays `<defunct>` after it exits until the agent exits (the session stops). The proxy is not affected: it is the supervisor's child, waited for before the
supervisor exits.

**What the launcher can and cannot do (decided):** the last process of any daemon chain leaves a zombie under whoever adopted it; the only ways around that are a parent that reaps or a
parent that ignores `SIGCHLD`, and both are the agent's. A launcher-side workaround (a resident reaper process, or a supervisor that never exits) would trade a defunct entry for a live
process, which is not "nothing left". The double fork stays as it is (it is what makes the front return in 100 ms).

**Fix, in the agent** (`tools/linuxfs/overlay/usr/local/bin/droiddeck-agent`): the agent starts every child through `spawn()`, which records the pid; a thread (`OrphanReaper`, every 2 s)
walks `/proc`, and for each zombie whose parent is the agent and which `spawn()` does not know it waits for it (`waitpid(pid, WNOHANG)`). Its own children are never touched (a wait
from the reaper would hand the real owner an exit status of 0). The `xprop` call that was a bare `subprocess.run` goes through `spawn()` too.

**Tests:** the suite (`launcher --detach: with an adopter that never reaps ...`) makes itself a subreaper like the agent, starts the launcher detached, lets the game quit, and asserts
that the supervisor is the *only* leftover (defunct, adopted) while the proxy and the front process are reaped (the earlier test waited for the supervisor itself, which hid this).
`tools/tests/test_droiddeck_agent.py::test_adopted_orphans_are_reaped_and_own_children_are_not` (CI step "The guest agent reaps ...") makes the test process a subreaper, double-forks a
daemon, sees it stay defunct, runs `reap_adopted_orphans`, sees it gone, and checks that an own child that exited with status 7 is not touched and still returns 7. 48 agent tests pass.
The agent is in the container overlay, so a new Lanner APK is what carries the fix to the phone.

## 3. The picture-in-picture window

**What it is (VERIFIED: lab logcat and screenshot):** `D1-fight-A-crop.png` shows a black window with the Steam logo and the "STEAM / MENU" legend at the bottom right: the container's
display, Steam in Big Picture. `C2-copy.logcat` at the launch shows the transition: `TransitionRequestInfo { type = OPEN, triggerTask = ... DirectLaunchActivity ... pipChange = PipChange {
taskInfo = ... topActivity=com.droiddeck.launcher.SessionActivity ... PictureInPictureParams( aspectRatio=101/45 ... isAutoPipEnabled=true ...)}` and `wm_pause_activity:
[...SessionActivity,userLeaving=false,auto-pip]`. So it is **Lanner's own `SessionActivity` entering Android's picture-in-picture mode by itself**, because `SessionPipController`
arms `setAutoEnterEnabled(true)` (Android 12+) while the session is ready and the setting "Automatically enter PiP" (`SessionPrefs.pipAutoEnter`, default **on**) is on, and the
`am start` of `DirectLaunchActivity` took the front from it. It is not a Steam overlay, a Steam notification or a Big Picture toast; Steam only draws the content. It comes back at every
launch because the controller re-arms the auto-enter at each resume (`pip.refresh(true)`), and so it does for every launch that starts while the session is the foreground task.

**Why the container path never shows it:** there the game is drawn *inside* the session activity, which stays in front. With Direct the game is a separate activity, so the session
becomes the thing that has to go somewhere.

**What the honest fix is (decided: documented, not coded):** the session must not float over the game. But the PiP window is also what keeps the session on screen, and the session
is suspended when it is not (steam mode default policy `native`; lab 7's note: bringing Lanner's main activity to the front while the session is in PiP makes it SUSPENDED). A suspended
container freezes the Steam client the proxy talks to. So hiding the PiP without also stopping the suspension would swap a covered button for dead Steam calls, and which of the two
happens needs the phone. Nothing in the repository decides that for the lab, so the lab setting is:

1. Session settings (the dialog with the toggle labelled "Automatically enter PiP", `ModeSettingsDialog`, `pip-auto`) off, **and** the Steam session's suspend policy set to **Never** ("Never keeps running"), before the session is started.
2. Start the session, launch Direct from Lanner's front end (or by `am start` as before). Expected: no PiP window; the log has no `auto-pip`; Steam's `gameprocess_log` still shows the game tracked for the whole run; the
   proxy answers the whole run (`IsSteamRunning` at about 4 a second); the Steam client's process is not stopped (state not `T` in `ps`).
3. If the proxy dies or the calls time out, the policy is the cause: put PiP back on and keep dragging the window, and report.

If step 2 holds, the next code change is for the host to set both for the duration of a Direct launch (a `direct_env` switch, `DROIDDECK_DIRECT_PIP=off`), which needs the `SessionService` suspend path read
with a phone to test it; I did not write it blind.

## 4. Rich presence

The census has `SetRichPresence` 3 and no `SetRichPresence` variants otherwise (no `ClearRichPresence`, no `RequestFriendRichPresence`). The game's wrapper `SteamPlatformUtilStrategy.SetRichPresence(token, group, groupSize)` (IL read from the
owner's own `sts2.dll`) makes exactly three calls: `SetRichPresence("steam_display", "#" + token)`, `SetRichPresence("steam_player_group", group)` and `SetRichPresence("steam_player_group_size", size)` (the last two with NULL when the
argument is null, which clears the key). `NMainMenu._Ready` calls it as `SetRichPresence("MAIN_MENU", null, null)`. So the three in the census are **one call of the wrapper at the main menu**: `steam_display` = `#MAIN_MENU`, and two clears.
`RunManager.UpdateRichPresence` (in a run: token `IN_RUN` or `IN_DREAD_RUN`, the lobby id, the player count, then `SetRichPresenceValue` for character, act, ascension) is not reached at the menu.

* **Same as the container path (VERIFIED game code, INFERRED for the container's census):** the same managed code and the same flat calls; only the transport differs. The container's census was never taken, but nothing in the game branches on the path.
* **Harmless offline (VERIFIED partly):** `SetRichPresence` is a call into the local Steam client, which keeps the key/value table for the app; offline it publishes to nobody. Lab 7's Steam logs (`stats_log`, `cloud_log`, `connection_log`) show no upload, and the stats cache hash is unchanged.
* **Online:** the client sends the table to Steam's friends service; friends see the localized text for the token `#MAIN_MENU` from the app's rich-presence localization file on the Steamworks partner site (the game's own, not ours), and in a run the group and size make "join game" possible. Nothing in it is the account's private data, and nothing is sent that the container path would not send.

## 5. Playtime

Source: `output/lab7/logs/final-gameprocess.txt` (Steam's `gameprocess_log`) and the launcher logs (`*.proxy.log` carry the launcher's timestamped lines).

| session | launcher started the proxy (the launcher log's UTC, shifted -8 h to Steam's clock) | Steam "adding PID" | launcher "proxy reaped" | Steam "no longer tracking" |
|---|---|---|---|---|
| C1 (refused launch, the lab stopped the waiting proxy) | 05:48:31, pid 1532 | **none** | 05:49:22 | **none** |
| C3 (menu, 139 s) | 05:53:48, pid 6169 | 05:53:52 (+4 s) | 05:56:07 | 05:56:07 |
| D1 (killed engine, 283 s) | 05:59:18, pid 17522 | 05:59:22 (+4 s) | 06:04:01 | 06:04:02 |
| F1 (auto) 11908 | 06:46:50 | 06:46:54 (+4 s) | 06:48:24 | 06:48:24 |
| F1 (auto) 15885 | 06:48:50 | 06:48:53 (+3 s) | 06:49:37 | 06:49:37 |
| E1 (real tree) 12946 | 07:15:11 | 07:15:14 (+3 s) | 07:16:23 | 07:16:23 |

The 18 intervals in the log are all closed (every "adding" has its "no longer tracking" and "Remove ... from running list"), do not overlap, and sum to **33.3 minutes**, which is the 33 minutes the lab read.
So Steam counts from the game's **init** (the proxy initialises Steam only when a game connects: the 3 to 4 s are the engine's start to its first Steam call; C1's proxy waited 50 s with no game and was never tracked), to the **reap**
(`no longer tracking` is in the same second as `proxy reaped`; after a `kill -9` of the engine 1 s later, because the launcher saw the closed connection first). It never spans a launcher wait and never covers a proxy with no game connected.
Suite assertion added: in the "no game ever connects" launcher run, `SteamAPI_Init` is never called (the test double's event log is empty), and the existing lifecycle tests assert the reap and the one `shutdown`.
Offline playtime is real playtime of the game running; nothing to fix.

## 6. The two unrun checks

* **Overlay and `OpenUrl`:** the game's `OpenUrl` is `SteamUtils.IsOverlayEnabled() ? SteamFriends.ActivateGameOverlayToWebPage(url, 0) : OS.ShellOpen(url)` (IL of `SteamPlatformUtilStrategy.OpenUrl`; `OnSteamOverlayToggled` only records
  `_isPlatformOverlayOpen`). The shim answers `IsOverlayEnabled` false, so a link goes through `OS.ShellOpen`, which on Android is the engine's `shell_open` (D1's: it must start an `ACTION_VIEW`; not checked here). New suite test
  `overlay: ...`: a child "game" calls all 15 overlay and keyboard functions twice with the arguments Steamworks.NET passes; every boolean is false, each function logs `... is answered in this process` exactly once (the lab's
  expected lines), and the proxy's census shows none reached Steam.
* **`SetInputActionManifestFilePath`:** already covered: an Android path under the root is translated to the container's, an unmapped path passes on unchanged, the glyph return paths are translated. Added: NULL, `""`, and the root itself (maps to `/`), compared hash-for-hash with a direct call on the double.
  I did not touch the ISteamInput functions or their handling.

## 7. Anything else in the lab note and logs

* **`IsSteamInBigPictureMode` x4 (VERIFIED in the census):** the container's Steam runs Big Picture (it is what the PiP shows), so the real client probably answers true to the game, as it does on the container path (INFERRED; the answer is not in the census). The game may then choose
  controller-oriented prompts. Not changed: it is a real answer about the real client; the pad squad should know. (Not a Direct-only effect.)
* **Refused launches leave a waiting proxy (lab mishap):** only when the proxy is started by hand before the host's checks. With `DROIDDECK_DIRECT_STEAM_PROXY=auto` the host starts it after every refusal point, and the launcher's `--wait-ms` bounds the rest; nothing to change.
* **`GetItemInstallInfo` for a third subscribed item "not installed", `Global stats request failed ... NoConnection`, `CAPIJobRequestUserStats - no connection to Steam`:** honest offline answers from Steam; nothing to fix.
* **`steam-init-probe` needs the shim's path as its argument** (`steam-init-probe <libsteam_api.so>`); steam-3 section 7 item 6 printed `...`. The command below spells it out.
* **Not touched:** the pad, Steam Input, the Save and Quit hang, textures, pacing (other squads).

## 8. What the next phone run must check (D3's part of #19 / #14)

Setup as lab 7. The proxy changed (a new `lanner-steam-proxy`), the guest agent changed (so a **new Lanner APK**: the agent is in the container overlay), the shim did not (protocol hash `c0d71612b84539c7` unchanged).

1. Proxy log, near the top: `SteamClient021 asked for: creating SteamClient023 instead, the version the library's flat functions are laid out for (served)`. **No** `Missing interface adapter` line anywhere (lab 7 had three) and no `NOT SERVED` line. The `steam-bridge:` lines are as before except `STEAMINVENTORY_INTERFACE_V003`, `STEAMVIDEO_INTERFACE_V007` and `STEAMPARENTALSETTINGS_INTERFACE_VERSION001` should now say `serving the client's, as asked` for a real pointer (parental settings used to fall through to the library's accessor).
   The game's init is unchanged (`init kind 0: result 0`). If the proxy says `NOT SERVED`, the container's Steam client does not serve `SteamClient023`: report it, nothing else in this change applies.
2. After a game quit: `ps` in the guest shows **no** `[lanner-steam-ru] <defunct>` (within 2 s of the supervisor ending; the agent logs `== agent: reaped adopted orphan pid N`). `droiddeckctl guest -- ls /proc` is enough to count.
3. PiP: do section 3's setting (PiP auto-enter off, suspend policy Never), launch Direct, and report whether the window is gone and whether Steam stayed alive; then, separately, whether `IsSteamRunning` kept answering.
4. Play a menu to the quit and `grep -c "is answered in this process"` the shim's logcat lines if a link or an invite is clicked (credits has a link): `IsOverlayEnabled is answered in this process`, the page opens through the engine, no `IsOverlayEnabled` in the proxy census.
5. `SteamAppId=480 steam-init-probe <files>/direct/native/2868840/libsteam_api.so` as the app's uid: `GetAppID 480`, exit 0 (as in lab 7).
6. Steam offline with no prompt, `proxy reaped` and Steam's `no longer tracking` within a second at the quit, as in lab 7.

## 9. Files changed (for the lead's merge with `direct/pad-steam`)

`tools/direct/steam/`: `src/proxy_main.cpp` (`op_create_interface` only), `build.sh`, `gen/steamgen.py` (the test double's three hooks), `tests/mock.h`, `tests/mock_core.cpp`, `tests/test_main.cpp`, `tests/ifaces_check.py`; new: `tests/client_layout.sh`,
`tests/client_layout_check.py`, `tests/client_layout.cpp`, `tests/fake_steamclient.cpp`. Elsewhere: `.github/workflows/direct-steam.yml`, `tools/linuxfs/overlay/usr/local/bin/droiddeck-agent`, `tools/tests/test_droiddeck_agent.py`, `docs/direct/steam-4.md`, `docs/direct/interfaces.md` (D3 section), `docs/FRICTION_LOG.md`.
**No `shim_core.cpp`, `annotations.py`, `model.py`, `paths.h` or ISteamInput function was touched.** The one place a Steam Input merge could meet this work is `tests/test_main.cpp` (the `paths:` manifest tests and `test_main` call list) and `gen/steamgen.py`'s mock hook (additive, `mock_fn` only).
