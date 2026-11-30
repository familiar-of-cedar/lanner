"""The batched input driver (tools/bench/batchlib.py and run.py's --driver batched) against a fake phone: no adb, no phone."""
from pathlib import Path
import base64
import json
import os
import re
import subprocess
import sys
import tempfile
import threading
import time
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parent))
BENCH = Path(__file__).resolve().parents[1] / "bench"
sys.path.insert(0, str(BENCH))
import batchlib
import benchlib
import test_bench_modes as modes

SCRIPT = json.loads((BENCH / "scenarios" / "fight.json").read_text())


class FakeIo:
    """A phone that answers the batched driver's two kinds of calls: the press script (adb shell) and the log waits (guest)."""

    def __init__(self, cards_logged=None, refuse=False, moved=True):
        self.shells, self.guests, self.clock = [], [], 1_800_000_000_000
        self.cards, self.moves, self.refuse, self.moved = 0, 0, refuse, moved
        self.cards_logged = cards_logged

    def shell(self, script, timeout=120):
        self.shells.append(script)
        ids = [part.split()[0] for part in script.split("--es id ")[1:]]
        out = []
        for _ in ids:
            out.append(f"T0 {self.clock * 1_000_000}")
            self.clock += 55
            out.append(f"T1 {self.clock * 1_000_000}")
            self.clock += 95
        out += ['A {"ok":false,"error":"x"}' if self.refuse else 'A {"ok":true}' for _ in ids]
        return "\n".join(out)

    def guest(self, script, timeout=30):
        self.guests.append(script)
        want = int(re.search(r"-lt (\d+)", script).group(1))
        self.clock += 700
        if "'playing card'" in script.split("-lt")[0]:
            have = want if self.cards_logged is None else self.cards_logged + (want - 3 if self.cards_logged is not None else 0)
        else:
            have = want if self.moved else want - 1
        return f"count {have} t {self.clock * 1_000_000}\n"

    def now_ms(self):
        return self.clock

    def sleep(self, seconds, fixed=False):
        self.clock += int(seconds * 1000)


class TurnsAndTimelines(unittest.TestCase):
    def test_the_script_is_three_turns_of_three_cards(self):
        turns = batchlib.split_turns(SCRIPT["steps"])
        self.assertEqual([turn.cards for turn in turns], [3, 3, 3])
        self.assertEqual([len(turn.presses) for turn in turns], [9, 9, 8])
        self.assertTrue(all(turn.end_step for turn in turns))
        self.assertEqual([turn.expect_enemy_hp for turn in turns], [0.733, None, 0.178])
        flat = [button for turn in turns for button, _ in turn.presses]
        self.assertEqual(flat, [button for step in SCRIPT["steps"] for button in step["pads"]])

    def test_a_script_without_a_last_end_turn_has_a_short_last_turn(self):
        turns = batchlib.split_turns(SCRIPT["steps"][:8])
        self.assertEqual([len(turn.steps) for turn in turns], [6, 2])
        self.assertIsNone(turns[1].end_step)

    def test_gaps_pair_gap_and_end_gap(self):
        turn = batchlib.split_turns(SCRIPT["steps"])[0]
        presses = batchlib.burst_presses(turn, gap_ms=150)
        self.assertEqual([p.t_ms for p in presses], [0, 150, 300, 450, 600, 750, 900, 1050, 1200])
        self.assertEqual([p.name for p in presses], ["a", "a", "right", "a", "a", "left", "a", "a", "y"])
        self.assertEqual([p.role for p in presses][-1], "end_turn")
        slow = batchlib.burst_presses(turn, gap_ms=100, pair_gap_ms=250, end_gap_ms=400)
        self.assertEqual([b.t_ms - a.t_ms for a, b in zip(slow, slow[1:])], [250, 100, 100, 250, 100, 100, 250, 400])
        self.assertEqual(batchlib.timeline_span_ms(presses), 1200 + batchlib.DEFAULT_HOLD_MS)

    def test_the_estimate_is_far_under_the_stepwise_script(self):
        batched = batchlib.estimate_seconds(SCRIPT["steps"])
        stepwise = benchlib.script_seconds(SCRIPT["steps"])
        self.assertLess(batched, stepwise + 15)       # the enemy's turns are the game's own and stay in
        self.assertGreater(batched, 25)


