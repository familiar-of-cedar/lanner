// Lanner bench, input timing: in-engine probe. GPLv3, ours; test only, contains no game code, never packaged.
// Derived from tools/direct/steam/tests/managed/padprobe (docs/direct/input-2.md) on direct/lab8; run by
// tools/bench/desktop/input_engine.sh against the owner's installed game on the desktop Direct engine (headless, no Steam).
//
// What it measures, on the engine's main thread, with the game's own input code running unmodified: the smallest press
// length and gap between presses after which the game's own handlers still produce the game's action events, for a pad
// button (the path the bench's `pad` calls take) and for keys (the path of the `key` calls). Nothing about combat: the
// game sits at its own Steam dialog, so this is the input layer (NControllerManager -> NInputManager -> actions) only.
//
//   INPUTPROBE_GO=FILE   start when FILE exists
//   Lines start with "inputprobe:". Results are "RESULT <name> sent=<n> pressed=<n> released=<n> late_frames_max=<n>".
using System;
using System.Collections.Generic;
using System.IO;
using System.Reflection;
using System.Threading;
using System.Threading.Tasks;
using Godot;

internal static class StartupHook
{
    static int _started;

    public static void Initialize()
    {
        try
        {
            if (string.IsNullOrEmpty(System.Environment.GetEnvironmentVariable("INPUTPROBE_GO"))) return;
            AppDomain.CurrentDomain.AssemblyLoad += (s, a) =>
            {
                if (a.LoadedAssembly.GetName().Name == "sts2" && Interlocked.Exchange(ref _started, 1) == 0)
                {
                    Assembly game = a.LoadedAssembly;
                    new Thread(() => Later(game)) { IsBackground = true, Name = "inputprobe" }.Start();
                }
            };
        }
        catch (Exception e) { Say("could not start: " + e); }
    }

    internal static void Say(string line) { Console.Error.WriteLine("inputprobe: " + line); Console.Error.Flush(); }

    static void Later(Assembly game)
    {
        try
        {
            string go = System.Environment.GetEnvironmentVariable("INPUTPROBE_GO");
            while (!File.Exists(go)) Thread.Sleep(100);
            Type dispatcher = Assembly.Load(new AssemblyName("GodotSharp")).GetType("Godot.Dispatcher", true);
            var context = (SynchronizationContext)dispatcher.GetProperty("SynchronizationContext").GetValue(null);
            context.Post(_ => Start(game), null);
        }
        catch (Exception e) { Say("done, could not reach the engine's main thread: " + e); }
    }

    static async void Start(Assembly game)
    {
        try { await InputProbe.Run(game); Say("done, ok"); }
        catch (Exception e) { Say("done, THREW " + e); }
    }
}

internal static class InputProbe
{
    static Assembly _game;
    static SceneTree _tree;
    static void Say(string line) => StartupHook.Say(line);
    static Type T(string name) => _game.GetType(name, true);
    const BindingFlags Any = BindingFlags.Public | BindingFlags.NonPublic | BindingFlags.Static | BindingFlags.Instance;
    static object Call(Type t, string method, object target = null, params object[] args) => t.GetMethod(method, Any).Invoke(target, args);

    // every game action event seen by the window: name -> (pressed, released); and the frame it arrived in
    static readonly Dictionary<string, int[]> Counts = new Dictionary<string, int[]>();
    static readonly List<(string name, bool pressed, ulong frame)> Seen = new List<(string, bool, ulong)>();

    static async Task Frames(int n) { for (int i = 0; i < n; i++) await _tree.ToSignal(_tree, SceneTree.SignalName.ProcessFrame); }

    static void Reset() { Counts.Clear(); Seen.Clear(); }

    static void Key(JoyButton b, bool down) => Input.ParseInputEvent(new InputEventJoypadButton { Device = 15, ButtonIndex = b, Pressed = down });
    static void Keyb(Key k, bool down) => Input.ParseInputEvent(new InputEventKey { Keycode = k, PhysicalKeycode = k, Pressed = down });

