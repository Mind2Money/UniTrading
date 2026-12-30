import hashlib
import json
from pathlib import Path
import runpy
import stat
import tempfile
import unittest
import zipfile
import zlib


make_index = runpy.run_path(str(Path(__file__).with_name("desktop-update-index.py")))["make_index"]


class DesktopIndexTest(unittest.TestCase):
    def test_members_point_into_the_final_zip(self):
        with tempfile.TemporaryDirectory() as folder:
            path = Path(folder, "UniTrading-1.2.3-windows-x64.zip")
            with zipfile.ZipFile(path, "w") as out:
                out.writestr("UniTrading/UniTrading.exe", b"native")
                out.writestr("UniTrading/app/中文.jar", b"compressed" * 100, zipfile.ZIP_DEFLATED)
                out.writestr("UniTrading/runtime/empty", b"")
            make_index(path)
            raw = path.read_bytes()
            meta = json.loads(Path(str(path) + ".index.json").read_bytes())
            self.assertEqual(hashlib.sha256(raw).hexdigest(), meta["sha256"])
            self.assertEqual(path.name, meta["archive"])
            self.assertEqual(3, len(meta["files"]))
            with zipfile.ZipFile(path) as source:
                for entry in meta["files"]:
                    offset = entry["offset"]
                    data = raw[offset:offset + entry["packed"]]
                    if entry["method"] == zipfile.ZIP_DEFLATED:
                        data = zlib.decompress(data, -15)
                    self.assertEqual(source.read("UniTrading/" + entry["path"]), data)
                    self.assertEqual(hashlib.sha256(data).hexdigest(), entry["sha256"])

    def test_mac_packages_keep_distinct_architectures_and_executable_launchers(self):
        with tempfile.TemporaryDirectory() as folder:
            for arch in ('arm64', 'x64'):
                path = Path(folder, f'UniTrading-2.2.0-macos-{arch}.zip')
                launcher = zipfile.ZipInfo('UniTrading.app/Contents/MacOS/UniTrading')
                launcher.create_system = 3
                launcher.external_attr = (stat.S_IFREG | 0o755) << 16
                with zipfile.ZipFile(path, 'w') as archive:
                    archive.writestr(launcher, arch.encode())
                make_index(path)
                meta = json.loads(Path(str(path) + '.index.json').read_bytes())
                self.assertEqual(path.name, meta['archive'])
                self.assertTrue(meta['files'][0]['executable'])

    def test_bundle_must_have_a_real_executable_and_safe_paths(self):
        with tempfile.TemporaryDirectory() as folder:
            path = Path(folder, "UniTrading-1.2.3-macos-arm64.zip")
            launcher = zipfile.ZipInfo("UniTrading.app/Contents/MacOS/UniTrading")
            launcher.create_system = 3
            for mode, extra in [(stat.S_IFLNK | 0o755, None), (stat.S_IFREG | 0o644, None),
                                (stat.S_IFREG | 0o755, "UniTrading.app/Contents/../../bad"),
                                (stat.S_IFREG | 0o755, "UniTrading.app/Contents/MacOS/UNITRADING")]:
                launcher.external_attr = mode << 16
                with zipfile.ZipFile(path, "w") as out:
                    out.writestr(launcher, b"test")
                    if extra:
                        out.writestr(extra, b"bad")
                with self.assertRaises(ValueError):
                    make_index(path)
                self.assertFalse(Path(str(path) + ".index.json").exists())
