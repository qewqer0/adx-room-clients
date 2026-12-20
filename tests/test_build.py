"""Run with python -B -m unittest discover -s tests. No editor or network required."""
from pathlib import Path
import importlib.util
import subprocess
import sys
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[1]
SCRIPT = ROOT / "skills/build-adx-room/scripts/build.py"
spec = importlib.util.spec_from_file_location("builder", SCRIPT)
builder = importlib.util.module_from_spec(spec)
spec.loader.exec_module(builder)


class BuildChecks(unittest.TestCase):
    def test_unrecognized_apk_leaves_no_output(self):
        with tempfile.TemporaryDirectory() as folder:
            root = Path(folder)
            source = root / "input.apk"
            source.write_bytes(b"wrong version")
            output = root / "result"
            args = [sys.executable, "-B", SCRIPT, "adx", "--source", source, "--work", output]
            for tool in ("jdk", "tools", "ndk", "platform"):
                args.extend(["--" + tool, root])
            p = subprocess.run(args, capture_output=True)
            self.assertNotEqual(p.returncode, 0)
            self.assertIn(builder.APK_HASH.encode(), p.stderr)
            self.assertFalse(output.exists())
            self.assertEqual(source.read_bytes(), b"wrong version")

    def test_origin_must_have_no_credentials_path_or_query(self):
        with tempfile.TemporaryDirectory() as folder:
            for address in ("https://a@b.test", "https://example.org/s", "http://example.org",
                            'https://bad.test"', "https://example.org?key=foo"):
                target = Path(folder) / "work"
                p = subprocess.run([sys.executable, "-B", SCRIPT, "maj", "--server", address,
                                    "--work", target, "--source", ROOT, "--prepare-only"], capture_output=True)
                self.assertNotEqual(p.returncode, 0)
                self.assertIn(b"--server", p.stderr)
                self.assertFalse(target.exists())

    def test_clean_export_only_reads_pinned_tree(self):
        with tempfile.TemporaryDirectory() as folder:
            root = Path(folder)
            source = root / "input"
            source.mkdir()
            builder.run("git", "init", "-q", cwd=source)
            tracked = source / "Assets/sample.cs"
            tracked.parent.mkdir()
            tracked.write_bytes(b"original")
            builder.run("git", "add", "Assets/sample.cs", cwd=source)
            builder.run("git", "-c", "user.name=Test", "-c", "user.email=test@example.org",
                        "commit", "--no-gpg-sign", "-qm", "fixture", cwd=source)
            pinned = builder.git(source, "rev-parse", "HEAD")
            tracked.write_bytes(b"private edit")
            (tracked.parent / "extra.p12").write_bytes(b"untracked")
            out = root / "export"
            builder.export(source, pinned, out, "Assets")
            self.assertEqual((out / "Assets/sample.cs").read_bytes(), b"original")
            self.assertEqual(tracked.read_bytes(), b"private edit")
            self.assertFalse((out / "Assets/extra.p12").exists())

    def test_overlay_has_metadata_and_no_binary_payloads(self):
        overlay = builder.ASSETS / "maj/overlay"
        for path in overlay.rglob("*.cs"):
            self.assertTrue(path.with_suffix(".cs.meta").is_file(), path)
        for path in builder.ASSETS.rglob("*"):
            if path.is_file():
                self.assertIn(path.suffix, {".java", ".c", ".inc", ".py", ".json", ".patch", ".cs", ".meta", ".txt"})
                path.read_text(encoding="utf-8")


if __name__ == "__main__":
    unittest.main()
