"""Store text in fastlane/metadata/android (#379): every locale's full_description.txt fits both stores.

F-Droid keeps only the first 4,000 characters of the file, tags and newlines included, and drops the rest
without a warning (fdroidserver update.py, char_limits['description']). Its website strips <p> and turns
every newline into <br>, and its clients do the same, so the files use the lightest HTML that renders right
everywhere: <b> on headings and bullet labels, "• " bullet lines, blank lines between sections."""
from __future__ import annotations

import re
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent / "fastlane" / "metadata" / "android"
LOCALES = sorted(d for d in ROOT.iterdir() if (d / "full_description.txt").is_file())
TAG = re.compile(r"</?([A-Za-z]+)[^>]*>")
ALLOWED_TAGS = {"b"}


class FastlaneMetadataTest(unittest.TestCase):
    def test_all_eight_locales_present(self):
        self.assertEqual(
            [d.name for d in LOCALES],
            ["en-US", "es-ES", "fr-FR", "hi-IN", "it-IT", "ja-JP", "pt-BR", "zh-CN"],
        )

    def test_full_description_fits_4000_raw_characters(self):
        for d in LOCALES:
            with self.subTest(locale=d.name):
                n = len((d / "full_description.txt").read_text(encoding="utf-8"))
                self.assertLessEqual(n, 4000, f"{d.name}: {n} characters, {n - 4000} over")

    def test_full_description_uses_only_bold(self):
        # <p> and <ul> cost characters and render inconsistently (stray <br>s on the website).
        for d in LOCALES:
            with self.subTest(locale=d.name):
                text = (d / "full_description.txt").read_text(encoding="utf-8")
                self.assertEqual({t.lower() for t in TAG.findall(text)} - ALLOWED_TAGS, set(), d.name)

    def test_short_description_and_title_limits(self):
        # F-Droid: summary 80, name 50; Play: short description 80, title 30.
        for d in LOCALES:
            with self.subTest(locale=d.name):
                short = (d / "short_description.txt").read_text(encoding="utf-8").strip()
                title = (d / "title.txt").read_text(encoding="utf-8").strip()
                self.assertLessEqual(len(short), 80)
                self.assertLessEqual(len(title), 30)


if __name__ == "__main__":
    unittest.main()
