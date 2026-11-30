# The standard bench

One command measures one configuration ("arm") of Slay the Spire 2 on the test phone and leaves a `summary.json`,
the raw artifacts and a row in `docs/bench/RESULTS.md`. Python 3 standard library only; it drives the phone
through `adb` and `tools/droiddeckctl`.

    export ANDROID_SERIAL=<serial>
    tools/bench/run.py --scenario fight --path native --route bridge --name fight-native-bridge-1
    tools/bench/run.py --scenario fight --path native --route panvk --switch present-dmabuf --switch vk-count --name fight-dmabuf-1
    tools/bench/run.py --scenario menu  --path proton --route bridge --name menu-proton-bridge-1

| Option | Meaning |
|---|---|
| `--scenario menu\|fight` | what is measured (below) |
| `--path native\|proton` | sets the `native-engine` experiment On or Off for the run |
| `--route panvk\|bridge\|venus` | presses the two route buttons in Settings > Advanced until they read that way |
| `--switch TAG`, `--switch-off TAG` | an experiment to turn on or off for this run (`present-dmabuf`, `vk-count`, ...) |
| `--env KEY=VALUE` | a session env line for this run; needs Debugging tools |
| `--name NAME` | the run's folder under the output root (`$BENCH_OUT`, default `~/projects/droiddeck/output/bench`); must be new |
| `--latency-count N` | presses for the latency probe (default 100; 0 skips it; needs Debugging tools) |
| `--xcheck` | fight: also take the screen-recording cross-check of two real flicks |
| `--keep-config` | do not put the route and switches back after the run |

Four modes, one command each (times for the native engine, measured on the Pixel 10a in lab 4):

| Mode | Command | Time |
|---|---|---|
| `full` (default): one launch, one fight, everything captured | `tools/bench/run.py --scenario fight --path native --route bridge --name fight-1` | 7.3 minutes an arm (measured, 11 runs) |
| `screen`: "is it promising?" | `tools/bench/run.py --mode screen --scenario fight --path native --route bridge --name screen-1` | 1.5 minutes a fight (1.9 with `--with-latency 20`); 3 fights with latency took 7.6 minutes from IDLE: 1.5 minutes to start the session and the game, 0.5 to pull logs; a launch-level change adds 0.8 |
| `confirm`: "is it actually good?" | `tools/bench/run.py --mode confirm --scenario fight --path native --route bridge --a "" --b "godot-render-thread" --name confirm-1` | about 10 minutes a pair with 3 fights an arm when the arms share the launch; every session restart (a cool-down, a route or session-level switch) adds 1.5 |
| `sweep`: "which frame cap?" | `tools/bench/run.py --mode sweep --scenario fight --path native --route bridge --caps 30,40,60,120 --rounds 2 --reps 3 --warmup-reps 1 --with-latency 30 --cool-below 36 --max-thermal-status 3 --name sweep-1` | about 20 minutes an arm with the cool-down (6 of them), so 80 minutes a round of four caps |

A full fight arm takes about 7 minutes (8 on Proton), a menu arm about 9. The exit code is 0 for a complete run and 1 for an aborted
one; an aborted run still stops the session, pulls the logs, restores the switches and writes `summary.json`
(`ok: false`, `failure`), but adds no row to `RESULTS.md`.

## Batched driver

    tools/bench/run.py --mode screen --scenario fight --path native --route bridge --driver batched --name batch-1
    tools/bench/run.py --mode confirm --scenario fight --path native --route bridge --a "driver:stepwise" --b "driver:batched gap:120" --name ab-driver

| Option | Meaning |
|---|---|
| `--driver stepwise\|batched` | stepwise: one press, a fixed wait, a check (lab 4; the control). batched: one input sequence per turn, then waits on the game's log (`playing card`, `performing move`) and on the hand |
| `--burst-gap-ms N` | ms between two presses of a turn (default 150; the range of a quick player is 80 to 250) |
| `--press-hold-ms N` | how long the agent holds each press (80) |
| `--pair-gap-ms N`, `--end-gap-ms N` | the gap between a card's two A presses, and before End Turn (default `--burst-gap-ms`) |
| `--burst-wait-s N` | the most to wait for the game to log a turn's cards (20) |

