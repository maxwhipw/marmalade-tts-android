package app.marmalade.tts.lang

import java.util.Locale

/** Where a language in the user's list came from (#155). */
enum class LanguageSource {
    /** The app's own language or the system language list; its tag says "System language". */
    PHONE,

    /** An enabled keyboard's language (an input-method subtype with mode "keyboard"). */
    KEYBOARD,

    /** Added by the user in "Languages you speak". */
    ADDED,
}

/**
 * What Android says about the user's languages, read fresh on each use
 * ([UserLanguageRepository.signals]); tests build their own.
 *
 * @property app       The app's own language (Settings → Apps → app → Language), if set.
 * @property system    The phone's system language list, in its order.
 * @property keyboards The languages of the enabled keyboards.
 */
data class LanguageSignals(
    val app: List<Locale> = emptyList(),
    val system: List<Locale> = emptyList(),
    val keyboards: List<Locale> = emptyList(),
)

/**
 * The user's own edits to "Languages you speak", stored in this app's
 * DataStore (per app, Max 2026-11-07).
 *
 * @property added    Language codes ([UserLanguages.code]) the user added, in the order added.
 * @property unticked Codes the user unticked, from the phone or added.
 */
data class LanguageChoices(
    val added: List<String> = emptyList(),
    val unticked: Set<String> = emptySet(),
)

/**
 * One row of "Languages you speak".
 *
 * @property code    [UserLanguages.code]: the key rows, choices and engines match on.
 * @property locale  The first signal's locale for it (`de-AT`, `en-GB`), kept
 *                   for its region: setup's voice step leads with it.
 * @property sources Where it came from; [LanguageSource.ADDED] alone means the user added it.
 * @property onlyTicked The one ticked row, which can't be unticked: the engine
 *                   lists need a language (as STT's screen, 2026-11-07).
 */
data class UserLanguage(
    val code: String,
    val locale: Locale,
    val sources: Set<LanguageSource>,
    val ticked: Boolean,
    val onlyTicked: Boolean = false,
) {
    /**
     * Unticking is allowed for a language the user added and, by
     * [UserLanguages.PHONE_LANGUAGES_CAN_BE_UNTICKED], one from the phone;
     * never for the last ticked language ([onlyTicked]).
     */
    val canUntick: Boolean
        get() = !onlyTicked && (LanguageSource.ADDED in sources || UserLanguages.PHONE_LANGUAGES_CAN_BE_UNTICKED)

    /** Unticking removes it: only a language the user added that nothing on the phone lists. */
    val removable: Boolean
        get() = sources == setOf(LanguageSource.ADDED)
}

/**
 * The user's languages: the shared rule with the STT app (#155; agent-wiki
 * `projects/marmalade-user-languages.md`, section 1). Pure logic; the
 * Android reads are in [UserLanguageRepository].
 *
 * Signals, in order: the app's own language, the whole system language
 * list, the enabled keyboards' languages, then the languages the user
 * added. Keyboards are one signal among several (Max, 2026-11-07).
 * Matching is on the primary language ([code]): `de-AT` is `de`, legacy
 * `iw`/`in`/`ji` are `he`/`id`/`yi`, and Cantonese (`yue`, `zh-HK`,
 * `zh-MO`) is not Mandarin (`zh`, `zh-CN`, `zh-TW`). An empty result is
 * English.
 */
object UserLanguages {

    /**
     * Max's Q3 (2026-11-07): a language from the phone (system list or
     * keyboard) can be unticked. Built as "yes" and kept to this one switch
     * in case he flips it; false makes those rows' checkboxes read-only.
     */
    const val PHONE_LANGUAGES_CAN_BE_UNTICKED = true

    private val LEGACY = mapOf("iw" to "he", "in" to "id", "ji" to "yi")

    /** The primary language [locale] counts as: `de` for `de-AT`, `yue` for `zh-HK`. */
    fun code(locale: Locale): String {
        val language = locale.language.lowercase(Locale.ROOT)
        val normalised = LEGACY[language] ?: language
        return if (normalised == "zh" && locale.country in CANTONESE_REGIONS) "yue" else normalised
    }

    /** [code] of a BCP-47 tag (`pt-BR` → `pt`). */
    fun code(tag: String): String = code(Locale.forLanguageTag(tag))

    /**
     * An enabled keyboard's language, from its input-method subtype's
     * `languageTag`, else its old `locale` string; null when neither names
     * one (#159). Keyboards fill these in loosely: an empty tag with only
     * `en_US`, `Locale.toString`'s script form `sr__#Latn`, underscores in
     * the tag, odd case. Junk that parses (AOSP's no-language `zz`) is
     * dropped by [isLanguage].
     */
    fun keyboardLocale(languageTag: String, legacyLocale: String): Locale? =
        sequenceOf(languageTag, legacyLocale).map(::looseLocale).firstOrNull { it.language.isNotEmpty() }

