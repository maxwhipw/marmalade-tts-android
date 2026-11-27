"""same_words.py (plan, text rules) and same_words_remote.py's export on a fake cache (#231)."""
import hashlib
import json
import sys
import tempfile
import unittest
from unittest import mock
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
import cache  # noqa: E402
import same_words as SW  # noqa: E402
import same_words_remote as R  # noqa: E402

ENGINES = {i: {"id": i, "label": f"Pocket {i}", "sha256": "0" * 64} for i in ("en", "de", "es", "ja")}


def plan_entry(lang="en", text=None, skipped=None, held_out=False, engine="en"):
    return {"key": "v", "lang": lang, "engine": engine, "skipped": skipped,
            "original": {"path": "x.wav", "held_out": held_out, "text": text, "text_source": "dataset" if text else None}}


class GroupingTest(unittest.TestCase):
    def test_lab_grouping(self):
        self.assertEqual(SW.app_native({"language": "en", "region": "DE"}), "de")
        self.assertEqual(SW.app_native({"language": "en", "region": "US"}), "en")
        self.assertEqual(SW.app_native({"language": "bg", "region": "BG"}), "bg")

    def test_engine_falls_back_to_english_labelled(self):
        eng, native = SW.engine_for("bg", ENGINES)
        self.assertEqual((eng["id"], native), ("en", False))
        self.assertIn("no Bulgarian model", SW.engine_note(eng, "bg", native))
        self.assertEqual(SW.engine_note(ENGINES["de"], "de", True), "Pocket de")

    def test_clone_engine_follows_the_words_language(self):
        # A German-accented voice (lab group de) whose original is English reads it on English Pocket.
        e = SW.entry("ramone", "app", "R", "en", "de", {}, ENGINES, None)
        self.assertEqual((e["engine"], e["engine_native"], e["native"]), ("en", True, "de"))
        # A Spanish-native donor (in the sweep) recorded in English: English Pocket, still swept.
        e = SW.entry("rafaelpazv", "donor", "R", "en", "es", {}, ENGINES, None, sets=SW.sweep_sets("es"))
        self.assertEqual((e["engine"], e["temperatures"]), ("en", list(SW.SWEEP)))
        self.assertEqual(SW.entry("k", "app", "K", "es", "es", {}, ENGINES, None)["engine"], "es")


class SweepTest(unittest.TestCase):
    def test_spanish_and_portuguese_natives_only(self):
        self.assertEqual(SW.sweep_sets("es"), ["spanish"])
        self.assertEqual(SW.sweep_sets("pt"), ["portuguese"])
        self.assertEqual(SW.sweep_sets("en"), [])
        self.assertEqual(SW.sweep_sets("ja", "kurage"), ["max-asked"])
        self.assertEqual(SW.sweep_sets("es", "kurage"), ["spanish", "max-asked"])
        self.assertEqual(SW.sweep_sets("de", "ramone"), [])

    def test_a_character_take_asks_for_the_sweep_in_characters_json(self):
        with tempfile.TemporaryDirectory() as tmp:
            (Path(tmp) / "take.wav").write_bytes(b"x")
            chars = [{"key": f"c{n}", "name": f"C{n}", "native": "ja", "audio": {"original": "take.wav"}} for n in (1, 2)]
            chars[0]["sweep"] = "max-asked"
            out = SW.character_entries(chars, tmp, "/in", ENGINES, {})
        self.assertEqual([e["sets"] for e in out], [["max-asked"], []])
        self.assertEqual(out[0]["temperatures"], list(SW.SWEEP))
        sw = SW.shortlist_sweep([SW.entry("kerstin", "app", "K", "de", "de", {}, ENGINES, None),
                                 SW.entry("kerstin~pair1", "app", "K", "de", "de", {}, ENGINES, None),
                                 SW.entry("rita", "app", "R", "es", "es", {}, ENGINES, None, sets=SW.sweep_sets("es"))],
                                {"kerstin", "rita"})
        self.assertEqual([(e["sets"], e["temperatures"]) for e in sw],
                         [(["shortlist"], list(SW.SWEEP)), ([], [0.3]), (["spanish", "shortlist"], list(SW.SWEEP))])
        e = SW.entry("k", "app", "K", "es", "es", {}, ENGINES, None, sets=SW.sweep_sets("es"))
        self.assertEqual(e["temperatures"], [0.3, 0.5, 0.7, 1.0])
        self.assertEqual(SW.entry("k", "app", "K", "de", "de", {}, ENGINES, None)["temperatures"], [0.3])


class HeldOutTest(unittest.TestCase):
    def test_tsv(self):
        with tempfile.TemporaryDirectory() as d:
            p = Path(d) / "heldout.tsv"
            p.write_text("key\tbox_path\ttranscript\ttranscript_source\tutterance_id\tsha256\tduration_s\n"
                         "kerstin\tcurator-box:~/x/k2.flac\tHallo Welt.\tdataset metadata.csv\tu2\tab\t4.1\n"
                         "alba\tcurator-box:~/x/a.wav\t\t\tu9\tcd\t6.0\n")
            rows = SW.read_heldout(p)
        o = SW.heldout_original(rows["kerstin"])
        self.assertEqual((o["path"], o["text"], o["utterance"], o["held_out"], o["sha256"]),
                         ("curator-box:~/x/k2.flac", "Hallo Welt.", "u2", True, "ab"))
        self.assertIsNone(SW.heldout_original(rows["alba"])["text"])        # empty = ASR it
        self.assertEqual(SW.read_heldout(Path("/nonexistent/heldout.tsv")), {})

    def test_skip_rows(self):
        self.assertIsNone(SW.heldout_original({"key": "a", "path": "", "skip": "big download"}))
        self.assertEqual(SW.heldout_skip_note({"skip": "big download"}), "big download")

    def test_override_back_to_same_clip(self):
        e = {"key": "k", "skipped": None, "voice": {"clip": {"path": "ref.wav", "sha256": "s"}},
             "original": {"path": "other.wav", "held_out": True, "text": "x", "source": "other"}}
        SW.apply_overrides(e, {"same_clip": "held-out take is a different speaker"})
        self.assertEqual((e["original"]["path"], e["original"]["held_out"], e["original"]["text"]), ("ref.wav", False, None))
        SW.apply_overrides(e, {"text": "fixed words"})
        self.assertEqual((e["original"]["text"], e["original"]["text_source"]), ("fixed words", "hand-corrected transcript"))