    static (int pressed, int released, ulong maxLate) Tally(string action, ulong sentFrame)
    {
        int p = 0, r = 0; ulong late = 0;
        foreach (var e in Seen)
        {
            if (e.name != action) continue;
            if (e.pressed) p++; else r++;
            if (e.frame >= sentFrame && e.frame - sentFrame > late) late = e.frame - sentFrame;
        }
        return (p, r, late);
    }

    static void Result(string name, int sent, string action, ulong sentFrame)
    {
        var t = Tally(action, sentFrame);
        Say($"RESULT {name} sent={sent} {action}_pressed={t.pressed} released={t.released} last_arrival_frames_after_send={t.maxLate}");
    }

    // a series of `count` presses of one pad button: hold and gap in frames (0 = release in the same call / next press in the same call)
    static async Task PadSeries(string name, JoyButton button, string action, int count, int holdFrames, int gapFrames)
    {
        Reset();
        ulong first = Engine.GetProcessFrames();
        for (int i = 0; i < count; i++)
        {
            Key(button, true);
            if (holdFrames > 0) await Frames(holdFrames);
            Key(button, false);
            if (gapFrames > 0) await Frames(gapFrames);
        }
        await Frames(10);
        Result(name, count, action, first);
    }

    static async Task KeySeries(string name, Key key, string action, int count, int holdFrames, int gapFrames)
    {
        Reset();
        ulong first = Engine.GetProcessFrames();
        for (int i = 0; i < count; i++)
        {
            Keyb(key, true);
            if (holdFrames > 0) await Frames(holdFrames);
            Keyb(key, false);
            if (gapFrames > 0) await Frames(gapFrames);
        }
        await Frames(10);
        Result(name, count, action, first);
    }

