#!/usr/bin/env python3
"""Press-to-screen latency for Lanner Direct (lab 8 prep; docs/bench/README.md, "Direct").

run.py's probe (`droiddeckctl latency`) injects into the container session's pad and follows frames in Lanner's
compositor; a Direct game has neither, so lab 7 could not measure it. This one joins two sources on one clock
(CLOCK_MONOTONIC nanoseconds):

  * the app's `direct-latency` method (branch direct/pad-steam: DirectPadProbe / DirectPadProbeRunner). Per press it hands a
    pad edge to the engine, exactly as the on-screen pad does, and copies the watched region of the game's own surface until
    it changes. A row says: the game QUEUED a changed frame after `lastSameUs` and before `changeUs` (microseconds after
    the press's own timestamp `eventNs`).
  * `dumpsys SurfaceFlinger --latency <the game's layer>`, sampled while the presses run (direct_fight.py's sampler): per
    frame the desired present time, the ACTUAL present time and the time the frame was ready.

`to_screen` picks, for each press, the first frame that became ready inside the probe's window and takes its actual present
time: that is when the changed picture reached the panel. Values come in display ticks (8.33 ms at 120 Hz); when the window
holds more than one frame the later ones bound the error (`toScreenMaxUs`).

Stand-alone:  direct_latency.py --serial S --region X,Y,W,H --input pad:down --input pad:up --count 50 --out DIR
(a Direct game must be in front, Debugging tools on). direct_fight.py --with-latency N calls the same code at the menu and
in the fight.
"""
import argparse
import base64
import json
import subprocess
import sys
import time
from pathlib import Path

PACKAGE = "chat.comb.lanner"
BATCH = 10
SF_NONE = 2 ** 62  # SurfaceFlinger prints INT64_MAX for "not yet"


def parse_sf_rows(text):
    """`dumpsys SurfaceFlinger --latency` dumps (any number, concatenated, with direct_fight's "T ..." and "layer ..." lines)
    -> the distinct frames [(desired, actual, ready)] in nanoseconds, by ready time. Frames not yet presented are left out."""
    rows = set()
    for line in text.splitlines():
        parts = line.split()
        if len(parts) != 3 or not all(part.isdigit() for part in parts):
            continue
        desired, actual, ready = (int(part) for part in parts)
        if 0 < actual < SF_NONE and 0 < ready < SF_NONE:
            rows.add((desired, actual, ready))
    return sorted(rows, key=lambda row: (row[2], row[1]))


def to_screen(row, frames, slack_us=2000):
    """One probe row + the layer's frames -> the row with `toScreenUs` (press to the panel), `toScreenMaxUs`, `framesInWindow`
    and `screen` ("ok", or why not). The changed frame is one that became ready after the last copy that still showed the
    old picture began and before the first copy that showed the new one ended (plus [slack_us] for the copy's own latch)."""
    out = dict(row)
    out.update(toScreenUs=None, toScreenMaxUs=None, framesInWindow=0)
    if row.get("status") != "ok" or row.get("changeUs") is None:
        out["screen"] = "no-change"
        return out
    event = int(row["eventNs"])
    low = event + int(row.get("lastSameUs") or 0) * 1000
    high = event + (int(row["changeUs"]) + slack_us) * 1000
    inside = [frame for frame in frames if low <= frame[2] <= high and frame[1] > event]
    if not inside:
        out["screen"] = "no-frame-in-window" if frames else "no-surfaceflinger-rows"
        return out
    out["framesInWindow"] = len(inside)
    out["toScreenUs"] = (inside[0][1] - event) // 1000
    out["toScreenMaxUs"] = (inside[-1][1] - event) // 1000
    out["readyUs"] = (inside[0][2] - event) // 1000
    out["screen"] = "ok"
    return out


def percentiles(values):
    if not values:
        return None
    ordered = sorted(values)

    def at(share):
        return round(ordered[min(len(ordered) - 1, int(share * len(ordered)))] / 1000.0, 1)
    return {"n": len(ordered), "minMs": round(ordered[0] / 1000.0, 1), "p50Ms": at(0.50), "p95Ms": at(0.95), "p99Ms": at(0.99),
            "maxMs": round(ordered[-1] / 1000.0, 1)}


