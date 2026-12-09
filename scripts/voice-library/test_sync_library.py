"""sync_library.py's consent.json check, --keep-keys --update-recordings and the recording
pins (#187). Runs a copy of the script in a scratch tree, so a sync that wrongly goes
through never writes into the repo.

python3 -m unittest discover scripts/voice-library
"""
import json, re, shutil, subprocess, sys, tempfile, unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
from sync_library import changed_lines, consent_entry, engine_languages, pinned  # noqa: E402

RECORD = "records/datasets/some-tts-corpus.md"
SHA = "ab" * 32
NEW_SHA = "cd" * 32
PIN_SHA = "ef" * 32


def manifest(key="anna", record=RECORD):
    return {
        "key": key, "display_name_proposed": key.title(), "gender": "female", "language": "fr",
        "accent": "fr-FR", "credit": "Some TTS corpus, CC0", "licence": "CC0 1.0", "record": record,
        "clip_path": f"curator-box:~/datasets/voice/x/refs/{key}.wav", "sha256": SHA,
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
        shutil.copy(HERE / "licences.py", tool)
        config = json.loads((HERE / "config.json").read_text())
        config.update(exclude={}, featured={}, retired={}, kept={}, withheld={}, recording_overrides={}, held={}, add=[], name_overrides={}, published_names={}, sort_names={},
                      attribution_table="notices.md", release_list="release.tsv", consent_exceptions={})
        (tool / "config.json").write_text(json.dumps(config))
        data = self.tmp / "repo/app/src/main/java/app/marmalade/tts/data"
        data.mkdir(parents=True)
        # The engines' languages (#259: add refuses a voice no engine would offer).
        shutil.copy(HERE.parents[1] / "app/src/main/java/app/marmalade/tts/data/PocketLanguages.kt", data)
        (self.tmp / "repo/LICENSES").mkdir()
        self.script = tool / "sync_library.py"
        self.out = tool / "library.json"
        self.lib = self.tmp / "library"
        (self.lib / "voices").mkdir(parents=True)
        (self.lib / "related-languages.json").write_text("{}")

    def sync(self, voices, consent_json, *flags, rows=None, add=None, release=None):
        # config.json's add (#256): by default every ready, non-excluded voice given, as the full sync shipped before.
        exclude = json.loads((self.script.parent / "config.json").read_text())["exclude"]
        self.configure(add=add if add is not None else [v["key"] for v in voices if v["status"] == "ready" and v["key"] not in exclude])
        for v in voices:
            (self.lib / "voices" / f"{v['key']}.json").write_text(json.dumps(v))
        (self.lib / "consent.json").write_text(json.dumps(consent_json))
        # data-curator's redistribution table (#203): by default a CC0 row for every voice.
        rows = rows if rows is not None else {v["key"]: f"Credit, CC0 1.0. Source: https://example.org/{v['key']}"
                                              for v in voices}
        (self.lib / "notices.md").write_text("| Key | Record | Verdict | Why | Attribution string |\n|---|---|---|---|---|\n" + "".join(
            f"| `{k}` | [r](r.md) | yes | why | {attribution} |\n" for k, attribution in rows.items()))
        # data-curator's release list (#276): by default a `ship` row, with its record, for every voice given.
        release = release if release is not None else {v["key"]: "ship" for v in voices}
        records = {v["key"]: v.get("record", RECORD) for v in voices}
        (self.lib / "release.tsv").write_text("language\tkey\trelease\trecord\tnote\n" + "".join(
            f"fr\t{k}\t{r}\t{records.get(k, RECORD)}\t\n" for k, r in release.items()))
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

    def test_library_json_names_the_build_host_neutrally(self):
        r = self.sync([manifest("anna")], consent({"some-tts-corpus": {"confidence": "high"}}))
        self.assertEqual(r.returncode, 0, r.stderr)
        self.assertEqual(json.loads(self.out.read_text())["voices"][0]["clip_path"],
                         "build-host:~/datasets/voice/x/refs/anna.wav")

    def test_a_clip_path_with_no_host_stops_the_sync(self):
        r = self.sync([{**manifest("anna"), "clip_path": "/local/anna.wav"}],
                      consent({"some-tts-corpus": {"confidence": "high"}}))
        self.assertNotEqual(r.returncode, 0)
        self.assertIn("anna: clip_path '/local/anna.wav'", r.stderr)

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
        self.assertEqual(sorted(self.shipped()), ["anna"])

    def test_a_share_alike_voice_stops_the_sync(self):
        # #253: no CC BY-SA or NC-SA voice ships, even when ready and with consent.
        for licence in ("CC BY-SA 4.0", "CC-BY-NC-SA-4.0", "CC BY-NC 4.0"):   # NC alone too (#254)
            with self.subTest(licence=licence):
                r = self.sync([manifest("anna"), {**manifest("bert"), "licence": licence}], CONSENTED)
                self.assertNotEqual(r.returncode, 0)
                self.assertIn("bert: licence", r.stderr)
                self.assertIn("share-alike, non-commercial or no-derivatives", r.stderr)
                self.assertFalse(self.out.exists(), "nothing is written")

    def test_a_licences_entry_for_one_stops_the_sync(self):
        # #254: config.json maps no share-alike, non-commercial or no-derivatives licence, so none can be re-added quietly.
        self.configure(licences={**json.loads((HERE / "config.json").read_text())["licences"],
                                 "CC BY-NC 4.0": {"id": "CC-BY-NC-4.0", "short": "CC BY-NC 4.0"}})
        r = self.sync([manifest("anna")], CONSENTED)
        self.assertNotEqual(r.returncode, 0)
        self.assertIn("config.json licences maps share-alike/non-commercial/no-derivatives licences (CC BY-NC 4.0)", r.stderr)

    def test_a_kept_share_alike_voice_stops_the_sync(self):
        # #254: a kept voice (outside the library's ready set) is checked by its manifest's licence too.
        self.configure(kept={"bert": {"sha256": SHA, "clip_path": "build-host:~/b.wav", "language": "fr"}})
        r = self.sync([manifest("anna"), {**manifest("bert"), "licence": "CC BY-SA 4.0", "status": "pending-max"}],
                      CONSENTED)
        self.assertNotEqual(r.returncode, 0)
        self.assertIn("kept voices under a share-alike/non-commercial/no-derivatives licence: bert (CC BY-SA 4.0)", r.stderr)



CONSENTED = consent({"some-tts-corpus": {"confidence": "high"}})


class NoticesTest(SyncFixture):
    """#203: each shipped voice's public source link and change note, from data-curator's table."""

    def test_the_source_link_and_change_note_reach_the_app_and_the_licence_table(self):
        rows = {"anna": "Anna, Some corpus. Licence: CC BY 4.0 (https://creativecommons.org/licenses/by/4.0/). "
                        "Source: https://example.org/anna. Clip joined from two lines, trimmed, level-adjusted, "
                        "resampled to 24 kHz and re-encoded by Marmalade.",
                "bert": "Bert, CC0 1.0. Source: https://example.org/bert"}
        r = self.sync([manifest("anna"), manifest("bert")], CONSENTED, rows=rows)
        self.assertEqual(r.returncode, 0, r.stderr)
        kt = (self.tmp / "repo/app/src/main/java/app/marmalade/tts/data/VoiceLibraryData.kt").read_text()
        self.assertIn('"anna" to VoiceNotice("https://example.org/anna", "Clip joined from two lines, trimmed, '
                      'level-adjusted, resampled to 24 kHz and re-encoded by Marmalade.")', kt)
        self.assertIn('"bert" to VoiceNotice("https://example.org/bert", null)', kt)
        md = (self.tmp / "repo/LICENSES/pocket-voices.md").read_text()
        self.assertIn("| https://example.org/anna | Clip joined from two lines", md)
        self.assertNotIn("records/datasets", md, "data-curator's record paths are private")

    def test_a_shipped_voice_without_a_row_stops_the_sync(self):
        r = self.sync([manifest("anna"), manifest("bert")], CONSENTED, rows={"anna": "A, CC0. Source: https://example.org/a"})
        self.assertNotEqual(r.returncode, 0)
        self.assertIn("no row in data-curator's notices.md for bert", r.stderr)
        self.assertFalse(self.out.exists(), "nothing is written")

    def test_notices_dont_change_the_fingerprint(self):
        self.assertEqual(self.sync([manifest("anna")], CONSENTED).returncode, 0)
        before = (self.tmp / "repo/app/src/main/java/app/marmalade/tts/data/VoiceLibraryData.kt").read_text()
        r = self.sync([manifest("anna")], CONSENTED, rows={"anna": "A, CC0. Source: https://example.org/elsewhere"})
        self.assertEqual(r.returncode, 0, r.stderr)
        after = (self.tmp / "repo/app/src/main/java/app/marmalade/tts/data/VoiceLibraryData.kt").read_text()
        fp = lambda kt: next(line for line in kt.splitlines() if "FINGERPRINT" in line)
        self.assertEqual(fp(before), fp(after))
        self.assertNotEqual(before, after)

    def test_a_withheld_voice_keeps_its_notice_but_leaves_the_licence_table(self):
        self.assertEqual(self.sync([manifest("anna"), manifest("bert")], CONSENTED).returncode, 0)
        self.configure(withheld={"bert": "parked"})   # parked after it shipped; add refuses a withheld voice
        r = self.sync([manifest("anna"), manifest("bert")], CONSENTED)
        self.assertEqual(r.returncode, 0, r.stderr)
        kt = (self.tmp / "repo/app/src/main/java/app/marmalade/tts/data/VoiceLibraryData.kt").read_text()
        self.assertIn('"bert" to VoiceNotice(', kt)
        md = (self.tmp / "repo/LICENSES/pocket-voices.md").read_text()
        self.assertIn("| `anna` |", md)
        self.assertNotIn("| `bert` |", md)

    def test_a_kept_voice_whose_language_isnt_its_manifests_stops_the_sync(self):
        # #259: the engine that offers a voice is its clip's language's; config.json and the manifest must agree.
        self.configure(kept={"kira": {"sha256": SHA, "clip_path": "build-host:~/k.wav", "language": "ja"}})
        r = self.sync([manifest("anna"), {**manifest("kira"), "status": "pending-max"}], CONSENTED)
        self.assertNotEqual(r.returncode, 0)
        self.assertIn("kept voices whose language isn't their manifest's: kira (config.json 'ja', manifest 'fr')", r.stderr)

    def test_a_kept_voice_that_isnt_ready_must_be_withheld(self):
        # #274: a kept voice data-curator doesn't mark ready (fm44) leaves the build like a held one.
        self.configure(kept={"kira": {"sha256": SHA, "clip_path": "build-host:~/k.wav", "language": "fr"}})
        r = self.sync([manifest("anna"), {**manifest("kira"), "status": "pending-max"}], CONSENTED)
        self.assertNotEqual(r.returncode, 0)
        self.assertIn("consent trail: these shipped voices have no ready data-curator record", r.stderr)
        self.assertIn("kira (pending-max)", r.stderr)
        self.configure(withheld={"kira": "held"})
        r = self.sync([manifest("anna"), {**manifest("kira"), "status": "pending-max"}], CONSENTED)
        self.assertEqual(r.returncode, 0, r.stderr)
        self.assertIn('val withheld: Set<String> = setOf("kira")', self.outputs()[2].decode())

    def test_a_kept_voice_gets_a_row_from_its_manifest(self):
        cleared = {**manifest("kira"), "credit": "Kira Corpus, CC0"}   # ready, but not in add: stays a kept voice
        self.configure(kept={"kira": {"sha256": SHA, "clip_path": "build-host:~/k.wav", "language": "fr"}})
        r = self.sync([manifest("anna"), cleared], CONSENTED, add=["anna"])
        self.assertEqual(r.returncode, 0, r.stderr)
        md = (self.tmp / "repo/LICENSES/pocket-voices.md").read_text()
        self.assertIn("| `kira` | Kira * | fr-FR | CC0 1.0 | Kira Corpus | https://example.org/kira |", md)


class ConsentTrailTest(SyncFixture):
    """#276 (Max, 2026-11-27): every shipped voice traces back to a `ship` row of data-curator's release list."""

    def setUp(self):
        super().setUp()
        self.configure(kept={"kira": {"sha256": SHA, "clip_path": "build-host:~/k.wav", "language": "fr"}})

    def trail(self):
        kt = self.outputs()[2].decode()
        block = kt.split("val consentRecords: Map<String, String> = mapOf(")[1].split("    )")[0]
        return [line.strip() for line in block.strip().splitlines()]

    def test_every_shipped_voice_library_and_kept_names_its_record(self):
        r = self.sync([manifest("anna"), manifest("bert", "records/datasets/other.md"), manifest("kira")],
                      consent({"some-tts-corpus": {}, "other": {}}), add=["anna", "bert"])
        self.assertEqual(r.returncode, 0, r.stderr)
        self.assertEqual(self.trail(), [f'"anna" to "{RECORD}",', '"bert" to "records/datasets/other.md",', f'"kira" to "{RECORD}",'])

    def test_a_withheld_voice_has_no_trail_and_needs_none(self):
        self.configure(withheld={"kira": "parked"})
        r = self.sync([manifest("anna"), {**manifest("kira"), "status": "pending-max"}], CONSENTED, add=["anna"],
                      release={"anna": "ship"})
        self.assertEqual(r.returncode, 0, r.stderr)
        self.assertEqual(self.trail(), [f'"anna" to "{RECORD}",'])

    def test_a_shipped_voice_the_release_list_doesnt_ship_stops_the_sync(self):
        before = self.sync([manifest("anna"), manifest("kira")], CONSENTED, add=["anna"])
        self.assertEqual(before.returncode, 0, before.stderr)
        written = self.outputs()
        for release, why in (({"anna": "ship", "kira": "withhold"}, "kira (release list: withhold)"),
                             ({"anna": "ship"}, "kira (release list: no row)")):
            r = self.sync([manifest("anna"), manifest("kira")], CONSENTED, add=["anna"], release=release)
            self.assertNotEqual(r.returncode, 0)
            self.assertIn("consent trail: these shipped voices have no ready data-curator record", r.stderr)
            self.assertIn(why, r.stderr)
            self.assertEqual(self.outputs(), written, "nothing is written")

    def test_a_documented_exception_is_its_own_trail(self):
        self.configure(consent_exceptions={"kira": "the speaker's own recording"})
        r = self.sync([manifest("anna"), manifest("kira")], CONSENTED, add=["anna"], release={"anna": "ship"})
        self.assertEqual(r.returncode, 0, r.stderr)
        self.assertEqual(self.trail(), [f'"anna" to "{RECORD}",', '"kira" to "the speaker\'s own recording",'])

    def test_an_exception_for_a_voice_not_shipped_or_with_a_row_stops_the_sync(self):
        for key in ("nobody", "kira"):   # kira has a release-list row by default
            self.configure(consent_exceptions={key: "x"})
            r = self.sync([manifest("anna"), manifest("kira")], CONSENTED, add=["anna"])
            self.assertNotEqual(r.returncode, 0)
            self.assertIn(f"consent_exceptions for voices the app doesn't ship, or that have a release-list row (drop the exception): {key}", r.stderr)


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


class NameOverridesTest(SyncFixture):
    """config.json's name_overrides (#283): a display name other than the manifest's."""

    def kotlin(self):
        return (self.tmp / "repo/app/src/main/java/app/marmalade/tts/data/VoiceLibraryData.kt").read_text()

    def credits(self):
        return (self.tmp / "repo/LICENSES/pocket-voices.md").read_text()

    def test_the_override_names_the_voice_and_the_credits_keep_the_published_name(self):
        # A capital letter only (robert -> Robert): the credit stays exactly as published, with no "shown as".
        self.configure(name_overrides={"anna": "Annie", "bert": "Bert"})
        r = self.sync([{**manifest("anna"), "display_name_proposed": "anna"}, {**manifest("bert"), "display_name_proposed": "bert"},
                       manifest("carl")], CONSENTED)
        self.assertEqual(r.returncode, 0, r.stderr)
        self.assertRegex(self.kotlin(), r'SharedVoice\("anna", "Annie", .*, publishedName = "anna"\),')
        self.assertRegex(self.kotlin(), r'SharedVoice\("bert", "Bert", .*, publishedName = "bert"\),')
        self.assertRegex(self.kotlin(), r'SharedVoice\("carl", "Carl", .*"\),\n')
        self.assertNotIn('publishedName = "Carl"', self.kotlin())
        self.assertIn("| `anna` | anna (shown as Annie) |", self.credits())
        self.assertIn("| `bert` | bert |", self.credits())
        self.assertIn("| `carl` | Carl |", self.credits())

    def test_a_rename_keeps_the_voice_where_it_was_in_the_list(self):
        # #381 q2: sorted by the published name, so "Zed" renamed "Aaron" stays last (the first man is a fallback).
        self.configure(name_overrides={"zed": "Aaron"})
        r = self.sync([{**manifest("zed"), "display_name_proposed": "Zed"}, manifest("bert"), manifest("carl")], CONSENTED)
        self.assertEqual(r.returncode, 0, r.stderr)
        order = re.findall(r'SharedVoice\("([a-z]+)"', self.kotlin())
        self.assertEqual(order, ["bert", "carl", "zed"])

    def test_a_sort_name_keeps_a_voice_whose_published_name_changed_where_it_was(self):
        # #385: ramone, shown as Ramone since 1.x, is Lukas published as floyd2026; he still sorts as Ramone.
        self.configure(published_names={"rob": "aaa2026"}, sort_names={"rob": "Rob"})
        r = self.sync([{**manifest("rob"), "display_name_proposed": "Lukas"}, manifest("bert"), manifest("carl")], CONSENTED)
        self.assertEqual(r.returncode, 0, r.stderr)
        self.assertEqual(re.findall(r'SharedVoice\("([a-z]+)"', self.kotlin()), ["bert", "carl", "rob"])
        self.assertRegex(self.kotlin(), r'SharedVoice\("rob", "Lukas", .*, publishedName = "aaa2026"\),')
        self.assertIn("| `rob` | aaa2026 (shown as Lukas) |", self.credits())

    def test_a_sort_name_for_a_voice_the_sync_doesnt_ship_or_an_empty_one_stops_it(self):
        for names, why in [({"zed": "Zed"}, "zed"), ({"anna": " "}, "anna")]:
            self.configure(sort_names=names)
            r = self.sync([manifest("anna")], CONSENTED)
            self.assertNotEqual(r.returncode, 0)
            self.assertIn(f"sort_names for voices the sync doesn't ship, or empty: {why}", r.stderr)

    def test_published_names_give_the_credit_its_full_name(self):
        # ssa150803: data-curator's proposed name is already "SSA"; the credits keep "SSA150803" (#381).
        self.configure(name_overrides={"anna": "Nicole"}, published_names={"anna": "ANNA150803"})
        r = self.sync([{**manifest("anna"), "display_name_proposed": "ANNA"}], CONSENTED)
        self.assertEqual(r.returncode, 0, r.stderr)
        self.assertRegex(self.kotlin(), r'SharedVoice\("anna", "Nicole", .*, publishedName = "ANNA150803"\),')
        self.assertIn("| `anna` | ANNA150803 (shown as Nicole) |", self.credits())

    def test_a_published_name_for_a_voice_the_sync_doesnt_ship_or_an_empty_one_stops_it(self):
        for names, why in [({"zed": "Zed"}, "zed"), ({"anna": " "}, "anna")]:
            self.configure(published_names=names)
            r = self.sync([manifest("anna")], CONSENTED)
            self.assertNotEqual(r.returncode, 0)
            self.assertIn(f"published_names for voices the sync doesn't ship, or empty: {why}", r.stderr)

    def test_an_override_for_a_voice_the_sync_doesnt_ship_or_an_empty_one_stops_it(self):
        for names, why in [({"zed": "Zed"}, "zed"), ({"anna": " "}, "anna")]:
            self.configure(name_overrides=names)
            r = self.sync([manifest("anna")], CONSENTED)
            self.assertNotEqual(r.returncode, 0)
            self.assertIn(f"name_overrides for voices the sync doesn't ship, or empty: {why}", r.stderr)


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
                      f"{self.PIN['clip_path']} -> build-host:~/datasets/voice/x/refs/anna.wav", r.stdout)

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
        for to, why in ((None, "null (each engine's first man"), ("bert", "retired anna is a woman's voice: bert is a man's")):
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
        self.assertIn("null (each engine's first man", r.stderr)

    def test_null_is_for_a_man_whose_manifest_says_so(self):
        (self.lib / "voices/bert.json").write_text(json.dumps({**manifest("bert"), "gender": "male", "status": "withdrawn"}))
        self.configure(retired={"anna": "carl", "bert": None})
        r = self.sync([manifest("carl")], CONSENTED)
        self.assertEqual(r.returncode, 0, r.stderr)


