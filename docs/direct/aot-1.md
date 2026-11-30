# D2: no JIT in a fight (precompiled game code), first round

Squad D2 of Lanner Direct, branch `direct/aot`. Marks: **VERIFIED** = measured or read on this desktop in a run I can
reproduce (commands below); **INFERRED** = reasoned, or measured elsewhere, not run for this note. **Nothing here ran
on the phone** (the Pixel 10a was unreachable; every phone question is in the lab request, issue linked at the end).
The game's assemblies and everything compiled from them stay in `~/projects/droiddeck/output/direct/aot/`; no
listings of game code appear here.

## Short answer

- **Pick for the current native path (ships before Direct): option (a), CoreCLR with the game compiled ReadyToRun in
  one version bubble with the framework (`DROIDDECK_NATIVE_R2R_MODE=bubble`), a startup profile (`--mibc`), and
  tiering off (`DOTNET_TieredCompilation=0`).** On this desktop, from process start to the main menu (60 s), methods
  the JIT compiled: **4 239 as shipped, 1 339 with the game R2R alone, 406 with the bubble, 317 with the bubble and
  profile, 100 with the bubble, profile and tiering off, with zero re-compiles of hot methods.** The game itself
  accounts for 2 897 of the 4 239 shipped; with the bubble 9, with profile 6, with profile and tiering off 2.
- **Pick for Direct: CoreCLR on android-arm64 if D1 can embed it** (a CoreCLR runtime pack for android-arm64 exists on
  NuGet for 10.0.x and 11.0.0: `libcoreclr.so`, `libclrjit.so`, VERIFIED by listing the 11.0.0 package), because
  everything in this note then carries over unchanged. D1's kit script currently collects **Mono** (the runtime Godot
  4.5's Android export uses); under Mono the answer is Mono AOT of the game's assemblies with the
  `Microsoft.NETCore.App.Runtime.AOT.linux-x64.Cross.android-arm64` pack (exists on NuGet, VERIFIED listing only), which I
  could not try here. That choice (Mono vs CoreCLR) is D1's and the lead's; see "What D1 must provide".
- **Not feasible: NativeAOT** for this game (reasons below).
- What is not measured: anything in a fight. The headless boot reaches the main menu without Steam, not a fight.
  The phone census (lab request) is the number that decides whether "zero frames over 50 ms" follows.

## 1. The game, statically (VERIFIED, `tools/direct/aot/inspect`, v0.114.0)

The game's code is one 10.7 MB IL-only assembly (`ready_to_run` = no) plus Godot's, Harmony's, Sentry's, SmartFormat's
and Steamworks.NET's. It runs on a self-contained .NET 9.0.7 copy shipped in its data folder (the framework there is
already R2R; the game's is not, which is why 2 897 of its methods go through the JIT at startup).

| Measure of sts2.dll | Value |
|---|---|
| methods / IL bytes | 56 515 / 5.0 MB |
| async state machines (mostly structs) | 3 001 (call sites of Task machinery: 23 168) |
| lambdas / closure classes / `ldftn` | 4 501 / 668 / 6 980 |
| generic type instantiations / method specs | 4 398 (793 over a value type) / 15 366 |
| LINQ call sites | 3 514 |
| `Activator.CreateInstance` callers | 20 (model database, net messages, save migrations) |
| `Assembly.Load` callers | 2, both the mod loader (`ModManager.TryLoadMod`) |
| Harmony users | 3 (mod loading); `0Harmony.dll` itself uses Reflection.Emit (261 sites) and MonoMod (6 323) |
| `MakeGenericType` | none in the game's own code; 24 sites in Harmony |
| System.Text.Json | 35 call sites, 6 source-generated contexts |
| P/Invoke / native library resolvers | 3 (Steam, Godot plugin init) |

Consequences. Reflection.Emit exists only in Harmony and Sentry (mods, error reporting): not in the base game's
hot path (INFERRED from callers; the census below saw no dynamic methods in 60 s of startup beyond two in one run).
The game has a mod loader (assembly load + Harmony patching), so anything that needs a closed world (NativeAOT) or a
no-JIT runtime breaks mods and only mods.

