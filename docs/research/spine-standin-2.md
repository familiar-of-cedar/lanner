# Spine stand-in 2: making the stand-in match the game's own runtime (branch `fix/spine-standin-2`)

Marks: **VERIFIED** = a reduced rig or measurement showed the cause and the fix cleared it; **INFERRED** = reasoned from which
features a skeleton uses, and the fix cleared the finding but no reduction isolated the cause. No game data, skeleton, atlas or
frame is in git, CI or any artifact: the sweep numbers come from the owner's installed copy through `tools/render-check` and live
under `output/render-check/` on the lab desktop. The synthetic rigs and their goldens (made by the game's runtime from made-up
numbers) are the only committed artefacts.

Oracle: `tools/render-check/run_local.sh --full` (177 skeletons, every animation and ordered pair) and the 49 synthetic rigs
(`synth/check_synth.py`, what CI runs). Baseline = branch `tools/render-check` as built (`engines/own-fixed`, run
`20261130-124227`); after = this branch (run `20261130-132529`).

## How the clean-room line was kept

The stand-in had been written without reading any runtime and then fitted to a few skeletons. This note's fixes were written
after reading the official runtime source for the game's Spine version (spine-runtimes 4.2 branch, spine-cpp; the licence allows
reading) for **what it computes**: the order of work, the formulas and the special cases. The code in `skel/skel.cpp` is our own:
different structure (one update list of `{kind, index}` items, member functions on our `Skeleton`, our names, our scratch
buffers), written from the maths and checked number by number against the game's runtime on the synthetic rigs and the real
sweep. No function was pasted or transliterated line by line; where the maths is a fixed recipe (the path curve length
subdivision constants, the two-bone IK cases) the numbers are the recipe's, which cannot be anything else. The header comment of
the new section says so. The earlier "no runtime source consulted" line in the file headers is no longer true and was changed
to say what was read and why.

## Results

| | baseline | after |
|---|---:|---:|
| finding groups, all 177 skeletons | 3771 | 37 |
| by kind: BONE | 898 | 29 |
| ATT | 1036 | 0 |
| SLOTB | 1162 | 2 |
| API (flat vs moving) | 509 | 0 |
| BOUNDS | 157 | 5 |
| COLOR | 9 | 1 |
| skeletons with any finding | 121 | 38 |
| frames differing (4224 compared): differs / stray / missing | 111 / 98 / 21 | 0 / 3 / 0 |
| skeletons with a pixel difference | 47 | 1 (`ovicopter`, 3 frames, mean difference 0.1 of 255) |
| synthetic rigs | 43 | 49 |
| `golden/known.json` (accepted groups) | 121 | 1 |
| `golden/known_png.json` (accepted frames) | 19 | 0 |

All 37 remaining sweep groups and the one accepted synthetic group are one thing (section "What remains").

## Per item

### Update order (the cache), checked first

**VERIFIED** as the largest single cause. The old code updated every bone, then applied constraints in data order, each followed
by "recompute every bone from the first constrained index", and saved and restored the pose around it. The game's runtime keeps
two sets of local values (the pose the animation wrote, and the applied values the world matrix is built from), copies pose to
applied each frame, and walks one list in which bones and constraints are interleaved by **dependency**: constraints are visited
in `order` (0, 1, 2, ...), each first sorts in what it needs (target, constrained bones and their parents, a path attachment's
bones), is added, then marks the children of the bones it moved as needing another update. Rebuilt in `Skeleton::rebuild_cache`
(also on `set_skin`, with skin-required bones and constraints). `Bone` gained the applied values; nothing is saved or restored per
frame. One cache walk cleared, by itself, 3771 -> 1224 groups in the first full sweep together with the constraint maths below.

### 1. `queen` attack (arm chain diverging to -4.6e6)

