package app.marmalade.tts.install

import app.marmalade.tts.BuildConfig
import app.marmalade.tts.data.HiddenLanguages
import app.marmalade.tts.data.VoiceCredit
import app.marmalade.tts.lang.UserLanguages

// -----------------------------------------------------------------------------
// Data flow
// -----------------------------------------------------------------------------
//   VoicePackCatalog.all  ──►  VoicePack (id, engine, language, archive)
//     │                             │
//     │                             ├── EngineCatalog: the pack-based engine's
//     │                             │   descriptor borrows the DEFAULT pack's
//     │                             │   archive + sizes, so the Engines-tab
//     │                             │   card shows a real download size and
//     │                             │   "Install" installs that pack.
//     │                             │
//     │                             ├── EngineInstaller.installPack(packId) →
//     │                             │   GET → sha256 → tar extract → atomic
//     │                             │   rename into
//     │                             │   engines/<engine>/packs/<packId>/
//     │                             │
//     │                             └── VitsVoiceCatalog: one VoiceMeta row per
//     │                                 PackVoice (a pack contributes one voice
//     │                                 per speaker), seeded into Room like
//     │                                 every other engine's static voice list.
//     ▼
//   engines/vits-marmalade-v1/packs/<packId>/{model.onnx, model.onnx.json, …}
//     │
//     └── VitsDirectEngine loads the pack's ONNX + config on demand.
// -----------------------------------------------------------------------------

/**
 * One downloadable voice pack for a pack-based engine.
 *
 * A pack is entirely self-contained: a single VITS `model.onnx` plus its
 * `model.onnx.json` config (sample rate, inference scales, phoneme→id map), a MODEL_CARD and a PROVENANCE.md. Nothing about the
 * voice is hardcoded in the app — the engine reads it out of the config —
 * so shipping a new language is a catalog entry plus a release asset, no
 * code change.
 *
 * Why packs at all (vs one monolithic engine archive like Kokoro's): a
 * Piper-class VITS checkpoint is per-voice, ~20 MB. Bundling all languages
 * into one archive would mean a multi-hundred-MB download to get the one
 * voice a user actually speaks.
 *
 * @property id            Stable pack identifier. Doubles as the on-disk
 *                         directory name under `engines/<engine>/packs/`
 *                         and as the voice key in a `<engine>:<packId>`
 *                         voice id, so it must never change once shipped.
 * @property engine        [EngineDescriptor.name] this pack belongs to.
 * @property languageCode  BCP-47 code of the voice (e.g. `"uk-UA"`). The
 *                         pack config carries the same language in Piper's
 *                         underscore form (`uk_UA`); this is the app-facing
 *                         spelling used by `VoiceMeta.languageCode`.
 * @property displayName   User-facing voice label, e.g. "Lada (Ukrainian)".
 * @property qualityTier   Upstream checkpoint quality tier, verbatim from
 *                         the voice's config (`x_low`, `low`, `medium`,
 *                         `high`). Diagnostic/label only — it does not
 *                         change how the pack is run. NOT the user-facing
 *                         grade: it describes the training recipe, not how
 *                         the result sounds. See [quality].
 * @property quality       User-facing audio-quality grade, shown wherever the
 *                         pack or one of its voices is offered. A listening
 *                         judgement owned by Max — see [QualityGrade]; agents
 *                         must not change a pack's grade.
 * @property sampleRate    The checkpoint's `audio.sample_rate`, copied here
 *                         for the catalog's `VoiceMeta` row (the picker and
 *                         the system-TTS negotiation read it before any pack
 *                         is loaded). The pack config stays the authority at
 *                         synthesis time. Upstream ships 16 kHz for the
 *                         `x_low`/`low` tiers and 22.05 kHz for
 *                         `medium`/`high`, so this is per-pack, not
 *                         per-engine.
 * @property gender        `"male"` / `"female"` when the corpus documents the
 *                         speaker's gender, else null. Never inferred from a
 *                         name or from the audio — see each pack's
 *                         `PROVENANCE.md`. Ignored when [speakers] is
 *                         non-empty (each speaker carries its own).
 * @property speakers      Empty for a single-speaker checkpoint, which
 *                         contributes exactly one voice keyed by the bare
 *                         pack id. For a multi-speaker checkpoint, one entry
 *                         per speaker the catalog exposes — see [PackSpeaker]
 *                         and [voices].
 * @property archive       Downloadable tar.gz, verified by sha256 exactly
 *                         like an engine archive.
 * @property installedSizeBytes Sum of the extracted file sizes; drives the
 *                         determinate extraction progress bar.
 * @property licenseNotice Repo-relative path to the long-form third-party
 *                         notice covering this pack's weights + training
 *                         data.
 * @property released      Whether this pack is exposed to ordinary (non-
 *                         developer) users. Only the packs Max has signed off
 *                         are `true`; everything staged-but-unreviewed stays
 *                         `false` and is visible only in developer-engines
 *                         mode, exactly like a [EngineDescriptor.developerOnly]
 *                         engine. Gating happens at the user-facing surfaces
 *                         (the engine card's pack summary, the pack-management
 *                         section, the voice picker); routing and disk
 *                         verification still see every installed pack, so an
 *                         already-installed unreleased pack keeps working. The
 *                         v1.1 policy (Max, 2026-09-22) is ship-only-reviewed:
 *                         the Ukrainian grapheme pack is quality-held, and
 *                         only Chinese "Chaowen" is released. (The Norwegian
 *                         NVCC pack left the catalog in #160; Jenny and the
 *                         espeak-mode test packs in #235: see
 *                         [app.marmalade.tts.data.VitsVoiceCatalog.retiredVoices].)
 */
