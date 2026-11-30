# render-check 1: a machine that looks for graphics artifacts (branch `tools/render-check`)

Marks: **VERIFIED** = measured here (lab desktop, lavapipe, owner's installed copy, or CI), **INFERRED** = reasoned. No game files,
skeletons, atlases or imagery are in git, CI or any artifact; everything derived from the game is under `output/render-check/`
on the lab desktop. Tool and how to run it: `tools/render-check/README.md`.

## 1. Which paths use the stand-in, and what the reference is

- **The stand-in is one module**, `tools/native-engine/modules/native_compat` (`skel/` core, `spine_compat.cpp` Godot classes,
  `native_skeleton_2d.cpp`). It is compiled into the container's **native engine** and into **Direct**'s engine library
  (`docs/direct/engine-1.md`: "the clean-room Spine stand-in ... compiled into the library as a custom module"; the pck's three
  `.gdextension` entries are skipped). So both paths draw Spine with this code. The older Proton/FEX path runs the game's own
  `libspine_godot` translated by FEX and does not use it. (VERIFIED by reading; the engine builds are the same module list.)
- **Reference** (VERIFIED, no Steam): the game's own `libspine_godot.linux.template_release.x86_64.so`, loaded as a GDExtension by
  the game's own engine binary (`SlayTheSpire2`, copied to a scratch file; it is a stock Godot 4.5.1 mono build) with the game's pack
  mounted at run time (`load_resource_pack`). It loads headlessly and also renders on lavapipe (`--rendering-method mobile
  --rendering-driver vulkan`), the same renderer our engine uses here, so what differs is the stand-in, not the renderer. Two runs
  of the reference are byte-identical on all 3168 sampled frames (noise floor 0).
- Our side: the `devloop/build.sh` x86_64 build (all patches, our modules, no C#; the patches and the module are arch-neutral).
- The game ships **binary** 4.2 skeletons only. The stand-in's JSON loader is a reduced test loader (no transform, path or physics
  constraints), so synthetic rigs are written as binary (`synth/skelbin.py`; the reference runtime reads the same bytes, which
  validates the writer).

## 2. Feature census (VERIFIED)

`census/census.cpp` uses the stand-in's own loader on every `.spskel` in the pack (170 skeletons: 107 monsters, 18 backgrounds,
14 VFX, 7 rest-site, 6 character-select, 6 UI, 5 merchant, 3 map, 2 characters, 2 scene backdrops). Support is decided from the code
(`census_report.py`); the last column is the number of skeletons that show a pixel difference in the sweep (section 4) and
use the feature: a *correlation*, not a cause, because most skeletons use many features.

