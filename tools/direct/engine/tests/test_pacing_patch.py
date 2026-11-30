#!/usr/bin/env python3
"""The pacing patches apply to Godot 4.5.1 exactly once each, in any order with direct_pacing_env.py, and leave the hooks where the
design (docs/direct/pacing-1.md) needs them. Works on copies of the six source files the patches touch.

    python3 tools/direct/engine/tests/test_pacing_patch.py            # fetches the files at the pinned commit
    GODOT_SRC=/path/to/godot-4.5.1 python3 ...                        # or reads a pristine checkout (never written)

Needs python3 and, without GODOT_SRC, network access to raw.githubusercontent.com.
"""
import itertools
import os
import shutil
import subprocess
import sys
import tempfile
import unittest
import urllib.request

HERE = os.path.dirname(os.path.abspath(__file__))
PATCHES = os.path.join(HERE, "..", "patches")
GODOT_COMMIT = "f62fdbde15035c5576dad93e586201f4d41ef0cb"
FILES = ["core/config/engine.cpp", "core/os/os.cpp", "main/main.cpp", "drivers/vulkan/rendering_device_driver_vulkan.cpp",
         "servers/rendering/rendering_device.cpp"]
ENV, TARGET, LOG = "direct_pacing_env.py", "direct_pacing_target.py", "direct_framelog.py"


def pristine(rel):
    root = os.environ.get("GODOT_SRC")
    if root:
        with open(os.path.join(root, rel), "rb") as f:
            return f.read()
    url = "https://raw.githubusercontent.com/godotengine/godot/%s/%s" % (GODOT_COMMIT, rel)
    with urllib.request.urlopen(url, timeout=60) as r:
        return r.read()


class PacingPatches(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.cache = {rel: pristine(rel) for rel in FILES}

    def tree(self):
        d = tempfile.mkdtemp()
        self.addCleanup(shutil.rmtree, d, True)
        for rel, data in self.cache.items():
            p = os.path.join(d, rel)
            os.makedirs(os.path.dirname(p), exist_ok=True)
            with open(p, "wb") as f:
                f.write(data)
        return d

    def apply(self, tree, name):
        run = subprocess.run([sys.executable, os.path.join(PATCHES, name), tree], capture_output=True, text=True)
        self.assertEqual(run.returncode, 0, "%s: %s%s" % (name, run.stdout, run.stderr))

    def read(self, tree, rel):
        with open(os.path.join(tree, rel), encoding="utf-8") as f:
            return f.read()

    def check_hooks(self, tree):
        engine = self.read(tree, "core/config/engine.cpp")
        self.assertIn("DirectPacing::note_game_fps(_max_fps);", engine)
        self.assertIn("return DirectPacing::resolve(_max_fps);", engine)
        self.assertIn("rd->_set_max_fps(get_max_fps());", engine)
        os_cpp = self.read(tree, "core/os/os.cpp")
        self.assertIn("if (DirectPacing::frame_delay(target_ticks, dynamic_delay, max_fps)) {", os_cpp)
        self.assertLess(os_cpp.index("DirectPacing::frame_delay("), os_cpp.index("target_ticks += dynamic_delay;"))
        self.assertIn("direct_fl::work_end();", os_cpp)
        main = self.read(tree, "main/main.cpp")
        self.assertIn("DirectPacing::iteration_begin();", main)
        self.assertIn("direct_fl::iteration_begin();", main)
        vk = self.read(tree, "drivers/vulkan/rendering_device_driver_vulkan.cpp")
        self.assertIn("DirectPacing::swappy_interval_create(", vk)
        self.assertIn("DirectPacing::swappy_interval_set(", vk)
        self.assertIn("direct_fl::present_before()", vk)
        self.assertIn("direct_fl::present_after(direct_present_t0);", vk)
        # the present is timed around the call itself, both timestamps inside the submit mutex's neighbourhood
        self.assertLess(vk.index("direct_present_t0 = "), vk.index("SwappyVk_queuePresent"))
        self.assertLess(vk.index("SwappyVk_queuePresent"), vk.index("direct_fl::present_after"))

    def test_every_allowed_order_applies_and_gives_the_same_hooks(self):
        results = []
        # direct_pacing_target.py rewrites a line direct_pacing_env.py anchors on, so it runs after it; the names sort that way
        # (apply_patches.sh applies a folder's *.py in order). direct_framelog.py is independent of both.
        for order in itertools.permutations([ENV, TARGET, LOG]):
            if order.index(ENV) > order.index(TARGET):
                continue
            tree = self.tree()
            for name in order:
                self.apply(tree, name)
            self.check_hooks(tree)
            for f in ("direct_pacing.h", "direct_pacing.cpp", "direct_pacing_math.h", "direct_framelog.h", "direct_framelog_hook.h"):
                self.assertTrue(os.path.getsize(os.path.join(tree, "core/config", f)) > 500, f)
            results.append(order)
        self.assertEqual(len(results), 3)

    def test_the_folder_order_is_the_allowed_one(self):
        names = sorted(n for n in os.listdir(PATCHES) if n.endswith(".py"))
        self.assertLess(names.index(ENV), names.index(TARGET))

    def test_each_patch_alone_applies_and_a_second_run_is_refused(self):
        for name in (TARGET, LOG):
            tree = self.tree()
            self.apply(tree, name)
            again = subprocess.run([sys.executable, os.path.join(PATCHES, name), tree], capture_output=True, text=True)
            self.assertNotEqual(again.returncode, 0)
            self.assertIn("already applied", again.stdout + again.stderr)

    def test_a_tree_that_drifted_is_refused(self):
        tree = self.tree()
        p = os.path.join(tree, "core/os/os.cpp")
        with open(p, encoding="utf-8") as f:
            text = f.read()
        with open(p, "w", encoding="utf-8") as f:
            f.write(text.replace("if (dynamic_delay > 0) {", "if (dynamic_delay > 1) {"))
        run = subprocess.run([sys.executable, os.path.join(PATCHES, TARGET), tree], capture_output=True, text=True)
        self.assertNotEqual(run.returncode, 0)
        self.assertIn("expected the dynamic delay exactly once, found 0", run.stdout + run.stderr)


if __name__ == "__main__":
    unittest.main()