data class VoicePack(
    val id: String,
    val engine: String,
    val languageCode: String,
    val displayName: String,
    val qualityTier: String,
    val quality: QualityGrade,
    val sampleRate: Int,
    val gender: String?,
    val archive: EngineArchive,
    val installedSizeBytes: Long,
    val licenseNotice: String,
    val released: Boolean = false,
    val speakers: List<PackSpeaker> = emptyList(),
    /**
     * The picker's credit line for every voice in the pack (#37): the
     * corpus and the licence of its recordings. Every shipped pack sets one
     * (`VoiceCreditsTest`); the CC BY packs must name their source.
     */
    val credit: VoiceCredit? = null,
) {
    init {
        require(id.isNotBlank()) { "voice pack id must not be blank" }
        require(sampleRate > 0) { "voice pack $id has non-positive sampleRate ($sampleRate)" }
        // The id is a directory name and a voice-id segment — a separator in
        // it would either escape the packs dir or split the voice id wrong.
        require(!id.contains('/') && !id.contains(':')) {
            "voice pack id '$id' must not contain '/' or ':'"
        }
        // '#' separates the pack id from the speaker index in a voice key.
        require(!id.contains(SPEAKER_SEPARATOR)) {
            "voice pack id '$id' must not contain '$SPEAKER_SEPARATOR'"
        }
        require(archive.url.isNotBlank()) { "voice pack $id has no archive url" }
        require(archive.sizeBytes > 0L) { "voice pack $id has zero-size archive" }
        require(installedSizeBytes > 0L) { "voice pack $id has zero installed size" }
        require(speakers.map { it.sid }.distinct().size == speakers.size) {
            "voice pack $id declares a duplicate speaker sid"
        }
    }

    /**
     * Every selectable voice this pack contributes, in declaration order.
     *
     * A single-speaker pack yields one voice whose key is the bare pack id
     * (`zh-chaowen-medium`), the form the first packs shipped with. A multi-speaker pack
     * yields one voice per declared speaker, keyed `<packId>#<sid>`.
     */
    val voices: List<PackVoice> = if (speakers.isEmpty()) {
        listOf(
            PackVoice(
                packId = id,
                voiceKey = id,
                sid = 0,
                displayName = displayName,
                languageCode = languageCode,
                sampleRate = sampleRate,
                gender = gender,
                quality = quality,
            ),
        )
    } else {
        speakers.map { speaker ->
            PackVoice(
                packId = id,
                voiceKey = "$id$SPEAKER_SEPARATOR${speaker.sid}",
                sid = speaker.sid,
                displayName = speaker.displayName,
                languageCode = languageCode,
                sampleRate = sampleRate,
                gender = speaker.gender,
                quality = quality,
            )
        }
    }

    companion object {
        /** Separates a pack id from a speaker index in a voice key. */
        const val SPEAKER_SEPARATOR: Char = '#'
    }
}

