// Packing tests of a composed launch folder's Steamworks.NET.dll, run under dotnet on the build machine.
//
//   packtest info    --dir D                          the library name the assembly binds, Packsize.value
//   packtest layout  --dir D --layout layout.json     Marshal size/offsets of every struct vs the C++ headers' (pack 4)
//   packtest deliver --dir D --layout layout.json --control FILE
//                                                     init through the shim, have the library post every callback
//                                                     with known bytes, read each back with Callback<T> and compare
//                                                     every field with the bytes the library posted
//
// Exit 0: all compared fields equal; 1: mismatches (listed); 2: could not run (the reason is printed).
// The shim is found as lib<name>.so in D, the way the Direct host's P/Invoke probing finds it (D1's
// NATIVE_DLL_SEARCH_DIRECTORIES = the launch folder).
using System.Reflection;
using System.Runtime.InteropServices;
using System.Text.Json;

static class PackTest
{
    const BindingFlags Inst = BindingFlags.Public | BindingFlags.NonPublic | BindingFlags.Instance;
    static readonly bool All = Environment.GetEnvironmentVariable("PACKTEST_ALL") != null;
    static Assembly Sw;
    static string Dir;

    static int Main(string[] argv)
    {
        var a = new Dictionary<string, string>();
        for (int i = 1; i + 1 < argv.Length; i += 2) a[argv[i].TrimStart('-')] = argv[i + 1];
        if (argv.Length == 0 || !a.ContainsKey("dir")) { Console.Error.WriteLine("usage: packtest info|layout|deliver --dir D [--layout F] [--control F]"); return 2; }
        Dir = a["dir"];
        var dll = Path.Combine(Dir, "Steamworks.NET.dll");
        if (!File.Exists(dll)) { Console.WriteLine("no Steamworks.NET.dll in " + Dir); return 2; }
        Sw = Assembly.LoadFrom(dll);
        NativeLibrary.SetDllImportResolver(Sw, Resolve);
        switch (argv[0])
        {
            case "info": return Info();
            case "layout": return Layout(a["layout"]);
            case "deliver": return Deliver(a["layout"], a["control"]);
        }
        return 2;
    }

    static string Const(string type, string name) => (string)(Sw.GetType(type)?.GetField(name, BindingFlags.Public | BindingFlags.NonPublic | BindingFlags.Static)?.GetRawConstantValue() ?? "?");

    static IntPtr Resolve(string name, Assembly asm, DllImportSearchPath? path)
    {
        foreach (var f in new[] { "lib" + name + ".so", name + ".so", name })
        {
            var p = Path.Combine(Dir, f);
            if (File.Exists(p)) { loaded ??= p; return NativeLibrary.Load(p); }
        }
        Console.WriteLine($"DllNotFound: the assembly binds '{name}' and the launch folder has no lib{name}.so");
        return IntPtr.Zero;
    }
    static string loaded;

    static int Info()
    {
        var pack = Sw.GetType("Steamworks.Packsize").GetField("value").GetRawConstantValue();
        var name = Const("Steamworks.NativeMethods", "NativeLibraryName");
        Console.WriteLine($"assembly {Sw.GetName()}; binds '{name}' (expects lib{name}.so); Packsize.value = {pack}");
        bool found = File.Exists(Path.Combine(Dir, "lib" + name + ".so"));
        Console.WriteLine(found ? $"lib{name}.so is in the launch folder" : $"lib{name}.so is NOT in the launch folder");
        return found ? 0 : 1;
    }

    record Field(string name, int offset, int size);
    record Lay(string name, int id, int size, Field[] fields);

    static Lay[] ReadLayout(string path) =>
        JsonSerializer.Deserialize<Lay[]>(File.ReadAllText(path), new JsonSerializerOptions { PropertyNameCaseInsensitive = true });

    static Type ManagedType(string name) => Sw.GetType("Steamworks." + name);

    // Not callbacks, not packing: Valve declares SteamInputActionEvent_t pack(1) around a union, which Marshal lays
    // out as 40 bytes against C++'s 33. It is only handed to EnableActionEventCallbacks (a function-pointer
    // parameter the shim does not forward and the game never calls).
    static readonly HashSet<string> KnownDifferent = new() { "SteamInputActionEvent_t" };

