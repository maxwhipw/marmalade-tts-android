# VITS Marmalade — third-party license notice

Covers **VITS Marmalade** (`vits-marmalade-v1`), Marmalade's own direct
ONNX Runtime path for Piper-class VITS checkpoints, and
the per-language **voice packs** it downloads on opt-in into
`${filesDir}/engines/vits-marmalade-v1/packs/<pack>/`. The default APK
bundles no voice pack.

> **Packs removed in #235.** The espeak-phonemized packs (sections 1 and
> 3–8: Ukrainian Lada, the four Icelandic Talrómur voices, Swedish NST,
> Kazakh ISSAI) and the English Jenny (Dioco) pack (sections 12–13) are no
> longer offered; the app deletes their downloads on the first start, and
> espeak-ng left the APK. Their sections stay as the record of what 1.3.x
> downloaded. Chinese Chaowen (sections 14–17) is the released pack, hidden
> in 2.0.0 (#264) while consented Chinese voices are researched, and the
> grapheme Ukrainian pack (sections 2 and 11) is hidden too (#307: held by
> data-curator, no speaker has cleared the replication bar), so 2.0.0
> offers no voice pack, developer mode included.

## No Piper runtime code

The inference in this engine is **Marmalade's own**. The maintained Piper
runtime (`OHF-Voice/piper1-gpl`) is GPL-3.0; **none of its code is used,
copied, linked or distributed here**. The phoneme→id mapping semantics
(NFD normalisation, codepoint iteration, language-switch-flag stripping,
clause-terminator appending, `^ _ (p _)* $` pad interspersal — and, for
grapheme packs, the case-fold + codepoint recipe of
`phonemize_codepoints`; for the pinyin pack, the per-syllable `^ (unit _)* $`
layout read off the desktop pipeline's output) were
reimplemented in Kotlin from the behaviour of the MIT-era
`rhasspy/piper-phonemize` and verified against the checkpoint's own
`model.onnx.json`, which is the only contract the app relies on.

What the app *does* consume from the Piper ecosystem is **voice
checkpoints and their config files** — data, not code — published under
their own permissive licences and listed below.

## License posture — APK vs pack

| Layer | Contents | License |
|---|---|---|
| Marmalade APK | Kotlin VITS engine (`engine/vits/`), ORT bindings | Apache-2.0 source; the 2.0.x APK, like 1.3.x's, compiles in espeak-ng (for the screen-reader grace period, #266) and is GPL-3.0-or-later as a whole |
| Voice pack (downloaded) | `model.onnx`, `model.onnx.json`, `MODEL_CARD`, `PROVENANCE.md` (and `pinyin-zh.txt` in the Mandarin pack) | Weights MIT (Piper checkpoints; up to 1.3.x also the custom-attribution English "Jenny (Dioco)" build); training data per pack — Apache-2.0, CC BY 4.0, CC0, or a custom attribution licence; the Mandarin pinyin dictionary CC BY-SA 4.0 as a precaution (see below) |

Some of the corpora behind these packs are **CC BY 4.0, which requires
attribution**, and the English "Jenny (Dioco)" pack (removed in #235)
carried a **custom attribution licence that mandates the voice be credited
"Jenny (Dioco)"**.
The required credits are given in full below and repeated
in [`../CREDITS.md`](../CREDITS.md), the repo's home for
attribution-required voice data.

## 1. Voice pack — `uk-lada-x_low` (Ukrainian, "Lada")

- **Files:** `model.onnx`, `model.onnx.json`
- **Upstream:** https://huggingface.co/rhasspy/piper-voices — path
  `uk/uk_UA/lada/x_low/`
- **License:** MIT (repository licence of `rhasspy/piper-voices`; that repo
  ships only the `license: mit` tag, so the holder line below is taken
  verbatim from the sibling `rhasspy/piper` LICENSE.md by the same author)
- **Notice:** Copyright (c) 2022 Michael Hansen.
- **Training:** trained from scratch per the upstream `MODEL_CARD`
  shipped inside the pack — no inherited base checkpoint.

MIT License

Copyright (c) 2022 Michael Hansen

Permission is hereby granted, free of charge, to any person obtaining a copy
of this software and associated documentation files (the "Software"), to deal
in the Software without restriction, including without limitation the rights
to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
copies of the Software, and to permit persons to whom the Software is
furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in all
copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
SOFTWARE.

## 2. Training data — `egorsmkv/ukrainian-tts-datasets` ("lada", "mykyta", "tetiana")

- **Role:** the single-speaker Ukrainian corpora both Ukrainian packs were
  trained on — the ~10.6 h "lada" set for `uk-lada-x_low`, and the "lada",
  "mykyta" and "tetiana" sets for the 3-speaker
  `uk-ukrainian_tts-medium` (section 11). The corpora themselves are
  **not** shipped in the app or the packs; they are recorded here because
  the weights are derived from them.
- **Recording:** "high-quality data recorded in a professional studio"
  (Zenodo 10.5281/zenodo.7396774), purpose-recorded for TTS.
- **Upstream card correction:** `uk-ukrainian_tts-medium`'s upstream
  `MODEL_CARD` cites `OHF-Voice/voice-datasets` (CC0) — that repository has
  **no `uk_UA` entry at all**, and the real source is this Apache-2.0
  corpus set (verified 2026-09-13; the pack's `PROVENANCE.md` carries the
  audit). The GPLv3 `robinhad/ukrainian-tts` project does **not** attach:
  it is a separate ESPnet codebase, and this VITS checkpoint was trained
  from scratch on the datasets.
- **Upstream:** https://github.com/egorsmkv/ukrainian-tts-datasets/tree/main/lada
- **License:** Apache License, Version 2.0
- **Notice:** Copyright (c) Yehor Smoliakov.
- **Full text:** [`full-texts/Apache-2.0.txt`](full-texts/Apache-2.0.txt)
  (also shipped in the APK at `assets/licenses/Apache-2.0.txt` and shown
  by Settings → About → Open-source licenses). Apache-2.0 carries no
  embedded licensor copyright, so the single shared body is correct here.

## 3. Voice packs — `is-bui-medium`, `is-salka-medium`, `is-steinn-medium`, `is-ugla-medium` (Icelandic, Talrómur)

- **Files (each pack):** `model.onnx`, `model.onnx.json`
- **Upstream:** https://huggingface.co/rhasspy/piper-voices — paths
  `is/is_IS/bui/medium/`, `is/is_IS/salka/medium/`,
  `is/is_IS/steinn/medium/`, `is/is_IS/ugla/medium/`
- **License:** MIT — same repository licence and same holder as section 1;
  the MIT text quoted there covers these weights too.
- **Notice:** Copyright (c) 2022 Michael Hansen.
- **Training:** trained from scratch per each pack's upstream
  `MODEL_CARD` — no inherited base checkpoint.

## 4. Training data — Talrómur (Icelandic) — **ATTRIBUTION REQUIRED**

- **Role:** the single-speaker Icelandic corpora the four `is-*-medium`
  checkpoints were trained on (speakers "Búi", "Salka", "Steinn",
  "Ugla"). The corpus itself is **not** shipped in the app or the packs;
  it is recorded here because the weights are derived from it.
- **Upstream:** Talrómur 1, CLARIN-IS handle
  http://hdl.handle.net/20.500.12537/104
- **License:** Creative Commons Attribution 4.0 International
  (**CC BY 4.0**) — commercial use permitted, **attribution required**.
- **Required attribution** (reproduced verbatim in `CREDITS.md`):

  > Talrómur corpus — Reykjavík University & RÚV, Icelandic Language
  > Technology Programme (Sigurgeirsson et al., NoDaLiDa 2021),
  > CC BY 4.0.

- **Full text:** [`full-texts/CC-BY-4.0.txt`](full-texts/CC-BY-4.0.txt)
  (also shipped in the APK at `assets/licenses/CC-BY-4.0.txt` and shown
  by Settings → About → Open-source licenses).
- **Collection:** the eight speakers applied and were selected by
  audition for an explicitly open TTS corpus, recorded in a soundproof
  radio studio at RÚV (the Icelandic National Broadcasting Service) by
  Reykjavík University. Speaker names are pseudonyms.

## 5. Voice pack — `sv-nst-medium` (Swedish, "NST")

- **Files:** `model.onnx`, `model.onnx.json`
- **Upstream:** https://huggingface.co/rhasspy/piper-voices — path
  `sv/sv_SE/nst/medium/`
- **License:** MIT — same repository licence and holder as section 1.
- **Notice:** Copyright (c) 2022 Michael Hansen.
- **Training:** "Trained from scratch by KBLab at The National Library of
  Sweden" per the upstream `MODEL_CARD`.

## 6. Training data — NST Swedish Speech Synthesis

- **Role:** the single-speaker Swedish corpus behind `sv-nst-medium`.
  Not shipped in the app or the pack.
- **Upstream:** Språkbanken resource **sbr-18**, "NST Swedish Speech
  Synthesis" (the upstream model card links sbr-17, the dictation
  corpus; sbr-18 is the synthesis set — see the pack's
  `PROVENANCE.md`).
- **License:** **CC0 1.0** ("CC Zero (fri bruk)") — public domain
  dedication, no attribution required.
- **Rights holder:** Nasjonalbiblioteket (the National Library of
  Norway), which inherited the NST corpora via the 2011 bankruptcy
  consortium.
- **Full text:** [`full-texts/CC0-1.0.txt`](full-texts/CC0-1.0.txt)
  (also in the APK at `assets/licenses/CC0-1.0.txt`).
- **Collection:** recorded in studio by a professional voice actor
  ("informantene er profesjonelle aktører", NST documentation)
  specifically for commercial TTS development by Nordisk
  Språkteknologi.

## 7. Voice pack — `kk-issai-high` (Kazakh, 6 speakers)

- **Files:** `model.onnx`, `model.onnx.json`
- **Upstream:** https://huggingface.co/rhasspy/piper-voices — path
  `kk/kk_KZ/issai/high/`
- **License:** MIT — same repository licence and holder as section 1.
- **Notice:** Copyright (c) 2022 Michael Hansen.
- **Training:** trained from scratch per the upstream `MODEL_CARD`.
- **Speakers:** six, addressed by the checkpoint's own `speaker_id_map`
  index (`ISSAI_KazakhTTS_M1_Iseke`, `ISSAI_KazakhTTS_F1_Raya` and four
  KazakhTTS2 speakers).

## 8. Training data — KazakhTTS / KazakhTTS2 (ISSAI) — **ATTRIBUTION REQUIRED**

- **Role:** the corpora behind `kk-issai-high`. Not shipped in the app or
  the pack.
- **Upstream:** ISSAI (Institute of Smart Systems and Artificial
  Intelligence), Nazarbayev University.
- **License:** Creative Commons Attribution 4.0 International
  (**CC BY 4.0**) — the rights holder states the data is "publicly
  available, which permits both academic and commercial use".
  **Attribution required.**
- **Required attribution** (reproduced in `CREDITS.md`):

  > KazakhTTS and KazakhTTS2 corpora — ISSAI, Nazarbayev University.
  > Mussakhojayeva et al., "KazakhTTS: An Open-Source Kazakh
  > Text-to-Speech Synthesis Dataset" (arXiv:2104.08459) and
  > "KazakhTTS2: Extending the Open-Source Kazakh TTS Corpus"
  > (arXiv:2201.05771). CC BY 4.0.

- **Full text:** [`full-texts/CC-BY-4.0.txt`](full-texts/CC-BY-4.0.txt).
- **Consent:** "The KazakhTTS project was conducted with the approval of
  the Institutional Research Ethics Committee of Nazarbayev University.
  Each speaker participated voluntarily and was informed of the data
  collection and use protocols through a consent form." (arXiv:2104.08459;
  the same holds for KazakhTTS2.) The narrators were hired professionals,
  selected by audition.
- **Note:** ISSAI's README carries a non-binding request that the data be
  used for good causes. The read texts were news articles, Wikipedia and a
  public-domain book — a text-copyright matter upstream, separate from the
  speakers' consent.

## 9–10. (Removed) Norwegian NVCC pack — `no-nvcc-medium`

Offered in developer mode only until 2026-11-09, when it left the catalog
(#160): its ten speakers were recorded as voice-control input for speech
recognition (Språkbanken's NVCC, sbr-75, CC0), with no sign they agreed to
becoming app voices. The app no longer offers or downloads it and deletes a
copy left on disk. The section numbers stay so references elsewhere hold.

## 11. Voice pack — `uk-ukrainian_tts-medium` (Ukrainian, 3 speakers)

- **Files:** `model.onnx`, `model.onnx.json`
- **Upstream:** https://huggingface.co/rhasspy/piper-voices — path
  `uk/uk_UA/ukrainian_tts/medium/`
- **License:** MIT — same repository licence and holder as section 1.
- **Notice:** Copyright (c) 2022 Michael Hansen.
- **Training:** trained from scratch per the upstream `MODEL_CARD`, on the
  Apache-2.0 corpora in section 2 (whose attribution in the upstream card
  is wrong — see that section).
- **Speakers:** three — `lada`, `mykyta`, `tetiana` — addressed by the
  checkpoint's own `speaker_id_map` index.
- **Frontend:** `phoneme_type: "text"`. This checkpoint takes **graphemes**,
  so no phonemizer runs for it at all: the app case-folds, NFD-normalises
  and maps codepoints through the checkpoint's own `phoneme_id_map`. That
  recipe is a fresh Kotlin implementation of the semantics of the MIT-era
  `rhasspy/piper-phonemize` `phonemize_codepoints`; **no Piper code is
  used**, and for this pack espeak-ng is never even loaded.

## 12. Voice pack — `en-jenny_dioco-medium` (English en_GB, "Jenny (Dioco)")

- **Files:** `model.onnx`, `model.onnx.json`
- **Upstream:** Bryce Beattie — https://brycebeattie.com/files/tts/ (weights
  downloaded from
  `https://sfo3.digitaloceanspaces.com/bkmdls/jenny.onnx`).
- **NOT the `rhasspy/piper-voices` `en_GB-jenny_dioco-medium` checkpoint.**
  That Piper checkpoint was **rejected**: its `MODEL_CARD` states it is
  "Finetuned from U.S. English lessac voice (medium quality)", a
  Blizzard-2013 restrictive-research-licence base our exclusion table bars.
  This pack instead ships an **independent from-scratch model** — a
  different artifact (see the pack's `PROVENANCE.md`).
- **Training:** "Trained from scratch for 287 epochs on medium quality
  settings using the ~30 hour Jenny (Dioco) dataset" — Bryce Beattie's own
  published statement. No inherited base checkpoint.
- **License (model weights):** custom **attribution** licence stated by the
  trainer, verbatim from his page:

  > Attribution required, similar to CC BY
  > See the link for license details. I impose no further license or
  > restrictions.

  The page footer adds:

  > Feel free to use these for any legal and ethical purpose. If somebody
  > wants to upload these to HuggingFace or somewhere similar, you have my
  > blessing.

- **Notice:** Model weights © Bryce Beattie (https://brycebeattie.com/files/tts/).

## 13. Training data — jenny-tts-dataset (Jenny / dioco-group) — **ATTRIBUTION REQUIRED**

- **Role:** the ~30 h / 22,419-prompt corpus the `en-jenny_dioco-medium`
  checkpoint was trained on (48 kHz studio recordings). The corpus itself
  is **not** shipped in the app or the pack; it is recorded here because the
  weights are derived from it.
- **Upstream:** https://github.com/dioco-group/jenny-tts-dataset
- **Consent:** recorded by Jenny herself and published expressly for TTS
  training ("A high-quality, varied ~30hr voice dataset suitable for
  training a TTS model"; "Jenny is available to produce further recordings
  for your own use").
- **License:** custom **attribution** licence — commercial use permitted,
  **attribution required, and the attribution term dictates the voice's
  name.** Verbatim from the dataset README:

  > Attribution is required in software/websites/projects/interfaces
  > (including voice interfaces) that generate audio in response to user
  > action using this dataset. Atribution means: the voice must be referred
  > to as "Jenny", and where at all practical, "Jenny (Dioco)". Attribution
  > is not required when distributing the generated clips (although
  > welcome). Commercial use is permitted. Don't do unfair things like claim
  > the dataset is your own. No further restrictions apply.

- **Attribution obligation carried by this pack:** the in-app voice name is
  **"Jenny (Dioco, VITS)"**: it keeps "Jenny (Dioco)" (never plain "Jenny" or
  a curated rename), and the ", VITS" suffix tells it from Pocket's Jenny
  voice, made from the same dataset (issue #64). A licence term, satisfied
  by the pack's `displayName` plus this notice and the
  [`../CREDITS.md`](../CREDITS.md) block.
- **Notice:** jenny-tts-dataset © Jenny / dioco-group
  (https://github.com/dioco-group/jenny-tts-dataset).

## 14. Voice pack — `zh-chaowen-medium` (Mandarin zh_CN, "Chaowen")

- **Files:** `model.onnx`, `model.onnx.json`, `MODEL_CARD`, `PROVENANCE.md`,
  `pinyin-zh.txt`
- **Upstream:** https://huggingface.co/rhasspy/piper-voices — path
  `zh/zh_CN/chaowen/medium/`, pinned at revision
  `cf910fb59f1d79ab3b625a63993a108751c6c25d` (earlier revisions were
  fine-tuned from a non-commercial base and are not used).
- **License:** MIT — same repository licence and holder as section 1.
- **Notice:** Copyright (c) 2022 Michael Hansen.
- **Training:** fine-tuned from the en_US `hifi_tts_92` medium base per the
  upstream `MODEL_CARD`; pinyin phonemes from g2pW.
- **Frontend:** `phoneme_type: "pinyin"`. The app turns text into pinyin
  initials, finals and tones with its own Kotlin front end
  (`engine/vits/MandarinPinyin.kt`) and the pack's `pinyin-zh.txt`; no Piper
  or g2pW code, and espeak-ng is never loaded for this pack.

## 15. Training data — chaowen (OHF-Voice/voice-datasets)

- **Role:** the ~2 h single-speaker Mandarin corpus chaowen was fine-tuned
  on. Not shipped in the app or the pack.
- **Upstream:** https://github.com/OHF-Voice/voice-datasets, release v1.0.0
  (`zh_CN-chaowen.zip`): crowdsourced TTS voice datasets collected for Home
  Assistant's Year of Voice.
- **License:** **CC0** ("If you use them, please cite this repository!":
  cited here and in [`../CREDITS.md`](../CREDITS.md)).
- **Full text:** [`full-texts/CC0-1.0.txt`](full-texts/CC0-1.0.txt).
- **Consent:** the speaker recorded the set to become a TTS voice for the
  collection; no individual contributor agreement is published.

## 16. Base model data — Hi-Fi TTS (NVIDIA) — **ATTRIBUTION REQUIRED**

- **Role:** chaowen's base model (`hifi_tts_92`) was trained on Hi-Fi TTS
  reader 92. Base training only: the pack's voice is chaowen's. Not shipped.
- **Upstream:** https://openslr.org/109/ (audio from LibriVox).
- **License:** **CC BY 4.0**.
- **Required attribution** (reproduced in `CREDITS.md`):

  > Hi-Fi TTS — NVIDIA; Bakhturina et al., "Hi-Fi Multi-Speaker English TTS
  > Dataset" (arXiv:2104.01497); audio from LibriVox. CC BY 4.0.

- **Full text:** [`full-texts/CC-BY-4.0.txt`](full-texts/CC-BY-4.0.txt).

## 17. Pinyin dictionary — `pinyin-zh.txt` (in `zh-chaowen-medium`)

- **Role:** the Han → pinyin table the Mandarin front end reads. Data only,
  a separate file in the pack; never in the APK.
- **Built by:** `scripts/vits-pack-zh/build_pinyin_dict.py` (Marmalade, Apache-2.0)
  from:
  - **mozillazg/pinyin-data** `pinyin.txt` at
    `fe29ad32bdf352b31a02b9936e537f575432e9a6` — **MIT**, Copyright (c)
    2016 mozillazg; merged by that project from the **Unicode Unihan**
    database (Unicode License v3, Copyright © 1991-2026 Unicode, Inc.)
    plus manual fixes.
  - **mozillazg/phrase-pinyin-data** `pinyin.txt` at
    `4afa3226ce53c9138b939e83c3bb294dbe0da511` — **MIT**, Copyright (c)
    2017 mozillazg. Its seed data's origin is unproven and may include
    **CC-CEDICT** (© MDBG, https://cc-cedict.org, CC BY-SA 4.0). Never its
    `large_pinyin.txt` or zdic files.
  - Marmalade's own overrides (`scripts/vits-pack-zh/overrides.tsv`).
- **Modified:** tone marks to numbered tones, ü as v, first readable reading
  per character, phrases over 10 characters and unsayable readings dropped,
  overrides applied.
- **License of the merged file:** **CC BY-SA 4.0**, as a precaution (the same
  posture as the `lexicon-zh` of Kokoro, which shipped up to 1.3.x), crediting mozillazg, Unicode and
  CC-CEDICT/MDBG. The MIT texts of both mozillazg sources and the Unicode
  licence are reproduced verbatim in the pack's `PROVENANCE.md`.
- **Full text:** [`full-texts/CC-BY-SA-4.0.txt`](full-texts/CC-BY-SA-4.0.txt).

## Phonemizer — espeak-ng (espeak-mode packs, up to 1.3.x)

> Removed in #235 with the packs that used it; kept as the record.

VITS Marmalade phonemizes its **espeak-mode** packs (every pack above
except `uk-ukrainian_tts-medium` and `zh-chaowen-medium`) through the same app-level espeak-ng
integration as the Kitten engine: `libespeak-ng.so` is
compiled from source into the APK from the pinned
`third_party/espeak-ng` submodule and `dlopen()`d at runtime by the Apache-2.0
JNI shim (`app/src/main/cpp/espeak_jni.c`), with the build-generated
full `espeak-ng-data` tree in APK assets.

- **Upstream:** https://github.com/espeak-ng/espeak-ng
- **License:** GNU General Public License v3.0 or later
- **Notice:** Copyright (C) 2005-2015 Jonathan Duddington;
  Copyright (C) 2012-2021 Reece H. Dunn; Copyright (C) 2018-2022 Juho
  Hiltunen; speechPlayer: Copyright 2014 NV Access Limited; and the other
  espeak-ng contributors (see the source file headers). Used in sentence
  mode (`espeak_TextToPhonemes` with `phonememode = IPA`).
- **Source availability:** per GPL-3.0 §6, the corresponding source for
  the APK's `libespeak-ng.so` is the pinned submodule in this
  repository.

See [`kitten-direct.md`](kitten-direct.md) for the full espeak-ng
posture, and [`../NOTICE.md`](../NOTICE.md) for the repository-wide
notice.

## GPL-3.0 implications

None for the packs. Voice packs contain **no GPL material**: weights are MIT,
every training corpus is Apache-2.0, CC BY 4.0, CC0, or a custom
attribution licence, and the Mandarin pack's pinyin dictionary is CC BY-SA
4.0 data, all of which permit commercial use. The voice packs don't use
espeak-ng. The 2.0.x APK compiles it in for the screen-reader grace
period's Kitten and Kokoro (#266), so, like 1.3.x, it is a
GPL-3.0-or-later combined work; a later release removes it. Marmalade's own source
files are Apache-2.0.