class ExcerptTest(unittest.TestCase):
    """#250: a card can play an excerpt of its original; the voice is still cloned from the whole clip."""
    X = {"end": 6.07, "cut": [3.09, 3.47], "text": "One. Two.", "note": "first two sentences"}

    def test_spans_and_key(self):
        self.assertEqual(SW.excerpt_spans(self.X), [(0.0, 3.09), (3.47, 6.07)])
        self.assertEqual(SW.excerpt_spans({"end": 2.5}), [(0.0, 2.5)])
        with self.assertRaises(ValueError):
            SW.excerpt_spans({"end": 3.0, "cut": [3.1, 3.4]})
        k = SW.excerpt_key("ref-a", self.X)
        self.assertTrue(k.startswith("ref-a-x"))
        self.assertEqual(k, SW.excerpt_key("ref-a", dict(self.X, note="other words")))   # only the cut counts
        self.assertNotEqual(k, SW.excerpt_key("ref-a", dict(self.X, end=6.2)))
        self.assertEqual(SW.excerpt_key("ref-a", None), "ref-a")

    def test_override(self):
        clip = {"path": "ref.wav", "sha256": "s"}
        e = SW.entry("k", "candidate", "K", "en", "en", {"key": "k", "latent": None, "clip": clip}, ENGINES,
                     SW.same_clip_original(clip, "reference clip"))
        SW.apply_overrides(e, {"text": "One. Two. Three.", "excerpt": self.X})
        self.assertEqual((e["original"]["text"], e["original"]["excerpt"]["cut"]), ("One. Two.", [3.09, 3.47]))
        self.assertEqual(e["voice"]["clip"], clip)                 # the voice itself doesn't change

    def test_cut(self):
        try:
            import numpy as np
            import soundfile as sf
        except ImportError:
            self.skipTest("needs numpy, soundfile (the roster's venv)")
        sr = 1000
        with tempfile.TemporaryDirectory() as d:
            src, dst = Path(d) / "a.wav", Path(d) / "b.wav"
            sf.write(str(src), np.ones(sr * 7) * 0.5, sr, subtype="FLOAT")
            R.cut_excerpt(src, dst, self.X)
            out, _ = sf.read(str(dst))
        self.assertEqual(len(out), 3090 + 2600)
        self.assertAlmostEqual(out[1000], 0.5)
        self.assertAlmostEqual(out[3089], 0.0)                    # faded out at the cut, in again after it
        self.assertAlmostEqual(out[3090], 0.0)
        self.assertAlmostEqual(out[-1], 0.0)


class TextTest(unittest.TestCase):
    def test_dataset_text_wins(self):
        self.assertEqual(SW.resolve_text(plan_entry(text="Hallo."), {}), ("Hallo.", "dataset", None))

    def test_waits_for_asr(self):
        self.assertEqual(SW.resolve_text(plan_entry(), {}), (None, None, None))

    def test_asr_text_and_unintelligible(self):
        ok = {"whisper": {"text": " Hello there. ", "avg_logprob": -0.3, "no_speech_prob": 0.01}}
        self.assertEqual(SW.resolve_text(plan_entry(), ok), ("Hello there.", "Whisper large-v3 (ASR)", None))
        bad = {"whisper": {"text": "uh", "avg_logprob": -1.4, "no_speech_prob": 0.1}}
        self.assertTrue(SW.resolve_text(plan_entry(), bad)[2].startswith("unintelligible"))
        self.assertTrue(SW.resolve_text(plan_entry(), {"whisper": {"text": ""}})[2].startswith("unintelligible"))
        confident = {"whisper": {"text": "en lugar de los buenos.", "avg_logprob": -0.22, "no_speech_prob": 0.65}}
        self.assertIsNone(SW.resolve_text(plan_entry(lang="es"), confident)[2])     # no-speech alone isn't enough

    def test_no_asr_language(self):
        self.assertIn("Irish", SW.resolve_text(plan_entry(lang="ga"), {})[2])
        self.assertEqual(SW.resolve_text(plan_entry(lang="ga", text="Dia duit."), {})[0], "Dia duit.")

    def test_skipped_passes_through(self):
        self.assertEqual(SW.resolve_text(plan_entry(skipped="no clip"), {})[2], "no clip")

    def test_model_text(self):
        self.assertEqual(SW.model_text("今日は、晴れ。", "ja"), "今日は,晴れ.")
        self.assertEqual(SW.model_text("आज मौसम अच्छा है।", "hi"), "आज मौसम अच्छा है")
        self.assertEqual(SW.model_text(" Two  spaces\n", "en"), "Two spaces")
        self.assertEqual(SW.warnings_for("In 1920 we paid $5"), ["digits", "symbols"])

    def test_asr_models(self):
        self.assertEqual(SW.asr_models("ja"), ["whisper"])
        self.assertEqual(SW.asr_models("hi"), ["nemotron"])
        self.assertEqual(SW.asr_models("ga"), [])


class VerifyTest(unittest.TestCase):
    """#247: does each side say the card's words (ASR points where to listen; it never drops a voice)."""

    def test_models(self):
        self.assertEqual(SW.verify_models("en"), ["whisper"])
        self.assertEqual(SW.verify_models("hi"), ["whisper", "nemotron"])
        self.assertEqual((SW.verify_models("ga"), SW.verify_models("ml")), ([], []))

    def test_side_takes_the_best_model(self):
        heard = {"whisper": {"text": "उन्होंने अभिनेता कमल के साथ"}, "nemotron": {"text": "उन्होंने अभिनेता कमल हासन के साथ"}}
        s = SW.verify_side("उन्होंने अभिनेता कमल हासन के साथ।", heard, "hi")
        self.assertEqual((s["metric"], s["model"], s["value"], s["flag"]), ("wer", "nemotron", 0.0, False))
        self.assertEqual(s["by_model"]["whisper"], round(1 / 6, 3))
        self.assertIsNone(SW.verify_side("x", {"whisper": None}, "en"))

    def test_flags(self):
        bad = SW.verify_side("the cat sat on the mat", {"whisper": {"text": "a dog ran"}}, "en")
        ok = SW.verify_side("the cat sat on the mat", {"whisper": {"text": "The cat sat on the mat."}}, "en")
        self.assertTrue(bad["flag"])
        self.assertIsNone(SW.verify_flag(ok, None))
        self.assertEqual(SW.verify_flag(bad, ok), "ASR: clone may not say the card's words, listen")
        self.assertEqual(SW.verify_flag(ok, bad), "ASR: original may not say the card's words, listen")
        self.assertEqual(SW.verify_flag(bad, bad), "ASR: original and clone may not say the card's words, listen")
        self.assertIsNone(SW.verify_flag(bad, ok, engine_native=False))   # English Pocket reading Russian
        self.assertEqual(SW.verify_flag(bad, bad, engine_native=False), "ASR: original may not say the card's words, listen")

    def test_japanese_uses_characters(self):
        s = SW.verify_side("今日は晴れです。", {"whisper": {"text": "今日は晴れです"}}, "ja")
        self.assertEqual((s["metric"], s["value"]), ("cer", 0.0))


