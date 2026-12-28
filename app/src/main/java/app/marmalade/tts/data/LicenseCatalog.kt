package app.marmalade.tts.data

/**
 * Static catalog of the third-party open-source components Marmalade ships
 * in — or downloads into — the device, surfaced by the in-app
 * "Open-source licenses" screen ([app.marmalade.tts.ui.screen.LicensesScreen]).
 *
 * This mirrors the per-component notices in `NOTICE.md` and the `LICENSES/`
 * folder. Those are the human-readable repo documents; this is the app-facing
 * data behind Settings → About → Open-source licenses. **Keep them in sync.**
 *
 * ## Copyright handling (why this is per-component, not per-license)
 *
 * MIT and BSD license texts embed the licensor's copyright line *as part of
 * the license* — MIT's required notice and BSD clause 1. So a single shared
 * "MIT" / "BSD" body would display the wrong copyright holder for every
 * component except the one it was written for. Therefore:
 *
 *  - **MIT / BSD / Unicode components** each carry their own exact license
 *    text ([Component.textAsset]) with the correct holder — sourced verbatim
 *    where the repo vendors it (Open JTalk / MeCab `COPYING`, espeak-ng's
 *    `COPYING.UCD`) or from upstream at the shipped tag (cutlet, slf4j, ONNX
 *    Runtime's third-party notices), else the canonical body + the
 *    authoritative copyright line (ONNX Runtime, Pocket).
 *  - **GPL-3.0 / Apache-2.0 / CC-BY-4.0** are standalone license bodies with
 *    no embedded licensor copyright (attribution lives in NOTICE files /
 *    source headers), so those share one body ([License.sharedAsset]) and the
 *    component's [Component.copyright] supplies the attribution. Such a
 *    component must NOT set [Component.textAsset] to the shared body: that
 *    marks the body as embedding the copyright, and the attribution would
 *    never be shown.
 *
 * Full texts for the [License.sharedAsset] / [Component.textAsset] entries
 * live in `app/src/main/assets/licenses/`. Components with neither a shared
 * body nor a per-component text (bundle-only items we don't ship the text for)
 * fall back to the upstream [License.url].
 */
object LicenseCatalog {

    /**
     * A license family referenced by one or more [Component]s.
     *
     * @param id         SPDX-style identifier, also the display/group name.
     * @param sharedAsset Body shared across all components on this license —
     *                    only set for licenses with **no embedded licensor
     *                    copyright** (GPL/Apache/CC). Null for MIT/BSD, whose
     *                    components must each supply [Component.textAsset].
     * @param url        Canonical upstream URL (browser fallback / "view online").
     */
    data class License(
        val id: String,
        val sharedAsset: String?,
        val url: String,
    )

    /** One shipped/installable third-party component. */
    data class Component(
        /** Stable slug, used as the license-text screen's nav argument. */
        val key: String,
        val name: String,
        val role: String,
        /** Where it reaches the device: "APK", "Engine bundle", etc. */
        val shipsIn: String,
        /** Must match a [License.id] in [licenses]. */
        val licenseId: String,
        /** Exact copyright/attribution line(s) — always shown for this component. */
        val copyright: List<String>,
        /**
         * Per-component exact license text under `assets/licenses/`. Set for
         * MIT/BSD components (the copyright is embedded in the file). Null for
         * components that use their license family's [License.sharedAsset].
         */
        val textAsset: String? = null,
        /** Optional clarification (dual-licensed sub-parts, port provenance, …). */
        val note: String? = null,
        /**
         * The language (ISO-639-1) of a component that only that language's
         * engine or pack uses: listed only while the language isn't hidden
         * ([HiddenLanguages], #264). Null for everything else.
         */
        val language: String? = null,
    ) {
        /**
         * The bundled asset to display for this component, if any: the
         * per-component [textAsset] wins, else the license family's shared
         * body. Null means "no bundled text — open [License.url] instead".
         */
        fun resolvedAsset(): String? = textAsset ?: licenseFor(licenseId)?.sharedAsset

        /**
         * True when [resolvedAsset] is a per-component file that already
         * embeds the copyright line (MIT/BSD) — so the text screen must NOT
         * also prepend [copyright] (it's already in the body). False when the
         * shared family body is used (GPL/Apache/CC), where [copyright] is the
         * separate attribution to show above the body.
         */
        fun bodyEmbedsCopyright(): Boolean = textAsset != null
    }

    /**
     * Marmalade's own copyright line, as the repo-root `NOTICE` file states it
     * (LicenseCatalogTest keeps the two equal): change both together (#402).
     */
    const val MARMALADE_COPYRIGHT = "Copyright (c) 2026 Maxwell Warren"

