#!/usr/bin/env python3
"""Cap-sweep table with the pacing target taken as the longer of the cap's interval and one display tick (a cap above the panel's refresh cannot show faster), from the arm folders of one or more --mode sweep runs (recomputes judder from each arm's frames.csv).

    tools/bench/sweep_report.py ~/projects/droiddeck/output/bench/lab4-sweep-1 ~/projects/droiddeck/output/bench/lab4-sweep-2
"""
import glob
import json
import re
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import benchlib


DISPLAY_HZ = 60.0  # the session's output refresh (droiddeckctl state: refreshHz 60.0): a frame cannot be shown sooner than one tick after the last


def arm_rows(arm: Path) -> tuple[int, list[dict]] | None:
    try:
        summary = json.loads((arm / "summary.json").read_text())
    except (OSError, ValueError):
        return None
    cap = summary.get("fps_cap")
    logs = glob.glob(str(arm / "logs*" / "**" / "frames.csv"), recursive=True)
    if not cap or not logs:
        return None
    frames = benchlib.parse_frames(Path(logs[0]).read_text(errors="replace"))
    fights = []
    for rep in summary["reps"]:
        if rep["warmup"]:
            continue
        windows = benchlib.animation_windows(rep["steps"])
        picked, span = benchlib.select_frames(frames, windows)
        stats = benchlib.frame_stats(picked, span, max(1000.0 / cap, 1000.0 / DISPLAY_HZ))
        fight = dict(rep)
        fight["frames"] = dict(rep["frames"], animation=stats)
        fights.append(fight)
    return cap, fights


def main() -> int:
    per_cap: dict[int, list[list[dict]]] = {}
    for top in sys.argv[1:]:
        for arm in sorted(Path(top).glob("r*-c*")):
            found = arm_rows(arm)
            if found:
                per_cap.setdefault(found[0], []).append(found[1])
    rows = {}
    for cap, groups in sorted(per_cap.items()):
        flat = [fight for group in groups for fight in group]
        row = benchlib.sweep_row(flat)
        uneven = [fight["frames"]["animation"].get("uneven_pct") for fight in flat if fight["frames"]["animation"].get("uneven_pct") is not None]
        row["uneven_pct"] = round(sum(uneven) / len(uneven), 1) if uneven else None
        row["arms"] = len(groups)
        row["temp_end_c"] = round(sum(f["thermal_end"]["battery_c"] for f in flat) / len(flat), 1)
        rows[cap] = row
    print(f"{'cap':>4} {'arms':>4} {'fights':>6} {'fps':>6} {'over1.5x%':>9} {'p99/tgt':>8} {'uneven%':>8} {'p99ms':>6} {'>50/min':>8} {'press p50':>9} {'W':>6} {'end C':>6}")
    for cap, row in rows.items():
        print(f"{cap:>4} {row['arms']:>4} {row['fights']:>6} {row['anim_fps']:>6} {row['over_1p5x_pct']:>9} {row['p99_over_target']:>8} {row['uneven_pct']:>8} "
              f"{row['anim_p99_ms']:>6} {row['over50_per_min']:>8} {row['press_p50_ms']:>9} {row['watts']:>6} {row['temp_end_c']:>6}")
    print("\nper-arm (cap: over 1.5x %, press p50, W):")
    for cap, groups in sorted(per_cap.items()):
        print(cap, [(round(benchlib.sweep_row(g)["over_1p5x_pct"], 2), benchlib.sweep_row(g)["press_p50_ms"], benchlib.sweep_row(g)["watts"]) for g in groups])
    print("\nliteral rule:", benchlib.choose_profiles(rows))
    print("rule with clean = within 1 point of the best cap's over-1.5x and uneven under 10 %:", benchlib.choose_profiles(
        {cap: row for cap, row in rows.items() if (row["uneven_pct"] or 0) < 10}, clean_pct=min(r["over_1p5x_pct"] for r in rows.values()) + 1.0))
    return 0


if __name__ == "__main__":
    sys.exit(main())