## 2. The options

**(a) CoreCLR + ReadyToRun, bubble, profile, tiering off: the pick.** What still falls to the JIT under R2R:
generic instantiations over the game's types that no image holds, lambdas in generic methods, dynamic methods, IL
stubs (P/Invoke, delegate marshalling: 5 in every run, always), methods R2R rejects, and anything the framework's own
images lack. Counted for this game: see the table. In bubble mode, what remained at startup was almost all framework
code (329 of 345 first compiles: `System.Text.Json` enum converters, `ImmutableArray`, `HashSet`/`Dictionary` instances
the framework image lacked, and the stack-trace and PE-reader code that prints the Steam error: an artifact of running
without Steam). Memory: R2R images are about 1.7 x the IL (sts2.dll 10.7 MB IL); data folder 178 MB bubble vs 103 MB
as shipped. Startup: fewer compiles, and the JIT's own memory is not touched. Steady-state: R2R code is optimized but
without tier-1's profile; with tiering off, code the JIT compiled is FullOpts, R2R code stays R2R code for good.
Cost: R2R-only hot loops can be 10 to 30 percent slower than tier-1 code (INFERRED, general .NET experience; the
phone arm checks it).

**(b) Mono full AOT** (what Godot 4.5's Android export uses; D1's kit is Mono). INFERRED only: Mono's AOT compiler
handles generics over value types by full-AOT instantiation, needs `--aot=full` or interpreter fallback for anything
it missed (lambda/closure generics are the usual misses), and Harmony's Reflection.Emit needs the JIT or interpreter
(mods only). No numbers: I did not build a Mono kit run here. The census tooling is CoreCLR-only (`JitStdOutFile`,
EventPipe); Mono has `MONO_LOG_LEVEL=debug MONO_LOG_MASK=aot` and `--trace` for the equivalent.

**(c) NativeAOT: no.** It needs a closed world and trimming analysis; the game has an assembly loader and Harmony
patching by design, 606 reflection member lookups, activator-created model instances by type, and Godot's C#
binding layer (`GodotSharp`, source-generated glue, `InvokeGodotClassMethod`) is written for a managed runtime that
can load `GodotPlugins` dynamically. Even without mods, the engine hosts the runtime (hostfxr or Mono embedding) and
loads the game's assembly into it; NativeAOT would turn the game into a library with its own runtime, and nothing
in Godot 4.5 does that. Dead end for this game (INFERRED from the inspection, not tried).

**(d) CoreCLR on Android arm64.** VERIFIED: runtime packs for `android-arm64` exist for .NET 10.0.0 to 10.0.15 and
11.0.0 (the 11.0.0 package has `libcoreclr.so`, `libclrjit.so` and `System.Private.CoreLib.dll` for net11.0).
Nobody here has booted it under Godot on a phone; whether Godot 4.5.1's host can load it instead of Mono is D1's
question (its Android export is Mono-only; the desktop engine uses CoreCLR via hostfxr). The game targets net9.0;
running it on 10 or 11 needs roll-forward, and a bubble image must be compiled against that exact framework.

## 3. JIT census (VERIFIED, headless desktop boot, x86_64, 60 s from process start)

The game boots on Linux x86_64 with the stock .NET it ships, inside `bwrap` (no network, no display, own `HOME`), with
`DOTNET_JitStdOutFile` + `DOTNET_JitDisasmSummary=1`, and without Steam (Steam init fails three times, then the game
carries on to localisation and its first scenes; it was never launched against the live client). It does not reach a
fight, so these are startup numbers, with x86_64 R2R images standing in for the phone's arm64 ones. Method:
`tools/direct/aot/jit_census.py compare` over the files. "Rejits" are tier-1 and OSR compiles of methods that already ran.

