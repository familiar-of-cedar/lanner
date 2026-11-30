# D2: Mono AOT for Direct, second round

Squad D2, branch `direct/aot`. This round answers: what is the ahead-of-time route for the runtime the Android engine
really embeds (**Mono 9.0.23, `libmonosgen-2.0.so`**, from D1's `docs/direct/engine-1.md` and `interfaces.md`), built
and measured as far as a desktop allows. Marks as in `aot-1.md`: **VERIFIED** = downloaded, read in source at the
exact commit, built or run here, commands below; **INFERRED** = reasoned, not run. **Nothing ran on the phone** (it is in
use by the lab runner; I did not touch adb). The game's assemblies and every image compiled from them stay in
`~/projects/droiddeck/output/direct/aot/monoaot/` and never enter git; this note contains no game code.

## 1. Short answer

- **The pack:** `Microsoft.NETCore.App.Runtime.AOT.linux-x64.Cross.android-arm64` **9.0.23** (VERIFIED: downloaded,
  53 784 561 bytes, sha256 `9274d03c...f7ac5b`, unpacked and run). It holds `tools/mono-aot-cross` (an x86-64 Linux
  executable that targets arm64), `llc`, `opt` (LLVM), two libc++ files and `Sdk/Sdk.props`; its build string
  `9.0.23.0 (9.0.2326.52216 @Commit: 9d2830390d962a3d36a049497d764036c6786837)` is **identical to the string inside D1's
  runtime pack's `libmonosgen-2.0.so`** (VERIFIED with `strings`). The package ships no assembler or linker: the
  Android NDK's clang does that (dotnet/runtime's own Android build does the same).
- **Godot itself does no AOT here (VERIFIED, source of 4.5.1-stable):** its Android export is `dotnet publish -r
  android-arm64` with `UseMonoRuntime=true` (`Godot.NET.Sdk/Sdk/Android.props`) and passes no `RunAOTCompilation`;
  the only AOT in the export code is the iOS native-AOT path. So "what Godot uses" is **Mono JIT**, and the
  precompiled route is dotnet/runtime's recipe (section 3), which I followed.
- **Built (VERIFIED):** `tools/direct/aot/mono_aot.py` produced **186 images** (`<Assembly>.dll.so`, android-arm64,
  normal mode) for the 17 game assemblies plus the pack's 169 framework assemblies (`System.Private.CoreLib` included): **0 failed,
  188 MiB, 104 CPU-seconds (63 to 81 s wall on 6 jobs)**, of which `sts2.dll` is 112 MiB / 58 s. **Full mode** (no JIT):
  186 images, 0 failed, 472 MiB, 327 CPU-seconds. **Full + interpreter fails for the game's two biggest assemblies**
  (a Mono assertion, section 5). LLVM mode works (section 5).
- **Proven off-phone (VERIFIED):** (1) every image is a valid arm64 ELF shared object (16 KiB aligned, imports only
  libc, exports `mono_aot_file_info`), and its file-info version, source MVID, runtime string and PLT layout pass the
  tests the runtime's `load_aot_module`/`check_usable` and PLT patcher apply (`mono_aot_check.py`, 186 of 186).
  (2) **Real arm64 AOT code was loaded and run by an arm64 Mono runtime** under `qemu-user` (Mono 9.0.0-preview.7
  for linux-arm64, glibc, with its own cross compiler, same build 9.0.24.40507): images found beside each assembly,
  methods taken from them, a census per phase, normal / full / full+interp modes (section 6). That run **found a
  real bug in the plain recipe**: NDK lld relaxes Mono's PLT entries and the runtime asserts on the first lazy call;
  `--no-relax` fixes it (section 3). (3) The same probe on x86-64.
- **Not proven:** the Android build of the runtime (9.0.23, bionic) loading these images; preview.7 for glibc is the only
  Mono arm64 runtime a desktop can run. Whether bionic can `dlopen` the images from the app's files directory
  under the app's SELinux domain is D1's item 8 and the lab's.
