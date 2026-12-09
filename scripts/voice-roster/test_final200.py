"""final200.py (#383): the app's chunk rule and the Kotlin tables it reads the per-voice settings from."""
import sys
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
import final200 as F  # noqa: E402
import pocketpcm  # noqa: E402


class ChunksTest(unittest.TestCase):
    def test_short_sentences_merge_until_40_chars(self):
        self.assertEqual(F.chunks("Yes. No. This is a much longer sentence that goes past forty chars. Ok.", "en"),
                         ["Yes. No. This is a much longer sentence that goes past forty chars.", "Ok."])

    def test_french_short_opening_stays_apart(self):
        text = "Bonjour. Aujourd'hui il fait beau et nous allons au marché."
        self.assertEqual(F.chunks(text, "fr"), ["Bonjour.", "Aujourd'hui il fait beau et nous allons au marché."])
        self.assertEqual(len(F.chunks(text.replace("Bonjour", "Hello"), "en")), 1)

    def test_colon_and_semicolon_split_as_clause_ends(self):
        self.assertEqual(len(F.chunks("This first clause runs past forty characters; and so does the second.", "en")), 2)

    def test_japanese_splits_after_sentence_enders(self):
        out = F.chunks("私たちは、抽象的意識的自己を否定することで、本当の自己とは身心一如だということを知る。鹿島明神が釘で刺し貫いて、魚が動かないようにしている。", "ja")
        self.assertEqual(len(out), 2)
        self.assertEqual(F.model_text(out[0], "ja")[-1], ".")


class KotlinTablesTest(unittest.TestCase):
    def test_eq_matches_the_mirror(self):
        self.assertEqual(F.kotlin_eq(), {e: {k: tuple(v) for k, v in m.items()} for e, m in pocketpcm.VOICE_EQ.items()})

    def test_temperatures_and_gains_parse(self):
        t, g = F.kotlin_temperatures(), F.kotlin_gains()
        self.assertTrue(t and all(0 < v <= 2 for v in t.values()))
        self.assertIn(F.ENGLISH_ENGINE, g)
        self.assertTrue(all(len(m) == len(g[F.ENGLISH_ENGINE]) for m in g.values()))


if __name__ == "__main__":
    unittest.main()
