"""Tests for the installed-bundle check: python3 -m unittest discover scripts/release-smoke"""
import json
import unittest
from pathlib import Path

import bundles

LOG = """\
1760100000.123  4242  4300 I EngineBundle: kitten-direct-v0_8 installed=v22 catalog=v22 current sha=591e1e163f78
1760100000.124  4242  4300 I EngineBundle: pocket-tts-fr installed=v23 catalog=v26 OUTDATED sha=abababababab
1760100000.125  4242  4300 I EngineBundle: pocket-tts-en-v2026_04 installed=? catalog=v27 OUTDATED sha=?
1760100000.126  4242  4300 I EngineBundle: vits-marmalade-v1:en_US-jenny installed=v24 catalog=v24 current sha=0123456789ab
1760100000.127  4242  4300 I OtherTag: pocket-tts-de installed=v25 catalog=v25 current sha=0123456789ab
"""


class BundleCheckTest(unittest.TestCase):
    def test_parses_the_apps_lines_only(self):
        got = bundles.parse(LOG)
        self.assertEqual(set(got), {"kitten-direct-v0_8", "pocket-tts-fr", "pocket-tts-en-v2026_04",
                                    "vits-marmalade-v1:en_US-jenny"})
        self.assertEqual(got["pocket-tts-fr"], bundles.Bundle("pocket-tts-fr", "v23", "v26", False))
        self.assertTrue(got["kitten-direct-v0_8"].current)

    def test_a_later_start_wins(self):
        got = bundles.parse(LOG + "1760100100.000  5000  5001 I EngineBundle: pocket-tts-fr "
                                  "installed=v26 catalog=v26 current sha=d7e2aff99226\n")
        self.assertTrue(got["pocket-tts-fr"].current)

    def test_flags_each_engine_under_test_that_is_off_the_catalog(self):
        got = bundles.parse(LOG)
        wanted = ["kitten-direct-v0_8", "pocket-tts-fr", "pocket-tts-en-v2026_04", "pocket-tts-de"]
        self.assertEqual(bundles.problems(got, wanted), [
            "pocket-tts-fr: installed from the v23 download, the catalog offers v26",
            "pocket-tts-en-v2026_04: installed from a download with no install record, the catalog offers v27",
        ])  # Pocket German isn't on the phone: the stages report that, not this check
        self.assertEqual(bundles.problems(got, ["kitten-direct-v0_8"]), [])

    def test_the_table_shows_what_is_installed(self):
        got = bundles.parse(LOG)
        self.assertEqual(bundles.label(got, "kitten-direct-v0_8"), "v22")
        self.assertEqual(bundles.label(got, "pocket-tts-fr"), "v23 (catalog v26)")
        self.assertEqual(bundles.label(got, "pocket-tts-de"), "-")

    def test_a_vits_voice_speaks_from_its_pack(self):
        vits = "vits-marmalade-v1"
        self.assertEqual(bundles.key(vits, "vits-marmalade-v1:en_US-jenny#0", vits), "vits-marmalade-v1:en_US-jenny")
        self.assertEqual(bundles.key("pocket-tts-fr", "pocket-tts-fr:siwis", vits), "pocket-tts-fr")
        self.assertEqual(bundles.key(vits, None, vits), vits)


class WithheldTest(unittest.TestCase):
    """#203: a release can't ship while the app offers a voice the build withholds."""

    def test_a_withheld_voice_the_app_offers_blocks(self):
        library = {"voices": [{"key": "anna"}, {"key": "jenny"}]}
        config = {"kept": {"ritsu": {}, "alba": {}}, "withheld": {"jenny": "parked", "ritsu": "parked", "gone": "x"}}
        self.assertEqual(bundles.withheld_offered(config, library, hidden=set(), app=set()), ["jenny", "ritsu"])
        self.assertEqual(bundles.withheld_offered({"kept": {}, "withheld": {}}, library, hidden=set(), app=set()), [])

    def test_a_voice_the_app_withholds_itself_doesnt_block(self):
        # #274: the app's generated VoiceLibraryData.withheld keeps them off every engine.
        library = {"voices": [{"key": "anna"}, {"key": "jenny"}]}
        config = {"kept": {"ritsu": {}}, "withheld": {"jenny": "parked", "ritsu": "parked"}}
        self.assertEqual(bundles.withheld_offered(config, library, hidden=set(), app={"jenny"}), ["ritsu"])
        self.assertEqual(bundles.withheld_offered(config, library, hidden=set(), app={"jenny", "ritsu"}), [])

    def test_this_build_offers_no_withheld_voice(self):
        # #274: 1.4.0 ships only the voices Max has cleared; every one config.json withholds, the app withholds too.
        repo = Path(__file__).resolve().parents[2]
        lib = repo / "scripts/voice-library"
        config = json.loads((lib / "config.json").read_text())
        self.assertEqual(bundles.withheld_offered(config, json.loads((lib / "library.json").read_text()),
                                                  bundles.hidden_languages.codes(repo), bundles.app_withheld(repo)), [])
        self.assertTrue({"siwis", "edresson", "fm44", "aurelie"} <= bundles.app_withheld(repo))
        self.assertEqual(set(config["withheld"]), bundles.app_withheld(repo), "resync: the app's set follows config.json")

    def test_this_build_ships_no_share_alike_voice(self):
        # #254: release-smoke refuses to run otherwise; scripts/voice-library/test_licences.py checks a BY-SA fixture fails.
        self.assertEqual(bundles.copyleft_shipped(Path(__file__).resolve().parents[2]), {})


if __name__ == "__main__":
    unittest.main()
