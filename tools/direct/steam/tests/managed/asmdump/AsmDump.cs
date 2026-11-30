// Metadata-only dump and diff of two .NET assemblies (System.Reflection.Metadata; nothing is loaded or run).
//   asmdump dump A.dll                       identity, per-type layout, P/Invoke module names
//   asmdump diff A.dll B.dll                 what differs, split into public surface vs layout vs imports
// Used by tools/direct/steam/tests/packing.sh to decide whether one Steamworks.NET build can stand in for another.
using System.Collections.Immutable;
using System.Reflection;
using System.Reflection.Metadata;
using System.Reflection.Metadata.Ecma335;
using System.Reflection.PortableExecutable;

class Names : ISignatureTypeProvider<string, object>
{
    public MetadataReader R;
    public string GetPrimitiveType(PrimitiveTypeCode t) => t.ToString();
    public string GetTypeFromDefinition(MetadataReader r, TypeDefinitionHandle h, byte k) => Full(r, h);
    public string GetTypeFromReference(MetadataReader r, TypeReferenceHandle h, byte k)
    {
        var t = r.GetTypeReference(h);
        if (t.ResolutionScope.Kind == HandleKind.TypeReference) return GetTypeFromReference(r, (TypeReferenceHandle)t.ResolutionScope, 0) + "/" + r.GetString(t.Name);
        string ns = r.GetString(t.Namespace);
        return ns.Length > 0 ? ns + "." + r.GetString(t.Name) : r.GetString(t.Name);
    }
    public string GetTypeFromSpecification(MetadataReader r, object g, TypeSpecificationHandle h, byte k) => r.GetTypeSpecification(h).DecodeSignature(this, g);
    public string GetSZArrayType(string e) => e + "[]";
    public string GetArrayType(string e, ArrayShape s) => e + "[" + new string(',', s.Rank - 1) + "]";
    public string GetByReferenceType(string e) => e + "&";
    public string GetPointerType(string e) => e + "*";
    public string GetGenericInstantiation(string g, ImmutableArray<string> a) => g + "<" + string.Join(",", a) + ">";
    public string GetGenericTypeParameter(object c, int i) => "!" + i;
    public string GetGenericMethodParameter(object c, int i) => "!!" + i;
    public string GetFunctionPointerType(MethodSignature<string> s) => "fnptr";
    public string GetModifiedType(string m, string u, bool r) => u;
    public string GetPinnedType(string e) => e;
    public string GetTypeFromSerializedName(string n) => n;
    public PrimitiveTypeCode GetUnderlyingEnumType(string t) => PrimitiveTypeCode.Int32;
    public bool IsSystemType(string t) => t == "System.Type";
    public static string Full(MetadataReader r, TypeDefinitionHandle h)
    {
        var t = r.GetTypeDefinition(h);
        var d = t.GetDeclaringType();
        string ns = r.GetString(t.Namespace), n = r.GetString(t.Name);
        return d.IsNil ? (ns.Length > 0 ? ns + "." + n : n) : Full(r, d) + "/" + n;
    }
}

class T
{
    public string Name; public int Pack = -1, Size = -1; public string Vis; public string Base;
    public SortedDictionary<string, string> Fields = new(), Methods = new(), Imports = new();
}

class Asm
{
    public string Identity, Module = "", Mvid;
    public Dictionary<string, T> Types = new();
    public Dictionary<string, int> Modules = new();   // P/Invoke module -> count
    public SortedSet<string> Refs = new();
    public SortedDictionary<string, string> AssemblyAttrs = new();
    public string Machine;
    public SortedSet<string> UserStrings = new();
    public SortedDictionary<string, string> Consts = new();