- **Verdict on the JIT question (VERIFIED on the probe, INFERRED for the game):** normal-mode images still send
  framework generics over the game's own value types, every wrapper (managed-to-native, delegate, stelemref),
  dynamic methods and Harmony to the JIT. **Full mode closes all of it except dynamic code**, at 2.5 times the size.
  The fight census in section 7 decides whether normal is enough.

## 2. What Mono AOT is for this game (VERIFIED from `aot-runtime.c` / `aot-compiler.c` at commit 9d28303)

- **Naming and discovery.** The runtime opens `<image->name>.so` where the image name is the full path the assembly
  was opened by: `/…/dotnet/sts2.dll` looks for `/…/dotnet/sts2.dll.so` through `mono_dl_open` (lazy). Further
  directories can be added with `mono_aot_paths` (embedder API). D1's host opens every assembly by path from the
  trusted-platform list, so this works; an assembly fed as bytes has no path and never finds an image.
- **When an image is used.** Default runtime mode is `MONO_AOT_MODE_NORMAL` (1): use the image where it has a
  method, JIT the rest. The image is dropped, silently (debug log only), if: the file-info version differs
  (187 for this runtime; v9.0.0 was 186, so use sources of the right commit), the MVID it was built from differs
  from the assembly's, `bind-to-runtime-version` was given and the runtime string differs (we always pass it), the
  mode flags clash (a `full` image in a non-full runtime and the reverse), the GC differs, the compressed-interface-bitmap
  option differs between compiler and runtime (both default off), or `CODE_EXEC_ONLY` differs.
- **Dependencies are checked too.** An image records the MVID of every assembly it inlined or referenced; when the
  runtime first needs one it compares (`load_image`), and a mismatch marks the **whole image unusable from then on**
  (log: `AOT: module X is unusable (GUID of dependent assembly Y doesn't match`). Consequence for Direct: images
  must be compiled against exactly the files in the device's launch folder. The one real risk is `GodotSharp.dll`:
  D1's kit table says "stock `GodotSharp.dll`" while the game ships its own; whichever ends up in the launch folder
  is what `mono_aot.py` must see (`--godotsharp FILE` substitutes it; passing D1's composed launch folder as `--game`
  does it implicitly). The pack's framework wins over the game's same-named files, as in Direct's launch folder.
- **Modes.** `MonoAotMode` numbers (VERIFIED from the pack's `jit-types.h`): NONE 0, NORMAL 1, HYBRID 2, FULL 3,
  LLVMONLY 4, INTERP 5, INTERP_LLVMONLY 6, LLVMONLY_INTERP 7, INTERP_ONLY 8. Compile-side options: none (normal),
  `full`, `full,interp`, `hybrid`, `interp`, `llvmonly`.

## 3. The exact command (VERIFIED: it is what `mono_aot.py` runs, and the images it makes pass the checks)

dotnet/runtime's own Android recipe (`src/mono/msbuild/android/build/AndroidBuild.targets` and the `MonoAOTCompiler`
task, read at commit 9d28303): `Normal` mode unless `ForceFullAOT` (then `Full`), `mtriple=aarch64-linux-android`,
trampoline counts `nimt-trampolines=2000, ntrampolines=10000, nrgctx-fetch-trampolines=256,
ngsharedvt-trampolines=4400, nftnptr-arg-trampolines=4000, nrgctx-trampolines=31000`, the assembler is the NDK's clang
(`-target <triple> -c -x assembler`), the linker NDK clang with `-fuse-ld=lld`, LLVM only if `MonoEnableLLVM`, output
`Library`/`.so` when `AOTWithLibraryFiles`. Mine, per assembly, run from a staging folder that is a copy (hard links)
of the launch folder, with `MONO_PATH` set to it and `MONO_ENV_OPTIONS` empty:

