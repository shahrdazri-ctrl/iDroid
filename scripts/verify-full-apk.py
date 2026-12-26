#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Check the final, signed full APK. Developer builds may omit components."""

import argparse
import io
from pathlib import PurePosixPath
import plistlib
import struct
import zipfile


LIBS = """ikernel idroidpanel idroidrelay idroidkeygrab fwprep gpuhost reims_vgpu reims_vgpu_compile
idroid_vulkan vulkan_freedreno vulkan_panfrost file_redirect_hook gsl_alloc_hook hook_impl main_hook"""
ASSETS = """LICENSE NOTICES.txt camera/ISP.mediacapture airplay/H264H7.videoencoder
gpu/reims-graphics.bundle/reims-graphics gpu-watch/reims-graphics.bundle/reims-graphics
gpu-mac/reims-graphics.bundle/Contents/MacOS/reims-graphics
audio/iDroidAudio.driver/iDroidAudio audio-mac/iDroidAudio.driver/Contents/MacOS/iDroidAudio
gamepad/GamepadOutput.plugin/GamepadOutput
daemons/idroid-dns daemons/idroid-sensors.dylib daemons/idroid-pkgclient daemons/idroid-location
daemons/idroid-airdrop.dylib daemons/idroid-status-bar.dylib daemons/idroid-camera-zoom.dylib
cellular/idroid-cellular native-clock-phone/idroid-stopwatch.dylib native-clock-watch/idroid-stopwatch.dylib
daemons/idroid-map-snapshot.dylib daemons/idroid-installd daemons-mac/idroid-dns daemons-mac/idroid-mac-input
share/Payload/Install.app/Install share/Payload/Install.app/PlugIns/Folder.appex/Folder
share/Payload/Install.app/PlugIns/Share.appex/Share"""


def check_library(name, data):
    if len(data) < 64 or data[:6] != b'\x7fELF\x02\x01' or struct.unpack_from('<H', data, 18)[0] != 183:
        raise ValueError(f'{name} is not an arm64 ELF')
    start, = struct.unpack_from('<Q', data, 32)
    size, count = struct.unpack_from('<HH', data, 54)
    if size < 56 or start + count * size > len(data):
        raise ValueError(f'{name} has invalid program headers')
    loads = 0
    for i in range(count):
        kind, _, offset, addr, _, length, _, align = struct.unpack_from('<II6Q', data, start + i * size)
        if kind == 1:  # PT_LOAD
            loads += 1
            if offset + length > len(data) or align < 16384 or (addr - offset) % 16384:
                raise ValueError(f'{name} has a truncated or misaligned load segment')
    if not loads:
        raise ValueError(f'{name} has no load segment')


def check_bundles(apk, names):
    # A missing or stale Info.plist leaves the binary present but prevents
    # guest discovery. Mac bundles keep their binary under Contents/MacOS.
    versions = set()
    for part in ASSETS.split():
        if not part.startswith(('gpu', 'audio', 'gamepad/', 'share/')):
            continue
        binary = PurePosixPath('assets', part)
        mac = binary.parent.name == 'MacOS'
        folder = binary.parent.parent if mac else binary.parent
        metadata = str(folder / 'Info.plist')
        if metadata not in names:
            raise ValueError(f'missing {metadata}')
        data = apk.read(metadata)
        try:
            # The XML plists for the IPA installer start with a license comment.
            fmt = plistlib.FMT_BINARY if data.startswith(b'bplist') else plistlib.FMT_XML
            info = plistlib.loads(data, fmt=fmt)
        except Exception as exc:
            raise ValueError(f'cannot read {metadata}') from exc
        if not isinstance(info, dict) or info.get('CFBundleExecutable') != binary.name:
            raise ValueError(f'{metadata} does not name {binary.name}')
        if part.startswith('gpu'):
            resources = folder / 'Resources' if mac else folder
            prefix = str(resources / 'wire-version-')
            markers = [name[len(prefix):] for name in names if name.startswith(prefix)]
            if len(markers) != 1 or not markers[0].isdigit():
                raise ValueError(f'missing or ambiguous graphics wire version in {folder}')
            versions.add(markers[0])
    if len(versions) != 1:
        raise ValueError('guest graphics wire versions disagree')


def check_finder(apk):
    # Android's AssetManager.openFd can read a slice of the APK only if
    # the outer ZIP kept this already-compressed asset uncompressed.
    path = 'assets/AppFinder.ipa'
    entry = apk.getinfo(path)
    if entry.compress_type != zipfile.ZIP_STORED or not 0 < entry.file_size <= 8 << 20:
        raise ValueError('App Finder must be stored intact in the APK')
    with zipfile.ZipFile(io.BytesIO(apk.read(entry))) as ipa:
        root = 'Payload/AppFinder.app/'
        names = ipa.namelist()
        if len(names) != len(set(names)) or any(
                name != 'Payload/' and (not name.startswith(root) or '..' in PurePosixPath(name).parts)
                for name in names):
            raise ValueError('unexpected App Finder archive layout')
        metadata = root + 'Info.plist'
        executable = root + 'AppFinder'
        if (metadata not in names or ipa.getinfo(metadata).file_size > 64 << 10 or
                executable not in names or not ipa.getinfo(executable).file_size):
            raise ValueError('incomplete App Finder bundle')
        info = plistlib.loads(ipa.read(metadata))
        if (not isinstance(info, dict) or info.get('CFBundleExecutable') != 'AppFinder' or
                info.get('CFBundleIdentifier') != 'dev.shahrdazri.s23lab.appfinder'):
            raise ValueError('wrong App Finder bundle')


def verify(path):
    required = {'AndroidManifest.xml', 'classes.dex', 'resources.arsc'}
    required.update('assets/' + part for part in ASSETS.split())
    required.update('lib/arm64-v8a/lib' + lib + '.so' for lib in LIBS.split())
    with zipfile.ZipFile(path) as apk:
        names = apk.namelist()
        if len(names) != len(set(names)):
            raise ValueError('duplicate APK entries')
        missing = required - {entry.filename for entry in apk.infolist() if entry.file_size}
        if missing:
            raise ValueError('missing or empty: ' + ', '.join(sorted(missing)))
        bad = apk.testzip()
        if bad:
            raise ValueError('corrupt entry: ' + bad)
        check_bundles(apk, names)
        if 'assets/AppFinder.ipa' in names:
            check_finder(apk)
        libs = [name for name in names if name.startswith('lib/') and name.endswith('.so')]
        for name in libs:
            check_library(name, apk.read(name))
        print(f'Full APK payload verified, {len(libs)} arm64 libraries with 16 KiB load alignment')


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('apk')
    try:
        verify(parser.parse_args().apk)
    except (ValueError, OSError, zipfile.BadZipFile) as exc:
        parser.error(str(exc))
