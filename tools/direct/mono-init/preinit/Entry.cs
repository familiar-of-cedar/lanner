// Lanner Direct pre-init. GPLv3, ours; contains no game code.
using System;
using System.Collections.Generic;
using System.IO;
using System.Reflection;
using System.Runtime.InteropServices;

namespace Lanner.Direct.PreInit
{
    /// <summary>
    /// What the startup hook does. Never throws: an exception out of a startup hook stops the runtime.
    ///
    /// DROIDDECK_DIRECT_PREINIT   unset or 1: act on Mono, do nothing on CoreCLR.  0: do nothing.
    ///                            dry: on Mono, work out and log the order but leave the list alone.
    ///                            force: act on any runtime (tests: shows the reorder is harmless on CoreCLR).
    /// DROIDDECK_DIRECT_PREINIT_SPEC   "assembly|registry type|database type" replacing the built-in target (tests).
    /// DROIDDECK_DIRECT_PREINIT_LOG    a file that gets a copy of every line logged.
    /// </summary>
    public static class Entry
    {
        public const string Switch = "DROIDDECK_DIRECT_PREINIT";

        /// <summary>Slay the Spire 2: the source-generated list of model types and the database filled from it.</summary>
        public static readonly RegistrySpec Sts2 = new RegistrySpec
        {
            Assembly = "sts2",
            RegistryType = "MegaCrit.Sts2.Core.Models.AbstractModelSubtypes",
            DbType = "MegaCrit.Sts2.Core.Models.ModelDb",
        };

        static readonly object Gate = new object();
        static List<RegistrySpec> _pending;
        static bool _dry;

        public static bool IsMono => Type.GetType("Mono.RuntimeStructs", false) != null;

        public static void Start()
        {
            try
            {
                string sw = (Environment.GetEnvironmentVariable(Switch) ?? "").Trim().ToLowerInvariant();
                bool mono = IsMono;
                if (sw == "0" || sw == "off")
                {
                    Log("disabled by " + Switch + "=" + sw);
                    return;
                }
                if (!mono && sw != "force")
                {
                    Log("CoreCLR: nothing to do");
                    return;
                }
                _dry = sw == "dry";
                var specs = new List<RegistrySpec>();
                string custom = Environment.GetEnvironmentVariable(Switch + "_SPEC");
                if (!string.IsNullOrEmpty(custom))
                {
                    foreach (string one in custom.Split(';', StringSplitOptions.RemoveEmptyEntries))
                    {
                        string[] p = one.Split('|');
                        if (p.Length == 3) specs.Add(new RegistrySpec { Assembly = p[0], RegistryType = p[1], DbType = p[2] });
                        else Log("ignoring malformed " + Switch + "_SPEC entry '" + one + "'");
                    }
                }
                else specs.Add(Sts2);
                Log((mono ? "Mono" : "forced on CoreCLR") + (_dry ? ", dry run" : "") + ": waiting for " + string.Join(", ", specs.ConvertAll(s => s.Assembly)));
                Log(SortProbe());
                lock (Gate) _pending = specs;
                AppDomain.CurrentDomain.AssemblyLoad += OnLoad;
                foreach (Assembly a in AppDomain.CurrentDomain.GetAssemblies()) Consider(a);
            }
            catch (Exception e)
            {
                Log("start failed, continuing without the fix: " + e);
            }
        }

        /// <summary>
        /// One line for the lab, nothing more: the game sorts some of its lists (all relics, all potions) by id with the
        /// culture-sensitive string comparer, and ids contain '_'. With ICU '_' sorts before letters ("POT_OF" before
        /// "POTION_OF", as on the desktop); in invariant-globalization mode the comparison is ordinal and it is the other
        /// way round, which would give a phone other list orders than a desktop for the same seed.
        /// </summary>
        static string SortProbe()
        {
            try
            {
                int c = System.Globalization.CultureInfo.InvariantCulture.CompareInfo.Compare("POT_OF", "POTION_OF");
                return "string order check: \"POT_OF\" sorts " + (c < 0 ? "before" : "after") + " \"POTION_OF\" ("
                    + (c < 0 ? "ICU collation, as on the desktop" : "ordinal: NOT as on the desktop, relic and potion lists will be ordered differently") + ")";
            }
            catch (Exception e) { return "string order check failed: " + e.GetType().Name; }
        }

        static void OnLoad(object sender, AssemblyLoadEventArgs args)
        {
            Consider(args.LoadedAssembly);
        }

        static void Consider(Assembly assembly)
        {
            try
            {
                string name = assembly.GetName().Name;
                RegistrySpec spec = null;
                lock (Gate)
                {
                    if (_pending == null) return;
                    int i = _pending.FindIndex(s => string.Equals(s.Assembly, name, StringComparison.OrdinalIgnoreCase));
                    if (i < 0) return;
                    spec = _pending[i];
                    _pending.RemoveAt(i);
                    if (_pending.Count == 0)
                    {
                        _pending = null;
                        AppDomain.CurrentDomain.AssemblyLoad -= OnLoad;
                    }
                }
                ModelOrder.Apply(assembly, spec, Log, _dry);
            }
            catch (Exception e)
            {
                Log("failed on " + assembly + ", continuing without the fix: " + e);
            }
        }

        // ---- logging: stderr (the engine's log on the desktop), logcat on Android, and a file when asked ----

        // Pointers only, so the call needs no marshalling support from the runtime (Mono keeps that in a component).
        [DllImport("log", EntryPoint = "__android_log_write")]
        static extern unsafe int AndroidLogWrite(int priority, byte* tag, byte* text);

        static readonly byte[] Tag = System.Text.Encoding.UTF8.GetBytes("DirectPreInit\0");

        static bool _logcat = OperatingSystem.IsAndroid();

        public static void Log(string line)
        {
            string text = "direct-preinit: " + line;
            try { Console.Error.WriteLine(text); } catch { }
            if (_logcat)
            {
                try
                {
                    byte[] bytes = System.Text.Encoding.UTF8.GetBytes(line + "\0");
                    unsafe
                    {
                        fixed (byte* t = Tag, b = bytes) AndroidLogWrite(4 /* ANDROID_LOG_INFO */, t, b);
                    }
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
