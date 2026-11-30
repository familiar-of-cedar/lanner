// Lanner Direct input buffer: the rules. GPLv3, ours; contains no game code and names no engine type.
// docs/direct/input-3.md is the specification; sim/ checks these rules against a model of the game's gates.
using System;
using System.Collections.Generic;

namespace Lanner.Direct.InputFeel
{
    public enum Kind { Other, Select, EndTurn, Cancel }

    /// <summary>What the rules read of the game, sampled when asked. Every member is a read; nothing is written.</summary>
    public interface IGameView
    {
        /// <summary>False when the sample could not be taken (a name is gone after a game update): the buffer then passes everything.</summary>
        bool Refresh();
        /// <summary>Single-player combat in progress, the combat room is the current screen, no overlay, no transition,
        /// the game's window has focus, the hand is in its play mode and input is the controller's.</summary>
        bool Play { get; }
        /// <summary>The game's own "a card is in selection" (true until that node is freed, which is what gates the next card).</summary>
        bool Busy { get; }
        /// <summary>Identity of the card selection that is open and can still be confirmed; 0 when none.</summary>
        long OpenId { get; }
        /// <summary>The focus is on a card lying in the hand (a select press would pick it up).</summary>
        bool CardFocused { get; }
        /// <summary>The game lets cards be picked up now (false from End Turn taking effect until the next turn begins, and while peeking).</summary>
        bool CanSelect { get; }
        /// <summary>The game would take an End Turn press now and it would end, not un-end, the turn.</summary>
        bool EndTurnOpen { get; }
        /// <summary>Changes whenever the cards lying in the hand change.</summary>
        long HandKey { get; }
        long Frame { get; }
    }

    public interface ISink
    {
        /// <summary>Hand one held press (and its release, when it has arrived) to the game now.</summary>
        void Inject(Held press);
        void Dropped(int presses, string reason);
    }

    public sealed class Held
    {
        public string Action;
        public Kind Kind;
        public long ArrivedMs;
        public bool Released;
        public long Tag;
    }

    public sealed class PressBuffer
    {
        public const int DefaultExpiryMs = 400;
        public const int MaxQueue = 8;
        /// <summary>Frames after a delivered select or confirm before "the game did not take it" is believed (an injected event can be read a frame late).</summary>
        public const int OutcomeGraceFrames = 2;

        readonly IGameView _view;
        readonly ISink _sink;
        readonly int _expiryMs;
        readonly List<Held> _queue = new List<Held>();
        readonly HashSet<string> _swallowRelease = new HashSet<string>();

        enum Await { None, Open, Close }
        Await _await;
        long _awaitFrame;
        long _pairId;          // the selection our own select opened and whose confirm is still to come
        long _closingId;       // the selection a delivered confirm should close
        long _lastDeliveryFrame = -1;
        long _handKey;
        bool _handKeyValid;
        long _endTurnFrame = -1;
        long _quietUntilMs = -1; // after giving up on a burst: the rest of that burst is dropped until the player pauses
        long _seenMs = -1;
        long _pairDropUntilMs = -1; // a select the game would not have taken was dropped; so is its confirm, if it comes by then
        /// <summary>A frame longer than this is time the game did not read input in; it does not count as the player pausing.</summary>
        public const int LongFrameMs = 50;

        public int Passed, HeldCount, Delivered, DroppedCount;
        public int QueueLength => _queue.Count;
        public int ExpiryMs => _expiryMs;

        public PressBuffer(IGameView view, ISink sink, int expiryMs = DefaultExpiryMs)
        {
            _view = view; _sink = sink; _expiryMs = Math.Max(50, Math.Min(1000, expiryMs));
        }

        public static Kind KindOf(string action) =>
            action == "ui_select" ? Kind.Select : action == "ui_end_turn" ? Kind.EndTurn
            : action == "ui_cancel" || action == "mega_pause_and_back" ? Kind.Cancel : Kind.Other;

