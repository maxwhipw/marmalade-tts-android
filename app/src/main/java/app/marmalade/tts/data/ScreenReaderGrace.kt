package app.marmalade.tts.data

import android.accessibilityservice.AccessibilityServiceInfo
import android.content.ComponentName
import android.content.Context
import android.os.LocaleList
import android.provider.Settings
import android.util.Log
import android.view.accessibility.AccessibilityManager
import app.marmalade.tts.data.db.VoiceMeta
import app.marmalade.tts.engine.EngineRegistry
import app.marmalade.tts.engine.pocket.PocketVoiceFiles
import app.marmalade.tts.lang.LangDetector
import app.marmalade.tts.service.MarmaladeTtsService
import app.marmalade.tts.service.NoVoiceLine
import app.marmalade.tts.service.SpeechNotices
import app.marmalade.tts.service.TtsLocales
import java.io.File
import kotlinx.coroutines.delay
import java.util.Locale

/**
 * The 2.0.0 grace period for screen-reader users (#266, Max 2026-11-27).
 *
 * 2.0.0 removes Kitten and Kokoro (#235, #209), and everyone else moves to
 * Pocket at the update ([allRetirements]). A screen-reader user who speaks
 * with one of them and has no Pocket engine for that voice's language would
 * otherwise lose speech at the update. For them, and only them, the voices
 * they already use keep working until they switch, with a spoken warning
 * every 10 minutes ([GraceWarning]). Nobody can newly get Kitten or Kokoro:
 * neither is in any catalog, picker or download list. The release after 2.0.1
 * removes all of this.
 *
 * **Decision point.** Start-up ([updateAtStart]), every start while one of
 * the engines is on disk (Max, 2026-12-05, #342): after Kitten Mini's
 * aliases move onto Kitten's ids and before any retirement or file deletion
 * runs. With a screen reader on ([SpeechNotices.screenReaderOn]: TalkBack or
 * any other that explores by touch, not Select to Speak; one that is turned
 * on but not connected yet is waited for, [settledScreenReaderOn]) it keeps the
 * Kitten/Kokoro voices an alias, the default voice or system TTS for one of
 * the phone's languages names ([decide]; an unset default is 1.3.x's Bella,
 * [defaultVoiceAtUpdate], and a kept one is then stored, since 2.0.0's unset
 * default is Pocket's; system TTS: [systemVoices]). With none, nothing new is
 * kept, so at the update the engines' files go and the upgrade notice asks
 * for the new engine. A screen reader turned off later doesn't end a kept
 * voice; one turned on later keeps what is still on disk.
 *
 * **Storage.** [STATE_FILE] in `filesDir`, one kept voice id per line. No
 * file: not decided yet (the first start of 2.0.0 hasn't got there). An
 * empty file: decided, no grace (or it ended). A file is read synchronously
 * by the per-request paths ([isKept]: system TTS, the in-app resolver), the
 * same way they already stat engine files ([canSpeakOnDisk]).
 *
 * **Kokoro speaks only as Siwis** (#267, Max 2026-11-27). Of Kokoro's
 * voices only `ff_siwis` has recorded-for-TTS consent (the CC BY SIWIS
 * corpus); every other one is a copy Max's 2026-11-10 ruling bars. So a
 * kept Kokoro voice is kept as [SIWIS] ([graceVoiceFor]): start-up moves
 * the aliases and default voice on it there ([Start.moves]), and no other
 * Kokoro voice is ever kept, advertised or spoken ([isKept]). Siwis is
 * French; she reads the phone's language with Kokoro's phonemizer for it
 * when Kokoro has one ([SIWIS_LANGUAGES], [siwisPhonemization]): accented,
 * but not French phonemes for English words. Kitten users keep Kitten.
 * She is the grace period's bridge only, never a voice to pick
 * ([SIWIS_CLEARED]: Max, 2026-11-27); with that switch off, Kokoro takes no
 * part and only Kitten and Thorsten are kept.
 *
 * **End.** A kept voice ends once its replacement is installed: a Pocket
 * engine that speaks for the language it served ([replacementSpeaks], Max
 * 2026-12-05: "keep the old engines until a replacement engine is
 * installed, then delete"). From then on requests speak its retirement
 * ([isKept] is false), and the next start drops it, as it drops a kept
 * voice nothing names any more; once none is left the normal retirements
 * apply and [RetiredEngineFiles] deletes the engines' files and espeak-ng's
 * data ([protectedEngines] is then empty). An alias Siwis stands in for
 * ends on its own, when its own language's Pocket speaks (#359,
 * [siwisStandInEnds]), and goes where its old voice retires for everyone.
 */
object ScreenReaderGrace {

    // ---- The lab's open questions (docs/design/a11y-grace-lab.html) ------
    // One switch each; the default is the lab's recommendation. Max decides.

    /** The warning on any app's speech (true), or only on the screen reader's own requests (lab `caller`). */
    const val WARN_ON_ANY_CALLER = true

    /** How long the warning must have played to count as heard (lab `cutoff`; ~3 s recommended). */
    const val HEARD_AFTER_MS = 3_000L

    /** No warning while a call rings or is active (lab `urgent`; recommended). */
    const val SKIP_DURING_CALLS = true

    /** The English warning where the voice's language has no translation (lab `language`). */
    const val ENGLISH_WHERE_UNTRANSLATED = true

    /** Kokoro takes part (lab `kokoro_why`). False: Kitten only, Kokoro voices retire at the update as before. */
    const val KOKORO_INCLUDED = true

    /** At most one warning per this long (Max: every 10 minutes). */
    const val WARNING_INTERVAL_MS = 10 * 60_000L

    /**
     * Kokoro German's Thorsten (his recordings are CC0 and consented) stays
     * Thorsten in the grace period (false: Max, 2026-11-27), screen-reader
     * users only like the rest of the grace period. Kokoro German speaks no
     * other voice. True would move him to [SIWIS] like every Kokoro voice,
     * leaving a user with Kokoro German but no Kokoro nothing to keep.
     */
    const val KOKORO_GERMAN_MOVES_TO_SIWIS = false

