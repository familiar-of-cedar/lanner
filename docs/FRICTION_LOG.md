# Friction log

Newest last. Confusion, tool friction, architecture-fighting.

## D2 (direct/aot)

- 2026-11-28/29: the squad was cut off twice (usage limit, then a model change) with nothing committed and no notes; I
  rebuilt the state from the uncommitted files and the artifacts under `output/direct/aot/`. The env settings behind
  each census arm were not written down, only the folder names; I re-ran four arms to prove the mapping (counts matched
  exactly). Lesson: write the arm table as you go.
- `crossgen2` composite builds over the whole framework fail with "multiple input files are only supported in composite
  build mode" unless `--composite` is given: the composite arm in the first run measured nothing.
- `zsh`: `cp`/`rm`/`mv` aliases and unmatched globs made the first attempts at helper scripts brittle; scripts use `command cp -f`.
- A census that can only reach the main menu (no Steam, no fight here) cannot answer the question asked; the in-wrapper
  census switch exists so the phone can.
- The headless boot prints a Steam error stack that pulls in PE-reader and stack-trace code, which shows up in the
  framework JIT counts; it inflates every arm equally.

- 2026-11-29 (D2, Mono AOT round): I first read the Mono sources at the `v9.0.0` tag and checked file-format constants
  against them; the 9.0.23 cross compiler writes version 187 (v9.0.0 has 186) and adds a flag. Lesson: read the source
  at the commit the runtime pack names (`@Commit:` in `libmonosgen`'s strings), not at a tag with a similar number. The
  pack's `Microsoft.NETCore.App.versions.txt` carries the commit.
- The off-phone proof I started with (images found, methods taken) ran on x86-64 and looked sufficient. Only the extra
  step of running real arm64 code under `qemu-user` (rootless: `apt-get download` + `dpkg -x` of `qemu-user`,
  `libc6-arm64-cross`, headers; Microsoft publishes a linux-arm64 Mono preview.7 runtime and a matching cross
  compiler) found that **lld in NDK r26+ relaxes Mono's ADRP+ADD PLT entries into NOP+ADR**, so the runtime asserts on
  the first lazy PLT patch (`tramp-arm64.c:55`) in *every* image the plain recipe builds. A static file check could not have been
  trusted before knowing that; `mono_aot_check.py` now tests it and `mono_aot.py` links with `--no-relax`. Lesson:
  "images load and look right" is not "images run"; do the emulated run.
- `mono-aot-cross`'s `ld-options=` is ignored unless `tool-prefix=` is set (it takes a different code path), and `;`
  separates `ld-flags` while `,` separates aot options: my first linker lines silently lost their flags.
- Mono's `MONO_ENV_OPTIONS` is parsed only in `coreclr_execute_assembly`, not on Godot's `coreclr_create_delegate`
  path; I almost told D1 to use it. Read `monovm.c` before recommending an env var for an embedded runtime.
- `diff` is a shell function on this box (zsh): `command diff`. `pkill -f <pattern>` and `pgrep -f` match the Bash
  tool's own command line (exit 144 killed my own call, twice): put the kill in a script file and match with awk on `ps`.
- The Mono assertion `metadata.c:6260` when compiling `sts2`/`GodotSharp` with `full,interp` gives no symbol names (the
  cross compiler is stripped); I could only bisect by mode (`full` ok, `interp` ok, `full,interp` fails), not by method.
- NuGet: a HEAD on a flat-container URL returns 404 for a package that does not exist and 200 for one that does; the
  earlier "no linux-arm64 cross compiler" belief was a guess from a failed JSON parse (a 404 body with a BOM). Check
  with the nupkg URL, not the index.