    public static Asm Load(string path)
    {
        var a = new Asm();
        using var pe = new PEReader(File.OpenRead(path));
        a.Machine = pe.PEHeaders.CoffHeader.Machine.ToString();
        var r = pe.GetMetadataReader();
        var np = new Names { R = r };
        var d = r.GetAssemblyDefinition();
        var pk = r.GetBlobBytes(d.PublicKey);
        string tok = "";
        if (pk.Length > 0) { var h = System.Security.Cryptography.SHA1.HashData(pk); tok = Convert.ToHexString(h.AsSpan(h.Length - 8).ToArray().Reverse().ToArray()).ToLower(); }
        a.Identity = $"{r.GetString(d.Name)}, Version={d.Version}, Culture=neutral, PublicKeyToken={(tok.Length > 0 ? tok : "null")}, publickey={(pk.Length > 0 ? pk.Length + " bytes" : "none")}";
        a.Mvid = r.GetGuid(r.GetModuleDefinition().Mvid).ToString();
        foreach (var h in r.AssemblyReferences) { var x = r.GetAssemblyReference(h); a.Refs.Add($"{r.GetString(x.Name)} {x.Version}"); }
        foreach (var h in r.GetAssemblyDefinition().GetCustomAttributes())
        {
            var ca = r.GetCustomAttribute(h);
            string an = ca.Constructor.Kind == HandleKind.MemberReference ? Owner(r, r.GetMemberReference((MemberReferenceHandle)ca.Constructor).Parent) : "?";
            var v = r.GetBlobBytes(ca.Value);
            a.AssemblyAttrs[an] = Convert.ToHexString(v);
        }
        for (var uh = MetadataTokens.UserStringHandle(1); !uh.IsNil; uh = r.GetNextHandle(uh))
        { var us = r.GetUserString(uh); if (us.Length > 0) a.UserStrings.Add(us); }
        foreach (var th in r.TypeDefinitions)
        {
            var td = r.GetTypeDefinition(th);
            var t = new T { Name = Names.Full(r, th) };
            t.Vis = (td.Attributes & TypeAttributes.VisibilityMask).ToString() + "," + (td.Attributes & TypeAttributes.LayoutMask) + "," + (td.Attributes & (TypeAttributes.Abstract | TypeAttributes.Sealed | TypeAttributes.Interface));
            if (!td.BaseType.IsNil) t.Base = td.BaseType.Kind == HandleKind.TypeReference ? np.GetTypeFromReference(r, (TypeReferenceHandle)td.BaseType, 0) : td.BaseType.Kind == HandleKind.TypeDefinition ? Names.Full(r, (TypeDefinitionHandle)td.BaseType) : "spec";
            var l = td.GetLayout();
            if (!l.IsDefault) { t.Pack = l.PackingSize; t.Size = l.Size; }
            foreach (var fh in td.GetFields())
            {
                var f = r.GetFieldDefinition(fh);
                string ty = f.DecodeSignature(np, null);
                string off = f.GetOffset() >= 0 ? "@" + f.GetOffset() : "";
                if (!f.GetDefaultValue().IsNil)
                {
                    var c = r.GetConstant(f.GetDefaultValue()); var br = r.GetBlobReader(c.Value);
                    a.Consts[t.Name + "." + r.GetString(f.Name)] = c.TypeCode == ConstantTypeCode.String ? br.ReadUTF16(br.Length) : Convert.ToHexString(br.ReadBytes(br.Length));
                }
                t.Fields[r.GetString(f.Name)] = $"{ty} {(f.Attributes & FieldAttributes.FieldAccessMask)}{((f.Attributes & FieldAttributes.Static) != 0 ? " static" : "")}{off}{(f.GetDefaultValue().IsNil ? "" : " const")}";
            }
            foreach (var mh in td.GetMethods())
            {
                var m = r.GetMethodDefinition(mh);
                var sig = m.DecodeSignature(np, null);
                string key = r.GetString(m.Name) + "(" + string.Join(",", sig.ParameterTypes) + ")";
                t.Methods[key] = sig.ReturnType + " " + (m.Attributes & MethodAttributes.MemberAccessMask) + ((m.Attributes & MethodAttributes.Static) != 0 ? " static" : "");
                var imp = m.GetImport();
                if (!imp.Module.IsNil)
                {
                    string mod = r.GetString(r.GetModuleReference(imp.Module).Name);
                    t.Imports[key] = mod + "!" + r.GetString(imp.Name) + " " + imp.Attributes;
                    a.Modules[mod] = a.Modules.GetValueOrDefault(mod) + 1;
                }
            }
            a.Types[t.Name] = t;
        }
        return a;
    }
    static string Owner(MetadataReader r, EntityHandle h) => h.Kind == HandleKind.TypeReference ? r.GetString(r.GetTypeReference((TypeReferenceHandle)h).Name) : "?";
}

