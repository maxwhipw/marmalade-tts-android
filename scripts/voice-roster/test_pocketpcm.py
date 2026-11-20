"""pocketpcm.py (#233, #237): the limiter's guarantees, and the test vectors it shares with PocketLimiterTest and
PocketVoiceEqTest.

Regenerate the limiter vector after a deliberate change to the limiter (then change PocketLimiter.kt to match):
    python3 scripts/voice-roster/test_pocketpcm.py --write
The EQ vector is ffmpeg's own highshelf output (needs ffmpeg; rerun only if the vector's shelf or input changes):
    python3 scripts/voice-roster/test_pocketpcm.py --write-eq
"""
import math
import random
import re
import struct
import subprocess
import sys
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
import pocketpcm as M  # noqa: E402

VECTOR = HERE.parent.parent / "app/src/test/resources/pocket/limiter-vector.txt"
EQ_VECTOR = HERE.parent.parent / "app/src/test/resources/pocket/eq-highshelf-vector.txt"
EQ_KOTLIN = HERE.parent.parent / "app/src/main/java/app/marmalade/tts/engine/pocket/PocketVoiceEq.kt"
EQ_SHELF = (3000.0, 3.5, 1.0)          # the vector's shelf: Thorsten's (#237)
EQ_SLICES = [1, 37, 500, 263, 120]     # PocketVoiceEqTest feeds the vector in the same pieces
SR = 24000
SLICES = [37, 500, 1, 263, 120, 79]   # the vector's slicing; PocketLimiterTest uses the same


def q(x):
    """Rounded to a multiple of 2^-15: exact in a Kotlin Float."""
    return round(x * 32768) / 32768


