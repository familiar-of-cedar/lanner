#!/usr/bin/env python3
"""A synthetic Godot project with BC textures, for the Direct texture tests (no game assets).

    make_project.py OUT_DIR [--textures N] [--pack]

Writes OUT_DIR/project/ (project.godot, main.gd, main.tscn, tex/NNNN.ctex) and, with --pack, OUT_DIR/main.pck
holding the same files. The textures are GST2 .ctex files as the editor writes them for a desktop export: BC3
(DXT5) and BC7 (BPTC) blocks of a smooth gradient with a per-texture tint, so a decode can be compared.
"""
import argparse
import hashlib
import os
import struct
import sys

sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), ".."))
import direct_texpack as tp  # noqa: E402

FMT_DXT5 = 19
FMT_BPTC_RGBA = 22


def bc3_block(r, g, b, a):
    """One flat-colour BC3 block: alpha endpoints equal, colour endpoints equal (RGB565)."""
    c = ((r >> 3) << 11) | ((g >> 2) << 5) | (b >> 3)
    return struct.pack("<BB6s", a, a, b"\0" * 6) + struct.pack("<HHI", c, c, 0)


def bc7_block(r, g, b, a):
    """One flat-colour BC7 block, mode 5 (RGB 7 bits + alpha 8 bits, no rotation, all indices 0)."""
    bits = 0
    at = 0

    def put(value, width):
        nonlocal bits, at
        bits |= (value & ((1 << width) - 1)) << at
        at += width

    put(1 << 5, 6)  # mode 5
    put(0, 2)       # rotation
    for ch in (r, g, b):
        put(ch >> 1, 7)
        put(ch >> 1, 7)
    put(a, 8)
    put(a, 8)
    return bits.to_bytes(16, "little")


