"""resync_dry_run.py's arithmetic and filters (#185).

python3 -m unittest discover scripts/voice-library
"""
import json, sys, unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
from resync_dry_run import APK_ZIP, curated_keys, frames, latent_bytes, scenario, shippable  # noqa: E402

CONFIG = {"exclude": {"x_excl": "no licence text"}, "licences": {"CC0 1.0": {}}}
CONSENT = {"records": {"ok": {"confidence": "high"}}, "voices": {}}


def m(key, seconds=8.0, sha=None, status="ready", licence="CC0 1.0", record="records/ok.md"):
    return {"key": key, "status": status, "licence": licence, "record": record,
            "sha256": sha or key * 4, "duration_s": seconds}


class LatentBytesTest(unittest.TestCase):

    def test_the_built_sizes(self):
        # latents.json: alba is 10.0 s, 125 frames; 2181 is 8.08 s, 101 frames.
        self.assertEqual(latent_bytes(10.0), 125 * 128)
        self.assertEqual(latent_bytes(8.08), 101 * 128)

    def test_capped_at_30_seconds(self):
        self.assertEqual(latent_bytes(45.0), latent_bytes(30.0))

    def test_the_formula_matches_every_built_latent_within_a_frame(self):
        latents = json.loads((HERE / "latents.json").read_text())
        library = {v["sha256"]: v for v in json.loads((HERE / "library.json").read_text())["voices"]}
        checked = 0
        for v in latents["voices"].values():
            if v["recording_sha256"] in library:
                self.assertLessEqual(abs(frames(library[v["recording_sha256"]]["duration_s"]) - v["frames"]), 1)
                checked += 1
        self.assertGreater(checked, 40)   # 45 library voices with a latent since #274 (63 before the held voices left)


class ShippableTest(unittest.TestCase):

    def test_only_what_sync_library_would_ship(self):
        ship, skipped = shippable([
            m("a"), m("b", status="pending-max"), m("x_excl"), m("c", licence="custom"),
            m("d", record="records/none.md"), {**m("e"), "sha256": "", "duration_s": None},
        ], CONFIG, CONSENT)
        self.assertEqual([v["key"] for v in ship], ["a"])
        self.assertEqual([k for k, _ in skipped], ["x_excl", "c", "d", "e"])

    def test_a_recording_pin_counts_as_the_shipped_recording(self):
        pin = {"clip_path": "build-host:~/plain/a.wav", "sha256": "f" * 64, "duration_s": 4.0, "note": "plain"}
        ship, _ = shippable([m("a"), m("b")], {**CONFIG, "recording_overrides": {"a": pin}}, CONSENT)
        self.assertEqual([(v["sha256"], v["duration_s"]) for v in ship], [("f" * 64, 4.0), ("b" * 4, 8.0)])


class CuratedKeysTest(unittest.TestCase):

    def test_three_shapes(self):
        self.assertEqual(curated_keys('{"_comment": "", "voices": {"b": {}, "a": {}}}'), ["a", "b"])
        self.assertEqual(curated_keys('["a", "b"]'), ["a", "b"])
        self.assertEqual(curated_keys("a\n# a comment\nb  # why\n\n"), ["a", "b"])


class ScenarioTest(unittest.TestCase):

    LATENTS = {"size": 1_000_000, "voices": {
        "alba": {"recording_sha256": "s-alba", "frames": 125},
        "old": {"recording_sha256": "s-old", "frames": 101},
        "same": {"recording_sha256": "s-same", "frames": 110},
    }}
    CONFIG = {"kept": {"alba": {"sha256": "s-alba"}, "held": {"sha256": "s-held"}}, "withheld": {"held": "no"}}

    def test_added_removed_and_kept_voices(self):
        s = scenario([m("same", 9.0, "s-same"), m("new", 10.0)], self.LATENTS, self.CONFIG,
                     shipped_before={"old", "same"}, featured={"xx": "same"})
        self.assertEqual((s["voices_before"], s["voices_after"], s["added"], s["removed"]), (3, 3, 1, ["old"]))
        grow = (125 - 101) * 128  # "new" costs 10 s, "old" freed its built size, "same" keeps its built size
        self.assertEqual(s["asset_after"] - s["asset_before"], grow)
        self.assertEqual(s["apk_delta"], round(grow * APK_ZIP))
        self.assertEqual(s["needs_retiring"], ["old"])
        self.assertEqual(s["featured_missing"], [])

    def test_a_new_recording_for_a_shipped_key_is_costed_from_its_duration(self):
        s = scenario([m("old", 10.0, "s-new"), m("same", 9.0, "s-same")], self.LATENTS, self.CONFIG,
                     shipped_before={"old", "same"}, featured={"xx": "gone"})
        self.assertEqual(s["asset_after"] - s["asset_before"], (125 - 101) * 128)
        self.assertEqual(s["featured_missing"], ["gone"])

    def test_a_withheld_kept_voice_gets_no_latent(self):
        s = scenario([m("same", 9.0, "s-same"), m("old", 8.0, "s-old")], self.LATENTS, self.CONFIG,
                     shipped_before={"old", "same"}, featured={})
        self.assertEqual((s["voices_after"], s["added"]), (3, 0))


if __name__ == "__main__":
    unittest.main()
