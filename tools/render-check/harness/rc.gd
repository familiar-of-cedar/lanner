extends Node2D
# Render-check harness. Runs identically under the reference (stock Godot + the game's libspine_godot) and under
# our engine (native_compat stand-in). Everything is taken from environment variables so run.py can drive it:
#
#   RC_MODE     dump (numbers, default) | render (PNG frames)
#   RC_OUT      dump: output .jsonl path; render: output directory
#   RC_LIST     text file, one skeleton per line: key<TAB>res path of a SpineSkeletonDataResource .tres
#               or key<TAB>dir:<directory holding key.json (or key.skel) and key.atlas>
#   RC_PCK      game pack to mount before loading (optional; empty for synthetic data)
#   RC_ONLY     comma list of keys to run (default all in RC_LIST)
#   RC_PAIRS    1: also sweep every ordered pair of animations (A to the end, then B, state after 10 frames)
#   RC_JOBS     render mode: text file, lines key<TAB>animA<TAB>animB-or-dash<TAB>seconds into the last animation
#   RC_STEP     simulation step in seconds (default 1/60)
#   RC_SLOTB    1 (default): per-slot world bounds by isolating each slot with get_bounds()
const STEP_DEFAULT := 1.0 / 60.0
var mode := "dump"
var step := STEP_DEFAULT
var out_file: FileAccess
var res_cache := {}

func _round(v: float) -> float:
	return snappedf(v, 0.001)

# A skeleton with nothing to bound: the reference reports FLT_MAX / -inf, the stand-in a zero rect. Both mean "empty".
func _rect(q: Rect2) -> Array:
	if not is_finite(q.position.x) or not is_finite(q.size.x) or not is_finite(q.position.y) or not is_finite(q.size.y) \
			or absf(q.position.x) > 1.0e30 or q.size.x < 0.0 or q.size.y < 0.0 or (q.size == Vector2.ZERO and q.position == Vector2.ZERO):
		return []
	return [_round(q.position.x), _round(q.position.y), _round(q.size.x), _round(q.size.y)]

func _ready() -> void:
	mode = OS.get_environment("RC_MODE") if OS.get_environment("RC_MODE") != "" else "dump"
	if OS.get_environment("RC_STEP") != "":
		step = float(OS.get_environment("RC_STEP"))
	if OS.get_environment("RC_PCK") != "":
		ProjectSettings.load_resource_pack(OS.get_environment("RC_PCK"))
	var clear := Color(0.5, 0.5, 0.5)
	if OS.get_environment("RC_CLEAR") != "":
		var c := OS.get_environment("RC_CLEAR").split(",")
		clear = Color(float(c[0]), float(c[1]), float(c[2]))
	RenderingServer.set_default_clear_color(clear)
	if mode == "render":
		await _run_render()
	else:
		await _run_dump()
	get_tree().quit()

func _load_res(path: String, key: String):
	if path.begins_with("dir:"):
		var d := path.substr(4)
		var atlas = ClassDB.instantiate("SpineAtlasResource")
		var e1 = atlas.load_from_atlas_file(d.path_join(key + ".atlas"))
		var skf = ClassDB.instantiate("SpineSkeletonFileResource")
		var sp := d.path_join(key + ".skel")
		if not FileAccess.file_exists(sp):
			sp = d.path_join(key + ".spine-json")
		var e2 = skf.load_from_file(sp)
		var res = ClassDB.instantiate("SpineSkeletonDataResource")
		res.set_atlas_res(atlas)
		res.set_skeleton_file_res(skf)
		return res
	return load(path)

func _list() -> Array:
	var want := {}
	var only: String = OS.get_environment("RC_ONLY")
	if only != "":
		for k in only.split(","):
			want[k] = true
	var out := []
	var text: String = FileAccess.get_file_as_string(OS.get_environment("RC_LIST"))
	for line in text.split("\n"):
		if line.strip_edges() == "":
			continue
		var cols: PackedStringArray = line.split("\t")
		if want.is_empty() or want.has(cols[0]):
			out.append([cols[0], cols[1]])
	return out

# ---- API differences between the reference and the stand-in, hidden here so one script runs on both --------------
func _bone_name(b) -> String:
	var d = b.get_data()
	return d.get_bone_name() if d.has_method("get_bone_name") else d.get_name()

func _slot_name(s) -> String:
	return s.get_data().get_name()

func _att_name(s) -> String:
	if s.has_method("get_attachment_name"):
		return s.get_attachment_name()
	var a = s.get_attachment()
	return a.get_attachment_name() if a else ""

# Remember what a slot shows so it can be put back: the reference holds an object, the stand-in a name.
func _att_handle(s):
	if s.has_method("get_attachment_name"):
		return s.get_attachment_name()
	return s.get_attachment()

func _att_set(s, h) -> void:
	if s.has_method("set_attachment_name"):
		s.set_attachment_name(h if h != null else "")
	else:
		s.set_attachment(h)

