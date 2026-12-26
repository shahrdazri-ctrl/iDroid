# SPDX-License-Identifier: GPL-3.0-or-later
"""Exercise APK packaging checks with small, generated fixtures."""
import io
from pathlib import Path, PurePosixPath
import xml.etree.ElementTree as ET
import plistlib
import runpy
import struct
import unittest
import zipfile

CHECK = runpy.run_path(str(Path(__file__).resolve().parents[2] / 'scripts/verify-full-apk.py'))


def library():
    data = bytearray(120)
    data[:6] = b'\x7fELF\x02\x01'
    struct.pack_into('<H', data, 18, 183)
    struct.pack_into('<Q', data, 32, 64)
    struct.pack_into('<HH', data, 54, 56, 1)
    struct.pack_into('<II6Q', data, 64, 1, 5, 0, 0, 0, len(data), len(data), 16384)
    return data


class FullApk(unittest.TestCase):
    def setUp(self):
        files = dict.fromkeys(['AndroidManifest.xml', 'classes.dex', 'resources.arsc'], b'x')
        for name in CHECK['LIBS'].split():
            files[f'lib/arm64-v8a/lib{name}.so'] = library()
        for part in CHECK['ASSETS'].split():
            binary = PurePosixPath('assets', part)
            files[str(binary)] = b'x'
            if part.startswith(('gpu', 'audio', 'share/', 'gamepad/')):
                mac = binary.parent.name == 'MacOS'
                folder = binary.parent.parent if mac else binary.parent
                info = {'CFBundleExecutable': binary.name}
                data = plistlib.dumps(info, fmt=plistlib.FMT_BINARY)
                if part.startswith('share/'):
                    xml = plistlib.dumps(info)
                    data = b'<!-- license -->\n' + xml[xml.index(b'<plist'):]
                files[str(folder / 'Info.plist')] = data
                if part.startswith('gpu'):
                    resources = folder / 'Resources' if mac else folder
                    files[str(resources / 'wire-version-3')] = b''
        self.files = files

    def verify(self):
        buf = io.BytesIO()
        with zipfile.ZipFile(buf, 'w') as archive:
            for path, data in self.files.items():
                archive.writestr(path, data)
        CHECK['verify'](buf)

    def test_complete(self):
        self.verify()

    def test_optional_bundled_app_is_the_expected_ipa_slice(self):
        path = 'assets/AppFinder.ipa'
        for identifier, valid in [('dev.shahrdazri.s23lab.appfinder', True), ('example.unrelated', False)]:
            data = io.BytesIO()
            with zipfile.ZipFile(data, 'w') as ipa:
                ipa.writestr('Payload/AppFinder.app/AppFinder', b'fixture')
                ipa.writestr('Payload/AppFinder.app/Info.plist', plistlib.dumps({
                    'CFBundleExecutable': 'AppFinder', 'CFBundleIdentifier': identifier}))
            self.files[path] = data.getvalue()
            if valid:
                self.verify()
            else:
                with self.assertRaisesRegex(ValueError, 'wrong App Finder'):
                    self.verify()
        outer = io.BytesIO()
        with zipfile.ZipFile(outer, 'w', compression=zipfile.ZIP_DEFLATED) as apk:
            apk.writestr(path, data.getvalue())
        with zipfile.ZipFile(outer) as apk, self.assertRaisesRegex(ValueError, 'stored intact'):
            CHECK['check_finder'](apk)

    def test_fork_authorities(self):
        # aapt2 --rename-manifest-package leaves literal provider authorities
        # alone. A shared authority prevents installation alongside upstream.
        root = Path(__file__).resolve().parents[2]
        manifest = ET.parse(root / 'app/AndroidManifest.xml')
        android = '{http://schemas.android.com/apk/res/android}'
        providers = manifest.findall('application/provider')
        self.assertTrue(providers)
        seen = set()
        for provider in providers:
            for name in provider.attrib[android + 'authorities'].split(';'):
                self.assertTrue(name.startswith('dev.shahrdazri.s23lab.'), name)
                self.assertNotIn(name, seen)
                seen.add(name)
        self.assertIn('dev.shahrdazri.s23lab.watchsettings', seen)
        self.assertIn('dev.shahrdazri.s23lab.airdrop', seen)

    def test_missing_camera(self):
        del self.files['assets/camera/ISP.mediacapture']
        with self.assertRaisesRegex(ValueError, 'ISP.mediacapture'):
            self.verify()

    def test_missing_airplay(self):
        del self.files["assets/airplay/H264H7.videoencoder"]
        with self.assertRaisesRegex(ValueError, "H264H7.videoencoder"):
            self.verify()

    def test_alignment(self):
        struct.pack_into('<Q', self.files['lib/arm64-v8a/libikernel.so'], 112, 4096)
        with self.assertRaisesRegex(ValueError, 'misaligned'):
            self.verify()

    def test_stale_extension(self):
        path = 'assets/share/Payload/Install.app/PlugIns/Share.appex/Info.plist'
        self.files[path] = plistlib.dumps({'CFBundleExecutable': 'Absent'})
        with self.assertRaisesRegex(ValueError, 'does not name Share'):
            self.verify()

    def test_wire_mismatch(self):
        prefix = 'assets/gpu-watch/reims-graphics.bundle/wire-version-'
        self.files[prefix + '4'] = self.files.pop(prefix + '3')
        with self.assertRaisesRegex(ValueError, 'wire versions disagree'):
            self.verify()
