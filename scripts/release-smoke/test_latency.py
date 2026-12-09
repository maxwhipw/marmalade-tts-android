import importlib.util
import sys
import unittest
from pathlib import Path

_spec = importlib.util.spec_from_file_location("latency", Path(__file__).parent / "latency.py")
latency = importlib.util.module_from_spec(_spec)
sys.modules["latency"] = latency
_spec.loader.exec_module(latency)


def run(row, first, x=None, status="ok", skin=34.0):
    r = {"row": row, "status": status, "first_ms": first, "skin_c": skin}
    if x is not None:
        r["x_realtime"] = x
    return r


class LatencyTest(unittest.TestCase):
    def test_first_sound_is_the_first_chunk(self):
        self.assertEqual(latency.first_ms({"chunks": "412:1920;460:3840"}), 412)
        self.assertIsNone(latency.first_ms({"chunks": ""}))

    def test_summary_takes_median_and_worst(self):
        res = {"en": {"meta": {}, "runs": [
            run("warm short", 400), run("warm short", 380), run("warm short", 520),
            run("long (render)", 430, x=3.1), run("long (render)", 450, x=2.9, skin=35.2),
            run("long (render)", None, status="error"),
        ]}}
        table = latency.summary(res)
        self.assertIn("| en | warm short | 3/3 | 400 ms | 520 ms | - | - | 34.0–34.0 |", table)
        # The failed take counts against "runs ok"; worst × real time is the slowest take.
        self.assertIn("| en | long (render) | 2/3 | 440 ms | 450 ms | 3.00× | 2.90× | 34.0–35.2 |", table)
        self.assertIn("| en | cold short | 0/0 | - | - | - | - | - |", table)


if __name__ == "__main__":
    unittest.main()