class Scripts(unittest.TestCase):
    def setUp(self):
        turn = batchlib.split_turns(SCRIPT["steps"])[0]
        self.presses = batchlib.burst_presses(turn, 150, 60)
        self.ids = [f"id{i}" for i in range(len(self.presses))]

    def test_press_script_is_one_shell_line_with_the_sleeps_between_broadcasts(self):
        script = batchlib.press_script(self.presses, self.ids, call_cost_ms=55)
        self.assertEqual(script.count("cmd activity broadcast"), 9)
        self.assertEqual(script.count("sleep 0.095"), 8)            # 150 ms gap minus the broadcast's own 55 ms
        self.assertEqual(script.count("echo A $(cat"), 9)
        requests = [json.loads(base64.b64decode(part.split()[0])) for part in script.split("--es request ")[1:]]
        self.assertEqual([r["button"] for r in requests], ["a", "a", "right", "a", "a", "left", "a", "a", "y"])
        self.assertTrue(all(r["type"] == "pad" and r["action"] == "tap" and r["holdMs"] == 60 for r in requests))
        self.assertNotIn("\n", script)

    def test_a_gap_shorter_than_the_broadcast_has_no_sleep(self):
        script = batchlib.press_script(self.presses[:3], self.ids[:3], call_cost_ms=200)
        self.assertNotIn("sleep 0.", script.split("sleep 0.3")[0])

    def test_key_and_tap_requests(self):
        self.assertEqual(batchlib.Press(0, "key", "1", 40).request(), {"type": "key", "key": "1", "action": "tap", "holdMs": 40})
        self.assertEqual(batchlib.Press(0, "tap", "0.5,0.25", 40).request(), {"type": "tap", "x": 0.5, "y": 0.25, "holdMs": 40})
        with self.assertRaises(ValueError):
            batchlib.Press(0, "swipe", "x").request()

    def test_output_parsing(self):
        io = FakeIo()
        out = io.shell(batchlib.press_script(self.presses, self.ids))
        stamps = batchlib.parse_press_output(out, 9)
        self.assertEqual(len(stamps), 9)
        self.assertEqual([done - sent for sent, done in stamps], [55] * 9)
        with self.assertRaises(ValueError):
            batchlib.parse_press_output(out, 10)
        with self.assertRaises(ValueError):
            batchlib.parse_press_output(FakeIo(refuse=True).shell(batchlib.press_script(self.presses, self.ids)), 9)

    def test_log_wait_script_really_waits_for_the_line_and_times_out(self):
        with tempfile.TemporaryDirectory() as folder:
            log = Path(folder) / "godot log.txt"
            log.write_text("[INFO] Player 1 playing card STRIKE (targeting X)\n")
            script = batchlib.log_wait_script(str(log), batchlib.PLAYING, 3, timeout_s=10)

            def writer():
                for _ in range(2):
                    time.sleep(0.4)
                    with open(log, "a") as handle:
                        handle.write("[INFO] Player 1 playing card DEFEND (no target)\n")
            thread = threading.Thread(target=writer)
            thread.start()
            began = time.monotonic()
            out = subprocess.run(["sh", "-c", script], capture_output=True, text=True).stdout
            took = time.monotonic() - began
            thread.join()
            count, wall_ms = batchlib.parse_wait_output(out)
            self.assertEqual(count, 3)
            self.assertTrue(0.7 < took < 3, took)       # returned when the third line came, not at the timeout
            self.assertAlmostEqual(wall_ms / 1000.0, time.time(), delta=5)
            began = time.monotonic()
            out = subprocess.run(["sh", "-c", batchlib.log_wait_script(str(log), batchlib.PLAYING, 9, timeout_s=1)], capture_output=True, text=True).stdout
            self.assertEqual(batchlib.parse_wait_output(out)[0], 3)
            self.assertLess(time.monotonic() - began, 4)
            counts = subprocess.run(["sh", "-c", batchlib.count_script(str(log))], capture_output=True, text=True).stdout
            self.assertEqual(batchlib.parse_counts(counts), {"playing_card": 3, "performing_move": 0})
            missing = subprocess.run(["sh", "-c", batchlib.count_script(str(log) + ".none")], capture_output=True, text=True).stdout
            self.assertEqual(batchlib.parse_counts(missing), {"playing_card": 0, "performing_move": 0})

    def test_log_wait_script_refuses_a_pattern_that_needs_quoting(self):
        with self.assertRaises(ValueError):
            batchlib.log_wait_script("/x", "it's", 1)
        self.assertIsNone(batchlib.parse_wait_output(None))
        self.assertIsNone(batchlib.parse_wait_output("nothing"))


