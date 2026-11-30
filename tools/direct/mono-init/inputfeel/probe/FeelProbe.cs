// Lanner Direct input buffer: in-engine probe. GPLv3, ours; test only, contains no game code, never packaged.
// Start-up (the game's own Steam init through the shim and the test double, the game's own controller-manager init) is
// the sequence of tools/direct/steam/tests/managed/padprobe (docs/direct/input-2.md); the lines keep its "padprobe:"
// prefix because tools/direct/steam/tests/pad_engine.sh, which runs this, waits for them.
//
// The game sits at its own Steam dialog (no fight without Steam). What is checked here is therefore the engine side of
// the buffer and its reading of the real game assembly, with a stand-in view where a fight would be needed:
//   1. the shipping assembly attached as a startup hook and found every name it reads in this version of the game
//   2. the real view answers "not in a fight" and costs N microseconds; outside a fight every press passes untouched
//   3. with a stand-in view: a press that must wait is hidden from the game and handed back in the next frame, in order
//   4. a dropped select is hidden from the game's own dialog button; a delivered one presses it (the game then quits)
using System;
using System.Collections.Generic;
using System.IO;
using System.Reflection;
using System.Threading;
using System.Threading.Tasks;
using Godot;
using Lanner.Direct.InputFeel;

internal static class StartupHook
{
    static int _started;

    public static void Initialize()
    {
        try
        {
            if (string.IsNullOrEmpty(System.Environment.GetEnvironmentVariable("PADPROBE_GO"))) return;
            AppDomain.CurrentDomain.AssemblyLoad += (s, a) =>
            {
                if (a.LoadedAssembly.GetName().Name == "sts2" && Interlocked.Exchange(ref _started, 1) == 0)
                {
                    Assembly game = a.LoadedAssembly;
                    new Thread(() => Later(game)) { IsBackground = true, Name = "feelprobe" }.Start();
                }
            };
        }
        catch (Exception e) { Say("could not start: " + e); }
    }

    internal static void Say(string line) { Console.Error.WriteLine("padprobe: " + line); Console.Error.Flush(); }

    static void Later(Assembly game)
    {
        try
        {
            string go = System.Environment.GetEnvironmentVariable("PADPROBE_GO");
            while (!File.Exists(go)) Thread.Sleep(100);
            Type dispatcher = Assembly.Load(new AssemblyName("GodotSharp")).GetType("Godot.Dispatcher", true);
            var context = (SynchronizationContext)dispatcher.GetProperty("SynchronizationContext").GetValue(null);
            context.Post(_ => Start(game), null);
        }
        catch (Exception e) { Say("done, could not reach the engine's main thread: " + e); }
    }

    static async void Start(Assembly game)
    {
        try { await FeelProbe.Run(game); }
        catch (Exception e) { Say("done, THREW " + e); }
    }
}

internal sealed class StandIn : IGameView
{
    public bool PlayNow = true, BusyNow, CardFocusedNow = true, CanSelectNow = true, EndTurnOpenNow = true;
    public long Open;
    public bool Refresh() => true;
    public bool Play => PlayNow;
    public bool Busy => BusyNow;
    public long OpenId => Open;
    public bool CardFocused => CardFocusedNow;
    public bool CanSelect => CanSelectNow;
    public bool EndTurnOpen => EndTurnOpenNow;
    public long HandKey => 1;
    public long Frame => (long)Engine.GetProcessFrames();
}

internal static class FeelProbe
{
    static SceneTree _tree;
    static void Say(string line) => StartupHook.Say(line);
    const BindingFlags Any = BindingFlags.Public | BindingFlags.NonPublic | BindingFlags.Static | BindingFlags.Instance;
    static object Call(Type t, string method, object target = null, params object[] args) => t.GetMethod(method, Any).Invoke(target, args);
    static async Task Frames(int n) { for (int i = 0; i < n; i++) await _tree.ToSignal(_tree, SceneTree.SignalName.ProcessFrame); }
    static void Pad(JoyButton b, bool down) => Input.ParseInputEvent(new InputEventJoypadButton { Device = 15, ButtonIndex = b, Pressed = down });

    // what the game's handlers can see: every action event after the buffer, with the frame it came in
    static readonly List<(string name, bool pressed, ulong frame)> Seen = new List<(string, bool, ulong)>();
    static int Count(string action, bool pressed) { int n = 0; foreach (var e in Seen) if (e.name == action && e.pressed == pressed) n++; return n; }
    static int _fails;
    static void Check(bool ok, string what) { Say((ok ? "ok   " : "FAIL ") + what); if (!ok) _fails++; }

