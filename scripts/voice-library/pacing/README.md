# Pocket voice pacing (#183)

`../pacing.py` renders one fixed English paragraph through a Pocket bundle the
way the app does (its sentence chunks, temperature 0.3, end-of-speech gate,
the shipped `voice_cache/*.emb`), measures the pauses with a fixed
energy-based silence detector, and writes `pacing.json`. Every voice going
into a Pocket bundle should pass through it: a flag means its pauses sit far
outside the spread of the voices we ship.

Build machine only (CPU heavy), in a venv with numpy, onnxruntime and
sentencepiece (`--threads` caps ONNX Runtime; pin with `taskset`):

    pacing.py --bundle pocket-tts-en --out out --voices newvoice --seeds 1,2,3 --strict
    pacing.py --bundle pocket-tts-en --out out --wav newvoice=clip.wav     # before it has an .emb
    pacing.py --out out --analyze-only                                     # re-measure renders

The docstring at the top of `pacing.py` documents what it ports from the app
and the detector's thresholds. With one seed a voice's pause between sentences
moves by about ±100 ms (Stephen: 960 ms with seed 1, 1050 ms over five seeds),
so use three or more seeds for a decision. A voice whose noise floor sits
within 35 dB of its speech shows almost no silence: it is flagged as noisy
because its pauses can't be measured (aurelie, zerocool).

## Results, v33 English bundle (2026-11-11)

`v33-en-candidates.json`: the English default-voice candidates, five seeds
each, plus renders from trimmed reference clips (`+trim`: every silence in the
clip cut to 200 ms; `+edges`: only the leading and trailing silence).
`v33-en-all.json`: all 71 voices of the bundle, one seed each.

| voice | between sentences, median / p90 | longest pause | silence | syllables/s | reference silent |
|---|---|---|---|---|---|
| Alba | 515 / 630 ms | 690 ms | 21% | 4.41 | 26% |
| Jenny | 570 / 701 ms | 790 ms | 22% | 4.31 | 15% |
| Mary | 970 / 1232 ms | 1490 ms | 29% | 3.70 | 26% |
| Mary, trimmed | 750 / 871 ms | 1080 ms | 21% | 4.07 | 13% |
| Ramone (donor floyd2026) | 1000 / 1225 ms | 1420 ms | 27% | 3.02 | 18% |
| Ramone, trimmed | 765 / 972 ms | 1990 ms | 23% | 3.25 | 14% |
| Javert | 995 / 1173 ms | 2540 ms | 33% | 3.38 | 48% |
| Javert, edges trimmed | 790 / 1001 ms | 2320 ms | 29% | 3.54 | 37% |
| Javert, trimmed | 585 / 740 ms | 820 ms | 18% | 4.28 | 19% |
| Stephen | 1050 / 1260 ms | 1390 ms | 30% | 3.62 | 26% |
| Stephen, edges trimmed | 815 / 920 ms | 980 ms | 27% | 3.76 | 21% |
| Stephen, trimmed | 765 / 1052 ms | 1120 ms | 25% | 3.83 | 15% |

The four Kyutai Unmute donors pause about twice as long between sentences as
Alba and Jenny. Their references are 10 s cuts with long silences, and Pocket
copies them: across all 71 voices a render's silence share follows its
reference's (r = 0.78). Trimming the reference shortens the pauses for all
four; trimming only the clip's edges gets part of the way. Whisper
(large-v3-turbo) reads the fully trimmed renders as well as the originals
(character error rate 0-1.5% for both; 1.5-4.4% for the edges-only ones).
Whether a trimmed voice still sounds like its donor is for a listener to
judge; the default-voice lab has every version.
