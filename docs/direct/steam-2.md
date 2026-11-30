# Lanner Direct, squad D3: the struct-packing blocker (steam-2)

Closes the open item of `steam-1.md` section 5.4: Lanner installs the game's **Windows depot**, whose
Steamworks.NET lays callback structs out with 8-byte packing, while Valve's Linux library and our shim deliver them
with 4-byte packing. Branch `direct/steam-packing` (based on `direct/engine`, with `direct/steam` merged; nothing
pushed to `direct/engine`).

Labels as in steam-1: **VERIFIED** = observed (command in this doc or in CI); **INFERRED** = reasoned, not observed.

## 1. Decision: fix A, confirmed

**Compose the Direct launch folder with Steamworks.NET 2024.8.0's Linux build instead of the Windows depot's copy.**
The generated-conversion fallback (fix B) is not needed. Evidence:

### 1.1 What the three builds are (VERIFIED, `tests/managed/asmdump`, a System.Reflection.Metadata dump and diff, nothing loaded or run)

| assembly | identity | binds | `ClassLayout` packing | notes |
|---|---|---|---|---|
| the game's own, **Linux depot** v0.114.0 (owner's installed copy, read only) | `Steamworks.NET, 1.0.0.0`, unsigned, `SteamworksNETVersion` = "20.2.0", has a Godot-generated `GodotPlugins.Game.Main` | `steam_api` x952, `sdkencryptedappticket` x11 | 4 on 229 types | 503 types, 3078 methods, 963 P/Invokes; built from the project's source in the game's own build (references GodotSharp 4.2.2 and System 8.0) |
| official 2024.8.0 release, **OSX-Linux-x64** | `Steamworks.NET, 2024.8.0.0`, unsigned | `steam_api` x952 | 4 on 229 types | 502 types |
| official 2024.8.0 release, **Windows-x64** | same identity | `steam_api64` x952, `sdkencryptedappticket64` x11 | **8 on 213 types**, 4 on 16 | stand-in for the Windows depot's copy (not available on this machine) |

- Windows-x64 vs OSX-Linux-x64 differ in exactly: the 213 `ClassLayout` values, the module name of every P/Invoke, and
  three constants (`NativeMethods.NativeLibraryName` `steam_api64`/`steam_api`, `NativeLibrary_SDKEncryptedAppTicket`,
  `Packsize.value` 8/4). Same 3078 methods, **0 code-size differences over 1996 method bodies**, same public surface.
  One platform define (`STEAMWORKS_WIN`) picks the name and the packing together (`Packsize.cs`, the csproj).
  So **the Windows depot's copy, which binds `steam_api64`, is a `STEAMWORKS_WIN` build and packs to 8** (INFERRED
  from that rule; the lab confirms it on the depot's own file, section 6).
- Patching only the packing of the Windows assembly does not work: `SteamAPI.InitEx` calls `Packsize.Test()`, which
  compares `Marshal.SizeOf` of a sentinel struct with the number baked into the build (32 for Windows, 24 for Linux),
  so a patched layout would refuse to initialise. The whole Linux build is the consistent unit.

### 1.2 The official Linux build is a drop-in for the game's code (VERIFIED)