static class P
{
    static int Main(string[] a)
    {
        if (a.Length == 2 && a[0] == "dump") { Dump(Asm.Load(a[1])); return 0; }
        if (a.Length == 4 && a[0] == "refs") return Refs(a[1], a[2], a[3]);
        if (a.Length >= 3 && a[0] == "diff") return Diff(Asm.Load(a[1]), Asm.Load(a[2]));
        Console.Error.WriteLine("usage: asmdump dump A.dll | asmdump diff A.dll B.dll"); return 2;
    }

    // refs CONSUMER.dll ASSEMBLYNAME CANDIDATE.dll: every type, method and field the consumer's metadata names in
    // ASSEMBLYNAME (as a TypeRef or MemberRef), looked up by exact signature in CANDIDATE. Exit 1 if any is missing.
    static int Refs(string consumer, string asmName, string candidate)
    {
        var cand = Asm.Load(candidate);
        using var pe = new PEReader(File.OpenRead(consumer));
        var r = pe.GetMetadataReader();
        var np = new Names { R = r };
        var refs = r.AssemblyReferences.Where(h => r.GetString(r.GetAssemblyReference(h).Name) == asmName).ToList();
        if (refs.Count == 0) { Console.WriteLine($"{Path.GetFileName(consumer)}: no reference to {asmName}"); return 0; }
        var ar = r.GetAssemblyReference(refs[0]);
        Console.WriteLine($"{Path.GetFileName(consumer)} references {asmName}, Version={ar.Version}, token {(r.GetBlobBytes(ar.PublicKeyOrToken).Length == 0 ? "null" : Convert.ToHexString(r.GetBlobBytes(ar.PublicKeyOrToken)))}");
        bool Mine(EntityHandle h)
        {
            if (h.Kind != HandleKind.TypeReference) return false;
            var t = r.GetTypeReference((TypeReferenceHandle)h);
            if (t.ResolutionScope.Kind == HandleKind.TypeReference) return Mine(t.ResolutionScope);
            return t.ResolutionScope.Kind == HandleKind.AssemblyReference && refs.Contains((AssemblyReferenceHandle)t.ResolutionScope);
        }
        int types = 0, members = 0; var missing = new List<string>();
        foreach (var h in r.TypeReferences)
        {
            if (!Mine(h)) continue;
            types++;
            string n = np.GetTypeFromReference(r, h, 0);
            if (!cand.Types.ContainsKey(n)) missing.Add("type " + n);
        }
        foreach (var h in r.MemberReferences)
        {
            var m = r.GetMemberReference(h);
            if (!Mine(m.Parent)) continue;
            members++;
            string owner = np.GetTypeFromReference(r, (TypeReferenceHandle)m.Parent, 0), name = r.GetString(m.Name);
            if (!cand.Types.TryGetValue(owner, out var t)) { missing.Add($"member {owner}.{name} (type absent)"); continue; }
            if (m.GetKind() == MemberReferenceKind.Field)
            {
                string ty = m.DecodeFieldSignature(np, null);
                if (!t.Fields.TryGetValue(name, out var f) || !f.StartsWith(ty + " ")) missing.Add($"field {owner}.{name} : {ty}");
            }
            else
            {
                var sig = m.DecodeMethodSignature(np, null);
                string key = name + "(" + string.Join(",", sig.ParameterTypes) + ")";
                if (!t.Methods.TryGetValue(key, out var ret) || !ret.StartsWith(sig.ReturnType + " ")) missing.Add($"method {owner}.{key} -> {sig.ReturnType}");
            }
        }
        Console.WriteLine($"  {types} type references, {members} member references into {asmName}; {missing.Count} not satisfied by {Path.GetFileName(candidate)}");
        foreach (var x in missing.Take(40)) Console.WriteLine("  MISSING " + x);
        return missing.Count == 0 ? 0 : 1;
    }

