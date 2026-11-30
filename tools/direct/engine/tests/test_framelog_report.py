#!/usr/bin/env python3
"""framelog_report.py on synthetic frames.csv files in the shape the engine writes."""
import json
import os
import subprocess
import sys
import tempfile
import unittest

REPORT = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "framelog_report.py")
T0 = 1796048000000


def write(folder, intervals_us, call_us=100):
    lines = ["# Lanner Direct frame log v1", "# t0_wall_ms=%d t0_mono_ns=1 target_fps=60" % T0, "# columns: end_ms,frame_us,call_us,end_us"]
    t = 0
    for v in intervals_us:
        t += v
        lines.append("%d,%d,%d,%d" % (t // 1000, v, call_us, t))
    with open(os.path.join(folder, "frames.csv"), "w") as f:
        f.write("\n".join(lines) + "\n")
    with open(os.path.join(folder, "iterations.csv"), "w") as f:
        f.write("# x\n# y\nbegin_us,work_us,wait_us,frame_us,target_fps\n0,4000,12600,16600,60\n16600,4100,12500,16600,60\n")


def run(folder, *args):
    out = subprocess.run([sys.executable, REPORT, folder, "--json", *args], capture_output=True, text=True, check=True).stdout
    return json.loads(out)


class Report(unittest.TestCase):
    def test_even_sixty_on_a_120_hz_panel(self):
        with tempfile.TemporaryDirectory() as d:
            write(d, [16667] * 600)
            r = run(d, "--hz", "120")["frames"]
            self.assertEqual(r["ticks_pct"]["2"], 100.0)
            self.assertEqual(r["judder_pct"], 0.0)
            self.assertAlmostEqual(r["p99"], 16.67, 1)
            self.assertEqual(r["over50_per_min"], 0.0)
            self.assertEqual(r["present_call_ms"]["p50"], 0.1)

    def test_the_labs_uneven_sixty_shows_as_ones_and_threes_and_judder(self):
        with tempfile.TemporaryDirectory() as d:
            pattern = [16667, 16667, 8333, 25000, 16667, 16667, 16667, 25000, 8333]
            write(d, pattern * 100)
            r = run(d, "--hz", "120")["frames"]
            self.assertGreater(r["ticks_pct"]["1"], 10)
            self.assertGreater(r["ticks_pct"]["3"], 10)
            self.assertGreater(r["judder_pct"], 30)
            self.assertAlmostEqual(r["p99"], 25.0, 1)

    def test_windows_pick_frames_by_wall_clock_and_count_slow_frames_per_minute(self):
        with tempfile.TemporaryDirectory() as d:
            write(d, [16667] * 300 + [60000] * 5 + [16667] * 300)
            whole = run(d, "--hz", "120")["frames"]
            self.assertEqual(whole["n"], 605)
            # a window over the middle only: 5 s .. 6 s after t0 holds the five 60 ms frames
            start, end = T0 + 4900, T0 + 5300
            w = run(d, "--hz", "120", "--window", str(start), str(end))["frames"]
            self.assertGreater(w["over50_per_min"], 0)
            self.assertLess(w["n"], whole["n"])
            self.assertEqual(w["span_s"], 0.4)

    def test_iterations_are_summarised(self):
        with tempfile.TemporaryDirectory() as d:
            write(d, [16667] * 50)
            it = run(d)["iterations"]
            self.assertEqual(it["target_fps"], 60)
            self.assertEqual(it["n"], 2)


if __name__ == "__main__":
    unittest.main()