    /** The app's own two-layer licensing posture, shown at the top of the screen. */
    object POSTURE {
        const val SOURCE = "Source code — Apache-2.0. Marmalade's own source " +
            "files are licensed under the Apache License 2.0."
        const val BINARY = "App binary — GPL-3.0-or-later. The APK " +
            "compiles in espeak-ng (GPL-3.0-or-later, built from source), " +
            "so the app as distributed is a GPL combined work. Every other " +
            "piece of code and data in it is under a GPL-3.0-compatible " +
            "license (MIT, BSD, Apache-2.0, MPL-2.0, or the Unicode " +
            "license; the voice latents and audition samples, CC0-1.0 or " +
            "CC-BY-4.0), and the brand fonts are OFL-1.1. The MPL-2.0 part is " +
            "Eigen, built into ONNX Runtime; its source is at " +
            "gitlab.com/libeigen/eigen. Engine bundles you download contain " +
            "models and pronunciation data, never executable code."
        const val CORRESPONDING_SOURCE_LABEL = "Source code"
        const val CORRESPONDING_SOURCE_URL =
            "https://github.com/maxwhipw/marmalade-tts-android"
    }

    val licenses: List<License> = listOf(
        // MIT / BSD: no shared body — each component supplies its own exact
        // text with the correct copyright holder.
        License("MIT", null, "https://opensource.org/license/mit"),
        License("BSD-3-Clause", null, "https://opensource.org/license/bsd-3-clause"),
        License("Modified BSD", null, "https://open-jtalk.sourceforge.net/"),
        // Embeds Unicode, Inc.'s copyright in the body, like MIT/BSD.
        License(
            "Unicode-DFS-2016", null,
            "https://www.unicode.org/license.txt",
        ),
        // Standalone bodies with no embedded licensor copyright — shared.
        License(
            "GPL-3.0-or-later", "GPL-3.0.txt",
            "https://www.gnu.org/licenses/gpl-3.0.html",
        ),
        License(
            "Apache-2.0", "Apache-2.0.txt",
            "https://www.apache.org/licenses/LICENSE-2.0",
        ),
        License(
            "CC-BY-4.0", "CC-BY-4.0.txt",
            "https://creativecommons.org/licenses/by/4.0/legalcode.txt",
        ),
        License(
            "CC-BY-SA-4.0", "CC-BY-SA-4.0.txt",
            "https://creativecommons.org/licenses/by-sa/4.0/legalcode.txt",
        ),
        // The Sharvard voices (#175).
        License(
            "CC-BY-3.0", "CC-BY-3.0.txt",
            "https://creativecommons.org/licenses/by/3.0/legalcode.txt",
        ),
        License(
            "CC0-1.0", "CC0-1.0.txt",
            "https://creativecommons.org/publicdomain/zero/1.0/legalcode.txt",
        ),
        // OFL keeps the font's copyright notice separate from the license
        // body (the notice travels with the font files), so the body is
        // shareable like GPL/Apache and Component.copyright carries the
        // per-font attribution.
        License(
            "OFL-1.1", "OFL-1.1.txt",
            "https://openfontlicense.org",
        ),
        // Custom attribution — no standard body and no embedded copyright
        // line, so (like MIT/BSD) the component ships its own exact text.
        // Used by Pocket's Jenny voice, whose training dataset carries its
        // own short custom-attribution terms; the bundled text quotes them
        // verbatim. (The Jenny (Dioco) VITS pack used it too, until #235.)
        License(
            "Custom attribution", null,
            "https://github.com/dioco-group/jenny-tts-dataset",
        ),
        // Not one license: the notices file Microsoft publishes for the
        // third-party code statically linked into libonnxruntime.so, each
        // entry carrying its own license and holder (MIT, BSD, Apache-2.0,
        // MPL-2.0 for Eigen, …). Reproduced verbatim as one text.
        // Canon's own terms for the 波音リツ recordings (Pocket Japanese's
        // Ritsu, #172): commercial use and redistribution allowed, no credit
        // required. Verbatim summary in its per-component text.
        License(
            "Canon voice terms", null,
            "https://www.canon-voice.com/terms/",
        ),
        License(
            "Third-party notices", null,
            "https://github.com/microsoft/onnxruntime/blob/v1.26.0/ThirdPartyNotices.txt",
        ),
    )

