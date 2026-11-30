// A MODEL of the gates of Slay the Spire 2's controller card play, written by us from reading how the game behaves
// (docs/direct/input-3.md, section 2 lists each rule and where it was read). GPLv3, ours; contains no game code.
// It exists to run the buffer's rules against thousands of bursts; it is not the game and proves nothing about it.
using System;
using System.Collections.Generic;
using System.Linq;

namespace Lanner.Direct.InputFeel.Sim
{
    public sealed class Card { public int Id, Cost; public bool Single, Draws; }

    public sealed class Entry { public string What; public int Card, Turn; public long Tag, Pair; public bool Injected; }

    public sealed class Game : IGameView
    {
        sealed class Selection { public long Id; public Card Card; public bool Started, Queued; public long SelectTag; }
        sealed class Act { public string Kind; public Card Card; public int Turn; public long Tag; }

        public bool UndoPossible;          // the button comes back as "undo" after End Turn (multiplayer); single-player: false
        public int EnemyTurnMs = 1500, UndoWindowMs = 600;
        readonly Random _rng;
        public readonly List<Card> Hand = new List<Card>();
        readonly List<Card> _picked = new List<Card>();
        public int Focus = -1;             // index into Hand, -1: not on a hand card
        int _lastFocus;
        public int Energy = 3, Turn = 1;
        Selection _open;
        readonly List<Selection> _dying = new List<Selection>();
        readonly List<(Card card, long tag)> _deferred = new List<(Card, long)>();
        readonly List<Act> _actions = new List<Act>();
        Act _running; double _runLeft;
        public bool ActionsDisabled, EndEnabled = true, Ready, InCombat = true;
        bool _endPressed; double _enemyLeft = -1, _undoLeft = -1;
        long _ids = 100, _frame; int _cards;
        public readonly List<Entry> Log = new List<Entry>();
        public bool CurrentInjected;

        public Game(int seed, int handSize)
        {
            _rng = new Random(seed);
            Draw(handSize);
            Focus = _lastFocus = Hand.Count / 2;
        }

        public Card NewCard() => new Card { Id = ++_cards, Cost = 0, Single = _rng.Next(2) == 0, Draws = false };
        void Draw(int n) { for (int i = 0; i < n; i++) Hand.Add(NewCard()); }
        void Say(string what, int card, long tag) => Log.Add(new Entry { What = what, Card = card, Turn = Turn, Tag = tag, Injected = CurrentInjected });

        // ---- what the buffer reads ----
        public bool Refresh() => true;
        public bool Play => InCombat;
        public bool Busy => _open != null || _dying.Count > 0;
        public long OpenId => _open?.Id ?? 0;
        public bool CardFocused => Focus >= 0 && Focus < Hand.Count;
        public bool EndTurnOpen => EndEnabled && !Ready;
        public bool CanSelect => !ActionsDisabled;
        public long HandKey { get { long k = 17; foreach (Card c in Hand) k = k * 31 + c.Id; return k; } }
        public long Frame => _frame;
        public void NextFrame() => _frame++;

        bool CanPlay(Card c) => c.Cost <= Energy;

        void FocusDefault() { Focus = Hand.Count == 0 ? -1 : Math.Max(0, Math.Min(_lastFocus, Hand.Count - 1)); }

        // ---- one action event, as the game's handlers take it ----
        public void Deliver(string action, bool pressed, long tag)
        {
            if (action == "ui_select" && pressed) Select(tag);
            else if (action == "ui_end_turn") EndTurn(pressed, tag);
            else if ((action == "ui_left" || action == "ui_right") && pressed)
            {
                // navigation is restricted while a card is in selection; otherwise the focus moves along the hand
                if (_open == null && Focus >= 0) { Focus = Math.Max(0, Math.Min(Hand.Count - 1, Focus + (action == "ui_right" ? 1 : -1))); _lastFocus = Focus; }
            }
            else if (action == "ui_cancel" && pressed && _open != null) Cancel(_open);
        }

        void Select(long tag)
        {
            // A selection node takes the press first for as long as it is in the tree, also in the frame it was queued for deletion.
            if (_open != null)
            {
                Selection s = _open;
                if (!CanPlay(s.Card)) { Cancel(s); return; }
                Say("play-request", s.Card.Id, tag);
                Log[Log.Count - 1].Pair = s.SelectTag;   // the press that picked the card up
                _actions.Add(new Act { Kind = "play", Card = s.Card, Tag = tag });
                s.Queued = true; _open = null; _dying.Add(s);
                FocusDefault();
                return;
            }
            if (_dying.Count > 0)
            {
                Selection s = _dying[_dying.Count - 1];
                // a second confirm in the frame of the first asks for the same play again; the game cancels the duplicate when it runs
                if (s.Started && !s.Card.Single && CanPlay(s.Card)) _actions.Add(new Act { Kind = "play", Card = s.Card, Tag = -1 });
                Say("swallowed", s.Card.Id, tag);
                return;
            }
            // otherwise the focused hand card answers, deferred to the end of this round of calls
            if (Focus >= 0 && Focus < Hand.Count) _deferred.Add((Hand[Focus], tag));
            else Say("nothing", 0, tag);
        }