class RunningATurn(unittest.TestCase):
    def setUp(self):
        self.turn = batchlib.split_turns(SCRIPT["steps"])[0]

    def test_one_adb_round_trip_then_two_log_waits(self):
        io = FakeIo()
        result = batchlib.run_turn_burst(io, self.turn, batchlib.CallIds("t"), "/log", {"playing_card": 0, "performing_move": 0})
        self.assertEqual(len(io.shells), 1)
        self.assertEqual(len(io.guests), 2)
        self.assertIn("-lt 3", io.guests[0])
        self.assertIn("-lt 1", io.guests[1])
        self.assertEqual((result.cards_logged, result.cards_expected, result.registered, result.moves_logged), (3, 3, True, 1))
        self.assertIsNone(result.timed_out)
        self.assertEqual(result.gaps_ms(), [150] * 8)       # the fake's 55 ms call + 95 ms of sleep
        self.assertTrue(result.t_cards_done_ms and result.t_enemy_started_ms)

    def test_wants_are_relative_to_the_counts_before_the_turn(self):
        io = FakeIo()
        batchlib.run_turn_burst(io, self.turn, batchlib.CallIds("t"), "/log", {"playing_card": 6, "performing_move": 2})
        self.assertIn("-lt 9", io.guests[0])
        self.assertIn("-lt 3", io.guests[1])

    def test_a_dropped_card_is_reported_not_waited_for_forever(self):
        io = FakeIo(cards_logged=2)
        result = batchlib.run_turn_burst(io, self.turn, batchlib.CallIds("t"), "/log", {"playing_card": 0, "performing_move": 0})
        self.assertEqual((result.cards_logged, result.registered), (2, False))
        self.assertIn("2 of 3 cards", result.timed_out)
        self.assertEqual(len(io.guests), 1)

    def test_an_end_turn_that_did_not_register(self):
        result = batchlib.run_turn_burst(FakeIo(moved=False), self.turn, batchlib.CallIds("t"), "/log", {"playing_card": 0, "performing_move": 0})
        self.assertIn("End Turn did not register", result.timed_out)

    def test_a_refused_press_raises(self):
        with self.assertRaises(batchlib.BurstError):
            batchlib.run_turn_burst(FakeIo(refuse=True), self.turn, batchlib.CallIds("t"), "/log", {"playing_card": 0})

    def test_without_a_log_it_only_sends(self):
        io = FakeIo()
        result = batchlib.run_turn_burst(io, self.turn, batchlib.CallIds("t"), None, None)
        self.assertEqual((result.waited, io.guests), ("none", []))

    def test_wait_until_and_steady(self):
        clock = [0.0]
        looks = []

        def check():
            looks.append(clock[0])
            return clock[0] >= 1.0
        ok, waited = batchlib.wait_until(check, 5, 0.25, lambda: clock[0], lambda s: clock.__setitem__(0, clock[0] + s))
        self.assertEqual((ok, waited, looks), (True, 1.0, [0.0, 0.25, 0.5, 0.75, 1.0]))
        ok, waited = batchlib.wait_until(lambda: False, 1, 0.5, lambda: clock[0], lambda s: clock.__setitem__(0, clock[0] + s))
        self.assertFalse(ok)
        steady = batchlib.Steady(0.002, 2)
        self.assertEqual([steady(v) for v in (0.02, 0.0205, 0.03, 0.0301)], [False, True, False, True])


