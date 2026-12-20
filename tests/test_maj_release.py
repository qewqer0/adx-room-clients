"""Maj source release regression checks. These run without a network or Unity."""
import hashlib
import importlib.util
import io
import json
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from contextlib import redirect_stdout

ROOT = Path(__file__).resolve().parents[1]


def module(name, path):
    spec = importlib.util.spec_from_file_location(name, ROOT / path)
    tool = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(tool)
    return tool


builder = module("apk", "skills/build-adx-room/scripts/build.py")
release = module("src", "source-tools/build_maj_source.py")


class MajSourceTests(unittest.TestCase):
    def test_current_build(self):
        self.assertEqual(("2.1.3-r36", "49"), (builder.MAJ_VERSION, builder.MAJ_VERSION_CODE))
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            net = root / "Assets/Scripts/Misc/Net/Lan"
            net.mkdir(parents=True)
            for name in ("LanRoomPanel.Adx.cs", "LanLibraryClient.cs"):
                path = net / name
                path.write_bytes((builder.ASSETS / "maj/overlay" / path.relative_to(root)).read_bytes())
            settings = root / "ProjectSettings/ProjectSettings.asset"
            settings.parent.mkdir()
            settings.write_text("  AndroidTargetArchitectures: 3\n  AndroidBuildApkPerCpuArchitecture: 1\n"
                                "  Android: net.majdata.majdataplay\n  productName: MajdataPlay\n"
                                "  bundleVersion: 2.1.3\n  AndroidBundleVersionCode: 14\n", "utf8")
            shortcut = root / "Assets/Plugins/Android/MajdataShortcuts.androidlib/src/main/res/xml/shortcuts.xml"
            shortcut.parent.mkdir(parents=True)
            shortcut.write_text('android:targetPackage="net.majdata.majdataplay"', "utf8")
            builder.configure_maj(root, "https://a.test", "https://b.test", "https://c.test")
            info = settings.read_text("utf8")
            self.assertIn("AndroidBundleVersionCode: 49", info)
            self.assertIn("bundleVersion: 2.1.3-r36", info)
            self.assertIn("AndroidTargetArchitectures: 2", info)
            self.assertIn("net.majdata.majdataplay.lan", shortcut.read_text("utf8"))
            self.assertIn("https://a.test", (net / "LanRoomPanel.Adx.cs").read_text("utf8"))
            self.assertIn("https://b.test", (net / "LanRoomPanel.Adx.cs").read_text("utf8"))
            for url in ("https://b.test", "https://c.test"):
                self.assertIn(url, (net / "LanLibraryClient.cs").read_text("utf8"))

    def test_invalid_new_endpoints(self):
        with tempfile.TemporaryDirectory() as tmp:
            out = Path(tmp) / "new"
            for opt in ("--edge", "--mirror"):
                for value in ("http://a.test", "https://a.test/path", "https://a.test:65536",
                              "https://a.test:0", "https://me@a.test", "https://a.test?ticket=invalid"):
                    run = subprocess.run([sys.executable, "-B", builder.__file__, "maj", "--source", ROOT,
                                          "--work", out, "--prepare-only", opt, value], capture_output=True)
                    self.assertNotEqual(run.returncode, 0)
                    self.assertIn(opt.encode(), run.stderr)
                    self.assertFalse(out.exists())

    def test_reconstruct_verify_and_preserve(self):
        with tempfile.TemporaryDirectory() as tmp:
            base = Path(tmp).resolve()
            root, out = base / "release", base / "work"
            project, revision = root / "MajdataPlay", root / "Versions/r31"
            revision.mkdir(parents=True)
            project.mkdir()
            (project / "a.cs").write_bytes(b"keep")
            (project / "b.cs").write_bytes(b"new")
            (project / "c.cs").write_bytes(b"extra")
            (revision / "b.cs").write_bytes(b"old")
            mapping = {f.name: release.digest(f) for f in project.iterdir()}
            changes = {"b.cs": hashlib.sha256(b"old").hexdigest()}
            record = {"defaultFiles": mapping, "versions": {"r31": {"omit": ["c.cs"], "changes": changes}}}
            (root / "versions.json").write_text(json.dumps(record), "utf8")
            with redirect_stdout(io.StringIO()):
                release.prepare(root, "r31", out)
            self.assertEqual((out / "a.cs").read_bytes(), b"keep")
            self.assertEqual((out / "b.cs").read_bytes(), b"old")
            self.assertEqual((project / "b.cs").read_bytes(), b"new")
            self.assertFalse((out / "c.cs").exists())
            with self.assertRaises(FileExistsError):
                release.prepare(root, "r31", out)
            with self.assertRaises(ValueError):
                release.prepare(root, "r31", root / "inside")
            (revision / "b.cs").write_bytes(b"changed")
            with self.assertRaises(ValueError):
                release.prepare(root, "r31")
            for path in ("../outside", "a/../../../wrong", "/other", "F:/outside", "a\\b"):
                with self.assertRaises(ValueError):
                    release.safe(root, path)


if __name__ == "__main__":
    unittest.main()
