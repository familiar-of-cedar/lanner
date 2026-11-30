// Static inspection of a .NET game's assemblies for ahead-of-time compilation: what is in them that a
// precompiler cannot cover or that a runtime without a JIT cannot run. Reads metadata and IL only; nothing
// is loaded or executed. Prints one JSON object (counts, and the names of the callers of the few APIs that
// decide feasibility). Usage: inspect DIR [--own name.dll,name.dll] [--callers]
using System;
using System.Collections.Generic;
using System.Collections.Immutable;
using System.IO;
using System.Linq;
using System.Reflection;
using System.Reflection.Emit;
using System.Reflection.Metadata;
using System.Reflection.Metadata.Ecma335;
using System.Reflection.PortableExecutable;
using System.Text.Json;

static class Program
{
    // API families that matter: (label, declaring type prefix, method name or null for any)
    static readonly (string Label, string Type, string Method)[] Sensitive =
    {
        ("reflection_emit", "System.Reflection.Emit.", null),
        ("assembly_load", "System.Reflection.Assembly", "Load"),
        ("assembly_load", "System.Reflection.Assembly", "LoadFrom"),
        ("assembly_load", "System.Reflection.Assembly", "LoadFile"),
        ("assembly_load", "System.Runtime.Loader.AssemblyLoadContext", null),
        ("expression_compile", "System.Linq.Expressions.", "Compile"),
        ("make_generic", "System.Type", "MakeGenericType"),
        ("make_generic", "System.Reflection.MethodInfo", "MakeGenericMethod"),
        ("activator", "System.Activator", "CreateInstance"),
        ("type_gettype", "System.Type", "GetType"),
        ("reflection_invoke", "System.Reflection.MethodBase", "Invoke"),
        ("reflection_invoke", "System.Reflection.MethodInfo", "Invoke"),
        ("reflection_invoke", "System.Reflection.ConstructorInfo", "Invoke"),
        ("reflection_members", "System.Type", "GetMethods"),
        ("reflection_members", "System.Type", "GetMethod"),
        ("reflection_members", "System.Type", "GetFields"),
        ("reflection_members", "System.Type", "GetField"),
        ("reflection_members", "System.Type", "GetProperties"),
        ("reflection_members", "System.Type", "GetProperty"),
        ("reflection_members", "System.Reflection.Assembly", "GetTypes"),
        ("delegate_dynamic", "System.Delegate", "CreateDelegate"),
        ("delegate_dynamic", "System.Delegate", "DynamicInvoke"),
        ("json_serializer", "System.Text.Json.JsonSerializer", null),
        ("harmony", "HarmonyLib.", null),
        ("monomod", "MonoMod.", null),
        ("marshal_fnptr", "System.Runtime.InteropServices.Marshal", "GetDelegateForFunctionPointer"),
        ("marshal_fnptr", "System.Runtime.InteropServices.Marshal", "GetFunctionPointerForDelegate"),
        ("native_library", "System.Runtime.InteropServices.NativeLibrary", null),
        ("linq", "System.Linq.Enumerable", null),
        ("task_async", "System.Runtime.CompilerServices.AsyncTaskMethodBuilder", null),
    };

    static readonly Dictionary<ushort, OpCode> OpCodesByValue = typeof(OpCodes).GetFields(BindingFlags.Public | BindingFlags.Static)
        .Select(f => (OpCode)f.GetValue(null)).ToDictionary(o => unchecked((ushort)o.Value));

    static int Main(string[] args)
    {
        if (args.Length < 1) { Console.Error.WriteLine("usage: inspect DIR [--own a.dll,b.dll] [--callers]"); return 2; }
        string dir = args[0];
        HashSet<string> own = null;
        bool callers = args.Contains("--callers");
        int at = Array.IndexOf(args, "--own");
        if (at >= 0) own = new HashSet<string>(args[at + 1].Split(','), StringComparer.OrdinalIgnoreCase);
        var result = new SortedDictionary<string, object>();
        foreach (string path in Directory.GetFiles(dir, "*.dll").OrderBy(p => p, StringComparer.Ordinal))
        {
            string name = Path.GetFileName(path);
            if (own != null && !own.Contains(name)) continue;
            try
            {
                using var pe = new PEReader(File.OpenRead(path));
                if (!pe.HasMetadata) continue;
                result[name] = Inspect(pe, new FileInfo(path).Length, callers);
            }
            catch (BadImageFormatException) { }
        }
        Console.WriteLine(JsonSerializer.Serialize(result, new JsonSerializerOptions { WriteIndented = true }));
        return 0;
    }