    /**
     * Declaration order is display order. Components are grouped by
     * [Component.licenseId] in the UI, preserving this order. A hidden
     * language's components ([Component.language], #264) are left out: the app
     * neither ships nor offers them while it's hidden. Their texts stay in
     * `assets/licenses/` (a few KB) so the language comes back with one line.
     */
    val components: List<Component> = listOfNotNull<Component>(
        Component(
            key = "marmalade",
            name = "Marmalade", role = "This app", shipsIn = "APK (source)",
            licenseId = "Apache-2.0",
            copyright = listOf(MARMALADE_COPYRIGHT),
        ),
        // NOTICE.md's row and LICENSES/langdetect.md (R4 Fa L30).
        Component(
            key = "langdetect",
            name = "Language-detection table (assets/langdetect.tab)",
            role = "Picks the language of each piece of text",
            shipsIn = "APK",
            licenseId = "Apache-2.0",
            copyright = listOf(MARMALADE_COPYRIGHT),
            note = "Marmalade's own character-trigram statistics, trained on " +
                "public-domain Project Gutenberg books; it holds no text from them. " +
                "The books are listed in LICENSES/langdetect.md in the source.",
        ),
        Component(
            key = "espeak-ng",
            name = "espeak-ng", role = "Phonemizer (English / multi-language)",
            shipsIn = "APK (library and full espeak-ng-data, both built from " +
                "source); Kitten engine bundles up to v22 and Kokoro bundles " +
                "up to v23 also carry a copy of espeak-ng-data",
            licenseId = "GPL-3.0-or-later",
            // Holders and years as stated in the headers of the pinned
            // third_party/espeak-ng sources the APK compiles.
            copyright = listOf(
                "Copyright (C) 2005-2015 Jonathan Duddington",
                "Copyright (C) 2012-2021 Reece H. Dunn",
                "Copyright (C) 2018-2022 Juho Hiltunen",
                "speechPlayer: Copyright 2014 NV Access Limited",
                "and the other espeak-ng contributors (see the source file headers)",
            ),
        ),
        Component(
            key = "unicode-ucd",
            name = "Unicode Character Database (via ucd-tools)",
            role = "Unicode character tables compiled into espeak-ng",
            shipsIn = "APK (compiled in)",
            licenseId = "Unicode-DFS-2016",
            copyright = listOf("Copyright © 1991-2018 Unicode, Inc."),
            textAsset = "unicode.txt",
            note = "espeak-ng's ucd-tools library (itself GPL-3.0-or-later, " +
                "part of espeak-ng) carries tables generated from the Unicode " +
                "Character Database; espeak-ng's COPYING.UCD is reproduced " +
                "verbatim.",
        ),
        Component(
            key = "onnxruntime",
            name = "ONNX Runtime Mobile", role = "Inference runtime (direct engines)",
            shipsIn = "APK",
            licenseId = "MIT",
            copyright = listOf("Copyright (c) Microsoft Corporation"),
            textAsset = "onnxruntime.txt",
        ),
        Component(
            key = "onnxruntime-notices",
            name = "ONNX Runtime third-party notices",
            role = "Libraries statically linked into ONNX Runtime " +
                "(XNNPACK, protobuf, Abseil, FlatBuffers, Eigen, …)",
            shipsIn = "APK (inside libonnxruntime.so)",
            licenseId = "Third-party notices",
            copyright = listOf(
                "Notices as published by Microsoft with ONNX Runtime 1.26.0 " +
                    "(ThirdPartyNotices.txt) — each entry names its own holder",
            ),
            textAsset = "onnxruntime-third-party-notices.txt",
        ),
        Component(
            key = "audioseal",
            name = "AudioSeal (Meta)", role = "Audio watermark generator (marks on-device speech)",
            shipsIn = "APK",
            licenseId = "MIT",
            copyright = listOf("Copyright (c) Meta Platforms, Inc. and affiliates."),
            textAsset = "audioseal.txt",
            note = "The base generator from facebook/audioseal (Hugging Face " +
                "revision 3c19eba5), exported to ONNX by Marmalade with its " +
                "weights stored as 16-bit floats. Meta trained it on VoxPopuli " +
                "(European Parliament recordings).",
        ),
        Component(
            key = "commons-compress",
            name = "Apache Commons Compress", role = "Engine-bundle extraction",
            shipsIn = "APK",
            licenseId = "Apache-2.0",
            copyright = listOf("Copyright (c) The Apache Software Foundation"),
        ),
        Component(
            key = "commons-io",
            name = "Apache Commons IO", role = "Stream helpers used by Commons Compress",
            shipsIn = "APK",
            licenseId = "Apache-2.0",
            copyright = listOf("Copyright 2002-2024 The Apache Software Foundation"),
        ),
        Component(
            key = "commons-lang3",
            name = "Apache Commons Lang", role = "String helpers used by Commons Compress",
            shipsIn = "APK",
            licenseId = "Apache-2.0",
            copyright = listOf("Copyright 2001-2024 The Apache Software Foundation"),
        ),
        Component(
            key = "commons-codec",
            name = "Apache Commons Codec", role = "Rule tables carried by Commons Compress",
            shipsIn = "APK",
            licenseId = "Apache-2.0",
            copyright = listOf("Copyright 2002-2024 The Apache Software Foundation"),
            note = "Only its phonetic-matching rule tables ship, as Java resources; " +
                "none of its code survives the release build's shrinking.",
        ),
        Component(
            key = "readability4j",
            name = "Readability4J", role = "Reader-mode article extraction",
            shipsIn = "APK",
            licenseId = "Apache-2.0",
            copyright = listOf(
                "Copyright 2017 dankito",
                "Kotlin port of Mozilla's Readability.js — Copyright (c) 2010 " +
                    "Arc90 Inc; Copyright (c) 2010-2026 Mozilla and Contributors",
            ),
            note = "Pulls the article text out of a web page the user shared. " +
                "Upstream's own NOTICE attribution for Readability.js is " +
                "reproduced above (Apache-2.0 §4(d)).",
        ),
        Component(
            key = "slf4j",
            name = "SLF4J API", role = "Logging facade (dependency of Readability4J)",
            shipsIn = "APK",
            licenseId = "MIT",
            copyright = listOf("Copyright (c) 2004-2017 QOS.ch"),
            textAsset = "slf4j.txt",
            note = "slf4j-api 1.7.25. No logging backend ships, so it " +
                "falls back to its no-op logger.",
        ),
        Component(
            key = "jsoup",
            name = "jsoup", role = "HTML parser (reader mode)",
            shipsIn = "APK",
            licenseId = "MIT",
            copyright = listOf("Copyright (c) 2009-2026 Jonathan Hedley"),
            textAsset = "jsoup.txt",
            note = "Parses fetched article HTML for Readability4J. Declared " +
                "directly so it also replaces Readability4J's own transitive " +
                "jsoup 1.11.2, which carries CVE-2021-37714.",
        ),
        Component(
            key = "open-jtalk",
            name = "Open JTalk", role = "Japanese phonemizer frontend",
            shipsIn = "APK (compiled in)",
            licenseId = "BSD-3-Clause",
            copyright = listOf(
                "Copyright (c) 2008-2016 Nagoya Institute of Technology, " +
                    "Department of Computer Science",
            ),
            textAsset = "open-jtalk.txt",
        ),
        Component(
            key = "mecab",
            name = "MeCab", role = "Morphological analyzer (bundled with Open JTalk)",
            shipsIn = "APK (compiled in)",
            licenseId = "BSD-3-Clause",
            copyright = listOf(
                "Copyright (c) 2001-2008 Taku Kudo",
                "Copyright (c) 2004-2008 Nippon Telegraph and Telephone Corporation",
            ),
            textAsset = "mecab.txt",
        ),
        Component(
            key = "cutlet",
            name = "cutlet", role = "Japanese G2P tables (via misaki's cutlet.py)",
            shipsIn = "APK (source)",
            licenseId = "MIT",
            copyright = listOf("Copyright (c) 2020 Paul O'Leary McCann"),
            textAsset = "cutlet.txt",
            note = "misaki's cutlet.py, which the Kotlin port of the Japanese " +
                "G2P tables follows, is adapted from polm/cutlet.",
        ),
        Component(
            key = "kokoro",
            name = "Kokoro-82M", role = "Neural voice model",
            shipsIn = "Engine bundle (downloaded up to 1.3.x; 2.0.0 keeps it only for " +
                "screen-reader users who already have it, #266)",
            licenseId = "Apache-2.0",
            copyright = listOf(
                "Copyright (c) hexgrad and contributors",
                "English text encoder: Copyright (c) 2026 marmalade-tts contributors",
            ),
            note = "The shipped model is Marmalade's selectively int8-" +
                "quantized build of the ONNX export from " +
                "github.com/thewh1teagle/kokoro-onnx, as packaged for " +
                "multilingual use by k2-fsa/sherpa-onnx. The per-node " +
                "quantization-sensitivity method follows Adrian Lyjak's " +
                "Kokoro quantization write-up (adrianlyjak.com). From " +
                "download v26 the model is cut into parts so it can " +
                "stream, its text encoder (ALBERT) is stored mostly as " +
                "8-bit integers, and English text is read by a smaller " +
                "encoder Marmalade trained to give the same output, on " +
                "public-domain and CC0 text. 1.3.x offered 6 of the " +
                "model's 53 voices; 2.0.0 offers none.",
        ),
        Component(
            key = "kokoro-de",
            name = "Thorsten-Voice/Kokoro (German fine-tune)",
            role = "Neural voice model (German)",
            shipsIn = "Engine bundle (downloaded up to 1.3.x; 2.0.0 keeps it only for " +
                "screen-reader users who already have it, #266)",
            licenseId = "Apache-2.0",
            copyright = listOf(
                "Copyright (c) Thorsten Müller (Thorsten-Voice)",
                "Base model: Copyright (c) hexgrad and contributors",
            ),
            note = "A German fine-tune of hexgrad/Kokoro-82M, released by the " +
                "Thorsten-Voice project under Apache-2.0 \"consistent with the " +
                "base Kokoro-82M model and the CC0-licensed Thorsten-Voice " +
                "dataset used for fine-tuning\". The shipped model.onnx is " +
                "Marmalade's static-QDQ int8 build of the k2-fsa/sherpa-onnx " +
                "ONNX export of that checkpoint. From download v28 the model " +
                "is cut into parts so it can stream, and its text encoder " +
                "(ALBERT) is stored mostly as 8-bit integers.",
        ),
        Component(
            key = "misaki-cutlet",
            name = "misaki / cutlet (Kotlin port)",
            role = "Japanese G2P tables", shipsIn = "APK (source)",
            licenseId = "Apache-2.0",
            copyright = listOf(
                "Kotlin port: Copyright (c) 2026 marmalade-tts contributors",
                "Ported from misaki's cutlet.py — Copyright (c) hexgrad (Apache-2.0)",
                "cutlet.py adapted from polm/cutlet — Copyright (c) 2020 " +
                    "Paul O'Leary McCann (MIT)",
            ),
            note = "Clean-room port — no upstream code copied; only the " +
                "algorithm and mapping tables are reimplemented.",
        ),
        Component(
            key = "misaki-de",
            name = "misaki (German G2P and text normalizer port)",
            role = "German text normalization and phonemization tables", shipsIn = "APK (source)",
            licenseId = "Apache-2.0",
            copyright = listOf(
                "Kotlin port: Copyright (c) 2026 marmalade-tts contributors",
                "Ported from semidark/misaki, a fork of hexgrad/misaki (Apache-2.0)",
                "Override lexicon originates from kikiri-tts PR #28 (author dida-80b)",
            ),
            note = "Clean-room Kotlin port of the German DEG2P pipeline (text " +
                "normalizer + pronunciation-override lexicon): the normalizer " +
                "spells out numbers, dates and the like for Pocket German, and " +
                "the whole pipeline drives the espeak-de path of the native " +
                "German Kokoro engine — no upstream code copied, only the " +
                "algorithm and tables.",
        ),
        Component(
            key = "kittentts",
            name = "KittenTTS (nano)", role = "Neural voice model",
            shipsIn = "Engine bundle (built into the APK up to 1.3.x; 2.0.0 " +
                "keeps it only for screen-reader users who already have it, #266)",
            licenseId = "Apache-2.0",
            copyright = listOf(
                "Copyright (c) KittenML contributors",
                "Replacement text encoder: Copyright (c) 2026 marmalade-tts contributors",
            ),
            note = "Modified: the model is cut into two graphs " +
                "so it can stream, with the vocoder's normalization layers " +
                "replaced by fixed per-voice values computed from the model " +
                "itself. Its text encoder (ALBERT) is replaced by a smaller one " +
                "Marmalade trained to give the same output, on public-domain " +
                "and CC0 text; Kitten's other weights are unchanged.",
        ),
        Component(
            key = "vits-chaowen",
            name = "Chaowen — Mandarin VITS voice pack",
            role = "Neural voice model (Mandarin)",
            shipsIn = "Voice pack (downloaded); $AUDITION_SAMPLES",
            licenseId = "MIT",
            copyright = listOf(
                "Model weights: Copyright (c) 2022 Michael Hansen (rhasspy/piper-voices)",
                "Training data — chaowen, OHF-Voice/voice-datasets " +
                    "(https://github.com/OHF-Voice/voice-datasets), CC0",
            ),
            textAsset = "piper-voices.txt",
            note = "Piper's zh_CN chaowen voice, unmodified, run by the app's " +
                "own VITS engine with its own pinyin front end. Fine-tuned " +
                "from a base model trained on Hi-Fi TTS (next entry).",
            language = "zh",
        ),
        Component(
            key = "hifi-tts",
            name = "Hi-Fi TTS (NVIDIA)",
            role = "Training data of the Chaowen voice's base model",
            shipsIn = "Not shipped (training data)",
            licenseId = "CC-BY-4.0",
            copyright = listOf(
                "Hi-Fi TTS — NVIDIA; Bakhturina et al., \"Hi-Fi Multi-Speaker " +
                    "English TTS Dataset\" (arXiv:2104.01497); audio from LibriVox " +
                    "(https://openslr.org/109/)",
            ),
            language = "zh",
        ),
        Component(
            key = "pinyin-zh",
            name = "pinyin-zh (Mandarin pinyin dictionary)",
            role = "Han→pinyin table (Chaowen voice)",
            shipsIn = "Voice pack (downloaded)",
            licenseId = "CC-BY-SA-4.0",
            copyright = listOf(
                "Characters: mozillazg/pinyin-data — Copyright (c) 2016 mozillazg (MIT), " +
                    "from the Unicode Unihan database — Copyright (c) 1991-2026 Unicode, Inc.",
                "Phrases: mozillazg/phrase-pinyin-data — Copyright (c) 2017 mozillazg (MIT); " +
                    "may derive in part from CC-CEDICT — (c) MDBG, cc-cedict.org",
            ),
            note = "Merged and modified (numbered tones, overrides) and treated " +
                "as share-alike CC-BY-SA-4.0 as a precaution: the origin of the " +
                "phrase data is unproven. The source licences are reproduced " +
                "in the voice pack's PROVENANCE.md.",
            language = "zh",
        ),
        Component(
            key = "pocket-weights",
            name = "Pocket TTS (Kyutai) — model weights",
            role = "Neural voice models (English, French, Spanish, Portuguese, Italian, Dutch; German fine-tuned, next entry)",
            shipsIn = "Engine bundle",
            licenseId = "CC-BY-4.0",
            copyright = listOf(
                "\"Pocket TTS\" by Kyutai (https://huggingface.co/kyutai/pocket-tts)",
            ),
            note = "Converted to ONNX; the main transformer is quantized to " +
                "8-bit integers. The model code is MIT (next entry).",
        ),
        Component(
            key = "pocket-de-weights",
            name = "Pocket TTS German (Kyutai, fine-tuned by Marmalade) — model weights",
            role = "Neural voice model (German)",
            shipsIn = "Engine bundle",
            licenseId = "CC-BY-4.0",
            copyright = listOf(
                "\"Pocket TTS\" by Kyutai (https://huggingface.co/kyutai/pocket-tts)",
                "Fine-tuned by Marmalade on Thorsten-Voice recordings by Thorsten Müller (CC0, " +
                    "https://huggingface.co/datasets/Thorsten-Voice/TV-44kHz-Full)",
                "and CML-TTS German (Oliveira et al., 2023, CC BY 4.0, https://github.com/freds0/CML-TTS-Dataset)",
            ),
            note = "Converted to ONNX; the main transformer is quantized to 8-bit integers.",
        ),
        Component(
            key = "pocket-model",
            name = "Pocket TTS (Kyutai) — model code", role = "Inference design of the voice model",
            shipsIn = "Engine bundle",
            licenseId = "MIT",
            copyright = listOf("Copyright (c) Kyutai"),
            textAsset = "pocket.txt",
        ),
        Component(
            key = "pocket-small-weights",
            name = "Small Pocket (Kyutai) — model weights",
            role = "Small English neural voice model (F-Droid build, developer mode only)",
            shipsIn = "Engine bundle",
            licenseId = "CC-BY-4.0",
            copyright = listOf(
                "\"Pocket TTS\" by Kyutai (https://huggingface.co/kyutai/pocket-tts)",
            ),
            note = "Kyutai's english_7m_2026-10 model from " +
                "kyutai/pocket-tts-without-voice-cloning (revision a7056f50), " +
                "converted to ONNX. The model code is MIT (previous entry).",
        ),
        Component(
            key = "pocket-voices-ccby",
            name = "Pocket TTS voice Alba (CC-BY-4.0)", role = "Reference voice prompt",
            shipsIn = POCKET_VOICE_SHIPS_IN,
            licenseId = "CC-BY-4.0",
            copyright = listOf("\"Alba MacKenna\" — Kyutai (alba)") + voiceNoticeLines("alba"),
            note = "Bundles before the shared voice set (#175) also carried three CSTR VCTK " +
                "voices (azelma, eponine, fantine), no longer offered since #160 and dropped from " +
                "the rebuilt bundles.",
        ),
        // Withheld in 2.0.0 (#274), as FM44's line below: the entry comes back
        // with the voice, its text asset kept for that (#307 M6).
        Component(
            key = "pocket-voice-jenny",
            name = "Pocket TTS voice Jenny (Dioco)", role = "Reference voice prompt",
            shipsIn = "Engine bundle",
            licenseId = "Custom attribution",
            copyright = listOf(
                "jenny-tts-dataset: Copyright (c) Jenny / dioco-group " +
                    "(https://github.com/dioco-group/jenny-tts-dataset)",
            ),
            textAsset = "pocket-jenny.txt",
            note = "A 17-second reference cut from the dataset's recordings. " +
                "The dataset's attribution term requires the voice be called " +
                "\"Jenny\", and where practical \"Jenny (Dioco)\": the voice " +
                "is named Jenny and credited \"Jenny (Dioco)\" in the voice " +
                "pickers. Commercial use is permitted.",
        ).takeIf { shipped("jenny") },
        Component(
            key = "pocket-hi-weights",
            name = "Pocket TTS Hindi (Saryps Labs) — model weights",
            role = "Neural voice model (Hindi)",
            shipsIn = "Engine bundle",
            licenseId = "CC-BY-4.0",
            copyright = listOf(
                "Pocket TTS Hindi by Saryps Labs, based on Kyutai Pocket TTS and trained with AI4Bharat " +
                    "IndicVoices and Kathbath data (https://huggingface.co/saryps-labs/pocket-tts-hindi)",
                "Mimi codec: \"Pocket TTS\" by Kyutai (https://huggingface.co/kyutai/pocket-tts)",
            ),
            note = "Converted to ONNX from the released weights; the main transformer's " +
                "feed-forward layers are quantized to 8-bit integers, as Saryps Labs ships them.",
            language = "hi",
        ),
        Component(
            key = "pocket-ja-weights",
            name = "Pocket TTS Japanese (takuma104, fine-tuned by Marmalade) — model weights",
            role = "Neural voice model (Japanese)",
            shipsIn = "Engine bundle",
            licenseId = "CC-BY-4.0",
            copyright = listOf(
                "Pocket TTS Japanese by takuma104 (https://huggingface.co/takuma104/pocket-tts-ja-cc)",
                "Based on \"Pocket TTS\" by Kyutai (https://huggingface.co/kyutai/pocket-tts)",
                "Fine-tuned by Marmalade on 黄琴まひろ・黄琴海月・黄琴影 ITA/MANAコーパス読み上げ音声 " +
                    "(れぷりかどーる, CV.黄鏡博人; CC BY 4.0), 松風 ITA/MANAコーパス読み上げ音声 (CC BY), " +
                    "FM44 CORPUS by f-matano44 (https://gitlab.com/f-matano44/fm44-corpus; CC BY 4.0), " +
                    "波音リツ (カノン) ITAコーパス読み上げ音声",
                "and 声：ルナイトネイル(ITAコーパス) (https://runaitoneiru.fanbox.cc/posts/3786422), " +
                    "with the base model's own voices reading public-domain Aozora Bunko (青空文庫) texts",
            ),
            note = "Converted to ONNX from the released weights, including its fine-tuned Mimi " +
                "decoder; the main transformer is quantized to 8-bit integers.",
        ),
        Component(
            key = "pocket-hi-voices",
            name = "Pocket TTS Hindi voices (CC-BY-4.0)", role = "Reference voice prompts",
            shipsIn = "Engine bundle",
            licenseId = "CC-BY-4.0",
            copyright = listOf(
                "Rasa — AI4Bharat, IIT Madras (https://huggingface.co/datasets/ai4bharat/Rasa): " +
                    "the Hindi female and male voice artists",
                "Indic Tiny TTS: Hindi — Sulabh Katiyar (https://huggingface.co/sulabhkatiyar/indic-tiny-tts-hindi): " +
                    "the reference clips are its published samples of the two Rasa voices",
            ),
            note = "Voices: Rasa Female, Rasa Male.",
            language = "hi",
        ),
        Component(
            key = "pocket-ja-voices-ccby",
            name = "Pocket TTS Japanese voices (CC-BY-4.0)", role = "Reference voice prompts",
            shipsIn = POCKET_VOICE_SHIPS_IN,
            licenseId = "CC-BY-4.0",
            copyright = listOfNotNull(
                "黄琴まひろ・黄琴影 MANAコーパス読み上げ音声 (CV.黄鏡博人, れぷりかどーる, " +
                    "https://replicadoll.studio.site/) (Mahiro, Ei)",
                "黄琴海月 ITAコーパス読み上げ音声 (CV.黄鏡博人, れぷりかどーる, " +
                    "https://replicadoll.studio.site/) (Kurage)",
                // Withheld in 2.0.0 (#274: not cleared yet); the line comes back with the voice.
                "FM44 CORPUS by f-matano44 (https://gitlab.com/f-matano44/fm44-corpus) (FM44)".takeIf { shipped("fm44") },
                // Held out of 2.0.0 (#385, Max's final listening pass); the line comes back with the voice.
                "松風 MANAコーパス読み上げ音声 (Matsukaze): CC BY, version not stated, taken as 4.0".takeIf { shipped("matsukaze") },
            ) + voiceNoticeLines(*listOf("kurage", "mahiro", "ei", "fm44", "matsukaze").filter(::shipped).toTypedArray()),
            note = "Each reference joins published readings, 11–14 seconds: " +
                (if (shipped("matsukaze")) "Mahiro's, Ei's and Matsukaze's" else "Mahiro's and Ei's") + " five or six of the " +
                "MANA corpus's SETSUZOKU lines, levelled to -19 LUFS; Kurage's two ITA corpus recitation lines, not levelled.",
        ),
        // Withheld in 2.0.0 (#274), as Jenny above (#307 M6).
        Component(
            key = "pocket-ja-voice-ritsu",
            name = "Pocket TTS Japanese voice Ritsu", role = "Reference voice prompt",
            shipsIn = "Engine bundle",
            licenseId = "Canon voice terms",
            copyright = listOf("波音リツ — カノン (https://www.canon-voice.com/)"),
            textAsset = "pocket-ritsu.txt",
            note = "Commercial use and redistribution allowed; no credit required, given anyway.",
        ).takeIf { shipped("ritsu") },
        Component(
            key = "openjtalk-dict",
            name = "open_jtalk dictionary", role = "Japanese MeCab dictionary",
            shipsIn = "Engine bundle",
            licenseId = "Modified BSD",
            copyright = listOf(
                "Copyright (c) 2009 Nara Institute of Science and Technology (NAIST)",
                "Copyright (c) 2011-2017 The UniDic Consortium",
                "Copyright (c) 2008-2016 Nagoya Institute of Technology",
            ),
            textAsset = "openjtalk-dict.txt",
        ),
        Component(
            key = "lexicon-zh",
            name = "lexicon-zh (Mandarin G2P table)",
            role = "Han→IPA Mandarin lexicon (Kokoro Chinese)",
            shipsIn = "Engine bundle",
            licenseId = "CC-BY-SA-4.0",
            copyright = listOf(
                "Phrase pinyin data may derive in part from CC-CEDICT — (c) MDBG, cc-cedict.org",
                "Table generated via misaki + pypinyin (MIT)",
            ),
            note = "Treated as share-alike CC-BY-SA-4.0 as a precaution: the origin of pypinyin's phrase data is unproven.",
        ),
        Component(
            key = "androidx",
            name = "AndroidX / Compose / Kotlin / Hilt / Room", role = "App framework",
            shipsIn = "APK",
            licenseId = "Apache-2.0",
            copyright = listOf(
                "Copyright (c) The Android Open Source Project, JetBrains, and Google",
            ),
            note = "Includes their transitive dependencies (Okio, Guava, " +
                "javax.inject / jakarta.inject — all Apache-2.0; plus " +
                "the jsr305 annotations (BSD)).",
        ),
        Component(
            key = "material-icons",
            name = "Material Design icons and Material Symbols", role = "UI icons",
            shipsIn = "APK",
            licenseId = "Apache-2.0",
            copyright = listOf(
                "Material Design icons by Google " +
                    "(https://github.com/google/material-design-icons)",
            ),
            note = "Drawn in the app from Material's path data: bug_report, " +
                "description, shield, translate and file_download as published; volume_up and cloud adapted; " +
                "the reader's voice button is Material Symbols Rounded record_voice_over.",
        ),
        Component(
            key = "manrope",
            name = "Manrope", role = "Brand font (body / headings)",
            shipsIn = "APK",
            licenseId = "OFL-1.1",
            copyright = listOf(
                "Copyright 2019 The Manrope Project Authors " +
                    "(https://github.com/sharanda/manrope)",
            ),
        ),
        Component(
            key = "momo-trust-display",
            name = "Momo Trust Display", role = "Brand font (wordmark)",
            shipsIn = "APK",
            licenseId = "OFL-1.1",
            copyright = listOf(
                "Copyright 2024 The Momo Trust Project Authors " +
                    "(https://github.com/typeassociates/MomoTrustDisplay)",
            ),
        ),
    ).filter { it.language !in HiddenLanguages.CODES } + sharedVoiceComponents()