func _att_none(h) -> bool:
	return h == null or (h is String and h == "")

func _make_sprite(res) -> Node2D:
	var sp = ClassDB.instantiate("SpineSprite")
	sp.skeleton_data_res = res
	sp.set_update_mode(2)
	add_child(sp)
	return sp

func _state(sp, tag: Dictionary, slotb: bool) -> Dictionary:
	var sk = sp.get_skeleton()
	var bones := []
	var bnames := []
	for b in sk.get_bones():
		bones.append([_round(b.get_a()), _round(b.get_b()), _round(b.get_c()), _round(b.get_d()), _round(b.get_world_x()), _round(b.get_world_y())])
		bnames.append(_bone_name(b))
	var slots := []
	var atts := []
	for s in sk.get_slots():
		var c: Color = s.get_color()
		slots.append([_att_name(s), _round(c.r), _round(c.g), _round(c.b), _round(c.a)])
		atts.append(_att_handle(s))
	var order := []
	for s in sk.get_draw_order():
		order.append(s.get_data().get_index())
	var r: Rect2 = sk.get_bounds()
	var rec := tag.duplicate()
	rec["bones"] = bones
	rec["slots"] = slots
	rec["order"] = order
	rec["bounds"] = _rect(r)
	# The game's own geometry calls, with the sprite placed at a non-trivial transform.
	var gb := []
	for n in bnames:
		var t: Transform2D = sp.get_global_bone_transform(n)
		gb.append([_round(t.origin.x), _round(t.origin.y), _round(t.x.x), _round(t.x.y), _round(t.y.x), _round(t.y.y)])
	rec["gbt"] = gb
	if slotb:
		# Per-slot bounds: hide every attachment, show one slot at a time and ask for the skeleton bounds.
		var slot_nodes: Array = sk.get_slots()
		for s in slot_nodes:
			_att_set(s, null)
		var sb := {}
		for i in slot_nodes.size():
			if _att_none(atts[i]):
				continue
			_att_set(slot_nodes[i], atts[i])
			var q: Rect2 = sk.get_bounds()
			var qr := _rect(q)
			if not qr.is_empty():
				sb[str(i)] = qr
			_att_set(slot_nodes[i], null)
		for i in slot_nodes.size():
			_att_set(slot_nodes[i], atts[i])
		rec["sb"] = sb
	return rec

func _emit(rec: Dictionary) -> void:
	out_file.store_line(JSON.stringify(rec))

func _advance(sp, seconds: float) -> void:
	var n := int(round(seconds / step))
	for i in n:
		sp.update_skeleton(step)

func _run_dump() -> void:
	out_file = FileAccess.open(OS.get_environment("RC_OUT"), FileAccess.WRITE)
	var pairs := OS.get_environment("RC_PAIRS") == "1"
	var slotb := OS.get_environment("RC_SLOTB") != "0"
	for p in _list():
		var key: String = p[0]
		var res = _load_res(p[1], key)
		if res == null or not res.is_skeleton_data_loaded():
			_emit({"k": key, "err": "load failed"})
			continue
		res.set_default_mix(0.0)
		var sp = _make_sprite(res)
		sp.position = Vector2(30, -20)
		sp.scale = Vector2(0.5, 0.5)
		sp.rotation = 0.2
		var sk = sp.get_skeleton()
		var st = sp.get_animation_state()
		sp.update_skeleton(0.0)  # the reference builds its bone and slot lists on the first update
		var anims := []
		for a in res.get_animations():
			anims.append([a.get_name(), a.get_duration()])
		var meta := {"k": key, "meta": 1, "bones": [], "slots": [], "anims": anims, "data_bounds": [res.get_x(), res.get_y(), res.get_width(), res.get_height()]}
		for b in sk.get_bones():
			meta["bones"].append(_bone_name(b))
		for s in sk.get_slots():
			meta["slots"].append(_slot_name(s))
		_emit(meta)
		# Setup pose. (The reference's set_to_setup_pose aborts the process before the first update.)
		sk.set_to_setup_pose()
		sp.update_skeleton(0.0)
		_emit(_state(sp, {"k": key, "sc": "setup"}, slotb))
		for a in anims:
			var dur: float = max(a[1], step)
			sk.set_to_setup_pose()
			st.clear_tracks()
			st.set_animation(a[0], true, 0)
			sp.update_skeleton(0.0)
			var t := 0.0
			var marks := [0.0, 0.25, 0.5, 0.75, 0.999, 1.3]
			for m in marks:
				var target: float = snappedf(m * dur, step)
				if target > t + step * 0.5:
					_advance(sp, target - t)
					t = target
				_emit(_state(sp, {"k": key, "sc": "anim", "a": a[0], "t": _round(t)}, slotb))
		# Multi-track overlays: animations the game plays on track 1 over the main loop (named tracks/...).
		var base := ""
		for a in anims:
			if not a[0].contains("tracks/") and (base == "" or a[0] == "idle_loop"):
				base = a[0]
		for a in anims:
			if base != "" and a[0].contains("tracks/"):
				var dur2: float = max(a[1], step)
				sk.set_to_setup_pose()
				st.clear_tracks()
				st.set_animation(base, true, 0)
				st.set_animation(a[0], true, 1)
				sp.update_skeleton(0.0)
				var t2 := 0.0
				for m in [0.0, 0.5, 0.999]:
					var target2: float = snappedf(m * dur2, step)
					if target2 > t2 + step * 0.5:
						_advance(sp, target2 - t2)
						t2 = target2
					_emit(_state(sp, {"k": key, "sc": "overlay", "a": base, "b": a[0], "t": _round(t2)}, slotb))
		if pairs:
			for a in anims:
				for b in anims:
					if a[0] == b[0]:
						continue
					sk.set_to_setup_pose()
					st.clear_tracks()
					st.set_animation(a[0], false, 0)
					sp.update_skeleton(0.0)
					_advance(sp, max(a[1], step))
					st.set_animation(b[0], true, 0)
					_advance(sp, 10 * step)
					_emit(_state(sp, {"k": key, "sc": "pair", "a": a[0], "b": b[0]}, false))
		sp.queue_free()
		await get_tree().process_frame
	out_file.close()
	_done()

