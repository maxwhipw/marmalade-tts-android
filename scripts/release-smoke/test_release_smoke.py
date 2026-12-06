import importlib.util
import shlex
import re
import shutil
import sys
import tempfile
import unittest
import zipfile
from pathlib import Path

_spec = importlib.util.spec_from_file_location("release_smoke", Path(__file__).parent / "release-smoke.py")
smoke = importlib.util.module_from_spec(_spec)
sys.modules["release_smoke"] = smoke  # its dataclasses look their module up
_spec.loader.exec_module(smoke)


class GplLeftoversTest(unittest.TestCase):
    """#235: an MIT APK carries no espeak-ng or Open JTalk; #266: 2.0.0's must carry them."""

    GRACE_APK = (
        "lib/arm64-v8a/libespeak-ng.so", "lib/arm64-v8a/libespeak-jni.so", "lib/arm64-v8a/libopenjtalk-jni.so",
        "assets/espeak/espeak-ng-data/phontab", "assets/espeak/espeak-ng-data/en_dict",
        "assets/licenses/GPL-3.0.txt", "assets/licenses/mecab.txt", "classes.dex",
    )

    def apk(self, *names: str) -> Path:
        tmp = Path(tempfile.mkdtemp())
        self.addCleanup(shutil.rmtree, tmp)
        path = tmp / "app.apk"
        with zipfile.ZipFile(path, "w") as z:
            for name in names:
                z.writestr(name, b"x")
        return path

    def test_a_clean_apk_has_none(self):
        self.assertEqual(smoke.gpl_leftovers(self.apk(
            "lib/arm64-v8a/libonnxruntime.so", "assets/voice-samples/manifest.json", "classes.dex")), [])

    def test_espeak_and_open_jtalk_files_are_found(self):
        found = smoke.gpl_leftovers(self.apk(
            "lib/arm64-v8a/libespeak-ng.so", "lib/armeabi-v7a/libopenjtalk-jni.so",
            "assets/espeak/espeak-ng-data/en_dict", "assets/licenses/mecab.txt", "classes.dex"))
        self.assertEqual(len(found), 4)

    def test_1_4_0_expects_them(self):
        self.assertTrue(smoke.APK_CARRIES_GPL)  # flips back to False with 2.0.1
        self.assertIsNone(smoke.gpl_problem(self.apk(*self.GRACE_APK), carries_gpl=True))
        problem = smoke.gpl_problem(self.apk(*[n for n in self.GRACE_APK if "openjtalk" not in n]), carries_gpl=True)
        self.assertIn("libopenjtalk-jni", problem)
        self.assertIsNotNone(smoke.gpl_problem(self.apk("classes.dex"), carries_gpl=True))

    def test_each_shipped_abi_needs_every_library(self):
        # C L11: one ABI's copy used to satisfy the check for all of them.
        both = [*self.GRACE_APK, "lib/armeabi-v7a/libonnxruntime.so"]
        problem = smoke.gpl_problem(self.apk(*both), carries_gpl=True)
        self.assertIn("lib/armeabi-v7a/libespeak-ng.so", problem)
        self.assertNotIn("lib/arm64-v8a/", problem)
        v7a = [n.replace("arm64-v8a", "armeabi-v7a") for n in self.GRACE_APK if n.startswith("lib/")]
        self.assertIsNone(smoke.gpl_problem(self.apk(*both, *v7a), carries_gpl=True))

    def test_an_mit_build_refuses_them(self):
        self.assertIsNone(smoke.gpl_problem(self.apk("classes.dex"), carries_gpl=False))
        self.assertIn("must stay MIT", smoke.gpl_problem(self.apk(*self.GRACE_APK), carries_gpl=False))