/**
 * One speaker of a multi-speaker checkpoint, as the catalog declares it.
 *
 * @property sid         The model's own speaker index, taken from the
 *                       checkpoint's `speaker_id_map` — never guessed from the
 *                       order the names appear in. Fed to the graph's `sid`
 *                       input verbatim.
 * @property displayName Curated, user-facing. The upstream keys are corpus
 *                       identifiers (`lada`, `ISSAI_KazakhTTS2_F3`) and are not
 *                       shown to anyone.
 * @property gender      `"male"` / `"female"` where the corpus documents it
 *                       (these keys encode it), else null.
 */
data class PackSpeaker(
    val sid: Int,
    val displayName: String,
    val gender: String? = null,
) {
    init {
        require(sid >= 0) { "speaker sid must not be negative ($sid)" }
        require(displayName.isNotBlank()) { "speaker $sid has a blank displayName" }
    }
}

/**
 * One selectable voice: a (pack, speaker) pair flattened into the shape the
 * voice catalog and the engine both want.
 *
 * @property voiceKey The second half of the app's `<engine>:<voiceKey>` voice
 *                    id — the bare pack id for a single-speaker pack,
 *                    `<packId>#<sid>` for one speaker of a multi-speaker pack.
 * @property quality  The owning pack's grade, copied down so a voice row can
 *                    show it without a second lookup. Per-pack, not per
 *                    speaker: one checkpoint, one corpus, one recording setup.
 */
data class PackVoice(
    val packId: String,
    val voiceKey: String,
    val sid: Int,
    val displayName: String,
    val languageCode: String,
    val sampleRate: Int,
    val gender: String?,
    val quality: QualityGrade,
)

/**
 * Static catalog of downloadable voice packs.
 *
 * Every pack's weights are MIT (`rhasspy/piper-voices`) and every corpus
 * behind them is permissive with commercial use stated by the rights holder
 * (Apache-2.0 or CC0). Inference runs entirely on Marmalade's own direct-ORT
 * VITS path, so no Piper runtime code is used or shipped. The espeak-mode
 * packs (English Jenny (Dioco); the developer-only Ukrainian Lada, four
 * Icelandic Talrómur voices, Swedish NST and Kazakh ISSAI) went with espeak
 * in #235. Per-pack provenance is
 * audited in the `PROVENANCE.md` shipped inside each tarball and summarised in
 * `LICENSES/vits-marmalade.md`.
 *
 * **The [QualityGrade] grades in here are provisional** until Max's ear-lab
 * pass recalibrates them, and they are his to set either way: they are a
 * listening judgement about the source audio, not something derivable from the
 * checkpoint metadata. Never "fix" a grade to match a pack's [qualityTier].
 *
 * **Attribution.** Chaowen's base model was trained on Hi-Fi TTS (CC BY 4.0).
 * The notice lives in `LICENSES/vits-marmalade.md` and in `CREDITS.md`, which
 * is the repo's home for required voice-data attribution. Adding another
 * attribution-bearing corpus means editing both.
 */
object VoicePackCatalog {

    /**
     * Engine name of the direct-ORT VITS engine. Spelled here rather than
     * referenced from [app.marmalade.tts.engine.vits.VitsDirectEngine] so the
     * install package doesn't depend on the engine package (the installer is
     * unit-tested without an Android `Context`). `VoicePackCatalogTest` pins
     * the two spellings together.
     */
    const val VITS_MARMALADE_ENGINE: String = "vits-marmalade-v1"

    /** Repo-relative long-form notice covering every VITS Marmalade pack. */
    const val VITS_MARMALADE_LICENSE_NOTICE: String = "LICENSES/vits-marmalade.md"

    /**
     * Where every pack tarball is published. Kept as one constant so a release
     * bump is a single edit and no pack can silently point at an older tag.
     */
    private const val PACK_RELEASE_BASE_URL: String =
        "https://github.com/maxwhipw/marmalade-tts-android-engines/releases/download/v24"

    /** `<packId>.tar.gz` at [PACK_RELEASE_BASE_URL], rooted at `<packId>/`. */
    private fun packArchive(packId: String, sha256: String, sizeBytes: Long) = EngineArchive(
        url = "$PACK_RELEASE_BASE_URL/$packId.tar.gz",
        sha256 = sha256,
        sizeBytes = sizeBytes,
        archiveRoot = "$packId/",
    )