`tools/bench/batchlib.py` has the pure parts (turns, timelines, the shell script, the on-device log wait, burst metrics) and is
tested with a fake phone in `tools/tests/test_bench_batch.py`. `tools/bench/desktop/input_engine.sh` measures the smallest press
and gap the game's own input code accepts, on the desktop engine without Steam (local only; needs the installed game).
`direct_fight.py --driver batched --burst-gap-ms N --drag-ms N` does the same for Lanner Direct with touch gestures.

## Screen mode

    tools/bench/run.py --mode screen --scenario fight --path native --route bridge --name screen-1
    tools/bench/run.py --mode screen --scenario fight --path native --route bridge --name screen-2 --reps 5
    tools/bench/run.py --mode screen --scenario fight --path native --route bridge --name screen-3 --push-file build/droiddeck-game-env:/usr/local/bin/droiddeck-game-env
    tools/bench/run.py --mode screen --scenario fight --path native --route bridge --name x --stop

| Option | Meaning |
|---|---|
| `--reps N` | measured fights in this arm (default 3) |
| `--warmup-reps N` | fights played first and not counted (default 0; the first fight of a launch is marked `cold` either way) |
| `--turns N` | play only the first N turns of the script (a 17 s window with 1; numbers are not comparable across values) |
| `--with-latency N`, `--with-cpu`, `--with-perfetto`, `--with-pacing` | add the latency probe (N presses), `top -H`, a Perfetto trace or `droiddeckctl pacing` to every fight; all off by default |
| `--push-file LOCAL:GUEST_PATH` | replace a file in the container before the game is launched (below) |
| `--restore-pushed` | put every pushed file back, relaunch, then measure |
| `--stop-after` | quit the game from its menu, stop the session and restore switches, route and pushed files at the end |
| `--stop` | only do that for what an earlier screen run left running (measures nothing) |
| `--restart` | start a new session even when the kept one would do |
| `--max-thermal-status N` | stop when Android's thermal status reaches N (default 2) |

What it does:

1. **Attach.** It needs Debugging tools (per-rep checks, env lines, pushed files) and stops clearly when they are off. With no
   session (IDLE) it does the full preflight of the default mode, starts Steam, checks the offline icon and launches the
   game. With a session up it goes on only if that session is the one an earlier screen run recorded in
   `<output root>/.screen-session.json` (same session id, same build); any other session is left alone and the run
   fails. Then it compares the recorded configuration with the one asked for and restarts the least that works:
   **nothing** (same path, route, switches, env lines and pushed files: the game is at its main menu already),
   **the game** (a launch-level switch, `--path`, a pushed file: Quit from the game's menu, set the switch in
   Lanner's settings, launch again in the same session), or **the session** (a session-level switch, the route,
   an env line: stop, restore, full preflight, start). `reuse.level` and `reuse.reasons` in the summary say which and why.
2. **Each fight:** the cheap rules again (Lanner in front and on power; media volume 0; `steam_offline`, `gameSound`,
   `bootMovieSound` read from the app's preferences; thermal status), the main menu and the blue badge in a screenshot,
   Continue, wait for the hand (screenshots every second, 60 s limit), **the enemy's bar must be full** (otherwise
   "Save and Quit did not put it back" and the run stops), wait for the hand to stop moving, the script, Start,
   Save and Quit, wait for the main menu (40 s limit). No L+100 s wait, no latency probe, no trace.
3. **Afterwards** the session's logs are pulled while it runs, Steam's offline lines are checked in them (`steam_offline=true`,
   the last `Start offline - 1`, a `User is offline` line no older than the game launch), and the session and game
   stay up at the main menu on the bench profile. Any failure ends the game and the session and restores everything, as
   the default mode does.

