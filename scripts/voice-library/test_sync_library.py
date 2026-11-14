"""sync_library.py's consent.json check, --keep-keys --update-recordings and the recording
pins (#187). Runs a copy of the script in a scratch tree, so a sync that wrongly goes
through never writes into the repo.

python3 -m unittest discover scripts/voice-library
"""
import json, shutil, subprocess, sys, tempfile, unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
from sync_library import consent_entry, pinned  # noqa: E402

RECORD = "records/datasets/some-tts-corpus.md"
SHA = "ab" * 32
NEW_SHA = "cd" * 32
PIN_SHA = "ef" * 32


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


class PinnedTest(unittest.TestCase):

    def test_a_pin_replaces_the_recording_and_nothing_else(self):
        pin = {"clip_path": "build-host:~/x/plain/anna.wav", "sha256": PIN_SHA, "duration_s": 8.0, "note": "plain"}
        m = pinned(manifest(), {"anna": pin})
        self.assertEqual((m["clip_path"], m["sha256"], m["duration_s"]), (pin["clip_path"], PIN_SHA, 8.0))
        self.assertEqual({k: v for k, v in m.items() if k not in pin}, {k: v for k, v in manifest().items() if k not in pin})
        self.assertNotIn("note", m)

    def test_no_pin_is_the_manifest(self):
        self.assertEqual(pinned(manifest(), {"bert": {}}), manifest())


class SyncFixture(unittest.TestCase):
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

    def sync(self, voices, consent_json, *flags):
        for v in voices:
            (self.lib / "voices" / f"{v['key']}.json").write_text(json.dumps(v))
        (self.lib / "consent.json").write_text(json.dumps(consent_json))
        git = ["git", "-C", str(self.lib), "-c", "user.name=t", "-c", "user.email=t@t"]
        subprocess.run(git[:3] + ["init", "-q"], check=True)
        subprocess.run(git + ["add", "."], check=True)
        subprocess.run(git + ["commit", "-q", "--allow-empty", "-m", "x"], check=True)
        return subprocess.run([sys.executable, "-O", str(self.script), "--library", str(self.lib), *flags],
                              capture_output=True, text=True)

    def configure(self, **changes):
        path = self.script.parent / "config.json"
        config = json.loads(path.read_text())
        config.update(changes)
        path.write_text(json.dumps(config))

    def shipped(self):
        return {v["key"]: v for v in json.loads(self.out.read_text())["voices"]}

    def outputs(self):
        return [p.read_bytes() for p in (self.out, self.tmp / "repo/LICENSES/pocket-voices.md",
                                         self.tmp / "repo/app/src/main/java/app/marmalade/tts/data/VoiceLibraryData.kt")]


class SyncRunTest(SyncFixture):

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



CONSENTED = consent({"some-tts-corpus": {"confidence": "high"}})


class UpdateRecordingsTest(SyncFixture):
    """--keep-keys --update-recordings (#187): the shipped voices' new recordings, nothing else."""

    def setUp(self):
        super().setUp()
        r = self.sync([manifest("anna"), manifest("bert")], CONSENTED)
        self.assertEqual(r.returncode, 0, r.stderr)
        # The library moves on: anna gets a new recording, bert a new name, and carl is newly ready.
        self.newer = [{**manifest("anna"), "sha256": NEW_SHA, "duration_s": 7.5},
                      {**manifest("bert"), "display_name_proposed": "Bertie"}, manifest("carl")]

    def test_keep_keys_alone_still_stops_on_a_changed_recording(self):
        before = self.outputs()
        r = self.sync(self.newer, CONSENTED, "--keep-keys")
        self.assertNotEqual(r.returncode, 0)
        self.assertIn("anna changed recording", r.stderr)
        self.assertIn("--update-recordings", r.stderr)
        self.assertEqual(self.outputs(), before, "nothing is written")

    def test_takes_the_new_recordings_of_exactly_the_shipped_voices_and_lists_them(self):
        r = self.sync(self.newer, CONSENTED, "--keep-keys", "--update-recordings")
        self.assertEqual(r.returncode, 0, r.stderr)
        shipped = self.shipped()
        self.assertEqual(sorted(shipped), ["anna", "bert"], "carl isn't added")
        self.assertEqual((shipped["anna"]["sha256"], shipped["anna"]["duration_s"]), (NEW_SHA, 7.5))
        self.assertEqual(shipped["bert"]["sha256"], SHA)
        self.assertIn(f"recording changed: anna {SHA[:12]} -> {NEW_SHA[:12]}", r.stdout)
        self.assertNotIn("recording changed: bert", r.stdout)
        self.assertIn("1 recording(s) changed", r.stdout)
        self.assertIn("skipped carl: not shipped yet", r.stdout)
        kotlin = (self.tmp / "repo/app/src/main/java/app/marmalade/tts/data/VoiceLibraryData.kt").read_text()
        self.assertIn(NEW_SHA, kotlin)
        self.assertIn('"Bertie"', kotlin)

    def test_needs_keep_keys(self):
        r = self.sync(self.newer, CONSENTED, "--update-recordings")
        self.assertNotEqual(r.returncode, 0)
        self.assertIn("--update-recordings goes with --keep-keys", r.stderr)