| feature | skeletons using it (of 170) | supported | note | with a pixel difference |
|---|---:|---|---|---:|
| `bone` | 170 | yes |  | 47 |
| `bone.inherit.noRotationOrReflection` | 28 | yes |  | 15 |
| `bone.inherit.noScale` | 100 | yes |  | 39 |
| `bone.inherit.noScaleOrReflection` | 9 | yes |  | 3 |
| `bone.inherit.normal` | 170 | yes |  | 47 |
| `bone.inherit.onlyTranslation` | 45 | yes |  | 25 |
| `bone.negative_scale` | 10 | yes |  | 1 |
| `bone.shear` | 10 | yes |  | 5 |
| `bone.skin_required` | 4 | yes |  | 1 |
| `slot` | 170 | yes |  | 47 |
| `slot.blend.additive` | 46 | yes | CanvasItem add | 15 |
| `slot.blend.multiply` | 3 | yes | CanvasItem MUL; frames match the reference on the synthetic rig and on the 3 game skeletons | 0 |
| `slot.blend.normal` | 169 | yes |  | 47 |
| `slot.blend.screen` | 2 | partly | drawn as additive (the canvas has no screen blend) | 1 |
| `slot.two_color_tint` | 4 | partly | dark colour is parsed and animated but never reaches the draw; no pixel difference seen at the sampled poses of the 4 skeletons | 0 |
| `attachment.clipping` | 36 | yes | CPU polygon clip (skel/clip.cpp) | 16 |
| `attachment.linked_mesh` | 5 | yes |  | 2 |
| `attachment.mesh` | 88 | yes |  | 32 |
| `attachment.mesh_weighted` | 140 | yes |  | 46 |
| `attachment.path` | 28 | yes | data for path constraints; not drawn (as in the reference) | 19 |
| `attachment.region` | 166 | yes |  | 47 |
| `attachment.sequence` | 12 | yes |  | 1 |
| `constraint.ik` | 96 | yes |  | 40 |
| `constraint.ik.compress` | 33 | yes |  | 15 |
| `constraint.ik.one_bone` | 39 | yes |  | 17 |
| `constraint.ik.softness` | 2 | yes |  | 1 |
| `constraint.ik.stretch` | 46 | yes |  | 24 |
| `constraint.ik.two_bone` | 81 | yes |  | 36 |
| `constraint.path` | 28 | yes |  | 19 |
| `constraint.path.position_mode.0` | 3 | yes |  | 1 |
| `constraint.path.position_mode.1` | 25 | yes |  | 18 |
| `constraint.path.rotate_mode.0` | 9 | yes |  | 8 |
| `constraint.path.rotate_mode.1` | 6 | yes |  | 5 |
| `constraint.path.rotate_mode.2` | 20 | yes |  | 13 |
| `constraint.path.spacing_mode.0` | 16 | yes |  | 14 |
| `constraint.path.spacing_mode.2` | 10 | yes |  | 8 |
| `constraint.path.spacing_mode.3` | 7 | yes |  | 2 |
| `constraint.physics` | 22 | yes | spring model; timing dependent | 15 |
| `constraint.skin_required` | 3 | yes |  | 1 |
| `constraint.transform` | 111 | yes |  | 44 |
| `constraint.transform.local_absolute` | 24 | yes |  | 8 |
| `constraint.transform.world_absolute` | 109 | yes |  | 42 |
| `constraint.transform.world_relative` | 1 | partly | loader: relative transform constraints (approximated) | 2 |
| `timeline.alpha` | 25 | yes |  | 10 |
| `timeline.attachment` | 137 | yes |  | 45 |
| `timeline.deform` | 97 | yes |  | 38 |
| `timeline.draw_order` | 104 | yes |  | 42 |
| `timeline.event` | 64 | yes |  | 29 |
| `timeline.ik` | 73 | yes |  | 33 |
| `timeline.inherit` | 24 | yes |  | 13 |
| `timeline.path_mix` | 2 | yes |  | 2 |
| `timeline.path_position` | 13 | yes |  | 10 |
| `timeline.path_spacing` | 7 | yes |  | 4 |
| `timeline.physics_mix` | 18 | yes |  | 15 |
| `timeline.physics_setting` | 14 | partly | all settings except the physics reset key | 11 |
| `timeline.rgb` | 19 | yes |  | 8 |
| `timeline.rgba` | 132 | yes |  | 40 |
| `timeline.rgba2` | 3 | yes |  | 0 |
| `timeline.rotate` | 158 | yes |  | 47 |
| `timeline.scale` | 160 | yes |  | 47 |
| `timeline.scale_x` | 45 | yes |  | 17 |
| `timeline.scale_y` | 45 | yes |  | 18 |
| `timeline.sequence` | 12 | yes |  | 1 |
| `timeline.shear` | 136 | yes |  | 46 |
| `timeline.shear_x` | 6 | yes |  | 1 |
| `timeline.shear_y` | 7 | yes |  | 1 |
| `timeline.transform` | 85 | yes |  | 36 |
| `timeline.translate` | 160 | yes |  | 47 |
| `timeline.translate_x` | 118 | yes |  | 45 |
| `timeline.translate_y` | 117 | yes |  | 45 |
| `animation` | 170 | yes |  | 47 |
| `curve.bezier` | 165 | yes |  | 47 |
| `event` | 66 | yes |  | 29 |
| `skin` | 170 | yes |  | 47 |
| `skin.multiple` | 29 | yes |  | 6 |
| loader reports: relative transform constraints (approximated) | 1 | partly | regent |