**Why the fight repeats.** The game writes the run's save when the fight starts and Save and Quit does not move it
(`docs/research/mali-10a-fight-1.md`), and the script never wins, so Continue deals the same fight again. Across game
launches that is VERIFIED (every full-mode run). Inside one launch it is INFERRED until the lab confirms it; the
harness checks it on every fight (full bar at the start, the scripted health values, and on the native engine the
same cards and enemy moves in the game's log: `identical` in the summary) and never restores save files itself.

**Switch levels** (`benchlib.EXPERIMENT_LEVEL`, one entry per experiment in `Experiments.kt`, checked by a test):
no experiment is re-read by a running game. *Game launch* (read by `droiddeck-game-env` at each launch):
`native-engine`, `present-dmabuf`, `vk-count`, `vk-blocks-64`, `pe-align`, `godot-render`, `godot-render-thread`,
`sched`, `fps-30`, `one-limiter`, `native-hz`, the `fex-*` and `dotnet-*` code switches, `tex-*`, `native-r2r`.
*Session* (read when the session starts): `pad-idle-reports`, `hints-idle`, `zram-game-late`, `bridge-default`,
`two-frames`, `layer-fence`, `adpf-all`, `quick-tap`, `all`, `compat-quiet`, `memory`, `warmup`, `free-memory`,
`fex-kestrel`, `fex-stats`, `fex-sample`, `fex-smaps`, `hybris-index-session`, `composite-timing`; also the route
buttons and every env line. An unknown switch counts as session-level.

**`--push-file LOCAL:GUEST_PATH`** is for engine and overlay iteration without an APK: the local file goes to the app's
inbox with `adb push`, and a command in the container (the guest agent, so Debugging tools and a running session)
copies the original to `GUEST_PATH.bench-orig`, puts the new file in its place with the original's mode, and prints
both sha256 sums, which land in `pushed_files` in the summary. The pushed file's hash must equal the local file's.
It is done with the game not running and counts as a launch-level change. The target must already exist; paths
under Steam's library, `userdata`, a Wine prefix, the game's own data folder, or anything that looks like a save
are refused (`benchlib.push_target_problem`). `--restore-pushed`, `--stop`, `--stop-after`, a failure and every
session restart put the original back and check its hash. A session start may restage overlay files from the APK
(INFERRED); the harness pushes again after every session start it makes.

**What a kept session leaves on the phone:** Steam (offline) and the game at its main menu on the bench profile,
the switches and the route as the last arm set them, `.screen-session.json` on the desktop with what to restore.
End it with `--stop` before anyone else uses the phone and before a default-mode run (which aborts on a running session and stops it in its teardown).

## Confirm mode

    tools/bench/run.py --mode confirm --scenario fight --path native --route bridge --a "" --b "godot-render-thread" --name confirm-1

`--a` and `--b` are words separated by spaces or commas: `tag` turns an experiment on, `-tag` off, `KEY=VALUE`
adds an env line, `path:proton` and `route:panvk` replace `--path` and `--route`; `--switch`/`--env` given outside
apply to both. The arms run A, B, A, B, ... as screen-mode arms named `<name>/p01-a`, `<name>/p01-b`, ...; a
launch-level difference shares the session and relaunches the game per arm, a session-level one restarts the
session per arm, identical arms (an A/A noise run; use `--warmup-reps 1`) share the launch.

**The metric is log(p99 ms).** After each pair it takes, per pair, mean(log B) - mean(log A) of the animation-window
p99 over each arm's fights, averages that over the pairs, and reports it as a percent change against A, the
control: exp(delta) - 1, with a 95 % bootstrap interval (pairs resampled, then each arm's fights inside a pair;
10 000 draws; `--seed`, default 20261128, so the same values give the same interval). Each metric has its scale
(`benchlib.METRIC_SCALE`):

| Metric | Scale | Reported as |
|---|---|---|
| `anim_p99_ms`: animation-window p99 | log | percent change |
| `press_p50_ms`: press-to-screen p50 (only with `--with-latency N`) | log | percent change |
| `over50_per_min`: frames over 50 ms per minute | log1p (it can be 0) | percent change of 1 + the count |
| `anim_fps` | absolute | fps |
| `mem_available_mb` | absolute | MB |

It stops when the p99 interval excludes 0, at least `--min-pairs` (3) are done **and** the log difference is at least
what the earlier noise floor lets that many pairs see: 1.96 x `--noise-sd` x sqrt(2 / pairs). `--noise-sd` is the
run-to-run standard deviation of one arm's log(p99), default **0.025** (lab 4: 3 warm fights per arm give 1.7 % inside one
launch and 2.0 to 2.4 % across launches; the earlier 0.052 came from full-mode runs, one cold fight per launch), which makes
the guard 4.0 % at three pairs and 2.8 % at six; 0 turns it off. Otherwise it stops after `--max-pairs` (6). The guard matters:
the simulation in `docs/research/bench-devloop-1.md` (log-normal noise, no real difference) stopped falsely in 38 % of campaigns on
the interval alone and in 9 % with the guard, at the old 0.052 noise. At the end it stops the session and restores
everything (`--keep-running` leaves it).

