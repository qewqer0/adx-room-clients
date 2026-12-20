import concurrent.futures
from pathlib import Path
import sys
import tempfile
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[1]/"launcher"))
import majgradle as m


class MavenLayoutTests(unittest.TestCase):
    def test_fresh_windows_tree_before_parallel_checks(self):
        with tempfile.TemporaryDirectory() as d:
            repo=Path(d)/"repo"
            repo.mkdir()
            entries=m.manifest()
            targets=m.prepare_paths(repo,entries,lambda:False)
            self.assertEqual(len(targets),len(entries))
            self.assertGreater(len(targets),300)
            def verify(pair):
                dest,url=pair
                self.assertTrue(dest.parent.is_dir())
                self.assertTrue(dest.resolve().is_relative_to(repo.resolve()))
                self.assertEqual(dest.relative_to(repo).as_posix(),url)
                self.assertFalse(dest.is_symlink())
                dest.touch()
            with concurrent.futures.ThreadPoolExecutor(max_workers=7) as pool:
                list(pool.map(verify,targets.values()))
            self.assertEqual(targets,m.prepare_paths(repo,entries,lambda:False))

    def test_paths_reject_unsafe_entries_before_writing(self):
        with tempfile.TemporaryDirectory() as d:
            for key in ("org.x/../v/file", "org.x/lib/v/..", ".dot/lib/1/a", "org.x/lib/2/C:bad", "org.x/lib/2/\\bad", "a/b"):
                with self.assertRaises(m.SourceError):
                    m.prepare_paths(Path(d),[key],lambda:False)
            with self.assertRaises(m.SourceError):
                m.prepare_paths(Path(d),["org.x/lib/1/file"],lambda:True)
            self.assertEqual(list(Path(d).iterdir()),[])
