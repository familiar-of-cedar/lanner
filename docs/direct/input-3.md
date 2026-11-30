# Input feel: an input-timing log, and an input buffer for burst play (input-3)

Branch `input/feel` (from `direct/lab8`). Nothing here was run on the phone (a lab runner had it). Marks: **VERIFIED** = read in
the game's code (v0.114.0, the owner's installed copy; decompiled copy under `~/projects/droiddeck/output/direct/mono-init/src`;
no game code is in the repository), measured on this desktop, or run in CI. **INFERRED** = reasoned. **MODEL** = true of our
model of the game (section 6), not shown on the game. **PHONE** = needs the phone.

The owner: "I tend to think up a sequence of actions and execute really quickly and it's really important for that to be fast
and satisfying."

## 1. Answer

1. **The input-timing log is built** (experiment `input-log`, off by default): one row per input edge, a time and a name, in
   the session's own `input.csv`, never uploaded and left out of shared bundles; `tools/bench/input_bursts.py` reads it.
2. **The input buffer is built for Lanner Direct only, behind a switch that is off by default** (experiment `input-buffer`).
   Recommendation: **ship as an option, off by default, and do not turn it on for the owner before the lab's by-hand script
   (section 10) has been played once.** What is proven: the mechanism inside the real engine with the real game assembly
   (section 7) and the rules against a model of the game's gates, 20000 randomised bursts in CI and 180000 locally, no rule
   broken (section 6). What is not: any of it in a real fight. The fight needs Steam, which this desktop must not start.
3. **The container path cannot have it this way**: its engine starts .NET through hostfxr, and CoreCLR does not run startup
   hooks there (VERIFIED, section 4.4). Section 4.4 says what it would need.
4. **The reading of the game changed two things the bench squad's note says** (`docs/bench/batched-driver.md` on
   `bench/batched-driver`, sections 2.2 and 2.3): in single-player a second End Turn press cannot un-end the turn, and the
   game does accept back-to-back cards at a human pace. Presses are lost when two of them reach the game **in the same
   frame**, which is what a long frame does to a burst (section 2). So the buffer's job is narrower than "hold presses
   until a gate opens": it gives every press a frame of its own, in order, and protects the select/confirm pair.
5. **Fast mode** is the game's own setting that shortens the game's own waits (section 9); the owner can tick it himself.

## 2. What the game does with a press (VERIFIED by reading; the names are the game's)

Controller mode (the mode the on-screen pad puts the game in). A is the game action `ui_select`, Y is `ui_end_turn` (and
`ui_confirm`), produced by `NInputManager._UnhandledInput` from the joypad event with `Input.ParseInputEvent`.

| Step | Where | What happens | When |
|---|---|---|---|
| A on a hand card | `NCardHolder._GuiInput` | `CallDeferred(EmitPressed)` | **deferred**: runs at the next flush of deferred calls, not inside the press |
| the deferred call | `NPlayerHand.OnHolderPressed` -> `CanPlayCards` -> `StartCardPlay` | needs `!InCardPlay`, `!PlayerActionsDisabled`, not peeking, mode Play; creates an `NControllerCardPlay` node; `Start()` cancels at once when `CanPlay` fails (thought bubble) | |
| A again (card without target) | `NControllerCardPlay._Input` | `Confirmed` -> `TryPlayCard` -> `TryManualPlay` (enqueues a `PlayCardAction`) -> `Cleanup` -> **`QueueFree`** | the node stays valid and in the tree until the end of that frame |
| A again (single target) | `NTargetManager._Input` | needs `HoveredNode != null`; finishes targeting, the card play continues synchronously | |
| `InCardPlay` | `NPlayerHand` | `_currentCardPlay != null && IsInstanceValid(...)` | **true until the freed node is deleted**, about one frame after the confirm |
| Y | `NEndTurnButton` (hotkey press and release bindings; `OnRelease` -> `CallReleaseLogic`) | needs `CanTurnBeEnded` = `!InCardPlay` and mode Play; `SetState(Disabled)`, enqueues `EndPlayerTurnAction` behind the cards | on release |
| the end-turn action | `PlayerCmd.EndTurn` | `OnEndedTurnLocally()` sets `PlayerActionsDisabled`; `SetReadyToEndTurn` | **when the action runs**, after the queued cards, not at the press |
| next turn | `CombatManager.StartTurn` | `PlayerActionsDisabled = false` before the 0.5/0.8 s wait and the draw; `TurnStarted` after the draw; the button is enabled on `TurnStarted` | |

Consequences:

