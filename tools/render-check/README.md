# render-check: find graphics artifacts with a machine, before the owner does

The stand-in for the game's Spine runtime (`tools/native-engine/modules/native_compat`, used by the container's native
engine **and** by Direct) is checked against the game's own runtime, the owner's installed `libspine_godot`, run by a stock
engine on lavapipe. No Steam, no GPU, no phone. Findings and numbers: `docs/research/render-check-1.md`.

## Run it

```
tools/render-check/run_local.sh --quick      # 16 skeletons, about 1 minute
tools/render-check/run_local.sh --full       # all 177 skeletons, every animation and ordered pair, about 2 minutes
tools/render-check/run_local.sh --full --update-baseline   # accept what this run found (local file, never committed)
```

Exit 0: nothing new beyond the baseline. 2: a new finding (the machine-readable `summary.json` is in
`$RC_WORK/runs/<stamp>/`, with `dump-report.md`, `render-summary.json` and `side-by-side/` PNGs). 3: a stage could not run.
Needs the game installed (never started), our engine (`RC_OWN_BIN`, built by `tools/native-engine/devloop/build.sh`),
python3 with numpy and pillow, a C++ compiler, xvfb and lavapipe. `RC_WORK` (default `~/projects/droiddeck/output/render-check`)
holds everything derived from the game; none of it goes into git, CI or an artifact.

## Pieces

| file | what |
|---|---|
| `harness/rc.gd` | one Godot script, run unchanged under the reference and our engine: dumps numbers (bones, slots, draw order, bounds, per-slot bounds, `get_global_bone_transform`) for setup pose, every animation, overlays and transitions; or renders frames |
| `sweep.py` | runs the harness in parallel chunks under both engines (`dump`, `render`, `extract`); kills lavapipe teardown hangs; reruns what a crash dropped |
| `compare.py` | ranks the differences (ATT, ORDER, SLOTB, BOUNDS, BONE, COLOR, API); baseline and exit code |
| `make_jobs.py`, `pixsweep.py`, `pixcmp.py` | which frames to draw, and the pixel comparison (stray / missing / differs) with a noise floor |
| `census/` | the feature census (`census.cpp` uses the stand-in's own loader), the support table, game feature counts (`game_features.json`, counts only) |
| `synth/` | `gen_synth.py` writes one tiny binary 4.2 skeleton per feature and combination (no game data); `golden/` holds what the game's runtime produced for them; `check_synth.py` is what CI runs |
| `nonspine/` | generated polygon, line, sprite and group scenes: unpatched stock engine against each canvas patch |
| `phone/phone_compare.py` | compares a phone screenshot's creature with the reference render (first version) |

## CI (`.github/workflows/render-check.yml`)

`core`: skeleton core tests, census of the synthetic rigs, every game feature has a synthetic rig. `engine`: builds the x86_64
engine (every patch, our modules), then `synth/check_synth.py` (numbers and frames against the goldens, fails on any
difference not in `synth/golden/known*.json`) and `nonspine/run.py`. Regenerate goldens on the lab desktop:
`synth/check_synth.py --update-golden`. Every entry of `known.json` is a bug of the stand-in; fixing one makes CI say so.

## What it cannot see

Shader effects and the game's own materials (the sweep draws with default materials), particles (the game's, not Spine's),
timing and frame pacing, anything the Mali driver does, premultiplied-alpha textures as the phone samples them, two-colour tint
(not drawn by the stand-in; not visible in the sampled poses), real input and UI. See the research note for the full list.
