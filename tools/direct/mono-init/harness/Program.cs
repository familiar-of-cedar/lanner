// Lanner Direct, mono-init harness. GPLv3, ours; contains no game code.
//
//   MonoInitHarness --dir FOLDER step [step ...]
//
// Assemblies are resolved by simple name from FOLDER (and from the folders of --dir given again). Steps run in the
// order given; each prints "ok" or what it threw (the whole inner-exception chain), and the exit code is the number
// of steps that threw.
//
//   cctor:ASM|TYPE                 RuntimeHelpers.RunClassConstructor(TYPE)
//   new:ASM|TYPE                   Activator.CreateInstance(TYPE)
//   call:ASM|TYPE|METHOD           invoke a static method, every parameter null/default
//   init-first:ASM|REGISTRY|DB|METHOD|T1,T2,...
//                                  call DB.METHOD(Type[]) with REGISTRY.All reordered so that T1,T2,... (simple
//                                  names) come first: "what if these had been registered before everything else"
//   plan:ASM|REGISTRY|DB           print what the pre-init would do with REGISTRY.All (ModelOrder.Compute): every
//                                  listed type whose static constructor reads DB, what it asks for, the new order
//   prime:ASM|REGISTRY|DB|FIELD    set DB's private static Type[] FIELD to a copy of REGISTRY.All: outside the engine
//                                  the game's own getter for that cache cannot run (it wants the mod manager), and
//                                  for a game without mods this is what it would compute
//   scan:ASM|REGISTRY|DB|FILE      the sibling scan: one tab-separated line per type of ASM that has a static
//                                  constructor: beforefieldinit or not, listed in REGISTRY or not, whether the
//                                  constructor reads DB (and which listed types it asks for), and the other types
//                                  of ASM whose static members it uses directly
//   cctors:ASM|FILE                the sibling sweep: run the static constructor of every type of ASM now
//                                  (RuntimeHelpers.RunClassConstructor) and write one line per type that threw,
//                                  with the innermost exception; "which static constructors cannot run this early?"
//   flags:ASM|TYPE                 print whether TYPE is beforefieldinit and has a static constructor
//   order:ASM|REGISTRY|FILE        write REGISTRY.All (full names, one per line) to FILE
//   fingerprint:ASM|DB|FILE        write every static IEnumerable property of DB (and the registry dictionary
//                                  order) to FILE as text, for comparing two runs
using System;
using System.Collections;
using System.Collections.Generic;
using System.IO;
using System.Linq;
using System.Reflection;
using System.Runtime.CompilerServices;
using System.Runtime.InteropServices;
using System.Runtime.Loader;
using System.Text;

namespace Lanner.Direct.MonoInit
{
    public static class Program
    {
        static readonly List<string> Dirs = new List<string>();

        public static int Main(string[] args)
        {
            bool mono = Type.GetType("Mono.RuntimeStructs") != null;
            Console.WriteLine("harness: runtime " + (mono ? "Mono" : "CoreCLR") + ", " + RuntimeInformation.FrameworkDescription
                + ", corelib " + (typeof(object).Assembly.GetCustomAttribute<AssemblyInformationalVersionAttribute>()?.InformationalVersion ?? "?"));
            AssemblyLoadContext.Default.Resolving += (alc, name) =>
            {
                foreach (string d in Dirs)
                {
                    string p = Path.Combine(d, name.Name + ".dll");
                    if (File.Exists(p)) return alc.LoadFromAssemblyPath(Path.GetFullPath(p));
                }
                return null;
            };
            int failed = 0;
            for (int i = 0; i < args.Length; i++)
            {
                if (args[i] == "--dir") { Dirs.Add(args[++i]); continue; }
                string step = args[i];
                try
                {
                    // a step that calls an async method waits for it here (the in-engine probe awaits instead)
                    if (Run(step) is System.Threading.Tasks.Task task) task.GetAwaiter().GetResult();
                    Console.WriteLine("step " + step + ": ok");
                }
                catch (Exception e)
                {
                    failed++;
                    Console.WriteLine("step " + step + ": THREW " + Chain(e));
                    if (Environment.GetEnvironmentVariable("HARNESS_STACK") == "1") Console.WriteLine(e);
                }
            }
            Console.WriteLine("harness: done, " + failed + " step(s) threw");
            Console.Out.Flush();
            return failed;
        }

