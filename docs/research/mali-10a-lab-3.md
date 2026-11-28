# Mali lab 3: lab request #12, our own CPU overhead in a fight (build d1ddd2b, engine 135)

**Questions.** Does `zram-game-late` remove the long frames that followed a game page-out in a fight? What do
`pad-idle-reports` and `hints-idle` save, and do they break input? Did the native launch get its 4 s back? What
do the bridge's own counters say, and does Safe mode cost anything?

**Short answer.**

- **`zram-game-late` cannot be shown to remove long frames, because on this build there are none to remove.**
  In 11 native bridge fights (3 controls, 8 others) the session script paged the game out **0 times** between
  "combat ready" and the end of the window, with or without the switch. The control's watcher now ends in
  `low-memory page-out skipped, swap headroom too small` every time. No frame over 150 ms after the first card in
  any run. What the switch does do: frames over 50 ms per minute 9.3, 10.7 and 9.3 against 13.4, 16.0 and
  13.3 in the controls (three pairs, no overlap), animation p99 35.7, 35.8 and 36.0 against 37.2, 36.0 and
  37.4 ms, and the session script's `bash` + proot fall from 7.2 to 2.9 % of a core while more than 946 MB is
  available.
- **Why the page-outs are gone: the launch fix.** A native bridge launch now skips the free-memory step
  (`method=none`, 0 to 1 ms). `game.engine` comes 2.9 to 4.1 s after the launch request (was 7.7 to 8.1 s by the
  same clock), the first frame at 7.2 to 8.0 s (was 11.6 to 12.0). The other side of it: **the fight now runs
  with 0.8 to 1.17 GB available instead of 1.3 to 1.6 GB** (0.45 GB more of the game stays resident), and seven
  of eleven runs had a window minimum under 1.0 GB, two of the three controls included. No `memory.lmk_risk` in any run.
- **`pad-idle-reports`: Steam's `CSteamControlle` 11.7 to 9.4** (three runs, all 9.4 or 9.5). That misses the
  pass line of 7. Press-to-screen p50 88.2 to 90.1 ms against 89.5 and 90.5: unchanged. Pad, stick, Steam and
  Quick Access buttons and touch all work with it on.
- **`hints-idle`: `game-thread-hints` 2.3 to 0.5 and 0.6.** Passes its number. The log line the request asks
  for (`GameThreadHints: boosting`) does not exist in any run, control included.
- **All three on:** Lanner 24.4 to 22.4, Steam 15.3 to 13.1, fps and p99 inside the control spread, the phone's
  system time not lower (150 to 153 of 800 in every arm).
- **Bridge counters:** the game makes 19 to 35 synchronous round trips per frame and **15 to 30 of them are
  `vkCreateBuffer`**: the engine makes and frees a vertex and an index buffer for every 2D polygon every frame.
  The server spends its handler time in `vkEndCommandBuffer` (0.5 to 0.65 ms each, 236 a second, 5 to 6 MB of
  encoded commands a second). **Safe mode off changes nothing measurable** (bridge server 40.6 against 40.9 and
  41.1, 58.9 fps, p99 36.4 ms) and the picture is intact.
- **Found on the way:** choosing Home in Steam's menu while the game runs leaves the game in front with a pad
  that reaches neither the game nor Steam. It happens with the three switches off too (section 6).

