// Lanner Direct pre-init. GPLv3, ours; contains no game code.
//
// The hazard (docs/direct/mono-init-1.md). A game keeps a generated list of "model" types and fills a database from it,
// one Activator.CreateInstance per type, in list order. Some model types have static field initialisers that read
// the database ("the Sharp enchantment, please"). C# marks such types beforefieldinit, which lets a runtime run the
// static constructor any time up to the first access to a static field. CoreCLR waits for that access, long after
// the database is full. Mono runs a type's static constructor whenever one of its methods is invoked through
// reflection (mono_jit_runtime_invoke), so the constructor runs while the database is being filled and asks for an
// entry that is not there yet.
//
// What this does, without touching game code: before the game runs, permute the generated list (the array itself, in
// place) so that every type whose static constructor reads the database comes after the types it asks for. Types
// are moved a whole category at a time (category = the type's ancestor directly below the common base of the list),
// which keeps the relative order inside every category exactly as generated, so every "all models of kind K, in
// list order" enumeration the game derives from the list comes out the same as on CoreCLR.
using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.Linq;
using System.Reflection;

namespace Lanner.Direct.PreInit
{
    public sealed class RegistrySpec
    {
        public string Assembly;
        /// <summary>The type holding the generated list.</summary>
        public string RegistryType;
        /// <summary>The database type whose members the static constructors call.</summary>
        public string DbType;
        public string ListProperty = "All";
        public string ListField = "_subtypes";
    }

    /// <summary>A listed type whose static constructor or constructor (or a base type's) reads the database.</summary>
    public sealed class EagerType
    {
        public Type Type;
        /// <summary>Listed types it asks the database for (generic arguments of the database calls it makes).</summary>
        public List<Type> Needs = new List<Type>();
        /// <summary>It also calls the database in a way that does not name a listed type, so it may need any of them.</summary>
        public bool NeedsUnknown;
    }

    public sealed class Plan
    {
        public Type[] Order;
        public bool Changed;
        public Type Root;
        public int Categories;
        public List<EagerType> Eager = new List<EagerType>();
        public List<string> Notes = new List<string>();
    }

    public static class ModelOrder
    {
        /// <summary>How far calls out of a static constructor are followed into other methods of the same assembly.</summary>
        public const int DefaultDepth = 2;

        public static bool Apply(Assembly assembly, RegistrySpec spec, Action<string> log, bool dryRun)
        {
            var clock = Stopwatch.StartNew();
            string what = assembly.GetName().Name;
            Type registry = assembly.GetType(spec.RegistryType, false);
            Type db = assembly.GetType(spec.DbType, false);
            if (registry == null || db == null)
            {
                log(what + ": " + (registry == null ? spec.RegistryType : spec.DbType) + " is not there (the game changed?); nothing done");
                return false;
            }
            const BindingFlags S = BindingFlags.Static | BindingFlags.Public | BindingFlags.NonPublic;
            PropertyInfo property = registry.GetProperty(spec.ListProperty, S);
            Func<Type[]> read = () => property?.GetValue(null) as Type[];
            Type[] list = read();
            if (list == null)
            {
                FieldInfo field = registry.GetField(spec.ListField, S);
                if (field == null)
                {
                    FieldInfo[] arrays = registry.GetFields(S).Where(f => f.FieldType == typeof(Type[])).ToArray();
                    if (arrays.Length == 1) field = arrays[0];
                }
                read = () => field?.GetValue(null) as Type[];
                list = read();
            }
            if (list == null || list.Length == 0 || list.Any(t => t == null))
            {
                log(what + ": " + spec.RegistryType + " has no usable Type[] list (the game changed?); nothing done");
                return false;
            }

            int depth = DefaultDepth;
            if (int.TryParse(Environment.GetEnvironmentVariable(Entry.Switch + "_DEPTH"), out int asked) && asked >= 0 && asked <= 8) depth = asked;
            Plan plan = Compute(list, db, depth);
            foreach (string note in plan.Notes) log(what + ": " + note);
            string names = string.Join(", ", plan.Eager.Take(12).Select(e => e.Type.Name)) + (plan.Eager.Count > 12 ? ", ..." : "");
            log(what + ": " + list.Length + " model types in " + plan.Categories + " categories; " + plan.Eager.Count
                + " have a static constructor that reads " + db.Name + (plan.Eager.Count > 0 ? " (" + names + ")" : ""));
            if (!plan.Changed)
            {
                log(what + ": the list order already suits them; nothing changed (" + clock.ElapsedMilliseconds + " ms)");
                return false;
            }
            if (dryRun)
            {
                log(what + ": dry run, the list is left as it was (" + clock.ElapsedMilliseconds + " ms)");
                return false;
            }
            Type[] before = (Type[])list.Clone();
            Array.Copy(plan.Order, list, list.Length);
            Type[] now = read();
            if (now == null || !now.SequenceEqual(plan.Order))
            {
                Array.Copy(before, list, list.Length);
                log(what + ": the reordered list did not stick (" + spec.RegistryType + " hands out a copy?); nothing changed");
                return false;
            }
            log(what + ": model list reordered for Mono (" + clock.ElapsedMilliseconds + " ms)");
            return true;
        }