        public void RunDeferred()
        {
            foreach ((Card card, long tag) in _deferred)
            {
                if (!InCombat || Busy || ActionsDisabled || !Hand.Contains(card)) { Say("select-dropped", card.Id, tag); continue; }
                int at = Hand.IndexOf(card);
                Hand.RemoveAt(at); _picked.Add(card);
                var s = new Selection { Id = ++_ids, Card = card, SelectTag = tag };
                if (!CanPlay(card))
                {
                    Say("select-refused", card.Id, tag);
                    _picked.Remove(card); Hand.Insert(Math.Min(at, Hand.Count), card);
                    s.Queued = true; _dying.Add(s); Focus = Hand.IndexOf(card);
                    continue;
                }
                s.Started = true; _open = s;
                Say("select", card.Id, tag);
                Focus = card.Single ? -1 : Focus;
            }
            _deferred.Clear();
        }

        void Cancel(Selection s)
        {
            _open = null; s.Queued = true; _dying.Add(s);
            _picked.Remove(s.Card); Hand.Insert(Math.Min(_lastFocus, Hand.Count), s.Card); Focus = Hand.IndexOf(s.Card);
            Say("cancel", s.Card.Id, 0);
        }

        void EndTurn(bool pressed, long tag)
        {
            if (!EndEnabled) return;
            if (pressed) { _endPressed = true; return; }
            if (!_endPressed) return;
            _endPressed = false;
            if (Busy) { Say("end-dropped", 0, tag); return; }
            EndEnabled = false;
            if (!Ready) { Say("end-request", 0, tag); _actions.Add(new Act { Kind = "end", Turn = Turn, Tag = tag }); }
            else { Say("undo-request", 0, tag); _actions.Add(new Act { Kind = "undo", Turn = Turn, Tag = tag }); }
        }

        /// <summary>The end of the process step: nodes queued for deletion go away.</summary>
        public void EndProcess() => _dying.Clear();

        /// <summary>The game's own action queue: one action after another, at its animation pace.</summary>
        public void Advance(double ms)
        {
            if (_enemyLeft >= 0 && (_enemyLeft -= ms) < 0) NewTurn();
            if (_undoLeft >= 0 && (_undoLeft -= ms) < 0 && Ready) { EndEnabled = false; _enemyLeft = EnemyTurnMs; }
            if (_running != null && (_runLeft -= ms) > 0) return;
            if (_running != null)
            {
                if (_running.Card.Draws && InCombat) { Hand.Add(NewCard()); if (Focus < 0 && _open == null) FocusDefault(); }
                _running = null;
            }
            while (_running == null && _actions.Count > 0 && _enemyLeft < 0)
            {
                Act a = _actions[0]; _actions.RemoveAt(0);
                if (a.Kind == "play")
                {
                    if (!_picked.Contains(a.Card)) continue;
                    if (!CanPlay(a.Card)) { _picked.Remove(a.Card); Hand.Add(a.Card); continue; }
                    _picked.Remove(a.Card); Energy -= a.Card.Cost;
                    Say("played", a.Card.Id, a.Tag);
                    _running = a; _runLeft = 150 + _rng.Next(250);
                }
                else if (a.Kind == "end" && a.Turn == Turn && !Ready)
                {
                    ActionsDisabled = true; Ready = true; Say("turn-ended", 0, a.Tag);
                    if (UndoPossible) { EndEnabled = true; _undoLeft = UndoWindowMs; } else _enemyLeft = EnemyTurnMs;
                }
                else if (a.Kind == "undo" && a.Turn == Turn && Ready && _enemyLeft < 0)
                {
                    Ready = false; ActionsDisabled = false; EndEnabled = true; _undoLeft = -1; Say("UN-ENDED", 0, a.Tag);
                }
            }
        }

        void NewTurn()
        {
            _enemyLeft = -1; Turn++; Ready = false; ActionsDisabled = false; EndEnabled = true; Energy = 3;
            if (_open != null) { _dying.Add(_open); _open = null; }
            Hand.Clear(); _picked.Clear(); Draw(5); _lastFocus = Hand.Count / 2; FocusDefault();
            Say("turn-started", 0, 0);
        }
    }
}