Cause **INFERRED**: the old pipeline re-solved the 20-bone chain of two path constraints and the IK chains in data order with a
chord-table path model; the weighted path's control bones are children of bones the first path moved, so each solve fed the next.
A reduced rig (two path constraints over one 20-bone chain, percent spacing, chain scale) did **not** reproduce the blow-up on
the old code (it showed 0.1 unit differences), but it exposed a real bug in the new path code (curve range of non-constant-speed
paths, below), and is kept as `constraint_path_two_chainscale_20`. Fix: the update cache plus a faithful path constraint
(`apply_path`, `path_positions`: all spacing, position and rotate modes, constant speed or stored lengths, closed paths, the
extension past either end). `queen`: 33 ATT / 6 BONE / 2 BOUNDS / 54 SLOTB groups -> none.

### 2. `sludge_spinner` stray line

Cause **INFERRED** (same path-constraint model; 2 path constraints). Fix: as item 1. 37 groups -> 2 (`breathe4` bone and bounds
after an A -> B transition, section "What remains"); the stray line is gone from the frames.

### 3. Clipping (`guardbot`, `exoskeleton`, `decimillipede_back`)

**VERIFIED.** `guardbot`'s clipping attachment on slot `shield_clipping` names **itself** as its end slot (printed from the
file: slot 11, end 11). The game's renderer starts a clip at a clipping slot and never ends a clip on that same slot, so the clip
runs to the last slot and clips the grid. We ended the clip right after starting it. Fix: a clipping slot never ends a clip
(`SpineSprite::_draw_skeleton`). Rig `attachment_clipping_end_self`. `get_bounds()` also had to follow the draw order and clip
(rig `attachment_clipping`, previously 4 accepted API groups). `guardbot` 11 groups, `exoskeleton` 24, `decimillipede_back` 82 ->
none; the `guardbot` cast frame (11267 stray pixels) is identical.

Reduction note: `combo_clipping_weighted_mesh` stayed accepted until its clip polygon was moved 0.7 units off the mesh's grid
lines. With a clip edge exactly on a mesh edge the game's clipper (strict inside tests, and "fewer than 3 points: keep the whole
triangle") draws the touching triangles unclipped; ours clips them. That is measure-zero in real data and was not copied.

### 4. `characterselect_defect` (dark blobs as white glows)

**VERIFIED** by a flat-colour experiment (8 rigs, ball texture, source (0.5, 0.5, 0.5, 1) over backdrop (128, 128, 160)): the
game's runtime draws a `screen` slot as `backdrop - source` (the canvas's **subtract** blend), result (28, 28, 60); additive gives
(228, 228, 255). So the stock game shows dark blobs; "more correct" screen would be wrong against the reference. Fix:
`BLEND_MODE_SUB` for screen. Rig `slot_blend_screen` (accepted frame) now matches; the three `characterselect_defect` frames
(mean difference 88) are identical.

### 5. `thieving_hopper` bounds and the API check (509 groups)

**VERIFIED.** `get_bounds()` counted every slot's vertices, including path, point, bounding-box and clipping attachments (the
`thieving_hopper` extra 15000 units is probably such an attachment: INFERRED) and slots of inactive bones, and ignored clipping. The game's counts
only the drawn region and mesh attachments of active bones, walking the draw order with the clipper. Rewritten
(`SpineSkeleton::get_bounds`). Together with the IK foot planting (item 6) the API check went 509 groups / 45 skeletons -> 0.

### 6. Path, physics and IK

