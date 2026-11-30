#!/usr/bin/env python3
"""Lanner Direct, mono-init: compare two fingerprints written by the harness's `fingerprint:` step.

    compare_fingerprints.py REFERENCE OTHER [--allow-order NAME ...]

A fingerprint is a list of sections ("## property X" / "## field X"), each a sequence of lines. Prints one line per
section that differs and says how (same elements in another order, or different elements). Exit 0 when every section
is identical except those named with --allow-order, which may hold the same elements in a different order.
"""
import sys


def load(path):
    sections, current = {}, None
    with open(path, encoding="utf-8") as f:
        for line in f:
            line = line.rstrip("\n")
            if line.startswith("## "):
                current = line[3:]
                sections[current] = []
            elif current is not None:
                sections[current].append(line)
    return sections


def main():
    args = sys.argv[1:]
    allow = set()
    while "--allow-order" in args:
        i = args.index("--allow-order")
        allow.add(args[i + 1])
        del args[i:i + 2]
    if len(args) != 2:
        raise SystemExit(__doc__)
    a, b = load(args[0]), load(args[1])
    bad = 0
    for name in sorted(set(a) | set(b)):
        x, y = a.get(name), b.get(name)
        if x == y:
            continue
        if x is None or y is None:
            print("ONLY IN ONE: %s" % name)
            bad += 1
        elif sorted(x) == sorted(y):
            moved = sum(1 for p, q in zip(x, y) if p != q)
            ok = name.split(" ", 1)[-1] in allow
            print("%s: %s: same %d elements, different order (%d positions differ)" % ("allowed" if ok else "ORDER", name, len(x), moved))
            bad += 0 if ok else 1
        else:
            print("CONTENT: %s: %d vs %d elements, %d only in the first, %d only in the second"
                  % (name, len(x), len(y), len(set(x) - set(y)), len(set(y) - set(x))))
            bad += 1
    same = sum(1 for n in a if a.get(n) == b.get(n))
    print("compare: %d sections, %d identical, %d not acceptable" % (len(set(a) | set(b)), same, bad))
    return 1 if bad else 0


if __name__ == "__main__":
    sys.exit(main())
