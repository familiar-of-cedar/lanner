# Lanner Direct dev loop 2: where the time goes, and what was cut

Branch `devloop/fast-iteration` (from `direct/lab8` 0deab109e). Status: **Part A (off-phone) done and measured; Part B
(on the phone) planned in section 8, not started** because lab run 8 holds the phone. Every number says where it came
from. MEASURED = timestamps in CI job data, lab transcripts or a run on this desktop; ESTIMATE = arithmetic on measured
parts, not yet run.

## 1. The table

Times are wall clock. "Today" is 2026-11-30 before this branch.

| stage | time today | time after | basis |
|---|---|---|---|
| **Fix to phone, lab 7 / lab 8** (first finding to APK installed) | 221 min / 274 min, of which CI chain 54 / 78 min | CI chain 15 min; local build under 1 min | MEASURED today (commit, CI and install timestamps); after: rows below |
| CI: engine change, push to engine artifact | 17 to 27 min (Android job 11 to 19 min; engine step 909 s, 941 s: a cold compile on every new branch) | 4.0 min for a one-file change (engine step 44 s, run 46500774966); 12.6 min with no cache anywhere (run 46491530087) | MEASURED |
| CI: host, docs or Steam change, push to "engine ready" | 17 to 24 min (engine workflow reran; 31 s compile when the branch's own cache hit, but the aar, kit and host job still ran: 11 min wall) | 0.4 min (plan job finds the artifact, no engine job; run 46496896546) | MEASURED |
| CI: engine workflow, whole run, host-only change | 11 to 24 min | 7.0 min (run 46496896546) | MEASURED |
| CI: push to installable Direct APK, engine change | engine run 27 min, then a person dispatches Build APK with the run id, 23 min: 50 min plus the person (labs 7, 8: 54 and 78 min with one failed run each) | 14.9 min, one push, no dispatch, no run id (runs 46500774966 + 46500775108); 24.8 min with no cache anywhere | MEASURED |
| CI: push to installable Direct APK, host-only change | 23 min Build APK, dispatched by hand with a run id | 15.0 min, one push (run 46496897044) | MEASURED |
| CI: runs lost to infrastructure this week | 10 of 88 Direct/APK runs needed a second attempt (registry rate limit, Maven 429, apt, an order-dependent test); lab 8 lost 28 min to one | retries with backoff in the engine workflow, three registries for the Debian image | MEASURED today; after: not yet observed over a week |
| Local: engine, cold (clone, 6 jobs) | not part of the loop | 244 s and 236 s, peak memory 2.9 GB (load 5) | MEASURED |
| Local: one-line change in one engine patch, to signed APK | 50 min (CI) | 32 s: engine 7 s (object from the SCons cache; 14.6 s when it compiles and links), aar 10 s, kit 2 s, host 3 s, APK 9 s; peak 2.4 GB | MEASURED, load 4 |
| Local: one Kotlin file, to signed APK | 23 min (CI) | 12 s with the Gradle daemon warm; 42 to 57 s when it has to start, which is the usual case now that daemons stop after 2 idle minutes; peak 5.1 GB | MEASURED, load 4 to 6 |
| Local: nothing changed | n/a | 11 s | MEASURED |
| Off-phone checks before a lab | spread over three workflows and several scripts; no single command | `tools/direct/preflight.sh`: 18 checks, 173 s one at a time, 71 s with `--jobs 4` | MEASURED, load 13 and 8 |
| Phone: preflight | 38 s (lab 7) to 10 min (lab 8, owner's game was running) | unchanged; the checks that need no phone moved to the desktop preflight | MEASURED today |
| Phone: verified save backup | 4 s on the phone + 8 to 18 s pull and verify | unchanged (safety step) | MEASURED |
| Phone: install | 10 to 15 s, then a session start because the app restarted | unchanged for host changes; engine-only: push 72 MB to `files/direct-lab/` instead (lab-sideload build), no session restart | MEASURED today; after: ESTIMATE, Part B |
| Phone: container session start | 37 to 45 s, 9 times in lab 7 (6 min) | once per lab run: about 40 s | MEASURED today; after: ESTIMATE, Part B |
| Phone: Direct launch to menu | 17.0 to 18.6 s, of which intro logo 8.0 s, pre-first-frame 2.6 to 4.3 s, menu load 3.5 to 4.0 s (lab 8 timeline lines) | 9 to 11 s if the logo can be skipped | MEASURED today; after: ESTIMATE, Part B |
| Phone: menu to fight | 14.3 to 14.9 s | unchanged until measured | MEASURED today |
| Phone: one scripted fight | 47 s, of which 36 s fixed waits (lab 7); 52 s in lab 4 | owned by `bench/batched-driver` (event-driven waits) | MEASURED today |
| Phone: after-fight work (log pulls, manifests, teardown) | 31 s per fight; a fight cycle is 110 s, 43 % of it the fight | about 8 s (logs streamed, one on-device hash command) | MEASURED today; after: ESTIMATE, Part B |
| Phone: log pull through `droiddeckctl native` | 1.6 to 3.2 s per file, 6 calls per fight, about 10 s | continuous `adb logcat` plus one pull at the end of an arm | MEASURED today; after: ESTIMATE, Part B |
| Phone: real save tree manifest (283 to 328 files) | 10 to 14 s each, 28 times in lab 7 (4.9 min) | about 1 s each (one `find -exec sha256sum` on the phone), same number of comparisons | MEASURED today; after: ESTIMATE, Part B |
| Phone: cool-down between arms | lab 4: 62 min of 245; lab 7: 29.7 min of 103 (39.3 to 35.8 C in 8.4 min) | to be measured: session stopped and screen off, desktop work in parallel, cool arms first | MEASURED today; after: unknown until Part B |
| Phone: runner gaps with the phone held and no command running | 73 min over labs 4 to 8 | a queue of prepared phone tasks (section 7) | MEASURED today |
| Phone: CI wait inside a lab run | 36 min (lab 5) | 0: a fix is built locally in under a minute and CI runs behind it | MEASURED today |

## 2. Findings that change the picture

1. **The engine build was never two hours.** That is the job's timeout. Recent engine runs took 17 to 27 minutes
   (`gh run view --json jobs`, 40 runs).
2. **Every squad branch compiled the engine cold.** `actions/cache` is per branch; the log of lab 8's engine run says
   `Cache not found for input keys: direct-scons-android-arm64-76b0…, direct-scons-android-arm64-`. Five branches
   each hold a 40 MB cache nobody else can read. The repository's cache store is at its 10 GB limit.
3. **The costly part of the CI chain was the serial hand-off**, not the compile: engine run, then a person notices,
   dispatches Build APK with a run id, then 23 minutes. Labs 7 and 8 paid 54 and 78 minutes for it.
4. **A local build is 50 to 100 times faster than CI** on this desktop (table), and nobody could make a local APK:
   Gradle refuses to package without the prepared runtime components, which need docker and a dozen downloads.
5. **On the phone the measured fight is the minority of the time.** Lab 7: 8.7 minutes of fight windows in 103
   minutes. Cool-down (29.7), runner gaps (23.9), bring-up of the driver (18.7), session starts (6), manifests (4.9)
   and refused launches (4.6) are the rest. Lab 4: 62 minutes of cool-down, 73 of harness overhead.
6. **This desktop cannot take careless local builds.** `/tmp` is RAM; see section 6.

## 3. CI: what changed

Files: `.github/workflows/direct-engine-build.yml`, `.github/workflows/build.yml`, `tools/ci/direct-engine.sh`,
`tools/direct/engine/engine_key.sh`, `tools/components/recipes/debian-image.sh`.

- **Engine key.** `tools/direct/engine/engine_key.sh` hashes everything that goes into the engine artifact: the
  build scripts, `tools/direct/engine/{patches,src,pacing,kit}`, `tools/native-engine/{modules,patches}` and the
  pre-init sources (tests excluded). The artifact is named `direct-engine-android-arm64-<key>` and carries
  `ENGINE_KEY` in its `SHA256SUMS`. Not in the key: the .NET SDK's newest 9.0.x runtime pack (`kit.json` records it).
- **No rebuild for an engine that exists.** A `plan` job (12 s) looks the artifact up by name across all branches of
  this repository (runs of forks are ignored). Found: the Android job is skipped and the host job starts at once
  with that artifact. The desktop job reuses `direct-engine-linux-x86_64-<key>` the same way and still runs its tests.
- **SCons cache across branches.** The cache is an artifact (`direct-scons-cache-<target>`, 7 days), taken from the
  last engine run on this branch, else on any branch. Only entries the build read or wrote are packed, so it does
  not grow without bound.
- **Build APK finds the engine itself.** On `direct/**` and `devloop/**` it runs on push and takes the engine for the
  tree's key, waiting up to 45 minutes for a running engine build. `direct_engine_run` still accepts a run id, `none`
  or `auto`. Pack publishing to the fork's releases stays off for these branches, as it was for dispatched builds.
- **Jobs do not wait needlessly.** The host job depends on the engine artifact, not on the Android job having run.
- **Flakes.** `tools/ci/direct-engine.sh retry N` (15 s, 30 s, 60 s) wraps pip, sdkmanager, the clone-and-build, NuGet
  and the Steamworks.NET fetch; curl downloads retry; apt goes through `tools/ci/install-ubuntu-packages.sh` (mirror
  fallback); the Debian image is pulled from ECR Public, then `mirror.gcr.io`, then Docker Hub. The host job uses the
  Gradle cache action and one daemon.

Evidence runs on this branch:

| run | change | result |
|---|---|---|
| engine 46491530087, APK 46491530325 (f48b07311) | the CI change itself: a new key, no cache anywhere | engine artifact after 12.6 min (compile 591 s), APK built 24.8 min after the push with no dispatch; the APK run was then cancelled by the next push during its off-phone rig |
| engine 46496896546, APK 46496897044 (642d2f58d) | host and tools only (same key) | plan: "already built by run 46491530087"; Android job skipped; desktop engine reused; engine run 7.0 min; APK built 15.0 min after the push |
| engine 46500774966, APK 46500775108 (482fb6bdf) | one line in one engine source | section 3a |

### 3a. One-file engine change in CI

Commit 482fb6bdf changed one string in `tools/direct/engine/src/direct_diag.cpp` (a proof commit, reverted by the
next one). Engine run 46500774966, APK run 46500775108:

| step | before (lab 8, run 46469182396) | run 3 |
|---|---|---|
| SCons cache | `Cache not found` | `SCons cache of run 46491530087: 1685 entries, 251 MB` |
| engine compile and link | 909 s | 44 s step, 21.75 s inside SCons |
| Android job | 17.8 min | 3.7 min (tools 46 s, aar 75 s, kit 26 s are the rest) |
| desktop engine compile | 880 s | 67 s |
| engine artifact after the push | 18 min | 4.0 min |
| Direct APK after the push | 50 min with a hand dispatch | 14.9 min, no dispatch |
| cache packed for the next run | 40 MB | 41 MB, `1684 of 1686 entries used` |

The desktop job of this run failed, correctly: the changed string was `direct: timeline:`, which `diag_test`
checks. The revert returns to key `e769ef99da9d0743`, whose artifact exists, so it costs no engine build.
The cache restore was from a run on the same branch; the lookup is not filtered by branch (it prefers the same
branch and falls back to the newest of any), but a restore from another branch has not been observed yet.

## 4. The local fast path

```
tools/direct/dev.sh                # engine (incremental), aar, kit, host, signed APK
tools/direct/dev.sh desktop        # the desktop engine the preflight needs (236 s cold)
tools/direct/dev.sh --lab-sideload # lab flavour, see 4b
tools/direct/dev.sh env            # exports for the other scripts (JDK 17, SDK, scons, dotnet)
```

Output in `~/.cache/lanner-direct/out/apk/`: `lanner-direct-local.apk`, `libgodot_android.so`, `godot.syms` (checked
against the library's build id), `kit.json`, `Lanner.Direct.PreInit.dll`, `steam/libsteam_api.so` (the bionic shim),
`graft-report.json`, `BUILD.txt` (commit, dirty flag, engine key, donor, stage times, peak memory) and `SHA256SUMS`.

How the APK is made (`tools/direct/graft_apk.py`): the newest green Build APK artifact on a commit this checkout
descends from is the donor. Its dex files, manifest, resources, engine library and tree-built assets (the kit zip,
session scripts) are replaced by what this checkout builds; everything else (linuxfs, preloads, audio, drivers) is the
donor's bytes. The app's own C++ libraries are the donor's unless `app/src/main/cpp` or MaliBridge changed. The
report lists each changed entry; for an unchanged tree that is `classes2.dex classes3.dex libgodot_android.so
kit.zip AndroidManifest.xml resources.arsc` (the build label lives in the first three; the engine is not
bit-reproducible). Changes a graft cannot carry (component recipes, preload sources) are printed as
`NOT IN THIS APK` and need CI.

**Signing.** Lab builds are signed by CI with `keystore/testkey.p12`, the public AOSP test key, committed in the
repository with the password `android`; its certificate is SHA-256 `a40da80a…f5dc`, the signer installed on the lab
phone. `dev.sh` signs the same way (v1+v2+v3) and checks the digest, so `adb install -r` works in place. Anyone can
sign an update for an app signed with this key; that is the security squad's subject and nothing here changes it.

The proxy and `lanner-steam-run` are glibc arm64 binaries and are not built locally (no cross compiler here); take
them from the Direct Steam workflow (1.5 min).

### 4a. What needs no APK today

`DirectLaunchActivity` and `DirectEngineActivity` already read these from the app's files folder: the kit
(`files/direct/kit/`, unpacked once per installed build, including `libmonosgen-2.0.so` and
`Lanner.Direct.PreInit.dll`), the Steam shim (`files/direct/native/<appid>/libsteam_api.so`), managed replacements
(`files/direct/managed/<appid>/`), the proxy. So a **pre-init or shim change needs only a file push**, not an APK.
Only `libgodot_android.so` (loaded by Godot's `System.loadLibrary` from the APK) and host Kotlin need an install.

### 4b. Engine library from the files folder: evaluation

Implemented as a build option that CI cannot produce: `-PdirectLabSideload=true` (Gradle throws when
`GITHUB_ACTIONS=true`; the engine workflow's host job asserts `DIRECT_LAB_SIDELOAD = false` and that the property is
refused). Such an APK has version name `0.7.1-labsideload` and, before Godot loads the APK's library, loads
`files/direct-lab/libgodot_android.so` when that file exists, logging `LAB SIDELOAD` with path and size.

- Worth it for engine-only iteration: no install, so no app restart, no new container session (40 s), no kit unpack.
- **Not proven on a device.** With two copies of one library in a process, which copy answers the JNI calls depends
  on load order (first loaded wins in ART's lookup) and on whether bionic treats the second `dlopen` as the same
  library. First Part B task; until then treat it as unverified.
- Security, plainly: this loads native code from a directory the app can write. Anything that can write the app's
  files gets code execution in the app, outside the container, persistently: the remote-control channel
  (`droiddeckctl --push-file`), archive extraction bugs, and the guest container itself, whose root file system
  lives under `files/`. A normal install must never have it, hence the compile-time switch and the CI refusal.
- The same exposure **already exists** for the Mono runtime, the kit and the shim (4a): they are loaded from
  `files/direct/` in every Direct build today. The host checks the pinned Steamworks.NET by sha256 but not the kit's
  native libraries after unpacking, nor the shim. For the security squad: verify those against hashes baked into the
  APK before `System.load`, or keep them outside what the guest can write.

## 5. Preflight

`tools/direct/preflight.sh` (`--list`, `--only a,b`, `--skip`, `--jobs N`, `--build`, `--host`, `--keep`). One
`PASS/FAIL/SKIP name seconds` line per check; exit 1 on any FAIL. Work and logs go to
`$DIRECT_WORK/preflight/` on disk. Engine checks skip below 4 GB free memory. It reads the installed game
(`~/.local/share/Steam/steamapps/common/Slay the Spire 2`) through symlinks inside the existing sandbox
(`bwrap --unshare-net`, scratch HOME); it never starts Steam and draws only into a headless compositor.

Measured on this branch's own desktop engine, one check at a time, load 13: 18 passed, 0 failed, 3 skipped, 173 s.

| check | s | what it exercises | phone bug it can catch | cannot catch |
|---|---|---|---|---|
| save-time | 0.5 | Godot's Android file-time function, stock against patched | lab 6: every cloud save copied over the local one | the phone's file system, whether the shipped library has the patch (android-so does) |
| pacing-math | 4.2 | pacing arithmetic, limiter simulation, frame log | arithmetic behind lab 7's uneven frame pattern | panel, SurfaceFlinger, Swappy, thermal |
| pacing-patch | 1.2 | patch anchors on pristine 4.5.1 | a patch that silently stops applying | behaviour of the applied patch |
| stall-watchdog | 4.1 | `direct_diag.cpp` alone | broken diagnostics for a hang like lab 7's Save and Quit | bionic signals, Mali frames, ART |
| texpack | 0.0 | ASTC converter, overlay pack builder | corrupt overlay packs | whether Mali samples them |
| steam | 28.3 | shim, proxy, test double with scripted answers; builds the bionic shim | lab 6 path translation, per-frame round trips, wrong vtable slot (`GetAppID 255`) | a real Steam client, proot sockets |
| steam-managed | 2.9 | Steamworks.NET packing and interface routes | 8 against 4 byte callback packing, missing interface adapters | Android Mono accepting the swapped assembly |
| steam-valve | 0.1 | Valve's real library behind the proxy | lab 7's SteamClient017 against 023 | anything needing a signed-in client |
| agent-reap | 0.8 | guest agent reaps adopted orphans | lab 7's defunct `lanner-steam-run` | the agent inside the real container |
| mono-init | 4.4 | pre-init on CoreCLR and desktop Mono 9.0.23, synthetic and the real `sts2.dll` | lab 6's `ENCHANTMENT.SHARP` start-up crash | Android's Mono binary |
| engine, engine-switches | 0.0 | the desktop binary has every patch's switch | lab 7's engine without `input_same_frame.py` (desktop side); a stale local binary | the Android library |
| textest | 18.5 | forced no-BC path, half size, overlay order, cache folder, stall dump | lab 7's shader cache in the save folder; overlay not mounted | ASTC on Mali, texture memory |
| limiter | 21.0 | host frame target against the game's own limit, four modes | the game's 60 fps cap beating the host's target (labs 5, 7) | display requests, Swappy, real present times |
| game-boot | 45.5 | the real game on the desktop engine to its Steam dialog | anything that stops the game starting at all | past the dialog; bionic, Mali, audio; it runs CoreCLR |
| mono-probe | 16.4 | the game's own initialisation in the engine on Mono, pre-init off and on | lab 6's crash end to end, and that the test still has teeth | arm64, AOT, phone cost |
| pad-probe | 23.7 | the game's controller code against shim, proxy and double | labs 6 and 7: dead pad with Steam present | whether the phone's Steam sends that callback; real touch |
| android-so | 0.1 | `check_so.sh`, CI's switch list, 16 KiB alignment, kit contents | lab 7's missing patch in the shipped library; a kit without pre-init or the marshal component | whether it loads on bionic |
| desktop-bench | skip | CI's C# bench from a composed folder | compose breakage | not run here: needs the 1 GB official editor |
| host, host-compile | opt-in | Kotlin unit tests, compile against the aar | compose, save guard, pacing settings | activity lifecycle, PiP |

Nothing off-phone covers the Mali driver, thermal behaviour, a real Steam client, touch, Swappy against a real
panel, PiP, OpenSL ES audio or SELinux. Two checks need the network on every run (save-time, pacing-patch).

### 5a. Android emulator, one more attempt (35 minutes)

Further than before, not yet a pass. API 35 `google_apis` x86_64 image, headless, `-gpu swiftshader_indirect`,
3 GB, inside a memory-capped scope: boots in 25 s, SurfaceFlinger stable (the API 37 image's crash loop is gone).
The image translates arm64, so **the real arm64 lab APK installs unchanged (3 s)**. With a stand-in game (CI's
`native-standin-win-x64` artifact) placed where Direct looks for app 2868840 and the experiment switch set by a root
shell, `DirectLaunchActivity` composed the launch folder (181 kit files, 15 game assemblies, 1250 ms),
`DirectEngineActivity` started in its own process, logged `preloaded libmonosgen-2.0.so` and
`preloaded libmono-component-marshal-ilgen.so`, Godot initialised Vulkan on SwiftShader, and 10 s later the engine
logged `.NET: Assemblies not found`, `QueuePresentKHR failed with error: 5` and died with SIGSEGV in `VkThread`.

What this gives today: the host activity, the manifest, the kit unpack, the compose step and both `System.load`
preloads run on a real Android linker (through translation) with no phone. Lab 5's failure sat one step later
(first marshalling on Mono), which this run did not reach. Left to do: why the stand-in's assemblies are not found
(its pack is 2 KB; the engine may want the project assembly under another name), and the present failure on
SwiftShader. Commands are in section 9. The CI rig (`offphone-rig.yml`, redroid on arm64 runners, no translation)
is the better permanent home for a `direct-boot` scenario once the stand-in starts.

## 6. This desktop: rules for every squad

On 2026-11-30 between 11:10 and 11:29 the kernel killed `fresco-tts` six times and `llama-server` once. Memory was
gone before the builds started: 12 GB in `/tmp` (tmpfs; 6.8 GB of stale `mono_aot_*` files, 3.6 GB of session
scratch), 8.5 GB in idle Gradle and Kotlin daemons, swap full. The voice units run with `OOMScoreAdjust=300`, which
makes them the kernel's preferred victims.

1. `/tmp` is RAM here. Build trees, scratch and tool temp folders go on disk: `TMPDIR` under `~/.cache` or
   `~/projects/droiddeck/output/` for compilers, mono-aot-cross, Gradle and SCons.
2. Before a heavy build `MemAvailable` must be above 6 GB. `dev.sh` refuses below that (exit 75).
3. Builds run under `nice`, inside `systemd-run --user --scope -p MemoryMax=12G -p MemoryHigh=10G`, with
   `oom_score_adj` 900, so the build is what gets throttled or killed. `dev.sh` does all three itself.
4. Gradle: `~/.gradle/gradle.properties` now has a 2 minute daemon idle timeout and 3 GB / 2 GB heaps (set by the lead).
5. What a local build costs in memory, measured as the scope's `memory.peak`: cold engine build with 6 jobs 2.9 GB;
   incremental engine change including the link 2.4 GB; host build with a fresh Gradle daemon 5.1 GB; no-op 0.7 GB;
   preflight one check at a time 0.9 GB; emulator capped at 6 GB. With rule 2 these fit beside the voice services.

## 7. Process proposal (for the lead)

1. **One integration branch that always builds; squads branch from it and merge to it themselves.** Today each lab
   had a new `direct/labN` assembled by an integration squad after the squads finished, then waited for CI again
   (lab 7: +54 min, lab 8: +78 min). Proposed: `direct/next` exists from the end of one lab run; a squad rebases on
   it and fast-forwards or merges into it when its own preflight is green; CI on `direct/next` is the gate. With the
   engine key, a merge that does not touch engine sources costs no engine build, and two squads touching different
   patches share the SCons cache. The lab takes whatever `direct/next` is green at; nobody passes run ids.
2. **Local build is the default, CI is the gate.** A squad proves a fix with `dev.sh` + `preflight.sh` (minutes),
   pushes, and CI confirms behind it. A lab run may install a `dev.sh` APK when its `BUILD.txt` says the tree was
   clean and the commit is pushed; the lab note records the engine key, the donor run and the graft report. Results
   that go into a decision are confirmed on the CI APK of the same commit (same key, so only the dex differs).
3. **The phone is a queue, not a turn.** A file in the lab branch, one line per pending phone task: owner, what it
   proves, the exact command, the build it needs, estimated minutes (from section 1), heat class (cold, warm, hot),
   and whether it can share a session or a launch. The lab runner batches: fixed costs once (backup, session,
   proxy, copy of the save tree), cool tasks first, hot arms last and alternated with desktop-side work, and never
   holds the phone while waiting on a build or on a decision. The 73 minutes of runner gaps are the target.
4. **Phone only for what the preflight inventory says it cannot catch**: Mali, thermal, real Steam, touch, Swappy,
   PiP, audio. Anything in section 5's "can catch" column is refused phone time until the preflight is green.
5. **Decisions needed from the lead**: (a) publish the Debian image release (`ci-debian-image.yml` makes a release;
   this squad may not) so APK builds stop depending on public registries; (b) raise the voice units to
   `OOMScoreAdjust=-500` (currently +300) and keep squads' builds at +900; (c) the security squad's view on 4b;
   (d) upload the APK artifact before the unit tests in Build APK (saves about 4 min to "APK available"; it changes
   the upstream workflow's order, so it is a proposal, not done here).

## 8. Part B plan (on the phone, after lab 8 releases it)

Rules read: `lab-4-screen-and-confirm-modes.md` (sound off, Steam offline throughout, verified backup first, only
Lanner, owner pickup stops everything, leave as found), and labs 7 and 8 for Direct (copy of the save tree, guard in
abort mode, never online). Nothing below relaxes them; anything that would is in the last list.

Measure first (one pass, about 45 minutes of phone time, cool tasks first):

1. `am start -W` and logcat timestamps for install, session start, proxy start.
2. Direct launch split from `direct: timeline:` and the frame log: runtime start, pre-init, Steam init, pack mount,
   logo, menu. Try skipping the logo by input (tap, pad A, Escape) and look for a game option; desktop first, since
   the game is installed here (`preflight.sh --only game-boot` reaches the same scenes).
3. Each log pull through `droiddeckctl native` against `adb logcat` streamed to a file and `adb exec-out` where the
   file is world-readable; why a pull costs 1.6 to 3.2 s (guest round trip or transfer).
4. The manifest: time the hashing on the phone (`find … -exec sha256sum {} +` in one shell call) against the
   current per-file transport.
5. Cool-down curves from 39 C: screen on at menu, screen off with session kept, session stopped and screen off.
6. Lab sideload: does `files/direct-lab/libgodot_android.so` load and answer JNI (build id in the stall dump header,
   `LAB SIDELOAD` line), and what a 72 MB push costs through `--push-file`.

Then cut, and re-measure each: one session and one proxy across arms; one launch for several fights if lab 8 shows
Save and Quit works; arm switches by env file where the switch is read at launch only; logs streamed; hashing on
the device; desktop-side analysis while the phone cools; arm order by heat.

Proposals only, not to be done without the lead: fewer backups per run, comparing the real tree once per run instead
of after every Direct start, any change to the offline checks.

## 9. Commands used for the emulator attempt

```
sdkmanager --install 'system-images;android-35;google_apis;x86_64'
avdmanager create avd -n direct35 -k 'system-images;android-35;google_apis;x86_64' -d pixel_6
systemd-run --user --scope -p MemoryMax=6G emulator -avd direct35 -no-window -no-audio -no-snapshot \
    -gpu swiftshader_indirect -memory 3072 -cores 4 -port 5584
adb -s emulator-5584 install -r --no-incremental ~/.cache/lanner-direct/out/apk/lanner-direct-local.apk
adb -s emulator-5584 root     # then push appmanifest_2868840.acf and the stand-in under
                              # files/linuxfs/root/.local/share/Steam/steamapps/, and shared_prefs/experiments.xml
adb -s emulator-5584 shell am start -W -n chat.comb.lanner/com.droiddeck.launcher.direct.DirectLaunchActivity \
    --es direct_app_id 2868840 --ez direct_allow_no_steam true
```

Only the emulator's serial was used; the lab phone was not addressed.