        public static Plan Compute(Type[] list, Type db, int depth = DefaultDepth)
        {
            var plan = new Plan { Order = (Type[])list.Clone() };
            var listed = new HashSet<Type>(list);
            var index = new Dictionary<Type, int>();
            for (int i = 0; i < list.Length; i++) index[list[i]] = i;

            Type root = CommonRoot(list);
            plan.Root = root;
            var analyzer = new Analyzer(db, listed, depth);
            foreach (Type t in list)
            {
                EagerType e = analyzer.Examine(t, root);
                if (e != null) plan.Eager.Add(e);
            }

            // categories, in order of first appearance, members in list order
            var categories = new List<Category>();
            var byKey = new Dictionary<Type, Category>();
            var of = new Dictionary<Type, Category>();
            foreach (Type t in list)
            {
                Type key = CategoryOf(t, root);
                if (!byKey.TryGetValue(key, out Category c))
                {
                    c = new Category { Key = key, Index = categories.Count };
                    byKey[key] = c;
                    categories.Add(c);
                }
                c.Members.Add(t);
                of[t] = c;
            }
            plan.Categories = categories.Count;
            if (plan.Eager.Count == 0) return plan;

            // Does the generated order already satisfy every static constructor? Then leave it alone.
            bool satisfied = plan.Eager.All(e => !e.NeedsUnknown && e.Needs.All(n => index[n] < index[e.Type]));
            if (satisfied) return plan;

            var inside = new Dictionary<Type, List<Type>>();   // type -> same-category types it needs
            foreach (EagerType e in plan.Eager)
            {
                Category mine = of[e.Type];
                if (e.NeedsUnknown) mine.NeedsAll = true;
                foreach (Type need in e.Needs)
                {
                    Category theirs = of[need];
                    if (theirs != mine) mine.Needs.Add(theirs);
                    else
                    {
                        if (!inside.TryGetValue(e.Type, out List<Type> l)) inside[e.Type] = l = new List<Type>();
                        l.Add(need);
                    }
                }
            }

            // inside a category: only where a type asks for a later one of its own category
            foreach (Category c in categories)
            {
                if (!c.Members.Any(inside.ContainsKey)) continue;
                List<Type> sorted = StableSort(c.Members, t => inside.TryGetValue(t, out List<Type> l) ? l : null, out bool cycle);
                if (cycle) plan.Notes.Add("static constructors of category " + c.Key.Name + " need each other in a circle; that part is left in list order");
                if (!sorted.SequenceEqual(c.Members))
                {
                    plan.Notes.Add("order inside category " + c.Key.Name + " changed (a type there asks for a later one of the same category)");
                    c.Members = sorted;
                }
            }

            // between categories: a category that asks for another comes after it; one that may need anything comes last
            List<Category> plain = categories.Where(c => !c.NeedsAll).ToList();
            List<Category> last = categories.Where(c => c.NeedsAll).ToList();
            List<Category> order = StableSort(plain, c => c.Needs.Where(n => !n.NeedsAll), out bool loop);
            order.AddRange(StableSort(last, c => c.Needs.Where(n => n.NeedsAll), out bool loop2));
            if (loop || loop2) plan.Notes.Add("categories need each other in a circle; that part is left in list order");
            foreach (Category c in categories.Where(c => c.NeedsAll))
                plan.Notes.Add("category " + c.Key.Name + " reads the database without naming a type; it goes last");

            plan.Order = order.SelectMany(c => c.Members).ToArray();
            plan.Changed = !plan.Order.SequenceEqual(list);
            if (plan.Changed)
            {
                var moved = new List<string>();
                foreach (Category c in order)
                    if (c.Needs.Count > 0 || c.NeedsAll)
                        moved.Add(c.Key.Name + " after " + (c.NeedsAll ? "everything" : string.Join("+", c.Needs.OrderBy(n => n.Index).Select(n => n.Key.Name))));
                plan.Notes.Add("category order: " + string.Join("; ", moved));
            }
            return plan;
        }

        /// <summary>
        /// For the sibling scan (harness step `scan:`): does this type's own static constructor read the database,
        /// and which listed types does it ask for? Null when it does not. The type need not be a listed one.
        /// </summary>
        public static EagerType Examine(Type type, Type db, Type[] list, int depth = DefaultDepth)
        {
            return new Analyzer(db, new HashSet<Type>(list), depth).Examine(type, type.BaseType ?? typeof(object));
        }

