"""licences.py and the share-alike gates in pre_upload_check.py (#254).

python3 -m unittest discover scripts/voice-library
"""
import json
import contextlib, io, shutil, sys, tempfile, unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[1]
sys.path.insert(0, str(HERE))
import licences  # noqa: E402
from pre_upload_check import Report, check_licences  # noqa: E402

MD_HEAD = ("| Key | Name | Speaker's language | Licence | Credit | Source | Changes | Recording sha256 |\n"
           "|---|---|---|---|---|---|---|---|\n")
MD_ROW = "| `{key}` | {key} | fr-FR | {licence} | Someone | https://example.org | | `abababababababab…` |\n"
KT_ROW = ('        SharedVoice("{key}", "{key}", "female", "fr", "fr-FR", VoiceCredit(source = "Someone", '
          'license = "{short}", donor = false), "Someone, said \\"hi\\"", "{lic_id}", "{sha}"),\n')


def fixture(voices):
    """A tree with the two licence lists for `voices` (key -> (manifest licence, licence id, short name))."""
    root = Path(tempfile.mkdtemp())
    (root / "LICENSES").mkdir()
    (root / licences.LICENCE_TABLE).write_text(MD_HEAD + "".join(
        MD_ROW.format(key=k, licence=v[0]) for k, v in voices.items()))
    kt = root / licences.KOTLIN_DATA
    kt.parent.mkdir(parents=True)
    kt.write_text("internal object VoiceLibraryData {\n    val voices = listOf(\n" + "".join(
        KT_ROW.format(key=k, lic_id=v[1], short=v[2], sha="ab" * 32) for k, v in voices.items()) + "    )\n}\n")
    return root


CLEAN = {"estelle": ("CC BY 4.0", "CC-BY-4.0", "CC BY 4.0"), "kalev": ("CC0 1.0", "CC0-1.0", "CC0")}
BY_SA = {**CLEAN, "camille": ("CC BY-SA 4.0", "CC-BY-SA-4.0", "CC BY-SA 4.0")}


class RestrictedTest(unittest.TestCase):

    def test_share_alike_non_commercial_no_derivatives_and_copyleft(self):
        for licence in ("CC BY-SA 4.0", "CC-BY-SA-4.0", "CC BY-NC-SA 4.0", "CC BY-NC 4.0", "CC BY-SA 3.0 ES",
                        "CC BY-NC-SA 3.0 TH", "CC BY-NC-SA (version not stated); research use only",
                        "GPL-3.0-or-later", "LGPL-2.1", "ODbL-1.0", "non-commercial use", "research only",
                        "CC BY-ND 4.0", "CC-BY-NC-ND-4.0", "Attribution-NoDerivatives 4.0", "no derivatives"):
            self.assertTrue(licences.restricted(licence), licence)

    def test_permissive(self):
        for licence in ("CC BY 4.0", "CC-BY-4.0", "CC BY 3.0", "CC0 1.0", "CC0-1.0", "Apache-2.0", "MIT",
                        "custom attribution (Dioco), commercial ok", "Custom attribution", None, ""):
            self.assertFalse(licences.restricted(licence), licence)

    def test_every_licence_data_curator_blocked_reads_as_restricted(self):
        # The licence strings of data-curator's 190 share-alike voices (research/share-alike-voices-blocked-2026-11-21.tsv).
        for licence in ("CC BY-SA 4.0", "CC BY-NC-SA 4.0", "CC BY-NC-SA 3.0 TH", "CC BY-SA 3.0 ES", "CC BY-NC-SA 3.0",
                        "CC BY-NC-SA (version not stated); research use only",
                        "CC BY-NC-SA 4.0 (in-dataset README) / CC BY 4.0 (IEEE DataPort)"):
            self.assertTrue(licences.restricted(licence), licence)


class ParsersTest(unittest.TestCase):
    """The parsers read the real files: a reformat that breaks them fails here, never hides a voice."""

    def test_the_real_lists_parse_and_agree(self):
        md = licences.licence_table((ROOT / licences.LICENCE_TABLE).read_text())
        kt = licences.kotlin_licences((ROOT / licences.KOTLIN_DATA).read_text())
        self.assertTrue(md and kt)
        # The licence table holds the voices with a latent (library + kept, minus withheld); the Kotlin
        # every library voice. Every library voice with a latent is in both.
        withheld = set(json.loads((ROOT / "scripts/voice-library/config.json").read_text())["withheld"])
        self.assertFalse(set(kt) - set(md) - withheld, "only withheld library voices are missing from the table")
        self.assertFalse(set(md) & withheld, "no withheld voice is in the licence table (#274)")

    def test_an_unreadable_row_raises(self):
        with self.assertRaises(ValueError):
            licences.licence_table(MD_HEAD + "| `odd` | Odd |\n")
        with self.assertRaises(ValueError):
            licences.kotlin_licences('SharedVoice("odd", "Odd")\n')


class GateTest(unittest.TestCase):

    def run_check(self, voices):
        root = fixture(voices)
        self.addCleanup(shutil.rmtree, root)
        r, out = Report(), io.StringIO()
        with contextlib.redirect_stdout(out):
            check_licences(r, root)
        return r, out.getvalue(), licences.shipped_restricted(root)

    def test_a_by_sa_voice_fails(self):
        r, out, bad = self.run_check(BY_SA)
        self.assertEqual(r.failed, 1)
        self.assertIn("camille ships under a licence that can't ship", out)
        self.assertEqual(list(bad), ["camille"])
        self.assertIn("pocket-voices.md: CC BY-SA 4.0", bad["camille"])
        self.assertIn("VoiceLibraryData.kt: CC-BY-SA-4.0", bad["camille"])

    def test_a_no_derivatives_voice_fails(self):
        r, _, bad = self.run_check({**CLEAN, "nora": ("CC BY-ND 4.0", "CC-BY-ND-4.0", "CC BY-ND 4.0")})
        self.assertEqual((r.failed, list(bad)), (1, ["nora"]))

    def test_a_voice_only_one_list_names_restricted_still_fails(self):
        voices = {**CLEAN, "judith": ("CC BY-NC-SA 4.0", "CC-BY-4.0", "CC BY 4.0")}
        r, _, bad = self.run_check(voices)
        self.assertEqual((r.failed, list(bad)), (1, ["judith"]))

    def test_clean_passes(self):
        r, out, bad = self.run_check(CLEAN)
        self.assertEqual((r.failed, bad), (0, {}))
        self.assertIn("ok", out)

    def test_this_build_ships_none(self):
        self.assertEqual(licences.shipped_restricted(ROOT), {})


if __name__ == "__main__":
    unittest.main()
