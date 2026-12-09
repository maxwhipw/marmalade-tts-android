package app.marmalade.tts.data

import app.marmalade.tts.data.db.VoiceAlias
import app.marmalade.tts.install.VoicePackCatalog

/**
 * What the settings store about primary aliases (#319).
 *
 * @property byLanguage language (ISO-639-1) → alias id, as the user chose or
 *   [PrimaryAliases.settled] wrote it; null until something did.
 * @property legacyId   the one primary of 1.3.x and of 2.0.0 test builds
 *   before #319 (`primary_alias_id`); gone once [byLanguage] is written.
 * @property oneLanguage every cloud alias has been given one language
 *   ([PrimaryAliasRepository.ensureOneLanguage], Max 2026-12-03 22:00).
 */
data class PrimaryPointers(
    val byLanguage: Map<String, String>? = null,
    val legacyId: String? = null,
    val oneLanguage: Boolean = false,
)

/**
 * Each language's primary alias (#319, Max 2026-12-02 and 2026-12-03),
 * computed from the stored [PrimaryPointers] and what is on the phone now.
 *
 * Nothing has to be repaired when an alias is deleted or its voice goes away:
 * the next working alias of the language is simply the answer, and a voice
 * that comes back gets its place back.
 *
 * @property byLanguage language → its primary. It can be an alias with no
 *   voice, when the language has no alias that works.
 * @property replaced   language → the alias the user's pointer names, when it
 *   has no working voice and [byLanguage] holds another one for it: the
 *   "is speaking for" notice names it (#302).
 * @property ordered    every alias in the order the Aliases page shows.
 * @property home       the phone's language, or English when no voice knows it.
 * @property phoneLanguages the phone's languages in its order, [home] first:
 *   who stands in for a language with no voice is looked for in this order (#370).
 */