| Arm (data folder variant, env) | jitted | first: game | generic over game types | framework | stubs | rejits |
|---|---|---|---|---|---|---|
| as shipped (game IL only) | 4 239 | 2 897 | 252 | 981 | 16 | 93 |
| as shipped, framework R2R off (`DOTNET_ReadyToRun=0`) | 9 925 | 2 899 | 254 | 6 657 | 20 | 95 |
| as shipped, `DOTNET_TieredCompilation=0` | 2 074 | 1 582 | 92 | 378 | 22 | 0 |
| game R2R, single | 1 339 | 19 | 249 | 960 | 5 | 106 |
| game R2R, generics switches | 653 | 11 | 90 | 453 | 7 | 92 |
| game R2R, bubble | 406 | 9 | 2 | 329 | 5 | 61 |
| bubble, `TieredPGO=0` | 385 | 9 | 2 | 329 | 5 | 40 |
| bubble, `TC_CallCounting=0` | 326 | 7 | 2 | 312 | 5 | 0 |
| bubble, `TieredCompilation=0` | 192 | 8 | 2 | 177 | 5 | 0 |
| bubble + startup profile | 317 | 6 | 0 | 219 | 5 | 87 |
| **bubble + profile, `TieredCompilation=0`** | **100** | **2** | **0** | **93** | **5** | **0** |
| bubble over every framework assembly too | 476 | 9 | 2 | 375 | 5 | 85 |
| composite (rejected by crossgen2) | 5 681 | n/a: the build failed ("multiple input files are only supported in composite build mode"), the run is the IL as shipped plus noise | | | | |

Reproducibility: the four bubble arms with env switches were re-run today from the saved data folders and gave
exactly 406, 326, 385, 192 methods; a fresh `precompile.py` build produced a byte-identical `sts2.dll` image and 434
(first compiles identical; rejit counts move with timing: 61 to 89) and, with the profile, 317 (was 316).

Reading it: (1) the game's own IL costs 2 897 JIT compiles at startup and R2R removes them; (2) 252 are framework
generics over game types (async builders over state machines, `List<T>`, JSON metadata), closed only by the bubble;
(3) call counting is what produces re-JIT: with it on, 40 to 106 methods are recompiled in the first minute (the game's
hot paths, instrumented tier-1 first); `TC_CallCounting=0` or `TieredCompilation=0` removes them, and the former leaves
any JIT'd method at unoptimized tier-0 (312 framework methods stay slow), the latter makes them FullOpts. Hence
`TieredCompilation=0`. (4) A profile moves most of what is left into precompiled code: the profile came from the same
60-second boot, so it overfits the boot; a fight-recorded profile (lab step) is the real input.

A static upper bound: asking the runtime for the code of every method and every closed method reference of the 10
game assemblies (`tools/direct/aot/prepare`, `PrepareMethod`, no game code runs) needs JIT for 125 366 methods as
shipped, 11 617 single, 10 283 generics, 9 367 bubble. This counts everything reachable by name, not what runs; it
says closed generics are the bulk of what the bubble still cannot cover (7 220 of 9 367 are generic instantiations
over game types, many of which never instantiate at runtime).

Not measured, and why: first fight and second identical fight (no way to enter a fight without Steam and a save
here, and I did not drive the live client); arm64 images (the arm64 kit is not on this machine; the x64 cross-compile
exercises the same crossgen2 front end, the codegen differs); memory and startup time of each arm (not recorded: the
runs were killed at 60 s on a timeout, exit 124, by design).

## 4. Tooling (all under `tools/direct/aot/`)

- `precompile.py --game DIR --framework DIR --crossgen2 PATH --out DIR [--rid linux-arm64] [--mode bubble] [--mibc FILE]`:
  the game's assemblies (the dlls the framework folder lacks) to R2R images, with `manifest.json` (SHA-256 of every
  input, framework file, the profile, crossgen2 version, outputs); a rerun with the same manifest does nothing.
  Deterministic (checked: two builds identical). Refuses an `--out` inside this repository. `--rid` is the target
  (`linux-arm64` for the current native path; the Android rid is the same flags with the Android framework folder).
  `tools/dotnet-r2r/fetch-crossgen2.sh` fetches crossgen2 (9.0.23). Run on forgespire, then `adb push` into the
  game's data folder as the native wrapper's cache layout expects (or let the wrapper compile it on the phone, below).
