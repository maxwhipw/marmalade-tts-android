import json
import unittest
from pathlib import Path

import english_reads_others as ero

HERE = Path(__file__).resolve().parent


def fake_full():
    engines = [{"id": i, "engine": f"pocket-tts-{i}", "lang": i, "label": f"Pocket {i}", "file": f"{i}.tar.gz",
                "sha256": i * 32} for i in ("en", "de", "ja")]
    voices = [{"key": k, "name": k.title(), "gender": "male", "temperature": 0.5 if k == "greggy" else 0.3,
               "latent": {"sha256": k}, "offered": {"en": k in ero.EN_VOICES, "de": k == "thorsten", "ja": k == "kurage"}}
              for k in ero.EN_VOICES + ["thorsten", "kurage"]]
    return {"repo_commit": "x", "library_commit": "y", "temperature": 0.3, "seed": 1, "renderer": "1",
            "encoder": {"sha256": "e"}, "latents": {}, "engines": engines, "voices": voices}


TEXTS = {
    "de": {"label": "German", "native": "de", "sentences": ["Heute ist es warm.", "Wir gehen „raus“."]},
    "sv": {"label": "Swedish", "native": None, "sentences": ["Det är varmt."]},
    "ja": {"label": "Japanese", "native": "ja", "sentences": ["今日は暑い。"], "kana": [["キョーワアツイ"]],
           "romaji": {"hepburn": ["Kyō wa atsui."], "ascii": ["Kyou wa atsui."]}},
}
SPECS = {"en": {}, "de": {"replace_characters": {"„": "", "“": ""}}, "ja": {"replace_characters": {"。": "."}}}


class TextsFile(unittest.TestCase):
    def test_shape(self):
        texts = json.loads((HERE / "english_reads_others.json").read_text())["texts"]
        for lang, t in texts.items():
            self.assertEqual(len(t["sentences"]), 3, lang)
            words = sum(len(s.split()) for s in t["sentences"])
            if lang != "ja":
                self.assertTrue(20 <= words <= 40, (lang, words))
            self.assertFalse(any(c.isdigit() for s in t["sentences"] for c in s), lang)
        ja = texts["ja"]
        self.assertEqual({len(v) for v in ja["romaji"].values()}, {3})
        self.assertTrue(all(ch.isascii() for s in ja["romaji"]["ascii"] for ch in s))


class Plan(unittest.TestCase):
    def setUp(self):
        self.plan = ero.build_plan(fake_full(), TEXTS, SPECS)

    def test_paragraphs(self):
        ids = sorted({p["id"] for p in self.plan["paragraphs"]})
        self.assertEqual(ids, ["de", "de-native", "ja-ascii", "ja-hepburn", "ja-native", "sv"])
        # every English voice reads every English-engine paragraph; natives once
        en = [p for p in self.plan["paragraphs"] if p["engine"] == "en"]
        self.assertEqual(len(en), 4 * len(ero.EN_VOICES))
        self.assertEqual([p["voice"] for p in self.plan["paragraphs"] if p["id"] == "de-native"], ["thorsten"])

    def test_model_text_follows_each_engine(self):
        by = {(p["id"], p["voice"]): p for p in self.plan["paragraphs"]}
        self.assertEqual(by[("de-native", "thorsten")]["models"][1], "Wir gehen raus.")
        self.assertEqual(by[("de", "alba")]["models"][1], "Wir gehen „raus“.")    # English bundle: no replacements
        self.assertEqual(by[("ja-native", "kurage")]["models"], ["今日は暑い."])

    def test_jobs_and_temperatures(self):
        jobs = {j["key"]: j for j in self.plan["jobs"]}
        for p in self.plan["paragraphs"]:
            self.assertEqual(len(p["jobs"]), len(p["sentences"]))
            for k in p["jobs"]:
                self.assertEqual(jobs[k]["temperature"], p["temperature"])
        self.assertEqual({p["temperature"] for p in self.plan["paragraphs"] if p["voice"] == "greggy"}, {0.5})
        # render.py looks sentences up by (engine lang, id)
        sent = {(lang, s["id"]) for lang, ss in self.plan["sentences"].items() for s in ss}
        for j in self.plan["jobs"]:
            lang = next(e["lang"] for e in self.plan["engines"] if e["id"] == j["engine"])
            self.assertIn((lang, j["sentence"]), sent)

    def test_targets(self):
        romaji = next(p for p in self.plan["paragraphs"] if p["id"] == "ja-hepburn")
        self.assertEqual([(t["asr"], t["lang"], t["metric"]) for t in romaji["targets"]],
                         [("kana", "ja", "kana-cer"), ("whisper", "en", "wer")])
        sv = next(p for p in self.plan["paragraphs"] if p["id"] == "sv")
        self.assertEqual([(t["asr"], t["lang"]) for t in sv["targets"]], [("whisper", "sv")])

    def test_not_offered_refused(self):
        full = fake_full()
        full["voices"][0]["offered"]["en"] = False
        with self.assertRaises(SystemExit):
            ero.build_plan(full, TEXTS, SPECS)


class Report(unittest.TestCase):
    def test_scores_and_grid(self):
        plan = ero.build_plan(fake_full(), TEXTS, SPECS)
        tr = {}
        for p in plan["paragraphs"]:
            for t in p["targets"]:
                tr[f"{p['clip']}|{t['asr']}|{t['lang']}"] = (" ".join(p["sentences"]) if t["metric"] == "wer"
                                                             else t["refs"][0])
        rows = ero.results(plan, tr, {})
        self.assertTrue(all(s["error"] == 0 for r in rows for s in r["scores"]), rows)
        g = ero.grid(rows, plan["labels"])
        self.assertEqual(list(g), ["de", "sv", "ja-hepburn", "ja-ascii"])
        self.assertIsNone(g["sv"]["native"])
        self.assertEqual(g["ja-ascii"]["native"]["voice"], "kurage")
        md = ero.report_md(plan, rows)
        self.assertIn("| Swedish (WER) | 0% | 0% | 0% | 0% | 0% | no engine |", md)
        page = ero.lab_html(plan, rows, "<p>sum</p>", "lab")
        self.assertEqual(page.count("<audio"), len(rows) + 1)   # the Japanese native clip shows under both romaji
        self.assertIn('data-k="ja-ascii"', page)

    def test_error_normalises_both_sides(self):
        t = {"metric": "wer", "lang": "fr", "refs": ["Ce soir, nous dînons avec ma sœur."]}
        self.assertEqual(ero.error(t, "ce soir nous dînons avec ma sœur"), 0)
        self.assertAlmostEqual(ero.error(t, "ce soir nous dinons avec ma soeur"), 2 / 7)
        k = {"metric": "kana-cer", "refs": ["キョーワアツイ"]}
        self.assertEqual(ero.error(k, "きょうはあつい"), ero.metrics.kana_cer("キョーワアツイ", "きょうはあつい"))


if __name__ == "__main__":
    unittest.main()
