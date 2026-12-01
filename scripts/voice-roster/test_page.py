"""page.py leaves out the voices whose licence can't ship (#254), not every blocked one."""
import json
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
import page  # noqa: E402


class BlockedTest(unittest.TestCase):
    def test_voices_whose_licence_cant_ship_are_left_out(self):
        with tempfile.TemporaryDirectory() as d:
            d = Path(d)
            (d / "library/voices").mkdir(parents=True)
            (d / "library/voices/camille.json").write_text(json.dumps({"key": "camille", "status": "blocked",
                                                                      "licence": "CC BY-SA 4.0"}))
            (d / "library/voices/estelle.json").write_text(json.dumps({"key": "estelle", "status": "ready",
                                                                      "licence": "CC BY 4.0"}))
            (d / "library/voices/mary.json").write_text(json.dumps({"key": "mary", "status": "blocked",
                                                                   "licence": "CC0 1.0"}))
            res = {"plan": {"temperature": 0.3, "seed": 1, "repo_commit": "abc", "library_commit": "def"},
                   "engines": [{"id": "fr"}], "takes": {},
                   "voices": [{"key": k, "clip": {"sha256": c * 64}} for k, c in (("camille", "a"), ("estelle", "b"), ("mary", "c"))]}
            (d / "results.json").write_text(json.dumps(res))
            r = subprocess.run([sys.executable, str(HERE / "page.py"), str(d / "results.json"), str(d / "lab.html"),
                                str(d / "library")], capture_output=True, text=True)
            self.assertEqual(r.returncode, 0, r.stderr)
            page = (d / "lab.html").read_text()
        self.assertIn('const LICENCE_OUT = new Set(["camille"]);', page)
        self.assertIn("2 voices", page)                          # estelle, and mary (blocked for another reason)
        self.assertIn("ref-" + "b" * 20, page)                   # the first clip isn't a blocked voice's
        self.assertNotIn("__LICENCE_OUT__", page)


    def test_a_rewrite_keeps_the_retired_banner_blocks(self):
        old = ("<html><head>\n<!-- retired:head --><script>x</script><!-- /retired:head -->\n<meta charset=utf-8>"
               "</head><body>\n<!-- retired:body --><div>Retired</div><!-- /retired:body -->\n<h1>old</h1></body></html>")
        new = "<html><head><meta charset=utf-8></head><body><h1>new</h1></body></html>"
        out = page.keep_retired(old, new)
        self.assertIn("<!-- retired:head --><script>x</script><!-- /retired:head -->", out)
        self.assertIn("<!-- retired:body --><div>Retired</div><!-- /retired:body -->", out)
        self.assertIn("<h1>new</h1>", out)
        self.assertEqual(page.keep_retired(old, out), out)          # idempotent
        self.assertEqual(page.keep_retired(new, new), new)          # nothing to keep

if __name__ == "__main__":
    unittest.main()
