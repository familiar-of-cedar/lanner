#!/usr/bin/env python3
"""Off-phone test of the engine's frame log (docs/direct/pacing-1.md): compiles tools/direct/engine/pacing/direct_framelog.h,
runs it, reads frames.csv with the container bench's own parser (copied below from tools/bench/benchlib.py on test/lab-4)
and checks the rows, the signal flush and the cost per frame.

    python3 tools/direct/engine/tests/test_framelog.py

Needs g++ only.
"""
import os
import re
import subprocess
import tempfile
import unittest

HERE = os.path.dirname(os.path.abspath(__file__))
PACING = os.path.join(HERE, "..", "pacing")


def parse_frames(text):
    """tools/bench/benchlib.parse_frames, unchanged: frames.csv -> [(wall ms at the end of the frame, frame time ms)]."""
    t0 = None
    frames = []
    for line in text.splitlines():
        if line.startswith("#"):
            found = re.search(r"t0_wall_ms=(\d+)", line)
            if found:
                t0 = int(found.group(1))
            continue
        parts = line.strip().split(",")
        if len(parts) < 2 or not parts[0].isdigit() or t0 is None:
            continue
        try:
            frames.append((t0 + int(parts[0]), int(parts[1]) / 1000.0))
        except ValueError:
            continue
    return frames


class FrameLog(unittest.TestCase):
    def test_rows_signal_flush_and_cost(self):
        with tempfile.TemporaryDirectory() as d:
            exe = os.path.join(d, "framelog_test")
            subprocess.run(["g++", "-std=c++17", "-O2", "-Wall", "-Werror", "-pthread", "-I", PACING, "-o", exe,
                            os.path.join(HERE, "framelog_test.cpp")], check=True)
            out = os.path.join(d, "out")
            os.mkdir(out)
            run = subprocess.run([exe, out], capture_output=True, text=True, timeout=120)
            self.assertEqual(run.returncode, 0, run.stdout + run.stderr)
            stats = dict(line.split() for line in run.stdout.splitlines() if " " in line and line.split()[0].endswith("_ns"))
            print("frame log cost: %s ns per frame (3 clock reads, 4 ring stores), %s ns per present store" % (stats["per_frame_ns"], stats["present_store_ns"]))
            text = open(os.path.join(out, "frames.csv")).read()
            self.assertIn("# Lanner Direct frame log v1", text)
            self.assertRegex(text, r"# t0_wall_ms=\d{13} t0_mono_ns=\d+ target_fps=120")
            frames = parse_frames(text)
            self.assertGreater(len(frames), 4000000 - 10)
            # the known tail: five presents 8 ms apart, then 30 ms later one more
            tail = [round(v) for _, v in frames[-5:]]
            self.assertEqual(tail[:4], [8, 8, 8, 8])
            self.assertEqual(tail[4], 38)
            # a call time column and an end_us column follow the two the bench reads
            row = text.strip().splitlines()[-1].split(",")
            self.assertEqual(len(row), 4)
            self.assertEqual(int(row[2]), 100)  # the present call took 100 us in the known sequence
            it = open(os.path.join(out, "iterations.csv")).read().splitlines()
            self.assertEqual(it[2], "begin_us,work_us,wait_us,frame_us,target_fps")
            self.assertGreater(len(it), 1000)
            self.assertEqual(it[3].count(","), 4)
            # cost: far below a microsecond a frame (an 8.3 ms frame at 120 fps)
            self.assertLess(float(stats["per_frame_ns"]), 1000.0)


if __name__ == "__main__":
    unittest.main()
