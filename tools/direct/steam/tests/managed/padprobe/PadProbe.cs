// Lanner Direct, pad with Steam present: in-engine probe. GPLv3, ours; test only, contains no game code, never packaged.
// docs/direct/input-2.md, section "Off-phone proof"; run by tools/direct/steam/tests/pad_engine.sh.
//
//   STARTUP_HOOKS=...:<path>/PadProbe.dll
//   PADPROBE_GO=FILE         the probe starts when FILE exists (the script creates it once the game sits at its own
//                            "Steam Error" dialog, having failed to find a Steam, and the proxy with the test double is up)
//   PADPROBE_RUN_MS=6000     how long the game's per-frame controller step is left running before the summary
//
// What it does, on the engine's main thread, with the game's own methods (found by name; nothing is copied):
//   1. the game's Steam initialisation again (SteamInitializer.InitializeInternal: SteamAPI.InitEx through the shim), then
//      its callback loop, as SteamInitializer.Initialize does after a successful init
//   2. NControllerManager.Init(): the game makes its Steam controller strategy and initialises Steam Input
//   3. from then on the game's own NControllerManager._Process / _Input and NInputManager._UnhandledInput run every frame
//   4. a synthetic pad: InputEventJoypadButton (d-pad left) and InputEventJoypadMotion (left stick) of joypad 15 through
//      Input.ParseInputEvent, the function the engine's own joypad code (Input::joy_button / joy_axis, which
//      GodotLib.joybutton calls on Android) ends in
// Every event the game's window receives is logged, so the log shows whether the game answered the press with its own
// action events. Lines start with "padprobe:".
using System;
using System.IO;
using System.Reflection;
using System.Threading;
using System.Threading.Tasks;
using Godot;

// The hook class itself names no engine type: the runtime runs it (and its assembly-load handler) before the engine's
// own assembly is loaded.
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
                    new Thread(() => Later(game)) { IsBackground = true, Name = "padprobe" }.Start();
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
        try { await PadProbe.Run(game); Say("done, ok"); }
        catch (Exception e) { Say("done, THREW " + e); }
    }
}

internal static class PadProbe
{
    static Assembly _game;
    static int _events;

    static void Say(string line) => StartupHook.Say(line);

    static Type T(string name) => _game.GetType(name, true);
    const BindingFlags Any = BindingFlags.Public | BindingFlags.NonPublic | BindingFlags.Static | BindingFlags.Instance;
    static object Call(Type t, string method, object target = null, params object[] args) => t.GetMethod(method, Any).Invoke(target, args);

    static async Task Frames(SceneTree tree, int ms)
    {
        ulong until = Time.GetTicksMsec() + (ulong)ms;
        while (Time.GetTicksMsec() < until) await tree.ToSignal(tree, SceneTree.SignalName.ProcessFrame);
    }

    static string State(Type game, Type platform, object manager)
    {
        bool overlay = (bool)Call(platform, "IsPlatformOverlayOpen");
        bool focused = (bool)Call(game, "IsGameFocusedWindow");
        object type = manager.GetType().GetProperty("InputType", Any).GetValue(manager);
        return "the game's overlay flag " + overlay + ", NGame.IsGameFocusedWindow " + focused + ", input type " + type;
    }