Reading it: the stand-in implements every feature the data uses, with three honest exceptions (regent's relative transform
constraints, "approximated" by the loader; the dark colour of two-colour tint, parsed and animated but never drawn; the physics
reset key). Where the sweep still finds differences is *behaviour* inside implemented features: path constraints (19 of 28
skeletons show a pixel difference), physics (15 of 22), screen blend (1 of 2: drawn as additive), clipping (16 of 39), IK stretch
and compress (24 of 49 and 15 of 35), the `noRotationOrReflection` inherit mode (15 of 30). So the census alone predicts
*where* to look (path, physics, clipping, IK variants) but not *whether* it is wrong.

## 3. The sweep (VERIFIED)

`run_local.sh --full`: every skeleton, setup pose, every animation sampled at 0, 25, 50, 75, 99 and 130 % (130 % = the loop wrapping),
the multi-track overlays (`tracks/...` on track 1 over the main loop), and **every ordered pair of animations** (A played to its end,
then B, state 10 frames later), at a fixed step of 1/60 s, in both runtimes, then compared:

| check | what is compared | catches |
|---|---|---|
| ATT | the attachment each slot shows | a stray or missing piece (the Phrog Parasite worm) |
| ORDER | the draw order | layering leaks |
| BONE | bone world transforms (position, and the matrix scaled to 100 units) | wrong constraint results, inherit modes |
| SLOTB | world bounds of each slot (isolated with `get_bounds()`), and slots present on one side only | one segment far from the creature |
| BOUNDS | the skeleton's `get_bounds()` | what the game uses to place UI and death VFX |
| COLOR | slot colours | tint timelines |
| API | `get_bounds()` and `get_global_bone_transform()` flat in one runtime and moving in the other | see section 5 |
| pixels | frames at 0, 50, 99, 130 % plus flagged transitions, both engines on lavapipe: stray / missing / differs | everything above that reaches the screen, plus blending and clipping |

Distances are reported as "px at 600": the distance as a share of the skeleton's own size drawn 600 px tall. Tolerance 1 px. The
frame comparison blurs 1.2 px and calls a frame different above mean difference 2.0 or 2 % of the creature's pixels, a stray piece
above 40 pixels more than 6 px from anything the reference draws. The noise floor from two reference runs is 0, so these are
judgement thresholds, not noise limits: the frames judged "same" have a mean difference between 0.0 and 1.9.
Time: **about 2 minutes** for the whole sweep (177 skeletons, 3168 plus 1056 renders per engine), 1 minute for `--quick`.

### Acceptance test: the Phrog Parasite on the unfixed tree (VERIFIED)

On `direct/lab8` (the tree before `fix/phrog-parasite`) the sweep flags it, both ways:

- numbers: slot `extender` shows `worm 7` in the stand-in and nothing in the reference after `attack -> cast`, `-> die`, `-> hurt`,
  `-> idle_loop` (4 samples each), `hole1`/`hole2` after `cast -> ...`, the draw order after `attack`/`cast`/`hurt`, and 28 more
  attachment groups after `die`. The skeleton bounds differ by 500 to 950 units in the same samples (the stray piece is outside
  the creature).
- pixels: `attack -> idle_loop` (0.1 s after the switch) is `stray`: 1206 pixels drawn where the reference has nothing, the worm
  lying horizontally above the creature, as in the owner's screenshot. Single animations never showed it.

On the fixed tree (`25da1c9ed` and the two doc commits, cherry-picked here) there is **no transition finding for any skeleton**:
ORDER 136 -> 0 groups, ATT 2989 -> 1036 groups (all 1036 remaining ones are at the loop-wrap sample, see below).

### What it finds on the current tree (fixed Phrog Parasite) (VERIFIED)

