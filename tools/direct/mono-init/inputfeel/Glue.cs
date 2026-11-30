// Lanner Direct input buffer: the part that touches the engine and reads the game. GPLv3, ours; contains no game code.
//
// Everything of the engine (GodotSharp) and of the game is looked up by name at run time. The game is only read
// (public properties) and its own public input entry, Input.ParseInputEvent, is what hands a held press back: the same
// call the game makes for every pad press. A name that is gone after a game update is logged once and the buffer then
// passes every press through untouched.
using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.Reflection;
using System.Runtime.CompilerServices;

namespace Lanner.Direct.InputFeel
{
    public static class Glue
    {
        const BindingFlags Pub = BindingFlags.Public | BindingFlags.Instance | BindingFlags.Static | BindingFlags.FlattenHierarchy;

        /// <summary>Tests only (tools/direct/mono-init/inputfeel/probe): a view that stands in for the game's.</summary>
        public static IGameView ViewOverride;
        public static PressBuffer Buffer { get; private set; }
        /// <summary>Every action event that reached the game's handlers un-held, in order: (action, pressed). Tests only; null otherwise.</summary>
        public static List<string> Trace;

        static Type _actionType;
        static PropertyInfo _actionName, _actionPressed;
        static MethodInfo _parse, _frames;
        static ConstructorInfo _newName;
        static object _heldName;
        static readonly Dictionary<string, object> Names = new Dictionary<string, object>();
        static readonly HashSet<object> Ours = new HashSet<object>(RefComparer.Instance);
        static GameView _game;
        static long _lastStats, _lastDropLog, _inputTicks, _inputCalls;

        sealed class RefComparer : IEqualityComparer<object>
        {
            public static readonly RefComparer Instance = new RefComparer();
            public new bool Equals(object a, object b) => ReferenceEquals(a, b);
            public int GetHashCode(object o) => RuntimeHelpers.GetHashCode(o);
        }

        sealed class Forward : IGameView
        {
            IGameView V => ViewOverride ?? _game;
            public bool Refresh() => V.Refresh();
            public bool Play => V.Play;
            public bool Busy => V.Busy;
            public long OpenId => V.OpenId;
            public bool CardFocused => V.CardFocused;
            public bool CanSelect => V.CanSelect;
            public bool EndTurnOpen => V.EndTurnOpen;
            public long HandKey => V.HandKey;
            public long Frame => Frames();
        }

        sealed class Sink : ISink
        {
            public void Inject(Held press)
            {
                Send(press.Action, true);
                if (press.Released) Send(press.Action, false);
            }

            public void Dropped(int presses, string reason)
            {
                Feedback.Drop(presses, reason);
                long now = Environment.TickCount64;
                if (now - _lastDropLog < 1000) return;
                _lastDropLog = now;
                Entry.Log("dropped " + presses + ": " + reason);
            }
        }

        public static long Frames() => (long)(ulong)_frames.Invoke(null, null);

        /// <summary>Tests only: microseconds for one read of the game's state, averaged over <paramref name="n"/>, and whether it saw a fight.</summary>
        public static (double us, bool ok, bool play) MeasureRead(int n)
        {
            long t0 = Stopwatch.GetTimestamp();
            bool ok = true;
            for (int i = 0; i < n; i++) ok &= _game.Refresh();
            return ((Stopwatch.GetTimestamp() - t0) * 1e6 / Stopwatch.Frequency / n, ok, _game.Play);
        }

        static object Name(string action)
        {
            if (!Names.TryGetValue(action, out object name)) Names[action] = name = _newName.Invoke(new object[] { action });
            return name;
        }

        static void Send(string action, bool pressed)
        {
            object ev = Activator.CreateInstance(_actionType);
            _actionName.SetValue(ev, Name(action));
            _actionPressed.SetValue(ev, pressed);
            Ours.Add(ev);
            _parse.Invoke(null, new[] { ev });
        }

