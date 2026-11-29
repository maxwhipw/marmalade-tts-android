"""repack_latents.py (#254): dropping voices from the APK's latents copies the rest byte for byte.

python3 -m unittest discover scripts/voice-library
"""
import hashlib, json, sys, unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
import repack_latents as R  # noqa: E402


def latents_of(frames):
    """(blob, latents.json dict) for voices key -> frame count, as build_latents.py lays them out."""
    blob, voices = bytearray(), {}
    for i, (key, n) in enumerate(sorted(frames.items())):
        raw = bytes([i + 1]) * (n * R.FRAME_BYTES)
        voices[key] = {"offset": len(blob), "frames": n, "sha256": hashlib.sha256(raw).hexdigest(),
                       "recording_sha256": key * 4}
        blob += raw
    return bytes(blob), {"asset": R.ASSET, "size": len(blob), "sha256": hashlib.sha256(blob).hexdigest(),
                         "checked_against": {"pocket-tts-fr": {"projection_sha256": "fr", "worst_relative_difference": 3e-7}}, "voices": voices}


class RealFilesTest(unittest.TestCase):

    def test_nothing_to_drop_reproduces_the_committed_files(self):
        library = json.loads((HERE / "library.json").read_text())
        config = json.loads((HERE / "config.json").read_text())
        latents = json.loads(R.JSON.read_text())
        blob, new, dropped = R.repack(R.BIN.read_bytes(), latents, R.wanted(library, config))
        self.assertEqual(dropped, [])
        self.assertEqual(blob, R.BIN.read_bytes())
        self.assertEqual(new, latents)
        self.assertEqual(R.kt_file(new["voices"], len(blob)), R.KT.read_text())


class RepackTest(unittest.TestCase):

    def setUp(self):
        self.blob, self.latents = latents_of({"bert": 2, "carl": 3, "dora": 1})

    def test_drops_a_voice_and_moves_the_rest_up(self):
        want = {"bert": "bert" * 4, "dora": "dora" * 4}
        blob, new, dropped = R.repack(self.blob, self.latents, want)
        self.assertEqual(dropped, ["carl"])
        self.assertEqual(list(new["voices"]), ["bert", "dora"])
        self.assertEqual(new["voices"]["dora"]["offset"], 2 * R.FRAME_BYTES)
        old = self.latents["voices"]["dora"]
        self.assertEqual(blob[new["voices"]["dora"]["offset"]:], self.blob[old["offset"]:old["offset"] + R.FRAME_BYTES])
        self.assertEqual((new["size"], new["sha256"]), (len(blob), hashlib.sha256(blob).hexdigest()))
        self.assertEqual(new["checked_against"], self.latents["checked_against"])

    def test_refuses_anything_but_a_removal(self):
        cases = [({"bert": "bert" * 4, "erik": "erik" * 4}, "no latent yet for erik"),
                 ({"bert": "new!" * 4}, "recording changed for bert"),
                 ({"bert": "bert" * 4, "carl": "carl" * 4}, None)]
        for want, why in cases:
            if why is None:
                R.repack(self.blob, self.latents, want)
                continue
            with self.assertRaises(SystemExit) as e:
                R.repack(self.blob, self.latents, want)
            self.assertIn(why, str(e.exception))

    def test_add_takes_new_voices_from_the_run_and_keeps_every_other_byte(self):
        # The run re-encoded bert differently (another ORT build): bert keeps the bytes from here.
        b_blob, b_latents = latents_of({"bert": 2, "erik": 4})
        b_latents["checked_against"] = {"pocket-tts-fr": {"projection_sha256": "fr", "worst_relative_difference": 5e-7}}
        want = {"bert": "bert" * 4, "carl": "carl" * 4, "dora": "dora" * 4, "erik": "erik" * 4}
        blob, new, dropped = R.repack(self.blob, self.latents, want, (b_blob, b_latents))
        self.assertEqual(dropped, [])
        self.assertEqual(list(new["voices"]), ["bert", "carl", "dora", "erik"])
        self.assertEqual(blob[:-4 * R.FRAME_BYTES], self.blob)
        e = b_latents["voices"]["erik"]
        self.assertEqual(blob[-4 * R.FRAME_BYTES:], b_blob[e["offset"]:])
        self.assertEqual(new["voices"]["erik"]["sha256"], e["sha256"])
        self.assertEqual(new["checked_against"]["pocket-tts-fr"]["worst_relative_difference"], 5e-7)
        self.assertEqual(self.latents["checked_against"]["pocket-tts-fr"]["worst_relative_difference"], 3e-7)

    def test_add_replaces_a_voice_whose_recording_changed_and_nothing_else(self):
        b_blob, b_latents = latents_of({"bert": 2, "carl": 5})
        b_latents["voices"]["carl"]["recording_sha256"] = "recut"
        want = {"bert": "bert" * 4, "carl": "recut", "dora": "dora" * 4}
        blob, new, _ = R.repack(self.blob, self.latents, want, (b_blob, b_latents))
        e = b_latents["voices"]["carl"]
        self.assertEqual((new["voices"]["carl"]["frames"], new["voices"]["carl"]["sha256"]), (5, e["sha256"]))
        old = self.latents["voices"]
        self.assertEqual(blob[:2 * R.FRAME_BYTES], self.blob[:2 * R.FRAME_BYTES])   # bert, from here
        self.assertEqual(blob[-R.FRAME_BYTES:], self.blob[old["dora"]["offset"]:])  # dora, from here

    def test_add_refuses_a_run_without_the_recording_or_checked_against_another_projection(self):
        want = {"bert": "bert" * 4, "erik": "erik" * 4}
        b_blob, b_latents = latents_of({"erik": 1})
        b_latents["voices"]["erik"]["recording_sha256"] = "other"
        with self.assertRaises(SystemExit) as e:
            R.repack(self.blob, self.latents, want, (b_blob, b_latents))
        self.assertIn("no latent of the recording to ship for erik", str(e.exception))
        b_blob, b_latents = latents_of({"erik": 1})
        b_latents["checked_against"] = {"pocket-tts-de": {"projection_sha256": "x", "worst_relative_difference": 0}}
        with self.assertRaises(SystemExit) as e:
            R.repack(self.blob, self.latents, want, (b_blob, b_latents))
        self.assertIn("checked pocket-tts-de against another projection", str(e.exception))

    def test_refuses_a_blob_that_isnt_the_one_recorded(self):
        with self.assertRaises(SystemExit) as e:
            R.repack(self.blob[:-1] + b"\x00", self.latents, {"bert": "bert" * 4})
        self.assertIn("doesn't match latents.json", str(e.exception))

    def test_refuses_to_drop_a_golden_voice(self):
        blob, latents = latents_of({"alba": 1, "bert": 1})
        with self.assertRaises(SystemExit) as e:
            R.repack(blob, latents, {"bert": "bert" * 4})
        self.assertIn("alba feed latent-golden.json", str(e.exception))


if __name__ == "__main__":
    unittest.main()