    internal static async Task Run(Assembly gameAssembly)
    {
        _game = gameAssembly;
        _tree = (SceneTree)Engine.GetMainLoop();
        Type steam = T("MegaCrit.Sts2.Core.Platform.Steam.SteamInitializer");
        Type game = T("MegaCrit.Sts2.Core.Nodes.NGame");
        Type managerType = T("MegaCrit.Sts2.Core.Nodes.CommonUi.NControllerManager");
        Type helper = T("MegaCrit.Sts2.Core.Helpers.TaskHelper");
        object ngame = game.GetProperty("Instance", Any).GetValue(null);
        object manager = managerType.GetProperty("Instance", Any).GetValue(null);
        PropertyInfo initialized = steam.GetProperty("Initialized", Any);
        Say("runtime " + System.Runtime.InteropServices.RuntimeInformation.FrameworkDescription);
        bool ok = (bool)Call(steam, "InitializeInternal");
        if (!ok) throw new InvalidOperationException("Steam init through the shim failed: is the proxy up?");
        initialized.SetValue(null, true);
        Call(helper, "RunSafely", null, Call(steam, "RunCallbacksAsync", null, ngame));
        await (Task)Call(managerType, "Init", manager);
        Say("the game's NControllerManager.Init completed");

        _tree.Root.WindowInput += ev =>
        {
            if (ev is InputEventAction a)
            {
                string n = a.Action.ToString();
                if (!Counts.TryGetValue(n, out var c)) Counts[n] = c = new int[2];
                c[a.Pressed ? 0 : 1]++;
                Seen.Add((n, a.Pressed, Engine.GetProcessFrames()));
            }
        };
        await Frames(120);
        object InputType() => manager.GetType().GetProperty("InputType", Any).GetValue(manager);
        Say("input type at start: " + InputType());

        // --- pad: the first press only switches the game to controller mode (its own rule), then the series
        Key(JoyButton.DpadLeft, true); await Frames(2); Key(JoyButton.DpadLeft, false); await Frames(20);
        Say("input type after the first pad press: " + InputType());

        // A (ui_select) would activate the Steam error dialog the game sits at and quit it, so X (mega_top_panel) stands in for A:
        // every button goes through the same three hops (joypad event -> controller_* action -> the game's action); Y -> ui_end_turn + ui_confirm
        foreach (int hold in new[] { 0, 1, 2, 3, 6 })
            await PadSeries($"pad-X(top panel, same path as A/select) hold={hold}f gap=10f", JoyButton.X, "mega_top_panel", 5, hold, 10);
        foreach (int gap in new[] { 0, 1, 2, 3 })
            await PadSeries($"pad-X(top panel, same path as A/select) hold=1f gap={gap}f burst10", JoyButton.X, "mega_top_panel", 10, 1, gap);
        await PadSeries("pad-X(top panel, same path as A/select) hold=0f gap=0f burst10 (all in one frame)", JoyButton.X, "mega_top_panel", 10, 0, 0);
        await PadSeries("pad-Y hold=0f gap=1f burst6 ui_end_turn", JoyButton.Y, "ui_end_turn", 6, 0, 1);
        await PadSeries("pad-dpad-right hold=1f gap=1f burst10 ui_right", JoyButton.DpadRight, "ui_right", 10, 1, 1);
        await PadSeries("pad-dpad-right hold=0f gap=0f burst10 ui_right", JoyButton.DpadRight, "ui_right", 10, 0, 0);

        // --- keyboard: mouse motion puts the game back in mouse+keyboard mode (it logs MOUSE DETECTED)
        Input.ParseInputEvent(new InputEventMouseMotion { Position = new Vector2(300, 300), GlobalPosition = new Vector2(300, 300), Relative = new Vector2(40, 0) });
        await Frames(10);
        Input.ParseInputEvent(new InputEventMouseMotion { Position = new Vector2(340, 300), GlobalPosition = new Vector2(340, 300), Relative = new Vector2(40, 0) });
        await Frames(20);
        Say("input type after mouse motion: " + InputType());
        foreach (int hold in new[] { 0, 1, 3 })
            await KeySeries($"key-E hold={hold}f gap=10f", Godot.Key.E, "ui_end_turn", 5, hold, 10);
        await KeySeries("key-E hold=1f gap=1f burst6 ui_confirm", Godot.Key.E, "ui_confirm", 6, 1, 1);
        foreach (int hold in new[] { 0, 1 })
            await KeySeries($"key-1 hold={hold}f gap=2f burst10 mega_select_card_1", Godot.Key.Key1, "mega_select_card_1", 10, hold, 2);
        await KeySeries("key-5 hold=0f gap=0f burst10 mega_select_card_5 (one frame)", Godot.Key.Key5, "mega_select_card_5", 10, 0, 0);
        await KeySeries("key-0 hold=1f gap=1f burst5 mega_select_card_10", Godot.Key.Key0, "mega_select_card_10", 5, 1, 1);
        await KeySeries("key-M hold=1f gap=1f burst3 mega_view_map", Godot.Key.M, "mega_view_map", 3, 1, 1);

        // a key sequence the way a turn would be typed: 1 (card), then 2, 3, E, 8 ms apart, all in one frame
        Reset();
        ulong f0 = Engine.GetProcessFrames();
        foreach (var k in new[] { Godot.Key.Key1, Godot.Key.Key2, Godot.Key.Key3, Godot.Key.E }) { Keyb(k, true); Keyb(k, false); }
        await Frames(10);
        string order = "";
        foreach (var e in Seen) if (e.pressed) order += e.name + "@" + (e.frame - f0) + " ";
        Say("RESULT key-sequence 1,2,3,E in one frame: pressed order: " + order);

        // keyboard-only mode switch (what the game does when a directional key arrives with its Keyboard Mode pref on) is not tried:
        // the pref is a save file; the probe never writes saves.
        Say("summary: all actions seen: " + string.Join(", ", Counts.Keys));
    }
}