- **Two A presses in one frame: the second is lost.** The first has only queued its deferred call, so the second lands on
  the same card holder, queues a second call, and that call is refused (`InCardPlay`). The card is now in selection with no
  confirm; the next card's first A confirms it, and every later press is off by one. This is the cascade.
- **An A in the frame after a confirm is lost** (the freed selection node is still in the tree and takes it), and **a Y
  release in that frame is ignored** (`CanTurnBeEnded` is false while `InCardPlay`): the turn does not end.
- **At a human pace nothing is lost**: the game's own comment in `NPlayerHand` describes cards "queued up for play quickly"
  and `PlayCardAction` re-checks the card when it runs. Presses 60 ms apart at 60 frames a second are three frames apart.
  The losses need a frame longer than the gap between two presses. Lab 7 found 5 or 6 frames over 50 ms in a fight's first
  Strike and 1 to 4 per enemy turn (first-use code), which is where a burst is. **PHONE:** how often, from the log of section 3.
- **End Turn cannot un-end in single-player.** `CallReleaseLogic` disables the button at the first press; in single-player
  `AllPlayersReadyToEndTurn` is true, so `AfterPlayerEndedTurn` keeps it disabled; a disabled `NButton` has no hotkey
  binding. It is enabled again by `TurnStarted` of the next turn. The un-end branch (`UndoEndPlayerTurnAction`, label
  "undo end turn") is reached in multiplayer only. batched-driver.md says otherwise; this reading should be confirmed in a
  run (section 10), and the buffer does not rely on it (rule E2).
- The real End Turn hazard is the other one: a Y **held across the turn change** would end the next turn unseen.
- A press while `PlayerActionsDisabled` (from the end-turn action until the next turn) is dropped by the game. If its
  confirm arrives after the hand has opened, the confirm picks a card up: the cascade again, at the start of a turn.

## 3. The input-timing log (built)

