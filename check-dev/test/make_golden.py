"""Record what tools/watermark/check.py (`main`) does with a made-up detector, for
checker.test.js to compare the page's port with.

  git show main:tools/watermark/check.py > /tmp/wm/check.py
  PYTHONPATH=/tmp/wm python make_golden.py > golden.json     (needs torch and julius)

The made-up audio is a ramp, so the detector can tell where in it a reading starts.
What it answers there follows from the case's segments, by the rules in `fake`,
which checker.test.js repeats.
"""

import json

import numpy as np
import torch

import check

OURS, OTHER = 0x4D54, 0x1F3A
S = 16000
# name: (samples, segments of [first sample, the mark's grid or None, message, share of samples marked])
CASES = {
    "clean": (6 * S, [[0, 0, OURS, 1]]),
    "start cut off": (9 * S, [[0, 113, OURS, 1]]),
    "a jump": (13 * S, [[0, 40, OURS, 1], [5 * S, 251, OURS, 1]]),
    "unmarked": (9 * S, [[0, None, 0, 0.05]]),
    "marked in part": (20 * S, [[0, None, 0, 0], [8 * S, 77, OURS, 0.8], [11 * S, None, 0, 0]]),
    "another message": (6 * S, [[0, 199, OTHER, 0.9]]),
    "nothing readable": (50 * S, [[0, -1, OURS, 0.9]]),
    "readable late": (60 * S, [[0, -1, OURS, 0.9], [26 * S, 31, OURS, 1]]),
    "a short tail": (int(5.9 * S), [[0, 0, OURS, 1]]),
    "a longer tail": (int(6.1 * S), [[0, 222, OURS, 1]]),
    "very short": (600, [[0, 0, OURS, 1]]),
    "just long enough to search": (641, [[0, 150, OURS, 1]]),
    "faint": (8 * S, [[0, 90, OURS, 0.24]]),
}


def fake(start, n, segments):
    at = lambda p: [s for s in segments if s[0] <= p][-1]
    mid = start + n // 2
    _, grid, message, _ = at(mid)
    off = 999 if grid is None or grid < 0 else abs((start - grid + 160) % 320 - 160)
    noise = [((start * start * 31 + start * b * 17 + b * 104729) % 2003) / 2003 for b in range(16)]
    if off <= 2:
        logits = [(1.2 if message >> (15 - b) & 1 else -1.2) * (0.9 + 0.1 * noise[b]) for b in range(16)]
    else:
        logits = [2.4 * v - 1.2 for v in noise]
    p = np.arange(start, start + n)
    share = np.zeros(n)
    for first, _, _, s in segments:
        share[p >= first] = s
    return ((p * 7) % 100) < share * 100, logits


class Detector:
    def __init__(self, segments):
        self.segments, self.reads = segments, []

    def __call__(self, x, rate):
        frames, logits = zip(*(fake(int(row[0, 0]), row.shape[-1], self.segments) for row in x))
        self.reads += [[int(row[0, 0]), row.shape[-1]] for row in x]
        f = torch.tensor(np.stack(frames)).double()
        return torch.stack([1 - f, f], dim=1), torch.sigmoid(torch.tensor(logits, dtype=torch.float64))


def main():
    cases = []
    for name, (n, segments) in CASES.items():
        checker = check.Checker.__new__(check.Checker)
        checker.torch, checker.det = torch, Detector(segments)
        r = checker.check(np.arange(n, dtype=np.float32), check.RATE)
        cases.append({"name": name, "samples": n, "segments": segments, "reads": len(checker.det.reads),
                      "starts": sum(a * (i % 97 + 1) for i, (a, _) in enumerate(checker.det.reads)),
                      "result": r, "verdict": check.verdict(r)[1]})
    print(json.dumps(cases, indent=1))


if __name__ == "__main__":
    main()
