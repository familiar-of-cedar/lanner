# Lanner Direct, squad D3: real Steamworks for an Android process (steam-1)

> **Updated by `steam-3.md`** (lab-6 follow-ups): the probe, the client object (`SteamClient021` vs the library's 023), the per-frame cache, the launcher
> `lanner-steam-run`, path translation, the locally answered overlay functions (17, replacing the "2 local" count in section 3) and the UGC argument skew (R3 is fixed).

Slay the Spire 2 (app 2868840, Godot 4.5.1 + C#) running as a bionic arm64 Android process cannot load Valve's
glibc `libsteam_api.so`. `tools/direct/steam/` builds:

1. **the shim**: a bionic arm64 `libsteam_api.so` that exports the whole flat API of the SDK the game's binding was
   built for and forwards every call over a private unix socket;
2. **the proxy** (`lanner-steam-proxy`): a glibc process in the container that `dlopen`s Valve's real library and
   runs each call against the real, signed-in Steam client, returning results, callbacks and call results;
3. **the generator** (`gen/steamgen.py`) that writes both sides' marshalling, a test double of Valve's library and
   the round-trip tests from Valve's `steam_api.json`, the way Proton's lsteamclient generates its thunks.

Nothing is answered for Steam. With no proxy, `SteamAPI_Init*` returns `k_ESteamAPIInitResult_NoSteamClient` and
every call returns zero, which is what Valve's library does with no Steam client. Ownership, tickets, DLC, stats,
cloud and rich presence are whatever Valve's library returns in the proxy.

Labels: **VERIFIED** = observed here (command and output in this doc or in CI). **INFERRED** = reasoned, not
observed. **MEASURED** = numbers from the suite on this desktop (Ryzen 7800X3D), test double as the library.

## 1. Status (2026-11-29)

| piece | state |
|---|---|
| generator, shim, proxy, test double, round-trip suite | done; 27 of 27 checks pass on glibc x86_64 (VERIFIED locally; CI runs x86_64 and arm64) |
| bionic arm64 build (NDK r28b, API 26) | builds; 238 struct layouts asserted equal to the host's at compile time (VERIFIED) |
| glibc arm64 build | CI on `ubuntu-24.04-arm` (this desktop has no arm64 cross compiler) |
| Valve's real library behind the proxy, no Steam client | VERIFIED: SDK 1.60 x86_64 (the game's own copy, desktop only, not in CI) and SDK 1.65 linux-x64 / linux-arm64 from NuGet (CI): the proxy resolves the functions, and `SteamAPI_InitFlat` through the shim returns the same result and message as Valve's library loaded directly (`1 "Failed to load module '.../steamclient.so'"`) |
| real Steam client | **not run.** No app-480 smoke test: Steam was not running on this desktop and I did not start it. Zero `SteamAPI_Init` calls against a live client, for any app id |
| phone | nothing run (phone unreachable); lab request filed, checklist in section 9 |
| pack(8) binding (Windows depot) | **resolved on branch `direct/steam-packing`: compose with Steamworks.NET's Linux build, shim as `libsteam_api.so` (`steam-2.md`)**; the list of affected callbacks in 5.4 below is corrected there |

## 2. What the game uses (VERIFIED, `tools/usage_scan.py` on the game's managed DLLs)

Read from the owner's installed Linux depot, v0.114.0 (`release_info.json` commit a7b9a9c0, 2026-11-25), metadata
and IL only, nothing run, nothing copied into the repo.

- **Binding**: Steamworks.NET (`Steamworks.NET.dll`, 963 P/Invoke entry points: 952 into `steam_api`, 11 into
  `sdkencryptedappticket`). Built for **Steamworks SDK 1.60** (Steamworks.NET 2024.8.0; its interface strings
  `SteamUser023`, `SteamFriends017`, `SteamUtils010`, `STEAMREMOTESTORAGE_INTERFACE_VERSION016`, which the game's
  shipped `libsteam_api.so` also carries). No Godot Steam extension (no GodotSteam library in the depot).
- **Flat path, not vtables.** Every call Steamworks.NET makes is a flat C function
  (`SteamAPI_ISteamX_Method(self, ...)`) with the interface pointer as an opaque first argument; interface pointers
  come from the flat accessors (`SteamAPI_ISteamClient_GetISteam*`, `SteamInternal_FindOrCreateUserInterface`,
  `SteamInternal_ContextInit`, `SteamInternal_CreateInterface`). Nothing in managed code dereferences them, so **no
  vtables are reproduced on the bionic side**: the shim hands the proxy's pointers through as handles and the proxy
  only accepts pointers Valve's library returned to it (`kBadHandle` otherwise).
- **Callbacks**: `SteamAPI.RunCallbacks` in Steamworks.NET uses **manual dispatch**
  (`SteamAPI_ManualDispatch_RunFrame/GetNextCallback/GetAPICallResult/FreeLastCallback`), called from the game's
  `RunCallbacksAsync` loop. `SteamAPI_RegisterCallback` style registration is also supported by the shim.
- **Init**: `SteamAPI.InitEx` → `SteamInternal_SteamAPI_Init(versions, &msg)`, after `SteamAPI_IsSteamRunning`
  (`MegaCrit.Sts2.Core.Platform.Steam.SteamInitializer`).
- **102 flat functions reachable from the game's own calls**, by interface: UserStats 16 (stats, global stats,
  leaderboards), RemoteStorage 17 (the save store), Input 14 (Steam Input), Friends 9 (persona, rich presence,
  overlay dialogs), Matchmaking 7 and NetworkingSockets 7 + NetworkingUtils 1 + identity/message helpers 3
  (multiplayer lobbies), UGC 8 (mods), Utils 6 (UI language, Big Picture, Steam Deck, floating keyboard, overlay
  enabled), Apps 1 (`GetCurrentBetaName`), User 1 (`GetSteamID`), Screenshots 1, core 6. **None of the 102 is in
  the shim's unsupported list.** 68 Steamworks types named, including the callbacks `UserStatsReceived_t`,
  `GlobalStatsReceived_t`, `LeaderboardFindResult_t`, `LeaderboardScoresDownloaded_t`,
  `LeaderboardScoreUploaded_t`, `RemoteStorageFileRead/WriteAsyncComplete_t`, `LobbyCreated_t`, `LobbyEnter_t`,
  `GameLobbyJoinRequested_t`, `GameOverlayActivated_t`, `SteamNetConnectionStatusChangedCallback_t`,
  `SteamUGCQueryCompleted_t`, `ItemInstalled_t`.

