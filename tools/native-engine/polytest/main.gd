extends Node2D
# What a fight redraws every frame, made only from this repo: several Spine stand-in skeletons (each flushes one
# triangle array per texture page and blend run), a Line2D whose points move, a node that draws coloured
# polygons, an anti-aliased polyline and a circle in _draw, and static panels that keep their polygons for the
# whole run. POLYTEST_SKIP (a list of spine, line, canvas, poly) leaves parts out. POLYTEST_MESH=1 adds a Polygon2D
# whose points move: Godot 4.5 draws it as a mesh surface it clears and adds every frame, which makes six buffers
# per frame that the polygon pool does not cover. Time is a fixed step per frame, so frame POLYTEST_CAPTURE_FRAME is the same picture in every
# engine arm (the scene redraws the same picture after it, so the saved frame does not depend on when the
# render thread gets to it); it is saved as raw RGBA8 (width, height as u32, then pixels) for batchtest/compare.py. The scene
# keeps drawing for BATCHTEST_SECONDS so the Vulkan call counter reports steady frames.

const STEP := 1.0 / 60.0
const SETTLE_FRAMES := 8 # the scene stands still from the capture frame on, so a render thread that is a frame behind saves the same picture
var sprites: Array = []
var poly: Polygon2D
var line: Line2D
var canvas: Node2D
var frames := 0
var capture_frame := 30

func tex(a: Color, b: Color) -> ImageTexture:
	var img = Image.create(16, 16, false, Image.FORMAT_RGBA8)
	for y in 16:
		for x in 16:
			img.set_pixel(x, y, a if ((x / 4) + (y / 4)) % 2 == 0 else b)
	return ImageTexture.create_from_image(img)

func rig_sprite_scene() -> PackedScene:
	var dir = OS.get_environment("POLYTEST_RIG")
	if dir == "":
		dir = ProjectSettings.globalize_path("res://rig")
	var f = FileAccess.open("user://polytest_rig.spskel", FileAccess.WRITE)
	f.store_buffer(FileAccess.get_file_as_bytes(dir + "/rig.skel"))
	f.close()
	f = FileAccess.open("user://polytest_rig.spatlas", FileAccess.WRITE)
	f.store_string(JSON.stringify({"atlas_data": FileAccess.get_file_as_string(dir + "/rig.atlas"),
		"normal_texture_prefix": "n", "source_path": "res://rig/rig.atlas", "specular_texture_prefix": "s"}))
	f.close()
	f = FileAccess.open("user://polytest.tscn", FileAccess.WRITE)
	f.store_string("""[gd_scene load_steps=4 format=3]

[ext_resource type="SpineSkeletonFileResource" path="user://polytest_rig.spskel" id="1_s"]
[ext_resource type="SpineAtlasResource" path="user://polytest_rig.spatlas" id="2_a"]

[sub_resource type="SpineSkeletonDataResource" id="Data_1"]
atlas_res = ExtResource("2_a")
skeleton_file_res = ExtResource("1_s")
default_mix = 0.0

[node name="Body" type="SpineSprite"]
skeleton_data_res = SubResource("Data_1")
update_mode = 2
""")
	f.close()
	return ResourceLoader.load("user://polytest.tscn")

func _ready() -> void:
	RenderingServer.set_default_clear_color(Color(0.1, 0.1, 0.12))
	capture_frame = int(OS.get_environment("POLYTEST_CAPTURE_FRAME")) if OS.get_environment("POLYTEST_CAPTURE_FRAME") != "" else 30
	var packed = rig_sprite_scene()
	for i in 6:
		var sp = packed.instantiate()
		sp.position = Vector2(60 + i * 100, 140)
		sp.scale = Vector2(0.9 + 0.1 * (i % 3), 0.9 + 0.1 * (i % 3))
		sp.modulate = Color(1, 1 - 0.1 * i, 1, 1)
		add_child(sp)
		var state = sp.get_animation_state()
		state.set_animation("wave", true, 0)
		sp.update_skeleton(0.13 * i)
		sprites.append(sp)
	var tex_b = tex(Color(0.2, 0.5, 0.9), Color(0.1, 0.2, 0.6))
	poly = Polygon2D.new()
	poly.texture = tex_b
	poly.position = Vector2(40, 260)
	if OS.get_environment("POLYTEST_MESH") == "1":
		add_child(poly)
	line = Line2D.new()
	line.width = 6
	line.antialiased = true
	var g = Gradient.new()
	g.set_color(0, Color(0.2, 0.9, 0.9))
	g.set_color(1, Color(0.9, 0.9, 0.2, 0.6))
	line.gradient = g
	line.joint_mode = Line2D.LINE_JOINT_ROUND
	add_child(line)
	canvas = Node2D.new()
	canvas.draw.connect(_paint)
	add_child(canvas)
	var rounded = StyleBoxFlat.new()
	rounded.bg_color = Color(0.7, 0.3, 0.6, 0.85)
	rounded.set_corner_radius_all(5)
	rounded.border_color = Color(0.95, 0.95, 0.9)
	rounded.set_border_width_all(1)
	for i in 6:
		var p = Panel.new()
		p.position = Vector2(8 + i * 52, 424)
		p.size = Vector2(46, 22)
		p.add_theme_stylebox_override("panel", rounded)
		add_child(p)

