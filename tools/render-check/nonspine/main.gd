extends Node2D
# Generated 2D scenes for what our canvas patches touch (polygon batching, texture slots, quad merge, group hoist,
# reordering): polygons with vertex colours and UVs, circles and arcs, anti-aliased polylines, Line2D, Polygon2D,
# overlapping see-through sprites with blend modes, a CanvasGroup, clip_children. No game data. RC_SCENE picks one
# (polys, lines, mixed, groups); RC_OUT is the PNG to write. The scene is drawn for a few frames, then saved.

class Painter extends Node2D:
	var tex: Texture2D
	func _draw() -> void:
		for i in 24:
			var c := Vector2(40 + (i % 8) * 76, 40 + (i / 8) * 90)
			var pts := PackedVector2Array()
			var cols := PackedColorArray()
			var n := 3 + (i % 5)
			for k in n:
				var a := TAU * k / n + i * 0.3
				pts.append(c + Vector2(cos(a), sin(a)) * (22 + 6 * (k % 2)))
				cols.append(Color.from_hsv(fmod(i * 0.07 + k * 0.11, 1.0), 0.8, 0.9, 0.55 + 0.4 * (k % 2)))
			draw_polygon(pts, cols)
		draw_circle(Vector2(320, 300), 40, Color(0.9, 0.5, 0.2, 0.7))
		draw_arc(Vector2(320, 300), 55, 0.3, 4.2, 40, Color(0.2, 0.8, 0.9), 4.0, true)
		draw_polyline(PackedVector2Array([Vector2(40, 330), Vector2(120, 400), Vector2(200, 340), Vector2(260, 430)]), Color(1, 1, 0.3), 3.0, true)
		draw_multiline(PackedVector2Array([Vector2(400, 320), Vector2(580, 330), Vector2(420, 400), Vector2(560, 440)]), Color(0.6, 1, 0.6), 2.0)
		draw_colored_polygon(PackedVector2Array([Vector2(440, 250), Vector2(600, 260), Vector2(560, 300), Vector2(500, 280), Vector2(460, 310)]), Color(0.8, 0.3, 0.8, 0.8))
		var uvs := PackedVector2Array([Vector2(0, 0), Vector2(2, 0), Vector2(2, 2), Vector2(0, 2)])
		draw_polygon(PackedVector2Array([Vector2(30, 440), Vector2(110, 440), Vector2(110, 475), Vector2(30, 475)]), PackedColorArray([Color.WHITE, Color.WHITE, Color(1, 0.5, 0.5), Color(0.5, 0.5, 1)]), uvs, tex)
		draw_rect(Rect2(130, 440, 60, 30), Color(0.3, 0.9, 0.4, 0.6), true)
		draw_rect(Rect2(130, 440, 60, 30), Color.WHITE, false, 2.0)

func tex(a: Color, b: Color) -> ImageTexture:
	var img := Image.create(16, 16, false, Image.FORMAT_RGBA8)
	for y in 16:
		for x in 16:
			img.set_pixel(x, y, a if ((x / 4) + (y / 4)) % 2 == 0 else b)
	return ImageTexture.create_from_image(img)

func scene_polys() -> void:
	var p := Painter.new()
	p.tex = tex(Color(0.9, 0.3, 0.2), Color(0.2, 0.3, 0.9))
	add_child(p)
	for i in 10:
		var pg := Polygon2D.new()
		pg.polygon = PackedVector2Array([Vector2(0, 0), Vector2(50, 10), Vector2(40, 50), Vector2(5, 40)])
		pg.vertex_colors = PackedColorArray([Color.RED, Color.GREEN, Color.BLUE, Color.YELLOW])
		pg.position = Vector2(20 + i * 60, 200)
		pg.rotation = i * 0.2
		add_child(pg)

func scene_lines() -> void:
	for i in 6:
		var l := Line2D.new()
		l.points = PackedVector2Array([Vector2(20, 40 + i * 70), Vector2(120, 10 + i * 70), Vector2(220, 70 + i * 70), Vector2(320, 30 + i * 70), Vector2(420, 60 + i * 70)])
		l.width = 6 + i * 3
		l.default_color = Color.from_hsv(i / 6.0, 0.8, 0.9)
		l.joint_mode = i % 3
		l.begin_cap_mode = i % 3
		l.end_cap_mode = (i + 1) % 3
		var g := Gradient.new()
		g.set_color(0, Color(1, 1, 1, 1))
		g.set_color(1, Color(1, 1, 1, 0.3))
		l.gradient = g
		if i % 2 == 0:
			l.texture = tex(Color.WHITE, Color(0.6, 0.6, 0.6))
			l.texture_mode = Line2D.LINE_TEXTURE_TILE
		add_child(l)
	var t := Line2D.new()
	t.points = PackedVector2Array([Vector2(500, 20), Vector2(600, 120), Vector2(520, 220), Vector2(610, 300)])
	t.width = 14
	t.antialiased = true
	t.closed = false
	add_child(t)

