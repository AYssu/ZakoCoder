#!/usr/bin/env python3
"""Offline failure/preservation proof using a tiny complete-package fixture, not the real CLI."""
import fcntl
import hashlib
import io
import os
from pathlib import Path
import subprocess
import tarfile
import tempfile
import unittest

INSTALLER = Path(__file__).resolve().parents[1] / 'app/src/main/assets/codex/install.sh'
DIGESTS = (
    'faf17b8071927f33346a805dc8cb45de4e08c0d75cf0e5e68cecddca28b8861e',
    '63e3b00065ed7f62166d0522e17f663cb866a31d80d03e63365482ed34a1d991',
)


class CodexInstallerTest(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory(prefix='zako-codex-test-')
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name)
        self.home = self.root / 'home'
        self.home.mkdir()
        self.bin = self.root / 'bin'
        self.bin.mkdir()
        self.payload = self.root / 'package.tar.gz'
        self.write_package()
        self.env = {**os.environ, 'HOME': str(self.home), 'PATH': str(self.bin) + os.pathsep + os.defpath,
                    'CODEX_TEST_ROOT': str(self.root), 'CODEX_TEST_ARCH': 'aarch64'}
        self.executable('uname', '#!/bin/sh\nprintf "%s\\n" "$CODEX_TEST_ARCH"\n')
        self.executable('df', '#!/bin/sh\necho "fixture 99999999 1 ${CODEX_TEST_FREE:-99999998} 1% /"\n')
        self.executable('curl', '''#!/usr/bin/python3
import os, pathlib, sys
root = pathlib.Path(os.environ['CODEX_TEST_ROOT'])
args = sys.argv[1:]
destination = pathlib.Path(args[args.index('-o') + 1])
data = (root/'package.tar.gz').read_bytes()
with (root/'downloads').open('a') as log:
    log.write(str(destination.stat().st_size if destination.exists() else 0) + '\\n')
if os.environ.get('CODEX_TEST_INTERRUPT'):
    destination.write_bytes(data[:len(data)//2])
    sys.exit(28)
if os.environ.get('CODEX_TEST_CORRUPT'):
    data = bytes([data[0] ^ 1]) + data[1:]
destination.write_bytes(data)
''')

    def executable(self, name, source):
        path = self.bin / name
        path.write_text(source)
        path.chmod(0o755)

    def write_package(self, missing=None, broken=False):
        files = {
            'bin/codex': b'#!/bin/sh\n' + (b'exit 7\n' if broken else b'echo "codex-cli 0.172.0"\n'),
            'bin/codex-code-mode-host': b'#!/bin/sh\nexit 0\n',
            'bin/codex-exec-server': b'#!/bin/sh\nexit 0\n',
            'codex-path/rg': b'#!/bin/sh\nexit 0\n',
            'codex-resources/bwrap': b'#!/bin/sh\nexit 0\n',
            'codex-package.json': b'{"version":"0.172.0"}',
            'codex-resources/voice/NOTICE.md': b'upstream notices retained',
        }
        with tarfile.open(self.payload, 'w:gz') as archive:
            for name, contents in files.items():
                if name == missing:
                    continue
                info = tarfile.TarInfo(name)
                info.mode = 0o755 if name not in ('codex-package.json', 'codex-resources/voice/NOTICE.md') else 0o644
                info.size = len(contents)
                archive.addfile(info, io.BytesIO(contents))

    def source(self):
        source = INSTALLER.read_text()
        data = self.payload.read_bytes()
        for digest in DIGESTS:
            source = source.replace(digest, hashlib.sha256(data).hexdigest())
        source = source.replace('size=201917755', f'size={len(data)}').replace('size=200434347', f'size={len(data)}')
        return source

    def install(self, success=True):
        result = subprocess.run(['/bin/bash', '-c', self.source()], env=self.env, cwd=self.root,
                                capture_output=True, text=True, timeout=10)
        self.assertEqual(success, result.returncode == 0, result.stdout + result.stderr)
        return result

    @property
    def base(self):
        return self.home / '.codex/packages/standalone'

    @property
    def release(self):
        arch = self.env['CODEX_TEST_ARCH']
        return self.base / f'releases/0.172.0-{arch}-unknown-linux-musl'

    def test_complete_layout_is_idempotent_on_both_architectures(self):
        for arch in ('aarch64', 'x86_64'):
            self.env['CODEX_TEST_ARCH'] = arch
            self.install()
            self.assertEqual(self.release, (self.base/'current').resolve())
            self.assertEqual(self.release/'bin/codex', (self.home/'.local/bin/codex').resolve())
            self.assertTrue((self.home/'.local/bin/codex-code-mode-host').is_file())
            self.assertEqual('upstream notices retained', (self.release/'codex-resources/voice/NOTICE.md').read_text())
            count = (self.root/'downloads').read_text()
            self.install()
            self.assertEqual(count, (self.root/'downloads').read_text())

    def test_corrupt_download_never_replaces_previous_install(self):
        previous = self.root/'previous'
        previous.mkdir()
        self.base.mkdir(parents=True)
        (self.base/'current').symlink_to(previous)
        self.env['CODEX_TEST_CORRUPT'] = 'yes'
        self.assertIn('SHA-256 mismatch', self.install(False).stderr)
        self.assertEqual(previous, (self.base/'current').resolve())
        self.assertFalse(self.release.exists())
        self.assertFalse(list(self.home.rglob('*.partial')))

    def test_interrupted_download_is_retained_and_resumed(self):
        self.env['CODEX_TEST_INTERRUPT'] = 'yes'
        self.install(False)
        partial = next(self.home.rglob('*.partial'))
        self.assertGreater(partial.stat().st_size, 0)
        del self.env['CODEX_TEST_INTERRUPT']
        self.install()
        offsets = (self.root/'downloads').read_text().splitlines()
        self.assertNotEqual('0', offsets[-1])
        self.assertFalse(partial.exists())

    def test_missing_companion_and_unrunnable_binary_are_not_installed(self):
        for missing, broken in (('bin/codex-exec-server', False), (None, True)):
            self.write_package(missing, broken)
            self.install(False)
            self.assertFalse(self.release.exists())
            self.assertFalse((self.base/'current').exists())
            self.assertFalse(list((self.base/'releases').glob('.zakocoder-install.*')))

    def test_existing_launcher_and_configuration_are_preserved(self):
        directory = self.home/'.local/bin'
        directory.mkdir(parents=True)
        launcher = directory/'codex'
        launcher.write_text('previous standalone binary')
        config = self.home/'.codex/config.toml'
        config.parent.mkdir()
        config.write_text('# existing user configuration, deliberately no credentials\n')
        self.install()
        self.assertEqual('previous standalone binary', next(directory.glob('codex.before-zakocoder.*')).read_text())
        self.assertEqual('# existing user configuration, deliberately no credentials\n', config.read_text())

    def test_unknown_incomplete_release_is_never_deleted(self):
        self.release.mkdir(parents=True)
        sentinel = self.release/'user-data'
        sentinel.write_text('preserve')
        self.install(False)
        self.assertEqual('preserve', sentinel.read_text())
        self.assertFalse((self.root/'downloads').exists())

    def test_symlink_and_launcher_directory_are_preserved(self):
        outside = self.root/'outside'
        outside.mkdir()
        (self.home/'.codex').symlink_to(outside)
        self.install(False)
        self.assertEqual([], list(outside.iterdir()))
        (self.home/'.codex').unlink()
        launcher = self.home/'.local/bin/codex'
        launcher.mkdir(parents=True)
        (launcher/'keep').touch()
        self.install(False)
        self.assertTrue((launcher/'keep').exists())

    def test_unsupported_architecture_and_low_storage_fail_before_download(self):
        self.env['CODEX_TEST_ARCH'] = 'armv7l'
        self.install(False)
        self.assertFalse(self.base.exists())
        self.env['CODEX_TEST_ARCH'] = 'aarch64'
        self.env['CODEX_TEST_FREE'] = '1000'
        self.install(False)
        self.assertFalse((self.root/'downloads').exists())

    def test_concurrent_installer_does_not_touch_release(self):
        self.base.mkdir(parents=True)
        with (self.base/'.zakocoder-install.lock').open('w') as lock:
            fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
            self.install(False)
        self.assertFalse(self.release.exists())
        self.assertFalse((self.root/'downloads').exists())


if __name__ == '__main__':
    unittest.main()