func _process(_delta: float) -> void:
	frames += 1
	var t = mini(frames, capture_frame) * STEP
	var step = STEP if frames <= capture_frame else 0.0
	var skip = OS.get_environment("POLYTEST_SKIP")
	if not "spine" in skip:
		for sp in sprites:
			sp.update_skeleton(step)
	var pts = PackedVector2Array()
	var uvs = PackedVector2Array()
	var cols = PackedColorArray()
	for k in 9:
		var a = k * TAU / 9.0
		var r = 60.0 + 14.0 * sin(t * 3.0 + k)
		pts.append(Vector2(cos(a), sin(a)) * r)
		uvs.append(Vector2(8, 8) + Vector2(cos(a), sin(a)) * 8)
		cols.append(Color(1, 0.5 + 0.5 * sin(t + k), 0.5, 1))
	if not "poly" in skip:
		poly.polygon = pts
		poly.uv = uvs
		poly.vertex_colors = cols
	var lp = PackedVector2Array()
	for k in 12:
		lp.append(Vector2(240 + k * 30, 300 + 30.0 * sin(t * 4.0 + k * 0.7)))
	if not "line" in skip:
		line.points = lp
	if not "canvas" in skip:
		canvas.queue_redraw()
	if frames == capture_frame + SETTLE_FRAMES:
		_capture()

func _paint() -> void:
	var t = mini(frames, capture_frame) * STEP
	for k in 8:
		var c = Vector2(60 + k * 70, 380)
		var s = 14.0 + 6.0 * sin(t * 2.0 + k)
		canvas.draw_colored_polygon(PackedVector2Array([c + Vector2(-s, s), c + Vector2(0, -s), c + Vector2(s, s)]), Color(0.9, 0.7 - 0.05 * k, 0.2, 0.9))
	canvas.draw_polyline(PackedVector2Array([Vector2(20, 460), Vector2(160, 450 + 8 * sin(t * 3.0)), Vector2(320, 468), Vector2(480, 452), Vector2(620, 462)]), Color(0.8, 1, 0.8), 3.0, true)
	canvas.draw_circle(Vector2(560, 380), 24.0 + 4.0 * sin(t * 5.0), Color(0.4, 0.8, 1, 0.8))

func _capture() -> void:
	await RenderingServer.frame_post_draw
	var draws = RenderingServer.get_rendering_info(RenderingServer.RENDERING_INFO_TOTAL_DRAW_CALLS_IN_FRAME)
	var img = get_viewport().get_texture().get_image()
	img.convert(Image.FORMAT_RGBA8)
	var run_name = OS.get_environment("BATCHTEST_NAME")
	var f = FileAccess.open(OS.get_environment("BATCHTEST_OUT") + "/" + run_name + ".raw", FileAccess.WRITE)
	f.store_32(img.get_width())
	f.store_32(img.get_height())
	f.store_buffer(img.get_data())
	f.close()
	print("BATCHTEST ", run_name, " draws ", draws, " size ", img.get_width(), "x", img.get_height(), " renderer ", RenderingServer.get_current_rendering_method())
	var hold = OS.get_environment("BATCHTEST_SECONDS").to_float()
	if hold > 0:
		await get_tree().create_timer(hold).timeout
	get_tree().quit(0)
