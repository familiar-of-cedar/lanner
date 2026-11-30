#!/usr/bin/env python3
"""Lanner Direct: keep the engine's shader cache and Vulkan pipeline cache out of the game's user folder.

    direct_render_cache_dir.py GODOT_SRC

    DROIDDECK_DIRECT_RENDER_CACHE_DIR=<folder>   shader_cache/ and vulkan/pipelines.*.cache are kept here instead of
                                                 in user://

Stock, both live in user://, which Direct shares with the container engine on purpose (the saves). The two
engines differ in patches and in what the Vulkan device reports (the container's goes through the bridge), and
every Direct start changed files in the save tree the lab compares byte for byte. Unset or empty changes nothing.
Fails unless each anchor is found exactly once.
"""
import os
import sys

MARK = "// Lanner Direct (direct_render_cache_dir.py)"

EDITS = {
    "servers/rendering/renderer_rd/renderer_compositor_rd.cpp": [
        ("""		String shader_cache_user_dir = Engine::get_singleton()->get_shader_cache_path();
""", """		String shader_cache_user_dir = Engine::get_singleton()->get_shader_cache_path();
		if (!OS::get_singleton()->get_environment("DROIDDECK_DIRECT_RENDER_CACHE_DIR").is_empty()) {
			""" + MARK + """
			shader_cache_user_dir = OS::get_singleton()->get_environment("DROIDDECK_DIRECT_RENDER_CACHE_DIR");
			DirAccess::make_dir_recursive_absolute(shader_cache_user_dir);
			OS::get_singleton()->print("direct: shader cache in %s\\n", shader_cache_user_dir.utf8().get_data());
		}
"""),
    ],
    "servers/rendering/rendering_device.cpp": [
        ("""		pipeline_cache_file_path = vformat("user://vulkan/pipelines.%s.%s",
""", """		""" + MARK + """
		const String direct_cache_dir = OS::get_singleton()->get_environment("DROIDDECK_DIRECT_RENDER_CACHE_DIR");
		pipeline_cache_file_path = vformat(direct_cache_dir.is_empty() ? String("user://vulkan/pipelines.%s.%s") : direct_cache_dir.path_join("vulkan/pipelines.%s.%s"),
"""),
    ],
}


def main():
    if len(sys.argv) != 2:
        raise SystemExit(__doc__)
    for rel, edits in EDITS.items():
        path = os.path.join(sys.argv[1], rel)
        with open(path, encoding="utf-8") as f:
            s = f.read()
        if MARK in s:
            raise SystemExit("direct_render_cache_dir: already applied to " + rel)
        for old, new in edits:
            if s.count(old) != 1:
                raise SystemExit("direct_render_cache_dir: %s: expected exactly one of %r, found %d" % (rel, old[:70], s.count(old)))
            s = s.replace(old, new)
        with open(path, "w", encoding="utf-8") as f:
            f.write(s)
    print("direct_render_cache_dir: patched", sys.argv[1])


if __name__ == "__main__":
    main()