        /// <summary>On the engine's main thread. False: the scene tree is not there yet, try again.</summary>
        public static bool TryAttach(Assembly godot, Assembly game)
        {
            Type engine = godot.GetType("Godot.Engine", true);
            object tree = engine.GetMethod("GetMainLoop", Pub).Invoke(null, null);
            Type treeType = godot.GetType("Godot.SceneTree", true);
            if (tree == null || !treeType.IsInstanceOfType(tree)) return false;
            object root = treeType.GetProperty("Root", Pub).GetValue(tree);
            if (root == null) return false;

            _frames = engine.GetMethod("GetProcessFrames", Pub);
            _actionType = godot.GetType("Godot.InputEventAction", true);
            _actionName = _actionType.GetProperty("Action", Pub);
            _actionPressed = _actionType.GetProperty("Pressed", Pub);
            Type nameType = godot.GetType("Godot.StringName", true);
            _newName = nameType.GetConstructor(new[] { typeof(string) });
            _parse = godot.GetType("Godot.Input", true).GetMethod("ParseInputEvent", Pub);
            if (_frames == null || _actionName == null || _actionPressed == null || _newName == null || _parse == null)
            {
                Entry.Log("the engine's input API is not what was expected; the game runs without the buffer");
                return true;
            }
            _heldName = _newName.Invoke(new object[] { "lanner_held" });

            _game = new GameView(godot, game, tree);
            int expiry = PressBuffer.DefaultExpiryMs;
            int.TryParse(Environment.GetEnvironmentVariable(Entry.Switch + "_EXPIRY_MS"), out int asked);
            if (asked > 0) expiry = asked;
            Buffer = new PressBuffer(new Forward(), new Sink(), expiry);
            Feedback.Open(Environment.GetEnvironmentVariable(Entry.Switch + "_PORT"));

            EventInfo input = root.GetType().GetEvent("WindowInput", Pub);
            EventInfo frame = treeType.GetEvent("ProcessFrame", Pub);
            if (input == null || frame == null)
            {
                Entry.Log("the engine has no WindowInput or ProcessFrame signal; the game runs without the buffer");
                return true;
            }
            input.AddEventHandler(root, Handler(input.EventHandlerType, nameof(OnInput)));
            frame.AddEventHandler(tree, Delegate.CreateDelegate(frame.EventHandlerType, typeof(Glue).GetMethod(nameof(OnFrame), BindingFlags.NonPublic | BindingFlags.Static)));
            Entry.Log("attached: held presses expire after " + Buffer.ExpiryMs + " ms; " + _game.Summary());
            return true;
        }

        static Delegate Handler(Type delegateType, string method)
        {
            MethodInfo target = typeof(Glue).GetMethod(method, BindingFlags.NonPublic | BindingFlags.Static);
            try { return Delegate.CreateDelegate(delegateType, target); }
            catch (ArgumentException)
            {
                // a runtime that will not bind (InputEvent) to (object): the same through a compiled expression
                ParameterInfo p = delegateType.GetMethod("Invoke").GetParameters()[0];
                var arg = System.Linq.Expressions.Expression.Parameter(p.ParameterType);
                var call = System.Linq.Expressions.Expression.Call(target, System.Linq.Expressions.Expression.Convert(arg, typeof(object)));
                return System.Linq.Expressions.Expression.Lambda(delegateType, call, arg).Compile();
            }
        }

        static bool Ours_(string action) => action.StartsWith("ui_", StringComparison.Ordinal) || action.StartsWith("mega_", StringComparison.Ordinal);

        // Emitted by the root window for every input event, before any node's handler sees it.
        static void OnInput(object ev)
        {
            if (ev == null || !_actionType.IsInstanceOfType(ev)) return;
            long t0 = Stopwatch.GetTimestamp();
            try
            {
                if (Ours.Remove(ev)) { Trace?.Add(_actionName.GetValue(ev) + (((bool)_actionPressed.GetValue(ev)) ? " down" : " up")); return; }
                string action = _actionName.GetValue(ev)?.ToString();
                if (action == null || !Ours_(action)) return;
                bool pressed = (bool)_actionPressed.GetValue(ev);
                if (Buffer.OnEvent(action, pressed, Environment.TickCount64))
                {
                    Trace?.Add(action + (pressed ? " down" : " up"));
                    return;
                }
                // Held or dropped: no handler of the game answers to this name, so the event passes through them unseen.
                _actionName.SetValue(ev, _heldName);
            }
            catch (Exception e) { Fail(e); }
            finally { _inputTicks += Stopwatch.GetTimestamp() - t0; _inputCalls++; }
        }

        static void OnFrame()
        {
            try
            {
                long now = Environment.TickCount64;
                Buffer.OnFrame(now);
                if (now - _lastStats < 30_000) return;
                _lastStats = now;
                if (_inputCalls == 0) return;
                Entry.Log("passed " + Buffer.Passed + ", held " + Buffer.HeldCount + " (delivered " + Buffer.Delivered + "), dropped " + Buffer.DroppedCount
                    + "; " + _inputCalls + " action events, " + (_inputTicks * 1_000_000 / Stopwatch.Frequency / _inputCalls) + " us each");
            }
            catch (Exception e) { Fail(e); }
        }

        static int _failures;
        static void Fail(Exception e)
        {
            if (_failures++ > 3) return;
            Entry.Log("error, presses pass through: " + (e is TargetInvocationException t && t.InnerException != null ? t.InnerException : e));
            if (_game != null) _game.Broken = true;
        }
    }

    /// <summary>The buzz: one datagram per drop to the host, which owns the vibrator. Nothing else leaves the process.</summary>
    static class Feedback
    {
        static System.Net.Sockets.UdpClient _udp;
        static System.Net.IPEndPoint _to;

