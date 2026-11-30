#!/usr/bin/env python3
"""Names for the engine frames of a Direct stall dump (direct_diag.cpp writes module+offset; the library is stripped).

    symbolize_stall.py STALL_TXT GODOT_SYMS [MODULE]

STALL_TXT: `<files>/direct/logs/stall.txt` from the phone, or the `DirectStall` lines of a logcat. GODOT_SYMS: the
`godot.syms` of the same engine build (in the CI artifact direct-engine-android-arm64; its first line is the build
id). MODULE: the engine's file name in the dump (default libgodot_android.so; the desktop build's is `godot`).
Prints the dump with ` = function+0xoffset` added to engine frames and to frames the dump itself named, then a
summary: one line per thread with its innermost named frames.
"""
import bisect
import re
import sys


def load_syms(path):
    addrs, names = [], []
    with open(path, encoding="utf-8", errors="replace") as f:
        for line in f:
            if line.startswith("#"):
                continue
            parts = line.rstrip("\n").split(" ", 3)
            if len(parts) == 4 and len(parts[2]) == 1:
                addr, name = parts[0], parts[3]
            elif len(parts) >= 3 and len(parts[1]) == 1:
                addr, name = parts[0], " ".join(parts[2:])
            else:
                continue
            try:
                addrs.append(int(addr, 16))
            except ValueError:
                continue
            names.append(name)
    order = sorted(range(len(addrs)), key=addrs.__getitem__)
    return [addrs[i] for i in order], [names[i] for i in order]


def main():
    if len(sys.argv) < 3:
        raise SystemExit(__doc__)
    module = sys.argv[3] if len(sys.argv) > 3 else "libgodot_android.so"
    addrs, names = load_syms(sys.argv[2])
    text = open(sys.argv[1], encoding="utf-8", errors="replace").read().splitlines()
    exported = {}
    for line in text:
        m = re.search(r"stall: name (\S+)\+0x([0-9a-f]+) = (.+)$", line)
        if m:
            exported[(m.group(1), int(m.group(2), 16))] = m.group(3)
    frame = re.compile(r"stall:\s+(\d+) #(\d+) (\S+)\+0x([0-9a-f]+)\s*$")
    thread = re.compile(r"stall: thread (\d+) \"(.*)\" state (\S)")
    summary, current = [], None
    for line in text:
        m = frame.search(line)
        if m:
            mod, off = m.group(3), int(m.group(4), 16)
            name = None
            if mod == module and addrs:
                i = bisect.bisect_right(addrs, off) - 1
                if i >= 0:
                    name = "%s+0x%x" % (names[i], off - addrs[i])
            name = name or exported.get((mod, off))
            if name:
                line += " = " + name
                if current is not None and len(current[1]) < 6:
                    current[1].append(name.split("(")[0].split("+0x")[0])
        else:
            m = thread.search(line)
            if m:
                current = ["%s \"%s\" %s" % (m.group(1), m.group(2), m.group(3)), []]
                summary.append(current)
            elif "stall: no frame" in line or "end of stacks" in line:
                if "no frame" in line:
                    summary.append([line.split("stall: ", 1)[1], None])
                current = None
        print(line)
    print("\n== threads, innermost named frames first ==")
    for head, frames in summary:
        print(head if frames is None else "  %-34s %s" % (head, " < ".join(frames) if frames else "(no named frame)"))


if __name__ == "__main__":
    main()