**VERIFIED** per piece by the synthetic rigs (every one of the 43 old rigs' constraint groups is gone):
- **IK** one and two bone, stretch, compress, softness, uniform: rewritten (`ik_one`, `ik_two`), including the non-uniform scale
  ellipse case and the "child's x axis" geometry. The 2 to 9 unit foot slides (`axebot`, `assassin_ruby_raider`) were the old
  law-of-cosines solver with lengths measured from the current pose.
- **Transform constraints**: local/world, relative/absolute, all four, including the reference's own quirk that absolute local
  shear writes the pose (kept; stock look). `constraint_transform_world_relative` (item 8's `regent`) is exact now.
- **Path**: see item 1. Bug found by a rig: for non-constant-speed paths the stored lengths run one entry past the curve count,
  my first clamp stopped one curve early (`constraint_path_two_chainscale_20`).
- **Physics**: the fitted point-tip and "model 2" angle models are replaced by the runtime's own spring (translate, rotate/shear,
  scale; reset, update and pose passes; limit, inertia, wind and gravity relative to the reference scale; steps from the skeleton
  clock). `physics_translate` follows it.
- **Quirk matched, not corrected** (`frog_knight` hanky bones, rigs `constraint_physics_child_first_onlyTranslation` and `_noScale`):
  the game's skeleton is y-down (scale y -1). When a bone is updated again after a constraint changed its applied values (child
  constraint ordered before its parent's), the runtime rebuilds the applied values from a matrix with the y row negated and mixes it
  with some that are not, so an only-translation bone comes out mirrored and a no-scale bone turned. `update_applied` does the
  work on negated copies and gives the same numbers.
- Bones nothing updates (skin-required, skin off) keep the game's untouched identity, which in our y-up space is `d = -1`
  (`skins_skin_required_bone`, previously accepted).
- Timelines of inactive bones and constraints are skipped (colour, deform, sequence, IK, transform, path), as in the runtime
  (`paels_legion` colours).

Skeletons named in the brief: `eye_with_teeth`, `seapunk`, `vantom`, `ceremonial_beast`, `axebot`, `assassin_ruby_raider`,
`gremlin_merc`, `skulking_colony`, `exoskeleton`, `knowledge_demon`: all groups cleared (`test_subject` 147 -> 2, `fool` 93 -> 6,
see "What remains").

### 7. Loop wrap (1036 attachment groups)

**VERIFIED.** The runtime's lowest track sets a slot back to its **setup attachment** when the animation time is before an
attachment timeline's first key. At a loop wrap the time is back before the first key, so slots keyed late in the loop show
nothing again. We skipped the timeline and relied on the per-frame reset, which the harness's (and any script's)
`set_attachment` defeats by clearing our "animated" flag. Fix: `MixBlend::First` for track 0 and the setup-attachment restore
(`apply_animation`). Rig `timeline_attachment_draworder_event` (previously 1 accepted group): `ATT` 1036 -> 0 in the whole sweep.

### Found on the way (all by diffing against the runtime)

- A bezier key evaluated at **exactly its key time** takes the first curve sample, not the key value (steep curves with a negative
  control x, `cubex_construct`, `paels_legion`): rig `timeline_bezier_key_time_clamp`.
- Slot colours set by a timeline are clamped to 0..1 (a bezier overshoot gave alpha -0.94): same rig.
- Physics **reset** timelines (type 8, keys only) are read and applied (`constraint_physics`, animation `resetkey`).

### 8. Known approximations

