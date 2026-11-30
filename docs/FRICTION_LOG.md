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