```
MONO_PATH=<stage> mono-aot-cross --debug \
  --aot=mtriple=aarch64-linux-android,tool-prefix=<ndk-llvm-bin>/,as-name=aarch64-linux-android24-clang,
        as-options=-c -x assembler,ld-name=aarch64-linux-android24-clang,ld-options=-shared -fuse-ld=lld,
        ld-flags=-Xlinker;-Bsymbolic;-Xlinker;--no-relax;-Xlinker;-z;-Xlinker;max-page-size=16384,
        outfile=<out>/<Assembly>.dll.so,temp-path=<tmp>,deterministic,bind-to-runtime-version,
        [full | full,interp | hybrid],nimt-trampolines=2000,ntrampolines=10000,nrgctx-fetch-trampolines=256,
        ngsharedvt-trampolines=4400,nftnptr-arg-trampolines=4000,nrgctx-trampolines=31000 <Assembly>.dll
llvm-strip --strip-unneeded <out>/<Assembly>.dll.so        # 303 MiB -> 188 MiB; .dynsym (mono_aot_file_info) stays
```

Choices and why: **`--no-relax` is required.** lld (NDK r26 and later) rewrites the `adrp`+`add` pair at the start of
each of Mono's PLT entries into `nop`+`adr`; the runtime's patcher (`mono_arch_patch_plt_entry`, `tramp-arm64.c`) decodes
`adrp` and aborts with `Assertion … ((ins >> 24) & 0x1f) == 0x10` on the first lazy call through the PLT. VERIFIED:
reproduced with the arm64 runtime under qemu (crash), gone with `--no-relax` (probe runs to the end), and my first
build of the 186 images had **76 relaxed images** that `mono_aot_check.py` now rejects. dotnet/runtime's own recipe
at this commit passes only `-fuse-ld=lld`; whether its Android CI images are hit depends on the lld in its NDK: INFERRED
that anyone linking with r26+ lld hits it. **no `static`** (that is for linking into the executable; a `.so` that `dlopen` finds needs the
exported `mono_aot_file_info`, which is what the proof checks); **`max-page-size=16384`** (Android 16 KiB pages; the
pack's own runtime was not checked for it, D1's item 9); **`deterministic`** fixes the AOTID (without it every build
differs); **`bind-to-runtime-version`** turns a build mismatch into a refused image instead of a wrong-ABI crash;
**NDK r27.3** here (r28.1 is D1's engine NDK; either works for assembling and linking, the images use bionic only for
`__cxa_*`). **LLVM** (`--llvm`: adds `--llvm` and `llvm-path=<cross>/tools`; `llc`/`opt` ship in the pack) works but is
a separate arm: 38 s against 3.6 s for `0Harmony.dll`, 10.6 minutes for the game set.

What to compile: **every assembly the runtime will load from the launch folder**, because normal mode compiles only the
methods an assembly itself defines (and generics defined in it), so each assembly needs its own image: the 17 game
assemblies (`sts2`, `GodotSharp`, `0Harmony`, the MonoMod pair, `Sentry`, `Sentry.Godot`, `SmartFormat` x2,
`Steamworks.NET`, `SharpGen` x2, `Vortice` x3, `System.IO.Hashing`, `JetBrains.Annotations`) and the pack's framework. The
game's own copies of framework assemblies (CoreCLR flavour, which the game's depot ships) are not used. Cheap
trimming if size matters: game 145 MiB + `System.Private.CoreLib` (9 MiB) + the dozen framework assemblies the
census shows busy; everything else can be left out (an assembly without an image is just JIT).

Determinism (VERIFIED): the manifest holds SHA-256 of every input (all 186 staged files), cross-compiler version, NDK
revision, mode and flags; a rerun with the same manifest does nothing. Two clean builds were byte-identical for 182 of
186 images; the other four (`System.Private.CoreLib`, `System.IO.Hashing`, `System.Text.Encodings.Web`,
`Vortice.Mathematics`) differ by 4 to 300 bytes. In the one I examined the bytes are alignment padding between
functions in `.text` (INFERRED not to matter; not examined for the other three).

