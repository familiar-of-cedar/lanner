# Phrog Parasite: the stray worm at the top of the screen (issue #24, branch `fix/phrog-parasite`)

Marks: **VERIFIED** = measured here on the owner's installed desktop copy or in tests, **INFERRED** = reasoned, not
measured. No game data or imagery is in this repository; screenshots, extracted skeletons and the scan outputs are under
`output/phrog/` on the lab desktop (`rep/out0` stray, `rep/out_fixed` fixed, `ref/out` the game's own runtime).

## What it is (VERIFIED)

- The owner's screenshot shows one straight, horizontally lying, segmented worm piece under the top bar, above and left of
  the creature (about x 1445 to 1630, y 85 to 105 of 2424x1080).
- The Phrog Parasite skeleton (Spine 4.2.43 binary, 89 bones, 29 slots, 5 animations: `attack`, `cast`, `die`, `hurt`,
  `idle_loop`; 4 IK and 5 transform constraints, no path, physics or clipping) has a slot `extender` on bone `Extender` with
  **no setup attachment** and one mesh `worm 7` (the same worm art as the creature's `worm 7` tentacle). Only `attack` shows it:
  an attachment key `worm 7` at time 0.13 s and no key that hides it. `Extender` is a six-bone chain (`Extender`,
  `extender2` ... `extender6`) whose setup pose is a straight line 6 x 92.9 long, rotated 179 degrees (pointing left),
  placed at (143.6, 1002) in the `expansion` bone's space, the highest point of the rig. During `attack` the chain is
  keyed to swing out and to tuck back; nothing outside `attack` keys those bones.
- So the stray piece is the **`extender` slot's `worm 7` mesh drawn at the setup pose of the `Extender` chain**: straight,
  horizontal, pointing left, above the creature. Its length and position match the screenshot (rendered here at the same
  proportions, see `rep/out0/c_after.png`).

## Cause (VERIFIED)

`AnimationState::apply` (tools/native-engine/modules/native_compat/skel/skel.cpp) starts every pass from the setup pose for
bones, slot colours and constraint mixes (`reset_to_setup`), but did **not** reset slot attachments, deform, sequence frames
or the draw order. Anything an animation set in those therefore stayed after the animation was replaced. After `attack`
ended and `idle_loop` took over (INFERRED that the game queues it; any replacement shows the same), the bones of `extender` were back at setup (they are not keyed by
`idle_loop`) while the slot kept `worm 7`: a worm drawn at the unposed place.

The game's own runtime (spine-godot 4.2, `libspine_godot` from the install, run headless with the game's stock engine) does
not do this: after `attack` -> `idle_loop`, `hurt` or a mid-animation `set_animation`, the slot is back at its setup
attachment (none) and the bones at setup. `clear_tracks` alone holds the pose, a script's own `set_attachment` persists:
both unchanged by this fix.

It is not the batching patches: the picture is byte-identical with `canvas_poly_batch` on (`POLY_BATCH=256`) and
with the `perf/spine-buffers` pool (`POLY_POOL=1`, built from that branch) on or off, in the old engine; stock engine
output equals every arm. It is also not a missing Spine feature: the loader reports nothing unsupported for this skeleton.

Other leaks of the same kind in this skeleton (VERIFIED by `real_check`, before the fix): `cast` shows `hole1` and `hole2`
(no setup attachment) and keeps them afterwards; `attack`, `cast` and `hurt` leave their draw order behind.

## Reproduction off the phone (VERIFIED)

`output/phrog/rep` is a Godot project (not in git) that loads the game's pack with `load_resource_pack`, instantiates the
game's own `phrog_parasite_skel_data.tres` in our patched engine's `SpineSprite` (lavapipe, `devloop` binary built from this
repo) and renders `idle_loop` 0.5 s, `attack` once, `idle_loop`:

| Engine | After attack, idle | Result |
|---|---|---|
| `perf/spine-buffers` devloop build (same stand-in code), stock, `POLY_POOL=1`, `POLY_BATCH=256`, both | stray worm at the top | identical PNG in all four |
| this branch, stock and `POLY_BATCH=256` | none | identical PNG; idle and mid-attack frames equal the old build's |
| game's own Spine runtime (game's binary, GL, xvfb) | none | reference |