        /// <summary>An action event of the game's own arrived. True: let it through untouched. False: it is held (or was dropped).</summary>
        public bool OnEvent(string action, bool pressed, long nowMs, long tag = 0)
        {
            Seen(nowMs);
            if (!pressed)
            {
                for (int i = _queue.Count - 1; i >= 0; i--)
                    if (_queue[i].Action == action && !_queue[i].Released) { _queue[i].Released = true; return false; }
                return !_swallowRelease.Remove(action);
            }
            _swallowRelease.Remove(action);
            if (!_view.Refresh() || !_view.Play)
            {
                Reset();
                return true;
            }
            Kind kind = KindOf(action);
            if (kind == Kind.Cancel)
            {
                // Backing out is never held and never dropped; whatever waited behind it is given up.
                _await = Await.None; _pairId = 0; _closingId = 0;
                GiveUp("cancelled", nowMs);
                _quietUntilMs = -1;
                return true;
            }
            if (_quietUntilMs >= 0)
            {
                if (nowMs <= _quietUntilMs)
                {
                    _quietUntilMs = nowMs + _expiryMs;
                    _swallowRelease.Add(action);
                    DroppedCount++;
                    _sink.Dropped(1, "the rest of that burst");
                    return false;
                }
                _quietUntilMs = -1;
            }
            // A select with no card under the focus and none open is a press on something else in the fight (a potion, a relic).
            if (kind == Kind.Select && _queue.Count == 0 && _await == Await.None && _view.OpenId == 0 && !_view.Busy && !_view.CardFocused) kind = Kind.Other;
            long frame = _view.Frame;
            if (kind == Kind.Select && _queue.Count == 0 && _await == Await.None && _view.OpenId == 0)
            {
                bool second = _pairDropUntilMs >= 0 && nowMs <= _pairDropUntilMs;
                _pairDropUntilMs = -1;
                if (second || !_view.CanSelect)
                {
                    // The hand is closed (the turn is over or not yet begun): the game would drop this press, and its
                    // confirm could then pick a card up by itself. Both halves of the pair are dropped instead.
                    if (!second) _pairDropUntilMs = nowMs + _expiryMs;
                    _swallowRelease.Add(action);
                    DroppedCount++;
                    _sink.Dropped(1, second ? "its card was not picked up" : "the hand is closed");
                    return false;
                }
            }
            if (_queue.Count == 0 && _await == Await.None && frame != _lastDeliveryFrame)
            {
                if (kind == Kind.Select)
                {
                    if (_view.OpenId != 0) { _pairId = 0; _closingId = _view.OpenId; _await = Await.Close; }
                    else if (_view.Busy) return Hold(action, kind, nowMs, tag);
                    else _await = Await.Open;
                    _awaitFrame = frame;
                }
                else if (kind == Kind.EndTurn)
                {
                    if (_view.OpenId == 0 && _view.Busy) return Hold(action, kind, nowMs, tag);
                    _endTurnFrame = frame;
                }
                _lastDeliveryFrame = frame;
                Passed++;
                return true;
            }
            return Hold(action, kind, nowMs, tag);
        }

        bool Hold(string action, Kind kind, long nowMs, long tag)
        {
            if (kind == Kind.EndTurn && (_endTurnFrame >= 0 && _view.Frame - _endTurnFrame <= OutcomeGraceFrames || _queue.Exists(h => h.Kind == Kind.EndTurn)))
            {
                // a second End Turn right behind the first is the same wish
                DroppedCount++;
                _swallowRelease.Add(action);
                return false;
            }
            if (_queue.Count >= MaxQueue)
            {
                _swallowRelease.Add(action);
                GiveUp("too many presses waiting", nowMs, 1);
                return false;
            }
            if (_queue.Count == 0) { _handKey = _view.HandKey; _handKeyValid = true; }
            _queue.Add(new Held { Action = action, Kind = kind, ArrivedMs = nowMs, Tag = tag });
            HeldCount++;
            return false;
        }