class RecordingOverridesTest(SyncFixture):
    """config.json's recording_overrides (#187): ship another file for a voice."""

    PIN = {"clip_path": "build-host:~/datasets/voice/x/refs-plain/anna.wav", "sha256": PIN_SHA,
           "duration_s": 8.25, "note": "Max picked the plain clip"}

    def test_the_pinned_recording_ships_in_place_of_the_manifest_one(self):
        self.configure(recording_overrides={"anna": self.PIN})
        r = self.sync([manifest("anna"), manifest("bert")], CONSENTED)
        self.assertEqual(r.returncode, 0, r.stderr)
        anna = self.shipped()["anna"]
        self.assertEqual((anna["clip_path"], anna["sha256"], anna["duration_s"]),
                         (self.PIN["clip_path"], PIN_SHA, 8.25))
        self.assertEqual(self.shipped()["bert"]["sha256"], SHA)
        self.assertIn(f"pinned anna: {PIN_SHA[:12]} instead of the library's {SHA[:12]}: Max picked the plain clip", r.stdout)
        kotlin = (self.tmp / "repo/app/src/main/java/app/marmalade/tts/data/VoiceLibraryData.kt").read_text()
        self.assertIn(PIN_SHA, kotlin)
        self.assertIn(PIN_SHA[:16], (self.tmp / "repo/LICENSES/pocket-voices.md").read_text())

    def test_keep_keys_compares_against_the_pinned_recording(self):
        self.configure(recording_overrides={"anna": self.PIN})
        self.assertEqual(self.sync([manifest("anna")], CONSENTED).returncode, 0)
        # The library's recording moves; the pin holds, so nothing the bundles carry changed.
        r = self.sync([{**manifest("anna"), "sha256": NEW_SHA}], CONSENTED, "--keep-keys")
        self.assertEqual(r.returncode, 0, r.stderr)
        self.assertEqual(self.shipped()["anna"]["sha256"], PIN_SHA)
        self.assertNotIn("recording changed", r.stdout)

    def test_dropping_a_pin_is_a_recording_change(self):
        self.configure(recording_overrides={"anna": self.PIN})
        self.assertEqual(self.sync([manifest("anna")], CONSENTED).returncode, 0)
        self.configure(recording_overrides={})
        self.assertNotEqual(self.sync([manifest("anna")], CONSENTED, "--keep-keys").returncode, 0)
        r = self.sync([manifest("anna")], CONSENTED, "--keep-keys", "--update-recordings")
        self.assertEqual(r.returncode, 0, r.stderr)
        self.assertIn(f"recording changed: anna {PIN_SHA[:12]} -> {SHA[:12]}, "
                      f"{self.PIN['clip_path']} -> {manifest()['clip_path']}", r.stdout)

    def test_a_pin_for_a_voice_the_sync_doesnt_ship_stops_it(self):
        self.configure(recording_overrides={"zed": self.PIN})
        r = self.sync([manifest("anna")], CONSENTED)
        self.assertNotEqual(r.returncode, 0)
        self.assertIn("recording_overrides for voices the sync doesn't ship: zed", r.stderr)
        self.assertFalse(self.out.exists())

    def test_a_pin_needs_every_field_and_a_reason(self):
        for bad, why in [({k: v for k, v in self.PIN.items() if k != "note"}, "needs exactly"),
                         ({**self.PIN, "note": " "}, "say in note why"),
                         ({**self.PIN, "sha256": "x"}, "bad sha256"),
                         ({**self.PIN, "clip_path": "/local/anna.wav"}, "clip_path"),
                         ({**self.PIN, "duration_s": 0}, "bad duration_s")]:
            self.configure(recording_overrides={"anna": bad})
            r = self.sync([manifest("anna")], CONSENTED)
            self.assertNotEqual(r.returncode, 0, why)
            self.assertIn(why, r.stderr)


class RetiredTest(SyncFixture):
    """A woman's voice that leaves the library never moves to a man's voice (#198)."""

    def setUp(self):
        super().setUp()
        bert = {**manifest("bert"), "gender": "male"}
        r = self.sync([manifest("anna"), bert, manifest("carl")], CONSENTED)
        self.assertEqual(r.returncode, 0, r.stderr)
        # anna leaves the library; her manifest stays, withdrawn.
        (self.lib / "voices/anna.json").write_text(json.dumps({**manifest("anna"), "status": "withdrawn"}))
        self.rest = [bert, manifest("carl")]

    def test_a_woman_needs_a_replacement_that_isnt_a_man(self):
        for to, why in ((None, "null (each engine's default"), ("bert", "retired anna is a woman's voice: bert is a man's")):
            self.configure(retired={"anna": to})
            r = self.sync(self.rest, CONSENTED)
            self.assertNotEqual(r.returncode, 0, to)
            self.assertIn(why, r.stderr)
        self.configure(retired={"anna": "carl"})
        r = self.sync(self.rest, CONSENTED)
        self.assertEqual(r.returncode, 0, r.stderr)

    def test_null_needs_a_manifest_that_says_man(self):
        (self.lib / "voices/anna.json").unlink()
        self.configure(retired={"anna": None})
        r = self.sync(self.rest, CONSENTED)
        self.assertNotEqual(r.returncode, 0)
        self.assertIn("null (each engine's default", r.stderr)

    def test_null_is_for_a_man_whose_manifest_says_so(self):
        (self.lib / "voices/bert.json").write_text(json.dumps({**manifest("bert"), "gender": "male", "status": "withdrawn"}))
        self.configure(retired={"anna": "carl", "bert": None})
        r = self.sync([manifest("carl")], CONSENTED)
        self.assertEqual(r.returncode, 0, r.stderr)


if __name__ == "__main__":
    unittest.main()
