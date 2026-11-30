# Lanner on the Pixel 10a: how the team works

One phone, many hands. The phone is the scarce resource, so one role owns it and everyone else works off-phone and
queues for measurements.

## Roles

| Role | Who | Owns |
|---|---|---|
| **Test director** | the forgespire session (lead) | The phone and its queue. Decides what runs next, integrates branches into a test build, merges what passes into `main`, reports results. Nothing else touches the phone. |
| **Bench runner** | one forgespire agent at a time | Executes queue tickets on the phone with the standard bench (below). Never edits app code; files bugs back to the owning track. |
| **Optimization tracks** | forgespire agents, one branch each | Code and off-phone CI only. Each track ships behind a default-off switch, with tests, a green CI build and a test ticket. |
| **Coordinator, research and review** | the server session (and its swarm) | Priorities and no duplicate work, the Scoreboard, ranked ideas with evidence, design review, review of what merges, short reports to the owner. Its swarm and the sandboxed runner on forgespire staff code-only tracks. |
| **Owner** | Cedar | Taste decisions, money, anything public, anything a backup cannot undo. |

## Tracks (one branch each)

| Track | Branch | Goal |
|---|---|---|
| Steam out of the way | `perf/steam-out-of-the-way` | Give back most of the ~1.5 GB of GPU memory Steam's interface holds behind a game |
| Present path | `perf/direct-present` | Find and remove the ~45 fps ceiling; shorten press-to-screen time; latency probe |
| Defaults and small fixes | `perf/mali-8gb-defaults` | `pe-align` on 8 GB devices, missing metrics, misleading logs |
| GPU memory | `test/mali-10a-gpu` (notes) | What the game's own 1.2-1.4 GB is; Venus / bridge / PanVK |
| Everything we own | (opens after the first traced fight) | Lanner's app process, gamescope, audio server, session scripts: profile, fix, re-measure |
| UI | `ux/*` | Design-review fixes; drafts stay on branches for the owner |

## The standard bench

Every measurement uses the same harness so numbers are comparable and a ticket costs minutes, not an evening.

- **Preflight (enforced, not optional):** Steam offline (setting, screenshot, log), sound off (volume 0, game sound,
  boot-movie sound), fresh save backup when the scenario can write saves, other apps closed, wait for free memory,
  record memory / swap / temperature / low-memory kills.
- **Scenarios:** `menu` (120 s at the main menu) and `fight` (a scripted battle on a fixed seed with the same card
  sequence; frame times and latency are taken **inside the animation windows**: card attacks, enemy turns, a kill).
- **Captured every run:** frame times (p50 / p95 / p99, frames over 50 ms per minute) and on-screen pacing;
  **press-to-screen latency** (p50 / p95 / p99 over 50+ presses); memory (available, swap, per-process, GPU memory
  per owner); CPU per process and thread; a Perfetto system trace; the engine's own profiler on the native path;
  thermal; which engine and graphics path actually ran.
- **Output:** one JSON summary per run plus the raw logs outside the repo, and a row in `docs/bench/RESULTS.md`.
- **Noise rule:** a difference counts only if it beats the control-to-control spread measured the same day, or
  repeats.

### Direct (lab 8 prep)

A Lanner Direct game is an Android process: Lanner's compositor never sees its frames and the container session's pad does
not reach it, so `droiddeckctl latency` cannot time it (lab 7: "press-to-screen: not measured"). For Direct the bench uses
`tools/bench/direct_fight.py` (one launch per fight, frames from `dumpsys SurfaceFlinger --latency`) and, with
`--with-latency N`, `tools/bench/direct_latency.py`:

- **Press:** the app's `direct-latency` agent method (app from `direct/pad-steam` or later; Debugging tools on) hands a pad
  edge to the engine the way the on-screen pad does and logs `DirectProbe: press id=... input=pad:down t=<CLOCK_MONOTONIC ns>`.
