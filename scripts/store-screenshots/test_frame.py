"""Tests for the pure parts of the store-screenshot tool: the spec loader, the
layout (pinned to the S2 set that shipped in 1.2.0), cropping and flattening,
and the uiautomator/input helpers. Run: python3 -m unittest discover -s scripts/store-screenshots
"""
import contextlib
import copy
import io
import json
import os
import tempfile
import unittest

from PIL import Image

import bundles
import capture
import device
import frame

GOOD = {
    "canvas": [1080, 1920],
    "crop": {"top": 128, "bottom": 63},
    "shots": [
        {"id": "01", "file": "01-speak", "capture": "speak", "theme": "light",
         "headline": "Hello <there>", "subline": "Sub & line", "caption": "pending #373",
         "card": "left", "jar": {"face": "speaking", "side": "R", "base": 1640, "nudge": 0}},
        {"id": "02", "file": "02-reader", "capture": "reader", "theme": "dark",
         "headline": "Two", "subline": "", "caption": "kept",
         "card": "right", "jar": {"face": "sleepy", "side": "L", "base": 1640, "nudge": 25}},
    ],
}


def write_spec(data):
    f = tempfile.NamedTemporaryFile("w", suffix=".json", delete=False)
    json.dump(data, f)
    f.close()
    return f.name


class SpecTest(unittest.TestCase):
    def load(self, data, check_files=True):
        path = write_spec(data)
        try:
            return frame.load_spec(path, check_files=check_files)
        finally:
            os.remove(path)

    def broken(self, mutate):
        data = copy.deepcopy(GOOD)
        mutate(data)
        with self.assertRaises(frame.SpecError) as ctx:
            self.load(data)
        return str(ctx.exception)

    def test_loads_good_spec(self):
        spec = self.load(GOOD)
        self.assertEqual([s.file for s in spec.shots], ["01-speak", "02-reader"])
        self.assertEqual(spec.shots[1].jar, frame.Jar("sleepy", "L", 1640, 25))
        self.assertEqual((spec.crop_top, spec.crop_bottom), (128, 63))

    def test_checked_in_spec_is_valid(self):
        spec = frame.load_spec()
        self.assertTrue(spec.shots)
        self.assertEqual(len({s.id for s in spec.shots}), len(spec.shots))

    def test_rejects_mistakes(self):
        cases = {
            "unknown keys": lambda d: d["shots"][0].update(colour="red"),
            "missing": lambda d: d["shots"][0].pop("headline"),
            "duplicate": lambda d: d["shots"][1].update(id="01", file="01-speak"),
            "start with its id": lambda d: d["shots"][1].update(file="03-reader"),
            "theme": lambda d: d["shots"][0].update(theme="sepia"),
            "card must be": lambda d: d["shots"][0].update(card="middle"),
            "jar side": lambda d: d["shots"][0]["jar"].update(side="X"),
            "jar needs": lambda d: d["shots"][0]["jar"].pop("nudge"),
            "caption must be": lambda d: d["shots"][0].update(caption="approved-ish"),
            "empty headline": lambda d: d["shots"][0].update(headline="  "),
            "no jar render": lambda d: d["shots"][0]["jar"].update(face="nope"),
            "no shots": lambda d: d.update(shots=[]),
            "canvas": lambda d: d.pop("canvas"),
            "whole numbers": lambda d: d["shots"][0]["jar"].update(base="1640"),
            "must be strings": lambda d: d["shots"][0].update(id=1),
            "must be an object": lambda d: d["shots"].append("03"),
        }
        for needle, mutate in cases.items():
            with self.subTest(needle):
                self.assertIn(needle, self.broken(mutate))

    def test_pick_by_id_or_file(self):
        spec = self.load(GOOD)
        self.assertEqual([s.id for s in spec.pick(["02"])], ["02"])
        self.assertEqual([s.id for s in spec.pick(["01-speak", "02"])], ["01", "02"])
        self.assertEqual(len(spec.pick(None)), 2)
        with self.assertRaises(frame.SpecError):
            spec.pick(["09"])


