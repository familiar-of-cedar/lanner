# Friction log

Confusion, tool friction and places where the work fought the architecture, recorded as it happens.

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
