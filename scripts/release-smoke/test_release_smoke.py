import importlib.util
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
    """#235: an MIT APK carries no espeak-ng or Open JTalk; #266: 1.4.0's must carry them."""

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
        self.assertTrue(smoke.APK_CARRIES_GPL)  # flips back to False with 1.4.1
        self.assertIsNone(smoke.gpl_problem(self.apk(*self.GRACE_APK), carries_gpl=True))
        problem = smoke.gpl_problem(self.apk(*[n for n in self.GRACE_APK if "openjtalk" not in n]), carries_gpl=True)
        self.assertIn("libopenjtalk-jni", problem)
        self.assertIsNotNone(smoke.gpl_problem(self.apk("classes.dex"), carries_gpl=True))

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

    def test_the_default_voice_is_english_pocket_s(self):
        # The service reads a request for it as an auto-filled echo (routing.py).
        self.assertEqual(smoke.DEFAULT_VOICE, "pocket-tts-en-v2026_04:alba")  # #269; Mary before


if __name__ == "__main__":
    unittest.main()
