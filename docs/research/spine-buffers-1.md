# Spine buffers 1: pooled 2D polygon buffers, and freeing memory late (branch `perf/spine-buffers`)

Two changes from lab 3's findings (`docs/research/mali-10a-lab-3.md`), written without the phone. Both are behind
switches that default to off. Marks: **VERIFIED** = measured here (lavapipe, unit tests, CI), **INFERRED** =
reasoned from lab-3's phone numbers, **NOT DONE** = needs the phone.

## 1. Per-frame Vulkan buffers from 2D polygons

### What the engine creates per polygon per frame (VERIFIED by reading Godot 4.5.1, and by counting)

Every `canvas_item_add_polygon`, `add_triangle_array`, `add_polyline`, `add_circle`, `draw_colored_polygon`, Line2D
segment and so on ends in `RendererCanvasRender::Polygon::create`, which calls
`RendererCanvasRenderRD::request_polygon`. That function (renderer_canvas_render_rd.cpp, about 230 lines) builds one
interleaved vertex buffer (position, then colour, UV and bone data when present) with `vertex_buffer_create`, a
vertex array that points at it (and at the engine's shared default buffers for the attributes the polygon lacks), and
for an indexed polygon an index buffer (`index_buffer_create`, UINT32) and an index array. The vertex *format* is
cached by `vertex_format_create`, so it costs nothing after the first polygon of a kind. There are no uniform sets
per polygon. `Polygon::~Polygon` (run when the canvas item is cleared or freed) calls `free_polygon`, which frees the
arrays and both buffers. An item that redraws every frame therefore makes and destroys its buffers every frame. The
vertex and index arrays are plain CPU records in `RenderingDevice`; only the buffers reach Vulkan.

Counted with the phone's call counter on lavapipe (the counter gained `vkCreateBuffer`/`vkDestroyBuffer` per frame):
**four `vkCreateBuffer` per indexed polygon** (the two buffers, and apparently a staging buffer for each one's initial
data; not traced further), four destroys. Spine stand-in: 6 polygons a frame gave 24 buffers; one Line2D, 4; twelve
`_draw` polygons (triangles, an anti-aliased polyline, a circle), 42. The Spine stand-in already sends one triangle
array per texture page and blend run (`spine_compat.cpp` `flush()`), so nothing there is left to merge.
**Lab-3's 15 to 30 `vkCreateBuffer` per frame therefore means about 4 to 8 polygons a frame, not 8 to 15; INFERRED**,
and with five Spine batches in a fight, most of them are Spine. Not covered, and measured: a moving **Polygon2D**
draws as a mesh surface (`mesh_clear` + `mesh_add_surface` every redraw in 4.5.1), which makes **six** buffers per
frame that this change does not touch. Whether the game has any is not known.

### Design chosen: an engine pool, patch `canvas_poly_pool.py` (option b), not a Spine-only mesh (option a)

- (a) A persistent mesh or `mesh_surface_update_*` per skeleton cannot follow a vertex count that changes per frame
  without recreating the surface, draws through the mesh path (different vertex format and shader variant, no per-vertex
  colour in the canvas polygon layout), and leaves the game's other polygons as they are. Spine's blend runs, clip
  masks, slot nodes and tint all live in `spine_compat.cpp`; moving them to a different draw path is the larger risk
  for a picture that must not change.
- (b) leaves the draw path alone: the same `TYPE_POLYGON` command, vertex format, pipeline and draw call; only where
  the bytes live changes. It also covers every other canvas polygon.

How it works (switch `DROIDDECK_NATIVE_CANVAS_POLY_POOL=1`; unset or anything else is stock):

- Two pools of fixed chunks: vertex chunks of 256 KiB, index chunks of 16384 indices (64 KiB). `request_polygon`
  bump-allocates the polygon's bytes (16-byte aligned) in the active chunk and copies them into the chunk's CPU shadow.
  The vertex array is created with the chunk buffer and the polygon's byte offset (`vertex_array_create` takes an offset
  per buffer; the format's own attribute offsets stay relative to it), the index array with the polygon's index offset
  (`index_array_create` already takes one; indices stay relative to the polygon's vertices because the vertex offset
  moves the fetch base).
- `canvas_render_items` first uploads each chunk's dirty range, one `buffer_update` per chunk that took polygons since
  the last call, before anything is drawn. Updating per polygon was tried first and made 22 barriers a frame (against
  stock's 4), one graph node per update; one upload per chunk brings barriers and copies back to stock's or below.
- `free_polygon` only releases the arrays and counts the chunk's live polygons down. A full chunk is retired; once its
  last polygon is freed and `RenderingDevice::get_frame_delay() + 2` frames have passed, it is reused from the start.
  A polygon that lives long (a static panel) pins only its own chunk. Chunks carry RenderingDevice's draw tracker
  (created without initial data), so the render graph also orders each upload against earlier draws of the chunk.
- Safety valves, all falling back to the stock path for that polygon: more than half a chunk, more than 64 chunks in
  a pool, a failed chunk creation. The census counts both kinds (`polygon pool on: N pooled and M stock polygons per
  frame, K chunks`); a log line every 10 s says the same without the census.
- Cost: 6 chunks in total in the test scene, 11.4 MB of bound buffers against 10.6 MB (+0.8 MB);
  chunks are never freed before exit, and the CPU shadow is 320 KiB per vertex-plus-index chunk pair.

Correctness considered, and what protects it: draw order and batching are unchanged (the patch only changes where the
bytes are); blend modes, clipping, masks and two-colour tint are in the canvas item and the Spine stand-in, not in the
buffers; a skeleton whose vertex count changes per frame gets exactly its bytes each frame; atlas pages are separate
polygons; a skeleton freed mid-frame releases its slot and the memory is not reused for several frames. The failure
that would show is stale or garbled Spine geometry, so the proof compares pixels at frames 30 and 600 (after chunks
have been recycled many times).

Both off by default: `DROIDDECK_NATIVE_CANVAS_POLY_POOL` is read once; the new experiment **`spine-pooled`**
(game-launch level) sets it in `droiddeck-native-godot` (`experiment_engine_env`) unless the variable is already set.
`canvas_poly_pool.py` is independent of `canvas_poly_batch.py` (applied in either order; both on is tested).

### Proof off the phone (VERIFIED)

`tools/native-engine/polytest` is a Godot project made only from this repo: six Spine stand-in skeletons (the
skeltest rig, animated by a fixed step), a Line2D and three kinds of `_draw` shape that change every frame, and six
static panels. `tools/native-engine/devloop/polypool.sh BINARY` runs it on lavapipe with the phone's call counter, in
five arms in parallel, and `polypool_report.py` checks the pictures byte for byte. Engine built locally
(`devloop/build.sh`, x86_64, no C#, same patches), per steady frame, 19 polygons a frame (6 Spine, 1 Line2D, 12 shapes):

| Arm | `vkCreateBuffer` | `vkDestroyBuffer` | submits | barriers | copies | draws | live buffers at the end |
|---|---|---|---|---|---|---|---|
| stock | **70.0** | 70.0 | 3.0 | 4.0 | 37.0 | 26.0 | 157 |
| `POLY_POOL=1` | **0.0** | 0.0 | 2.0 | 4.0 | 4.1 | 26.0 | 46 |
| `POLY_BATCH=256` (existing patch) | 70.0 | 70.0 | 3.0 | 4.0 | 37.0 | 12.0 | 157 |
| both | **0.0** | 0.0 | 2.0 | 4.0 | 4.0 | 12.0 | 46 |

Image check: `pool` equals `stock-a` byte for byte, `poolpoly` equals `poly`, and the two stock runs equal each
other, at capture frame 30 and at frame 600 (`POLYTEST_CAPTURE_FRAME`); a PNG of the frame was looked at and shows all
the skeletons, the line, the shapes and the panels. Command and output kept in
`~/projects/droiddeck/output/spine/polypool-final.txt`. The CI engine build compiles the patch for arm64 and the unit
tests (`CanvasPolyPoolPatchTest`) apply it to the real source in both orders with `canvas_poly_batch.py`.

### Expected effect on the phone (INFERRED)

Lab-3: 15 to 30 synchronous `vkCreateBuffer` round trips a frame at about 18 us each (self-test) is 0.3 to 0.5 ms of
the game's render-recording thread, plus 15 to 30 asynchronous destroys, 10 to 18 `vkBindBufferMemory` and the
driver's own allocation work (the server spent 3.7 to 5.7 us in each create, 50 to 66 ms per 10 s). Expected:
`vkCreateBuffer` near zero (at most the chunk creations at start and when the pool grows), total synchronous round
trips from 19 to 35 down to about 4 to 8 per frame, 30 to 50 fewer asynchronous commands per frame. A visible p99
change is unlikely to be large (under 1 ms of a 36 ms p99); the case for it is less driver and bridge work, not a
frame time that was waiting on it.

### Getting the engine onto the phone

An APK embeds the newest *published, gated* `native-engine-N` release; a manual run of `native-engine-build.yml`
(`workflow_dispatch`, `publish` off) builds the component without publishing it, so the new engine is not in any APK
yet and no release was made. Two ways, either of which needs the `perf/spine-buffers` APK for `spine-pooled` (or the
env line below instead):

1. **Bench `--push-file` of the rebuilt binary** (no new engine version): download the run's artifact
   `native-engine-component` (`native-engine.tar.zst`), take `godot` out of it (`zstd -dc native-engine.tar.zst | tar
   -x ./godot`), and push it over the pinned engine's binary: guest path
   `/root/.cache/droiddeck/native/native-engine-<N>/godot` where N is the engine the session ran (lab-3: 135; read
   `game.engine` build). INFERRED: the wrapper's `fetch()` keeps a staged folder that has `.complete` and does not
   re-download, and `compose` links the engine into the launch folder on every launch, so a replaced file is used at
   the next launch. The pushed file's sha256 in `pushed_files` must equal the local one, and the engine log's
   `native_compat: canvas polygon pool on` line shows the new binary ran.
2. **Publish a new engine release** (`workflow_dispatch` with `publish` on, after the startup gate passes) and build an
   APK from `perf/switchboard`'s resolver: not done (no releases).

To switch it on without the APK: `--env DROIDDECK_NATIVE_CANVAS_POLY_POOL=1` on the bench arm (an env line is
session-level). With the APK: switch `spine-pooled`.

## 2. Freeing memory late (`free-memory-late`)

### What each part of the step does and costs (from lab-2, lab-3 and memory-1 data)

`FreeMemory.run` (the app) does two things:

- **Close background processes**: `killBackgroundProcesses` for each of 616 packages, in a loop capped at 3 s. On
  Android 14 and later the platform drops calls for other packages unless the caller holds the privileged
  permission, so this frees little: 5 MB at game launch (`own-overhead-1.md`), 0 to 191 MB at session start. About 1 s
  of binder calls into system_server; no memory pressure.
- **The balloon**: shared memory in the `:balloon` process filled with random bytes in 256 MB steps up to a third of
  memory (2304 MB cap on the 10a) until lmkd has killed cached apps or the pressure stalls. 3.4 to 3.5 s in every
  `game_exec` and `session_start` line, `balloonStop=cap`, MemAvailable up 0.2 to 0.3 GB net while it pushes 0.6 to
  0.9 GB of other processes into zram (`mali-10a-memory-1.md` section 5.5: "that swap is exactly what runs out a
  minute later"). Total 3.9 to 4.8 s.

Skipping it at launch (`FreeMemory.wantedForGame`) bought 4 s of launch, and cost the fight 0.3 to 0.45 GB
(lab-3: 0.8 to 1.17 GB available against 1.3 to 1.6 GB).

### Design

With `free-memory-late` on (needs `free-memory`; session-level, read by the app: `Experiments.on`), `LateFreeMemory`
runs the same `FreeMemory.run` **once per native launch** that skipped it, off the launch path:

1. droiddeck-game-env's engine line (native) **arms** it (`memory.free_late state=armed`); a Proton launch never arms.
2. The launch's first game frame (`LaunchInfo.gameFrame`, the same moment `game.first_frame` is recorded) starts a
   daemon thread at background priority, which sleeps `SETTLE_MS` = 20 s (the menu shows about 20 s after the first
   frame, 27.5 to 28.2 s after the request against 7 to 8 s for the frame).
3. Before running it checks: session still up, game still in front, the launch did not run the step itself
   (`FreeMemory.lastRan`, reason game_exec with a method other than `none`, within 60 s of the engine start), and the
   kernel's memory pressure is quiet (`some avg10` of `/proc/pressure/memory` at 5 % or less; no PSI at all counts as
   quiet). Busy pressure waits 5 s and tries again, three tries in all, then gives up and logs why.
4. The step is the launch step with a **smaller balloon**: at most 1536 MB and 4 s (the launch's 2304 MB and 6 s), still
   stopping on stall (`full` over 25 %), kill reclaim, floor and cap. Binder priority inheritance should carry the
   background priority into the balloon process's grow calls (INFERRED, not measured). Everything else (`quietUntil`, the `memory.freed` event, the
   `DROIDDECK_FREE_MEMORY` line) is the existing code, with `reason=game_late`.

Why not split the cheap part out to run in parallel with the launch: the cheap part (closing packages) is nearly a
no-op on Android 14+ (5 MB) and would cost about 1 s of system_server work during the launch the switch is meant to keep
fast; the part that gives memory is the balloon, which is the part that must not run during loading. So the step is
not split; it moves as a whole, later and smaller.

Session-log lines to look for (`session.log`, and `memory.free_late` events in the timeline):

```
droiddeck-game-env: free memory: method=none ...; free-memory-late: the app frees memory once after the game's first frame (droiddeck-late-free-memory below)
memory.free_late state=armed
memory.free_late state=waiting someAvg10=... tries=N        (only if pressure was busy)
DROIDDECK_FREE_MEMORY reason=game_late method=kill_background+balloon ... balloonPeakMb=<=1536 balloonMs=<=4000
droiddeck-late-free-memory: run: kill_background+balloon     (or: skipped: <reason>)
```

Unit tests (`LateFreeMemoryTest`, 9; `FreeMemoryTest`, `ExperimentsTest`, `test_game_environment.py`,
`test_native_godot.py`, `test_bench_lib.py`) cover the verdict, the refusals, the schedule with a fake clock (waits, retries,
gives up, session ended, game gone, launch already ran it, step failed), the limits and the switch plumbing. NOT DONE:
the effect itself (memory in the fight, any hitch during the step); the 20 s and the 1536 MB are guesses the lab
should confirm or tune.

### The zRAM watcher's `low-memory page-out skipped, swap headroom too small`

It is a consequence of skipping the step, indirectly, and it is the rule working as designed; it is not a defect of
the skip. The watcher (`droiddeck-session`, `bl_session_pressure`) wants to page the game out when available memory is
under its mark, but refuses unless `swap free - game resident >= max(a fifth of swap, 256 MB)`. In lab-2 the balloon
had pushed other apps into zram and the watcher then paged the *young* game (still small) out five times before the
fight. Now nothing pushes the game early; by the time available memory falls under the mark the game is about 1.5 GB
resident against 2.0 to 2.2 GB of free swap and a reserve of 757 MB, so the rule fails and the watcher logs the line
every 30 s for the whole session (lab-3, section 3.1). The rule is right: paging 1.5 GB into 2.2 GB of swap would leave
the phone under lmkd's swap floor and the game reads the pages straight back (own-overhead-1.md section 3: 180 to 230 ms
frames). The remaining cost is the script's: before it checks the rule it walks every process's `maps` to size the game
(bash + proot 7 % of a core; `zram-game-late` halves that by halving the mark). A cheap pre-check (skip the walk when
`swap free < reserve + 256 MB`, since no 256 MB-or-larger game could pass) would remove that walk; not done, as it
changes a script the lab has not re-measured. With `free-memory-late` on, the balloon's zram use after the first frame
shrinks swap free a little more, so the line will still appear; that is expected.

## 3. How the lab verifies

See the lab request (`lab: pooled 2D polygon buffers + late memory freeing`) for the exact commands and pass/fail
lines. In short:

- **spine-pooled**: `VKBRIDGE_STATS=10` shows `vkCreateBuffer` per frame near zero in the game's block and the total
  round trips per frame at 4 to 8; the engine log has the pool line with `0` or few stock polygons; the picture in the
  fight is the same (enemy and player animations are Spine); p99 and frames over 50 ms not worse.
- **free-memory-late**: launch times unchanged (engine at request + 4.5 s or less, first frame + 8.5 s or less), the
  late step logged about 28 to 35 s after the first frame, MemAvailable in the fight window back toward 1.3 to 1.6 GB,
  no frame over 150 ms and no extra frames over 50 ms around the step, no `memory.lmk_risk`.

## 4. Builds

Branch `perf/spine-buffers`. Engine build (arm64 mono, `native-engine-build.yml`, `workflow_dispatch`, not published): run
46354554585, green, from `03a02fa5e` (no engine patch changed after it), including the lavapipe batch gates and the
startup gate; artifact `native-engine-component`, whose `./godot` is the aarch64 binary containing the pool (the string
`DROIDDECK_NATIVE_CANVAS_POLY_POOL` is in it). Build APK: run 46354907396 on `a4303811f`, green after one `--failed`
re-run for the ECR `toomanyrequests` pull. The first engine run (46353372427) was cancelled by me after a later commit
changed the patch; its first Build APK was superseded by a push. Lab request: issue 20.

## 5. Not done

- Everything that needs the phone (all of section 3).
- A Polygon2D (mesh-path) equivalent; the swap-headroom pre-check; trimming chunks when the pool shrinks.
- Publishing an engine release or an APK, as asked.
- `bash tools/ci/run-python-tests.sh` group 2 could not download its dependencies here (HTTP 504 from the mirrors);
  the known unrelated local failures (`test_explorer_watchdog`, `test_session_run_status`, `test_xclipse_layer`) fail
  as before.
