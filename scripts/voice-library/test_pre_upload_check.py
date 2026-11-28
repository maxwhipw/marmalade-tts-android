"""pre_upload_check.py's catalog parsers and staged-archive checks (#185).

python3 -m unittest discover scripts/voice-library
"""
import contextlib, hashlib, io, json, shutil, subprocess, sys, tarfile, tempfile, unittest
from pathlib import Path

import numpy as np

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
from build_bundles import FORBIDDEN  # noqa: E402
from pre_upload_check import (INSTALL, Report, check_latents, check_library, check_pocket,  # noqa: E402
                              engine_urls, pack_catalog, pocket_catalog)

VCTK = next(iter(FORBIDDEN))


class CatalogParsersTest(unittest.TestCase):
    """The parsers read the app's real catalog files: a reformat that breaks them fails here."""

    def test_pocket_bundles_match_bundles_json(self):
        tag, rows = pocket_catalog((INSTALL / "PocketBundleReleases.kt").read_text())
        bundles = json.loads((HERE / "bundles.json").read_text())
        self.assertRegex(tag, r"^v\d+$")
        self.assertEqual(rows, {k: (v["archive"], v["sha256"], v["size"]) for k, v in bundles.items()})

    def test_latents_were_checked_against_every_download_projection(self):
        """A new download (#261's German) needs build_latents.py rerun against its encoder, or check_pocket refuses it
        at upload time."""
        bundles = json.loads((HERE / "bundles.json").read_text())
        checked = json.loads((HERE / "latents.json").read_text())["checked_against"]
        self.assertEqual({k: v["speaker_projection_sha256"] for k, v in bundles.items()},
                         {k: v["projection_sha256"] for k, v in checked.items()})

    def test_every_voice_pack_is_read(self):
        text = (INSTALL / "VoicePackCatalog.kt").read_text()
        tag, packs = pack_catalog(text)
        self.assertRegex(tag, r"^v\d+$")
        self.assertEqual(len(packs), text.count(": VoicePack = "))
        self.assertTrue(packs["zh-chaowen-medium"][2], "Chaowen is released")
        self.assertFalse(packs["uk-ukrainian_tts-medium"][2], "uk ukrainian_tts isn't")

    def test_engine_urls(self):
        # The catalog has had no fixed engines-repo URL since #241 removed the
        # Pocket developer twin (v10), so check the parser on a sample line.
        text = 'url = "https://github.com/maxwhipw/marmalade-tts-android-engines/releases/download/v10/pocket-tts-en-v2026_04-mixed.tar.bz2",'
        self.assertEqual(engine_urls(text), [("v10", "pocket-tts-en-v2026_04-mixed.tar.bz2")])
        self.assertEqual(engine_urls((INSTALL / "EngineCatalog.kt").read_text()), [])


class CheckPocketTest(unittest.TestCase):

    def setUp(self):
        self.dir = Path(tempfile.mkdtemp())
        self.addCleanup(shutil.rmtree, self.dir)
        self.w = np.arange(32 * 4, dtype="<f4").reshape(32, 4)

    def stage(self, extra=(), spec_extra=None, projection=True, checked=None, tamper=False):
        """One staged v35 bundle; returns (catalog, bundles, latents) as the script would read them."""
        root, file = "pocket-tts-xx", "pocket-tts-xx-v2026_11.tar.gz"
        spec = {"onnx_files": {"mimi_decoder": "mimi_decoder.onnx"}, "speaker_projection": "speaker_proj.npy",
                **(spec_extra or {})}
        buf = io.BytesIO()
        np.save(buf, self.w)
        files = {"bundle.json": json.dumps(spec).encode(), **({"speaker_proj.npy": buf.getvalue()} if projection else {}),
                 **{name: b"x" for name in extra}}
        path = self.dir / file
        with tarfile.open(path, "w:gz") as t:
            for name, data in files.items():
                info = tarfile.TarInfo(f"{root}/{name}")
                info.size = len(data)
                t.addfile(info, io.BytesIO(data))
        sha = hashlib.sha256(path.read_bytes()).hexdigest()
        size = path.stat().st_size
        proj = hashlib.sha256(self.w.tobytes()).hexdigest()
        bundles = {root: {"archive": file, "sha256": sha, "size": size, "installed": size,
                          "speaker_projection_sha256": proj}}
        latents = {"checked_against": {root: {"projection_sha256": checked or proj}}}
        (self.dir / "sizes.json").write_text(json.dumps(bundles))
        (self.dir / "SHA256SUMS").write_text(f"{sha}  {file}\n")
        if tamper:
            path.write_bytes(path.read_bytes() + b"\0")
        return ("v99", {root: (file, sha, size)}), bundles, latents

    def run_check(self, catalog, bundles, latents):
        r = Report()
        with contextlib.redirect_stdout(io.StringIO()) as out:
            check_pocket(r, self.dir, catalog, bundles, latents)
        return r.failed, out.getvalue()

    def test_a_good_release_passes(self):
        failed, out = self.run_check(*self.stage())
        self.assertEqual(failed, 0, out)
        self.assertIn("no voices or encoder", out)

    def test_a_changed_archive_fails(self):
        failed, out = self.run_check(*self.stage(tamper=True))
        self.assertGreater(failed, 0)
        self.assertIn("differs from SHA256SUMS", out)

    def test_voices_or_an_encoder_in_the_download_fail(self):
        for extra in (["voices/alba.wav"], ["voice_cache/mary.emb"], ["mimi_encoder.onnx"]):
            failed, out = self.run_check(*self.stage(extra=extra))
            self.assertEqual(failed, 1, extra)
            self.assertIn("carries voices or an encoder", out)
        failed, out = self.run_check(*self.stage(spec_extra={"predefined_voices": ["alba"]}))
        self.assertEqual(failed, 1)

    def test_no_projection_fails(self):
        failed, out = self.run_check(*self.stage(projection=False))
        self.assertEqual(failed, 1)
        self.assertIn("no speaker_proj.npy", out)

    def test_a_projection_the_latents_werent_checked_against_fails(self):
        failed, out = self.run_check(*self.stage(checked="0" * 64))
        self.assertEqual(failed, 1)
        self.assertIn("checked against another speaker_proj.npy", out)

    def test_an_archive_missing_from_sha256sums_fails(self):
        catalog, bundles, latents = self.stage()
        (self.dir / "stray.tar.gz").write_bytes(b"x")
        failed, out = self.run_check(catalog, bundles, latents)
        self.assertEqual(failed, 1)
        self.assertIn("stray.tar.gz isn't in SHA256SUMS", out)


