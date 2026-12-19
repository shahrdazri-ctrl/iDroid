# SPDX-License-Identifier: GPL-3.0-or-later
"""Compare the CLI and the guest's C validator on identical launch graphs."""
import os
from pathlib import Path
import plistlib
import stat
import struct
import subprocess
import sys
import tempfile
import unittest
import zipfile

ROOT = Path(__file__).resolve().parents[2]
# Mach-O layouts and command numbers from mach-o/loader.h, as in ipa_image.h.
LOAD, RPATH, WEAK, REEXPORT, UPWARD = 12, 0x8000001C, 0x80000018, 0x8000001F, 0x80000023


def image(*commands, kind=6, platform=2, major=16, encrypted=False):
    body = struct.pack("<6I", 0x32, 24, platform, major << 16, 0, 0)
    body += struct.pack("<6I", 0x2c, 24, 0, 0, int(encrypted), 0)
    for cmd, name in commands:
        start = 12 if cmd == RPATH else 24
        data = name.encode() + b"\0"
        data += bytes(-(start + len(data)) % 8)
        body += struct.pack("<3I", cmd, start + len(data), start) + bytes(start - 12) + data
    return struct.pack("<8I", 0xfeedfacf, 0x100000c, 0, kind, 2 + len(commands), len(body), 0, 0) + body


def compile_validator(out):
    subprocess.run([os.environ.get("CC", "cc"), "-std=gnu11", "-Wall", "-Wextra", "-Werror",
                    ROOT / "tests/host/ipabundle.c", "-o", out], check=True)


