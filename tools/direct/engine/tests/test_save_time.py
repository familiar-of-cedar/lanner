#!/usr/bin/env python3
"""Regression test for the save-file time Direct's game sees (issue #14, docs/direct/save-time-1.md).

Takes Godot 4.5.1's `FileAccessUnix::_get_modified_time` out of drivers/unix/file_access_unix.cpp, compiles it for the
host with ANDROID_ENABLED defined (the build flag that selects the ctime workaround) behind a few-line stand-in for
Godot's String, and runs it on real files: once from the pristine source (the stock Android engine) and once from the
source with tools/direct/engine/patches/android_direct_mtime.py applied (Direct). Files get an old modification
time and a fresh inode change time (utime, then chmod; how a restore, a copy that keeps times, or a chmod leaves a
save file), and the test then plays the game's cloud-to-local rule ("copy when the two times differ") over them.

    python3 tools/direct/engine/tests/test_save_time.py            # fetches the one source file at the pinned commit
    GODOT_SRC=/path/to/godot-4.5.1 python3 ...                    # or uses a checkout (read only)

Needs g++ and, without GODOT_SRC, network access to raw.githubusercontent.com. No game files.
"""
import os
import shutil
import subprocess
import sys
import tempfile
import textwrap
import time
import unittest
import urllib.request

HERE = os.path.dirname(os.path.abspath(__file__))
PATCH = os.path.join(HERE, "..", "patches", "android_direct_mtime.py")
GODOT_COMMIT = "f62fdbde15035c5576dad93e586201f4d41ef0cb"  # 4.5.1-stable, as tools/direct/engine/build.sh pins
REL = "drivers/unix/file_access_unix.cpp"
CLOUD_TIME = 1794678383  # 2026-11-14 17:46:23 UTC, the first history file's time in lab 6

STUB = textwrap.dedent("""\
    #include <sys/stat.h>
    #include <cstdint>
    #include <cstdio>
    #include <cstdlib>
    #include <string>
    struct CharString { std::string s; const char *get_data() const { return s.c_str(); } };
    struct String { std::string s; String(const char *c) : s(c) {} String(const std::string &c) : s(c) {}
                    CharString utf8() const { return CharString{s}; } };
    struct FileAccessUnix {
        static String fix_path(const String &p) { return p; }
        uint64_t _get_modified_time(const String &p_file);
    };
    """)
MAIN = textwrap.dedent("""\
    int main(int argc, char **argv) {
        FileAccessUnix f;
        for (int i = 1; i < argc; i++) printf("%llu\\n", (unsigned long long)f._get_modified_time(String(argv[i])));
        return 0;
    }
    """)


def source_text():
    root = os.environ.get("GODOT_SRC")
    if root:
        with open(os.path.join(root, REL), encoding="utf-8") as f:
            return f.read()
    url = "https://raw.githubusercontent.com/godotengine/godot/%s/%s" % (GODOT_COMMIT, REL)
    with urllib.request.urlopen(url, timeout=60) as r:
        return r.read().decode("utf-8")


def function_text(src):
    start = src.index("uint64_t FileAccessUnix::_get_modified_time(const String &p_file) {")
    end = src.index("\n}\n", start) + 3
    return src[start:end]