        public static void Open(string port)
        {
            try
            {
                if (!int.TryParse(port, out int p) || p <= 0) return;
                _to = new System.Net.IPEndPoint(System.Net.IPAddress.Loopback, p);
                _udp = new System.Net.Sockets.UdpClient();
            }
            catch (Exception e) { Entry.Log("no feedback channel: " + e.Message); _udp = null; }
        }

        public static void Drop(int presses, string reason)
        {
            if (_udp == null) return;
            try
            {
                byte[] bytes = System.Text.Encoding.ASCII.GetBytes("drop " + presses + " " + reason);
                _udp.Send(bytes, bytes.Length, _to);
            }
            catch { _udp = null; }
        }
    }

    /// <summary>
    /// The game's state, read through its public members by name (Slay the Spire 2 v0.114; docs/direct/input-3.md lists
    /// each name and what it is read for).
    /// </summary>
    sealed class GameView : IGameView
    {
        const BindingFlags Pub = BindingFlags.Public | BindingFlags.Instance | BindingFlags.Static | BindingFlags.FlattenHierarchy;
        const string N = "MegaCrit.Sts2.Core.";
        public bool Broken;
        readonly List<string> _missing = new List<string>();
        readonly object _tree;
        readonly PropertyInfo _treePaused;
        readonly PropertyInfo _combat, _inProgress, _overOrEnding, _actionsDisabled;
        readonly PropertyInfo _room, _ui, _hand, _endButton, _enabled;
        readonly PropertyInfo _inCardPlay, _mode, _focusedHolder, _container, _peekButton, _peeking;
        readonly PropertyInfo _ngame, _transition, _inTransition;
        readonly MethodInfo _focusedWindow, _isCurrent, _childCount, _child, _queued, _instanceId, _valid;
        readonly PropertyInfo _overlays, _screenCount, _context, _controller, _directional, _run, _net, _netType;
        readonly Type _cardPlay;

        int _found;

        PropertyInfo P(Type t, string name)
        {
            PropertyInfo p = t?.GetProperty(name, Pub);
            if (p == null) _missing.Add((t?.Name ?? "?") + "." + name); else _found++;
            return p;
        }

        Type T(Assembly a, string name)
        {
            Type t = a.GetType(name, false);
            if (t == null) _missing.Add(name); else _found++;
            return t;
        }

        MethodInfo M(Type t, string name, params Type[] args)
        {
            if (t != null)
                foreach (MethodInfo m in t.GetMethods(Pub))
                {
                    if (m.Name != name || m.IsGenericMethodDefinition) continue;
                    ParameterInfo[] ps = m.GetParameters();
                    if (ps.Length != args.Length) continue;
                    bool same = true;
                    for (int i = 0; i < ps.Length; i++) same &= args[i] == null || ps[i].ParameterType == args[i];
                    if (same) { _found++; return m; }
                }
            _missing.Add((t?.Name ?? "?") + "." + name + "()");
            return null;
        }

        public GameView(Assembly godot, Assembly game, object tree)
        {
            _tree = tree;
            Type node = T(godot, "Godot.Node"), obj = T(godot, "Godot.GodotObject");
            _treePaused = P(tree.GetType(), "Paused");
            _childCount = M(node, "GetChildCount", typeof(bool));
            _child = M(node, "GetChild", typeof(int), typeof(bool));
            _queued = M(node, "IsQueuedForDeletion");
            _instanceId = M(obj, "GetInstanceId");
            _valid = M(obj, "IsInstanceValid", obj);

            Type combat = T(game, N + "Combat.CombatManager");
            _combat = P(combat, "Instance"); _inProgress = P(combat, "IsInProgress"); _overOrEnding = P(combat, "IsOverOrEnding");
            _actionsDisabled = P(combat, "PlayerActionsDisabled");
            Type room = T(game, N + "Nodes.Rooms.NCombatRoom");
            _room = P(room, "Instance"); _ui = P(room, "Ui");
            Type ui = T(game, N + "Nodes.Combat.NCombatUi");
            _hand = P(ui, "Hand"); _endButton = P(ui, "EndTurnButton");
            _enabled = P(T(game, N + "Nodes.GodotExtensions.NClickableControl"), "IsEnabled");
            Type hand = T(game, N + "Nodes.Combat.NPlayerHand");
            _inCardPlay = P(hand, "InCardPlay"); _mode = P(hand, "CurrentMode"); _focusedHolder = P(hand, "FocusedHolder");
            _container = P(hand, "CardHolderContainer"); _peekButton = P(hand, "PeekButton");
            _peeking = P(T(game, N + "Nodes.Combat.NPeekButton"), "IsPeeking");
            _cardPlay = T(game, N + "Nodes.Combat.NCardPlay");
            Type ngame = T(game, N + "Nodes.NGame");
            _ngame = P(ngame, "Instance"); _transition = P(ngame, "Transition");
            _focusedWindow = M(ngame, "IsGameFocusedWindow");
            _inTransition = P(T(game, N + "Nodes.NTransition"), "InTransition");
            Type overlays = T(game, N + "Nodes.Screens.Overlays.NOverlayStack");
            _overlays = P(overlays, "Instance"); _screenCount = P(overlays, "ScreenCount");
            Type context = T(game, N + "Nodes.Screens.ScreenContext.ActiveScreenContext");
            _context = P(context, "Instance");
            _isCurrent = M(context, "IsCurrent", new Type[] { null });
            Type controller = T(game, N + "Nodes.CommonUi.NControllerManager");
            _controller = P(controller, "Instance"); _directional = P(controller, "IsUsingDirectionalNavigation");
            Type run = T(game, N + "Runs.RunManager");
            _run = P(run, "Instance"); _net = P(run, "NetService");
            _netType = P(T(game, N + "Multiplayer.Game.INetGameService"), "Type");
            Broken = _missing.Count > 0;
        }

