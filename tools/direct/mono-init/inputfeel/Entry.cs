// Lanner Direct input buffer: switches, start-up and logging. GPLv3, ours; contains no game code.
namespace Lanner.Direct.InputFeel
{
    using System;
    using System.IO;
    using System.Reflection;
    using System.Runtime.InteropServices;
    using System.Threading;

    /// <summary>
    /// DROIDDECK_DIRECT_INPUT_BUFFER            1: on. Anything else: this assembly does nothing.
    /// DROIDDECK_DIRECT_INPUT_BUFFER_EXPIRY_MS  how long a held press stays valid (default 400, 50..1000).
    /// DROIDDECK_DIRECT_INPUT_BUFFER_PORT       a UDP port on 127.0.0.1 that gets "drop N reason" (the host's buzz).
    /// DROIDDECK_DIRECT_INPUT_BUFFER_LOG        a file that gets a copy of every line logged.
    /// </summary>
    public static class Entry
    {
        public const string Switch = "DROIDDECK_DIRECT_INPUT_BUFFER";
        static int _started;

        public static void Start()
        {
            try
            {
                if ((Environment.GetEnvironmentVariable(Switch) ?? "").Trim() != "1") return;
                Log("on: waiting for the game's assembly");
                AppDomain.CurrentDomain.AssemblyLoad += OnLoad;
                foreach (Assembly a in AppDomain.CurrentDomain.GetAssemblies()) Consider(a);
            }
            catch (Exception e) { Log("start failed, the game runs without the buffer: " + e); }
        }

        static void OnLoad(object sender, AssemblyLoadEventArgs args) => Consider(args.LoadedAssembly);

        static void Consider(Assembly assembly)
        {
            try
            {
                if (assembly.GetName().Name != "sts2" || Interlocked.Exchange(ref _started, 1) != 0) return;
                new Thread(() => Attach(assembly)) { IsBackground = true, Name = "lanner-inputfeel" }.Start();
            }
            catch (Exception e) { Log("could not start, the game runs without the buffer: " + e); }
        }

        /// <summary>Waits for the engine's main thread to be reachable, then attaches there. Gives up after two minutes.</summary>
        static void Attach(Assembly game)
        {
            try
            {
                for (int i = 0; i < 480; i++)
                {
                    Thread.Sleep(250);
                    Assembly godot = null;
                    foreach (Assembly a in AppDomain.CurrentDomain.GetAssemblies()) if (a.GetName().Name == "GodotSharp") godot = a;
                    var context = godot?.GetType("Godot.Dispatcher")?.GetProperty("SynchronizationContext")?.GetValue(null) as SynchronizationContext;
                    if (context == null) continue;
                    var done = new ManualResetEventSlim();
                    bool attached = false;
                    Assembly g = godot;
                    context.Post(_ => { try { attached = Glue.TryAttach(g, game); } catch (Exception e) { Log("attach failed: " + e); attached = true; } done.Set(); }, null);
                    if (!done.Wait(10_000)) continue;
                    if (attached) return;
                }
                Log("the engine's main loop did not come up; the game runs without the buffer");
            }
            catch (Exception e) { Log("attach failed, the game runs without the buffer: " + e); }
        }

        [DllImport("log", EntryPoint = "__android_log_write")]
        static extern unsafe int AndroidLogWrite(int priority, byte* tag, byte* text);

        static readonly byte[] Tag = System.Text.Encoding.UTF8.GetBytes("DirectInputFeel\0");
        static bool _logcat = OperatingSystem.IsAndroid();

        public static void Log(string line)
        {
            string text = "direct-inputfeel: " + line;
            try { Console.Error.WriteLine(text); } catch { }
            if (_logcat)
            {
                try
                {
                    byte[] bytes = System.Text.Encoding.UTF8.GetBytes(line + "\0");
                    unsafe { fixed (byte* t = Tag, b = bytes) AndroidLogWrite(4, t, b); }
                }
                catch { _logcat = false; }
            }
            try
            {
                string file = Environment.GetEnvironmentVariable(Switch + "_LOG");
                if (!string.IsNullOrEmpty(file)) File.AppendAllText(file, text + "\n");
            }
            catch { }
        }
    }
}