class Bundle(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        tmp = tempfile.TemporaryDirectory()
        cls.addClassCleanup(tmp.cleanup)
        cls.validator = Path(tmp.name) / "check"
        compile_validator(cls.validator)

    def compare(self, main, libraries, expected, names=()):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            app = root / "Payload/Test.app"
            ipa = root / "test.ipa"
            info = dict(CFBundleExecutable="Runner", CFBundleIdentifier="dev.test")
            with zipfile.ZipFile(ipa, "w", zipfile.ZIP_DEFLATED) as z:
                z.writestr("Payload/Test.app/Info.plist", plistlib.dumps(info))
                for name, data in {"Runner": main, **libraries}.items():
                    path = app / name
                    path.parent.mkdir(exist_ok=True, parents=True)
                    entry = zipfile.ZipInfo(str(path.relative_to(root)))
                    if isinstance(data, str):
                        path.symlink_to(data)
                        entry.create_system = 19
                        entry.external_attr = (stat.S_IFLNK | 0o777) << 16
                    else:
                        path.write_bytes(data)
                    z.writestr(entry, data)
            for command in ([self.validator, app, app / "Runner"],
                            [sys.executable, ROOT / "scripts/ipa-preflight.py", ipa]):
                result = subprocess.run(command, capture_output=True, text=True, timeout=10)
                self.assertEqual(result.returncode, expected, result.stderr)
                for name in names:
                    self.assertIn(name, result.stderr)

    @unittest.skipUnless(os.environ.get("ANDROID_NDK") and sys.platform.startswith("linux"), "Linux NDK")
    def test_linked_chain(self):
        # Build device Mach-Os without an SDK. Function pointers avoid the
        # import stubs that would need to link against libSystem.
        tools = Path(os.environ["ANDROID_NDK"]) / "toolchains/llvm/prebuilt/linux-x86_64/bin"
        with tempfile.TemporaryDirectory() as tmp:
            folder = Path(tmp)

            def link(name, source, *args):
                obj = folder / (name + ".o")
                subprocess.run([tools / "clang", "-target", "arm64-apple-ios16.0", "-c",
                                "-x", "c", "-", "-o", obj], input=source, check=True)
                subprocess.run([tools / "ld64.lld", "-arch", "arm64", "-platform_version",
                                "ios", "16.0", "16.0", obj, *args, "-o", folder / name], check=True)
                return folder / name

            inner = link("Inner", b"int build(void) {return 1;}", "-dylib",
                         "-install_name", "@rpath/Inner")
            outer = link("Outer", b"extern int build(void); int (*f)(void)=build;", inner,
                         "-dylib", "-install_name", "@rpath/Outer")
            runner = link("Runner", b"extern int (*f)(void); int main(void){return f();}",
                          outer, "-rpath", "@executable_path/Frameworks")
            libs = {"Frameworks/Outer": outer.read_bytes()}
            self.compare(runner.read_bytes(), libs, 3, ("Outer", "Inner"))
            libs["Frameworks/Inner"] = inner.read_bytes()
            self.compare(runner.read_bytes(), libs, 0)

    def test_inherited_paths_links_and_cycles(self):
        # The first load precedes the run paths. The second library must
        # inherit the main image's search directories through the first one.
        main = image((LOAD, "@rpath/A.framework/A"), (RPATH, "@loader_path/Extra"),
                     (RPATH, "@executable_path/Frameworks"), kind=2)
        libs = {"Frameworks/A.framework/A": "Versions/Current/A",
                "Frameworks/A.framework/Versions/Current": "One",
                "Frameworks/A.framework/Versions/One/A": image((REEXPORT, "@rpath/B.dylib"))}
        self.compare(main, libs, 3, ("A", "B.dylib"))
        libs["Extra/B.dylib"] = image((UPWARD, "@rpath/A.framework/A"))
        self.compare(main, libs, 0)

    def test_xcode_debug_dylib(self):
        # Recent Xcode builds may put app code beside the executable stub.
        main = image((LOAD, "@rpath/Runner.debug.dylib"), (RPATH, "@executable_path"),
                     (RPATH, "@executable_path/Frameworks"), kind=2)
        self.compare(main, {}, 3, ("Runner.debug.dylib",))
        debug = image((LOAD, "@rpath/Shared.framework/Shared"))
        libs = {"Runner.debug.dylib": debug}
        self.compare(main, libs, 3, ("Runner.debug.dylib", "Shared"))
        libs["Frameworks/Shared.framework/Shared"] = image()
        self.compare(main, libs, 0)

    def test_nested_loader_path(self):
        main = image((LOAD, "@executable_path/Frameworks/Outer"), kind=2)
        libs = {"Frameworks/Outer": image((LOAD, "@loader_path/Inner"))}
        self.compare(main, libs, 3, ("Outer", "Inner"))
        libs["Frameworks/Inner"] = image((LOAD, "/usr/lib/libSystem.B.dylib"))
        self.compare(main, libs, 0)

    def test_bad_required_image(self):
        main = image((LOAD, "@rpath/Kit"), (RPATH, "@executable_path/Frameworks"), kind=2)
        for library, code in [(image(kind=2), 1), (image(platform=7), 4), (image(major=99), 4),
                              (image(encrypted=True), 2), (image()[:-2], 1), (b"", 3)]:
            with self.subTest(code=code):
                self.compare(main, {"Frameworks/Kit": library}, code, ("Runner", "Kit"))

    def test_optional_external_and_unreferenced(self):
        main = image((WEAK, "@executable_path/Frameworks/Optional"),
                     (LOAD, "@rpath/SystemKit.framework/SystemKit"),
                     (RPATH, "@loader_path/Frameworks"), (RPATH, "/System/Library/Frameworks"), kind=2)
        self.compare(main, {"PlugIns/Unused.appex/Unused": b"unused"}, 0)

    def test_child_paths_do_not_leak_to_siblings(self):
        main = image((LOAD, "@rpath/A"), (LOAD, "@rpath/B"), (RPATH, "@loader_path/Frameworks"), kind=2)
        libs = {"Frameworks/A": image((RPATH, "@loader_path/Private"), (LOAD, "@rpath/Leaf")),
                "Frameworks/B": image((LOAD, "@rpath/Leaf")), "Frameworks/Private/Leaf": image()}
        self.compare(main, libs, 3, ("B", "Leaf"))


if __name__ == "__main__":
    unittest.main()
