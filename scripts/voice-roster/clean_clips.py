"""Gentle reference-clip cleanups for the native voices lab (#249). Runs on the heavy-work box.

Max (2026-11-20, by ear) heard a flaw in five same-clip candidate voices. Each gets one cleanup, kept
gentle: a cleanup that makes a voice sound processed is worse than the flaw. The cleaned clip becomes a
recut (same-words-overrides.json "recut"), so the lab plays it and its clone beside the raw pair.

  arctic_eey  hum (60/180/300 Hz mains)  DeepFilterNet3 (deep-filter 0.5.6 -D), at most 30 dB off
  arctic_ljm  harsh highs                ffmpeg deesser i=0.4 (no clipped samples: nothing for adeclip)
  arctic_lnh  plosive pops               onset ducking of 60-300 Hz, at most 8 dB (pop_duck)
  wef_06136   room echo                  single-channel WPE dereverb, 20 taps (nara_wpe 0.0.11, MIT)
  sof_05679   very close mic             #234's P1 (80 Hz high-pass, low shelf -5 dB at 200 Hz,
                                         de-plosive, de-breath) + ffmpeg adeclick, 3 dB lower (peak -6 dBFS)

Every recipe has a few strengths (VARIANTS); CHOSEN names the one the lab uses, picked from the
measurements this script prints (residual level against the input, noise floor, band shares, hum peaks,
pop frames). Output: each clip's own rate, mono 16-bit, peak -3 dBFS (the library's spec) unless the
recipe says otherwise. Deterministic: the same input gives the same bytes.

The chosen chains are also named, reusable recipes (RECIPES: close-mic, hum, plosives, dereverb, de-ess)
for any other clip; CLEANUP-RECIPES.md has each one's exact steps, parameters, order and Max's verdict.

usage (in a venv with numpy, scipy, soundfile, pyloudnorm, nara-wpe; ffmpeg and deep-filter on PATH
or DEEP_FILTER=<binary>):
  clean_clips.py OUTDIR [--all]                  # the #249 clips: CHOSEN only, or every variant; OUTDIR/report.json
  clean_clips.py --recipe NAME IN.wav OUT.wav    # one named recipe on any clip; prints its measurements
"""
import hashlib, json, os, subprocess, sys, tempfile
from pathlib import Path

import numpy as np

HOME = Path.home()
CLIPS = {
    "arctic_eey": HOME / "datasets/voice/cmu-arctic/refs/arctic_eey.wav",
    "arctic_ljm": HOME / "datasets/voice/cmu-arctic/refs/arctic_ljm.wav",
    "arctic_lnh": HOME / "datasets/voice/cmu-arctic/refs/arctic_lnh.wav",
    "wef_06136": HOME / "datasets/voice/google-uk-ireland-english-dialects/refs/wef_06136.wav",
    # refs/sof_05679.wav has been the cleaned clip since data-curator fc7b676; the original is kept here.
    "sof_05679": HOME / "datasets/voice/google-uk-ireland-english-dialects/refs-candidates/sof_05679_orig70.wav",
}
SHA = {  # the plan's clips; refuse anything else
    "arctic_eey": "8d811ef2a9473567a404abce868e0e83430d9660682e16ee2c72f4d59c9d9673",
    "arctic_ljm": "f8133f1ce4853d8ad2da43dc85c79772e4d2aeb48d9c37b512b638b92d54ba25",
    "arctic_lnh": "4d6003a71c2841af2bb04e4944c68433895607f804f13f1d2c494cf6ad1fff95",
    "wef_06136": "b5d37a209c67ad7973a0b7b093f97e3240c50acbdc3077f228763fe8ed4f7074",
    "sof_05679": "a339a2f6b4274e78ff9bc0f7adfcbe878857b2fb5e14e6383e7d79e6c582cc95",
}


# -- DSP helpers (#234's close-mic P1, scipy at the clip's own rate) ---------------------------------

