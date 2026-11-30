// Randomised bursts against the model (Model.cs), with the buffer off and on, checking the safety rules of
// docs/direct/input-3.md as invariants. GPLv3, ours; contains no game code.
//
//   InputFeelSim [runs=4000] [seed=1] [verbose]      exit 0 when every invariant held in every run
using System;
using System.Collections.Generic;
using System.Linq;

namespace Lanner.Direct.InputFeel.Sim
{
    sealed class Press
    {
        public long Tag; public string Action; public double Down, Up;
        public string Intent; public int Card; public long PairSelect;
    }

    sealed class Result
    {
        public List<string> Violations = new List<string>();
        public bool Completed, WrongPair, Feasible; public int Held, Passed, Delivered, Dropped, Presses;
        public double MaxWait;
    }

    sealed class Config
    {
        public double FrameMs, HitchP, Cadence; public bool LannerFlush, Undo, Clean; public int Seed;
    }

    static class Program
    {
        sealed class Sink : ISink
        {
            public readonly List<Held> Out = new List<Held>();
            public int Drops;
            public readonly List<string> Lines = new List<string>();
            public void Inject(Held press) { Out.Add(press); Lines.Add($"buffer: inject {press.Tag} {press.Action} arrived {press.ArrivedMs}"); }
            public void Dropped(int presses, string reason) { Drops += presses; Lines.Add($"buffer: dropped {presses}: {reason}"); }
        }

        static List<Press> Script(Game game, Random rng, Config c, out List<int> plan)
        {
            var presses = new List<Press>();
            var hand = game.Hand.Select(x => x.Id).ToList();
            int focus = game.Focus;
            double t = 500;
            long tag = 0;
            Press Add(string action, string intent, int card = 0, long pair = 0)
            {
                double gap = c.Cadence * (c.Clean ? 1.0 : 0.7 + 0.6 * rng.NextDouble());
                double hold = Math.Min(30 + 60 * rng.NextDouble(), gap - 10);
                var p = new Press { Tag = ++tag, Action = action, Down = t, Up = t + hold, Intent = intent, Card = card, PairSelect = pair };
                presses.Add(p); t += gap;
                return p;
            }
            int n = 1 + rng.Next(Math.Min(4, hand.Count));
            plan = hand.OrderBy(_ => rng.Next()).Take(n).ToList();
            foreach (int card in plan)
            {
                int at = hand.IndexOf(card);
                for (; focus < at; focus++) Add("ui_right", "nav");
                for (; focus > at; focus--) Add("ui_left", "nav");
                Press s = Add("ui_select", "select", card);
                Add("ui_select", "confirm", card, s.Tag);
                hand.RemoveAt(at);
                focus = hand.Count == 0 ? -1 : Math.Min(at, hand.Count - 1);
            }
            Add("ui_end_turn", "end");
            if (!c.Clean && rng.Next(10) < 3) Add("ui_end_turn", "end-again");
            if (!c.Clean && rng.Next(10) < 3) { Press s = Add("ui_select", "late", -1); Add("ui_select", "late", -1, s.Tag); }
            return presses;
        }

