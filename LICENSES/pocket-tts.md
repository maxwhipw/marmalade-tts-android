# Pocket TTS model — third-party license notice

The Pocket TTS models are **not bundled in the APK**. Each is downloaded
on demand from `marmalade-tts-android-engines` release `v35` (2.0.0) into
`${filesDir}/engines/` when the user opts in via the onboarding wizard or
Settings → Engines: English (`pocket-tts-en-v2026_11b.tar.gz`, into
`pocket-tts-en-v2026_04/`); the language engines German, French, Spanish,
Portuguese, Italian and Dutch, one bundle each
(`pocket-tts-<code>-v2026_11b.tar.gz`, German `pocket-tts-de-v2026_11c.tar.gz`,
into `pocket-tts-<code>/`; see "Language bundles" and "German, fine-tuned"
below); and the community Hindi and Japanese models (section 4; Japanese
`pocket-tts-ja-v2026_11c.tar.gz`, see "Japanese, fine-tuned"). A v35
download carries the model only: no voice recordings, no voice embeddings
and no voice encoder (section 2). Up to 1.3.x the app downloaded English
alone, from release `v29` (`pocket-tts-en-v2026_09-mixed.tar.gz`, the same
files as release `v27`'s `pocket-tts-en-v2026_09-mixed.tar.bz2`; v21
before it).

Three upstream projects contribute to the downloaded bundle. **None of
them are GPL.**

## 1. Acoustic model — kyutai/pocket-tts

The model has two licences: Kyutai's **code** is MIT, and the trained
**weights** are CC-BY-4.0. The bundle's ONNX graphs are the weights,
converted, so CC-BY-4.0 is the licence that governs them.

### Weights (CC-BY-4.0)

- **Files (v35):** `flow_lm_main_int8_dyncache.onnx`, `flow_lm_flow.onnx`,
  `mimi_decoder_dyncache.onnx`, `text_conditioner.onnx`,
  `bos_before_voice.npy`, `speaker_proj.npy` (the speaker projection, the
  last layer of the Mimi encoder). Releases up to v34 carried the whole
  `mimi_encoder.onnx` instead of `speaker_proj.npy`.