class LabLevelTest(unittest.TestCase):
    """#247: the lab's audio at the app's playback level."""

    def test_target(self):
        """#252: calmer than the app's -14, near Alba's raw reference."""
        import gains
        self.assertEqual(R.LAB_LUFS, -20.0)
        self.assertLess(R.LAB_LUFS, gains.TARGET_LUFS)
        self.assertIn("20", R.LAB_LEVEL)

    def test_normalise(self):
        try:
            import numpy as np
            import pyloudnorm  # noqa: F401
            import soundfile as sf
        except ImportError:
            self.skipTest("needs numpy, soundfile, pyloudnorm (the roster's venv)")
        import loudness
        sr = 24000
        t = np.arange(sr * 3) / sr
        quiet = 0.01 * np.sin(2 * np.pi * 220 * t)                   # ~-43 LUFS, peaks far under the ceiling
        loud = 0.05 * np.sin(2 * np.pi * 220 * t)
        loud[::sr] = 0.5                                              # rare clicks: the gain to -20 would clip them
        with tempfile.TemporaryDirectory() as d:
            for name, pcm, limited in (("quiet", quiet, False), ("loud", loud, True)):
                src, dst = Path(d) / f"{name}.wav", Path(d) / f"{name}.n.wav"
                sf.write(str(src), pcm, sr, subtype="FLOAT")
                got = R.normalise(src, dst)
                out, _ = sf.read(str(dst))
                m = loudness.measure_pcm(out, sr)
                self.assertLessEqual(np.max(np.abs(out)), 10 ** (-1.5 / 20) + 1e-4, name)
                self.assertAlmostEqual(got["gain_db"], -20.0 - got["lufs_in"], delta=0.01)
                if not limited:
                    self.assertAlmostEqual(m["lufs"], -20.0, delta=0.1)
                    self.assertEqual(got["limiter_db"], 0.0)
                else:   # the limiter only touches the clicks
                    self.assertAlmostEqual(m["lufs"], -20.0, delta=1.0)   # its 100 ms release costs a little here
                    self.assertGreater(np.max(np.abs(out)), 0.8)
                    self.assertGreater(got["limiter_db"], 0.0)


    def test_shelf(self):
        """#252: an app voice's clone plays through the app's shelf; nothing else does."""
        plan = {"voice_eq": {"de": {"thorsten": [3000.0, 3.5, 1.0]}}}
        e = lambda group, key, engine="de": {"group": group, "engine": engine, "voice": {"key": key}}
        self.assertEqual(R.shelf_for(plan, e("app", "thorsten")), (3000.0, 3.5, 1.0))
        self.assertIsNone(R.shelf_for(plan, e("app", "thorsten", "en")))
        self.assertIsNone(R.shelf_for(plan, e("candidate", "thorsten")))
        self.assertIsNone(R.shelf_for(plan, e("app", "kerstin")))
        self.assertIsNone(R.shelf_for({}, e("app", "thorsten")))
        self.assertEqual(R.lab_name("k"), "k.n20.o64.opus")
        self.assertNotEqual(R.lab_name("k", (3000.0, 3.5, 1.0)), R.lab_name("k", (3000.0, 6.0, 1.0)))
        try:
            import numpy as np
            import pyloudnorm  # noqa: F401
            import soundfile as sf
        except ImportError:
            self.skipTest("needs numpy, soundfile, pyloudnorm (the roster's venv)")
        import loudness
        sr = 24000
        rng = np.random.default_rng(1)
        t = np.arange(sr * 3) / sr
        noise = 0.05 * np.sin(2 * np.pi * 200 * t) + 0.002 * rng.standard_normal(len(t))   # highs a small share
        with tempfile.TemporaryDirectory() as d:
            src = Path(d) / "n.wav"
            sf.write(str(src), noise, sr, subtype="FLOAT")
            outs = {}
            for name, shelf in (("flat", None), ("shelf", (3000.0, 3.5, 1.0))):
                R.normalise(src, Path(d) / f"{name}.wav", shelf)
                outs[name], _ = sf.read(str(Path(d) / f"{name}.wav"))
                self.assertAlmostEqual(loudness.measure_pcm(outs[name], sr)["lufs"], -20.0, delta=0.15)

        def high(x):   # share of the energy above 3 kHz, dB
            spec = np.abs(np.fft.rfft(x)) ** 2
            f = np.fft.rfftfreq(len(x), 1 / sr)
            return 10 * np.log10(spec[f >= 3000].sum() / spec.sum())
        self.assertAlmostEqual(high(outs["shelf"]) - high(outs["flat"]), 3.5, delta=0.5)


class ShrinkGuardTest(unittest.TestCase):
    def test_shrinks(self):
        row = lambda clones=None, skipped=None: {"skipped": skipped, **({"clones": clones} if clones else {})}
        lab = {"voices": {"a": row(), "b": row([1, 2, 3, 4]), "c": row(skipped="x")}}
        self.assertEqual(SW.lab_counts(lab), (3, 2, 5, 0, 0))
        self.assertIsNone(SW.shrinks(lab, lab))
        self.assertIsNone(SW.shrinks(lab, {"voices": {**lab["voices"], "d": row()}}))
        self.assertEqual(SW.shrinks(lab, {"voices": {"a": row()}}), "cards 3 -> 1; rendered 2 -> 1; clones 5 -> 1")
        self.assertEqual(SW.shrinks(lab, {"voices": {**lab["voices"], "b": row(skipped="not rendered yet")}}),
                         "rendered 2 -> 1; clones 5 -> 1")
        # #251: an export that drops a card's extra pairs shrinks the lab too
        paired = {"voices": {**lab["voices"], "a": {**row(), "pairs": [{"skipped": None}, {"skipped": "x"}]}}}
        self.assertEqual(SW.lab_counts(paired), (3, 2, 5, 1, 0))
        self.assertEqual(SW.shrinks(paired, lab), "pairs 1 -> 0")
        # #252: and so does one that drops its other clones, even when it adds rows of another kind
        alts = {"voices": {**lab["voices"], "a": {**row(), "alts": [{"skipped": None}, {"skipped": None}]}}}
        self.assertEqual(SW.shrinks(alts, lab), "other clones 2 -> 0")
        self.assertEqual(SW.shrinks(paired, alts), "pairs 1 -> 0")