    internal static async Task Run(Assembly gameAssembly)
    {
        _game = gameAssembly;
        var tree = (SceneTree)Engine.GetMainLoop();
        Type steam = T("MegaCrit.Sts2.Core.Platform.Steam.SteamInitializer");
        Type game = T("MegaCrit.Sts2.Core.Nodes.NGame");
        Type platform = T("MegaCrit.Sts2.Core.Platform.PlatformUtil");
        Type managerType = T("MegaCrit.Sts2.Core.Nodes.CommonUi.NControllerManager");
        Type helper = T("MegaCrit.Sts2.Core.Helpers.TaskHelper");
        object ngame = game.GetProperty("Instance", Any).GetValue(null);
        object manager = managerType.GetProperty("Instance", Any).GetValue(null);
        PropertyInfo initialized = steam.GetProperty("Initialized", Any);
        Say("runtime " + (Type.GetType("Mono.RuntimeStructs", false) != null ? "Mono" : "CoreCLR") + " "
            + System.Runtime.InteropServices.RuntimeInformation.FrameworkDescription);
        Say("before: Steam initialised " + initialized.GetValue(null) + ", " + State(game, platform, manager));

        // 1. the game's own init call and callback loop (SteamInitializer.Initialize minus its import resolver, which
        //    .NET lets an assembly set only once and the game set on its failed try)
        bool ok = (bool)Call(steam, "InitializeInternal");
        Say("the game's SteamInitializer.InitializeInternal returned " + ok);
        if (!ok) throw new InvalidOperationException("Steam init through the shim failed: is the proxy up?");
        initialized.SetValue(null, true);
        Call(helper, "RunSafely", null, Call(steam, "RunCallbacksAsync", null, ngame));

        // 2. the game's controller manager, as NInputManager._Ready calls it
        await (Task)Call(managerType, "Init", manager);
        Say("the game's NControllerManager.Init completed");

        tree.Root.WindowInput += ev =>
        {
            if (ev is InputEventAction a) { _events++; Say("event: the game's action '" + a.Action + "' " + (a.Pressed ? "pressed" : "released")); }
            else if (ev is InputEventJoypadButton b) Say("event: joypad " + b.Device + " button " + b.ButtonIndex + " " + (b.Pressed ? "pressed" : "released"));
            else if (ev is InputEventJoypadMotion m && m.Device == 15) Say("event: joypad " + m.Device + " axis " + m.Axis + " " + m.AxisValue.ToString("0.00"));
        };

        int.TryParse(System.Environment.GetEnvironmentVariable("PADPROBE_RUN_MS") ?? "6000", out int run);
        ulong frame0 = Engine.GetProcessFrames(), t0 = Time.GetTicksMsec();
        await Frames(tree, 1500);
        Say("after 1.5 s of frames: " + State(game, platform, manager));

        // 4. the synthetic pad
        _events = 0;
        Say("press: joypad 15 d-pad left");
        Input.ParseInputEvent(new InputEventJoypadButton { Device = 15, ButtonIndex = JoyButton.DpadLeft, Pressed = true });
        await Frames(tree, 300);
        Input.ParseInputEvent(new InputEventJoypadButton { Device = 15, ButtonIndex = JoyButton.DpadLeft, Pressed = false });
        await Frames(tree, 300);
        // the game spends a first press on switching to controller mode (its own rule); the second is an ordinary press
        Say("press: joypad 15 d-pad left, again");
        Input.ParseInputEvent(new InputEventJoypadButton { Device = 15, ButtonIndex = JoyButton.DpadLeft, Pressed = true });
        await Frames(tree, 300);
        Input.ParseInputEvent(new InputEventJoypadButton { Device = 15, ButtonIndex = JoyButton.DpadLeft, Pressed = false });
        await Frames(tree, 300);
        int button = _events;
        Say("button: " + button + " action event(s) from the game; " + State(game, platform, manager));
        _events = 0;
        Say("press: joypad 15 left stick to the left");
        Input.ParseInputEvent(new InputEventJoypadMotion { Device = 15, Axis = JoyAxis.LeftX, AxisValue = -1f });
        await Frames(tree, 300);
        Input.ParseInputEvent(new InputEventJoypadMotion { Device = 15, Axis = JoyAxis.LeftX, AxisValue = 0f });
        await Frames(tree, 300);
        int stick = _events;
        Say("stick: " + stick + " action event(s) from the game");

        long left = run - (long)(Time.GetTicksMsec() - t0);
        if (left > 0) await Frames(tree, (int)left);
        ulong frames = Engine.GetProcessFrames() - frame0, ms = Time.GetTicksMsec() - t0;
        Say("summary: button_actions=" + button + " stick_actions=" + stick + " frames=" + frames + " ms=" + ms
            + " steam_initialised=" + initialized.GetValue(null) + "; " + State(game, platform, manager));
    }
}
