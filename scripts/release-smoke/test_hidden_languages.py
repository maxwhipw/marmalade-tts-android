"""Tests for the hidden-language switch reader (#264): python3 -m unittest discover scripts/release-smoke"""
import json
import unittest
from pathlib import Path

import bundles
import speed
from bundles import hidden_languages

REPO = Path(__file__).resolve().parents[2]


class HiddenLanguagesTest(unittest.TestCase):
    def test_the_app_hides_hindi_chinese_and_ukrainian(self):
        self.assertEqual(hidden_languages.codes(REPO), {"hi", "zh", "uk"})

    def test_any_layout_and_an_empty_set(self):
        many = 'val CODES: Set<String> = setOf(\n        // Chinese: hidden (pending research)\n        "zh",\n        "hi", // Hindi\n    )'
        self.assertEqual(hidden_languages.parse(many), {"zh", "hi"})
        self.assertEqual(hidden_languages.parse('val CODES: Set<String> = setOf("zh")'), {"zh"})
        self.assertEqual(hidden_languages.parse("val CODES: Set<String> = setOf()"), set())
        self.assertEqual(hidden_languages.parse("val CODES: Set<String> = emptySet()"), set())

    def test_a_commented_out_code_is_not_hidden(self):
        self.assertEqual(hidden_languages.parse('val CODES: Set<String> = setOf(\n        // "hi",\n        "zh",\n    )'), {"zh"})

    def test_the_gate_neither_expects_nor_times_a_hidden_language(self):
        self.assertNotIn("pocket-tts-hi", speed.OFFERED_POCKET_LANGUAGES)
        self.assertNotIn("pocket-tts-hi", speed.SPEED_VOICES)
        self.assertIn("pocket-tts-hi", speed.POCKET_LANGUAGES)  # still known: its text language
        self.assertNotIn("zh-chaowen-medium", speed.released_vits_packs(REPO))
        self.assertNotIn("uk-ukrainian_tts-medium", speed.released_vits_packs(REPO))

    def test_a_hidden_languages_withheld_voice_doesnt_stop_a_release(self):
        config = {"kept": {"rasa_female": {"language": "hi"}, "alba": {"language": "en"}},
                  "withheld": {"rasa_female": "synthetic clip", "jenny": "terms"}}
        library = {"voices": [{"key": "jenny", "language": "en"}]}
        self.assertEqual(bundles.withheld_offered(config, library, hidden={"hi"}, app=set()), ["jenny"])
        self.assertEqual(bundles.withheld_offered(config, library, hidden=set(), app=set()), ["jenny", "rasa_female"])

    def test_a_voice_of_a_hidden_language(self):
        packs = hidden_languages.pack_languages(REPO)
        self.assertEqual(packs["zh-chaowen-medium"], "zh")
        hidden = {"hi", "zh"}
        self.assertTrue(hidden_languages.hides_voice("pocket-tts-hi:rasa_female", hidden, packs))
        self.assertTrue(hidden_languages.hides_voice("vits-marmalade-v1:zh-chaowen-medium", hidden, packs))
        self.assertFalse(hidden_languages.hides_voice("vits-marmalade-v1:uk-ukrainian_tts-medium#1", hidden, packs))
        self.assertFalse(hidden_languages.hides_voice("pocket-tts-en-v2026_04:alba", hidden, packs))
        self.assertFalse(hidden_languages.hides_voice("pocket-tts-ja:kurage", hidden, packs))
        self.assertFalse(hidden_languages.hides_voice("cloud-api-v1:openai:alloy", hidden, packs))

    def test_release_smoke_no_longer_stops_on_rasa(self):
        lib = REPO / "scripts/voice-library"
        held = bundles.withheld_offered(json.loads((lib / "config.json").read_text()),
                                        json.loads((lib / "library.json").read_text()), hidden_languages.codes(REPO),
                                        bundles.app_withheld(REPO))
        self.assertFalse({"rasa_female", "rasa_male"} & set(held), held)


if __name__ == "__main__":
    unittest.main()
