#!/usr/bin/env python3
"""Reads the iteration log a desktop engine run wrote (DROIDDECK_DIRECT_FRAMELOG) and checks the frame rate it ran at.

    check_framelog_run.py FOLDER EXPECT_MS TOLERANCE_MS     median iteration interval must be EXPECT_MS +- TOLERANCE_MS
    check_framelog_run.py FOLDER --faster-than MS           median iteration interval must be below MS (the limiter is not holding it)

The first 240 iterations (the bench's warm-up, and the engine's start) are left out.
"""
import statistics
import sys


def intervals(folder):
    rows = []
    for line in open(folder.rstrip("/") + "/iterations.csv"):
        if line.startswith("#") or line.startswith("begin_us"):
            continue
        parts = line.strip().split(",")
        if len(parts) == 5:
            rows.append(int(parts[3]) / 1000.0)
    return rows[240:]


def main():
    folder = sys.argv[1]
    v = intervals(folder)
    if len(v) < 200:
        raise SystemExit("only %d iterations logged in %s" % (len(v), folder))
    med = statistics.median(v)
    print("iterations %d, median interval %.2f ms, p95 %.2f ms" % (len(v), med, sorted(v)[int(len(v) * 0.95)]))
    if sys.argv[2] == "--faster-than":
        limit = float(sys.argv[3])
        if not med < limit:
            raise SystemExit("median %.2f ms is not below %.2f ms" % (med, limit))
    else:
        expect, tol = float(sys.argv[2]), float(sys.argv[3])
        if abs(med - expect) > tol:
            raise SystemExit("median %.2f ms is not %.1f +- %.1f ms" % (med, expect, tol))
    print("ok")


if __name__ == "__main__":
    main()
