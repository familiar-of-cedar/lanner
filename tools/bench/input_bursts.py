#!/usr/bin/env python3
"""How fast the player really plays: bursts in Lanner's opt-in input timing log (docs/direct/input-3.md).

    tools/bench/input_bursts.py INPUT_CSV [--engine-log LOG] [--burst-gap-ms 400] [--json OUT]

INPUT_CSV is input.csv of a session with the input-log experiment on (the session's log folder on the container path,
files/direct/logs on Lanner Direct): t_mono_ns,source,code,edge, one row per edge of a pad button, flick, touch or key.
It holds times and input names only; it is not in any shared bundle, so it is pulled by itself (README, "Input bursts").

A burst is a run of presses with no pause longer than --burst-gap-ms. Reported: how many bursts, their lengths, the gaps
between presses inside them, how long a press is held, the pauses between bursts, and what was pressed.

With --engine-log (the game's own log WITH times on the clock of input.csv, CLOCK_MONOTONIC: native-engine.log on the
container path when the session's environment has DROIDDECK_NATIVE_LOG_TIME=1; on Lanner Direct, where that prefix is not
written, a capture of `adb logcat -v monotonic -s godot` taken while playing) the pad presses of
each burst are set against what the game logged: one "playing card" line needs two A presses (select, confirm), an
End Turn press (Y) should be followed by the enemy's first "performing move". A burst with more A presses than its
cards explain, or an End Turn with no enemy move after it, had presses that did not register; the tightest gaps of that
burst are listed as the likely ones. This is an accounting per burst, not a per-press proof: a B press cancels a
selection (counted), touch play is not accounted for, and a card the game refused (not enough energy) looks the same
as a dropped press.
"""
import argparse
import json
import re
import statistics
import sys

SELECT, END_TURN, CANCEL = "a", "y", "b"
# The time is the engine's own prefix "[<CLOCK_MONOTONIC s>] " or the first column of `adb logcat -v monotonic`.
CARD_RE = re.compile(r"^\s*\[?(\d+\.\d{3,})\]?\s.*Player \d+ playing card (\S+)")
MOVE_RE = re.compile(r"^\s*\[?(\d+\.\d{3,})\]?\s.*Monster (\S+) performing move")
# A touch on the on-screen pad is logged twice (the touch, then the pad edge it caused); the pad row is the input.
TOUCH_SHADOW_MS = 60.0


def parse(text):
    """Rows as (t_ms, source, code, down), sorted by time; the header, notes and malformed lines are skipped."""
    rows = []
    for line in text.splitlines():
        parts = line.strip().split(",")
        if len(parts) != 4 or not parts[0].isdigit() or parts[3] not in ("down", "up"):
            continue
        rows.append((int(parts[0]) / 1e6, parts[1], parts[2], parts[3] == "down"))
    rows.sort(key=lambda r: r[0])
    return rows


def presses(rows):
    """One record per press: {t, source, code, hold_ms}. Touches that only caused a pad or flick edge are dropped."""
    downs = [r for r in rows if r[3]]
    inputs = [r[0] for r in downs if r[1] in ("pad", "flick")]
    out = []
    open_at = {}
    for t, source, code, down in rows:
        key = (source, code)
        if down:
            if source == "touch" and any(0 <= other - t <= TOUCH_SHADOW_MS for other in inputs):
                continue
            record = {"t": t, "source": source, "code": code, "hold_ms": None}
            out.append(record)
            open_at[key] = record
        elif key in open_at:
            record = open_at.pop(key)
            record["hold_ms"] = round(t - record["t"], 1)
    return out


def bursts(press_list, burst_gap_ms=400.0):
    groups = []
    for p in press_list:
        if groups and p["t"] - groups[-1][-1]["t"] <= burst_gap_ms:
            groups[-1].append(p)
        else:
            groups.append([p])
    return groups