data class PrimaryAliases(
    val byLanguage: Map<String, VoiceAlias>,
    val replaced: Map<String, VoiceAlias>,
    val ordered: List<VoiceAlias>,
    val home: String,
    val phoneLanguages: List<String> = listOf(home),
) {
    /**
     * The alias for what carries no language (Speak's opening alias, an
     * in-app read with no text language): the phone language's primary, else
     * English's, else the first in the list.
     */
    val main: VoiceAlias?
        get() = byLanguage[home] ?: byLanguage["en"]
            ?: ordered.firstOrNull { alias -> byLanguage.values.any { it.id == alias.id } }

    /** The languages [aliasId] is the primary of, sorted. */
    fun languagesOf(aliasId: String): List<String> = byLanguage.filterValues { it.id == aliasId }.keys.sorted()

    /** The primaries' ids. */
    val ids: Set<String> = byLanguage.values.mapTo(HashSet()) { it.id }

    companion object {
        val NONE = PrimaryAliases(emptyMap(), emptyMap(), emptyList(), "en")

        /**
         * @param aliases       every alias, oldest first (the DAO's order).
         * @param routedIds     aliases an app is routed to.
         * @param languageOf    an alias's language; null only for a cloud alias
         *   from before one language per alias, which the update reads as
         *   multilingual.
         * @param works         whether its voice can speak here ([emptyVoiceOf]).
         * @param userLanguages the languages a cloud voice taken over from
         *   before #319 stays primary for; asked only then.
         * @param phoneLanguages the phone's languages in its order ([PrimaryAliases.phoneLanguages]).
         */
        suspend fun of(
            pointers: PrimaryPointers,
            aliases: List<VoiceAlias>,
            routedIds: Set<String>,
            home: String,
            languageOf: (VoiceAlias) -> String?,
            works: (VoiceAlias) -> Boolean,
            userLanguages: suspend () -> Set<String>,
            phoneLanguages: List<String> = listOf(home),
        ): PrimaryAliases {
            val byPage = aliasCardOrder(aliases, emptySet(), routedIds)
            val onDevice = byPage.filterNot(::isCloud)
            val stored = validPointers(pointers, aliases, home, languageOf, userLanguages)
            val byLanguage = sortedMapOf<String, VoiceAlias>()
            val replaced = HashMap<String, VoiceAlias>()
            for (language in stored.keys + onDevice.mapNotNull(languageOf)) {
                val pointed = stored[language]
                // Never a cloud voice by itself: only the user's own pointer
                // sends text to a provider (Max 2026-09-28).
                // A grace user's Siwis alias that is another language's primary isn't French's too.
                val own = onDevice.filter { alias ->
                    languageOf(alias) == language && (alias.voiceId != ScreenReaderGrace.SIWIS || stored.values.none { it.id == alias.id })
                }
                val next = if (pointed != null && works(pointed)) null else own.firstOrNull(works)
                if (next != null && pointed != null) replaced[language] = pointed
                (next ?: pointed ?: own.firstOrNull())?.let { byLanguage[language] = it }
            }
            val ids = byLanguage.values.mapTo(HashSet()) { it.id }
            return PrimaryAliases(byLanguage, replaced, aliasCardOrder(aliases, ids, routedIds), home, (listOf(home) + phoneLanguages).distinct())
        }

        /**
         * The pointers to store: every one that still holds, plus each
         * language's working primary that has none, so a later alias or app
         * route can't take its place.
         */
        suspend fun settled(
            pointers: PrimaryPointers,
            now: PrimaryAliases,
            languageOf: (VoiceAlias) -> String?,
            works: (VoiceAlias) -> Boolean,
            userLanguages: suspend () -> Set<String>,
        ): PrimaryPointers {
            val stored = validPointers(pointers, now.ordered, now.home, languageOf, userLanguages).mapValues { it.value.id }
            val byLanguage = now.byLanguage.filterValues(works).mapValues { it.value.id } + stored
            return PrimaryPointers(byLanguage, oneLanguage = pointers.oneLanguage)
        }

        /**
         * The stored pointers that hold: the alias exists and its voice speaks
         * the language (an alias moved to another language's voice is no
         * pointer). Before #319's key was written: the old single primary, an
         * on-device one for its own language, a multilingual cloud one (before
         * one language per alias) for all of the user's. A cloud alias is
         * never taken by itself: only the user's own save or switch makes it
         * a primary (Max 2026-12-03).
         */
        private suspend fun validPointers(
            pointers: PrimaryPointers,
            aliases: List<VoiceAlias>,
            home: String,
            languageOf: (VoiceAlias) -> String?,
            userLanguages: suspend () -> Set<String>,
        ): Map<String, VoiceAlias> {
            val byId = aliases.associateBy { it.id }
            val held = pointers.byLanguage.orEmpty().mapNotNull { (language, id) ->
                byId[id]?.takeIf { alias -> languageOf(alias).let { it == null || it == language } || isSiwisOf(alias, language) }?.let { language to it }
            }.toMap()
            if (held.isNotEmpty()) return held
            val single = byId[pointers.legacyId.takeIf { pointers.byLanguage == null }] ?: return emptyMap()
            val languages = languageOf(single)?.let(::setOf) ?: userLanguages().ifEmpty { setOf(home) }
            return languages.associateWith { single }
        }

        /**
         * A screen-reader grace user's alias that start-up moved from a Kokoro
         * voice of [language] to Siwis, who reads it: still that language's
         * primary (its pointer was written before the move).
         */
        private fun isSiwisOf(alias: VoiceAlias, language: String) =
            alias.voiceId == ScreenReaderGrace.SIWIS && language in ScreenReaderGrace.SIWIS_LANGUAGES

        /**
         * The language (ISO-639-1) of on-device voice [voiceId] (a live id,
         * [liveVoiceId]), from its id alone: no catalog row needed, so a first
         * start reads it right before the rows are seeded. Null: not a voice
         * this build knows. Siwis counts as French, her own.
         */
        fun onDeviceLanguageOf(voiceId: String): String? {
            val engine = voiceId.substringBefore(':')
            return when {
                PocketLanguages.byEngine(engine) != null -> PocketLanguages.byEngine(engine)?.code
                PocketLanguages.isPocket(engine) || engine == SmallPocket.ENGINE || engine == KittenDirectVoiceCatalog.ENGINE -> "en"
                engine == VitsVoiceCatalog.ENGINE -> VitsVoiceCatalog.packIdOf(voiceId)?.let(VoicePackCatalog::byId)?.languageCode
                voiceId == ScreenReaderGrace.SIWIS -> "fr"
                engine == KokoroGermanVoiceCatalog.ENGINE -> "de"
                else -> null
            }?.substringBefore('-')
        }

        fun isCloud(alias: VoiceAlias): Boolean = CloudApiVoiceCatalog.parseVoiceId(alias.voiceId) != null
    }
}

/**
 * The Aliases page's order: the primaries first, then aliases that route at
 * least one app, then the unrouted ones. [primaryIds] and [routedIds] are
 * alias ids (#296). The DAO's createdAt order breaks ties inside each group
 * (sortedWith is stable), so promoting or routing an alias moves it without
 * reshuffling its neighbours. "First in the list" (#319) is this order.
 */
fun aliasCardOrder(aliases: List<VoiceAlias>, primaryIds: Set<String>, routedIds: Set<String>): List<VoiceAlias> =
    aliases.sortedWith(compareBy({ it.id !in primaryIds }, { it.id !in routedIds }))
