# Lanner Direct: the `ENCHANTMENT.SHARP` start-up failure on Mono (mono-init-1)

Lab run 6 (docs/research/direct-steam-on-phone-1.md on `test/lab-6`): with Steam working, Slay the Spire 2 dies in
`ModelDb.Init` on the phone's Mono 9.0.23 with `KeyNotFoundException: The given key 'ENCHANTMENT.SHARP' was not present
in the dictionary` in `BlitzRunModel..cctor`. Branch `direct/mono-init` (based on `direct/lab6-fixes`).

Labels: **VERIFIED** = observed (a run, a log, metadata or source I read, named here); **INFERRED** = reasoned, not observed.
Everything derived from the game's assemblies (decompiled text, fingerprints, scans, logs) stays under
`~/projects/droiddeck/output/direct/mono-init/`; nothing of it is in the repository.

## 1. Short version

- **Cause (VERIFIED):** the game fills its model database by `Activator.CreateInstance` on every model type, in the
  order of a source-generated list. Thirteen model types have static field initialisers that read the database. They
  are `beforefieldinit`, so CoreCLR runs their static constructors only at the first static field access, long after
  the database is full. **Mono runs a type's static constructor whenever one of its methods is invoked through
  reflection**, so the constructor runs while the database is being filled and asks for an entry that is listed later.
  `BlitzRunModel` is entry 27 of 1867, `Sharp` is entry 806. It is the first of thirteen: fixing only it dies on
  `BowlbugsNormal` (`MONSTER.BOWLBUG_EGG`) next.
- **Fix:** a small managed assembly of ours, `Lanner.Direct.PreInit.dll` (GPLv3, no game code, no reference to a game
  assembly), in the Direct kit. The runtime runs it as a **.NET startup hook** (`STARTUP_HOOKS` in
  `direct.properties`, no engine change). On Mono, when the game's assembly loads, it reads the static constructors'
  IL, finds the model types that read the database, and **permutes the game's generated list in place** so each comes
  after what it asks for. The game then runs its own unmodified `ModelDb.Init`. On CoreCLR it does nothing.
- **Result (VERIFIED off-phone):** on Mono 9.0.23 built from the release tag, inside the Direct desktop engine, the
  game's own `OneTimeInitialization.ExecuteEssential` (which calls `ModelDb.Init`) throws the phone's exception with the
  fix off and completes with it on, as do `ExecuteVeryEarly` and `ExecuteDeferred`; every collection the database
  derives is element-for-element what CoreCLR produces.
- **Not verified:** the Android binary of Mono, the phone, the Windows depot's `sts2.dll` (analysed: the Linux depot's,
  same version), and anything after essential initialisation that needs Steam (the main menu itself).

## 2. Reproduction

### 2.1 Runtimes (VERIFIED, printed by the harness)

| name | exact build | where from |
|---|---|---|
| CoreCLR | .NET 9.0.23, `9.0.23+9d2830390d962a3d36a049497d764036c6786837` | the SDK's shared runtime (`output/direct/engine/dotnet`) |
| Mono preview.7 | `9.0.0-preview.7.24405.7+0d79e6de8dbc26a44dde336a9a680940e92e9904` | NuGet `Microsoft.NETCore.App.Runtime.Mono.linux-x64`, the last Mono pack published for linux-x64 (the list on nuget.org ends there). CI uses this one |
| **Mono 9.0.23** | built here from `dotnet/runtime` tag `v9.0.23` (commit `9d2830390d96...`, the commit the CoreCLR 9.0.23 above reports), `LC_ALL=C ./build.sh -s mono.runtime+mono.corelib -c Release`, linux-x64 glibc; `libcoreclr.so` sha256 `1da33766...84e498`, CoreLib `80538cfb...0dc21a`; framework assemblies from Microsoft.NETCore.App 9.0.23 | `output/direct/mono-init/runtime-src`, 2 minutes to build |

Mono 9.0.23 here is the **same source** as Android's `libmonosgen-2.0.so` 9.0.23, compiled for glibc x86-64: the
closest that runs on this machine. It is not the Android binary (INFERRED that the two behave alike here; the code path
in question is plain C shared by all targets, section 3.2).

Game: the owner's installed Linux depot, v0.114.0 (`release_info.json`), `sts2.dll` sha256 `3529ff1d...a94e6`, read in
place.

### 2.2 Harness, outside the engine (VERIFIED)

`tools/direct/mono-init/harness` (ours) resolves assemblies from the game's data folder and calls
`ModelDb.Init(Type[])` with `AbstractModelSubtypes.All`, the list the game's own `ModelDb.Init()` uses when no mod is
loaded (the parameterless call cannot run outside the game: its getter wants the mod manager). Under Mono it runs
through `host.c`, a 100-line host on the same `coreclr_initialize` API the engine uses.

| runtime | `ModelDb.Init` |
|---|---|
| CoreCLR 9.0.23 | completes, 1867 models |
| Mono preview.7 | `TypeInitializationException: BlitzRunModel` ---> `KeyNotFoundException: The given key 'ENCHANTMENT.SHARP' was not present in the dictionary.`, stack `Dictionary.get_Item` / `ModelDb.Get[Sharp]` / `ModelDb.Enchantment[Sharp]` / `BlitzRunModel..cctor` / `MethodBaseInvoker.InterpretedInvoke_Constructor` / ... / `Activator.CreateInstance` / `ModelDb.Init`: the phone's stack frame for frame |
| Mono 9.0.23 | the same |

### 2.3 Inside the Direct desktop engine, the game's own call chain (VERIFIED, Mono 9.0.23)

The earlier desktop Mono proof never reached `ModelDb.Init`: without Steam the game returns from
`GameStartupWrapper` after `InitializePlatform` fails, before `GameStartup` (read in the decompiled `NGame`; the
"Loading locale" line in those logs is the error dialog's own `TryErrorInit`). No Steam client was faked to get
further. Instead `run_engine_probe.sh` boots the game on the Direct desktop engine as the proof does (headless,
network-less sandbox, scratch HOME, **no Steamworks library at all**), lets it reach its Steam dialog, and a test-only
startup hook (`probe/`, never packaged) then calls, on the engine's main thread, the methods `GameStartup` would have
called: `OneTimeInitialization.ExecuteVeryEarly`, `ExecuteEssential` (atlases, localisation, `ModelDb.Init()` with the
game's own getter, the id cache, `InitIds`, message and action types) and `ExecuteDeferred` (preload, the game's JIT
prewarm).

| pre-init | `ExecuteVeryEarly` | `ExecuteEssential` | `ExecuteDeferred` |
|---|---|---|---|
| off (`DROIDDECK_DIRECT_PREINIT=0`) | ok | **throws the phone's exception** (`BlitzRunModel`, `ENCHANTMENT.SHARP`) | throws (`CHARACTER.IRONCLAD`: the database is half filled) |
| on | ok | **ok** | ok |

The run with the pre-init on was repeated on D1's Mono preview.7 desktop kit: the same three `ok`.

What this covers: the real engine and its native functions, the real game assembly, the call chain of the phone's stack
from `OneTimeInitialization.ExecuteEssential` down, Mono's JIT. What it does not cover: `GameStartup`'s steps between
the two (dev console, save migrations, cloud sync, pools: the phone got past those, lab log) and everything after
essential initialisation that needs Steam; the engine binary is the desktop build of 2026-11-28 in D1's output folder
(INFERRED from its date: without the later lab fixes, none of which touch how the runtime is started); arm64; Android.

CoreCLR has no in-engine leg: on Direct's hosting path (`coreclr_initialize` + `coreclr_create_delegate`, no
`Main`) **CoreCLR never runs startup hooks** (VERIFIED: with the same folder on the CoreCLR kit neither hook printed a
line). The CoreCLR side is the harness above, the lab's container path and the desktop game.

## 3. Cause

### 3.1 The game's side (VERIFIED: reflection metadata through the harness; ILSpy 9.1 output read locally)

- `AbstractModelSubtypes` is source-generated: 1867 `private static readonly Type _tN = typeof(...)` fields and a
  `Type[] _subtypes`, handed out as `IReadOnlyList<Type> All`. Order: by namespace, so `Models.Blitz.BlitzRunModel` is
  entry 27 and `Models.Enchantments.Sharp` entry 806.
- `ModelDb.Init()` walks `AllAbstractModelSubtypes` (that list, plus mod types, through a `HashSet` that keeps
  insertion order), creates one instance of each with `Activator.CreateInstance` and stores it in its dictionary
  `_contentById` under the type's id. The database is initialised by an explicit call so that the game controls when;
  the models' own static initialisers escape that control.
- `BlitzRunModel` has a public static list field (the shop's enchantment options) whose initialiser asks the database
  for six enchantments. `TypeAttributes.BeforeFieldInit` is set (`flags:` step: `beforefieldinit=True cctor=True`); its
  static constructor calls `ModelDb.Enchantment<Sharp>()` -> `ModelDb.Get<Sharp>()` -> the dictionary's indexer (the
  phone's stack).
- 2513 types of `sts2.dll` have a static constructor, 2507 of them `beforefieldinit` (`scan:` step).

The ordering assumption: *a model's static initialiser runs at first use, after `ModelDb.Init`*. ECMA-335 allows a
`beforefieldinit` initialiser to run at any time up to the first static field access; CoreCLR happens to be as late as
possible, and the game relies on it.

### 3.2 The runtimes' side

- **Mono (VERIFIED in source at tag v9.0.23, and by run):** `mono_jit_runtime_invoke`
  (`src/mono/mono/mini/mini-runtime.c`, line 3567) calls `mono_runtime_class_init_full (info->vtable, error)` for the
  class of **every** method invoked through reflection, with no `beforefieldinit` test. `Activator.CreateInstance`
  ends in exactly that (`RuntimeType.CreateInstanceMono` -> `InternalInvoke`). Run: `new:BlitzRunModel` alone, before
  any `Init`, throws the exception on both Mono builds.
- A second, related Mono rule (VERIFIED in source, `method-to-ir.c` around line 10480, and seen in a crash stack):
  when the JIT compiles a method that mentions a static field of a `beforefieldinit` class, it runs that class's static
  constructor **at compile time** ("too many apps depend on them running in a specific order"). Seen as
  `RelicModel..cctor` running under `Akabeko..ctor` in the harness.
- **CoreCLR (VERIFIED by run):** `new:BlitzRunModel` before `Init` succeeds and the static constructor has not run:
  the next step, `cctor:BlitzRunModel` (`RuntimeHelpers.RunClassConstructor`), throws.
- No Mono option changes this (INFERRED from the source: the call is unconditional; nothing in
  `mono_jit_parse_options` touches it), so `DROIDDECK_DIRECT_MONO_OPTIONS` cannot fix it.

### 3.3 Confirmation by experiment (VERIFIED; `run_tests.sh`, local part)

| experiment | runtime | result |
|---|---|---|
| reverse it on CoreCLR: run `BlitzRunModel`'s static constructor before `Init` | CoreCLR 9.0.23 | the same `KeyNotFoundException 'ENCHANTMENT.SHARP'` |
| run it after `Init` | CoreCLR 9.0.23 | ok |
| force the order on Mono: `Init` with the six enchantments moved to the front of the list | Mono preview.7, 9.0.23 | `BlitzRunModel` initialises; `Init` then dies on the next one, `BowlbugsNormal` / `MONSTER.BOWLBUG_EGG` |
| run every static constructor of `sts2.dll` at the earliest moment, in the engine | Mono 9.0.23 | 15 of 2502 throw, all `KeyNotFoundException` from `ModelDb`: the 13 models below, `AssetSets`, `UnlockState` |
| the same after `ExecuteEssential`, pre-init on | Mono 9.0.23 | **0 of 2502 throw** |

Ruled out: culture or string comparison in the key (the key is right, the entry is simply not there yet), module
initialisers, `Assembly.GetTypes` order (the list is a generated array), registration by other static constructors.

## 4. The fix

### 4.1 What it is

`tools/direct/mono-init/preinit/` -> `Lanner.Direct.PreInit.dll`, 25 KB, references only the framework.

1. `build_kit.sh` builds it into every kit (`kit.json` records `preinit` and its sha256).
2. Both composers (`DirectCompose.kt`, `compose.py`) write `STARTUP_HOOKS=Lanner.Direct.PreInit` into
   `direct.properties` when the kit has it; the engine already hands those properties to `coreclr_initialize`. Mono
   calls startup hooks at the end of runtime start (`mono_runtime_run_startup_hooks`, `mini-runtime.c` 4925, reading
   the `STARTUP_HOOKS` property; VERIFIED by run under the host and in the engine, by simple assembly name). **No
   engine change.** Android's 9.0.23 CoreLib has `StartupHookProvider` (VERIFIED: present in the kit's
   `System.Private.CoreLib.dll`); the game's `runtimeconfig.json` does not switch it off (VERIFIED, Linux depot).
3. `StartupHook.Initialize`: not Mono -> return. On Mono it waits for the assembly `sts2` to load (`AssemblyLoad`
   event; the engine's first request for a managed entry point loads it), then `ModelOrder.Apply`:
   - finds `MegaCrit.Sts2.Core.Models.AbstractModelSubtypes` and `...ModelDb` by name; takes the list from the public
     `All` property (it is the `Type[]` itself), falling back to the `_subtypes` field or the only `Type[]` field;
   - for each listed type (and its base types up to the common base), reads the static constructor's IL with
     `MethodBody.GetILAsByteArray` and `Module.ResolveMember`: a call to a `ModelDb` method that reaches a static
     field of `ModelDb` is a database read, and its generic arguments name what is needed (`ModelDb.Enchantment<Sharp>`
     -> `Sharp`). Calls into methods of the game are followed two levels; static members of other game types pull in
     those types' static constructors; the static fields an instance constructor mentions count too (Mono's JIT rule).
     `ModelDb.GetId<T>()`, which reads no state, is not a dependency (the orb base class uses it);
   - reorders **by category** (a type's ancestor directly below `AbstractModel`): a category that asks for another
     moves after it, always emitting the earliest category whose needs are met, so nothing moves without a reason.
     Inside a category the generated order is kept, except where a type asks for a later type of its own category;
   - writes the new order into the same array, re-reads it to check, logs what it did. Nothing of the game runs
     except the generated class's own static constructor (1867 `typeof`s).
4. The game then runs its own `ModelDb.Init`, unmodified, over its own list.

For v0.114.0 (VERIFIED, log of the engine run):

```
direct-preinit: Mono: waiting for sts2
direct-preinit: string order check: "POT_OF" sorts before "POTION_OF" (ICU collation, as on the desktop)
direct-preinit: sts2: order inside category MonsterModel changed (a type there asks for a later one of the same category)
direct-preinit: sts2: category order: RunModel after EnchantmentModel; MonsterModel after CardModel; EncounterModel after MonsterModel; RelicModel after PotionModel; EventModel after RelicModel
direct-preinit: sts2: 1867 model types in 20 categories; 13 have a static constructor that reads ModelDb (BlitzRunModel, BowlbugsNormal, ...)
direct-preinit: sts2: model list reordered for Mono (60 ms)
```

Three categories actually move (`RunModel` behind `EnchantmentModel`, `EncounterModel` behind `MonsterModel`,
`EventModel` behind `RelicModel`); the other two constraints already held. One type moves inside its category:
`Fabricator` goes behind `Zapbot` (it asks for four later monsters).

### 4.2 Why it is safe

- **Same objects, same game code.** The database is filled once by the game's own loop; every static then holds the
  database's own instances (the synthetic test checks reference identity). The alternatives considered and dropped:
  injecting the needed models early (`ModelDb.Inject`) leaves the statics holding objects the later `Init` replaces;
  calling `ModelDb.Init(ordered)` ourselves does the same; a Mono option does not exist; an engine hook would need a
  new engine build for the same effect; Harmony patching would modify game code.
- **What the reorder changes (VERIFIED on the real game):** fingerprints of all 34 static collections of `ModelDb`
  and its dictionary, element by element (`fingerprint:` step, `compare_fingerprints.py`):
  CoreCLR as the game ships vs CoreCLR with the reorder forced (`DROIDDECK_DIRECT_PREINIT=force`) vs **Mono 9.0.23 in
  the engine with the fix**: 32 identical in all three (`AllCards` 718, `AllRelics` 316, `AllPowers` 321,
  `AllEncounters` 85, `Monsters` 107, `Achievements`, `BadgeModels`, ...). Three differ in order only, by design:
  `_contentById`, `All` and `AllAbstractModelSubtypes`, the whole-list sequences.
- **Who reads the whole-list order (VERIFIED by reading every use in the decompiled text):** `Init` itself; the
  per-category filters (`AllPowers`, `BadgeModels`, `Achievements`, the debug lists, the console's power list), which
  keep their order because categories move whole and none of them is `MonsterModel`; `InitIds` (per entry); and
  `ModelIdSerializationCache.Init`, which **sorts** `ModelDb.All` by id (`ContentSorter`) before numbering it and
  hashing it for multiplayer, so net ids and the peer hash do not depend on the order (INFERRED from the code: the
  cache cannot be computed outside the engine and CoreCLR has no in-engine probe, so the hash was not compared by run).
- **No-op on CoreCLR, twice:** the hook returns at once when the runtime is not Mono (VERIFIED: list and
  fingerprints byte-identical with the hook loaded), and on Direct's hosting path CoreCLR does not run hooks at all.
- **Cannot stop the start-up:** every entry point catches everything; a missing type or list is logged and nothing
  else happens (VERIFIED: synthetic test with a registry name that does not exist). An empty `STARTUP_HOOKS` is skipped
  by the runtime (VERIFIED in `StartupHookProvider` and by run).
- **Game updates:** nothing is listed by name except the assembly, the two types and the list. New models with the
  same pattern are found by the IL scan. If the generated order already suits every static constructor the list is
  left alone. If the types are renamed the log says so and the game fails as before.
- **Cost:** 60 to 75 ms on this desktop (INFERRED: a few hundred ms on the phone; the log line gives the number).

### 4.3 Switches

`DROIDDECK_DIRECT_PREINIT` in the launch environment (`--es direct_env`):

| value | effect |
|---|---|
| unset, `1` | on (Mono only) |
| `0`, `off` | the host composes an empty `STARTUP_HOOKS`: the assembly is not loaded at all (and it would return at once anyway) |
| `dry` | analyse and log, change nothing |
| `force` | act on CoreCLR too (tests) |

`DROIDDECK_DIRECT_PREINIT_LOG=<file>` copies the log lines to a file. Lines go to stderr (the engine's log on the
desktop) and, on Android, to logcat with tag `DirectPreInit` (`__android_log_write`; INFERRED to work, not run).

### 4.4 Limits

- Dependencies are found from generic arguments of database calls in static constructors. A static constructor that
  reads the database without naming a type sends its whole category to the end (none in v0.114.0). A dependency
  reached only through virtual calls or deeper than two calls is not seen.
- What an instance constructor itself reads is not analysed (it runs on CoreCLR too, so the generated order suits it);
  a reorder could in principle break such a read. None in v0.114.0: all 1867 constructors run in the engine test.
- Mod model types are not in the generated list; they are appended after it by the game, so base-game needs are met.
- A game whose `runtimeconfig.json` sets `System.StartupHookProvider.IsSupported=false` would switch the hook off.

## 5. Siblings: other static initialisers with the same hazard

Scan (`scan:` step, IL): 2513 static constructors; 17 reach `ModelDb` state. Sweep (`cctors:` step, in the engine on
Mono 9.0.23): run all 2502 non-generic ones at the earliest moment -> the 15 below throw; after `ExecuteEssential`
with the fix -> none throws. The two methods agree on the 13 models.

| type | needs | verdict |
|---|---|---|
| `Models.Blitz.BlitzRunModel` | 6 enchantments (`Sharp`, `Nimble`, `Adroit`, `Steady`, `Swift`, `Vigorous`) | **covered** (category moved) |
| `Models.Encounters.BowlbugsNormal`, `CultistsNormal`, `FlyconidNormal`, `RubyRaidersNormal`, `SlimesWeak`, `SlitheringStranglerNormal` | monsters | **covered** (category moved) |
| `Models.Events.Darv`, `DollRoom`, `FakeMerchant` | relics | **covered** (category moved) |
| `Models.Monsters.Fabricator` | 4 monsters listed after it (`Zapbot`, `Stabbot`, `Guardbot`, `Noisebot`); also mentioned by `FabricatorNormal` | **covered** (moved inside its category) |
| `Models.Monsters.KnowledgeDemon` | 4 cards | **covered** (cards are already listed before monsters; kept so) |
| `Models.Relics.Cauldron` | 5 potions | **covered** (potions are already listed before relics; kept so) |
| `Assets.AssetSets` | `ModelDb.AllCharacters` and more, in its static constructor | **not affected as far as verified**: not a model, runs at first use (asset preloading for the menu, after `Init`); throws only if Mono compiles a method mentioning it before `Init` ends. The phone reached `Init` without it firing; passes after essential init. If it ever fires early the log shows `AssetSets` + `ACT.OVERGROWTH` |
| `Unlocks.UnlockState` | `ModelDb.AllEncounters` (static `all`) | same verdict; mentioned by `RunState`, `NullRunState`, `StartRunLobby`. Signature if early: `UnlockState` + `ACT.OVERGROWTH` |
| `DevConsole.ConsoleCommands.UnlockConsoleCmd` | `ModelDb.All*` only inside lambdas | **not affected** (scan false positive; did not throw in the sweep) |
| `Models.OrbModel` (base of the orbs) | `ModelDb.GetId<T>()` only | **not affected** (no state read; did not throw) |
| `Nodes.Screens.DailyRun.NDailyRunScreen`, `NDailyRunLoadScreen` | `LocManager.Instance` in static initialisers | **unknown, low risk**: fine once localisation is initialised (before `ModelDb.Init`); the sweep could not show a failure because the error dialog had already initialised it |
| the other ~2480 | Godot `StringName`s, scene and image paths, constants | **not affected**: need only the engine, which is up before any game code |

Different in kind, noticed on the way (**unknown on the phone**): `ModelDb.AllRelics` and `AllPotions` are
`orderby id` with the culture-sensitive comparer, and ids contain `_`. With ICU `POT_OF_GHOULS` sorts before
`POTION_OF_BINDING`; in invariant-globalization mode (ordinal) it is the other way round (VERIFIED: my harness first
ran with `InvariantGlobalization` and got 22 relics and 5 potions in other positions). If the phone's runtime ever ran
without ICU, seeded picks from those lists would differ from the desktop's. The pre-init logs one line saying which
it is.

## 6. Tests

- **CI, no game files** (`.github/workflows/direct-mono-init.yml` -> `run_tests.sh`): `synthetic/` is a made-up
  registry + database + models with the same shape (a run kind asking for charms listed later, a fight asking for
  beasts of a later category, a beast asking for a later beast, an orb base that only computes ids). Under CoreCLR
  and Mono preview.7: the hazard (fine / throws), the reversal on CoreCLR, the fix as a startup hook by name, exact
  expected order, reference identity of the statics, no-op on CoreCLR, fingerprint comparison, the switches, a
  missing registry, an empty hook list.
- **Kotlin unit tests** (Direct engine build workflow): `STARTUP_HOOKS` only when the kit has the assembly; an
  explicit property wins; `DROIDDECK_DIRECT_PREINIT=0` composes an empty one.
- **Engine workflow:** the kit artifact contains the assembly; the desktop job's composed folder names it and the C#
  bench still runs on CoreCLR with it.
- **CI runs (green):** Direct pre-init 46403077923 (723dca235); Direct engine build 46408563003 (43bc33668: Android
  engine, aar and kit with the assembly; host compile and unit tests; desktop C# run on CoreCLR with the hook named);
  Direct Steam shim and proxy 46403077615 (it watches `compose.py`). Two infrastructure flakes on the way (Maven
  Central 429 in the aar step and in the host job, re-run with `--failed`) and one mistake of mine in a CI assertion
  (friction log).
- **Local only, against the owner's copy:** `run_tests.sh OUT <data folder>` (sections 2.2, 3.3, 4.2), and with
  `ENGINE=` and `KIT=` the engine probe (2.3). Run on Mono 9.0.23 (`MONO_FW=`): 0 failures.

## 7. For the lab

1. APK: "Build APK" run 46411151631, dispatched on `direct/mono-init` (43bc33668) with `direct_engine_run=46408563003`
   Green on the third attempt (two registry rate-limit failures before any build step). `app-release.apk` sha256
   `18ea09ef...a58405`; its `assets/direct/kit.zip` holds `Lanner.Direct.PreInit.dll` (sha256 `882ea20e...f756e5`), and
   that file, taken out of the APK, gives the tested order on Mono 9.0.23 against the game's list (VERIFIED). It is
   `direct/lab6-fixes` plus this fix; `direct/save-time` and `direct/steam-followups` are not in it (a trial merge of
   each conflicts only in docs/FRICTION_LOG.md). Nothing to push by hand: the assembly is in the kit inside the APK.
2. Launch as in lab 6, no new switch. Expect in logcat (`adb logcat -s DirectPreInit`) the six lines of 4.1, and in
   `direct.properties` of the launch folder `STARTUP_HOOKS=Lanner.Direct.PreInit`.
3. If the game still dies in `ModelDb.Init`: the type in the `TypeInitializationException` and whether the
   `DirectPreInit` lines are there decide it (no lines = hook not run; lines + another type = an initialiser the scan
   does not see).
4. `--es direct_env "DROIDDECK_DIRECT_PREINIT=0"` gives the lab-6 behaviour back; `=dry` logs the plan only.

## 8. Friction

See docs/FRICTION_LOG.md, "Lanner Direct mono-init".
