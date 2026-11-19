"""same_words.py (plan, text rules) and same_words_remote.py's pure parts (#231)."""
import json
import sys
import tempfile
import unittest
from pathlib import Path

import numpy as np

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
import same_words as SW  # noqa: E402
import same_words_remote as R  # noqa: E402

ENGINES = {i: {"id": i, "label": f"Pocket {i}", "sha256": "0" * 64} for i in ("en", "de", "ja")}


def plan_entry(lang="en", text=None, reading=None, skipped=None, held_out=False, engine="en"):
    return {"key": "v", "lang": lang, "engine": engine, "skipped": skipped,
            "original": {"path": "x.wav", "held_out": held_out, "text": text, "text_source": "dataset" if text else None,
                         "reading": reading}}


class GroupingTest(unittest.TestCase):
    def test_lab_grouping(self):
        self.assertEqual(SW.app_native({"language": "en", "region": "DE"}), "de")
        self.assertEqual(SW.app_native({"language": "en", "region": "US"}), "en")
        self.assertEqual(SW.app_native({"language": "bg", "region": "BG"}), "bg")

    def test_engine_falls_back_to_english_labelled(self):
        eng, native = SW.engine_for("bg", ENGINES)
        self.assertEqual((eng["id"], native), ("en", False))
        self.assertIn("no Bulgarian model", SW.engine_note(eng, "bg", native))
        self.assertIn("accent group", SW.engine_note(eng, "x-in-en", False))
        self.assertEqual(SW.engine_note(ENGINES["de"], "de", True), "Pocket de")


class HeldOutTest(unittest.TestCase):
    def test_tsv(self):
        with tempfile.TemporaryDirectory() as d:
            p = Path(d) / "heldout.tsv"
            p.write_text("# comment\nkey\tpath\ttranscript\ttranscript_source\tutterance_id\tsha256\tskip\n"
                         "kerstin\tbuild-host:~/x/k2.wav\tHallo Welt.\tdataset transcript\tu2\tab\t\n"
                         "aiste\t\t\t\t\t\tneeds a 4 GB download\n")
            rows = SW.read_heldout(p)
        o = SW.heldout_original(rows["kerstin"])
        self.assertEqual((o["path"], o["text"], o["utterance"], o["held_out"]), ("build-host:~/x/k2.wav", "Hallo Welt.", "u2", True))
        self.assertIsNone(SW.heldout_original(rows["aiste"]))
        self.assertEqual(SW.heldout_skip_note(rows["aiste"]), "needs a 4 GB download")
        self.assertEqual(SW.read_heldout(Path("/nonexistent/heldout.tsv")), {})

    def test_override_back_to_same_clip(self):
        e = {"key": "k", "skipped": None, "voice": {"clip": {"path": "ref.wav", "sha256": "s"}},
             "original": {"path": "other.wav", "held_out": True, "text": "x", "source": "other"}}
        SW.apply_overrides(e, {"same_clip": "held-out take is a different speaker"})
        self.assertEqual((e["original"]["path"], e["original"]["held_out"], e["original"]["text"]), ("ref.wav", False, None))
        SW.apply_overrides(e, {"text": "fixed words"})
        self.assertEqual((e["original"]["text"], e["original"]["text_source"]), ("fixed words", "hand-corrected transcript"))


class TextTest(unittest.TestCase):
    def test_dataset_text_wins(self):
        self.assertEqual(SW.resolve_text(plan_entry(text="Hallo."), {})[:2], ("Hallo.", "dataset"))

    def test_waits_for_asr(self):
        self.assertEqual(SW.resolve_text(plan_entry(), {}), (None, None, None, None))

    def test_asr_text_and_unintelligible(self):
        ok = {"whisper": {"text": " Hello there. ", "avg_logprob": -0.3, "no_speech_prob": 0.01}}
        self.assertEqual(SW.resolve_text(plan_entry(), ok)[:2], ("Hello there.", "Whisper large-v3 (ASR)"))
        bad = {"whisper": {"text": "uh", "avg_logprob": -1.4, "no_speech_prob": 0.1}}
        self.assertTrue(SW.resolve_text(plan_entry(), bad)[3].startswith("unintelligible"))
        self.assertTrue(SW.resolve_text(plan_entry(), {"whisper": {"text": ""}})[3].startswith("unintelligible"))

    def test_no_asr_language(self):
        self.assertIn("Irish", SW.resolve_text(plan_entry(lang="ga"), {})[3])
        self.assertEqual(SW.resolve_text(plan_entry(lang="ga", text="Dia duit."), {})[0], "Dia duit.")

    def test_japanese_reading_from_kana_whisper(self):
        asr = {"whisper": {"text": "今日は。", "avg_logprob": -0.2, "no_speech_prob": 0.0}, "kana": {"text": "キョーワ"}}
        self.assertEqual(SW.resolve_text(plan_entry(lang="ja", engine="ja"), asr)[2], "キョーワ")
        self.assertEqual(SW.resolve_text(plan_entry(lang="ja", reading="キョウハ", engine="ja"), asr)[2], "キョウハ")

    def test_skipped_passes_through(self):
        self.assertEqual(SW.resolve_text(plan_entry(skipped="no clip"), {})[3], "no clip")

    def test_model_text(self):
        self.assertEqual(SW.model_text("今日は、晴れ。", "ja"), "今日は,晴れ.")
        self.assertEqual(SW.model_text("आज मौसम अच्छा है।", "hi"), "आज मौसम अच्छा है")
        self.assertEqual(SW.model_text(" Two  spaces\n", "en"), "Two spaces")
        self.assertEqual(SW.warnings_for("In 1920 we paid $5"), ["digits", "symbols"])

    def test_asr_models(self):
        self.assertEqual(SW.asr_models("ja"), ["whisper", "kana"])
        self.assertEqual(SW.asr_models("ga"), [])
        self.assertEqual(SW.asr_models("lt"), ["whisper"])


