# Mali lab 4: screen and confirm modes on the phone, noise floor, and the frame-cap sweep (build d1ddd2b)

Pixel 10a (`$ANDROID_SERIAL`), build `test/lab-3` d1ddd2b (no install), native engine 135 on the Mali bridge, game v0.114.0,
bench Profile 3, Steam offline, sound off. Phone clock PST, 2026-11-29 20:25 to 2026-11-30 00:31. Marks: **VERIFIED** = read in
a summary, a log, a hash or a screenshot I looked at; **INFERRED** = reasoned from those. Artifacts (outside the repo):
`~/projects/droiddeck/output/bench/lab4-*` (runs; each arm folder has `summary.json`, `run.log`, `logs/`, the power traces),
`~/projects/droiddeck/output/lab4/` (manifests, screenshots, helper scripts).

Scope change from the original brief (owner message 2026-11-28, relayed): the 10a is Claude's lab phone, and the main
measurement became a frame-cap sweep 30 / 40 / 60 / 120 for a Performance and a Battery profile. Brief items 3a, 3b, 3d (zram,
free-memory step, pad-idle) were **not run**; 3c is the sweep. Item 4's engine paths and the push-file test are done.

## Answers

- **Screen mode works on the phone**: Continue, fight, Save and Quit, Continue repeats the identical fight inside one launch
  (VERIFIED: enemy bar 1.0 at each start, the same health checks 0.864 / 0.30 / 0.164, the same 9 cards and the same three enemy
  moves NIBBIT BUTT / SLICE / HISS in the game's log in every fight of every arm; `identical.ok` true in all complete arms).
  A live log pull gives a complete `frames.csv` (VERIFIED: every animation window had frames). Reuse works at all three levels
  (`none`, `launch`, `session` seen in `reuse.level`), `--stop` and the failure teardown work after two fixes below.
- **What an arm costs** (VERIFIED, `lab4-screen-1`, from IDLE, 3 fights, 20 latency presses each): 457 s in all. Session start
  and game launch 93 s (preflight 41, Steam 14, offline icon 7, game to menu 28), log pull 16 s. Per fight 116 s with the latency
  probe (26 s) and 90 s without; of those 90 s the script is 53 s, Continue to the hand 19 s, Save and Quit 11 s, checks 3 s,
  the rest waits. So the estimate of 85 s a fight was right for the fight and the cost is the script itself; the remaining time
  is the scripted turns (fixed) and the game's own load. A launch-level change (a cap) adds about 50 s; every session restart
  1.5 minutes.
- **Noise floor** (VERIFIED): sd of log(animation p99) of one arm of 3 warm fights is **0.017 inside one launch** (A/A, 4 arms)
  and **0.020 to 0.026 across launches** (sweep arms, per cap; arm-mean differences 0.002 to 0.045), against 0.052 of the
  lab 1 to 3 full-mode runs. **The first fight of a launch (`cold`) is 4 to 6 % high in p99** (36.1 against 34.5, 34.3, 34.7;
  35.2 against 33.0, 32.6; 36.3 against 34.9, 34.6): exclude it (`--warmup-reps 1`). Repeats inside a launch are steadier
  than separate launches (0.017 against 0.02 to 0.026; INFERRED that the difference is real: it is small and from few arms).
  Default `--noise-sd` is now 0.025 (guard 4.0 % at 3 pairs, 2.8 % at 6).
- **A/A false-difference check passed** (VERIFIED, `lab4-aa-4`): +0.5 % [-2.1, +2.4] after one pair, +1.8 % [-0.7, +4.0] after
  two, "interval includes 0". Two pairs only: the third stopped at thermal status 3 (41.6 C). The brief's 6 pairs were not run.
- **The cap sweep** (VERIFIED, two arms per cap in separate launches, 3 warm fights each, 30 press probes per fight; full table
  and per-arm values in `docs/bench/RESULTS.md`):

| Cap | fps | Frames over 1.5x target % | p99 / target | Judder % | p99 ms | Over 50 ms / min | Press-to-screen p50 ms | Watts | Battery C at fight end |
|---|---|---|---|---|---|---|---|---|---|
| 30 | 30.0 | 2.4 | 1.78 | 21 | 59.1 | 44.0 | 125.8 | 1.74 | 36.3 |
| 40 | 39.9 | 3.0 | 1.85 | 58 | 46.2 | 16.3 | 105.2 | 1.96 | 36.7 |
| 60 | 59.0 | 3.0 | 2.01 | 5.6 | 33.5 | 1.8 | 90.6 | 2.50 | 38.0 |
| 120 | 87.7 | 0.9 (29 against 8.3 ms) | 1.46 (2.9) | 1.7 | 24.4 | 1.9 | 75.2 | 3.28 | 39.2 |

  Arms agree: press p50 125.3 / 126.3, 103.1 / 107.4, 92.1 / 89.0, 75.0 / 75.3 ms; watts 1.77 / 1.72, 1.95 / 1.97, 2.53 / 2.47,
  3.29 / 3.28. Watts are the sum of `power.rails.*` over the fight window; the rails measure the phone with USB attached or not
  (phone sat at 80 %, "not charging"), so these are the same numbers an unplugged run would show for the SoC, display and radios
  (INFERRED: the battery gauge was not compared). The screen was on at the same brightness throughout (display rail 0.19 W at 30).

  What the numbers say:
  1. **The session's output is 60 Hz** (`refreshHz` 60.0; frames land on 16.7 ms ticks: at cap 120 19 % of frame intervals are
     0 ticks, 80 % one tick). A cap above 60 cannot show more frames, yet it is the best cap for latency and tail: press-to-screen
     is 15 ms lower than at 60 and 51 ms lower than at 30, p99 24 ms against 34 and 59. INFERRED reason: the engine runs ahead of
     the 60 Hz presentation and a missed tick costs less. Cost: +0.78 W against 60 (+31 %), and the phone reaches thermal status 2
     (39 to 40 C) in the last fight of a 4-fight arm (2 of 3 arms); 60 stays at 38 C, status 1.
  2. **40 is the worst choice**: on a 60 Hz output it alternates one and two ticks (58 % of frames change cadence), the
     "over 1.5x" metric hides it (33 ms is under 1.5 x 25 ms), which is why judder is reported.
  3. **30 saves 0.76 W against 60 (-30 %) but costs 35 ms of press-to-screen and has 44 frames over 50 ms a minute against 1.8**
     (2.4 % of frames over 50 ms), judder 21 %.
  4. **No cap below 120 meets "under 1 % of frames over 1.5x the interval"**: 30, 40 and 60 are at 2.4 to 3.0 % (60: missed
     ticks, 33 ms frames). Applying the brief's rule literally, the only clean cap is 120 and Battery collapses onto it (nothing
     else is within 10 ms of 75 ms). So **the rule as written gives Performance = 120 and no separate Battery profile**.
  5. If the owner accepts 60's pacing as clean (it is the same 3 % as 40 and 30 and the same as every lab 1 to 3 fight), the
     Battery profile is 60: 15 ms slower than 120, 0.78 W (24 %) less, no more frames over 50 ms a minute (1.8 against 1.9),
     38 C against 39.2. That is a judgement call and is the lead's to make; 30 is a different, visibly slower product.