class HeldTest(SyncFixture):
    """config.json's held (#256): a shipped voice data-curator no longer marks ready stays until Max rules."""

    def setUp(self):
        super().setUp()
        r = self.sync([manifest("anna"), manifest("bert")], CONSENTED)
        self.assertEqual(r.returncode, 0, r.stderr)
        # data-curator's strict pass holds bert for Max (and its consent.json loses the entry).
        self.bert = {**manifest("bert", "records/datasets/no-entry.md"), "status": "pending-max",
                     "display_name_proposed": "Bertie"}

    def test_without_an_entry_the_sync_stops(self):
        before = self.outputs()
        r = self.sync([manifest("anna"), self.bert], CONSENTED)
        self.assertNotEqual(r.returncode, 0)
        self.assertIn("bert left the library; add each to config.json's held", r.stderr)
        self.assertEqual(self.outputs(), before, "nothing is written")

    def test_a_held_voice_keeps_shipping_with_the_librarys_metadata(self):
        self.configure(held={"bert": {"status": "pending-max", "reason": "strict consent pass"}}, withheld={"bert": "held"})
        r = self.sync([manifest("anna"), self.bert], CONSENTED)
        self.assertEqual(r.returncode, 0, r.stderr)
        self.assertEqual(sorted(self.shipped()), ["anna", "bert"])
        self.assertIn('"Bertie"', self.outputs()[2].decode())
        self.assertIn("held (pending-max) bert: strict consent pass", r.stdout)

    def test_a_status_change_stops_the_sync(self):
        self.configure(held={"bert": {"status": "pending-max", "reason": "strict consent pass"}}, withheld={"bert": "held"})
        r = self.sync([manifest("anna"), {**self.bert, "status": "blocked"}], CONSENTED)
        self.assertNotEqual(r.returncode, 0)
        self.assertIn("held bert: data-curator", r.stderr)
        self.assertIn("Max may have ruled", r.stderr)
        r = self.sync([manifest("anna"), manifest("bert")], CONSENTED)
        self.assertNotEqual(r.returncode, 0)
        self.assertIn("held bert is ready again", r.stderr)

    def test_a_held_voice_must_be_withheld(self):
        # #274 (Max, 2026-11-27): a release carries only cleared voices; a held one leaves the build.
        self.configure(held={"bert": {"status": "pending-max", "reason": "strict consent pass"}})
        r = self.sync([manifest("anna"), self.bert], CONSENTED)
        self.assertNotEqual(r.returncode, 0)
        self.assertIn("held bert: a held voice leaves the build until Max clears it", r.stderr)

    def test_the_app_lists_the_withheld_voices_and_their_rows_leave_the_licence_table(self):
        self.configure(held={"bert": {"status": "pending-max", "reason": "strict consent pass"}}, withheld={"bert": "held"})
        r = self.sync([manifest("anna"), self.bert], CONSENTED)
        self.assertEqual(r.returncode, 0, r.stderr)
        self.assertIn('val withheld: Set<String> = setOf("bert")', self.outputs()[2].decode())
        self.assertNotIn("| `bert` |", self.outputs()[1].decode())
        self.assertIn("ready again", self.sync([manifest("anna"), manifest("bert")], CONSENTED).stderr)

    def test_withholding_a_voice_changes_the_fingerprint(self):
        # The app reseeds its rows on a new fingerprint, so the withheld voice's rows are pruned.
        fp = lambda: next(line for line in self.outputs()[2].decode().splitlines() if "FINGERPRINT" in line)
        before = fp()
        self.configure(withheld={"bert": "parked"})
        self.assertEqual(self.sync([manifest("anna"), manifest("bert")], CONSENTED).returncode, 0)
        self.assertNotEqual(fp(), before)

    def test_a_withheld_voice_cant_be_featured_or_a_replacement(self):
        self.configure(withheld={"bert": "parked"}, featured={"fr": "bert"})
        r = self.sync([manifest("anna"), manifest("bert")], CONSENTED)
        self.assertNotEqual(r.returncode, 0)
        self.assertIn("featured fr: bert is withheld", r.stderr)

    def test_held_never_adds_a_voice(self):
        self.configure(held={"carl": {"status": "pending-max", "reason": "x"}})
        r = self.sync([manifest("anna"), manifest("bert"), {**manifest("carl"), "status": "pending-max"}], CONSENTED)
        self.assertNotEqual(r.returncode, 0)
        self.assertIn("held carl: the app doesn't ship it", r.stderr)

    def test_a_held_voice_cant_also_be_excluded(self):
        self.configure(held={"bert": {"status": "pending-max", "reason": "x"}}, withheld={"bert": "held"},
                       exclude={"bert": "licence text"})
        r = self.sync([manifest("anna"), self.bert], CONSENTED)
        self.assertNotEqual(r.returncode, 0)
        self.assertIn("held bert is also excluded", r.stderr)

    def test_an_entry_needs_a_status_and_a_reason(self):
        for bad in ({"status": "pending-max"}, {"status": "ready", "reason": "x"}, {"status": "blocked", "reason": " "}):
            self.configure(held={"bert": bad}, withheld={"bert": "held"})
            r = self.sync([manifest("anna"), self.bert], CONSENTED)
            self.assertNotEqual(r.returncode, 0, bad)
            self.assertIn("held bert: needs exactly status", r.stderr)

    def test_a_held_voice_still_needs_an_allowed_licence(self):
        self.configure(held={"bert": {"status": "pending-max", "reason": "x"}}, withheld={"bert": "held"})
        r = self.sync([manifest("anna"), {**self.bert, "licence": "CC BY-SA 4.0"}], CONSENTED)
        self.assertNotEqual(r.returncode, 0)
        self.assertIn("bert: licence 'CC BY-SA 4.0' is share-alike", r.stderr)