class StepsAndMetrics(unittest.TestCase):
    def burst(self, **changes):
        io = FakeIo()
        turn = batchlib.split_turns(SCRIPT["steps"])[0]
        result = batchlib.run_turn_burst(io, turn, batchlib.CallIds("t"), "/log", {"playing_card": 0, "performing_move": 0})
        for key, value in changes.items():
            setattr(result, key, value)
        return turn, result

    def test_steps_feed_the_existing_animation_windows(self):
        turn, result = self.burst()
        steps = batchlib.burst_steps(turn, result, result.presses[-1]["t_done_ms"] + 5200, 0.733)
        self.assertEqual([s["kind"] for s in steps], ["card", "end_turn"])
        windows = benchlib.animation_windows(steps)
        self.assertEqual(windows[0][0], result.presses[0]["t_sent_ms"])
        self.assertEqual(windows[0][1], max(p["t_done_ms"] for p in result.presses if p["role"] != "end_turn") + steps[0]["settle_ms"])
        self.assertEqual(windows[1][1] - steps[1]["t_done_ms"], 5200)
        self.assertEqual(steps[1]["enemy_hp"], 0.733)
        self.assertEqual(len(benchlib.merge_windows(windows)), 1)           # the end of turn press sits inside the card window's tail

    def test_burst_metrics_count_frames_inside_and_the_worst_one(self):
        turn, result = self.burst()
        start = result.presses[0]["t_sent_ms"]
        frames = [(start + 100, 16.0), (start + 400, 70.0), (start + 900, 33.0), (result.t_cards_done_ms + 100, 20.0), (start - 500, 200.0),
                  (result.t_cards_done_ms + 5000, 90.0)]
        metrics = batchlib.burst_metrics(result, frames, first_use=["STRIKE_IRONCLAD"])
        self.assertEqual((metrics["registered"], metrics["dropped"], metrics["cards_logged"]), (True, 0, 3))
        self.assertEqual((metrics["frames"], metrics["worst_frame_ms"], metrics["frames_over_50ms"]), (4, 70.0, 1))
        self.assertEqual(metrics["gap_ms"], {"nominal": 150, "min": 150, "max": 150})
        self.assertEqual(metrics["first_use"], ["STRIKE_IRONCLAD"])
        self.assertEqual(metrics["drain_ms"], result.t_cards_done_ms - start)

    def test_dropped_cards_show_as_dropped(self):
        turn, result = self.burst(cards_logged=1)
        self.assertEqual(batchlib.burst_metrics(result, [])["dropped"], 2)

    def test_per_card_times_from_a_timestamped_log(self):
        turn, result = self.burst()
        confirms = [p["t_sent_ms"] for p in result.presses if p["role"] == "card"][1::2]
        starts = [confirms[0] + 120, confirms[1] + 700, confirms[2] + 1300]
        metrics = batchlib.burst_metrics(result, [], log_times_ms=starts)
        self.assertEqual(metrics["confirm_to_card_start_ms"], [120, 700, 1300])
        self.assertEqual(metrics["card_spacing_ms"], [starts[1] - starts[0], starts[2] - starts[1]])
        self.assertGreaterEqual(metrics["queue_depth_max"], 1)

    def test_first_use(self):
        self.assertEqual(batchlib.first_use_cards(["STRIKE", "DEFEND"], ["STRIKE", "BASH", "BASH", "DEFEND"]), ["BASH"])


class DirectGestures(unittest.TestCase):
    def test_timeline_and_script(self):
        swipes = [("card", (900, 1000, 1760, 670, 400)), ("card", (1180, 1000, 1760, 670, 400)), ("end_turn", (2040, 890, 2040, 890, 100))]
        gestures = batchlib.turn_gestures(swipes, gap_ms=100, start_lag_ms=150)
        self.assertEqual([g.t_ms for g in gestures], [0, 650, 1300])
        script = batchlib.gestures_script(gestures)
        self.assertEqual(script.count("input swipe"), 3)
        self.assertEqual(script.count(") &"), 3)
        self.assertTrue(script.endswith("\nwait"))
        self.assertIn("input swipe 900 1000 1760 670 400", script)
        out = "S 0 1000000000\nE 0 1400000000\nS 650 1650000000\nE 650 2050000000\nS 1300 2300000000\nE 1300 2400000000\n"
        records = batchlib.parse_gesture_output(out, gestures)
        self.assertEqual([r["t_sent_ms"] for r in records], [1000, 1650, 2300])
        with self.assertRaises(batchlib.BurstError):
            batchlib.parse_gesture_output("S 0 1\n", gestures)


