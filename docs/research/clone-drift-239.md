# Why Pocket clones drift to a generic voice on some languages (#239)

Status: investigation in progress (2026-11-19). Scripts: `scripts/clone-diagnosis/`.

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