`<name>/summary.json`:

| Key | Content |
|---|---|
| `mode: confirm`, `a`, `b`, `pairs`, `reps_per_arm`, `runs`, `share.levels` | the arms as read, pairs completed, each arm's run folder and restart level |
| `values.<metric>.a\|b` | the raw values in the metric's own unit (ms, per minute, fps, MB): one list per pair, one value per fight |
| `log_values.log_anim_p99\|log_press_p50\|log1p_over50.a\|b` | the same shape, the values on the log scale that is compared |
| `scales` | `METRIC_SCALE` as used |
| `intervals.<metric>` | `scale`, `diff` (B minus A on that scale: log units for the log metrics), `low`, `high`, `raw_diff` (plain difference of means in the metric's unit), `pairs`, `reps`, `seed`, `draws`, `level`, `degenerate`, `excludes_zero`; for log scales also `percent`, `percent_low`, `percent_high`; `null` when a value is missing (press-to-screen without the probe) |
| `decision` | `stop`, `why`, `verdict`, `beyond_noise_floor`, on `intervals.anim_p99_ms` |
| `noise_sd_log_p99`, `min_pairs`, `max_pairs`, `seed` | the rule's settings |
| `spread.<metric>.a\|b`, `spread_log.<log field>.a\|b` | `n`, `mean`, `median`, `sd`, `min`, `max`, `range` of every fight of an arm, raw and on the log scale (the `sd` there is the campaign's own log-unit noise) |
| `ok`, `failure`, `left_running`, `notes` | |

A completed confirm run adds to `docs/bench/RESULTS.md` (`--no-results-row` skips both):

- one row in the **"Confirm rows"** table: date, build, path, A (control), B, pairs x fights, the arms' geometric
  mean p99, **p99 % vs control** with its interval, press-to-screen p50 % vs control, over-50 % vs control, fps
  and MemAvailable differences with their intervals, the verdict, the run's name;
- one **noise-floor line** above the marker comment in the "Noise floor" section:

      - noise-floor | date | build | configuration | source | n=<repeats> in <groups> groups (df <n>) | log anim p99 sd <log units> (<percent> %) | log press p50 sd | log1p over-50 sd | fps sd | MemAvailable sd MB | p99 seen from <1 pair> / <3> / <6> % with 1 / 3 / 6 pairs | `run name`

"sd" is the standard deviation within groups of identical arms (for a confirm run: A's fights and B's fights), on
the metric's scale; the percent beside a log sd is exp(sd) - 1; "p99 seen from" is exp(1.96 x sd x sqrt(2 / pairs)) - 1.

## What a run does

1. **Preflight, enforced** (any failure aborts before a session starts): Lanner in front and the phone on power
   (the owner-pickup check, repeated before the launch and before the measured window); session IDLE; Chrome and
   `chat.comb.familiar.voice` force-stopped; media volume set to 0 and read back; Offline mode On, Game sound Off
   and boot-movie Sound Off read from Lanner's Settings (the bench never flips these three: if one is wrong it
   stops); route and switches set as asked and read back; no env line pending; wait until MemAvailable is over
   2.5 GB or 3 minutes have passed. Recorded: memory, swap, GPU memory, battery temperature, thermal status,
   lmkd kills since the last run, build, every experiment's state, the route and its "Safe mode" line.
2. **Steam, offline.** `start steam --wait`, then screenshots until the crossed-out network icon is in Steam's
   header (`shots/steam-offline-icon.png` is the crop). No icon within 36 s: abort without launching.
3. **Launch**, with a 10 s sampler (`/proc/meminfo`, `dumpsys gpu --gpumem` with owner names, battery
   temperature, thermal status, GPU and CPU clocks) and a `logcat` stream of lmkd kills. The game's "What's
   Early Access?" notice is answered with its only button.
4. **The scenario** (below), with a Perfetto system trace, `top -H` in batch mode and `droiddeckctl pacing`
   covering the measured window.
5. **Quit through the game's own menu** (Quit, Yes), `stop`, `logs latest`, clear env lines, restore switches.

### `menu`

The main menu, untouched, for 120 s starting 240 s after the launch request (as in the earlier 10a notes). After
the window: the latency probe with `pad:down` / `pad:up` on the first two menu entries.

### `fight`

The game must be on the **bench profile** (its badge in the top left corner is blue: "Profile 3") and that
profile must hold the **saved bench run**: Ironclad, seed `KW6PMT0GVE5V`, floor 1, standing at the start of the
first fight (one Nibbit, 45 HP). The game saves a run when a fight starts and "Save and Quit" does not move that
save, so Continue starts the same fight with the same hand every time. The script never wins the fight (the
Nibbit ends on 8 HP), so the save never advances. The bench refuses to run when the badge is not blue or the
top menu entry is not where Continue sits.

From L+100 s: focus the top menu entry with the d-pad (checked), A (Continue), wait for the hand. Then the
latency probe (`pad:right` / `pad:left` moves the focus between the first two cards; nothing is played), the
cross-check when asked for, then the script in `scenarios/fight.json`. On game v0.114.0 the saved run deals
Strike, Defend, Strike, Bash, Defend (v0.111.1 dealt Bash and four Strikes from the same save, so the script was
rewritten on Nov 28; it still plays 9 cards, 7 of them attacks, and ends on 8 HP):

| Turn | Inputs | Enemy after |
|---|---|---|
| 1 | Strike (A, A on the Nibbit); right, Strike; left, Defend; Y (End Turn): the Nibbit attacks for 12 | 39, 33 |
| 2 | right, Strike, Strike; right, Strike; Y: the Nibbit attacks for 6 and gains block | 27, 21, 15 |
| 3 | Strike, Strike; right, Defend; Y: the Nibbit buffs | 14, 8 |

After a card is played the focus stays on the same position in the hand. When that card is Bash or a Defend in
the middle of the hand, its tooltip covers the enemy's health bar, so the script only checks the bar after the
steps that leave it visible (39, 33 after End Turn 1, 27, 14 and the final 8).

After a step that names a value the bench takes one screenshot and checks the enemy's health bar against the
script (and, after each End Turn, that a new hand was dealt). A mismatch aborts the run. Then Start, Save and Quit, and the game's
Quit.

**Animation windows.** For a card: from its first A being sent until `settle_ms` (2 s) after its second A
(0.8 s later); that covers the targeting arrow, the attack or block animation and the damage numbers. For End
Turn: from Y being sent until 6 s after; that covers the discard, the enemy's move, the "Player Turn" banner and
the new hand. The settle times are fixed so every arm is measured over the same game events. When a check
screenshot shows the step has not finished (a stall), the bench looks again every 1.5 s, up to four times,
records `late_checks` on the step and stretches that step's window to the moment the check passed.
`frames.animation` is the frame statistics over all windows, `frames.card_plays` and `frames.enemy_turns` split
them, and `frames.overall` is everything from the first scripted input to the last window's end (the short
waits and check screenshots between steps included).