def summarise(rows, frames):
    """The shape run.py keeps from `droiddeckctl latency` (toScreen, toChangedFrame, statuses, endsAt, byInput), so
    benchlib's tables read a Direct arm unchanged. toChangedFrame here ends when the probe SAW the changed frame queued
    (an upper bound by one copy, a few ms); toScreen ends at SurfaceFlinger's actual present time."""
    joined = [to_screen(row, frames) for row in rows]
    good = [row for row in joined if row["screen"] == "ok"]
    statuses = {}
    for row in joined:
        key = row.get("status", "unknown") if row["screen"] in ("ok", "no-change") else row["screen"]
        statuses[key] = statuses.get(key, 0) + 1
    by_input = {}
    for row in good:
        by_input.setdefault(row.get("input", "?"), []).append(row["toScreenUs"])
    changed = [row["changeUs"] for row in joined if row.get("status") == "ok" and row.get("changeUs") is not None]
    return {"samples": len(joined), "answered": len(good), "statuses": statuses, "endsAt": "display",
            "toScreen": percentiles([row["toScreenUs"] for row in good]),
            "toScreenUpperBound": percentiles([row["toScreenMaxUs"] for row in good]),
            "toChangedFrame": percentiles(changed),
            "queuedToScreen": percentiles([row["toScreenUs"] - row["readyUs"] for row in good]),
            "ambiguous": sum(1 for row in good if row["framesInWindow"] > 1),
            "byInput": {name: percentiles(values) for name, values in sorted(by_input.items())},
            "noise": max((row.get("noise") or 0 for row in joined), default=0),
            "smallestDelta": min((row["delta"] for row in good if row.get("delta")), default=None),
            "source": "direct-latency probe + SurfaceFlinger --latency", "rows": joined}


def provider_call(serial, method, request, timeout):
    """The agent provider, as droiddeckctl calls it (content call; the answer is the JSON after "json=")."""
    encoded = base64.b64encode(json.dumps(request, separators=(",", ":")).encode()).decode()
    result = subprocess.run(["adb", "-s", serial, "shell", "content", "call", "--uri", f"content://{PACKAGE}.agent", "--method", method,
                             "--extra", f"request:s:{encoded}"], capture_output=True, text=True, timeout=timeout)
    output = result.stdout + result.stderr
    start = output.find("json=")
    if start < 0:
        return {"ok": False, "error": {"code": "INVALID_PROVIDER_RESPONSE", "message": output.strip()[:300]}}
    try:
        answer, _ = json.JSONDecoder().raw_decode(output[start + 5:].lstrip())
    except ValueError:
        return {"ok": False, "error": {"code": "INVALID_PROVIDER_RESPONSE", "message": output.strip()[:300]}}
    return answer


def region_list(spec):
    region = [float(part) for part in spec.split(",")]
    if len(region) != 4 or min(region) < 0 or region[2] <= 0 or region[3] <= 0 or region[0] + region[2] > 1.0001 or region[1] + region[3] > 1.0001:
        raise ValueError("region is X,Y,WIDTH,HEIGHT as fractions of the game picture, inside it")
    return region