    static void Dump(Asm x)
    {
        Console.WriteLine("identity  " + x.Identity);
        Console.WriteLine("mvid      " + x.Mvid + "  machine " + x.Machine);
        Console.WriteLine("types     " + x.Types.Count + ", methods " + x.Types.Values.Sum(t => t.Methods.Count) + ", P/Invokes " + x.Types.Values.Sum(t => t.Imports.Count));
        foreach (var kv in x.Modules) Console.WriteLine("pinvoke   " + kv.Key + " x" + kv.Value);
        var packs = x.Types.Values.Where(t => t.Pack >= 0).GroupBy(t => t.Pack).OrderBy(g => g.Key);
        foreach (var g in packs) Console.WriteLine($"ClassLayout Pack={g.Key}: {g.Count()} types");
    }

    static int Diff(Asm a, Asm b)
    {
        Console.WriteLine("A identity " + a.Identity + "\nB identity " + b.Identity);
        Console.WriteLine("identity " + (a.Identity == b.Identity ? "SAME" : "DIFFERENT"));
        int surface = 0, layout = 0, imports = 0;
        var names = a.Types.Keys.Union(b.Types.Keys).OrderBy(x => x).ToList();
        var lines = new List<string>();
        foreach (var n in names)
        {
            a.Types.TryGetValue(n, out var ta); b.Types.TryGetValue(n, out var tb);
            if (ta == null || tb == null) { surface++; lines.Add($"surface: type {n} only in {(ta == null ? "B" : "A")}"); continue; }
            if (ta.Vis != tb.Vis || ta.Base != tb.Base) { surface++; lines.Add($"surface: type {n} header {ta.Vis}/{ta.Base} vs {tb.Vis}/{tb.Base}"); }
            if (ta.Pack != tb.Pack || ta.Size != tb.Size) { layout++; lines.Add($"layout: {n} Pack/Size {ta.Pack}/{ta.Size} vs {tb.Pack}/{tb.Size}"); }
            foreach (var k in ta.Fields.Keys.Union(tb.Fields.Keys))
            {
                ta.Fields.TryGetValue(k, out var fa); tb.Fields.TryGetValue(k, out var fb);
                if (fa != fb) { surface++; lines.Add($"surface: field {n}.{k}: {fa ?? "-"} vs {fb ?? "-"}"); }
            }
            foreach (var k in ta.Methods.Keys.Union(tb.Methods.Keys))
            {
                ta.Methods.TryGetValue(k, out var ma); tb.Methods.TryGetValue(k, out var mb);
                if (ma != mb) { surface++; lines.Add($"surface: method {n}.{k}: {ma ?? "-"} vs {mb ?? "-"}"); }
            }
            foreach (var k in ta.Imports.Keys.Union(tb.Imports.Keys))
            {
                ta.Imports.TryGetValue(k, out var ia); tb.Imports.TryGetValue(k, out var ib);
                if (ia != ib) { imports++; lines.Add($"import: {n}.{k}: {ia ?? "-"} vs {ib ?? "-"}"); }
            }
        }
        int cd = 0;
        foreach (var k in a.Consts.Keys.Union(b.Consts.Keys))
        {
            a.Consts.TryGetValue(k, out var ca); b.Consts.TryGetValue(k, out var cb);
            if (ca != cb) { cd++; lines.Add($"constant: {k}: {ca ?? "-"} vs {cb ?? "-"}"); }
        }
        var onlyA = a.UserStrings.Except(b.UserStrings).ToList(); var onlyB = b.UserStrings.Except(a.UserStrings).ToList();
        foreach (var u in onlyA) lines.Add("string only in A: " + u.Replace("\n", "\\n"));
        foreach (var u in onlyB) lines.Add("string only in B: " + u.Replace("\n", "\\n"));
        foreach (var l in lines.Take(Environment.GetEnvironmentVariable("ASMDUMP_ALL") != null ? int.MaxValue : 80)) Console.WriteLine(l);
        if (lines.Count > 80) Console.WriteLine($"... {lines.Count - 80} more");
        Console.WriteLine($"types A {a.Types.Count} B {b.Types.Count}; surface differences {surface}; layout (packing) differences {layout}; import differences {imports}; constant differences {cd} of {a.Consts.Count}/{b.Consts.Count}; code strings only in A/B: {onlyA.Count}/{onlyB.Count}");
        Console.WriteLine("assembly refs only in A: " + string.Join(", ", a.Refs.Except(b.Refs)) + " | only in B: " + string.Join(", ", b.Refs.Except(a.Refs)));
        return 0;
    }
}