177 skeletons compared; 3771 finding groups (BONE 898, SLOTB 1162, ATT 1036, API 509, BOUNDS 157, COLOR 9); **47 of 177 skeletons
show a pixel difference** (38 at sampled poses, 9 more only at the wrap sample). Ranked, worst first:

1. **`queen` attack**: the stand-in's arm chain diverges numerically (bone `arm_node_32` reaches about -4.6e6, -1.2e7 at 2.5 s; the
   reference stays within about 6000 units), pieces fly off. INFERRED cause: the two path constraints of this skeleton (the numbers are VERIFIED). The frame at 50 % is `stray`/`missing` (4696
   pixels missing). Worst finding by far.
2. **`sludge_spinner`**: a long thin black line (INFERRED: a tail driven by one of its two path constraints) is drawn by the stand-in in every
   animation (`stray` in all 16 frames, 500 to 1000 pixels), absent or short in the reference. Path constraints with rotate mode
   `chain` / `chainScale` and spacing `length` / `percent`.
3. **`guardbot` cast**: a grid that the reference clips to the hologram shape is drawn unclipped across the area (11267 stray
   pixels). A clipping attachment is not applied (or applied to the wrong slot range) in this animation (INFERRED from the picture and the census: 2 clipping attachments). Also `exoskeleton`,
   `decimillipede_back` (clipping + path).
4. **`characterselect_defect`**: the dark blobs of the reference are drawn as white glows (mean difference 88): screen blend drawn as
   additive. Visible on the character-select screen.
5. **`thieving_hopper`**: `get_bounds()` includes about 15000 units that the reference's does not (INFERRED: the stand-in counts slots or attachment types the
   reference's bounds ignore); bounds are what the game uses for death VFX placement. 79 bounds groups.
6. `eye_with_teeth`, `fool` (die, block), `exoskeleton` (hurt), `vantom`, `test_subject`, `ceremonial_beast`, `seapunk` (36 bone
   groups over 50 px): path/physics/IK differences of 1 to 10 % of the creature.
7. Bone-level IK differences are everywhere (IK stretch/compress/softness; 24 of 49 skeletons with stretch): typically a foot that
   the reference plants and the stand-in slides by 2 to 9 units (`axebot`, `assassin_ruby_raider`); small on screen.
8. **Loop wrap**: 1036 attachment groups differ at 130 % of an animation: after the loop wraps, the stand-in shows a different
   attachment set than the reference for slots keyed late in the loop (cause INFERRED: attachment timelines at the wrap; all in animations the game may loop). Visible in 9 skeletons
   at the wrap frame only (`byrdonis`, `frog_knight`, `gremlin_merc`, `knowledge_demon`, `skulking_colony`, `the_forgotten`,
   `thieving_hopper`, `tough_egg`, `vantom`): a one-frame flicker per cycle at worst; not yet seen on the phone.

Not compared with a verdict: dark colour of two-colour tint (the stand-in has no accessor; visually invisible in the sampled poses).
Causes are not established for items 1 to 3 beyond the feature they correlate with; each has a reproducible frame under
`output/render-check/work/render-all-fixed/sbs/` (not in git).

## 4. Game-facing API check (VERIFIED, section of the sweep)

The game's whole Spine surface is a narrow list (decompiled `MegaSpine` bindings in `output/direct/mono-init/src`): skeleton
`find_bone`, `find_slot`, `get_bounds`, `get_data`, `set_skin`, `set_skin_by_name`, `set_slots_to_setup_pose`; bone `get_data`,
`set_rotation`, `set_scale_x/y`; sprite `get_animation_state`, `get_skeleton`, `get_global_bone_transform`, materials,
`new_skin`; animation state `set_animation`, `add_animation`, `add_empty_animation`, `get_current`, `apply`, `update`,
`set_time_scale`; slot node `get_normal_material`. Only two return geometry used for placement:

