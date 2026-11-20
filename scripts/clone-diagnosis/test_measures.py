"""The #239 measures on cases with known answers: python3 -m unittest discover scripts/clone-diagnosis"""
import sys
import unittest
from pathlib import Path

import numpy as np

sys.path.insert(0, str(Path(__file__).resolve().parent))
from pull import engine_stats, unit  # noqa: E402
from weights import space_stats  # noqa: E402


def voices(n=12, d=16, seed=0):
    rng = np.random.default_rng(seed)
    clips = {f"v{i}": unit(rng.normal(size=d)) for i in range(n)}
    genders = {k: ("female" if i % 2 else "male") for i, k in enumerate(clips)}
    return clips, genders


class EngineStats(unittest.TestCase):
    def test_perfect_clone_keeps_everything(self):
        clips, g = voices()
        s = engine_stats(clips, dict(clips), g)
        self.assertAlmostEqual(s["keep"], 1.0, places=6)
        self.assertAlmostEqual(s["r2"], 1.0, places=6)
        self.assertAlmostEqual(s["own"], 1.0, places=6)
        self.assertAlmostEqual(s["alike"], s["clips_alike"], places=6)

    def test_one_voice_for_everyone_keeps_nothing(self):
        clips, g = voices()
        same = unit(np.ones(16))
        s = engine_stats(clips, {k: same for k in clips}, g)
        self.assertAlmostEqual(s["keep"], 0.0, places=6)
        self.assertAlmostEqual(s["alike"], 1.0, places=6)
        self.assertAlmostEqual(s["to_mean"], 1.0, places=6)

    def test_halfway_to_the_mean_keeps_half(self):
        clips, g = voices()
        mean = np.mean(list(clips.values()), 0)
        s = engine_stats(clips, {k: mean + 0.5 * (c - mean) for k, c in clips.items()}, g)
        self.assertAlmostEqual(s["keep"], 0.5, places=6)
        self.assertAlmostEqual(s["spread"], 0.5, places=6)


class SpaceStats(unittest.TestCase):
    def test_separated_voices_against_merged_ones(self):
        rng = np.random.default_rng(1)
        centres = rng.normal(size=(8, 32)) * 3
        apart = [c + rng.normal(size=(50, 32)) for c in centres]
        merged = [rng.normal(size=(50, 32)) + 10 for _ in centres]
        a, m = space_stats(apart), space_stats(merged)
        self.assertGreater(a["fisher"], 5 * m["fisher"])
        self.assertGreater(a["contrast"], m["contrast"])
        self.assertLess(a["mean_cos"], m["mean_cos"])


if __name__ == "__main__":
    unittest.main()