class BenchDriver(unittest.TestCase):
    """run.py's ScreenBench with --driver batched against the fake phone of test_bench_modes."""

    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.out = Path(self.temp.name)
        self.clock = modes.Clock()
        self.run = modes.load_run(self.out, self.clock)
        self.phone = phone = modes.Phone(self.clock)
        clock, run = self.clock, self.run

        class Fake(run.ScreenBench):
            def log(self, text): pass
            def ctl(self, *command, timeout=300, check=False):
                answer = phone.ctl(*command)
                if check and not answer.get("ok"):
                    raise run.Abort(f"droiddeckctl {' '.join(command)} failed")
                return answer
            def sh(self, script, timeout=120): return phone.sh(script)
            def adb(self, *command, timeout=120, binary=False): return b"" if binary else ""
            def adb_push(self, local, remote): phone.inbox[remote] = Path(local).read_bytes()
            def pads(self, buttons, between_ms=0):
                out = []
                for index, _button in enumerate(buttons):
                    clock.now += between_ms / 1000.0 if index else 0
                    out.append((phone.ms(), phone.ms() + 90))
                    clock.now += 0.1
                phone.pads(buttons)
                return out
            def screen(self, label):
                clock.now += 0.3
                return modes.Shot(phone)
            def background(self, name, command): (self.dir / name).write_text("")
            def tap(self, x, y): pass
        self.Fake = Fake

    def tearDown(self):
        self.temp.cleanup()

    def play(self, name, **changes):
        bench = self.Fake(modes.arguments(name, driver="batched", burst_gap_ms=150, press_hold_ms=80, pair_gap_ms=None, end_gap_ms=None, **changes))
        code = bench.run()
        return code, json.loads((self.out / name / "summary.json").read_text())

    def test_a_batched_rep_sends_three_batches_and_records_bursts(self):
        code, summary = self.play("b1", reps=1)
        self.assertEqual(code, 0, summary.get("failure"))
        self.assertEqual(benchlib.validate_summary(summary) + benchlib.validate_screen(summary), [])
        turn_batches = [b for b in self.phone.batches if len(b) > 4]
        self.assertEqual([len(b) for b in turn_batches], [9, 9, 8])
        self.assertEqual([b for b in self.phone.batches if len(b) == 4], [["down", "down", "down", "a"]])
        rep = summary["reps"][0]
        self.assertEqual(rep["driver"]["name"], "batched")
        self.assertEqual(rep["driver"]["wait"], "log")
        self.assertEqual(len(rep["bursts"]), 3)
        self.assertEqual([m["registered"] for m in rep["burst_metrics"]], [True, True, True])
        self.assertEqual(rep["dropped_inputs"], 0)
        self.assertEqual([step["kind"] for step in rep["steps"]], ["card", "end_turn"] * 3)
        self.assertEqual(rep["enemy_hp_checks"], [0.733, 0.6, 0.178])      # the fake shows its last scripted bar; the script checks 0.733 and 0.178
        self.assertEqual(len(rep["cards"]), 9)
        self.assertTrue(summary["identical"]["ok"])
        self.assertEqual(summary["reps"][0]["frames"]["animation"]["n"] > 0, True)

    def test_a_dropped_card_stops_the_run_and_says_so(self):
        self.phone.drop_cards, self.phone.wait_reaches = True, False
        code, summary = self.play("b2", reps=1)
        self.assertEqual(code, 1)
        self.assertIn("0 of 3 cards", summary["failure"])
        self.assertIn("dropped input", summary["failure"])

    def test_the_stepwise_driver_is_unchanged(self):
        bench = self.Fake(modes.arguments("b3", reps=1))
        self.assertEqual(bench.run(), 0)
        self.assertEqual(self.phone.batches, [])
        summary = json.loads((self.out / "b3" / "summary.json").read_text())
        self.assertEqual(summary["reps"][0]["driver"], {"name": "stepwise"})

    def test_less_time_than_the_stepwise_driver_on_the_same_fake(self):
        self.play("b4", reps=1)
        batched = json.loads((self.out / "b4" / "summary.json").read_text())["phases"]["by_name"]["fight"]
        self.phone.game = False
        stepwise_bench = self.Fake(modes.arguments("b5", reps=1))
        stepwise_bench.run()
        stepwise = json.loads((self.out / "b5" / "summary.json").read_text())["phases"]["by_name"]["fight"]
        self.assertLess(batched["fixed_sleep_s"], stepwise["fixed_sleep_s"] / 4)

    def test_arm_words_for_confirm(self):
        arm = benchlib.parse_arm("driver:batched gap:120 hold:60 cap:60")
        self.assertEqual((arm["driver"], arm["gap"], arm["hold"], arm["cap"]), ("batched", 120, 60, 60))
        for bad in ("driver:fast", "gap:1", "gap:99999"):
            with self.assertRaises(ValueError):
                benchlib.parse_arm(bad)


if __name__ == "__main__":
    unittest.main()
