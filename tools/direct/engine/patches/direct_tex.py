#!/usr/bin/env python3
"""Lanner Direct: switches for textures the GPU cannot sample (a desktop pack's BC textures on a Mali).

    direct_tex.py GODOT_SRC

Stock, such a texture is decoded and expanded to RGBA8 at load: four times the memory of BC3/BC7, with a warning
(and a C# stack capture) per texture. The real fix is the ASTC overlay pack (direct_overlay_packs.py); these are
the test and stopgap switches around it. All unset = stock behaviour.

    DROIDDECK_DIRECT_FORCE_NO_BC=1         test only: the device reports no BC format, so a desktop GPU takes the
                                           phone's path
    DROIDDECK_DIRECT_TEX_HALF_ABOVE=<px>   stopgap without any cache: a BC texture the device cannot sample whose
                                           longer side is at least <px> is decoded at half size (a quarter of the
                                           RGBA8 bytes, i.e. what BC took); its logical size is unchanged
    DROIDDECK_DIRECT_TEX_WARN=0            no warning per converted texture (the timeline counts them)
    DROIDDECK_DIRECT_TEX_QUEUE=1           diagnosis: textures created off the main thread are queued for the
                                           render thread instead of being uploaded from the loader thread
Fails unless each anchor is found exactly once. Applied after direct_diag.py.
"""
import os
import sys

MARK = "// Lanner Direct (direct_tex.py)"

EDITS = {
    "servers/rendering/rendering_device.cpp": [
        ("""	ERR_FAIL_INDEX_V(p_format, DATA_FORMAT_MAX, false);

	bool cpu_readable = (p_usage & RDD::TEXTURE_USAGE_CPU_READ_BIT);
""", """	ERR_FAIL_INDEX_V(p_format, DATA_FORMAT_MAX, false);
	{
		""" + MARK + """
		static const bool direct_no_bc = OS::get_singleton()->get_environment("DROIDDECK_DIRECT_FORCE_NO_BC") == "1";
		if (direct_no_bc && p_format >= DATA_FORMAT_BC1_RGB_UNORM_BLOCK && p_format <= DATA_FORMAT_BC7_SRGB_BLOCK) {
			return false;
		}
	}

	bool cpu_readable = (p_usage & RDD::TEXTURE_USAGE_CPU_READ_BIT);
"""),
    ],
    "servers/rendering/renderer_rd/storage_rd/texture_storage.cpp": [
        ("""	if ((is_print_verbose_enabled() || !is_rgb_format) && original_format != image->get_format()) {
""", """	static const bool direct_tex_warn = OS::get_singleton()->get_environment("DROIDDECK_DIRECT_TEX_WARN") != "0"; """ + MARK + """
	if (direct_tex_warn && (is_print_verbose_enabled() || !is_rgb_format) && original_format != image->get_format()) {
"""),
    ],
    "servers/rendering/renderer_rd/renderer_compositor_rd.h": [
        ("""	_ALWAYS_INLINE_ bool can_create_resources_async() const { return true; }
""", """	bool can_create_resources_async() const {
		""" + MARK + """
		static const bool direct_queue = OS::get_singleton()->get_environment("DROIDDECK_DIRECT_TEX_QUEUE") == "1";
		return !direct_queue;
	}
"""),
    ],
    "scene/resources/compressed_texture.cpp": [
        ("""	Error err = _load_data(p_path, lw, lh, image, request_3d, request_normal, request_roughness, mipmap_limit);
	if (err) {
		return err;
	}

	if (texture.is_valid()) {
		RID new_texture = RS::get_singleton()->texture_2d_create(image);
""", """	Error err = _load_data(p_path, lw, lh, image, request_3d, request_normal, request_roughness, mipmap_limit);
	if (err) {
		return err;
	}
	{
		""" + MARK + """
		static const int direct_half_above = OS::get_singleton()->get_environment("DROIDDECK_DIRECT_TEX_HALF_ABOVE").to_int();
		const Image::Format direct_format = image->get_format();
		if (direct_half_above > 0 && direct_format >= Image::FORMAT_DXT1 && direct_format <= Image::FORMAT_BPTC_RGBFU &&
				MAX(image->get_width(), image->get_height()) >= direct_half_above && RD::get_singleton()) {
			static const bool direct_s3tc = RD::get_singleton()->texture_is_format_supported_for_usage(RD::DATA_FORMAT_BC3_UNORM_BLOCK, RD::TEXTURE_USAGE_SAMPLING_BIT | RD::TEXTURE_USAGE_CAN_UPDATE_BIT);
			static const bool direct_bptc = RD::get_singleton()->texture_is_format_supported_for_usage(RD::DATA_FORMAT_BC7_UNORM_BLOCK, RD::TEXTURE_USAGE_SAMPLING_BIT | RD::TEXTURE_USAGE_CAN_UPDATE_BIT);
			if (!(direct_format >= Image::FORMAT_BPTC_RGBA ? direct_bptc : direct_s3tc) && image->decompress() == OK) {
				image->shrink_x2();
			}
		}
	}

	if (texture.is_valid()) {
		RID new_texture = RS::get_singleton()->texture_2d_create(image);
"""),
        ('#include "compressed_texture.h"\n', '#include "compressed_texture.h"\n\n#include "servers/rendering/rendering_device.h" ' + MARK + '\n#include "core/os/os.h"\n'),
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
            raise SystemExit("direct_tex: already applied to " + rel)
        for old, new in edits:
            if s.count(old) != 1:
                raise SystemExit("direct_tex: %s: expected exactly one of %r, found %d" % (rel, old[:70], s.count(old)))
            s = s.replace(old, new)
        with open(path, "w", encoding="utf-8") as f:
            f.write(s)
    print("direct_tex: patched", sys.argv[1])


if __name__ == "__main__":
    main()