    /**
     * Siwis is the grace period's Kokoro voice (#272). **Ruled (Max,
     * 2026-11-27, option b): a grace-period bridge only.** She keeps speaking
     * for screen-reader users who already have Kokoro, until the release after 2.0.1 removes
     * the grace period, and is never offered as a voice to pick: no picker
     * lists a removed engine's voice ([pickableVoices]), and system TTS
     * advertises her only on a grace device ([isKept]). What already named
     * her (an alias, the default voice, a system-TTS request) still resolves
     * to her; that is the bridge. Pocket French's Siwis is held as a voice
     * (withheld, #274: no latent, no engine offers her), so a non-grace
     * `ff_siwis` retires by the gender rule to French's first woman
     * ([RetiredKokoro]). The switch stays true, the tested #267 behaviour.
     * False: Kokoro (multilingual) takes no part, its
     * voices retire at the update as everyone's do and its files go, and
     * [SIWIS] is never kept, advertised, spoken or offered to system TTS.
     * Kitten and Kokoro German's Thorsten are unaffected; Thorsten stays
     * Thorsten even with [KOKORO_GERMAN_MOVES_TO_SIWIS], which only applies
     * while Siwis is cleared (there is no Siwis to move him to otherwise).
     * A device that kept Siwis under a build with true drops her at its next
     * start: an alias recorded on her goes where the voice it had retires
     * ([siwisStandInEnds]), as a non-grace Kokoro user's did at the update;
     * anything else naming her goes to her own retirement (French's first
     * woman).
     *
     * Every function that depends on it takes it as a parameter defaulting
     * to this, so the tests cover both values without flipping it.
     */
    const val SIWIS_CLEARED = true

    // -------------------------------------------------------------------------

    private const val TAG = "ScreenReaderGrace"

    /** The kept voice ids, one per line, in `filesDir`. */
    const val STATE_FILE = "screen-reader-grace.txt"

    /**
     * The engines whose voices can be kept: Kitten; with [KOKORO_INCLUDED],
     * Kokoro while Siwis is cleared ([siwisCleared]) and Kokoro German.
     * Kitten Mini isn't one: its aliases are on Kitten's ids by now.
     */
    fun enginesFor(siwisCleared: Boolean): List<String> =
        listOf(KittenDirectVoiceCatalog.ENGINE) +
            (if (KOKORO_INCLUDED && siwisCleared) listOf(KokoroDirectVoiceCatalog.ENGINE) else emptyList()) +
            (if (KOKORO_INCLUDED) listOf(KokoroGermanVoiceCatalog.ENGINE) else emptyList())

    /** This build's [enginesFor] ([SIWIS_CLEARED]): what [EngineRegistry] dispatches to. */
    val ENGINES: List<String> = enginesFor(SIWIS_CLEARED)

    private fun engineOf(voiceId: String) = voiceId.substringBefore(':', missingDelimiterValue = "")

    /** Kokoro's one consented voice, the only Kokoro voice the grace period speaks (#267). */
    val SIWIS: String = KokoroDirectVoiceCatalog.voiceId("ff_siwis")

    /**
     * The voice [voiceId] is kept as: [SIWIS] for every Kokoro voice (and
     * Kokoro German's, with [KOKORO_GERMAN_MOVES_TO_SIWIS]) while she is
     * cleared ([SIWIS_CLEARED]), else itself (a Kokoro voice is then no
     * grace voice at all, [isGraceEngineVoice], and Thorsten stays Thorsten).
     */
    fun graceVoiceFor(
        voiceId: String,
        siwisCleared: Boolean = SIWIS_CLEARED,
        kokoroGermanMovesToSiwis: Boolean = KOKORO_GERMAN_MOVES_TO_SIWIS,
    ): String = when {
        !siwisCleared -> voiceId
        engineOf(voiceId) == KokoroDirectVoiceCatalog.ENGINE -> SIWIS
        engineOf(voiceId) == KokoroGermanVoiceCatalog.ENGINE && kokoroGermanMovesToSiwis -> SIWIS
        else -> voiceId
    }

    /**
     * The ISO-639-1 languages [SIWIS] reads with Kokoro's own phonemizer for
     * them (the languages Kokoro spoke in 1.3.x, plus German from its
     * partial-support tier, [LangDetector.espeakCodeFor]), minus the ones
     * 2.0.0 hides ([HiddenLanguages]). System TTS offers her for each, so a
     * screen reader in Italian still has a voice; any other language she
     * reads with French phonemes.
     */
    val SIWIS_LANGUAGES: Set<String> =
        setOf("en", "fr", "es", "it", "pt", "de", "ja", "hi", "zh") - HiddenLanguages.CODES

    /** [SIWIS_LANGUAGES] as the BCP-47 tags system TTS lists, French first (her own). */
    private val SIWIS_LANGUAGE_TAGS: List<String> =
        listOf("fr-FR", "en-US", "es-ES", "it-IT", "pt-BR", "de-DE", "ja-JP", "hi-IN", "zh-CN")
            .filter { it.substringBefore('-') in SIWIS_LANGUAGES }

    /** The languages system TTS counts [voice] as speaking: [SIWIS]'s [SIWIS_LANGUAGES] while she is cleared, else its own. */
    fun languagesOf(voice: VoiceMeta, siwisCleared: Boolean = SIWIS_CLEARED): List<String> =
        if (voice.id == SIWIS && siwisCleared) SIWIS_LANGUAGE_TAGS else listOf(voice.languageCode)

    /**
     * [SIWIS] out of [advertised] for a request in [language] (ISO-639-1 or
     * -3) she reads ([SIWIS_LANGUAGES]); null otherwise, and always while
     * she isn't cleared ([SIWIS_CLEARED]). System TTS's answer for a
     * language no other on-device voice speaks
     * ([MarmaladeTtsService.localeDefaultVoice]).
     */
    fun siwisFor(language: String?, advertised: List<VoiceMeta>, siwisCleared: Boolean = SIWIS_CLEARED): VoiceMeta? =
        advertised.firstOrNull { siwisCleared && it.id == SIWIS }
            ?.takeIf { TtsLocales.toIso2Language(language)?.let { it in SIWIS_LANGUAGES } == true }

