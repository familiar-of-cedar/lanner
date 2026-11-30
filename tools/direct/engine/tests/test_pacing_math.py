#!/usr/bin/env python3
"""Compiles and runs the off-phone pacing tests (docs/direct/pacing-1.md): the arithmetic header the engine includes
(tools/direct/engine/pacing/direct_pacing_math.h) and the simulation of a free-running limiter against a phase-locked one.

    python3 tools/direct/engine/tests/test_pacing_math.py

Needs g++ only. No game files, no network.
"""
import os
import subprocess
import sys
import tempfile
import unittest

HERE = os.path.dirname(os.path.abspath(__file__))
PACING = os.path.join(HERE, "..", "pacing")


class PacingMath(unittest.TestCase):
    def test_header_and_simulation(self):
        with tempfile.TemporaryDirectory() as d:
            exe = os.path.join(d, "pacing_math_test")
            subprocess.run(["g++", "-std=c++17", "-O2", "-Wall", "-Werror", "-I", PACING, "-o", exe,
                            os.path.join(HERE, "pacing_math_test.cpp")], check=True)
            run = subprocess.run([exe], capture_output=True, text=True)
            sys.stdout.write(run.stdout)
            self.assertEqual(run.returncode, 0, run.stdout + run.stderr)
            self.assertIn("pacing math: all checks passed", run.stdout)


if __name__ == "__main__":
    unittest.main()
