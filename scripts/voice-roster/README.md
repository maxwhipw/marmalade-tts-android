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
Renders are desktop renders through a port of the app's PocketEngine, each voice at **the temperature the app
plays it at**: its locked level (`PocketVoiceTemperatureData.kt`, from `temperatures.py`; #284), else the default
0.3. Seed 1 (see `render.py`'s docstring for what is carried over and what isn't). After a lock changes, rerun
`run.sh`: only that voice's renders are new (a 0.3 lock is the same take as none), and `gains.py` refuses
loudness measured at another temperature than the app's.

The lab is `docs/design/voice-roster-lab.html` in the main checkout (gitignored, with its data and
audio in `docs/design/voice-roster-lab/`), served by the labs server as
`marmalade-tts-design/voice-roster-lab.html`.

## Rerun after a change

Any change to the voice set (a resync of `scripts/voice-library/`, a new latent, a withheld voice),
the engine catalog (`PocketBundleReleases.kt`, `SmallPocket.kt`) or `sentences.json` is picked up
by the plan; only the pairs it touches are rendered and scored again.

```bash
cd ~/coding/marmalade-tts-android            # a checkout of main, on the hub
export BUILD_HOST=<heavy-work box>       # its ssh name (or VOICE_ROSTER_HOST); every remote script reads it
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
| render + score cache | `~/build/tts/voice-roster-cache/` on the box | **keep it**: `renders/<key>.wav+json`, `scores/<model>/<key>.json`, `opus/` |
| scratch | `~/build/tts/voice-roster-work/` on the box (`VOICE_ROSTER_WORK`) | archives, unpacked downloads, venv; delete after a run (venv: `uv pip freeze --python venv/bin/python` first if you changed it) |
| loudness (for #228) | `docs/design/voice-roster-lab/loudness.json` in the main checkout | `engines.<id>.all/offered`: median, p10, p90, quietest, loudest, range, highest true peak, voices over −1 dBTP; `voices.<key>.<engine>`: lufs, true_peak |
| download archives | `~/coding/scratch/c203/release`, `c219/bundles`, `c187/release` on the hub (`VOICE_ROSTER_BUNDLES`) | checked against the catalog's sha256 |
| hub plan | `~/.cache/voice-roster/plan.json` | |

A render's cache key (`cache.render_key`) covers the voice (its APK latent's sha256, or its clip's
sha256 plus the encoder archive's), the engine archive's sha256, the exact model text, the seed, the
temperature and `cache.RENDERER_VERSION`: bump that when `render.py` changes what it produces. A
transcript or embedding is keyed by its model and the audio's key.

## Pocket's output gain (#228, #233, #285)

A Pocket clone copies its reference recording's level, so before #228 voices differed by 10–17 LU
on most engines. `gains.py` (the last step of a full `run.sh`) writes
`app/src/main/java/app/marmalade/tts/engine/pocket/PocketVoiceGainData.kt`: per engine and voice a
gain in dB, **solved so the voice's output after the app's whole chain** (gain, EQ, `PocketLimiter`,
PCM16, through `pocketpcm.py`'s exact port) **measures at `gains.TARGET_LUFS`** within 0.1 LU: the median
of its 3 takes, each its own request. 0.1 dB steps, at most +24 dB. `PocketPcm` applies the gain to every
sample, then the app's look-ahead limiter (`PocketLimiter`, −1.5 dB on a 4× oversampled peak estimate) keeps
the true peak under −1 dBTP.

**Changing the level:** `TARGET_LUFS` in `gains.py` is the one place it is set (Max picks it by ear, #285), or
`run.sh --target <LUFS>` for one run; the generated Kotlin's header says which target it was solved at. A new
target needs a new solve (no renders): `run.sh --steps gains [--target T]`, then the audition samples' gains
(`scripts/voice-samples/render.py level`, #330; `VoiceSamplesTest` fails until then).

Before #285 the gain brought each render to −14 LUFS *before* the limiter (#233), so the limiter took 0–4 LU
off some voices and the output spread 2.7 LU across the offered pairs (median −15.3). Solved after it, the
offered pairs land within 0.1 LU of each other.

Two steps, because the solve needs the render cache and the table needs this checkout:
- `gains.py solve` (heavy-work box, the roster venv; `remote.sh`'s `gains` step) runs every pair with a whole
  measurement through pocketpcm, starting from #233's gain and stepping by secant until the output measures at
  the target (a few measurements per pair), and writes `solved.json` (the target, `loudness.json`'s sha256 and
  the limiter's settings with it).
- `gains.py table` (hub) writes the Kotlin from `solved.json`, and refuses one solved at another target, from
  another `loudness.json` or with another limiter.

A voice with an EQ (`PocketVoiceEq.kt`, mirrored in `pocketpcm.VOICE_EQ`; #237: Thorsten on German Pocket,
a +3.5 dB high shelf from 3 kHz) gets it between the gain and the limiter. The plan carries the table
(`voice_eq`), `export.py` measures those pairs' loudness through the shelf (`loudness.json` records it as
`eq`), and `gains.py` refuses measurements made with another EQ than the app's: after an EQ change, rerun
`run.sh --steps "export gains"` (no renders).
`limited.py` measures the cached renders through pocketpcm with `solved.json`'s gains on the heavy-work box
and reports per engine the offered pairs' LUFS spread, pairs over −1 dBTP (must be 0), the limiter's peak cut
and how hard it works (the share of each take turned down by more than 0.1, 1, 3 and 6 dB, and `lu_cut`, the
loudness it takes away), with the hardest-limited pairs: the voices to listen to for squash or pumping:

```bash
venv/bin/python scripts/voice-roster/limited.py --results out/results.json --loudness out/loudness.json \
  --solved out/solved.json --cache ~/build/tts/voice-roster-cache --out limited.json --workers 4
```
Per voice × engine, not per voice: Spanish and Portuguese carry little of the clip's level, so one
gain per voice would widen their spread (4.4 → 9.7 LU, 4.6 → 12.3 LU).

The renders are stored **without** the gain, so a rerun derives the same table from the same
renders. Commit the regenerated file. `gains.py` refuses measurements made on other latents or
downloads than the checkout ships, and `PocketVoiceGainTest` fails the unit tests until the table
matches them: **after any latent, download, voice, EQ or limiter change, rerun `run.sh`** (a full run, not
`--voices`). By hand: `gains.py solve` on the box, then `gains.py table --results <lab>/results.json
--loudness <lab>/loudness.json --solved <lab>/solved.json`. It prints each engine's spread before and after.

Pocket's audition samples (`scripts/voice-samples/`, #204) are rendered through the app, so
re-render them after the table changes, or their level won't match the voice's live speech.

## Same-words clones (#231)

For every voice on the native voices lab (#234: the app's voices, the judged Kyutai donors, Max's
character takes) and data-curator's voice-search candidates, the clone reads **the same words as an
original recording** of that speaker, so the two can be compared side by side by ear:

- **held out**: the clone is made from the voice's reference clip (the APK latent; donors,
  characters and candidates through the v34 encoder) and reads the words of a **different**
  recording of the same speaker, from data-curator's `library/heldout.tsv` (path, dataset
  transcript, utterance id, sha256; webm takes are decoded with ffmpeg into the cache's `decoded/`);
- **same clip**: only one recording exists (every Kyutai donation is one 10 s file; character takes):
  it is transcribed with Whisper large-v3 (Nemotron for Hindi) and the clone reads its words,
  labelled "same clip as the reference";
- **skipped**, with the reason: unintelligible to Whisper (empty, or mean log-prob under −1,
  faster-whisper's own bar), no transcript and no ASR for the language, no clip on record
  (the designed candidate voices).

One clone per voice on its native-language engine as the lab groups it (English Pocket where the
language has none, labelled), temperature 0.3 (the app default), seed 1, one request per text.
The **Spanish- and Portuguese-native voices** are also cloned at 0.5, 0.7 and 1.0 (Max, 2026-11-18:
their clones don't sound like their speakers; the roster's lowest native margins): a `clones` list,
one entry per temperature, with `clone` the 0.3 one.
**Candidates** come from data-curator's `research/voice-search-candidates-2026-11.tsv`
(`--candidates`, repeatable): every row not already on the lab and not in `CANDIDATE_EXCLUDE`
(can't ship), at 0.3, marked `candidate`, `language`, `gender`. New rows are picked up on a rerun.
A **recut** candidate clip for a lab voice (overrides `recut`) gets a second same-clip clone made
from it, in the voice's row as `recut`. Its `note` is the card's label; a note starting "cleaned:"
names a cleanup.

**Cleaned clips** (#249): `clean_clips.py` holds the gentle cleanups Max asked for by ear (hum,
harsh highs, plosive pops, room echo, a too-close mic), each with the strengths tried (`VARIANTS`), the
one the lab uses (`CHOSEN`) and why. It runs on the heavy-work box in a small venv (numpy, scipy,
soundfile, pyloudnorm, nara-wpe; ffmpeg and the deep-filter 0.5.6 CLI), writes the cleaned clips and
`report.json` (per variant: residual against the clip, noise floor, band shares, hum peaks), and is
deterministic. The chosen clips live next to data-curator's recuts in
`~/datasets/voice/<dataset>/refs-candidates/<voice>_c249_clean.wav` on the box, entered as recuts with
the original card's text:

```bash
uv venv venv && uv pip install --python venv/bin/python numpy==2.5.4 scipy==1.18.1 soundfile==0.14.0 pyloudnorm==0.2.0 nara-wpe==0.0.11
DEEP_FILTER=<deep-filter binary> taskset -c 0-7,16-23 nice -n 19 choom -n 500 -- venv/bin/python clean_clips.py out [--all]
```
The chosen chains are reusable recipes for any clip (`clean_clips.py --recipe close-mic|hum|plosives|dereverb|de-ess
IN.wav OUT.wav`). [CLEANUP-RECIPES.md](CLEANUP-RECIPES.md) lists each recipe's exact steps, parameters, order and
Max's verdict (close-mic worked on sof_05679; de-ess was rejected on arctic_ljm).
**Excerpts** (#250): a card whose original is a read list (each sentence read on its own, a pause at every
sentence boundary, as in data-curator's joins of separate ARU and ARCTIC sentence files) is hard to compare
by ear. An override `excerpt` makes the card play only part of the original: the clip up to `end` seconds,
with the stretch `cut` (inside the pause between two sentences) taken out and 10 ms fades at the join. The
clone reads the excerpt's `text`. **The voice doesn't change**: it is still cloned from the whole clip, as
it would ship, so the clone keeps the list cadence it learned from the reference (its pauses aren't
shortened). The excerpt is cut once into the cache's `decoded/<ref key>-x<hash>.wav`, gets the ASR verify
like a held-out original (did the cut land between the right sentences?), and its `note` goes into the
export as `original.excerpt`, which the card shows.
Which cards: #250 (2026-11-20) measured the pauses inside every original (10 ms frames on the lab's
opus files, below max(noise floor + 12 dB, 95th-percentile level - 40 dB), at least 0.4 s) and took the
read lists: at least 3 sentences, with a pause of at least 0.55 s at every boundary. That gave 7 cards (aru_03, aru_04, aru_09, aru_11, arctic_slt,
clm_00610, vem_08784). Each got its first two sentences, with `cut` leaving 0.15 s of pause either side
(0.3 s in all) and `end` 0.15 s after the second sentence. Two donor clips also passed the rule but start
mid-sentence (dhruv_rao, louis) and were left alone, as were the 17 cards with natural pauses of 1 s or more
(Kyutai donations, dataset takes), which aren't read lists.

**Extra pairs** (#251): for a voice Max is unsure of, data-curator adds other recordings of the speaker as
rows keyed `<voice>~pair2`, `<voice>~pair3`, … in `library/heldout.tsv` (its README has the convention: a
bare-key row stays the card's main pair, so a same-clip card stays same-clip). Each becomes one more pair
on the card: that recording, and a clone **from the voice's usual reference** (the voice never changes)
reading its words, at 0.3. They are transcribed, rendered, verified and levelled like any held-out pair,
and the export puts them in the voice's row as `pairs` (`n`, `text`, `original`, `clone`, `verify`,
`skipped`; audio `<voice>.pairN.{original,clone}.opus`), which the lab shows as "Another pair 1, 2, 3"
under the main pair. A text fix for one goes in the overrides under its own key (`"<voice>~pair2"`).
Cards with no extras have a **"Want another pair"** toggle; it saves `more: true` (stamped like the
rest) in the voice's entry of Max's picks (`~/labs/_state/native-voices-lab.json`) and shows as
`want_another_pair` in "Copy my picks", so the head can batch the requests to data-curator.
First batch (2026-11-20): aru_03, aru_04, scf_05223, sof_06592, mif_03397.

**Other clones** (#252): for a voice whose clone isn't great, the card also shows clones made another way,
each **reading the card's own words** and compared with the card's own original (so they line up with the main
clone):
- **other references**: data-curator's `library/ref-candidates.tsv` (same columns as `heldout.tsv`; rows keyed
  `<voice>~ref2`..`~ref4`, files in `<dataset>/refs-candidates/`; the bare key stays the current reference). Each
  clip goes through the v34 encoder (which reproduces an APK latent to ~1e-6) and its clone reads the card's
  words. The card plays the clip itself too ("That clip"), so Max can hear how well it is read.
- **at Alba's level**: `LEVEL_VOICES` (wef_06136, arctic_eey, sof_05679, Kerstin; Max, 2026-11-20: does a
  reference's input level change its clone?): the reference changed by **plain gain only** to the integrated
  loudness of `LEVEL_TO`'s raw reference (cstr_alba, −19.5 LUFS, one of the best clones). No normalising,
  compressing or limiting; where the gain would push the sample peak over 0 dBFS, the clone takes the most gain
  that doesn't and the row says how far short it is (`level`: gain_db, wanted_db, short_lu, from the render's
  metadata). The gain is applied after `make_voice_cache.preprocess`, whose clipping guard would otherwise scale it
  back. The base is the card's cleaned #249 clip where it has one (its "cleaned: …" recut; that row then reads the
  cleaned clip's words, so gain is the only change from the cleaned clone), else its reference.
- **pushed**: `PUSH_VOICES` (Kerstin at ×1.5): the usual latent pushed from the average voice as #242 does
  (`scripts/clone-diagnosis/push.py`: x' = x + (alpha − 1)(mu_v − mu), mu over latents.bin's shipped voices).
  The render cache key carries the push and the latents.bin it averages.

Plan keys `<voice>~refN` / `<voice>~push` with `alt_of`; rendered and verified (clone side) like any clone; the
export puts them in the voice's row as `alts` (`kind` ref|push, `n` or `alpha`, `reference` {file, utterance,
duration_s, text} for a ref, `clone`, `verify`, `skipped`; audio `<voice>.refN.{reference,clone}.opus`,
`<voice>.push.clone.opus`, `<voice>.alba.clone.opus`), which the lab shows as "Other reference N",
"Reference at Alba's level, +x dB" and "Pushed ×1.5" rows. In-house
listening only: if Max picks one, data-curator makes that clip the reference (or the push is taken up
separately); nothing here changes what ships. First batch (2026-11-20): Kerstin (alt references + push), Mucky
(alt references; his reference reading is halting).

**No scores** (Max, 2026-11-18: his ears judge): `scores` is null; only transcripts and audio.

**Verify** (#247): an ASR check that each side of a pair says the card's words. Whisper large-v3
(plus Nemotron for Hindi; none for Irish, Malayalam or Nepali, which it can't write or spell)
hears the main clone and, for held-out pairs, the original
(a same-clip original's text is its own ASR, so checking it proves nothing), and a recut's clone (#249: a
cleaned clip's clone should still say the words; the row's `recut.verify`). The best model's WER
(CER for Japanese and Chinese) against the card text goes into the voice's `verify`
(`clone`, `original`, `flag`), and the lab card shows a small tag when a side is over the bar
(`VERIFY_BAR` in `same_words.py`: the bar's reasoning is there). A clone on English Pocket reading a
language it has no model for can't say the words; its card already says so, and it isn't flagged.
It only points where to listen:
a flag never drops or ranks a voice. The render step checks every new main clone as it lands;
`--steps verify` checks the held-out pairs and recut clones already rendered. Results are cached per model and audio
in the cache's `scores/`, so an export reads them without running ASR.

**Level** (#247, #252): the export brings every original and clone to **−20 LUFS** (`LAB_LUFS`) by plain gain,
through `pocketpcm`'s PocketLimiter port (−1.5 dBFS ceiling) only where that gain would push the peak over it,
so Max compares each pair at equal volume. #247 used −14, the app's level; Max found the originals boosted too
high, and #252 measured why (2026-11-20, all 319 rendered cards): the originals sit at a median −20.9 LUFS raw
(p10 −24.6, p90 −18.2; clones −22.4), so −14 lifted them a median 6.9 dB (14 by over 15 dB, noise and all) and the
limiter acted on 99% of them, taking a median 5.4 dB off their peaks (clones: 100%, 5.8 dB). At −20 the median
original moves +0.9 dB and the limiter touches 35% (median 1.3 dB, clones 45%, 1.4 dB); −18 still limits 76%, −23
limits 4% but plays quiet on a phone. −20 is also next to Alba's raw reference (−19.5). Each lab file's gain and
limiter amount is kept beside its opus in the cache and exported as `levels` (`gain_db`, `limiter_db`: how far the
loudest peak would have passed the ceiling), with a per-kind summary in `summary.level`. An **app voice's clone goes
through its EQ** (`PocketVoiceEq`, the plan's `voice_eq`: Thorsten's +3.5 dB shelf on German Pocket) as the
app plays it: gain, shelf, limiter, the loudness measured through the shelf (#252: the card played him without
it, about 3 dB duller above 3 kHz than what ships). The clone's `eq` in the export says which. Files are **64 kbit/s
Opus** (#252): at 32 and 48k libopus codes speech in its SILK/hybrid modes, which took ~2.7 dB off
everything above 3 kHz on Thorsten's clone; 64k kept it within 0.2 dB. The render cache stays
raw; the opus cache names carry the level, the rate and the shelf (`.n20.o64[.eq<hash>]`).

**The export replaces the lab**, so `same_words.sh` first compares it with the lab's current
`same-words.json` and stops if it has fewer cards, rendered cards, clones, extra pairs or other clones (each
compared on its own, so new rows of one kind can't hide lost ones of another)
(`SAME_WORDS_ALLOW_SHRINK=1` when that is meant). It also refuses an export limited by `--voices`.

```bash
scripts/voice-roster/same_words.sh --dry-run   # the plan; held-out takes from $SAME_WORDS_HELDOUT (default: data-curator's library/heldout.tsv),
                                               # other references from $SAME_WORDS_REFS (default: library/ref-candidates.tsv)
# clear each run with the heavy-work box's gatekeeper, then:
scripts/voice-roster/same_words.sh --steps "setup transcribe"      # -> ~/.cache/voice-roster/transcripts.json
# hand-check the transcripts; corrections go in the lab's native-voices-lab/same-words-overrides.json:
#   {"<voice>": {"text": "...", "text_source": "hand-corrected"} | {"skip": "<reason>"} | {"same_clip": "<why>"}
#              | {"recut": {"path": "<clip on the box>", "sha256": "...", "note": "...", "text": "<optional fix>"}}
#              | {"excerpt": {"end": <s>, "cut": [<s>, <s>], "text": "<the excerpt's words>", "note": "..."}}}
#   an extra pair (#251) has its own key: {"<voice>~pair2": {"text": "..."} | {"skip": "<reason>"}}
scripts/voice-roster/same_words.sh --steps "render export"       # render also verifies each new clone
scripts/voice-roster/same_words.sh --steps "verify"              # ASR-check the held-out pairs and recut clones already rendered
```

It writes `native-voices-lab/same-words.json` (per voice: text, lang, original, clone, clones,
recut, skipped; candidate fields; a summary of counts per group) and the Opus files in
`native-voices-lab/same-words/` (`<voice>.original.opus`, `<voice>.clone.opus`,
`<voice>.clone-t<temperature>.opus`, `<voice>.recut.{original,clone}.opus`, `<voice>.pairN.{original,clone}.opus`,
`<voice>.refN.{reference,clone}.opus`, `<voice>.push.clone.opus`, `<voice>.alba.clone.opus`) in the main checkout's
gitignored `docs/design`. Scratch on the box is `$SAME_WORDS_WORK` (default `~/build/tts/c231-work`:
venv, downloads, the character takes): delete it after a run. The character takes and the donors' audio stay in-house;
never commit them or the transcripts.

## English voices reading other languages (#329)

Research for #316: how understandable is the English Pocket engine when it reads text in another language?
`english_reads_others.py` cuts the roster plan down to 4 of the English voices the app offers (Alba, Kathleen,
Ramone, Greggy: `EN_VOICES`) at their app temperatures, seed 1, reading one everyday 3-sentence paragraph per
language (`english_reads_others.json`: sv de fr es it nl pt pl fi id as written, Japanese as hand-written
Hepburn romaji with macrons and in ASCII), plus one shipped voice on each native Pocket engine reading the same
paragraph (`NATIVE_VOICE`). Each sentence is one request through `render.py` unchanged, with the target engine's
`replace_characters` applied (English has none); the sentences are joined with 0.3 s of silence into one clip.
Whisper large-v3 told the target language gives the WER; Japanese is heard by Kana Whisper and scored as Kana-CER
on its reading, and the romaji clips also by Whisper told English. Same normalisation (`metrics.py`) for all.

```bash
BUILD_HOST=<heavy-work box> scripts/voice-roster/english_reads_others.sh --dry-run   # the counts for the gatekeeper
BUILD_HOST=<heavy-work box> scripts/voice-roster/english_reads_others.sh             # setup render clips score, then the report
```

Scratch on the box is `~/c329` (venv, downloads, renders, clips; delete it after). The table and transcripts land in
`~/.cache/c329/`, the lab in the main checkout's `docs/design/english-reads-others-lab.html` with its Opus files beside
it (gitignored; notes under labs state key `english-reads-others`). `--steps ""` rebuilds only the report and lab
(`C329_SUMMARY=<html fragment>` for its summary box).

## Files

- `plan.py`: voices, engines and jobs from this checkout and data-curator's manifests.
- `sentences.json`: the sentences per language. The model text was written by hand from readings
  the app's unit tests pin (each `rule` names its test); it was not dumped from the app's code.
- `render.py`: the PocketEngine port (heavy-work box).
- `score.py`: ASR, speaker embeddings and loudness (heavy-work box).
- `metrics.py`, `loudness.py`, `export.py`: per-take and per-pair numbers into `results.json` and
  `loudness.json`, Opus audio.
- `gains.py`: Pocket's output gain table (#228), solved after the app's chain (#285): `solve` on the box, `table` on the hub.
- `temperatures.py`: each voice's locked temperature (#232) from Max's picks in the shortlist lab
  (`--picks ~/labs/_state/shortlist-lab.json`); runs on the hub, standard library only.
- `page.py`: the lab page. `run.sh` / `remote.sh`: the two halves of a run.
- `same_words.py` / `same_words_remote.py`, `same_words.sh` / `same_words_remote.sh`: the same-words clones (#231).
- `clean_clips.py`: the cleaned reference clips (#249).
- `english_reads_others.py` / `.json` / `.sh` / `_remote.sh`: English voices reading other languages (#329).
- `requirements.in` / `requirements.lock`: the heavy-work box's venv (torch from the CPU index).

Tests (no third-party packages beyond numpy): `python3 -m unittest discover scripts/voice-roster`.
`test_loudness.py`'s measuring tests need scipy and pyloudnorm and skip without them; run them in
the box's venv (`venv/bin/python -m unittest scripts/voice-roster/test_loudness.py`).

## Final release listening pass (#383)

`final200.py` renders every voice a release offers once, as the app plays it, for data-curator's
`final-2-0-0-lab.html`: the APK's latent × the release downloads, the clone reading its reference clip's own words
chunked as `PocketEngine.pocketOuterChunks` does, at the voice's locked temperature, then the whole request through
`pocketpcm` (gain, EQ, limiter) with the gains, temperatures and EQ parsed from the Kotlin tables on the checkout.
The original beside it is the exact clip the latent was made from (latents.json `recording_sha256`), at −20 LUFS by
plain gain. `plan` (hub) → `transcribe` (box, Whisper for clips with no transcript) → `render` (box) → `manifest`
(hub, joins data-curator's voices.index.json). Its docstring has the commands; it uses a slim venv (no torch).

**Round 2** (`final200_r2.py`, `final200_r2_manifest.py`): for voices Max marks Problem, what changed since the take he
rated (the roster cache still holds it; the script checks the port reproduces it sample for sample) and options that
need no fine-tune: temperatures, more seeds, a gentler level where the limiter works hard (the highest gain at which it
takes off at most 0.5 LU), and voice-specific fixes (another engine, a re-cut clip encoded the shipped way).
`--extra` adds the matched-loudness diagnosis and the gentler level to an existing run.