    /**
     * The espeak language [SIWIS] reads text in [language] (ISO-639-1) with:
     * Kokoro's code for it when she reads it ([SIWIS_LANGUAGES]), null (her
     * own French) for French and every other language.
     */
    fun siwisPhonemization(language: String): String? =
        if (language == "fr" || language !in SIWIS_LANGUAGES) null else LangDetector.espeakCodeFor(language, null)

    /**
     * The name 1.3.4 showed for a grace engine (its `EngineCatalog` entry's),
     * null for any other. They are in no catalog now, so without it a kept
     * voice's label on Speak and Aliases, which TalkBack reads, showed the raw
     * engine id (#278).
     */
    fun engineDisplayName(engine: String): String? = when (engine) {
        KittenDirectVoiceCatalog.ENGINE -> "Kitten TTS Nano"
        KokoroDirectVoiceCatalog.ENGINE -> "Kokoro"
        KokoroGermanVoiceCatalog.ENGINE -> "Kokoro German"
        else -> null
    }

    /** True for a voice of one of the grace engines ([enginesFor] [siwisCleared]). */
    fun isGraceEngineVoice(voiceId: String, siwisCleared: Boolean = SIWIS_CLEARED): Boolean =
        engineOf(voiceId) in enginesFor(siwisCleared)

    /**
     * The ISO-639-1 language [voiceId] speaks: Kitten English, Kokoro German
     * German, a Kokoro voice its key's ("ff_siwis" → "fr"). Null for any
     * other voice.
     */
    fun languageOf(voiceId: String): String? = when (engineOf(voiceId)) {
        KittenDirectVoiceCatalog.ENGINE -> "en"
        KokoroGermanVoiceCatalog.ENGINE -> "de"
        KokoroDirectVoiceCatalog.ENGINE -> KokoroDirectVoiceCatalog.languageFor(voiceId.substringAfter(':'))?.substringBefore('-')
        else -> null
    }

    /**
     * The Pocket engine that speaks [language], or null (Mandarin has none;
     * a hidden language's, Hindi's in 2.0.0, doesn't count: nothing would
     * move onto it, [HiddenLanguages]).
     */
    fun pocketEngineFor(language: String): String? =
        if (language == "en") PocketVoiceCatalog.ENGINE
        else PocketLanguages.all.firstOrNull { it.languageTag.substringBefore('-') == language }?.engine
            ?.takeIf { !HiddenLanguages.hidesEngine(it) }

    /**
     * The voice the default voice names for the decision: the stored one,
     * else, while Kitten is on disk, 1.3.x's built-in default (Kitten's
     * Bella: 1.3.x stored no default until the user picked a voice, so a
     * screen-reader user who never did speaks with Bella), else null (2.0.0's
     * own fallback, English Pocket's Alba since #269, applies).
     */
    fun defaultVoiceAtUpdate(stored: String?, filesDir: File): String? =
        stored ?: KittenDirectVoiceCatalog.DEFAULT_VOICE_ID.takeIf {
            File(filesDir, "engines/${KittenDirectVoiceCatalog.ENGINE}").isDirectory
        }

    /**
     * [referenced] plus Kitten's Bella when none of the user's own voices can
     * speak on this install ([emptyVoiceOf]) and Kitten is on disk; else
     * [referenced] as it is (#302G, Max 2026-12-01: "Keep Bella for them").
     * The case: a 1.3.x Pocket default or primary whose download predates the
     * speaker projection (#241), with no Kitten voice of its own named. Counted
     * as named, [decide] keeps her for a screen-reader user like any named
     * Kitten voice (none for anyone else), so system TTS's stand-in reaches
     * her (`MarmaladeTtsService.standIn`) and the spoken warning plays. Each
     * start asks again, so once one of their voices speaks (Pocket updated,
     * another voice picked) nothing names her and [updateAtStart] drops her.
     */
    fun withBellaWhenNothingSpeaks(referenced: Set<String>, filesDir: File): Set<String> {
        if (!File(filesDir, "engines/${KittenDirectVoiceCatalog.ENGINE}").isDirectory) return referenced
        if (referenced.any { emptyVoiceOf(it, filesDir) == null }) return referenced
        return referenced + KittenDirectVoiceCatalog.DEFAULT_VOICE_ID
    }

    /**
     * The voices system TTS speaks for [locales] other than English when no
     * alias names one: the voice of [speakable] (the voices this install
     * advertises, [advertisableAtStart])
     * [MarmaladeTtsService.localeDefaultVoice] picks for each language. A
     * screen reader reading French through a Kokoro French voice nothing
     * else names keeps it this way, and it stops counting once a voice
     * system TTS prefers for that language (its Pocket) is installed.
     * [siwisLanguages]: the languages [SIWIS] answers for here when no voice
     * of the language does ([siwisFor]): only those of the Kokoro voices she
     * replaced ([siwisLanguagesKept]; none at the decision), so the decision
     * judges what 1.3.x spoke (an Italian phone's Kokoro Sara, kept as
     * Siwis), and a phone language nothing spoke before neither starts nor
     * prolongs her grace period (#267).
     * English is left out: system TTS speaks it with the primary alias, else
     * (1.3.x) Kitten's Bella, the unset default ([defaultVoiceAtUpdate]), so
     * the aliases and the default already name it; a region match here
     * (an en-GB phone → Kokoro's British voices) would keep a voice it
     * never spoke.
     */
    fun systemVoices(locales: List<Locale>, speakable: List<VoiceMeta>, siwisLanguages: Set<String>): Set<String> =
        locales.filter { TtsLocales.toIso2Language(it.language) != TtsLocales.BASELINE_LANGUAGE }
            .mapNotNullTo(LinkedHashSet()) {
                val siwisAnswers = TtsLocales.toIso2Language(it.language) in siwisLanguages
                MarmaladeTtsService.localeDefaultVoice(it.language, it.country, speakable, siwisAnswers = siwisAnswers)?.id
            }