- **Changed frame:** the same method copies the watched region of the game's own surface (`PixelCopy`, 64 px a side, every few
  ms) until it differs from the still picture by more than three times the noise it measured just before the press. The row
  gives the window in which the game queued that frame (`lastSameUs` .. `changeUs` after the press).
- **Panel:** the bench samples `dumpsys SurfaceFlinger --latency <game layer>` while the presses run and takes the actual
  present time of the first frame that became ready inside that window. Same clock on both sides, no camera needed.
- **Reported** in run.py's shape (`toScreen` p50 / p95 / p99, `toChangedFrame`, `statuses`, `byInput`, `endsAt: display`) plus
  `queuedToScreen` (SurfaceFlinger's share) and `ambiguous` (presses whose window held two frames; `toScreenUpperBound` is
  the pessimistic reading). Values are quantised to display ticks (8.33 ms at 120 Hz).
- **Not the same instrument as the container probe:** that one ends at Lanner's own swapchain timing and sees every game
  frame; this one samples. Compare Direct arms with each other first; against a container arm the difference must be larger
  than one tick plus the same-day spread. A 240 fps camera on the touch dot remains the cross-check for both.
- Each fight's record also has `pad`: Steam's overlay notices (as the shim logged and the proxy counted them), the Steam
  Input calls that reached Steam, and the game's own `CONTROLLER DETECTED` lines (docs/direct/input-2.md on `direct/pad-steam`).

Stand-alone, with a Direct game in front: `tools/bench/direct_latency.py --serial S --out DIR --region 0.36,0.655,0.13,0.09
--input pad:down --input pad:up --count 50`.

### Batched driver (a turn as one input sequence)

The stepwise driver presses, sleeps a fixed time, checks, and goes on: 45 of the 53 s of lab 4's scripted fight were fixed
sleeps, while the game queues card plays by itself. `--driver batched` (run.py screen / confirm / full; `direct_fight.py`)
sends a whole turn in one `adb shell` and waits for the game's own log lines and for the hand instead of for a time.
Design, the game's input facts and the desktop proof: `docs/bench/batched-driver.md`.

- Options: `--driver stepwise|batched` (default stepwise, the control), `--burst-gap-ms` (150), `--press-hold-ms` (80),
  `--pair-gap-ms`, `--end-gap-ms`, `--burst-wait-s`; confirm arms take `driver:batched`, `gap:N`, `hold:N`.
- Same presses in the same order (the stepwise script's own): same cards and target. A dropped input stops the arm with the
  turn's burst record.
- **The animation windows differ** (busy frames only; batched p99 is compared with batched p99, `--driver stepwise` stays the
  control for lab 4's numbers).
- Per burst, `rep["burst_metrics"]`: cards pressed against logged, real gaps, drain time, worst frame, first-use cards.
- Needs Debugging tools and the native path for the log waits; otherwise it waits on pixels.

## Tickets

A track asks for phone time by opening a GitHub issue on `familiar-of-cedar/lanner` with the label `lab-request`
(the pinned Scoreboard issue carries one row per tested arm; `docs/bench/QUEUE.md` holds only the running order).
The issue body:

    ### <short name>
    - build: <branch @ commit, CI run id>   (or "current test build")
    - switch: <experiment tag(s) to turn on>
    - scenario: menu | fight | both
    - expects: <metric and size, e.g. "GPU memory with Steam UI up: 1.7 GB -> under 0.8 GB">
    - pass/fail: <numbers>
    - regressions to check: <e.g. returning to Steam, cloud sync at exit>

The director batches tickets: candidate branches are merged into one **test build** (everything default-off), so one
install serves many tickets and each ticket is a switch flip plus a bench run. A change reaches `main` when its
ticket passes and nothing in the regression list broke; otherwise it goes back to its track with the evidence.

## Standing rules for anything that touches the phone

Steam offline for tests. Sound off. Back up the saves first, then just do it. Never fake Steam auth or ownership.
No game files in any repo or release. Hands off while the owner is using the phone (off the charger counts).
P99 frame time during battle animations first, press-to-screen latency with it, battery second.