Marks: **VERIFIED** = read in a log, a `summary.json`, a file hash from the phone or a screenshot I looked at;
**INFERRED** = reasoned from those. Times are the phone's clock (PST), Nov 28 2026, 04:30 to 07:33.
Artifacts (outside the repo): `~/projects/droiddeck/output/bench/lab3-*` (bench runs),
`~/projects/droiddeck/output/lab3/` (`S/` hand-driven sessions and screenshots, `arms/` run logs, the bridge
counters' output and the table, `manifests/` save hashes, `scripts/`), the backup
`~/projects/droiddeck/output/sts2-save-backup-20261128T123212Z/`.

## 1. Method

- Build `test/lab-3` d1ddd2b (main + `perf/own-overhead`), CI run 46144872672 (green after one re-run of the
  jobs that failed on `could not pull public.ecr.aws/…` and what depended on them), APK sha256 `c1bf8769…447cd`,
  package `chat.comb.lanner` 0.7.1 (19), signer `a40da80a…f5dc`. Installed at 04:55:20 with `adb install -r` over
  c56cc02, session IDLE. Sign-in, data and Debugging tools state kept.
- Every arm: `tools/bench/run.py --scenario fight --path native --route bridge`, cap 60, Profile 3 (the bench
  profile, unparked for this), Steam offline, sound off, Debugging tools on, Safe mode on except in its own arm.
  Order: control-1, zram-late-1, all-1, pad-idle-1, zram-late-2, all-2, control-2, bridge-stats-1, safe-off-1,
  then by-hand input sessions and the soak (section 5), then control-3, zram-late-3 and the menu run.
- **"Low latency" (session drawer) is on**: the pref `lowLatency` is absent from the session prefs and its
  default is true (VERIFIED: `prefs get session`, `SessionPrefs.lowLatency`). The drawer itself was not opened.
- **Page-outs** are the session script's `== STEP hh:mm:ss zRAM: low memory (available N MB), compressing idle
  game memory` lines in `session.log` (its clock is UTC), counted between the bench's `combat_ready` and
  `window_end` marks; the frames that follow are `frames.csv` rows over 50 ms in the next 5 s. The same was done
  for the watcher's two other lines (`low-memory page-out skipped, swap headroom too small` and `memory
  pressure, compressing the client`).
- CPU is Android's `top -H` over the window (16 samples, 5 s apart; one core = 100).
- **Harness fix.** In one sample per run or so, toybox `top` charges every thread of the app with its time since
  the thread started (`binder` 921, `lmk-risk` 138 in `lab3-control-1`; `lmk-risk` 50, `battery-sysfs` 38 in
  `lab3-all-1`), which put the app at 115 and 34 % in the first summaries. `benchlib.parse_top` now leaves a
  process out of a sample where one of its threads reads over 100 or its sum is over its median sample by more
  than 100. The `cpu.top_*` tables of the lab-3 summaries were recomputed with it (noted in each summary).
  `own-overhead-1.md` section 1 describes the same artefact in the baseline runs.

## 2. Results (native, bridge, fight, cap 60)

**Controls and `zram-game-late` alone** (run names without their `lab3-` prefix are used in the text):

| | `lab3-control-1` | `lab3-control-2` | `lab3-control-3` | `lab3-zram-late-1` | `lab3-zram-late-2` | `lab3-zram-late-3` |
|---|---|---|---|---|---|---|
| Switches on | none | none | none | zram-game-late | zram-game-late | zram-game-late |
| Animation fps | 58.5 | 58.3 | 58.6 | 58.8 | 58.6 | 58.8 |
| Animation p50 / p95 / p99 ms | 16.6 / 22.8 / **37.2** | 16.6 / 22.3 / **36.0** | 16.6 / 22.3 / **37.4** | 16.6 / 22.0 / **35.7** | 16.6 / 22.5 / **35.8** | 16.6 / 22.0 / **36.0** |
| Longest frame ms | 119 | 150 | 127 | 113 | 128 | 116 |
| Over 33 / over 50 ms per minute | 40 / **13.4** | 48 / **16.0** | 48 / **13.3** | 43 / **9.3** | 47 / **10.7** | 47 / **9.3** |
| p99 card plays; enemy turns | 33.8; 37.9 | 35.0; 36.2 | 36.0; 38.0 | 37.7; 35.7 | 35.8; 36.6 | 37.1; 36.0 |
| Frames over 100 ms in the window (s into it: ms) | 1.3: 119 | 1.3: 150 | 1.3: 119, 48.2: 127 | 1.3: 113, 48.2: 108 | 1.1: 104, 1.3: 127 | 1.3: 116 |
| Frames over 150 ms after the first card | 0 | 0 | 0 | 0 | 0 | 0 |
| Game page-outs, combat ready to window end | 0 | 0 | 0 | 0 | 0 | 0 |
| "page-out skipped" lines in the window | 1 | 1 | 1 | 0 | 0 | 2 |
| Steam client compressions in the window | 2 | 2 | 1 | 1 | 2 | 2 |
| Press-to-screen p50 / p95 / p99 ms (answered) | **89.5** / 109.5 / 120.1 (50) | **90.5** / 103.9 / 106.0 (50) | **90.3** / 104.2 / 111.6 (50) | **88.8** / 105.0 / 114.9 (50) | **89.1** / 106.2 / 121.3 (50) | **89.3** / 100.1 / 107.2 (50) |
| MemAvailable mean / min MB | 1153 / 1131 | 802 / 781 | 1011 / 974 | 1141 / 1118 | 1056 / 1027 | 954 / 909 |
| Swap free MB; zram MB; AnonPages MB | 2156; 462; 1823 | 2015; 514; 1788 | 2018; 494; 1845 | 2180; 452; 1813 | 2152; 467; 1847 | 2079; 480; 1890 |
| `Gpu:` + dma-buf heap MB; bridge server MB | 1126 + 937; 1512 | 1148 + 1224; 1761 | 1125 + 1008; 1522 | 1146 + 947; 1522 | 1161 + 958; 1529 | 1152 + 1015; 1518 |
| `memory.lmk_risk`; lmkd kills in the run | 0; 0 | 0; 2 | 0; 3 | 0; 0 | 0; 0 | 0; 1 |
| CPU: game; bridge server; Lanner; Steam; gamescope | 78.0; 40.9; 24.2; 15.3; 11.6 | 78.5; 41.1; 24.6; 15.2; 11.6 | 78.1; 40.8; 24.6; 15.2; 11.6 | 78.9; 41.7; 24.7; 15.3; 11.7 | 78.6; 41.3; 24.6; 15.4; 11.6 | 77.9; 40.7; 24.5; 15.2; 11.6 |
| Steam `CSteamControlle` (threads summed) | 11.7 | 11.7 | 11.7 | 11.8 | 11.9 | 11.6 |
| App: `wl-compositor`; `droiddeck-vsync`; `game-thread-hints`; `HeapTaskDaemon` | 9.4; 5.2; 2.3; 0.8 | 9.4; 5.0; 2.3; 1.0 | 9.5; 4.8; 2.3; 1.0 | 9.6; 5.0; 2.3; 1.0 | 9.6; 5.0; 2.3; 0.9 | 9.5; 4.8; 2.3; 0.9 |
| Session script `bash`; proot | 4.3; 3.1 | 4.3; 3.1 | 4.1; 2.7 | 1.5; 1.2 | 1.6; 1.4 | 2.6; 2.4 |
| Whole phone, `top` header: user; system (of 800) | 153.0; 150.9 | 150.8; 148.8 | 154.7; 157.3 | 152.6; 146.7 | 151.9; 146.4 | 151.7; 151.1 |
| Engine counter: fps, main thread ms (busy) | 58.9, 8.2 (49 %) | 58.6, 8.3 (48 %) | 58.8, 8.3 (49 %) | 59.1, 8.3 (49 %) | 58.8, 8.3 (49 %) | 59.0, 8.2 (48 %) |
| Launch: free-memory step | none, 0 ms | none, 1 ms | none, 1 ms | none, 1 ms | none, 1 ms | none, 1 ms |
| Launch: `game.engine`; first frame; menu (s after the request) | 2.89; 7.17; 27.5 | 3.75; 7.32; 27.9 | 2.9; 8.01; 28.1 | 4.05; 7.66; 27.8 | 3.68; 7.57; 27.8 | 3.93; 8.01; 28.0 |
| Battery °C start, max | 26.5, 29.5 | 30.7, 31.5 | 34.1, 34.1 | 28.9, 30.6 | 30.6, 31.3 | 32.0, 32.3 |
| `name="memory"` denials in app.log | 0 | 0 | 0 | 0 | 0 | 0 |

**The other arms** (Safe mode off and the bridge counters run with the three switches off):

| | `lab3-pad-idle-1` | `lab3-all-1` | `lab3-all-2` | `lab3-safe-off-1` | `lab3-bridge-stats-1` |
|---|---|---|---|---|---|
| Switches on | pad-idle-reports | all three | all three | none | none |
| Animation fps | 58.5 | 58.6 | 58.6 | 58.9 | 58.8 |
| Animation p50 / p95 / p99 ms | 16.6 / 22.5 / **36.6** | 16.6 / 22.9 / **34.4** | 16.5 / 23.1 / **36.0** | 16.5 / 21.8 / **36.4** | 16.5 / 22.2 / **35.8** |
| Longest frame ms | 133 | 128 | 153 | 112 | 129 |
| Over 33 / over 50 ms per minute | 50 / **12.0** | 40 / **10.7** | 48 / **12.0** | 48 / **9.3** | 47 / **12.0** |
| p99 card plays; enemy turns | 37.2; 35.7 | 34.4; 35.3 | 37.4; 36.0 | 36.2; 37.1 | 35.8; 36.1 |
| Frames over 100 ms in the window (s into it: ms) | 1.3: 133 | 1.3: 128 | 1.2: 112, 1.4: 153 | 1.3: 112 | 1.3: 129, 48.1: 106 |
| Frames over 150 ms after the first card | 0 | 0 | 0 | 0 | 0 |
| Game page-outs, combat ready to window end | 0 | 0 | 0 | 0 | 0 |
| "page-out skipped" lines in the window | 1 | 1 | 2 | 2 | 1 |
| Steam client compressions in the window | 2 | 2 | 2 | 2 | 2 |
| Press-to-screen p50 / p95 / p99 ms (answered) | **88.2** / 100.5 / 118.1 (50) | **90.1** / 102.2 / 104.6 (50) | **89.6** / 104.7 / 122.5 (50) | **87.7** / 100.9 / 107.3 (50) | **87.5** / 103.5 / 119.4 (50) |
| MemAvailable mean / min MB | 944 / 914 | 960 / 871 | 821 / 755 | 992 / 968 | 1167 / 1141 |
| Swap free MB; zram MB; AnonPages MB | 2035; 495; 1740 | 2086; 469; 1742 | 2197; 448; 1883 | 1930; 541; 1835 | 1938; 525; 1748 |
| `Gpu:` + dma-buf heap MB; bridge server MB | 1103 + 1204; 1758 | 1121 + 1199; 1761 | 1131 + 1213; 1759 | 1126 + 978; 1514 | 1071 + 968; 1501 |
| `memory.lmk_risk`; lmkd kills in the run | 0; 0 | 0; 0 | 0; 0 | 0; 0 | 0; 0 |
| CPU: game; bridge server; Lanner; Steam; gamescope | 78.6; 41.3; 24.3; 12.9; 11.6 | 79.1; 41.2; 22.6; 13.2; 11.7 | 78.2; 41.0; 22.2; 13.0; 11.5 | 77.5; 40.6; 24.6; 15.2; 11.5 | 78.0; 40.7; 24.2; 15.1; 11.4 |
| Steam `CSteamControlle` (threads summed) | 9.4 | 9.5 | 9.4 | 11.7 | 11.6 |
| App: `wl-compositor`; `droiddeck-vsync`; `game-thread-hints`; `HeapTaskDaemon` | 9.4; 5.0; 2.3; 1.0 | 9.6; 5.0; 0.5; 0.7 | 9.3; 4.9; 0.6; 0.8 | 9.4; 5.0; 2.3; 1.0 | 9.2; 4.9; 2.3; 0.9 |
| Session script `bash`; proot | 4.2; 3.0 | 2.5; 2.1 | 3.6; 2.8 | 4.3; 3.2 | 4.2; 2.9 |
| Whole phone, `top` header: user; system (of 800) | 151.7; 152.0 | 151.2; 150.4 | 155.4; 152.8 | 153.7; 157.1 | 156.8; 154.1 |
| Engine counter: fps, main thread ms (busy) | 58.7, 8.2 (48 %) | 58.9, 8.3 (49 %) | 58.8, 8.3 (49 %) | 59.1, 8.2 (48 %) | 59.0, 8.2 (48 %) |
| Launch: free-memory step | none, 0 ms | none, 1 ms | none, 1 ms | none, 0 ms | none, 0 ms |
| Launch: `game.engine`; first frame; menu (s after the request) | 3.07; 7.31; 28.1 | 3.75; 7.53; 28.0 | 3.96; 7.59; 27.8 | 3.54; 7.48; 28.2 | 3.95; 7.62; 27.8 |
| Battery °C start, max | 30.3, 31.4 | 29.9, 31.1 | 30.6, 31.4 | 30.0, 31.2 | 30.3, 31.4 |
| `name="memory"` denials in app.log | 0 | 0 | 0 | 0 | 0 |

Every run: engine `native-engine-135` on the Mali bridge (`game.engine`, `graphics-report.txt`), the script
completed with no late check, the game quit through its own menu, config restored, no env line left,
`User is offline` in Steam's log, no `memory.lmk_risk`. lmkd kills: two, three and one cached apps (adj 965 to 985) in `control-2`,
`control-3` and `zram-late-3`, none elsewhere.

**Menu, native, bridge** (`lab3-menu-native-bridge-1`, 120 s from L+240 s, Profile 3, `zram-game-late` and
`hints-idle` on as left): 60.0 fps, p50 / p95 / p99 16.7 / 19.0 / 20.7 ms, press-to-screen 84.4 / 95.7 / 102.2
ms, MemAvailable 1289 MB (minimum 1141), `Gpu:` 1108 + 930 MB, bridge server 1495 MB; CPU game 54, bridge server
33, Lanner 23.0, Steam 16.2, session script 1.6 + 1.2; `game.engine` + 3.14 s, first frame + 7.51 s. Lab-2: 60.0;
16.7 / 19.3 / 21.3; 81.1; 1795 MB (the same 0.5 GB as in the fight).

Lab-2's native bridge runs for comparison (c56cc02): 58.5 and 58.4 fps, p99 35.7 and 40.1 ms, longest 138 and
242 ms, 8 and 12 over 50 ms per minute, press-to-screen p50 85.8 and 89.8 ms, MemAvailable 1319 and 1627 MB,
AnonPages 1335 MB, CPU 78; 41; 24; 15; 12, session script 4.3 + 3.5.

## 3. What each change did

### 3.1 No switch

| Change | Expect | Seen | |
|---|---|---|---|
| Launch frees memory only when short | `memory.freed` `reason=game_exec` `method=none`, under 100 ms; `free memory: method=none …` before `engine: native` in session.log | `method=none`, `ms` 0 or 1, available 2848 to 3091 MB unchanged, in all 13 native launches read (11 bench fights, the soak, 1 by hand); the session.log line is there, directly before `engine: native native-engine-135` | **Pass** |
| | `game.engine` at launch + 4.5 s or less; first frame at launch + 8.5 s or less | 2.89, 3.75, 4.05, 3.68, 3.07, 3.75, 3.96, 3.54, 3.95, 2.90, 3.93 s; first frame 7.17 to 8.01 s (bench clock, which starts about 0.6 to 1.7 s before the app logs the request). From the app's own `agent.launch_requested` event in the hand-driven launch: freed + 2.07 s, engine + 2.33 s, first frame + 7.11 s. Lab-2 by the bench clock: 7.68 and 8.13; 11.57 and 12.01 | **Pass** |
| | No `memory.lmk_risk` in a native bridge run | none in 11 fights and the soak | **Pass** |
| Proton untouched | `kill_background…` still | **Not run**: the Proton arm was dropped by the coordinator during the campaign | n/a |
| Compositor thread name | `wl-compositor`, about 9; no `Thread-N` on top | `wl-compositor` 9.3 to 9.6, the app's busiest thread in every run; no `Thread-N` in the table | **Pass** |
| `/proc/pressure/memory` not retried | `name="memory"` in app.log 3 or less | **0** in every run (was 36 and 53). app.log holds the app's own lines, so the single refusal Android logs is not in it; logcat was not searched for it | **Pass** |

Main menu 27.5 to 28.2 s after the request (lab-2: 32 s).

**The cost of the launch fix (VERIFIED as a difference, INFERRED as the cause).** Lab-2's launch ran the balloon,
then the watcher paged the young game out five times before the fight (its first at `available 1016 MB`, when
the game was small enough for the swap rule). Now nothing pushes the game into zram early; by the time the
watcher wants to, the rule `swap free - game resident >= a fifth of swap` fails (swap free 2.0 to 2.2 GB, the
game about 1.5 GB resident, the reserve 757 MB) and it logs `page-out skipped`, every 30 s, for the whole
session. Result in the window: AnonPages 1740 to 1883 MB (lab-2: 1335), MemAvailable 802 to 1167 MB (lab-2:
1319 and 1627). Whether that is better is a choice: the game is never paged out under the player now, and the
phone has 0.45 GB less spare. About 200 MB of the window's dip is the bench itself (Perfetto and `top`):
MemAvailable is 1330 to 1390 MB (1010 to 1200 MB in the high state below) in the two minutes before the
window and comes back after it.

**The 250 MB that comes and goes** (lab-2, section 6, "not explained"): the dma-buf heap is 937 to 1015 MB
in seven of the eleven fights and 1199 to 1224 MB in four (`control-2`, `pad-idle-1`, `all-1`, `all-2`), and the bridge server's
GPU memory 1501 to 1529 against 1758 to 1761 MB. In the sampler it is one step of 256 MB, at load (20 s after
launch) or on entering the fight (115 s). INFERRED: one more 256 MB block of the game's Vulkan allocator
(experiment `vk-blocks-64` exists for that size and was not tried). It does not follow any switch.

### 3.2 `zram-game-late` (arm 2, the one that matters)

| | Control ×3 | `zram-game-late` ×3 | All three ×2 | Pad only |
|---|---|---|---|---|
| Game page-outs, combat ready to window end | 0, 0, 0 | 0, 0, 0 | 0, 0 | 0 |
| `page-out skipped` lines in the window | 1, 1, 1 | 0, 0, 2 | 1, 2 | 1 |
| Steam client compressions in the window | 2, 2, 1 | 1, 2, 2 | 2, 2 | 2 |
| Frames over 50 ms per minute | 13.4, 16.0, 13.3 | **9.3, 10.7, 9.3** | 10.7, 12.0 | 12.0 |
| Animation p99 ms | 37.2, 36.0, 37.4 | **35.7, 35.8, 36.0** | 34.4, 36.0 | 36.6 |
| Longest frame ms | 119, 150, 127 | 113, 128, 116 | 128, 153 | 133 |
| Frames over 150 ms after the first card | 0, 0, 0 | 0, 0, 0 | 0, 0 | 0 |
| MemAvailable mean (min) MB | 1153 (1131), 802 (781), 1011 (974) | 1141 (1118), 1056 (1027), 954 (909) | 960 (871), 821 (755) | 944 (914) |
| `memory.lmk_risk`; lmkd kills | 0; 0, 2, 3 | 0; 0, 0, 1 | 0; 0 | 0; 0 |
| Session script `bash` + proot | 7.4, 7.4, 6.8 | **2.7, 3.0, 5.0** | 4.6, 6.4 | 7.2 |

- **The request's first pass line is met and means nothing here**: no `compressing idle game memory` in the
  window with the switch, and none without it either. The thing the switch was written against did not happen
  in any of the three controls on this build (section 3.1 says why). VERIFIED.
- **Frames over 50 ms per minute are lower with the switch in all three pairs: 9.3, 10.7, 9.3 against 13.4,
  16.0, 13.3**, and the animation p99 is 0.2 to 1.7 ms lower (35.7 to 36.0 against 36.0 to 37.4). The pair was
  run a third time because two runs a side did not settle it; three do not overlap. The all-on runs (10.7,
  12.0) and the pad-only run (12.0) sit between; the Safe-mode-off run, switches off, had 9.3, so one control-like
  run in five is as low as the switch runs. VERIFIED as numbers; that the switch is the cause is INFERRED from
  3 against 3 (4 with Safe-mode-off counted as a control).
- **What the switch changes here** (the likely mechanism, INFERRED): without it the watcher is past its mark
  (1892 MB) for the whole session and every 30 s walks every process's `maps` to pick what to page out before
  the swap rule stops it; with it that walk starts only under 946 MB available. `bash` 4.3 to 1.5, proot 3.1
  to 1.3 in the two runs that stayed above 946 MB; in `zram-late-3` and the all-on runs the fight dipped under
  it in the window (minimum 909, 871, 755 MB), the walk ran again (2, 1, 2 `skipped` lines) and the script cost
  5.0, 4.6, 6.4.
- The longest frame of every run (104 to 153 ms) is 1.1 to 1.4 s into the window: the first card. It is there
  with and without the switch, and in lab-2 (119, 138 ms). In five of the six control, pad-only and
  all-on runs a watcher line (client compression or `page-out skipped`) falls in the same two seconds; in
  `control-3` and the three switch-alone runs none does and the frame is 119, 113, 127 and 116 ms all the same. So the first card's frame is
  the game's, not the watcher's. INFERRED.
- No frame over 150 ms after the first card in any run; the one other frame over 100 ms (106 to 127 ms, 48 s
  into the window, the last End Turn) appears in 3 of 11 runs, one of them with the switch.
- The request's fail lines: no `memory.lmk_risk` (**pass**); lmkd kills 0, 0, 1 against 0, 2, 3 in the controls
  (**pass**; all cached apps, adj 965 to 985); "MemAvailable minimum under 1.0 GB" is crossed in `zram-late-3`
  (909 MB) and both all-on runs (871, 755), and equally in `control-2` (781), `control-3` (974) and the pad-only
  run (914): it follows the launch change and the 256 MB state, not this switch.

### 3.3 `pad-idle-reports` (arm 3)

- `CSteamControlle` is **three** threads, not two: 6.6 + 2.9 + 2.2 = 11.7 in the controls and 5.3 + 2.1 + 2.0 =
  **9.4** with the switch (`pad-idle-1`), 9.5 and 9.4 with all three. Steam as a process 15.3 to 12.9. **Fail
  against "7 or less"**; the saving is 2.3, not 7. INFERRED: most of what those threads cost is not the report
  count (the Deck loop went from 1000 to 250 reports a second and its reader lost a fifth).
- Press-to-screen p50 / p95: 88.2 / 100.5 ms (pad only), 90.1 / 102.2 and 89.6 / 104.7 (all on), controls 89.5 /
  109.5 and 90.5 / 103.9. **Pass** (within 3 ms; p95 not worse). Every scripted step landed in all three runs
  (no late check).
- **Hands-off input check** (all three switches on, session 58, screenshots in `S/`): in Steam's library one
  d-pad press moved the focus one tile, two quick presses two tiles, a 0.9 s stick hold four tiles and then it
  stopped (same picture 2 s later); the Steam button opened the menu and B closed it; Quick Access opened and
  closed; a touch drag scrolled the page down and back. In the game's main menu: down, two quick downs, up each
  moved the focus by exactly that; a 0.9 s stick hold moved it one entry (the game does not repeat) and it
  stayed. Steam button over the game, then Resume, three times in a row (session 59): menu shown, game back,
  next d-pad press moved the game's focus by one each time. Touch on the game's menu worked. **Pass**: nothing
  dropped, nothing stuck.
- Not checked by hand: a d-pad button held down (the agent bridge's pad press has a fixed short hold; the stick
  hold was used instead).

### 3.4 `hints-idle`

`game-thread-hints` 2.3 (every run without it) to **0.5 and 0.6**; `HeapTaskDaemon` 0.8 to 1.0 without, 0.7 and
0.8 with. **Pass** (1.2 or less). The second check cannot be made: `GameThreadHints: boosting` is logged with
its own tag, app.log does not carry that tag (0 lines in the baseline `fight-native-bridge-3` and in lab-2's
runs as well), and a `logcat -s GameThreadHints` stream over four of these sessions (two with the switch, two
without) caught no line at all. So either nothing is ever boosted in these sessions or the line is lost; not
looked into.

### 3.5 All three on (arm 4)

| CPU, one core = 100 | Control-1, -2 | All-1, -2 |
|---|---|---|
| Game `sts2` | 78.0, 78.5 | 79.1, 78.2 |
| Bridge server (`libvkbridge_ser` + `mali-event-hand`) | 40.9, 41.1 (35.0 + 5.9) | 41.2, 41.0 |
| Lanner | 24.2, 24.6 | **22.6, 22.2** |
| `wl-compositor`; `droiddeck-vsync`; `game-thread-hints`; `mali-event-hand`; `HeapTaskDaemon` | 9.4; 5.1; 2.3; 1.3; 0.9 | 9.5; 5.0; 0.55; 1.3; 0.75 |
| Steam | 15.3, 15.2 | **13.2, 13.0** |
| `CSteamControlle` (three threads); `steam`; `IPC:CSteamEngin` | 11.7; 2.0; 1.5 | 9.45; 2.1; 1.55 |
| Session script `bash`; proot | 4.3; 3.1 | 2.5 and 3.6; 2.1 and 2.8 |
| gamescope | 11.6 | 11.6 |
| `top` header user; system (of 800) | 152; 150 | 153; 152 |

Against the request: app 24 to about 22 **pass**; Steam 15 to about 8 **fail** (13.1); whole-phone system time
down **fail** (no change; the 1 kHz loops were not what it is made of); animation p99 and fps not worse than
the control spread **pass** (58.6, 58.6 fps against 58.5, 58.3; p99 34.4, 36.0 against 37.2, 36.0).

## 4. Bridge instruments (arm 6)

### 4.1 `VKBRIDGE_STATS=10` (`lab3-bridge-stats-1`)

`--env VKBRIDGE_STATS=10` reaches every bridge client; the game's counters land in `native-engine.log`, the
others' in the client log. The server's half needs the same line in `files/vkbridge-pipelines/env` (written for
this one session through the rootfs, removed after; VERIFIED gone). The run itself measured like a control
(58.8 fps, p99 35.8 ms, bridge server 40.7), so the counters cost nothing visible. Output kept in
`~/projects/droiddeck/output/lab3/arms/bridge-stats-*.txt`.

**The game, per 10 s inside the fight window** (four blocks; about 590 frames each):

| Command | Synchronous | Asynchronous | Per frame |
|---|---|---|---|
| `vkCreateBuffer` | 8778 to 17637 | 0 | **15 to 30 round trips** |
| `vkDestroyBuffer` | 0 | 8757 to 17684 | 15 to 30 |
| `vkBindBufferMemory` | 0 | 5925 to 10566 | 10 to 18 |
| `vkQueueSubmit` | 0 | 2316 to 2389 | 4 |
| `vkEndCommandBuffer` | 0 | 1737 to 1794 (48 to 61 MB encoded) | 3, about 28 to 35 KB each |
| `vkResetFences`; `vkResetCommandPool` | 0 | 1737 to 1792; 1158 to 1195 | 3; 2 |
| `vkGetFenceStatus` | 1158 to 1195 | 0 | 2 round trips |
| `vkWaitForFences`; `vkImportSemaphoreFdKHR` | 579 to 598 each | 0 | 1 round trip each |
| `vkAllocateDescriptorSets` | 167 to 755 | 0 | 0.3 to 1.3 |
| **All** | **11354 to 20780** | 22165 to 36843 | **19 to 35 round trips**, 37 to 62 async |

**gamescope, same window:** 3785 round trips per 10 s, 6.4 per frame: `vkGetSemaphoreCounterValue` 2604 (4.4 per
frame) and `vkWaitSemaphores` 1181 (2 per frame); everything else asynchronous.

**The server, per 10 s inside the window** (all clients; five blocks):

| Command | Calls | Time ms | Each |
|---|---|---|---|
| `vkWaitForFences` | 580 to 596 | 3888 to 4869 | 6.6 to 8.2 ms (waiting for the GPU, not CPU) |
| `vkWaitSemaphores` | 1158 to 1194 | 1494 to 2084 | 1.3 to 1.8 ms (the same) |
| `vkEndCommandBuffer` | 2319 to 2388 | **1197 to 1512** | 0.51 to 0.65 ms |
| `vkQueueSubmit` | 2899 to 2985 | 323 to 346 | 0.11 ms |
| `vkResetCommandPool` | 1161 to 1193 | 73 to 75 | 0.06 ms |
| `vkCreateBuffer` | 8781 to 17873 | 50 to 66 | 3.7 to 5.7 us |
| `vkDestroyBuffer`; `vkBindBufferMemory` | 8787 to 17877; 5921 to 10699 | 25 to 38; 18 to 23 | 2 to 3 us |
| In handlers; waiting for order | | 7329 to 8809; 1944 to 2874 | |

Reading it:

- **The wasteful synchronous pattern is `vkCreateBuffer`: 15 to 30 round trips per frame, 77 to 87 % of the
  game's round trips.** Where it comes from (VERIFIED in source for the Spine part): `spine_compat.cpp` hands
  each run of slots to `RenderingServer::canvas_item_add_triangle_array`, and the engine's
  `RendererCanvasRenderRD::request_polygon` makes a vertex buffer and an index buffer for each such polygon and
  frees them when the item is redrawn, which for an animated skeleton is every frame ("each array the canvas
  gets is a polygon with buffers of its own, made and freed every frame", the comment in that file). The
  engine's counter says 5 batches per frame for the two skeletons of this fight, so 10 of the 15 to 30; the
  rest are the other 2D polygons redrawn each frame (INFERRED; `canvas_poly_batch.py` describes them and is off
  by default). `vkCreateBuffer` returns a handle, so the bridge waits for the server each time.
- What it costs: on the server almost nothing (50 to 66 ms per 10 s). On the game's main thread each is a
  socket round trip (17.8 us in the session's self-test, more when the server's thread has to wake): 0.3 to
  0.5 ms per frame at the self-test figure, which is 4 to 6 % of the 8.2 ms the main thread works per frame.
  INFERRED from the two numbers; not measured in the fight.
- **The server's 41 %** is, by handler time, `vkEndCommandBuffer` (12 to 15 % of a core: replaying 5 to 6 MB a
  second of recorded commands), `vkQueueSubmit` 3.3 %, the rest under 1 % each: about 20 % in handlers that are
  not waits. The other half is outside the handlers (reading the socket, decoding, the ordering lock, the
  driver's event thread at 5.9). So the commands to shrink are the ones inside the command buffers, which this
  instrument does not break down, not a single hot call.
- "A third of the game's main thread in the bridge's client" (the baseline's profiler): one `vkWaitForFences`
  per frame blocks 6.6 to 8.2 ms in the server, 40 to 49 % of wall time. INFERRED: most of that third is the
  game waiting for its previous frame on the GPU through the bridge, not bridge overhead.
- gamescope polls a timeline semaphore 4.4 times per frame with a synchronous `vkGetSemaphoreCounterValue`; a
  second, smaller pattern of the same kind.

### 4.2 Safe mode off (`lab3-safe-off-1`)

The switch is the button under the GPU row in Settings > Advanced (`Safe mode: on` / `off`, pref
`vkBridgeSafe`, written to `files/vkbridge-pipelines/mode`). Off: the server logs `mode: performance (Setup)`
and `performance mode: on wait_retry,vb_split,view_counts; off viewport_flip,…` (VERIFIED).

| | Controls | Safe mode off |
|---|---|---|
| Animation fps; p99 ms; longest | 58.5, 58.3; 37.2, 36.0; 119, 150 | 58.9; 36.4; 112 |
| Over 33 / over 50 ms per minute | 40 / 13.4, 48 / 16.0 | 48 / 9.3 |
| Press-to-screen p50 / p95 ms | 89.5 / 109.5, 90.5 / 103.9 | 87.7 / 100.9 |
| Bridge server; game; gamescope CPU | 40.9, 41.1; 78.0, 78.5; 11.6 | 40.6; 77.5; 11.5 |
| Engine counter main thread ms | 8.2, 8.3 | 8.2 |
| Bridge server GPU memory MB | 1512, 1761 | 1514 |

**Picture intact** across the session: Steam's library, the game's menu, the fight at five points, the pause
menu and the quit dialog looked at (`arms/safe-off-sheet.png`), the bench's bar and hand checks all passed. **No
gain**: every number is inside the control spread. Safe mode was put back **on**.

## 5. The 120 cap for 30 minutes (asked for during the campaign instead of the Proton arm)

Native, bridge, `zram-game-late` and `hints-idle` on, the native engine's own `settings.save` with `fps_limit`
120 (the file copied aside first; Steam's remote storage and Proton's settings not touched). The bench cannot
loop its fight (the script must not win it and a relaunch per loop is not a soak), so the game **stood in the
bench fight on Profile 3 for 30 minutes**: Continue, then one focus move right and back every 15 s (the latency
probe's inputs; no card played), temperature and thermal status every minute, frame times from the session's
`frames.csv`. No Perfetto, no `top`. Session 61, 06:27 to 07:00.

| Minute | fps | p50 ms | p99 ms | longest ms | over 50 ms | battery °C | thermal status | MemAvailable MB |
|---|---|---|---|---|---|---|---|---|
| 1 | 84.4 | 11.9 | 17.0 | 33 | 0 | 33.0 | 0 | 1376 |
| 5 | 83.5 | 12.1 | 16.7 | 31 | 0 | 33.7 | 0 | 1315 |
| 10 | 83.4 | 12.1 | 16.8 | 31 | 0 | 34.2 | 0 | 1311 |
| 15 | 83.2 | 12.1 | 17.0 | 30 | 0 | 34.6 | 0 | 1295 |
| 20 | 83.5 | 12.1 | 17.0 | 29 | 0 | 34.7 | 0 | 1308 |
| 25 | 82.6 | 12.1 | 16.9 | 46 | 0 | 34.8 | 0 | 1299 |
| 30 | 83.1 | 12.1 | 17.3 | 32 | 0 | 34.8 | 0 | 1321 |

- **Whole 30 minutes: 83.2 fps, p50 12.1, p95 14.3, p99 16.8 ms, longest frame 46 ms, none over 50 ms**, 0.5 a
  minute over 33 ms. Every minute is between 82.5 and 84.4 fps with p99 15.8 to 17.5 ms: no drift.
- **Battery 32.6 to 34.8 °C, flat from minute 22; thermal status 0 throughout; no CPU policy capped.** The
  early-stop rule (status over 1) never came near.
- MemAvailable 1266 to 1380 MB, no `memory.lmk_risk`, no game page-out, no `page-out skipped` line (the switch),
  51 Steam client compressions (one every 30 to 60 s, as in every session).
- This is the idle fight (two skeletons breathing, a card lifting four times a minute), not card play: the
  played fight at this cap was 85.7 fps with p99 28 ms in the earlier single run (`fight-native-bridge-cap120`).
  It says the phone holds the 120 cap's load for half an hour without heating up; it does not give a p99 for
  animations under play at 120.
- After the session the game had rewritten `settings.save` (and its `.backup`) with the 120 in it
  (`6151e212…`); both were put back from the copies and read `8ea8e328…ec43b` again, `fps_limit` 60 (VERIFIED,
  `cmp` identical). The copies stay in `/root/lab3-settings-backup/`.
- The fight was left by Start, Save and Quit, Quit, Yes with the pad; the saved run did not move.

## 6. Findings beside the checklist

1. **Home from Steam's menu while the game runs kills the pad** (VERIFIED twice, once with all three switches
   on, once with all off; sessions 59 and 60, screenshots `S/gt-on-1/hsheet.png`, `S/gt-off-1/hsheet.png`).
   Steam button, down to Home, A: the game stays in front (gamescope's focus still the game, Steam's log says
   `OnFocusWindowChanged to game window`), and from then on d-pad presses do not move the game's focus and the
   Steam button no longer opens the menu (`Guide button sent to JS`, no focus change). Touch still reaches the
   game. The only way out found was ending the game. Not caused by lab-3's switches; not looked into further.
2. **The first tap after pad use only moves the game's focus**: with the pad dead, a tap on Quit highlighted it
   and the next tap, meant for the dialog's No, landed on Continue and loaded the bench fight on Profile 3. The
   fight was at its start and was left by ending the game from Steam; the saved run did not move (the later
   bench and soak sessions found the same hand and 45 HP).
3. `com.google.android.gms` took 33 to 35 % of a core for 15 s inside the window of `lab3-all-1` (three `top`
   samples): background noise the bench does not control.
4. Steam's Quick Settings shows "Wi-Fi" on while Steam is offline; the offline icon stays in the header.

## 7. Lab request #12, line by line

| Line | Result |
|---|---|
| Launch: `method=none`, under 100 ms, session.log line | **Pass** |
| Launch: `game.engine` at + 4.5 s or less, first frame at + 8.5 s or less | **Pass** (2.9 to 4.1; 7.2 to 8.0) |
| Launch: no `memory.lmk_risk` in a native bridge run | **Pass** (0 of 12 sessions) |
| Launch: Proton still `kill_background…` | Not run |
| `wl-compositor` named, about 9 | **Pass** (9.3 to 9.6) |
| `name="memory"` in app.log 3 or less | **Pass** (0) |
| `pad-idle-reports`: `CSteamControlle` 7 or less | **Fail** (9.4, 9.5, 9.4; from 11.7) |
| `pad-idle-reports`: press-to-screen p50 within 3 ms; every step lands | **Pass** |
| `hints-idle`: `game-thread-hints` 1.2 or less | **Pass** (0.5, 0.6) |
| `hints-idle`: a `GameThreadHints: boosting` line in app.log | Cannot be read: no such line in any run, control and baseline included |
| `zram-game-late`: no page-out line in the window, both runs | **Pass** (three runs), and the three controls have none either |
| `zram-game-late`: frames over 50 ms and p99 not above the controls | **Pass** (9.3, 10.7, 9.3 against 13.4, 16.0, 13.3; 35.7, 35.8, 36.0 against 37.2, 36.0, 37.4) |
| `zram-game-late`: no frame over 150 ms after the first card | **Pass** (0; controls 0) |
| `zram-game-late`: no `lmk_risk`, lmkd kills not above control, minimum over 1.0 GB | No `lmk_risk`, kills below control: **pass**. Minimum 1118, 1027, **909** MB alone and 871, 755 MB with all three: under the line in three of five, as in two of three controls (781, 974) |
| All three: app 24 to about 22 | **Pass** (22.6, 22.2) |
| All three: Steam 15 to about 8 | **Fail** (13.2, 13.0) |
| All three: whole-phone system time down | **Fail** (150 to 153 in every arm) |
| All three: p99 and fps not worse than the control spread | **Pass** |
| Regression: pad in Steam and in the game, Steam and Quick Access buttons | **Pass** (section 3.3) |
| Regression: touch on Steam's interface (tap, scroll, drag) | **Pass** for scroll and drag; a tap on Steam's interface was not made (taps on the game were) |
| Regression: leave the game to Steam and come back | Steam's menu and Resume: **pass**, 4 of 4. Home: **broken, with and without the switches** (section 6) |
| Regression: quit through the game's menu; next session starts | **Pass** (every bench run; 14 sessions started one after another) |
| Proton bridge fight with `zram-game-late` | Not run (dropped) |
| `VKBRIDGE_STATS=10` | Done (section 4.1) |

## 8. Recommended configuration, and how the phone was left

**On:** `native-engine`, `bridge-default` with the route on the bridge and owned by Auto (`vkBridge=true`,
`maliRouteBy=auto`, `bridgeDefaultUndo=false|false|`), and two of the three new switches:

- **`zram-game-late` On**: fewer frames over 50 ms in three pairs of three, p99 not worse, less session-script
  CPU, no low-memory warning, lmkd kills not above control, 30 minutes at the 120 cap without a hitch.
- **`hints-idle` On**: its number passed (2.3 to 0.5), nothing got worse in two all-on fights, the menu run and
  the soak.
- **`pad-idle-reports` Off**: it did not reach its pass line (9.4 against 7 or less). It did no harm in three
  fights and the hands-off check and saves 2.3 % of a core, so switching it on is safe; it is off only because
  the rule for this campaign was "passed".

**Safe mode on** (as found; off was not better). `present-dmabuf` Off.

Also as left (VERIFIED at 07:33): build `test/lab-3` d1ddd2b; the game quit; **Profile 1 selected** (the game's
profile screen, then Quit, Yes from its menu on the native engine, 07:31); session IDLE; Offline mode On; Game
sound Off, boot-movie Sound Off, media volume 0; stay-awake on (`stay_on_while_plugged_in` 2, as found);
Debugging tools Off; no env line (pending, persistent or active) and no `env` file in the bridge's cache folder;
Lanner in front; USB power, 32.7 °C. Against the state found, the Advanced tab differs in exactly two rows
(`hints-idle`, `zram-game-late`). The pref `vkBridgeSafe` now exists with the value true (it was absent, which
means true).

**Saves at the end (VERIFIED by hash):**

- A manifest of Steam remote storage and both mirrors taken before the first session and after the last: **332
  files, 0 differ** (`manifests/S0-before.txt`, `Z2-parked.txt`). Profile 1's `progress.save` is
  `29d08792…451a81` in remote storage, as in the backup.
- Steam remote storage is **byte-identical to the cloud's state**, index included: all 112 files pass `sha256sum
  -c` against the `…T073323Z` list and against this campaign's backup list, no extra or missing file, sizes and
  times of the 111 data files as at the start. The index `remotecache.vdf` has the cloud-state content and
  the older file time of the copy it was restored from.
- **Profile 3 is parked again**, in `/root/lab3-parked-profile3-v0114/` (remote storage's three files, both
  mirrors' folders, the index that lists them). To bench again: Debugging tools on, run
  `~/projects/droiddeck/output/lab3/scripts/unpark-lab3.sh` in the rootfs, select Profile 3 in the game. Lab-2's
  parked copy (`/root/lab2-parked-profile3-v0114/`) is untouched and now one campaign old.
- The native `settings.save` and its `.backup` are `8ea8e328…ec43b` (`fps_limit` 60), as before the soak.

## 9. Rule-relevant events

1. **Steam was offline for the whole campaign.** 18 sessions (ids 48 to 65: 12 bench, 6 by hand). Before each:
   Offline mode read On in Settings; the crossed-out icon in Steam's header (found by the harness in the bench
   runs, looked at in the crops of the six hand-driven sessions); `User is offline` in Steam's log of every
   session that launched the game (all 18). No `LogOnResponse` in any pulled log. No online window.
2. **Sound**: media volume 0, Game sound Off, boot-movie Sound Off read before every session (the bench and
   `startoff` both stop if one is wrong); never changed.
3. **Profiles**: every fight on Profile 3. Profile 1 was on screen twice, at the main menu only (04:57 to select
   Profile 3, 07:30 to select it back and quit); nothing was played on it and its files are hash-identical to
   the backup. Profile 2 not opened. No run created or abandoned; the bench run is still at the start of floor 1.
4. **One unintended input**: a mis-aimed tap pressed Continue on Profile 3 (section 6, item 2) and loaded the
   bench fight; nothing was played. Three sessions ended the game with `droiddeckctl quit` (Steam's own stop)
   instead of the game's menu because the pad was dead after the Home test: sessions 58, 59 and 60, all on
   Profile 3.
5. **Debugging tools** on 04:31:59, off 07:32:51 (real taps). Env lines: `VKBRIDGE_STATS=10` for one session,
   cleared by the bench; `files/vkbridge-pipelines/env` written for the same session and removed. `prefs set`
   not used. Safe mode switched off for one session and back on.
6. **Files changed by hand in the rootfs**: the unpark and park of Profile 3; `fps_limit` in the native
   `settings.save` for the soak, restored; the bridge's `env` file. Backup first: `/root/lanner-save-backup-
   20261128T123212Z/` on the phone (16 MB) and `sts2-save-backup-20261128T123212Z/` on the desktop, every file
   hashed at the source and both copies checked (`sha256sum -c`, all OK; tar `22610a31…63b7`); no binaries.
   Against the `…T104001Z` backup, remote storage had 0 differences.
7. **Prompts answered**: "Quit Game" Yes at each exit. No sign-in prompt, no purchase, no cloud dialog, no
   permission prompt on the desktop side refused a command.
8. **Owner pickup**: none. Lanner was in front and the phone on USB power at every check. Chrome and
   `chat.comb.familiar.voice` were force-stopped before each session (the harness does it).
9. **CI**: one `ghf run rerun 46144872672 --failed` (the ECR pull failure). Nothing pushed to `main`, no release.
10. Left on the phone: the new backup, `/root/lab3-parked-profile3-v0114/`, `/root/lab3-settings-backup/` (two
    small files), and everything lab-2 left.

## 10. Not done

- The Proton arms (the fight with all three on, and #12's Proton launch check): dropped by the coordinator.
- A fight played at the 120 cap; the soak is the idle fight.
- Why `CSteamControlle` still costs 9.4, why no `GameThreadHints` line is ever logged, what the Home bug is.
- `vk-blocks-64` against the 256 MB step; a control with the launch step forced back on, which would say how
  much of the lost 0.45 GB is the launch change and how much the swap rule.
- A d-pad button held by hand, a tap on Steam's own interface, the session drawer's "Low latency" row looked at.
- The Perfetto traces (one per bench run) were not analysed.
- The round trip's real cost on the game's thread in a fight (only the self-test's 17.8 us is known).