- `get_bounds()`: `NMonsterDeathVfx` (death effect rectangle) and `NLogoAnimation` (logo scale and position);
- `get_global_bone_transform(name)`: `NSpineSpriteBoneFollower` (the form VFX: void, reaper, echo, serpent) and `SpineBoneNode`
  nodes in scenes (295 follow nodes, 45 drive nodes in 33 creature scenes).

The check calls both across every animation of every skeleton (the sprite placed at a non-trivial position, scale and rotation) and
flags a value that is flat in one runtime (range under 0.5 units) and moving in the other (over 2 units). Result: **509 groups in 45
skeletons**: 246 flat in the reference and moving in the stand-in, 231 the reverse, 32 where `get_bounds()` is empty in one runtime
and not the other. Bounds: 264 groups; bone origins: 245. Examples: `axebot` attack `toe_l` origin y range 0.03 (reference) against
9.1 (stand-in, the foot slides); `thieving_hopper`, `vine_shambler` (57), `test_subject` (42), `slimed_berserker`, `the_obscura`.
The dominant cause is IK foot planting, the second the bounds definition (INFERRED: the stand-in counts bounding boxes, clipping and other
attachments the reference leaves out). No evidence either way about the intent icon: it is a plain `Marker2D` with its own bob (lead's
note), and its position does not come from Spine.

### SpineBoneNode drive mode (the open lead) (VERIFIED)

Not a bug. In the real scene flow (the Terror Eel's own `terror_eel.tscn` instantiated, `HeightControl` a child of the sprite,
`bone_mode = 1`) the reference and the stand-in agree: frame 0 shows the bone at its setup position (2500, 0), from frame 1 the
bone sits at the node's position (2440, -20) in both, `height_container` identical at (0, 80), headless or on a GL window. The
earlier headless difference came from the harness building the node in code after the sprite was in the tree (a different call
order); with the scene's own order the reference drives the bone too. Probe: `output/render-check/proj-drive-*` (not in git).
Only the Terror Eel scene was run, not all 33.

## 5. Beyond Spine (VERIFIED)

`nonspine/run.py`: four generated scenes (polygons with vertex colours and UVs, circles, arcs, anti-aliased polylines, `Line2D`
with joints/caps/gradient/tiled texture, `Polygon2D`, overlapping sprites with add/multiply blend, nine-patch panels, labels,
`CanvasGroup`, `clip_children`), drawn by the **unpatched stock engine** and by our engine with every patch off, then with
`POLY_BATCH`, `REORDER`, `TEXTURE_SLOTS`, `QUAD_MERGE`, `GROUP_HOIST` and all of them. Our engine with patches off equals stock
to the byte; reorder, slots and quad are byte-identical; polygon batching and hoisting differ by at most 2 steps of 255 (the CI
gate's rule is 3). 13 seconds. The patches do not change a pixel on these scenes. (`canvas_poly_pool` is on
`perf/spine-buffers`, not in this tree; its own byte-identical check is `devloop/polypool.sh`.)

## 6. On-phone frames (first version; no phone work)

`phone/phone_compare.py FRAME --ref-black A.png --ref-white B.png`: the reference is rendered twice (clear colour black and white,
`RC_CLEAR`) to recover its silhouette without engine changes; it finds the creature in the frame by masked normalised
cross-correlation of gradient magnitude over scales (0.15 to 1.2, then refined), fits per-channel gain/offset inside the
silhouette and reports the share of silhouette pixels that differ (`interior_bad_frac`), plus the edge energy in a ring around it.
Measured on desktop-made "phone frames" (our render composited on a cluttered background at scale 0.8, JPEG quality 55, a UI box
and text over the creature):

- finds the creature at the right scale and place (scale 0.8001 recovered, score 0.80), interior mean difference 4.4/255, 0 % bad;
- a frame of a different pose or time is reported `not found` (score 0.27 to 0.31): the useful signal is "the pose is not the
  reference's";
- **it does not see the stray worm**: the ring metric is 0.0346 for the stray frame and 0.0336 for the clean one (background
  baseline 0.017). A thin stray piece does not stand out from JPEG edges and background clutter, and on real battle backgrounds it
  would be worse. Stray detection belongs to the desktop sweep, which sees the whole frame against nothing.

