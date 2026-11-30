# The batched driver: a turn as one input sequence, waits on what the game says (design note)

Branch `bench/batched-driver` (from `test/lab-8-prep`). Code: `tools/bench/batchlib.py`, `run.py --driver batched`,
`direct_fight.py --driver batched`; tests `tools/tests/test_bench_batch.py` (28); desktop proof `tools/bench/desktop/`.
Nothing here was run on the phone (a lab runner had it). Marks: **VERIFIED** = read in the game's code (v0.114.0, the owner's
installed copy, decompiled copy under `~/projects/droiddeck/output/direct/mono-init/src`; no game code is in the repository),
in its project file (`project.binary` read from the pack), in a lab log, or measured on the desktop. **INFERRED** = reasoned.
**PHONE** = needs the phone to confirm.

The owner: "The play loop is slow. Why can't you just queue up a bunch of card plays and autonomously execute?" and "I tend to
think up a sequence of actions and execute really quickly and it's really important for that to be fast and satisfying."

## 1. Answer

The game already queues card plays. The stepwise bench driver waits for something the game does not need: 45 of the 53 seconds
of lab 4's scripted fight are fixed sleeps (2 s after every card, 0.8 s inside a card, 6 s after every End Turn). The batched
driver sends a whole turn (9 presses) in one `adb shell`, 150 ms apart, then waits for the game's own log lines (the turn's
cards, then the enemy's move) and for the hand to come back, instead of for a time. Estimated fight: 53 s of script to about 26 s
(section 6); the rest is the game's own enemy turns. It plays the same presses in the same order, so the same cards on the same
target; what changes in the measured window is stated in section 5.

## 2. How the game reads keyboard and controller (VERIFIED)

### 2.1 Layers

1. **Engine:** Godot's joypad, key and touch events. The project's own InputMap has no bindings for the game's `ui_*` / `mega_*`
   actions (all empty in `project.binary`); it has `controller_*` actions bound to joypad buttons of any device and `raw_*`
   axis actions (below).
