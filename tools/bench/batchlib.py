"""Batched input driver for the bench: pure parts (turns, timelines, shell scripts, wait logic, burst metrics).

Why: the stepwise driver (run.py `play_script`) presses one thing, sleeps a fixed time, checks, and goes on: of the 53 s a
three-turn fight took in lab 4, about 45 s were fixed sleeps. The game queues card plays by itself (a card whose targeting
is confirmed goes to the play queue, NCardPlayQueue, and the next card can be selected at once; the end of turn is queued
behind the cards, EndPlayerTurnAction), so a turn can be sent as ONE input sequence and the harness can wait for what the
game says it did (its own log lines) instead of for a time. docs/bench/batched-driver.md has the reasoning and the evidence
(the game's code, the desktop proof of the smallest press and gap); this file has no I/O of its own: everything that touches
the phone goes through the `Io` object the caller passes, so a fake one tests it.

Nothing here knows about game files. The scenario is tools/bench/scenarios/fight.json, the same press list as the stepwise
driver plays, so a batched fight plays the same cards on the same targets; what changes is only WHEN the presses go in
(the gap between them) and WHEN the harness looks (on the game's own log lines and on pixels, not after a fixed sleep).
"""
from __future__ import annotations

import base64
import json
import re
import shlex
from dataclasses import dataclass, field
from typing import Callable, Protocol

PACKAGE = "chat.comb.lanner"

# ---------------------------------------------------------------- defaults (every one is a flag on run.py)

DEFAULT_GAP_MS = 150          # between two presses inside a turn: the owner's quick bursts are 80 to 250 ms apart (design note)
DEFAULT_HOLD_MS = 80          # how long the agent holds a press; the game itself accepts 0 (desktop proof), Steam Input did not at 0
CALL_COST_MS = 55             # one `cmd activity broadcast` from sent to done (lab 4 rows: 48 to 72 ms); taken off the sleep
CARD_TAIL_MS = 400            # frames after the last card line still belong to the card window
LOG_WAIT_S = 20               # most the harness waits for the game to log the cards of one turn
PLAYING = "playing card"
MOVING = "performing move"


class Io(Protocol):
    """What the batched driver needs from the harness (Bench implements it; tests use a fake)."""
    def shell(self, script: str, timeout: float = 120) -> str: ...
    def guest(self, script: str, timeout: int = 30) -> str | None: ...
    def now_ms(self) -> int: ...
    def sleep(self, seconds: float, fixed: bool = False) -> None: ...


# ---------------------------------------------------------------- turns

@dataclass
class Turn:
    index: int
    steps: list[dict]

    @property
    def presses(self) -> list[tuple[str, str]]:
        """(button, step kind) for every press of the turn in script order, end of turn last."""
        return [(button, step["kind"]) for step in self.steps for button in step["pads"]]

    @property
    def cards(self) -> int:
        return sum(1 for step in self.steps if step["kind"] == "card")

    @property
    def end_step(self) -> dict | None:
        last = self.steps[-1] if self.steps else None
        return last if last and last["kind"] == "end_turn" else None

    @property
    def expect_enemy_hp(self) -> float | None:
        """The enemy bar the scripted fight shows when the next turn starts: the check on the End Turn step."""
        return self.end_step.get("expect_enemy_hp") if self.end_step else None


def split_turns(steps: list[dict]) -> list[Turn]:
    """The script cut after every End Turn step (a script that does not end on one has a last, short turn)."""
    turns: list[Turn] = []
    current: list[dict] = []
    for step in steps:
        current.append(step)
        if step["kind"] == "end_turn":
            turns.append(Turn(len(turns), current))
            current = []
    if current:
        turns.append(Turn(len(turns), current))
    return turns


# ---------------------------------------------------------------- timelines

