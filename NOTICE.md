# NOTICE

This file summarizes the licensing of **marmalade-tts-android** and the
third-party components it builds on. It is informational; the binding
texts are the per-component licenses referenced below.

## Source code: Apache-2.0

The Marmalade source code in this repository is licensed under the
**Apache License 2.0** — see [`LICENSE`](LICENSE) and [`NOTICE`](NOTICE).
Every `.kt` file, the JNI shims, and the build configuration are
Apache-2.0. This is unchanged by anything below. Releases up to and
including v2.0.0 were published under the MIT License, and stay under it.

Apache-2.0 grants no rights to the project's name or logo (section 6).

## Distributed binary: GPL-3.0-or-later (espeak-ng is compiled in)

The **store build** of 2.0.0 and 2.0.1 (the APK published to Google Play and
F-Droid) includes **espeak-ng**, compiled from source into
`libespeak-ng.so`, and **Open JTalk + MeCab** (BSD-3-Clause), as 1.3.x
did. espeak-ng is **GPL-3.0-or-later**, so the APK as a whole is
distributed under the terms of the **GPL-3.0-or-later**. Every other piece
of code and data in the APK is under a GPL-3.0-compatible license (MIT,
BSD, Apache-2.0, MPL-2.0, or the Unicode license; the voice latents and
audition samples, CC0-1.0 or CC-BY-4.0). The brand fonts are
OFL-1.1 and ride along as separate font files under their own terms. The
Marmalade source files themselves are Apache-2.0 (see above).

They are in it only for a grace period (#266): screen-reader users who
speak with Kitten or Kokoro and have no Pocket voice for that language
keep those voices until they switch. Nobody else can use, download or
install Kitten or Kokoro, and a later release removes all three. Shipping
the lib in the APK is what Google Play requires (executable code must not
be downloaded at runtime) and what F-Droid prefers (built from source on
their buildserver).

### Corresponding source (GPL-3.0 §6)

Complete corresponding source for the APK is this repository, including
the pinned espeak-ng submodule it is built from:

> **https://github.com/maxwhipw/marmalade-tts-android**
> espeak-ng: **https://github.com/espeak-ng/espeak-ng** at commit
> **96f0dbfb** (the 1.52.0 release plus upstream's determinism fix for
> dictionary compilation, espeak-ng#2071; pinned in
> `third_party/espeak-ng`; built by
> `app/src/main/cpp/espeak-ng/CMakeLists.txt`)

The `espeak-ng-data` directory in the APK, and in the engine bundles that
carried one (v22+; the Kokoro bundle carries none from v26), is built from
the same pinned commit, so the library and its data cite one upstream
commit.

### Eigen source (MPL-2.0)

ONNX Runtime, which ships in the APK as `libonnxruntime.so`, compiles in
the **Eigen** C++ library, which is **MPL-2.0**. Eigen's source is
available from **https://gitlab.com/libeigen/eigen**. The exact revision
ONNX Runtime 1.26.0 builds is commit `1d8b82b0` on Eigen's 3.4 branch,
pinned in ONNX Runtime's `cmake/deps.txt` at tag `v1.26.0`.

## Full license texts

Verbatim copies of the licenses referenced here are in
[`LICENSES/full-texts/`](LICENSES/full-texts/): **GPL-3.0**, **Apache-2.0**,
**BSD-3-Clause**, **CC-BY-4.0**, **CC-BY-SA-4.0**, **CC-BY-3.0**,
**CC0-1.0** and **OFL-1.1**. The running app surfaces a per-component
breakdown under **Settings → About → Open-source licenses**, with the full
license text reachable for each component. License texts that embed the
licensor's copyright (MIT, BSD, the Unicode license) ship **per component
with the correct holder**: the verbatim Open JTalk / MeCab `COPYING` and
open_jtalk dictionary notice, espeak-ng's verbatim `COPYING.UCD` (Unicode,
Inc.), and the MIT text with each project's own copyright line (ONNX
Runtime / Microsoft, AudioSeal / Meta, Pocket / Kyutai, jsoup / Jonathan
Hedley, SLF4J / QOS.ch, cutlet / Paul O'Leary McCann). ONNX Runtime 1.26.0's
`ThirdPartyNotices.txt` is reproduced verbatim for the libraries linked
into `libonnxruntime.so`; each entry names its own license and holder,
including Eigen under MPL-2.0. The dataset licence of Pocket's Jenny voice
is quoted verbatim in a text of its own. The
standalone bodies that carry no embedded licensor copyright (GPL-3.0,
Apache-2.0, CC-BY-4.0, CC-BY-SA-4.0, CC-BY-3.0, CC0-1.0, OFL-1.1) are shared, with
attribution shown per component. All in-app texts are bundled in the APK
under `assets/licenses/`.