        static Result Run(Config c, bool bufferOn)
        {
            var script = new Random(c.Seed);
            var frames = new Random(c.Seed * 7919 + 1);
            var game = new Game(c.Seed, 3 + script.Next(5)) { UndoPossible = c.Undo };
            if (!c.Clean)
                foreach (Card card in game.Hand)
                {
                    if (script.Next(100) < 8) card.Cost = 9;
                    card.Draws = script.Next(100) < 20;
                }
            List<Press> presses = Script(game, script, c, out List<int> plan);
            var unplayable = game.Hand.Where(x => x.Cost > 3).Select(x => x.Id).ToHashSet();
            var byTag = presses.ToDictionary(p => p.Tag);
            var events = new List<(double t, Press p, bool down)>();
            foreach (Press p in presses) { events.Add((p.Down, p, true)); events.Add((p.Up, p, false)); }
            events.Sort((a, b) => a.t.CompareTo(b.t));
            var sink = new Sink();
            bool trace = bufferOn && Environment.GetEnvironmentVariable("SIM_TRACE") == c.Seed.ToString();
            var buffer = new PressBuffer(game, sink);
            var r = new Result { Presses = presses.Count };
            var delivered = new List<long>();
            var late = new List<Held>();
            double now = 0, end = events[events.Count - 1].t + 5000;
            int next = 0;

            void DeliverPress(long tag, string action, bool injected, double arrived)
            {
                if (delivered.Contains(tag)) r.Violations.Add($"press {tag} delivered twice");
                if (delivered.Count > 0 && delivered[delivered.Count - 1] > tag) r.Violations.Add($"press {tag} delivered after {delivered[delivered.Count - 1]}");
                delivered.Add(tag);
                game.CurrentInjected = injected;
                game.Deliver(action, true, tag);
                game.CurrentInjected = false;
            }
            void DeliverHeld(Held h)
            {
                DeliverPress(h.Tag, h.Action, true, h.ArrivedMs);
                if (h.Released) { game.CurrentInjected = true; game.Deliver(h.Action, false, h.Tag); game.CurrentInjected = false; }
            }

            while (now < end)
            {
                bool hitch = !c.Clean && frames.NextDouble() < c.HitchP;
                double dt = hitch ? 50 + 300 * frames.NextDouble() : c.FrameMs;
                now += dt;
                game.NextFrame();
                // the engine's input flush at the start of the iteration: first what was parsed during the last process step
                foreach (Held h in late) DeliverHeld(h);
                late.Clear();
                while (next < events.Count && events[next].t <= now)
                {
                    var e = events[next++];
                    if (!bufferOn) { if (e.down) DeliverPress(e.p.Tag, e.p.Action, false, e.t); else game.Deliver(e.p.Action, false, e.p.Tag); continue; }
                    bool pass = buffer.OnEvent(e.p.Action, e.down, (long)now, e.p.Tag);
                    if (trace) sink.Lines.Add($"t {now:F0} frame {game.Frame}: press {e.p.Tag} {(e.down ? "down" : "up")} {(pass ? "passes" : "kept")}");
                    if (!pass) continue;
                    if (e.down) DeliverPress(e.p.Tag, e.p.Action, false, e.t); else game.Deliver(e.p.Action, false, e.p.Tag);
                }
                if (frames.Next(10) < 8) game.RunDeferred();   // a physics step ran: deferred calls before the process step
                if (bufferOn)
                {
                    buffer.OnFrame((long)now);
                    foreach (Held h in sink.Out)
                    {
                        double waited = now - h.ArrivedMs;
                        r.MaxWait = Math.Max(r.MaxWait, waited);
                        if (waited > PressBuffer.DefaultExpiryMs + 2) r.Violations.Add($"press {h.Tag} handed over {waited:F0} ms after it arrived");
                        if (!byTag.ContainsKey(h.Tag)) r.Violations.Add($"press {h.Tag} was never pressed");
                    }
                    if (sink.Out.Count > 1) r.Violations.Add("two presses handed over in one frame");
                }
                game.RunDeferred();
                game.Advance(dt);
                game.EndProcess();
                if (bufferOn)
                {
                    if (c.LannerFlush) { foreach (Held h in sink.Out) DeliverHeld(h); game.RunDeferred(); }
                    else late.AddRange(sink.Out);
                    sink.Out.Clear();
                }
            }

            if (trace)
            {
                foreach (Press p in presses) Console.WriteLine($"  press {p.Tag} {p.Action} {p.Intent} card {p.Card} pair {p.PairSelect} down {p.Down:F0} up {p.Up:F0}");
                foreach (Entry e in game.Log) Console.WriteLine($"  game: {e.What} card {e.Card} tag {e.Tag} pair {e.Pair} turn {e.Turn}{(e.Injected ? " injected" : "")}");
                foreach (string line in sink.Lines) Console.WriteLine("  " + line);
            }
            // ---- the rules, read off the model's own log ----
            var ends = new Dictionary<int, int>();
            foreach (Entry e in game.Log)
            {
                byTag.TryGetValue(e.Tag, out Press p);
                switch (e.What)
                {
                    case "play-request":
                        if (p == null || p.Intent != "confirm" && p.Intent != "late" || p.PairSelect != e.Pair)
                        { r.WrongPair = true; if (bufferOn) r.Violations.Add($"press {e.Tag} ({p?.Intent}) confirmed card {e.Card} picked up by press {e.Pair}"); }
                        break;
                    case "end-request":
                        ends[e.Turn] = ends.GetValueOrDefault(e.Turn) + 1;
                        if (e.Turn != 1) r.Violations.Add($"End Turn press {e.Tag} ended turn {e.Turn}");
                        break;
                    case "undo-request":
                    case "UN-ENDED":
                        if (!c.Undo || e.Injected) r.Violations.Add($"{e.What} by press {e.Tag}" + (e.Injected ? " (a held press)" : ""));
                        break;
                    case "select":
                        if (e.Injected && e.Turn != 1) r.Violations.Add($"held press {e.Tag} picked a card up in turn {e.Turn}");
                        break;
                }
            }
            foreach (var kv in ends) if (kv.Value > 1 && !c.Undo) r.Violations.Add($"turn {kv.Key} ended {kv.Value} times");
            var played = game.Log.Where(e => e.What == "played" && e.Turn == 1).Select(e => e.Card).ToList();
            r.Completed = played.SequenceEqual(plan) && game.Log.Any(e => e.What == "turn-ended" && e.Turn == 1)
                && !game.Log.Any(e => e.What == "UN-ENDED");
            var costs = game.Log.Where(e => e.What == "select-refused").Select(e => e.Card).ToHashSet();
            r.Feasible = !plan.Any(costs.Contains) && unplayable.Count(plan.Contains) == 0;
            r.Held = buffer.HeldCount; r.Passed = buffer.Passed; r.Delivered = buffer.Delivered; r.Dropped = buffer.DroppedCount;
            if (bufferOn && c.Clean && buffer.HeldCount > 0) r.Violations.Add($"{buffer.HeldCount} presses held although every press had a settled frame of its own");
            return r;
        }

