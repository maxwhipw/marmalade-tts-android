"""sync_library.py's consent.json check. Runs a copy of the script in a scratch tree,
so a sync that wrongly goes through never writes into the repo.

python3 -m unittest discover scripts/voice-library
"""
import json, shutil, subprocess, sys, tempfile, unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
from sync_library import consent_entry  # noqa: E402

RECORD = "records/datasets/some-tts-corpus.md"
SHA = "ab" * 32


def manifest(key="anna", record=RECORD):
    return {
        "key": key, "display_name_proposed": key.title(), "gender": "female", "language": "fr",
        "accent": "fr-FR", "credit": "Some TTS corpus, CC0", "licence": "CC0 1.0", "record": record,
        "clip_path": f"build-host:~/datasets/voice/x/refs/{key}.wav", "sha256": SHA,
        "duration_s": 9.5, "status": "ready", "status_note": "",
    }


def consent(records=None, voices=None):
    return {"records": records or {}, "voices": voices or {}}


class ConsentEntryTest(unittest.TestCase):

    def test_the_record_entry(self):
        c = consent({"some-tts-corpus": {"confidence": "high", "why": "Recorded for TTS."}})
        self.assertEqual(consent_entry(manifest(), c)["confidence"], "high")

    def test_a_voice_override_replaces_the_record_fields(self):
        c = consent({"some-tts-corpus": {"confidence": "high", "why": "Recorded for TTS."}},
                    {"anna": {"confidence": "medium"}})
        e = consent_entry(manifest(), c)
        self.assertEqual((e["confidence"], e["why"]), ("medium", "Recorded for TTS."))

    def test_no_record_entry_is_none_even_with_a_voice_override(self):
        c = consent({"other-corpus": {"confidence": "high"}}, {"anna": {"confidence": "high"}})
        self.assertIsNone(consent_entry(manifest(), c))


class SyncRunTest(unittest.TestCase):
    """The whole script, against a throwaway library repo."""

    def setUp(self):
        self.tmp = Path(tempfile.mkdtemp())
        self.addCleanup(shutil.rmtree, self.tmp)
        tool = self.tmp / "repo/scripts/voice-library"
        tool.mkdir(parents=True)
        shutil.copy(HERE / "sync_library.py", tool)
        config = json.loads((HERE / "config.json").read_text())
        config.update(exclude={}, featured={}, retired={}, kept={})
        (tool / "config.json").write_text(json.dumps(config))
        (self.tmp / "repo/app/src/main/java/app/marmalade/tts/data").mkdir(parents=True)
        (self.tmp / "repo/LICENSES").mkdir()
        self.script = tool / "sync_library.py"
        self.out = tool / "library.json"
        self.lib = self.tmp / "library"
        (self.lib / "voices").mkdir(parents=True)
        (self.lib / "related-languages.json").write_text("{}")

    def sync(self, voices, consent_json):
        for v in voices:
            (self.lib / "voices" / f"{v['key']}.json").write_text(json.dumps(v))
        (self.lib / "consent.json").write_text(json.dumps(consent_json))
        git = ["git", "-C", str(self.lib), "-c", "user.name=t", "-c", "user.email=t@t"]
        subprocess.run(git[:3] + ["init", "-q"], check=True)
        subprocess.run(git + ["add", "."], check=True)
        subprocess.run(git + ["commit", "-q", "-m", "x"], check=True)
        return subprocess.run([sys.executable, "-O", str(self.script), "--library", str(self.lib)],
                              capture_output=True, text=True)

    def test_a_ready_voice_without_a_consent_entry_stops_the_sync(self):
        r = self.sync([manifest("anna"), manifest("bert", "records/datasets/no-entry.md")],
                      consent({"some-tts-corpus": {"confidence": "high"}}))
        self.assertNotEqual(r.returncode, 0)
        self.assertIn("bert: no entry in library/consent.json", r.stderr)
        self.assertFalse(self.out.exists(), "nothing is written")

    def test_a_voice_that_isnt_ready_needs_no_entry(self):
        pending = {**manifest("bert", "records/datasets/no-entry.md"), "status": "pending-max"}
        r = self.sync([manifest("anna"), pending], consent({"some-tts-corpus": {"confidence": "high"}}))
        self.assertEqual(r.returncode, 0, r.stderr)
        self.assertEqual([v["key"] for v in json.loads(self.out.read_text())["voices"]], ["anna"])

    def test_an_excluded_voice_needs_no_entry(self):
        config = json.loads((self.script.parent / "config.json").read_text())
        config["exclude"] = {"bert": "licence text missing"}
        (self.script.parent / "config.json").write_text(json.dumps(config))
        r = self.sync([manifest("anna"), manifest("bert", "records/datasets/no-entry.md")],
                      consent({"some-tts-corpus": {"confidence": "high"}}))
        self.assertEqual(r.returncode, 0, r.stderr)
        self.assertIn("skipped bert", r.stdout)


if __name__ == "__main__":
    unittest.main()
