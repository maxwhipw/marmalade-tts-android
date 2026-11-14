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
  its line there, and the fresh detector worked (0.04 of frames flagged on
  unmarked speech, 1.0 on the app's marked speech), so use a rerun for
  checks, not to replace the shipped file.
- `simulate.py` models the app's marking (the same resampler, 20 ms grid and
  0.1 s context as `WatermarkWindows`) on speech clips and runs the detector
  after MP3, Opus and a simulated phone call.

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