- **Surface the game binds** (`asmdump refs`): the game's `sts2.dll` has 71 type references and 159 member references
  into Steamworks.NET; **0 are missing** from 2024.8.0 Linux (a wrong candidate, GodotSharp.dll, misses 230: the check
  has teeth). Harmony (`0Harmony.dll`) and every other assembly in the depot reference nothing of Steamworks.NET; the
  only reflection-style strings in `sts2.dll` are the editor-only `SteamDebugResolver` (`steam_api`, `steam_api64`,
  `steam/SteamApi/...`: it returns zero outside the Godot editor, so the runtime's default probing decides the library).
- **Differences from the game's own build** (`asmdump diff`, 6 surface items): `SteamInternal_SteamAPI_Init` and
  `GameServer.InitEx` take a UTF-8 handle where the game's takes `IntPtr` (same native function, same call), the
  constant `SteamworksNETVersion` ("20.2.0" vs "2024.8.0"), one extra error string, and the Godot plugin class. The
  two builds have the same 1850 other constants (including every interface-version string, so the same init request).
- **The CLR binds it** (`tests/managed/bindprobe`, run with the owner's copy): the game's real `sts2.dll`, with the 2024.8.0
  Linux assembly in the folder instead of its own (referenced as 1.0.0.0, found as 2024.8.0.0), JIT-compiles all 219
  methods of its Steam types with **0 failures** under CoreCLR 9.0.23 (no Steam call is made). Mono (D1's
  runtime) accepting a higher version of an unsigned assembly: **now VERIFIED off-phone** (source of Mono 9.0.0 and 9.0.23,
  and a real boot of the game's own `sts2.dll` on desktop Mono 9.0 with the 2024.8.0 assembly swapped in; see
  `docs/direct/engine-1.md` "Does Mono accept the swapped Steamworks.NET"). Only Mono 9.0.23 for Android itself is
  not run (the lab's first boot shows it as no `FileLoadException`).
- **The game's own Linux assembly, through the shim, reads everything right** (control run in `packing.sh` with
  `GAME_DLL_DIR`): `SteamAPI.InitEx` through shim, socket, proxy and test double returns OK and all 198 deliverable
  callbacks are read back correctly, so the shim carries exactly what a 4-byte-packed binding reads.
- Not the game's own Linux depot copy, on purpose: Lanner installs one depot, the Windows one, and the Linux depot's
  managed folder is not on the phone. Shipping the same Steamworks.NET version as the game's binding (2024.8.0) from
  the project's MIT release is the cleanest available form of "install the Linux build's managed assembly".

### 1.3 Library name and D1's load path

The Linux build binds `steam_api`, so the shim goes in as **`libsteam_api.so`** (not `libsteam_api64.so`), which the
host's P/Invoke probing finds in the launch folder the same way (`NATIVE_DLL_SEARCH_DIRECTORIES`, `lib<name>.so`).
`packing.sh` proves the pairing both ways, and `DirectLaunchActivity` now refuses a launch folder whose
Steamworks.NET binds a name the native folder has no `lib<name>.so` for.

## 2. What changed

| where | change |
|---|---|
| `tools/direct/engine/compose.py` | `--managed FILE[:NAME]`: replaces the game's assembly of that name, made portable like the others; refused if the game has none; recorded as `managed_replaced` in `direct-launch.json` |
| `DirectCompose.kt` | `managed` parameter, the same rules, part of the launch folder's fingerprint; `Report.replaced`; `steamBinding(file)` (which library name the composed assembly asks for) |
| `DirectEngine.kt` / `DirectLaunchActivity.kt` | `<files>/direct/managed/<appid>/*.dll` handed to compose; shim accepted as `libsteam_api.so` or `libsteam_api64.so`; refusal on a binding/name mismatch with the fix in the message |
| `tests/DirectComposeTest.kt` | override replaces and is reported, refused when absent, rebuilds when the override changes, `steamBinding` |
| `tools/direct/steam/fetch-steamworks-net.sh` | the 2024.8.0 release zip, sha256 `08094d13...f758c`; extracts only the two managed DLLs and the licence (MIT); the zip's Valve libraries are not extracted |
| `gen/steamgen.py` | `steam-layout --json`: size and field offsets of all 238 structs from Valve's headers (callbacks with pack 4) |
| `tests/mock_core.cpp` | `postbytes ID HEX` control verb: the library posts exact bytes |
| `tests/managed/`, `tests/packing.sh` | the tests below |
| `.github/workflows/direct-steam.yml` | runs `packing.sh` on x86_64 and arm64; uploads the Linux DLL, its licence and `asmdump` |

## 3. Tests (the bug test)

`tests/packing.sh OUT [SWNET_DIR]` (needs `build.sh ... host` output and dotnet 9; runs in CI on both architectures):

1. composes two launch folders with `compose.py` from a synthetic "game" whose `Steamworks.NET.dll` is the public
   Windows-x64 build (the stand-in for the depot's copy): **before** = what D1's composer did (the depot's assembly, shim as
   `libsteam_api64.so`), **after** = `--managed <Linux build>` with the shim as `libsteam_api.so`;
2. `asmdump`: before has 213 types packed to 8 and binds `steam_api64`; after has no packing 8, binds `steam_api`, is the Linux build;
3. `packtest layout` (the managed side, loads the composed folder's own DLL by reflection, no compile-time reference):
   `Marshal.SizeOf` and `Marshal.OffsetOf` of 235 structs / 671 fields against the C++ headers' layout:
   before **84 structs differ (180 fields at another offset)**, after **0**; the one known exception
   (`SteamInputActionEvent_t`: Valve's pack(1) around a union; only used by a function the shim does not forward) is named in the test;
4. `packtest deliver`: `SteamAPI.InitEx` through the composed folder's shim (found as `lib<name>.so`), a proxy over the test
   double of Valve's library, the library **posts every callback with known bytes in Valve's layout** and `Callback<T>` reads
   each back; every field is compared with the bytes posted (bools as nonzero, padding ignored). 198 callback structs
   (13 HTML-surface ones hold pointers into the Steam process and are skipped): before **47 misread (126 fields)**, after **0**.
   The test must show the bug in "before" and be clean in "after", so it has teeth;
5. a Linux assembly with a `libsteam_api64.so` shim is flagged; `compose` refuses a managed override the game does not have.

With the game's own files (`GAME_DLL_DIR=<depot data folder>`): the `refs`, `diff`, `bindprobe` and own-assembly control
runs of section 1.2. Existing suite unchanged: 27 of 27 (x86_64, this machine).

Of the 14 callbacks the game names (usage scan), measured: **misread** (fields at another offset):
`LeaderboardScoreUploaded_t`, `SteamNetConnectionStatusChangedCallback_t`, `LobbyCreated_t`, `ItemInstalled_t`; **size only**
(fields right, the binding over-reads 4 to 8 bytes past Valve's buffer): `UserStatsReceived_t`, `GlobalStatsReceived_t`,
`LeaderboardFindResult_t`, `LeaderboardScoresDownloaded_t`, `LobbyEnter_t`, `RemoteStorageFileReadAsyncComplete_t`;
identical: `GameLobbyJoinRequested_t`, `GameOverlayActivated_t`, `RemoteStorageFileWriteAsyncComplete_t`, `SteamUGCQueryCompleted_t`.
**This corrects steam-1 and the #14 milestone, which named `UserStatsReceived_t` as misread: it is not** (`m_steamIDUser`
is a packed `CSteamID` at offset 12 either way). Stats and cloud keep working under the Windows build; leaderboards,
multiplayer connection state, lobby creation and workshop item events would not.

## 4. Does today's container (native) engine have the same bug?

**Yes, on the evidence, pending one file check** (issue #22). `droiddeck-native-godot` composes from
`data_<asm>_windows_x86_64`, takes `Steamworks.NET.dll` from it and pairs it with Valve's linux-arm64 library (or the steam
bridge in front of it) placed as `libsteam_api64.so`: Windows binding, Linux library (VERIFIED in the code). That the
depot's DLL packs to 8 is INFERRED from the build rule above; the lab dumps it (section 6). The same test ("before") is
that pairing. The fix is not the one-line compose change: the Linux binding asks for `steam_api`, so the bridge and Valve's
library must be renamed (issue #22 has the minimal fix).

## 5. For D1 and the app

- The Linux `Steamworks.NET.dll` must reach `<files>/direct/managed/<appid>/`. **Decided and built (integration squad,
  `direct/engine`):** it ships in the APK as an asset of Direct builds, with its MIT licence and a manifest, and the host
  copies it at compose time and checks its sha256 against the one the build recorded (`DirectManaged`,
  `docs/direct/engine-1.md` "Steamworks.NET asset"). No adb push is needed any more. The release zip also holds Valve's
  libraries; the fetch script extracts only the two managed DLLs and the licence.
- When the game updates its Steamworks.NET (a new interface version or SDK), re-run `GAME_DLL_DIR=... packing.sh`: `refs`
  and the constant diff say at once whether 2024.8.0 still stands in; the shim is generated from SDK 1.60 and needs
  regenerating then anyway.
- Risks left: Mono's version handling (VERIFIED on desktop Mono; only the Android build of it is left to the lab), and that the depot's own file is what section 1.1 says (lab).

## 6. Lab (comment on #19)

Nothing in steps 1 and 2 of #19 changes (container probe, bionic probe: no managed code). Added: a file check on the depot,
then step 3 with the new layout (shim as `libsteam_api.so`, Linux assembly in `managed/2868840/`). Details in the #19 comment.