class CheckLatentsTest(unittest.TestCase):
    """The APK's real latents against the repo's own latents.json, library.json and config.json."""

    def run_check(self, latents, config, library):
        r = Report()
        with contextlib.redirect_stdout(io.StringIO()) as out:
            check_latents(r, latents, config, library)
        return r.failed, out.getvalue()

    def setUp(self):
        self.latents = json.loads((HERE / "latents.json").read_text())
        self.config = json.loads((HERE / "config.json").read_text())
        self.library = json.loads((HERE / "library.json").read_text())

    def test_what_the_repo_ships_passes(self):
        failed, out = self.run_check(self.latents, self.config, self.library)
        self.assertEqual(failed, 0, out)

    def test_a_withheld_voice_with_a_latent_fails(self):
        key = next(iter(self.latents["voices"]))
        failed, out = self.run_check(self.latents, {**self.config, "withheld": {key: "no"}}, self.library)
        self.assertEqual(failed, 1)
        self.assertIn("withheld voices have latents", out)

    def test_a_latent_from_another_recording_fails(self):
        voices = dict(self.latents["voices"])
        key = next(iter(voices))
        voices[key] = {**voices[key], "recording_sha256": VCTK}
        failed, out = self.run_check({**self.latents, "voices": voices}, self.config, self.library)
        self.assertEqual(failed, 2)
        self.assertIn("forbidden VCTK", out)


class CheckLibraryTest(unittest.TestCase):
    """Step 2 against a throwaway data-curator repo holding the repo's own library.json voices."""

    def setUp(self):
        self.curator = Path(tempfile.mkdtemp())
        self.addCleanup(shutil.rmtree, self.curator)
        (self.curator / "library/voices").mkdir(parents=True)
        self.shipped = json.loads((HERE / "library.json").read_text())["voices"]
        self.key = self.shipped[0]["key"]

    def run_check(self, statuses, held):
        for v in self.shipped:
            m = {"key": v["key"], "sha256": v["sha256"], "status": statuses.get(v["key"], "ready"), "status_note": "note"}
            (self.curator / f"library/voices/{v['key']}.json").write_text(json.dumps(m))
        git = ["git", "-C", str(self.curator), "-c", "user.name=t", "-c", "user.email=t@t"]
        subprocess.run(git[:3] + ["init", "-q"], check=True)
        subprocess.run(git + ["add", "."], check=True)
        subprocess.run(git + ["commit", "-q", "-m", "x"], check=True)
        r = Report()
        with contextlib.redirect_stdout(io.StringIO()) as out:
            check_library(r, self.curator, "HEAD", {}, held)
        return r.failed, out.getvalue()

    def test_a_voice_no_longer_ready_fails(self):
        failed, out = self.run_check({self.key: "pending-max"}, {})
        self.assertEqual(failed, 1)
        self.assertIn(f"{self.key} (pending-max: note)", out)

    def test_a_held_voice_is_named_not_failed(self):
        failed, out = self.run_check({self.key: "pending-max"}, {self.key: {"status": "pending-max", "reason": "strict pass"}})
        self.assertEqual(failed, 0, out)
        self.assertIn(f"{self.key}: held (pending-max), out of the build until Max rules (config.json held): strict pass", out)
        self.assertIn("but the 1 held ones", out)

    def test_a_held_voice_whose_status_moved_fails(self):
        failed, out = self.run_check({self.key: "blocked"}, {self.key: {"status": "pending-max", "reason": "strict pass"}})
        self.assertEqual(failed, 1)


if __name__ == "__main__":
    unittest.main()
