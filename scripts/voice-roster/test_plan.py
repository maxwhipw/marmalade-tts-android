"""plan.py against this checkout's real catalogs and voice files (#225)."""
import json
import sys
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
import plan as P  # noqa: E402

VL = HERE.parent / "voice-library"


class CatalogTest(unittest.TestCase):
    def test_every_pocket_language_has_a_release(self):
        rel = P.pocket_releases((P.KOTLIN / "install/PocketBundleReleases.kt").read_text())
        self.assertEqual(set(rel), {f"pocket-tts-{c}" for c in P.ENGINE_ORDER})
        for f, sha in rel.values():
            self.assertTrue(f.endswith(".tar.gz"))
            self.assertEqual(len(sha), 64)

    def test_small_pocket_size_is_the_chosen_one(self):
        size, label, f, sha = P.small_pocket((P.KOTLIN / "data/SmallPocket.kt").read_text())
        self.assertIn(size, f)
        self.assertEqual(len(sha), 64)

    def test_language_blocks(self):
        langs = P.language_blocks((P.KOTLIN / "data/PocketLanguages.kt").read_text())
        self.assertEqual(langs["hi"]["engine"], "pocket-tts-hi")
        self.assertIn("kurage", [k for k, _, _ in langs["ja"]["own"]])

    def test_engines_follow_the_catalog(self):
        engines = P.build_engines()
        self.assertEqual([e["id"] for e in engines], P.ENGINE_ORDER + ["en-small"])
        self.assertEqual(engines[-1]["lang"], "en")


class VoicesTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.library = json.loads((VL / "library.json").read_text())
        cls.config = json.loads((VL / "config.json").read_text())
        cls.latents = json.loads((VL / "latents.json").read_text())
        cls.langs = P.language_blocks((P.KOTLIN / "data/PocketLanguages.kt").read_text())
        names = P.shared_names((P.KOTLIN / "data/VoiceLibraryData.kt").read_text())
        manifests = {"kathleen": {"status": "ready", "gender": "female", "accent": "en", "licence": "CC0 1.0"},
                     "ramone": {"status": "blocked", "status_note": "Ruled out by Max", "gender": "male", "licence": "CC0 1.0"},
                     # Chujus stands in for a held voice (Rita until #385 withheld her).
                     "chujus": {"status": "pending-max", "status_note": "review", "gender": "female",
                              "accent": "es-PE", "licence": "CC0 1.0"},
                     "javert": {"status": "blocked", "gender": "male", "licence": "CC BY-SA 4.0"},
                     "dimitar": {"status": "pending-max", "gender": "female", "license": "CC BY-NC 4.0"}}
        cls.voices = {v["key"]: v for v in P.build_voices(cls.library, cls.config, cls.latents, manifests, names,
                                                          cls.langs)}

    def test_every_voice_in_the_app_is_a_row_unless_its_licence_cant_ship(self):
        want = {v["key"] for v in self.library["voices"]} | set(self.config["kept"]) | set(self.config["withheld"])
        self.assertEqual(set(self.voices), want - {"javert", "dimitar"})   # BY-SA; NC via `license` (#254)
        self.assertIn("ramone", self.voices)                      # blocked for another reason: stays (the lab marks it)

    def test_status(self):
        self.assertEqual(self.voices["kathleen"]["status"], "clear")
        self.assertEqual(self.voices["chujus"]["status"], "held")
        for k in set(self.config["withheld"]) - {"javert"}:   # javert: this fixture's BY-SA licence keeps it off the lab
            self.assertEqual(self.voices[k]["status"], "withheld")

    def test_sound_source(self):
        self.assertIsNotNone(self.voices["kathleen"]["latent"])
        self.assertIsNone(self.voices["jenny"]["latent"])        # withheld: no latent, rendered from its clip
        self.assertTrue(self.voices["jenny"]["renderable"])
        self.assertFalse(self.voices["rasa_female"]["renderable"])

    def test_missing_fields(self):
        self.assertEqual(self.voices["kathleen"]["missing"], ["region"])
        self.assertEqual(self.voices["chujus"]["region"], "PE")
        self.assertIn("gender", P.missing_fields({"gender": "unknown", "accent": "ne-NP", "region": "NP",
                                                  "licence": "CC0"}))

    def test_offered_matches_the_app(self):
        engines = {e["id"]: e for e in P.build_engines()}
        off = lambda k, e: P.offered(self.voices[k], engines[e], self.config)
        # #259: only the engine of the language the clip is recorded in.
        self.assertTrue(off("kathleen", "en"))
        self.assertFalse(off("kathleen", "ja"))
        self.assertTrue(off("chujus", "es"))
        self.assertFalse(off("chujus", "en"))
        self.assertTrue(off("kurage", "ja"))
        self.assertFalse(off("kurage", "en"))
        self.assertFalse(off("kurage", "en-small"))
        self.assertEqual(self.voices["alba"]["language"], "en")    # a kept voice's, from config.json (no manifest here)
        self.assertTrue(off("alba", "en-small"))
        self.assertFalse(off("alba", "de"))
        self.assertFalse(off("jenny", "en"))                     # withheld
        # #261: German offers only Thorsten in 2.0.0 (PocketLanguages.ONLY_VOICE_KEYS).
        self.assertEqual(P.ONLY_VOICE_KEYS, {"de": {"thorsten"}})
        self.assertTrue(off("thorsten", "de"))
        self.assertFalse(off("kerstin", "de"))
        # Any layout parses, and an emptied table (every language back to all its voices) is no table error.
        head = "    val ONLY_VOICE_KEYS: Map<String, Set<String>> ="
        self.assertEqual(P.only_voice_keys(f'{head} mapOf("de" to setOf("thorsten", "kerstin"))\n\n    val x = 1'),
                         {"de": {"thorsten", "kerstin"}})
        self.assertEqual(P.only_voice_keys(f"{head} emptyMap()\n\n    /** next */"), {})


class LocksTest(unittest.TestCase):
    def test_locks_are_the_apps_table(self):
        # #284: the roster renders each voice at the level the app locks it to.
        locks = P.locked_temperatures()
        kt = (P.KOTLIN / P.LOCKS).read_text()
        self.assertEqual(len(locks), kt.count('" to '))
        self.assertEqual(locks["youfied"], 1.0)
        self.assertEqual(locks["2181"], 0.7)
        self.assertNotIn("alba", locks)
        self.assertLessEqual(set(locks), set(json.loads((VL / "latents.json").read_text())["voices"]))
        self.assertLessEqual(set(locks.values()), {0.3, 0.5, 0.7, 1.0})


class SentencesTest(unittest.TestCase):
    def test_three_sentences_for_every_engine_language(self):
        s = json.loads((HERE / "sentences.json").read_text())["languages"]
        for code in P.ENGINE_ORDER:
            self.assertEqual([x["id"] for x in s[code]], ["s1", "s2", "s3"], code)
            for x in s[code]:
                self.assertTrue(x["model"].strip())
        for x in s["ja"]:
            self.assertTrue(x["refs"])                           # Kana-CER needs readings

    def test_model_text_has_no_digits_except_japanese(self):
        s = json.loads((HERE / "sentences.json").read_text())["languages"]
        for code, xs in s.items():
            if code != "ja":
                for x in xs:
                    self.assertFalse(any(c.isdigit() for c in x["model"]), (code, x["model"]))


if __name__ == "__main__":
    unittest.main()
