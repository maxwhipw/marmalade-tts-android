"""The voice roster's text and speaker metrics (#225)."""
import sys
import unittest
from pathlib import Path

import numpy as np

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
import metrics as M  # noqa: E402


class TextTest(unittest.TestCase):
    def test_normalisation(self):
        self.assertEqual(M.norm_words("Let's go, Sam!", "en"), ["lets", "go", "sam"])
        self.assertEqual(M.norm_words("à dix-huit heures", "fr"), ["à", "dix", "huit", "heures"])
        self.assertEqual(M.norm_words("18:30", "fr"), ["18", "30"])
        self.assertEqual(M.wer("Dinner at seven PM.", "dinner at seven pm", "en"), 0)
        for hyp in ("Dinner at 7pm.", "Dinner at 7 p.m.", "dinner at 7 PM"):
            self.assertEqual(M.wer("Dinner at 7 PM.", hyp, "en"), 0, hyp)
        self.assertEqual(M.wer("à 18 h 30", "à 18h30", "fr"), 0)

    def test_wer(self):
        self.assertAlmostEqual(M.wer("a b c d", "a x c", "en"), 0.5)

    def test_hindi_spelling_variants_dont_count(self):
        self.assertEqual(M.wer("फ़ोन हूँ", "फोन हूं", "hi"), 0)

    def test_best_reference_counts(self):
        s = {"model": "Dinner at seven PM is fine.", "source": "Dinner at 7 pm is fine.", "refs": []}
        err, metric, best, _ = M.text_error(s, "Dinner at 7 PM is fine.", "en")
        self.assertEqual((err, metric, best), (0, "wer", 1))

    def test_kana_cer(self):
        self.assertEqual(M.canon("キョーワ"), M.canon("きょうわ"))
        self.assertEqual(M.kana_cer("キョーワイイテンキ", "キョウワイイテンキ"), 0)
        self.assertGreater(M.kana_cer("キョーワイイテンキ", "キョーワイーテンキデス"), 0)
        s = {"model": "x", "source": "x", "refs": ["イエオデル"]}
        self.assertEqual(M.text_error(s, "イエヲデル", "ja")[:2], (0, "kana-cer"))


class IdentityTest(unittest.TestCase):
    def test_rank_and_margin(self):
        own = np.array([0.6, 0.7])
        imp = np.array([[0.5, 0.65, 0.2], [0.5, 0.8, 0.1]])     # impostor 2 averages 0.725 > own 0.65
        r = M.identity(own, imp)
        self.assertAlmostEqual(r["sim"], 0.65)
        self.assertEqual(r["rank"], 2)
        self.assertEqual(r["of"], 4)
        self.assertAlmostEqual(r["margin"], 0.65 - 0.725)

    def test_no_impostors(self):
        r = M.identity(np.array([0.5]), None)
        self.assertIsNone(r["rank"])

    def test_length_flags(self):
        self.assertEqual(M.length_flags(10, 5), ["long"])
        self.assertEqual(M.length_flags(2, 5), ["short"])
        self.assertEqual(M.length_flags(5, 5), [])


if __name__ == "__main__":
    unittest.main()