func scene_mixed() -> void:
	var ta := tex(Color(0.9, 0.3, 0.2, 0.8), Color(0.6, 0.1, 0.1, 0.8))
	var tb := tex(Color(0.2, 0.5, 0.9, 0.8), Color(0.1, 0.2, 0.6, 0.8))
	for i in 40:
		var s := Sprite2D.new()
		s.texture = ta if i % 2 == 0 else tb
		s.centered = false
		s.position = Vector2(10 + (i % 10) * 14, 20 + (i % 4) * 9 + (i / 10) * 60)
		s.scale = Vector2(3, 3)
		if i % 7 == 3:
			var m := CanvasItemMaterial.new()
			m.blend_mode = CanvasItemMaterial.BLEND_MODE_ADD
			s.material = m
		if i % 9 == 4:
			var m2 := CanvasItemMaterial.new()
			m2.blend_mode = CanvasItemMaterial.BLEND_MODE_MUL
			s.material = m2
		s.modulate = Color(1, 1, 1, 0.6 + 0.4 * (i % 2))
		add_child(s)
	var box := StyleBoxTexture.new()
	box.texture = tex(Color(0.8, 0.8, 0.7), Color(0.5, 0.5, 0.45))
	box.texture_margin_left = 4; box.texture_margin_right = 4; box.texture_margin_top = 4; box.texture_margin_bottom = 4
	for i in 12:
		var panel := Panel.new()
		panel.position = Vector2(300 + (i % 3) * 110, 20 + (i / 3) * 60)
		panel.size = Vector2(100, 50)
		panel.add_theme_stylebox_override("panel", box)
		add_child(panel)
		var lab := Label.new()
		lab.text = "item %d" % i
		lab.position = panel.position + Vector2(8, 10)
		add_child(lab)
	for i in 8:
		var r := ColorRect.new()
		r.color = Color(0.9, 0.8, 0.2, 0.7)
		r.position = Vector2(20 + i * 30, 300)
		r.size = Vector2(26, 10 + i * 6)
		add_child(r)

func scene_groups() -> void:
	var g := CanvasGroup.new()
	g.position = Vector2(60, 60)
	add_child(g)
	for i in 6:
		var s := Sprite2D.new()
		s.texture = tex(Color(0.9, 0.9, 0.2, 0.7), Color(0.2, 0.9, 0.9, 0.7))
		s.position = Vector2(i * 20, i * 14)
		s.scale = Vector2(4, 4)
		g.add_child(s)
	g.modulate = Color(1, 1, 1, 0.6)
	var clip := Control.new()
	clip.position = Vector2(300, 60)
	clip.size = Vector2(160, 120)
	clip.clip_children = CanvasItem.CLIP_CHILDREN_ONLY
	var bg := ColorRect.new()
	bg.color = Color.WHITE
	bg.size = Vector2(160, 120)
	bg.clip_children = CanvasItem.CLIP_CHILDREN_ONLY
	add_child(bg)
	bg.position = Vector2(300, 60)
	for i in 5:
		var s2 := Sprite2D.new()
		s2.texture = tex(Color(0.9, 0.3, 0.3), Color(0.3, 0.3, 0.9))
		s2.position = Vector2(20 + i * 40, 30 + i * 12)
		s2.scale = Vector2(5, 5)
		bg.add_child(s2)

func _ready() -> void:
	RenderingServer.set_default_clear_color(Color(0.1, 0.1, 0.12))
	var which := OS.get_environment("RC_SCENE")
	match which:
		"polys": scene_polys()
		"lines": scene_lines()
		"groups": scene_groups()
		_: scene_mixed()
	for i in 4:
		await get_tree().process_frame
	await RenderingServer.frame_post_draw
	get_viewport().get_texture().get_image().save_png(OS.get_environment("RC_OUT"))
	var f := FileAccess.open(OS.get_environment("RC_OUT") + ".done", FileAccess.WRITE)
	f.store_line("ok")
	f.close()
	get_tree().quit()