        sealed class Category
        {
            public Type Key;
            public int Index;
            public List<Type> Members = new List<Type>();
            public HashSet<Category> Needs = new HashSet<Category>();
            public bool NeedsAll;
        }

        /// <summary>
        /// Items in their given order, except that an item comes after the items it needs. Always emits the earliest
        /// item whose needs are met, so nothing moves unless it has to. A circle is broken at its earliest item.
        /// </summary>
        static List<T> StableSort<T>(List<T> items, Func<T, IEnumerable<T>> needs, out bool cycle)
        {
            cycle = false;
            var present = new HashSet<T>(items);
            var done = new HashSet<T>();
            var result = new List<T>(items.Count);
            var left = new List<T>(items);
            while (left.Count > 0)
            {
                int pick = -1;
                for (int i = 0; i < left.Count && pick < 0; i++)
                {
                    IEnumerable<T> n = needs(left[i]);
                    if (n == null || n.All(x => done.Contains(x) || !present.Contains(x) || EqualityComparer<T>.Default.Equals(x, left[i]))) pick = i;
                }
                if (pick < 0) { cycle = true; pick = 0; }
                done.Add(left[pick]);
                result.Add(left[pick]);
                left.RemoveAt(pick);
            }
            return result;
        }

        /// <summary>The nearest type every listed type derives from.</summary>
        public static Type CommonRoot(Type[] list)
        {
            for (Type c = list[0].BaseType; c != null; c = c.BaseType)
                if (list.All(t => t != c && c.IsAssignableFrom(t))) return c;
            return typeof(object);
        }

        public static Type CategoryOf(Type t, Type root)
        {
            Type c = t;
            while (c.BaseType != null && c.BaseType != root) c = c.BaseType;
            return c;
        }

        /// <summary>Reads static constructors (IL only, nothing runs) for calls into the database type.</summary>
        sealed class Analyzer
        {
            readonly Type _db;
            readonly HashSet<Type> _listed;
            readonly int _depth;
            const int Budget = 4000;   // methods looked at per listed type, a guard against pathological graphs

            public Analyzer(Type db, HashSet<Type> listed, int depth)
            {
                _db = db; _listed = listed; _depth = depth;
            }

            public EagerType Examine(Type type, Type root)
            {
                var e = new EagerType { Type = type };
                var needs = new HashSet<Type>();
                bool touches = false;
                var seen = new HashSet<MethodBase>();
                // Mono runs the static constructor of the class whose constructor reflection invokes; the base
                // constructors that one calls bring their own classes in, so look at the whole chain below the root.
                for (Type c = type; c != null && c != root && c != typeof(object); c = c.BaseType)
                {
                    if (c.Assembly != type.Assembly) break;
                    Walk(Initializer(c), 0, seen, needs, ref touches, ref e.NeedsUnknown);
                    // Mono's JIT also runs the static constructor of a beforefieldinit type as soon as it compiles
                    // a method that mentions one of that type's static fields, executed or not; the instance
                    // constructor is compiled when the type is instantiated, so the static fields it mentions count.
                    // (What the constructor itself reads from the database is not looked at: it runs on CoreCLR
                    // too, so the generated order already suits it.)
                    Mentions(DefaultConstructor(c), seen, needs, ref touches, ref e.NeedsUnknown);
                }
                if (!touches) return null;
                needs.Remove(type);
                e.Needs = needs.ToList();
                return e;
            }

            readonly Dictionary<MethodBase, bool> _readsState = new Dictionary<MethodBase, bool>();

            /// <summary>
            /// Whether a method of the database type gets, directly or through other methods of that type, at a
            /// static field of the database type. Unknown (no body, too deep) counts as yes.
            /// </summary>
            bool ReadsState(MethodBase method, int depth, HashSet<MethodBase> seen)
            {
                MethodBase key = method;
                try
                {
                    if (method is MethodInfo g && g.IsGenericMethod && !g.IsGenericMethodDefinition) key = g.GetGenericMethodDefinition();
                }
                catch { return true; }
                if (_readsState.TryGetValue(key, out bool known)) return known;
                if (depth > 6) return true;
                if (!seen.Add(key)) return false;
                bool reads = false;
                try
                {
                    byte[] il = key.GetMethodBody()?.GetILAsByteArray();
                    if (il == null) reads = true;
                    else
                    {
                        Type[] typeArgs = key.DeclaringType.IsGenericType ? key.DeclaringType.GetGenericArguments() : null;
                        Type[] methodArgs = key.IsGenericMethod ? key.GetGenericArguments() : null;
                        foreach (IlReader.Ref r in IlReader.Tokens(il))
                        {
                            if (r.Kind == IlReader.Kind.Type) continue;
                            MemberInfo member;
                            try { member = key.Module.ResolveMember(r.Token, typeArgs, methodArgs); }
                            catch { continue; }
                            Type owner = member?.DeclaringType;
                            if (owner == null) continue;
                            if ((owner.IsGenericType ? owner.GetGenericTypeDefinition() : owner) != _db) continue;
                            if (member is FieldInfo f) { if (f.IsStatic) { reads = true; break; } }
                            else if (member is MethodBase callee && ReadsState(callee, depth + 1, seen)) { reads = true; break; }
                        }
                    }
                }
                catch { reads = true; }
                if (depth == 0 || reads) _readsState[key] = reads;
                return reads;
            }