        public static string Chain(Exception e)
        {
            var sb = new StringBuilder();
            for (Exception x = e; x != null; x = x.InnerException)
                sb.Append(sb.Length == 0 ? "" : " ---> ").Append(x.GetType().FullName).Append(": ").Append(x.Message);
            return sb.ToString();
        }

        static Type T(string asm, string type) => Assembly.Load(new AssemblyName(asm)).GetType(type, true);

        /// <summary>Performs one step; returns what a called method returned (a Task for an async one), else null.</summary>
        public static object Run(string step)
        {
            object result = null;
            int colon = step.IndexOf(':');
            string verb = step.Substring(0, colon);
            string[] a = step.Substring(colon + 1).Split('|');
            switch (verb)
            {
                case "cctor":
                    RuntimeHelpers.RunClassConstructor(T(a[0], a[1]).TypeHandle);
                    break;
                case "new":
                    Activator.CreateInstance(T(a[0], a[1]));
                    break;
                case "call":
                {
                    MethodInfo m = Static(T(a[0], a[1]), a[2]);
                    result = m.Invoke(null, m.GetParameters().Select(p => p.ParameterType.IsValueType ? Activator.CreateInstance(p.ParameterType) : null).ToArray());
                    break;
                }
                case "init-first":
                {
                    Type[] all = Registry(T(a[0], a[1])).ToArray();
                    var first = new HashSet<string>(a[4].Split(','));
                    Type[] order = all.Where(t => first.Contains(t.Name)).Concat(all.Where(t => !first.Contains(t.Name))).ToArray();
                    Console.WriteLine("  " + order.Length + " types, " + all.Count(t => first.Contains(t.Name)) + " moved to the front");
                    Static(T(a[0], a[2]), a[3]).Invoke(null, new object[] { order });
                    break;
                }
                case "prime":
                    T(a[0], a[2]).GetField(a[3], BindingFlags.Static | BindingFlags.NonPublic | BindingFlags.Public)
                        .SetValue(null, Registry(T(a[0], a[1])).ToArray());
                    break;
                case "cctors":
                {
                    Assembly asm = Assembly.Load(new AssemblyName(a[0]));
                    Type[] types;
                    try { types = asm.GetTypes(); }
                    catch (ReflectionTypeLoadException e) { types = e.Types.Where(t => t != null).ToArray(); }
                    int ran = 0, threw = 0;
                    using (var w = new StreamWriter(a[1], false))
                    {
                        foreach (Type t in types.OrderBy(t => t.FullName, StringComparer.Ordinal))
                        {
                            if (t.ContainsGenericParameters || t.TypeInitializer == null) continue;
                            w.WriteLine("run\t" + t.FullName);   // written first: a native crash leaves the culprit as the last line
                            w.Flush();
                            ran++;
                            try { RuntimeHelpers.RunClassConstructor(t.TypeHandle); }
                            catch (Exception e)
                            {
                                threw++;
                                Exception inner = e;
                                while (inner.InnerException != null) inner = inner.InnerException;
                                w.WriteLine("THREW\t" + t.FullName + "\t" + inner.GetType().FullName + ": " + inner.Message.Replace('\n', ' '));
                            }
                        }
                        w.WriteLine("done\t" + ran + " static constructors run, " + threw + " threw");
                    }
                    Console.WriteLine("  " + ran + " static constructors run, " + threw + " threw");
                    break;
                }
                case "scan":
                {
                    Assembly asm = Assembly.Load(new AssemblyName(a[0]));
                    Type[] all = Registry(T(a[0], a[1])).ToArray();
                    var listed = new HashSet<Type>(all);
                    Type db = T(a[0], a[2]);
                    Type[] types;
                    try { types = asm.GetTypes(); }
                    catch (ReflectionTypeLoadException e) { types = e.Types.Where(t => t != null).ToArray(); }
                    var lines = new List<string> { "type\tbeforefieldinit\tlisted\treads_db\tneeds\tuses_statics_of" };
                    int n = 0, bfi = 0, reads = 0;
                    foreach (Type t in types.OrderBy(t => t.FullName, StringComparer.Ordinal))
                    {
                        ConstructorInfo cctor = t.TypeInitializer;
                        if (cctor == null) continue;
                        n++;
                        bool b = (t.Attributes & TypeAttributes.BeforeFieldInit) != 0;
                        if (b) bfi++;
                        Lanner.Direct.PreInit.EagerType e = Lanner.Direct.PreInit.ModelOrder.Examine(t, db, all);
                        if (e != null) reads++;
                        var uses = new SortedSet<string>(StringComparer.Ordinal);
                        try
                        {
                            Type[] ta = t.IsGenericType ? t.GetGenericArguments() : null;
                            foreach (var r in Lanner.Direct.PreInit.IlReader.Tokens(cctor.GetMethodBody()?.GetILAsByteArray()))
                            {
                                if (r.Kind == Lanner.Direct.PreInit.IlReader.Kind.Type) continue;
                                MemberInfo m;
                                try { m = cctor.Module.ResolveMember(r.Token, ta, null); } catch { continue; }
                                Type o = m?.DeclaringType;
                                if (o == null || o == t || o.Assembly != asm && o.Assembly.GetName().Name != "GodotSharp") continue;
                                bool st = m is FieldInfo f ? f.IsStatic : m is MethodBase mb && mb.IsStatic;
                                if (st) uses.Add((o.IsGenericType ? o.GetGenericTypeDefinition() : o).FullName + "." + m.Name);
                            }
                        }
                        catch { }
                        lines.Add(t.FullName + "\t" + (b ? "bfi" : "precise") + "\t" + (listed.Contains(t) ? "listed" : "-") + "\t"
                            + (e == null ? "-" : e.NeedsUnknown ? "reads+unknown" : "reads") + "\t"
                            + (e == null ? "" : string.Join(",", e.Needs.Select(x => x.Name))) + "\t" + string.Join(",", uses));
                    }
                    File.WriteAllLines(a[3], lines);
                    Console.WriteLine("  " + n + " types with a static constructor, " + bfi + " beforefieldinit, " + reads + " read " + db.Name);
                    break;
                }
                case "plan":
                {
                    Type[] all = Registry(T(a[0], a[1])).ToArray();
                    Lanner.Direct.PreInit.Plan plan = Lanner.Direct.PreInit.ModelOrder.Compute(all, T(a[0], a[2]));
                    Console.WriteLine("  root " + plan.Root.FullName + ", " + plan.Categories + " categories, changed=" + plan.Changed);
                    foreach (var e in plan.Eager)
                        Console.WriteLine("  eager " + Lanner.Direct.PreInit.ModelOrder.CategoryOf(e.Type, plan.Root).Name + " " + e.Type.FullName
                            + " needs " + string.Join(",", e.Needs.Select(n => Lanner.Direct.PreInit.ModelOrder.CategoryOf(n, plan.Root).Name + ":" + n.Name))
                            + (e.NeedsUnknown ? " +unknown" : ""));
                    foreach (string note in plan.Notes) Console.WriteLine("  note " + note);
                    Console.WriteLine("  categories now: " + string.Join(" ", plan.Order.Select(t => Lanner.Direct.PreInit.ModelOrder.CategoryOf(t, plan.Root).Name).Distinct()));
                    Console.WriteLine("  categories was: " + string.Join(" ", all.Select(t => Lanner.Direct.PreInit.ModelOrder.CategoryOf(t, plan.Root).Name).Distinct()));
                    break;
                }
                case "flags":
                {
                    Type t = T(a[0], a[1]);
                    Console.WriteLine("  " + t.FullName + ": beforefieldinit=" + ((t.Attributes & TypeAttributes.BeforeFieldInit) != 0)
                        + " cctor=" + (t.TypeInitializer != null));
                    break;
                }
                case "order":
                    File.WriteAllLines(a[2], Registry(T(a[0], a[1])).Select(t => t.FullName));
                    break;
                case "fingerprint":
                    File.WriteAllText(a[2], Fingerprint(T(a[0], a[1])));
                    break;
                default:
                    throw new ArgumentException("unknown step " + verb);
            }
            return result;
        }