class CandidateTest(unittest.TestCase):
    def test_rows(self):
        with tempfile.TemporaryDirectory() as d:
            lib = Path(d) / "library"
            (lib / "voices").mkdir(parents=True)
            (lib / "voices/aru_09.json").write_text(json.dumps(
                {"clip_path": "curator-box:~/ds/aru_09.wav", "sha256": "f" * 64, "accent": "en-GB", "gender": "female"}))
            (lib / "voices/scf_02484.json").write_text(json.dumps(
                {"clip_path": "curator-box:~/ds/scf.wav", "sha256": "e" * 64, "status": "blocked", "licence": "CC BY-SA 4.0"}))
            (lib / "voices/judith.json").write_text(json.dumps(
                {"clip_path": "curator-box:~/ds/judith.wav", "sha256": "d" * 64, "license": "CC BY-NC-SA 4.0"}))
            (lib / "voices/held_01.json").write_text(json.dumps(
                {"clip_path": "curator-box:~/ds/held.wav", "sha256": "c" * 64, "status": "blocked", "licence": "CC0 1.0",
                 "status_note": "Ruled out by Max"}))
            tsv = Path(d) / "c.tsv"
            tsv.write_text("key\tlanguage\tgender\tconsent\tstatus\tclip_path\trecord\twhy\n"
                           "aru_09\ten\tfemale\tR\tpending-max\tcurator-box:~/ds/aru_09.wav\tliverpool-aru\tx\n"
                           "annika\tde\tfemale\tdesigned\tpending-max\t\tgradium-phonon-voices\tx\n"
                           "pavoque\tde\tmale\tB\tpending-max\t\tdfki\tx\n"
                           "louis\ten\tmale\tA\tready\tcurator-box:~/l.wav\tkyutai\tx\n"
                           "scf_02484\ten\tfemale\tA\tready\tcurator-box:~/ds/scf.wav\tgoogle\tx\n"
                           "judith\tfr\tfemale\tA\tpending-max\tcurator-box:~/ds/judith.wav\tmarytts\tx\n"
                           "held_01\ten\tfemale\tA\tblocked\tcurator-box:~/ds/held.wav\tkyutai\tx\n")
            out = SW.candidate_entries([tsv, Path(d) / "missing.tsv"], lib, ENGINES, {}, {}, {"louis"})
        by = {e["key"]: e for e in out}
        # pavoque excluded, louis on the lab; scf_02484 (BY-SA) and judith (NC-SA, `license`) can't ship (#254);
        # held_01 is blocked for another reason and stays (the lab marks voices Max ruled out)
        self.assertEqual(set(by), {"aru_09", "annika", "held_01"})
        a = by["aru_09"]
        self.assertEqual((a["group"], a["candidate"], a["language"], a["gender"], a["engine"], a["temperatures"]),
                         ("candidate", True, "en-GB", "female", "en", [0.3]))
        self.assertEqual(a["voice"], {"key": "aru_09", "latent": None, "clip": {"path": "curator-box:~/ds/aru_09.wav", "sha256": "f" * 64}})
        self.assertIn("designed", by["annika"]["skipped"])
        self.assertEqual(by["annika"]["engine"], "de")

    def test_recut(self):
        base = SW.entry("oldnerd3", "donor", "O", "en", "x-unknown", {"key": "oldnerd3", "latent": None,
                        "clip": {"path": "a.wav", "sha256": "a"}}, ENGINES, {"path": "a.wav"})
        ov = {"oldnerd3": {"recut": {"path": "b.wav", "sha256": "b", "note": "pause cut"}}}
        [r] = SW.recut_entries([base], ov)
        self.assertEqual((r["key"], r["recut_of"], r["engine"], r["voice"]["clip"]["sha256"], r["original"]["path"]),
                         ("oldnerd3~recut", "oldnerd3", "en", "b", "b.wav"))
        self.assertEqual(r["engine_label"], base["engine_label"])
        ov["oldnerd3"]["recut"]["text"] = "fifteen degrees"
        self.assertEqual(SW.recut_entries([base], ov)[0]["original"]["text"], "fifteen degrees")


class PairTest(unittest.TestCase):
    """#251: extra same-words pairs from "<voice>~pairN" held-out rows; the bare key stays the main pair."""

    def test_number(self):
        self.assertEqual(SW.pair_number("aru_03~pair2", "aru_03"), 2)
        self.assertIsNone(SW.pair_number("aru_03~pair2", "aru_0"))
        self.assertIsNone(SW.pair_number("aru_03~pairx", "aru_03"))
        self.assertIsNone(SW.pair_number("aru_03", "aru_03"))

    def test_entries(self):
        with tempfile.TemporaryDirectory() as d:
            tsv = Path(d) / "h.tsv"
            tsv.write_text("key\tbox_path\ttranscript\ttranscript_source\tutterance_id\tsha256\tduration_s\n"
                           "aru_03~pair3\tcurator-box:~/h/aru_03__b.wav\tThird take.\tdataset\tb\t" + "b" * 64 + "\t3\n"
                           "aru_03~pair2\tcurator-box:~/h/aru_03__a.wav\tSecond take.\tdataset\ta\t" + "a" * 64 + "\t3\n"
                           "aru_03~pair4\tskip: too short\t\t\t\t\t\n"
                           "gone~pair2\tcurator-box:~/h/gone.wav\tX.\tdataset\tg\t" + "g" * 64 + "\t3\n")
            heldout = SW.read_heldout(tsv)
        voice = {"key": "aru_03", "latent": None, "clip": {"path": "ref.wav", "sha256": "r"}}
        base = SW.entry("aru_03", "candidate", "A", "en", "en", voice, ENGINES, SW.same_clip_original(voice["clip"], "ref"))
        skipped = SW.entry("gone", "candidate", "G", "en", "en", voice, ENGINES, None, skipped="no clip")
        # the bare-key row is absent: the main pair stays same-clip
        self.assertNotIn("aru_03", heldout)
        out = SW.pair_entries([base, skipped], heldout, {"aru_03~pair3": {"text": "Third take, fixed."}})
        self.assertEqual([(e["key"], e["pair_of"], e["pair"]) for e in out], [("aru_03~pair2", "aru_03", 2), ("aru_03~pair3", "aru_03", 3)])
        a, b = out
        self.assertIs(a["voice"], voice)                         # the clone comes from the usual reference
        self.assertEqual((a["engine"], a["temperatures"], a["original"]["held_out"], a["original"]["text"],
                          a["original"]["path"]), ("en", [0.3], True, "Second take.", "curator-box:~/h/aru_03__a.wav"))
        self.assertEqual(b["original"]["text"], "Third take, fixed.")
        self.assertEqual(base["original"]["held_out"], False)