@dataclass
class Press:
    t_ms: int                 # nominal time from the start of the burst
    kind: str                 # pad | key | tap
    name: str                 # button, key name, or "x,y"
    hold_ms: int = DEFAULT_HOLD_MS
    role: str = ""            # step kind it belongs to: card | focus | end_turn

    def request(self) -> dict:
        if self.kind == "pad":
            return {"type": "pad", "button": self.name, "action": "tap", "holdMs": self.hold_ms}
        if self.kind == "key":
            return {"type": "key", "key": self.name, "action": "tap", "holdMs": self.hold_ms}
        if self.kind == "tap":
            x, y = (float(part) for part in self.name.split(","))
            return {"type": "tap", "x": x, "y": y, "holdMs": self.hold_ms}
        raise ValueError(f"unknown press kind {self.kind!r}")


def burst_presses(turn: Turn, gap_ms: int = DEFAULT_GAP_MS, hold_ms: int = DEFAULT_HOLD_MS,
                  pair_gap_ms: int | None = None, end_gap_ms: int | None = None) -> list[Press]:
    """The turn as one timeline. Every press follows the one before it by gap_ms; the second A of a card (the target
    confirm) by pair_gap_ms and End Turn by end_gap_ms when given (defaults: gap_ms). Presses are the script's own,
    in its order, so the focus moves and the cards are the stepwise driver's."""
    out: list[Press] = []
    t = 0
    for step in turn.steps:
        for number, button in enumerate(step["pads"]):
            if out:
                if step["kind"] == "end_turn" and number == 0 and end_gap_ms is not None:
                    t += end_gap_ms
                elif step["kind"] == "card" and number > 0 and pair_gap_ms is not None:
                    t += pair_gap_ms
                else:
                    t += gap_ms
            out.append(Press(t, "pad", button, hold_ms, step["kind"]))
    return out


def timeline_span_ms(presses: list[Press]) -> int:
    return presses[-1].t_ms + presses[-1].hold_ms if presses else 0


# ---------------------------------------------------------------- the container path: agent broadcasts in one adb shell

def agent_calls_dir(package: str = PACKAGE) -> str:
    return f"/sdcard/Android/data/{package}/files/agent-calls"


def broadcast_line(call_id: str, request: dict, package: str = PACKAGE) -> str:
    """One agent `input` call as a shell line that stamps the phone's wall clock before and after the broadcast
    (`cmd activity broadcast` starts no runtime on the phone, unlike `content call`)."""
    body = base64.b64encode(json.dumps(request, separators=(",", ":")).encode()).decode()
    return (f"echo T0 $(date +%s%N); cmd activity broadcast -a {package}.AGENT_CALL -p {package} --es method input "
            f"--es id {call_id} --es request {body} >/dev/null 2>&1; echo T1 $(date +%s%N)")


def sleep_line(ms: float) -> str | None:
    return f"sleep {ms / 1000.0:.3f}" if ms >= 1 else None


def press_script(presses: list[Press], call_ids: list[str], call_cost_ms: float = CALL_COST_MS, package: str = PACKAGE,
                 answer_wait_s: float = 0.3) -> str:
    """The whole timeline as one shell script: press i is sent at about presses[i].t_ms after the first (the sleep before
    it is the nominal gap minus what the previous broadcast itself took), then the agent's answers are collected."""
    if len(presses) != len(call_ids):
        raise ValueError("one call id per press")
    calls = agent_calls_dir(package)
    parts: list[str] = []
    for index, (press, call_id) in enumerate(zip(presses, call_ids)):
        if index:
            nap = sleep_line(press.t_ms - presses[index - 1].t_ms - call_cost_ms)
            if nap:
                parts.append(nap)
        parts.append(broadcast_line(call_id, press.request(), package))
    parts.append(f"sleep {answer_wait_s:.1f}")
    parts += [f"echo A $(cat {calls}/{call_id}.json 2>/dev/null); rm -f {calls}/{call_id}.json" for call_id in call_ids]
    return "; ".join(parts)