## 4. How D1's host should load them (VERIFIED in source unless marked)

- Normal mode: **nothing to set.** Put `X.dll.so` beside `X.dll` (D1's plan: `<files>/direct/aot/<appid>/`, linked into
  the launch folder) and start as today. Each image is `dlopen`ed lazily when its assembly loads.
- Full mode: **`mono_jit_set_aot_mode(3)` (MONO_AOT_MODE_FULL) before the first runtime call**, i.e. before
  `coreclr_initialize`/`coreclr_create_delegate` start the runtime (the function asserts it is called once); or
  `mono_jit_parse_options` with `--full-aot`. This is D1's `DROIDDECK_DIRECT_MONO_AOT_MODE=3`.
- **`MONO_ENV_OPTIONS` is not read on Godot's path.** The coreclr-compatible layer calls `mono_parse_env_options` only
  inside `coreclr_execute_assembly`; Godot uses `coreclr_create_delegate`, which initialises the runtime without it
  (`monovm.c`). Options must reach `mono_jit_parse_options` from the host (D1's `DROIDDECK_DIRECT_MONO_OPTIONS`).
  `MONO_DEBUG` (read in `mini_init`) and `MONO_LOG_LEVEL`/`MONO_LOG_MASK` (the logger) do work as environment.
- The census switch: `MONO_LOG_LEVEL=debug MONO_LOG_MASK=aot` logs `AOT: image '<path>' found.`, `AOT: module … is
  unusable …` (rejections) and, per method, `AOT: FOUND method …` or `AOT NOT FOUND: …`. The latter is exactly the list
  of methods that go to the JIT (or the interpreter). VERIFIED on x86-64 (section 6); the log goes where Mono's
  logger goes on Android: **INFERRED logcat** (D1's tag list says `mono monodroid`).
- The images need nothing else from the host: they import only libc, and reach the runtime through tables the
  runtime fills in at load (VERIFIED: the only undefined symbols in all 186 are `__cxa_finalize`, `__cxa_atexit`,
  `__register_atfork`). `sts2.dll.so` and `Steamworks.NET.dll.so` both export `godotsharp_game_main_init` (the game's
  copy of Godot's unmanaged entry); they are opened without `RTLD_GLOBAL`, so no clash, but a host that does `dlsym`
  on the process by that name would see an ambiguity: D1's host does not appear to.
- **Do not use hybrid** (`hybrid` images, `MONO_AOT_MODE_HYBRID`): in the probe the runtime crashed (SIGSEGV after the
  first `gsharedvt` wrapper); hybrid images in a normal-mode runtime ran but cut JIT less than full. Not recommended.

## 5. What does and does not compile (VERIFIED, arm64 cross compiler on this desktop)

| Mode | Images | Failed | Size | CPU time | Notes |
|---|---|---|---|---|---|
| normal | 186 | 0 | 188 MiB (game 145, framework 44) | 104 s | `sts2` 112 MiB / 58 s; 252 908 methods, 421 extra instances |
| full | 186 | 0 | 472 MiB (game 225, framework 247) | 327 s | 891 929 methods, 15 078 extra; no JIT possible afterwards |
| full + interp | 184 | **2: `sts2`, `GodotSharp`** | n/a | n/a | `Assertion at metadata.c:6260 'image == mono_type_get_cmods (cmods_source)->image'`, the compiler aborts; `GodotSharp` also fails with `full,llvmonly`; `full` alone and `interp` alone compile both. Which method triggers it: not found (no symbols in the cross compiler); the generated glue has `modreq(InAttribute)` parameters. A Mono 9.0.23 bug: report upstream or avoid |
| hybrid | compiles | | | | runtime crashes (section 4) |
| normal + LLVM, the 17 game assemblies | 17 | 0 | 58 MiB (`sts2` 29 MiB, `GodotSharp` 19 MiB; normal game set 145 MiB) | 1 255 CPU-s, 637 s wall on 4 jobs (`sts2` 616 s) | `mono_aot_check.py` passes; flag `WITH_LLVM`; never run (not in the probe), and not compared method by method: whether LLVM covers fewer or the same methods is for the census |

LLVM (`--llvm`) is a separate arm: ten times the build time, a smaller image, possibly faster code (INFERRED, no measurement).

Compile time is irrelevant (desktop, once per game version). **On-device compilation:** the cross-compiler packs exist
for several hosts, **including `linux-arm64`** (`Microsoft.NETCore.App.Runtime.AOT.linux-arm64.Cross.android-arm64` 9.0.23,
52 867 028 bytes, the `mono-aot-cross` inside is an aarch64 glibc executable: VERIFIED by downloading and `file`;
also `linux-musl-x64`, `osx-x64`, `osx-arm64`, `win-x64`, `win-arm64` return 200). It could therefore run in the phone's
Linux container; it needs an assembler and linker for the arm64 Android target: clang with lld (`-target aarch64-linux-android
-c -x assembler`, `-fuse-ld=lld -shared -nostdlib` link: no bionic sysroot is needed since the images import only libc
symbols from the dynamic linker): INFERRED, not tried. Build time on the phone would be several times the desktop's
104 CPU-seconds for normal mode (the `sts2` image alone takes 58 s here).

## 6. The mechanism, run (VERIFIED: arm64 under qemu-user, and x86-64)

`tools/direct/aot/probe/run_probe.sh`: a small program of ours (generics over value types, LINQ, `string.Format`,
`MakeGenericType`, `DynamicMethod`, `AssemblyLoadContext.LoadFromStream`, a Harmony patch with the game's own
`0Harmony.dll`, a steady loop) is run through the same hosting calls Godot uses (`probe/host.c`: `coreclr_initialize` +
`coreclr_execute_assembly` on the Mono runtime pack). It is AOT-compiled, every assembly of both folders, by the cross
compiler of the same build, then run with `MONO_LOG_LEVEL=debug MONO_LOG_MASK=aot`. Two setups:

- **arm64 (the one that counts):** `Microsoft.NETCore.App.Runtime.Mono.linux-arm64` **9.0.0-preview.7** (build
  9.0.24.40507, the newest Mono Microsoft published for linux-arm64; glibc) and `Cross.android-arm64` preview.7 (target
  `aarch64-linux-gnu`, assembled and linked by clang and lld), run under `qemu-aarch64` 10.2 with an arm64 glibc root.
  qemu, the glibc root and the headers came from `apt-get download` + `dpkg -x` into the output folder: no root, nothing
  installed on the system. The probe takes 3.5 s to run under qemu with the JIT.
- **x86-64:** the same with the linux-x64 pack and `Cross.android-x64` targeted at `x86_64-linux-gnu`.

Runtime and compiler are a matched pair, so the same load tests passed; what differs from the phone is the point release
(preview.7 against 9.0.23) and glibc against bionic. Methods found in an image / methods not found (those JIT, or are
interpreted in the interpreter arm), arm64 first, x86-64 in brackets:

| Phase | normal | full | full + interp |
|---|---|---|---|
| startup (runtime up to `Main`) | 392 / 86 (390 / 94) | 453 / 0 (456 / 0) | 454 / 0 (457 / 0) |
| generics over the probe's value types (`List<Vec>`, `Dictionary<int,Card>`, LINQ `Sum`) | 50 / **61** (111 / 85) | 115 / 2 wrappers (193 / 2) | 115 / 2 wrappers |
| `string.Format` with `float`/`double` | 33 / 14 (32 / 13) | 40 / 0 (39 / 0) | 40 / 0 |
| `MakeGenericType` + `Invoke` | 48 / 17 | 64 / 0 | 64 / 0 |
| `DynamicMethod` | 128 / 31 | **throws `PlatformNotSupported`** | 157 / 2 (the dynamic method itself, interpreted) |
| `LoadFromStream` of an assembly | 84 / 23 | 70 / 0 | 99 / 2 |
| Harmony patch | JIT: `NotImplementedException`; 1858 / 518 | **abort** (SIGABRT, arm64 and x86-64) | arm64: **SIGSEGV**; x86-64: `NotImplementedException` after 78 wrappers |
| steady loop of 100 000 calls | 4 / 0 | not reached on arm64 (the Harmony abort) | not reached on arm64 |

Not a table row: hybrid images with a hybrid-mode runtime **crashed** (x86-64 only; SIGSEGV right after the first
`gsharedvt_in` wrapper lookup), hybrid images under a normal-mode runtime ran and cut the generics phase from 85 to 5 JIT
methods at five times the size (588 MiB for the probe's folder) (x86-64 only).

Reading it: (1) the images loaded (41 to 47 of them), none rejected, and the log lines are as the source says; the JIT-only
run gives the same program output as every AOT run that completes, so the images compute the same as the JIT.
(2) In normal mode **the probe's own generic instantiations were not precompiled**: the framework's `List<T>` over a
value type from our assembly is not in `Probe.dll.so` (`nm`: only `plt_` stubs to it), because the compiler adds the generic
instances a method references only in full and hybrid mode (`aot-compiler.c`: the `add_referenced_patch` call is guarded
by `full || hybrid`). For the game: 793 value-type generic instantiations and 44 952 generic method call sites in `sts2.dll`
(aot-1 census) are the population normal mode leaves to the JIT. (3) Wrappers (managed-to-native, `gsharedvt_in/out`,
stelemref, delegate invoke) are JIT'd in normal mode and compiled only in full mode; each is tiny, but there are dozens per
phase. (4) **Harmony itself does not patch on this Mono even with the JIT** (`NotImplementedException` from
`HarmonyLib.PatchFunctions.UpdateWrapper`; cause not found; plain `AssemblyLoadContext.LoadFromStream` works). The game uses
Harmony only for mod loading (3 call sites), so vanilla play is unaffected, but **mods that patch with Harmony are likely
not to work on Direct under Mono** whatever D2 does: D1/lead should know. (5) Full mode needs no JIT at all but cannot
create dynamic code: `DynamicMethod` throws, and the Harmony path aborts the process rather than throwing. A mod loader
or Sentry's Reflection.Emit paths would fail the same way. The interpreter arm keeps dynamic methods working but its
Harmony path segfaults on arm64 (preview.7) and the game's `sts2` and `GodotSharp` do not compile in that mode at all.

## 7. What the fight census on the phone must look for (lab steps)

JIT'd methods in a fight, under Mono with images, are the `AOT NOT FOUND` lines whose time falls in the fight window.
What to classify (`mono_census.py` does it): **plain** (a game or framework method with no generic parameters, not a
wrapper: should be 0, anything here means the image lacks that method or was rejected); **generic** (an
instantiation: the population full mode closes); **wrapper**; **delegate-invoke**. Expected from the probe: a
handful of wrappers and generics per new code path, nothing in a repeated path (steady loop 0).

Steps (lab; Direct build from `direct/engine` + `direct/aot` tooling; images built on the desktop by the owner's copy):

1. Build images (desktop, once): `python3 tools/direct/aot/mono_aot.py --game <the composed launch folder, or the game's
   data folder> --pack ~/.nuget/packages/microsoft.netcore.app.runtime.mono.android-arm64/9.0.23 --cross <unpacked
   Cross.android-arm64 9.0.23> --ndk <ndk r27/r28> --out ~/projects/droiddeck/output/direct/aot/monoaot/run-normal`
   (`--mode full` for arm M2; `--llvm` for M3). Check: `mono_aot_check.py --aot <out>/aot --stage <out>/stage
   --runtime-lib <pack>/runtimes/android-arm64/native/libmonosgen-2.0.so --mode normal` must print `N images, 0 failed`.
2. Put the `.so` files into `<files>/direct/aot/2868840/` (as `run-as` / D1's documented route; hard-linked into the
   launch folder at the next start by `DirectLaunchActivity`).
3. Arms, each a fight bench (`tools/bench/run.py --scenario fight …`, D1's launch with `--es direct_env`):
   - **M0** no images (D1's JIT baseline), `direct_env "MONO_LOG_LEVEL=debug;MONO_LOG_MASK=aot"` (shows `image '…' not found`; no per-method lines without an image).
   - **M1** normal images, same env. Pass for the image check: `AOT: image '…/sts2.dll.so' found.` for each image
     placed, no `is unusable`. If `unusable` appears: read the reason (MVID/dependency = wrong GodotSharp or framework).
   - **M2** full images + `DROIDDECK_DIRECT_MONO_AOT_MODE=3`: does it reach the menu and a fight; any `PlatformNotSupported`,
     `ExecutionEngine` or "Failed to load AOT module … in aot-only mode" in logcat is a missing method: record the first.
   - **M3** normal + LLVM images (if built).
4. Capture the log with times: `adb logcat -v epoch -d -s mono monodroid DirectLaunch godot > run.log` (the Mono log
   volume in debug mode is large: capture during the fight window only, or read the ring after; 30 s is a few MB).
5. Census (desktop): `tools/direct/aot/mono_census.py run.log --from <fight start unix s> --to <fight end unix s>
   --list 40`. Record per arm: methods to JIT in the window by kind, images found/unusable, the p99 and frames over 50 ms from
   the bench, RSS of the process (images are file-backed: the page cache, not the app's heap, mostly), time to the menu,
   and the first launch's extra cost (none expected: no on-device compile).
6. **Pass:** M1 or M2 has no `plain` and fewer than 20 total `AOT NOT FOUND` lines in the window, no `unusable`; fight
   p99 at most 20 ms and 0 frames over 50 ms. **If M1 still has frames over 50 ms with generics in the census: M2.** If
   the window is clean and spikes remain: GC (the arms in lab request #18).

## 8. What the host must set or ship (for D1; also filed on issue #14)

1. Assemblies by full path (done), `X.dll.so` beside `X.dll` (done in the plan), **and the launch folder must be the
   exact folder the images were compiled against**: pass the composed folder (or at least the exact `GodotSharp.dll`) to
   `mono_aot.py`. Tell D2 which `GodotSharp.dll` the launch folder holds (game's or stock).
2. Full mode: `mono_jit_set_aot_mode(3)` before the first runtime call; `MONO_ENV_OPTIONS` is not honoured on the
   `coreclr_create_delegate` path, so options go through `mono_jit_parse_options`.
3. Logcat must carry Mono's logger output so the census works (`MONO_LOG_LEVEL`, `MONO_LOG_MASK` as `direct_env`).
4. Do not enable hybrid. Do not pass `--compressed-interface-bitmap` (the images are built without it).
5. 16 KiB: the images are built with 16 KiB alignment; the Mono pack's `libmonosgen`, `libSystem.*.so` were not checked.
6. Harmony: expect mods that patch to fail on Mono (probe); a real mod on the 9.0.23 runtime is the test.
7. Space: normal 188 MiB (game 145), full 472 MiB; the first start must not be blocked on compiling anything.

## 9. Not done, and why

A run of the **Android** 9.0.23 runtime on arm64 (only the glibc preview.7 runs under qemu); the fight census (no fight without Steam and a save here, and the
phone is the lab's); full + interp for the game (compiler assertion); the image's `SAFEPOINTS` flag with a runtime that has safepoints off is accepted by `check_usable` (and ran in the arm64
probe); an arm64 image of the real game assemblies has not been run (the game cannot run on preview.7 without its
engine), only the probe's.

Tooling added: `tools/direct/aot/mono_aot.py` (build + manifest), `mono_aot_check.py` (static load tests),
`mono_census.py` (AOT log summary by phase or time window), `probe/` (probe program, host, `run_probe.sh`).