## Harness fixes and additions (all on `test/lab-4`, unit tests in `tools/tests/test_bench_lib.py` and `test_bench_modes.py`)

- **Offline evidence failed every in-session relaunch** (found by the first cap arm): Steam writes `User is offline` at client
  start, not at each game launch, but the check compared it with the launch time. Now it compares with the session's Steam start
  and also fails on any dated `LogOnResponse` line at or after it (my first version failed on Steam's older online sessions from
  Nov 27; fixed to date-compare). Not weakened: a logon after the session start is a new failure.
- Failure teardown did not restore `settings.save`; the cap restore now runs after teardown, with a hash check against
  `/root/lab4-settings-backup/`. Found by hash after the first failed arm, put back by hand, verified (`8ea8e328…`).
- New: `--fps-cap N` / `cap:N`, `--with-power` (Perfetto power rails, trimmed to the fight window by stopping perfetto at the
  window end), pacing figures against the cap in each fight (`over_1p5x_pct`, `p99_over_target`, `uneven_pct`), `--mode sweep`
  (rounds with rotated order), `--cool-below` (ends the kept session first: a game at its menu holds the phone near 39 C),
  `tools/bench/sweep_report.py`, `choose_profiles` (the brief's rule), default `--noise-sd` 0.025. README documents them.

## Push-file and engine paths

- **`--push-file` works** (VERIFIED, `lab4-push-1`): the overlay script `droiddeck-game-env`, identical content (the phone's copy
  and this repo's are both `1d9dec43…`), was staged through the inbox, copied over with the original kept as `.bench-orig`, hashes
  printed (`sha256_original` = `sha256_pushed` = `sha256_local`), the fight ran, and `--stop-after` restored it, hash `1d9dec43…`
  again, no `.bench-orig` left (VERIFIED by `ls`).
- **Engine path in the guest** (VERIFIED by `ls`): `/root/.cache/droiddeck/native/native-engine-135/godot` (80,979,376 bytes,
  mode 0755, with `VERSION` b541595…, `godot.syms`, `kit/` holding `GodotSharp.dll` and `libsteam_api64.so`, and `steam-bridge/`).
  **`native_compat` is not a separate library**: it is compiled into that `godot` executable (the engine's CI greps the binary for
  `native_compat`). So an engine squad pushes one file, that path, with `--push-file build/godot:/root/.cache/droiddeck/native/native-engine-135/godot`.
  INFERRED, not tried: `droiddeck-native-godot run --fetch` may re-fetch when the cache's `.complete` marker or VERSION disagrees with
  the pinned tag, and the pushed file's name has no `/steamapps/` etc., so the harness's target filter accepts it.

## Rule-relevant events

1. **Preflight found**: Lanner 0.7.1 build d1ddd2b as lab-3 left it, session IDLE, offline On, sound Off, media volume 0,
   screen asleep and locked (unlocked with `familiar/tools/unlock.sh`), USB power, battery 77 %, 32.5 C, MemAvailable 2.7 GB,
   Profile 3 parked, **Debugging tools On** (lab-3 had left them Off), `adb` TCP on 5555 per the lead; no sign of another adb
   client acting on the phone at any point (Lanner was in front at every owner check, no unexpected input or app switch).
2. **Saves**: the 2026-11-28 07:38 backup `lanner-save-backup-20261128T153820Z` (made by the cut-off earlier attempt) was
   reused after checking it: manifest of the phone now equals the manifest at its time (332 files, 0 differ), the desktop copy
   passes `sha256sum -c` in all four parts, the tar on the phone and the desktop has the same sha256 `fd778f6b…`. Manifests
   `lab4/manifests/P0-preflight`, `P1-unparked`, `P2-parked`: **after the campaign 332 files, 0 differ and sizes and times equal**
   to P0 (Profile 3 parked again in `/root/lab4-parked-profile3-v0114/`, Steam remote storage `sha256sum -c` against the backup
   list rc=0 with no extra or missing file, `remotecache.vdf` restored from the backup); `last_profile_id` 1; native
   `settings.save` and `.backup` `8ea8e328…` (`fps_limit` 60) as before.
3. **Steam was offline throughout**: each bench session read Offline On, crossed-out icon seen by the harness (141 to 146 px),
   offline evidence checked in each pulled log (all accepted sessions `ok`), no `LogOnResponse` dated 2026-11-29 or later in any
   pulled log. The two sessions I started by hand (profile selection) had Offline On and the icon in the crop I looked at.
4. **Profiles**: the only play was on Profile 3. Profile 1 was selected twice on the game's profile screen only (never entered
   past the menu): to select Profile 3 at 20:30 and back at 00:28; Profile 1's files are hash-identical (manifests). Taps used: the profile badge, a profile card, Quit and Yes on
   the game's quit dialog (also once to quit the game left up by the killed `lab4-sweep-2` arm), checked by screenshot or pixel read.
5. **Debugging tools** were on at the start (left by the earlier attempt), used throughout, **turned Off at 00:30:27 by a real tap**
   (verified `droiddeckctl access` commands false); env lines cleared, none pending.
6. **Mishap**: I typed `droiddeckctl run '<command>'` (it starts a guest program session, not a command): a session in
   `STARTING_GUEST` at ~20:27, stopped by `droiddeckctl stop` within seconds; Steam and the game were not started.
7. **Thermal stops** (the harness did its job): `lab4-aa-2` (battery 39.7 C, status 2), `lab4-sweep-1` cap-120 arm (status 2 at
   its end, data kept), `lab4-aa-4` pair 3 (status 3, 41.6 C). I then raised `--max-thermal-status` to 3 for the sweep and
   added the cool-down. Two runs I stopped myself (kill of my own runner, then the session stopped through the game's menu and
   `droiddeckctl stop`, `settings.save` restored and hash-checked): `lab4-aa-3` (cool-down did not cool a running game) and
   `lab4-sweep-2` after round 1 (enough replicates).
8. **Owner pickup**: none (Lanner in front, USB power, at every check). The phone sat on the charger at 80 % ("not charging").
9. No uninstall, reboot, account change or `adb kill-server`; Chrome and the voice app are force-stopped by the harness; nothing
   pushed to `main`; no release.

## Not done

- A/A to 6 pairs (2 done, third thermal-stopped); an A/A across launches as such (the sweep's two arms per cap stand in).
- Brief 3a, 3b, 3d: `zram-game-late`, the free-memory launch step, `pad-idle-reports`.
- A battery-gauge cross-check of the rail watts; the 120 Hz output mode (`native-hz` switch) that would let a 120 cap show
  frames: the panel's 120 Hz mode is available (`dumpsys display`) but the session's output stays 60 Hz.
- Sweep round 2 (`lab4-sweep-2` r02-c40 was started and discarded), so 120 has 5 measured fights, the others 6.

## Where reasoning was not trivial (for the lead)

Choosing the Battery profile is a judgement the rule cannot make here: the rule's "clean" threshold (1 % over 1.5x the interval)
is met only by 120 on a 60 Hz output, and its 10 ms latency window then admits nothing else. I reported the rule's literal answer
and the natural relaxation (point 5) rather than pick; a stronger model or the owner should decide whether 60 counts as clean.