Re-run: `pip install dnfile dncil; python3 tools/direct/steam/tools/usage_scan.py "<game>/data_sts2_*" --json out.json`.

## 3. Coverage (VERIFIED, `out/gen/coverage.md`, written by every build and uploaded by CI)

From the SDK 1.60 `steam_api.json` plus `steam_api.h`, `steam_api_internal.h`, `steam_gameserver.h`:

- exported: **1073** functions (933 interface methods, 66 struct methods, 36 accessors, the rest core);
- forwarded to the real library: **1020 (95.1%)**: 999 generated, 21 hand-written (init/shutdown, the dispatch
  functions, `ReceiveMessages*` and `SteamNetworkingMessage_t` release, which own memory across the wire);
  155 of the generated ones are fire-and-forget (void return, inputs only);
- answered in the game process with a log line: 2 (`SteamAPI_UseBreakpadCrashHandler`, `SteamAPI_WriteMiniDump`: Valve's
  crash-report hooks, which cannot write a minidump of another process; nothing about the account);
- **unsupported: 51** (exported, log once, return zero): function-pointer parameters (warning hooks, debug output,
  `EnableActionEventCallbacks`), game-implemented response objects of the server browser
  (`ISteamMatchmaking*Response`, `ISteamMatchmakingServers_Request*`), custom P2P signalling, pointer-to-pointer
  parameters, `SendMessages`/`AllocateMessage` (message objects with a free callback). The game calls none.
- 215 callback structs carried as bytes; 14 HTML-surface callbacks hold pointers into the Steam process and are
  delivered as they are (unusable; the game does not use the HTML surface).
- The binding's 952 names: 6 are not exported by the shim (4 custom-signalling methods, `SteamGameServerClient`,
  `SteamGameServer_ReleaseCurrentThreadMemory`); .NET binds P/Invokes lazily, and the game calls none of them.

## 4. Where the proxy runs, and the library it loads

The proxy is a glibc process in Lanner's container, next to the Steam client. Two ways to give it a library:

