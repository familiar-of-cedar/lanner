#!/usr/bin/env python3
"""Summarises which methods the .NET JIT compiled, from a DOTNET_JitDisasmSummary file (DOTNET_JitStdOutFile).

The runtime appends one line per compiled method, in order, with its tier. A marks file (written by the
wrapper's census watcher, or by `jit_census.py watch`) holds "<unix seconds> <summary file bytes>" samples, so
a time (a fight's start) maps to a position in the summary and the methods compiled after it can be listed.

  summary FILE [--own PREFIX,...] [--after-bytes N | --after-time T --marks FILE] [--until-time T]
          [--list OUT] [--json]
  watch   FILE MARKS [--every 0.1] [--pid PID]     sample the file's size until PID exits
  compare LABEL=FILE ...                           one table row per file

Kinds: own = a method of the game's assemblies (by namespace prefix); generic-over-own = a framework generic
whose instantiation names an own type; stub = a runtime-generated IL stub (P/Invoke, delegate, reverse
P/Invoke); dynamic = other dynamic methods (expression trees, Reflection.Emit, Harmony); framework = the rest.
A first compile is any tier but Tier1/OSR; a rejit is a Tier1 or OSR compile of a method that already ran."""
import argparse
import json
import os
import re
import sys
import time

LINE = re.compile(r"^\s*(\d+): JIT compiled (.*) \[([^\]]*?), IL size=(\d+), code size=(\d+)[^\]]*\]\s*$")
DEFAULT_OWN = ("MegaCrit.", "Godot.", "GodotPlugins.", "Steamworks.", "HarmonyLib.", "MonoMod.", "Sentry.",
               "SmartFormat.", "Cysharp.", "<")


def parse(path, start=0, end=None):
    """[(method, tier, il bytes, code bytes)] for the lines between two byte offsets."""
    out = []
    with open(path, "rb") as f:
        f.seek(start)
        data = f.read() if end is None else f.read(max(0, end - start))
    for raw in data.decode("utf-8", errors="replace").splitlines():
        m = LINE.match(raw)
        if m:
            out.append((m.group(2), m.group(3), int(m.group(4)), int(m.group(5))))
    return out


def kind(method, own):
    if "IL_STUB" in method:
        return "stub"
    if method.startswith("(dynamicClass)") or method.startswith("DynamicClass"):
        return "dynamic"
    head = method.split("[", 1)[0]
    if head.startswith(own):
        return "own"
    if any(("[" + p) in method or ("," + p) in method for p in own if p != "<"):
        return "generic-over-own"
    return "framework"


def is_rejit(tier):
    return tier.startswith("Tier1") or "OSR" in tier or tier.startswith("Instrumented Tier1")


def summarise(rows, own):
    kinds = ("own", "generic-over-own", "framework", "stub", "dynamic")
    result = {"total": len(rows), "first": 0, "rejit": 0, "il_bytes": 0, "code_bytes": 0,
              "first_by_kind": dict.fromkeys(kinds, 0), "rejit_by_kind": dict.fromkeys(kinds, 0), "tiers": {}}
    for method, tier, il, code in rows:
        k = kind(method, own)
        rejit = is_rejit(tier)
        result["rejit" if rejit else "first"] += 1
        result["rejit_by_kind" if rejit else "first_by_kind"][k] += 1
        result["il_bytes"] += il
        result["code_bytes"] += code
        result["tiers"][tier] = result["tiers"].get(tier, 0) + 1
    return result


def offset_at(marks, when):
    """The summary file's size at the last sample not after `when` (0 before the first sample)."""
    best = 0
    with open(marks) as f:
        for line in f:
            parts = line.split()
            if len(parts) >= 2 and float(parts[0]) <= when:
                best = int(parts[1])
    return best


def text(label, s):
    f, r = s["first_by_kind"], s["rejit_by_kind"]
    return ("%s: jitted=%d first=%d (own %d, generic-over-own %d, framework %d, stub %d, dynamic %d) "
            "rejit=%d (own %d, generic-over-own %d, framework %d) il_bytes=%d code_bytes=%d" % (
                label, s["total"], s["first"], f["own"], f["generic-over-own"], f["framework"], f["stub"],
                f["dynamic"], s["rejit"], r["own"], r["generic-over-own"], r["framework"], s["il_bytes"],
                s["code_bytes"]))


def watch(path, marks, every, pid):
    with open(marks, "a", buffering=1) as out:
        last = -1
        while True:
            try:
                size = os.path.getsize(path)
            except OSError:
                size = 0
            if size != last:
                out.write("%.3f %d\n" % (time.time(), size))
                last = size
            if pid and not os.path.exists("/proc/%d" % pid):
                return 0
            time.sleep(every)


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    sub = parser.add_subparsers(dest="action", required=True)
    s = sub.add_parser("summary")
    s.add_argument("file")
    s.add_argument("--own", default=",".join(DEFAULT_OWN))
    s.add_argument("--after-bytes", type=int)
    s.add_argument("--after-time", type=float)
    s.add_argument("--until-time", type=float)
    s.add_argument("--marks")
    s.add_argument("--list", help="write the methods (tier<TAB>kind<TAB>method) here; keep it off any repository")
    s.add_argument("--json", action="store_true")
    s.add_argument("--label", default="jit-census")
    w = sub.add_parser("watch")
    w.add_argument("file")
    w.add_argument("marks")
    w.add_argument("--every", type=float, default=0.1)
    w.add_argument("--pid", type=int)
    c = sub.add_parser("compare")
    c.add_argument("runs", nargs="+", metavar="LABEL=FILE")
    c.add_argument("--own", default=",".join(DEFAULT_OWN))
    args = parser.parse_args(argv)
    if args.action == "watch":
        return watch(args.file, args.marks, args.every, args.pid)
    own = tuple(p for p in args.own.split(",") if p)
    if args.action == "compare":
        print("| run | jitted | first: own | generic over own | framework | stubs | dynamic | rejits | JIT'd IL bytes |")
        print("|---|---|---|---|---|---|---|---|---|")
        for item in args.runs:
            label, path = item.split("=", 1)
            r = summarise(parse(path), own)
            f = r["first_by_kind"]
            print("| %s | %d | %d | %d | %d | %d | %d | %d | %d |" % (
                label, r["total"], f["own"], f["generic-over-own"], f["framework"], f["stub"], f["dynamic"],
                r["rejit"], r["il_bytes"]))
        return 0
    start, end = args.after_bytes or 0, None
    if args.after_time is not None or args.until_time is not None:
        if not args.marks:
            parser.error("--after-time and --until-time need --marks")
        start = offset_at(args.marks, args.after_time) if args.after_time is not None else start
        end = offset_at(args.marks, args.until_time) if args.until_time is not None else None
    rows = parse(args.file, start, end)
    result = summarise(rows, own)
    if args.list:
        with open(args.list, "w") as f:
            for method, tier, il, code in rows:
                f.write("%s\t%s\t%s\n" % (tier, kind(method, own), method))
    print(json.dumps(result, indent=1, sort_keys=True) if args.json else text(args.label, result))
    return 0


if __name__ == "__main__":
    sys.exit(main())