## On-demand engine bundles

The APK ships no voice model. Its one model is AudioSeal's watermark
generator (MIT, Meta), which marks the app's on-device speech and can't
speak itself. There is no built-in voice (#235): every engine downloads
on opt-in from
**https://github.com/maxwhipw/marmalade-tts-android-engines/releases**
into app-private storage, and until one has, Android's own system voice
speaks. Bundles and voice packs contain model weights and pronunciation
data, never executable code; the install screen discloses each bundle's
licenses before download. No bundle the app downloads today contains GPL
components. Per-bundle detail is in the [`LICENSES/`](LICENSES/) folder.

Since #203 the APK also carries every Pocket voice as a shared latent
(`assets/pocket-voices/latents.bin`, about 0.7 MB): a few numbers per audio
frame that Pocket's Mimi encoder computed from the voice's reference
recording, which each Pocket language turns into its voice. A latent decodes
back to a recognisable copy of its recording, so each one is under its
recording's licence; [`LICENSES/pocket-voices.md`](LICENSES/pocket-voices.md)
lists every voice's credit, licence, public source and the changes made to its
clip, and the app's licence screen shows the same. The Pocket downloads from
engines release v35 carry no voices, only each model's speaker projection.

## Per-component summary

| Component | Role | Where it ships | License |
|---|---|---|---|
| Marmalade app code | The app | APK (source) | **Apache-2.0** (MIT up to v2.0.0) |
| Language-detection table (`assets/langdetect.tab`) | Picks the language of each piece of text | APK | **Apache-2.0** (Marmalade's own statistics, trained on public-domain Project Gutenberg books — see [`LICENSES/langdetect.md`](LICENSES/langdetect.md)) |
| ONNX Runtime Mobile | Inference runtime | APK | MIT |
| ONNX Runtime third-party notices | Libraries statically linked into ONNX Runtime (XNNPACK, protobuf, Abseil, FlatBuffers, Eigen, …) | APK (inside `libonnxruntime.so`) | Per entry, as published with ONNX Runtime 1.26.0 (MIT, BSD, Apache-2.0, **MPL-2.0** for Eigen, …) |
| AudioSeal (Meta) | Audio watermark generator: marks all on-device speech | APK (`assets/watermark/`) | MIT (see [`LICENSES/audioseal.md`](LICENSES/audioseal.md)) |
| Voice audition samples (#204) | A short clip of each offered voice saying its preview line, rendered by the app and watermarked | APK (`assets/voice-samples/`) | Per voice: the voice's own licence and credit (Pocket voices: [`LICENSES/pocket-voices.md`](LICENSES/pocket-voices.md), [`LICENSES/pocket-tts.md`](LICENSES/pocket-tts.md)). None for withheld voices, nor for Hindi and Chinese while they are hidden (#264) |
| Apache Commons Compress | Engine-bundle extraction | APK | Apache-2.0 |
| Apache Commons IO | Stream helpers used by Commons Compress | APK | Apache-2.0 |
| Apache Commons Lang | String helpers used by Commons Compress | APK | Apache-2.0 |
| Apache Commons Codec | Phonetic-matching rule tables (`org/apache/commons/codec/language/`), Java resources of a Commons Compress dependency; no Commons Codec code survives R8 | APK | Apache-2.0 |
| Readability4J | Reader-mode article extraction | APK | Apache-2.0 |
| SLF4J API | Logging facade (dependency of Readability4J) | APK | MIT |
| jsoup | HTML parser (reader mode) | APK | MIT |
| misaki / cutlet (Kotlin port) | Japanese G2P tables for Kokoro (clean-room Kotlin port of misaki's `cutlet.py`; 2.0.0: the grace period only) | APK (source) | Apache-2.0 |
| cutlet (polm/cutlet) | Origin of misaki's `cutlet.py`, credited through the port | APK (source) | MIT |
| misaki (German G2P and text normalizer port) | German text normalizer for Pocket German, and the pronunciation-override lexicon of Kokoro German's espeak-de path (clean-room Kotlin port) | APK (source) | Apache-2.0 (see "German phonemization" in [`LICENSES/kokoro-de.md`](LICENSES/kokoro-de.md)) |
| Chaowen (hidden in 2.0.0, #264: not offered) | Mandarin VITS voice pack | Voice pack (downloaded) | MIT weights (rhasspy/piper-voices); training data CC0 (OHF-Voice/voice-datasets); base model data Hi-Fi TTS, CC BY 4.0 (see [`LICENSES/vits-marmalade.md`](LICENSES/vits-marmalade.md)) |
| pinyin-zh (Mandarin pinyin dictionary; hidden with Chaowen in 2.0.0) | Han→pinyin table for the Chaowen pack | Voice pack (downloaded) | **CC-BY-SA-4.0** (precaution: built from mozillazg/pinyin-data and phrase-pinyin-data, both MIT, whose phrase data may derive from CC-CEDICT; Unicode Unihan — see [`LICENSES/vits-marmalade.md`](LICENSES/vits-marmalade.md)) |
| Ukrainian VITS voice pack (hidden in 2.0.0, #307: held by data-curator, no speaker has cleared the replication bar; not offered) | Ukrainian voices | Voice pack (downloaded) | MIT weights; training data license per [`LICENSES/vits-marmalade.md`](LICENSES/vits-marmalade.md) |
| Pocket TTS (Kyutai) — model weights | Neural voice models (English, French, Spanish, Portuguese, Italian and Dutch; one engine bundle each; German has its own row below), converted to ONNX with its main transformer quantized to 8-bit | Engine bundle | **CC-BY-4.0** (Kyutai, https://huggingface.co/kyutai/pocket-tts — see [`LICENSES/pocket-tts.md`](LICENSES/pocket-tts.md)) |
| Small Pocket (Kyutai's small English Pocket TTS models) — model weights | English neural voice model, `english_7m_2026-10` (F-Droid build, developer mode only), converted to ONNX | Engine bundle | **CC-BY-4.0** (Kyutai, https://huggingface.co/kyutai/pocket-tts-without-voice-cloning — see "Small English models" in [`LICENSES/pocket-tts.md`](LICENSES/pocket-tts.md)) |
| Pocket TTS German, fine-tuned by Marmalade — model weights | Kyutai's German model fine-tuned on Thorsten-Voice (Thorsten Müller, CC0) and CML-TTS German (Oliveira et al., 2023, CC BY 4.0) recordings, converted to ONNX with its main transformer quantized to 8-bit | Engine bundle | **CC-BY-4.0** (Kyutai, https://huggingface.co/kyutai/pocket-tts — see "German, fine-tuned" in [`LICENSES/pocket-tts.md`](LICENSES/pocket-tts.md)) |
| Pocket TTS (Kyutai) — model code | The inference design the ONNX graphs and the app's Pocket pipeline follow | Engine bundle | **MIT** |
| Pocket TTS predefined voices (up to 1.3.x: the English bundle of releases v27 and v29, 10 in the bundle, 7 offered) | Reference voice prompts | Engine bundle up to 1.3.x (a v35 bundle has none, and 2.0.0 reads no voice from a download, #241) | CC0 / CC-BY-4.0 / the Jenny (Dioco) dataset's custom attribution licence (per voice — see [`LICENSES/pocket-tts.md`](LICENSES/pocket-tts.md)) |
| Pocket TTS shared voices (#175) | Reference voice latents, one per voice (#203); in the v33–v34 bundles (staged, never uploaded), an embedding per voice per bundle | APK (`assets/pocket-voices/latents.bin`) | Per voice: CC0-1.0 in 2.0.0, except Alba (English's default voice): **CC-BY-4.0**, "Alba MacKenna" — Kyutai (the voices whose consent is still being reviewed, #274, and the Jenny (Dioco) voice are not in this build; see [`LICENSES/pocket-voices.md`](LICENSES/pocket-voices.md)) |
| Pocket TTS Hindi (Saryps Labs) — model weights (not offered in 2.0.0, #264) | Hindi neural voice model, converted to ONNX, feed-forward layers quantized to 8-bit; Kyutai's Mimi codec | Engine bundle | **CC-BY-4.0** (Saryps Labs, https://huggingface.co/saryps-labs/pocket-tts-hindi; Mimi: Kyutai — see [`LICENSES/pocket-tts.md`](LICENSES/pocket-tts.md) §4) |
| Pocket TTS Japanese (takuma104), fine-tuned by Marmalade — model weights | Japanese neural voice model with its own fine-tuned Mimi decoder, fine-tuned on the Kikoto (れぷりかどーる, CC BY 4.0), 松風 (CC BY), FM44 (CC BY 4.0), 波音リツ (カノン) and ルナイトネイル ITA/MANA corpus readings and on the base model's own voices reading public-domain Aozora Bunko texts, converted to ONNX, main transformer quantized to 8-bit | Engine bundle | **CC-BY-4.0** (takuma104, https://huggingface.co/takuma104/pocket-tts-ja-cc, based on Kyutai's Pocket TTS — see "Japanese, fine-tuned" in [`LICENSES/pocket-tts.md`](LICENSES/pocket-tts.md) §4) |
| Pocket TTS Hindi and Japanese voices (2 + 6) | Reference voice prompts | APK, as latents (three Japanese; Ritsu, FM44 (consent under review, #274), Matsukaze (held, #385) and the two Hindi voices are not shipped, and Hindi is not offered in 2.0.0) | CC-BY-4.0 (Rasa via Indic Tiny TTS; Kikoto ×3; FM44; Matsukaze) / Canon's own terms (Ritsu) — per voice in [`LICENSES/pocket-tts.md`](LICENSES/pocket-tts.md) §4 |
| espeak-ng | Phonemizer for Kitten and Kokoro (2.0.0: the screen-reader grace period only, #266) | APK (library and full `espeak-ng-data`, built from source at commit 96f0dbfb); Kitten bundles up to v22 and Kokoro bundles up to v23 also carry a copy of `espeak-ng-data` | **GPL-3.0-or-later**, which makes the APK GPL-3.0-or-later |
| Unicode Character Database (via espeak-ng's ucd-tools) | Unicode character tables compiled into espeak-ng | APK (compiled in) | Unicode-DFS-2016 |
| Open JTalk + MeCab | Japanese phonemizer frontend for Kokoro (2.0.0: the grace period only) | APK (compiled in) | BSD-3-Clause (see [`LICENSES/open-jtalk.md`](LICENSES/open-jtalk.md)) |
| KittenTTS (nano) | Neural voice model (from bundle v31 two graphs cut from it, its text encoder replaced by Marmalade's trained "X2 student"); the model files were in the APK until #112. 2.0.0 runs it only for screen-reader users who already have it (#266) and offers no download | Engine bundle | Apache-2.0 (see [`LICENSES/kitten-direct.md`](LICENSES/kitten-direct.md)) |
| Kokoro-82M | Neural voice model (from bundle v26 cut into graphs so it can stream, its text encoder stored mostly as 8-bit integers, and English text read by a smaller text encoder Marmalade trained). 2.0.0 runs it only for screen-reader users who already have it (#266) and offers no download | Engine bundle | Apache-2.0 (see [`LICENSES/kokoro-direct.md`](LICENSES/kokoro-direct.md)) |
| Thorsten-Voice/Kokoro (German fine-tune) | Neural voice model (German; from bundle v28 cut into graphs so it can stream, its text encoder stored mostly as 8-bit integers). 2.0.0: as Kokoro | Engine bundle | Apache-2.0 (see [`LICENSES/kokoro-de.md`](LICENSES/kokoro-de.md)) |
| open_jtalk dictionary | Japanese MeCab dictionary | Kokoro engine bundle | Modified BSD |
| lexicon-zh (Mandarin G2P) | Han→IPA Mandarin lexicon | Kokoro engine bundle | **CC-BY-SA-4.0** (precaution: pypinyin's phrase data may derive from CC-CEDICT — see [`LICENSES/kokoro-direct.md`](LICENSES/kokoro-direct.md)) |
| AndroidX / Compose / Kotlin / Hilt / Room | App framework | APK | Apache-2.0 |
| Material Design icons and Material Symbols (google/material-design-icons) | UI glyphs drawn from Material's path data, including the reader's alias dial (`record_voice_over`) (see [`LICENSES/runtime-libraries.md`](LICENSES/runtime-libraries.md)) | APK (source) | Apache-2.0 |
| Manrope + Momo Trust Display fonts | Brand typography | APK | OFL-1.1 (see [`LICENSES/fonts.md`](LICENSES/fonts.md)) |

Full per-component notices, file lists, and upstream URLs are in
[`LICENSES/`](LICENSES/).

## Shipped by older versions

The Jenny (Dioco) voice pack and the espeak-phonemized developer voice packs
were removed in #235: the app no longer offers, downloads or runs them, and
deletes their downloads on the first start. Versions up to 1.3.x downloaded
them, and the engines releases still host those packs, so their notices stay
in [`LICENSES/`](LICENSES/) as the record. (Kitten, Kokoro, Kokoro German,
espeak-ng and Open JTalk left with #209 and #235 too, but 2.0.0 keeps them
for the screen-reader grace period, #266: see the table above.)

| Component | Role | Where it shipped | License |
|---|---|---|---|
| Jenny (Dioco) | English VITS voice pack | Voice pack | Custom attribution licenses for the weights (Bryce Beattie) and the training data (Jenny, dioco-group) (see [`LICENSES/vits-marmalade.md`](LICENSES/vits-marmalade.md)) |
| Icelandic, Swedish and Kazakh VITS voice packs, Ukrainian Lada (developer mode) | espeak-phonemized voice packs | Voice pack | MIT weights; training data license per pack (see [`LICENSES/vits-marmalade.md`](LICENSES/vits-marmalade.md)) |
