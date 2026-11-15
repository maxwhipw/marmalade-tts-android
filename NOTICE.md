# NOTICE

This file summarizes the licensing of **marmalade-tts-android** and the
third-party components it builds on. It is informational; the binding
texts are the per-component licenses referenced below.

## Source code: MIT

The Marmalade source code in this repository is licensed under the
**MIT License** — see [`LICENSE`](LICENSE). Every `.kt` file, the JNI
shims, and the build configuration are MIT. This is unchanged by
anything below.

## Distributed binary: GPL-3.0-or-later (espeak-ng is compiled in)

The **store build** (the APK published to Google Play and F-Droid)
includes **espeak-ng**, compiled from source into `libespeak-ng.so`.
espeak-ng is **GPL-3.0-or-later**, so the APK as a whole is distributed
under the terms of the **GPL-3.0-or-later**. Every other piece of code
and data in the APK is under a GPL-3.0-compatible license (MIT, BSD,
Apache-2.0, MPL-2.0, or the Unicode license). The brand fonts are
OFL-1.1 and ride along as separate font files under their own terms. The
Marmalade source files themselves remain MIT (see above). Shipping
the lib in the APK is what Google Play requires (executable code must
not be downloaded at runtime) and what F-Droid prefers (built from
source on their buildserver).

### Corresponding source (GPL-3.0 §6)

Complete corresponding source for the APK is this repository, including
the pinned espeak-ng submodule it is built from:

> **https://github.com/maxwhipw/marmalade-tts-android**
> espeak-ng: **https://github.com/espeak-ng/espeak-ng** at commit
> **96f0dbfb** (the 1.52.0 release plus upstream's determinism fix for
> dictionary compilation, espeak-ng#2071; pinned in
> `third_party/espeak-ng`; built by
> `app/src/main/cpp/espeak-ng/CMakeLists.txt`)

The `espeak-ng-data` directory shipped in the engine bundles (v22+; the
Kokoro bundle carries none from v26, the Kitten bundle none from v31) is
built from the same pinned commit,
so the library and its data cite one upstream commit. (Bundles up to v21 carried data derived from Debian
`1.51+dfsg` plus a legacy `libttsespeak.so` the app never loaded; both
were removed in the v22 re-spin — see the engines repo's release notes.)

### Eigen source (MPL-2.0)

ONNX Runtime, which ships in the APK as `libonnxruntime.so`, compiles in
the **Eigen** C++ library, which is **MPL-2.0**. Eigen's source is
available from **https://gitlab.com/libeigen/eigen**. The exact revision
ONNX Runtime 1.26.0 builds is commit `1d8b82b0` on Eigen's 3.4 branch,
pinned in ONNX Runtime's `cmake/deps.txt` at tag `v1.26.0`.

## Full license texts

Verbatim copies of the licenses referenced here are in
[`LICENSES/full-texts/`](LICENSES/full-texts/): **GPL-3.0**, **Apache-2.0**,
**BSD-3-Clause**, **CC-BY-4.0**, **CC-BY-SA-4.0**, **CC0-1.0**, and **OFL-1.1**. The running app surfaces a per-component
breakdown under **Settings → About → Open-source licenses**, with the full
license text reachable for each component. License texts that embed the
licensor's copyright (MIT, BSD, the Unicode license) ship **per component
with the correct holder**: the verbatim Open JTalk / MeCab `COPYING`, espeak-ng's verbatim `COPYING.UCD` (Unicode,
Inc.), and the MIT text with each project's own copyright line (Marmalade,
ONNX Runtime / Microsoft, AudioSeal / Meta, Pocket / Kyutai, jsoup / Jonathan
Hedley, SLF4J / QOS.ch). ONNX Runtime 1.26.0's
`ThirdPartyNotices.txt` is reproduced verbatim for the libraries linked
into `libonnxruntime.so`; each entry names its own license and holder,
including Eigen under MPL-2.0. The Jenny (Dioco) voice pack's two custom
attribution licenses are quoted verbatim in a text of their own, and so is
the dataset licence of Pocket's Jenny voice. The
standalone bodies that carry no embedded licensor copyright (GPL-3.0,
Apache-2.0, CC-BY-4.0, CC-BY-SA-4.0, CC0-1.0, OFL-1.1) are shared, with
attribution shown per component. All in-app texts are bundled in the APK
under `assets/licenses/`.

## On-demand engine bundles

The APK ships no voice model. Its one model is AudioSeal's watermark
generator (MIT, Meta), which marks the app's on-device speech and can't
speak itself. It ships **one full `espeak-ng-data` set**
(GPL-3.0-or-later), generated at build time from the pinned
`third_party/espeak-ng` submodule and shared by all espeak-phonemized
engines. Every engine, Kitten Nano included, downloads on opt-in from
**https://github.com/maxwhipw/marmalade-tts-android-engines/releases**
into app-private storage. (Up to 1.3.x the APK also carried Kitten Nano's
model files, Apache-2.0; issue #112 removed them, and the Kitten download
holds the same files.) Bundles contain model weights and phonemizer
data — no executable code is downloaded (older bundle versions carried
a now-unused `libttsespeak.so`); the install screen discloses each
bundle's licenses before download. The Pocket bundle contains no GPL
components. Per-bundle detail is in the [`LICENSES/`](LICENSES/)
folder.