class AltTest(unittest.TestCase):
    """#252: other clones of a card's voice, reading the card's words: alternative reference clips
    ("<voice>~refN" rows of ref-candidates.tsv) and PUSH_VOICES' push from the average voice."""

    def base(self, key="kerstin", latent=True):
        voice = {"key": key, "latent": {"sha256": "l" * 64, "offset": 0, "frames": 2} if latent else None,
                 "clip": {"path": "ref.wav", "sha256": "r"}}
        o = {"path": "h.wav", "sha256": "h", "held_out": True, "text": "Die Plebejer.", "text_source": "dataset",
             "source": "another recording", "utterance": "u"}
        return SW.entry(key, "app", "K", "de", "de", voice, ENGINES, o)

    def test_number_and_index(self):
        self.assertEqual(SW.ref_number("mucky~ref3", "mucky"), 3)
        self.assertIsNone(SW.ref_number("mucky~ref3", "muck"))
        self.assertIsNone(SW.ref_number("mucky~pair2", "mucky"))
        self.assertIsNone(SW.ref_number("mucky", "mucky"))
        kt = '"b" to PocketVoiceLatent(640, 5),\n        "a" to PocketVoiceLatent(0, 5),'
        self.assertEqual(SW.latent_index(kt), [[0, 5], [640, 5]])

    def test_refs(self):
        with tempfile.TemporaryDirectory() as d:
            tsv = Path(d) / "r.tsv"
            tsv.write_text("key\tbox_path\ttranscript\ttranscript_source\tutterance_id\tsha256\tduration_s\n"
                           "kerstin~ref3\tcurator-box:~/k/refs-candidates/b.wav\tZwei.\tdataset\tb\t" + "b" * 64 + "\t11.5\n"
                           "kerstin~ref2\tcurator-box:~/k/refs-candidates/a.wav\tEins.\tdataset\ta\t" + "a" * 64 + "\t9\n"
                           "kerstin~ref4\tskip: too noisy\t\t\t\t\t\n"
                           "kerstin\tcurator-box:~/k/refs/kerstin.wav\tX.\tdataset\tk\t" + "k" * 64 + "\t10\n")
            refs = SW.read_heldout(tsv)
        base = self.base()
        out = SW.ref_entries([base, SW.entry("gone", "app", "G", "de", "de", base["voice"], ENGINES, None, skipped="x")], refs)
        self.assertEqual([(e["key"], e["alt_of"], e["alt"]["n"]) for e in out], [("kerstin~ref2", "kerstin", 2), ("kerstin~ref3", "kerstin", 3)])
        a = out[0]
        # cloned from the alternative clip (through the encoder), reading the card's words against its original
        self.assertEqual(a["voice"], {"key": "kerstin", "latent": None, "clip": {"path": "curator-box:~/k/refs-candidates/a.wav", "sha256": "a" * 64}})
        self.assertEqual((a["original"], a["engine"], a["temperatures"], a["group"]), (base["original"], "de", [0.3], "app"))
        self.assertIsNot(a["original"], base["original"])
        self.assertEqual(a["alt"]["clip"]["text"], "Eins.")
        self.assertEqual(out[1]["alt"]["clip"]["duration_s"], 11.5)
        self.assertNotEqual(cache.voice_identity(a["voice"], "e"), cache.voice_identity(base["voice"], "e"))
        # an entry made from another entry's row is never a base again
        self.assertEqual(SW.ref_entries(out, {"kerstin~ref2~ref2": refs["kerstin~ref2"]}), [])

    def test_push(self):
        base, cand = self.base(), self.base("mucky", latent=False)
        out = SW.push_entries([base, cand, self.base("paola")], [[0, 2]], "s" * 64)
        [p] = out
        self.assertEqual((p["key"], p["alt_of"], p["alt"]), ("kerstin~push", "kerstin", {"kind": "push", "alpha": SW.PUSH_VOICES["kerstin"]}))
        self.assertEqual(p["voice"]["push"], {"alpha": 1.5, "latents_sha256": "s" * 64, "index": [[0, 2]]})
        self.assertNotIn("push", base["voice"])
        ident = cache.voice_identity(p["voice"])
        self.assertEqual(ident, {"latent": "l" * 64, "push": {"alpha": 1.5, "average_of": "s" * 64}})

    def test_level(self):
        """A fixed loudness by plain gain: the cleaned clip where the card has one, else the reference."""
        clip = lambda n: {"path": f"{n}.wav", "sha256": n}
        cand = lambda k, c: SW.entry(k, "candidate", k.title(), "en", "en", {"key": k, "latent": None, "clip": clip(c)},
                                     ENGINES, SW.same_clip_original(clip(c), "ref"))
        wef, ljm = cand("wef_06136", "w"), cand("arctic_ljm", "l")
        [rw] = SW.recut_entries([wef], {"wef_06136": {"recut": {"path": "wc.wav", "sha256": "wc", "note": "cleaned: WPE",
                                                                 "text": "Pillow lavas."}}})
        kerstin = self.base()
        out = SW.level_entries([wef, ljm, kerstin, rw])
        by = {e["key"]: e for e in out}
        self.assertEqual(set(by), {"wef_06136~alba", "kerstin~alba"})
        w, k = by["wef_06136~alba"], by["kerstin~alba"]
        self.assertEqual((w["voice"]["clip"]["sha256"], w["voice"]["level"], w["alt"]["base"], w["alt_of"]),
                         ("wc", {"lufs": SW.LEVEL_LUFS}, "cleaned clip", "wef_06136"))
        self.assertEqual(w["original"]["text"], "Pillow lavas.")     # the cleaned clip's words, against that clip
        self.assertEqual((k["voice"]["clip"]["sha256"], k["voice"]["latent"], k["alt"]["base"], k["original"]["text"]),
                         ("r", None, "reference clip", "Die Plebejer."))
        self.assertEqual(cache.voice_identity(w["voice"], "e")["level_lufs"], SW.LEVEL_LUFS)
        self.assertNotEqual(cache.voice_identity(w["voice"], "e"), cache.voice_identity(rw["voice"], "e"))
        self.assertNotIn("cstr_alba", str(out))                          # blocked (Max, 2026-11-22): not even a level
        self.assertIn("cstr_alba", SW.CANDIDATE_EXCLUDE)

    def test_ref_reads_pairs(self):
        """#258: each other reference also reads the voice's extra pairs' words, against those originals."""
        base = self.base()
        o2 = {**base["original"], "path": "p2.wav", "sha256": "p2", "text": "Zweiter Satz."}
        p2 = SW.entry("kerstin~pair2", "app", "K", "de", "de", base["voice"], ENGINES, o2)
        p2.update(pair_of="kerstin", pair=2)
        gone = SW.entry("kerstin~pair3", "app", "K", "de", "de", base["voice"], ENGINES, None, skipped="x")
        gone.update(pair_of="kerstin", pair=3)
        refs = {"kerstin~ref2": {"box_path": "curator-box:~/r2.wav", "sha256": "r2", "transcript": "U."}}
        main, rp = SW.ref_entries([base, p2, gone], refs)
        self.assertEqual((rp["key"], rp["alt_of"], rp["alt"]["n"], rp["alt"]["pair"]), ("kerstin~ref2~pair2", "kerstin", 2, 2))
        self.assertEqual((rp["voice"], rp["original"]["text"]), (main["voice"], "Zweiter Satz."))
        self.assertIsNot(rp["voice"], main["voice"])
        self.assertNotIn("pair", main["alt"])
        self.assertIsNone(SW.ref_number(rp["key"], "kerstin"))
        self.assertIsNone(SW.pair_number(rp["key"], "kerstin"))

    def test_late_pairs_only(self):
        """LATE_PAIRS_ONLY: pairs past the third are read only by the named references."""
        base = self.base()
        ps = []
        for n in (2, 4):
            x = SW.entry(f"kerstin~pair{n}", "app", "K", "de", "de", base["voice"], ENGINES, {**base["original"], "text": f"S{n}."})
            x.update(pair_of="kerstin", pair=n)
            ps.append(x)
        refs = {f"kerstin~ref{n}": {"box_path": f"curator-box:~/r{n}.wav", "sha256": f"r{n}"} for n in (2, 8)}
        with mock.patch.dict(SW.LATE_PAIRS_ONLY, {"kerstin": {"kerstin~ref8"}}):
            keys = [e["key"] for e in SW.ref_entries([base] + ps, refs)]
        self.assertEqual(keys, ["kerstin~ref2", "kerstin~ref2~pair2", "kerstin~ref8", "kerstin~ref8~pair2", "kerstin~ref8~pair4"])

    def test_ref_label_and_sweep(self):
        """A lab-side variant row's label rides on the alt; REF_SWEEP-style keys sweep only that ref row."""
        base = self.base()
        refs = {"kerstin~ref101": {"box_path": "curator-box:~/v.wav", "sha256": "v", "transcript": "T.",
                                   "label": "ref 4 + high-pass"},
                "kerstin~ref2": {"box_path": "curator-box:~/r2.wav", "sha256": "r2", "transcript": "U."}}
        alts = SW.ref_entries([base], refs)
        by = {e["key"]: e for e in alts}
        self.assertEqual(by["kerstin~ref101"]["alt"]["label"], "ref 4 + high-pass")
        self.assertNotIn("label", by["kerstin~ref2"]["alt"])
        SW.shortlist_sweep([base] + alts, {"kerstin~ref2"}, "ref-levels")
        self.assertEqual((by["kerstin~ref2"]["sets"], by["kerstin~ref2"]["temperatures"]), (["ref-levels"], list(SW.SWEEP)))
        self.assertEqual((by["kerstin~ref101"]["temperatures"], base["temperatures"]), ([0.3], [0.3]))

    def test_level_gain(self):
        try:
            import numpy as np
            import pyloudnorm  # noqa: F401
            import soundfile as sf
        except ImportError:
            self.skipTest("needs numpy, soundfile, pyloudnorm (the roster's venv)")
        sr = 24000
        t = np.arange(sr * 3) / sr
        tone = np.sin(2 * np.pi * 220 * t)
        with tempfile.TemporaryDirectory() as d:
            def clip(name, pcm):
                f = Path(d) / f"{name}.wav"
                sf.write(str(f), pcm, sr, subtype="FLOAT")
                return {"path": str(f), "sha256": hashlib.sha256(f.read_bytes()).hexdigest()}
            import loudness
            to = {"lufs": loudness.measure_pcm(0.1 * tone, sr)["lufs"]}
            quiet = R.level_gain({"clip": clip("q", 0.05 * tone), "level": to}, 0.05 * tone)
            self.assertAlmostEqual(quiet["gain_db"], 20 * np.log10(2), delta=0.05)
            self.assertEqual(quiet["short_lu"], 0.0)
            peaky = 0.05 * tone
            peaky[100] = 0.7                                           # +6 dB would take this past 0 dBFS
            heard = peaky.copy()
            heard[100] = 0.72                                          # what the encoder hears peaks a little higher
            g = R.level_gain({"clip": clip("p", peaky), "level": to}, heard)
            self.assertLessEqual(g["gain_db"], -20 * np.log10(0.72))   # capped on what the encoder hears, rounded down
            self.assertAlmostEqual(g["gain_db"], -20 * np.log10(0.72), delta=0.011)
            self.assertLessEqual(0.72 * 10 ** (g["gain_db"] / 20), 1.0)
            self.assertGreater(g["short_lu"], 2.5)
            with self.assertRaises(SystemExit):
                R.level_gain({"clip": {**clip("x", 0.05 * tone), "sha256": "0"}, "level": to}, tone)

    def test_pushed(self):
        import numpy as np
        a = np.arange(64, dtype="<f4").reshape(2, 32)
        b = np.ones((2, 32), "<f4")
        with tempfile.TemporaryDirectory() as d:
            lb = Path(d) / "latents.bin"
            lb.write_bytes(a.tobytes() + b.tobytes())
            spec = {"alpha": 1.5, "index": [[0, 2], [256, 2]], "latents_sha256": hashlib.sha256(lb.read_bytes()).hexdigest()}
            got = R.pushed(lb, a, spec)
            mu = (a.mean(0) + b.mean(0)) / 2
            np.testing.assert_allclose(got, a + 0.5 * (a.mean(0) - mu), rtol=1e-6)
            with self.assertRaises(SystemExit):
                R.pushed(lb, a, {**spec, "latents_sha256": "0"})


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
        self.assertTrue(all(e["temperatures"] == list(SW.SWEEP) for e in app if e["native"] in ("es", "pt")))
        engines = {e["id"] for e in plan["engines"]} | {"en", "de", "fr", "es", "it", "pt", "nl", "hi", "ja"}
        for e in plan["voices"]:          # the clone speaks its original's language whenever a model exists
            self.assertEqual(e["engine"], e["lang"] if e["lang"] in engines else "en", e["key"])