class CloningLeftoversTest(unittest.TestCase):
    """#241: the APK carries no voice encoder and no code that names one."""

    def apk(self, entries: dict[str, bytes]) -> Path:
        tmp = Path(tempfile.mkdtemp())
        self.addCleanup(shutil.rmtree, tmp)
        path = tmp / "app.apk"
        with zipfile.ZipFile(path, "w") as z:
            for name, data in entries.items():
                z.writestr(name, data)
        return path

    def test_a_clean_apk_has_none(self):
        self.assertEqual(smoke.cloning_leftovers(self.apk({
            "assets/pocket-voices/latents.bin": b"\0" * 8, "classes.dex": b"dex\nmimi_decoder flow_lm_main",
            "lib/arm64-v8a/libonnxruntime.so": b"x"})), [])

    def test_an_encoder_graph_or_code_naming_one_is_found(self):
        found = smoke.cloning_leftovers(self.apk({
            "assets/mimi_encoder.onnx": b"x", "assets/voice/speaker_encoder.onnx": b"x",
            "classes.dex": b"dex", "classes2.dex": b"dex\x00mimi_encoder\x00"}))
        self.assertEqual(found, ["assets/mimi_encoder.onnx", "assets/voice/speaker_encoder.onnx",
                                 "classes2.dex names mimi_encoder"])


class EnginesTest(unittest.TestCase):
    def test_no_kitten(self):
        self.assertNotIn("kitten-direct-v0_8", smoke.EXPECTED_ENGINES)
        self.assertIn("pocket-tts-en-v2026_04", smoke.EXPECTED_ENGINES)

    def test_vits_is_expected_only_with_a_released_pack(self):
        # #264: none while Chaowen is hidden, so nothing installs VITS and a default run would FAIL on it.
        self.assertEqual([], smoke.speed.released_vits_packs(smoke.REPO))
        self.assertNotIn(smoke.VITS_ENGINE, smoke.EXPECTED_ENGINES)
        self.assertNotIn("pocket-tts-hi", smoke.EXPECTED_ENGINES)

    def test_every_expected_engine_has_its_catalog_release(self):
        # #305: Pocket URLs come from PocketBundleReleases.url(), which the old URL scan couldn't see.
        tag = re.search(r'TAG: String = "(v\d+)"', (smoke.REPO / "app/src/main/java/app/marmalade/tts/install/"
                                                    "PocketBundleReleases.kt").read_text()).group(1)
        tags = smoke.read_catalog()
        for engine in smoke.EXPECTED_ENGINES:
            if engine != smoke.VITS_ENGINE:
                self.assertEqual(tag, tags.get(engine), engine)
        self.assertRegex(tags[smoke.VITS_ENGINE], r"^v\d+$")



class InstrumentCommandTest(unittest.TestCase):
    def test_an_alias_name_reaches_the_phone_whole(self):
        # #343: the gate asks for aliases by name, and a name may hold spaces and apostrophes.
        cmd = smoke.instrument_command({"voice": "Max's narrator", "out": "row1"})
        self.assertEqual(shlex.split(cmd), ["am", "instrument", "-w", "-e", "voice", "Max's narrator",
                                            "-e", "out", "row1", smoke.PROBE])


class AliasRowsTest(unittest.TestCase):
    """#343: apps see aliases, so the gate speaks each listed alias and learns its engine from the app's log."""

    def test_a_row_per_alias_its_engine_unknown_until_it_speaks(self):
        rows = smoke.pick_rows([("Thorsten", "de-DE"), ("Alba", "en-US")])
        self.assertEqual([("?", "en-US", "Alba"), ("?", "de-DE", "Thorsten")], [(r.engine, r.locale, r.voice) for r in rows])

    def test_an_engine_no_alias_spoke_with_fails(self):
        rows = smoke.pick_rows([("Alba", "en-US")])
        rows[0].engine = "pocket-tts-en-v2026_04"
        (missing,) = smoke.unspoken_engines(rows, ["pocket-tts-en-v2026_04", "pocket-tts-de-v2026_04"])
        self.assertEqual(("pocket-tts-de-v2026_04", "FAIL"), (missing.engine, missing.result))

    def test_the_speed_stage_speaks_each_voice_through_an_alias_on_it(self):
        kathleen = smoke.speed.SPEED_VOICES["pocket-tts-en-v2026_04"]
        picks = smoke.speed_voices({"Kath": kathleen, "Alba": "pocket-tts-en-v2026_04:alba"},
                                   ["pocket-tts-en-v2026_04", "pocket-tts-fr"])
        self.assertIn(("pocket-tts-en-v2026_04", kathleen, "Kath"), picks)
        # No alias on French's speed voice: a row with no alias, which fails.
        self.assertTrue(all(alias is None for engine, _, alias in picks if engine == "pocket-tts-fr"))