| | |
|---|---|
| Switch | Settings, Advanced, Experiments: `input-log` (`Experiments.INPUT_LOG`), **off by default**, not part of "Turn everything on". Its description says what is recorded and that the file stays on the device. |
| File | `input.csv` in the session's log folder (container path); `files/direct/logs/input.csv` (Lanner Direct). A fresh file per session. With session logs off the session folder is discarded at the end, and the file with it. |
| Row | `t_mono_ns,source,code,edge`: CLOCK_MONOTONIC nanoseconds (the clock of the engine's log times and frame times), `pad`/`flick`/`touch`/`key`, a name, `down`/`up`. Nothing else. |
| pad | the merged pad state that goes to the game, on-screen and physical: `a b x y lb rb back start l3 r3 guide qam dpad_up dpad_right dpad_down dpad_left`, and `lt rt ls rs` when a trigger or stick crosses half way. One row per edge, at `PadBridge.publish` (both paths). |
| flick | the swipe pad's `up right down left`, as it presses and releases the direction |
| touch | `c<column><row>` of an 8 x 8 grid over the window, on down and up. No coordinates. A touch on the on-screen pad is also a pad row 0 to 60 ms later; the analysis counts it once. |
| key | the key's **class**, never the character: `letter digit enter space escape tab delete up down left right modifier function back other`. Nothing while Lanner's PC keyboard is open. Auto-repeats are skipped. |
| Size | capped at 4 MB (about 150000 rows); rows after that are dropped and counted in a last `#` line. Written from a buffer every 64 rows or second. |
| Never leaves the phone | The telemetry upload takes named files only and this is not one (`TelemetryBundle`). The share and agent bundles walk the session folder; `EnhancedSessionLogShare.NEVER_SHARED` leaves `input.csv` out (test `theInputTimingLogIsLeftOutOfEveryArchive`). The user shares it by picking that file himself (file manager, `adb pull`). |
| Cost when off | one volatile read per hook |

Tests: `InputEventLogTest` (6: edges, row shape, cell, key classes over every key code, cap, off creates no file),
`ExperimentsTest`, `SessionLogShareZipTest`. Code: `input/InputEventLog.kt`; hooks in `PadBridge.publish`,
`SessionActivity.dispatchTouchEvent`/`dispatchKeyEvent`, `InputSurfaceView` (flick), `SessionService` (start, stop),
`DirectEngineActivity`.

**Analysis: `tools/bench/input_bursts.py INPUT_CSV [--engine-log LOG] [--burst-gap-ms 400] [--json OUT]`** (12 tests,
`tools/tests/test_input_bursts.py`). A burst is a run of presses with no pause over the gap. It prints the number of
bursts, presses per burst, gaps inside bursts (min, p10, median, p90, max), the gap when the same button is pressed twice
(the A A of a card), how long a press is held, burst spans, pauses between bursts and what was pressed. With the game's log
it sets each burst's A and Y presses against the game's `playing card` and `performing move` lines: two A per card, a B
cancels one, a Y needs an enemy move after it; a burst with A presses no card explains or an End Turn without an enemy
move had presses that did not register, and its tightest gaps are listed. It is an accounting per burst, not a proof per
press. The log needs times on the same clock: `native-engine.log` with `DROIDDECK_NATIVE_LOG_TIME=1` on the container
path; on Direct that prefix is not written on Android (engine-mem-1.md), so use `adb logcat -v monotonic -s godot`
captured while playing.

## 4. The input buffer: design

### 4.1 Reading the gates (a)

**From inside, by name; not from outside.** Log lines carry no state until after the fact, and a screenshot poll costs
150 ms a read (bench); the window that matters is one frame, 16 ms. An assembly of ours in the game's process reads the
same properties the game's own handlers test, in the frame it needs them.

`Lanner.Direct.InputFeel.dll` (tools/direct/mono-init/inputfeel; GPLv3, ours, no game code, **no compile-time reference to
the game or to GodotSharp**: every name is looked up at run time). The runtime runs it as a startup hook, the mechanism of
the pre-init assembly, only when the host names it in `STARTUP_HOOKS`. It waits for the game's assembly, attaches on the
engine's main thread, and from then on reads, never writes:

| Read | Name (all public members) | For |
|---|---|---|
| a fight is being played | `CombatManager.Instance.IsInProgress`, `.IsOverOrEnding` | context |
| single-player | `RunManager.Instance.NetService.Type == Singleplayer` | the buffer does nothing in multiplayer |
| no transition, window focused, tree not paused | `NGame.Instance.Transition.InTransition`, `NGame.IsGameFocusedWindow()`, `SceneTree.Paused` | context |
| the fight is the current screen, no overlay | `ActiveScreenContext.Instance.IsCurrent(NCombatRoom.Instance)`, `NOverlayStack.Instance.ScreenCount` | context |
| controller input | `NControllerManager.Instance.IsUsingDirectionalNavigation` | touch or mouse play is never touched |
| the hand is in play mode | `NCombatRoom.Instance.Ui.Hand.CurrentMode == Play` | card-choice screens are never touched |
| a card is in selection (the game's gate) | `NPlayerHand.InCardPlay` | Busy |
| which selection is open | the hand's child of type `NCardPlay` that is valid and not `IsQueuedForDeletion()`; its instance id | the pair |
| the focus is on a hand card | `NPlayerHand.FocusedHolder != null` | a select would pick a card up |
| cards may be picked up | `!CombatManager.Instance.PlayerActionsDisabled`, `!Hand.PeekButton.IsPeeking` | closed hand |
| End Turn would be taken | `Ui.EndTurnButton.IsEnabled` | E2 |
| the cards lying in the hand | instance ids of `Hand.CardHolderContainer`'s children | "the hand changed" |

50 names of the engine and the game; all 50 resolve against v0.114.0 on Mono in the engine (**VERIFIED**, section 7).
Stability: they are public properties of the game's central singletons and UI nodes, used by its own code in many places
(`PlayerActionsDisabled` is read by the hand, the potion popup and the end-turn logic), so a rename is a refactor, not an
accident. The least stable are the two UI details: finding the selection node as a child of the hand, and the end-turn
button's `IsEnabled`. **A missing name is logged once with its name and the buffer passes every press through** for that
run ("NOT ACTIVE, these names are not in this version of the game: ..."); three failed reads in a row do the same.
Energy is not read: the game refuses an unaffordable card itself and the buffer sees that no selection opened (rule P3).

Cost: reads happen only when an action press arrives and once per frame while a press is waiting; 0.62 us per read at the
menu on this desktop (VERIFIED: early exit, not in a fight). The full read in a fight is about 25 reflection calls and a
scan of the hand's children: tens of microseconds on the phone (INFERRED). The assembly's own log line every 30 s gives the
measured cost per action event (**PHONE**).

### 4.2 Where the buffer lives and how it delivers (b)

**In the game's process, at the level of the game's own action events.** The root window's `window_input` signal is
emitted for every input event before any node's handler. The handler looks only at `InputEventAction`s named `ui_*` or
`mega_*`, the events `NInputManager` creates:

- **pass** (the common case): the handler returns; the event goes on untouched. No added latency, no copy.
- **hold**: the handler renames the event to `lanner_held`, a name no handler of the game answers to, so it goes through
  the game's nodes unseen. Later the buffer hands the game a fresh `InputEventAction` with the original name through
  `Input.ParseInputEvent`, the call the game itself uses, from the `process_frame` signal: **one press per frame, in
  order**. The release follows its press.
- **drop**: renamed and never handed back.

The pad layer (PadBridge / DirectPad) was the alternative. It would need the gate state sent out of the game every frame
and would act a frame late on a state that is a frame old, for a decision whose window is one frame. Not chosen.

Added latency when nothing has to wait: none (VERIFIED: outside a fight 10 presses, two per frame, all passed, 0 held;
MODEL: 0 presses held in bursts whose presses each have a settled frame). A held press costs one frame per press ahead of
it: on the Direct engine an event parsed in the process step is delivered before that frame's draw
(`DROIDDECK_NATIVE_INPUT_FLUSH=process`), a pair takes two to three frames.

### 4.3 The rules (c)

Code: `PressBuffer.cs` (no engine type; the file that ships is the file the simulation runs). A press is held only when
(1) another press was delivered in this frame, (2) the outcome of the last select or confirm is not known yet, (3) presses
are already waiting, or (4) the game's selection node is still being freed (`Busy` with nothing open).

| | Rule |
|---|---|
| O1 | Order is kept across all game actions: once anything waits, everything waits behind it. One press per frame. |
| O2 | A press is never added and never repeated. A release is never delivered before its press; the release of a dropped press is dropped too. |
| X1 | **Expiry 400 ms** (`DROIDDECK_DIRECT_INPUT_BUFFER_EXPIRY_MS`, 50 to 1000): a press that has waited longer is dropped with everything behind it. The buffer only waits for frame-level settling (one to three frames); anything longer is one of the game's real waits (0.35 s play tween, 0.2 s hand enable, 0.5/0.8 s turn start), and after those the picture has changed. |
| X2 | At most 8 presses wait; a ninth gives the burst up. |
| P1 | **The pair.** A select press that the buffer delivers opens a selection; the buffer remembers that selection's identity. The next select press is its confirm and is delivered only while **that** selection is the open one; if it closed or another opened, the burst is given up. |
| P2 | A select is delivered only when no selection node exists any more and the focus is on a hand card. |
| P3 | If a delivered select opens nothing within two frames (the card cannot be played now), the burst is given up, even if nothing waits: the confirm that follows must not pick a card up. |
| P4 | If a delivered confirm does not close its selection within three frames, the burst is given up; the card stays in selection, as in the stock game. |
| P5 | **Closed hand** (`PlayerActionsDisabled`, peek): a select the game would refuse is dropped by the buffer, **and the next select within the expiry time is dropped with it** (its confirm), so presses made a moment before the hand opens cannot start the cascade. |
| E1 | **End Turn is never held across a turn.** It waits only for the cards pressed before it (1 to 3 frames each) and is delivered only if no card is in selection and the button is enabled at that moment; otherwise it is dropped. |
| E2 | A second End Turn right behind the first is dropped (two frames, or while the first waits). End Turn is never delivered unless the game's button is enabled, which in single-player means "not ended yet"; multiplayer is passed through untouched. |
| E3 | Whatever waits behind a delivered End Turn is dropped. |
| H1 | **The hand changed underneath**: while presses wait, the cards lying in the hand may change only by the card the buffer's own select picked up. Any other change (a draw, a discard, a card returned) gives the burst up. Presses are not re-aimed. |
| G1 | **Giving up a burst** drops what waits and what is still to come of that burst: every press until none came for the expiry time (a long frame does not count as a pause). The player's plan is no longer what is on the screen, and a press arriving after a hole would act in the wrong role. B (cancel) and Start are never held or dropped and end this state at once. |
| C1 | Leaving the fight's play screen (overlay, pause, menu, transition, focus loss, scene change, touch or mouse taking over, combat ending) drops what waits and resets; outside it every press passes untouched. |
| F1 | **Feedback**: every drop sends one datagram to the host on 127.0.0.1, which buzzes (`HapticFeedbackConstants.REJECT`), at most once per 250 ms, and logs the reason. Nothing else leaves the process. |

### 4.4 The two paths (d)

| | Lanner Direct | Container path |
|---|---|---|
| Chain | on-screen pad -> `DirectPad` -> `GodotLib.joybutton` (joypad 15) -> `NInputManager` -> action | pad -> ring -> virtual controller -> Steam Input or SDL -> Godot joypad -> `NInputManager` -> action |
| Interception point | the action event, after `NInputManager`, in the game's process | the same point would be right: it is behind Steam Input and everything else that could reorder |
| Loading our assembly | `STARTUP_HOOKS`, Mono (VERIFIED, as the pre-init) | **not possible with a startup hook**: the container's engine loads the game as stock Godot does, through hostfxr (`load_assembly_and_get_function_pointer`), and CoreCLR 9.0.23 ran no startup hook on that path, neither from `DOTNET_STARTUP_HOOKS` nor from the runtimeconfig property, for `hostfxr_initialize_for_runtime_config` and for `hostfxr_initialize_for_dotnet_command_line`; the same hook ran under `dotnet app.dll` (VERIFIED on linux-x64 with `tools/native-engine/r2r-check/fxrhost.py`; arm64 not run) |
| Built | yes | no |

What the container path would need: a small patch in our native engine (`tools/native-engine/patches`) that, when a
switch is set, asks hostfxr for one more entry point after the game is loaded and calls it; that entry would load
`Lanner.Direct.InputFeel` (hostfxr gives it a load context of its own, which is why the assembly references nothing and
finds GodotSharp and the game among the loaded assemblies). Then an engine build, the arm64 run, and the same lab script.
The game's own mod loader would also load it, but a modded run uses the game's separate modded save profile, so no.

Does Steam Input reorder or coalesce presses? Not known from here (**PHONE**: the input log's pad rows against the game's
card lines on the container path show presses that never became a card; a press shorter than a Steam Input poll is the
candidate). The buffer sits behind it and cannot bring back a press Steam Input never delivered.

### 4.5 What it is, plainly (e)

It changes how the game responds to quick input compared with the stock game. It delays the player's own presses by
frames, drops presses in the cases above, and tells him. It reads game state and writes none, never plays a card that was
not pressed, and is off by default. With the switch off the assembly is not loaded.

Ways it could still give an outcome the player did not intend (this list is the lab's test plan, section 10):

1. **A dropped navigation press.** When a burst is given up, the focus moves in it are dropped too; the player's next burst
   starts from a focus he may not expect. He is told by the buzz, and nothing plays until he pauses 0.4 s.
2. **Stricter than the stock game after a refused card** (P3): A on an unaffordable card, then within 0.4 s presses for
   another card: the stock game would play the other card, the buffer drops them and buzzes.
3. **A press on something that is not a card** (a potion slot, a relic) while the fight is on is treated as a plain press;
   if the read "focus is on a hand card" is wrong for some control, a select could be counted as a card select and the
   next press held for two frames or dropped.
4. **The game changed between the read and the delivery within one frame** (a card resolving, an enemy dying during the
   hold). H1 and P1 cover the hand and the selection; target validity is the game's own check at confirm.
5. **The hook's reading is wrong on the phone in a way the model does not have**: frame order on Android, a selection node
   that is not a child of the hand in some mode, `window_input` not being first. Then presses are held and dropped where
   they should pass; the 30 s log line and the buzz show it.
6. **A window of 1 to 2 frames** in which a foreign hand change is not noticed (while a select's outcome is awaited).
7. **Confirm on a single-target card**: the model treats it like any confirm; if the game needs a frame more to focus the
   target, P4 gives the burst up (safe, but a lost burst).
8. Multiplayer, touch, mouse and keyboard play: untouched by design; a bug in the context read would be the way in.

## 5. Switches

| Switch | Where | Effect |
|---|---|---|
| `input-log` | Experiments | the log of section 3 |
| `input-buffer` | Experiments | Direct: the launch folder's `STARTUP_HOOKS` becomes `Lanner.Direct.PreInit:Lanner.Direct.InputFeel` (only when the kit carries the assembly) and the engine gets `DROIDDECK_DIRECT_INPUT_BUFFER=1`. Container path: nothing. |
| `DROIDDECK_DIRECT_INPUT_BUFFER=1` / `=0` | `direct_env` | overrides the experiment for one launch; anything else is refused before the launch |
| `DROIDDECK_DIRECT_INPUT_BUFFER_EXPIRY_MS` | `direct_env` | rule X1, default 400 |
| `DROIDDECK_DIRECT_INPUT_BUFFER_LOG` | `direct_env` | a file that gets the assembly's lines |
| `DROIDDECK_DIRECT_INPUT_BUFFER_PORT` | set by the host | where the drop datagrams go |

Logcat: `adb logcat -s DirectInputFeel DirectEngine DirectLaunch`: `on: waiting for the game's assembly`, `attached: held
presses expire after 400 ms; all 50 names of the engine and the game found`, `dropped N: <reason>` (at most one a second),
and every 30 s with input `passed P, held H (delivered D), dropped X; N action events, U us each`.

## 6. The simulation (MODEL)

`tools/direct/mono-init/inputfeel/sim`: `Model.cs` is our own model of section 2's table (deferred select, the selection
node that lives to the end of its frame and takes presses, the hand's focus rule after a play, End Turn on release behind
the cards, the closed hand, the action queue at 150 to 400 ms a card, cards that draw, cards that cannot be afforded, an
optional multiplayer-like "undo" button). `Program.cs` plays random turns against it with the buffer off and on, same
presses, same frames: 1 to 4 cards from a hand of 3 to 7 with the focus moves between them, End Turn, in 30 % a second
End Turn and in 30 % stray presses after it; gaps of 60 to 250 ms with jitter; frames of 16.7 or 33.3 ms with a long frame
(50 to 350 ms) at a chance of 0, 2, 5 or 15 % per frame; injected presses delivered in the same frame (the Direct engine)
or the next (stock); deferred calls before or after the frame's tick.

Checked on every run with the buffer on, from the model's own log: no press delivered twice, none delivered that was not
pressed, order kept, at most one per frame, none handed over later than the expiry; **every card play was confirmed by the
confirm press of the same pair whose select picked that card up**; no End Turn delivered in another turn, no turn ended
twice, **no un-end at all in single-player and none by a held press in the undo variant**; no held press picks a card up
in a later turn; and in bursts where every press has a settled frame of its own, **no press is held at all**.

Result (CI, 20000 bursts, 187114 presses; `SIM_RUNS`): **0 runs with a broken rule**. With the buffer off the model shows
the cascade in 2478 bursts (a press confirming a card another pair picked up), so the check is not empty. Turns played
exactly as planned, among those whose cards were all playable:

| Chance of a long frame, per frame | buffer off | buffer on |
|---|---|---|
| 0 | 95.2 % | 95.2 % |
| 2 % | 77.4 % | 91.5 % |
| 5 % | 66.4 % | 91.6 % |
| 15 % | 49.1 % | 89.9 % |

(The 4.8 % at zero are bursts with a second End Turn in the undo variant or stray presses after End Turn that the game
still takes while its cards resolve; the same in both arms. The rest with the buffer on are bursts given up: a draw while
presses waited, or a frame longer than the expiry.) Locally 180000 bursts over three seeds: 0. The first versions of the
rules broke the pair rule in 3 of 4000 runs and then in 1 of 4000; rule G1 (the rest of the burst) and its long-frame
exception came from those cases. The simulation also runs under Mono in CI (3000 bursts).

## 7. Off-phone proof with the game's own code (VERIFIED on this desktop)

`tools/direct/mono-init/inputfeel/probe/run_engine_probe.sh` (local only): the owner's installed game on the desktop
Direct engine, Mono 9.0.23, headless, no Steam, no network, saves hidden (the harness of `pad_engine.sh`), the kit plus the
freshly built assembly, composed by `compose.py` with the host's switch. Output
`~/projects/droiddeck/output/input-feel/engine-probe/boot.log`:

- `STARTUP_HOOKS=Lanner.Direct.PreInit:Lanner.Direct.InputFeel:<probe>`; `attached: ... all 50 names of the engine and
  the game found`; the pre-init still reorders the model list.
- the real view at the game's Steam dialog: not a fight; 10 presses, two per frame, all pass, 0 held.
- with a stand-in view saying "in a fight": two presses in one frame come out `first, first-release, second,
  second-release` with the second one frame later and 2 events hidden meanwhile; five presses in one frame come out one
  per frame in order.
- a select pair with the hand "closed": 2 dropped, 0 reached the game, **the game's own dialog button was not pressed**;
  then a held select is delivered and **the game's dialog takes it and quits** (`ui_click`, `Steamworks: shutting down`):
  a hidden press is hidden from the game's real handlers and a delivered one is a real press to them.

Not covered, and why: every rule that needs a fight. The game stops at its Steam dialog without Steam. Building a fight
from the game's own constructors in a harness (run state, players, encounter, the combat room's nodes) would test our
harness's idea of a fight more than the game, so the fight is left to a run with Steam.

**What a scheduled interactive desktop run would need** (Steam up, so the lead schedules it: it stops the voice services
and takes the TV): the Direct desktop engine with Steam through the shim and proxy, the saved bench fight, a virtual pad
(`tools/native-engine/inputtest/pad.py`), the buffer off and on, the batched driver's turn at 150, 80 and 40 ms and with
two presses 5 ms apart (same frame), `DROIDDECK_NATIVE_LOG_TIME=1`. To see: with the buffer off, the cascade exactly as
section 2 says (and whether a second Y un-ends: it should not); with it on, all cards and the turn end, and the
`direct-inputfeel` lines.

## 8. What is implemented, where

| Part | File | Tests |
|---|---|---|
| rules | `tools/direct/mono-init/inputfeel/PressBuffer.cs` | the simulation (CI) |
| engine and game glue, start-up, log | `Glue.cs`, `Entry.cs`, `StartupHook.cs` | `run_tests.sh` section 9 (hook silent unless `=1`, under Mono and CoreCLR); the local engine probe |
| in the kit | `tools/direct/engine/build_kit.sh` (`kit.json`: `input_feel`, sha256) | Direct engine build workflow |
| composers | `DirectCompose.compose(hooks=)`, `compose.py --hook` / the env switch | `DirectInputFeelTest`, `tools/tests/test_direct_compose_hooks.py` |
| host | `DirectInputFeel.kt` (switch, hook, drop message, buzz gate, loopback listener), `DirectLaunchActivity`, `DirectEngineActivity` | `DirectInputFeelTest` (6) |

## 9. The game's own waits inside a turn, and Fast mode (VERIFIED by reading; durations are the code's)

| Wait | Normal | Fast | Kind |
|---|---|---|---|
| a card play, start to end, at least | 0.3 s | 0.15 s | `CardModel.OnPlayWrapper`: `CustomScaledWait(0.15 - elapsed, 0.3 - elapsed)`; the card's own effect waits come on top |
| attack and effect steps inside a card or a move | 0.2 / 0.25 / 0.4 / 0.5 / 1.2 s | 0.1 / 0.1 / 0.2 / 0.25 / 0.6 s | 82 `CustomScaledWait` calls, mostly halved |
| a power card landing | 0.8 s + its fly effect | 0.1 s + a fifth | `CardModel` |
| card to pile tween | 0.25 s | 0.1 s | `CardPileCmd` |
| after a draw | 0.5 s | 0.2 s | `CardPileCmd` |
| the play queue's move | 0.35 s | 0.35 s | visual only; gates no input |
| hand enable / disable | 0.2 s | 0.2 s | visual |
| End Turn: each end-of-turn card in hand | 0.8 s | 0.4 s | `CombatManager.DoTurnEndCards` |
| a turn starting (each side) | 0.8 s | 0.5 s | `CombatManager.StartTurn`, then the draw |
| each enemy's intent before its move | 0.4 s | 0.25 s | `NCreature.PerformIntent` |
| an enemy turn in all | about 6 s for one monster (the game's own note in `ScenarioConditions`) | about half (INFERRED) | |
| a fight starting | 1.0 s | 0.5 s | `CombatManager.StartCombatInternal` |

**Fast mode** is a setting of the game: Settings, "Fast mode" (a tick box: ticked = Fast, clear = Normal; stored in
`prefs.save` as `FastMode`). It picks the fast number in every row above, halves the end-of-turn card delay, shortens
speech bubbles, event text and screen transitions. It does not change input handling, the 0.35 s queue tween, the order of
the action queue or animation lengths that are not waits. A third value, Instant, skips the waits; it is set by a dev
console command and the release game turns it back into Fast at start. End Turn also has `IsLongPressEnabled` ("hold to
end turn", 0.5 s): leave it off. The game's command line options for speed are dead in the release game (batched-driver.md 2.5).

So: the owner can turn on Fast mode himself, in the game's settings; it roughly halves the waits between his bursts (the
enemy turn, the turn start) and changes nothing about how presses are taken. Lanner does not set it.

## 10. Lab plan

**A. The owner's real cadence (both paths; no buffer).** Switch `input-log` on, session logs on. Container path: add
`DROIDDECK_NATIVE_LOG_TIME=1` to the session's environment. Direct: `adb logcat -c; adb logcat -v monotonic -s godot >
godot-mono.log` while playing. The owner plays two or three fights as he normally does. Pull `input.csv` (it is not in the
log bundle: `adb pull` the session folder's file, or `files/direct/logs/input.csv`) and run
`tools/bench/input_bursts.py input.csv --engine-log <log> --json bursts.json`. Read: gap inside a burst (p10 and min are
what the buffer must survive), same-button gap, presses per burst, held time (a press shorter than a frame or a Steam
Input poll is a suspect on the container path), and `card bursts`: how many bursts had presses that did not register, and
at which gaps. Set these against `frames.csv`: do the unregistered presses sit at frames over 50 ms? That number decides
whether the buffer is worth turning on, and whether the container path needs its engine patch.

**B. The buffer, Direct, off against on.** Same fight, `input-log` on in both, `input-buffer` off then on (it needs a
relaunch; `DirectLaunch: input buffer on: STARTUP_HOOKS=...` and `DirectInputFeel: attached ... all 50 names` must be in
logcat, else stop). Per arm: `input_bursts.py` summary, the `DirectInputFeel` 30 s lines (held, delivered, dropped, us per
event), frames over 50 ms. Expected: with it on, fewer bursts with unexplained presses, no burst where a card other than
the selected one played, `us each` in single or low double digits, 0 held in slow play.

**C. By hand, the owner or the lab, buffer on** (each line: what to do, what must happen):

1. Play a turn slowly. Nothing differs from the stock game; no buzz.
2. Play a turn as fast as you can: A A, right, A A, right, A A, Y. All cards play in order, the turn ends once.
3. Double-tap A as fast as possible on one card. The card plays once; no second card is picked up.
4. A A Y with no pause. The card plays, then the turn ends.
5. Tap Y twice quickly. The turn ends once; the next turn is not ended.
6. During the enemy's turn mash A, keep mashing into your turn. A buzz or two; no card is played that you did not then
   select and confirm on purpose; after the hand is back, pairs work from the first pair pressed with the hand open.
7. Press Y during the enemy's turn. Nothing; the next turn does not end by itself.
8. A on a card you cannot afford, then at once A A on another. The bubble, a buzz, nothing plays; pause, then it works.
9. Select a card (A), wait, press B. It goes back; the next A A plays normally.
10. Play a card that draws, and keep pressing through the draw. Either the presses land as in the stock game or a buzz;
    never a card you did not select.
11. Open the pause menu, the map, a potion, a card-choice screen (a discard) in the middle of a burst. Menus behave as
    always; no press from the burst arrives later.
12. Switch to touch mid-fight, play by dragging; switch back to the pad. Touch play is as in the stock game.
13. A whole fight with `input-log` on; `input_bursts.py` shows no burst with unexplained presses that was not a buzz.

A wrong card played, a turn ended that was not asked for, or a press arriving late after a menu: switch it off and report
the `DirectInputFeel` lines; those are the failures of section 4.5.

**D. Container path:** only A. If presses go missing there at frames that are not long, the cause is before the game
(Steam Input, the ring), and the fix is in the pad layer, not this buffer.

## 11. Not done

- Any run in a fight; any run on the phone; the container path's buffer (section 4.4).
- A share button for `input.csv` in the app (the file is reachable by the file manager and adb).
- The per-press join in the analysis is per burst; a per-press one needs the game to log presses, which it does not.
- A pad-layer minimum press length for the container path: decide after lab part A.

## 12. Runs

- Commit `6b7a99152` on `input/feel`.
- **Direct pre-init** run 46502964624: green. Section 9 of `run_tests.sh`: the simulation, 20000 bursts under CoreCLR (the
  numbers of section 6) and 3000 under Mono, 0 broken rules; the hook silent with the switch unset and waiting with it set,
  under Mono and CoreCLR, the pre-init unchanged beside it; 15 Python tests (analysis tool, the desktop composer's hooks).
- **Direct engine build** run 46502970080: green on the third attempt of its host job (the first two stopped on HTTP 429
  from Maven Central, once resolving the Kotlin Gradle plugin and once fetching Robolectric's Android jar; `gh run rerun
  --failed`). The Android kit carries `Lanner.Direct.InputFeel.dll` (`kit.json`: `input_feel`), the host compiles against
  the aar with the Direct sources, `com.droiddeck.launcher.direct.*` and `ExperimentsTest` pass, the desktop job composes a
  folder that holds the assembly and names only the pre-init in `STARTUP_HOOKS`.
- Local (JDK 17, `~/Android/Sdk`, the engine aar and kit): `:app:testDebugUnitTest` for `direct.*`, `ExperimentsTest`,
  `InputEventLogTest`, `SessionLogShareZipTest`, `PadBridge*`: 156 tests, 0 failures. `tools/direct/mono-init/run_tests.sh`:
  0 failures. The engine probe of section 7: PASS.

