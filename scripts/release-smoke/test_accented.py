"""Tests for which accented-tier rows the gate makes: python3 -m unittest discover scripts/release-smoke"""
import importlib.util
import sys
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
_spec = importlib.util.spec_from_file_location("release_smoke", HERE / "release-smoke.py")
rs = importlib.util.module_from_spec(_spec)
sys.modules["release_smoke"] = rs
_spec.loader.exec_module(rs)


class AccentedRowsTest(unittest.TestCase):
    def setUp(self):
        self.detector = rs.LangDetector(rs.REPO / "app/src/main/assets/langdetect.tab")
        self.sentences = rs.load_sentences()

    def test_only_languages_the_detector_finds_get_a_row(self):
        # #171: Kokoro has no English voice, so a request language no longer
        # reaches the tier when the detector abstains (Cyrillic always does).
        kept, dropped = rs.reachable_accented({"kokoro-direct-v1_0": ["de", "bg"]}, self.sentences, self.detector)
        self.assertEqual(kept, {"kokoro-direct-v1_0": ["de"]})
        self.assertEqual(dropped, ["kokoro-direct-v1_0 bg"])

    def test_the_catalogs_accented_tier_keeps_german(self):
        _, partial = rs.read_catalog()
        kept, _ = rs.reachable_accented(partial, self.sentences, self.detector)
        self.assertIn("de", kept.get("kokoro-direct-v1_0", []))

    def test_rows_use_the_kept_codes_on_the_engines_first_voice(self):
        voices = [("kokoro-direct-v1_0:ff_siwis", "fr-FR"), ("kokoro-direct-v1_0:if_sara", "it-IT")]
        rows = rs.pick_rows(voices, False, {"kokoro-direct-v1_0": ["de"]})
        accented = [r for r in rows if r.request_lang]
        self.assertEqual([(r.voice, r.request_lang) for r in accented], [("kokoro-direct-v1_0:ff_siwis", "de")])


if __name__ == "__main__":
    unittest.main()
