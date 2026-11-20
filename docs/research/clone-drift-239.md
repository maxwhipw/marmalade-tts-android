# Why Pocket clones drift to a generic voice on some languages (#239)

Status: done (2026-11-19). Scripts: `scripts/clone-diagnosis/`; numbers: `docs/research/clone-drift-239/`.

## The answer in plain words

**The Spanish and Portuguese models were trained on too few voices, so they learned to make
"a Spanish (or Portuguese) voice" more than "this person's voice".** Spanish was fine-tuned on 77
audiobook narrators and, unlike every other Kyutai language, never got a final pass on varied
real-world speakers. Portuguese saw only 30 narrators. Japanese, English and French each learned
from thousands of voices (or got that final pass). The voice arrives at every model equally well:
our app, the shared voice data, the speaker projection and the first layers all keep the voices apart
just as well on Spanish as on Japanese. It's what the Spanish and Portuguese models do with the
voice while they speak that pulls it toward their average narrator. German sits in between, as Max
hears it; it had more voices than Spanish but probably a longer, harder fine-tune on them (a hint,
not proven).

The decisive test: every model read the **same Spanish sentences** with the **same 88 voices**
(including 44 clean, 48 kHz recordings of Latin American Spanish speakers). English, French and Italian
kept the voices best. The Spanish and Portuguese models lost them, and they lose them just as
much on English sentences. So it isn't the language, the text or the recordings: it's the models.