What it needs from the bench: the **skeleton key, the animation (or A to B transition) and the animation time at the capture**
(plus the track for overlays); within about 1 frame (17 ms) for fast animations, otherwise render the reference at t +- 0.1 s and
take the best. The stand-in cannot log that today; a one-line log from `SpineSprite` (key, animation, track time, every N frames;
the bench correlates it with the screencap timestamp) is the missing piece. Resolution and creature scale are free. Reliable for
"is this the right pose/time and are the interior pieces there", unreliable for extra pieces.

## 7. CI (workflow `render-check.yml`)

- `core`: skeleton core host tests; the census tool compiles against the stand-in loader and loads all 43 synthetic skeletons
  with no error; every one of the 75 features the game's data uses (`census/game_features.json`: counts only) has a synthetic rig.
- `engine`: builds the x86_64 engine (every patch, our modules; scons cache keyed on the patches and the module) and runs
  `synth/check_synth.py`: the 43 synthetic skeletons (setup, every animation, every ordered pair, overlays) dumped by the stand-in
  and compared with goldens the game's runtime produced for them (`synth/golden/ref.jsonl.gz`, 26 KB; 65 frames at 256 px,
  `golden/png`, 344 KB in all). It fails on any finding group not in `golden/known.json` (121 groups: every one a stand-in bug,
  such as IK stretch/softness, path tangent/proportional, `noRotationOrReflection`, screen blend, world-relative transform
  constraints, bounds of bounding boxes) and any frame not in `known_png.json` (19 frames). Then `nonspine/run.py`.
  CI runs: `46503868683` (cold scons cache: `core` 1 min, `engine` 16.5 min of which the engine build 15.4 min, the synthetic check 13 s,
  the non-Spine scenes 14 s; green on the first run) and `46507755268` (warm cache, green). A negative control: the same
  `check_synth.py` against the engine from before the Phrog fix exits 2 (8 new finding groups, 46 new frames), so the gate does
  fail when the stand-in regresses (VERIFIED locally; CI itself has not been shown a failing change).
- Nothing in either job reads game data. Goldens regenerate with `check_synth.py --update-golden` on the lab desktop.

## 8. What the tool cannot see

- **Shader effects and materials**: the game's own materials and shaders are not loaded; every skeleton is drawn with the default
  material. A wrong blend material, a missing glow shader or a wrong premultiplied-alpha handling in a game material would pass.
  (Blend *modes* are covered; screen is wrong and was caught.)
- **Particles and everything that is not a skeleton**: the game's GPUParticles, trails, UI, fonts, card art.
- **Timing-dependent glitches**: the sweep steps a fixed 1/60 s; it does not see hitches, frame pacing, an animation started a
  frame late, event ordering (`AnimationEvent` sounds), or the order in which the game calls `set_animation`/`add_animation`
  (queued transitions, crossfades with mix times other than 0 are not swept; the game's mixes would need its own
  `animation_mixes`, which the sweep zeroes).
- **Things only the Mali driver does**: precision, texture formats (the phone uses ASTC/ETC2 where lavapipe uses BC), Vulkan
  driver bugs, the bridge. The renderer here is lavapipe on both sides.
- **Physics that depends on real frame times**: spring constraints are sampled at a fixed step; the game steps with real deltas.
- **Skins and runtime-composed skeletons** beyond the default skin (the game builds skins at run time, `new_skin`); not swept.
- **Scene composition**: z-order against other nodes, `SpineSlotNode` children, `SpineBoneNode` follow nodes (only Terror Eel
  drive checked), the intent icon.
- Two-colour tint's dark colour (not exposed by the stand-in, invisible at the sampled poses).

## 9. Reproduce

```
tools/render-check/run_local.sh --full                    # 2 minutes
tools/render-check/synth/check_synth.py                   # what CI runs, 10 seconds with an engine at hand
tools/render-check/nonspine/run.py
```
