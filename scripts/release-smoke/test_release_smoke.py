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
    """#235: the APK carries no espeak-ng or Open JTalk, so it stays MIT."""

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


class EnginesTest(unittest.TestCase):
    def test_no_kitten(self):
        self.assertNotIn("kitten-direct-v0_8", smoke.EXPECTED_ENGINES)
        self.assertIn("pocket-tts-en-v2026_04", smoke.EXPECTED_ENGINES)

    def test_the_default_voice_is_english_pocket_s(self):
        # The service reads a request for it as an auto-filled echo (routing.py).
        self.assertEqual(smoke.DEFAULT_VOICE, "pocket-tts-en-v2026_04:mary")


if __name__ == "__main__":
    unittest.main()