func _done() -> void:
	# Sentinel for sweep.py: lavapipe processes sometimes hang in teardown when many run at once.
	var f := FileAccess.open(OS.get_environment("RC_DONE"), FileAccess.WRITE)
	if f:
		f.store_line("ok")
		f.close()

# ---- render mode ------------------------------------------------------------------------------------------------
func _run_render() -> void:
	var outdir := OS.get_environment("RC_OUT")
	DirAccess.make_dir_recursive_absolute(outdir)
	var size := Vector2(float(get_viewport().size.x), float(get_viewport().size.y))
	var cache := {}
	var list_paths := {}
	for p in _list():
		list_paths[p[0]] = p[1]
	var jobs_text := FileAccess.get_file_as_string(OS.get_environment("RC_JOBS"))
	for line in jobs_text.split("\n"):
		if line.strip_edges() == "":
			continue
		var j := line.split("\t")
		var key: String = j[0]
		var an_a: String = j[1]
		var an_b: String = j[2]
		var secs: float = float(j[3])
		var name: String = j[4] if j.size() > 4 else (key + "__" + an_a + "__" + an_b + "__" + str(secs))
		if not list_paths.has(key):
			continue
		var res = _load_res(list_paths[key], key)
		if res == null or not res.is_skeleton_data_loaded():
			continue
		res.set_default_mix(0.0)
		var sp = _make_sprite(res)
		var sk = sp.get_skeleton()
		var st = sp.get_animation_state()
		sk.set_to_setup_pose()
		st.clear_tracks()
		var dur_a := 0.0
		var dur_b := 0.0
		for a in res.get_animations():
			if a.get_name() == an_a:
				dur_a = a.get_duration()
			if a.get_name() == an_b:
				dur_b = a.get_duration()
		if an_a.contains("tracks/"):
			# An overlay: the game plays it on track 1 over the main loop.
			var base := ""
			for a2 in res.get_animations():
				if not a2.get_name().contains("tracks/") and (base == "" or a2.get_name() == "idle_loop"):
					base = a2.get_name()
			if base != "":
				st.set_animation(base, true, 0)
			st.set_animation(an_a, true, 1)
			sp.update_skeleton(0.0)
		elif an_a != "-" and an_a != "setup":
			st.set_animation(an_a, an_b == "-", 0)
			sp.update_skeleton(0.0)
			if an_b != "-":
				_advance(sp, max(dur_a, step))
				st.set_animation(an_b, true, 0)
		# Fit view: a canvas-space rectangle from the job (columns 6 to 9), else the data's own bounds. Both engines
		# get the same rectangle, so a piece drawn outside the reference's bounds is still inside the frame.
		var rx: float = res.get_x()
		var ry: float = -(res.get_y() + res.get_height())
		var rw: float = max(res.get_width(), 1.0)
		var rh: float = max(res.get_height(), 1.0)
		if j.size() >= 9:
			rx = float(j[5])
			ry = float(j[6])
			rw = max(float(j[7]), 1.0)
			rh = max(float(j[8]), 1.0)
		var sc: float = min(size.x * 0.94 / rw, size.y * 0.94 / rh)
		sp.scale = Vector2(sc, sc)
		sp.position = size * 0.5 - Vector2(rx + rw * 0.5, ry + rh * 0.5) * sc
		_advance(sp, secs)
		sp.update_skeleton(0.0)
		await RenderingServer.frame_post_draw
		await RenderingServer.frame_post_draw
		var img := get_viewport().get_texture().get_image()
		img.save_png(outdir.path_join(name + ".png"))
		sp.queue_free()
		await get_tree().process_frame
	_done()
