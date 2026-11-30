// Lanner Direct, mono-init in-engine probe. GPLv3, ours; test only, contains no game code, never packaged.
//
//   STARTUP_HOOKS=...:MonoInitProbe
//   MONOINIT_PROBE_STEPS="step;step;..."   the harness's steps (tools/direct/mono-init/harness/Program.cs)
//   MONOINIT_PROBE_WAIT=sts2               the assembly to wait for before anything
//   MONOINIT_PROBE_DELAY_MS=4000           how long after that assembly loads (the game is at its own dialog by then)
//
// The steps run on the engine's main thread (posted to GodotSharp's synchronisation context), one after the other;
// a step that returns a Task is awaited. Every result is one line on stderr starting with "monoinit-probe:".
using System;
using System.Reflection;
using System.Threading;
using System.Threading.Tasks;
using Lanner.Direct.MonoInit;

internal static class StartupHook
{
    static int _started;

    public static void Initialize()
    {
        try
        {
            string steps = Environment.GetEnvironmentVariable("MONOINIT_PROBE_STEPS");
            if (string.IsNullOrEmpty(steps)) return;
            string wait = Environment.GetEnvironmentVariable("MONOINIT_PROBE_WAIT") ?? "sts2";
            Say("runtime " + (Type.GetType("Mono.RuntimeStructs", false) != null ? "Mono" : "CoreCLR") + " "
                + System.Runtime.InteropServices.RuntimeInformation.FrameworkDescription + "; waiting for " + wait);
            AppDomain.CurrentDomain.AssemblyLoad += (s, a) =>
            {
                if (a.LoadedAssembly.GetName().Name == wait && Interlocked.Exchange(ref _started, 1) == 0)
                    new Thread(() => Later(steps)) { IsBackground = true, Name = "monoinit-probe" }.Start();
            };
        }
        catch (Exception e) { Say("could not start: " + e); }
    }

    static void Say(string line) { Console.Error.WriteLine("monoinit-probe: " + line); Console.Error.Flush(); }

    static void Later(string steps)
    {
        try
        {
            int.TryParse(Environment.GetEnvironmentVariable("MONOINIT_PROBE_DELAY_MS") ?? "4000", out int delay);
            Thread.Sleep(delay);
            Type dispatcher = Assembly.Load(new AssemblyName("GodotSharp")).GetType("Godot.Dispatcher", true);
            var context = (SynchronizationContext)dispatcher.GetProperty("SynchronizationContext").GetValue(null);
            context.Post(async _ => await RunAll(steps), null);
        }
        catch (Exception e) { Say("could not reach the engine's main thread: " + e); Say("done, -1 step(s) threw"); }
    }

    static async Task RunAll(string steps)
    {
        int failed = 0;
        foreach (string step in steps.Split(';', StringSplitOptions.RemoveEmptyEntries))
        {
            try
            {
                if (Program.Run(step) is Task task) await task;
                Say("step " + step + ": ok");
            }
            catch (Exception e)
            {
                failed++;
                Say("step " + step + ": THREW " + Program.Chain(e));
                if (Environment.GetEnvironmentVariable("HARNESS_STACK") == "1") Say(e.ToString());
            }
        }
        Say("done, " + failed + " step(s) threw");
    }
}