def press(serial, inputs, region, count, gap_ms=400, hold_ms=60, watch_ms=1600, warm_up=2):
    """-> (rows, error). [warm_up] presses first, not kept: the game spends its first pad press on switching to controller
    mode, and the picture must end where it started (so warm-up is rounded up to a whole cycle of the inputs)."""
    rows = []
    first = 0
    if warm_up:
        cycle = len(inputs)
        warm = -(-warm_up // cycle) * cycle
        answer = provider_call(serial, "direct-latency", {"region": region, "inputs": inputs, "count": warm, "gapMs": gap_ms, "holdMs": hold_ms,
                                                           "watchMs": watch_ms, "first": 0}, 60 + warm * 3)
        if not answer.get("ok"):
            return rows, answer.get("error") or answer
        first = int(answer.get("next", 0))
    while len(rows) < count:
        batch = min(BATCH, count - len(rows))
        answer = provider_call(serial, "direct-latency", {"region": region, "inputs": inputs, "count": batch, "gapMs": gap_ms, "holdMs": hold_ms,
                                                           "watchMs": watch_ms, "first": first}, 60 + batch * (gap_ms + hold_ms + watch_ms + 500) / 1000.0)
        if not answer.get("ok"):
            return rows, answer.get("error") or answer
        got = answer.get("rows") or []
        if not got:
            return rows, {"code": "NO_ROWS", "message": "the probe returned no rows"}
        rows.extend(got)
        first = int(answer.get("next", 0))
    return rows, None


SAMPLER = "/data/local/tmp/lab8-sf-latency"


def sampler_start(serial):
    script = (f"touch {SAMPLER}.run; L=$(dumpsys SurfaceFlinger --list | grep -o -E '[0-9a-f]+ SurfaceView\\[[^]]*DirectEngineActivity\\]\\(BLAST\\)#[0-9]+' | head -1); "
              f"echo \"layer $L\" > {SAMPLER}.txt; while [ -e {SAMPLER}.run ]; do dumpsys SurfaceFlinger --latency \"$L\"; sleep 0.2; done >> {SAMPLER}.txt")
    return subprocess.Popen(["adb", "-s", serial, "shell", script], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)


def sampler_stop(serial, process, local):
    subprocess.run(["adb", "-s", serial, "shell", f"sleep 0.5; rm -f {SAMPLER}.run"], capture_output=True, timeout=30)
    try:
        process.wait(timeout=15)
    except subprocess.TimeoutExpired:
        process.kill()
    subprocess.run(["adb", "-s", serial, "pull", f"{SAMPLER}.txt", str(local)], capture_output=True, timeout=60)
    subprocess.run(["adb", "-s", serial, "shell", f"rm -f {SAMPLER}.txt"], capture_output=True, timeout=30)
    return Path(local).read_text() if Path(local).exists() else ""


def measure(serial, out_dir, name, region, inputs, count, **timing):
    """Sampler on, presses, sampler off, join. Writes latency-NAME.json (with every row) and sf-latency-NAME.txt; returns the
    summary without rows, in run.py's shape."""
    out_dir = Path(out_dir)
    sampler = sampler_start(serial)
    time.sleep(1.0)
    rows, error = press(serial, inputs, region_list(region), count, **timing)
    text = sampler_stop(serial, sampler, out_dir / f"sf-latency-{name}.txt")
    summary = summarise(rows, parse_sf_rows(text))
    summary.update(ok=error is None and bool(summary["answered"]), error=error, inputs=inputs, region=region,
                   layer=next((line[6:] for line in text.splitlines() if line.startswith("layer ")), None))
    (out_dir / f"latency-{name}.json").write_text(json.dumps(summary, indent=1))
    return {key: value for key, value in summary.items() if key != "rows"}


def main():
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--serial", required=True)
    parser.add_argument("--out", required=True)
    parser.add_argument("--name", default="direct")
    parser.add_argument("--region", required=True, help="X,Y,WIDTH,HEIGHT as fractions of the game picture")
    parser.add_argument("--input", action="append", required=True, help="pad:down, pad:up, ... used in turn; each should undo the one before")
    parser.add_argument("--count", type=int, default=50)
    parser.add_argument("--gap", type=int, default=400)
    parser.add_argument("--hold", type=int, default=60)
    parser.add_argument("--watch", type=int, default=1600)
    args = parser.parse_args()
    Path(args.out).mkdir(parents=True, exist_ok=True)
    result = measure(args.serial, args.out, args.name, args.region, args.input, args.count, gap_ms=args.gap, hold_ms=args.hold, watch_ms=args.watch)
    print(json.dumps(result, indent=1))
    return 0 if result["ok"] else 1


if __name__ == "__main__":
    sys.exit(main())
