#!/usr/bin/env python3
"""Lanner Direct: mount more resource packs over the game's own, from the environment.

    direct_overlay_packs.py GODOT_SRC

    DROIDDECK_DIRECT_OVERLAY_PACKS=<pack>[:<pack>...]   each is added after the main pack with "replace files", so a
                                                         file in it is read instead of the main pack's file of the
                                                         same res:// path; later packs win over earlier ones

This is how the locally built ASTC textures get in (tools/direct/tex/): the overlay holds only the .ctex files
that were re-encoded, under their own res:// paths, and the game's pack is never written to. A pack that cannot
be opened is logged and skipped: the game then runs on its own textures. Fails unless the anchor is found once.
"""
import os
import sys

MARK = "// Lanner Direct (direct_overlay_packs.py)"

OLD = """		bool ok = _load_resource_pack(p_main_pack, false, 0, true);
		ERR_FAIL_COND_V_MSG(!ok, ERR_CANT_OPEN, vformat("Cannot open resource pack '%s'.", p_main_pack));
"""
NEW = OLD + """		{
			""" + MARK + """
			const Vector<String> direct_overlays = OS::get_singleton()->get_environment("DROIDDECK_DIRECT_OVERLAY_PACKS").split(":", false);
			for (const String &direct_overlay : direct_overlays) {
				if (_load_resource_pack(direct_overlay, true, 0, false)) {
					OS::get_singleton()->print("direct: overlay pack %s mounted over the main pack\\n", direct_overlay.utf8().get_data());
				} else {
					OS::get_singleton()->print("direct: overlay pack %s could not be opened; skipped\\n", direct_overlay.utf8().get_data());
				}
			}
		}
"""


def main():
    if len(sys.argv) != 2:
        raise SystemExit(__doc__)
    path = os.path.join(sys.argv[1], "core", "config", "project_settings.cpp")
    with open(path, encoding="utf-8") as f:
        s = f.read()
    if MARK in s:
        raise SystemExit("direct_overlay_packs: already applied")
    if s.count(OLD) != 1:
        raise SystemExit("direct_overlay_packs: expected the main pack load exactly once, found %d" % s.count(OLD))
    s = s.replace(OLD, NEW)
    with open(path, "w", encoding="utf-8") as f:
        f.write(s)
    print("direct_overlay_packs: patched", path)


if __name__ == "__main__":
    main()
