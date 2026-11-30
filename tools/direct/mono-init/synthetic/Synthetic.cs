// Lanner Direct, mono-init: synthetic reproduction of the static-constructor ordering hazard. GPLv3, ours.
//
// Every model class below with a static field initialiser is beforefieldinit (C# marks a class so when it has static
// field initialisers and no explicit static constructor). The list in Registry is in "generated" order, sorted by
// namespace-like groups, which puts some models before the models their static initialisers ask the database for.
using System;
using System.Collections.Generic;
using System.Linq;

namespace Synthetic
{
    public abstract class Model
    {
        public string Id => Db.GetId(GetType());
        public override string ToString() => Id;
    }

    // the categories: direct children of Model
    public abstract class RunKind : Model { }
    public abstract class Charm : Model { }
    public abstract class Beast : Model { }
    public abstract class Fight : Model { }
    public abstract class Orb : Model
    {
        // Only works out ids: never looks into the database, so it is not a dependency (the real game has this shape too).
        static readonly string[] _valid = { Db.GetId<SparkOrb>(), Db.GetId<IceOrb>() };
        public static IReadOnlyList<string> Valid => _valid;
    }

    // A run kind that offers charms: asks the database for charms that are listed after it.
    public sealed class BlitzRun : RunKind
    {
        public static List<(Charm, int)> Options = new List<(Charm, int)> { (Db.Charm<Sharp>(), 2), (Db.Charm<Swift>(), 3) };
    }
    public sealed class StandardRun : RunKind { }

    public sealed class Plain : Charm { }
    public sealed class Sharp : Charm { }
    public sealed class Swift : Charm { }

    // A fight that keeps its beasts in a static: asks for beasts, and the whole Fight category is listed before Beast.
    public sealed class AntFight : Fight
    {
        static readonly Beast[] _ants = { Db.Beast<Ant>(), Db.Beast<Ant>() };
        public IReadOnlyList<Beast> Ants => _ants;
    }
    public sealed class QuietFight : Fight { }

    public sealed class Ant : Beast { }
    // Asks for a beast of its own category that is listed after it.
    public sealed class Maker : Beast
    {
        public static readonly HashSet<Beast> Spawns = new HashSet<Beast> { Db.Beast<Zap>() };
    }
    public sealed class Yak : Beast { }
    public sealed class Zap : Beast { }

    public sealed class IceOrb : Orb { }
    public sealed class SparkOrb : Orb { }

    /// <summary>Stands for the game's source-generated list.</summary>
    public static class Registry
    {
        private static readonly Type[] _subtypes =
        {
            typeof(BlitzRun), typeof(StandardRun),
            typeof(Plain), typeof(Sharp), typeof(Swift),
            typeof(AntFight), typeof(QuietFight),
            typeof(Ant), typeof(Maker), typeof(Yak), typeof(Zap),
            typeof(IceOrb), typeof(SparkOrb),
        };

        public static int Count => _subtypes.Length;
        public static IReadOnlyList<Type> All => _subtypes;
    }

    /// <summary>Stands for the game's model database.</summary>
    public static class Db
    {
        private static readonly Dictionary<string, Model> _byId = new Dictionary<string, Model>();
        private static Type[] _allSubtypes;

        public static Type[] AllSubtypes
        {
            get
            {
                if (_allSubtypes != null) return _allSubtypes;
                var set = new HashSet<Type>();
                foreach (Type t in Registry.All) set.Add(t);
                return _allSubtypes = set.ToArray();
            }
        }

        public static void Init(Type[] injected = null)
        {
            foreach (Type type in injected ?? AllSubtypes)
                _byId[GetId(type)] = (Model)Activator.CreateInstance(type);
        }

        public static string GetId<T>() where T : Model => GetId(typeof(T));
        public static string GetId(Type type) => Category(type).Name.ToUpperInvariant() + "." + type.Name.ToUpperInvariant();

        static Type Category(Type type)
        {
            Type c = type;
            while (c.BaseType != typeof(Model)) c = c.BaseType;
            return c;
        }

        public static T Charm<T>() where T : Charm => Get<T>();
        public static T Beast<T>() where T : Beast => Get<T>();
        private static T Get<T>() where T : Model => (T)_byId[GetId<T>()];
        private static Model Get(Type type) => _byId[GetId(type)];

        public static IEnumerable<Model> All => _byId.Values;
        public static IEnumerable<Charm> AllCharms => AllSubtypes.Where(t => t.IsSubclassOf(typeof(Charm))).Select(t => (Charm)Get(t));
        public static IEnumerable<Beast> AllBeasts => AllSubtypes.Where(t => t.IsSubclassOf(typeof(Beast))).Select(t => (Beast)Get(t));
        public static IEnumerable<Fight> AllFights => AllSubtypes.Where(t => t.IsSubclassOf(typeof(Fight))).Select(t => (Fight)Get(t));
        public static IEnumerable<RunKind> AllRunKinds => AllSubtypes.Where(t => t.IsSubclassOf(typeof(RunKind))).Select(t => (RunKind)Get(t));
        public static IEnumerable<Orb> AllOrbs => AllSubtypes.Where(t => t.IsSubclassOf(typeof(Orb))).Select(t => (Orb)Get(t));
    }

    /// <summary>What the game does later: first use of the statics, long after Init.</summary>
    public static class Later
    {
        public static void UseStatics()
        {
            if (BlitzRun.Options.Count != 2 || !ReferenceEquals(BlitzRun.Options[0].Item1, Db.Charm<Sharp>()))
                throw new InvalidOperationException("BlitzRun.Options does not hold the database's own Sharp");
            if (!Maker.Spawns.Contains(Db.Beast<Zap>())) throw new InvalidOperationException("Maker.Spawns lacks the database's own Zap");
            var fight = (AntFight)Db.AllFights.First();
            if (!ReferenceEquals(fight.Ants[0], Db.Beast<Ant>())) throw new InvalidOperationException("AntFight does not hold the database's own Ant");
            if (Orb.Valid.Count != 2) throw new InvalidOperationException("Orb.Valid");
        }
    }
}
