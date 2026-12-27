# SPDX-License-Identifier: GPL-3.0-or-later
import os
from pathlib import Path
import runpy
import tempfile
import unittest
from zipfile import ZipFile


build = runpy.run_path(str(Path(__file__).resolve().parents[2] / "guest/appfinder/build.py"))


class AppFinderPackageTest(unittest.TestCase):
    def test_same_files_from_separate_workers_produce_identical_ipas(self):
        with tempfile.TemporaryDirectory() as temp:
            base = Path(temp)
            files = ("AppFinder", "Info.plist", "Finder60@2x.png")
            for worker, names in enumerate((files, reversed(files))):
                app = base / str(worker) / "AppFinder.app"
                app.mkdir(parents=True)
                for name in names:
                    item = app / name
                    item.write_bytes(name.encode())
                    item.chmod(0o600 if worker else 0o755)
                    os.utime(item, (1000, 1000) if worker else (2000000000, 2000000000))
                build["package"](app, base / f"{worker}.ipa", "AppFinder")
            self.assertEqual((base / "0.ipa").read_bytes(), (base / "1.ipa").read_bytes())
            with ZipFile(base / "0.ipa") as ipa:
                self.assertEqual(ipa.namelist(), sorted("Payload/AppFinder.app/" + name for name in files))
                for name in files:
                    info = ipa.getinfo("Payload/AppFinder.app/" + name)
                    self.assertEqual(info.external_attr >> 16, 0o100755 if name == "AppFinder" else 0o100644)
                    self.assertEqual(ipa.read(info), name.encode())
            (app / "link").symlink_to(app / "Info.plist")
            with self.assertRaises(ValueError):
                build["package"](app, base / "link.ipa", "AppFinder")
