#!/usr/bin/env python3
"""Reads what the engine's frame log wrote (DROIDDECK_DIRECT_FRAMELOG, docs/direct/pacing-1.md) and prints the figures the lab
reports for a fight: frame rate, p50/p95/p99, frames over 33 and 50 ms a minute, the share of frames that landed on 1, 2, 3 or more
display refreshes, judder, and the engine's own view (present call time, work, wait).

    framelog_report.py FOLDER --hz 120                       # the whole log
    framelog_report.py FOLDER --hz 120 --window 1796048687868 1796048734839   # wall-clock ms (epoch), repeatable: the fight's animation windows
    framelog_report.py FOLDER --hz 120 --json

frames.csv is the file tools/bench/benchlib.parse_frames reads (so `benchlib.window_stats(parse_frames(text), windows)` works on it
unchanged); this script has no dependency on the bench and repeats its statistics: percentile = ordered[int(share * n)], over-50
per minute counted over the span of the windows, judder = share of consecutive frames whose interval, rounded to refresh ticks,
differs from the one before. Frames are the present calls of the engine's render thread: they say when the engine handed a frame to the
display, not when the panel showed it (a refresh tick is the display's, the log's clock is the phone's CLOCK_MONOTONIC).
"""
import argparse
import json
import re
import statistics
import sys


def parse_frames(text):
    t0 = None
    frames = []
    for line in text.splitlines():
        if line.startswith("#"):
            found = re.search(r"t0_wall_ms=(\d+)", line)
            if found:
                t0 = int(found.group(1))
            continue
        parts = line.strip().split(",")
        if len(parts) < 2 or not parts[0].isdigit() or t0 is None:
            continue
        try:
            frames.append((t0 + int(parts[0]), int(parts[1]) / 1000.0, int(parts[2]) / 1000.0 if len(parts) > 2 else None))
        except ValueError:
            continue
    return frames


def parse_iterations(text):
    rows = []
    for line in text.splitlines():
        parts = line.strip().split(",")
        if len(parts) == 5 and parts[0].lstrip("-").isdigit():
            rows.append(tuple(int(p) for p in parts))
    return rows


def pct(ordered, share):
    return ordered[min(len(ordered) - 1, int(share * len(ordered)))]


def stats(frames, span_ms, hz):
    if not frames or span_ms <= 0:
        return {"n": 0}
    times = [f[1] for f in frames]
    ordered = sorted(times)
    tick = 1000.0 / hz
    ticks = [max(1, round(v / tick)) for v in times]
    minutes = span_ms / 60000.0
    n = len(times)
    out = {
        "n": n, "span_s": round(span_ms / 1000.0, 2), "fps": round(n / (span_ms / 1000.0), 1),
        "p50": round(pct(ordered, 0.50), 2), "p95": round(pct(ordered, 0.95), 2), "p99": round(pct(ordered, 0.99), 2), "max": round(ordered[-1], 2),
        "over33_per_min": round(sum(1 for v in times if v > 33.4) / minutes, 1), "over50_per_min": round(sum(1 for v in times if v > 50) / minutes, 1),
        "ticks_pct": {k: round(100.0 * sum(1 for t in ticks if (t == k if k < 4 else t >= 4)) / n, 1) for k in (1, 2, 3, 4)},
        "judder_pct": round(100.0 * sum(1 for a, b in zip(ticks, ticks[1:]) if a != b) / max(1, n - 1), 2),
    }
    calls = sorted(f[2] for f in frames if f[2] is not None)
    if calls:
        out["present_call_ms"] = {"p50": round(pct(calls, 0.5), 2), "p99": round(pct(calls, 0.99), 2)}
    return out


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("folder")
    ap.add_argument("--hz", type=float, default=120.0, help="the display's refresh rate, for the tick shares")
    ap.add_argument("--window", nargs=2, type=int, action="append", metavar=("START_MS", "END_MS"), help="epoch ms; repeatable")
    ap.add_argument("--json", action="store_true")
    a = ap.parse_args()
    folder = a.folder.rstrip("/")
    frames = parse_frames(open(folder + "/frames.csv").read())
    if not frames:
        sys.exit("no frames in %s/frames.csv" % folder)
    if a.window:
        picked = [f for f in frames if any(s < f[0] <= e for s, e in a.window)]
        span = sum(e - s for s, e in a.window)
    else:
        picked = frames
        span = frames[-1][0] - frames[0][0]
    result = {"frames": stats(picked, span, a.hz)}
    try:
        it = parse_iterations(open(folder + "/iterations.csv").read())
        if it:
            work = sorted(r[1] / 1000.0 for r in it)
            wait = sorted(r[2] / 1000.0 for r in it)
            result["iterations"] = {"n": len(it), "work_ms": {"p50": round(pct(work, .5), 2), "p99": round(pct(work, .99), 2)},
                                    "wait_ms": {"p50": round(pct(wait, .5), 2), "p99": round(pct(wait, .99), 2)},
                                    "target_fps": it[-1][4]}
    except FileNotFoundError:
        pass
    if a.json:
        print(json.dumps(result, indent=1))
        return
    f = result["frames"]
    print("%d frames over %.1f s: %.1f fps, p50 %.2f p95 %.2f p99 %.2f max %.2f ms, over 33 ms %.1f/min, over 50 ms %.1f/min" % (
        f["n"], f["span_s"], f["fps"], f["p50"], f["p95"], f["p99"], f["max"], f["over33_per_min"], f["over50_per_min"]))
    t = f["ticks_pct"]
    print("frames on 1 / 2 / 3 / 4+ refreshes of %.2f ms: %.1f / %.1f / %.1f / %.1f %%, judder %.2f %%" % (1000.0 / a.hz, t[1], t[2], t[3], t[4], f["judder_pct"]))
    if "present_call_ms" in f:
        print("present call: p50 %.2f ms, p99 %.2f ms" % (f["present_call_ms"]["p50"], f["present_call_ms"]["p99"]))
    if "iterations" in result:
        i = result["iterations"]
        print("engine iterations %d: work p50 %.2f p99 %.2f ms, wait p50 %.2f p99 %.2f ms, target %d fps" % (
            i["n"], i["work_ms"]["p50"], i["work_ms"]["p99"], i["wait_ms"]["p50"], i["wait_ms"]["p99"], i["target_fps"]))


if __name__ == "__main__":
    main()