class LayoutTest(unittest.TestCase):
    """Pinned to compose.py's S2 grid (#79 round 6), which made the 1.2.0 set."""

    def setUp(self):
        self.spec = frame.load_spec(write_spec(GOOD))
        self.left, self.right = self.spec.shots

    def test_card_matches_s2_grid(self):
        card = frame.card_box(self.spec, self.left)
        self.assertEqual((card.left, card.top, card.width), (70, 340, 738))
        self.assertAlmostEqual(card.height, 738 * 2209 / 1080)
        self.assertLessEqual(card.top + card.height, 1920 - 60)   # bottom margin kept
        right = frame.card_box(self.spec, self.right)
        self.assertEqual(right.left, 1080 - 70 - 738)

    def test_caption_band_under_play_tagline_limit(self):
        self.assertLess(frame.CARD_TOP / 1920, 0.20)

    def test_jar_placement_matches_compose(self):
        # compose.py: gx = gap centre -/+ 64, then +/- nudge; image = body*1600/768 wide,
        # 1.2x tall, base at 1562/1920 of its height.
        j = frame.jar_box(self.spec, self.left)
        gap_l = 70 + 738 + 10
        cx = (gap_l + 1080) / 2 - 64
        w = 300 * 1600 / 768
        self.assertAlmostEqual(j.left, cx - w / 2)
        self.assertAlmostEqual(j.width, w)
        self.assertAlmostEqual(j.top, 1640 - w * 1.2 * 1562 / 1920)
        r = frame.jar_box(self.spec, self.right)
        cx = (0 + (1080 - 70 - 738) - 10) / 2 + 64 - 25
        self.assertAlmostEqual(r.left, cx - w / 2)

    def test_page_escapes_caption_and_offsets_panorama(self):
        html = frame.page(self.spec, 1, 2, self.right, "/x/screen.png")
        self.assertIn("left:-1080px", html)               # the waves run on from shot 1
        self.assertIn("#FB923C -130%", html)              # and so does the gradient
        html0 = frame.page(self.spec, 0, 2, self.left, "/x/screen.png")
        self.assertIn("Hello &lt;there&gt;", html0)
        self.assertIn("Sub &amp; line", html0)
        self.assertNotIn("<there>", html0)
        self.assertIn("speaking-R.png", html0)

    def test_wave_path_is_continuous_across_shots(self):
        d = frame.wave_path(0, 2160, 100, 50, 1000)
        self.assertTrue(d.startswith("M0.0,100.0"))
        self.assertGreater(d.count("Q"), 16)


class ImageTest(unittest.TestCase):
    def test_crop_and_flatten(self):
        spec = frame.load_spec(write_spec(GOOD))
        with tempfile.TemporaryDirectory() as tmp:
            src = os.path.join(tmp, "raw.png")
            Image.new("RGB", (1080, 2400), "red").save(src)
            out = frame.crop_screen(src, os.path.join(tmp, "c.png"), spec)
            with Image.open(out) as im:
                self.assertEqual(im.size, (1080, 2400 - 128 - 63))
            Image.new("RGB", (1080, 1920)).save(src)
            with self.assertRaises(frame.SpecError):
                frame.crop_screen(src, os.path.join(tmp, "c.png"), spec)
            rgba = os.path.join(tmp, "a.png")
            Image.new("RGBA", (40, 20), (1, 2, 3, 128)).save(rgba)
            im = frame.flatten(rgba, os.path.join(tmp, "f.png"), (40, 20))
            with Image.open(os.path.join(tmp, "f.png")) as f:
                self.assertEqual(f.mode, "RGB")
            self.assertEqual(im.size, (40, 20))
            with self.assertRaises(RuntimeError):
                frame.flatten(rgba, os.path.join(tmp, "f.png"), (41, 20))


