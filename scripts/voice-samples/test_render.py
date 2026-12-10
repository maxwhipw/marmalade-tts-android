"""render.py's silence trim (#204) and its prune (#259).

python3 -m unittest discover scripts/voice-samples
"""
import argparse
import hashlib
import json
import sys
import tempfile
import unittest
import wave
from pathlib import Path
from unittest import mock

import numpy as np

sys.path.insert(0, str(Path(__file__).resolve().parent))
import render  # noqa: E402
from render import clip_languages, left_the_app, load_config, off_language, only_voice_keys, peak_dbfs, retired_keys, short_takes, trim_bounds, wav_name, withheld  # noqa: E402

RATE = 24_000
CFG = load_config()["trim"]


def pcm(*parts):
    """(seconds, amplitude) parts of a tone, as 16-bit PCM bytes."""
    x = np.concatenate([a * np.sin(np.arange(int(s * RATE)) * 0.1) for s, a in parts])
    return (x * 32767).astype("<i2").tobytes()


class TrimTest(unittest.TestCase):

    def test_cuts_edge_silence_keeping_lead_and_tail(self):
        start, end = trim_bounds(pcm((0.5, 0), (1.0, 0.5), (0.7, 0)), RATE, CFG)
        self.assertEqual(start, int(0.5 * RATE) - RATE * CFG["leadMs"] // 1000)
        self.assertEqual(end, int(1.5 * RATE) + RATE * CFG["tailMs"] // 1000)

    def test_a_quiet_word_inside_is_kept(self):
        start, end = trim_bounds(pcm((0.2, 0), (0.5, 0.5), (0.3, 0), (0.3, 0.05), (0.2, 0)), RATE, CFG)
        self.assertGreaterEqual(end, int(1.3 * RATE))

    def test_never_cuts_outside_the_clip(self):
        start, end = trim_bounds(pcm((1.0, 0.5)), RATE, CFG)
        self.assertEqual((start, end), (0, RATE))

    def test_silence_is_left_alone(self):
        self.assertEqual(trim_bounds(pcm((1.0, 0)), RATE, CFG), (0, RATE))

    def test_a_blip_after_a_long_silence_is_not_speech(self):
        start, end = trim_bounds(pcm((0.2, 0), (1.0, 0.5), (0.5, 0), (0.8, 0.5), (2.0, 0), (0.1, 0.5), (0.3, 0)), RATE, CFG)
        self.assertEqual(end, int(2.5 * RATE) + RATE * CFG["tailMs"] // 1000)

    def test_a_second_sentence_after_a_long_pause_is_kept(self):
        start, end = trim_bounds(pcm((0.2, 0), (0.9, 0.5), (1.5, 0), (1.2, 0.5), (0.4, 0)), RATE, CFG)
        self.assertEqual(end, int(3.8 * RATE) + RATE * CFG["tailMs"] // 1000)

    def test_a_take_much_shorter_than_its_engines_others_is_flagged(self):
        samples = {f"e:{i}": {"durationMs": 3000} for i in range(5)} | {"e:half": {"durationMs": 900}, "f:only": {"durationMs": 900}}
        self.assertEqual(short_takes(samples, CFG["minShareOfMedian"]), [("e:half", 900)])

    def test_a_near_silent_take_is_caught(self):
        self.assertLess(peak_dbfs(pcm((1.0, 0.003)), RATE, CFG), CFG["minPeakDbfs"])
        self.assertGreater(peak_dbfs(pcm((1.0, 0.2)), RATE, CFG), CFG["minPeakDbfs"])

    def test_withheld_pocket_voices_are_caught(self):
        self.assertEqual(withheld(["pocket-tts-ja:ritsu", "pocket-tts-de:jenny", "pocket-tts-de:mary", "kitten:jenny"]),
                         ["pocket-tts-ja:ritsu", "pocket-tts-de:jenny"])
        # #274: the voices Max hasn't cleared are withheld, so prune drops their clips.
        self.assertEqual(withheld(["pocket-tts-fr:siwis", "pocket-tts-fr:estelle", "pocket-tts-pt:edresson", "pocket-tts-ja:fm44"]),
                         ["pocket-tts-fr:siwis", "pocket-tts-pt:edresson", "pocket-tts-ja:fm44"])

    def test_wav_name(self):
        self.assertEqual(wav_name("pocket-tts-es/mary.opus"), "pocket-tts-es/mary.wav")



class PruneTest(unittest.TestCase):

    LANGS = {"rita": "es", "mary": "en", "kurage": "ja", "dimitar": "bg"}

    def test_drops_a_voice_off_its_engines_language_only(self):
        ids = ["pocket-tts-en-v2026_04:mary", "pocket-tts-en-v2026_04:rita", "pocket-tts-es:rita", "pocket-tts-de:mary",
               "pocket-tts-ja:kurage", "pocket-tts-ja:dimitar", "vits-marmalade-v1:zh-chaowen-medium#0"]
        self.assertEqual(off_language(ids, self.LANGS),
                         ["pocket-tts-en-v2026_04:rita", "pocket-tts-de:mary", "pocket-tts-ja:dimitar"])

    def test_drops_a_voice_its_language_holds_back(self):
        # #261: German offers only Thorsten in 2.0.0.
        langs = {"thorsten": "de", "kerstin": "de", "rita": "es"}
        ids = ["pocket-tts-de:thorsten", "pocket-tts-de:kerstin", "pocket-tts-es:rita"]
        self.assertEqual(off_language(ids, langs, {"de": {"thorsten"}}), ["pocket-tts-de:kerstin"])
        self.assertEqual(only_voice_keys(), {"de": {"thorsten"}})

    def test_drops_a_voice_that_left_the_app_on_every_engine(self):
        # #269: Mary and Stephen are config.json `retired`; their clips go wherever they were.
        ids = ["pocket-tts-en-v2026_04:mary", "pocket-tts-en-v2026_04:alba", "pocket-tts-de:stephen", "vits-marmalade-v1:mary"]
        self.assertEqual(left_the_app(ids, {"mary", "stephen"}), ["pocket-tts-en-v2026_04:mary", "pocket-tts-de:stephen"])
        self.assertEqual(retired_keys(), {"mary", "stephen"})

    def test_stops_on_a_pocket_voice_with_no_language(self):
        with self.assertRaises(SystemExit):
            off_language(["pocket-tts-fr:nobody"], self.LANGS)

    def test_the_repo_knows_every_kept_voice_language(self):
        langs = clip_languages()
        self.assertEqual(langs["alba"], "en")
        self.assertEqual(langs["kurage"], "ja")
        self.assertEqual(langs["rita"], "es")


class EncodeOnlyTest(unittest.TestCase):
    """encode --only (#283): new voices join the existing clips, which stay byte for byte."""

    def test_adds_the_listed_voices_and_keeps_every_other_file_and_row(self):
        tmp = Path(tempfile.mkdtemp())
        self.addCleanup(__import__("shutil").rmtree, tmp)
        wavs, assets = tmp / "run", tmp / "assets"
        (assets / "pocket-tts-en-v2026_04").mkdir(parents=True)
        old_clip = assets / "pocket-tts-en-v2026_04/alba.opus"
        old_clip.write_bytes(b"alba's take")
        cfg = load_config()
        old_row = {"file": "pocket-tts-en-v2026_04/alba.opus", "text": "Hello, I'm Alba.", "durationMs": 1200,
                   "sha256": hashlib.sha256(b"alba's take").hexdigest(), "headCutMs": 0, "bytes": 11,
                   "watermark": {"frames": 1.0, "bits": 16}}
        (assets / "manifest.json").write_text(json.dumps(
            {"version": 1, "trim": cfg["trim"], "opus": cfg["opus"], "samples": {"pocket-tts-en-v2026_04:alba": old_row}}))
        voices = [{"id": f"pocket-tts-en-v2026_04:{k}", "file": f"pocket-tts-en-v2026_04/{k}.opus", "text": f"Hello, I'm {k}."}
                  for k in ("alba", "robert")]
        (wavs / "pocket-tts-en-v2026_04").mkdir(parents=True)
        (wavs / "voices.json").write_text(json.dumps(voices))
        with wave.open(str(wavs / "pocket-tts-en-v2026_04/robert.wav"), "wb") as w:
            w.setnchannels(1), w.setsampwidth(2), w.setframerate(RATE)
            w.writeframes(pcm((0.2, 0), (1.0, 0.5), (0.2, 0)))
        with mock.patch.object(render, "Detector", lambda path: (lambda x: (1.0, 16))), \
                mock.patch.object(render, "decode16k", lambda path: None), \
                mock.patch.object(render, "decode48k", lambda path: None), \
                mock.patch.object(render, "solve_level", lambda x, target: (1.5, -20.0, -15.0)), \
                mock.patch.object(render, "to_opus", lambda data, rate, dest, opus: Path(dest).write_bytes(b"robert")):
            render.encode(argparse.Namespace(wavs=str(wavs), assets=str(assets), detector="d", only="robert"), cfg)
        manifest = json.loads((assets / "manifest.json").read_text())
        self.assertEqual(old_clip.read_bytes(), b"alba's take")
        # Every clip's playback gain is solved again (#330); nothing else in the kept row changes.
        self.assertEqual(manifest["samples"]["pocket-tts-en-v2026_04:alba"], {**old_row, "gainDb": 1.5, "lufs": -20.0, "lufsPlayed": -15.0})
        self.assertEqual(manifest["level"]["targetLufs"], render.app_target_lufs())
        self.assertEqual(manifest["samples"]["pocket-tts-en-v2026_04:robert"]["sha256"], hashlib.sha256(b"robert").hexdigest())
        self.assertEqual((assets / "pocket-tts-en-v2026_04/robert.opus").read_bytes(), b"robert")


class LevelTest(unittest.TestCase):
    """#330: each clip's playback gain, solved to live speech's level through the app's preview chain."""

    def test_reads_the_apps_target(self):
        kt = Path(tempfile.mkdtemp()) / "PocketVoiceGainData.kt"
        self.addCleanup(__import__("shutil").rmtree, kt.parent)
        kt.write_text("    const val TARGET_LUFS: Float = -16.5f\n")
        self.assertEqual(render.app_target_lufs(kt), -16.5)
        self.assertIsInstance(render.app_target_lufs(), float)

    @unittest.skipUnless(__import__("importlib").util.find_spec("pyloudnorm"), "needs pyloudnorm")
    def test_a_quiet_clip_is_brought_to_the_target(self):
        sys.path.insert(0, str(Path(__file__).resolve().parent.parent / "voice-roster"))
        t = np.arange(render.PLAY_RATE) / render.PLAY_RATE
        x = (0.03 * np.sin(2 * np.pi * 220 * t) * (1 + np.sin(2 * np.pi * 3 * t))).astype(np.float32).astype(np.float64)
        gain, own, played = render.solve_level(x, -15.0)
        self.assertLess(own, -25)
        self.assertGreater(gain, 8)
        self.assertLessEqual(abs(played - -15.0), 0.1)


if __name__ == "__main__":
    unittest.main()