    /**
     * Of [rows] (the voice table), the ones system TTS would advertise at
     * start-up, judged on disk: an on-device system engine's voice whose
     * files are there ([canSpeakOnDisk]), not retired for this install
     * (before the decision every Kitten/Kokoro voice on disk counts as kept,
     * so 1.3.x's picks are in, a Kokoro voice other than [SIWIS] too; after
     * it, the kept ones), not of a hidden language and, for a VITS voice,
     * released. The same rules as [MarmaladeTtsService.advertisableVoices],
     * without the engine instances.
     */
    fun advertisableAtStart(rows: List<VoiceMeta>, filesDir: File, siwisCleared: Boolean = SIWIS_CLEARED): List<VoiceMeta> = rows.filter {
        EngineRegistry.isSystemTtsEngine(it.engine) && it.engine != CloudApiVoiceCatalog.ENGINE &&
            canSpeakOnDisk(filesDir, it.id) && !(it.id in allRetirements && !keptAsBefore(filesDir, it.id, siwisCleared)) &&
            !HiddenLanguages.hidesVoice(it.id) && (it.engine != VitsVoiceCatalog.ENGINE || isVoiceReleased(it))
    }

    /** The phone's languages, most preferred first. */
    fun phoneLocales(): List<Locale> = LocaleList.getAdjustedDefault().let { list -> List(list.size()) { list[it] } }

    /**
     * Whether the Pocket engine [engine] can speak on this install: its
     * default voice's files are there and it holds no voice encoder (what
     * `PocketEngine.isInstalled` asks of a download). Every 1.3.x download
     * predates v35: it has no speaker projection (and an encoder), so 2.0.0
     * can't speak with it until it is updated (#241). Such a Pocket doesn't
     * count as having Pocket, or its screen-reader user would move onto a
     * voice that says nothing.
     */
    fun pocketSpeaks(filesDir: File, engine: String): Boolean {
        val dir = File(filesDir, "engines/$engine")
        return PocketVoiceFiles.has(dir, PocketLanguages.defaultVoiceKeyFor(engine)) &&
            dir.listFiles().orEmpty().none { it.name.endsWith(".onnx") && "encoder" in it.name }
    }

    /**
     * The voices to keep, out of [referenced] (the voices an alias or the
     * default voice names): a Kitten/Kokoro voice whose engine, and the
     * engine of the voice it is kept as ([graceVoiceFor]), are still on
     * disk ([engineOnDisk]) and whose language has no installed Pocket engine
     * ([pocketInstalled]). Empty unless a screen reader is on. A voice not
     * kept moves like everyone's. The ids are the voices' own;
     * [updateAtStart] maps them on.
     */
    fun decide(
        referenced: Set<String>,
        screenReaderOn: Boolean,
        engineOnDisk: (engine: String) -> Boolean,
        pocketInstalled: (engine: String) -> Boolean,
        siwisCleared: Boolean = SIWIS_CLEARED,
    ): Set<String> {
        if (!screenReaderOn) return emptySet()
        return referenced.filterTo(LinkedHashSet()) { voiceId ->
            isGraceEngineVoice(voiceId, siwisCleared) && engineOnDisk(engineOf(voiceId)) &&
                engineOnDisk(engineOf(graceVoiceFor(voiceId, siwisCleared))) &&
                !replaced(listOfNotNull(languageOf(voiceId)), pocketInstalled)
        }
    }

    /**
     * Whether every one of [languages] has a Pocket engine [pocketInstalled]
     * (a language with none to install, Mandarin or a hidden one, never has).
     */
    private fun replaced(languages: Collection<String>, pocketInstalled: (engine: String) -> Boolean): Boolean =
        languages.isNotEmpty() && languages.all { language -> pocketEngineFor(language)?.let(pocketInstalled) == true }

    /**
     * The languages kept voice [voiceId] served: [SIWIS] those of the Kokoro
     * voices she replaced ([siwisLanguages], French without them), any
     * other its own ([languageOf]).
     */
    private fun servedLanguages(voiceId: String, siwisLanguages: Set<String>): List<String> =
        if (voiceId == SIWIS && siwisLanguages.isNotEmpty()) siwisLanguages.toList() else listOfNotNull(languageOf(voiceId))

    /**
     * Whether kept voice [voiceId]'s replacement is installed: a Pocket engine
     * that speaks ([pocketSpeaks]) for each language it served
     * ([servedLanguages]). Its grace period is over then (#342).
     */
    fun replacementSpeaks(filesDir: File, voiceId: String, siwisCleared: Boolean = SIWIS_CLEARED): Boolean =
        replaced(servedLanguages(voiceId, siwisLanguagesKept(filesDir, siwisCleared))) { pocketSpeaks(filesDir, it) }

    /**
     * The stored kept voices; null when not decided yet, or when the file
     * is there but can't be read (R4 Fa L3): that counts as undecided, so a
     * per-request check keeps a voice whose engine is on disk ([isKept]),
     * and [updateAtStart] stops before anything is decided again or deleted.
     */
    fun read(filesDir: File): Set<String>? {
        val file = File(filesDir, STATE_FILE)
        if (!file.isFile) return null
        return runCatching { file.readLines().map { it.trim() }.filterTo(LinkedHashSet()) { it.isNotEmpty() } }
            .onFailure { Log.w(TAG, "couldn't read $STATE_FILE (${it.javaClass.simpleName})") }
            .getOrNull()
    }

    /**
     * The kept voices once start-up has decided ([updateAtStart]): [read],
     * again every [pollMs] until it isn't null. For the upgrade intro's
     * screen-reader note (R4 C L1): the app's first start after the update
     * can open the intro before start-up's steps get to the decision.
     */
    suspend fun awaitDecision(filesDir: File, pollMs: Long = 250L): Set<String> {
        while (true) {
            read(filesDir)?.let { return it }
            delay(pollMs)
        }
    }

    /** Store [voices] (atomically: a torn write would read as a different decision). */
    fun write(filesDir: File, voices: Set<String>) {
        val text = voices.joinToString("\n")
        val tmp = File(filesDir, "$STATE_FILE.tmp")
        tmp.writeText(text)
        // A failed rename would leave it undecided, decided again each start.
        if (!tmp.renameTo(File(filesDir, STATE_FILE))) File(filesDir, STATE_FILE).writeText(text).also { tmp.delete() }
    }

