# Friction log

Confusion, tool friction and places where the architecture fought the work, newest last. One entry per item:
what happened, what it cost, and what would have helped.

## 2026-11-29, perf/spine-buffers (pooled 2D polygon buffers, late memory freeing)

- **Two earlier runs were cut off before any commit.** One uncommitted edit (`DEVLOOP_JOBS` in `devloop/build.sh`) and a
  half-set-up build tree under `output/spine/` were all that survived. The build tree's scons venv had no scons in it
  (`pip install scons` into `output/spine/venv` fixed it). Lesson: a squad that reads for minutes before it writes should
  commit early and leave a note file in its worktree.
- **Editing `build.sh` while it ran broke it.** Bash reads a script as it executes, so inserting a line above the running
  scons call made the shell resume in the middle of the file ("syntax error near unexpected token `done`") after the build
  had already finished. The build was fine; the exit status was not. Do not edit a script that is running.
- **The devloop counter had no buffer counter.** `vkcount_layer.c` counted allocations and bound buffers but not
  `vkCreateBuffer`, the call the lab flagged, so I added `buffers created / destroyed per frame` to its report.
- **Polygon2D is not a polygon to the renderer.** It draws as a mesh surface (`mesh_clear` + `mesh_add_surface` every
  redraw), so a moving Polygon2D makes six buffers a frame that the canvas polygon pool never sees. I only found out by
  skipping scene parts one at a time; the polygon pool's count said "0 stock" while the layer still showed 6. The test scene
  now leaves it out unless `POLYTEST_MESH=1`.
- **First deterministic-picture attempt failed for the wrong reason.** Comparing a frame captured at frame 600 gave
  different pixels between two stock runs: the scene kept animating after the capture request, and with a render thread
  the grab can be a frame early or late. Freezing the scene's clock at the capture frame fixed it.
- **The experiment list is spread over seven files** (Experiments.kt, strings.xml, ExperimentsTest, `droiddeck-game-env`
  twice, `benchlib.EXPERIMENT_LEVEL`, the bench README) and nothing says so except tests that fail one at a time. A
  checklist next to `Experiments.ids` would have saved a search.
- **A buffer_update per polygon looked right and cost 18 extra barriers a frame.** Pooled polygons first uploaded with one
  `buffer_update` each; the counter showed barriers 4 -> 22 and the render graph making one node per update. Batching the
  uploads into one per chunk at the start of `canvas_render_items` fixed it. The vkcount layer's barrier and copy columns
  caught it only because I looked at the whole line, not just the buffer count I was optimising.
- **gradle's trailing lambda.** Adding a defaulted parameter after `wanted` in `FreeMemory.run` silently re-bound the
  caller's trailing lambda to the new parameter (compile error in `SessionService`, not at the definition). New defaulted
  parameters go before the trailing lambda.
- **zsh noclobber ate a log redirect twice** (`>` onto an existing file prints "file exists" and keeps the old content, which
  then looked like a new failure). Use `>|` for logs that are rewritten.
- **`ghf -R repo` in a zsh variable.** `G="ghf -R repo"; $G ...` does not word-split in zsh; use an array (`G=(ghf -R repo)`).
- **The CI engine build only triggers on pushes to `perf/emu-native`.** A branch's engine needs `workflow_dispatch --ref`, and a
  dispatch builds the commit that is pushed at that moment: push first, dispatch after the last commit, or the artifact is stale.
- **Where "the free-memory step" lives is split three ways**: the guest decides to ask (`droiddeck-game-env`), the app decides
  whether to run it (`FreeMemory.wantedForGame`), and a prestarted engine skips the ask entirely. A late step cannot hang off
  the request file, so it hangs off the app's own engine-start and first-frame events instead.
