package app.marmalade.tts.data.db

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import app.marmalade.tts.data.CloudApiVoiceCatalog
import app.marmalade.tts.lang.LangDetector

// -----------------------------------------------------------------------------
// Data flow
// -----------------------------------------------------------------------------
//   AliasScreen / AliasViewModel
//     │
//     ├── reads:  VoiceAliasDao.getAll() ──► Flow<List<VoiceAlias>>
//     │             ▲
//     │             │
//     │           Room (table `voice_alias`)
//     │
//     └── writes: VoiceAliasDao.upsert(alias) / delete(name)
//                   ▲
//                   │
//                 AliasViewModel.save(...) — after validating
//                 the user-typed name against [VoiceAlias.NAME_REGEX].
//
//   SpeakViewModel.applyAlias(id)
//     │
//     ▼
//   VoiceAliasDao.findById(id) ──► VoiceAlias
//     │
//     └─► SettingsRepository.setDefaultVoiceId(voiceId)
//         + in-memory speed / effect state on SpeakViewModel.
// -----------------------------------------------------------------------------

/**
 * A user-saved bundle of `engine + voice + speed + effect` under a
 * friendly name. Mirrors the CLI's `aliases:` config block (see README
 * → "Voice aliases / personas") so a `narrator` on the phone behaves
 * the same way as `marmalade-tts narrator "..."` on the desktop.
 *
 * Identity is [id], an opaque UUID assigned once at creation and never
 * shown. [name] is display only and free to change.
 *
 * It was the other way round until db v10, and that was the source of a
 * family of bugs: renaming an alias meant deleting one row and inserting
 * another, so every `app_alias_mapping.aliasName`, every other alias's
 * fallback pointer, and the primary-alias setting were all left naming a
 * row that no longer existed. The user saw their per-app routing vanish
 * while the picker still insisted those apps were "routed by" the old
 * name. Nothing about a display string should be load-bearing.
 *
 * @property id            Opaque, immutable, never displayed. Generated
 *                         by [newId] at creation.
 * @property name          Display label, e.g. `"narrator"`. Mutable.
 *                         Must satisfy [NAME_REGEX]; validate at the call
 *                         site via [isValidName] before constructing.
 * @property engine        Matches `EngineDescriptor.name` (e.g. `"pocket-tts-en-v2026_04"`).
 *                         Stored as a string rather than a foreign key so
 *                         engines coming and going in the catalog don't
 *                         break stored aliases.
 * @property voiceId       Matches [VoiceMeta.id], e.g. `"pocket-tts-en-v2026_04:alba"`.
 * @property speed         Playback speed multiplier, clamped 0.5f..2.0f
 *                         in the editor UI.
 * @property effectPreset  Name of the `EffectPreset` enum value, e.g.
 *                         `"NONE"`, `"CAVE"`. Stored as a string so the
 *                         enum can grow without a schema migration.
 *                         Default `"NONE"`.
 * @property createdAt     Epoch ms — used only for stable list ordering
 *                         in the UI.
 */
