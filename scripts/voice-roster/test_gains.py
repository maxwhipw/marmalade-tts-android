"""gains.py (#228): the gain rule, the staleness check and the Kotlin it writes."""
import json
import math
import sys
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
import gains as G  # noqa: E402
import plan as P  # noqa: E402


class GainRuleTest(unittest.TestCase):
    def test_aims_at_the_target(self):
        self.assertEqual(G.gain_db(-29.1), 15.1)
        self.assertEqual(G.gain_db(-12.5), -1.5)
        self.assertEqual(G.gain_db(-29.1, target=-23.0), 6.1)

    def test_peaks_do_not_hold_it_back(self):
        # #228 held this pair at +2.5 for its peak; the limiter takes care of peaks now (#233).
        self.assertEqual(G.gain_db(-29.0), 15.0)

    def test_boost_is_capped(self):
        self.assertEqual(G.gain_db(-67.9), G.MAX_BOOST_DB)
        self.assertEqual(G.gain_db(-38.08), math.floor((G.TARGET_LUFS + 38.08) * 10) / 10)   # the quietest offered pair (iago, hi) reaches the target

    def test_rounds_down(self):
        self.assertEqual(G.gain_db(-30.06), 16.0)


def fake(latents_sha="L", eng_sha="E"):
    results = {"plan": {"latents": {"sha256": latents_sha}},
               "engines": [{"id": "en", "sha256": eng_sha}, {"id": "de", "sha256": "D"}]}
    latents = {"sha256": "L", "voices": {"a": {}, "b": {}, "c": {}}}
    loud = {"voices": {
        "a": {"en": {"lufs": -20.0, "true_peak": -5.0, "measured": 3, "of": 3, "offered": True},
              "de": {"lufs": -26.0, "true_peak": -10.0, "measured": 3, "of": 3, "offered": True}},
        "b": {"en": {"lufs": -28.0, "true_peak": -9.0, "measured": 2, "of": 3, "offered": True}},
        "withheld": {"en": {"lufs": -20.0, "true_peak": -5.0, "measured": 3, "of": 3, "offered": False}},
    }}
    return results, latents, loud


class TableTest(unittest.TestCase):
    names = {"en": "pocket-tts-en-v2026_04", "de": "pocket-tts-de"}

    def test_only_whole_measurements_of_voices_with_a_latent(self):
        results, latents, loud = fake()
        t = G.build_table(loud, results, latents, self.names)
        self.assertEqual(t, {"pocket-tts-en-v2026_04": {"a": 6.0}, "pocket-tts-de": {"a": 12.0}})

    def test_stale_measurements_are_refused(self):
        results, latents, _ = fake(latents_sha="old", eng_sha="old")
        problems = G.check_current(results, latents, [{"id": "en", "sha256": "E"}, {"id": "de", "sha256": "D"},
                                                      {"id": "ja", "sha256": "J"}])
        self.assertEqual(len(problems), 3)
        results, latents, _ = fake()
        self.assertEqual(G.check_current(results, latents, [{"id": "en", "sha256": "E"}, {"id": "de", "sha256": "D"}]), [])

    def test_eq_must_match_the_apps(self):
        # #237: thorsten on German Pocket plays through a high shelf, so it must be measured through it.
        results = {"engines": [{"id": "de"}, {"id": "en"}]}
        names = {"de": "pocket-tts-de", "en": "pocket-tts-en-v2026_04"}
        shelf = [3000.0, 3.5, 1.0]
        good = {"voices": {"thorsten": {"de": {"lufs": -30.0, "eq": shelf}, "en": {"lufs": -28.0}}}}
        self.assertEqual(G.eq_problems(good, results, names), [])
        missing = {"voices": {"thorsten": {"de": {"lufs": -30.0}}}}
        self.assertEqual(len(G.eq_problems(missing, results, names)), 1)
        extra = {"voices": {"thorsten": {"en": {"lufs": -28.0, "eq": shelf}}}}
        self.assertEqual(len(G.eq_problems(extra, results, names)), 1)

    def test_temperature_must_match_the_apps_lock(self):
        # #284: a voice is measured at the level the app samples it at (its lock, else the default).
        loud = {"temperature": 0.3, "voices": {"youfied": {"en": {"lufs": -29.0, "temperature": 1.0}},
                                               "alba": {"en": {"lufs": -20.0}}}}   # no own temperature: loudness.json's
        self.assertEqual(G.temperature_problems(loud, {"youfied": 1.0}, 0.3), [])
        self.assertEqual(len(G.temperature_problems(loud, {"youfied": 1.0, "alba": 0.5}, 0.3)), 1)
        at_default = {"temperature": 0.3, "voices": {"youfied": {"en": {"lufs": -29.0, "temperature": 0.3},
                                                                 "de": {"lufs": -28.0}}}}
        self.assertEqual(len(G.temperature_problems(at_default, {"youfied": 1.0}, 0.3)), 2)

    def test_app_engine_names_cover_every_roster_engine(self):
        names = G.app_engine_names()
        self.assertEqual(set(names), {e["id"] for e in P.build_engines()})
        self.assertEqual(names["en"], "pocket-tts-en-v2026_04")
        self.assertEqual(names["en-small"], "pocket-tts-en-small")
        self.assertEqual(names["hi"], "pocket-tts-hi")

    def test_the_checked_in_table_matches_this_checkout(self):
        """PocketVoiceGainData.kt names this checkout's latents (the Kotlin test checks the rest)."""
        kt = G.OUT.read_text()
        latents = json.loads((HERE.parent / "voice-library/latents.json").read_text())
        self.assertIn(f'LATENTS_SHA256: String = "{latents["sha256"]}"', kt)
        self.assertIn("GENERATED by scripts/voice-roster/gains.py", kt)


if __name__ == "__main__":
    unittest.main()
