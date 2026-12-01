"""make_voice_cache.py resamples a clip exactly like the app's PocketAudio did (#185).

Library clips come at 16, 22.05, 24, 32, 44.1 and 48 kHz. The golden values below
were shared with the app's PocketReferenceTest until #241 removed the app's
encode path (PocketAudio, SincResampler.kaiserBest): this port is now the only
one, and the table keeps the APK's latents (build_latents.py) reproducible.

python3 -m unittest discover scripts/pocket-bundle   (needs numpy; onnxruntime isn't used)
"""
import io, math, sys, tempfile, types, unittest, unittest.mock, wave
from pathlib import Path

import numpy as np

sys.modules.setdefault("onnxruntime", types.ModuleType("onnxruntime"))
sys.path.insert(0, str(Path(__file__).resolve().parent))
import make_voice_cache  # noqa: E402
from make_voice_cache import preprocess, refuse_reason, resample  # noqa: E402

SPEC = {"sample_rate": 24000, "samples_per_frame": 1920}

# rate -> (output length, {index: value}). Made by this port of the app's former
# SincResampler.kaiserBest (#229), which matched it to the bit until #241 removed it.
GOLDEN = {
    48000: (48, {1: 0.8784934282302856, 5: 0.14468106627464294, 13: 0.9490928053855896, 24: 0.38648521900177, 47: -0.40612897276878357}),
    44100: (53, {1: 0.8542781472206116, 5: 0.18709929287433624, 13: 0.3775758445262909, 26: 0.2435661405324936, 52: 0.40542072057724}),
    32000: (72, {1: 0.8773618340492249, 5: 0.40492889285087585, 13: -0.4707912802696228, 36: 0.6442134976387024, 71: 0.233515202999115}),
    22050: (105, {1: 0.699871301651001, 5: 0.5261390209197998, 13: -0.008192122913897038, 52: 0.5210666656494141, 104: 0.6670188903808594}),
    16000: (144, {1: 0.19428610801696777, 5: 0.7831565141677856, 13: 0.24712586402893066, 72: 0.8713847398757935, 143: 0.8655011057853699}),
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

    def test_a_tone_keeps_its_level_and_what_24_khz_cannot_hold_is_dropped(self):
        """The #229 fix: 9 kHz passes at full level from a 32 kHz clip (linear interpolation lost
        about 1.5 dB there), and 14 kHz, past 24 kHz's Nyquist, no longer folds back to 10 kHz."""
        def level_db(freq):
            x = (0.5 * np.sin(2 * np.pi * freq * np.arange(32000) / 32000)).astype(np.float32)
            y = resample(x, 32000, 24000)[2000:-2000].astype(np.float64)
            return 20 * np.log10(np.sqrt(np.mean(y ** 2)) / (0.5 / np.sqrt(2)))
        self.assertAlmostEqual(level_db(9000), 0.0, delta=0.01)
        self.assertLess(level_db(14000), -130)

    def test_24_khz_is_untouched(self):
        pcm = ramp()
        self.assertIs(resample(pcm, 24000, 24000), pcm)


class PreprocessTest(unittest.TestCase):
    """A clip's frame count (its .emb size) depends on its length, not its rate."""

    def test_every_library_rate_gives_the_same_frames_for_the_same_length(self):
        with tempfile.TemporaryDirectory() as tmp:
            for rate in (16000, 22050, 24000, 32000, 44100, 48000):
                wav = Path(tmp) / f"{rate}.wav"
                write_wav(wav, rate, 9.5)
                pcm = preprocess(wav, SPEC)
                self.assertLessEqual(abs(len(pcm) - 9.5 * 24000), 1, rate)
                self.assertEqual(math.ceil(len(pcm) / SPEC["samples_per_frame"]), 119, rate)


class NeverShipsTest(unittest.TestCase):
    """#305: the .emb files never go into a bundle, a release staging directory or an app checkout."""

    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        self.bundle = self.root / "staging" / "pocket-tts-ja"
        (self.bundle / "voices").mkdir(parents=True)
        (self.bundle / "bundle.json").write_text("{}")

    def test_a_directory_of_its_own_is_fine(self):
        self.assertIsNone(refuse_reason(self.root / "embs", self.bundle))      # not made yet
        (self.root / "embs").mkdir()
        (self.root / "embs" / "alba.emb").write_bytes(b"")
        self.assertIsNone(refuse_reason(self.root / "embs", self.bundle))      # a rerun

    def test_the_bundle_and_anything_under_it_are_refused(self):
        for out in (self.bundle, self.bundle / "voice_cache", self.bundle / "voices" / "x"):
            self.assertIn("inside the bundle", refuse_reason(out, self.bundle), out)

    def test_another_bundle_is_refused(self):
        other = self.root / "out" / "pocket-tts-de"
        other.mkdir(parents=True)
        (other / "bundle.json").write_text("{}")
        self.assertIn("under a bundle", refuse_reason(other / "voice_cache", self.bundle))

    def test_a_staging_directory_is_refused(self):
        staging = self.bundle.parent
        (staging / "pocket-tts-ja-v2026_11c.tar.gz").write_bytes(b"")
        self.assertIn("more than .emb files", refuse_reason(staging, self.bundle))

    def test_a_new_directory_in_a_staging_directory_is_refused(self):
        # Beside a bundle dir (run.sh's $OUT after ft) or an archive.
        self.assertIn("holds bundles or archives", refuse_reason(self.bundle.parent / "embs", self.bundle))
        other = self.root / "upload"
        other.mkdir()
        (other / "pocket-tts-de-v2026_11c.tar.gz").write_bytes(b"")
        self.assertIn("holds bundles or archives", refuse_reason(other / "embs", self.bundle))

    def test_an_app_checkout_is_refused(self):
        repo = self.root / "checkout"
        (repo / "app" / "src" / "main" / "assets").mkdir(parents=True)
        for out in (repo / "app" / "src" / "main" / "assets" / "voices", repo / "build" / "embs"):
            self.assertIn("app checkout", refuse_reason(out, self.bundle), out)
        # This checkout too: nothing written under it can reach the APK.
        self.assertIn("app checkout", refuse_reason(Path(__file__).resolve().parent / "embs", self.bundle))

    def test_main_refuses_before_it_loads_anything(self):
        argv = ["make_voice_cache.py", str(self.bundle), "--out", str(self.bundle / "voice_cache")]
        with unittest.mock.patch.object(sys, "argv", argv), \
                unittest.mock.patch("sys.stderr", new_callable=io.StringIO) as err:
            with self.assertRaises(SystemExit) as stop:
                make_voice_cache.main()
        self.assertIn("refusing to write", str(stop.exception.code))
        self.assertIn("must never ship", err.getvalue())
        self.assertFalse((self.bundle / "voice_cache").exists())


if __name__ == "__main__":
    unittest.main()
