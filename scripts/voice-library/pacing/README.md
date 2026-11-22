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
    pacing_cer.py --out out                     # Whisper CER of the renders (needs faster-whisper)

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
`v33-en-all.json`: all 71 voices of the bundle, one seed each; the six
share-alike voices have since left the app and the file (#253), so 65 remain.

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

## Results, enhanced donor clips: v34 against v33 (2026-11-12, #187)

v34 replaces the 21 shipped Kyutai Unmute donors' plain clips with Kyutai's
enhanced versions. `v33-en-donors-plain.json` and `v34-en-donors-enhanced.json`
are the same renders from each English bundle: Mary, Stephen, Javert, Ramone
and Rita with five seeds each, the other 16 with three. The v33 side
reproduces the earlier v33 numbers exactly (same seeds, same machine), so
the two compare like for like. Each report also carries `whisper_cer`: the
character error rate from `../pacing_cer.py` (faster-whisper large-v3-turbo,
int8; lowercase, letters and digits only). Whisper spells "14th" and
"3:45 PM" its own way, which puts a floor of about 1-4% under every voice: a
word-perfect transcript with the numbers spelled out scores 3.9% (Chujus).

| voice | seeds | between sentences, plain v33 → enhanced v34 (median / p90) | longest pause | silence | syllables/s | reference silent | Whisper CER, mean |
|---|---|---|---|---|---|---|---|
| Mary | 5 | 970 / 1232 → 980 / 1317 ms | 1490 → 1790 ms | 29% → 31% | 3.70 → 3.57 | 26% → 29% | 0.9% → 1.3% |
| Stephen | 5 | 1050 / 1260 → 985 / 1232 ms | 1390 → 1400 ms | 30% → 29% | 3.62 → 3.71 | 26% → 25% | 1.4% → 1.4% |
| Javert | 5 | 995 / 1173 → 960 / 1191 ms | 2540 → 2880 ms | 33% → 34% | 3.38 → 3.26 | 48% → 48% | 1.0% → 1.2% |
| Ramone (floyd2026) | 5 | 1000 / 1225 → 790 / 1042 ms | 1420 → 1080 ms | 27% → 29% | 3.02 → 3.18 | 18% → 19% | 1.1% → 0.9% |
| Rita | 5 | 1115 / 1265 → 1355 / 2138 ms | 1690 → 2930 ms | 32% → 38% | 3.95 → 3.51 | 28% → 39% | 1.2% → 1.4% |
| 2181 | 3 | 795 / 953 → 765 / 932 ms | 1070 → 1090 ms | 30% → 29% | 4.67 → 4.77 | 12% → 12% | 1.4% → 1.4% |
| A96a | 3 | 330 / 390 → 385 / 468 ms | 450 → 550 ms | 14% → 20% | 5.03 → 4.94 | 18% → 18% | 1.8% → 1.3% |
| Amazon Box | 3 | 340 / 682 → 365 / 522 ms | 1280 → 870 ms | 23% → 21% | 4.89 → 5.04 | 20% → 21% | 1.7% → 1.5% |
| Andrea | 3 | 1035 / 1382 → 835 / 1421 ms | 1590 → 3210 ms | 38% → 37% | 3.53 → 3.42 | 35% → 37% | 1.5% → 1.9% |
| Antoine (antoine_vala) | 3 | 990 / 1136 → 875 / 985 ms | 1230 → 1210 ms | 32% → 33% | 4.58 → 4.59 | 32% → 30% | 1.4% → 1.4% |
| Breaking (breaking_1) | 3 | 630 / 783 → 595 / 831 ms | 830 → 980 ms | 27% → 26% | 3.77 → 3.79 | 25% → 25% | 1.5% → 1.5% |
| Chujus | 3 | 770 / 1054 → 505 / 759 ms | 1400 → 1000 ms | 30% → 25% | 4.47 → 4.55 | 26% → 24% | 1.9% → 3.9% |
| Enrique | 3 | 210 / 413 → 740 / 816 ms | 500 → 910 ms | 17% → 22% | 4.54 → 4.81 | 8% → 14% | 1.5% → 1.5% |
| Erick | 3 | 205 / 330 → 380 / 559 ms | 520 → 1160 ms | 16% → 19% | 3.88 → 4.08 | 7% → 10% | 1.4% → 1.2% |
| John (john_triguero) | 3 | 810 / 893 → 815 / 1029 ms | 920 → 1130 ms | 25% → 31% | 4.37 → 4.42 | 16% → 20% | 1.0% → 1.4% |
| Manahen | 3 | 620 / 793 → 695 / 865 ms | 850 → 1030 ms | 22% → 34% | 4.34 → 4.25 | 27% → 33% | 2.3% → 0.9% |
| Richard (richard_cuban) | 3 | 655 / 870 → 780 / 870 ms | 980 → 880 ms | 27% → 27% | 4.32 → 4.67 | 25% → 25% | 3.2% → 1.5% |
| Rony | 3 | 900 / 1039 → 915 / 1049 ms | 1080 → 1090 ms | 28% → 28% | 4.10 → 4.36 | 32% → 34% | 1.5% → 1.1% |
| SSA (ssa150803) | 3 | 750 / 896 → 765 / 926 ms | 980 → 1020 ms | 23% → 23% | 4.63 → 4.82 | 13% → 14% | 2.0% → 1.4% |
| Yesid | 3 | 830 / 993 → 610 / 853 ms | 1200 → 890 ms | 30% → 27% | 3.91 → 3.98 | 22% → 23% | 1.9% → 1.4% |
| Zerocool | 3 | unmeasured → 850 / 1033 ms | 190 → 1190 ms | 4% → 35% | 4.31 → 3.95 | 0% → 39% | 1.4% → 2.0% |

The enhanced clips don't shorten the pauses overall. Across the 20 voices
whose pauses can be measured both ways, the median pause between sentences
moves by +8 ms (9 shorter, 11 longer). For the English candidates:

- Stephen (-65 ms) and Javert (-35 ms) are within one seed's noise (about
  ±100 ms).
- Mary is unchanged (+10 ms), but her longest pause grows to 1.8 s.
- Ramone is shorter (-210 ms).
- Rita is longer (+240 ms, with a 2.9 s pause). Her enhanced clip is 39%
  silent against 28%.

Zerocool's plain clip was too noisy to measure. The enhanced one has a
clean noise floor, so its pauses show (850 ms). Every render stays
intelligible: the worst single render is 5.2% (Andrea, which misheard
"3:45 PM"). Trimming the reference, as in the v33 results above, is still
what shortens the pauses.