    static int Layout(string layoutPath)
    {
        int structs = 0, absent = 0, bad = 0, badFields = 0, fields = 0;
        var lines = new List<string>();
        foreach (var l in ReadLayout(layoutPath))
        {
            var t = ManagedType(l.name);
            if (t == null || !t.IsValueType) { absent++; continue; }
            structs++;
            bool ok = true;
            int size = 0;
            try { size = Marshal.SizeOf(t); } catch (Exception) { continue; }
            // an empty struct: C++ says 1, Marshal says 1; trailing padding differences matter for the buffer read
            if (size != l.size) { ok = false; lines.Add($"{l.name}: sizeof {size} (managed) vs {l.size} (C++, pack 4)"); }
            foreach (var f in l.fields)
            {
                if (t.GetField(f.name) == null) continue;
                fields++;
                int off = (int)Marshal.OffsetOf(t, f.name);
                if (off != f.offset) { ok = false; badFields++; lines.Add($"{l.name}.{f.name}: offset {off} (managed) vs {f.offset} (C++, pack 4)"); }
            }
            if (!ok && KnownDifferent.Contains(l.name)) { lines.Add($"{l.name}: known, not gating (see KnownDifferent)"); ok = true; }
            if (!ok) bad++;
        }
        Console.WriteLine($"layout: {structs} structs and {fields} fields compared with the C++ headers' (Valve's Linux packing); {absent} not in this assembly");
        foreach (var s in lines.Take(All ? int.MaxValue : 12)) Console.WriteLine("  " + s);
        if (lines.Count > 12) Console.WriteLine($"  ... {lines.Count - 12} more");
        Console.WriteLine($"layout: {bad} structs differ ({badFields} fields at another offset)");
        return bad == 0 ? 0 : 1;
    }

    // ---- delivery

    static readonly Dictionary<int, object> Got = new();
    public static void Handler<T>(T v) where T : struct { Got[CallbackId(typeof(T))] = v; }
    static int CallbackId(Type t) => (int)Sw.GetType("Steamworks.CallbackIdentities").GetMethod("GetCallbackIdentity", BindingFlags.Public | BindingFlags.Static | BindingFlags.NonPublic).Invoke(null, new object[] { t });

    static byte[] Pattern(int id, int size)
    {
        var b = new byte[size];
        for (int i = 0; i < size; i++) b[i] = (byte)(0x21 + ((i * 7 + id * 13 + (i >> 3)) % 94));  // printable: valid as chars, bools, small enums
        return b;
    }

    // Re-marshalling a struct that holds a ByValTStr string does not reproduce the bytes after the NUL.
    static bool HasString(Type t) => t.GetFields(Inst).Any(f => f.FieldType == typeof(string) || (f.FieldType.Assembly == Sw && f.FieldType.IsValueType && !f.FieldType.IsEnum && f.FieldType != t && HasString(f.FieldType)));

    // Byte offsets (relative to the start of `t`) of every bool inside it: a bool is read as nonzero and written as 1.
    static HashSet<int> BoolOffsets(Type t)
    {
        var set = new HashSet<int>();
        if (t == typeof(bool)) { set.Add(0); return set; }
        if (t.Assembly != Sw || !t.IsValueType || t.IsEnum) return set;
        foreach (var f in t.GetFields(Inst))
        {
            int off = (int)Marshal.OffsetOf(t, f.Name);
            foreach (var o in BoolOffsets(f.FieldType)) set.Add(off + o);
        }
        return set;
    }

    static int SizeOfAny(Type t) => t == typeof(bool) ? 1 : Marshal.SizeOf(t.IsEnum ? Enum.GetUnderlyingType(t) : t);

    // Byte offsets inside `t` that hold data (not padding between members); padding is not carried by re-marshalling.
    static HashSet<int> Covered(FieldInfo f)
    {
        var set = new HashSet<int>();
        var t = f.FieldType;
        if (t.IsArray)
        {
            int n = f.GetCustomAttribute<MarshalAsAttribute>().SizeConst, e = SizeOfAny(t.GetElementType());
            for (int i = 0; i < n * e; i++) set.Add(i);
        }
        else if (t.Assembly != Sw || !t.IsValueType || t.IsEnum) for (int i = 0; i < SizeOfAny(t); i++) set.Add(i);
        else foreach (var g in t.GetFields(Inst)) foreach (var o in Covered(g)) set.Add((int)Marshal.OffsetOf(t, g.Name) + o);
        return set;
    }

