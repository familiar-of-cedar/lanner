#!/usr/bin/env python3
"""Lanner Direct (Android): read plain files with plain system calls, and put user:// where the host says.

    android_direct_files.py GODOT_SRC

1. Stock Godot on Android sends every absolute-path file and folder operation through JNI to Java
   (FileAccessFilesystemJAndroid, DirAccessJAndroid), because an ordinary app's files may sit behind scoped
   storage. The game's 2 GB pack, opened again for each resource it holds, would take that road for every open,
   seek and read. In Direct the pack and assemblies are the app's own files (same uid, in its private folder),
   so with DROIDDECK_DIRECT=1 absolute paths use FileAccessUnix and DirAccessUnix, as on desktop Linux.

2. Stock user:// on Android is the app's files folder; the project's custom user folder name is ignored.
   DROIDDECK_DIRECT_USER_DIR=<dir> puts user:// there instead, so Direct can use the same save and settings
   folder as the container engine (<rootfs>/root/.local/share/SlayTheSpire2). DROIDDECK_DIRECT_CACHE_DIR does the
   same for the cache folder.

Unset changes nothing. Fails unless each anchor is found exactly once.
"""
import os
import sys

MARK = "// Lanner Direct (android_direct_files.py)"


def sub(src, old, new, what):
    if src.count(old) != 1:
        raise SystemExit("android_direct_files: expected %s exactly once, found %d" % (what, src.count(old)))
    return src.replace(old, new)


FILE_OLD = """	FileAccess::make_default<FileAccessFilesystemJAndroid>(FileAccess::ACCESS_FILESYSTEM);

#ifdef TOOLS_ENABLED"""
FILE_NEW = """	""" + MARK + """
	const bool droiddeck_direct = getenv("DROIDDECK_DIRECT") && String(getenv("DROIDDECK_DIRECT")) == "1";
	if (droiddeck_direct) {
		FileAccess::make_default<FileAccessUnix>(FileAccess::ACCESS_FILESYSTEM);
	} else {
		FileAccess::make_default<FileAccessFilesystemJAndroid>(FileAccess::ACCESS_FILESYSTEM);
	}

#ifdef TOOLS_ENABLED"""

DIR_OLD = """	DirAccess::make_default<DirAccessJAndroid>(DirAccess::ACCESS_FILESYSTEM);

	NetSocketAndroid::make_default();"""
DIR_NEW = """	if (droiddeck_direct) {
		DirAccess::make_default<DirAccessUnix>(DirAccess::ACCESS_FILESYSTEM);
	} else {
		DirAccess::make_default<DirAccessJAndroid>(DirAccess::ACCESS_FILESYSTEM);
	}

	NetSocketAndroid::make_default();"""

USER_OLD = """	String data_dir = godot_io_java->get_user_data_dir(p_user_dir);
	if (!data_dir.is_empty()) {"""
USER_NEW = """	""" + MARK + """
	if (getenv("DROIDDECK_DIRECT_USER_DIR") && *getenv("DROIDDECK_DIRECT_USER_DIR")) {
		data_dir_cache = String::utf8(getenv("DROIDDECK_DIRECT_USER_DIR"));
		return data_dir_cache;
	}
	String data_dir = godot_io_java->get_user_data_dir(p_user_dir);
	if (!data_dir.is_empty()) {"""

CACHE_OLD = """	String cache_dir = godot_io_java->get_cache_dir();
	if (!cache_dir.is_empty()) {"""
CACHE_NEW = """	""" + MARK + """
	if (getenv("DROIDDECK_DIRECT_CACHE_DIR") && *getenv("DROIDDECK_DIRECT_CACHE_DIR")) {
		cache_dir_cache = String::utf8(getenv("DROIDDECK_DIRECT_CACHE_DIR"));
		return cache_dir_cache;
	}
	String cache_dir = godot_io_java->get_cache_dir();
	if (!cache_dir.is_empty()) {"""


def main():
    if len(sys.argv) != 2:
        raise SystemExit(__doc__)
    path = os.path.join(sys.argv[1], "platform", "android", "os_android.cpp")
    with open(path, encoding="utf-8") as f:
        s = f.read()
    if MARK in s:
        raise SystemExit("android_direct_files: already applied")
    s = sub(s, FILE_OLD, FILE_NEW, "the filesystem FileAccess default")
    s = sub(s, DIR_OLD, DIR_NEW, "the filesystem DirAccess default")
    s = sub(s, USER_OLD, USER_NEW, "get_user_data_dir")
    s = sub(s, CACHE_OLD, CACHE_NEW, "get_cache_path")
    if "#include <stdlib.h>" not in s:
        s = s.replace("#include <dlfcn.h>\n", "#include <dlfcn.h>\n#include <stdlib.h>\n", 1)
    with open(path, "w", encoding="utf-8") as f:
        f.write(s)
    print("android_direct_files: patched", path)


if __name__ == "__main__":
    main()