    /**
     * Ukrainian **ukrainian_tts** pack, 22.05 kHz `medium` tier, **3 speakers**
     * — and the first **grapheme** pack: its config says
     * `phoneme_type: "text"`, so the engine feeds the model characters (see
     * [app.marmalade.tts.engine.vits.VitsPhonemeIds]); no espeak, which is why
     * it stayed when the espeak-mode packs left (#235), the smaller `x_low`
     * Lada of the same corpus family (egorsmkv, Apache-2.0) among them.
     *
     * The upstream model card misattributes the training data to
     * OHF-Voice/voice-datasets, which has no Ukrainian entry; the real source
     * is `egorsmkv/ukrainian-tts-datasets` (verified 2026-09-13, recorded in
     * the pack's `PROVENANCE.md`). The GPLv3 `robinhad/ukrainian-tts` project
     * does **not** attach: that is a separate ESPnet codebase and this VITS
     * checkpoint was trained from scratch on the datasets.
     */
    val UK_UKRAINIAN_TTS_MEDIUM: VoicePack = VoicePack(
        id = "uk-ukrainian_tts-medium",
        engine = VITS_MARMALADE_ENGINE,
        languageCode = "uk-UA",
        displayName = "Ukrainian (ukrainian_tts)",
        qualityTier = "medium",
        quality = QualityGrade.GOOD,
        sampleRate = 22_050,
        gender = null,
        archive = packArchive(
            packId = "uk-ukrainian_tts-medium",
            sha256 = "00b28714d7a665121d47e499416ae108a4407154512d5887b29b839406d2af4d",
            sizeBytes = 71_144_912L,
        ),
        installedSizeBytes = 76_739_354L,
        licenseNotice = VITS_MARMALADE_LICENSE_NOTICE,
        credit = VoiceCredit(source = "Yehor Smoliakov", license = "Apache 2.0"),
        // speaker_id_map: {"lada": 0, "mykyta": 1, "tetiana": 2}. Genders are
        // null: the corpus documents the speakers' names but not their gender,
        // and guessing from a given name is exactly what this field doesn't do.
        speakers = listOf(
            PackSpeaker(sid = 0, displayName = "Lada (Ukrainian)"),
            PackSpeaker(sid = 1, displayName = "Mykyta (Ukrainian)"),
            PackSpeaker(sid = 2, displayName = "Tetiana (Ukrainian)"),
        ),
    )

    /**
     * Mandarin (zh_CN), single speaker "chaowen" (超文), 22.05 kHz `medium`
     * tier, and the first **pinyin** pack (`phoneme_type: "pinyin"`): the
     * engine reads Han text through
     * [app.marmalade.tts.engine.vits.MandarinPinyin] with the pack's own
     * `pinyin-zh.txt` dictionary, no espeak (#173).
     *
     * Replaces Kokoro's Mandarin (Max, 2026-11-10: Kokoro goes, in every
     * language, even for lower-quality substitutes). Weights MIT
     * (rhasspy/piper-voices, pinned to revision `cf910fb5`, the one fine-tuned
     * from the en_US hifi_tts_92 base; earlier ones used a non-commercial
     * base); data CC0 from OHF-Voice/voice-datasets, contributed for TTS
     * (consent tier B). The base's data is Hi-Fi TTS (CC BY 4.0, credited in
     * `LICENSES/vits-marmalade.md`). The dictionary is labelled CC BY-SA 4.0
     * as a precaution. The corpus documents no gender. The grade is
     * provisional until Max's listening check.
     */
    val ZH_CHAOWEN_MEDIUM: VoicePack = VoicePack(
        id = "zh-chaowen-medium",
        engine = VITS_MARMALADE_ENGINE,
        languageCode = "zh-CN",
        displayName = "Chaowen (Chinese)",
        qualityTier = "medium",
        quality = QualityGrade.BASIC,
        sampleRate = 22_050,
        gender = null,
        archive = packArchive(
            packId = "zh-chaowen-medium",
            sha256 = "ac01a59f5c75e44cb3bc836257cbc8578983e60c6a12c461363c1d2c8232d088",
            sizeBytes = 58_963_216L,
        ),
        installedSizeBytes = 64_865_249L,
        licenseNotice = VITS_MARMALADE_LICENSE_NOTICE,
        credit = VoiceCredit(source = "OHF voice-datasets", license = "CC0"),
        released = true,
    )

