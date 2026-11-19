"""An exact port of the app's Pocket output stage (#233): the voice's gain, then PocketLimiter, then PCM16.

Mirrors app/src/main/java/app/marmalade/tts/engine/pocket/PocketLimiter.kt and PocketPcm.kt step for
step, in the same double-precision arithmetic (to rounding: Python 3.12+ sums floats with compensation), so
the roster can measure what the app plays.
app/src/test/resources/pocket/limiter-vector.txt is a shared test vector: test_pocketpcm.py checks this
port against it and PocketLimiterTest checks the Kotlin against the same file. Change both together.

Pure stdlib (a per-sample loop): slow, but exact and testable on the hub.
"""
import math
from collections import deque
from array import array
from operator import mul

# Keep these equal to PocketLimiter's constants.
CEILING_DBFS = -1.5          # on the detector's 4x-oversampled peak estimate
LOOKAHEAD_MS = 5             # the whole latency: detector lag + the gain ramp
RELEASE_MS = 100
DETECTOR_LAG = 6             # samples: the interpolator reads 6 samples ahead
TAPS = 12                    # per phase: x[m-5] .. x[m+6]
PHASES = (0.25, 0.5, 0.75)
HANN_HALF_WIDTH = 6.5
SNAP = 1e-9                  # within this of 1 the release snaps to 1: the gain is exactly 1 again


def db_to_linear(db):
    return 10 ** (db / 20)


CEILING = db_to_linear(CEILING_DBFS)


def interpolator():
    """Per phase f, the TAPS coefficients for x[m-5..m+6] that estimate x(m + f): a Hann-windowed sinc,
    normalised to unit DC gain."""
    out = []
    for f in PHASES:
        raw = []
        for j in range(TAPS):
            t = f - (j - (DETECTOR_LAG - 1))
            raw.append(math.sin(math.pi * t) / (math.pi * t) * (0.5 + 0.5 * math.cos(math.pi * t / HANN_HALF_WIDTH)))
        total = sum(raw)
        out.append([c / total for c in raw])
    return out


class Limiter:
    """PocketLimiter: look-ahead brickwall limiter on the true peak, stateful across slices and chunks.

    A detector estimates each sample interval's peak (the sample and three points between it and the next,
    4x oversampling by a windowed-sinc interpolator), DETECTOR_LAG samples behind the input. The gain that
    peak needs (ceiling / peak, at most 1) is held for the ramp window (a sliding minimum), released towards
    1 exponentially, then smoothed by a moving average over the same window, so the gain ramps down ahead of
    the peak and reaches the needed value exactly when the peak's sample leaves the delay line. Output = input
    delayed by LOOKAHEAD_MS x that gain, clamped to the ceiling as a last guard against rounding."""

    def __init__(self, sample_rate, ceiling=CEILING, lookahead_ms=LOOKAHEAD_MS, release_ms=RELEASE_MS):
        self.latency = sample_rate * lookahead_ms // 1000
        self.window = self.latency - DETECTOR_LAG + 1
        self.ceiling = ceiling
        self.release = math.exp(-1000.0 / (release_ms * sample_rate))
        self.coef = interpolator()
        self.hist = deque([0.0] * TAPS)       # x[m-5..m+6], m = the detector's sample
        self.i = 0
        self.hold = deque()                  # (index, needed gain), increasing gains: the sliding minimum
        self.box = deque([1.0] * self.window)
        self.box_sum = float(self.window)
        self.below_one = 0                   # entries in box under 1: none = unity gain, bit-exact
        self.env = 1.0
        self.delay = deque([0.0] * self.latency)
        self.virtual = self.latency          # leading delay entries that are padding, not audio
        self.trace = None                    # a list to record each output sample's gain in (limited.py); not in the app

    def _step(self, x, out):
        h = self.hist
        h.append(x)
        h.popleft()
        peak = abs(h[DETECTOR_LAG - 1])
        for c in self.coef:
            v = abs(sum(map(mul, c, h)))
            if v > peak:
                peak = v
        need = self.ceiling / peak if peak > self.ceiling else 1.0
        while self.hold and self.hold[-1][1] >= need:
            self.hold.pop()
        self.hold.append((self.i, need))
        while self.hold[0][0] <= self.i - self.window:
            self.hold.popleft()
        held = self.hold[0][1]
        released = 1.0 if 1.0 - self.env < SNAP else 1.0 - (1.0 - self.env) * self.release
        self.env = held if held < released else released
        old = self.box.popleft()
        self.box.append(self.env)
        self.box_sum += self.env - old
        if old < 1.0:
            self.below_one -= 1
        if self.env < 1.0:
            self.below_one += 1
        gain = 1.0 if self.below_one == 0 else self.box_sum / self.window
        self.delay.append(x)
        d = self.delay.popleft()
        self.i += 1
        if self.virtual > 0:
            self.virtual -= 1
            return
        if self.trace is not None:
            self.trace.append(gain)
        y = d * gain
        if y > self.ceiling:
            y = self.ceiling
        elif y < -self.ceiling:
            y = -self.ceiling
        out.append(y)

    def next(self, pcm, last):
        """PocketLimiter.next: the limited audio for one slice; [last] ends the chunk and flushes the look-ahead."""
        out = []
        for x in pcm:
            self._step(float(x), out)
        if last:
            for _ in range(self.latency):
                self._step(0.0, out)
            self.delay = deque([0.0] * self.latency)
            self.virtual = self.latency
        return out


def to_pcm16(samples):
    """PocketPcm.toPcm16: truncation toward zero, as Kotlin's Float.toInt()."""
    return [int(s * 32767.0) for s in samples]


def f32(values):
    """values rounded to float32, as Kotlin's Float arithmetic does."""
    return array("f", values).tolist()


def gain_f32(gain_db):
    """PocketPcm.dbToLinear in Float: 10f.pow(db / 20f) (Kotlin computes pow in double, then rounds)."""
    d = f32([f32([gain_db])[0] / 20.0])[0]
    return f32([10.0 ** d])[0]


def render(pcm, sample_rate, gain_db, limiter=None):
    """One chunk through the app's stage: gain (in Float, as PocketPcm.scale), limiter (fresh unless given;
    set its trace to a list to get each output sample's gain), PCM16 as floats in [-1, 1)."""
    lim = limiter or Limiter(sample_rate)
    g = gain_f32(gain_db)
    y = lim.next(f32([x * g for x in f32(pcm)]), last=True)
    return [v / 32768.0 for v in to_pcm16(y)]