        /// <summary>Once per frame, from the engine's main thread.</summary>
        public void OnFrame(long nowMs)
        {
            Seen(nowMs);
            if (_queue.Count == 0 && _await == Await.None) return;
            if (!_view.Refresh() || !_view.Play) { Reset(); return; }
            long frame = _view.Frame;
            bool resolved = false;
            if (_await == Await.Open && frame > _awaitFrame)
            {
                if (_view.OpenId != 0) { _pairId = _view.OpenId; _await = Await.None; resolved = true; }
                else if (frame - _awaitFrame >= OutcomeGraceFrames)
                {
                    // The game did not pick the card up (it cannot be played now). Its confirm must not pick up anything.
                    _await = Await.None; _pairId = 0;
                    GiveUp("the card could not be selected", nowMs, 0, true);
                    return;
                }
            }
            else if (_await == Await.Close && frame > _awaitFrame)
            {
                if (_view.OpenId != _closingId) { _await = Await.None; _closingId = 0; resolved = true; }
                else if (frame - _awaitFrame > OutcomeGraceFrames)
                {
                    // The game did not take the confirm; the card is still in selection, as it would be without the buffer.
                    _await = Await.None; _closingId = 0;
                    GiveUp("the card was not played", nowMs);
                    return;
                }
            }
            if (_queue.Count == 0) return;
            if (nowMs - _queue[0].ArrivedMs > _expiryMs) { _await = Await.None; GiveUp("waited too long", nowMs); return; }
            if (resolved || !_handKeyValid) { _handKey = _view.HandKey; _handKeyValid = true; }
            else if (_view.HandKey != _handKey && _await == Await.None) { GiveUp("the hand changed", nowMs); return; }
            if (_await != Await.None || frame == _lastDeliveryFrame) return;

            Held head = _queue[0];
            switch (head.Kind)
            {
                case Kind.Select:
                    if (_pairId != 0)
                    {
                        if (_view.OpenId != _pairId) { GiveUp("the selection changed", nowMs); return; }
                        _closingId = _pairId; _pairId = 0; _await = Await.Close;
                    }
                    else if (_view.OpenId != 0) { _closingId = _view.OpenId; _await = Await.Close; }
                    else if (_view.Busy) return;
                    else if (!_view.CanSelect) { GiveUp("the hand is closed", nowMs); return; }
                    else if (!_view.CardFocused) { GiveUp("no card under the focus", nowMs); return; }
                    else _await = Await.Open;
                    _awaitFrame = frame;
                    break;
                case Kind.EndTurn:
                    if (_view.OpenId == 0 && _view.Busy) return;
                    if (_view.OpenId != 0 || !_view.EndTurnOpen) { GiveUp("End Turn was not available", nowMs); return; }
                    _endTurnFrame = frame;
                    break;
            }
            _queue.RemoveAt(0);
            _lastDeliveryFrame = frame;
            Delivered++;
            _sink.Inject(head);
            // Nothing pressed after End Turn in the same burst can mean anything in this turn.
            if (head.Kind == Kind.EndTurn && _queue.Count > 0) GiveUp("pressed after End Turn", nowMs);
        }

        void Seen(long nowMs)
        {
            if (_seenMs >= 0 && _quietUntilMs >= 0 && nowMs - _seenMs > LongFrameMs) _quietUntilMs += nowMs - _seenMs - LongFrameMs;
            _seenMs = nowMs;
        }

        /// <summary>
        /// The plan the waiting presses belonged to cannot be carried out: drop them, tell the player, and drop what
        /// is still to arrive of the same burst (until no press came for the expiry time), so that no later press acts in
        /// a role it was not pressed for.
        /// </summary>
        void GiveUp(string reason, long nowMs, int extra = 0, bool always = false)
        {
            int n = _queue.Count + extra;
            foreach (Held h in _queue) if (!h.Released) _swallowRelease.Add(h.Action);
            _queue.Clear();
            _handKeyValid = false;
            _pairId = 0;
            if (n == 0 && !always) return;
            _quietUntilMs = nowMs + _expiryMs;
            if (n == 0) return;
            DroppedCount += n;
            _sink.Dropped(n, reason);
        }

        /// <summary>The fight's play screen is gone (menu, overlay, pause, scene change, focus loss, touch or mouse took over).</summary>
        void Reset()
        {
            int n = _queue.Count;
            _await = Await.None; _pairId = 0; _closingId = 0; _quietUntilMs = -1; _pairDropUntilMs = -1; _handKeyValid = false;
            foreach (Held h in _queue) if (!h.Released) _swallowRelease.Add(h.Action);
            _queue.Clear();
            if (n == 0) return;
            DroppedCount += n;
            _sink.Dropped(n, "left the fight's play screen");
        }
    }
}