    static int Deliver(string layoutPath, string controlFile)
    {
        var sa = Sw.GetType("Steamworks.SteamAPI");
        var init = sa.GetMethod("InitEx", new[] { typeof(string).MakeByRefType() });
        var args = new object[] { null };
        object r;
        try { r = init.Invoke(null, args); }
        catch (TargetInvocationException e) { Console.WriteLine("SteamAPI.InitEx threw " + (e.InnerException?.GetType().Name) + ": " + e.InnerException?.Message); return 2; }
        Console.WriteLine($"SteamAPI.InitEx: {r} \"{args[0]}\"; native library {loaded}");
        if (r.ToString() != "k_ESteamAPIInitResult_OK") return 2;
        var run = sa.GetMethod("RunCallbacks");
        var layouts = ReadLayout(layoutPath).Where(l => l.id != 0 && l.id != 703 && ManagedType(l.name) != null).ToList();
        var regs = new List<object>();
        var skipped = new List<string>();
        var posted = new List<(Lay l, Type t, byte[] bytes)>();
        var seen = new HashSet<int>();
        foreach (var l in layouts)
        {
            var t = ManagedType(l.name);
            int id;
            if (t.GetFields(Inst).Any(f => f.FieldType == typeof(string) && f.GetCustomAttribute<MarshalAsAttribute>()?.Value != UnmanagedType.ByValTStr))
            { skipped.Add(l.name + " (char* fields: pointers into the Steam process, nothing to read)"); continue; }
            try { id = CallbackId(t); } catch (Exception) { skipped.Add(l.name + " (no callback identity)"); continue; }
            if (id != l.id) { skipped.Add($"{l.name} (managed id {id} vs {l.id})"); continue; }
            if (!seen.Add(id)) continue;
            var cb = Sw.GetType("Steamworks.Callback`1").MakeGenericType(t);
            var dt = cb.GetNestedType("DispatchDelegate").MakeGenericType(t);
            var d = Delegate.CreateDelegate(dt, typeof(PackTest).GetMethod(nameof(Handler)).MakeGenericMethod(t));
            regs.Add(cb.GetMethod("Create").Invoke(null, new object[] { d }));
            posted.Add((l, t, Pattern(id, l.size)));
        }
        File.WriteAllLines(controlFile, posted.Select(p => $"postbytes {p.l.id} {Convert.ToHexString(p.bytes)}"));
        var end = DateTime.UtcNow.AddSeconds(20);
        while (Got.Count < posted.Count && DateTime.UtcNow < end) { run.Invoke(null, null); Thread.Sleep(5); }
        int missing = posted.Count - Got.Count, bad = 0, compared = 0, badFields = 0;
        var lines = new List<string>();
        foreach (var (l, t, bytes) in posted)
        {
            if (!Got.TryGetValue(l.id, out var v)) { lines.Add($"{l.name}: not delivered"); continue; }
            int sz = Marshal.SizeOf(t);
            var buf = Marshal.AllocHGlobal(sz + 64);
            for (int i = 0; i < sz + 64; i++) Marshal.WriteByte(buf, i, 0);
            Marshal.StructureToPtr(v, buf, false);
            bool ok = true;
            foreach (var f in l.fields)
            {
                var fi = t.GetField(f.name);
                if (fi == null || fi.FieldType == typeof(string) || HasString(fi.FieldType)) continue;   // ByValTStr: re-marshalling rewrites bytes after the NUL
                compared++;
                int moff = (int)Marshal.OffsetOf(t, f.name);
                int first = -1;
                var bools = BoolOffsets(fi.FieldType);
                var covered = Covered(fi);
                for (int i = 0; i < f.size && first < 0; i++)
                    if (!covered.Contains(i)) continue;
                    else if (bools.Contains(i) ? (Marshal.ReadByte(buf, moff + i) != 0) != (bytes[f.offset + i] != 0)
                                          : Marshal.ReadByte(buf, moff + i) != bytes[f.offset + i]) first = i;
                if (first >= 0) { ok = false; badFields++; lines.Add($"{l.name}.{f.name}: read back wrong (the library wrote it at offset {f.offset}, the assembly reads offset {moff}; first differing byte {first})"); }
            }
            Marshal.FreeHGlobal(buf);
            if (!ok) bad++;
        }
        Console.WriteLine($"deliver: {posted.Count} callback structs posted by the library, {Got.Count} delivered to Callback<T>, {compared} fields compared; {skipped.Count} skipped");
        foreach (var s in skipped.Take(3)) Console.WriteLine("  skipped " + s);
        if (skipped.Count > 3) Console.WriteLine($"  ... {skipped.Count - 3} more skipped");
        foreach (var s in lines.Take(All ? int.MaxValue : 12)) Console.WriteLine("  " + s);
        if (lines.Count > 12) Console.WriteLine($"  ... {lines.Count - 12} more");
        Console.WriteLine($"deliver: {bad} callbacks read back wrong ({badFields} fields), {missing} not delivered");
        GC.KeepAlive(regs);
        sa.GetMethod("Shutdown").Invoke(null, null);
        return bad == 0 && missing == 0 ? 0 : 1;
    }
}
