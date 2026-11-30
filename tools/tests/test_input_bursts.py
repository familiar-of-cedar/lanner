from pathlib import Path
import sys
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "bench"))
import input_bursts


def csv(presses, header=True):
    """presses: (t_ms, source, code[, hold_ms]) -> the log's text."""
    rows = []
    for p in presses:
        t, source, code = p[:3]
        hold = p[3] if len(p) > 3 else 40
        rows.append((t, source, code, "down"))
        rows.append((t + hold, source, code, "up"))
    rows.sort()
    return ("t_mono_ns,source,code,edge\n" if header else "") + "".join("%d,%s,%s,%s\n" % (int(t * 1e6), s, c, e) for t, s, c, e in rows)


def turn(start, gap, cards=3):
    """A pad turn: A A (right) per card, then Y."""
    out, t = [], start
    for i in range(cards):
        for code in (["dpad_right"] if i else []) + ["a", "a"]:
            out.append((t, "pad", code)); t += gap
    out.append((t, "pad", "y"))
    return out


class ParseTest(unittest.TestCase):
    def test_the_header_notes_and_broken_lines_are_skipped(self):
        text = csv([(100, "pad", "a")]) + "# 3 rows dropped at the 4194304 byte cap\ngarbage\n5,pad\n7,pad,a,sideways\n"
        self.assertEqual(input_bursts.parse(text), [(100.0, "pad", "a", True), (140.0, "pad", "a", False)])

    def test_a_press_has_its_hold_time(self):
        p = input_bursts.presses(input_bursts.parse(csv([(100, "pad", "a", 55), (300, "flick", "right", 80)])))
        self.assertEqual([(x["code"], x["hold_ms"]) for x in p], [("a", 55.0), ("right", 80.0)])

    def test_a_touch_that_only_pressed_the_on_screen_pad_is_not_a_second_press(self):
        rows = input_bursts.parse(csv([(100, "touch", "c61"), (104, "pad", "a"), (900, "touch", "c33")]))
        self.assertEqual([(x["source"], x["code"]) for x in input_bursts.presses(rows)], [("pad", "a"), ("touch", "c33")])


class BurstTest(unittest.TestCase):
    def test_a_pause_over_the_gap_ends_a_burst(self):
        text = csv(turn(1000, 120) + turn(9000, 200, cards=2))
        r = input_bursts.analyse(text)
        self.assertEqual((r["presses"], r["bursts"], r["bursts_of_two_or_more"]), (15, 2, 2))
        self.assertEqual(r["burst_length"]["max"], 9)
        self.assertEqual((r["gap_in_burst_ms"]["min"], r["gap_in_burst_ms"]["max"]), (120.0, 200.0))
        self.assertEqual(r["pause_between_bursts_ms"]["median"], 9000 - (1000 + 8 * 120))
        self.assertEqual(r["hold_ms"]["median"], 40.0)
        self.assertEqual(r["kinds"]["pad:a"], 10)
        self.assertEqual(list(r["kinds"])[0], "pad:a")

    def test_the_gap_is_a_parameter_and_single_presses_are_not_bursts(self):
        text = csv([(0, "pad", "a"), (300, "pad", "a"), (5000, "pad", "b")])
        self.assertEqual(input_bursts.analyse(text, burst_gap_ms=250)["bursts_of_two_or_more"], 0)
        self.assertEqual(input_bursts.analyse(text, burst_gap_ms=400)["bursts_of_two_or_more"], 1)

    def test_an_empty_log_reports_nothing_and_does_not_fail(self):
        r = input_bursts.analyse("t_mono_ns,source,code,edge\n")
        self.assertEqual((r["presses"], r["bursts"], r["gap_in_burst_ms"]), (0, 0, None))
        self.assertIn("0 presses", input_bursts.report(r))


def engine(cards, moves, timed=True):
    lines = ["%s[INFO] Player 1 playing card %s (no target)" % ("[%.3f] " % (t / 1000) if timed else "", name) for t, name in cards]
    lines += ["%s[INFO] Monster %s performing move BUTT_MOVE" % ("[%.3f] " % (t / 1000) if timed else "", name) for t, name in moves]
    return "\n".join(lines) + "\n"