@Entity(
    tableName = "voice_alias",
    // Names stay unique — the editor's collision check relies on it and a
    // duplicate would make the picker ambiguous. It is a constraint on a
    // column now, not on identity.
    indices = [Index(value = ["name"], unique = true)],
)
data class VoiceAlias(
    @PrimaryKey val id: String,
    val name: String,
    val engine: String,
    val voiceId: String,
    val speed: Float,
    val effectPreset: String,
    val createdAt: Long,
    /**
     * Language code to phonemize with (e.g. `"en-us"`). Null means the
     * voice's own language. No engine phonemizes with it since #235
     * (Kitten read it through espeak, Kokoro until #209), and the editor
     * saves null; an older row keeps what it had.
     *
     * The literal `"auto"` (`LangDetector.AUTO`) is a third state:
     * detect each utterance's language from its text; system TTS then
     * hands a non-English utterance to an installed voice of that language. The column is free-form TEXT, so the sentinel needed
     * no migration.
     *
     * Added in db v5 (alpha.10.L).
     *
     * A cloud alias keeps its one language here instead (#319, Max
     * 2026-12-03 22:00: one language per alias): read and write it only
     * through [cloudLanguage] and [withLanguage], and engines get
     * [readingLanguage], so the column can be renamed in one place.
     */
    val phonemizationLanguage: String? = null,
    /**
     * Reference to an [Effect] row's id (e.g. `"builtin:cave"` or a custom
     * effect's id). Null means "no effect" (dry). Replaces [effectPreset] as
     * the source of truth: db v7 back-fills it from the old preset string
     * (CAVE→builtin:cave, etc.; NONE→null). [effectPreset] is retained for the
     * back-fill and is otherwise unused going forward.
     *
     * Added in db v6→v7 (E-D).
     */
    val effectId: String? = null,
    /**
     * [id] of another alias to speak with when this one's voice can't be
     * reached. Null means "no fallback — fail". Rows written before v1.1
     * may hold the alias's name instead; the router tolerates both.
     *
     * Only meaningful for cloud voices, which are the one thing in the app
     * that can simply stop working: a dead network used to mean an error
     * and silence, which for an engine backing a screen reader is the worst
     * possible outcome. The editor offers this only for cloud voices. Null is
     * "Automatic": an on-device alias or voice that speaks the text's
     * language takes over without the user configuring anything, as it does
     * when the picked one doesn't speak it (#319,
     * [app.marmalade.tts.service.SpeakerResolver]).
     *
     * Not a foreign key, matching [AppAliasMapping.aliasName]: if the
     * referenced alias is deleted the reference lingers harmlessly and the
     * router falls through to its normal resolution.
     *
     * Added in db v8→v9.
     */
    val fallbackAliasId: String? = null,
    /**
     * UNUSED since #232: the Expressiveness slider's value (Pocket's sampling
     * temperature), which up to 1.3.x set how lively an alias sounded. Each
     * Pocket voice is now locked to one temperature
     * ([app.marmalade.tts.engine.pocket.PocketTemperature]), so nothing reads
     * this and the editor saves null. The column stays (no migration), so a
     * downgrade keeps working.
     *
     * Added in db v11→v12.
     */
    val expressiveness: Float? = null,
    /**
     * Silence added after each sentence, in ms: one of the
     * [app.marmalade.tts.data.SentencePause] stops (0 = Natural, the voice's
     * own pauses). Paragraph breaks get 1.5× as much. Ignored for cloud
     * voices ([app.marmalade.tts.data.SentencePause.appliesTo]).
     *
     * Added in db v12→v13; existing aliases read 0.
     */
    @ColumnInfo(defaultValue = "0")
    val sentencePauseMs: Int = 0,
) {
    private val isCloud: Boolean get() = CloudApiVoiceCatalog.parseVoiceId(voiceId) != null

    /**
     * A cloud alias's one language (ISO-639-1), null when it has none yet
     * (a row from before one language per alias, #319) or it isn't a cloud
     * alias: an on-device alias speaks its voice's language. Stored in
     * [phonemizationLanguage].
     */
    val cloudLanguage: String?
        get() = phonemizationLanguage?.takeIf { isCloud && it != LangDetector.AUTO }?.substringBefore('-')?.lowercase()

    /** This cloud alias speaking [language] ([cloudLanguage]). */
    fun withLanguage(language: String): VoiceAlias = copy(phonemizationLanguage = language)

    /**
     * The [phonemizationLanguage] engines and text rules get: never a cloud
     * alias's [cloudLanguage], which only decides who speaks. Cloud voices
     * keep the rules they had before one language per alias.
     */
    val readingLanguage: String? get() = phonemizationLanguage.takeUnless { isCloud }

    companion object {
        /** A fresh opaque id. Only creation calls this; renames never do. */
        fun newId(): String = java.util.UUID.randomUUID().toString()

        /**
         * Allowed alias names: letters (any case, incl. unicode), digits,
         * spaces, dashes, underscores, and apostrophes. 1–50 chars after
         * trimming. Leading/trailing whitespace is stripped at validate
         * time, so `"  Max Warren  "` ends up as `"Max Warren"`.
         *
         * Originally restricted to lower-case-only no-spaces tokens for
         * supposed CLI round-trip parity. Relaxed because users (rightly)
         * want to name personas after people, with capitals and spaces.
         * Since db v10 the name is not an identifier at all, so the only
         * job left for this rule is keeping labels sane and unambiguous.
         */
        const val MAX_NAME_LENGTH: Int = 50

        /** True iff [candidate] (after trimming) is a syntactically valid alias name. */
        fun isValidName(candidate: String): Boolean {
            val trimmed = candidate.trim()
            if (trimmed.isEmpty() || trimmed.length > MAX_NAME_LENGTH) return false
            return trimmed.all {
                // The middle dot: a cloud alias's copy for another language, "Nova · German" (#319).
                // Combining marks: Hindi and other scripts write letters with them, as a
                // copy named on such a phone does ("Nova · जर्मन", #325 review L1).
                it.isLetterOrDigit() || it == ' ' || it == '-' || it == '_' || it == '\'' || it == '·' ||
                    Character.getType(it) == Character.NON_SPACING_MARK.toInt() ||
                    Character.getType(it) == Character.COMBINING_SPACING_MARK.toInt()
            }
        }

        /** Minimum / maximum speed multipliers allowed by the editor UI. */
        const val MIN_SPEED: Float = 0.5f
        const val MAX_SPEED: Float = 2.0f

        /**
         * Static fallback threshold for the speed-up perf warning, used only
         * when we have no RTF signal for the engine at all — no measured
         * rolling RTF and no probe prediction (see
         * [app.marmalade.tts.perf.SpeedPerfWarning]). With a signal, the
         * warning is decided per engine-on-this-device instead.
         *
         * 1.35 not 1.30: the alias slider's 0.1 detents land near-but-not-on
         * round values, so the guard sits just above the 1.3 label and belongs
         * to the 1.4+ steps.
         */
        const val SPEED_PERF_WARNING_THRESHOLD: Float = 1.35f
    }
}
