"""pre_upload_check.py's catalog parsers and staged-archive checks (#185).

python3 -m unittest discover scripts/voice-library
"""
import contextlib, hashlib, io, json, shutil, sys, tarfile, tempfile, unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
from build_bundles import FORBIDDEN  # noqa: E402
from pre_upload_check import (INSTALL, Report, check_pocket, engine_urls,  # noqa: E402
                              pack_catalog, pocket_catalog)

VCTK = next(iter(FORBIDDEN))


class CatalogParsersTest(unittest.TestCase):
    """The parsers read the app's real catalog files: a reformat that breaks them fails here."""

    def test_pocket_bundles_match_bundles_json(self):
        tag, rows = pocket_catalog((INSTALL / "PocketBundleReleases.kt").read_text())
        bundles = json.loads((HERE / "bundles.json").read_text())
        self.assertRegex(tag, r"^v\d+$")
        self.assertEqual(rows, {k: (v["archive"], v["sha256"], v["size"]) for k, v in bundles.items()})

    def test_every_voice_pack_is_read(self):
        text = (INSTALL / "VoicePackCatalog.kt").read_text()
        tag, packs = pack_catalog(text)
        self.assertRegex(tag, r"^v\d+$")
        self.assertEqual(len(packs), text.count(": VoicePack = "))
        self.assertTrue(packs["en-jenny_dioco-medium"][2], "Jenny is released")
        self.assertFalse(packs["uk-lada-x_low"][2], "uk lada isn't")

    def test_engine_urls(self):
        urls = engine_urls((INSTALL / "EngineCatalog.kt").read_text())
        self.assertIn(("v31", "kitten-direct-v0_8.tar.gz"), urls)


class CheckPocketTest(unittest.TestCase):

    def setUp(self):
        self.dir = Path(tempfile.mkdtemp())
        self.addCleanup(shutil.rmtree, self.dir)
        self.voices = {"alba": "a" * 64, "mary": "b" * 64}

    def stage(self, voice_sha=None, tamper=False):
        """One staged bundle; returns (catalog, bundles) as the script would read them."""
        root, file = "pocket-tts-xx", "pocket-tts-xx-v2026_11.tar.gz"
        voices = voice_sha or self.voices
        spec = json.dumps({"predefined_voices": list(voices), "voice_sha256": voices}).encode()
        path = self.dir / file
        with tarfile.open(path, "w:gz") as t:
            info = tarfile.TarInfo(f"{root}/bundle.json")
            info.size = len(spec)
            t.addfile(info, io.BytesIO(spec))
        sha = hashlib.sha256(path.read_bytes()).hexdigest()
        size = path.stat().st_size
        bundles = {root: {"archive": file, "sha256": sha, "size": size,
                          "voices": {k: {"sha256": s, "emb": 1} for k, s in self.voices.items()}}}
        (self.dir / "sizes.json").write_text(json.dumps(bundles))
        (self.dir / "SHA256SUMS").write_text(f"{sha}  {file}\n")
        if tamper:
            path.write_bytes(path.read_bytes() + b"\0")
        return ("v99", {root: (file, sha, size)}), bundles

    def run_check(self, catalog, bundles):
        r = Report()
        with contextlib.redirect_stdout(io.StringIO()) as out:
            check_pocket(r, self.dir, catalog, bundles)
        return r.failed, out.getvalue()

    def test_a_good_release_passes(self):
        failed, out = self.run_check(*self.stage())
        self.assertEqual(failed, 0, out)
        self.assertIn("2 voices match", out)

    def test_a_changed_archive_fails(self):
        failed, out = self.run_check(*self.stage(tamper=True))
        self.assertGreater(failed, 0)
        self.assertIn("differs from SHA256SUMS", out)

    def test_a_vctk_recording_fails(self):
        failed, out = self.run_check(*self.stage(voice_sha={"alba": "a" * 64, "mary": VCTK}))
        self.assertEqual(failed, 1)
        self.assertIn("forbidden VCTK", out)

    def test_voices_that_differ_from_bundles_json_fail(self):
        failed, out = self.run_check(*self.stage(voice_sha={"alba": "a" * 64}))
        self.assertEqual(failed, 1)
        self.assertIn("differ from bundles.json", out)

    def test_an_archive_missing_from_sha256sums_fails(self):
        catalog, bundles = self.stage()
        (self.dir / "stray.tar.gz").write_bytes(b"x")
        failed, out = self.run_check(catalog, bundles)
        self.assertEqual(failed, 1)
        self.assertIn("stray.tar.gz isn't in SHA256SUMS", out)


if __name__ == "__main__":
    unittest.main()