class JoinTest(unittest.TestCase):
    def test_a_turn_whose_cards_and_enemy_move_are_logged_is_fully_registered(self):
        text = csv(turn(1000, 150))
        log = engine([(1400, "STRIKE"), (1900, "DEFEND"), (2500, "BASH")], [(4000, "NIBBIT")])
        r = input_bursts.analyse(text, log)
        self.assertEqual(r["engine_log"], {"card_lines": 3, "enemy_move_lines": 1})
        self.assertEqual(r["card_bursts_summary"], {"bursts": 1, "all_registered": 1, "with_unexplained_a_presses": 0,
                                                    "a_presses_unexplained": 0, "end_turn_without_enemy_move": 0})
        self.assertEqual(r["card_bursts"][0]["cards_logged"], ["STRIKE", "DEFEND", "BASH"])

    def test_a_presses_no_card_explains_and_an_end_turn_that_did_not_register_are_named(self):
        presses = turn(1000, 150)
        presses[3] = (presses[2][0] + 20, "pad", "a")           # the second card's select came 20 ms after the focus move
        text = csv(presses + turn(20000, 150, cards=1))
        log = engine([(1400, "STRIKE"), (2500, "BASH"), (20400, "STRIKE")], [(24000, "NIBBIT")])
        r = input_bursts.analyse(text, log)
        first, second = r["card_bursts"]
        self.assertEqual((first["a_presses"], first["cards_logged"], first["a_unexplained"], first["enemy_moved"], first["ok"]),
                         (6, ["STRIKE", "BASH"], 2, False, False))
        self.assertEqual(first["suspects"][0], {"t_ms": presses[3][0], "code": "a", "gap_ms": 20.0, "after": "dpad_right"})
        self.assertTrue(second["ok"])
        self.assertEqual(r["card_bursts_summary"]["end_turn_without_enemy_move"], 1)
        text_report = input_bursts.report(r)
        self.assertIn("2 unexplained, End Turn not registered", text_report)
        self.assertIn("a 20 ms after dpad_right", text_report)

    def test_a_cancelled_selection_is_not_an_unregistered_press(self):
        text = csv([(1000, "pad", "a"), (1200, "pad", "b"), (1400, "pad", "a"), (1600, "pad", "a")])
        r = input_bursts.analyse(text, engine([(1800, "STRIKE")], []))
        self.assertEqual((r["card_bursts"][0]["a_unexplained"], r["card_bursts"][0]["ok"]), (0, True))

    def test_a_logcat_capture_with_monotonic_times_joins_as_the_engines_own_log_does(self):
        log = ("        1.400  4321  4400 I godot   : [INFO] Player 1 playing card STRIKE (no target)\n"
               "        1.900  4321  4400 I godot   : [INFO] Player 1 playing card DEFEND (no target)\n"
               "        2.500  4321  4400 I godot   : [INFO] Player 1 playing card BASH (targeting Nibbit (index 1))\n"
               "        4.000  4321  4400 I godot   : [INFO] Monster NIBBIT performing move BUTT_MOVE\n")
        r = input_bursts.analyse(csv(turn(1000, 150)), log)
        self.assertEqual(r["engine_log"], {"card_lines": 3, "enemy_move_lines": 1})
        self.assertEqual(r["card_bursts_summary"]["all_registered"], 1)

    def test_a_log_without_times_cannot_be_joined_and_says_so(self):
        r = input_bursts.analyse(csv(turn(1000, 150)), engine([(1400, "STRIKE")], [(4000, "NIBBIT")], timed=False))
        self.assertNotIn("card_bursts", r)
        self.assertIn("no time prefixes", r["engine_log"]["note"])
        self.assertIn("no time prefixes", input_bursts.report(r))

    def test_the_command_line_writes_the_report_and_the_json(self):
        import contextlib, io, json, tempfile
        with tempfile.TemporaryDirectory() as tmp:
            a, b, out = (str(Path(tmp) / n) for n in ("input.csv", "godot.log", "out.json"))
            Path(a).write_text(csv(turn(1000, 100)))
            Path(b).write_text(engine([(1300, "STRIKE"), (1700, "DEFEND"), (2200, "BASH")], [(3900, "NIBBIT")]))
            printed = io.StringIO()
            with contextlib.redirect_stdout(printed):
                self.assertEqual(input_bursts.main([a, "--engine-log", b, "--json", out]), 0)
            self.assertIn("every press accounted for in 1", printed.getvalue())
            self.assertEqual(json.loads(Path(out).read_text())["presses"], 9)


if __name__ == "__main__":
    unittest.main()
