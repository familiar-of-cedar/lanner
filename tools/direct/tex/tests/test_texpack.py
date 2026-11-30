#!/usr/bin/env python3
"""Tests for direct_texpack.py (synthetic packs only). Run: python3 -m unittest tools/direct/tex/tests/test_texpack.py
Set CTEX_ASTC to a built droiddeck-ctex-astc to run the conversion tests too."""
import hashlib
import json
import os
import struct
import sys
import tempfile
import unittest

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, os.path.join(HERE, ".."))
sys.path.insert(0, HERE)
import direct_texpack as tp  # noqa: E402
import make_project  # noqa: E402

TOOL = os.environ.get("CTEX_ASTC", "")


class Args:
    def __init__(self, **kw):
        self.threads, self.effort, self.half_above, self.limit, self.tool = 2, "10", 0, 0, TOOL
        self.__dict__.update(kw)


class PackTest(unittest.TestCase):
    def setUp(self):
        self.dir = tempfile.mkdtemp()

    def pack(self, files, name="game.pck"):
        path = os.path.join(self.dir, name)
        tp.write_pack(path, files)
        return path

    def test_key_is_the_one_the_host_computes(self):
        # DirectTexTest.kt holds these bytes and this key.
        path = self.pack([("res://a.ctex", b"GST2abcd"), ("res://project.godot", b"x")])
        self.assertEqual(tp.pack_key(path), "811c11507c2dd4e0")
        self.assertEqual(os.path.getsize(path), 244)

    def test_key_follows_content_not_file_name_or_time(self):
        a = self.pack([("res://a.ctex", b"GST2abcd")], "a.pck")
        b = self.pack([("res://a.ctex", b"GST2abcd")], "b.pck")
        c = self.pack([("res://a.ctex", b"GST2abce")], "c.pck")
        self.assertEqual(tp.pack_key(a), tp.pack_key(b))
        self.assertNotEqual(tp.pack_key(a), tp.pack_key(c))

    def test_written_pack_reads_back(self):
        files = [("res://x/y.txt", b"hello"), ("res://z.bin", bytes(range(200)))]
        path = self.pack(files)
        flags, base, dir_offset = tp.read_header(path)
        entries, _ = tp.read_directory(path, dir_offset)
        self.assertEqual([tp.name_of(e[0]) for e in entries], [n for n, _ in files])
        with open(path, "rb") as f:
            for (raw, offset, size, md5, _), (_, data) in zip(entries, files):
                f.seek(base + offset)
                got = f.read(size)
                self.assertEqual(got, data)
                self.assertEqual(hashlib.md5(got).digest(), md5)

    def test_refuses_what_it_does_not_understand(self):
        path = os.path.join(self.dir, "bad.pck")
        with open(path, "wb") as f:
            f.write(b"GDPC" + struct.pack("<5I", 2, 4, 5, 1, 0) + b"\0" * 80)
        with self.assertRaises(ValueError):
            tp.read_header(path)
        with open(path, "wb") as f:
            f.write(b"GDPC" + struct.pack("<5I", 3, 4, 5, 1, 1) + b"\0" * 80)
        with self.assertRaises(ValueError):
            tp.read_header(path)

    @unittest.skipUnless(TOOL, "CTEX_ASTC not set")
    def test_overlay_holds_only_converted_textures_under_their_own_paths(self):
        files = [("res://project.godot", b"x"),
                 ("res://tex/a.ctex", make_project.ctex(256, 256, make_project.FMT_DXT5, b"\x10\x20\x30")),
                 ("res://tex/b.ctex", make_project.ctex(512, 256, make_project.FMT_BPTC_RGBA, b"\x40\x50\x60")),
                 ("res://tex/not-a-texture.ctex", b"garbage that is not GST2 at all, forty bytes or more....")]
        path = self.pack(files)
        before = open(path, "rb").read()
        out = os.path.join(self.dir, "out")
        tp.build(Args(pack=path, out_dir=out))
        self.assertEqual(open(path, "rb").read(), before, "the game's pack is only read")
        key = tp.pack_key(path)
        overlay = os.path.join(out, "astc-%s.pck" % key)
        self.assertEqual(sorted(os.listdir(out)), ["astc-%s.json" % key, "astc-%s.pck" % key])
        _, base, dir_offset = tp.read_header(overlay)
        entries, _ = tp.read_directory(overlay, dir_offset)
        self.assertEqual(sorted(tp.name_of(e[0]) for e in entries), ["res://tex/a.ctex", "res://tex/b.ctex"])
        with open(overlay, "rb") as f:
            for raw, offset, size, md5, _ in entries:
                f.seek(base + offset)
                data = f.read(size)
                self.assertEqual(data[:4], b"GST2")
                self.assertEqual(struct.unpack_from("<I", data, 48)[0], 35, "Image::FORMAT_ASTC_4x4")
                self.assertEqual(struct.unpack_from("<II", data, 8), struct.unpack_from("<II", dict(files)[tp.name_of(raw)], 8), "logical size kept")
        summary = json.load(open(os.path.join(out, "astc-%s.json" % key)))
        self.assertEqual((summary["textures"], summary["converted"], summary["key"]), (3, 2, key))
        self.assertEqual(sum(summary["kept"].values()) + summary["failed"], 1)
        tp.check(Args(pack=path, overlay=overlay))

    @unittest.skipUnless(TOOL, "CTEX_ASTC not set")
    def test_check_refuses_an_overlay_of_another_pack_or_a_damaged_one(self):
        tex = make_project.ctex(256, 256, make_project.FMT_DXT5, b"\x10\x20\x30")
        path = self.pack([("res://tex/a.ctex", tex)])
        out = os.path.join(self.dir, "out")
        tp.build(Args(pack=path, out_dir=out))
        overlay = os.path.join(out, "astc-%s.pck" % tp.pack_key(path))
        other = self.pack([("res://tex/a.ctex", tex + b"\0")], "other.pck")
        with self.assertRaises(SystemExit):
            tp.check(Args(pack=other, overlay=overlay))
        with open(overlay, "r+b") as f:
            f.seek(200)
            f.write(b"\xff\xff\xff\xff")
        with self.assertRaises(SystemExit):
            tp.check(Args(pack=path, overlay=overlay))

    @unittest.skipUnless(TOOL, "CTEX_ASTC not set")
    def test_a_failed_converter_leaves_nothing_to_mount(self):
        path = self.pack([("res://tex/a.ctex", make_project.ctex(64, 64, make_project.FMT_DXT5, b"\1\2\3"))])
        out = os.path.join(self.dir, "out")
        with self.assertRaises(SystemExit):
            tp.build(Args(pack=path, out_dir=out, tool="/bin/false"))
        self.assertEqual(os.listdir(out), [])


if __name__ == "__main__":
    unittest.main()
