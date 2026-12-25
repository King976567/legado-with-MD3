import importlib.util
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest


SCRIPT = Path(__file__).with_name('md3-sign-macos.py')
spec = importlib.util.spec_from_file_location('md3_sign_macos', SCRIPT)
signer = importlib.util.module_from_spec(spec)
spec.loader.exec_module(signer)


class SignerTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.fake = self.root / 'signer.sh'
        self.password = self.root / 'private.txt'
        self.password.write_bytes(b'test-value\\example\n')
        self.password.chmod(0o600)
        self.apk = self.root / 'unsigned.apk'
        self.output = self.root / 'signed.apk'

    def test_signs_without_keychain_and_never_relays_terminal_output(self):
        self.fake.write_text(r'''[ -z "${MD3_USE_KEYCHAIN+x}${MD3_RELEASE_KEYSTORE_PASSWORD+x}" ] || exit 2
printf 'MD3 signing code (' >/dev/tty
sleep 0.03
printf 'hidden input): ' >/dev/tty
IFS= read -r code </dev/tty || exit 3
[ "$code" = 'test-value\example' ] || exit 4
printf '%s' "$code" >&2
printf 'mock APK' >"$2"
''')
        cmd = [sys.executable, str(SCRIPT), '--signer', str(self.fake), '--password-file',
               str(self.password), str(self.apk), str(self.output), '100']
        result = subprocess.run(cmd, capture_output=True, check=True, timeout=5,
                                env={**os.environ, 'MD3_USE_KEYCHAIN': '1', 'MD3_RELEASE_KEYSTORE_PASSWORD': 'unused'})
        self.assertEqual(self.output.read_bytes(), b'mock APK')
        self.assertNotIn(b'test-value', result.stdout + result.stderr)
        self.assertNotEqual(subprocess.run(cmd, capture_output=True, timeout=5).returncode, 0)
        self.assertEqual(self.output.read_bytes(), b'mock APK')

    def test_refuses_shared_or_ambiguous_file(self):
        self.password.chmod(0o644)
        with self.assertRaisesRegex(ValueError, 'private regular file'):
            signer.load_password(self.password)
        self.password.chmod(0o600)
        for contents in (b'line1\nline2\n', b'line1\n\n', b'\nline1', b'\t', b'x' * 4097):
            with self.subTest(contents=contents[:12]):
                self.password.write_bytes(contents)
                with self.assertRaisesRegex(ValueError, 'exactly one'):
                    signer.load_password(self.password)
        self.password.write_bytes(b'code\r\n')
        self.assertEqual(signer.load_password(self.password), b'code')
        link = self.root / 'link'
        link.symlink_to(self.password)
        with self.assertRaises(OSError):
            signer.load_password(link)

    def test_preflight_exit_does_not_touch_missing_password_file(self):
        self.fake.write_text('exit 1\n')
        self.password.unlink()
        with self.assertRaisesRegex(ValueError, 'before its expected hidden prompt'):
            signer.sign(self.fake, self.apk, self.output, 100, self.password, timeout=3)
        self.assertFalse(self.output.exists())

    def test_timeout(self):
        self.fake.write_text('sleep 30\n')
        with self.assertRaises(TimeoutError):
            signer.sign(self.fake, self.apk, self.output, 100, self.password, timeout=0.1)
        self.assertFalse(self.output.exists())


if __name__ == '__main__':
    unittest.main()
