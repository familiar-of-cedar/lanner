#!/usr/bin/env python3
"""Lanner Direct: let Godot's Android library merge into an app that already has a FileProvider.

    android_lib_manifest.py GODOT_SRC

Godot's library manifest declares `androidx.core.content.FileProvider` under `${applicationId}.fileprovider`
(the editor and "share file" use it). Lanner declares the same provider class for its log sharing, and the
manifest merger refuses two entries of one class with different authorities. A game hosted by Lanner never
shares files through Godot, so the library's entry is dropped. Fails unless it is found exactly once.
"""
import os
import re
import sys

MARK = "<!-- Lanner Direct (android_lib_manifest.py): FileProvider entry removed; the host app has its own -->"


def main():
    if len(sys.argv) != 2:
        raise SystemExit(__doc__)
    path = os.path.join(sys.argv[1], "platform", "android", "java", "lib", "AndroidManifest.xml")
    with open(path, encoding="utf-8") as f:
        s = f.read()
    if MARK in s:
        raise SystemExit("android_lib_manifest: already applied")
    out, n = re.subn(r"[ \t]*<provider\b.*?</provider>\n", "        " + MARK + "\n", s, flags=re.S)
    if n != 1 or "androidx.core.content.FileProvider" in out:
        raise SystemExit("android_lib_manifest: expected one FileProvider entry, found %d" % n)
    with open(path, "w", encoding="utf-8") as f:
        f.write(out)
    print("android_lib_manifest: patched", path)


if __name__ == "__main__":
    main()
