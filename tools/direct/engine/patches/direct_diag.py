#!/usr/bin/env python3
"""Lanner Direct: start-up timeline and stall watchdog (tools/direct/engine/src/direct_diag.{h,cpp}).

    direct_diag.py GODOT_SRC

Copies the two files into core/ and adds the calls: timeline marks through start-up, a frame tick at the end of
Main::iteration, and counters around the CPU conversion of textures the GPU cannot sample, texture uploads,
pipeline and shader creation and outermost resource loads. All of it is off unless DROIDDECK_DIRECT_TIMELINE or
DROIDDECK_DIRECT_STALL_DUMP is set (direct_diag.h lists the switches). Fails unless each anchor is found exactly once.
"""
import os
import shutil
import sys

MARK = "// Lanner Direct (direct_diag.py)"
INCLUDE = '#include "core/direct_diag.h" ' + MARK + "\n"

EDITS = {
    "main/main.cpp": [
        ('#include "main.h"\n', '#include "main.h"\n\n' + INCLUDE + """#include "core/os/os.h"

static void direct_diag_sink(const char *p_line) {
	OS::get_singleton()->print("%s\\n", p_line);
}
"""),
        ("""Error Main::setup(const char *execpath, int argc, char *argv[], bool p_second_phase) {
	Thread::make_main_thread();
	set_current_thread_safe_for_nodes(true);

	OS::get_singleton()->initialize();
""", """Error Main::setup(const char *execpath, int argc, char *argv[], bool p_second_phase) {
	Thread::make_main_thread();
	set_current_thread_safe_for_nodes(true);

	OS::get_singleton()->initialize();
	direct_diag::start_from_env(direct_diag_sink); """ + MARK + "\n"),
        ("""	OS::get_singleton()->benchmark_begin_measure("Startup", "Main::Setup2");
""", """	OS::get_singleton()->benchmark_begin_measure("Startup", "Main::Setup2");
	direct_diag::mark("setup done: pack mounted, settings read; display and rendering next"); """ + MARK + "\n"),
        ("""		rendering_server->init();
""", """		rendering_server->init();
		direct_diag::mark("rendering server ready"); """ + MARK + "\n"),
        ("""	ScriptServer::init_languages();
""", """	direct_diag::mark("scene types registered; script languages next"); """ + MARK + """
	ScriptServer::init_languages();
	direct_diag::mark("script languages ready");
"""),
        ("""	OS::get_singleton()->benchmark_begin_measure("Startup", "Main::Start");
""", """	OS::get_singleton()->benchmark_begin_measure("Startup", "Main::Start");
	direct_diag::mark("Main::start"); """ + MARK + "\n"),
        ("""				Ref<PackedScene> scenedata = ResourceLoader::load(local_game_path);
""", """				direct_diag::mark("autoloads done; loading the main scene"); """ + MARK + """
				Ref<PackedScene> scenedata = ResourceLoader::load(local_game_path);
				direct_diag::mark("main scene loaded");
"""),
        ("""	iterating--;

	if (movie_writer) {""", """	iterating--;
	direct_diag::frame(); """ + MARK + """

	if (movie_writer) {"""),
    ],
    "servers/rendering/renderer_rd/storage_rd/texture_storage.cpp": [
        ('#include "texture_storage.h"\n', '#include "texture_storage.h"\n\n' + INCLUDE),
        ("""Ref<Image> TextureStorage::_validate_texture_format(const Ref<Image> &p_image, TextureToRDFormat &r_format) {
	Image::Format original_format = p_image->get_format();
""", """Ref<Image> TextureStorage::_validate_texture_format(const Ref<Image> &p_image, TextureToRDFormat &r_format) {
	Image::Format original_format = p_image->get_format();
	direct_diag::Scope direct_convert(direct_diag::TEX_CONVERT, Image::is_format_compressed(original_format)); """ + MARK + "\n"),
        ("""	return image;
}

void TextureStorage::_texture_format_from_rd(""", """	if (direct_convert.on) {
		if (original_format != image->get_format()) {
			direct_convert.bytes = uint64_t(image->get_data_size());
		} else {
			direct_convert.on = false;
			direct_diag::cancel(direct_diag::TEX_CONVERT);
		}
	}
	return image;
}

void TextureStorage::_texture_format_from_rd("""),
    ],
    "servers/rendering/rendering_device.cpp": [
        ('#include "rendering_device.h"\n', '#include "rendering_device.h"\n\n' + INCLUDE),
        ("""Error RenderingDevice::_texture_initialize(RID p_texture, uint32_t p_layer, const Vector<uint8_t> &p_data, RDD::TextureLayout p_dst_layout, bool p_immediate_flush) {
""", """Error RenderingDevice::_texture_initialize(RID p_texture, uint32_t p_layer, const Vector<uint8_t> &p_data, RDD::TextureLayout p_dst_layout, bool p_immediate_flush) {
	direct_diag::Scope direct_upload(direct_diag::TEX_UPLOAD); """ + MARK + """
	direct_upload.bytes = uint64_t(p_data.size());
"""),
        ("""	// Needs a shader.
	Shader *shader = shader_owner.get_or_null(p_shader);
	ERR_FAIL_NULL_V(shader, RID());
	ERR_FAIL_COND_V_MSG(shader->is_compute, RID(), "Compute shaders can't be used in render pipelines");
""", """	direct_diag::Scope direct_pipeline(direct_diag::PIPELINE); """ + MARK + """
	// Needs a shader.
	Shader *shader = shader_owner.get_or_null(p_shader);
	ERR_FAIL_NULL_V(shader, RID());
	ERR_FAIL_COND_V_MSG(shader->is_compute, RID(), "Compute shaders can't be used in render pipelines");
"""),
        ("""RID RenderingDevice::shader_create_from_bytecode_with_samplers(const Vector<uint8_t> &p_shader_binary, RID p_placeholder, const Vector<PipelineImmutableSampler> &p_immutable_samplers) {
	_THREAD_SAFE_METHOD_
""", """RID RenderingDevice::shader_create_from_bytecode_with_samplers(const Vector<uint8_t> &p_shader_binary, RID p_placeholder, const Vector<PipelineImmutableSampler> &p_immutable_samplers) {
	direct_diag::Scope direct_shader(direct_diag::SHADER); """ + MARK + """
	_THREAD_SAFE_METHOD_
"""),
    ],
    "core/io/resource_loader.cpp": [
        ('#include "resource_loader.h"\n', '#include "resource_loader.h"\n\n' + INCLUDE),
        ("""	const String &original_path = p_original_path.is_empty() ? p_path : p_original_path;
	load_nesting++;
""", """	const String &original_path = p_original_path.is_empty() ? p_path : p_original_path;
	direct_diag::Scope direct_load(Thread::is_main_thread() ? direct_diag::LOAD_MAIN : direct_diag::LOAD_OTHER, load_nesting == 0); """ + MARK + """
	load_nesting++;
"""),
    ],
}


def main():
    if len(sys.argv) != 2:
        raise SystemExit(__doc__)
    g = sys.argv[1]
    here = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "src")
    for name in ("direct_diag.h", "direct_diag.cpp"):
        shutil.copyfile(os.path.join(here, name), os.path.join(g, "core", name))
    for rel, edits in EDITS.items():
        path = os.path.join(g, rel)
        with open(path, encoding="utf-8") as f:
            s = f.read()
        if MARK in s:
            raise SystemExit("direct_diag: already applied to " + rel)
        for old, new in edits:
            if s.count(old) != 1:
                raise SystemExit("direct_diag: %s: expected exactly one of %r, found %d" % (rel, old[:70], s.count(old)))
            s = s.replace(old, new)
        with open(path, "w", encoding="utf-8") as f:
            f.write(s)
    print("direct_diag: patched", g)


if __name__ == "__main__":
    main()
