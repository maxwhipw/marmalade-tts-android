# AudioSeal watermark: model export and checks (#163)

`app/src/main/assets/watermark/audioseal-gen16.onnx` is AudioSeal's base
generator (Meta, MIT; NOTICE.md), exported here from the official checkpoint.
The app adds its mark to all on-device speech (`audio/watermark/` in the app,
REPO-MAP "Watermark").

- `export_audioseal.py` downloads `generator_base.pth` and `detector_base.pth`
  from Hugging Face `facebook/audioseal` at the pinned revision, checks their
  SHA-256 (`SHA256SUMS`), and exports:
  - `audioseal-gen16.onnx` (shipped): 16 kHz audio in, the 16 kHz watermark
    out, the fixed 16-bit message 0x4D54 ("MT", Marmalade TTS) built in. With
    `--fp16` the weights are stored as fp16 behind a Cast to fp32 (30 MB
    instead of 60 MB; compute stays fp32; the mark differs from the fp32
    export by at most 4e-5, below 16-bit PCM's step);
  - `audioseal-gen16-fp32.onnx`, `audioseal-det16.onnx` (detector, for checks
    only; not in the app).
  The export is not bit-reproducible: on #204's rerun (on the build machine,
  `requirements.txt`, the checked inputs) all three outputs came out with
  SHA-256s other than `SHA256SUMS`'s. The shipped generator still matches
  its line there (#163's export, its stack traces later removed by
  `strip_traces.py`, below), and the fresh detector worked (0.04 of frames flagged on
  unmarked speech, 1.0 on the app's marked speech), so use a rerun for
  checks, not to replace the shipped file.
- `strip_traces.py` drops the stack traces torch's exporter records on each
  node (`pkg.torch.onnx.stack_trace`, with the exporting machine's file
  paths); `export_audioseal.py` runs it on every export. #262 ran it on the
  shipped generator: same graph and weights, and ONNX Runtime 1.26.0's
  outputs bit-identical to the unstripped file's on six fixed inputs, with
  graph optimization off and fully on.
- `simulate.py` models the app's marking (the same resampler, 20 ms grid and
  0.1 s context as `WatermarkWindows`) on speech clips and runs the detector
  after MP3, Opus and a simulated phone call.
- `check.py` checks any audio file for Marmalade's mark with Meta's official
  detector (below, "Checking a file"); `check_eval.py` measures it.

Use a throwaway venv from `requirements.txt` (CPU only), e.g.:

```bash
uv venv -p 3.11.15 .venv
uv pip install --python .venv --index-strategy unsafe-best-match \
  --extra-index-url https://download.pytorch.org/whl/cpu -r requirements.txt
.venv/bin/python export_audioseal.py --out out --fp16
.venv/bin/python simulate.py out/audioseal-gen16.onnx out/audioseal-det16.onnx clip.wav
```

The detector reports, per 16 kHz sample, the probability that the mark is
there. Judge presence by the share of frames above 0.5, never by the decoded
bits: unmarked audio decodes random bits. A public detector means anyone can
check the mark, and a motivated person can strip or forge it: it is a
good-faith label, not proof.

## Checking a file (`check.py`, #211)

`check.py` answers "is this audio from Marmalade?" for any file. It runs
Meta's official AudioSeal detector (`detector_base.pth`, the pinned revision
above, SHA-256 checked before it is loaded, downloaded once into
`~/.cache/marmalade-watermark/`) and prints, per file, the share of the audio
where it finds a watermark, the decoded 16-bit message and how many bits
match Marmalade's 0x4D54, and a verdict:

- **Marmalade watermark found**: at least 0.25 of the audio marked and at
  least 14 of 16 bits match (exit status 0);
- **an AudioSeal watermark, but not Marmalade's**: marked, but the message
  is another one (exit 1);
- **no watermark found** (exit 1). When less than 0.25 is marked but a second
  or more of it still decodes Marmalade's message, a note says part of the
  audio may be Marmalade's: a marked clip inside longer audio.

An unreadable file exits 2. WAV, FLAC, Ogg Vorbis/Opus and MP3 are read
directly, anything else through ffmpeg if it is installed. The detector isn't
keyed to Marmalade: it finds any AudioSeal mark, and only the message says
whose it is.

Setup needs only `requirements-check.txt` (no ONNX tooling; Python 3.10+):

```bash
python3 -m venv wm-check
wm-check/bin/pip install -r requirements-check.txt \
  --extra-index-url https://download.pytorch.org/whl/cpu
wm-check/bin/python check.py recording.mp3 other.wav
```

The extra index gives Linux torch's CPU-only build; on macOS and Windows,
PyPI's torch is already CPU-only (on Windows use `wm-check\Scripts\python`).
`--model <path>` uses a copy of `detector_base.pth` you already have.

### Thresholds, measured

`check_eval.py` runs the same `Checker` over known audio. #211's run (on the
build machine, `requirements-check.txt`, Python 3.11.15, 2026-11-15):
`check_eval.py --marked <app>/assets/voice-samples --unmarked <refs>
--unmarked-codecs 120 --unmarked-max 200 --other 40 --splice 30`. The
unmarked speech is data-curator's library reference clips (the first 200 by
name: 31 datasets, many languages, 33 minutes); "another message" is 40 of
them marked with AudioSeal's base generator and a random message at least 3
bits from 0x4D54.

| audio | runs | share marked: min / median | bits matching 0x4D54 | verdicts |
|---|---|---|---|---|
| the app's voice samples (marked, then Opus 32k; 0.8–4.4 s) | 647 | 0.77 / 0.99 | 16 on 636, 15 on 10, 14 on 1 | Marmalade 647 |
| the same, then MP3 64k | 647 | 0.66 / 0.98 | 14–16 on 646, 12 on 1 | Marmalade 646, other 1 |
| the same, then Opus 24k | 647 | 0.48 / 0.90 | 14–16 on 646, 12 on 1 | Marmalade 646, other 1 |
| the same, then a phone call (300–3400 Hz, 8 kHz G.711) | 647 | 0.62 / 0.96 | 14–16 on all | Marmalade 647 |
| unmarked speech | 200 | max 0.049 | 7–15 (random) | none 200 |
| unmarked, then MP3 64k / Opus 24k / phone call | 3 × 120 | max 0.041 / 0.022 / 0.078 | random | none 360 |
| AudioSeal with another message, as-is and the three codecs | 4 × 40 | 0.98 / 1.00 | 3–13 (each its own message, exactly) | other 160 |
| a voice sample spliced between two unmarked clips (5–16% of the file) | 30 | 0.00 / 0.08 (max 0.17) | 16 on 15, 14–15 on 4 | none 30, note on 19 |
| silence, white noise | 4 | 0 | random | none 4 |

So 0.25 sits three times above the most unmarked speech scored and half the
least a marked sample scored. A random message matches 14 or more bits by
chance 0.2% of the time; one 1.4 s sample (Edvardas, Italian) decoded only
12 after MP3 or Opus 24k, so very short, heavily compressed clips can come
out "not Marmalade's". The samples are 1–4 s; longer speech gives the
detector more to go on. The splice note never fired on unmarked or
other-message audio here, but in a long unmarked recording the scattered
frames add up past a second, so its message (random) matching 14 bits is the
only guard there: treat the note as a lead, not a verdict.

Not measured here: speed or pitch changes (#158: AudioSeal failed a ±10%
speed change on 3 of 3 clips), re-recording through a speaker, neural codecs
(#158: DAC at about 6 kbit/s removed it from 2 of 3), and deliberate removal
or forgery, which the public detector makes possible.
