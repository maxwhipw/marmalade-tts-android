"""resync_dry_run.py's arithmetic and filters (#185).

python3 -m unittest discover scripts/voice-library
"""
import json, sys, unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
from resync_dry_run import EMB_GZIP, curated_keys, emb_bytes, scenario, shippable  # noqa: E402

CONFIG = {"exclude": {"x_excl": "no licence text"}, "licences": {"CC0 1.0": {}}}
CONSENT = {"records": {"ok": {"confidence": "high"}}, "voices": {}}


def m(key, seconds=8.0, sha=None, status="ready", licence="CC0 1.0", record="records/ok.md"):
    return {"key": key, "status": status, "licence": licence, "record": record,
            "sha256": sha or key * 4, "duration_s": seconds}


class EmbBytesTest(unittest.TestCase):

    def test_the_built_sizes(self):
        # bundles.json: alba is 10.0 s, 125 frames; 2181 is 8.08 s, 101 frames.
        self.assertEqual(emb_bytes(10.0), 512004)
        self.assertEqual(emb_bytes(8.08), 413700)

    def test_capped_at_30_seconds(self):
        self.assertEqual(emb_bytes(45.0), emb_bytes(30.0))

    def test_the_formula_matches_every_built_embedding_within_a_frame(self):
        bundles = json.loads((HERE / "bundles.json").read_text())
        library = {v["sha256"]: v for v in json.loads((HERE / "library.json").read_text())["voices"]}
        checked = 0
        for built in bundles.values():
            for v in built["voices"].values():
                if v["sha256"] in library:
                    self.assertLessEqual(abs(emb_bytes(library[v["sha256"]]["duration_s"]) - v["emb"]), 4096)
                    checked += 1
        self.assertGreater(checked, 500)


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

    BUNDLES = {"pocket-tts-xx": {"size": 100_000_000, "installed": 200_000_000, "voices": {
        "alba": {"sha256": "s-alba", "emb": 512004},
        "old": {"sha256": "s-old", "emb": 413700},
        "same": {"sha256": "s-same", "emb": 450564},
    }}}
    KEPT = {"alba": {"sha256": "s-alba", "bundles": ["pocket-tts-xx"]}}

    def test_added_removed_and_kept_voices(self):
        s = scenario([m("same", 9.0, "s-same"), m("new", 10.0)], self.BUNDLES, self.KEPT,
                     shipped_before={"old", "same"}, featured={"xx": "same"})
        e = s["engines"]["pocket-tts-xx"]
        self.assertEqual((e["voices_before"], e["voices_after"], e["added"], e["removed"]), (3, 3, 1, ["old"]))
        grow = 512004 - 413700  # "new" costs 10 s, "old" freed its built size, "same" keeps its built size
        self.assertEqual(e["installed_after"] - e["installed_before"], grow)
        self.assertEqual(e["download_after"] - e["download_before"], round(grow * EMB_GZIP))
        self.assertEqual(s["needs_retiring"], ["old"])
        self.assertEqual(s["featured_missing"], [])

    def test_a_new_recording_for_a_shipped_key_is_costed_from_its_duration(self):
        s = scenario([m("old", 10.0, "s-new"), m("same", 9.0, "s-same")], self.BUNDLES, self.KEPT,
                     shipped_before={"old", "same"}, featured={"xx": "gone"})
        e = s["engines"]["pocket-tts-xx"]
        self.assertEqual(e["installed_after"] - e["installed_before"], 512004 - 413700)
        self.assertEqual(s["featured_missing"], ["gone"])


if __name__ == "__main__":
    unittest.main()