**Inputs** are pad presses through the app's agent bridge, sent with `cmd activity broadcast` (about 0.1 s, no
new runtime on the phone). `droiddeckctl input` uses `content call`, which starts an Android runtime per press
(1.2 s) and costs the game a 30 to 55 ms frame each time, so the bench does not use it inside windows. A press
is timestamped with the phone's clock just before and just after the broadcast is sent.

**Frame numbers** come from the session's `frames.csv` the way `docs/handoff/phone-tests/fp.sh` reads it:
`fps` is frames divided by the span, percentiles are `sorted[int(q*n)]`, plus frames over 33 ms and over 50 ms
per minute. `pacing` is SurfaceFlinger's view of what reached the panel.

**Press-to-screen** is `droiddeckctl latency` (see `docs/agent-control.md`): from the moment the app injects the
press to the first game frame whose content changed in the watched region reaching the panel (`endsAt:
display`) or being queued for it (`endsAt: present`). It does not include the touch controller, Android's input
dispatch of a real touch, or the panel's response. In the fight only the presses that start from a quiet patch
are answered (about 60 of 100); the others are reported as `no-change` because the lifted card's glow is in
the patch already.

`--xcheck` adds the coarse cross-check in the fight: Android's touch dots are switched on for 9 s, the screen
is recorded, two real flicks (`input swipe`, 50 ms) land on the on-screen swipe pad, and the recording is read
for the frame where each dot appears and the first later frame where the hand changes (needs `ffmpeg` and
`ffprobe` on the desktop). That time includes the flick itself and the real touch path, and is good to one
recorded frame at each end.

