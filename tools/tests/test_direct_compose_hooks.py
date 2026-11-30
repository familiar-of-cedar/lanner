from pathlib import Path
import importlib.util
import os
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]
spec = importlib.util.spec_from_file_location("direct_compose", ROOT / "tools/direct/engine/compose.py")
compose = importlib.util.module_from_spec(spec)
spec.loader.exec_module(compose)


class StartupHooksTest(unittest.TestCase):
    """The desktop composer names startup hooks as the phone's host does (DirectCompose.kt, DirectInputFeelTest)."""

    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        root = Path(self.tmp.name)
        self.game, self.kit, self.out = root / "game", root / "kit", root / "out"
        data = self.game / "data_demo_windows_x86_64"
        data.mkdir(parents=True)
        (data / "demo.dll").write_bytes(b"not an assembly")
        self.kit.mkdir()
        (self.kit / "GodotSharp.dll").write_bytes(b"kit")
        # the stand-in game assembly is not a PE file; what is tested here is the hook rule, not the assembly handling
        self.was = compose.NG["is_managed"], compose.portable
        compose.NG["is_managed"] = lambda path: True
        compose.portable = lambda data, machine: (None, None)

    def tearDown(self):
        compose.NG["is_managed"], compose.portable = self.was
        self.tmp.cleanup()

    def hooks(self, **kw):
        compose.compose(str(self.game), str(self.kit), str(self.out), "x64", **kw)
        lines = (self.out / "direct.properties").read_text().splitlines()
        return [l for l in lines if l.startswith("STARTUP_HOOKS=")]

    def test_no_hook_without_our_assemblies_in_the_kit(self):
        self.assertEqual(self.hooks(hooks=[compose.INPUT_FEEL]), [])

    def test_the_input_buffer_follows_the_pre_init_only_when_asked_for(self):
        (self.kit / "Lanner.Direct.PreInit.dll").write_bytes(b"kit")
        (self.kit / "Lanner.Direct.InputFeel.dll").write_bytes(b"kit")
        self.assertEqual(self.hooks(), ["STARTUP_HOOKS=Lanner.Direct.PreInit"])
        self.assertTrue((self.out / "Lanner.Direct.InputFeel.dll").is_file())
        self.assertEqual(self.hooks(hooks=[compose.INPUT_FEEL]), ["STARTUP_HOOKS=Lanner.Direct.PreInit:Lanner.Direct.InputFeel"])
        self.assertEqual(self.hooks(hooks=[compose.INPUT_FEEL, compose.INPUT_FEEL]), ["STARTUP_HOOKS=Lanner.Direct.PreInit:Lanner.Direct.InputFeel"])
        self.assertEqual(self.hooks(properties=["STARTUP_HOOKS="], hooks=[compose.INPUT_FEEL]), ["STARTUP_HOOKS=Lanner.Direct.InputFeel"])

    def test_the_command_line_honours_the_hosts_switch(self):
        (self.kit / "Lanner.Direct.PreInit.dll").write_bytes(b"kit")
        (self.kit / "Lanner.Direct.InputFeel.dll").write_bytes(b"kit")
        args = ["--game-dir", str(self.game), "--kit", str(self.kit), "--out", str(self.out), "--machine", "x64"]
        import contextlib, io
        for value, expected in (("1", "STARTUP_HOOKS=Lanner.Direct.PreInit:Lanner.Direct.InputFeel"), ("0", "STARTUP_HOOKS=Lanner.Direct.PreInit")):
            os.environ["DROIDDECK_DIRECT_INPUT_BUFFER"] = value
            try:
                with contextlib.redirect_stdout(io.StringIO()):
                    compose.main(args)
            finally:
                del os.environ["DROIDDECK_DIRECT_INPUT_BUFFER"]
            self.assertIn(expected, (self.out / "direct.properties").read_text().splitlines())


if __name__ == "__main__":
    unittest.main()