- **A (default): glibc arm64, Valve's linux-arm64 library with the native engine's steam bridge in front**, i.e.
  exactly the Steam path the current native engine uses on the phone today (`droiddeck-native-godot`: Valve's
  linux-arm64 `libsteam_api.so` from Steamworks.NET.AnyCPU 2026.165.3 on nuget.org, sha256 pinned, SDK 1.65; the
  bridge `tools/native-engine/steam-bridge/libsteam_api64.so` maps the game's SDK 1.60 interface versions onto the
  library's). Run as `lanner-steam-proxy --lib <dir>/libsteam_api64.so` with Valve's library beside it as
  `libsteam_api.so`: `dlsym` on the bridge's handle finds the bridge's definitions first and Valve's through its
  `DT_NEEDED`. CI runs this combination against the real library (no Steam client). Native speed, no FEX.
- **B: glibc x86_64 under FEX, Valve's SDK 1.60 x86_64 library** (the version the shim is generated from; the same
  build the game ships, or the linux-x64 one in the Steamworks.NET 2024.8.0 package). No version skew at all: all
  1003 proxy-side functions resolve (VERIFIED on the desktop with the game's own copy). Costs FEX per call.

How Valve's arm64 library reaches Steam (VERIFIED in CI, its own error message with no Steam installed): it loads
`~/.steam/sdkarm64/steamclient.so`, the arm64 client library from the Steam installation in the container, which
talks to the running (FEX) Steam client over Steam's usual IPC. The x86_64 library loads `~/.steam/sdk64/`. So the
proxy reaches Steam exactly as the native engine's process does today; nothing new crosses FEX. With the bridge in
front, the proxy resolves 988 of 1003 functions (CI); the 15 missing are SDK-1.60 versioned accessors
(`SteamAPI_SteamApps_v008`, `SteamAPI_SteamFriends_v017`, ...) that Steamworks.NET does not call (it gets interfaces
through `ISteamClient_GetISteam*` and `FindOrCreateUserInterface`, which the bridge maps).

Version skew under A (VERIFIED, `LIB_SDK_DIR` report, SDK 1.60 vs 1.65): 73 functions of 1.60 are gone from 1.65
(GameSearch, MusicRemote, `GetUserRestrictions`, `SetPersonaName`, ...), 6 changed signature, 1 callback changed
fields, 24 callbacks gone. Of the game's 102: `ISteamUserStats_RequestCurrentStats` and
`ISteamUtils_IsSteamRunningOnSteamDeck` are gone (the bridge defines both), and **`ISteamUGC_GetNumSubscribedItems`
/ `GetSubscribedItems` gained a `bIncludeLocallyDisabled` argument in 1.62+**: the 1.60 call leaves that register
undefined (risk R3; also true of today's native engine). Without the bridge, a function the library lacks answers
`kUnavailable` and the shim returns zero (the proxy logs the list at start: `930 functions resolved, 73 not in the
library: ...`).

Valve also ships an **android-arm64 `libsteam_api.so`** in the same NuGet package (VERIFIED: NDK r29 build,
`NEEDED libandroid.so liblog.so libdl.so libc.so`). It looks for an Android `libsteamclient.so` through the system
property `lepton.steamclient.path`, i.e. an Android Steam client, which the phone does not have; it cannot reach
the x86 client in the container. If Valve ever ships that client, the game could load Valve's own Android library
and this shim would be unnecessary. Not used.

## 5. Design

### 5.1 Wire protocol (`src/wire.h`)
- One request, one reply, length-prefixed, native little-endian, no padding: `ReqHeader{len, method, flags}`,
  `RespHeader{len, status}`; status `Ok / Unavailable / BadRequest / BadHandle / UnknownMethod`. Frames over 768 MiB
  or blocks over 256 MiB close the connection.
- Handshake `kOpHello`: wire version + a **protocol hash** of the generated method table (SDK json + generator
  revision); a mismatch is refused, so a shim and proxy from different SDKs can never talk.
- Parameter classes, all generated: by-value scalars and PODs; interface self pointers and struct self pointers;
  strings, string lists and string arrays; in / in-out / out PODs through pointers; references; arrays in, in-out
  and out with their length parameter (count from a value or a pointer); config-value arrays; returned strings
  (copied into per-thread storage on the shim side, valid until that thread's next call with the same method, as
  Valve's are "valid until the next call"); returned handles; a returned POD pointer.
- Plain-data structs cross as their bytes. Both ends are LP64 little-endian builds of the same SDK headers with
  Valve's Linux packing (pack 4 for callbacks); the generated layout check (`steam-layout` → `layout_expect.h`,
  then `-fsyntax-only` on each other target) fails the build if any of 238 struct sizes or offsets differ between
  x86_64, bionic arm64 and glibc arm64.

### 5.2 Callbacks and call results
- The proxy owns manual dispatch: `SteamAPI_ManualDispatch_Init` on its side, and on `kOpPump` it runs
  `RunFrame` and drains `GetNextCallback` (and the `SteamAPICallCompleted_t` results with `GetAPICallResult`),
  sending the batch back as bytes.
- The shim redelivers them **on the game's thread** at `SteamAPI_RunCallbacks` / `ManualDispatch_RunFrame`, through
  the same manual-dispatch functions the binding calls, or to `RegisterCallback` listeners and `CCallResult`s.
- `RunCallbacks` never blocks a frame: the pump waits at most `LANNER_STEAM_PUMP_BUDGET_US` (default 4000 µs); a
  batch not back in time is picked up on a later frame (MEASURED: library stalled 400 ms, the frame returned in
  4.0 ms, later frames in at most 4.3 ms).

### 5.3 Threads, blocking, timeouts, crashes
- One connection per calling thread (thread-local), plus the anchor connection that carries init, shutdown and the
  pump. MEASURED: 8 threads, 2705 concurrent calls, 0 differ.
- A synchronous call waits at most `LANNER_STEAM_CALL_TIMEOUT_MS` (default 30000); `SteamAPI_Init` may wait for a
  proxy that is still starting, `LANNER_STEAM_CONNECT_WAIT_MS` (default 0).
- Proxy dies: the next call returns zero at once, forever, until the game initialises Steam again (MEASURED: 0.04 µs
  per call on a lost proxy; RunCallbacks returns; a new proxy and a new init bring Steam back). This is how Valve's
  library behaves when the client goes away.
- Game dies or exits without `SteamAPI_Shutdown`: the anchor closes, the proxy calls `SteamAPI_Shutdown`, removes
  its socket and exits 0, so Steam sees the game end. No game connects within `--wait-ms` (default 120 s): exit 3.
  Library not loadable: exit 2.
- Robustness (MEASURED): 20 000 random frames all answered and the proxy stays up; oversized lengths close only that
  connection; truncated frames and hang-ups do no harm; calls before the handshake are refused.
- Security: the socket is created mode 0600 and the proxy only accepts peers with its own uid, taken from
  `SO_PEERCRED` of a socketpair, not `getuid()`, because proot reports uid 0 inside the container.

### 5.4 Struct packing: the Windows-depot binding (RESOLVED in steam-2.md; kept as written, with two corrections: `UserStatsReceived_t` is only over-read, not misread, and fix A is the decision)
Valve packs callback structs with `#pragma pack(4)` on Linux/macOS and `pack(8)` on Windows, and Steamworks.NET
bakes the same choice into each build (`Packsize.value`). VERIFIED with `dnfile` on the assemblies:
- the game's Linux-depot `Steamworks.NET.dll`: binds `steam_api`, ClassLayout packing 4 for 229 types;
- Steamworks.NET 2024.8.0 Standalone **Windows-x64** build: binds `steam_api64`, packing **8 for 213 types**;
  its OSX-Linux-x64 build matches the game's Linux one (packing 4, `steam_api`).

Lanner installs the **Windows depot**, and D1's compose places this shim as `libsteam_api64.so`, so the binding in
the Android process is the Windows one (INFERRED: same packing as Steamworks.NET's Windows-x64 build, which binds
the same name). Valve's Linux library (and this shim) deliver callbacks in pack(4). Sizes compiled from the 1.60
headers (VERIFIED, pack 4 vs pack 8): `UserStatsReceived_t` 20 vs 24, `LeaderboardScoreUploaded_t` 28 vs 32
(`m_hSteamLeaderboard` at 4 vs 8), `ItemInstalled_t` 28 vs 32, `SteamNetConnectionStatusChangedCallback_t` 704 vs
712 (`m_info` at 4 vs 8), `LobbyEnter_t` 20 vs 24, `LobbyCreated_t` 12 vs 16, `LeaderboardFindResult_t` 12 vs 16,
`RemoteStorageFileReadAsyncComplete_t` 20 vs 24, `GlobalStatsReceived_t` 12 vs 16. Fields after a misaligned
64-bit member are read from the wrong offset by a pack(8) binding; trailing-padding-only differences are harmless
for reading but change `m_cubParam` checks.
**The current native engine has the same mismatch** (Windows Steamworks.NET on Valve's linux-arm64 library),
INFERRED; it would show as wrong multiplayer connection states and leaderboard/stat callbacks, not at init.
Fix options, to settle with D1 before the first phone run of the game:
1. compose the Android launch folder with Steamworks.NET 2024.8.0's **Linux** build (public, MIT, from the
   project's release; same version as the game's) instead of the Windows depot's copy, binding `steam_api` →
   `libsteam_api.so`; needs a check that the game's assembly references resolve to it (it is not byte-identical to
   the game's own Linux copy);
2. or a `LANNER_STEAM_BINDING_PACK=8` mode in the shim: the generator emits pack(8) mirrors of every callback and
   call-result struct and converts field by field on delivery (and for the few by-value struct parameters with
   64-bit members). Mechanical, generated from the json; not written yet.

### 5.5 Latency (MEASURED, this desktop, unix socket, test double as the library)

| call | p50 µs | p99 µs |
|---|---|---|
| direct call into the test double (no shim) | 0.1 | 0.1 |
| no arguments, bool back (`ISteamUser_BLoggedOn`) | 16.1 | 19.5 |
| struct back (`ISteamInput_GetDigitalActionData`) | 9.5 | 18.8 |
| string back (`ISteamFriends_GetPersonaName`) | 9.7 | 19.7 |
| fire-and-forget (`ISteamInput_RunFrame`) | 1.2 | 1.6 |
| `RemoteStorage_FileWrite` 4 KiB / 1 MiB | 15.8 / 1188 | 24.5 / 2311 |
| `RemoteStorage_FileRead` 1 MiB | 1629 | 2956 |
| callback pump, nothing queued | 16.0 | 24.1 |
| a Steam Input frame as the game makes it: RunFrame + 24 digital + 2 analog + pump | 301.5 | 1449 |

Throughput 102 959 synchronous calls/s on one thread. The phone's cores are slower and proot adds nothing to an
already-connected socket (INFERRED); expect 2-4x. The only per-frame traffic is Steam Input when the game's Steam
Input strategy is active (`SteamControllerInputStrategy`: `RunFrame`, one `GetDigitalActionData` per digital
action, two analog reads, every frame) and the pump: ~0.3 ms per frame here, ~1 ms on the phone (INFERRED), on the
game's main thread. On Android there is no Steam Input device (the pad is Lanner's own, D4), so the game should run
its non-Steam input strategy; if it does not, batching those 27 reads into one round trip is the next step.

### 5.6 Steam Input, overlay
- Steam Input: forwarded, real. With no controller Steam knows of, `GetConnectedControllers` returns 0 and the game
  uses Godot input (INFERRED from the strategy split; check on the phone).
- Overlay: cannot exist in the Android process (it is injected into the game's renderer by `gameoverlayrenderer.so`).
  `IsOverlayEnabled` should return false from Steam (the proxy has no overlay; INFERRED), and the game's methods that
  open the invite dialog and web pages (`TryOpenInviteDialog`, `OpenUrl`) call `IsOverlayEnabled` (VERIFIED in the
  IL scan; that they skip the overlay call when it is false is INFERRED). Multiplayer invites must come from the
  Steam client's UI.
  Floating keyboard (`ShowFloatingGamepadTextInput`) has nothing to show it: returns what Steam returns.

### 5.7 Cloud and saves
- The game uses the **remote-storage API**, not only auto-cloud (VERIFIED: `SteamRemoteSaveStore` calls
  `FileWrite`, `FileRead`, `FileWriteAsync`, `FileReadAsync`, `FileExists`, `FileDelete`, `FileForget`,
  `GetFileCount`, `GetFileNameAndSize`, `GetFileTimestamp`, `Begin/EndFileWriteBatch`, `IsCloudEnabledForAccount/App`).
  Those calls run **in the proxy**, so the Steam client itself writes `userdata/<id>/2868840/remote/` in the
  container and syncs it: the bytes are the game's bytes, nothing to convert, byte-compatible with the desktop.
- The game also keeps a local copy under Godot's `user://` (on the desktop `~/.local/share/SlayTheSpire2/steam/<id>/`,
  INFERRED from the save layout). On Android `user://` is the app's own data dir; D1 should point it at the same
  folder the native engine uses so the local copy and the cloud agree (INFERRED; D1's patch sets the .NET dir only).
- Cloud sync at exit needs Steam to see the game exit: section 6.

### 5.8 Lifecycle: how Steam sees the game
- Steam launches the game's launch command as today (the native-engine path: Steam runs the wrapper in the
  container as the app's process, with `SteamAppId`/`SteamGameId` set). For Direct, that process starts
  `lanner-steam-proxy` (inheriting Steam's environment, so Valve's library reads the app id exactly as a game
  launched by Steam does: no `steam_appid.txt`), then starts the Android activity, and stays alive while the
  proxy does. Playtime, "in game" and cloud sync follow that process.
- The game connects at its first `SteamAPI_Init` (the shim finds the proxy via `LANNER_STEAM_SOCKET`, which the
  activity gets from its intent/env). The game's exit closes the anchor; the proxy shuts Steam down and exits; the
  wrapper exits; Steam syncs cloud and records playtime.
- The proxy never starts on its own and never answers init without Valve's library: if the game runs without a
  Steam launch, init fails with `NoSteamClient`.

## 6. Interface for D1

- Place `out/android-arm64/libsteam_api.so` in the launch folder under the name the binding asks for: `libsteam_api64.so`
  for the Windows-depot Steamworks.NET (`compose.py --native libsteam_api.so:libsteam_api64.so`), `libsteam_api.so`
  for a Linux build (see 5.4). It needs only `libc`, `libdl`, `liblog` (libc++ static, all other symbols hidden).
- Environment of the game process: `LANNER_STEAM_SOCKET=<host path of the proxy's socket>` (required),
  optional `LANNER_STEAM_CONNECT_WAIT_MS` (e.g. 10000 when the activity can start before the proxy is listening),
  `LANNER_STEAM_PUMP_BUDGET_US`, `LANNER_STEAM_CALL_TIMEOUT_MS`. Logs go to logcat tag `lanner-steam`.
- The proxy: `lanner-steam-proxy --socket <guest path> --lib <library> [--wait-ms N]`, logs on stderr with prefix
  `lanner-steam-proxy:`. A unix socket path is at most 107 bytes; keep the socket in a short directory inside the
  rootfs that both sides can reach (INFERRED: proot translates the guest path to the host path for `bind`).

## 7. Build and tests

```
tools/direct/steam/fetch-sdk.sh /tmp/sdk          # SDK 1.60 headers + steam_api.json (pinned commit + sha256)
tools/direct/steam/fetch-sdk.sh /tmp/sdk-lib library  # SDK 1.65, for the skew report only
LIB_SDK_DIR=/tmp/sdk-lib nice tools/direct/steam/build.sh /tmp/sdk out host android-arm64
tools/direct/steam/tests/run.sh out host          # round-trip suite against the test double
tools/direct/steam/tests/real_library.sh out host <Valve's libsteam_api.so>   # no Steam client reachable
```

CI: `.github/workflows/direct-steam.yml` (push to `direct/**`, PRs touching `tools/direct/steam`), x86_64 and arm64
jobs, separate from Build APK. Artifacts: coverage, test report, and the built shim, probe and proxy.

Test doubles: `tests/mock*` (a generated `libsteam_api_mock.so` that answers every function from a hash of its
arguments and records what it received) exist only in the test suite and are never built into the app.

The round-trip suite (`steam-roundtrip`, 27 checks): every generated function called through shim → socket →
proxy → test double and compared with a direct call (all 21 parameter classes, 0 failed); received network
messages; manual-dispatch callbacks in order with exact bytes; call results (completion, bytes, failure flag,
handed out once); registered callbacks and call-result objects; the stalled-Steam frame budget; 8 threads; protocol
refusal; random frames; oversize/truncation/hang-up; proxy killed mid-call and brought back; lifecycle exits; the
latency table.

## 8. Licence position
Valve's SDK headers and `steam_api.json` are Valve's, redistributable only under the Steamworks SDK licence. They
are **not in this repo**: `fetch-sdk.sh` fetches them at build time from Steamworks.NET's repository (which carries
Valve's public headers in `CodeGen/steam/`), pinned by commit with the json's sha256. The generator only reads the
json; the generated C++ includes the headers by name. No Valve binary is committed: CI downloads Valve's library from
nuget.org (pinned sha256) for the real-library test only. No game file is in the repo; the usage scan and the
SDK-1.60 real-library check ran on the owner's installed copy on this desktop and produced only the facts above.

## 9. First phone integration checklist (lab; Steam offline, sound off)

Needs the CI artifacts of the commit named in the lab request (`direct-steam-arm64`: `lanner-steam-proxy`,
`steam-init-probe` for glibc arm64; `direct-steam-x86_64`: the bionic `libsteam_api.so` and `steam-init-probe`).

**Step 1, container only (no Android process, no game):** proves the proxy + bridge + Valve's arm64 library
reach the phone's real Steam client in offline mode. Uses app id 480 (Spacewar), read-only calls only.
1. Steam running in offline mode (`droiddeckctl start steam --wait`).
2. Put the proxy, the probe and the glibc shim in the guest at `/opt/lanner-steam/`, and the native engine's cached
   Valve library and the bridge in `/opt/lanner-steam/valve/` (`~/.cache/droiddeck/native/steam-api/<sha>/libsteam_api.so`
   and the component's `steam-bridge/libsteam_api64.so`), so the shim and Valve's library never share a folder.
3. `droiddeckctl run /usr/bin/env -- SteamAppId=480 SteamGameId=480 /opt/lanner-steam/lanner-steam-proxy --socket /tmp/lst.sock --lib /opt/lanner-steam/valve/libsteam_api64.so --wait-ms 30000`
   then, in a second call within 30 s,
   `droiddeckctl run /usr/bin/env -- LANNER_STEAM_SOCKET=/tmp/lst.sock /opt/lanner-steam/steam-init-probe /opt/lanner-steam/libsteam_api.so`
   (the glibc shim from the arm64 job).
4. Expect, from the proxy: `lanner-steam-proxy: listening on /tmp/lst.sock; library ...; N functions resolved, M not
   in the library ...; SteamAppId=480`, `steam-bridge: ...` substitution lines, `init kind 1: result 0`,
   `SteamAPI_Shutdown done`, `exit 0 (the game disconnected)`. From the probe: `SteamAPI_InitFlat: 0 ""` and
   `BLoggedOn 0; GetAppID 480; universe 1; BIsSubscribed 1; IsCloudEnabledForApp ...; cloud files ...`
   (offline: `BLoggedOn 0` INFERRED; init itself succeeds offline as it does for the game today). Steam's UI shows
   Spacewar running for those seconds.
   Fail: init result not 0, `refused a connection from another user`, `protocol` mismatch, or the proxy not exiting.

**Step 2, bionic side:** the same probe as an Android process in Lanner's uid, through the bionic shim, against the
proxy of step 1 (needs a way to run a binary as the app's uid: `run-as chat.comb.lanner` on a debuggable build, or
D1's activity). `LANNER_STEAM_SOCKET=<host path of the rootfs>/tmp/lst.sock ./steam-init-probe ./libsteam_api.so`.
Expect the same two probe lines; logcat tag `lanner-steam`: `connected to proxy pid ...`, `SteamAPI init result 0`.

**Step 3, the game (after D1 and 5.4):** Steam launches 2868840 on the Direct path; expect the game's own
`SteamInitializer` success in its log, the profile loading from Steam Cloud, playtime counting, and after quit
`lanner-steam-proxy: exit 0` and Steam's cloud sync. Offline mode: stats, leaderboards and lobbies fail with the
results Steam gives offline (the game copes today on Proton and the native engine, which every phone test runs
offline).

## 10. Risks

- **R1 packing** (5.4): wrong callback fields with the Windows-depot binding. Fixed by the Linux assembly (steam-2.md); step 3 uses it.
- **R2 socket path through proot**: the guest path the proxy binds must be the host path the Android process
  connects to (INFERRED). Step 2 checks it.
- **R3 skew in path A**: `UGC_GetNumSubscribedItems/GetSubscribedItems` called with the 1.60 signature on a 1.65
  library (undefined `bIncludeLocallyDisabled`); the same in today's native engine. Path B has no skew.
- **R4 Steam Input per frame**: ~1 ms of the frame on the phone if the game picks its Steam Input strategy.
- **R5 overlay-dependent features**: no overlay in the Android process: invite dialog and web pages
  should be skipped by the game (it checks `IsOverlayEnabled`), INFERRED until step 3.
- **R6 lifecycle**: if the wrapper exits before the Android process, Steam ends the session and cloud sync runs
  while the game still writes; the wrapper must wait for the proxy's exit.
