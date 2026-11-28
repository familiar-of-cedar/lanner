extends Control
# INPUTTEST_MODE picks how a d-pad press becomes a focus change:
#   direct  Godot's own ui_left/ui_right joypad bindings (a plain Godot game).
#   poll    _process asks Input.is_action_just_pressed for a raw joypad action and re-sends it as an
#           InputEventAction; _unhandled_input turns that into ui_left/ui_right (a game that remaps the pad).
#   api     as poll, but the press comes from a datagram read in _process (a controller API polled per frame).
# Lines in INPUTTEST_OUT: "<kind> <process frame> <unix time us> [detail]" with kinds P (process step), E (joypad
# event seen in _input), S (Input's polled state changed), A (datagram read), R (focus changed), D (frame drawn).

var mode := OS.get_environment("INPUTTEST_MODE")
var out: FileAccess
var udp := PacketPeerUDP.new()
var left: Button
var right: Button
var box: ColorRect
var polled := 0.0

func now() -> int:
	return int(Time.get_unix_time_from_system() * 1000000.0)

func line(kind: String, detail := "") -> void:
	out.store_line("%s %d %d %s" % [kind, Engine.get_process_frames(), now(), detail])

func _ready() -> void:
	out = FileAccess.open(OS.get_environment("INPUTTEST_OUT"), FileAccess.WRITE)
	var fps := OS.get_environment("INPUTTEST_FPS")
	Engine.max_fps = int(fps) if fps != "" else 60
	udp.bind(int(OS.get_environment("INPUTTEST_PORT")), "127.0.0.1")
	for pair in [["raw_left", JOY_BUTTON_DPAD_LEFT], ["raw_right", JOY_BUTTON_DPAD_RIGHT]]:
		InputMap.add_action(pair[0])
		var ev := InputEventJoypadButton.new()
		ev.button_index = pair[1]
		InputMap.action_add_event(pair[0], ev)
	InputMap.add_action("ctrl_left")
	InputMap.add_action("ctrl_right")
	if mode != "direct":
		for action in ["ui_left", "ui_right"]:
			for ev in InputMap.action_get_events(action):
				if ev is InputEventJoypadButton or ev is InputEventJoypadMotion:
					InputMap.action_erase_event(action, ev)
	box = ColorRect.new()
	box.size = Vector2(320, 120)
	add_child(box)
	left = Button.new()
	right = Button.new()
	left.text = "left"
	right.text = "right"
	left.position = Vector2(20, 150)
	right.position = Vector2(180, 150)
	add_child(left)
	add_child(right)
	left.focus_neighbor_right = left.get_path_to(right)
	right.focus_neighbor_left = right.get_path_to(left)
	left.focus_entered.connect(focused.bind("left", Color.RED))
	right.focus_entered.connect(focused.bind("right", Color.GREEN))
	left.grab_focus()
	RenderingServer.frame_post_draw.connect(func(): line("D"))
	var seconds := OS.get_environment("INPUTTEST_SECONDS")
	get_tree().create_timer(float(seconds) if seconds != "" else 20.0).timeout.connect(func(): out.close(); get_tree().quit())

func focused(which: String, colour: Color) -> void:
	box.color = colour
	line("R", which)

func send(action: String, pressed: bool) -> void:
	var ev := InputEventAction.new()
	ev.action = action
	ev.pressed = pressed
	Input.parse_input_event(ev)

func _process(_delta: float) -> void:
	line("P")
	var state := 0.0
	for pad in Input.get_connected_joypads():
		if Input.is_joy_button_pressed(pad, JOY_BUTTON_DPAD_LEFT):
			state = -1.0
		if Input.is_joy_button_pressed(pad, JOY_BUTTON_DPAD_RIGHT):
			state = 1.0
	if state != polled:
		polled = state
		line("S", str(state))
	if mode == "poll":
		for side in ["left", "right"]:
			if Input.is_action_just_pressed("raw_" + side):
				send("ctrl_" + side, true)
			if Input.is_action_just_released("raw_" + side):
				send("ctrl_" + side, false)
	while udp.get_available_packet_count() > 0:
		var text := udp.get_packet().get_string_from_ascii()
		line("A", text)
		if mode == "api":
			send("ctrl_" + text.substr(1), text.begins_with("+"))

func _input(event: InputEvent) -> void:
	if event is InputEventJoypadButton or event is InputEventJoypadMotion:
		line("E", event.as_text().replace(" ", "_"))

func _unhandled_input(event: InputEvent) -> void:
	for side in ["left", "right"]:
		if event.is_action_pressed("ctrl_" + side):
			send("ui_" + side, true)
		elif event.is_action_released("ctrl_" + side):
			send("ui_" + side, false)