2. **`NControllerManager`** (`_Process`, `_Input`): the input type (MouseAndKeyboard, Controller, KeyboardOnlyMode), logged as
   `CONTROLLER DETECTED` / `MOUSE DETECTED` / `KEYBOARD-MODE DETECTED`. The first pad press in a mode only switches mode and is
   swallowed (marked handled). Its per-frame strategy only flattens sticks and triggers (Steam Input when Steam lists a pad,
   otherwise Godot's joypad); buttons and the d-pad need no per-frame code.
3. **`NInputManager`:** `_UnhandledKeyInput` turns a key into the game's action with `Input.ParseInputEvent(InputEventAction)`
   (by `Keycode`; echoes ignored); `_UnhandledInput` does the same for `controller_*` actions. Both start with
   `NGame.IsGameFocusedWindow()` and `!Transition.InTransition`; those are the only gates. No timer, no debounce, no hold time.
4. **Screens** react to the game's actions (`ui_select`, `ui_confirm`, `ui_end_turn`, `mega_*`) in `_Input` / `_UnhandledInput` /
   `_GuiInput`, or through `NHotkeyManager` (hotkey press and release bindings of controls; blocked only by a blocking screen).

### 2.2 Actions and bindings

Defaults, from `NInputManager` (keyboard) and `ControllerConfig` (pad). "Pad" is the Xbox-style layout Lanner's pad reports.

| Game action | Mouse + keyboard mode | Keyboard-only mode (pref `KeyboardMode`) | Pad (agent button name) |
|---|---|---|---|
| select (activate the focus; confirm a target) `ui_select` | no key (click or tap) | Space | A (`a`) |
| confirm / proceed `ui_confirm` | E | Enter | Y (`y`) |
| end turn `ui_end_turn` | E | E | Y (`y`) |
| cancel / back / skip `ui_cancel` | Esc | Esc | B (`b`) |
| top panel / potion `mega_top_panel` | no key | W | X (`x`) |
| play card N (hand position 1 to 10) `mega_select_card_N` | **1 to 9, 0** | **1 to 9, 0** | none (the hand is navigated) |
| move focus / target `ui_up..right` | arrows | arrows | d-pad |
| draw pile / discard pile `mega_view_draw_pile` / `_discard_pile` | A / S | A / D | LT / RT (triggers) |
| deck, tab left / exhaust, tab right | D / X | Q / F | LB / RB |
| map `mega_view_map` | M | Tab | Back (`back`) |
| pause and back `mega_pause_and_back` | Esc | Esc | Start (`start`) |
| peek `mega_peek` | Space | S | L3 (`l3`) |
| second stick (`ui_alt_*`) | none | none | right stick |

- Rewards, events, rest sites: the **proceed** button is `ui_confirm` (E / Y), **skip** on a card choice is `ui_cancel`
  (`NChoiceSelectionSkipButton`), a choice is a focused control activated with `ui_select` (A) or a tap. Menu navigation is the
  d-pad plus A; a tap on a menu entry first highlights it and a second activates (lab notes), the d-pad plus A does not need that.
- Joypad button numbers in the project: A 0, B 1, X 2, Y 3, Back 4, Start 6, L3 7, LB 9, RB 10, d-pad 11 to 14; sticks and
  triggers are axes (`raw_*`) and are the only things that need the per-frame step.
- **Number keys do not work in Controller mode.** `NPlayerHand._UnhandledInput` returns at once when the input type is
  Controller; they work in Mouse and Keyboard and in Keyboard-only mode. The other hotkeys (E, M, D, ...) work in every mode.
- **Card plays, per mode:** Controller and Keyboard-only use `NControllerCardPlay`: A (or `1`..`0` in keyboard-only) selects the
  card, the camera centres it, a single-target card puts the focus on the **last targeted enemy or the first one**, and the
  **second A (`ui_select`) confirms**; a no-target card plays on the second A as well. That is why the script is `a, a` for every
  card. Mouse and keyboard mode uses `NMouseCardPlay`: `1`..`0` picks the card ("started via shortcut"), then **a click**
  releases it on a target or in the play zone; there is no key for that, so a pure keyboard turn needs a pointer or a tap
  between the number key and the next one. Right click / `ui_cancel` cancels either.
- **End turn** (`NEndTurnButton`): the release of the press does it (`OnRelease`); with the pref `IsLongPressEnabled` it needs a
  0.5 s hold (`NEndTurnLongPressBar`). `CanTurnBeEnded` is only "no card in play and the hand in Play mode". It enqueues an
  `EndPlayerTurnAction`, **behind the cards still resolving**. A second press while the player is ready **un-ends** the turn
  (`UndoEndPlayerTurnAction`): press End Turn once per turn. The first end-turn with playable cards left shows a one-time FTUE
  modal unless the profile has seen it (the bench profile has).

### 2.3 What happens to inputs while an animation plays

- **Card plays are queued by the game, not by us.** `TryPlayCard` calls `TryManualPlay` synchronously and finishes the
  `NCardPlay`; the card moves to `NCardPlayQueue` (0.35 s tweens, visual only) while the action queue resolves it. Nothing in
  the hand's `_UnhandledInput` waits for the card's animation. The log line `Player 1 playing card X (targeting Y)` is written
  when the action runs, in order.
- **The only locks on selecting a card:** one card in selection at a time (`InCardPlay`: a new selection while one is in
  progress cancels the first), `PlayerActionsDisabled` (set the moment End Turn is pressed locally, and until the turn-start
  hooks have run: cards cannot be played during the enemy's turn or in the first moments of the next one), `Peek` active,
  `InTransition`, and a card that `CanPlay` rejects (energy; a thought bubble).
- **There is no input buffer.** No class on the input path (`NInputManager`, `NControllerManager`, `NHotkeyManager`,
  `NPlayerHand`, `NCardPlay*`, `NTargetManager`) stores an event for later; a press that arrives while a gate is closed is
  dropped, not replayed. Godot itself holds an event until the next frame's flush (`use_accumulated_input`, input-1 stage 5);
  the game's second hop (`controller_*` to `ui_*`) is delivered in the same flush.
- **What a dropped press costs:** a lost second A leaves the card in targeting, and the next card's first A then confirms the
  old one: a cascade. The batched driver therefore checks every turn's cards against the log (section 4) and stops the arm on the
  first mismatch.

### 2.4 Timing the input layer accepts (desktop proof, VERIFIED)

`tools/bench/desktop/input_engine.sh` runs the owner's installed game on the Direct desktop engine (headless, no Steam, no
network, saves hidden; the harness of `direct/lab8`'s `pad_engine.sh`) with `inputprobe/InputProbe.cs`, which injects joypad
and key events into the game's own `NControllerManager` / `NInputManager` and counts the game's action events. Output:
`~/projects/droiddeck/output/bench-driver/input-engine/r2.txt`. It runs the input layer only (the game sits at its own Steam
dialog; no combat), so "accepted" means "the game produced its action", not "the fight reacted".

| Series (5 to 10 presses) | Actions out / presses | Arrival |
|---|---|---|
| pad, hold 0, 1, 2, 3, 6 frames, gap 10 frames | 5/5 each, pressed and released | next frame |
| pad, hold 1 frame, gap 0, 1, 2, 3 frames, burst of 10 | 10/10 each | 1 frame per press, in order |
| pad, hold 0 and gap 0: 10 presses in one frame | 10/10, in order | **all in the next frame** |
| Y (end turn + confirm), hold 0, gap 1 frame | 6/6 `ui_end_turn` | |
| d-pad right, hold 0 and gap 0, burst of 10 | 10/10 | next frame |
| key E, hold 0, 1, 3 frames | 5/5 `ui_end_turn` | |
| keys `1`, `5`, `0`, `M`, hold 0 or 1, gap 0 to 2 | 10/10, 10/10, 5/5, 3/3 | |
| keys `1,2,3,E` in one frame | `mega_select_card_1,2,3`, `ui_end_turn`, `ui_confirm` in that order | next frame |

- **The game's input layer needs no minimum hold and no gap:** a press and its release in one call and ten presses in one frame
  all come out. The game's own scenario runner (`--scenario`, section 2.5) holds an action 3 frames and waits 3 frames after.
  So the floor is not the game; it is whatever sits before it: the agent's hold, Steam Input (lab 7 needed 300 ms holds on
  Direct with Steam; with the overlay-notice fix of `direct/pad-steam` that is expected to go), and the frame rate.
- Not covered: the combat gates of 2.3 (a second A one frame after the first: does `NTargetManager` already have its hovered
  creature when the second A arrives? `TryGrabFocus` and the hover signal look synchronous, but this was not run). **PHONE:**
  the `--burst-gap-ms` sweep below finds the gap at which a second A is dropped.
- The probe's mouse-motion event did not switch the game back to Mouse mode (input type stayed Controller), so the number-key
  card shortcut itself (which needs that mode) was not exercised; the keys' actions were.

### 2.5 The command-line options (VERIFIED: the game's code; the shipped executable)

| Option | What it is | Usable for the bench? |
|---|---|---|
| `--scenario=<path>` | `ScenarioRunner`: a script of console commands, `press <action>`, `endturn`, `wait turn-started`, `wait combat-started`; it **starts a new Ironclad run on `--seed`** (`StartNewSingleplayerRun(..., shouldSave: false)`), turns off FTUEs, reveals epochs (`ObtainEpochOverride`, progress file) and sets `PrefsSave.FastMode` | **No.** Guarded by `!NGame.IsReleaseGame()` and `IsReleaseGame()` is `return true` in this build: the option does nothing in the shipped game. Even if it ran it would play a different run than the saved bench fight and touch progress and prefs. |
| `--autoslay` (`--mode`, `--seed`, `--log-file`) | `AutoSlayer`: a bot that plays whole runs | **No**, same guard. |
| `--fast-mode=normal|fast|instant` | Read only by `ScenarioRunner`; sets `PrefsSave.FastMode` for the scenario | **No** (dead with the above). The setting itself is a user preference (Settings, "Fast mode", `prefs.save`): `Cmd.Wait` / `CustomScaledWait` shorten or skip the game's own waits (`Instant` is demoted to `Fast` at start in a release build). It would shorten the enemy turns, which is exactly a change to what is measured; keep it out of comparable arms. As a *dev-loop* arm ("does the harness work", not "is it smooth") it could be set by a profile whose `prefs.save` is the bench's own, but that is a save-file change; not done. |
| `--seed=<s>` | Seed for the two runners above | No effect on a saved run: the bench fight is deterministic because the run is saved (seed `KW6PMT0GVE5V`, floor 1). |
| `--fastmp`, `--clientId`, `--bootstrap`, `--force-steam`, `--nomods`, `--show-popups`, `--log-file` | multiplayer / scene debug, mods, popups | Not for this. |

Nothing the game offers on its command line replaces the harness; the deterministic fight comes from the saved run, as before.

## 3. Design

### 3.1 The sequence

`batchlib.split_turns` cuts `scenarios/fight.json` after every End Turn: three turns of 9, 9 and 8 presses (three cards, the
focus moves between them, End Turn). `burst_presses` lays a turn on one timeline: every press `--burst-gap-ms` (default 150)
after the one before, the press itself held `--press-hold-ms` (80); `--pair-gap-ms` (between a card's two A) and `--end-gap-ms`
(before End Turn) override the gap for those two places. **The presses are the stepwise script's own, in its own order**: same
cards, same focus moves, same target, same End Turn; only the spacing differs. The owner's quick bursts are 80 to 250 ms between
inputs; 150 ms is the middle and a flag sweeps the range (`--burst-gap-ms 80|150|250`, or as confirm arms `gap:80` against
`gap:250`).

### 3.2 Transports: what reaches the game on each path

| | Container path (native engine or Proton, Lanner session) | Lanner Direct |
|---|---|---|
| **Pad** | Agent `input` type `pad` (`AgentInput.pad`) into `PadBridge`, which feeds the container's virtual controller; the game sees a joypad (Steam Input or Godot's). **This is the transport implemented**: one `adb shell` holding one `cmd activity broadcast` per press, `sleep` between them (gap minus the broadcast's 55 ms), the phone's clock stamped around each. | `DirectPad` (a `PadBridge` sink) calls `GodotLib.joybutton` as joypad 15. Reached by the on-screen pad's touches and by the `direct-latency` probe; **no general agent method** injects a pad press yet (input-2 section 7). |
| **Keyboard** | Agent `input` type `key` (evdev names `1`..`0`, `E`, `SPACE`, `ENTER`, `TAB`, arrows) through `WaylandCompositor.nativeSendKey` into the guest as X key events; an Android keyboard (and an `adb shell input keyevent`, deviceId <= 0) goes the same way through `GuestKeys`. The game's Godot X11 sees a normal key. `Press(kind="key")` is implemented in the sequence generator, not wired into the fight (below). | Android `KeyEvent`s reach Godot's own Android input handler (the activity is Godot's) and become `InputEventKey` with the keycode (`KEYCODE_1`..`0`, `E`, `SPACE`, `ENTER`, d-pad); `adb shell input keyevent` is a keyboard source and should arrive. Gamepad-source `input` injections have no `InputDevice` for Godot's joystick map and are expected to be ignored. **PHONE.** |
| **Touch** | Agent `tap` / `swipe`, or `droiddeckctl input tap`; touch is mouse in the game | `adb shell input swipe` (what lab 7 used); each is a JVM start, so the batch starts each gesture in a background subshell at its own offset (`gestures_script`) |

**Keys are not the primary transport**, for a reason in the game's code (2.2): number keys need Mouse-and-keyboard mode, where
the target is a click, and Keyboard-only mode needs a preference in `prefs.save`. The pad presses reach the same game actions
without either, work in the game's Controller mode (which the bench profile is in after the first pad press) and are what lab 4
measured. A keys-and-tap variant (`1`, tap on the enemy, `2`, tap...) is the natural next step for Mouse mode and needs the hand
order after each play; the generator supports the press kinds, the scenario would need a `keys` field per step.

**A sequence in one agent call** (a new `input` type `sequence` that the app runs on its own timer thread) would remove the
`cmd` start per press (about 55 ms each, measured as sent-to-done in lab 4's rows) and make gaps below 80 ms exact. It needs an
APK; the broadcast form needs none and was chosen so the lab can try the mode on the build already installed. At 150 ms the
nominal gap is kept to a few ms by subtracting the broadcast time; below about 80 ms the broadcast time dominates, so the
actual gaps are recorded per press (`gap_ms.min` / `max` in the summary) and not assumed.

### 3.3 Waits (event-driven)

| Wait | Signal | How | Before |
|---|---|---|---|
| the turn's cards were played | `Player 1 playing card ...` lines in the game's log (native path, Debugging tools) | one guest script next to the log loops `grep -c` every 50 ms until the count is the count before the turn plus the turn's cards, prints the phone's wall clock (`log_wait_script`); one round trip | 2 s after every card |
| End Turn registered, enemy acting | `Monster X performing move Y` | same, next count | (6 s) |
| next turn's hand | pixels: the hand's glow has been dark (discard) and is back and steady (two reads within 0.002) | poll a screenshot every 0.15 s plus its own time; at most 40 s | 6 s |
| pause menu up, Save and Quit | pixels | poll 0.15 s, then `down, down, down, a` as one sequence | 1.5 s plus 3 x 0.4 s |
| back at the main menu | pixels | poll 0.4 s | 1 s |
| Proton path or no Debugging tools | no log reachable | the same polling on pixels; the card check is the enemy bar and the end-of-run `identical` check | |

Direct: the same log waits on `files/direct/logs/godot.log` (the game's own file, copy of the user folder); there is no hand
detector on that harness yet, so after the enemy's move line it keeps one fixed tail (`ENEMY_TAIL_S`, 4 s) and reads the enemy
bar; **PHONE** to calibrate or replace with a pixel read.

Dropped input handling: if the log shows fewer cards than the turn pressed within `--burst-wait-s` (20), or no enemy move after
the cards, the arm stops with "N of 3 cards logged ... a dropped input; raise --burst-gap-ms or --press-hold-ms" and the burst
record is in the summary. It does not retry: a retry would play a different fight.

### 3.4 What the lab runs

    tools/bench/run.py --mode screen --scenario fight --path native --route bridge --driver batched --name batch-1     # needs Debugging tools
    tools/bench/run.py --mode screen ... --driver batched --burst-gap-ms 100 --press-hold-ms 60 --name batch-fast
    tools/bench/run.py --mode confirm ... --a "driver:stepwise" --b "driver:batched gap:150" --name ab-driver          # arm words: driver: gap: hold:
    tools/bench/direct_fight.py ... --driver batched --burst-gap-ms 150

First phone run, in this order (each is a few minutes): (1) one batched fight at 250 ms: do all nine cards log? (2) 150, 100, 80
with `--reps 3`: the burst records give the gap at which a second A is first dropped; (3) the A/B pair `stepwise` against
`batched` with `--with-latency 20`.

## 4. Burst metrics (what "feels good" needs)

Each turn is a burst. `rep["burst_metrics"]` / `summary["bursts"]` (the pure function is `batchlib.burst_metrics`):

| Field | Meaning |
|---|---|
| `cards_pressed`, `cards_logged`, `dropped`, `registered` | **did every input register**: cards in the turn against `playing card` lines the game wrote |
| `enemy_move_logged` | End Turn registered |
| `gap_ms.nominal / min / max`, `input_span_ms` | how tightly the presses really went in (the phone's own clock around each broadcast) |
| `drain_ms` | first press to the last card line: **the game's own animation locks**, not ours: card by card the queue runs at the game's pace |
| `card_spacing_ms`, `confirm_to_card_start_ms`, `queue_depth_max` | per card, when engine log timestamps exist (the session env line `DROIDDECK_NATIVE_LOG_TIME=1`, CLOCK_MONOTONIC, same clock as the latency rows' `t0_mono_ns`): the confirm press to the card starting, the spacing between card starts, how many confirmed cards were waiting |
| `worst_frame_ms`, `frames_over_50ms`, `frames` | the worst frame inside the burst (first press to last card line + 0.4 s) |
| `first_use` | **card ids this burst played for the first time in the launch** (first Strike, first Bash, first Defend) |

Where first-use compile hitches show up (INFERRED from lab 7 and lab 4): in `worst_frame_ms` / `frames_over_50ms` of the burst whose
`first_use` is non-empty, and in the first burst of a `cold` rep (lab 4: the first fight of a launch is 4 to 6 % high in p99;
lab 7: on Direct 5 or 6 of a fight's frames over 50 ms sit in the first Strike, 1 to 4 per enemy turn). The owner's end-of-turn
stutter sits in the `end_turn` window: End Turn is queued behind the cards and the enemy turn's first animations are first-use
code, so the stutter lands after the last card line of the burst and before the next hand. `enemy_turns` p99 (the `end_turn`
window: End Turn press to the next hand) is that window. A per-burst table in the summary makes first-use bursts comparable
with the same burst in a warm rep.

**Time from each press to its visible effect** per card needs a changed-frame probe per press; the container probe
(`droiddeckctl latency`) and Direct's (`direct_latency.py`) both time isolated presses on a still picture, which a burst is not.
The burst gives card start times (log) and frames (worst frame, over-50 ms count); a per-press effect time inside a burst is
**not** measured and needs a camera (240 fps on the screen) or the press-to-screen probe run with the same presses at the same
cadence. Do not report the isolated-press p50 as the burst's.

### Where the game makes the player wait inside a burst, and where Lanner adds

| The game's own (same on every path) | Lanner adds |
|---|---|
| a card is in selection until its confirm: one card at a time (`InCardPlay`), so the second A of a card must follow the first | press-to-screen: about 75 to 90 ms on the container path (lab 4, 8 to 25 of it Steam Input and gamescope), expected about 38 on Direct (input-1) |
| the action queue runs cards one after another at the game's animation pace (`card_spacing_ms`) | the broadcast's own 55 ms per press and its jitter (batched) |
| End Turn is queued behind the cards; the enemy's turn is about 6 s at normal speed (`ScenarioConditions`: "measures ~6s") | a dropped or late press (`dropped`, `gap_ms.max`) |
| `PlayerActionsDisabled` from End Turn until the next turn's start hooks: no plays in that window | first-use hitches in the engine path (compile, texture conversion: lab 7) |
| the 0.35 s card-to-queue tween (visual) | present path frames over 50 ms (`worst_frame_ms`) |

## 5. What changes in the measured window

Same: the save, the seed, the fight, the nine cards, the targets (the script's presses), the engine and the frame source.
**Different, and comparisons must respect it:**

1. `animation_windows` are built from the step records. Stepwise: press to a fixed 2 s (card) or 6 s (End Turn) after. Batched:
   `card` window = first press of the turn to the last card line + 0.4 s; `end_turn` window = End Turn press to the next hand
   found by pixels. Batched windows hold only busy frames (no idle tail) and cards overlap each other and the queue tween.
   **p99 of a batched arm is not comparable with lab 4's stepwise p99**; compare batched with batched, and use `--driver
   stepwise` in a confirm pair when a number must be set against the old instrument. The frame data itself (`frames.csv`) is the
   same and `overall` is unchanged.
2. The animations overlap in a burst, so the load is denser than one card at a time: higher p99 than stepwise is expected and is
   the quantity the owner feels.
3. The fight lasts about half as long: less heat at the same point of an arm (thermal status risk down), and a shorter `perfetto`
   / pacing capture (their length comes from `batchlib.estimate_seconds`).
4. The play-pace is the owner's, not the lab's: that is the point.
Unchanged by design: no `--fast-mode`, no setting touched, no save written beyond what Continue and Save and Quit write today
(the same presses reach the same screens; `identical` still compares cards, enemy moves and the scripted bar).

## 6. Time: before and after (estimates are INFERRED; the "before" column is lab 4's `lab4-screen-1`, 3 fights, VERIFIED)

One screen-mode arm from IDLE (preflight to log pull), container path. Lab 4: 457 s.

| Phase | Today (s) | After (s) | What changes |
|---|---|---|---|
| Preflight (memory wait, cheap checks, offline settings) | 41 | 41 | not addressed |
| Steam start | 14 | 14 | not addressed |
| Offline icon check | 7 | 7 | not addressed |
| Game launch to main menu | 28 | 28 | the game's load |
| **Session start and game launch subtotal** | **93** | **93** | |
| Per fight: checks, menu, Continue | 3 | 3 | |
| Per fight: Continue to the hand | 19 | 18 | game scene load; poll 1.0 s to 0.15 s |
| Per fight: the scripted turns | **53** | **~26** | 3 turns of ~8 s: press span 1.3 s, cards drain ~2.6 s (the game), enemy turn ~5 s (the game) |
| Per fight: Save and Quit to the menu | 11 | ~9 | no fixed naps (about 1.5 + 1.2 s) |
| Per fight without the latency probe | **90** | **~56** | |
| Per fight: latency probe (20 presses) | 26 | 26 | not addressed |
| Per fight with the probe | 116 | ~82 | |
| Log pull | 16 | 16 | not addressed |
| **Arm, 3 fights, with the probe** | **457** | **~355 (-22 %)** | |
| **Arm, 3 fights, no probe** | **379** | **~277 (-27 %)** | |

Full mode (one launch, one fight, 7.3 min): the 100 s `FIGHT_START_S` wait, the latency probe's 100 presses and a perfetto trace
are the bulk; the batched fight saves the same 27 s there. Direct (lab 7: one launch per fight, 11 swipes plus settles): about
45 s of script to about 27 s (3 drags of 400 ms and a 150 ms gap per turn, 1.7 s of presses; the enemy turns stay), launch 18 s
and the 6 s of naps around it unchanged. **PHONE** for every "after".

Next biggest costs, not addressed here, in order of seconds per arm:

1. **Preflight 41 s** once per session: the memory wait and the offline-settings round trips; a session kept between arms
   (screen mode already does) pays it once.
2. **The repeat loop, 28 s a fight:** Continue to the hand (19 s of scene load) plus Save and Quit (9 to 11 s), about a third of
   every fight. Playing two fights per Continue is not possible (the run saves at the fight start), so only a faster load helps
   (texture format conversion on Direct: lab 7; the container's `tex-astc`).
3. **The enemy's turns, about 15 s a fight (3 x 5):** the game's own animations at normal speed. Only `FastMode` shortens them,
   which changes what is measured (section 2.5).
4. **Latency probe 26 s a fight** (20 presses at about 1.3 s): the presses could be fired as a burst at a fixed cadence with the
   same per-press stamps; not changed because lab 4's p50 is the reference.
5. **Log pull 16 s:** pulls the whole diagnostic bundle; `frames.csv` and the native log alone would do for a screen rep
   (INFERRED, not measured).
6. **Game launch 28 s, Steam 14 s + 7 s** per session; Direct pays 18 s plus 6 s of naps per fight because Save and Quit hangs there.
7. **Cool-down, about 6 min between arms** at thermal status 2; heat is the throttle on arms per hour. The batched fight is
   about 25 s shorter at full load, which helps a little.
8. **Full mode's fixed 100 s and 240 s waits** (`FIGHT_START_S`, `MENU_START_S`): not event-driven; screen mode skips them.
9. **The harness's own per-call cost:** every `droiddeckctl` call is a Python start (about 0.3 to 0.5 s) and each screenshot an
   `adb exec-out screencap` (about 0.4 s); the batched driver adds two guest calls a turn. Measure them in the first batched
   run (`phases` has seconds per phase) before trading more.

## 7. The owner's own pace (what is and is not known)

Session `2026-11-30-17-steam` (`~/projects/droiddeck/output/bugs/phrog-parasite/session-2026-11-30-17-steam/`), VERIFIED by
reading the pulled logs:

- **Lanner does not log input events.** `app.log`, `session.log`, `events.jsonl`, `native-engine.log` have no pad, touch,
  swipe or key records. The only input-shaped file is `latency.csv`: 11 `touch_down` and 10 `touch_up` rows with display timing
  in 28 minutes, from the passive timing sampler (three downs 408 and 446 ms apart at 231.7 s, a pair 1578 ms apart at 1701 s,
  the rest isolated), not a complete log, so burst length and cadence **cannot be read from it**.
- What the logs do show: the game's `CONTROLLER DETECTED` / `MOUSE DETECTED` lines alternate four times (pad, then touch, four
  times: he switches devices inside a session), and the card lines show the shape of a turn: a Defect fight with three cards a
  turn (Defend, Dual Cast, Strike; Defend, Zap, Strike; Dual Cast, Zap, Smokestack) and a win in three turns. The engine log has
  no timestamps (`DROIDDECK_NATIVE_LOG_TIME` was not set), so card times are not recoverable either.
- Hence 80 to 250 ms is the owner's own description, kept as the range of the flag. **Proposal (not built; needs an APK):** an
  opt-in input timing log, default off (experiment `input-log`, Debugging tools only): in `SessionActivity.dispatchTouchEvent` /
  `dispatchKeyEvent`, `PadBridge`'s pad-state change (one record per edge) and the swipe-pad flick detector, append
  `t_mono_ns,source(touch|pad|key),code,down|up` (no coordinates beyond an 8 x 8 cell, no text) to a ring written into the
  session logs as `input.csv`. With `DROIDDECK_NATIVE_LOG_TIME=1` in the same session, `batchlib.burst_metrics` would give the
  owner's real burst length, cadence, and press-to-action times, and the gap flag could then be set from data.

## 8. Not done, and what needs the phone

- Everything timed in section 6, the gap at which a second A is first dropped, and whether the broadcast cadence holds at 100 ms.
- Whether the container game's log (`godot.log`) is readable through the guest while the game runs at 50 ms polling without
  disturbing frames (a `grep -c` on a 300 KB file; **PHONE**: look at `frames.csv` inside a wait).
- Direct: `input swipe` start-up jitter inside a burst, the 4 s enemy tail, pad injection into Direct (no agent method).
- The keys-and-tap variant for Mouse mode and the app-side `sequence` input; the input log of section 7.
- A real interactive run of the desktop game for timing (not started: a Steam start on this desktop stops the voice services and
  takes the TV). What it would measure: the 9-card fight on the desktop with the same presses at 80, 150 and 250 ms (X key events
  with `xdotool` in Keyboard-only mode, or a virtual pad on `/dev/uinput` as `tools/native-engine/inputtest/pad.py` does), the game's
  `playing card` times with `DROIDDECK_NATIVE_LOG_TIME`, and the smallest gap at which the second A of a card is dropped, on
  desktop hardware where frame time is not the limit. Needs Steam up; the lead schedules it.