class ExportTest(unittest.TestCase):
    """same_words_remote's transcripts + export on a fake cache: the lab's JSON format."""

    def test_export(self):
        with tempfile.TemporaryDirectory() as d:
            d = Path(d)
            clips = {}
            for name in ("ref", "recut", "other", "other2"):
                (d / f"{name}.wav").write_bytes(name.encode())
                clips[name] = hashlib.sha256(name.encode()).hexdigest()

            def voice(clip):
                return {"key": "v", "latent": None, "clip": {"path": str(d / f"{clip}.wav"), "sha256": clips[clip]}}

            def orig(clip, held=False, text=None):
                return {"path": str(d / f"{clip}.wav"), "sha256": clips[clip], "held_out": held, "text": text,
                        "text_source": "dataset" if text else None, "source": "s", "utterance": None}
            es = SW.entry("v", "app", "V", "es", "es", voice("ref"), ENGINES, orig("other", True, "Hola amigos."),
                          sets=["spanish"])
            rc = SW.recut_entries([SW.entry("w", "donor", "W", "en", "en", voice("ref"), ENGINES, orig("ref"))],
                                  {"w": {"recut": {"path": str(d / "recut.wav"), "sha256": clips["recut"], "note": "n"}}})
            w = SW.entry("w", "donor", "W", "en", "en", voice("ref"), ENGINES, orig("ref"))
            x = SW.apply_overrides(SW.entry("x", "candidate", "X", "en", "en", voice("ref"), ENGINES, orig("ref")),
                                   {"excerpt": {"end": 2.0, "cut": [0.5, 0.8], "text": "Hello.", "note": "first sentence"}})
            cand = SW.entry("c", "candidate", "C", "en", "en", voice("ref"), ENGINES, None, skipped="no clip")
            cand.update(candidate=True, language="de-DE", gender="female", record="r")
            pr = SW.pair_entries([w], {"w~pair2": {"box_path": str(d / "other2.wav"), "sha256": clips["other2"],
                                                   "transcript": "Second recording."}}, {})
            alts = SW.ref_entries([w] + pr, {"w~ref2": {"box_path": str(d / "recut.wav"), "sha256": clips["recut"],
                                                   "transcript": "Hello again.", "utterance_id": "u2", "duration_s": "9.5"}})
            lw = {**w, "key": "lw", "group": "app", "voice": {"key": "lw", "latent": {"sha256": "l"}, "clip": None}}
            with mock.patch.dict(SW.PUSH_VOICES, {"lw": 1.5}):
                alts += SW.push_entries([lw], [[0, 1]], "s")
            with mock.patch.object(SW, "LEVEL_VOICES", ("w",)):
                alts += SW.level_entries([w] + rc)
            plan = {"repo_commit": "x", "temperature": 0.3, "seed": 1, "encoder": {"sha256": "e"},
                    "engines": list(ENGINES.values()), "voices": [es, w, x, cand, lw] + rc + pr + alts,
                    "voice_eq": {"es": {"v": [3000.0, 3.5, 1.0]}, "en": {"w": [3000.0, 3.5, 1.0]}}}
            root = d / "cache"
            for clip, text in (("ref", "Hello there."), ("recut", "Hello again.")):
                R.save(root, "whisper", cache.ref_key(clips[clip]), {"text": text, "avg_logprob": -0.2, "no_speech_prob": 0.0})
            tr = R.transcripts(plan, root)
            for e, t, temp, k in R.clones(plan, root, tr, only_rendered=False):
                (root / "renders").mkdir(parents=True, exist_ok=True)
                (root / "renders" / f"{k}.wav").write_bytes(b"")
                (root / "renders" / f"{k}.json").write_text(json.dumps({"text": t["model_text"], "stopped_on_eos": True,
                                                                        **({"level": {"gain_db": 2.3, "short_lu": 0.0}} if e.get("alt", {}).get("kind") == "level" else {})}))
            # #247: the held-out pair (v) is checked on both sides; the same-clip one (w) only on the clone,
            # and so is the recut's clone (#249).
            jobs = R.verify_jobs(plan, root, tr, R.live(plan))
            # #250: an excerpt's original is checked too, under its own audio key.
            # #252: another clone of w is checked on its clone; lw~push's original is lw's (same clip, not checked)
            self.assertEqual([(e["key"], p is None) for e, p, _ in jobs],
                             [("v", False), ("v", True), ("w", False), ("x", False), ("x", True), ("lw", False),
                              ("w~recut", False), ("w~pair2", False), ("w~pair2", True), ("w~ref2", False), ("w~ref2~pair2", False), ("w~ref2~pair2", True), ("lw~push", False),
                              ("w~alba", False)])
            self.assertEqual(jobs[4][2], SW.excerpt_key(cache.ref_key(clips["ref"]), x["original"]["excerpt"]))
            heard = {("v", False): "Hola amigos", ("v", True): "Adiós a todos", ("w", False): "Hello there",
                     ("x", False): "Hello", ("x", True): "Hello", ("w~recut", False): "Goodbye again",
                     ("w~pair2", False): "Second recording", ("w~pair2", True): "Second recording",
                     ("lw", False): "Hello there", ("w~ref2", False): "Hello there", ("w~ref2~pair2", False): "Second recording", ("w~ref2~pair2", True): "Second recording", ("lw~push", False): "Hello where",
                     ("w~alba", False): "Hello again"}
            for e, p, key in jobs:
                R.save(root, "whisper", key, {"text": heard[(e["key"], p is None)]})
            R.step_export(plan, root, d / "out", audio=False)
            doc = json.loads((d / "out/same-words.json").read_text())
        v, wr, c = doc["voices"]["v"], doc["voices"]["w"], doc["voices"]["c"]
        self.assertEqual((v["text"], v["original"]["held_out"], v["clone"]["temperature"], v["scores"]), ("Hola amigos.", True, 0.3, None))
        self.assertEqual([x["temperature"] for x in v["clones"]], [0.3, 0.5, 0.7, 1.0])
        # #252: the app voice's clones carry its shelf; w is a donor, so none (the app doesn't play it)
        self.assertEqual({tuple(x["eq"]) for x in v["clones"]}, {(3000.0, 3.5, 1.0)})
        self.assertIsNone(doc["voices"]["w"]["clone"]["eq"])
        self.assertEqual(doc["level"]["opus_kbps"], 64)
        self.assertEqual(wr["text"], "Hello there.")
        self.assertEqual((wr["recut"]["text"], wr["recut"]["note"], wr["recut"]["clone"]["temperature"]), ("Hello again.", "n", 0.3))
        self.assertNotIn("w~recut", doc["voices"])
        self.assertEqual((c["candidate"], c["language"], c["gender"], c["skipped"]), (True, "de-DE", "female", "no clip"))
        xr = doc["voices"]["x"]
        self.assertEqual((xr["text"], xr["original"]["excerpt"], xr["clone"]["model_text"]), ("Hello.", "first sentence", "Hello."))
        self.assertEqual((xr["verify"]["original"]["value"], xr["verify"]["flag"]), (0.0, None))
        self.assertEqual(doc["summary"]["all"]["renders"], 12)
        # #252: other clones land in their voice's row, reading the card's words, the card's original not repeated
        self.assertFalse({"w~ref2", "lw~push"} & set(doc["voices"]))
        ra, la = wr["alts"]
        # w's recut is "n", not cleaned: the level row is made from w's reference and reads the card's words
        self.assertEqual((la["kind"], la["base"], la["level"], la["clone"]["model_text"]), ("level", "reference clip",
                         {"gain_db": 2.3, "short_lu": 0.0}, "Hello there."))
        self.assertEqual((ra["kind"], ra["n"], ra["skipped"], ra["clone"]["model_text"], ra["reference"]["text"],
                          ra["reference"]["utterance"], ra["reference"]["duration_s"], ra["verify"]["clone"]["value"]),
                         ("ref", 2, None, "Hello there.", "Hello again.", "u2", 9.5, 0.0))
        self.assertNotIn("clip", ra)
        # #258: the other reference also reads the extra pair's words, folded into that reference's alt
        self.assertNotIn("w~ref2~pair2", doc["voices"])
        [rp] = ra["pairs"]
        self.assertEqual((rp["n"], rp["skipped"], rp["clone"]["model_text"], rp["verify"]["clone"]["value"]),
                         (2, None, "Second recording.", 0.0))
        [pa] = doc["voices"]["lw"]["alts"]
        self.assertEqual((pa["kind"], pa["alpha"], pa["clone"]["temperature"]), ("push", 1.5, 0.3))
        self.assertNotIn("reference", pa)
        self.assertEqual(doc["summary"]["all"]["other_clones"], 3)
        # #251: the extra pair lands in its voice's row, same voice as the card's clone, both sides checked
        self.assertNotIn("w~pair2", doc["voices"])
        [pw] = wr["pairs"]
        self.assertEqual((pw["n"], pw["text"], pw["original"]["held_out"], pw["skipped"], pw["clone"]["temperature"]),
                         (2, "Second recording.", True, None, 0.3))
        self.assertEqual((pw["verify"]["original"]["value"], pw["verify"]["clone"]["value"], pw["verify"]["flag"]), (0.0, 0.0, None))
        self.assertEqual(doc["summary"]["all"]["extra_pairs"], 1)
        self.assertEqual((v["verify"]["clone"]["value"], v["verify"]["original"]["flag"], v["verify"]["flag"]),
                         (0.0, True, "ASR: original may not say the card's words, listen"))
        self.assertEqual((wr["verify"]["original"], wr["verify"]["flag"]), (None, None))
        self.assertEqual((wr["recut"]["verify"]["original"], wr["recut"]["verify"]["clone"]["flag"]), (None, True))
        self.assertIsNotNone(wr["recut"]["verify"]["flag"])
        self.assertEqual((doc["summary"]["all"]["verified"], doc["summary"]["all"]["asr_flags"]), (4, 1))
        self.assertEqual((doc["summary"]["app"]["held_out"], doc["summary"]["candidate"]["skipped"]), (1, 1))