## Output

`<output root>/<name>/`: `summary.json`, `run.log`, `shots/` (every screenshot the run looked at, numbered),
`sampler.txt`, `top-threads.txt`, `logcat-lmk.txt`, `pacing.json`, `latency-<scenario>.json` (every sample),
`xcheck-fight.mp4`,
`trace.pftrace` (Perfetto: sched, CPU and GPU frequency, gfx/view/input slices, frame timeline, memory
counters; open at ui.perfetto.dev), `logs/` (the session's archive from `logs latest`), `vkcount.txt` and
`native-profiler.txt` when those are on. Nothing is written inside the repo except the `RESULTS.md` row.

### `summary.json` (schema 1)

| Key | Content |
|---|---|
| `schema`, `name`, `started_utc`, `scenario`, `path`, `route`, `switches`, `env` | what was asked for |
| `ok`, `failure` | whether the run completed, and why not |
| `build` | `label`, `commit`, `app_version`, `runtime` |
| `engine` | what actually ran: `path` and `build` from `game.engine`, `graphics_path` from `graphics-report.txt`, `vulkan_device` (native), `own_counter_window` (the native engine's 10 s frame counters inside the window: fps, main-thread ms and busy share), `game_log` (cards played and monster moves the game logged), `vkcount`, `profiler_lines` |
| `preflight` | the header described above, plus `start_to_ready_s` and `offline_icon_pixels` |
| `marks_ms` | phone wall-clock ms of `launch`, `menu`, `combat_ready`, `window_start`, `window_end`, `quit` |
| `frames` | `overall` and, for a fight, `animation`, `card_plays`, `enemy_turns`: each `n`, `span_s`, `fps`, `p50`, `p95`, `p99`, `max`, `over33_per_min`, `over50_per_min`; `windows` lists the merged animation windows |
| `pacing` | `fpsOnScreen`, `p50Ms`, `p95Ms`, `p99Ms`, `offCadencePercent` over the window |
| `latency` | `probe`: `toScreen`, `toChangedFrame`, `toFirstFrame`, `framesToChange` (each `n`, `minMs`, `p50Ms`, `p95Ms`, `p99Ms`, `maxMs`), `endsAt`, `statuses`, `inputs`, `region`; `screenrecord`: the coarse cross-check when one was taken |
| `memory` | `window`: means over the window of MemAvailable (and its minimum), SwapFree, `Gpu`, `ION_heap`, zram, and GPU memory per owning process; `available_min_after_launch_mb`; `session_csv_window` (game resident and swap from the session's `memory.csv`); `lmk_risk` events |
| `cpu` | `session_processes` and `session_threads` (the session's own tables, one core = 100), `top_processes` and `top_threads` (Android's `top -H`, which also sees SurfaceFlinger) |
| `thermal` | battery temperature and thermal status at start and end, their maxima in the run, capped CPU policies, mean GPU clock |
| `lmkd` | kills during the run and since the previous run, with the lowest `oom_score_adj` |
| `steps` | every scripted step with its presses' phone timestamps and what the check screenshot read |
| `artifacts`, `checks`, `notes` | paths; `quit_through_game_menu`, `config_restored`, `profile_icon`, `early_access_prompts`, `env_lines_after`; anything odd |
| `phases` | where the wall time went, every mode: `total_s`, `fixed_sleep_s` (sleeps of a set length), `poll_sleep_s` (pauses between looks at something awaited), `by_name.<phase>` (`count`, `seconds`, `fixed_sleep_s`, `poll_sleep_s`) and `items` (each phase in order: `name`, `rep`, `start_s`, `seconds`, `fixed_sleep_s`, `poll_sleep_s`). Phases: `preflight`, `memory-wait`, `steam-start`, `offline-check`, `launch-to-menu`, `fixed-wait`, `continue`, `fight-ready`, `latency`, `capture-start`, `fight` (its fixed sleeps are the settle times, i.e. the measurement), `menu-window`, `capture-finish`, `save-and-quit`, `quit-game`, `stop-session`, `log-pull`, `restore-config`, `analysis`; screen mode adds `attach`, `rep-checks`, `push-files` |
| screen mode only | `mode: screen`; `reps` (per fight: `index`, `launch`, `rep_in_launch`, `cold`, `warmup`, `checks`, `enemy_hp_start`, `window_ms`, `steps`, `frames` with `overall`/`animation`/`card_plays`/`enemy_turns`, `memory`, `cards`, `monster_moves`, `enemy_hp_checks`, `thermal_end`); `reps[i].metrics` (the five confirm metrics raw, plus `log_anim_p99`, `log_press_p50`, `log1p_over50`); `spread` and `spread_warm` (per metric, raw units: `n`, `mean`, `median`, `sd`, `min`, `max`, `range` over the measured fights, and over those that were not the first of a launch); `spread_log` (the same over the three log fields: its `sd` is the run-to-run noise in log units); `identical`; `reuse`; `pushed_files`; `offline_evidence`; `left_running`. The top-level `frames` are over all measured fights together |

`benchlib.validate_summary` checks a summary against this table (`validate_phases`, `validate_screen` and
`validate_confirm` the additions); `tools/tests/test_bench_lib.py` covers the frame statistics, window selection,
parsers, screenshot features, the schema, the switch-level table, the planning and the interval statistics, and
`tools/tests/test_bench_modes.py` runs screen and confirm mode against a scripted stand-in for the phone.

## Setting up the bench profile (once per phone)

Back up the saves first (`docs/research/mali-10a-fight-1.md`, section 2). In the game: click the profile badge,
choose the empty Save Profile 3, Singleplayer, confirm The Ironclad, answer No to "Enable Tutorials?", click the
first node of the map. A new profile's first run presents its rooms in a set order, so the first fight is the
Nibbit; the seed is random, and `scenarios/fight.json` is written for the hand of seed `KW6PMT0GVE5V`. With
another seed, play the fight once by hand and rewrite the steps and expected health values. Then Start, Save
and Quit. When the campaign is over: Abandon Run from the main menu. Switch back to the owner's profile only by selecting it and then ending
the session without the game's own Quit (see Limits) until the game versions match.

## Limits

- **Do not let the game exit from its menu on the owner's profile while the phone's game is older than the
  owner's saves** (`docs/research/mali-10a-fight-1.md`, section 11): the game then rewrites that profile's
  progress file in its own, older schema. The fight scenario refuses any profile but the bench one; the `menu`
  scenario runs on whichever profile is selected and quits from the menu, so select the bench profile first.

- Screenshot checks assume a landscape screenshot of 2424x1080 with the game's 16:9 picture centred (other
  sizes are scaled) and Lanner's on-screen controls in their default places.
- The offline check reads Lanner's setting and Steam's icon before the launch. Steam's own log line (`User is
  offline`, written when a game starts) is in the pulled archive, not checked live.
- Debugging tools must be on for the latency probe, env lines and the native engine's counters inside the
  window; without it use `--latency-count 0`.

## Frame-cap sweep (`--mode sweep`, `--fps-cap`, `cap:N`)

The cap is the native engine's `fps_limit` in `settings.save` (and `.backup`); it is a launch-level change. The first change
copies both files to `/root/lab4-settings-backup/` in the container, every change checks the written value and hash, and the end
of the run, `--stop` and a failed run put the copies back and compare hashes (`cap_log` in the summary). A confirm arm can say
`cap:30`. `--with-power` adds the average watts of the phone's power rails over each fight (Perfetto `android.power`, summed over
`power.rails.*`, trimmed to the fight window; needs `trace_processor_shell`, which `pip install perfetto` fetches into
`~/.local/share/perfetto/prebuilts/`). The rails measure the phone whether or not USB is attached.

Per fight the summary has pacing against the cap in `frames.animation`: `over_1p5x_pct` (share of frames over 1.5x the cap's
interval), `p99_over_target`, and `uneven_pct` (judder: share of consecutive frames whose interval in display ticks differs from
the one before; 0 for a clean 30 or 60 cadence, high for a 40 cap on a 60 Hz output). The session's output is 60 Hz
(`refreshHz`), so for a cap above 60 `tools/bench/sweep_report.py` takes the longer of the cap's interval and one 60 Hz tick as the
target. `sweep_report.py DIR...` prints the table over any number of sweep folders and the profile choice by
`benchlib.choose_profiles` (Performance: best press-to-screen among clean caps; Battery: lowest watts among clean caps within 10 ms
of Performance and no more frames over 50 ms a minute).

A game left running at its menu holds the battery near 39 C, so `--cool-below C` ends the kept session and waits (about 6 minutes
from 39.5 to 36) before each arm; without it a long campaign reaches thermal status 2 and stops at the default
`--max-thermal-status 2`. At cap 120 the last fight of an arm reaches 39 to 40 C (status 2), so sweeps use `--max-thermal-status 3`
and the per-fight `thermal_end` records what each fight ran at.

## How to run a screen arm or a confirm run (what worked)

1. Debugging tools On (Setup > Diagnostics, a real tap). Profile 3 (the bench profile) unparked and selected in the game's
   profile screen once; the bench refuses any other badge.
2. Back up the saves first (hash manifest before and after: `docs/research/mali-10a-lab-3.md` section 9 describes the method).
3. `tools/bench/run.py --mode screen ... --reps 3 --warmup-reps 1` from IDLE; the first fight of a launch is 4 to 6 % high in
   p99 (`cold`), so use a warm-up fight or leave it out of the comparison.
4. End with `--stop` (or `--stop-after`) so the session, the cap and the switches are put back.
5. A run that dies leaves a session up with no marker: quit the game from its menu, `droiddeckctl stop`, put `settings.save` back
   from `/root/lab4-settings-backup/` and check the hash.

## Direct arms (`direct_fight.py`, `direct_latency.py`)

`direct_fight.py --serial S --out DIR --name ARM --real-baseline R0-real.txt [--env "K=V;K=V"] [--with-power] [--with-latency 50]`
runs one launch per fight on the copy of the user folder (lab 7's method, `docs/research/direct-lab-7.md`). New for lab 8:

- `--with-latency N`: N pad presses with the Direct probe at the menu (`pad:down` / `pad:up`, `--menu-region`) and at each
  fight's start (`pad:right` / `pad:left`, `--fight-region`), after two warm-up presses (the game spends its first pad press
  on switching to controller mode). Needs an app from `direct/pad-steam` or later; with an older app the fight still runs and
  the record carries the error (`UNKNOWN_COMMAND`). The fight is aborted if the presses moved the enemy's health bar.
  A tap on an empty part of the picture puts the game back into mouse mode afterwards: check `shots/f1-menu-neutral.png`
  once and move `MENU_NEUTRAL` if it hit something.
- every fight's record has `pad` (overlay notices, Steam Input calls, `CONTROLLER DETECTED`), and `arm.press_p50_ms`.
- A/B the pad switches through `--env`: `LANNER_STEAM_OVERLAY_NOTICES=pass` (lab 7's behaviour: pad dead),
  `LANNER_STEAM_INPUT=none`, `DROIDDECK_DIRECT_PAD_DEVICE=0`.

`direct_latency.py` is the probe alone (see `docs/bench/README.md`, "Direct"). `tools/tests/test_bench_direct_latency.py`
covers the join and the record.