    static string TypeName(MetadataReader md, EntityHandle h)
    {
        switch (h.Kind)
        {
            case HandleKind.TypeReference:
                var tr = md.GetTypeReference((TypeReferenceHandle)h);
                string ns = md.GetString(tr.Namespace);
                string n = md.GetString(tr.Name);
                if (tr.ResolutionScope.Kind == HandleKind.TypeReference) return TypeName(md, (EntityHandle)tr.ResolutionScope) + "+" + n;
                return ns.Length > 0 ? ns + "." + n : n;
            case HandleKind.TypeDefinition:
                var td = md.GetTypeDefinition((TypeDefinitionHandle)h);
                string dns = md.GetString(td.Namespace);
                string dn = md.GetString(td.Name);
                var outer = td.GetDeclaringType();
                if (!outer.IsNil) return TypeName(md, outer) + "+" + dn;
                return dns.Length > 0 ? dns + "." + dn : dn;
            case HandleKind.TypeSpecification:
                // the generic type definition of an instantiated type: element type GENERICINST (0x15), CLASS/VALUETYPE, coded token
                var blob = md.GetBlobReader(md.GetTypeSpecification((TypeSpecificationHandle)h).Signature);
                if (blob.ReadByte() == 0x15) { blob.ReadByte(); return TypeName(md, blob.ReadTypeHandle()); }
                return "<typespec>";
            default: return "<" + h.Kind + ">";
        }
    }

    static (string Type, string Method) Target(MetadataReader md, EntityHandle token)
    {
        if (token.Kind == HandleKind.MethodSpecification) token = md.GetMethodSpecification((MethodSpecificationHandle)token).Method;
        if (token.Kind == HandleKind.MemberReference)
        {
            var mr = md.GetMemberReference((MemberReferenceHandle)token);
            return (mr.Parent.Kind == HandleKind.MethodDefinition ? "<vararg>" : TypeName(md, mr.Parent), md.GetString(mr.Name));
        }
        if (token.Kind == HandleKind.MethodDefinition)
        {
            var m = md.GetMethodDefinition((MethodDefinitionHandle)token);
            return (TypeName(md, m.GetDeclaringType()), md.GetString(m.Name));
        }
        return (null, null);
    }

