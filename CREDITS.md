# Credits

Marmalade TTS stands on a lot of open work. This file acknowledges the
projects, datasets, and people whose work the app builds on. Binding
license texts live in [`LICENSES/`](LICENSES/) and [`NOTICE.md`](NOTICE.md);
this file is the human-readable thank-you and the home for the
attribution that some licenses (notably CC-BY-4.0) require.

## Voice data — attribution required

**The shared Pocket voices (#175).** Every Pocket engine can speak with
every voice in data-curator's consented voice library: recordings their
speakers or makers released for speech synthesis or speech research. Each
voice's source, credit and licence is in
[`LICENSES/pocket-voices.md`](LICENSES/pocket-voices.md), the attribution
the CC BY, CC BY-SA and Apache-2.0 voices require; the CC0 ones are
thanked there too. The paragraphs below cover the voices that came before.

The Pocket bundle holds 10 predefined reference voices, of which the app
offers 7. Two sources carry
**CC-BY-4.0**, which requires attribution:

- **VCTK Corpus** — `azelma`, `eponine`, `fantine` are derived from the
  **CSTR VCTK Corpus** (speakers p303, p262, p244), Centre for Speech
  Technology Research, University of Edinburgh. Licensed **CC-BY-4.0**.
  Still in the Pocket bundle, but no longer offered as voices (2026-11-09).
  https://doi.org/10.7488/ds/2645
- **Alba MacKenna** — the `alba` voice, released by Kyutai under
  **CC-BY-4.0** (`kyutai/tts-voices`, `alba-mackenna/`).

- **Jenny (Dioco)** — the `jenny` voice is made from recordings in the
  **jenny-tts-dataset**, recorded and released by **Jenny** (dioco-group)
  for TTS training (https://github.com/dioco-group/jenny-tts-dataset).
  Its custom licence requires the voice be called "Jenny", and where
  practical "Jenny (Dioco)": the app names it "Jenny (Dioco)".

Five more (`javert`, `mary`, `rita`, `stephen`, `ramone`) come from the
**Unmute Voice Donation Project** and are **CC0** — no attribution
required, but the volunteers who donated their voices have our thanks.

### Pocket TTS Hindi and Japanese voices

The community Pocket models bring voices of their own, each recorded by a
voice owner who released it for speech synthesis:

- **Hindi** — "Rasa Female" and "Rasa Male" are the Hindi voice artists of
  **Rasa** (AI4Bharat, IIT Madras; https://huggingface.co/datasets/ai4bharat/Rasa),
  **CC-BY-4.0**. The reference clips are the published samples of **Indic
  Tiny TTS: Hindi** by **Sulabh Katiyar**, CC-BY-4.0.
- **Japanese** — "Kurage", "Mahiro" and "Ei": **黄琴海月・黄琴まひろ・黄琴影
  MANAコーパス読み上げ音声** (CV.黄鏡博人, れぷりかどーる), CC-BY-4.0.
  "FM44": **FM44 CORPUS** by **f-matano44**, CC-BY-4.0. "Matsukaze": **松風**'s
  MANA corpus readings, CC-BY. "Ritsu": **波音リツ** by **カノン** (Canon),
  whose terms need no credit; thank you all the same.

The upstream `cosette` (Expresso) and `jean` (EARS) voices are
**CC-BY-NC-4.0 (non-commercial)** and are **not shipped**. Full mapping:
[`LICENSES/pocket-tts.md`](LICENSES/pocket-tts.md).

### VITS Marmalade voice packs

The VITS Marmalade engine downloads one voice pack per language. The
model weights are MIT throughout (except the English "Jenny (Dioco)"
pack, whose from-scratch weights carry the trainer's own attribution
licence); the corpora they were trained on carry their own licences, and
four of them require attribution:

- **jenny-tts-dataset (Jenny / dioco-group)** — the English voice
  (`en-jenny_dioco-medium`, **"Jenny (Dioco)"**) is an independent
  from-scratch VITS model trained by **Bryce Beattie**
  (https://brycebeattie.com/files/tts/) on the ~30 h **jenny-tts-dataset**
  recorded and released by **Jenny** for TTS training
  (https://github.com/dioco-group/jenny-tts-dataset). Both the dataset and
  the weights are under **custom attribution licences** (commercial use
  permitted). The dataset's term is binding on how the voice is named: it
  **must be credited "Jenny (Dioco)"**: the voice's in-app display name is
  "Jenny (Dioco, VITS)", which tells it from Pocket's Jenny.
- **Talrómur** — the four Icelandic voices (`is-bui-medium`,
  `is-salka-medium`, `is-steinn-medium`, `is-ugla-medium`) are trained
  on the **Talrómur** corpus — Reykjavík University & RÚV, Icelandic
  Language Technology Programme (Sigurgeirsson et al., NoDaLiDa 2021),
  **CC BY 4.0**. http://hdl.handle.net/20.500.12537/104
- **KazakhTTS / KazakhTTS2** — the six Kazakh voices (`kk-issai-high`)
  are trained on the **KazakhTTS** and **KazakhTTS2** corpora — ISSAI
  (Institute of Smart Systems and Artificial Intelligence), Nazarbayev
  University; Mussakhojayeva et al., arXiv:2104.08459 and
  arXiv:2201.05771. **CC BY 4.0**.
- **egorsmkv/ukrainian-tts-datasets** — the Ukrainian voices
  (`uk-lada-x_low` and the three-speaker `uk-ukrainian_tts-medium`) are
  trained on Yehor Smoliakov's studio-recorded Ukrainian corpora,
  **Apache-2.0** (no attribution required; acknowledged with thanks).
- **chaowen (OHF-Voice/voice-datasets)** — the Mandarin voice
  (`zh-chaowen-medium`, "Chaowen") is fine-tuned on the **chaowen** dataset
  from the Open Home Foundation's crowdsourced voice-dataset collection
  (https://github.com/OHF-Voice/voice-datasets), **CC0**; the collection
  asks to be cited, and this is that citation.
- **Hi-Fi TTS** — chaowen's base model was trained on **Hi-Fi TTS** —
  NVIDIA; Bakhturina et al., "Hi-Fi Multi-Speaker English TTS Dataset"
  (arXiv:2104.01497); audio from LibriVox. **CC BY 4.0**.
  https://openslr.org/109/
- **Mandarin pinyin dictionary** — the Mandarin pack's `pinyin-zh.txt` is
  built from **mozillazg/pinyin-data** (MIT, from the **Unicode Unihan**
  database) and **mozillazg/phrase-pinyin-data** (MIT; its phrase data may
  derive in part from **CC-CEDICT**, © MDBG, https://cc-cedict.org), and is
  licensed **CC BY-SA 4.0** as a precaution.
- **NST Swedish Speech Synthesis** — the Swedish voice
  (`sv-nst-medium`), Språkbanken resource sbr-18, rights holder
  **Nasjonalbiblioteket** (National Library of Norway), **CC0** — no
  attribution required, credited with thanks.

Full detail, including the MIT notice for the weights:
[`LICENSES/vits-marmalade.md`](LICENSES/vits-marmalade.md).

## Neural voice models

- **Kokoro-82M** — Kokoro TTS model. Apache-2.0. From engine bundle
  v26, English text is read by a smaller text encoder trained by
  Marmalade to stand in for Kokoro's ALBERT, on public-domain books
  (PG-19) and CC0 sentences (Common Voice sentence collector).
- **Thorsten-Voice/Kokoro** — the native German engine (`kokoro-de-v1_0`)
  is a German fine-tune of Kokoro-82M by **Thorsten Müller** (the
  **Thorsten-Voice** project), trained on his own studio recordings —
  the **Thorsten-Voice dataset**, which he recorded and released
  **CC0** himself. **Apache-2.0**.
  https://huggingface.co/Thorsten-Voice/Kokoro
- **KittenTTS** (nano) — KittenML. Apache-2.0. The download (since
  engines v31; the APK's copy up to 1.3.x) uses a smaller text encoder
  trained by Marmalade to stand in for Kitten's ALBERT, on public-domain
  books (PG-19) and CC0 sentences (Common Voice sentence collector).
- **Pocket TTS** — Kyutai. Model weights CC-BY-4.0
  (https://huggingface.co/kyutai/pocket-tts; English and Kyutai's German,
  French, Spanish, Portuguese, Italian and Dutch models, converted to
  ONNX, main transformer quantized to 8-bit); model/inference code MIT
  (https://github.com/kyutai-labs/pocket-tts); voices per-license
  (above).
- **Pocket TTS Hindi** — Saryps Labs. "Pocket TTS Hindi by Saryps Labs,
  based on Kyutai Pocket TTS and trained with AI4Bharat IndicVoices and
  Kathbath data. Licensed under CC BY 4.0."
  (https://huggingface.co/saryps-labs/pocket-tts-hindi); its Mimi codec is
  Kyutai's (CC-BY-4.0).
- **Pocket TTS Japanese** — takuma104. Weights CC-BY-4.0
  (https://huggingface.co/takuma104/pocket-tts-ja-cc), derived from Kyutai's
  Pocket TTS (CC-BY-4.0).
- **rhasspy/piper-voices** — the VITS checkpoints the VITS Marmalade
  engine's voice packs are built from (Michael Hansen / Rhasspy, MIT).
  Only the *voice data* is used: the app's inference is its own, and no
  Piper runtime code is used or shipped.
  https://huggingface.co/rhasspy/piper-voices
- **Jenny (Dioco)** — the English VITS Marmalade pack
  (`en-jenny_dioco-medium`) is an independent from-scratch model by
  **Bryce Beattie** (https://brycebeattie.com/files/tts/), trained on the
  **jenny-tts-dataset** recorded by **Jenny** (dioco-group). Both are under
  custom attribution licences; the voice is credited "Jenny (Dioco)" as the
  dataset requires. https://github.com/dioco-group/jenny-tts-dataset

## Phonemization

- **espeak-ng** — multilingual G2P, used by the Kitten, Kokoro, Kokoro
  German and VITS Marmalade engines (GPL-3.0-or-later). The library and
  its full dictionaries are both built from source into the APK. Thanks
  to Jonathan Duddington, Reece H. Dunn, Juho Hiltunen, NV Access
  (speechPlayer) and every other espeak-ng contributor. See NOTICE.
- **Unicode Character Database** — Unicode, Inc. (Unicode-DFS-2016).
  espeak-ng's ucd-tools carries tables generated from it, compiled into
  the APK.
- **Open JTalk** + **MeCab** + **NAIST Japanese Dictionary** — Japanese
  text-analysis frontend, vendored from source and compiled in (BSD-3 /
  Modified BSD). The Kotlin G2P that drives it is informed by **r9y9**'s
  `pyopenjtalk` and the **misaki** Japanese frontend.
- **misaki** / **cutlet** — Japanese G2P; our `CutletJaG2P` is a
  clean-room Kotlin port of misaki's `cutlet.py` (hexgrad, Apache-2.0),
  which is itself adapted from **cutlet** by Paul O'Leary McCann
  (polm/cutlet, MIT).
- **misaki (German)** — the German G2P behind the native German Kokoro
  engine (text normalizer + pronunciation-override lexicon) is a
  clean-room Kotlin port of the DEG2P pipeline from
  **semidark/misaki**, a fork of **hexgrad/misaki** (both **Apache-2.0**).
  The override lexicon originates from **kikiri-tts** PR #28 (author
  dida-80b). No upstream code is copied — only the algorithm and tables.
- **pypinyin** — Mandarin pinyin conventions informing the `lexicon-zh`
  path (MIT). Its phrase data may derive in part from **CC-CEDICT**
  (© [MDBG](https://cc-cedict.org), **CC-BY-SA-4.0**; unproven), so as a
  precaution the bundled `lexicon-zh.txt` is treated as CC-BY-SA —
  attributed here and in [`LICENSES/kokoro-direct.md`](LICENSES/kokoro-direct.md).

- **Project Gutenberg** — the public-domain books the language detector's
  trigram table is trained on, listed in
  [`LICENSES/langdetect.md`](LICENSES/langdetect.md).

## Reference implementations & research

- **NekoSpeak** — independent reverse-engineering of the Pocket TTS
  inference pipeline. Their notes on the PKVS voice format, the
  NaN-latent quirk, and per-device threading informed our Pocket
  implementation (which is an independent Kotlin codebase).
- **Maise** (Dane Madsen) — MIT Android TTS app read as a reference for
  the direct-ONNX Kokoro / Kitten integration patterns.
- **KevinAHM/pocket-tts-onnx** — the ONNX export tooling whose 5-graph
  layout + `bundle.json` state-manifest format our Pocket bundle uses
  (Apache-2.0).

## Runtime & frameworks

- **ONNX Runtime (Mobile)** — Microsoft. MIT. Inference runtime for every
  engine. It builds in a number of other open-source libraries (XNNPACK,
  protobuf, Abseil, FlatBuffers, Eigen and more), each credited in
  Microsoft's third-party notices, which the app reproduces in full.
- **AudioSeal** (Meta FAIR) — MIT. Its base generator, exported to ONNX,
  adds the inaudible watermark to all on-device speech
  ([`LICENSES/audioseal.md`](LICENSES/audioseal.md)).
- **Apache Commons Compress** — Apache-2.0. Engine-bundle extraction.
- **Apache Commons IO** and **Apache Commons Lang** — Apache-2.0. Helpers
  Commons Compress uses.
- **Readability4J** (dankito) — Apache-2.0. Pulls the article out of a
  shared web page for reader mode. It is a Kotlin port of **Mozilla's
  Readability.js** (© 2010 Arc90 Inc; © 2010-2026 Mozilla and
  Contributors), the same extractor behind Firefox's Reader View.
- **SLF4J** (QOS.ch) — MIT. The logging interface Readability4J uses.
- **jsoup** (Jonathan Hedley) — MIT. The HTML parser reader mode hands
  fetched pages to.
- **AndroidX, Jetpack Compose, Kotlin, Hilt, Room** — Apache-2.0.

## Concept lineage

- **marmalade-tts** (the Linux CLI) — the sister project this app
  borrows its concept vocabulary from: voice aliases / personas,
  per-voice preprocessing, and the composable audio-effects chain.

---

If you believe your work should be credited here and isn't, please open
an issue — it's an oversight, not an omission.