    internal static async Task Run(Assembly game)
    {
        _tree = (SceneTree)Engine.GetMainLoop();
        Type T(string name) => game.GetType(name, true);
        Type steam = T("MegaCrit.Sts2.Core.Platform.Steam.SteamInitializer");
        Type managerType = T("MegaCrit.Sts2.Core.Nodes.CommonUi.NControllerManager");
        object ngame = T("MegaCrit.Sts2.Core.Nodes.NGame").GetProperty("Instance", Any).GetValue(null);
        object manager = managerType.GetProperty("Instance", Any).GetValue(null);
        Say("runtime " + System.Runtime.InteropServices.RuntimeInformation.FrameworkDescription);
        if (!(bool)Call(steam, "InitializeInternal")) throw new InvalidOperationException("Steam init through the shim failed: is the proxy up?");
        steam.GetProperty("Initialized", Any).SetValue(null, true);
        Call(T("MegaCrit.Sts2.Core.Helpers.TaskHelper"), "RunSafely", null, Call(steam, "RunCallbacksAsync", null, ngame));
        await (Task)Call(managerType, "Init", manager);

        for (int i = 0; i < 600 && Glue.Buffer == null; i++) await Frames(1);
        Check(Glue.Buffer != null, "1. the shipping assembly attached as a startup hook (its own 'attached' line above lists the names it found)");
        if (Glue.Buffer == null) { Say("done, the buffer never attached"); return; }
        // registered after the buffer's own handler, so this sees what the game's nodes will see
        _tree.Root.WindowInput += ev => { if (ev is InputEventAction a) Seen.Add((a.Action.ToString(), a.Pressed, Engine.GetProcessFrames())); };
        await Frames(60);
        Pad(JoyButton.DpadLeft, true); await Frames(2); Pad(JoyButton.DpadLeft, false); await Frames(20);
        Say("input type after the first pad press: " + managerType.GetProperty("InputType", Any).GetValue(manager));

        // 2. the real view, where the game is now (its Steam dialog): not a fight, so nothing is touched
        var cost = Glue.MeasureRead(2000);
        Check(cost.ok && !cost.play, $"2. the real view reads the real game: not in a fight; {cost.us:F2} us per read here (the read after it has seen a fight is longer: it was not reached)");
        Seen.Clear();
        for (int i = 0; i < 5; i++) { Pad(JoyButton.X, true); Pad(JoyButton.X, false); Pad(JoyButton.X, true); Pad(JoyButton.X, false); await Frames(3); }
        await Frames(5);
        Check(Count("mega_top_panel", true) == 10 && Count("mega_top_panel", false) == 10 && Glue.Buffer.HeldCount == 0,
            $"2. outside a fight 10 presses, two per frame, all pass untouched ({Count("mega_top_panel", true)} down, {Count("mega_top_panel", false)} up seen by the game, {Glue.Buffer.HeldCount} held)");

        // 3. a stand-in view that says "in a fight": two presses in one frame, the second must wait one frame
        var view = new StandIn();
        Glue.ViewOverride = view;
        Glue.Trace = new List<string>();
        Seen.Clear();
        ulong f0 = Engine.GetProcessFrames();
        Pad(JoyButton.X, true); Pad(JoyButton.X, false); Pad(JoyButton.DpadRight, true); Pad(JoyButton.DpadRight, false);
        await Frames(8);
        string order = ""; ulong firstFrame = 0, secondFrame = 0; int hidden = 0;
        foreach (var e in Seen)
        {
            if (e.name == "lanner_held") { hidden++; continue; }
            order += e.name + (e.pressed ? "+" : "-") + " ";
            if (e.name == "mega_top_panel" && e.pressed) firstFrame = e.frame;
            if (e.name == "ui_right" && e.pressed) secondFrame = e.frame;
        }
        Check(order.Trim() == "mega_top_panel+ mega_top_panel- ui_right+ ui_right-" && hidden == 2 && Glue.Buffer.HeldCount == 1 && Glue.Buffer.Delivered == 1,
            $"3. two presses in one frame: the game saw [{order.Trim()}], {hidden} events hidden while held; first in frame +{firstFrame - f0}, second in frame +{secondFrame - f0}");
        Check(secondFrame > firstFrame && secondFrame - firstFrame <= 2, $"3. the held press came {secondFrame - firstFrame} frame(s) after the first");
        // five presses in one frame: one per frame, in order
        Seen.Clear();
        JoyButton[] burst = { JoyButton.DpadRight, JoyButton.DpadLeft, JoyButton.DpadRight, JoyButton.DpadLeft, JoyButton.X };
        foreach (JoyButton b in burst) { Pad(b, true); Pad(b, false); }
        await Frames(12);
        order = ""; var frames = new List<ulong>();
        foreach (var e in Seen) if (e.name != "lanner_held" && e.pressed) { order += e.name + " "; frames.Add(e.frame); }
        bool onePerFrame = frames.Count == 5;
        for (int i = 1; i < frames.Count; i++) onePerFrame &= frames[i] > frames[i - 1];
        Check(order.Trim() == "ui_right ui_left ui_right ui_left mega_top_panel" && onePerFrame, $"3. five presses in one frame came out one per frame in order: [{order.Trim()}]");

        // 4a. the hand is closed: a select pair is dropped; if the game's dialog button saw either, the game would quit here
        view.CanSelectNow = false;
        Seen.Clear();
        int dropped = Glue.Buffer.DroppedCount;
        Pad(JoyButton.A, true); Pad(JoyButton.A, false); await Frames(4); Pad(JoyButton.A, true); Pad(JoyButton.A, false);
        await Frames(30);
        Check(Count("ui_select", true) == 0 && Glue.Buffer.DroppedCount - dropped == 2,
            $"4. a select pair with the hand closed: {Glue.Buffer.DroppedCount - dropped} dropped, {Count("ui_select", true)} reached the game, and the game is still running (its dialog button was not pressed)");
        // 4b. a held select is delivered: X passes, A waits a frame, then reaches the game's dialog button, which quits the game
        view.CanSelectNow = true; view.CardFocusedNow = true;
        await Frames(40);
        Say((_fails == 0 ? "done, ok" : "done, " + _fails + " check(s) FAILED") + "; next: a held select is delivered, the game's own dialog takes it and quits (QUIT-EXPECTED)");
        if (_fails != 0) return;
        Pad(JoyButton.X, true); Pad(JoyButton.X, false); Pad(JoyButton.A, true); Pad(JoyButton.A, false);
        await Frames(240);
        Say("STILL-RUNNING: the delivered select did not reach the game's dialog");
    }
}