def follower(x, fs, att_ms, rel_ms):
    a, r = np.exp(-1 / (fs * att_ms / 1000)), np.exp(-1 / (fs * rel_ms / 1000))
    out = np.empty_like(x); e = 0.0
    for i, v in enumerate(x):
        c = a if v > e else r
        e = c * e + (1 - c) * v; out[i] = e
    return out


def db(x):
    return 20 * np.log10(np.maximum(x, 1e-9))


def frames_db(x, fs, ms=20):
    n = int(ms / 1000 * fs); fr = x[: len(x) // n * n].reshape(-1, n)
    return db(np.sqrt((fr ** 2).mean(1))), fr


def speech_median_db(x, fs):
    r, _ = frames_db(x, fs); floor = np.percentile(r, 10); sp = r[r > floor + 20]
    return float(np.median(sp if len(sp) else r))


def lowshelf(f0, g_db, fs, S=1.0):
    """RBJ cookbook low shelf."""
    A = 10 ** (g_db / 40); w = 2 * np.pi * f0 / fs; cw, sw = np.cos(w), np.sin(w)
    al = sw / 2 * np.sqrt((A + 1 / A) * (1 / S - 1) + 2)
    b = [A * ((A + 1) - (A - 1) * cw + 2 * np.sqrt(A) * al), 2 * A * ((A - 1) - (A + 1) * cw),
         A * ((A + 1) - (A - 1) * cw - 2 * np.sqrt(A) * al)]
    a = [(A + 1) + (A - 1) * cw + 2 * np.sqrt(A) * al, -2 * ((A - 1) + (A + 1) * cw),
         (A + 1) + (A - 1) * cw - 2 * np.sqrt(A) * al]
    return np.array(b) / a[0], np.array(a) / a[0]


def highpass(x, fs, f=80):
    from scipy.signal import butter, sosfilt
    return sosfilt(butter(2, f, "highpass", fs=fs, output="sos"), x)


def low_shelf(x, fs, f=200, g=-5.0):
    from scipy.signal import lfilter
    b, a = lowshelf(f, g, fs); return lfilter(b, a, x)


def deplosive(x, fs, ratio=4.0, above_db=6.0, max_db=12.0):
    """The band under 200 Hz turned down `ratio`:1 above its speech median + `above_db` (1 ms / 60 ms),
    at most `max_db`: a pop is a burst of low end, the voice's own low end stays."""
    from scipy.signal import butter, sosfilt
    low = sosfilt(butter(2, 200, "lowpass", fs=fs, output="sos"), x)
    env = db(follower(np.abs(low), fs, 1, 60)); thr = np.median(env[env > np.percentile(env, 50)]) + above_db
    gr = np.minimum(np.maximum(env - thr, 0) * (1 - 1 / ratio), max_db)
    return (x - low) + low * 10 ** (-gr / 20)


def pop_duck(x, fs, over_db=8.0, ratio=3.0, max_db=8.0, lo=60, hi=300):
    """A pop is a sudden burst of low end at a plosive release. In a recording that is already high-passed
    (CMU ARCTIC has next to nothing under 100 Hz) it sits at 100-300 Hz, on top of a female voice's own
    fundamental, so a level threshold can't tell them apart (deplosive() barely touched arctic_lnh).
    This looks at onsets instead: the 60-300 Hz band's fast envelope (0.5 ms / 30 ms) against its slow one
    (50 ms); where the fast one jumps more than `over_db` above the slow one, the band is turned down by
    the excess (`ratio`:1), at most `max_db`. A sustained vowel never trips it (fast ~ slow); without a
    jump the clip passes through unchanged."""
    from scipy.signal import butter, sosfilt
    band = sosfilt(butter(2, [lo, hi], "bandpass", fs=fs, output="sos"), x)
    fast, slow = db(follower(np.abs(band), fs, 0.5, 30)), db(follower(np.abs(band), fs, 50, 50))
    gr = np.minimum(np.maximum(fast - slow - over_db, 0) * (1 - 1 / ratio), max_db)
    return (x - band) + band * 10 ** (-gr / 20)


def debreath(x, fs, below_db=25.0, max_db=10.0):
    """Downward expander 2:1 below the speech median - `below_db` (5 ms / 80 ms), at most `max_db`."""
    env = db(follower(np.abs(x), fs, 5, 80)); thr = speech_median_db(x, fs) - below_db
    gr = np.minimum(np.maximum(thr - env, 0), max_db)
    return x * 10 ** (-gr / 20)


def ffmpeg(x, fs, af):
    import soundfile as sf
    with tempfile.TemporaryDirectory() as d:
        i, o = Path(d) / "in.wav", Path(d) / "out.wav"
        sf.write(str(i), x, fs, subtype="FLOAT")
        subprocess.run(["ffmpeg", "-v", "error", "-y", "-i", str(i), "-af", af, "-c:a", "pcm_f32le", str(o)], check=True)
        y, _ = sf.read(str(o), dtype="float64")
    return y[: len(x)]


def deep_filter(x, fs, atten_db):
    """DeepFilterNet3 (deep-filter 0.5.6, built-in model, delay compensated) at 48 kHz, back to the clip's
    rate. The attenuation limit mixes the noisy input back in, so at most `atten_db` of noise comes off."""
    import soundfile as sf
    from math import gcd
    from scipy.signal import resample_poly
    g = gcd(48000, fs); up = resample_poly(x, 48000 // g, fs // g)
    with tempfile.TemporaryDirectory() as d:
        i = Path(d) / "clip.wav"; sf.write(str(i), up, 48000, subtype="FLOAT")
        subprocess.run([os.environ.get("DEEP_FILTER", "deep-filter"), "-D", "-a", str(atten_db), "-o", f"{d}/out", str(i)],
                       check=True, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        y, _ = sf.read(f"{d}/out/clip.wav", dtype="float64")
    return resample_poly(y, fs // g, 48000 // g)[: len(x)]


def wpe(x, fs, taps, iterations=3, delay=3, size=2048, shift=512):
    """Single-channel WPE (Nakatani/Yoshioka; nara_wpe): predicts the late reverb from the frames
    `delay` .. `delay + taps` shifts back and subtracts it. 2048/512 at 48 kHz = 43 ms windows, 11 ms hops,
    so taps 10 reaches 32-139 ms back: the room tail, not the voice."""
    from nara_wpe.wpe import wpe as nara
    from nara_wpe.utils import stft, istft
    Y = stft(x[None, :], size=size, shift=shift).transpose(2, 0, 1)        # (F, D=1, T)
    Z = nara(Y, taps=taps, delay=delay, iterations=iterations, statistics_mode="full").transpose(1, 2, 0)
    return istft(Z, size=size, shift=shift)[0][: len(x)]


def peak(x, dbfs):
    return x * (10 ** (dbfs / 20) / np.abs(x).max())


# -- recipes ------------------------------------------------------------------------------------------

def p1(x, fs):
    return debreath(deplosive(low_shelf(highpass(x, fs), fs), fs), fs)


VARIANTS = {
    "arctic_eey": {
        "df18": ("DeepFilterNet3, at most 18 dB off", lambda x, fs: peak(deep_filter(x, fs, 18), -3)),
        "df30": ("DeepFilterNet3, at most 30 dB off", lambda x, fs: peak(deep_filter(x, fs, 30), -3)),
    },
    "arctic_ljm": {   # no flat-topped (clipped) samples in the clip, so adeclip has nothing to repair
        f"ds{i}": (f"de-ess (ffmpeg deesser i=0.{i})", (lambda i: lambda x, fs: peak(ffmpeg(x, fs, f"deesser=i=0.{i}:m=0.5:f=0.5"), -3))(i))
        for i in (3, 4, 5, 6)
    },
    "arctic_lnh": {
        "pop": ("80 Hz high-pass + de-plosive", lambda x, fs: peak(deplosive(highpass(x, fs), fs), -3)),
        "pop2": ("80 Hz high-pass + firmer de-plosive (6:1, from +3 dB)",
                 lambda x, fs: peak(deplosive(highpass(x, fs), fs, ratio=6, above_db=3), -3)),
        "duck8": ("pop repair: onset ducking of 60-300 Hz (at most 8 dB)", lambda x, fs: peak(pop_duck(x, fs), -3)),
        "duck12": ("pop repair: onset ducking of 60-300 Hz (from +6 dB, at most 12 dB)",
                   lambda x, fs: peak(pop_duck(x, fs, over_db=6, ratio=4, max_db=12), -3)),
    },
    "wef_06136": {
        "wpe10": ("WPE dereverb (10 taps)", lambda x, fs: peak(wpe(x, fs, 10), -3)),
        "wpe20": ("WPE dereverb (20 taps)", lambda x, fs: peak(wpe(x, fs, 20), -3)),
        "wpe40": ("WPE dereverb (40 taps)", lambda x, fs: peak(wpe(x, fs, 40), -3)),
    },
    "sof_05679": {
        "far4": ("further from the mic: low shelf, de-plosive, de-breath, de-click (t=4), 3 dB lower",
                 lambda x, fs: peak(ffmpeg(p1(x, fs), fs, "adeclick=t=4"), -6)),
        "far2": ("further from the mic: low shelf, de-plosive, de-breath, de-click (t=2), 3 dB lower",
                 lambda x, fs: peak(ffmpeg(p1(x, fs), fs, "adeclick=t=2"), -6)),
    },
}
# Picked 2026-11-20 from the run's numbers (residual = what changed, relative to the clip):
#  eey df30: noise floor -59 -> -74 dB, hum at 60/180/300 Hz down 15/23/25 dB, residual -23 dB (df18 left
#    180/300 Hz 10 dB higher for the same residual).
#  ljm ds4: 2-5 kHz down 1.5 dB, residual -18 dB; i=0.3 changes nothing (-38 dB), i=0.5/0.6 take 4/6 dB
#    off 2-5 kHz, which dulls her.
#  lnh duck8: the loudest low-band onset bursts 4 dB lower, residual -19 dB. The level-based deplosive
#    ("pop", "pop2", #234's stage) left them as they were: the clip has nothing under 100 Hz.
#  wef wpe20: residual -20 dB; WPE levels off there (10/20/40 taps: -21/-20/-19 dB).
#  sof far2: de-click at ffmpeg's default threshold; t=4 differs from it by -29 dB.
CHOSEN = {"arctic_eey": "df30", "arctic_ljm": "ds4", "arctic_lnh": "duck8", "wef_06136": "wpe20", "sof_05679": "far2"}

# The chosen chains as named recipes for any clip (CLEANUP-RECIPES.md: steps, parameters, Max's verdicts).
RECIPES = {
    "close-mic": VARIANTS["sof_05679"]["far2"],   # Max 2026-11-20: worked (sof_05679 5, clone great)
    "hum": VARIANTS["arctic_eey"]["df30"],
    "plosives": VARIANTS["arctic_lnh"]["duck8"],
    "dereverb": VARIANTS["wef_06136"]["wpe20"],
    "de-ess": VARIANTS["arctic_ljm"]["ds4"],      # Max 2026-11-20: rejected on arctic_ljm (preferred the raw clip)
}


# -- measurements (hints for picking; Max's ears judge) -----------------------------------------------

def measure(x, fs, ref=None):
    r, fr = frames_db(x, fs)
    floor = float(np.percentile(r, 5)); sp = speech_median_db(x, fs)
    X = np.abs(np.fft.rfft(x * np.hanning(len(x)))) ** 2; f = np.fft.rfftfreq(len(x), 1 / fs); tot = X.sum()
    band = lambda a, b: round(float(X[(f >= a) & (f < b)].sum() / tot), 4)
    lowshare = []
    for row in fr:
        F = np.abs(np.fft.rfft(row)) ** 2; ff = np.fft.rfftfreq(len(row), 1 / fs)
        lowshare.append(F[ff < 200].sum() / max(F.sum(), 1e-20))
    pops = int(((np.array(lowshare) > 0.6) & (r > sp - 6)).sum())
    quiet = fr[(r < np.percentile(r, 15)) & (r > -150)].ravel(); hum = {}
    if len(quiet) >= 2048:
        seg = 2048; Q = np.mean([np.abs(np.fft.rfft(quiet[i * seg:(i + 1) * seg] * np.hanning(seg))) ** 2
                                 for i in range(len(quiet) // seg)], 0)
        fq = np.fft.rfftfreq(seg, 1 / fs)
        for hz in (50, 60, 100, 150, 180, 300):
            hum[hz] = round(float(10 * np.log10(Q[np.argmin(np.abs(fq - hz))] + 1e-20)), 1)
    out = {"peak_dbfs": round(float(db(np.abs(x).max())), 2), "floor_db": round(floor, 1), "speech_db": round(sp, 1),
           "b<100": band(0, 100), "b100-250": band(100, 250), "b2-5k": band(2000, 5000), "b4-8k": band(4000, 8000),
           "pop_frames": pops, "noise_at_hz": hum}
    try:
        import pyloudnorm
        out["lufs"] = round(float(pyloudnorm.Meter(fs).integrated_loudness(x)), 2)
    except Exception:
        pass
    if ref is not None:  # how much was changed: the residual after matching the level, relative to the input
        g = float(np.dot(x, ref) / max(np.dot(x, x), 1e-20))
        out["residual_db"] = round(float(10 * np.log10(((g * x - ref) ** 2).sum() / (ref ** 2).sum())), 1)
    return out


def run_recipe(name, src, dst):
    """One named recipe on any clip: mono, its own rate, 16-bit; prints the measurements before and after."""
    import soundfile as sf
    if name not in RECIPES:
        sys.exit(f"unknown recipe {name}: {', '.join(RECIPES)}")
    label, fn = RECIPES[name]
    x, fs = sf.read(str(src), dtype="float64", always_2d=True); x = x.mean(axis=1)
    y = fn(x, fs); y = np.pad(y, (0, max(len(x) - len(y), 0)))[: len(x)]
    sf.write(str(dst), y, fs, subtype="PCM_16")
    y16, _ = sf.read(str(dst), dtype="float64")
    print(json.dumps({"recipe": name, "label": label, "source": str(src), "output": str(dst),
                      "sha256": hashlib.sha256(Path(dst).read_bytes()).hexdigest(),
                      "before": measure(x, fs), "after": measure(y16, fs, x)}, indent=1))


def main():
    import soundfile as sf
    if "--recipe" in sys.argv:
        i = sys.argv.index("--recipe")
        if len(sys.argv) != i + 4:
            sys.exit(__doc__)
        return run_recipe(*sys.argv[i + 1:i + 4])
    args = [a for a in sys.argv[1:] if not a.startswith("--")]
    if len(args) != 1:
        sys.exit(__doc__)
    out = Path(args[0]); out.mkdir(parents=True, exist_ok=True)
    report = {}
    for key, src in CLIPS.items():
        if hashlib.sha256(src.read_bytes()).hexdigest() != SHA[key]:
            sys.exit(f"{key}: {src} is not the plan's clip")
        x, fs = sf.read(str(src), dtype="float64", always_2d=True); x = x.mean(axis=1)
        report[key] = {"source": str(src), "fs": fs, "original": measure(x, fs), "chosen": CHOSEN[key], "variants": {}}
        for name, (label, fn) in VARIANTS[key].items():
            if "--all" not in sys.argv and name != CHOSEN[key]:
                continue
            y = fn(x, fs)
            y = np.pad(y, (0, max(len(x) - len(y), 0)))[: len(x)]   # deep-filter -D returns a few ms short
            p = out / f"{key}.{name}.wav"; sf.write(str(p), y, fs, subtype="PCM_16")
            y16, _ = sf.read(str(p), dtype="float64")
            report[key]["variants"][name] = {"label": label, "file": p.name,
                                             "sha256": hashlib.sha256(p.read_bytes()).hexdigest(),
                                             **measure(y16, fs, x)}
            print(key, name, json.dumps(report[key]["variants"][name]), flush=True)
        print(key, "original", json.dumps(report[key]["original"]), flush=True)
    (out / "report.json").write_text(json.dumps(report, indent=1))


if __name__ == "__main__":
    main()
