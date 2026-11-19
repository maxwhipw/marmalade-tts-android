# Voice roster lab (#225)

An ongoing listening lab of **every voice the app carries** (library voices, Alba, the Japanese and
Hindi own voices, held and withheld ones) on **every Pocket engine** (v35 for en, de, fr, es, it, pt,
nl, hi, ja, plus Small Pocket at `SmallPocket.SIZE`), three sentences each, with:

- the voice's **original clip** next to its renders;
- **words wrong** per take: Whisper large-v3 (European languages, Small Pocket), Kana Whisper
  (Japanese, Kana-CER on the reading), Nemotron 3.5 ASR streaming (Hindi, WER and CER);
- **identity**: cosine similarity of each take to the voice's own clip with ECAPA-TDNN and WavLM-SV,
  its **margin** over the nearest other voice of the same gender (above 0 = nearer its own clip than
  any other library voice), the own clip's **rank**, and the **gap** from the same voice on its own
  language's engine. Cross-language similarity runs lower for everyone, so read the relative numbers;
- end-of-speech flags (no EOS, near silent, far longer or shorter than the sentence's median);
- **loudness** per take: integrated LUFS (ITU-R BS.1770-4, gated; pyloudnorm) and true peak (dBTP,
  oversampled to 192 kHz), measured on the renders before the app's watermark. Per voice × engine the
  median LUFS of the 3 takes and the highest peak; per engine the spread across voices.
  `docs/design/voice-roster-lab/loudness.json` holds them, and `gains.py` turns them into Pocket's
  output gain per voice × engine (#228, below);
- which pairs the app offers today, and each voice's status and metadata gaps;
- a verdict and note per voice × engine that Max saves (labs state key `voice-roster`, read with
  `~/.agents/skills/project-labs/scripts/lab-state.py voice-roster`).

Data-curator chose the models (2026-11-18; records under `~/coding/data-curator/records/models/`).
Renders are desktop renders through a port of the app's PocketEngine at **temperature 0.3, the app's
default**, seed 1 (see `render.py`'s docstring for what is carried over and what isn't).

The lab is `docs/design/voice-roster-lab.html` in the main checkout (gitignored, with its data and
audio in `docs/design/voice-roster-lab/`), served at
`https://<labs-server>/marmalade-tts-design/voice-roster-lab.html`.

## Rerun after a change

Any change to the voice set (a resync of `scripts/voice-library/`, a new latent, a withheld voice),
the engine catalog (`PocketBundleReleases.kt`, `SmallPocket.kt`) or `sentences.json` is picked up
by the plan; only the pairs it touches are rendered and scored again.

```bash
cd ~/coding/marmalade-tts-android            # a checkout of main, on the hub
scripts/voice-roster/run.sh --dry-run        # "N renders in the plan, M to render"
# clear the run with the heavy-work box's gatekeeper (say M renders + scoring), then:
scripts/voice-roster/run.sh
labs index                                   # only if the page is new
```

`run.sh` writes `plan.json` on the hub (`plan.py`), copies the scripts, the plan, the APK's
`latents.bin` and any missing download archive to the heavy-work box, runs `remote.sh` there
(`setup render score export`; heavy steps under `flock -o ~/.cache/tts-heavy.lock choom -n 500`,
pinned to half the cores at nice 19, stopping if under 20 GB is free), copies `results.json`,
`loudness.json` and the Opus audio back, and writes the page (`page.py`). A pilot: `--voices k1,k2` renders only those voices
(every voice stays a row and an impostor). One step: `--steps render`. Only the
render step needs the download archives; `--steps "setup score export"` (a new scoring model, or the
loudness of existing renders) copies none.

Places (environment variables override them):

| what | default | notes |
|---|---|---|
| render + score cache | `build-host:~/build/tts/voice-roster-cache/` | **keep it**: `renders/<key>.wav+json`, `scores/<model>/<key>.json`, `opus/` |
| scratch | `build-host:~/build/tts/voice-roster-work/` (`VOICE_ROSTER_WORK`) | archives, unpacked downloads, venv; delete after a run (venv: `uv pip freeze --python venv/bin/python` first if you changed it) |
| loudness (for #228) | `docs/design/voice-roster-lab/loudness.json` in the main checkout | `engines.<id>.all/offered`: median, p10, p90, quietest, loudest, range, highest true peak, voices over −1 dBTP; `voices.<key>.<engine>`: lufs, true_peak |
| download archives | `~/coding/scratch/c203/release`, `c219/bundles`, `c187/release` on the hub (`VOICE_ROSTER_BUNDLES`) | checked against the catalog's sha256 |
| hub plan | `~/.cache/voice-roster/plan.json` | |

A render's cache key (`cache.render_key`) covers the voice (its APK latent's sha256, or its clip's
sha256 plus the encoder archive's), the engine archive's sha256, the exact model text, the seed, the
temperature and `cache.RENDERER_VERSION`: bump that when `render.py` changes what it produces. A
transcript or embedding is keyed by its model and the audio's key.

## Pocket's output gain (#228, #233)

A Pocket clone copies its reference recording's level, so before #228 voices differed by 10–17 LU
on most engines. `gains.py` (the last step of a full `run.sh`) writes
`app/src/main/java/app/marmalade/tts/engine/pocket/PocketVoiceGainData.kt`: per engine and voice a
gain in dB that brings the voice to **−16 LUFS** (#233; #228 used −23, too quiet next to other
apps), at most +24 dB, rounded down to 0.1 dB. `PocketPcm` applies it to every sample, then the
app's look-ahead limiter (`PocketLimiter`, −1.5 dB on a 4× oversampled peak estimate) keeps the true
peak under −1 dBTP.
`pocketpcm.py` is an exact port of that stage; `limited.py` measures the cached renders through it
on the heavy-work box (with the roster venv) and reports per engine the offered pairs' LUFS spread,
pairs over −1 dBTP (must be 0) and the limiter's peak cut:

```bash
venv/bin/python scripts/voice-roster/limited.py --results out/results.json --loudness out/loudness.json \
  --cache ~/build/tts/voice-roster-cache --out limited.json --workers 4
```
Per voice × engine, not per voice: Spanish and Portuguese carry little of the clip's level, so one
gain per voice would widen their spread (4.4 → 9.7 LU, 4.6 → 12.3 LU).

The renders are measured **without** the gain, so a rerun derives the same table from the same
renders. Commit the regenerated file. `gains.py` refuses measurements made on other latents or
downloads than the checkout ships, and `PocketVoiceGainTest` fails the unit tests until the table
matches them: **after any latent, download or voice change, rerun `run.sh`** (a full run, not
`--voices`). By hand: `gains.py --results <lab>/results.json --loudness <lab>/loudness.json`. It
prints each engine's spread before and after.

Pocket's audition samples (`scripts/voice-samples/`, #204) are rendered through the app, so
re-render them after the table changes, or their level won't match the voice's live speech.

## Files

- `plan.py`: voices, engines and jobs from this checkout and data-curator's manifests.
- `sentences.json`: the sentences per language. The model text was written by hand from readings
  the app's unit tests pin (each `rule` names its test); it was not dumped from the app's code.
- `render.py`: the PocketEngine port (heavy-work box).
- `score.py`: ASR, speaker embeddings and loudness (heavy-work box).
- `metrics.py`, `loudness.py`, `export.py`: per-take and per-pair numbers into `results.json` and
  `loudness.json`, Opus audio.
- `gains.py`: Pocket's output gain table (#228) from `loudness.json`.
- `page.py`: the lab page. `run.sh` / `remote.sh`: the two halves of a run.
- `requirements.in` / `requirements.lock`: the heavy-work box's venv (torch from the CPU index).

Tests (no third-party packages beyond numpy): `python3 -m unittest discover scripts/voice-roster`.
`test_loudness.py`'s measuring tests need scipy and pyloudnorm and skip without them; run them in
the box's venv (`venv/bin/python -m unittest scripts/voice-roster/test_loudness.py`).