    /**
     * The shared Pocket voices (#175, [SharedVoices]): one entry per licence,
     * each recording's attribution line naming the voices it gives, then each
     * voice's public source and the change made to its clip
     * ([voiceNoticeLines], #203). Jenny keeps her own entry above (bespoke
     * terms), as Ritsu does, each shown only while the voice ships; Alba and
     * #172's voices are written by hand above too, with the same generated
     * source lines. Withheld voices (#274:
     * the ones Max hasn't cleared) ship no latent and get no line; a licence
     * none of the shipped voices has gets no entry. LICENSES/pocket-voices.md
     * has the per-voice table.
     */
    private fun sharedVoiceComponents(): List<Component> =
        SharedVoices.all.filter { shipped(it.key) && it.licenseId != null && it.licenseId != "Custom attribution" }
            .groupBy { it.licenseId!! }
            .map { (licenseId, voices) ->
                Component(
                    key = "pocket-shared-voices-${licenseId.lowercase()}",
                    name = "Pocket TTS shared voices ($licenseId)",
                    role = "Reference voice prompts",
                    shipsIn = POCKET_VOICE_SHIPS_IN,
                    licenseId = licenseId,
                    copyright = voices.groupBy { it.attribution!! }.map { (who, vs) ->
                        "$who (${vs.joinToString(", ") { creditName(it) }})"
                    } + voiceNoticeLines(*voices.map { it.key }.toTypedArray()),
                    note = POCKET_VOICE_NOTE,
                )
            }

