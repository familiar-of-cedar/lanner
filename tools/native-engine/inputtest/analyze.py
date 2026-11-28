#!/usr/bin/env python3
"""Join pad.py's presses with the test scene's log: for each press, how many iterations after the first one whose
process step could have seen it the focus changed, and how long until that frame was drawn.

    analyze.py NAME=presses.txt,game.txt [...]

A line belongs to the iteration whose process step it follows closely (the early flush of input_same_frame.py
runs right after the step) and otherwise to the next one (the stock flush runs just before the next step, after
the frame cap's sleep); the engine's own frame counter is not used, because the patch advances it while it
delivers. Columns: presses answered; "frames" = histogram of (iteration that changed focus) - (first iteration
whose process step began after the press), so 0 is the best a once-per-frame sampler can do; where the raw
joypad event (E), Input's polled state (S) and the datagram (A) were first seen, on the same scale; press to the
end of that iteration's draw in ms (only with a real display); the frame period."""
import bisect, collections, statistics, sys


def load(presses, log):
    press = [(int(a), b) for a, b in (l.split() for l in open(presses) if l.strip())]
    rows = collections.defaultdict(list)
    for l in open(log):
        p = l.split()
        if len(p) >= 3:
            rows[p[0]].append((int(p[2]), p[3] if len(p) > 3 else ""))
    return press, rows


def hist(values):
    c = collections.Counter(values)
    return " ".join("%d:%d" % (k, c[k]) for k in sorted(c)) or "-"


def report(name, presses, log):
    press, rows = load(presses, log)
    steps = [at for at, _ in rows["P"]]
    period = statistics.median(b - a for a, b in zip(steps, steps[1:]))
    drawn = [at for at, _ in rows["D"]]

    def iteration(at):
        k = bisect.bisect_right(steps, at) - 1
        return k if at - steps[k] < 0.4 * period else k + 1

    def first(kind, t, want=None):
        for at, detail in rows[kind]:
            if t < at < t + 300000 and (want is None or want(detail)):
                return at
        return None

    frames, seen, ms = [], collections.defaultdict(list), []
    for t, side in press:
        base = bisect.bisect_right(steps, t)
        answer = first("R", t, lambda d: d == side)
        if base >= len(steps) or answer is None:
            continue
        frames.append(iteration(answer) - base)
        for kind, want in (("E", None), ("S", lambda d: d != "0.0"), ("A", lambda d: d == "+" + side)):
            hit = first(kind, t, want)
            if hit is not None:
                seen[kind].append(iteration(hit) - base)
        k = bisect.bisect_left(drawn, answer)
        if k < len(drawn):
            ms.append((drawn[k] - t) / 1000.0)
    q = lambda v, f: sorted(v)[min(len(v) - 1, int(f * len(v)))] if v else float("nan")
    print("%-14s answered %2d/%2d | frames %-10s | event %-9s state %-9s datagram %-8s | press to drawn ms p50 %5.1f p95 %5.1f | frame %4.1f ms"
          % (name, len(frames), len(press), hist(frames), hist(seen["E"]), hist(seen["S"]), hist(seen["A"]),
             q(ms, 0.5), q(ms, 0.95), period / 1000.0))


for arg in sys.argv[1:]:
    name, _, files = arg.partition("=")
    report(name, *files.split(","))