Reference, numerically: a headless script on the game's binary reads slot attachments and bone world positions each frame
(`output/phrog/ref/ref.gd`): `extender` holds `worm 7` from 0.13 s through the attack and is `none` right after.

## The fix

In `skel.h`/`skel.cpp`: `Slot::animated` (an animation set the attachment or sequence frame) and `Skeleton::draw_order_animated`
(a draw order timeline fired). `AnimationState::apply` (when it resets to setup, as before) now also clears every slot's deform
(it is only ever written by deform timelines, and the mixing blends from a zero base), puts slots flagged `animated` back to
their setup attachment and sequence frame, and restores the setup draw order if a timeline had changed it. A script's
`set_attachment` clears the flag, so manually set attachments survive animation passes that do not key the slot.
Files touched: `skel/skel.h`, `skel/skel.cpp`, `skel/tests/skel_test.cpp`, `skel/tests/real_check.cpp`. No patch, no renderer
or wrapper (`spine_compat.cpp`) change.

Tests: `test_animation_leaves_slots_at_setup` (synthetic rig, no game data; fails on the old core with 3 failures, passes now) covers
attachment, draw order, a crossfade, and script-set attachments. `real_check` (local, takes your own files) now plays every
ordered pair of animations and reports a leak if a slot the second animation does not key is not at its setup attachment, or the
draw order is not the setup one: Phrog Parasite 105 leaks before (many of them from `die`), 0 after.

## Does the stand-in agree with the game now? (VERIFIED, local)

For every ordered pair (A, B) of animations of every skeleton the game's runtime could load (132 skeletons, 6738 pairs; the
others have a single animation): play A once to its end, switch to B (mix 0), 10 frames at 1/60 s, then compare the list of
(slot, attachment name) and the draw order with our core's. Before the fix: **2255 attachment and 1283 draw order mismatches in
102 skeletons**; after: **0 and 0**. Tools: `output/phrog/ref/scan2.gd` (reference) and `output/phrog/tools/scan_attach.cpp`.

## Other skeletons that were affected (VERIFIED, from the same scan)

The pack has 169 skeletons. These differed from the game's runtime before the fix after a transition that does not start
from a death or explosion animation:

- Characters (6): defect, fool, ironclad, necrobinder, regent, silent.
- Effects (4): infested_boss_explosion, mecha_knight_shield, vine_shambler_vines_back, vine_shambler_vines_front.
- Monsters (74): see `output/phrog/scan/affected_ref.txt` for the full list (it includes phrog_parasite, axe_bot, mawler, myte,
  queen, kaiser_crab, haunted_ship, inklet, knowledge_demon, decimillipede 1 to 3, ceremonial_beast, sewer_clam, ...).
- 18 more monsters differ only after death or explosion animations (not visible in a fight in practice).

How much each one shows on the phone depends on the art; slash and swish overlays (`attack_swish`, `slash`), glows, arrows and
projectiles that an attack shows and no other animation hides are the visible kind, the draw order leak changes layering.

## Other Spine features the stand-in does not implement

A census of all 169 skeletons (`output/phrog/scan/census.txt`): IK in 95, transform constraints in 110 (24 local), path
constraints in 28, physics in 22, clipping in 35, sequences in 12, skin-required bones in 4, non-normal inherit in 111: all
implemented. The loader's own `unsupported` list is empty except **regent: relative transform constraints (approximated)**;
not touched here. Not compared with the game's runtime here: bone poses (only attachments and draw order), and the
multi-track overlay skeletons (`_tracks/...` animations) beyond what the pair test covers.

## Not done

- The phone's logs for the owner's session (needs the "Debugging tools" switch, a UI tap); not read.
- Engine on the phone: not tried. CI run (workflow `Native engine build`, dispatched on `fix/phrog-parasite`): see the issue comment.

## How to verify on the phone

Fight a Phrog Parasite (elite) for a few turns: after its attack animation no worm may appear at the top of the play area, and
the holes of its `cast` should not stay. Spot checks: any of the monsters above after an attack (swish/slash overlays gone after
the attack) and the characters after attack or cast (draw order, glows). To try the engine before a release: take `godot`
from the run's `native-engine-component` artifact (`zstd -dc native-engine.tar.zst | tar -x ./godot`), push it with the bench's
`--push-file` over `/root/.cache/droiddeck/native/native-engine-<N>/godot` (N is the engine the session reports), as in
`spine-buffers-1.md` ("Getting the engine onto the phone").