def ctex(width, height, fmt, tint):
    block = bc3_block if fmt == FMT_DXT5 else bc7_block
    rows = []
    for by in range(height // 4):
        row = []
        for bx in range(width // 4):
            row.append(block((bx * 255 // max(1, width // 4 - 1)) ^ tint[0], (by * 255 // max(1, height // 4 - 1)) ^ tint[1], tint[2], 255 - (bx + by) % 64))
        rows.append(b"".join(row))
    data = b"".join(rows)
    head = b"GST2" + struct.pack("<IIIIi3I", 1, width, height, 0, 0, 0, 0, 0)
    return head + struct.pack("<IHHII", 0, width, height, 0, fmt) + data


MAIN_GD = '''extends Node
# Loads every texture the way a game with a preloader does: a threaded batch while the main thread loads some of
# the same files itself, then frees them and starts over. Prints one line per cycle and "textest: done".

var paths: PackedStringArray = []
var cycle := 0
var cycles := 3
var held: Array = []
var pending: PackedStringArray = []
var sprites: Array = []
var first_texture: Texture2D
var block_ms := 0

func _ready() -> void:
	for a in OS.get_cmdline_user_args():
		if a.begins_with("--cycles="):
			cycles = int(a.get_slice("=", 1))
		if a.begins_with("--block="):
			block_ms = int(a.get_slice("=", 1))
	var d := DirAccess.open("res://tex")
	for f in d.get_files():
		if f.ends_with(".ctex"):
			paths.append("res://tex/" + f)
	if DirAccess.dir_exists_absolute("res://mat"):
		for f in DirAccess.open("res://mat").get_files():
			if f.ends_with(".tres") or f.ends_with(".tscn"):
				paths.append("res://mat/" + f)
	paths.sort()
	var first := load("res://tex/0000.ctex") as Texture2D
	first_texture = first
	var img := first.get_image()
	print("textest: %d textures; first is %dx%d, gpu format %s, image %dx%d" % [paths.size(), first.get_width(), first.get_height(), img.get_format(), img.get_width(), img.get_height()])
	if img.is_compressed():
		img.decompress()
	img.convert(Image.FORMAT_RGBA8)
	var c := img.get_pixel(img.get_width() / 2, img.get_height() / 2)
	print("textest: centre pixel %d %d %d %d" % [roundi(c.r * 255), roundi(c.g * 255), roundi(c.b * 255), roundi(c.a * 255)])
	print("textest: marker %s" % FileAccess.get_file_as_string("res://marker.txt").strip_edges())
	_start_cycle()

func _start_cycle() -> void:
	for s in sprites:
		s.queue_free()
	sprites.clear()
	held.clear()
	pending = paths.duplicate()
	for p in pending:
		ResourceLoader.load_threaded_request(p, "", false, ResourceLoader.CACHE_MODE_REUSE)
	# The main thread asks for files the workers are busy with, as a scene load does.
	for i in range(0, paths.size(), 3):
		var r := load(paths[i])
		var s := Sprite2D.new()
		if r is Texture2D:
			s.texture = r
		elif r is PackedScene:
			s.queue_free()
			s = r.instantiate()
		else:
			s.texture = first_texture
			s.material = r
		s.position = Vector2(64 + (i * 37) % 1100, 64 + (i * 53) % 600)
		s.scale = Vector2(0.05, 0.05)
		add_child(s)
		sprites.append(s)

func _process(_delta: float) -> void:
	var left: PackedStringArray = []
	for p in pending:
		var st := ResourceLoader.load_threaded_get_status(p)
		if st == ResourceLoader.THREAD_LOAD_LOADED:
			held.append(ResourceLoader.load_threaded_get(p))
		elif st == ResourceLoader.THREAD_LOAD_IN_PROGRESS:
			left.append(p)
		else:
			print("textest: FAILED %s status %d" % [p, st])
	pending = left
	if pending.is_empty():
		cycle += 1
		print("textest: cycle %d complete, %d textures held, video memory %.1f MB" % [cycle, held.size(), Performance.get_monitor(Performance.RENDER_TEXTURE_MEM_USED) / 1048576.0])
		if cycle == 1 and block_ms > 0:
			print("textest: blocking the main thread for %d ms" % block_ms)
			OS.delay_msec(block_ms)
		if cycle >= cycles:
			print("textest: done")
			get_tree().quit()
		else:
			_start_cycle()
'''

PROJECT = '''config_version=5

[application]
config/name="DirectTexTest"
run/main_scene="res://main.tscn"
config/features=PackedStringArray("4.5")

[display]
window/size/viewport_width=1280
window/size/viewport_height=720
'''

SCENE = '''[gd_scene load_steps=2 format=3]

[ext_resource type="Script" path="res://main.gd" id="1"]

[node name="Main" type="Node"]
script = ExtResource("1")
'''


SHADER = '''shader_type canvas_item;
uniform vec4 tint : source_color = vec4(1.0);
uniform sampler2D extra : filter_linear;
uniform float amount = 0.5;
void fragment() {
	COLOR = mix(texture(TEXTURE, UV), texture(extra, UV), amount) * tint;
}
'''

MATERIAL = '''[gd_resource type="ShaderMaterial" load_steps=3 format=3]

[ext_resource type="Shader" path="res://mat/s.gdshader" id="1"]
[ext_resource type="Texture2D" path="res://tex/%04d.ctex" id="2"]

[resource]
shader = ExtResource("1")
shader_parameter/tint = Color(1, 0.5, %.3f, 1)
shader_parameter/extra = ExtResource("2")
shader_parameter/amount = 0.25
'''

MAT_SCENE = '''[gd_scene load_steps=4 format=3]

[ext_resource type="Material" path="res://mat/m%04d.tres" id="1"]
[ext_resource type="Texture2D" path="res://tex/%04d.ctex" id="2"]

[sub_resource type="ParticleProcessMaterial" id="p"]
gravity = Vector3(0, 98, 0)

[node name="N" type="Sprite2D"]
material = ExtResource("1")
texture = ExtResource("2")
scale = Vector2(0.05, 0.05)

[node name="P" type="GPUParticles2D" parent="."]
amount = 4
process_material = SubResource("p")
texture = ExtResource("2")
'''


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("out")
    ap.add_argument("--textures", type=int, default=48)
    ap.add_argument("--size", type=int, default=512)
    ap.add_argument("--pack", action="store_true")
    ap.add_argument("--materials", type=int, default=0, help="also N shader materials and N scenes that use them")
    args = ap.parse_args()
    root = os.path.join(args.out, "project")
    os.makedirs(os.path.join(root, "tex"), exist_ok=True)
    files = {"project.godot": PROJECT.encode(), "main.gd": MAIN_GD.encode(), "main.tscn": SCENE.encode(), "marker.txt": b"main pack\n"}
    for i in range(args.textures):
        size = args.size if i % 4 else args.size * 2
        tint = hashlib.sha256(b"%d" % i).digest()
        files["tex/%04d.ctex" % i] = ctex(size, size // 2 if i % 5 == 0 else size, FMT_BPTC_RGBA if i % 2 else FMT_DXT5, tint)
    if args.materials:
        files["mat/s.gdshader"] = SHADER.encode()
        for i in range(args.materials):
            t = i % args.textures
            files["mat/m%04d.tres" % i] = (MATERIAL % (t, (i * 37 % 255) / 255.0)).encode()
            files["mat/n%04d.tscn" % i] = (MAT_SCENE % (i, t)).encode()
    for name, data in files.items():
        os.makedirs(os.path.dirname(os.path.join(root, name)), exist_ok=True)
        with open(os.path.join(root, name), "wb") as f:
            f.write(data)
    if args.pack:
        tp.write_pack(os.path.join(args.out, "main.pck"), [("res://" + name, data) for name, data in sorted(files.items())])
    print("make_project: %d files in %s" % (len(files), root))


if __name__ == "__main__":
    main()