class DeviceHelpersTest(unittest.TestCase):
    DUMP = ("UI hierchary dumped to: /dev/tty\n<?xml version='1.0' encoding='UTF-8' standalone='yes' ?>"
            '<hierarchy rotation="0"><node index="0" text="" content-desc="Speak" resource-id="" '
            'class="android.view.View" clickable="true" checked="false" bounds="[0,2200][216,2337]">'
            '<node index="1" text="Install selected" content-desc="" resource-id="a:id/b" '
            'class="android.widget.TextView" clickable="false" checked="true" bounds="[712,2206][975,2259]"/>'
            "</node></hierarchy>")

    def test_parse_dump(self):
        nodes = device.parse_dump(self.DUMP)
        self.assertEqual([n.label for n in nodes], ["Speak", "Install selected"])
        self.assertEqual(nodes[1].center, (843, 2232))
        self.assertTrue(nodes[0].clickable and nodes[1].checked)
        self.assertEqual(device.parse_dump("ERROR: null root node"), [])

    def test_input_text_escaping(self):
        self.assertEqual(device.input_text_arg("a b's (c)"), "a%sb\\'s%s\\(c\\)")
        with self.assertRaises(ValueError):
            device.input_text_arg("café")

    def test_ssh_wrapping_quotes_once(self):
        d = device.Device("emulator-5592", ssh="box", adb="/sdk/adb")
        self.assertEqual(d._cmd(["shell", "input text a\\'b"]),
                         ["ssh", "box", "/sdk/adb -s emulator-5592 shell 'input text a\\'\"'\"'b'"])
        self.assertEqual(device.Device("x")._cmd(["devices"]), ["adb", "-s", "x", "devices"])


class BundlesTest(unittest.TestCase):
    def test_parses_the_real_catalog(self):
        with open(bundles.RELEASES, encoding="utf-8") as f:
            tag, rows = bundles.catalog(f.read())
        self.assertTrue(tag.startswith("v"))
        self.assertIn("pocket-tts-en", rows)
        self.assertEqual(len(rows["pocket-tts-en"][1]), 64)

    def test_demo_bundles_match_the_catalog(self):
        # Fails when a catalog bump leaves demo.json behind: update its file names.
        with open(bundles.RELEASES, encoding="utf-8") as f:
            tag, rows = bundles.catalog(f.read())
        with open(os.path.join(frame.HERE, "demo.json"), encoding="utf-8") as f:
            demo = json.load(f)
        self.assertEqual(bundles.check(demo["bundles"], tag, rows), [])

    def test_check_reports_drift(self):
        rows = {"pocket-tts-en": ("pocket-tts-en-v2.tar.gz", "0" * 64)}
        problems = bundles.check([{"root": "pocket-tts-en", "file": "pocket-tts-en-v1.tar.gz"},
                                  {"root": "pocket-tts-xx", "file": "x"}], "v1", rows)
        self.assertEqual(len(problems), 2)
        with self.assertRaises(ValueError):
            bundles.catalog("nothing here")

    def test_flag_is_not_a_cache_dir(self):
        # #386: "bundles.py --help" downloaded every bundle into ./--help.
        with contextlib.redirect_stderr(io.StringIO()):
            self.assertEqual(bundles.main(["--help"]), 0)
            self.assertEqual(bundles.main(["-x"]), 2)
        self.assertFalse(os.path.exists("--help"))


class CaptureGuardsTest(unittest.TestCase):
    def test_refuses_to_uninstall_the_shared_debug_package(self):
        # Fails in argument checking, before any adb call.
        with self.assertRaises(SystemExit) as ctx:
            capture.main(["--serial", "x", "--bundles", "b", "--uninstall"])
        self.assertEqual(ctx.exception.code, 2)

    def test_theme_per_capture_comes_from_the_spec(self):
        t = capture.themes(frame.SPEC)
        self.assertEqual(t["reader"], "dark")
        self.assertEqual(t["speak"], "light")


class SpecMatchesCaptureTest(unittest.TestCase):
    def test_every_shot_names_a_capture_the_tool_makes(self):
        known = set(capture.PHASE1) | set(capture.PHASE2)
        for s in frame.load_spec().shots:
            self.assertIn(s.capture, known, s.file)


if __name__ == "__main__":
    unittest.main()
