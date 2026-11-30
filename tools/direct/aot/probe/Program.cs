// AOT probe: every phase prints a marker line on stderr ("PROBE-PHASE <name>") so the runtime's own AOT log
// (MONO_LOG_MASK=aot, which logs "AOT: FOUND method ..." and "AOT NOT FOUND: ...") can be cut per phase.
using System;
using System.Collections.Generic;
using System.Linq;
using System.Reflection;
using System.Reflection.Emit;
using HarmonyLib;

public struct Vec { public float X, Y; public Vec(float x, float y) { X = x; Y = y; } }
public struct Card { public int Id; public double Cost; }

public static class Target
{
    public static int Compute(int a) { return a * 3 + 1; }
    public static Vec Move(Vec v) { return new Vec(v.X + 1, v.Y + 2); }
}

public static class Patches
{
    public static bool Prefix(ref int a) { a += 1; return true; }
    public static void Postfix(ref int __result) { __result *= 2; }
}

public static class Generic<T> { public static T Echo(T t) { return t; } public static List<T> Many(T t) { var l = new List<T>(); for (int i = 0; i < 4; i++) l.Add(t); return l; } }

static class Program
{
    static void Phase(string name) { Console.Out.WriteLine("PROBE-PHASE " + name); Console.Out.Flush(); }

    static int Main()
    {
        Run("plain", Plain); Run("generics-valuetype", Generics); Run("string-format", Format); Run("reflection-generic", Reflect);
        Run("dynamic-method", Dynamic); Run("alc-stream", AlcStream); Run("harmony", HarmonyPhase); Run("steady", Steady); Phase("end"); return 0;
    }
    static void Run(string name, Action a) { Phase(name); try { a(); } catch (Exception e) { Console.WriteLine("PHASE-FAILED " + name + ": " + e.GetType().Name + " " + e.Message.Split('\n')[0]); } }

    static void Plain() { int s = 0; for (int i = 0; i < 100; i++) s += Target.Compute(i); Console.WriteLine("plain " + s); }

    static void Generics()
    {
        var vl = new List<Vec>(); for (int i = 0; i < 50; i++) vl.Add(new Vec(i, -i));
        var dc = new Dictionary<int, Card>(); for (int i = 0; i < 20; i++) dc[i] = new Card { Id = i, Cost = i * 0.5 };
        double total = vl.Sum(v => v.X) + dc.Values.Where(c => c.Id % 2 == 0).Sum(c => c.Cost);
        Console.WriteLine("generics " + total);
    }

    static void Format() { Console.WriteLine(string.Format("{0:N2} {1} {2}", 1270.0, 50, DateTime.UnixEpoch.Year)); }

    static void Reflect()
    {
        var mi = typeof(Generic<>).MakeGenericType(typeof(Card)).GetMethod("Many");
        var made = (System.Collections.IList)mi.Invoke(null, new object[] { new Card { Id = 7 } });
        Console.WriteLine("reflected " + made.Count);
    }

    static void Dynamic()
    {
        var dm = new DynamicMethod("dyn", typeof(int), new[] { typeof(int) });
        var il = dm.GetILGenerator(); il.Emit(OpCodes.Ldarg_0); il.Emit(OpCodes.Ldc_I4, 5); il.Emit(OpCodes.Mul); il.Emit(OpCodes.Ret);
        var f = (Func<int, int>)dm.CreateDelegate(typeof(Func<int, int>));
        Console.WriteLine("dynamic " + f(4));
    }

    static void AlcStream()
    {
        // what MonoMod's ILGeneratorShim does inside Harmony: load an assembly image from a stream into a context
        var bytes = System.IO.File.ReadAllBytes(typeof(Program).Assembly.Location);
        var alc = new System.Runtime.Loader.AssemblyLoadContext("probe-alc", true);
        var asm = alc.LoadFromStream(new System.IO.MemoryStream(bytes));
        Console.WriteLine("alc " + asm.GetName().Name);
    }

    static void HarmonyPhase()
    {
        var h = new Harmony("probe");
        h.Patch(typeof(Target).GetMethod("Compute"), prefix: new HarmonyMethod(typeof(Patches).GetMethod("Prefix")),
                postfix: new HarmonyMethod(typeof(Patches).GetMethod("Postfix")));
        int patched = 0; for (int i = 0; i < 100; i++) patched += Target.Compute(i);
        Console.WriteLine("patched " + patched);
    }

    static void Steady()
    {
        long acc = 0; for (int i = 0; i < 100000; i++) acc += Target.Compute(i);
        var l2 = new List<Vec>(); for (int i = 0; i < 1000; i++) l2.Add(new Vec(i, i));
        Console.WriteLine("steady " + acc + " " + l2.Count);
    }
}
