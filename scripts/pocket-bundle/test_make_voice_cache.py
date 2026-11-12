"""make_voice_cache.py resamples a clip exactly like the app's PocketAudio (#185).

Library clips come at 16, 22.05, 24, 44.1 and 48 kHz. The golden values below
are shared with PocketReferenceTest.resampleMatchesTheBundleBuilder (Kotlin):
if either side's resampler changes, one of the two tests fails, so embeddings
built here keep matching what a phone would encode.

python3 -m unittest discover scripts/pocket-bundle   (needs numpy; onnxruntime isn't used)
"""
import math, sys, tempfile, types, unittest, wave
from pathlib import Path

import numpy as np

sys.modules.setdefault("onnxruntime", types.ModuleType("onnxruntime"))
sys.path.insert(0, str(Path(__file__).resolve().parent))
from make_voice_cache import preprocess, resample  # noqa: E402

SPEC = {"sample_rate": 24000, "samples_per_frame": 1920}

# rate -> (output length, {index: value}); PocketReferenceTest holds the same table.
GOLDEN = {
    48000: (48, {1: 0.78849995, 5: 0.1085, 13: 0.74950004, 24: 0.88049996, 47: -0.027999997}),
    44100: (52, {1: 0.84481245, 5: 0.22006251, 13: 0.74645, 26: 0.4918999, 51: -0.9615625}),
    22050: (104, {1: 0.760325, 5: 0.6105312, 13: -0.01421875, 52: 0.4918999, 103: 0.22347507}),
    16000: (144, {1: 0.27733338, 5: 0.7176666, 13: 0.26433334, 72: 0.923, 143: 0.92999995}),
}


def ramp():
    """96 samples in [-1, 1], exact in float32 on both sides: ((i * 7919) % 2001 - 1000) / 1000f."""
    i = np.arange(96)
    return ((i * 7919) % 2001 - 1000).astype(np.float32) / np.float32(1000)


def write_wav(path, rate, seconds):
    n = int(rate * seconds)
    pcm = (np.sin(np.arange(n) * 2 * np.pi * 220 / rate) * 16000).astype("<i2")
    with wave.open(str(path), "wb") as w:
        w.setnchannels(1)
        w.setsampwidth(2)
        w.setframerate(rate)
        w.writeframes(pcm.tobytes())


class ResampleTest(unittest.TestCase):

    def test_the_golden_values_the_app_test_shares(self):
        for rate, (length, values) in GOLDEN.items():
            out = resample(ramp(), rate, 24000)
            self.assertEqual(out.dtype, np.float32)
            self.assertEqual(len(out), length, rate)
            for i, v in values.items():
                self.assertEqual(out[i], np.float32(v), f"{rate} Hz, sample {i}")

    def test_48_khz_is_the_two_to_one_average(self):
        pcm = ramp()
        np.testing.assert_array_equal(resample(pcm, 48000, 24000), (pcm[0::2] + pcm[1::2]) * np.float32(0.5))

    def test_24_khz_is_untouched(self):
        pcm = ramp()
        self.assertIs(resample(pcm, 24000, 24000), pcm)


class PreprocessTest(unittest.TestCase):
    """A clip's frame count (its .emb size) depends on its length, not its rate."""

    def test_every_library_rate_gives_the_same_frames_for_the_same_length(self):
        with tempfile.TemporaryDirectory() as tmp:
            for rate in (16000, 22050, 24000, 44100, 48000):
                wav = Path(tmp) / f"{rate}.wav"
                write_wav(wav, rate, 9.5)
                pcm = preprocess(wav, SPEC)
                self.assertLessEqual(abs(len(pcm) - 9.5 * 24000), 1, rate)
                self.assertEqual(math.ceil(len(pcm) / SPEC["samples_per_frame"]), 119, rate)


if __name__ == "__main__":
    unittest.main()