- The phone's own path: `droiddeck-native-godot` already compiles on the device after the first frame
  (`DROIDDECK_EXP_NATIVE_R2R=1`). New here: `DROIDDECK_NATIVE_R2R_MODE=single|generics|bubble`, own cache folder per mode and,
  for the wide modes, per set of game assemblies (tests in `tools/tests/test_native_godot.py`, 96 pass).
  On-device compilation needs crossgen2 for linux-arm64 (about 70 MB, fetched once), the framework folder, 2 threads and
  about 10 minutes the first time (INFERRED from the existing single-mode job's timing).
- `DROIDDECK_NATIVE_JIT_CENSUS=1` (native wrapper): `jit-census.txt` (the JIT's one line per method) and
  `jit-census-marks.txt` (size sampled every 0.1 s) in the session's log folder.
  `jit_census.py summary FILE --after-time T --marks MARKS` lists what was compiled after a moment (a fight's start);
  `compare` makes the table above. Verified on desktop files and in unit tests of the wrapper; **not yet run on the phone**.
- `DROIDDECK_NATIVE_PGO_TRACE=1`: an EventPipe file with the method events; `nettrace_close.py` repairs the
  unfinished file (the engine never shuts the runtime down); `dotnet-pgo create-mibc` (in `~/.dotnet-direct/tools`) makes the
  `.mibc` for `--mibc`. Worked here on the desktop (`boot.mibc` from the 60-second boot).
- `inspect/` (static metadata census) and `prepare/` (PrepareMethod census); both need the .NET 9 SDK, which is in
  `~/.dotnet-direct`.

## 5. GC in a fight (what is known)

- The native path sets no GC variables: the runtime default applies (workstation, concurrent, gen0 budget from the
  largest cache sysfs reports; with concurrent GC on gen0's maximum is 6 MB: `docs/research/dotnet-runtime.md`,
  VERIFIED in source there). The Proton path's `dotnet-gen0`/`dotnet-gc-stock` switches do not exist on the native path;
  the bench's `--env` lines can set the same `DOTNET_` variables for any arm.
- Per-frame allocation: not measured (no fight here). The game has 3 001 async state machines and 3 514 LINQ call
  sites, so per-frame garbage is likely (INFERRED). The census file is the cheap first look: a fight that jits nothing
  but still spikes is GC; `DOTNET_gcTrace` is not needed, EventPipe GC events via `DROIDDECK_NATIVE_PGO_TRACE` providers
  (add keyword 0x1) give pause lengths.
- Recommended lab arms (8 GB phone, INFERRED, untested): G0 default; G1 `DOTNET_GCgen0size=0x4000000` (64 MB: fewer, longer
  gen0 GCs; the earlier note says 64 MB made gen1 hitches of 120-170 ms on the Proton path, so also G2 at 0x1000000, 16 MB);
  G3 `DOTNET_gcConcurrent=0` (no background GC thread, raises gen0's max); G4 `DOTNET_GCConserveMemory=0` vs the
  game's default 5. Measure with the fight bench on top of the best JIT arm, p99 and frames over 50 ms.

## 6. What D1 must provide

1. Which runtime the Android engine embeds (Mono per the kit script today, or CoreCLR android-arm64) and the exact
   framework folder to compile against: `precompile.py --framework` takes it.
2. A way to pass `DOTNET_` variables (or a runtimeconfig) to the embedded runtime for CoreCLR; for Mono, its
   `MONO_` equivalents and the AOT module loading path (`mono_aot_register_module` or `MONO_PATH` + `.so` images).
3. Whether the game's folder can hold precompiled images next to the IL (CoreCLR picks R2R images from the same
   file; Mono AOT needs separate `.so` per assembly).

## 7. What remains

Phone census (lab request), fight-recorded profile, arm64 build against the real kit, Mono AOT trial if D1 stays on
Mono, GC arms, a bench arm of the pick for p99 and frames over 50 ms, and a decision on tiering off vs on with
`TC_BackgroundWorkerTimeoutMs` for the mid-game (INFERRED: off is best for the target, costs hot-loop speed).
