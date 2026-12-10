"""gains.py (#228, #285): the solver, the staleness checks and the Kotlin it writes."""
import importlib.util
import json
import math
import random
import sys
import unittest
from unittest import mock
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
import gains as G  # noqa: E402
import plan as P  # noqa: E402


HAVE_DSP = all(importlib.util.find_spec(m) for m in ("numpy", "scipy", "pyloudnorm"))


class GainRuleTest(unittest.TestCase):
    """#233's rule before the limiter: now only the solver's start and a comparison."""

    def test_aims_at_the_target(self):
        self.assertEqual(G.gain_db(-29.1, target=-14.0), 15.1)
        self.assertEqual(G.gain_db(-12.5, target=-14.0), -1.5)
        self.assertEqual(G.gain_db(-29.1, target=-23.0), 6.1)

    def test_boost_is_capped(self):
        self.assertEqual(G.gain_db(-67.9), G.MAX_BOOST_DB)

    def test_rounds_down(self):
        self.assertEqual(G.gain_db(-30.06, target=-14.0), 16.0)


def limited(lufs, knee=-17.0, ratio=0.35):
    """A stand-in for the chain: the output follows the gain 1:1 up to the knee, then at ratio (the limiter taking
    more the louder it is pushed), measured to 0.01 LU."""
    def measure(g):
        x = lufs + g
        return round(x if x <= knee else knee + (x - knee) * ratio, 2)
    return measure


class SolverTest(unittest.TestCase):
    """#285: the gain is solved against the loudness after the chain."""

    def test_converges_on_the_target(self):
        rnd = random.Random(285)
        for _ in range(200):
            lufs, target = rnd.uniform(-38, -12), rnd.choice([-14.0, -15.0, -16.0, -17.0])
            knee, ratio = rnd.uniform(-22, -14), rnd.uniform(0.15, 1.0)
            measure = limited(lufs, knee, ratio)
            g, got, steps = G.solve_gain(measure, G.start_gain(lufs, target), target)
            if g >= G.MAX_BOOST_DB:
                continue
            self.assertLessEqual(abs(got - target), G.TOLERANCE_LU, (lufs, target, knee, ratio))
            self.assertEqual(got, measure(g))                    # what it reports is the table gain's output
            self.assertEqual(g, round(g, 1))                     # a 0.1 dB step, exactly the table's value
            self.assertLessEqual(steps, 8)

    def test_heavy_limiting_needs_more_than_the_old_rule(self):
        # The limiter takes 1.5 LU off a render the old rule brought to -14 before it.
        measure = limited(-25.0, knee=-16.0, ratio=0.4)
        g, got, _ = G.solve_gain(measure, G.start_gain(-25.0, -14.0), -14.0)
        self.assertGreater(g, G.gain_db(-25.0, target=-14.0))
        self.assertLessEqual(abs(got + 14.0), G.TOLERANCE_LU)

    def test_the_cap_holds(self):
        measure = limited(-60.0)
        g, got, _ = G.solve_gain(measure, G.start_gain(-60.0, -15.0), -15.0)
        self.assertEqual(g, G.MAX_BOOST_DB)
        self.assertEqual(got, measure(G.MAX_BOOST_DB))
        self.assertLess(got, -15.0 - G.TOLERANCE_LU)

    def test_a_pair_at_the_target_is_unchanged(self):
        calls = []

        def measure(g):
            calls.append(g)
            return -15.0 + g
        self.assertEqual(G.solve_gain(measure, G.start_gain(-15.0, -15.0), -15.0), (0.0, -15.0, 1))
        self.assertEqual(calls, [0.0])

    def test_no_tenth_within_tolerance_takes_the_nearer(self):
        # A jump of 0.5 LU between two neighbouring tenths: neither is within 0.1, the nearer one wins.
        measure = lambda g: -15.3 if g < 3.05 else -14.8   # noqa: E731
        g, got, _ = G.solve_gain(measure, 0.0, -15.0)
        self.assertEqual((g, got), (3.1, -14.8))