        static MethodInfo Static(Type t, string name) =>
            t.GetMethods(BindingFlags.Static | BindingFlags.Public | BindingFlags.NonPublic).First(m => m.Name == name && !m.IsGenericMethodDefinition);

        static IReadOnlyList<Type> Registry(Type registry) =>
            (IReadOnlyList<Type>)registry.GetProperty("All", BindingFlags.Static | BindingFlags.Public).GetValue(null);

        // Every static property of the type that yields a sequence, element by element, in the order the type gives
        // them; private static dictionaries too (their enumeration order is the order things were registered in).
        static string Fingerprint(Type db)
        {
            var sb = new StringBuilder();
            const BindingFlags F = BindingFlags.Static | BindingFlags.Public | BindingFlags.NonPublic | BindingFlags.DeclaredOnly;
            foreach (PropertyInfo p in db.GetProperties(F).OrderBy(p => p.Name, StringComparer.Ordinal))
            {
                if (p.GetIndexParameters().Length != 0) continue;
                if (p.PropertyType.IsPrimitive || p.PropertyType == typeof(string))
                {
                    // a plain value (a count, a hash)
                    sb.Append("## value ").Append(p.Name).Append('\n');
                    try { sb.Append("  ").Append(p.GetValue(null)).Append('\n'); }
                    catch (Exception e) { sb.Append("  THREW ").Append((e.InnerException ?? e).GetType().Name).Append('\n'); }
                    continue;
                }
                if (!typeof(IEnumerable).IsAssignableFrom(p.PropertyType)) continue;
                sb.Append("## property ").Append(p.Name).Append('\n');
                try { Dump(sb, (IEnumerable)p.GetValue(null)); }
                catch (Exception e) { sb.Append("  THREW ").Append((e.InnerException ?? e).GetType().Name).Append('\n'); }
            }
            foreach (FieldInfo f in db.GetFields(F).OrderBy(f => f.Name, StringComparer.Ordinal))
            {
                if (!typeof(IDictionary).IsAssignableFrom(f.FieldType)) continue;
                sb.Append("## field ").Append(f.Name).Append('\n');
                var d = (IDictionary)f.GetValue(null);
                if (d != null) foreach (DictionaryEntry e in d) sb.Append("  ").Append(One(e.Key)).Append(" = ").Append(One(e.Value)).Append('\n');
            }
            return sb.ToString();
        }

        static void Dump(StringBuilder sb, IEnumerable seq)
        {
            if (seq == null) { sb.Append("  null\n"); return; }
            foreach (object o in seq) sb.Append("  ").Append(One(o)).Append('\n');
        }

        static string One(object o)
        {
            if (o == null) return "null";
            if (o is Type t) return t.FullName;
            if (o is string s) return s;
            Type ot = o.GetType();
            // an object that overrides ToString says what it is; otherwise its type does (model instances)
            MethodInfo ts = ot.GetMethod("ToString", Type.EmptyTypes);
            string text = ts != null && ts.DeclaringType != typeof(object) && ts.DeclaringType != typeof(ValueType) ? o.ToString() : null;
            // drop a trailing "(123456)": some ToString() add the object's identity hash, which differs run to run
            if (text != null) text = System.Text.RegularExpressions.Regex.Replace(text, @" \(-?\d+\)$", "");
            return ot.FullName + (text != null && text != ot.FullName ? " [" + text + "]" : "");
        }
    }
}
