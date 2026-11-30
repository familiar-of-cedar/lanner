extends Node
# Lists the game's Spine skeleton data resources (key<TAB>res path<TAB>skeleton file) and extracts the raw skeleton and atlas
# files the pack holds, for the census. Writes under RC_OUT (a directory).
func walk(dir: String, out: Array) -> void:
	var d := DirAccess.open(dir)
	if d == null:
		return
	for sub in d.get_directories():
		if sub == ".godot":
			continue
		walk(dir.path_join(sub), out)
	for f in d.get_files():
		if f.ends_with(".tres") or f.ends_with(".tscn") or f.ends_with(".scn"):
			out.append(dir.path_join(f))
func _ready():
	ProjectSettings.load_resource_pack(OS.get_environment("RC_PCK"))
	var outdir := OS.get_environment("RC_OUT")
	DirAccess.make_dir_recursive_absolute(outdir.path_join("skel"))
	var files := []
	walk("res://", files)
	var lst := FileAccess.open(outdir.path_join("skeletons.tsv"), FileAccess.WRITE)
	var scenes := FileAccess.open(outdir.path_join("scenes.txt"), FileAccess.WRITE)
	for f in files:
		if f.ends_with(".tres"):
			var head := FileAccess.get_file_as_string(f).substr(0, 120)
			if head.contains("SpineSkeletonDataResource"):
				var r = load(f)
				var sf := ""
				if r != null and r.get_skeleton_file_res() != null:
					sf = r.get_skeleton_file_res().resource_path.get_file()
				lst.store_line(f.get_file().get_basename().trim_suffix("_skel_data") + "\t" + f + "\t" + sf)
		else:
			scenes.store_line(f)
	lst.close()
	scenes.close()
	var d := DirAccess.open("res://.godot/imported")
	for f in d.get_files():
		if f.ends_with(".spskel") or f.ends_with(".spatlas"):
			var key := f.get_basename().get_basename()
			var ext := ".skel" if f.ends_with(".spskel") else ".atlas.json"
			var b := FileAccess.get_file_as_bytes("res://.godot/imported/" + f)
			var o := FileAccess.open(outdir.path_join("skel").path_join(f), FileAccess.WRITE)
			o.store_buffer(b)
			o.close()
	get_tree().quit()