What follows: there is no setting in the app that fixes this (temperature didn't, #231). The real
fix is retraining: give Spanish and Portuguese the varied-speaker pass the other languages got.
That needs Max's go, a licence check on the training data, and GPU time. See "Next steps".

Max's grouping (by ear): **good** = ja, en, fr; **drifting** = es, pt, maybe de. A root cause has to
separate those two groups, not just single out Spanish.

## What is fixed by construction

Every Pocket language shares the Mimi encoder up to a 32-dim latent per frame (#203). A voice reaches a
language model as `latent x W_lang` (W = that language's `[32, 1024]` speaker projection), prefixed
by that model's BOS, then the 6-layer transformer (`flow_lm_main`) attends to those frames while it
generates. So a voice's input is **identical** across languages up to W; everything that differs is
W plus the transformer and flow net that read it.

## Hypotheses, written before measuring

Each with the result that would confirm it and the result that would kill it.

| # | Hypothesis | Confirms | Kills |
|---|---|---|---|
| H1 | **Training data**: es/pt were fine-tuned on few speakers (77 / 30 LibriVox narrators, es with no polish on varied data), so the model learned a narrow voice space | Identity strength across engines ranks with the number of distinct training speakers; an untouched English model holds Spanish clones better than the Spanish model | Identity strength doesn't follow speaker counts, or English holds Spanish clones no better than the Spanish model |
| H2 | **Speaker projection W collapses speaker variation** (lower effective rank, lower gain on the directions voices differ in) | W's spectrum / the spread of the 75 projected voices is smaller or flatter for es/pt (and de) than for ja/en/fr | No group separation in W, or it ranks against the ear grouping |
| H2b | **The transformer ignores the voice frames** even if W keeps them apart: voices differ less after layer-0 LayerNorm and the attention key/value projections | Between-voice contrast in layer-0 K/V space is smaller for es/pt | Same contrast in every language: the narrowing is further in (attention use, flow net), visible only in renders |
| H3 | **Recipe / export difference** (metadata priors like sherpa-Kitten's speed priors, CFG/guidance defaults, frozen vs retrained conditioning) | A per-language metadata or config difference that groups es/pt(/de) apart | Metadata and configs identical apart from text handling |
| H4 | **Our port's inference settings** (guidance, EOS, frames, voice-prompt length) differ per language | A per-language setting that groups es/pt(/de) apart | Identical settings in every bundle.json |
| H5 | **Clip quality** (narrowband / noisy references blur more on es) | Clean 48 kHz Google es clips clone well on es | They blur just as much |

## Findings

### 1. Measured from the roster's existing renders: the drift is real, per engine, and has a ranking

`scripts/clone-diagnosis/pull.py` reads the roster's cached speaker embeddings (#225: the same 77
voices on every engine, 3 sentences, temperature 0.3) and measures per engine how much of the
differences between voices survive the clone. No new renders. ECAPA:

| engine | keep (slope) | r2 | alike (different voices, same gender) | to_mean | own |
|---|---:|---:|---:|---:|---:|
| ja | 0.455 | 0.28 | 0.37 | 0.57 | 0.50 |
| fr | 0.454 | 0.26 | 0.30 | 0.51 | 0.48 |
| en | 0.439 | 0.23 | 0.27 | 0.50 | 0.46 |
| it | 0.419 | 0.25 | 0.42 | 0.60 | 0.45 |
| de | 0.370 | 0.18 | 0.36 | 0.55 | 0.40 |
| nl | 0.337 | 0.17 | 0.47 | 0.63 | 0.38 |
| es | 0.323 | 0.16 | 0.46 | 0.62 | 0.39 |
| hi | 0.321 | 0.16 | 0.46 | 0.63 | 0.36 |
| pt | 0.230 | 0.09 | 0.54 | 0.68 | 0.32 |

- **keep**: regress each voice's (centred) clone on its (centred) clip; 1 = every difference between
  voices survives, 0 = everyone gets the engine's average voice. **alike**: how much the clones of
  two *different* voices sound like each other (their clips: 0.09). **to_mean**: how close a clone is
  to the engine's average clone. WavLM gives the same order (keep: en .86, fr/ja .80, de .76, it .75,
  nl .70, es .67, hi .66, pt .56).
- This is the "pull to the mean" measured directly: on pt a clone keeps half the voice-to-voice
  differences ja/fr/en keep, and two different people's clones sound almost twice as alike as on en.
- **German sits on the drifting side** (keep 0.37, r2 0.18, below it/fr/ja/en), so Max's ear is
  right about de. The roster's native-only margin missed it because it compares one voice against
  its nearest impostor on its own engine; across all voices de is clearly weaker than fr.

### 2. The ranking follows the number of distinct voices each model was fine-tuned on (H1)

Data-curator's answer (`~/coding/data-curator/research/pocket-language-training-data-2026-11.md`):

| engine | fine-tune voices | polish on varied speech | keep |
|---|---|---|---:|
| ja | YouTube scale (thousands) + 2,998 synthetic voices | (Mimi decoder also tuned) | 0.455 |
| fr | 142 LibriVox | Emilia-FR, YODAS v3 | 0.454 |
| en | thousands (the base) | | 0.439 |
| it | 61 LibriVox | podcasts, YODAS v3 | 0.419 |
| de | 168 LibriVox | Emilia, YODAS v3 | 0.370 |
| nl | 35 LibriVox | YODAS v3 | 0.337 |
| es | 77 LibriVox | **none** | 0.323 |
| pt | **30** LibriVox | "podcasts", size unknown, maybe not in the 6L | 0.230 |

Ranked by speaker variety (en, ja tied top; fr, de tied; then it, nl, es, pt) the rank correlation
with keep is about 0.9. The two languages with the fewest, least varied voices and the weakest
polish are the two worst. Not explained by speaker counts alone: **de** had more voices and the
same polish as fr yet keeps less (see 4 for a hint), and **hi** (trained from scratch on crowd
recognition corpora, outside both groups) keeps as little as es.

Italian is a useful control on the text side: it is phonetically close to Spanish and its own text
keeps 0.42 against Spanish's 0.32, so Romance speech or ECAPA on Spanish isn't the cause. The
controlled test in 5 removes text language entirely.

### 3. The voice reaches every model equally well: W and layer 0 don't collapse it (H2, H2b killed)

`scripts/clone-diagnosis/weights.py`, on the 75 APK latents through each download's weights:

- **W** (speaker projection): effective rank 28.6–30.0 of 32 in every language; no group pattern.
  Its scale differs (en 1.8, others 3–4.4), which the next LayerNorm removes.
- **Between-voice / within-clip variance** (Fisher ratio) of the projected frames: 0.072–0.078 in
  every language, the same as the shared latent's 0.078. W keeps the voices apart equally everywhere.
- **After layer-0 LayerNorm and attention keys/values**: es/pt/de are *not* lower. Keys' Fisher
  ratio is slightly *higher* for de, es, pt (0.082) than en (0.057); values' contrast is lowest on
  fr (a good language). Nothing separates the groups.
- **int8 quantization** (H6, added while measuring): the dynamic int8 step at layer 0 is smaller
  next to the between-voice spread on es (3.1 steps per dim) than on any other language, so
  quantization noise doesn't drown es voices more than others.

So the speaker information arrives intact. Whatever narrows it happens in what the transformer
learned to do with it, deeper in the network and during generation: learned behaviour, which is
what training data shapes.

### 4. Recipe, export and inference settings (H3, H4 killed)

- ONNX `metadata_props`: nothing but `onnx.infer: onnxruntime.quant` in every main model; the flow
  models have none. No hidden priors.
- `bundle.json`: identical inference settings (EOS threshold, frames, conditioning, BOS) in all
  nine; only text handling differs (`remove_semicolons` de/fr/ja, `replace_characters`,
  Japanese punctuation flags), which doesn't group es/pt/de.
- `scripts/clone-diagnosis/drift.py`: each language's 6-layer transformer is unrelated to English's
  (weight cosine ≈ 0.05, fp32 checkpoints and int8 downloads alike), so every student was distilled
  fresh and weight distances can't measure "how far the fine-tune went". The small parts carried
  over from English (flow net, EOS head, input projection, W) stay close (cosine 0.8–0.99).
- One weight-level hint about intensity: the freshly initialised **text embeddings** have very
  different sizes (mean row norm): en 0.34, ja 0.74, fr 1.1 | nl 2.5, de 2.7, it 3.6, es 3.8,
  pt 3.8. Fresh embeddings grow with training steps and learning rate, so this suggests de/es/pt
  (and nl/it) were trained longer or harder on their narrow data than fr. Kyutai doesn't publish
  steps, so this is a hint, not proof; it would explain why de drifts despite more voices.

### 5. The controlled test: same text, same voices, only the model changes (H1 confirmed, H5 killed)

`scripts/clone-diagnosis/crosstext.sh` (gatekeeper g469, 2026-11-19): 88 voices (44 roster voices,
22 women and 22 men across languages, plus the 44 clean 48 kHz Google Latin American Spanish clips)
read the roster's **three Spanish sentences** on the en, fr, it, de, nl, pt and es models, and the
three English sentences on en, es and pt; temperature 0.3, seed 1, the roster's PocketEngine port.
Every render stopped on EOS. `crosstext_report.py`, ECAPA, all 88 voices:

| model reading | keep | r2 | alike | own |
|---|---:|---:|---:|---:|
| en, Spanish text | **0.486** | 0.30 | 0.36 | 0.51 |
| it, Spanish text | 0.472 | 0.31 | 0.43 | 0.51 |
| fr, Spanish text | 0.468 | 0.28 | 0.36 | 0.50 |
| de, Spanish text | 0.385 | 0.20 | 0.41 | 0.42 |
| nl, Spanish text | 0.359 | 0.19 | 0.49 | 0.41 |
| es, Spanish text | 0.357 | 0.19 | 0.49 | 0.45 |
| pt, Spanish text | **0.222** | 0.08 | 0.58 | 0.28 |
| en, English text | 0.428 | 0.23 | 0.33 | 0.45 |
| es, English text | 0.334 | 0.16 | 0.46 | 0.40 |
| pt, English text | 0.214 | 0.07 | 0.51 | 0.27 |

- On identical Spanish text the models fall in the same order as on their own languages (section 1):
  en/it/fr keep the voices; de, nl and es keep about three quarters of what en keeps, pt under half.
- On identical English text es and pt still lose the voice where en keeps it. The text language
  doesn't decide it; the model does.
- WavLM agrees (keep on Spanish text: en .88, fr .84, it .82, de .80, nl .77, es .73, pt .63).
- **Clean native Spanish clips** (Google's crowdsourced set, 48 kHz): es keeps 0.38 against en 0.49 and
  it 0.52, and makes them sound alike (0.57 against en 0.45). Clip quality isn't the cause.
- The English, French and Italian models read Spanish with an accent; nobody listened and no ASR
  checked them. That doesn't matter for the diagnosis, but it means "let another model read
  Spanish" is not a product answer as it stands.

### 6. Where in the model the voice is lost (prefill)

The same run reads each model's attention values over the voice frames after the voice prefill,
for all six layers (`prefill` in `report.json`). Spanish holds the 88 voices as far apart as French
does at every layer (layer 5 contrast: es 0.69, fr 0.69, de 0.70, it 0.74, en 0.76; mean cosine of
the voices 0.68 on both es and fr). So the voices are still distinct after the model has read them.
The narrowing happens while it generates: how strongly each new audio frame draws on the voice
frames versus what the model learned "speech in this language sounds like". Measuring that
directly needs the attention weights during generation (a graph change); not done, and not needed
for the diagnosis.

## Verdict per hypothesis

| # | Verdict | Evidence |
|---|---|---|
| H1 training data | **Confirmed as the cause** | Order across 8 models follows voice variety (rank correlation ~0.9); the same-text test reproduces the order on identical Spanish and English text |
| H2 projection W | Killed | Effective rank ~29/32 everywhere, equal speaker separation |
| H2b layer 0 / attention input | Killed | Equal or better separation on es/pt; prefill keeps voices apart through layer 5 |
| H3 recipe/export | Killed at the export level | No metadata, identical configs; the recipe difference that matters IS the data and polish (H1) |
| H4 our port's settings | Killed | Identical bundle.json inference settings; the same port for every model in the test |
| H5 clip quality | Killed | Clean Google Spanish clips drift on es as much as roster clips |
| H6 int8 quantization | Killed | The int8 step is smallest relative to the voice spread on es |

## Next steps (for Max to choose)

1. **Retrain Spanish and Portuguese with many voices (the real fix).** Continue Kyutai's es and pt
   models on varied, many-speaker speech: the polish pass fr/de/nl/it got. Kyutai's training code is
   public (`kyutai-labs/pocket-tts`, `training/`). Candidate data (data-curator): Google Latin
   American Spanish (174 speaker sets, CC BY-SA 4.0; what ShareAlike means for weights trained on it
   is a licence question for data-curator and Max) and YODAS v3 Spanish (`unclear` for training).
   Portuguese needs its own candidates (ask data-curator). Unknowns that decide the cost: whether
   the 6-layer student can be polished directly or the 24-layer teacher is needed (Kyutai publishes
   `french_24l`; whether es/pt teachers are available is unknown), and GPU time (the heavy-work box's GPU
   needs Max's OK per session, or rented). Risks: a polish can cost pronunciation (Kyutai tuned es
   for word accuracy; its WER is the best of the six), so word errors must be checked alongside
   identity, and Max judges the result by ear. Reversible: a new download version; the old one stays.
2. **Ask Kyutai** whether a polished Spanish/Portuguese is planned, and for the per-language training
   steps (would confirm the German hint). Outreach, so the wording needs Max's sign-off.
3. **A cheap app-side experiment, not a fix:** push each voice a little further from the average
   voice before the model sees it (move the voice's latent mean away from the mean of all voices,
   keeping its frame-to-frame motion) and listen whether es/pt clones sound more like the person
   without artefacts. The voices arrive intact (section 3), so exaggerating them could partly offset
   the pull. One small render run plus Max's ears; it could also distort voices, so it's an
   experiment only.
4. **Until then:** on es and pt, voices close to the models' own narrator style hold up best; the
   roster (#225) already shows per voice which ones Max finds acceptable. Cross-language voices
   (#225's accented use) are weakest on pt and es.
5. **Measurement:** the roster's native-only margin missed German's drift. `pull.py`'s "keep" and
   "alike" per engine match Max's ear here; showing them on the roster page would be a small
   follow-up for the roster scripts.

## Not verified

- That retraining would fix it: the evidence is the correlation across models plus the controlled
  test, not a retrained model.
- Why German drifts despite more voices: only the text-embedding size hint; Kyutai's step counts
  are unpublished.
- Hindi (trained from scratch, many crowd voices) keeps as little as Spanish; not explained here,
  and Hindi is outside Max's two groups.
- Nobody listened to the crosstext renders; the measures are speaker-embedding similarities (ECAPA,
  WavLM), which only hint where to listen. Max's ear set the groups, and the measures agree with it.
- Intelligibility of the en/fr/it models reading Spanish was not measured.

## Rerun

```bash
# hub, matrix math only (any venv with numpy + onnx)
P=~/coding/scratch/onnx-inspect/bin/python
$P scripts/clone-diagnosis/weights.py BUNDLES app/src/main/assets/pocket-voices/latents.bin \
   app/src/main/java/app/marmalade/tts/engine/pocket/PocketVoiceLatentsData.kt --out weights.json
$P scripts/clone-diagnosis/drift.py --fp32 es=.../spanish/model.safetensors ... \
   --ref en04=.../english_2026-04/model.safetensors --int8 BUNDLES --out drift.json
$P scripts/clone-diagnosis/pull.py <roster lab>/results.json <copy of the roster cache's scores/> --out pull.json
# the controlled test: clear it with the heavy-work box's gatekeeper first (~2,640 renders, about an hour)
$P scripts/clone-diagnosis/make_voices.py <roster results.json> app/.../PocketVoiceLatentsData.kt \
   ~/coding/data-curator/research/voice-search-candidates-2026-11.tsv google.sha > voices.json
scripts/clone-diagnosis/crosstext.sh voices.json OUT     # then delete build-host:~/build/tts/c239-work
(cd scripts/clone-diagnosis && $P crosstext_report.py voices.json OUT --out report.json)
$P -m unittest discover scripts/clone-diagnosis    # the measures on known cases
```

BUNDLES holds the v35 downloads unpacked (`pocket-tts-<lang>/`: `speaker_proj.npy`,
`bos_before_voice.npy`, `flow_lm_main_int8_dyncache.onnx`, `text_conditioner.onnx`). The fp32
checkpoints are Kyutai's `pocket-tts-without-voice-cloning` `languages/<lang>/model.safetensors`
(bf16; `drift.py` reads them without torch). The run's numbers are in `docs/research/clone-drift-239/`.

## Follow-up: pushing voices away from the average (#242)

Next step 3, tried 2026-11-20 (Max said yes; retraining waits until after the release).
`scripts/clone-diagnosis/push.py` moves each voice's mean latent further from the average of the
75 shipped voices, `x'_t = x_t + (alpha - 1)(mu_v - mu)`, and leaves the frame-to-frame motion alone.
W is linear, so this is the same push as one on each language's projected embeddings, and one
adjusted latent serves every engine. If it ships, it ships as precomputed latents made in-house.

15 voices from the native voices lab read their same-words text at temperature 0.3, seed 1:
- es: yesid, chujus, andrea, rita, plus the Google voices arf_01523, pef_02121 and clm_02121;
- pt: cadu, edresson, faber, jeff, tugao (the library has no Portuguese women);
- de: kerstin, thorsten, mucky.

Each was rendered at alpha 1 (today), 1.25, 1.5 and 2 (gatekeeper g503). The lab is
`docs/design/push-from-mean-242-lab.html` (gitignored), with every card level-matched.

Hints only; Max's ears decide. Mean ECAPA similarity to the original recording, today → ×1.25 →
×1.5 → ×2:

| language | today | ×1.25 | ×1.5 | ×2 |
|---|---:|---:|---:|---:|
| es | .61 | .62 | .59 | .58 |
| pt | .45 | .46 | .47 | .45 |
| de | .56 | .59 | .59 | .55 |

- **Per voice**, the push helps some voices and hurts others: kerstin .59 → .68 at ×1.5, chujus
  .63 → .69 at ×1.25, but rita .63 → .51 and andrea .69 → .64.
- **Words:** Whisper's word errors don't rise at any alpha. tugao and arf_01523 have errors in
  every version, today's included. No alpha garbles words by this measure.
- **Every render** ended on EOS.
