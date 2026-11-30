#!/usr/bin/env python3
"""Summarises a Mono AOT log (MONO_LOG_LEVEL=debug MONO_LOG_MASK=aot) per phase: images loaded/rejected, methods found in
AOT images, methods NOT FOUND (they go to the JIT or the interpreter). A phase starts at a line holding a marker
(default 'PROBE-PHASE <name>'; for the game use --marker, a string the game writes to the same stdout/logcat when the
fight starts), or, for a logcat captured with `adb logcat -v epoch`, a time window: --from/--to are unix seconds
(the bench's fight phase start and end) and the phases are before/window/after. Classifies the not-found names: generic instantiations (contain '<' or '`'), wrappers
('(wrapper'), delegates ('Invoke'), others.   Usage: mono_census.py LOG [--marker REGEX | --from T --to T] [--list N]"""
import argparse
import collections
import re
import sys


def kind(name):
    if "(wrapper" in name:
        return "wrapper"
    if "<" in name or "`" in name or "[" in name:
        return "generic"
    if name.endswith(":Invoke ()") or ":Invoke (" in name:
        return "delegate-invoke"
    return "plain"


def main():
    p = argparse.ArgumentParser()
    p.add_argument("log")
    p.add_argument("--marker", default=r"PROBE-PHASE (\S+)")
    p.add_argument("--from", dest="t0", type=float)
    p.add_argument("--to", dest="t1", type=float)
    p.add_argument("--list", type=int, default=0, help="print up to N not-found names per phase")
    a = p.parse_args()
    marker = re.compile(a.marker)
    phase = "startup"
    found = collections.Counter()
    nf = collections.defaultdict(list)
    images = collections.Counter()
    order = ["startup"]
    epoch = re.compile(r"^\s*(\d{9,10}\.\d+)\s")
    if a.t0 is not None:
        order = ["before", "window", "after"]
    for line in open(a.log, errors="replace"):
        if a.t0 is not None:
            m = epoch.match(line)
            if m:
                t = float(m.group(1))
                phase = "before" if t < a.t0 else "window" if a.t1 is None or t <= a.t1 else "after"
        m = None if a.t0 is not None else marker.search(line)
        if m and "AOT" not in line:
            phase = m.group(1) if m.groups() else m.group(0)
            order.append(phase)
            continue
        if "AOT: FOUND method" in line:
            found[phase] += 1
        elif "AOT NOT FOUND:" in line or "AOT: NOT FOUND:" in line:
            nf[phase].append(line.split("NOT FOUND:", 1)[1].strip().rstrip("."))
        elif "AOT: image" in line and "found" in line:
            images["rejected" if "not found" in line else "loaded"] += 0 if "not found" in line else 1
        elif "is unusable" in line:
            images["unusable"] += 1
    print("images loaded %d, unusable/rejected %d" % (images["loaded"], images["unusable"]))
    print("%-22s %8s %8s   %s" % ("phase", "in-AOT", "to-JIT", "not-found by kind"))
    for ph in order:
        k = collections.Counter(kind(n) for n in nf[ph])
        print("%-22s %8d %8d   %s" % (ph, found[ph], len(nf[ph]), dict(k)))
        for n in nf[ph][:a.list]:
            print("      " + n[:160])


if __name__ == "__main__":
    sys.exit(main())
