import os
import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
TESTKEY = 'a40da80a59d170caa950cf15c18c454d47a39b26989d8b640ecd745ba71bf5dc'
RELEASE = 'b' * 64
OTHER = 'c' * 64


class CheckReleaseSignerTest(unittest.TestCase):
    def run_check(self, signers, pin=None, allow=False):
        with tempfile.TemporaryDirectory() as tmp:
            tmp = Path(tmp)
            (tmp / 'tools/release').mkdir(parents=True)
            (tmp / 'keystore').mkdir()
            shutil.copy(ROOT / 'tools/release/check-release-signer.sh', tmp / 'tools/release/check-release-signer.sh')
            if pin:
                (tmp / 'keystore/lanner-release-signer.sha256').write_text(pin + '\n')
            tools = tmp / 'bt'
            tools.mkdir()
            lines = ''.join(f'echo "Signer #{i + 1} certificate SHA-256 digest: {s}"\n' for i, s in enumerate(signers))
            (tools / 'apksigner').write_text('#!/bin/sh\n' + lines)
            (tools / 'apksigner').chmod(0o755)
            apk = tmp / 'a.apk'
            apk.write_bytes(b'x')
            env = dict(os.environ, BUILD_TOOLS=str(tools))
            env.pop('LANNER_ALLOW_TESTKEY_RELEASE', None)
            if allow:
                env['LANNER_ALLOW_TESTKEY_RELEASE'] = '1'
            return subprocess.run(['bash', str(tmp / 'tools/release/check-release-signer.sh'), str(apk)],
                                  capture_output=True, text=True, env=env).returncode

    def test_a_test_key_build_is_refused(self):
        self.assertNotEqual(0, self.run_check([TESTKEY]))
        self.assertNotEqual(0, self.run_check([TESTKEY], pin=RELEASE))
        self.assertNotEqual(0, self.run_check([TESTKEY, RELEASE], pin=RELEASE))

    def test_the_owners_explicit_override_works_only_while_no_key_is_pinned(self):
        self.assertEqual(0, self.run_check([TESTKEY], allow=True))
        self.assertNotEqual(0, self.run_check([TESTKEY], pin=RELEASE, allow=True))

    def test_with_a_pinned_key_only_that_key_passes(self):
        self.assertEqual(0, self.run_check([RELEASE], pin=RELEASE))
        self.assertNotEqual(0, self.run_check([OTHER], pin=RELEASE))

    def test_without_a_pin_any_other_key_passes(self):
        self.assertEqual(0, self.run_check([OTHER]))

    def test_a_bad_pin_file_fails(self):
        self.assertNotEqual(0, self.run_check([OTHER], pin='nothex'))


if __name__ == '__main__':
    unittest.main()
