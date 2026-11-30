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

A fight arm takes about 7 minutes (8 on Proton), a menu arm about 9. The exit code is 0 for a complete run and 1 for an aborted
one; an aborted run still stops the session, pulls the logs, restores the switches and writes `summary.json`
(`ok: false`, `failure`), but adds no row to `RESULTS.md`.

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

`benchlib.validate_summary` checks a summary against this table; `tools/tests/test_bench_lib.py` covers the
frame statistics, window selection, parsers, screenshot features and the schema.

## Setting up the bench profile (once per phone)

Back up the saves first (`docs/research/mali-10a-fight-1.md`, section 2). In the game: click the profile badge,
choose the empty Save Profile 3, Singleplayer, confirm The Ironclad, answer No to "Enable Tutorials?", click the
first node of the map. A new profile's first run presents its rooms in a set order, so the first fight is the
Nibbit; the seed is random, and `scenarios/fight.json` is written for the hand of seed `KW6PMT0GVE5V`. With
another seed, play the fight once by hand and rewrite the steps and expected health values. Then Start, Save
and Quit. When the campaign is over: Abandon Run from the main menu. Switch back to the owner's profile only by selecting it and then ending
the session without the game's own Quit (see Limits) until the game versions match.

## Input bursts (the player's own pace)

`tools/bench/input_bursts.py INPUT_CSV [--engine-log LOG] [--burst-gap-ms 400] [--json OUT]` reads Lanner's opt-in input
timing log (experiment `input-log`, off by default; docs/direct/input-3.md, section 3): `input.csv` in the session's log
folder, `files/direct/logs/input.csv` on Lanner Direct. The file is not in the log bundle or any upload; pull it by itself.
It prints how many bursts there were, presses per burst, the gaps inside bursts, how long presses are held, the pauses
between bursts and what was pressed. With the game's log on the same clock (`native-engine.log` with
`DROIDDECK_NATIVE_LOG_TIME=1` in the session's environment; on Direct a capture of `adb logcat -v monotonic -s godot`) it
also sets each burst's A and Y presses against the game's `playing card` and `performing move` lines and lists the bursts
with presses no card explains. Tests: `tools/tests/test_input_bursts.py`.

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