    /** `en_US`, `sr__#Latn`, `zh_TW_#Hant` or a BCP-47 tag, as a [Locale]. */
    private fun looseLocale(raw: String): Locale {
        val parts = raw.trim().substringBefore('#').split('_', '-').filter { it.isNotEmpty() }
        val script = raw.substringAfter('#', "").substringBefore('_').takeIf { it.length == 4 && it.all(Char::isLetter) }
        return Locale.forLanguageTag((parts.take(1) + listOfNotNull(script) + parts.drop(1)).joinToString("-"))
    }

    /**
     * Whether [locale] names a language a row can show (#159). Not: `und`,
     * the ISO codes for no language (`zxx`, `mul`, `mis`), AOSP's
     * no-language keyboard `zz`, Developer options' pseudo-locales
     * (`en-XA`, `ar-XB`), or anything with no name, such as a script-only
     * tag that `Locale` reads as a language (`Latn`) or a private-use code
     * (`qaa`). A row never shows a bare code; the user can still tick the
     * language by hand.
     */
    fun isLanguage(locale: Locale): Boolean {
        val code = code(locale)
        if (code.isEmpty() || code in NOT_LANGUAGES || locale.country in PSEUDO_REGIONS) return false
        val name = Locale.forLanguageTag(code).getDisplayLanguage(Locale.ENGLISH)
        return name.isNotBlank() && !name.equals(code, ignoreCase = true)
    }

    /** Every row of "Languages you speak", ticked or not, in the rule's order. */
    fun rows(signals: LanguageSignals, choices: LanguageChoices): List<UserLanguage> {
        val found = LinkedHashMap<String, Pair<Locale, MutableSet<LanguageSource>>>()
        fun add(locale: Locale, source: LanguageSource) {
            if (!isLanguage(locale)) return
            found.getOrPut(code(locale)) { locale to mutableSetOf() }.second += source
        }
        signals.app.forEach { add(it, LanguageSource.PHONE) }
        signals.system.forEach { add(it, LanguageSource.PHONE) }
        signals.keyboards.forEach { add(it, LanguageSource.KEYBOARD) }
        choices.added.forEach { add(Locale.forLanguageTag(it), LanguageSource.ADDED) }
        val rows = found.map { (code, entry) ->
            val (locale, sources) = entry
            val row = UserLanguage(code, locale, sources, ticked = true)
            row.copy(ticked = code !in choices.unticked || !row.canUntick)
        }
        return if (rows.count { it.ticked } == 1) rows.map { it.copy(onlyTicked = it.ticked) } else rows
    }

    /** The user's languages: the ticked rows' locales, in order; English when none. */
    fun of(signals: LanguageSignals, choices: LanguageChoices): List<Locale> =
        rows(signals, choices).filter { it.ticked }.map { it.locale }.ifEmpty { listOf(Locale.ENGLISH) }

    /** [choices] with [code] added (and ticked). */
    fun add(choices: LanguageChoices, code: String): LanguageChoices = LanguageChoices(
        added = if (code in choices.added) choices.added else choices.added + code,
        unticked = choices.unticked - code,
    )

    /** [choices] with what the user added as [code] removed. */
    fun remove(choices: LanguageChoices, code: String): LanguageChoices =
        LanguageChoices(choices.added - code, choices.unticked - code)

    /** [choices] with [code] ticked or unticked. */
    fun setTicked(choices: LanguageChoices, code: String, ticked: Boolean): LanguageChoices =
        choices.copy(unticked = if (ticked) choices.unticked - code else choices.unticked + code)

    /**
     * The tick box of "Languages you speak" (#155, design C2): ticking a
     * language that isn't one of the rows adds it, unticking one the user
     * added removes it ([UserLanguage.removable]), and any other row is
     * ticked or unticked. A row that can't be unticked
     * ([UserLanguage.canUntick], the last ticked language among them)
     * ignores an untick.
     */
    fun tick(signals: LanguageSignals, choices: LanguageChoices, code: String, ticked: Boolean): LanguageChoices {
        val row = rows(signals, choices).firstOrNull { it.code == code }
        return when {
            row == null -> if (ticked) add(choices, code) else choices
            !ticked && !row.canUntick -> choices
            !ticked && row.removable -> remove(choices, code)
            else -> setTicked(choices, code, ticked)
        }
    }

    private val CANTONESE_REGIONS = setOf("HK", "MO")

    private val NOT_LANGUAGES = setOf("und", "zxx", "mul", "mis", "zz")

    /** Android's pseudo-locales (`LocaleList.isPseudoLocale`): en-XA, ar-XB. */
    private val PSEUDO_REGIONS = setOf("XA", "XB")
}