Since #203 the APK also carries every Pocket voice as a shared latent
(`assets/pocket-voices/latents.bin`, about 1.2 MB): a few numbers per audio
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
| Marmalade app code | The app | APK (source) | **MIT** |
| Language-detection table (`assets/langdetect.tab`) | Picks the language of each piece of text | APK | **MIT** (Marmalade's own statistics, trained on public-domain Project Gutenberg books — see [`LICENSES/langdetect.md`](LICENSES/langdetect.md)) |
| espeak-ng | Phonemizer (English/multi) | APK (library and full `espeak-ng-data`, both built from source); Kitten engine bundles up to v22 and Kokoro bundles up to v23 also carry a copy of `espeak-ng-data` | **GPL-3.0-or-later** |
| Unicode Character Database (via espeak-ng's ucd-tools) | Unicode character tables compiled into espeak-ng | APK (compiled in) | Unicode-DFS-2016 |
| ONNX Runtime Mobile | Inference runtime | APK | MIT |
| ONNX Runtime third-party notices | Libraries statically linked into ONNX Runtime (XNNPACK, protobuf, Abseil, FlatBuffers, Eigen, …) | APK (inside `libonnxruntime.so`) | Per entry, as published with ONNX Runtime 1.26.0 (MIT, BSD, Apache-2.0, **MPL-2.0** for Eigen, …) |
| AudioSeal (Meta) | Audio watermark generator: marks all on-device speech | APK (`assets/watermark/`) | MIT (see [`LICENSES/audioseal.md`](LICENSES/audioseal.md)) |
| Voice audition samples (#204) | A short clip of each offered voice saying its preview line, rendered by the app and watermarked | APK (`assets/voice-samples/`) | Per voice: the voice's own licence and credit (Pocket voices: [`LICENSES/pocket-voices.md`](LICENSES/pocket-voices.md), [`LICENSES/pocket-tts.md`](LICENSES/pocket-tts.md); Kitten: [`LICENSES/kitten-direct.md`](LICENSES/kitten-direct.md); Chaowen: [`LICENSES/vits-marmalade.md`](LICENSES/vits-marmalade.md)). None for withheld voices or the Jenny (Dioco) pack |
| Apache Commons Compress | Engine-bundle extraction | APK | Apache-2.0 |
| Apache Commons IO | Stream helpers used by Commons Compress | APK | Apache-2.0 |
| Apache Commons Lang | String helpers used by Commons Compress | APK | Apache-2.0 |
| Readability4J | Reader-mode article extraction | APK | Apache-2.0 |
| SLF4J API | Logging facade (dependency of Readability4J) | APK | MIT |
| jsoup | HTML parser (reader mode) | APK | MIT |
| Open JTalk + MeCab | Japanese phonemizer frontend, used by Kokoro until 1.4.0 (#209) and still compiled in | APK (compiled in) | BSD-3-Clause |
| misaki (German text normalizer port) | German text normalizer for Pocket German (clean-room Kotlin port) | APK (source) | Apache-2.0 (see "German phonemization" in [`LICENSES/kokoro-de.md`](LICENSES/kokoro-de.md)) |
| KittenTTS (nano) | Neural voice model (from bundle v31 two graphs cut from it, its text encoder replaced by Marmalade's trained "X2 student"; Kitten's other weights unchanged) | Engine bundle | Apache-2.0 (see [`LICENSES/kitten-direct.md`](LICENSES/kitten-direct.md)) |
| Jenny (Dioco) | English VITS voice pack | Voice pack (downloaded) | Custom attribution licenses for the weights (Bryce Beattie) and the training data (Jenny, dioco-group); the voice must be credited "Jenny (Dioco)" (see [`LICENSES/vits-marmalade.md`](LICENSES/vits-marmalade.md)) |
| Chaowen | Mandarin VITS voice pack | Voice pack (downloaded) | MIT weights (rhasspy/piper-voices); training data CC0 (OHF-Voice/voice-datasets); base model data Hi-Fi TTS, CC BY 4.0 (see [`LICENSES/vits-marmalade.md`](LICENSES/vits-marmalade.md)) |
| pinyin-zh (Mandarin pinyin dictionary) | Han→pinyin table for the Chaowen pack | Voice pack (downloaded) | **CC-BY-SA-4.0** (precaution: built from mozillazg/pinyin-data and phrase-pinyin-data, both MIT, whose phrase data may derive from CC-CEDICT; Unicode Unihan — see [`LICENSES/vits-marmalade.md`](LICENSES/vits-marmalade.md)) |
| Other VITS voice packs (developer mode only) | Ukrainian, Icelandic, Swedish and Kazakh voices | Voice pack (downloaded) | MIT weights; training data license per pack (see [`LICENSES/vits-marmalade.md`](LICENSES/vits-marmalade.md)) |
| Pocket TTS (Kyutai) — model weights | Neural voice models (English, German, French, Spanish, Portuguese, Italian, Dutch; one engine bundle each), converted to ONNX with its main transformer quantized to 8-bit | Engine bundle | **CC-BY-4.0** (Kyutai, https://huggingface.co/kyutai/pocket-tts — see [`LICENSES/pocket-tts.md`](LICENSES/pocket-tts.md)) |
| Pocket TTS (Kyutai) — model code | The inference design the ONNX graphs and the app's Pocket pipeline follow | Engine bundle | **MIT** |
| Pocket TTS predefined voices (v27 and the #68 language bundles: 10 in the bundle, 7 offered) | Reference voice prompts | Engine bundle | CC0 / CC-BY-4.0 / the Jenny (Dioco) dataset's custom attribution licence (per voice — see [`LICENSES/pocket-tts.md`](LICENSES/pocket-tts.md)) |
| Pocket TTS shared voices (#175) | Reference voice latents, one per voice (#203); in the v33–v34 bundles (staged, never uploaded), an embedding per voice per bundle | APK (`assets/pocket-voices/latents.bin`) | Per voice: CC0-1.0, CC-BY-4.0, CC-BY-SA-4.0, CC-BY-3.0 or Apache-2.0 (the Jenny (Dioco) voice is not in this build; see [`LICENSES/pocket-voices.md`](LICENSES/pocket-voices.md)) |
| Pocket TTS Hindi (Saryps Labs) — model weights | Hindi neural voice model, converted to ONNX, feed-forward layers quantized to 8-bit; Kyutai's Mimi codec | Engine bundle | **CC-BY-4.0** (Saryps Labs, https://huggingface.co/saryps-labs/pocket-tts-hindi; Mimi: Kyutai — see [`LICENSES/pocket-tts.md`](LICENSES/pocket-tts.md) §4) |
| Pocket TTS Japanese (takuma104) — model weights | Japanese neural voice model with its own fine-tuned Mimi decoder, converted to ONNX, main transformer quantized to 8-bit | Engine bundle | **CC-BY-4.0** (takuma104, https://huggingface.co/takuma104/pocket-tts-ja-cc, based on Kyutai's Pocket TTS — see [`LICENSES/pocket-tts.md`](LICENSES/pocket-tts.md) §4) |
| Pocket TTS Hindi and Japanese voices (2 + 6) | Reference voice prompts | APK, as latents (five Japanese; Ritsu and the two Hindi voices are not shipped) | CC-BY-4.0 (Rasa via Indic Tiny TTS; Kikoto ×3; FM44; Matsukaze) / Canon's own terms (Ritsu) — per voice in [`LICENSES/pocket-tts.md`](LICENSES/pocket-tts.md) §4 |
| AndroidX / Compose / Kotlin / Hilt / Room | App framework | APK | Apache-2.0 |
| Material Design icons and Material Symbols (google/material-design-icons) | UI glyphs drawn from Material's path data, including the reader's alias dial (`record_voice_over`) (see [`LICENSES/runtime-libraries.md`](LICENSES/runtime-libraries.md)) | APK (source) | Apache-2.0 |
| Manrope + Momo Trust Display fonts | Brand typography | APK | OFL-1.1 (see [`LICENSES/fonts.md`](LICENSES/fonts.md)) |

Full per-component notices, file lists, and upstream URLs are in
[`LICENSES/`](LICENSES/).

## Shipped by older versions

Kokoro and Kokoro German were removed in 1.4.0 (#209): the app no longer
offers, downloads or runs them, and deletes their downloads on the first
start. Versions up to 1.3.x downloaded them, and the engines releases still
host those bundles, so their notices stay in [`LICENSES/`](LICENSES/) as the
record. Up to 1.3.x the APK also carried the clean-room Kotlin ports of
misaki's Japanese tables (`cutlet.py`, Apache-2.0, after polm/cutlet, MIT)
and German pronunciation-override lexicon, which only Kokoro used.

| Component | Role | Where it shipped | License |
|---|---|---|---|
| Kokoro-82M | Neural voice model (from bundle v26 cut into graphs so it can stream, its text encoder stored mostly as 8-bit integers, and English text read by a smaller text encoder Marmalade trained) | Engine bundle | Apache-2.0 (see [`LICENSES/kokoro-direct.md`](LICENSES/kokoro-direct.md)) |
| Thorsten-Voice/Kokoro (German fine-tune) | Neural voice model (German; from bundle v28 cut into graphs so it can stream, its text encoder stored mostly as 8-bit integers) | Engine bundle | Apache-2.0 (see [`LICENSES/kokoro-de.md`](LICENSES/kokoro-de.md)) |
| open_jtalk dictionary | Japanese MeCab dictionary | Kokoro engine bundle | Modified BSD |
| lexicon-zh (Mandarin G2P) | Han→IPA Mandarin lexicon | Kokoro engine bundle | **CC-BY-SA-4.0** (precaution: pypinyin's phrase data may derive from CC-CEDICT — see [`LICENSES/kokoro-direct.md`](LICENSES/kokoro-direct.md)) |
