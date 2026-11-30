#!/usr/bin/env python3
"""Lanner Direct (Android): FileAccess.get_modified_time returns the file's modification time, not the later of
modification and inode change time.

    android_direct_mtime.py GODOT_SRC

Godot 4.5.1, drivers/unix/file_access_unix.cpp, `FileAccessUnix::_get_modified_time`, has an Android-only block (the
workaround for godotengine/godot GH-101007): after taking st_mtime it raises the result to st_ctime when the
modification time is older. On Android user:// is FileAccessUnix, and Direct (android_direct_files.py) also sends
absolute paths there, so the game's `FileAccess.GetModifiedTime` saw the inode change time of every save file. The
ctime moves whenever anything rewrites, copies, restores, chmods or touches the file, and cannot be set back. Slay the
Spire 2 compares that time with Steam's remote-storage time to decide whether to copy a cloud file over the local one
("Cloud vs local time" in its log), so on Direct every start copied every cloud file (lab 6, issue #14), and
the game's own timestamp fix-up (File.SetLastWriteTimeUtc after each copy) could never make them equal.

The patch keeps the stock behaviour behind a switch and defaults to the true modification time:

    DROIDDECK_DIRECT_CTIME_FLOOR=1   the stock Android behaviour (max(mtime, ctime)); for diagnosis only

Fails unless the anchor is found exactly once.
"""
import os
import sys

MARK = "// Lanner Direct (android_direct_mtime.py)"

OLD = """		uint64_t created_time = st.st_ctime;
		if (modified_time < created_time) {
			modified_time = created_time;
		}
"""
NEW = """		""" + MARK + """: the true modification time unless the stock workaround is asked for.
		const char *droiddeck_ctime_floor = getenv("DROIDDECK_DIRECT_CTIME_FLOOR");
		uint64_t created_time = st.st_ctime;
		if (droiddeck_ctime_floor && droiddeck_ctime_floor[0] == '1' && modified_time < created_time) {
			modified_time = created_time;
		}
"""


def main():
    if len(sys.argv) != 2:
        raise SystemExit(__doc__)
    path = os.path.join(sys.argv[1], "drivers", "unix", "file_access_unix.cpp")
    with open(path, encoding="utf-8") as f:
        s = f.read()
    if MARK in s:
        raise SystemExit("android_direct_mtime: already applied")
    if s.count(OLD) != 1:
        raise SystemExit("android_direct_mtime: expected the ctime workaround exactly once, found %d" % s.count(OLD))
    s = s.replace(OLD, NEW)
    if "#include <stdlib.h>" not in s:
        anchor = "#include <unistd.h>\n"
        if s.count(anchor) != 1:
            raise SystemExit("android_direct_mtime: no <unistd.h> include to put <stdlib.h> after")
        s = s.replace(anchor, anchor + "#include <stdlib.h>\n", 1)
    with open(path, "w", encoding="utf-8") as f:
        f.write(s)
    print("android_direct_mtime: patched", path)


if __name__ == "__main__":
    main()