- **Model version:** `english_2026-09` (v21 carried `english_2026-04`).
- **Upstream:** https://huggingface.co/kyutai/pocket-tts (model card
  licence: `cc-by-4.0`, checked 2026-10-09). The 2026-09 weights were
  taken from Kyutai's ungated copy,
  https://huggingface.co/kyutai/pocket-tts-without-voice-cloning (same
  licence; it zeroes only the Mimi encoder). The Mimi encoder comes from
  the 2026-04 export at https://huggingface.co/KevinAHM/pocket-tts-onnx
  (`cc-by-4.0`, ungated; byte-identical to v21's `mimi_encoder.onnx`): the
  codec is the same in both versions, every Mimi tensor outside the
  encoder is bit-identical, so only the speaker projection was replaced.
- **Kyutai's prohibited-use statement:** both Kyutai repositories ask
  that the model not be used for voice impersonation or cloning without
  explicit and lawful consent, for deception, or for unlawful or harmful
  content. The licence itself is CC-BY-4.0; the app contains no cloning
  code (see "Voice cloning" below).
- **License:** **CC-BY-4.0** — full text in
  [`full-texts/CC-BY-4.0.txt`](full-texts/CC-BY-4.0.txt).
- **Attribution:** "Pocket TTS" by Kyutai,
  https://huggingface.co/kyutai/pocket-tts, licensed CC-BY-4.0.
- **Changes made:** converted from the released checkpoint to five ONNX
  graphs (via the KevinAHM/pocket-tts-onnx export, below); the main
  transformer (`flow_lm_main`) is quantized to 8-bit integers, the other
  graphs stay 32-bit float; the 2026-09 speaker projection is placed in
  the 2026-04 Mimi encoder graph; the main transformer's and the
  decoder's cache length is made a variable dimension (`*_dyncache`), with
  the weights unchanged. From v35 only the encoder's speaker projection
  ships, as a plain array (`speaker_proj.npy`); the rest of the encoder
  is left out.

### Language bundles (French, Spanish, Portuguese, Italian, Dutch)

- **Files per bundle:** the same names as the English bundle. From the
  language's own checkpoint: `flow_lm_main_int8_dyncache.onnx`,
  `flow_lm_flow.onnx`, `text_conditioner.onnx`, `bos_before_voice.npy`,
  `tokenizer.model`. From the English bundle: `mimi_decoder_dyncache.onnx`
  (byte-identical: every Mimi tensor outside the zeroed encoder is
  bit-identical across Kyutai's language checkpoints and
  `english_2026-09`). From the language's checkpoint as well, since v35:
  `speaker_proj.npy`, its speaker projection (up to v34 the bundle carried
  English's `mimi_encoder.onnx` with the language's speaker projection in
  place of English's).
- **Model versions:** Kyutai's 6-layer `german`, `french`, `spanish`,
  `portuguese`, `italian` and `dutch` checkpoints (retrained 2026-10-01,
  kyutai-labs/pocket-tts PR #344), taken from
  https://huggingface.co/kyutai/pocket-tts-without-voice-cloning
  `languages/<language>/` at revision
  `1e08e6a23401048648a9fdcfde2f89348215c2a7` (model card licence:
  `cc-by-4.0`, checked 2026-10-24). Nothing gated was accepted.
- **License:** **CC-BY-4.0**, as above.
- **Attribution:** "Pocket TTS" by Kyutai,
  https://huggingface.co/kyutai/pocket-tts, licensed CC-BY-4.0.
- **Changes made:** as for the English bundle (converted to ONNX with
  the same exporter, the main transformer quantized to 8-bit, cache
  length made a variable dimension); the English bundle's Mimi graphs
  stand in for the language's identical codec (the decoder graph also
  carries English Pocket's latent statistics, `emb_mean`/`emb_std`, in
  place of the language's own). `bundle.json` adds the
  language config's character rewrites and semicolon rule
  (`replace_characters`, `remove_semicolons`, from Kyutai's MIT
  `pocket_tts/config/<language>.yaml`).
- **Voices:** none in the download since v35: the APK carries them
  (section 2 applies to every bundle).

### German, fine-tuned (2.0.0, engines release v35, `pocket-tts-de-v2026_11c.tar.gz`)

- **Model:** Kyutai's 6-layer `german` checkpoint (as above, sha256
  `9fe42605…`), fine-tuned by Marmalade (data-curator #192, run 2,
  step 1,000, the EMA weights) with Kyutai's training code (MIT). The
  flow head and the Mimi codec were frozen; the main transformer, text
  embeddings, BOS, end-of-speech head and speaker projection changed.
- **Training data:** Thorsten-Voice by Thorsten Müller
  (https://huggingface.co/datasets/Thorsten-Voice/TV-44kHz-Full, neutral
  sets, **CC0-1.0**), about 30 % of the rows; CML-TTS German (Oliveira et
  al., 2023, https://github.com/freds0/CML-TTS-Dataset, **CC-BY-4.0**;
  LibriVox readings underneath), about 70 %, as multi-speaker replay. The
  voice prompts during training were encoded with Silencio-2's Mimi
  encoder (BlueRoseLabs/Silencio-2, CC-BY-4.0), which equals the encoder
  the APK's voice latents come from; no encoder ships.
- **License:** **CC-BY-4.0** (the fine-tune is an adaptation of Kyutai's
  CC-BY-4.0 weights).
- **Attribution:** "Pocket TTS" by Kyutai,
  https://huggingface.co/kyutai/pocket-tts, licensed CC-BY-4.0;
  fine-tuned by Marmalade on Thorsten-Voice recordings by Thorsten
  Müller (CC0) and CML-TTS (Oliveira et al., 2023, CC BY 4.0).
- **Changes made:** as for the other language bundles, except that the
  decoder is this export's own (`mimi_decoder_dyncache.onnx`): its codec
  weights are the English bundle's, and it carries the German model's own
  latent statistics, which the other language bundles take from English.

### Small English models (Small Pocket, #219: the F-Droid build's developer mode only)

- **Model:** Kyutai's `english_7m_2026-10` (pocket-tts 4.x), from
  `languages/english_7m_2026-10/model.safetensors` at revision `a7056f50` of
  https://huggingface.co/kyutai/pocket-tts-without-voice-cloning. The
  `english_18m_2026-10` and `english_2m_2026-10` models of the same revision
  build the same way (`scripts/voice-library/build_small_bundles.py`); the
  app's catalog names the 7M download (`SmallPocket.SIZE`).
- **License:** **CC-BY-4.0**.
- **Attribution:** "Pocket TTS" by Kyutai,
  https://huggingface.co/kyutai/pocket-tts, licensed CC-BY-4.0 (as the
  download's own `NOTICE.md` states).
- **Changes made:** converted to ONNX (the 18M model's main transformer
  quantized to 8-bit integers, the 7M and 2M kept at fp32). The download
  carries this model's speaker projection and no voice recordings, voice
  embeddings or voice encoder; it speaks the APK's shared voices.

### Code (MIT)

- **Upstream:** https://github.com/kyutai-labs/pocket-tts
- **License:** **MIT License** (not Apache-2.0). It covers the
  inference design the ONNX graphs were traced from and the app's
  Kotlin Pocket pipeline follows; `bundle.json` (the graphs' state
  manifest) comes from the export tooling.
- **Notice:** Copyright (c) Kyutai. Released under the MIT License.

> The **voice prompts** carry their own per-voice data licenses, below;
> they govern the `voices/*.wav` files.

## 2. Predefined voices — per-voice data licenses

**#175 (engines release v33, built but never published; v35 replaced
it)** gave every Pocket bundle the **shared voice set**: data-curator's
consented voice library, each voice under its own licence, listed with its
source and licence in [`pocket-voices.md`](pocket-voices.md) (generated by
`scripts/voice-library/sync_library.py`). A rebuilt bundle shipped each
voice's embedding (`voice_cache/<key>.emb`, computed from the recording by
that bundle's encoder, so it carries the recording's licence and the
weights'), and a WAV only for its default voice. The rebuilt bundles drop
the three VCTK files. Alba stays in English and Kyutai's six languages
(its consent question is with Max). The table below describes the v27
bundle and the #68 language bundles built from it.

**Since #203 (engines release v35, 2.0.0)** the voices leave the bundles:
the APK carries each voice once, as a shared latent
(`assets/pocket-voices/latents.bin`, made by
`scripts/voice-library/build_latents.py`: the recording through Pocket's Mimi
encoder up to its last layer), and each v35 bundle carries only its model's
speaker projection (`speaker_proj.npy`, that last layer, part of the model
weights), which turns a latent into the language's voice embedding. A latent
decodes back to a recognisable copy of the recording, so it carries the
recording's licence. A v35 bundle has no `voices/`, no `voice_cache/` and no
encoder, and each holds a short `NOTICE.md` that says so and points to
[`pocket-voices.md`](pocket-voices.md).

**Since #259 (2.0.0)** each voice is offered only by the Pocket engine of
the language its recording is in (Alba by English Pocket alone); a voice
whose language has no Pocket engine is offered by none, though its latent
still ships in the APK under its licence.

Pocket addresses voices by a reference WAV in `voices/<name>.wav`. Each
predefined voice's audio comes from a different source dataset, and the
**license is determined by that source** (authoritative mapping for the
upstream voices: Kyutai's own `pocket_tts/utils/utils.py`; folder→license
per https://huggingface.co/kyutai/tts-voices).

We ship **only commercial-safe voices**: 10 in v27. The upstream `cosette`
(Expresso) and `jean` (EARS) voices are **CC-BY-NC-4.0 (non-commercial
only)** and are **deliberately excluded** so the store build distributes
no non-commercial voice data. `marius` (`voice-donations/Selfie.wav`, CC0)
was in v21 but not offered by the app since 2026-10-09, and v27 drops it.
The three VCTK voices (`azelma`, `eponine`, `fantine`) are still in the v27
bundle but no longer offered since #160 (2026-11-09): their speakers weren't
asked about becoming app voices. Their files stay unread, so their
attribution below still applies.

| Voice | Source | Dataset | License |
|---|---|---|---|
| `alba` | `alba-mackenna/casual.wav` | Alba MacKenna | **CC-BY-4.0** |
| `azelma` (not offered) | `vctk/p303_023_enhanced.wav` | VCTK | **CC-BY-4.0** |
| `eponine` (not offered) | `vctk/p262_023_enhanced.wav` | VCTK | **CC-BY-4.0** |
| `fantine` (not offered) | `vctk/p244_023_enhanced.wav` | VCTK | **CC-BY-4.0** |
| `javert` (not shipped in 2.0.0, #276) | `voice-donations/Butter.wav` | Unmute Voice Donation | **CC0** |
| `mary` (not shipped since #269) | `voice-donations/3973.wav` | Unmute Voice Donation | **CC0** |
| `rita` | `voice-donations/spanish-limaperu.wav` | Unmute Voice Donation | **CC0** |
| `stephen` (not shipped since #269) | `voice-donations/thepolishdane.wav` | Unmute Voice Donation | **CC0** |
| `ramone` | `voice-donations/floyd2026.wav` | Unmute Voice Donation | **CC0** |
| `jenny` | 17 s cut from jenny-tts-dataset recordings | Jenny (Dioco) | **Custom attribution** (below) |

The first five are Kyutai's predefined voices (`utils.py`). The other five
were added in v27 (issue #38):

- **`mary`, `rita`, `stephen`, `ramone`** are donors' clips from
  `kyutai/tts-voices` `voice-donations/` (README: CC0), shipped unchanged
  (byte-identical to the published files, checked against Hugging Face on
  2026-10-09; donors may ask Kyutai to remove a clip, so re-check before
  re-releasing a bundle). Donors accepted Kyutai's Unmute Voice Donation
  Terms of Use v1, §5: "anyone, individuals or organizations, may
  download, copy, modify, transform, and use your Voice Contribution for
  any purpose (commercial or non-commercial) without restriction,
  subject to our Acceptable Use Policy" (Kyutai doesn't link that policy
  anywhere we could find). `rita`'s clip is Spanish speech. `mary` and
  `stephen` left the app in #269 (Max, 2026-11-27): the APK carries no
  latent of theirs; only the v27–v34 bundles hold their clips.
- **`jenny`** is a 17 s reference made from three clips of the
  **jenny-tts-dataset**, recorded and released by Jenny (dioco-group) for
  TTS training (https://github.com/dioco-group/jenny-tts-dataset; taken
  from the `reach-vb/jenny_tts_dataset` mirror on Hugging Face):
  silence trimmed, joined with short gaps, resampled to 24 kHz mono and
  normalized. Licence, verbatim from the dataset README:

  > Attribution is required in software/websites/projects/interfaces
  > (including voice interfaces) that generate audio in response to user
  > action using this dataset. Atribution means: the voice must be
  > referred to as "Jenny", and where at all practical, "Jenny (Dioco)".
  > Attribution is not required when distributing the generated clips
  > (although welcome). Commercial use is permitted. Don't do unfair
  > things like claim the dataset is your own. No further restrictions
  > apply.

  The app names the voice "Jenny (Dioco)" (the VITS pack's voice from the
  same dataset is "Jenny (Dioco, VITS)"), with the credit line "Dioco"
  under it in the voice pickers.

From v27 to v34 the bundle also ships `voice_cache/<voice>.emb` for each
voice: the voice's reference WAV run through the bundle's own Mimi encoder
(`scripts/pocket-bundle/make_voice_cache.py`), so the phone doesn't have
to. Each file derives from its voice's recording and from the weights, and
carries both licences: the voice's (table above) and the weights'
CC-BY-4.0 (section 1). From v35 the APK's shared latents replace them (see
above).

### Attribution

The CC-BY-4.0 voices and `jenny` require attribution. The reference recordings are
derived from:

- **`alba`** — "Alba MacKenna", released by Kyutai under CC-BY-4.0
  (`kyutai/tts-voices`, `alba-mackenna/`).
- **`azelma`, `eponine`, `fantine`** (in the bundle, not offered since
  #160) — the **CSTR VCTK Corpus** (speakers p303, p262, p244), Centre for
  Speech Technology Research, University of Edinburgh, CC-BY-4.0.
  https://doi.org/10.7488/ds/2645
- **`javert`, `mary`, `rita`, `stephen`, `ramone`** (`marius` in v21
  only; `mary` and `stephen` in the v27–v34 bundles only, not shipped since #269; `javert` not shipped in 2.0.0, #276) — Unmute Voice Donation Project contributors, released CC0
  (no attribution required; acknowledged with thanks).
- **`jenny`** — "Jenny (Dioco)", the jenny-tts-dataset's attribution
  (custom licence, quoted above).

This attribution is also recorded in [`../CREDITS.md`](../CREDITS.md).

## 3. Tokenizer — SentencePiece model file

- **File:** `tokenizer.model`
- **Upstream:** published with the weights at
  https://huggingface.co/kyutai/pocket-tts; trained alongside the model
- **License:** CC-BY-4.0, with the weights (section 1). Marmalade does **not**
  depend on the SentencePiece library — `PocketTokenizer` is a pure-Kotlin
  reimplementation of the SentencePiece Unigram decode. SentencePiece
  (Apache-2.0, https://github.com/google/sentencepiece) is referenced only
  for the `tokenizer.model` file format.

## 4. Community language bundles — Hindi and Japanese (#172)

Two Pocket models trained by others, in the same bundle layout and run by
the same app code, each with consented voices of its own (none of English
Pocket's). Hindi is not offered in 2.0.0 (#264): it waits on more consented
voices and a better model. Downloaded like the others (release `v35`,
`pocket-tts-hi-v2026_11b.tar.gz` and `pocket-tts-ja-v2026_11c.tar.gz`, into
`${filesDir}/engines/pocket-tts-hi/` and `pocket-tts-ja/`; up to v34 from
release `v32`).

### Hindi — saryps-labs/pocket-tts-hindi (CC-BY-4.0)

- **Files:** `flow_lm_main_int8_dyncache.onnx`, `flow_lm_flow.onnx`,
  `text_conditioner.onnx`, `mimi_encoder.onnx`, `bos_before_voice.npy`,
  `tokenizer.model` from the Hindi checkpoint; `mimi_decoder_dyncache.onnx`
  from the English bundle, byte for byte (the model keeps Kyutai's frozen
  Mimi: every codec tensor outside the encoder is bit-identical to
  `english_2026-09`'s).
- **Upstream:** https://huggingface.co/saryps-labs/pocket-tts-hindi at
  revision `6bff9c1e776bb90c68dd05c2467c62d1ecdf1b51` (`MODEL_LICENSE.md`
  and `NOTICE.md` read 2026-11-10). Trained from scratch on AI4Bharat
  IndicVoices and Kathbath (CC-BY-4.0).
- **License:** **CC-BY-4.0**, as Saryps Labs' `MODEL_LICENSE.md` states.
  The Mimi codec weights inside are Kyutai's, CC-BY-4.0 (Saryps'
  `NOTICE.md` says MIT, but the Kyutai revision it names is tagged
  `cc-by-4.0`), so Kyutai is credited too.
- **Attribution** (Saryps Labs' suggested wording): "Pocket TTS Hindi by
  Saryps Labs, based on Kyutai Pocket TTS and trained with AI4Bharat
  IndicVoices and Kathbath data. Licensed under CC BY 4.0." Mimi codec:
  "Pocket TTS" by Kyutai, https://huggingface.co/kyutai/pocket-tts,
  CC-BY-4.0.
- **Changes made:** re-exported to ONNX from the released safetensors with
  the exporter below (Saryps' own ONNX files are not used); the main
  transformer's feed-forward MatMuls quantized to 8-bit, as Saryps ships
  its own int8 graph; the cache length made a variable dimension.

### Japanese — takuma104/pocket-tts-ja-cc (CC-BY-4.0)

- **Files (v35):** all from the Japanese checkpoint:
  `flow_lm_main_int8_dyncache.onnx`, `flow_lm_flow.onnx`,
  `text_conditioner.onnx`, `bos_before_voice.npy`, `tokenizer.model`,
  `speaker_proj.npy` (its Mimi encoder's speaker projection; up to v34 the
  whole `mimi_encoder.onnx`) and its own `mimi_decoder_dyncache.onnx`:
  takuma104 fine-tuned the Mimi decoder, so the English decoder can't stand
  in.
- **Upstream:** https://huggingface.co/takuma104/pocket-tts-ja-cc at
  revision `6bfc869a67f0a58fef45349d7f24c741c7ebb58c` (the `japanese`
  6-layer model; README read 2026-11-10). Not the CC-BY-NC sibling
  `takuma104/pocket-tts-ja`.
- **License:** **CC-BY-4.0**. README: "Weights: CC BY 4.0. They derive from
  kyutai/pocket-tts (CC BY 4.0) by Kyutai. When you use them, credit this
  model and the original."
- **Attribution:** "Pocket TTS Japanese" by takuma104,
  https://huggingface.co/takuma104/pocket-tts-ja-cc, CC-BY-4.0, based on
  "Pocket TTS" by Kyutai, https://huggingface.co/kyutai/pocket-tts,
  CC-BY-4.0.
- **Changes made:** converted to ONNX with the exporter below; the main
  transformer quantized to 8-bit; the cache length made a variable
  dimension. `bundle.json` carries the model config's character rewrites
  and text flags (`replace_characters`, `remove_semicolons`,
  `append_terminal_punctuation`, `capitalize_first_letter`, from
  `japanese.yaml`).

### Japanese, fine-tuned (2.0.0, engines release v35, `pocket-tts-ja-v2026_11c.tar.gz`)

- **Model:** takuma104's `japanese` model (as above, revision `6bfc869a`,
  weights sha256 `308ed24b…`), fine-tuned by Marmalade (data-curator #154,
  step 1,250, the EMA weights) with Kyutai's training code (MIT) and
  takuma104's Japanese loader (MIT). The flow head and the Mimi codec were
  frozen; the main transformer, text embeddings, BOS and speaker
  projection changed.
- **Training data:** the readings behind the Japanese voices below:
  黄琴まひろ・黄琴海月・黄琴影 ITA/MANAコーパス読み上げ音声 (れぷりかどーる,
  CV.黄鏡博人, **CC-BY-4.0**); 松風's ITA and MANA corpus readings
  (**CC-BY**; his 声優統計 readings, CC-BY-SA-4.0, are not used); FM44
  CORPUS by f-matano44 (https://gitlab.com/f-matano44/fm44-corpus,
  **CC-BY-4.0**); 波音リツ's ITA corpus reading by
  カノン (Canon's terms; her 声優統計 readings are not used). As filler:
  ルナイトネイル's ITA corpus reading, credited 声：ルナイトネイル(ITAコーパス)
  (terms: https://runaitoneiru.fanbox.cc/posts/3786422, read 2026-11-05;
  they allow AI training, with credit), and the base model's own synthetic voices
  reading public-domain Aozora Bunko (青空文庫) texts. No share-alike data.
- **License:** **CC-BY-4.0** (the fine-tune is an adaptation of
  takuma104's CC-BY-4.0 weights, themselves from Kyutai's).
- **Attribution:** "Pocket TTS Japanese" by takuma104,
  https://huggingface.co/takuma104/pocket-tts-ja-cc, CC-BY-4.0, based on
  "Pocket TTS" by Kyutai, https://huggingface.co/kyutai/pocket-tts,
  CC-BY-4.0; fine-tuned by Marmalade on the readings above.
- **Changes made:** as for the Japanese bundle above (same recipe,
  `scripts/pocket-ja-finetune/`); `flow_lm_flow.onnx`, the decoder and the
  tokenizer are byte for byte the v2026_11b download's.

### Their voices

Each voice is a consented reference recording. Up to v34 the bundle carried
it in `voices/<key>.wav` with its embedding in `voice_cache/<key>.emb`
(through the bundle's own encoder), each under the voice's licence and the
weights' CC-BY-4.0. Since #203 the APK carries the Japanese voices as shared
latents (under each voice's licence), except Ritsu and FM44 (consent still
under review, #274) and Matsukaze (held after the final listening pass,
#385), which are not shipped, nor are the two Hindi voices.

| Voice | Source | Licence |
|---|---|---|
| Hindi `rasa_female`, `rasa_male` | The AI4Bharat **Rasa** corpus's Hindi female and male voice artists (https://huggingface.co/datasets/ai4bharat/Rasa), through **Indic Tiny TTS: Hindi** by Sulabh Katiyar (https://huggingface.co/sulabhkatiyar/indic-tiny-tts-hindi): the references are its published samples of those two voices (`samples/female_1`+`female_2`, 12.9 s; `samples/male_1`, 8.4 s), because Rasa itself needs a login | **CC-BY-4.0** (Rasa; Indic Tiny TTS's weights) |
| Japanese `mahiro`, `ei` | 黄琴まひろ・黄琴影 MANAコーパス読み上げ音声, CV.黄鏡博人, れぷりかどーる (https://replicadoll.studio.site/terms-of-service/corpus). Each reference joins the MANA corpus's SETSUZOKU readings (mahiro SETSUZOKU_001–006, ei SETSUZOKU_001–005), trimmed and level-adjusted. The MANA corpus text is public domain (shirowanisan/coeiroink-corpus-manager); no character art is used | **CC-BY-4.0** |
| Japanese `kurage` | 黄琴海月 ITAコーパス読み上げ音声, CV.黄鏡博人, れぷりかどーる (https://replicadoll.studio.site/terms-of-service/corpus). The reference joins two ITA corpus recitation readings (RECITATION324_080 and _081, 11.1 s; Max's pick, 2026-11-23, #269), trimmed, not level-adjusted. The ITA corpus text is public domain (mmorise/ita-corpus); no character art is used | **CC-BY-4.0** |
| Japanese `fm44` (not in 2.0.0, #274) | FM44 CORPUS by f-matano44 (https://gitlab.com/f-matano44/fm44-corpus) | **CC-BY-4.0** |
| Japanese `ritsu` | 波音リツ's talk corpus (ITA readings) by カノン (https://www.canon-voice.com/voicebanks/); its 声優統計 readings (CC-BY-SA-4.0) are not used | **Canon's terms**: commercial use and redistribution allowed, no credit required (verbatim in the app's licence screen, `pocket-ritsu.txt`) |
| Japanese `matsukaze` (not in 2.0.0, #385) | 松風 MANAコーパス読み上げ音声, by 松風 (@mochi_jin_voice; https://drive.google.com/drive/folders/1hIPDU2blUdWr_YyweaohsbYVT8Z62Qgy). The reference joins SETSUZOKU_001–005 | **CC-BY** (version not stated; taken as 4.0), credit 「松風」 as he asks |

Each Japanese reference is an 11–14 s cut from the published readings,
levelled to -19 LUFS, except Kurage's (not levelled, since #269). A seventh preset, ハドウ (Hadou), is not shipped: his
terms forbid religious or political use, which isn't free in the FOSS sense,
so he never ships (Max, 2026-11-21).

## ONNX export tooling — KevinAHM/pocket-tts-onnx

- The 5-graph ONNX layout (`flow_lm`, `mimi` encoder/decoder, text
  conditioner) and the `bundle.json` state-manifest format derive from
  the export pipeline at https://github.com/KevinAHM/pocket-tts-onnx
  (Apache-2.0).
- The v27 graphs were exported with KevinAHM's exporter,
  `pocket-tts-onnx-export` (MIT, derived from Kyutai's MIT code; local
  copy at commit `b25d4a7`). Run on the 2026-04 weights, it reproduces
  v21's graphs exactly. Both GitHub repositories returned 404 on
  2026-10-09; no tooling code is in the bundle or the app.

## Runtime

The engine drives the 5 ONNX graphs via Microsoft's `onnxruntime-android`
Maven artifact (MIT) — see the `dependencies` block in `app/build.gradle.kts`.

## Voice cloning

The app contains no voice-cloning code (removed in #177). Pocket speaks
only its built-in voices: the APK's shared latents (#203), or an older
bundle's reference clips and precomputed embeddings (`voice_cache/`). No
user audio or embedding leaves the device.
