// Coverage census without running the game: asks the runtime for the code of every method an assembly
// defines and of every closed method it names (methods of generic instantiations, generic method
// instantiations), with RuntimeHelpers.PrepareMethod. A method with usable precompiled code costs nothing;
// anything else goes through the JIT, and DOTNET_JitStdOutFile + DOTNET_JitDisasmSummary=1 lists it. No game
// code runs: PrepareMethod compiles, it does not call, and static constructors are not triggered by it.
// Run inside the game's own runtime folder (see census_static.sh). Usage: Prepare DIR MODE name.dll...
//   MODE: prepare | resolve (the same walk without PrepareMethod: the harness's own JIT noise)
using System;
using System.Collections.Generic;
using System.IO;
using System.Linq;
using System.Reflection;
using System.Runtime.CompilerServices;

static class Program
{
    static int Main(string[] args)
    {
        string dir = args[0];
        bool prepare = args[1] == "prepare";
        AppDomain.CurrentDomain.AssemblyResolve += (_, e) =>
        {
            string path = Path.Combine(dir, new AssemblyName(e.Name).Name + ".dll");
            return File.Exists(path) ? Assembly.LoadFrom(path) : null;
        };
        foreach (string name in args.Skip(2))
        {
            Assembly assembly = Assembly.LoadFrom(Path.Combine(dir, name));
            Module module = assembly.ManifestModule;
            int defs = 0, defsOpen = 0, defsNoBody = 0, refs = 0, refsOpen = 0, specs = 0, specsOpen = 0, failed = 0, unresolved = 0;
            var seen = new HashSet<(RuntimeMethodHandle, string)>();
            void One(MethodBase method, ref int done, ref int open)
            {
                if (method == null) return;
                Type owner = method.DeclaringType;
                if (method.ContainsGenericParameters || (owner != null && owner.ContainsGenericParameters)) { open++; return; }
                if (method.IsAbstract) { return; }
                var inst = (owner != null && owner.IsGenericType ? owner.GetGenericArguments() : Type.EmptyTypes)
                    .Concat(method.IsGenericMethod ? method.GetGenericArguments() : Type.EmptyTypes).ToArray();
                if (!seen.Add((method.MethodHandle, string.Join(",", inst.Select(t => t.TypeHandle.Value))))) return;
                done++;
                if (!prepare) return;
                try
                {
                    if (inst.Length > 0) RuntimeHelpers.PrepareMethod(method.MethodHandle, inst.Select(t => t.TypeHandle).ToArray());
                    else RuntimeHelpers.PrepareMethod(method.MethodHandle);
                }
                catch (Exception) { failed++; }
            }
            // table 0x06 MethodDef, 0x0A MemberRef, 0x2B MethodSpec; row counts are not exposed, so walk until a miss run
            foreach (var (table, kind) in new[] { (0x06, 0), (0x0A, 1), (0x2B, 2) })
            {
                int misses = 0;
                for (int row = 1; misses < 64; row++)
                {
                    MemberInfo member;
                    try { member = module.ResolveMember((table << 24) | row); misses = 0; }
                    catch (ArgumentOutOfRangeException) { misses++; continue; }
                    catch (ArgumentException) { if (table == 0x06) { misses++; } else { unresolved++; misses++; } continue; }
                    catch (Exception) { unresolved++; continue; }
                    if (member is not MethodBase method) continue;
                    if (kind == 0)
                    {
                        if (method.GetMethodBody() == null && (method.Attributes & MethodAttributes.PinvokeImpl) == 0) { defsNoBody++; continue; }
                        One(method, ref defs, ref defsOpen);
                    }
                    else if (kind == 1) One(method, ref refs, ref refsOpen);
                    else One(method, ref specs, ref specsOpen);
                }
            }
            Console.WriteLine($"{name}: mode={args[1]} defs={defs} defs_open_generic={defsOpen} defs_no_body={defsNoBody} " +
                              $"member_refs={refs} member_refs_open={refsOpen} method_specs={specs} method_specs_open={specsOpen} " +
                              $"prepare_failed={failed} unresolved={unresolved}");
        }
        return 0;
    }
}
