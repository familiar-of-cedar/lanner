# Friction log

Confusion, tool friction and places where the work fought the architecture, as they happened. Newest last.

## 2026-11-28/29, squad D1 (Lanner Direct engine), `direct/engine`

- The first run was cut off by a usage limit with the host activity written but uncommitted and no docs; the
  resumed run had to rebuild the picture from `git diff`, the build logs in `output/direct/engine/logs/` and the
  two milestone notes. Committing in smaller steps (host code as soon as it compiled) would have lost less.
- Gradle from the shell picked JDK 25 (`Unsupported class file major version 69`) and then had no SDK location.
  This worktree needs `JAVA_HOME=/usr/lib/jvm/java-17-openjdk-amd64 ANDROID_HOME=$HOME/Android/Sdk` on every
  call; there is no `local.properties` in a fresh worktree.
- A full local APK (`assembleDebug`) stops at `verifyRuntimeInputs` ("run tools/build_local.sh"), which needs
  Docker and the preload toolchain. For the Direct host, `:app:checkDebugDuplicateClasses :app:mergeDebugNativeLibs
  :app:mergeExtDexDebug :app:directKitZip` was enough to prove the aar merges; the real APK comes from CI.
- Godot's Android library declares `androidx.core.content.FileProvider` with its own authority; Lanner declares
  the same class, and the manifest merger refuses both. Fixed by a patch on Godot's library manifest
  (`android_lib_manifest.py`) rather than `tools:node="remove"` in Lanner's manifest, so normal builds stay as
  they were.
- The aar carries its own `libc++_shared.so` (NDK 28) and Lanner's CMake build ships another (NDK 27 by default):
  one APK, one file of that name. The aar's copy is removed and a Direct APK must be built with NDK 28.
- The game cannot be booted past its Steam dialog without a real Steam client, by design; there is no honest way
  to show the main menu off-phone. The proof has to stop at the dialog and say so.
- Microsoft stopped publishing Mono runtime packs for linux-x64 after 9.0.0-preview.7, so the desktop proof cannot
  run the exact Mono build the phone will run; it ran CoreCLR 9.0.23 and Mono preview 7 instead.
- The Lanner app is `abiFilters 'arm64-v8a'` only and its APK needs the container runtime inputs, so an x86_64
  emulator run of the real app is not cheap; see engine-1.md "Emulator result".
- Another squad was building Godot at `-j6` at the same time on this 8-core desktop; builds took about twice as
  long as the first run's.
- zsh: `>` refuses to overwrite (noclobber); use `>|` for log files that are written again.
- The Android 37 x86_64 emulator image is unusable headless on this desktop: `-gpu host` is refused and
  system_server loops; `-gpu swiftshader_indirect` makes SurfaceFlinger abort every ~10 s in the gralloc mapper
  (`hasReadColorBufferDma` assertion). `-read-only=false` is not an emulator option (cost one boot). About 30
  minutes spent for no emulator proof.