            void Mentions(MethodBase method, HashSet<MethodBase> seen, HashSet<Type> needs, ref bool touches, ref bool unknown)
            {
                if (method == null) return;
                try
                {
                    byte[] il = method.GetMethodBody()?.GetILAsByteArray();
                    Type[] typeArgs = method.DeclaringType.IsGenericType ? method.DeclaringType.GetGenericArguments() : null;
                    foreach (IlReader.Ref r in IlReader.Tokens(il))
                    {
                        if (r.Kind != IlReader.Kind.Field) continue;
                        FieldInfo f;
                        try { f = method.Module.ResolveField(r.Token, typeArgs, null); }
                        catch { continue; }
                        Type owner = f?.DeclaringType;
                        if (owner == null || !f.IsStatic || owner.Assembly != method.Module.Assembly) continue;
                        Type ownerDef = owner.IsGenericType ? owner.GetGenericTypeDefinition() : owner;
                        if (ownerDef == _db || ownerDef == method.DeclaringType) continue;
                        Walk(Initializer(ownerDef), 0, seen, needs, ref touches, ref unknown);
                    }
                }
                catch { }
            }

            static MethodBase DefaultConstructor(Type t)
            {
                try
                {
                    return (t.IsGenericType && !t.IsGenericTypeDefinition ? t.GetGenericTypeDefinition() : t).GetConstructor(
                        BindingFlags.Instance | BindingFlags.Public | BindingFlags.NonPublic | BindingFlags.DeclaredOnly, null, Type.EmptyTypes, null);
                }
                catch { return null; }
            }

            static MethodBase Initializer(Type t)
            {
                try { return (t.IsGenericType && !t.IsGenericTypeDefinition ? t.GetGenericTypeDefinition() : t).TypeInitializer; }
                catch { return null; }
            }

            void Walk(MethodBase method, int depth, HashSet<MethodBase> seen, HashSet<Type> needs, ref bool touches, ref bool unknown)
            {
                if (method == null || seen.Count >= Budget || !seen.Add(method)) return;
                byte[] il;
                Type[] typeArgs = null, methodArgs = null;
                Module module;
                try
                {
                    il = method.GetMethodBody()?.GetILAsByteArray();
                    if (il == null) return;
                    module = method.Module;
                    if (method.DeclaringType != null && method.DeclaringType.IsGenericType) typeArgs = method.DeclaringType.GetGenericArguments();
                    if (method.IsGenericMethod) methodArgs = method.GetGenericArguments();
                }
                catch { return; }
                Assembly home = method.Module.Assembly;
                foreach (IlReader.Ref r in IlReader.Tokens(il))
                {
                    MemberInfo member;
                    try
                    {
                        if (r.Kind == IlReader.Kind.Type) continue;
                        member = module.ResolveMember(r.Token, typeArgs, methodArgs);
                    }
                    catch { continue; }
                    Type owner = member?.DeclaringType;
                    if (owner == null) continue;
                    Type ownerDef = owner.IsGenericType ? owner.GetGenericTypeDefinition() : owner;
                    if (ownerDef == _db)
                    {
                        // a database method that never looks at the database's own static state (one that only
                        // works out a name or an id from a type, say) cannot miss an entry
                        if (member is MethodBase dbMethod && !ReadsState(dbMethod, 0, new HashSet<MethodBase>())) continue;
                        touches = true;
                        bool named = false;
                        if (member is MethodInfo mi && mi.IsGenericMethod)
                            foreach (Type arg in mi.GetGenericArguments())
                                if (_listed.Contains(arg)) { needs.Add(arg); named = true; }
                        if (!named) unknown = true;
                        continue;
                    }
                    if (owner.Assembly != home) continue;
                    // using a static member of another type of the game runs that type's static constructor first
                    bool isStatic = member is FieldInfo f ? f.IsStatic : member is MethodBase mb && (mb.IsStatic || mb.IsConstructor);
                    if (isStatic && ownerDef != method.DeclaringType) Walk(Initializer(ownerDef), depth, seen, needs, ref touches, ref unknown);
                    if (member is MethodBase callee && depth < _depth) Walk(callee, depth + 1, seen, needs, ref touches, ref unknown);
                }
            }
        }
    }
}