    /** Every voice pack the app knows how to install. Read-only. */
    val all: List<VoicePack> = listOf(
        UK_UKRAINIAN_TTS_MEDIUM,
        ZH_CHAOWEN_MEDIUM,
    )

    /**
     * Languages whose installed VITS pack is the first choice for text in
     * that language, ahead of Pocket and Kokoro
     * ([app.marmalade.tts.service.TtsLocales.defaultVoiceFor]): language
     * (ISO-639-1) → pack id. Mandarin's is chaowen (#173), while Chinese
     * isn't hidden ([HiddenLanguages], #264).
     */
    val PREFERRED_PACK: Map<String, String> =
        mapOf("zh" to ZH_CHAOWEN_MEDIUM.id).filterValues { !HiddenLanguages.hidesPack(it) }

    /**
     * The released pack of [engineName] that speaks [language] (a
     * [UserLanguages.code]: `zh`, `yue` for Cantonese), first in catalog
     * order, or null. What installing the engine for a language fetches.
     */
    fun packFor(engineName: String, language: String): VoicePack? =
        releasedForEngine(engineName).firstOrNull { UserLanguages.code(it.languageCode) == language }

    /** Lookup by [VoicePack.id]. Null for unknown packs. */
    fun byId(id: String): VoicePack? = all.firstOrNull { it.id == id }

    /** Packs belonging to [engineName], in catalog (display) order. */
    fun forEngine(engineName: String): List<VoicePack> = all.filter { it.engine == engineName }

    /**
     * Packs of [engineName] that are exposed to ordinary users — [forEngine]
     * filtered to [VoicePack.released], minus a hidden language's pack
     * ([HiddenLanguages], #264). This is what the user-facing pack lists and
     * counts derive from; developer-engines mode uses [listedForEngine] to
     * see every staged pack. Routing and disk verification never use this —
     * they must resolve any installed pack, released or not.
     */
    fun releasedForEngine(engineName: String): List<VoicePack> =
        listedForEngine(engineName).filter { it.released }

    /**
     * Every pack of [engineName] any list may show, staged ones included
     * (developer mode): [forEngine] minus a hidden language's pack
     * ([HiddenLanguages], #264), which no list shows, developer mode included.
     */
    fun listedForEngine(engineName: String): List<VoicePack> =
        forEngine(engineName).filter { !HiddenLanguages.hidesPack(it.id) }

    /**
     * Whether user-facing lists include unreleased packs (and their voices):
     * only in developer mode, and never in the Play [flavor] — even there —
     * so the Play build only ever offers what its store listing covers. The
     * same rule [EngineCatalog.visibleTo] applies to fdroidOnly engines.
     */
    fun showsUnreleased(
        showDeveloper: Boolean,
        flavor: String = BuildConfig.FLAVOR,
    ): Boolean = showDeveloper && flavor != "play"

    /**
     * Every selectable voice of [engineName]'s packs, pack order then declared
     * speaker order. This — not [forEngine] — is the voice list: a
     * multi-speaker pack contributes several voices.
     */
    fun voicesForEngine(engineName: String): List<PackVoice> =
        forEngine(engineName).flatMap { it.voices }

    /**
     * Resolve a voice key (`<packId>` or `<packId>#<sid>`) to its voice.
     * Null when no pack of [engineName] declares it — which the engine turns
     * into a hard failure rather than substituting another speaker.
     */
    fun voiceByKey(engineName: String, voiceKey: String): PackVoice? =
        voicesForEngine(engineName).firstOrNull { it.voiceKey == voiceKey }

    /**
     * The pack installed when the user taps Install on the engine card
     * itself (rather than picking a language). Null if the engine has no
     * packs at all.
     *
     * The first RELEASED pack, not merely the first catalog pack: installing
     * the user-visible engine must fetch a pack the user is actually allowed to
     * see (Chaowen since #235; Jenny (Dioco) before), never a staged
     * developer-only one. With none released (#264: Chaowen hidden), the first
     * pack not of a hidden language, which only F-Droid developer mode lists
     * the engine for; then the first catalog pack, as the engine descriptor
     * requires a default pack.
     */
    fun defaultPackFor(engineName: String): VoicePack? =
        releasedForEngine(engineName).firstOrNull() ?: listedForEngine(engineName).firstOrNull()
            ?: forEngine(engineName).firstOrNull()
}
