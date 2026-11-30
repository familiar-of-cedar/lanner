#!/usr/bin/env python3
"""client_layout.sh's judge: the slots Valve's real library calls through, and the SteamClient versions its init creates,
against the SDK headers and the version the proxy creates for the game (docs/direct/steam-4.md, item 1).

  client_layout_check.py SLOTS.txt CREATED.txt LIBRARY_SDK_DIR PROXY.cpp LIBRARY_NAME
"""
import os
import re
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from ifaces_check import client_slots  # noqa: E402


def main():
    slots_file, created_file, sdk, proxy_src, libname = sys.argv[1:6]
    header = os.path.join(sdk, "steam", "isteamclient.h")
    hslots = client_slots(header)
    hver = re.search(r'#define STEAMCLIENT_INTERFACE_VERSION\s+"(\w+)"', open(header).read()).group(1)
    fails = 0
    rows = []
    for line in open(slots_file):
        name, val = line.split()
        method = name
        want = hslots.get(method)
        if val == "absent":
            rows.append((name, "absent", want, "ok" if want is None else "FAIL the header has it at slot %d but the library exports no such function" % want))
            fails += 0 if want is None else 1
            continue
        got = int(val)
        ok = want == got
        rows.append((name, got, want, "ok" if ok else "FAIL"))
        fails += 0 if ok else 1
    print("flat function              library calls slot  header (%s) slot" % hver)
    for r in rows:
        print("%-26s %-18s  %-4s %s" % (r[0], r[1], r[2] if r[2] is not None else "-", r[3]))
    created = [l.strip() for l in open(created_file) if l.strip()]
    print("SteamAPI_Init asked the Steam client for, in order:", ", ".join(created))
    if hver not in created:
        print("FAIL the library's init never creates %s, the version of its own headers" % hver)
        fails += 1
    elif created[0] != hver:
        print("note %s: the library's own SteamClient() is a %s object (its first CreateInterface), not the %s its flat functions "
              "are laid out for: the proxy must not hand it to the game" % (libname, created[0], hver))
    src = open(proxy_src).read()
    m = re.search(r'#ifndef LANNER_LIB_CLIENT_VERSION\s+#define LANNER_LIB_CLIENT_VERSION\s+"(\w+)"', src)
    if not m or m.group(1) != hver:
        print("FAIL the proxy's default client version is %s, the library's headers say %s" % (m.group(1) if m else "missing", hver))
        fails += 1
    if fails:
        print("FAIL client layout: %d disagreement(s)" % fails)
        return 1
    print("ok   client layout: every flat GetISteam* of %s calls the slot its header (%s) says, init creates %s, and the proxy creates %s for the game"
          % (libname, hver, hver, hver))
    return 0


if __name__ == "__main__":
    sys.exit(main())
