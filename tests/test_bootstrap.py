"""Offline tests. No user data, GitHub credentials, real services or Android SDK required."""
import io
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch
import zipfile
import sys

repo = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(repo / "launcher"))
import bootstrap as b


def archive(project, ref, files, when=(2026, 1, 1, 0, 0, 0)):
    raw = io.BytesIO()
    with zipfile.ZipFile(raw, "w") as z:
        z.comment = ref.encode()
        for n, data in files.items():
            z.writestr(zipfile.ZipInfo(project + "-main/" + n, when), data)
    return raw.getvalue()


def channel(server, digest):
    return json.dumps(dict(schema=1, server=server, serverTree=digest)).encode()


class LauncherTests(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        root = Path(temp.name)
        ctx = patch.multiple(b, ROOT=root, GIT=root / "run/git")
        ctx.start()
        self.addCleanup(ctx.stop)
        self.server = {"gateway.mjs": b"paired"}
        self.files = {
            "launcher/channel.json": channel("a"*40, b.tree_hash(self.server)),
            "launcher/guide.py": b"pass", "launcher/home.html": b"home",
            "launcher/originals.py": b"pass", "launcher/downloads.json": b"{}",
            "skills/build-adx-room/scripts/build.py": b'MAJ_VERSION_CODE = "48"',
            "skills/build-adx-room/assets/adx/repack.py": b'replacements = {("manifest", "versionCode"): (4, 39)}',
            "skills/build-adx-room/assets/maj/integration.patch": b"patch", "LICENSE": b"licence",
        }
        lock = {"versionCodes": list(b.versions(self.files))}
        for name, ref, files in (("clients", "b"*40, self.files), ("server", "a"*40, self.server)):
            b.materialize(root/name, files)
            lock[name] = {"commit": ref, "sha256": b.tree_hash(files), "files": list(files)}
        (root/"bundle.json").write_text(json.dumps(lock))

    def test_release_metadata(self):
        key = "skills/build-adx-room/"
        files = {name: (repo/name).read_bytes() for name in self.files}
        d = b.channel(files)
        self.assertIn(d["server"], (repo/"launcher/服务器交给AI.txt").read_text("utf8"))
        self.assertTrue(all(x > 0 for x in b.versions(files)))
        self.assertTrue((repo/key/"assets/adx/dependencies.json").exists())

    def test_new_commit_switches_old_bundle_and_falls_back_on_failure(self):
        url = archive("adx-room-clients", "c"*40, dict(self.files, **{"launcher/guide.py": b"print('new')"}))
        with patch.object(b, "fetch", return_value=url):
            self.assertEqual(b.select()[0][0], "c"*40)
        self.assertEqual(b.select(offline=True)[2], "cache")
        self.assertEqual(b.select(bundled=True)[0][0], "b"*40)
        with patch.object(b, "fetch", side_effect=OSError("offline")):
            self.assertEqual(b.select()[0][0], "c"*40)
        next(b.GIT.glob("clients-*.zip")).write_bytes(b"bad")
        self.assertEqual(b.select(offline=True)[2], "offline")

    def test_server_change_is_atomic(self):
        files = {"gateway.mjs": b"paired-new"}
        self.files["launcher/channel.json"] = channel("d"*40, b.tree_hash(files))
        new = archive("adx-room-clients", "c"*40, self.files)
        with patch.object(b, "fetch", side_effect=[new, archive("adx-room-server", "d"*40, self.server)]):
            self.assertEqual(b.select()[2], "offline")
            self.assertFalse((b.GIT/"last.json").exists())
        with patch.object(b, "fetch", side_effect=[new, archive("adx-room-server", "d"*40, files)]):
            self.assertEqual(b.select()[1][0], "d"*40)
        self.assertEqual(b.select(offline=True)[1][1], files)

    def test_invalid_or_older_source_cannot_replace_cache(self):
        good = archive("adx-room-clients", "c"*40, self.files)
        with patch.object(b, "fetch", return_value=good):
            self.assertEqual(b.select()[2], "github")
        for key, data in [
            ("launcher/guide.py", b"invalid syntax @"),
            ("skills/build-adx-room/scripts/build.py", b'MAJ_VERSION_CODE = "42"'),
            ("launcher/channel.json", b"{}"),
            ("launcher/channel.json", b"null"),
            ("launcher/channel.json", b"not valid"),
            ("../bad", b"bad"),
        ]:
            f = self.files.copy()
            f[key] = data
            with patch.object(b, "fetch", return_value=archive("adx-room-clients", "e"*40, f)):
                self.assertEqual(b.select()[0][0], "c"*40)

    def test_rejects_untrusted_names_and_bad_repo(self):
        for n in ["../x", "/x", "x//file", "C:/x", "x\\bad", ".git/x", "x:y", "NUL.txt", "x./y"]:
            with self.assertRaises(ValueError):
                b.safe(n)
        with self.assertRaises(ValueError):
            b.archive(archive("different-project", "c"*40, self.files), "adx-room-clients")
        with self.assertRaises(ValueError):
            b.archive(archive("adx-room-clients", "c"*40, {"a":b"a","A":b"b"}), "adx-room-clients")

    def test_bundled_snapshot_tamper(self):
        (b.ROOT/"clients/launcher/guide.py").write_bytes(b"changed")
        with self.assertRaises(ValueError):
            b.select(bundled=True)


if __name__ == "__main__":
    unittest.main()