def spread(values):
    values = sorted(values)
    if not values:
        return None
    pick = lambda q: values[min(len(values) - 1, int(q * len(values)))]
    return {"n": len(values), "min": round(values[0], 1), "p10": round(pick(0.10), 1), "median": round(statistics.median(values), 1),
            "p90": round(pick(0.90), 1), "max": round(values[-1], 1)}


def parse_engine_log(text):
    """(cards, moves): times in ms of the game's own card and enemy-move lines; empty when the log has no time prefixes."""
    cards, moves = [], []
    for line in text.splitlines():
        m = CARD_RE.match(line)
        if m:
            cards.append((float(m.group(1)) * 1000.0, m.group(2)))
            continue
        m = MOVE_RE.match(line)
        if m:
            moves.append((float(m.group(1)) * 1000.0, m.group(2)))
    return cards, moves


def account(groups, cards, moves, drain_ms=4000.0):
    """Per burst that has pad A or Y presses: what the game logged for it. A card line belongs to the last burst that
    began before it (cards are logged when they resolve, after the presses), an enemy move to an End Turn at most
    drain_ms plus the cards' time before it."""
    out = []
    starts = [g[0]["t"] for g in groups]
    for i, g in enumerate(groups):
        pad = [p for p in g if p["source"] == "pad"]
        a = [p for p in pad if p["code"] == SELECT]
        y = [p for p in pad if p["code"] == END_TURN]
        if not a and not y:
            continue
        end = starts[i + 1] if i + 1 < len(groups) else float("inf")
        mine = [c for c in cards if starts[i] <= c[0] < end]
        cancels = sum(1 for p in pad if p["code"] == CANCEL)
        unexplained = max(0, len(a) - 2 * len(mine) - cancels)
        ended = None
        if y:
            limit = y[-1]["t"] + drain_ms + 1500.0 * len(mine)
            ended = any(y[0]["t"] <= m[0] <= limit for m in moves)
        gaps = sorted(((b["t"] - x["t"], x, b) for x, b in zip(g, g[1:])), key=lambda e: e[0])
        suspects = [{"t_ms": round(b["t"], 1), "code": b["code"], "gap_ms": round(gap, 1), "after": x["code"]} for gap, x, b in gaps[:max(unexplained, 0 if ended is not False else 1)]]
        out.append({"t_ms": round(starts[i], 1), "presses": len(g), "a_presses": len(a), "cards_logged": [c[1] for c in mine],
                    "cancels": cancels, "a_unexplained": unexplained, "end_turn_pressed": len(y), "enemy_moved": ended,
                    "ok": unexplained == 0 and ended is not False, "suspects": suspects if (unexplained or ended is False) else []})
    return out


def analyse(text, engine_log=None, burst_gap_ms=400.0):
    rows = parse(text)
    press_list = presses(rows)
    groups = bursts(press_list, burst_gap_ms)
    multi = [g for g in groups if len(g) > 1]
    kinds = {}
    for p in press_list:
        key = p["source"] + ":" + p["code"]
        kinds[key] = kinds.get(key, 0) + 1
    result = {
        "rows": len(rows), "presses": len(press_list), "span_s": round((rows[-1][0] - rows[0][0]) / 1000.0, 1) if rows else 0,
        "burst_gap_ms": burst_gap_ms, "bursts": len(groups), "bursts_of_two_or_more": len(multi),
        "burst_length": spread([len(g) for g in multi]),
        "gap_in_burst_ms": spread([b["t"] - a["t"] for g in multi for a, b in zip(g, g[1:])]),
        "same_button_gap_ms": spread([b["t"] - a["t"] for g in multi for a, b in zip(g, g[1:]) if a["code"] == b["code"] and a["source"] == b["source"]]),
        "hold_ms": spread([p["hold_ms"] for p in press_list if p["hold_ms"] is not None]),
        "pause_between_bursts_ms": spread([b[0]["t"] - a[-1]["t"] for a, b in zip(groups, groups[1:])]),
        "burst_span_ms": spread([g[-1]["t"] - g[0]["t"] for g in multi]),
        "kinds": dict(sorted(kinds.items(), key=lambda kv: -kv[1])),
    }
    if engine_log is not None:
        cards, moves = parse_engine_log(engine_log)
        result["engine_log"] = {"card_lines": len(cards), "enemy_move_lines": len(moves)}
        if not cards and not moves:
            result["engine_log"]["note"] = "no timed card or enemy-move lines: the log has no time prefixes (DROIDDECK_NATIVE_LOG_TIME=1) or no fight"
        else:
            rows_ = account(groups, cards, moves)
            result["card_bursts"] = rows_
            result["card_bursts_summary"] = {
                "bursts": len(rows_), "all_registered": sum(1 for r in rows_ if r["ok"]),
                "with_unexplained_a_presses": sum(1 for r in rows_ if r["a_unexplained"]),
                "a_presses_unexplained": sum(r["a_unexplained"] for r in rows_),
                "end_turn_without_enemy_move": sum(1 for r in rows_ if r["enemy_moved"] is False),
            }
    return result