@unittest.skipUnless(HAVE_DSP, "needs numpy, scipy, pyloudnorm (the roster's venv)")
class SolverThroughTheChainTest(unittest.TestCase):
    """The solve through pocketpcm's exact chain on a synthetic take: a pulsing, peaky tone the limiter has to work
    on once it is pushed."""
    SR = 24000

    def take(self, level):
        sr = self.SR
        return [level * math.sin(2 * math.pi * 180 * i / sr) ** 15 * (0.6 + 0.4 * math.sin(2 * math.pi * 3 * i / sr))
                for i in range(sr * 2)]

    def test_lands_on_the_target(self):
        import loudness as L
        import pocketpcm
        x = self.take(0.2)                                         # about -27 LUFS: the cap is out of reach
        measure = G.pair_measure([x], self.SR, None)
        pre = L.measure_pcm(x, self.SR)["lufs"]
        g, got, _ = G.solve_gain(measure, G.start_gain(pre, -14.0), -14.0)
        self.assertLessEqual(abs(got + 14.0), G.TOLERANCE_LU)
        again = L.measure_pcm(pocketpcm.render(x, self.SR, g), self.SR)["lufs"]
        self.assertEqual(again, got)
        self.assertGreater(g, G.gain_db(pre, target=-14.0))     # the limiter took some, the solve made it up

    def test_a_take_at_the_target_is_unchanged(self):
        import loudness as L
        x = self.take(0.05)
        lufs = L.measure_pcm(x, self.SR)["lufs"]
        x = [v * 10 ** ((-30.0 - lufs) / 20) for v in x]          # quiet: the limiter never touches it
        g, got, steps = G.solve_gain(G.pair_measure([x], self.SR, None), 0.0, -30.0)
        self.assertEqual((g, steps), (0.0, 1))
        self.assertLessEqual(abs(got + 30.0), G.TOLERANCE_LU)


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

    solved = {"pairs": {"a": {"en": {"gain_db": 6.5, "lufs": -15.0, "capped": False},
                              "de": {"gain_db": 11.2, "lufs": -15.03, "capped": False}},
                        "b": {"en": {"gain_db": 13.0, "lufs": -15.0, "capped": False}}}}

    def test_only_whole_measurements_of_voices_with_a_latent(self):
        results, latents, loud = fake()
        t, missing = G.build_table(loud, self.solved, results, latents, self.names)
        self.assertEqual(t, {"pocket-tts-en-v2026_04": {"a": 6.5}, "pocket-tts-de": {"a": 11.2}})
        self.assertEqual(missing, [])

    def test_a_picked_gain_replaces_the_solved_one_on_its_engine_only(self):
        results, latents, loud = fake()
        with mock.patch.dict(G.PICKED_GAINS_DB, {"a": {"de": 4.0}}, clear=True):
            t, _ = G.build_table(loud, self.solved, results, latents, self.names)
        self.assertEqual(t, {"pocket-tts-en-v2026_04": {"a": 6.5}, "pocket-tts-de": {"a": 4.0}})

    def test_chujus_plays_at_max_round_2_gentle_gain_on_spanish(self):
        # #385: the "gentle" option final200_r2.py rendered, 7.3 dB; the committed table carries it.
        self.assertEqual(G.PICKED_GAINS_DB, {"chujus": {"es": 7.3}})
        kt = G.OUT.read_text()
        spanish = kt[kt.index('"pocket-tts-es" to mapOf('):]
        self.assertIn('"chujus" to 7.3f,', spanish[:spanish.index("),")])

    def test_a_pair_the_solve_missed_is_a_problem(self):
        results, latents, loud = fake()
        solved = {"pairs": {"a": {"en": self.solved["pairs"]["a"]["en"]}}}
        _, missing = G.build_table(loud, solved, results, latents, self.names)
        self.assertEqual(missing, ["a on de"])

    def test_solved_must_match_target_loudness_and_limiter(self):
        good = {"target_lufs": -15.0, "loudness_sha256": "S", "limiter": dict(G.LIMITER)}
        self.assertEqual(G.solved_problems(good, "S", -15.0), [])
        self.assertEqual(len(G.solved_problems(good, "S", -14.0)), 1)
        self.assertEqual(len(G.solved_problems(good, "other", -15.0)), 1)
        self.assertEqual(len(G.solved_problems(dict(good, limiter={**G.LIMITER, "release_ms": 50}), "S", -15.0)), 1)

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
        for want in (f'LATENTS_SHA256: String = "{latents["sha256"]}"', "GENERATED by scripts/voice-roster/gains.py",
                     "after the chain"):
            self.assertTrue(want in kt, want)


if __name__ == "__main__":
    unittest.main()