    /**
     * The one Kokoro voice 1.3.x had retired: `af_sky`, for `af_heart` (1.2,
     * issue #2). Every other Kokoro voice, Japanese, Spanish and English
     * included, was offered and spoken by system TTS in 1.3.4: the
     * voices #171 hid (KokoroDirectVoiceCatalog's list) never shipped (#279).
     */
    private val RETIRED_IN_1_3 = setOf(KokoroDirectVoiceCatalog.voiceId("af_sky"))

    /**
     * [isKept] as 1.3.x's voices stood at the decision, before [graceVoiceFor]:
     * any Kitten or Kokoro voice 1.3.x still offered (all but
     * [RETIRED_IN_1_3]). On a ja-JP phone 1.3.4's system TTS spoke Japanese
     * with Kokoro's Alpha, so she counts, and is kept as Siwis (#279).
     */
    private fun keptAsBefore(filesDir: File, voiceId: String, siwisCleared: Boolean): Boolean {
        if (!isGraceEngineVoice(voiceId, siwisCleared)) return false
        val kept = read(filesDir)
            ?: return File(filesDir, "engines/${engineOf(voiceId)}").isDirectory && voiceId !in RETIRED_IN_1_3
        return voiceId in kept
    }

    /**
     * Whether [voiceId] is a kept voice: what system TTS and the in-app
     * resolver ask per request ([liveVoiceId]). Before the first start has
     * decided, a Kitten voice or [SIWIS] whose engine is on disk counts as
     * kept, so a screen reader's first requests after the update, which can
     * come before the decision, still speak; nothing is deleted before it
     * either. A stored one stops counting as soon as its replacement speaks
     * ([replacementSpeaks], #342), before the next start drops it. Any other
     * Kokoro voice never is ([graceVoiceFor], #267), nor Siwis while she
     * isn't cleared ([SIWIS_CLEARED]), whatever is stored.
     */
    fun isKept(filesDir: File, voiceId: String, siwisCleared: Boolean = SIWIS_CLEARED): Boolean {
        if (!isGraceEngineVoice(voiceId, siwisCleared) || graceVoiceFor(voiceId, siwisCleared) != voiceId) return false
        val kept = read(filesDir) ?: return File(filesDir, "engines/${engineOf(voiceId)}").isDirectory
        return voiceId in kept && !replacementSpeaks(filesDir, voiceId, siwisCleared)
    }

    /**
     * Whether [SIWIS] can be kept on this install: she is cleared
     * ([SIWIS_CLEARED]), Kokoro is on disk and the grace period is undecided
     * or keeps her. Start-up seeds her voice row then, which a 1.3.x
     * database may lack.
     */
    fun siwisMayBeKept(filesDir: File, siwisCleared: Boolean = SIWIS_CLEARED): Boolean =
        siwisCleared && File(filesDir, "engines/${KokoroDirectVoiceCatalog.ENGINE}").isDirectory &&
            read(filesDir)?.any { graceVoiceFor(it, siwisCleared) == SIWIS } != false

    /** The languages of the Kokoro voices [SIWIS] replaced, one per line, in `filesDir` ([siwisLanguagesKept]). */
    const val SIWIS_LANGUAGES_FILE = "screen-reader-grace-siwis.txt"

    /**
     * The languages of the Kokoro voices [SIWIS] was kept for (an Italian
     * Sara: "it"), while she is kept; empty otherwise (and always while she
     * isn't cleared, [SIWIS_CLEARED]). [systemVoices] lets her answer for
     * those only.
     */
    fun siwisLanguagesKept(filesDir: File, siwisCleared: Boolean = SIWIS_CLEARED): Set<String> {
        if (!siwisCleared || read(filesDir)?.contains(SIWIS) != true) return emptySet()
        return siwisLanguagesStored(filesDir)
    }

    /** [SIWIS_LANGUAGES_FILE] as it is, in its order, whether or not she is still kept; empty when none. */
    private fun siwisLanguagesStored(filesDir: File): Set<String> =
        runCatching { File(filesDir, SIWIS_LANGUAGES_FILE).readLines().map { it.trim() }.filterTo(LinkedHashSet()) { it.isNotEmpty() } }
            .getOrElse { emptySet() }

    /**
     * The Kokoro voice each alias [SIWIS] stands in for had (#359), in
     * `filesDir`: one `<alias id>\t<voice id>` per line, [DEFAULT_ORIGIN]
     * for the default voice. Start-up moves those onto her ([Start.moves]),
     * and the record keeps what they were: the alias's language
     * ([siwisOriginOf]) and where it goes when its grace ends
     * ([siwisStandInEnds]). A record stays until its alias is deleted or
     * Kokoro's files are gone ([pruneSiwisOrigins], #360 L1, L2), not when the
     * alias leaves her: one put back on her (an alias editor opened before it
     * moved, then saved) moves again from the same record.
     */
    const val SIWIS_ORIGINS_FILE = "screen-reader-grace-siwis-origins.txt"

    /** [SIWIS_ORIGINS_FILE]'s key for the default voice (no alias id has a `*`). */
    const val DEFAULT_ORIGIN = "*default"

    /** [SIWIS_ORIGINS_FILE] read: alias id (or [DEFAULT_ORIGIN]) → the Kokoro voice it had. Empty when none. */
    fun siwisOrigins(filesDir: File): Map<String, String> =
        runCatching {
            File(filesDir, SIWIS_ORIGINS_FILE).takeIf { it.isFile }?.readLines().orEmpty()
                .mapNotNull { line -> line.split('\t').takeIf { it.size == 2 && it.all(String::isNotBlank) }?.let { it[0] to it[1] } }
                .toMap()
        }.getOrElse { emptyMap() }

    /**
     * The languages [SIWIS] still answers for here, while she is kept: those
     * she was kept for ([siwisLanguagesKept], French herself without them)
     * whose Pocket doesn't speak yet. Each gets an alias of its own (#357,
     * [EngineAliasRepository.ensure]), so an app asking for it reaches her.
     * Never a hidden language ([HiddenLanguages], #365): a Hindi Kokoro voice
     * kept as her stores "hi", but nothing offers Hindi, so the app makes no
     * alias for it (the user's own alias moved onto her stays).
     */
    fun siwisOpenLanguages(filesDir: File, siwisCleared: Boolean = SIWIS_CLEARED): List<String> {
        if (!isKept(filesDir, SIWIS, siwisCleared)) return emptyList()
        return servedLanguages(SIWIS, siwisLanguagesKept(filesDir, siwisCleared))
            .filter { language -> !HiddenLanguages.hides(language) && pocketEngineFor(language)?.let { pocketSpeaks(filesDir, it) } != true }
    }