class AddTest(SyncFixture):
    """config.json's add (#256): the app ships what it shipped plus the listed voices, nothing else."""

    def setUp(self):
        super().setUp()
        r = self.sync([manifest("anna")], CONSENTED)
        self.assertEqual(r.returncode, 0, r.stderr)
        self.ready = [manifest("anna"), manifest("bert"), manifest("carl")]

    def test_only_listed_voices_are_added(self):
        r = self.sync(self.ready, CONSENTED, add=["carl"])
        self.assertEqual(r.returncode, 0, r.stderr)
        self.assertEqual(sorted(self.shipped()), ["anna", "carl"])
        self.assertIn("added 1: carl", r.stdout)
        self.assertIn("1 other ready voice(s) left out", r.stdout)

    def test_an_empty_list_keeps_what_ships(self):
        r = self.sync(self.ready, CONSENTED, add=[])
        self.assertEqual(r.returncode, 0, r.stderr)
        self.assertEqual(sorted(self.shipped()), ["anna"])

    def test_keep_keys_adds_nothing(self):
        r = self.sync(self.ready, CONSENTED, "--keep-keys", add=["carl"])
        self.assertEqual(r.returncode, 0, r.stderr)
        self.assertEqual(sorted(self.shipped()), ["anna"])
        self.assertIn("skipped carl: not shipped yet (--keep-keys)", r.stdout)

    def test_keep_keys_ignores_even_voices_that_cant_ship(self):
        r = self.sync(self.ready + [{**manifest("dora"), "status": "pending-max"}], CONSENTED, "--keep-keys",
                      add=["dora", "zed"])
        self.assertEqual(r.returncode, 0, r.stderr)
        self.assertEqual(sorted(self.shipped()), ["anna"])

    def test_the_dry_run_lists_a_pinned_or_featured_voice_that_cant_ship(self):
        pin = {"clip_path": "build-host:~/d.wav", "sha256": PIN_SHA, "duration_s": 8.0, "note": "cut"}
        self.configure(recording_overrides={"dora": pin}, featured={"fr": "dora"})
        r = self.sync(self.ready + [{**manifest("dora"), "status": "pending-max"}], CONSENTED, "--dry-run", add=["dora"])
        self.assertEqual(r.returncode, 0, r.stderr)
        self.assertIn("WOULD FAIL dora: pending-max", r.stdout)
        r = self.sync(self.ready + [{**manifest("dora"), "status": "pending-max"}], CONSENTED, add=["dora"])
        self.assertNotEqual(r.returncode, 0)
        self.assertIn("dora: pending-max", r.stderr)

    def test_a_voice_no_engine_would_offer_cant_be_added(self):
        # #259: a voice is offered only by its own language's engine; Danish has none.
        dana = {**manifest("dana"), "language": "da", "accent": "da-DK"}
        r = self.sync(self.ready + [dana], CONSENTED, "--dry-run", add=["dana"])
        self.assertEqual(r.returncode, 0, r.stderr)
        self.assertIn("WOULD FAIL dana: recorded in 'da', which no Pocket engine speaks", r.stdout)
        r = self.sync(self.ready + [dana], CONSENTED, add=["dana"])
        self.assertNotEqual(r.returncode, 0)
        self.assertIn("dana: recorded in 'da'", r.stderr)

    def test_engine_languages_reads_every_pocket_language(self):
        src = (HERE.parents[1] / "app/src/main/java/app/marmalade/tts/data/PocketLanguages.kt").read_text()
        self.assertEqual(engine_languages(src), {"en", "de", "fr", "es", "pt", "it", "nl", "hi", "ja"})

    def test_a_withheld_voice_cant_be_added(self):
        self.configure(withheld={"carl": "parked"})
        r = self.sync(self.ready, CONSENTED, add=["carl"])
        self.assertNotEqual(r.returncode, 0)
        self.assertIn("carl: withheld in config.json (parked)", r.stderr)

    def test_adding_a_kept_voice_makes_it_a_library_voice(self):
        self.configure(kept={"carl": {"sha256": SHA, "clip_path": "build-host:~/c.wav", "language": "fr"}})
        r = self.sync(self.ready, CONSENTED, add=["carl"])
        self.assertEqual(r.returncode, 0, r.stderr)
        self.assertIn("carl", self.shipped())
        self.assertIn("kept voices the library now lists, with the manifest's name and credit: carl", r.stdout)

    BAD = [{**manifest("dora"), "status": "pending-max", "status_note": "for Max's ears"},
           {**manifest("emil"), "licence": "CC BY-NC 4.0"},
           manifest("finn", "records/datasets/no-entry.md"),
           manifest("gina")]

    def bad_sync(self, *flags):
        self.configure(exclude={"gina": "licence text missing"})
        rows = {v["key"]: f"Credit, CC0 1.0. Source: https://example.org/{v['key']}" for v in self.ready + self.BAD}
        del rows["carl"]
        return self.sync(self.ready + self.BAD, CONSENTED, *flags, rows=rows,
                         add=["bert", "carl", "dora", "emil", "finn", "gina", "hugo"])

    def test_every_voice_that_cant_ship_is_listed_and_nothing_is_written(self):
        before = self.outputs()
        r = self.bad_sync()
        self.assertNotEqual(r.returncode, 0)
        for why in ("no row in data-curator's notices.md for carl", "dora: pending-max at data-curator",
                    "for Max's ears", "emil: licence 'CC BY-NC 4.0' is share-alike, non-commercial",
                    "finn: no entry in library/consent.json", "gina: excluded in config.json (licence text missing)",
                    "hugo: no manifest"):
            self.assertIn(why, r.stderr)
        self.assertNotIn("bert", r.stderr)
        self.assertEqual(self.outputs(), before, "nothing is written")

    def test_the_dry_run_lists_them_goes_on_and_writes_nothing(self):
        before = self.outputs()
        r = self.bad_sync("--dry-run")
        self.assertEqual(r.returncode, 0, r.stderr)
        self.assertIn("DRY RUN (nothing written)", r.stdout)
        self.assertIn("added 1: bert", r.stdout)
        self.assertIn('NEW SharedVoice("bert", "Bert"', r.stdout)
        self.assertEqual(r.stdout.count("WOULD FAIL"), 6)
        self.assertIn("WOULD FAIL hugo: no manifest", r.stdout)
        self.assertEqual(self.outputs(), before, "nothing is written")

    def test_the_dry_run_shows_a_shipped_voices_changed_lines(self):
        r = self.sync([{**manifest("anna"), "display_name_proposed": "Annie", "gender": "unknown"}], CONSENTED, "--dry-run")
        self.assertEqual(r.returncode, 0, r.stderr)
        self.assertIn("CHANGED VoiceLibraryData.kt voice anna:", r.stdout)
        self.assertIn('+ SharedVoice("anna", "Annie", null', r.stdout)
        self.assertIn("CHANGED pocket-voices.md row anna:", r.stdout)
        self.assertNotIn("Annie", self.outputs()[2].decode())


class ChangedLinesTest(unittest.TestCase):

    def test_only_shipped_voices_lines_that_differ(self):
        path = Path(tempfile.mkdtemp()) / "VoiceLibraryData.kt"
        self.addCleanup(shutil.rmtree, path.parent)
        path.write_text('        SharedVoice("anna", "Anna"),\n        SharedVoice("bert", "Bert"),\n'
                        '        "anna" to VoiceNotice("https://a", null),\n')
        report = changed_lines([(path, '        SharedVoice("anna", "Annie"),\n        SharedVoice("carl", "Carl"),\n'
                                       '        "anna" to VoiceNotice("https://a", null),\n')], {"anna", "bert"})
        self.assertEqual(report, ["  CHANGED VoiceLibraryData.kt voice anna:", '    - SharedVoice("anna", "Anna"),',
                                  '    + SharedVoice("anna", "Annie"),', "  GONE from VoiceLibraryData.kt: voice bert"])


if __name__ == "__main__":
    unittest.main()