class LikenessTest(unittest.TestCase):
    """Max, 2026-11-23: each clone's ECAPA likeness to the real recordings, and the margin over the closest
    other speaker, folded into the export."""

    def test_likeness(self):
        with tempfile.TemporaryDirectory() as d:
            root = Path(d)
            vec = {"oa0": [1, 0], "oa2": [0.8, 0.6], "ob0": [0, 1],
                   "ca0": [1, 0], "ca2": [0.6, 0.8], "cb0": [0.6, 0.8], "cr0": [0, 1], "cr2": [0.8, 0.6]}
            for k, x in vec.items():
                R.save(root, "ecapa", k, {"embedding": x})
            held = {"held_out": True}
            plan = {"temperature": 0.3, "voices": [
                {"key": "A", "skipped": None, "original": held},
                {"key": "A~pair2", "skipped": None, "original": held, "pair_of": "A", "pair": 2},
                {"key": "B", "skipped": None, "original": held},
                {"key": "A~ref2", "skipped": None, "original": held, "alt_of": "A", "alt": {"kind": "ref", "n": 2}},
                {"key": "A~ref2~pair2", "skipped": None, "original": held, "alt_of": "A",
                 "alt": {"kind": "ref", "n": 2, "pair": 2}}]}
            tr = {"A": {"akey": "oa0"}, "A~pair2": {"akey": "oa2"}, "B": {"akey": "ob0"},
                  "A~ref2": {"akey": "oa0"}, "A~ref2~pair2": {"akey": "oa2"}}
            ck = {"A": "ca0", "A~pair2": "ca2", "B": "cb0", "A~ref2": "cr0", "A~ref2~pair2": "cr2"}
            rendered = {k: {0.3: c} for k, c in ck.items()}
            res = {"A": {"name": "Aa"}, "B": {"name": "Bb"}}
            clone_of = {k: {} for k in ck}
            R.likeness(plan, root, tr, rendered, res, clone_of)
        a = clone_of["A"]["ecapa"]
        # same sentence 1.0, the other recording 0.8, own = their mean, closest other speaker B (0.0)
        self.assertEqual((a["sentence"], a["same"], a["others"], a["own"], a["closest"], a["margin"]),
                         (0, 1.0, 0.8, 0.9, {"voice": "B", "name": "Bb", "value": 0.0}, 0.9))
        r = clone_of["A~ref2"]["ecapa"]          # the other reference sounds like B: a negative margin
        self.assertEqual((r["same"], r["others"], r["closest"]["value"], r["margin"]), (0.0, 0.6, 1.0, -0.7))
        self.assertEqual(clone_of["A~ref2~pair2"]["ecapa"]["sentence"], 2)
        b = clone_of["B"]["ecapa"]                # one real recording: no "others"; closest is A (mean of 0.6, 0.96)
        self.assertEqual((b["same"], b["others"], b["closest"]["voice"], b["closest"]["value"], b["margin"]), (0.8, None, "A", 0.78, 0.02))
        row = res["A"]["ecapa"]
        self.assertEqual((row["real_vs_real"], row["n_real"]), (0.8, 2))
        self.assertEqual(sorted(row["refs"]), ["current", "~ref2"])
        cur = row["refs"]["current"]
        self.assertEqual((cur["n"], cur["same"], cur["others"]), (2, 0.98, 0.7))  # (1.0+0.96)/2, (0.8+0.6)/2
        self.assertIsNone(res["B"]["ecapa"]["real_vs_real"])