- `adb push -L` does not exist; compose's output is plain files/hard links, so a plain push works.
- CI: `yes | sdkmanager ...` under `set -o pipefail` fails the step when sdkmanager stops reading ("yes: Broken
  pipe"); the first Direct engine run (46352287985) died there after 34 s. Wrapped in a subshell without pipefail.
- CI: a step's `env: GITHUB_ACTIONS: 'false'` does not override the runner's `GITHUB_ACTIONS=true`, so
  app/build.gradle still asked for the add-on packs; the error was hidden by `| tail -15` cutting Gradle's first
  error. `export GITHUB_ACTIONS=false` inside the script works. Two CI rounds (about 40 minutes) for this.


## 2026-11-29, squad D3 (direct/steam), resumed after a usage-limit cut-off

- The previous run's build script pointed at a `fetch-sdk.sh` that was never written, and the SDK it built
  against was only in a scratch directory that had since been cleared. Nothing recorded where the headers came
  from; recovered by matching the generator's "SDK 1.60" note to Steamworks.NET's `CodeGen/steam/` at tag
  2024.8.0. Now pinned by commit and sha256 in `tools/direct/steam/fetch-sdk.sh`. Lesson: commit the fetch step
  together with the first build that needs it.
- No session transcript of the previous run was left on disk, so "what was finished" had to be rebuilt from the
  commit and a fresh build + test run (27/27 passed). A short `docs/direct/` note in the first commit would have
  saved that.
- `tests/run.sh` refuses a socket directory longer than 107 bytes; `LANNER_TEST_TMP` pointed at the session
  scratchpad (a long path) fails immediately with "--dir is too long". Use the default `$XDG_RUNTIME_DIR`.
- zsh: `VAR=x time sh ...` is a parse error (`time` is a reserved word there); `--include=*.py` globs abort
  `grep` with "no matches found" unless quoted; `setopt nullglob` needed for optional globs.
- dnfile: `TypeDef.TypeName` is a `HeapItemString`, not `str`; wrap in `str()` before concatenating.
- Architecture: the brief's "the proxy links Valve's real library" hides a version question. The game's binding is
  SDK 1.60 but the only linux-arm64 library is SDK 1.63+, so path A reuses the native engine's bridge in front of
  Valve's library rather than a clean 1.60 library; the clean one exists only for x86_64 (path B, under FEX).
- Architecture: struct packing. Lanner installs the Windows depot, whose Steamworks.NET is pack(8), while every
  Linux library (Valve's and this shim) is pack(4). Not visible at init; only callback fields after a 64-bit member
  go wrong. The native engine has had the same mismatch since it started (INFERRED). Found only by reading the
  binding's ClassLayout table; worth a check in compose.
- Steam was not running on the desktop, so the brief's optional app-480 smoke test could not be done without
  starting the owner's Steam client, which I did not do.
- The first probe used the SDK-1.60 versioned accessors (`SteamAPI_SteamApps_v008`); CI showed they are absent with
  the bridge + 1.65 library. Only CI on arm64 could show it (no arm64 toolchain or library on the desktop). The
  probe now takes interfaces through `FindOrCreateUserInterface`, as the game does.

## 2026-11-29, squad D3 (direct/steam-packing), the pack(8) blocker

- **The brief's premise was half wrong and I found out only by measuring.** steam-1 and the #14 milestone said
  `UserStatsReceived_t` would be misread by a pack(8) binding. The layout test says its fields sit at the same offsets
  (the 64-bit member after the first `int` is a packed `CSteamID`); only the struct size differs. Four of the game's
  14 callbacks are really misread. Lesson: a claim about layout is a measurement, not a reading of the header; the
  C++ headers' offsets are now emitted by the build (`steam-layout --json`) and compared with `Marshal.OffsetOf`.
- **Planned the cheap fix (patch `ClassLayout` 8 -> 4 in the Windows assembly), killed it by reading the source:**
  `Packsize.Test()` in `InitEx` compares against a number the compiler baked in per platform, so a patched layout
  fails init. Saved a day of byte-poking; cost: reading `Packsize.cs`, which I should have done first.
- **The game's own Steamworks.NET is not the release build**: version 1.0.0.0, `SteamworksNETVersion` 20.2.0, a Godot
  plugin class inside it, `IntPtr` where the release has a UTF-8 handle. "Same version" in the docs meant "same SDK",
  not "same assembly". A metadata diff (System.Reflection.Metadata, 200 lines) answered it in minutes where reading
  would not have; dnfile/dncil were fine for IL strings but not for signatures.
- **Re-marshalling a struct to compare bytes is a trap**: padding is not carried (zeroed), `bool` becomes 0/1,
  `ByValTStr` rewrites bytes after the NUL, `Marshal.SizeOf` refuses enums and arrays. Four rounds of test fixes
  (a nested `SteamUGCDetails_t` failed on three bytes of padding). The comparison now masks padding and normalises
  bools and skips string fields, and says so.
- **Gradle on this box**: needs `JAVA_HOME` = JDK 17 (the default is 25, which lacks a compiler capability for the
  toolchain), `ANDROID_HOME`, `GITHUB_ACTIONS=false` and the MaliBridge submodule initialised, before even
  `:app:testDebugUnitTest --tests ...DirectComposeTest` runs (80 s once it does).
- **zsh noclobber again**: `>` into an existing results file silently kept the old file, so a rerun looked like the
  same failure. `>|`.
- **Not verifiable here**: the Windows depot's own Steamworks.NET.dll (no Windows depot on this machine, and the owner's
  login is not mine to use). The conclusion rests on the build rule and a lab file dump; both are named as such.

## Integration squad (direct/engine: packing merge, Steamworks.NET asset, Mono answer)

- **`gh` defaults to the upstream repo here**: `gh run view <id>` answered 404 because the default repo is
  Droid-Deck/DroidDeck; the fork's runs need `-R familiar-of-cedar/lanner` on every call.
- **The Linux Steamworks.NET is an x86-64 IL image** (PE machine 0x8664, ILONLY), not AnyCPU, so the composer relabels it
  like every other game assembly and the composed file's sha256 is not the release's. A naive "composed file equals the
  pinned hash" check would always refuse; `DirectManaged.verify` recomputes what the composer does (found by running
  the real file through a PE parse before writing the check, not by reading docs).
- **A packing-branch check broke the bring-up flow**: `DirectLaunchActivity` refused when the assembly bound `steam_api` and
  the native folder had no `libsteam_api.so`, even with `direct_allow_no_steam`, i.e. exactly lab request #21's first run.
  Now skipped when there is no Steam library at all.
- **`kit-linux-x64-mono` in D1's output folder is empty** (a half-run build); the working desktop Mono kit is
  `kit-linux-x64-mono-preview7`. Cost one failed boot ("Failed to load hostfxr").
- **Merging `direct/input` conflicts everywhere an experiment is added**: five places per experiment (constant, switch
  list, order list, test map, the guest's EXPERIMENTS tuple). Every squad that adds one will conflict with the next.
- **Gradle merged-assets path** is `intermediates/assets/<variant>/merge<Variant>Assets/`, not `merged_assets` (the CI
  assertion was wrong on the first draft; checked against a local build).
- **A new taskAffinity broke the signed variants' rename list** (CI "Build APK" 46368518156 / 46368520720, test_sign_apk_renames):
  the Direct activities use `taskAffinity="${applicationId}.direct"`, which `tools/release/sign-apk.sh` must rename per
  variant (`$P.direct=$pkg.direct`) or all variants would share one task. The guard test did its job; only the manifest
  author has to remember it. Class names (`.direct.DirectLaunchActivity`) are expanded by the build and renaming only
  touches exact string-pool matches, so activity resolution is unaffected.
- **Misleading CI log lines**: "near moved a pixel by 2 steps, more than 0" and "expected stock-a draws < same draws
  (10 vs 6)" are `##[error]` annotations printed by the batchtest comparator's own negative self-test (the group-1 run
  ended OK); the 502/504 "Download failed" retries are from a FEX download in a parallel test group (interleaved output)
  and did not fail it. The only real failure was the single sign-apk test, which is why `group-0.list failed` was printed.
  Locally, test_zram_preload and test_login1 also fail on this desktop (no zram/NetworkManager bus); they passed in CI.