class AdvertisedTest(unittest.TestCase):
    """#305 L18: every voice an alias spoke is checked, not only the engines under test."""

    EXPECTED = ["pocket-tts-en-v2026_04", "pocket-tts-de-v2026_04"]
    PACKS = {"uk-ukrainian_tts-medium": "uk", "zh-chaowen-medium": "zh", "en-jenny-medium": "en"}

    def problems(self, *voices, expected=None, released=(), withheld=frozenset({"jenny", "siwis"})):
        return smoke.advertised_problems(list(voices), expected or self.EXPECTED, {"cloud-api-v1"}, {"hi", "zh"},
                                         self.PACKS, list(released), set(withheld))

    def test_a_release_s_voices_pass(self):
        self.assertEqual([], self.problems("pocket-tts-en-v2026_04:alba", "pocket-tts-de-v2026_04:eva",
                                           "cloud-api-v1:openai#nova"))

    def test_an_unexpected_engine_fails(self):
        out = self.problems("pocket-tts-en-v2026_04:alba", "kokoro-direct-v1_0:ff_siwis", "pocket-tts-dev:alba")
        self.assertEqual(2, len(out))
        self.assertIn("kokoro-direct-v1_0", out[0])
        self.assertIn("pocket-tts-dev", out[1])

    def test_the_ukrainian_pack_fails(self):
        # #307 takes it out of every build: advertised while VITS has no released pack (an unexpected engine) ...
        self.assertEqual(1, len(self.problems(f"{smoke.VITS_ENGINE}:uk-ukrainian_tts-medium#0")))
        # ... and while another pack is released, so VITS is expected.
        out = self.problems(f"{smoke.VITS_ENGINE}:uk-ukrainian_tts-medium#1", f"{smoke.VITS_ENGINE}:en-jenny-medium#0",
                            expected=[*self.EXPECTED, smoke.VITS_ENGINE], released=["en-jenny-medium"],
                            withheld=set())
        self.assertEqual([f"{smoke.VITS_ENGINE}:uk-ukrainian_tts-medium#1: its VITS pack isn't released"], out)

    def test_a_hidden_language_s_voice_fails(self):
        out = self.problems(f"{smoke.VITS_ENGINE}:zh-chaowen-medium#0",
                            expected=[*self.EXPECTED, smoke.VITS_ENGINE], released=["zh-chaowen-medium"])
        self.assertEqual(1, len(out))
        self.assertIn("hidden language", out[0])
        # A hidden Pocket language is expected nowhere, so it fails as an engine whichever way it's caught.
        self.assertEqual(1, len(self.problems("pocket-tts-hi-v2026_11:rasa", expected=[*self.EXPECTED, "pocket-tts-hi-v2026_11"])))

    def test_a_withheld_voice_fails(self):
        out = self.problems("pocket-tts-en-v2026_04:jenny", "pocket-tts-en-v2026_04:alba")
        self.assertEqual(["pocket-tts-en-v2026_04:jenny: withheld (VoiceLibraryData.withheld)"], out)

    def test_main_s_inputs_read_from_this_checkout(self):
        # Shapes only: which voices are withheld and which packs exist are data-curator's and #307's to change.
        packs = smoke.hidden_languages.pack_languages(smoke.REPO)
        self.assertTrue(packs and all(len(lang) == 2 for lang in packs.values()))
        self.assertTrue(set(smoke.speed.released_vits_packs(smoke.REPO)) <= set(packs))
        withheld = smoke.bundles.app_withheld(smoke.REPO)
        self.assertTrue(withheld and all(":" not in k for k in withheld))


if __name__ == "__main__":
    unittest.main()