        public string Summary() => Broken
            ? "NOT ACTIVE, these names are not in this version of the game: " + string.Join(", ", _missing) + " (presses pass through untouched)"
            : "all " + _found + " names of the engine and the game found";

        public bool Play { get; private set; }
        public bool Busy { get; private set; }
        public long OpenId { get; private set; }
        public bool CardFocused { get; private set; }
        public bool CanSelect { get; private set; }
        public bool EndTurnOpen { get; private set; }
        public long HandKey { get; private set; }
        public long Frame => Glue.Frames();

        static bool B(PropertyInfo p, object target) => (bool)p.GetValue(target);

        int _errors;

        public bool Refresh()
        {
            if (Broken) return false;
            Play = false;
            try { return Read(); }
            catch (Exception e)
            {
                if (++_errors >= 3) Broken = true;
                Entry.Log("could not read the game's state" + (Broken ? "; the buffer is off for this run" : "") + ": "
                    + (e is TargetInvocationException t && t.InnerException != null ? t.InnerException.Message : e.Message));
                return false;
            }
        }

        bool Read()
        {
            object combat = _combat.GetValue(null);
            if (combat == null || !B(_inProgress, combat) || B(_overOrEnding, combat)) return true;
            object room = _room.GetValue(null);
            if (room == null) return true;
            object run = _run.GetValue(null);
            object net = run == null ? null : _net.GetValue(run);
            if (net == null || _netType.GetValue(net)?.ToString() != "Singleplayer") return true;
            object ngame = _ngame.GetValue(null);
            if (ngame == null || B(_inTransition, _transition.GetValue(ngame)) || !(bool)_focusedWindow.Invoke(null, null)) return true;
            if (B(_treePaused, _tree)) return true;
            object overlays = _overlays.GetValue(null);
            if (overlays != null && (int)_screenCount.GetValue(overlays) > 0) return true;
            if (!(bool)_isCurrent.Invoke(_context.GetValue(null), new[] { room })) return true;
            object controller = _controller.GetValue(null);
            if (controller == null || !B(_directional, controller)) return true;
            object ui = _ui.GetValue(room);
            object hand = ui == null ? null : _hand.GetValue(ui);
            if (hand == null || _mode.GetValue(hand)?.ToString() != "Play") return true;

            Busy = B(_inCardPlay, hand);
            OpenId = 0;
            if (Busy)
            {
                int n = (int)_childCount.Invoke(hand, new object[] { false });
                for (int i = n - 1; i >= 0; i--)
                {
                    object child = _child.Invoke(hand, new object[] { i, false });
                    if (child == null || !_cardPlay.IsInstanceOfType(child)) continue;
                    if (!(bool)_valid.Invoke(null, new[] { child }) || (bool)_queued.Invoke(child, null)) continue;
                    OpenId = (long)(ulong)_instanceId.Invoke(child, null);
                    break;
                }
            }
            CardFocused = _focusedHolder.GetValue(hand) != null;
            CanSelect = !B(_actionsDisabled, combat) && !B(_peeking, _peekButton.GetValue(hand));
            object button = _endButton.GetValue(ui);
            EndTurnOpen = button != null && B(_enabled, button);
            long key = 17;
            object container = _container.GetValue(hand);
            if (container != null)
            {
                int n = (int)_childCount.Invoke(container, new object[] { false });
                for (int i = 0; i < n; i++)
                    key = key * 31 + (long)(ulong)_instanceId.Invoke(_child.Invoke(container, new object[] { i, false }), null);
            }
            HandKey = key;
            Play = true;
            return true;
        }
    }
}
