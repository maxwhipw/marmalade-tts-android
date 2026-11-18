"""The voice roster's loudness numbers (#225). The summary tests run anywhere; the measuring tests
need numpy, scipy and pyloudnorm (the heavy-work box's venv) and skip without them."""
import importlib.util
import math
import sys
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
import loudness as L  # noqa: E402

HAVE_DSP = all(importlib.util.find_spec(m) for m in ("numpy", "scipy", "pyloudnorm"))


class SummaryTest(unittest.TestCase):
    def test_pair_is_median_lufs_and_highest_true_peak(self):
        takes = [{"lufs": -20.0, "true_peak": -3.0}, {"lufs": -24.0, "true_peak": -0.5}, {"lufs": -21.0, "true_peak": -2.0}]
        self.assertEqual(L.pair_loudness(takes), {"lufs": -21.0, "true_peak": -0.5, "measured": 3, "of": 3})

    def test_silent_take_is_left_out_of_the_median(self):
        r = L.pair_loudness([{"lufs": None, "true_peak": None}, {"lufs": -20.0, "true_peak": -4.0},
                             {"lufs": -22.0, "true_peak": -5.0}])
        self.assertEqual((r["lufs"], r["measured"], r["of"]), (-21.0, 2, 3))
        self.assertIsNone(L.pair_loudness([{"lufs": None, "true_peak": None}])["lufs"])

    def test_spread_per_engine(self):
        pairs = [{"voice": v, "engine": "en", "offered": off, "loudness": {"lufs": x, "true_peak": tp}}
                 for v, x, tp, off in (("a", -18.0, -0.5, True), ("b", -22.0, -3.0, True),
                                       ("c", -26.0, -6.0, False), ("d", -20.0, -2.0, True))]
        pairs.append({"voice": "e", "engine": "en", "offered": True})            # not measured
        s = L.summarise(pairs, ["en", "de"])
        a = s["engines"]["en"]["all"]
        self.assertEqual((a["voices"], a["median"], a["range"]), (4, -21.0, 8.0))
        self.assertEqual((a["min"]["voice"], a["max"]["voice"]), ("c", "a"))
        self.assertEqual(a["max_true_peak"], {"voice": "a", "dbtp": -0.5})
        self.assertEqual(a["over_ceiling"], 1)
        self.assertAlmostEqual(a["p10"], -24.8)
        self.assertEqual(s["engines"]["en"]["offered"]["voices"], 3)
        self.assertIsNone(s["engines"]["de"]["all"])
        self.assertEqual(s["voices"]["c"]["en"]["offered"], False)
        self.assertNotIn("e", s["voices"])


@unittest.skipUnless(HAVE_DSP, "needs numpy, scipy and pyloudnorm")
class MeasureTest(unittest.TestCase):
    def tone(self, amp, sr=24_000, seconds=5.0, f=997.0, phase=0.0):
        """A sine with 50 ms raised-cosine ends (like the renders' fade): an abrupt start rings in the
        oversampler and reads ~0.1 dB high."""
        import numpy as np
        t = np.arange(int(sr * seconds)) / sr
        x = amp * np.sin(2 * np.pi * f * t + phase)
        n = int(0.05 * sr)
        w = 0.5 - 0.5 * np.cos(np.pi * np.arange(n) / n)
        x[:n] *= w
        x[-n:] *= w[::-1]
        return x.astype(np.float32)

    def test_full_scale_sine_reads_minus_3_lufs(self):
        # BS.1770's calibration: a full-scale 997 Hz sine reads -3.01 LUFS (the app's PocketReferenceTest uses it too).
        # pyloudnorm 0.2.0 reads it -3.05 at 48 kHz and -3.06 at 24 kHz: 0.05 dB, far below the voices' spread.
        self.assertAlmostEqual(L.measure_pcm(self.tone(1.0), 24_000)["lufs"], -3.01, delta=0.1)
        self.assertAlmostEqual(L.measure_pcm(self.tone(10 ** (-20 / 20)), 24_000)["lufs"], -23.01, delta=0.1)

    def test_true_peak_finds_the_peak_between_samples(self):
        # A sine at a quarter of the rate, 45 degrees off: every sample sits at 0.707 of the real peak.
        x = self.tone(0.5, f=6_000.0, phase=math.pi / 4)
        m = L.measure_pcm(x, 24_000)
        self.assertAlmostEqual(m["sample_peak"], L.db(0.5 * math.sqrt(0.5)), delta=0.05)
        self.assertAlmostEqual(m["true_peak"], L.db(0.5), delta=0.05)

    def test_silence_has_no_loudness(self):
        import numpy as np
        m = L.measure_pcm(np.zeros(24_000 * 2, np.float32), 24_000)
        self.assertIsNone(m["lufs"])
        self.assertIsNone(m["true_peak"])


if __name__ == "__main__":
    unittest.main()
