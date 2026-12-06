"""Tests for the chunk-mode and piece lines: python3 -m unittest discover scripts/release-smoke"""
import re
import unittest
from pathlib import Path

import pieces
import speed

# Shaped like the app's lines (#54) as logcat -v epoch prints them.
CHUNK = ("1760109663.921  5084 10422 I RenderMode: pocket-tts-fr mode=chunk rtf=0.43 (predicted) "
         "speed=2.00 played=0.86 path=sliced")
STREAM_NONE = ("1760109663.921  5084 10422 I RenderMode: pocket-tts-en-v2026_04 mode=stream rtf=- (none) "
               "speed=1.00 played=- path=sliced")
WHOLE = ("1760109663.921  5084 10422 I RenderMode: pocket-tts-de mode=stream rtf=0,41 (measured) "
         "speed=1,25 played=0,51 path=whole")
PIECES = "1760109665.100  5084 10422 I MarmaladeTtsService: pieces: starts=0,52800,118080 samples=240000"
EMPTY = "1760109665.100  5084 10422 I MarmaladeTtsService: pieces: starts= samples=0"
REQUEST = ("1760109663.900  5084 10422 I MarmaladeTtsService: onSynthesizeText: voice=a engine=e "
           "speed=1.0 effectBlocks=0 chars=146 lang=eng-USA asked=a")


class PiecesTest(unittest.TestCase):
    def test_reads_the_mode_line(self):
        (m,) = pieces.parse_modes(CHUNK)
        self.assertEqual(m, pieces.RenderMode("pocket-tts-fr", "chunk", 0.43, "predicted", 2.0, "sliced"))
        self.assertEqual((m.label, m.chunked), ("chunk", True))

    def test_no_rtf_and_streaming(self):
        (m,) = pieces.parse_modes(STREAM_NONE)
        self.assertEqual((m.mode, m.rtf, m.source, m.label, m.chunked), ("stream", None, "none", "stream", False))

    def test_whole_pieces_and_a_decimal_comma(self):
        (m,) = pieces.parse_modes(WHOLE)
        self.assertEqual((m.rtf, m.speed, m.path, m.label, m.chunked), (0.41, 1.25, "whole", "whole", True))

    def test_reads_the_pieces_line(self):
        self.assertEqual(pieces.parse_pieces(PIECES), [pieces.Pieces((0, 52800, 118080), 240000)])

    def test_an_empty_render_has_no_starts(self):
        self.assertEqual(pieces.parse_pieces(EMPTY), [pieces.Pieces((), 0)])

    def test_latest_of_each_and_other_lines_ignored(self):
        mode, pcs = pieces.latest("\n".join([REQUEST, STREAM_NONE, CHUNK, EMPTY, PIECES]))
        self.assertEqual(mode.mode, "chunk")
        self.assertEqual(pcs.starts, (0, 52800, 118080))

    def test_missing_lines(self):
        self.assertEqual(pieces.latest(REQUEST), (None, None))
        self.assertEqual(pieces.latest(""), (None, None))
        self.assertEqual(pieces.latest(PIECES)[0], None)

    def test_another_tag_is_not_read(self):
        self.assertEqual(pieces.parse_modes(CHUNK.replace("RenderMode", "OtherTag")), [])
        self.assertEqual(pieces.parse_pieces(PIECES.replace("MarmaladeTtsService", "OtherTag")), [])


class ShortOpeningTest(unittest.TestCase):
    def test_two_pieces_pass(self):
        self.assertIsNone(pieces.short_opening_reason(pieces.Pieces((0, 21120), 96000)))

    def test_one_piece_fails(self):
        self.assertIn("1 piece(s)", pieces.short_opening_reason(pieces.Pieces((0,), 96000)))

    def test_no_pieces_line_fails(self):
        self.assertIn("no pieces line", pieces.short_opening_reason(None))

    def test_the_rule_is_read_from_the_kotlin(self):
        self.assertEqual(speed.POCKET_SHORT_OPENINGS, {"pocket-tts-fr", "pocket-tts-pt"})

    def test_their_smoke_lines_exercise_the_rule(self):
        """Each line opens with a 1-2 word sentence and is short enough that, without the rule,
        Pocket's 40-character merge would send it as one piece (well under 50 tokens)."""
        lines = dict(ln.split("\t", 1) for ln in (Path(__file__).parent / "sentences.tsv")
                     .read_text(encoding="utf-8").splitlines() if ln and not ln.startswith("#"))
        for engine in speed.POCKET_SHORT_OPENINGS:
            line = lines[speed.POCKET_LANGUAGES[engine]]
            opening = re.match(r"(.+?[.!?]) ", line).group(1)
            self.assertLessEqual(len(opening.split()), 2, line)
            self.assertLess(len(opening), 40, line)
            self.assertLess(len(line), 100, line)


if __name__ == "__main__":
    unittest.main()