class EngineOverrideTest(unittest.TestCase):
    """#258: a lab-only bundle stands in for one engine; everything keys on its sha256."""

    def test_override(self):
        with tempfile.TemporaryDirectory() as d:
            f = Path(d) / "pocket-tts-ja-ft1250.tar.gz"
            f.write_bytes(b"bundle")
            engines = {"ja": {"id": "ja", "lang": "ja", "label": "Pocket Japanese", "file": "x.tar.gz", "sha256": "s"},
                       "en": {"id": "en", "lang": "en", "label": "Pocket English", "file": "y.tar.gz", "sha256": "t"}}
            SW.engine_override(engines, f"ja={f}=Pocket Japanese (fine-tune 1,250)")
            self.assertEqual((engines["ja"]["file"], engines["ja"]["sha256"], engines["ja"]["label"], engines["ja"]["lang"]),
                             (f.name, hashlib.sha256(b"bundle").hexdigest(), "Pocket Japanese (fine-tune 1,250)", "ja"))
            self.assertEqual(engines["en"]["sha256"], "t")
            SW.engine_override(engines, f"en={f}")
            self.assertIn("not shipped", engines["en"]["label"])
            with self.assertRaises(SystemExit):
                SW.engine_override(engines, f"xx={f}")


if __name__ == "__main__":
    unittest.main()