## 2026-11-30, Lanner Direct mono-init (`direct/mono-init`), the `ENCHANTMENT.SHARP` start-up failure

- **The task's premise "the earlier desktop Mono boot stops at Steam init, so `ModelDb.Init` is out of reach" was right,
  but the logs suggested otherwise**: `Registered 27 migrations` and `Loading locale` appear after the Steam failure in
  every boot log, which reads like start-up continuing. They are the error dialog's own `TryErrorInit`. Only the
  decompiled `GameStartupWrapper` settled it.
- **A decompiler does install, with two tricks**: `dotnet tool install ilspycmd` (latest) fails on the 9.0 SDK ("The
  settings file in the tool's NuGet package is invalid: Format version is higher than supported"); `--version
  9.1.0.7988` installs, then wants a .NET 8 runtime; `DOTNET_ROLL_FORWARD=Major` runs it on 9. Output kept under
  `output/direct/mono-init/src`, never in the repository.
- **`dotnet/runtime`'s `build.sh` dies silently on Ubuntu 26.04**: `comm: input is not in sorted order`, exit 1, three
  lines of log. `LC_ALL=C` fixes it. After that Mono 9.0.23 for linux-x64 (`-s mono.runtime+mono.corelib`) builds in two
  minutes, so "Microsoft publishes no desktop Mono after preview.7" is not a reason to test only on preview.7.
- **noclobber bit a background job**: `> ../mono-build.log` on an existing file failed, the build never started, and the
  old log's "exit=1" looked like a second failure. Use `>|` or a new name.
- **Outside the engine Mono cannot finish what CoreCLR finishes**: `ModelDb.Init` in a plain console harness completes on
  CoreCLR, but on Mono (once past the bug) it segfaults in `RelicModel..cctor` -> `new StringName` -> a null GodotSharp
  function pointer, because Mono's JIT runs `beforefieldinit` static constructors when it compiles a method that mentions
  them. The same eagerness that is the bug also blocks the obvious test of the fix. Cost: the in-engine probe
  (`run_engine_probe.sh`), which turned out to be the better test anyway.
- **CoreCLR does not run startup hooks on Direct's hosting path** (`coreclr_create_delegate`, no `Main`), Mono does (at
  the end of runtime start). Good for the fix (nothing to do on CoreCLR), bad for symmetry: there is no in-engine
  CoreCLR probe, so the multiplayer id hash could not be compared by run.
- **`InvariantGlobalization` in my harness's csproj changed the game's lists**: `AllRelics`/`AllPotions` are ordered by
  id with the culture comparer, and `_` sorts differently under ICU and ordinal. It showed up as an "ORDER" difference
  between the engine run and the harness and cost a detour; it is also a real hazard for a phone without ICU (noted in
  mono-init-1.md section 5).
- **First versions of the IL analysis were wrong in both directions**: treating every `ModelDb` call as a read flagged
  all orbs (their base class only calls `ModelDb.GetId<T>()`) and reported a dependency circle; following instance
  constructors flagged all 1867 types. The in-engine sweep (run every static constructor early, see which throw) is what
  showed the final rule is exact for this version: 13 of 13.
- **`build_kit.sh linux-x64` with the preview.7 pin no longer restores**: `NU1102: Unable to find package
  Microsoft.AspNetCore.App.Runtime.linux-x64 with version (= 9.0.0-preview.7.24405.7)` (nearest is 24406.2). I assembled
  the local Mono kits by hand from D1's `kit-linux-x64-mono-preview7` and from the CoreCLR kit plus the Mono I built.
  Not fixed here (CI only builds the CoreCLR desktop kit).
- **zsh**: `rm -f x-*.txt` aborts the whole command line when nothing matches; `grep` over the lab's logcat for one
  string returned megabytes (three copies of the same log); `$?` after a pipe is the last command's.
- **My own CI assertion failed the engine job once** (run 46403077610, second attempt): `tar -tf kit.tar | grep -q NAME`
  under `set -o pipefail`: grep leaves at the first match, tar dies on the closed pipe ("tar: stdout: write error", exit
  2). The neighbouring `! tar -tf ... | grep -i steam` never hits it because it never matches. List to a file first.
  The first attempt of the same run had failed earlier on a Maven Central 429 in the aar step (re-run with `--failed`).

## Save-time squad (direct/save-time: Direct's local file time, issue #14)

- **The bug was in stock Godot, not in Direct's patches**: `FileAccessUnix::_get_modified_time` returns max(mtime, ctime) under
  `ANDROID_ENABLED` (GH-101007 workaround). Found by cloning the 4.5.1 tag (`--depth 1`, 30 s) and grepping `modified_time`; the
  earlier squads had only the Direct patch set and the logs, so the "where does the engine get that time" question looked
  open for a whole lab. Lesson: when a stock engine behaves differently on a platform, read the stock source for `#ifdef <PLATFORM>_ENABLED` first.
- **No .NET tools on this box**: `dotnet`, `monodis`, `ilspycmd` are all absent. dnfile + dncil in a venv (`pip install dnfile dncil`) read the game's IL
  well enough for call-level answers. Gotchas: `dnPE.net.user_strings.get(rid)` (not `get_us`); `TypeDef.MethodList` can be empty so
  method-to-type needs a forward fill; the "il" copy under output/direct/aot had no "Cloud vs local" strings, the one under
  output/direct/engine/proof/dotnet-coreclr did (different build of the game); string interpolation shows up as `DefaultInterpolatedStringHandler.AppendLiteral` pieces, so grep for a fragment, not the full log line.
- **`pip download` in the wrong directory** dropped two .whl files into a sibling worktree (removed at once). Use `python3 -m venv` in the scratchpad first.
- **Gradle in a fresh worktree** needs `git submodule update --init external/MaliBridge`, `ANDROID_HOME=~/Android/Sdk`, `JAVA_HOME=…java-17…` and `GITHUB_ACTIONS=false`;
  the `src/direct` activity only compiles with the engine aar, so its code can only be checked by the CI "host" job.
- **A test fake that only overrides `stat` is not enough** for a directory walker: the guard lists the real folder and asks the fake for numbers, so test files must exist on disk too.
- **The restore recipe re-creates the bug's precondition**: `cp -a` / tar restores keep mtime and set ctime to now, which is exactly the state that made stock Android
  report "changed". With the fix it no longer matters; without it every lab restore followed by a Direct start rewrites the save mirror.

## 2026-11-30, squad D3 (direct/steam-followups), the lab-6 findings

- **The lab's probe bug was a real hazard one level up.** I went looking for "the game's own wrong-slot problem" at the interface-version
  level (the bridge maps every fetch that differs: all fine), and only the lab log's four odd `Missing interface adapter for X Y` lines made me
  compare the two `isteamclient.h` files: the client object itself is `SteamClient021` under a library laid out for 023, two slots shorter.
  Nobody had noticed because the bridge's NULL fallback hid it. Reading the vendor's own error text against the vtable order found it in minutes;
  grepping the code for "FindOrCreate" would not have.
- **`IsSteamRunning` was my test suite's barrier.** 146 fire-and-forget round trips "failed" the moment it was cached, because
  `settle_and_read_trace` used it as "a synchronous call after the one-way ones". A cache in the shim broke a test that relied on the call
  always reaching the proxy; the barrier is now `GetHSteamUser`, which is not cached. Worth remembering for any future cache.
- **`wait_exit(pid, 0)` never waits** (a loop of `ms / 10` iterations): my first "trickle" lifecycle test timed out against a proxy that had already
  exited correctly. Test helpers that take a timeout need a zero case that polls once.
- **noclobber again** (`>` onto an existing scratch file failed silently inside a `&&` chain) and **`diff` is not a command here** (a shell function
  that wants a definition file): `command diff`, `>|`.
- **The proxy had no way to notice a dead game while its serving thread was in a library call.** The anchor's own thread is the only reader of the
  socket, so a Steam that stalls in `SteamAPI_Shutdown` also stalls the hang-up. A second thread polling a `dup` of the socket for `POLLRDHUP`
  (no `POLLIN`, so pending requests do not wake it) fixes it; a `dup` also avoids the fd-reuse race of polling the serving thread's own fd.
- **`droiddeckctl guest` refuses timeouts over 600 s** (lab note) and does not reap detached children: both shaped `lanner-steam-run --detach` (the
  front process returns once the proxy listens; the supervisor is the proxy's parent so its pid, the one Steam tracks, is reaped by someone who waits).
- **The suite needs a "has teeth" run for every fix**: I built the old probe and the old proxy source into scratch copies and ran the new tests
  against them (old probe: `FindOrCreateUserInterface x4`; old proxy: 4 failures: trickle, stuck shutdown twice, client object). That is how the
  claim "the test fails without the fix" is backed, not by reading the test.

## 2026-11-30, integration squad (direct/lab7)

- **The engine process is not the process with the container.** The first idea for starting the proxy from the host was "call the guest agent from
  `DirectEngineActivity`". The engine runs in `:direct`, a separate process; `AgentGuest`/`SessionState.running` only exist in the main process.
  The start therefore lives in `DirectLaunchActivity` (main process) and the stop is a watcher there that polls for the `:direct` process, not an
  `onDestroy` hook. Found by reading the manifest before writing code; would have shipped as a `NO_ACTIVE_SESSION` at the first run.
- **The save guard's "nothing to watch" is a silent pass.** `DirectEngineActivity.startSaveGuard` logs a warning and returns when the user folder
  does not exist, which with `abort` and a mistyped `DROIDDECK_DIRECT_USER_DIR=<copy>` means an unguarded run that the lab believes is guarded.
  The host now refuses that combination before launch (`DirectEngine.saveGuardProblem`). Also the host created and scanned `plan.userDir` (the real tree)
  for mods even when `direct_env` pointed the engine at a copy; it now uses the effective folder.
- **No SDK on this box, so host Kotlin cannot be compiled locally**: `./gradlew` stops at "SDK location not found", and the engine workflow's `host`
  job (after a ~1.5 h engine build, with cancel-in-progress per branch) is the first compile. Every host edit has to be right in one push; I reviewed the
  new Kotlin by hand and kept the testable logic free of `org.json` (plain JVM unit tests do not have it) for that reason.
- **Docs-only pushes do not retrigger the engine build** (path filter), which is what lets the run ids go into the docs afterwards; the "head" of the
  engine run is the last code commit, not the docs commit on top.
- **TemporaryFolder.newFolder twice with the same name fails**: a `plan()` helper called three times in one test. One `val` per test.

## Pad with Steam present (direct/pad-steam, test/lab-8-prep; issue #14)

- **The brief's cause was an inference and the census contradicted it in three lines**: no `RunFrame`, no action-data call, and two
  `GetConnectedControllers` where the code asks once a second. Counting what a per-frame loop *should* have produced was worth more
  than reading what was called. The squad before me had the same census and the same decompiled code and still wrote "the game reads
  Steam Input"; the lab note's "INFERRED" was honest, the brief turned it into the premise.
- **input-1 said "with no controller connected the game hands over to Godot's joypad by itself" and was right, and it still did not
  work**, because a gate one level up (`IsGameFocusedWindow`) was closed. input-1 even lists the gate (design rule 7: "the proxy must
  report the overlay closed") and steam-3 answered it with "`GameOverlayActivated_t` cannot arrive". Two correct documents, one wrong
  sentence between them, and no test that delivered that callback.
- **The decompiled game source already existed** (`output/direct/mono-init/src`, from the mono-init squad); the brief pointed at
  `asmdump` and "a locally installed decompiler". Ten minutes went into looking for tools before looking for output.
- **Mono asserts when a startup hook's assembly-load handler needs an engine type**: my first probe had Godot types in the hook class;
  the runtime died in `mono_assembly_invoke_load_hook_internal` (`is_ok (hook_error)`, a TypeLoadException) before the game loaded.
  The hook class must name only BCL types and reach the engine by reflection (the mono-init probe did, without saying why).
- **`NativeLibrary.SetDllImportResolver` can be set once per assembly**, so the game's own `SteamInitializer.Initialize` cannot be
  called a second time after its failed first try; the probe calls `InitializeInternal` and starts the callback loop itself.
- **`bwrap` does not pass a signal on and `timeout` makes its own process group**: `kill -KILL $pid` on the sandbox left three headless
  engines running until their 90 s timeout, and the proxy never saw the disconnect, so its census was missing. `setsid` + `kill -- -$pid`
  + `timeout --foreground`. My first cleanup trap did `kill -KILL 0` when the pid variable was empty and killed its own pipeline.
- **The test double answers every call with hash-derived noise**, fine for round trips, useless for running a real caller: the game
  got a random number of controllers and random button states. Added `LANNER_MOCK_ANSWERS=Function=number` rather than a second double.
- **A sibling squad's engine was running on the box** (`engine-mem/work`): `pgrep godot` lists it too. Kill by checking
  `/proc/<pid>/cmdline` for your own folder, never by name.
- **Host Kotlin does compile locally**, including `src/direct`, once the box has the SDK: `ANDROID_HOME=~/Android/Sdk
  JAVA_HOME=/usr/lib/jvm/java-17-openjdk-amd64 GITHUB_ACTIONS=false ./gradlew :app:compileDebugKotlin -PndkVersion=28.1.13356709
  -PdirectEngineAar=<output>/direct/engine/out/aar/godot-lib.template_release.aar -PdirectKitDir=<output>/direct/engine/out/kit-android-arm64-mono
  -PdirectSteamworksNetDir=<fetch-steamworks-net.sh folder>` after `git submodule update --init external/MaliBridge`. The earlier
  entries say it cannot be done; without `-PndkVersion` the error is the unrelated "compileSdkVersion is not specified".
- **`input_same_frame.py` is not on `direct/lab7`**, although interfaces.md marks I1 "done when D4's branch is merged" and the host sets
  the variable: `apply_patches.sh` applies it "when present" and says nothing when it is absent. A patch a host switch depends on
  should fail the build when missing.
- **The Direct bench cannot use `droiddeckctl latency`** and `droiddeckctl` on `test/lab-7` is older than on `direct/lab7`, so the bench
  script calls the agent provider itself instead of growing a subcommand on two branches.

## Direct D3 leftovers (steam-4, branch direct/steam-leftovers)

- **A fix that is consistent with its own check can still be wrong about the world.** Steam-3 fixed the client object by handing the game "the library's own `SteamClient()`" and its
  check agreed, because the check read the version from the header and the test double's `SteamClient()` had no vtable. Lab 7's three surviving log lines (Music/UGC, HTMLSurface/AppList,
  Parties/Video) were the whole evidence, and they fit a SteamClient017 layout slot for slot. Reading the real library settled it in minutes: a fake `steamclient.so` that logs
  `CreateInterface` strings (`SteamClient017`, then `SteamClient023`) and a fake client whose slot N returns N, both runnable with no Steam. Should have been the first test written in steam-3.
- **Valve's flat `GetISteam*` functions are thunks** (`jmp *offset(%rax)`): their slot can be read by calling them with a fake object, on any architecture, without disassembling anything.
- **`STEAM_PRIVATE_API` slots are in the vtable but hide in a header that is read line by line**: counting `virtual` lines in `isteamclient.h` happens to be right (the private ones sit on their own lines), but it is luck, now pinned by the real-library check.
- **A test that reaps a daemon itself proves nothing about a parent that does not.** The old `--detach` test made the suite a subreaper and waited for the supervisor, which is exactly what the guest agent does not do. The zombie was
  invisible in CI for two labs. The suite now asserts the leftover instead.
- **The guest agent is a subreaper on purpose** (`tools/linuxfs/preload/subreaper.c`), so any double-forking helper started through `droiddeckctl guest` is adopted by a process that never waits. Its fix is in the agent, not in the helpers.
- **The PiP window is Lanner's own session, not Steam**; the lab logcat line `wm_pause_activity ... auto-pip` and `isAutoPipEnabled=true` say so. It looked like a Steam notification because Big Picture is what it shows.
- **zsh noclobber bit again**: `> file` over an existing result file silently kept the stale one, and a test run appeared to repeat an old failure. Use `>|` for re-run output.
- **`git stash` (bare) was used once** to compare against the base for a test count and popped at once; no loss, but the standing rule is a worktree.

## 2026-11-30, pacing squad (direct/pacing)

- **The box has an Android SDK after all; gradle just does not know where.** The integration squad logged "no SDK on this box, host Kotlin cannot be compiled
  locally". `ANDROID_HOME=$HOME/Android/Sdk` plus `JAVA_HOME=/usr/lib/jvm/java-17-openjdk-amd64` (the default JDK 25 has no `JAVA_COMPILER` toolchain for this
  gradle) runs `:app:testDebugUnitTest`, and with a locally built aar (`tools/direct/engine/build.sh aar`), a folder holding an empty `GodotSharp.dll` and an empty
  `libSystem.Security.Cryptography.Native.Android.jar` as `-PdirectKitDir`, and `fetch-steamworks-net.sh` output, it compiles the `direct` source set too. That caught two
  compile errors (hidden `preferredMin/MaxDisplayRefreshRate`, `setFrameRateBoostOnTouchEnabled` newer than compileSdk) before a 2-hour CI cycle.
- **A static-library member nobody references is not linked**: the JNI function for flushing the frame log sat in its own `.cpp` in `core/config/`; the `.o` was built
  and `nm` on the final `libgodot_android.so` did not have it. The engine links `libcore.a`; only members that resolve an undefined symbol come in. Fixed by putting
  the exports in `direct_pacing.cpp`, which `Engine` references. `check_so.sh` now checks the two exports.
- **Patches that anchor on each other's lines.** `direct_pacing_env.py` anchors on the Swappy interval line that `direct_pacing_target.py` rewrites; run in the other order
  it fails with "expected ... exactly once, found 0". The folder is applied in name order and the names sort the right way; `test_pacing_patch.py` asserts both the order
  and every allowed permutation, so a rename that breaks it fails in 1 s, not after 4 minutes of SCons.
- **`git checkout -- .` in `build.sh` does not remove files a patch added.** A patch that copies new files into the tree must not refuse "already applied" because the
  file exists; it checks its marker in the tracked files it edits instead.
- **zsh word-splitting in a test loop**: `set -- $cfg` does not split (known pitfall, memory note); `${=cfg}`. Cost one run of five wrong results that looked like a product
  failure ("median 6.9 ms"): the engine was running the script's uncapped default because the target never reached it.
- **`pgrep -f` for the engine to signal**: matched nothing, then `pgrep -x godot | head -1` matched the previous run still alive. Use `$!` of the background job.
- **The lab's frame data has a subtlety**: a present time ring read every 0.3 s from `dumpsys SurfaceFlinger --latency` has two time columns that are not the same thing
  (desired and actual present, plus frame-ready); the median "ready to actual present" of 16 to 24 ms is a queue of two to three refreshes, which is why this squad
  records the engine's own present-call times instead and keeps SurfaceFlinger's ring as a cross-check.
- **Reading AOSP source answered more than any experiment would have**: `getVsyncPeriod(uid)` and `DisplayInfo.getRefreshRate()` explain why Swappy saw 16.667 ms on
  a 120 Hz panel; `BaseModeRefreshRateVote`'s comment says outright that `preferredDisplayModeId` does not pin; `RefreshRateSelector` says why an explicit-default vote
  is not touch-boosted. All of it is on `android.googlesource.com` (`?format=TEXT` returns base64) and `curl` works from this box.

## Engine memory squad (direct/engine-mem, off-phone)

- **Lab 7's own cause for the launch time was wrong and cost the brief a priority**: "probably much of it is the texture expansion" came from the last
  log lines being conversions. Counting them per phase (25 to 29 of 220 before the menu) took one pass over the logcat; the 10 s logo phase was
  visible as ten `Project FPS: 60` lines with nothing between them.
- **The godot.log pulls are capped at 262144 bytes**, so they hold only the tail; the logcat's `godot` tag lines are the complete record.
- **`DROIDDECK_NATIVE_LOG_TIME` does nothing on Android** (the patch wraps the stdout logger only); the host sets it and the logs have no prefix.
- **The shared engine work folder** (`output/direct/engine`) belongs to whoever builds last: `build.sh` resets the checkout. A second squad building the
  engine needs its own `DIRECT_WORK` (a local clone of the checkout plus a symlink to the SCons cache works; first link 75 s).
- **`scons` is not on PATH**; it lives in `output/direct/engine/venv/bin/scons` (`DIRECT_SCONS=`). `build.sh` pipes SCons through `tail`, so the
  compile error is cut off unless `DIRECT_TAIL` is large.
- **The proof runner's headless sway segfaults on this box today** ("failed to create display"); `xvfb-run` with lavapipe works for the same runs.
- **`timeout -s KILL` on `xvfb-run` kills the wrapper, not the engine**: three engines kept running at the game's Steam dialog until killed by pid.
- **A sleep in a test is cut short by the watchdog's signal** (`usleep` returns early): the dump test failed until its waits looped on the clock.
- **Mesa's llvmpipe threads block every signal**, so a dump waited 300 ms for each of 16 of them and was still running when a 5 s stall ended; the
  dump now reads `SigBlk` first. The Mali driver's threads may do the same on the phone.
- **This desktop's lavapipe cannot sample ASTC**, so "ASTC stays compressed on the GPU" cannot be shown here; the desktop test proves the file path, not the memory.
- **Gradle here needs JDK 17 and the SDK path** (`JAVA_HOME=/usr/lib/jvm/java-17-openjdk-amd64 ANDROID_HOME=~/Android/Sdk`, `local.properties`, the
  MaliBridge submodule); with them the Direct unit tests run locally in 90 s, which is worth doing before a push that starts a two-hour build.
- **Godot 4.5.1 has no ASTC 6x6 image format** (4x4 and 8x8 only), which removes the middle option without an engine patch.
- **61 % of the game's textures are lossless WebP**, RGBA8 on every platform: the BC fix covers half of the texture bytes, and "1244 of 3555 converted" in
  the container experiment was this, not a threshold.

## Direct lab 8 integration (branch direct/lab8)

- **A conditional in a build script hid a missing patch for a whole lab.** `apply_patches.sh` had `[ -f "$P/input_same_frame.py" ] && run ...` "until its branch is merged"; the branch was merged only into `direct/integration`, the file never reached `direct/lab7`, nothing failed, and the host set `DROIDDECK_NATIVE_INPUT_FLUSH=process` for an engine that ignored it. Lab 7's engine log had no "input events delivered in their own frame" line and nobody was asked to look for one. Now the line is unconditional and the engine job greps the patch's marker in the built tree and its strings in the library, like the save-time patch. General rule worth keeping: a patch that is "applied when present" needs the same assertion as one that is always applied, or it is not applied.
- **zsh and `--include=*.cpp`.** An unquoted glob in a `grep --include` aborted the whole command ("no matches found") and looked like a grep miss. Quote it.
- **noclobber ate a gradle log redirect twice** (`>` onto an existing file: "file exists", the command never ran). `>|` or a new name, every time.
- **Merging four squads' tests files is a text problem, not a logic problem, when the squads append.** test_main.cpp conflicted only because both added a block after the same function; the one trap was the shared tail (`reset_proxy_env(); }`) that git had placed after the second block. Reading the three marker lines and the shared tail took longer than the merge.
- **The pacing squad's APK run (46462793029) failed on `toomanyrequests` from `public.ecr.aws`** (Debian image for the component preloads, five attempts), not on code; their doc's section 11 was a placeholder and section 8 pointed at a table that did not exist. Both written in `pacing-1.md` now. Docker Hub and ECR rate limits are the commonest reason an otherwise green branch has no APK: re-run `--failed` after a few minutes.
- **A stall watchdog that cannot tell a pause from a hang will produce false dumps.** The activity was never logged on pause/resume; `onPause`/`onResume` now log a line so `stall.txt` can be read against it. A watchdog fed from the engine's frame counter alone cannot know; the cheap fix is to log the lifecycle next to it, the better one (not done) is a pause hook in the engine patch.

## 2026-11-30, phrog-parasite squad (fix/phrog-parasite)

- **The game binary is its own Godot with the Spine extension, so the reference runtime needs no Steam**: a copy of `SlayTheSpire2` in a scratch
  directory with a project of my own (`--path`), `LD_LIBRARY_PATH` at the game folder and `load_resource_pack(<pck>)` gives the real spine-godot
  classes and the game's `.tres`. Run next to its own `.pck` instead and it boots the game (and the Steam init) whatever `--path` says; I did that
  once by mistake, it logged "Steam is running" and hung until I killed that pid. Keep the binary copy elsewhere.
- **Release-build GDScript errors are silent**: a wrong method name (`get_skeleton` on a data resource) ended the script with no message, an empty
  output file and exit 0. Probing `get_method_list()` first saved the guess work.
- **`direct_texpack.read_directory` offsets are relative to the file base** (112 here): my extracted files were shifted by 112 bytes until I added it.
- **The devloop build needs `scons` from `output/spine/venv/bin`** and stays silent when it is missing (the script greps scons output and `|| true`s it,
  then fails at `test -x`); a first run died unnoticed because a `( ... &)` subshell is killed when the tool call returns.
- **The stand-in's "pose starts from setup" was half done**: bones, colours and constraints were reset, slot attachments, deform and draw order were
  not; nobody noticed because the bench fights use skeletons whose animations all key what they touch. A comparison against the game's own runtime over
  every ordered animation pair (one script each side, one diff) found 2858 differences in 102 skeletons in minutes; it should be the standard check
  for any change to `AnimationState`.
- **The first guess (an unposed bone or a constraint target at the origin) was close but not the mechanism**: the bones were at setup, true, but the
  cause was a leaked attachment, not the bones. Reading the animation list of the skeleton (an attachment key with no matching hide key) found it.


## render-check squad (tools/render-check)

- The stand-in's API is not the real Spine API: no `SpineSlot.get_attachment()` object, no `set_attachment(obj)`, `SpineBone` has no
  `get_data().get_bone_name()`, `SpineSlotData` has no blend accessor. A script written for the game's runtime runs on ours with
  runtime errors that print and return null, not a failure. The harness hides it behind `has_method` helpers; a one-line "same
  surface as the game's bindings" test would have found it. The game's own surface is only the `SpineMethods` lists in
  `MegaCrit.Sts2.Core.Bindings.MegaSpine`, which makes a surface check cheap.
- The reference runtime aborts the whole process on input it dislikes: `SpineSkeleton.set_to_setup_pose()` before the first
  `update_skeleton()` ("Index 4294967295 out of bounds"), a bezier curve with too few handles in a skeleton file (segfault in the
  extension), and `get_bounds()` on nothing returns FLT_MAX / -inf. Godot's stdout is buffered and lost on a crash: trace with
  `printerr`, and use absolute paths in `RC_*` variables (a relative `FileAccess` path silently reads nothing).
- spine-godot loads skeleton JSON only from `*.spine-json` and binary from `*.skel`; the stand-in's JSON loader has no transform,
  path or physics constraints and no 4.2 constraint timelines. Synthetic rigs therefore needed a binary writer
  (`synth/skelbin.py`, about 350 lines, checked by the reference reading it).
- The header bounds of a skeleton (`res.get_x()...`) do not contain what the stray Phrog worm draws (it lies above them); a frame
  fitted to them cuts it off. The view must come from the union of the reference's runtime bounds.
- Lavapipe processes hang at exit when a dozen run at once (the work is done and written, the process never leaves): a sentinel
  file plus a kill after a few seconds took a full sweep from 14 minutes to 40 seconds. `pkill -f` and `pgrep -f` patterns appear in
  their own command lines; use `[x]` brackets or pids.
- Animation names contain `/` (`tracks/writhe`, `_ignore/buff1`): they cannot be file names and are overlays for track 1, not
  animations for track 0. 372 renders went missing silently until the sweep counted them.
- `rm -rf dir/*` and `scons` were not in the tool shell's allowlist / PATH; a venv under `output/render-check/venv` holds scons,
  numpy, pillow and opencv.
- Reading the 14-minute first full sweep as a hang took too long because the progress was invisible; `sweep.py` now reruns what a
  crashed chunk dropped and prints how many.


## spine-standin-2 squad (`fix/spine-standin-2`)

- The stand-in's constraint code had been fitted number by number to a handful of game skeletons (a "chord table" for paths, a
  point-tip then an angle-offset model for physics, three `DROIDDECK_NATIVE_SPINE_*` knobs for no-scale). Every fit was
  right for the skeleton it was fitted on and wrong elsewhere, and the knobs made the right answer depend on the environment.
  Reading the official 4.2 maths once and writing it down in our own structure took less time than any one fit and cleared
  most findings at once; the lesson is to check the update order and the published algorithm before fitting a model.
- `skelbin.py` writes `order` 0 for every constraint unless the rig sets it. The reference runtime then updates only the first
  constraint it finds for each order value, silently. A synthetic rig with two constraints must give distinct `order`s.
- Synthetic attachments whose key differs from their region name (`"w"` holding region `bar`) make the harness's per-slot
  isolation fail on our side (`set_attachment_name` looks up by key) and look like a stand-in bug (two SLOTB findings that sat in
  the accepted list). Keep key and name equal in rigs.
- `cp` is aliased to `-i`: a `cp a b` in the middle of a command chain waited for an answer and the whole chain stalled for two
  minutes. Use `command cp -f`. A `pkill -f` whose pattern is in the command line is refused by the tool permission layer.
- The numbers in the harness's `bounds` are in a y-down space the reference runtime computes in (skeleton scale y -1). A few of its
  formulas (rebuilding an applied transform) mix y-down and y-up matrices; matching them needs the same y-down values, not a
  mathematically cleaner version. The frog_knight hanky bones were the reduction.
- Two hypotheses were wrong before the data corrected them: that the clipping difference was a polygon problem (it was a clip slot
  that names itself as end slot) and that the transition differences were "keys leaking" (the reference keeps stale values and our
  per-frame reset hides them; turning the reset off made everything worse, so the right fix is a full animation-state port).
- Builds: `scons` is not on PATH (the render-check venv has it) and the devloop's `build.sh` hides scons errors behind a grep, so a
  missing scons looks like a 0.2 second successful build with an old binary.