    /**
     * The Kokoro voice an alias [SIWIS] stands in for [language] records as
     * its origin ([SIWIS_ORIGINS_FILE]): the first woman of that language
     * (where #359 sends an alias without a record), else its first voice;
     * null for French, which is Siwis's own, and a language Kokoro lacks.
     */
    fun kokoroOriginFor(language: String): String? =
        if (language == languageOf(SIWIS)) null
        else allRetirements.keys
            .filter { engineOf(it) == KokoroDirectVoiceCatalog.ENGINE && languageOf(it) == language }
            .minWithOrNull(compareBy<String> { KokoroDirectVoiceCatalog.genderFor(it.substringAfter(':')) != "female" }.thenBy { it })

    /** The Kokoro voice alias [aliasId] had before it moved onto [SIWIS], or null. */
    fun siwisOriginOf(filesDir: File, aliasId: String): String? = siwisOrigins(filesDir)[aliasId]

    /**
     * Held while [SIWIS_ORIGINS_FILE] is read and written back: start-up
     * ([recordSiwisOrigins]) and the install hook ([pruneSiwisOrigins]) can
     * run at once, and neither may lose what the other just wrote.
     */
    private val originsLock = Any()

    /** Store [origins] as [SIWIS_ORIGINS_FILE] (deleted when empty). */
    private fun writeSiwisOrigins(filesDir: File, origins: Map<String, String>) {
        val file = File(filesDir, SIWIS_ORIGINS_FILE)
        if (origins.isEmpty()) {
            file.delete()
            return
        }
        val tmp = File(filesDir, "$SIWIS_ORIGINS_FILE.tmp")
        tmp.writeText(origins.entries.joinToString("\n") { "${it.key}\t${it.value}" })
        if (!tmp.renameTo(file)) file.writeText(tmp.readText()).also { tmp.delete() }
    }

    /**
     * [SIWIS_ORIGINS_FILE] plus what [moves] (a [Start.moves]) puts on [SIWIS]:
     * each alias of [aliases] (id → voice id) and the [defaultVoice] on a voice
     * that moves to her. Written before the moves, so a start cut short in
     * between finds the record, not aliases on her without one. An alias
     * already recorded keeps its first voice.
     */
    fun recordSiwisOrigins(filesDir: File, aliases: Map<String, String>, defaultVoice: String?, moves: Map<String, String>) {
        val onHer = (aliases + listOfNotNull(defaultVoice?.let { DEFAULT_ORIGIN to it }))
            .filterValues { moves[it] == SIWIS }
        if (onHer.isEmpty()) return
        synchronized(originsLock) { writeSiwisOrigins(filesDir, onHer + siwisOrigins(filesDir)) }
    }

    /**
     * [SIWIS_ORIGINS_FILE] plus [records] (alias id → Kokoro voice): the
     * aliases [EngineAliasRepository.ensure] makes on her for a language she
     * still answers for (#357), written before the aliases are saved.
     */
    fun addSiwisOrigins(filesDir: File, records: Map<String, String>) {
        if (records.isEmpty()) return
        synchronized(originsLock) { writeSiwisOrigins(filesDir, siwisOrigins(filesDir) + records) }
    }

    /**
     * [SIWIS_ORIGINS_FILE] without the records [keep] refuses (by alias id, or
     * [DEFAULT_ORIGIN]); the whole file once Kokoro's files are gone, when no
     * alias can be on her any more (#360 L1, L2).
     */
    fun pruneSiwisOrigins(filesDir: File, keep: (String) -> Boolean) {
        val kokoroGone = !File(filesDir, "engines/${KokoroDirectVoiceCatalog.ENGINE}").isDirectory
        synchronized(originsLock) {
            val stored = siwisOrigins(filesDir)
            val kept = if (kokoroGone) emptyMap() else stored.filterKeys(keep)
            if (kept != stored) writeSiwisOrigins(filesDir, kept)
        }
    }

    /**
     * Where each alias (by id, or [DEFAULT_ORIGIN]) on [SIWIS] goes now (#359,
     * Max 2026-12-05 q1): its own grace ends when the Pocket of its own
     * voice's language speaks ([retiresToSpeakingVoice]), whatever other
     * language Siwis still answers for, or when she is kept no more
     * ([isKept]). It goes where that voice retires for everyone
     * ([movableRetirements]: its language's Pocket, by gender, so English
     * women Kathleen and men Alba), or back to that voice when the retirement
     * is held (a hidden language's, #264), as a non-grace user's alias stays.
     * The voice is the one [SIWIS_ORIGINS_FILE] records; one with no record is
     * on her as herself, French (#360 M1), except while her languages
     * ([SIWIS_LANGUAGES_FILE]) are other than French ([unrecordedSiwisEnd]).
     * One on her as herself ends here only while the stored grace period keeps
     * her and French speaks; otherwise the retirements move it at start, with
     * their records (#362 M1).
     * [onSiwis]: which are on her now (one the user has since moved elsewhere
     * isn't). Empty while none ends.
     */
    fun siwisStandInEnds(filesDir: File, onSiwis: Set<String>, siwisCleared: Boolean = SIWIS_CLEARED): Map<String, String> {
        if (onSiwis.isEmpty()) return emptyMap()
        val origins = siwisOrigins(filesDir)
        val siwisOver = !isKept(filesDir, SIWIS, siwisCleared)
        val canSpeak = { voiceId: String -> canSpeakOnDisk(filesDir, voiceId) }
        val unrecorded = unrecordedSiwisEnd(filesDir)
        // Only an install whose grace period kept her moves one on her as
        // herself here, and only once French speaks: anywhere else (no grace
        // period, or one a start has ended) the retirements move it to the
        // same voice and record the move and what it had (#362 M1).
        val herselfEnds = read(filesDir)?.contains(SIWIS) == true && retiresToSpeakingVoice(filesDir, SIWIS)
        return onSiwis.mapNotNull { id ->
            val origin = origins[id]
            when {
                origin != null && (siwisOver || retiresToSpeakingVoice(filesDir, origin)) ->
                    id to (movableRetirements[origin]?.resolve(canSpeak) ?: origin)
                origin != null -> null
                unrecorded == null && herselfEnds -> id to (movableRetirements[SIWIS]?.resolve(canSpeak) ?: SIWIS)
                unrecorded != null && siwisOver -> id to unrecorded
                else -> null
            }
        }.filter { it.second != SIWIS }.toMap()
    }

