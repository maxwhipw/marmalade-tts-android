"""page.py leaves out the voices data-curator blocks (#254)."""
import json
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent


class BlockedTest(unittest.TestCase):
    def test_blocked_voices_are_left_out(self):
        with tempfile.TemporaryDirectory() as d:
            d = Path(d)
            (d / "library/voices").mkdir(parents=True)
            (d / "library/voices/camille.json").write_text(json.dumps({"key": "camille", "status": "blocked"}))
            (d / "library/voices/estelle.json").write_text(json.dumps({"key": "estelle", "status": "ready"}))
            res = {"plan": {"temperature": 0.3, "seed": 1, "repo_commit": "abc", "library_commit": "def"},
                   "engines": [{"id": "fr"}], "takes": {},
                   "voices": [{"key": k, "clip": {"sha256": c * 64}} for k, c in (("camille", "a"), ("estelle", "b"))]}
            (d / "results.json").write_text(json.dumps(res))
            r = subprocess.run([sys.executable, str(HERE / "page.py"), str(d / "results.json"), str(d / "lab.html"),
                                str(d / "library")], capture_output=True, text=True)
            self.assertEqual(r.returncode, 0, r.stderr)
            page = (d / "lab.html").read_text()
        self.assertIn('const BLOCKED = new Set(["camille"]);', page)
        self.assertIn("1 voices", page)                          # estelle only
        self.assertIn("ref-" + "b" * 20, page)                   # the first clip isn't a blocked voice's
        self.assertNotIn("__BLOCKED__", page)


if __name__ == "__main__":
    unittest.main()