- Relative world transform constraints: exact now (item 6).
- Physics reset key: implemented, matches the runtime on the synthetic rig. (No skeleton in the installed game's pack failed to
  load for it, so the "14 skeletons" of the census note were not found in the pack's timelines; unchanged census text.)
- **Two-colour tint dark colour: not done.** The canvas items have one colour per vertex and the stand-in's materials are
  `CanvasItemMaterial`; drawing the dark colour needs a shader and a second vertex colour. No pixel difference was seen at the
  sampled poses of the 4 skeletons. Left for its own item.

## What remains (and why)

All 37 sweep groups and the one accepted synthetic group, one reason: **an ordered pair of animations at mix 0 keeps stale values
in the runtime and resets them in the stand-in.**

- Synthetic: `COLOR|slot_two_color_tint|s||||T`: after `tint` (light colour 0.5, 0.75, 1) the runtime plays `alpha` and keeps the
  light colour (0.502, 0.753, 1.0, alpha 0.883); ours returns to white. VERIFIED by reading `AnimationState::apply` /
  `applyMixingFrom`: the new entry's first frame applies the old entry's timelines at full weight for properties the new entry does
  not key, and nothing resets them afterwards. The stand-in resets the whole pose to setup every frame (`reset_to_setup`) so keys
  never leak between animations, which equals the runtime once a non-zero mix has finished (what the game uses) and differs for the
  harness's mix of 0.
- Sweep (37): 29 BONE, 5 BOUNDS, 2 SLOTB, 1 COLOR, in `aeonglass`, `owl_magistrate`, `byrdine`, `infested_purifier`,
  `decimillipede_middle`, `fool`, `twig_slime_s`, `sludge_spinner`, `test_subject`, `regent`, `necrobinder`, `gas_bomb`, `fat_gremlin`,
  `snapping_jaxfruit`, `infested_prism`: every one is an `A -> B` transition (bone or constraint keyed in A, not in B), except
  `fool` hurt @0.75s, `fat_gremlin` hurt_awake @0.5s and `test_subject_burn_front` (0.002 unit): physics bones whose state depends on
  the same stale values from earlier samples. INFERRED for these three. Turning the reset off alone made everything worse (it is
  an experiment, not a fix: the runtime's blends, "first frame" rules and hold modes are needed), so the fix is a port of the
  animation state's apply (timeline modes, mixing-from) and is the next squad's job.
- `ovicopter` (3 frames, mean difference 0.1 of 255, 1613 / 978 / 771 pixels): bones, colours, attachments and bounds are equal to
  0.001; INFERRED sub-pixel mesh or deform arithmetic at the translucent wing edges. Not visible.
- Two-colour tint dark colour (item 8).

## Performance (host benchmark, `skel/tests/bench_update.cpp`, -O2, one core, microseconds per frame)

The skeleton update is animation apply + `update_world_transform`. Same animation (the first in the file), 4000 frames after a
300 frame warm-up, best of 5. Old = `tools/render-check` head, new = this branch.

| skeleton | bones / ik / transform / path / physics | apply old -> new | world transform old -> new | total old -> new |
|---|---|---:|---:|---:|
| `seapunk` | 265 / 2 / 7 / 0 / 218 | 17.2 -> 22.1 | 642.2 -> 29.1 | 659.4 -> 51.2 |
| `soulnexus` | 279 / 3 / 4 / 17 / 0 | 2.8 -> 2.7 | 97.4 -> 18.4 | 100.2 -> 21.1 |
| `queen` | 257 / 4 / 1 / 2 / 0 | 10.3 -> 10.6 | 45.2 -> 10.9 | 55.5 -> 21.5 |
| `fool` | 124 / 2 / 8 / 0 / 46 | 4.9 -> 5.1 | 76.2 -> 8.3 | 81.1 -> 13.4 |
| `ironclad` | 86 / 6 / 0 / 0 / 0 | 3.3 -> 3.4 | 8.3 -> 1.8 | 11.6 -> 5.2 |

Why faster: no pose copy and restore per frame, no repeated recompute of all bones after each constraint, no per-sample path
table, one cache walk. One cost went up: the animation apply of `seapunk` by 4.9 microseconds (218 physics constraints with many
global setting timelines, and the per-timeline checks that bones and constraints are active); a tried hoist of the key count made
it slower (inlining), so it was left. The ARM numbers of the "Native engine bench" workflow measure the engine, not the skeleton
update; its run id is in the final report.

## Tests and tools

- `skel/tests/run_tests.sh` host tests pass (the old "chord table" path test and the fitted physics expectations were replaced by
  checks on what the runtime does).
- `skel/tests/bench_update.cpp` (no game data: reads the file you give it).
- 6 new synthetic rigs + 1 extended: `attachment_clipping_end_self`, `timeline_bezier_key_time_clamp`,
  `constraint_order_transform_before_ik`, `constraint_physics_child_first_onlyTranslation`, `..._noScale`,
  `constraint_path_two_chainscale_20`; `constraint_physics` (reset key), `skins_skin_required_bone` (colour on an inactive bone);
  `skelbin.py` writes physics reset keys; two rigs fixed (`transition_attachment_draworder_leak` had attachment keys that differ from
  their names, `combo_clipping_weighted_mesh` moved off the mesh grid lines).
- `golden/known.json` 121 -> 1, `known_png.json` 19 -> 0. Remaining entry and reason: `COLOR|slot_two_color_tint|s||||T` (stale
  colour after a mix-0 transition, above).