def vector_chunks():
    """Two chunks: quiet speech-like noise, a loud sine burst, a square wave, an impulse, then quiet again."""
    rng = random.Random(233)
    a = []
    for i in range(1100):
        quiet = 0.3 * math.sin(2 * math.pi * 180 * i / SR) + 0.1 * (rng.random() - 0.5)
        loud = 2.5 * math.sin(2 * math.pi * 3100 * i / SR) if 300 <= i < 700 else 0.0
        a.append(q(quiet + loud))
    b = []
    for i in range(900):
        sq = (1.8 if (i // 30) % 2 == 0 else -1.8) if i < 240 else 0.0
        imp = 6.0 if i == 400 else 0.0
        b.append(q(0.2 * math.sin(2 * math.pi * 440 * i / SR) + sq + imp))
    # A peak falling steadily for longer than the hold window (a decaying pop): every new sample needs
    # less cut than the last, so the sliding minimum holds a full window of entries.
    c = [q(3.0 - 2.1 * i / 500 if i < 500 else 0.3 * math.sin(2 * math.pi * 300 * i / SR)) for i in range(800)]
    return [a, b, c]


def true_peak(y, up=16, half=32):
    """Peak of y reconstructed at up x the rate (Hann-windowed sinc, half-width half samples)."""
    best = max(abs(v) for v in y)
    for i in range(half, len(y) - half):
        for p in range(1, up):
            f = p / up
            v = sum(y[i + k] * math.sin(math.pi * (f - k)) / (math.pi * (f - k)) * (0.5 + 0.5 * math.cos(math.pi * (f - k) / (half + 1)))
                    for k in range(-half + 1, half + 1))
            best = max(best, abs(v))
    return best


def run_sliced(chunks, lim=None):
    """Each chunk fed in SLICES-sized pieces (cycling), the last call flushing it."""
    lim = lim or M.Limiter(SR)
    outs = []
    for chunk in chunks:
        out, pos, k = [], 0, 0
        while pos < len(chunk):
            n = SLICES[k % len(SLICES)]
            piece = chunk[pos:pos + n]
            pos += n
            k += 1
            out += lim.next(piece, last=pos >= len(chunk))
        outs.append(out)
    return outs


def eq_input():
    """Float-exact samples: an impulse, a 5 kHz sine, noise, and a stretch over full scale (the gain runs first)."""
    rng = random.Random(237)
    x = [1.0] + [0.0] * 63
    x += [q(0.5 * math.sin(2 * math.pi * 5000 * i / SR)) for i in range(400)]
    x += [q(0.9 * (rng.random() - 0.5)) for _ in range(1000)]
    x += [q(1.6 * math.sin(2 * math.pi * 180 * i / SR) + 0.3 * (rng.random() - 0.5)) for i in range(536)]
    return x


def write_eq_vector():
    x = eq_input()
    f, g, w = EQ_SHELF
    r = subprocess.run(["ffmpeg", "-nostdin", "-loglevel", "error", "-f", "f64le", "-ar", str(SR), "-ac", "1", "-i", "pipe:0",
                        "-af", f"highshelf=f={f:g}:width_type=s:w={w:g}:g={g:g}", "-f", "f64le", "pipe:1"],
                       input=struct.pack(f"<{len(x)}d", *x), capture_output=True, check=True)
    y = struct.unpack(f"<{len(r.stdout) // 8}d", r.stdout)
    ver = subprocess.run(["ffmpeg", "-version"], capture_output=True, text=True).stdout.split("\n")[0]
    lines = [f"# input ffmpeg_output  (highshelf f={f:g} width_type=s w={w:g} g={g:g} at {SR} Hz, double in and out; {ver};"
             " scripts/voice-roster/test_pocketpcm.py --write-eq, #237)"]
    lines += [f"{a!r} {b!r}" for a, b in zip(x, y)]
    EQ_VECTOR.write_text("\n".join(lines) + "\n")
    print(f"{len(x)} samples -> {EQ_VECTOR}")


def eq_rows():
    rows = [line.split() for line in EQ_VECTOR.read_text().splitlines() if not line.startswith("#")]
    return [float(a) for a, _ in rows], [float(b) for _, b in rows]


def write_vector():
    chunks = vector_chunks()
    outs = run_sliced(chunks)
    lines = ["# chunk input expected  (scripts/voice-roster/test_pocketpcm.py --write; PocketLimiter, #233)"]
    for c, (xs, ys) in enumerate(zip(chunks, outs)):
        lines += [f"{c} {x!r} {y!r}" for x, y in zip(xs, ys)]
    VECTOR.write_text("\n".join(lines) + "\n")
    print(f"{len(lines) - 1} samples -> {VECTOR}")


class LimiterTest(unittest.TestCase):
    def test_never_above_the_ceiling(self):
        rng = random.Random(1)
        noise = [rng.uniform(-4, 4) for _ in range(5000)]
        square = [3.0 if (i // 50) % 2 else -3.0 for i in range(3000)]
        impulse = [0.0] * 1000 + [20.0] + [0.0] * 1000
        for name, x in [("noise", noise), ("square", square), ("impulse", impulse)]:
            for y in run_sliced([x, x[:777]]):
                self.assertLessEqual(max(abs(v) for v in y), M.CEILING, name)

    def test_true_peak_near_nyquist(self):
        # Pocket's loud syllables alternate sign sample to sample; their peaks fall between samples.
        x = [2.0 * math.sin(2 * math.pi * 10500 * i / SR + 0.7) * (1 if 400 <= i < 1400 else 0.1) for i in range(2000)]
        y = run_sliced([x])[0]
        self.assertLessEqual(true_peak(y), M.db_to_linear(-1.0))
        self.assertGreater(true_peak(x), 1.05 * max(abs(v) for v in x))   # the input's peaks do fall between samples

    def test_identity_under_the_ceiling(self):
        x = [0.8 * math.sin(i / 7) for i in range(4000)]
        y = run_sliced([x, x])
        self.assertEqual(y, [x, x])

    def test_output_length_and_alignment(self):
        x = [0.0] * 300 + [3.0] + [0.0] * 300
        y = run_sliced([x])[0]
        self.assertEqual(len(y), len(x))
        self.assertAlmostEqual(abs(y[300]), M.CEILING, places=12)   # the peak lands where it was, at the ceiling

    def test_gain_ramps_down_before_the_peak(self):
        x = [0.5] * 600 + [2.0] + [0.5] * 600
        y = run_sliced([x])[0]
        la = SR * M.LOOKAHEAD_MS // 1000
        self.assertEqual(y[300 - 1], 0.5)                   # out of reach of the look-ahead
        self.assertLess(y[600 - la // 2], 0.5)              # inside it: already turning down
        self.assertLess(y[650], 0.5)                        # releasing
        self.assertGreater(y[650], y[600 + 1])

    def test_falling_peak_follows_the_true_minimum(self):
        x = vector_chunks()[2]
        y = run_sliced([x])[0]
        for i in range(130, 480):
            self.assertLess(abs(y[i]), M.CEILING)        # turned down, not clamped at the ceiling

    def test_gain_returns_to_exactly_one(self):
        loud = [3.0 if i % 2 else -3.0 for i in range(500)]
        quiet = [0.5 * math.sin(i / 9) for i in range(24000 * 4)]
        out = run_sliced([loud + quiet])[0]
        self.assertEqual(out[-24000:], quiet[-24000:])   # 3 s after the last limiting (the release reaches 1e-9 of 1 in ~2 s): bit-exact

    def test_trace_records_each_output_samples_gain(self):
        x = [0.5] * 600 + [2.0] + [0.5] * 600
        lim = M.Limiter(SR)
        lim.trace = []
        y = lim.next(x, last=True)
        self.assertEqual(len(lim.trace), len(y))
        self.assertEqual(lim.trace[0], 1.0)
        self.assertAlmostEqual(lim.trace[600], M.CEILING / 2.0, places=9)   # the peak's sample: turned down to the ceiling
        for g, a, b in zip(lim.trace, x, y):
            self.assertAlmostEqual(a * g, b, places=12)

    def test_state_carries_across_chunks(self):
        loud = [3.0 if i % 2 else -3.0 for i in range(500)]
        quiet = [0.5] * 200
        carried = run_sliced([loud, quiet])[1]
        fresh = run_sliced([quiet])[0]
        self.assertEqual(fresh, quiet)
        self.assertLess(carried[0], 0.5)                    # still releasing from the previous chunk
        self.assertLess(carried[0], carried[-1])

    def test_slicing_does_not_matter(self):
        x = vector_chunks()[0]
        whole = M.Limiter(SR).next(x, last=True)
        self.assertEqual(run_sliced([x])[0], whole)

    def test_shared_vector(self):
        """The checked-in vector (PocketLimiterTest checks the Kotlin against it too)."""
        rows = [ln.split() for ln in VECTOR.read_text().splitlines() if not ln.startswith("#")]
        chunks = vector_chunks()
        self.assertEqual([float(r[1]) for r in rows], [v for c in chunks for v in c])
        got = [v for c in run_sliced(chunks) for v in c]
        for (_, _, want), g in zip(rows, got):
            self.assertAlmostEqual(g, float(want), places=12)
        self.assertEqual(len(rows), len(got))


class EqTest(unittest.TestCase):
    def test_matches_ffmpeg(self):
        x, want = eq_rows()
        got = M.f32(M.Biquad.high_shelf(SR, EQ_SHELF).process(x))      # the app keeps Floats
        for i, (a, b) in enumerate(zip(got, want)):
            self.assertLessEqual(abs(a - b), 1.2e-7 * max(1.0, abs(b)), i)

    def test_state_carries_across_slices(self):
        x, _ = eq_rows()
        whole = M.Biquad.high_shelf(SR, EQ_SHELF).process(x)
        eq, out, pos, k = M.Biquad.high_shelf(SR, EQ_SHELF), [], 0, 0
        while pos < len(x):
            n = EQ_SLICES[k % len(EQ_SLICES)]
            out += eq.process(x[pos:pos + n])
            pos, k = pos + n, k + 1
        self.assertEqual(out, whole)

    def test_shelf_gain(self):
        # +3.5 dB at Nyquist, 0 dB at DC.
        bq = M.Biquad.high_shelf(SR, EQ_SHELF)
        dc = (bq.b0 + bq.b1 + bq.b2) / (1 + bq.a1 + bq.a2)
        ny = (bq.b0 - bq.b1 + bq.b2) / (1 - bq.a1 + bq.a2)
        self.assertAlmostEqual(dc, 1.0, places=12)
        self.assertAlmostEqual(20 * math.log10(ny), 3.5, places=9)

    def test_table_matches_kotlin(self):
        kt = EQ_KOTLIN.read_text()
        got = {}
        for eng, body in re.findall(r'"([a-z0-9_.-]+)" to mapOf\((.*?)\),\n', kt, re.S):
            for voice, f, g, w in re.findall(r'"([a-z0-9_]+)" to PocketShelf\(freqHz = ([0-9.]+), gainDb = ([0-9.]+), slope = ([0-9.]+)\)', body):
                got.setdefault(eng, {})[voice] = (float(f), float(g), float(w))
        self.assertEqual(got, M.VOICE_EQ)
        self.assertEqual(M.shelf_for("pocket-tts-de", "thorsten"), EQ_SHELF)
        self.assertIsNone(M.shelf_for("pocket-tts-en-v2026_04", "thorsten"))

    def test_render_runs_the_shelf_between_gain_and_limiter(self):
        x = [q(0.05 * math.sin(2 * math.pi * 6000 * i / SR)) for i in range(800)]
        plain = M.render(x, SR, 6.0)
        shelved = M.render(x, SR, 6.0, shelf=EQ_SHELF)
        g = M.gain_f32(6.0)
        want = M.f32(M.Biquad.high_shelf(SR, EQ_SHELF).process(M.f32([v * g for v in M.f32(x)])))
        lim = M.Limiter(SR)
        self.assertEqual(shelved, [v / 32768.0 for v in M.to_pcm16(lim.next(want, last=True))])
        self.assertGreater(max(map(abs, shelved)), max(map(abs, plain)) * 1.3)   # 6 kHz: about +3.3 dB


class RenderTest(unittest.TestCase):
    def test_pcm16_truncates_like_kotlin(self):
        self.assertEqual(M.to_pcm16([0.5, -0.5, 0.0]), [16383, -16383, 0])

    def test_render_applies_the_gain(self):
        y = M.render([0.1] * 400, SR, 6.0206)
        self.assertAlmostEqual(y[0], int(0.2 * 32767) / 32768, places=3)


if __name__ == "__main__":
    if sys.argv[1:] == ["--write"]:
        write_vector()
    elif sys.argv[1:] == ["--write-eq"]:
        write_eq_vector()
    else:
        unittest.main()