def line(name, s, unit=""):
    if not s:
        return "%-28s none" % name
    return "%-28s n=%d  min %s  p10 %s  median %s  p90 %s  max %s %s" % (name, s["n"], s["min"], s["p10"], s["median"], s["p90"], s["max"], unit)


def report(r):
    out = ["input bursts: %d presses in %.0f s; %d bursts (pause over %d ms ends one), %d of two or more presses"
           % (r["presses"], r["span_s"], r["bursts"], r["burst_gap_ms"], r["bursts_of_two_or_more"]),
           line("presses per burst", r["burst_length"]),
           line("gap inside a burst", r["gap_in_burst_ms"], "ms"),
           line("same button twice", r["same_button_gap_ms"], "ms"),
           line("press held", r["hold_ms"], "ms"),
           line("burst span", r["burst_span_ms"], "ms"),
           line("pause between bursts", r["pause_between_bursts_ms"], "ms"),
           "pressed: " + ", ".join("%s %d" % kv for kv in list(r["kinds"].items())[:12])]
    if "engine_log" in r:
        e = r["engine_log"]
        out.append("engine log: %d card lines, %d enemy-move lines%s" % (e["card_lines"], e["enemy_move_lines"], "; " + e["note"] if "note" in e else ""))
    if "card_bursts_summary" in r:
        s = r["card_bursts_summary"]
        out.append("card bursts: %d; every press accounted for in %d; %d bursts with %d A presses no card explains; %d End Turn presses with no enemy move after"
                   % (s["bursts"], s["all_registered"], s["with_unexplained_a_presses"], s["a_presses_unexplained"], s["end_turn_without_enemy_move"]))
        for b in r["card_bursts"]:
            if b["ok"]:
                continue
            out.append("  burst at %.0f ms: %d presses, %d A, cards %s, %d unexplained%s; tightest: %s" % (
                b["t_ms"], b["presses"], b["a_presses"], ",".join(b["cards_logged"]) or "none", b["a_unexplained"],
                ", End Turn not registered" if b["enemy_moved"] is False else "",
                "; ".join("%s %.0f ms after %s" % (s_["code"], s_["gap_ms"], s_["after"]) for s_ in b["suspects"]) or "-"))
    return "\n".join(out)


def main(argv=None):
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("input_csv")
    ap.add_argument("--engine-log")
    ap.add_argument("--burst-gap-ms", type=float, default=400.0)
    ap.add_argument("--json")
    a = ap.parse_args(argv)
    with open(a.input_csv, errors="replace") as f:
        text = f.read()
    engine = None
    if a.engine_log:
        with open(a.engine_log, errors="replace") as f:
            engine = f.read()
    r = analyse(text, engine, a.burst_gap_ms)
    if a.json:
        with open(a.json, "w") as f:
            json.dump(r, f, indent=1)
    print(report(r))
    return 0


if __name__ == "__main__":
    sys.exit(main())