class PlanTest(unittest.TestCase):
    """build() against this checkout's voices and a minimal lab folder."""

    def test_build(self):
        with tempfile.TemporaryDirectory() as d:
            lab = Path(d)
            (lab / "native-voices-lab").mkdir()
            (lab / "native-voices-lab/donors.json").write_text(json.dumps(
                {"donors": [{"key": "nobody_here", "name": "N", "native": "x-unknown"}]}))
            (lab / "take.wav").write_bytes(b"RIFF-not-really")
            (lab / "native-voices-lab/characters.json").write_text(json.dumps(
                {"chars": [{"key": "max-c1", "name": "C1", "native": "ja", "audio": {"original": "take.wav"}}]}))
            plan = SW.build(lab, SW.LIBRARY, Path(d) / "none.tsv", Path(d) / "none.json", "~/w/inputs")
        by = {e["key"]: e for e in plan["voices"]}
        self.assertFalse(SW.OFF_PAGE & set(by))
        self.assertEqual(by["nobody_here"]["skipped"], "no clip on record (no data-curator manifest)")
        c = by["max-c1"]
        self.assertEqual((c["engine"], c["voice"]["clip"]["path"], c["original"]["held_out"]), ("ja", "~/w/inputs/max-c1.wav", False))
        self.assertEqual(plan["temperature"], 0.3)
        self.assertNotIn("en-small", [e["id"] for e in plan["engines"]])
        app = [e for e in plan["voices"] if e["group"] == "app"]
        self.assertTrue(app and all(e["voice"]["latent"] or e["voice"]["clip"] or e["skipped"] for e in app))


class SweepTest(unittest.TestCase):
    def test_spanish_natives_only(self):
        self.assertEqual(SW.sweep_sets("es"), ["spanish"])
        self.assertEqual(SW.sweep_sets("en"), [])
        e = SW.entry("k", "app", "K", "es", "es", {}, {**ENGINES, "es": {"id": "es", "label": "Pocket es"}}, None,
                     sets=SW.sweep_sets("es"))
        self.assertEqual(e["temperatures"], [0.3, 0.5, 0.7, 1.0])
        self.assertEqual(SW.entry("k", "app", "K", "de", "de", {}, ENGINES, None)["temperatures"], [0.3])


class RemotePureTest(unittest.TestCase):
    def test_f0_of_a_voiced_tone(self):
        sr = 16000
        t = np.arange(2 * sr) / sr
        for hz in (110.0, 220.0):
            pcm = sum(np.sin(2 * np.pi * hz * k * t) / k for k in (1, 2, 3)).astype(np.float32)
            pcm = np.concatenate([np.zeros(sr // 4, np.float32), pcm, np.zeros(sr // 4, np.float32)])
            self.assertAlmostEqual(R.f0_stats(pcm)["median_hz"], hz, delta=hz * 0.02)
        self.assertIsNone(R.f0_stats(np.zeros(100, np.float32))["median_hz"])

    def test_semitones(self):
        self.assertEqual(R.semitones(220.0, 110.0), 12.0)
        self.assertIsNone(R.semitones(None, 110.0))

    def test_sweep_summary(self):
        def clone(t, ecapa, shift):
            return {"temperature": t, "scores": {"ecapa": ecapa, "wer": 0.1, "wer_metric": "wer", "duration_ratio": 1.0,
                                                 "f0_shift_semitones": shift}}
        row = {"group": "app", "skipped": None, "original": {"held_out": False},
               "scores": clone(0.3, 0.7, 0.5)["scores"], "clones": [clone(0.3, 0.7, 0.5), clone(1.0, 0.5, 2.0)]}
        s = R.summarise({"a": row})["spanish_sweep"]
        self.assertEqual((s["0.3"]["median_ecapa"], s["1.0"]["median_f0_shift_semitones"]), (0.7, 2.0))

    def test_speech_seconds_trims_silence(self):
        sr = 16000
        tone = 0.5 * np.sin(np.linspace(0, 2 * np.pi * 220, sr)).astype(np.float32)
        pcm = np.concatenate([np.zeros(sr // 2, np.float32), tone, np.zeros(sr, np.float32)])
        self.assertAlmostEqual(R.speech_seconds(pcm, sr), 1.0, delta=0.03)

    def test_text_error(self):
        self.assertEqual(R.text_error("en", "hello there", None, "Hello, there!"), (0.0, "wer"))
        self.assertEqual(R.text_error("ja", "今日", "キョー", "きょう")[1], "kana-cer")
        self.assertEqual(R.text_error("ja", "今日", None, "きょう"), (None, None))

    def test_summarise(self):
        def row(group, held, ecapa, wer, metric="wer"):
            return {"group": group, "skipped": None, "original": {"held_out": held},
                    "scores": {"ecapa": ecapa, "wer": wer, "wer_metric": metric, "duration_ratio": 1.0}}
        res = {"a": row("app", True, 0.6, 0.1), "b": row("app", False, 0.8, 0.0), "c": row("character", False, 0.7, 0.2, "kana-cer"),
               "d": {"group": "donor", "skipped": "unintelligible", "original": {"held_out": False}}}
        s = R.summarise(res)
        self.assertEqual(s["app"]["held_out"]["median_ecapa"], 0.6)
        self.assertEqual(s["all"]["same_clip"]["n"], 2)
        self.assertEqual(s["character"]["same_clip"]["median_kana_cer"], 0.2)
        self.assertEqual((s["donor"]["voices"], s["donor"]["skipped"]), (1, 1))


if __name__ == "__main__":
    unittest.main()