    /**
     * Where an alias on [SIWIS] with no record ([SIWIS_ORIGINS_FILE]) goes when
     * she ends, while the languages she served ([SIWIS_LANGUAGES_FILE]) are
     * other than French: the first one's Pocket woman, as before #359 (#360
     * L3). A phone that ran a build from before #359 has its aliases on her
     * unrecorded, and so does one whose record can't be read. Null otherwise:
     * such an alias is on her as herself, French ([siwisStandInEnds]), as is
     * one whose first language has no Pocket to go to.
     */
    private fun unrecordedSiwisEnd(filesDir: File): String? {
        val languages = siwisLanguagesStored(filesDir)
        if (languages.isEmpty() || "fr" in languages) return null
        return pocketEngineFor(languages.first())?.let { genderRetirement(it, "female").target }
    }

    /**
     * Whether [voiceId] (a retired voice) retires onto a voice this install
     * can speak ([liveVoiceId]'s choice for anyone): then that voice speaks
     * it, not [SIWIS]; a Kokoro voice whose language's Pocket is installed
     * moved there at the decision, as everyone's does.
     */
    internal fun retiresToSpeakingVoice(filesDir: File, voiceId: String): Boolean =
        allRetirements[voiceId]?.resolve { canSpeakOnDisk(filesDir, it) }?.let { canSpeakOnDisk(filesDir, it) } == true

    /** The engines the kept voices are on: their files stay. espeak-ng's data stays while this is non-empty. */
    fun protectedEngines(kept: Set<String>): Set<String> = kept.mapTo(HashSet(), ::engineOf)

    /**
     * What a start decided: the [kept] voices, and the [moves] start-up
     * applies to the aliases and default voice: a kept Kokoro voice → [SIWIS]
     * ([graceVoiceFor]), recorded first ([recordSiwisOrigins]).
     */
    data class Start(val kept: Set<String>, val moves: Map<String, String>)

    /**
     * The start-up step, every start (#342). While one of the engines is on
     * disk and a screen reader is on ([screenReaderOn], asked only then), the
     * voices [referenced] names are kept ([decide]), along with the ones
     * stored before; a kept voice drops once nothing names it or its
     * replacement speaks ([replacementSpeaks]). A kept voice is stored as the
     * voice it is kept as ([graceVoiceFor]), and what still names its old id
     * moves there ([Start.moves]). A later start moves the same way an alias
     * or default still on another Kokoro voice whose replacement can't speak
     * ([retiresToSpeakingVoice]): a start cut short between storing and
     * moving, or a state an earlier 2.0.0 build stored. What moved onto
     * [SIWIS] leaves her alias by alias ([siwisStandInEnds], #359), not here.
     * Stores the kept voices, and the languages of the Kokoro voices kept as
     * Siwis ([SIWIS_LANGUAGES_FILE]).
     * While Siwis isn't cleared ([SIWIS_CLEARED]) no Kokoro voice is kept or
     * moved, and one a build with her cleared stored (an RC device's Siwis)
     * drops here, with her languages file, so the retirements move what
     * named her.
     */
    fun updateAtStart(
        filesDir: File,
        referenced: Set<String>,
        screenReaderOn: () -> Boolean,
        pocketInstalled: (engine: String) -> Boolean = { pocketSpeaks(filesDir, it) },
        siwisCleared: Boolean = SIWIS_CLEARED,
    ): Start {
        val stored = read(filesDir)
        // Decided, but unreadable now: deciding again could end a grace period
        // an earlier start began, and the caller would delete its engines.
        // This start's steps stop here, and the next start tries again.
        check(stored != null || !File(filesDir, STATE_FILE).isFile) { "$STATE_FILE exists but can't be read" }
        val onDisk = { engine: String -> File(filesDir, "engines/$engine").isDirectory }
        val newlyKept = if (enginesFor(siwisCleared).any(onDisk)) {
            val on = screenReaderOn()
            decide(referenced, on, onDisk, pocketInstalled, siwisCleared).also {
                if (it.isNotEmpty() || stored == null) Log.i(TAG, "screenReader=$on keeps $it")
            }
        } else {
            emptySet()
        }
        val decided = stored.orEmpty() + newlyKept
        val keptAs = { voiceId: String -> graceVoiceFor(voiceId, siwisCleared) }
        val named = referenced.mapTo(HashSet(), keptAs)
        val standsInFor = decided.filter { keptAs(it) == SIWIS && it != SIWIS }
        // Named as herself at the first decision, before anything moved onto
        // her (an alias, the default voice or system TTS on ff_siwis), she
        // serves her own French too, not only the languages of the voices she
        // stands in for (#360 M1).
        val herself = listOfNotNull(languageOf(SIWIS).takeIf { stored == null && SIWIS in newlyKept })
        val siwisLanguages = siwisLanguagesKept(filesDir, siwisCleared) + standsInFor.mapNotNull(::languageOf) + herself
        val kept = decided.mapTo(LinkedHashSet(), keptAs).filterTo(LinkedHashSet()) {
            it in named && isGraceEngineVoice(it, siwisCleared) && !replaced(servedLanguages(it, siwisLanguages), pocketInstalled)
        }
        if (stored != null && kept != stored) Log.i(TAG, "kept $stored -> $kept")
        if (SIWIS in kept && standsInFor.isNotEmpty()) {
            // Before the kept voices: a start cut short in between finds Siwis without her languages, not the reverse.
            runCatching { File(filesDir, SIWIS_LANGUAGES_FILE).writeText(siwisLanguages.joinToString("\n")) }
        }
        if (!siwisCleared) File(filesDir, SIWIS_LANGUAGES_FILE).delete()
        if (kept != stored) write(filesDir, kept)
        val moves = referenced.filter {
            val to = keptAs(it)
            to != it && to in kept && (it in decided || !retiresToSpeakingVoice(filesDir, it))
        }.associateWith(keptAs)
        if (moves.isNotEmpty()) Log.i(TAG, "moving: $moves")
        return Start(kept, moves)
    }