    /**
     * The audition samples (#204, [VoiceSampleSet]): a short clip of each
     * offered voice saying its preview line, synthesised by the app from that
     * voice. Each voice's own entry lists them, under the voice's licence and
     * credit, rather than a separate list.
     */
    private const val AUDITION_SAMPLES = "APK (an audition sample of each voice)"

    /** Where a Pocket voice reaches the phone since #203. */
    private const val POCKET_VOICE_SHIPS_IN =
        "APK (each voice's latent, and its audition samples); engine downloads before v35 (each voice's embedding)"

    private const val POCKET_VOICE_NOTE =
        "The app carries each voice as a latent, computed from the recording by Pocket's Mimi " +
            "encoder; each Pocket language turns it into that language's voice embedding. A latent " +
            "or embedding decodes back to a recognisable copy of the recording, so it is under the " +
            "recording's licence."

    /** False for a withheld voice ([VoiceLibraryData.withheld], #274): no latent of it ships, so it gets no credit. */
    private fun shipped(key: String): Boolean = key !in VoiceLibraryData.withheld

    /** One line per voice: its public source, then the change made to its clip when there is one to note (#203). */
    private fun voiceNoticeLines(vararg keys: String): List<String> = keys.map { key ->
        val voice = SharedVoices.byKey(key)
        val notice = checkNotNull(VoiceLibraryData.notices[key]) { "no notice for Pocket voice $key" }
        "${voice?.let(::creditName) ?: key}: source ${notice.source}" + (notice.change?.let { ". $it" } ?: "")
    }

    /**
     * A voice's name in the credits (#381, Max's q3): the name its recording was published under,
     * then the name the app shows when that differs beyond letter case, "Sp46 (shown as Toby)".
     * pocket-voices.md writes the same (`sync_library.py` `credit_name`).
     */
    internal fun creditName(voice: SharedVoice): String =
        if (voice.displayName.equals(voice.publishedName, ignoreCase = true)) voice.publishedName
        else "${voice.publishedName} (shown as ${voice.displayName})"

    /** Look up a [License] by id, or null if unknown. */
    fun licenseFor(id: String): License? = licenses.firstOrNull { it.id == id }

    /** Look up a [Component] by its [Component.key], or null if unknown. */
    fun componentFor(key: String): Component? = components.firstOrNull { it.key == key }

    /**
     * Components grouped by license, preserving [licenses] declaration order
     * for the groups and [components] order within each group. Only licenses
     * that actually have components are returned.
     */
    fun groupedByLicense(): List<Pair<License, List<Component>>> =
        licenses.mapNotNull { license ->
            val members = components.filter { it.licenseId == license.id }
            if (members.isEmpty()) null else license to members
        }
}
