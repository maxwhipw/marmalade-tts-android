"""Tests for the request-routing check: python3 -m unittest discover scripts/release-smoke"""
import unittest

import routing

# #343's line: the alias the gate asked for is last, and its name may hold spaces.
STEADY = ("1760109663.921  5084 10422 I MarmaladeTtsService: onSynthesizeText: "
          "voice=pocket-tts-en-v2026_04:alba engine=pocket-tts-en-v2026_04 speed=1.0 effectBlocks=0 "
          "chars=146 lang=eng-USA asked=Steady narrator")
FAST = ("1760109700.000  5084 10422 I MarmaladeTtsService: onSynthesizeText: "
        "voice=pocket-tts-de:thorsten engine=pocket-tts-de speed=1.5 effectBlocks=0 chars=146 lang=deu-- asked=Thorsten")


class RoutingTest(unittest.TestCase):
    def test_parse_reads_every_field_and_a_name_with_spaces(self):
        (r,) = routing.parse(STEADY)
        self.assertEqual((r.asked, r.voice, r.engine, r.speed, r.effects),
                         ("Steady narrator", "pocket-tts-en-v2026_04:alba", "pocket-tts-en-v2026_04", 1.0, 0))

    def test_several_lines(self):
        self.assertEqual(["Steady narrator", "Thorsten"], [r.asked for r in routing.parse(STEADY + "\n" + FAST)])

    def test_the_asked_alias_at_the_asked_rate_passes(self):
        self.assertIsNone(routing.mismatch("Thorsten", 1.5, routing.parse(FAST)))
        self.assertIsNone(routing.mismatch("Thorsten", 1.5, routing.parse(FAST), voice="pocket-tts-de:thorsten"))

    def test_another_name_fails(self):
        self.assertIn("named Steady narrator", routing.mismatch("Thorsten", 1.0, routing.parse(STEADY)))

    def test_a_stand_in_fails(self):
        why = routing.mismatch("Thorsten", 1.5, routing.parse(FAST), voice="pocket-tts-de:other")
        self.assertIn("spoken by pocket-tts-de:thorsten", why)

    def test_an_alias_speed_fails(self):
        self.assertIn("spoken at 1.5x, not 1x", routing.mismatch("Thorsten", 1.0, routing.parse(FAST)))

    def test_an_alias_effect_fails(self):
        why = routing.mismatch("Thorsten", 1.5, routing.parse(FAST.replace("effectBlocks=0", "effectBlocks=2")))
        self.assertIn("effect", why)

    def test_no_line_fails(self):
        self.assertIn("no request line", routing.mismatch("Thorsten", 1.0, []))


if __name__ == "__main__":
    unittest.main()
