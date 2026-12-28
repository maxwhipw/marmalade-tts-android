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
- **an AudioSeal watermark, but not Marmalade's**: marked, and the message
  reads clearly as another one (exit 1);
- **an AudioSeal watermark, but its message can't be read**: marked, but
  fewer than 14 bits match and the detector isn't sure of them, so it can't
  say whose it is (exit 1);
- **no watermark found** (exit 1). When less than 0.25 is marked but a second
  or more of it still decodes Marmalade's message, a note says part of the
  audio may be Marmalade's: a marked clip inside longer audio.

An unreadable file exits 2. WAV, FLAC, Ogg Vorbis/Opus and MP3 are read
directly, anything else through ffmpeg if it is installed. The detector isn't
keyed to Marmalade: it finds any AudioSeal mark, and only the message says
whose it is.

**Where it starts reading (#460).** The app adds the mark in 20 ms steps from
the first sample. The detector can only read the message when it starts within
about a quarter of a millisecond of one of those steps; from anywhere else it
mostly still sees the mark but decodes a scrambled message. So audio with its
start cut off, or with a jump in it (a reader skip, an edit), used to come out
"not Marmalade's". `check.py` now reads the audio in 4 s stretches and finds
each one's start for itself:

1. It tries the start the stretch before was read at (for the first, the
   file's own start). If the mark is there and the message is clear, that's it.
2. Otherwise it reads four starts on 1.5 s of the stretch (the loudest part
   that looked marked). If none shows a mark there is nothing to look for;
   unmarked audio stops here.
3. Otherwise it reads all 20 ms of starts, 0.125 ms apart, on that 1.5 s, and
   compares the best four and the first one on the whole stretch.

A start is scored by averaging the message over a 0.3 ms run of starts (3
readings, 5 in the final comparison) and taking the mean logit of its 4 least sure bits: the **certainty**. Around the
right start those readings agree and all 16 bits are about equally sure;
around a wrong one single readings can look sure too, but they change from
start to start and average out. The start is **never chosen by how well the
bits match 0x4D54**: with hundreds of starts to try, that would find
Marmalade's message in someone else's audio by luck.

Audio with its start intact usually needs no search. A search takes 5–10
seconds per stretch. After three stretches with a mark but no readable
message it searches only every eighth one until one reads clearly, so a long
unreadable file stays affordable; a long recording whose clock drifts (every
stretch off the grid again) is slow.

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

`check_eval.py` runs the same `Checker` over known audio. This is #460's run
(on the build machine, `requirements-check.txt`, Python 3.14, 2026-12-22):
`check_eval.py --marked <recordings> --unmarked <speech> --unmarked-codecs 120
--other 40 --splice 30 --trimmed 60 --jump 40 --long 10`.

- Marked: 77 recordings of the app's own output in 7 languages, 1.2–4.7 s
  each, 21 from 2.0.0 and 56 from the 2.0.1 candidate.
- Unmarked: 200 clips of human speech cleared by data-curator (16 datasets,
  28 languages, 32 minutes; 132 of them are speech-enhanced donations). This
  isn't the set #211 used in November, so the two runs' unmarked results
  aren't about the same clips.
- "Another message": 40 of those marked with AudioSeal's base generator and a
  random message at least 3 bits from 0x4D54.

| audio | runs | share marked: min / median | bits matching 0x4D54 | verdicts |
|---|---|---|---|---|
| the app's recordings | 77 | 0.98 / 1.00 | 16 on all | Marmalade 77 |
| the same, then MP3 64k / Opus 24k / a phone call (300–3400 Hz, 8 kHz G.711) | 3 × 77 | min 0.95 / 0.83 / 0.96 | 16 on all | Marmalade 231 |
| 60 of them with 0.5–19.5 ms cut off the start, as-is and the three codecs | 4 × 60 | 0.91 / 0.99 | 16 on 239, 14 on 1 | Marmalade 240 |
| two recordings joined off the grid (a jump; 3–7 s) | 40 | 0.43 / 0.77 | 16 on all | Marmalade 40 |
| one-minute files of recordings, start cut off | 10 | 0.99 / 0.99 | 16 on all | Marmalade 10 |
| one-minute files with a jump about every 10 s | 10 | 0.89 / 0.93 | 16 on all | Marmalade 10 |
| one-minute files whose first 16 s can't be read (the grid moves every 0.2 s) | 10 | 0.81 / 0.82 | 16 on all | Marmalade 10 |
| one-minute files of unmarked clips | 10 | max 0.017 | 10–13 (random) | none 10 |
| unmarked speech | 200 | max 0.069 | 7–14 (random) | none 200 |
| unmarked, then MP3 64k / Opus 24k / phone call | 3 × 120 | max 0.063 / 0.084 / 0.032 | random | none 360 |
| another message, as-is, MP3 64k and Opus 24k | 3 × 40 | 0.95 / 0.99 | 3–13 (each its own message, exactly) | other 118, can't be read 2 |
| another message, phone call | 40 | 0.85 / 0.99 | 3–13 (exactly its own on 35) | other 36, can't be read 4 |
| another message, start cut off | 40 | 0.96 / 0.99 | 3–13 (exactly its own on 39) | other 40 |
| a recording spliced between two unmarked clips (6–16% of the file) | 30 | 0.06 / 0.13 (max 0.16) | 16 on all | none 30, note on 30 |
| silence, white noise | 4 | 0 | random | none 4 |

- **Present, 0.25:** three times the most any unmarked clip scored, and well
  under the least a marked one did (0.43, around a jump).
- **14 of 16 bits:** a random message matches that many by chance 0.2% of the
  time.
- **Readable, certainty 0.6:** the app's recordings scored 0.87 or more, 0.68
  or more after Opus 24k, and 0.60 or more with the start cut off as well or
  around a jump. That leaves little room at the bottom, but it only decides
  between "not Marmalade's" and "can't be read": 14 matching bits are enough
  at any certainty. Another message can be off by a few bits at a certainty
  of up to 0.82 after a phone call: don't rely on the exact message there.

The app's own full-length output, recorded on a Pixel 6a from the 2.0.1
candidate (system voice, reader and shared text; plain, at 2× and with
effects; three with a jump in the reader), was found in 12 of 12 files, and a
recording with the mark switched off wasn't.

The note about a marked part never fired on unmarked audio here, but in a long
unmarked recording the scattered frames add up past a second (1.03 s in one
of these one-minute files), so its message (random) matching 14 bits is the
only guard there: treat it as a lead, not a verdict.

#211's run (2026-11-15, before the start search) used 647 of the app's voice
samples (Opus 32k, 0.8–4.4 s) as marked audio: 647 found as they were and
after a phone call, 646 after MP3 64k and after Opus 24k.

Not measured here: speed or pitch changes (#158: AudioSeal failed a ±10%
speed change on 3 of 3 clips), re-recording through a speaker, neural codecs
(#158: DAC at about 6 kbit/s removed it from 2 of 3), and deliberate removal
or forgery, which the public detector makes possible.