        static int Main(string[] args)
        {
            int runs = args.Length > 0 ? int.Parse(args[0]) : 4000;
            int seed0 = args.Length > 1 ? int.Parse(args[1]) : 1;
            bool verbose = args.Contains("verbose");
            double[] hitch = { 0, 0.02, 0.05, 0.15 };
            int bad = 0, offWrong = 0, onDone = 0, offDone = 0, held = 0, delivered = 0, dropped = 0, presses = 0, clean = 0, playable = 0, onDoneP = 0, offDoneP = 0;
            double maxWait = 0;
            var perHitch = new Dictionary<double, int[]>();
            for (int i = 0; i < runs; i++)
            {
                var rng = new Random(seed0 * 1000003 + i);
                var c = new Config
                {
                    Seed = seed0 * 1000003 + i, FrameMs = rng.Next(2) == 0 ? 16.7 : 33.3, HitchP = hitch[rng.Next(hitch.Length)],
                    Cadence = 60 + 190 * rng.NextDouble(), LannerFlush = rng.Next(2) == 0, Undo = rng.Next(5) == 0, Clean = i % 10 == 0,
                };
                if (c.Clean) { c.HitchP = 0; c.Cadence = Math.Max(c.Cadence, 5 * c.FrameMs); clean++; }
                Result off = Run(c, false), on = Run(c, true);
                if (!perHitch.TryGetValue(c.HitchP, out int[] row)) perHitch[c.HitchP] = row = new int[6];
                row[0]++; if (off.Completed) row[1]++; if (on.Completed) row[2]++;
                if (on.Feasible) { row[3]++; if (off.Completed) row[4]++; if (on.Completed) row[5]++; }
                if (off.WrongPair) offWrong++;
                if (off.Completed) offDone++;
                if (on.Completed) onDone++;
                held += on.Held; delivered += on.Delivered; dropped += on.Dropped; presses += on.Presses; maxWait = Math.Max(maxWait, on.MaxWait);
                if (c.Clean) { playable++; if (off.Completed) offDoneP++; if (on.Completed) onDoneP++; }
                if (on.Violations.Count > 0)
                {
                    bad++;
                    if (bad <= 10 || verbose)
                        Console.WriteLine($"VIOLATION seed {c.Seed} frame {c.FrameMs} hitch {c.HitchP} cadence {c.Cadence:F0} flush {(c.LannerFlush ? "same-frame" : "next-frame")} undo {c.Undo}: {string.Join("; ", on.Violations.Take(4))}");
                }
            }
            Console.WriteLine($"inputfeel-sim: {runs} bursts, {presses} presses; with the buffer: {held} held, {delivered} of those delivered, {dropped} dropped, longest wait {maxWait:F0} ms");
            Console.WriteLine($"inputfeel-sim: turn played exactly as planned: buffer off {offDone} ({100.0 * offDone / runs:F1} %), buffer on {onDone} ({100.0 * onDone / runs:F1} %)");
            foreach (var kv in perHitch.OrderBy(k => k.Key))
                Console.WriteLine($"inputfeel-sim:   long-frame chance {kv.Key:F2}: {kv.Value[0]} bursts, as planned off {100.0 * kv.Value[1] / kv.Value[0]:F1} %, on {100.0 * kv.Value[2] / kv.Value[0]:F1} %; of the {kv.Value[3]} whose cards were all playable: off {100.0 * kv.Value[4] / Math.Max(1, kv.Value[3]):F1} %, on {100.0 * kv.Value[5] / Math.Max(1, kv.Value[3]):F1} %");
            Console.WriteLine($"inputfeel-sim: clean bursts (no long frame, presses 5 frames apart): {clean}, as planned off {offDoneP}, on {onDoneP}");
            Console.WriteLine($"inputfeel-sim: bursts where a press confirmed a card another pair picked up: buffer off {offWrong}, buffer on 0 required");
            Console.WriteLine($"inputfeel-sim: runs with a violated rule (buffer on): {bad}");
            bool ok = bad == 0 && offWrong > 0 && onDone >= offDone && onDoneP == offDoneP;
            Console.WriteLine("inputfeel-sim: " + (ok ? "PASS" : "FAIL"));
            return ok ? 0 : 1;
        }
    }
}