    static object Inspect(PEReader pe, long size, bool wantCallers)
    {
        var md = pe.GetMetadataReader();
        var c = new SortedDictionary<string, long>();
        void Add(string k, long v = 1) { c[k] = c.TryGetValue(k, out long old) ? old + v : v; }
        var callersOf = new SortedDictionary<string, SortedSet<string>>();
        var pinvokeModules = new SortedDictionary<string, int>();
        var corFlags = pe.PEHeaders.CorHeader.Flags;
        c["file_bytes"] = size;
        c["il_only"] = (corFlags & CorFlags.ILOnly) != 0 ? 1 : 0;
        c["ready_to_run"] = pe.PEHeaders.CorHeader.ManagedNativeHeaderDirectory.Size != 0 ? 1 : 0;
        c["types"] = md.TypeDefinitions.Count;
        c["type_specs"] = md.GetTableRowCount(TableIndex.TypeSpec);
        c["method_specs"] = md.GetTableRowCount(TableIndex.MethodSpec);
        c["member_refs"] = md.GetTableRowCount(TableIndex.MemberRef);
        foreach (var th in md.TypeDefinitions)
        {
            var t = md.GetTypeDefinition(th);
            string n = md.GetString(t.Name);
            int gp = t.GetGenericParameters().Count;
            if (gp > 0) Add("generic_types");
            if (n.StartsWith("<>c")) Add(n.StartsWith("<>c__DisplayClass") ? "closure_classes" : "lambda_cache_classes");
            else if (n.StartsWith("<") && n.Contains(">d__")) Add("state_machines");
            bool isValue = false;
            var bt = t.BaseType;
            if (!bt.IsNil && bt.Kind == HandleKind.TypeReference)
            {
                string b = TypeName(md, bt);
                isValue = b == "System.ValueType" || b == "System.Enum";
                if (b == "System.Text.Json.Serialization.JsonSerializerContext") Add("json_source_gen_contexts");
                if (b == "System.MulticastDelegate") Add("delegate_types");
            }
            if (isValue) Add("value_types");
            if (isValue && n.StartsWith("<") && n.Contains(">d__")) Add("state_machines_struct");
        }
        foreach (var mh in md.MethodDefinitions)
        {
            var m = md.GetMethodDefinition(mh);
            Add("methods");
            string mn = md.GetString(m.Name);
            if (m.GetGenericParameters().Count > 0) Add("generic_methods");
            if (mn.Contains(">b__")) Add("lambda_methods");
            if (mn.Contains(">g__")) Add("local_functions");
            if ((m.Attributes & MethodAttributes.PinvokeImpl) != 0)
            {
                Add("pinvokes");
                var imp = m.GetImport();
                string mod = imp.Module.IsNil ? "?" : md.GetString(md.GetModuleReference(imp.Module).Name);
                pinvokeModules[mod] = pinvokeModules.TryGetValue(mod, out int seen) ? seen + 1 : 1;
            }
            if ((m.ImplAttributes & MethodImplAttributes.AggressiveOptimization) != 0) Add("aggressive_optimization");
            if ((m.ImplAttributes & MethodImplAttributes.InternalCall) != 0) Add("internal_calls");
            foreach (var ah in m.GetCustomAttributes())
            {
                var a = md.GetCustomAttribute(ah);
                var (at, _) = Target(md, a.Constructor);
                if (at == "System.Runtime.InteropServices.UnmanagedCallersOnlyAttribute") Add("unmanaged_callers_only");
                if (at == "System.Runtime.InteropServices.LibraryImportAttribute") Add("library_imports");
            }
            if (m.RelativeVirtualAddress == 0) continue;
            MethodBodyBlock body;
            try { body = pe.GetMethodBody(m.RelativeVirtualAddress); } catch (BadImageFormatException) { Add("bad_bodies"); continue; }
            Add("method_bodies");
            Add("il_bytes", body.Size);
            if (body.ExceptionRegions.Length > 0) Add("methods_with_eh");
            var il = body.GetILReader();
            string caller = null;
            while (il.RemainingBytes > 0)
            {
                ushort v = il.ReadByte();
                if (v == 0xFE) v = (ushort)(0xFE00 | il.ReadByte());
                if (!OpCodesByValue.TryGetValue(v, out OpCode op)) { Add("unknown_opcodes"); break; }
                if (op == OpCodes.Tailcall) Add("explicit_tail_calls");
                if (op == OpCodes.Localloc) Add("stackallocs");
                if (op == OpCodes.Calli) Add("calli");
                if (op == OpCodes.Ldftn || op == OpCodes.Ldvirtftn) Add("ldftn");
                switch (op.OperandType)
                {
                    case OperandType.InlineMethod:
                        var token = (EntityHandle)MetadataTokens.Handle(il.ReadInt32());
                        if (token.Kind == HandleKind.MethodSpecification) Add("generic_method_call_sites");
                        var (tt, tm) = Target(md, token);
                        if (tt == null) break;
                        foreach (var s in Sensitive)
                        {
                            bool typeHit = s.Type.EndsWith(".") ? tt.StartsWith(s.Type) : tt == s.Type || tt.StartsWith(s.Type + "`");
                            if (!typeHit || (s.Method != null && tm != s.Method)) continue;
                            Add("calls_" + s.Label);
                            if (wantCallers && s.Label != "linq" && s.Label != "task_async" && s.Label != "json_serializer" && s.Label != "reflection_members")
                            {
                                caller ??= TypeName(md, m.GetDeclaringType()) + "::" + mn;
                                if (!callersOf.TryGetValue(s.Label, out var set)) callersOf[s.Label] = set = new SortedSet<string>();
                                set.Add(caller);
                            }
                            break;
                        }
                        break;
                    case OperandType.InlineSwitch: int cnt = il.ReadInt32(); il.Offset += 4 * cnt; break;
                    case OperandType.InlineNone: break;
                    case OperandType.ShortInlineBrTarget: case OperandType.ShortInlineI: case OperandType.ShortInlineVar: il.Offset += 1; break;
                    case OperandType.InlineVar: il.Offset += 2; break;
                    case OperandType.InlineI8: case OperandType.InlineR: il.Offset += 8; break;
                    default: il.Offset += 4; break;
                }
            }
        }
        // generic instantiations named in this assembly, by whether an argument is a value type defined here
        // or a primitive (those need their own code; reference-type arguments share one canonical body)
        foreach (var h in Enumerable.Range(1, md.GetTableRowCount(TableIndex.TypeSpec)).Select(i => MetadataTokens.TypeSpecificationHandle(i)))
        {
            var blob = md.GetBlobReader(md.GetTypeSpecification(h).Signature);
            if (blob.ReadByte() != 0x15) continue;
            Add("generic_type_instantiations");
            blob.ReadByte();
            var def = blob.ReadTypeHandle();
            string dn = TypeName(md, def);
            if (def.Kind == HandleKind.TypeReference) Add("generic_type_instantiations_of_external_types");
            int argc = blob.ReadCompressedInteger();
            bool unshared = false;
            if (argc > 0 && blob.RemainingBytes > 0)
            {
                // only the first argument is decoded; enough for a census
                byte e = blob.ReadByte();
                unshared = e >= 0x02 && e <= 0x0D || e == 0x11 || e == 0x18 || e == 0x19; // primitives, VALUETYPE, I, U
            }
            if (unshared) Add("generic_type_instantiations_first_arg_value_type");
            if (dn.StartsWith("System.Collections.Generic.")) Add("generic_inst_collections");
            else if (dn.StartsWith("System.Func") || dn.StartsWith("System.Action") || dn.StartsWith("System.Predicate") || dn.StartsWith("System.Comparison")) Add("generic_inst_delegates");
            else if (dn.StartsWith("System.Threading.Tasks.") || dn.StartsWith("System.Runtime.CompilerServices.")) Add("generic_inst_tasks");
        }
        var refs = md.AssemblyReferences.Select(r => md.GetString(md.GetAssemblyReference(r).Name)).OrderBy(s => s).ToArray();
        var o = new SortedDictionary<string, object>();
        foreach (var kv in c) o[kv.Key] = kv.Value;
        if (pinvokeModules.Count > 0) o["pinvoke_modules"] = pinvokeModules;
        o["references"] = refs;
        if (callersOf.Count > 0) o["callers"] = callersOf;
        return o;
    }
}