class SaveTime(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        if not shutil.which("g++"):
            raise unittest.SkipTest("no g++")
        cls.work = tempfile.mkdtemp(prefix="save-time-test-")
        stock_src = source_text()
        tree = os.path.join(cls.work, "godot")
        os.makedirs(os.path.dirname(os.path.join(tree, REL)))
        with open(os.path.join(tree, REL), "w", encoding="utf-8") as f:
            f.write(stock_src)
        cls.patch_out = subprocess.run([sys.executable, PATCH, tree], capture_output=True, text=True)
        with open(os.path.join(tree, REL), encoding="utf-8") as f:
            patched_src = f.read()
        cls.stock_fn, cls.patched_fn = function_text(stock_src), function_text(patched_src)
        cls.stock, cls.patched = (cls.build(name, fn) for name, fn in (("stock", cls.stock_fn), ("patched", cls.patched_fn)))
        cls.tree = tree

    @classmethod
    def build(cls, name, fn):
        cpp = os.path.join(cls.work, name + ".cpp")
        with open(cpp, "w", encoding="utf-8") as f:
            f.write(STUB + fn + MAIN)
        exe = os.path.join(cls.work, name)
        r = subprocess.run(["g++", "-std=c++17", "-DANDROID_ENABLED", "-o", exe, cpp], capture_output=True, text=True)
        assert r.returncode == 0, r.stderr
        return exe

    @classmethod
    def tearDownClass(cls):
        shutil.rmtree(cls.work, ignore_errors=True)

    @staticmethod
    def times(exe, *paths, env=None):
        e = dict(os.environ)
        e.pop("DROIDDECK_DIRECT_CTIME_FLOOR", None)
        e.update(env or {})
        out = subprocess.run([exe, *paths], capture_output=True, text=True, env=e, check=True).stdout.split()
        return [int(x) for x in out]

    def save_file(self, name, mtime=CLOUD_TIME):
        """A save file as lab 6 found them: old modification time, inode change time = now."""
        d = tempfile.mkdtemp(dir=self.work)
        p = os.path.join(d, name)
        with open(p, "wb") as f:
            f.write(b"{}")
        os.utime(p, (mtime, mtime))
        os.chmod(p, 0o600)  # changes ctime only
        st = os.stat(p)
        self.assertEqual(int(st.st_mtime), mtime)
        self.assertGreater(int(st.st_ctime), mtime + 86400, "ctime must be fresh for the test to mean anything")
        return p

    def test_patch_applied_once(self):
        self.assertEqual(self.patch_out.returncode, 0, self.patch_out.stderr)
        self.assertIn("DROIDDECK_DIRECT_CTIME_FLOOR", self.patched_fn)
        self.assertNotIn("DROIDDECK_DIRECT_CTIME_FLOOR", self.stock_fn)
        again = subprocess.run([sys.executable, PATCH, self.tree], capture_output=True, text=True)
        self.assertNotEqual(again.returncode, 0)
        self.assertIn("already applied", again.stderr)

    def test_stock_returns_the_change_time(self):
        """The bug: the engine as shipped answers with the inode change time, not the modification time."""
        p = self.save_file("1794677745.run")
        (got,) = self.times(self.stock, p)
        self.assertEqual(got, int(os.stat(p).st_ctime))
        self.assertNotEqual(got, CLOUD_TIME)

    def test_patched_returns_the_modification_time(self):
        p = self.save_file("1794677745.run")
        (got,) = self.times(self.patched, p)
        self.assertEqual(got, CLOUD_TIME)

    def test_patched_switch_restores_stock_behaviour(self):
        p = self.save_file("profile.save")
        (got,) = self.times(self.patched, p, env={"DROIDDECK_DIRECT_CTIME_FLOOR": "1"})
        self.assertEqual(got, int(os.stat(p).st_ctime))
        (off,) = self.times(self.patched, p, env={"DROIDDECK_DIRECT_CTIME_FLOOR": "0"})
        self.assertEqual(off, CLOUD_TIME)

    def test_symlink_reads_the_target_in_both(self):
        """A link made now does not change what is read (stat follows it); only the target's own times count."""
        p = self.save_file("progress.save")
        link = p + ".link"
        os.symlink(p, link)
        self.assertEqual(self.times(self.patched, link), [CLOUD_TIME])
        self.assertEqual(self.times(self.stock, link), [int(os.stat(p).st_ctime)])

    def test_copy_without_preserving_times_is_a_real_difference(self):
        """A fresh copy has a fresh modification time: that is a real change the game should see, patched or not."""
        p = self.save_file("settings.save")
        c = p + ".copy"
        shutil.copyfile(p, c)
        (got,) = self.times(self.patched, c)
        self.assertGreater(got, CLOUD_TIME + 86400)

    def test_games_own_timestamp_fixup_converges_only_when_patched(self):
        """After a cloud copy the game sets the local mtime to the cloud time (File.SetLastWriteTimeUtc, which bumps ctime)."""
        p = self.save_file("prefs.save", mtime=CLOUD_TIME + 5000)
        with open(p, "wb") as f:  # the game writes the cloud bytes ...
            f.write(b"cloud")
        os.utime(p, (CLOUD_TIME, CLOUD_TIME))  # ... then sets the cloud's time
        self.assertEqual(self.times(self.patched, p), [CLOUD_TIME])
        self.assertEqual(self.times(self.stock, p), [int(os.stat(p).st_ctime)])
        self.assertNotEqual(self.times(self.stock, p)[0], CLOUD_TIME)

    def test_sync_rule_over_a_history_folder(self):
        """The game copies cloud over local when the times differ: 100 untouched files, stock copies all, patched none."""
        cloud = {}
        files = []
        for i in range(100):
            t = CLOUD_TIME + i * 977
            p = self.save_file("%d.run" % (1794677745 + i), mtime=t)
            cloud[p] = t
            files.append(p)
        stock = self.times(self.stock, *files)
        patched = self.times(self.patched, *files)
        copies = lambda local: sum(1 for p, l in zip(files, local) if l != cloud[p])
        self.assertEqual(copies(stock), 100)
        self.assertEqual(copies(patched), 0)

    def test_missing_file_is_zero(self):
        self.assertEqual(self.times(self.patched, os.path.join(self.work, "nope")), [0])
        self.assertEqual(self.times(self.stock, os.path.join(self.work, "nope")), [0])


if __name__ == "__main__":
    unittest.main(verbosity=2)