    /**
     * A screen reader is on (Max, 2026-12-05: TalkBack or any other, by
     * Android's spoken-feedback check): what the rest of the app counts
     * ([SpeechNotices.screenReaderOn]), touch exploration or a spoken-feedback
     * accessibility service that explores by touch. Select to Speak, which
     * declares spoken feedback too but reads only what the user selects,
     * doesn't count. Needs no permission.
     */
    fun screenReaderOn(context: Context): Boolean =
        SpeechNotices.screenReaderOn(
            context.getSystemService(AccessibilityManager::class.java)?.isTouchExplorationEnabled == true,
        ) { NoVoiceLine.enabledServices(context) }

    /** What a service the user has turned on, and Android isn't connected to, can be ([unconnectedReader]). */
    enum class Unconnected {
        /** A screen reader, as [screenReaderOn] counts one. */
        SCREEN_READER,

        /** Not in the list of installed services: its app is being updated, or the setting is out of date. */
        UNKNOWN,
    }

    /**
     * Whether a service of [enabled] (what the user has turned on, kept
     * across an update or a crash of the service) that isn't in [connected]
     * is, or may be, a screen reader; null when none is. [installed]: each
     * installed service, and whether it is a screen reader.
     */
    internal fun unconnectedReader(enabled: Set<String>, connected: Set<String>, installed: Map<String, Boolean>): Unconnected? {
        val waiting = enabled - connected
        return when {
            waiting.any { installed[it] == true } -> Unconnected.SCREEN_READER
            waiting.any { it !in installed } -> Unconnected.UNKNOWN
            else -> null
        }
    }

    /** [unconnectedReader] on this phone, by component name. */
    private fun unconnectedReader(context: Context): Unconnected? {
        val manager = context.getSystemService(AccessibilityManager::class.java) ?: return null
        fun nameOf(info: AccessibilityServiceInfo) =
            info.resolveInfo?.serviceInfo?.let { ComponentName(it.packageName, it.name).flattenToString() }
        val enabled = Settings.Secure.getString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES).orEmpty()
            .split(':').mapNotNullTo(HashSet()) { ComponentName.unflattenFromString(it)?.flattenToString() }
        if (enabled.isEmpty()) return null
        return unconnectedReader(
            enabled,
            connected = manager.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK).mapNotNullTo(HashSet(), ::nameOf),
            installed = manager.installedAccessibilityServiceList.mapNotNull { info ->
                nameOf(info)?.let {
                    it to (info.feedbackType and AccessibilityServiceInfo.FEEDBACK_SPOKEN != 0 && NoVoiceLine.exploresByTouch(info))
                }
            }.toMap(),
        )
    }

    /** How often [settledScreenReaderOn] looks again. */
    private const val READER_POLL_MS = 1_000L

    /** How long, without a break, an [Unconnected.UNKNOWN] service counts. */
    private const val UNKNOWN_READER_MS = 2 * 60_000L

    /** How long [settledScreenReaderOn] waits before it says so. */
    private const val LONG_WAIT_MS = 30_000L

    /**
     * [screenReaderOn] for start-up's decision, which can't be taken back:
     * "no" deletes engines nobody can download again (#422). Android's own
     * answer is about the services it is connected to right now, so it is
     * "no" while TalkBack is being updated, restarts after a crash, or
     * belongs to a user in the background. So a "no" counts only once no
     * service the user has turned on is a screen reader waiting for its
     * connection ([unconnected]). Until then this waits, and the install
     * stays undecided: the old voices speak ([isKept]), and nothing moves or
     * is deleted. A process that ends meanwhile asks again at its next start.
     * An [Unconnected.UNKNOWN] service counts for [UNKNOWN_READER_MS] only: an
     * app's update takes seconds, but the setting can name a service that is
     * gone for good, and with no screen reader the old engines do go.
     *
     * Waits only where the answer can delete something: with a grace engine
     * on disk and no voice kept yet. [onLongWait]: called once, after
     * [LONG_WAIT_MS].
     */
    suspend fun settledScreenReaderOn(
        filesDir: File,
        screenReaderOn: () -> Boolean,
        unconnected: () -> Unconnected?,
        onLongWait: () -> Unit = {},
    ): Boolean {
        val decides = ENGINES.any { File(filesDir, "engines/$it").isDirectory } && read(filesDir).isNullOrEmpty()
        var waitedMs = 0L
        var unknownMs = 0L
        while (!screenReaderOn()) {
            val waiting = if (decides) unconnected() else null
            // Asked again: it may have connected between the two questions.
            if (waiting == null || unknownMs >= UNKNOWN_READER_MS) return screenReaderOn()
            if (waitedMs == 0L) Log.i(TAG, "undecided: an accessibility service that is turned on isn't connected ($waiting)")
            if (waitedMs == LONG_WAIT_MS) onLongWait()
            delay(READER_POLL_MS)
            waitedMs += READER_POLL_MS
            unknownMs = if (waiting == Unconnected.UNKNOWN) unknownMs + READER_POLL_MS else 0L
        }
        return true
    }

    /** [settledScreenReaderOn] on this phone. */
    suspend fun settledScreenReaderOn(context: Context, onLongWait: () -> Unit): Boolean =
        settledScreenReaderOn(context.filesDir, { screenReaderOn(context) }, { unconnectedReader(context) }, onLongWait)

    /** The packages of the enabled spoken-feedback accessibility services (for [WARN_ON_ANY_CALLER] off). */
    fun screenReaderPackages(context: Context): Set<String> =
        context.getSystemService(AccessibilityManager::class.java)
            ?.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_SPOKEN)
            ?.mapNotNullTo(HashSet()) { it.resolveInfo?.serviceInfo?.packageName }
            .orEmpty()
}
