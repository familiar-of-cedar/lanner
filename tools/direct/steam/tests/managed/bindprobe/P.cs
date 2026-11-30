// With the game's own managed folder (never copied into the repo): does the game's real Steam code bind to the
// Steamworks.NET.dll in that folder? Loads the game assembly and has the JIT compile every method of its types whose
// name mentions Steam, which resolves each type, method and field reference into Steamworks.NET (no Steam call is made).
//   dotnet bindprobe.dll FOLDER [ASSEMBLY]    (ASSEMBLY default sts2)
using System.Reflection;
using System.Runtime.CompilerServices;
using System.Runtime.Loader;
var dir = args[0];
var alc = new AssemblyLoadContext("game", false);
alc.Resolving += (c, n) => { var p = Path.Combine(dir, n.Name + ".dll"); return File.Exists(p) ? c.LoadFromAssemblyPath(p) : null; };
var sts2 = alc.LoadFromAssemblyPath(Path.Combine(dir, (args.Length > 1 ? args[1] : "sts2") + ".dll"));
int ok = 0, bad = 0, skip = 0; var errs = new SortedDictionary<string,int>();
foreach (var t in sts2.GetTypes())
{
    bool steamy = t.FullName.Contains("Steam");
    if (!steamy) continue;
    foreach (var m in t.GetMethods(BindingFlags.Public|BindingFlags.NonPublic|BindingFlags.Instance|BindingFlags.Static|BindingFlags.DeclaredOnly).Cast<MethodBase>().Concat(t.GetConstructors(BindingFlags.Public|BindingFlags.NonPublic|BindingFlags.Instance|BindingFlags.Static)))
    {
        if (m.IsAbstract || m.ContainsGenericParameters || m.DeclaringType.ContainsGenericParameters) { skip++; continue; }
        try { RuntimeHelpers.PrepareMethod(m.MethodHandle); ok++; }
        catch (Exception e) { bad++; var k = e.GetType().Name + ": " + e.Message.Split('\n')[0]; errs[k] = errs.GetValueOrDefault(k) + 1; }
    }
}
var sw = AppDomain.CurrentDomain.GetAssemblies().Concat(alc.Assemblies).Where(a => a.GetName().Name == "Steamworks.NET").Select(a => a.GetName().ToString() + " @ " + a.Location).Distinct();
Console.WriteLine($"JIT-prepared {ok} methods of the game's Steam types, {bad} failed, {skip} skipped; Steamworks.NET loaded: {string.Join("; ", sw)}");
foreach (var kv in errs.Take(10)) Console.WriteLine($"  {kv.Value}x {kv.Key}");

return bad == 0 ? 0 : 1;