def parse_press_output(out: str, count: int) -> list[tuple[int, int]]:
    """[(sent_ms, done_ms)] per press from press_script's output; ValueError when a press is missing or was refused."""
    sent = [int(v) // 1_000_000 for v in re.findall(r"^T0 (\d+)", out, re.M)]
    done = [int(v) // 1_000_000 for v in re.findall(r"^T1 (\d+)", out, re.M)]
    answers = re.findall(r"^A (.*)$", out, re.M)
    if len(sent) != count or len(done) != count or len(answers) != count:
        raise ValueError(f"expected {count} presses, saw {len(sent)} sent / {len(done)} done / {len(answers)} answers: {out[-300:]}")
    refused = [answer for answer in answers if '"ok":true' not in answer.replace(" ", "")]
    if refused:
        raise ValueError(f"{len(refused)} of {count} presses refused by the agent: {refused[0][:200]}")
    return list(zip(sent, done))


# ---------------------------------------------------------------- waiting on the game's own log, on the device

def log_wait_script(log_path: str, pattern: str, want: int, timeout_s: float = LOG_WAIT_S, poll_s: float = 0.05) -> str:
    """A shell script (for the guest or the app's files) that returns as soon as `pattern` has `want` lines in the log, or
    after timeout_s, and prints `count <n> t <wall ns>`. The wait runs next to the log: one round trip, 50 ms resolution."""
    if not re.fullmatch(r"[A-Za-z0-9 ._/-]+", pattern):
        raise ValueError(f"pattern {pattern!r} has characters the script would have to quote")
    log = shlex.quote(log_path)
    return (f"end=$(( $(date +%s) + {int(timeout_s)} )); "
            f"while [ \"$(grep -c '{pattern}' {log} 2>/dev/null || echo 0)\" -lt {int(want)} ]; do "
            f"[ \"$(date +%s)\" -ge \"$end\" ] && break; sleep {poll_s}; done; "
            f"echo count $(grep -c '{pattern}' {log} 2>/dev/null || echo 0) t $(date +%s%N)")


def parse_wait_output(text: str | None) -> tuple[int, int] | None:
    """(count, wall ms) from log_wait_script's last line; None when the guest did not answer."""
    if not text:
        return None
    found = re.findall(r"count (\d+) t (\d+)", text)
    if not found:
        return None
    count, ns = found[-1]
    return int(count), int(ns) // 1_000_000


def count_script(log_path: str, patterns: tuple[str, ...] = (PLAYING, MOVING)) -> str:
    log = shlex.quote(log_path)
    return "; ".join(f"echo n {name.replace(' ', '_')} $(grep -c '{name}' {log} 2>/dev/null || echo 0)" for name in patterns)


def parse_counts(text: str | None) -> dict[str, int] | None:
    if not text:
        return None
    found = re.findall(r"^n (\w+) (\d+)", text, re.M)
    return {name: int(value) for name, value in found} or None


# ---------------------------------------------------------------- the burst, run

class BurstError(Exception):
    pass


@dataclass
class BurstResult:
    turn: int
    presses: list[dict] = field(default_factory=list)       # name, role, t_nominal_ms, t_sent_ms, t_done_ms
    cards_expected: int = 0
    cards_logged: int | None = None                        # lines "playing card" the log gained during the turn
    moves_logged: int | None = None
    t_cards_done_ms: int | None = None                      # wall time the log showed the last expected card (or the wait ended)
    t_enemy_started_ms: int | None = None                   # wall time of the enemy's move line
    waited: str = "log"                                     # log | pixel | none
    timed_out: str | None = None

    @property
    def registered(self) -> bool | None:
        return None if self.cards_logged is None else self.cards_logged == self.cards_expected

    def gaps_ms(self) -> list[int]:
        sent = [p["t_sent_ms"] for p in self.presses]
        return [b - a for a, b in zip(sent, sent[1:])]


class CallIds:
    def __init__(self, prefix: str):
        self.prefix, self.n = prefix, 0

    def next(self, count: int) -> list[str]:
        ids = [f"{self.prefix}x{self.n + i + 1}" for i in range(count)]
        self.n += count
        return ids


def send_burst(io: Io, presses: list[Press], ids: CallIds, call_cost_ms: float = CALL_COST_MS, package: str = PACKAGE) -> list[dict]:
    """Send a timeline in one adb round trip; returns the press records with the phone's own clock readings."""
    call_ids = ids.next(len(presses))
    script = press_script(presses, call_ids, call_cost_ms, package)
    span_s = timeline_span_ms(presses) / 1000.0 + 5
    try:
        out = io.shell(script, timeout=span_s + 30)
        stamps = parse_press_output(out, len(presses))
    except ValueError as error:
        raise BurstError(str(error)) from error
    return [{"name": p.name, "role": p.role, "hold_ms": p.hold_ms, "t_nominal_ms": p.t_ms, "t_sent_ms": s, "t_done_ms": d}
            for p, (s, d) in zip(presses, stamps)]


def run_turn_burst(io: Io, turn: Turn, ids: CallIds, log_path: str | None, counts_before: dict[str, int] | None,
                   gap_ms: int = DEFAULT_GAP_MS, hold_ms: int = DEFAULT_HOLD_MS, pair_gap_ms: int | None = None,
                   end_gap_ms: int | None = None, call_cost_ms: float = CALL_COST_MS, wait_s: float = LOG_WAIT_S,
                   package: str = PACKAGE) -> BurstResult:
    """One turn: send every press in one go, then wait for the game's own lines: the turn's cards, then the enemy's move.
    Without a log (counts_before None) it only sends: the caller waits on pixels."""
    presses = burst_presses(turn, gap_ms, hold_ms, pair_gap_ms, end_gap_ms)
    result = BurstResult(turn=turn.index, cards_expected=turn.cards)
    result.presses = send_burst(io, presses, ids, call_cost_ms, package)
    return wait_for_turn(io, turn, result, log_path, counts_before, wait_s, guest=io.guest)


def wait_for_turn(io: Io, turn: Turn, result: BurstResult, log_path: str | None, counts_before: dict[str, int] | None,
                  wait_s: float, guest: Callable[..., str | None]) -> BurstResult:
    """Fill in result from the game's log: wait until the log shows this turn's cards, then the enemy's move (which only
    appears once End Turn has been taken). `guest` runs a shell script next to the log and returns its stdout."""
    if counts_before is None or log_path is None:
        result.waited = "none"
        return result
    result.waited = "log"
    base_cards, base_moves = counts_before.get("playing_card", 0), counts_before.get("performing_move", 0)
    got = parse_wait_output(guest(log_wait_script(log_path, PLAYING, base_cards + turn.cards, wait_s), timeout=int(wait_s) + 15))
    if got is None:
        result.waited, result.timed_out = "pixel", "the log could not be read for the card wait"
        return result
    result.cards_logged = got[0] - base_cards
    result.t_cards_done_ms = got[1]
    if got[0] < base_cards + turn.cards:
        result.timed_out = f"{result.cards_logged} of {turn.cards} cards logged after {wait_s:.0f} s"
        return result
    if turn.end_step is not None:
        moved = parse_wait_output(guest(log_wait_script(log_path, MOVING, base_moves + 1, wait_s), timeout=int(wait_s) + 15))
        if moved is not None:
            result.moves_logged = moved[0] - base_moves
            result.t_enemy_started_ms = moved[1]
            if moved[0] < base_moves + 1:
                result.timed_out = f"the enemy's move was not logged within {wait_s:.0f} s of the cards: End Turn did not register"
    return result


# ---------------------------------------------------------------- polling on pixels (what has no log line)

def wait_until(check: Callable[[], bool], timeout_s: float, interval_s: float, now: Callable[[], float],
               sleep: Callable[[float], None]) -> tuple[bool, float]:
    """Poll check() every interval_s until it is true or timeout_s has passed. Returns (ok, seconds waited). The check
    itself (a screenshot) takes time too; the interval is the pause between looks."""
    start = now()
    while True:
        if check():
            return True, now() - start
        if now() - start >= timeout_s:
            return False, now() - start
        sleep(interval_s)


class Steady:
    """True once `reads` consecutive values are within `tolerance` of each other (the hand has stopped moving)."""
    def __init__(self, tolerance: float = 0.002, reads: int = 2):
        self.tolerance, self.reads, self.values = tolerance, reads, []

    def __call__(self, value: float) -> bool:
        self.values.append(value)
        tail = self.values[-self.reads:]
        return len(tail) == self.reads and max(tail) - min(tail) <= self.tolerance


def estimate_seconds(steps: list[dict], gap_ms: int = DEFAULT_GAP_MS, hold_ms: int = DEFAULT_HOLD_MS, drain_s: float = 3.0,
                     enemy_s: float = 8.0, check_s: float = 1.5) -> float:
    """About how long a batched script takes (for the length of the captures that run beside it): per turn the press
    span, the cards' drain, the enemy turn (~6 s at the game's normal speed: its own animations) and the look at the hand."""
    total = 0.0
    for turn in split_turns(steps):
        total += timeline_span_ms(burst_presses(turn, gap_ms, hold_ms)) / 1000.0 + drain_s + enemy_s + check_s
    return round(total, 1)


# ---------------------------------------------------------------- step records and burst metrics

def burst_steps(turn: Turn, result: BurstResult, turn_ready_ms: int | None, enemy_hp: float | None = None) -> list[dict]:
    """Step records in the shape benchlib's animation_windows reads (kind, t_first_sent_ms, t_done_ms, settle_ms).
    One `card` record for the card part of the burst (first press .. last card line + CARD_TAIL_MS) and one `end_turn`
    record (End Turn press .. the next turn's hand, found by pixels). The windows therefore hold busy frames only; they
    are NOT lab 4's windows (a fixed 2 s after every press), so p99 of a batched arm is compared with another batched arm."""
    steps: list[dict] = []
    cards = [p for p in result.presses if p["role"] != "end_turn"]
    end = [p for p in result.presses if p["role"] == "end_turn"]
    if cards:
        done = max(p["t_done_ms"] for p in cards)
        cards_done = result.t_cards_done_ms or done
        steps.append({"index": 2 * turn.index, "kind": "card", "name": f"turn {turn.index + 1} burst ({turn.cards} cards)",
                      "t_first_sent_ms": cards[0]["t_sent_ms"], "t_first_done_ms": cards[0]["t_done_ms"], "t_done_ms": done,
                      "settle_ms": max(CARD_TAIL_MS, cards_done - done + CARD_TAIL_MS), "presses": cards})
    if end:
        done = end[-1]["t_done_ms"]
        record = {"index": 2 * turn.index + 1, "kind": "end_turn", "name": f"End Turn {turn.index + 1}",
                  "t_first_sent_ms": end[0]["t_sent_ms"], "t_first_done_ms": end[0]["t_done_ms"], "t_done_ms": done,
                  "settle_ms": max(0, (turn_ready_ms or done) - done), "presses": end}
        if enemy_hp is not None:
            record["enemy_hp"] = enemy_hp
        steps.append(record)
    return steps


def burst_metrics(result: BurstResult, frames: list[tuple[int, float]], first_use: list[str] | None = None,
                  log_times_ms: list[int] | None = None, over_ms: float = 50.0) -> dict:
    """What 'does it feel good' needs from one burst (docs/bench/batched-driver.md section 4):
    did every input register (cards logged against pressed), how tightly the presses really went in, how long the game took
    to drain the cards (its own animation locks, not ours), the worst frame inside the burst and which cards were used for
    the first time in this launch (where a first-use compile hitch would show). With log times (engine started with
    DROIDDECK_NATIVE_LOG_TIME=1, converted to the phone's wall clock) it also gives, per card, the time from the press that
    confirmed it to the game starting it, and how many confirmed cards were still waiting in the queue."""
    sent = [p["t_sent_ms"] for p in result.presses]
    start = sent[0] if sent else None
    end = max(result.t_cards_done_ms or 0, max((p["t_done_ms"] for p in result.presses), default=0)) + CARD_TAIL_MS
    inside = [(at, ms) for at, ms in frames if start is not None and start < at <= end]
    gaps = result.gaps_ms()
    metrics: dict = {
        "turn": result.turn + 1, "presses": len(result.presses), "cards_pressed": result.cards_expected,
        "cards_logged": result.cards_logged, "registered": result.registered, "dropped": (None if result.cards_logged is None
                                                                                          else result.cards_expected - result.cards_logged),
        "enemy_move_logged": None if result.moves_logged is None else result.moves_logged >= 1,
        "gap_ms": {"nominal": (result.presses[1]["t_nominal_ms"] - result.presses[0]["t_nominal_ms"]) if len(result.presses) > 1 else None,
                   "min": min(gaps) if gaps else None, "max": max(gaps) if gaps else None},
        "input_span_ms": (max(p["t_done_ms"] for p in result.presses) - start) if start is not None else None,
        "drain_ms": (result.t_cards_done_ms - start) if (start is not None and result.t_cards_done_ms) else None,
        "frames": len(inside),
        "worst_frame_ms": round(max((ms for _, ms in inside), default=0.0), 2) or None,
        "frames_over_50ms": sum(1 for _, ms in inside if ms > over_ms),
        "first_use": first_use or [], "waited": result.waited, "timed_out": result.timed_out,
    }
    if log_times_ms and start is not None:
        confirms = [p["t_sent_ms"] for p in result.presses if p["role"] == "card"][1::2]       # the second A of each card
        pairs = list(zip(confirms, log_times_ms))
        metrics["confirm_to_card_start_ms"] = [t - c for c, t in pairs]
        metrics["queue_depth_max"] = max((sum(1 for c2, _ in pairs if c2 <= t and c2 >= c) for c, t in pairs), default=0) if pairs else 0
        metrics["card_spacing_ms"] = [b - a for a, b in zip(log_times_ms, log_times_ms[1:])]
    return metrics


def first_use_cards(cards_before: list[str], cards_in_turn: list[str]) -> list[str]:
    """Card ids this turn played that nothing before it in the launch had played (the first Strike, the first Bash...)."""
    seen = set(cards_before)
    out = []
    for card in cards_in_turn:
        if card not in seen:
            out.append(card)
            seen.add(card)
    return out


# ---------------------------------------------------------------- the same sequences for Lanner Direct (touch)

@dataclass
class Gesture:
    t_ms: int
    x1: int
    y1: int
    x2: int
    y2: int
    dur_ms: int
    role: str = ""


def turn_gestures(swipes: list[tuple[str, tuple[int, int, int, int, int]]], gap_ms: int = DEFAULT_GAP_MS, start_lag_ms: int = 150) -> list[Gesture]:
    """A turn of Direct touch gestures [(role, (x1, y1, x2, y2, drag_ms))] as a timeline: each starts gap_ms after the
    previous one ends, plus start_lag_ms for the `input` JVM to come up (it is started in the background at its offset, and
    its swipe begins about that long after: the offsets keep a gap even then)."""
    out: list[Gesture] = []
    t = 0
    for role, (x1, y1, x2, y2, dur) in swipes:
        out.append(Gesture(t, x1, y1, x2, y2, dur, role))
        t += dur + gap_ms + start_lag_ms
    return out


def gestures_script(gestures: list[Gesture]) -> str:
    """Direct, no raw device access: each gesture is its own `input swipe`, started in the background at its own offset, so
    the JVM start of one does not delay the next. Start offsets are good to the JVM start jitter (about 100 ms), the drags
    themselves are exact. One adb round trip for the whole turn."""
    lines = []
    for gesture in gestures:
        nap = f"sleep {gesture.t_ms / 1000.0:.3f}; " if gesture.t_ms >= 1 else ""
        lines.append(f"({nap}echo S {gesture.t_ms} $(date +%s%N); input swipe {gesture.x1} {gesture.y1} {gesture.x2} {gesture.y2} {gesture.dur_ms}; "
                     f"echo E {gesture.t_ms} $(date +%s%N)) &")
    return "\n".join(lines) + "\nwait"


def parse_gesture_output(out: str, gestures: list[Gesture]) -> list[dict]:
    starts = {int(t): int(ns) // 1_000_000 for t, ns in re.findall(r"^S (\d+) (\d+)", out, re.M)}
    ends = {int(t): int(ns) // 1_000_000 for t, ns in re.findall(r"^E (\d+) (\d+)", out, re.M)}
    records = []
    for gesture in gestures:
        if gesture.t_ms not in starts or gesture.t_ms not in ends:
            raise BurstError(f"gesture at {gesture.t_ms} ms did not report: {out[-200:]}")
        records.append({"name": gesture.role, "role": gesture.role, "t_nominal_ms": gesture.t_ms, "t_sent_ms": starts[gesture.t_ms],
                        "t_done_ms": ends[gesture.t_ms], "hold_ms": gesture.dur_ms})
    return records
