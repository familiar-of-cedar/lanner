#!/usr/bin/env python3
"""Reads what polypool.sh left in DIR and prints buffers created per steady frame and the pixel checks.

    polypool_report.py DIR

Per arm: the last steady vkcount window's buffers created and destroyed per frame, draws and allocations. Checks:
stock-a equals stock-b, pool equals stock-a, poolpoly equals poly (byte for byte), pool creates at most a quarter of
stock's buffers per frame, and the pooled arms log that they pooled polygons. Exits 1 on a failed check.
"""
import re
import sys

ARMS = ("stock-a", "stock-b", "pool", "poly", "poolpoly")
WINDOW = re.compile(r"droiddeck-vkcount: window .*?per frame: .*? ([\d.]+) draws .*?allocations (\d+), buffers ([\d.]+) created ([\d.]+) destroyed")


def raw(d, name):
    with open("%s/%s.raw" % (d, name), "rb") as f:
        return f.read()


def counts(d, name):
    with open("%s/%s.log" % (d, name), errors="replace") as f:
        found = WINDOW.findall(f.read())
    if len(found) < 2:
        raise SystemExit("%s: fewer than two vkcount windows in %s.log" % (name, name))
    draws, allocations, created, destroyed = found[-1]
    return {"draws": float(draws), "allocations": int(allocations), "created": float(created), "destroyed": float(destroyed)}


def main(argv):
    (d,) = argv
    failed = []
    stats = {n: counts(d, n) for n in ARMS}
    for n in ARMS:
        s = stats[n]
        print("%-9s %5.1f buffers created, %5.1f destroyed, %5.1f draws per frame (last window; %d allocations in it)" %
              (n, s["created"], s["destroyed"], s["draws"], s["allocations"]))
    for a, b in (("stock-a", "stock-b"), ("pool", "stock-a"), ("poolpoly", "poly")):
        same = raw(d, a) == raw(d, b)
        print("%-9s %s %-9s: %s" % (a, "==", b, "identical" if same else "DIFFERENT"))
        if not same:
            failed.append("%s differs from %s" % (a, b))
    for a, b in (("pool", "stock-a"), ("poolpoly", "poly")):
        if stats[a]["created"] > stats[b]["created"] / 4:
            failed.append("%s creates %.1f buffers per frame, not under a quarter of %s's %.1f" % (a, stats[a]["created"], b, stats[b]["created"]))
    for n in ("pool", "poolpoly"):
        with open("%s/%s.log" % (d, n), errors="replace") as f:
            text = f.read()
        if "canvas polygon pool on" not in text:
            failed.append("%s: no pool log line" % n)
        m = re.findall(r"polygon pool on: ([\d.]+) pooled and ([\d.]+) stock polygons per frame, (\d+) chunks", text)
        print("%-9s census: %s" % (n, "%s pooled and %s stock polygons per frame, %s chunks" % m[-1] if m else "none"))
    if failed:
        print("FAILED: " + "; ".join(failed))
        return 1
    print("OK")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
