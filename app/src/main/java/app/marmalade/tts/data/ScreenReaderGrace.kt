package app.marmalade.tts.data

import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Context
import android.os.LocaleList
import android.provider.Settings
import android.util.Log
import android.view.accessibility.AccessibilityManager
import app.marmalade.tts.data.db.VoiceMeta
import app.marmalade.tts.engine.EngineRegistry
import app.marmalade.tts.engine.pocket.PocketVoiceFiles
import app.marmalade.tts.service.MarmaladeTtsService
import app.marmalade.tts.service.TtsLocales
import java.io.File
import java.util.Locale

/**
 * The 1.4.0 grace period for screen-reader users (#266, Max 2026-11-27).
 *
 * 1.4.0 removes Kitten and Kokoro (#235, #209), and everyone else moves to
 * Pocket at the update ([allRetirements]). A screen-reader user who speaks
 * with one of them and has no Pocket engine for that voice's language would
 * otherwise lose speech at the update. For them, and only them, the voices
 * they already use keep working until they switch, with a spoken warning
 * every 10 minutes ([GraceWarning]). Nobody can newly get Kitten or Kokoro:
 * neither is in any catalog, picker or download list. 1.4.1 removes all of
 * this.
 *
 * **Decision point.** Start-up, once ([updateAtStart]): after Kitten Mini's
 * aliases move onto Kitten's ids and before any retirement or file deletion
 * runs. It looks at which Kitten/Kokoro voices an alias, the default voice
 * or system TTS for one of the phone's languages names ([decide]; an unset
 * default is 1.3.x's Bella, [defaultVoiceAtUpdate], and a kept one is then
 * stored, since 1.4.0's unset default is Pocket's; system TTS: [systemVoices]).
 *
 * **Storage.** [STATE_FILE] in `filesDir`, one kept voice id per line. No
 * file: not decided yet (the first start of 1.4.0 hasn't got there). An
 * empty file: decided, no grace (or it ended). A file is read synchronously
 * by the per-request paths ([isKept]: system TTS, the in-app resolver), the
 * same way they already stat engine files ([canSpeakOnDisk]).
 *
 * **End.** Each start drops the kept voices nothing names any more; once
 * none is left the grace period is over, the normal retirements apply, and
 * [RetiredEngineFiles] deletes the engines' files and espeak-ng's data
 * ([protectedEngines] is then empty). A grace user who installs Pocket later
 * keeps the grace period until they switch: the automatic move happens at
 * the update only (Max).
 */
object ScreenReaderGrace {

    // ---- The lab's open questions (docs/design/a11y-grace-lab.html) ------
    // One switch each; the default is the lab's recommendation. Max decides.

    /** Only where Marmalade is the phone's default speech engine (lab `default_engine`; recommended). */
    const val ONLY_WHERE_MARMALADE_IS_DEFAULT_ENGINE = true

    /** The warning on any app's speech (true), or only on the screen reader's own requests (lab `caller`). */
    const val WARN_ON_ANY_CALLER = true

    /** "Already has Pocket" means Pocket for the voice's language (true), or any Pocket engine (lab `pocket_lang`; recommended). */
    const val POCKET_FOR_VOICE_LANGUAGE = true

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

    // -------------------------------------------------------------------------

    private const val TAG = "ScreenReaderGrace"

    /** The kept voice ids, one per line, in `filesDir`. */
    const val STATE_FILE = "screen-reader-grace.txt"

    /** The engines whose voices can be kept. Kitten Mini isn't one: its aliases are on Kitten's ids by now. */
    val ENGINES: List<String> =
        listOf(KittenDirectVoiceCatalog.ENGINE) +
            if (KOKORO_INCLUDED) listOf(KokoroDirectVoiceCatalog.ENGINE, KokoroGermanVoiceCatalog.ENGINE) else emptyList()

    private fun engineOf(voiceId: String) = voiceId.substringBefore(':', missingDelimiterValue = "")

    /** True for a voice of one of [ENGINES]. */
    fun isGraceEngineVoice(voiceId: String): Boolean = engineOf(voiceId) in ENGINES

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
     * a hidden language's, Hindi's in 1.4.0, doesn't count: nothing would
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
     * screen-reader user who never did speaks with Bella), else null (1.4.0's
     * own fallback, Pocket's Mary, applies).
     */
    fun defaultVoiceAtUpdate(stored: String?, filesDir: File): String? =
        stored ?: KittenDirectVoiceCatalog.DEFAULT_VOICE_ID.takeIf {
            File(filesDir, "engines/${KittenDirectVoiceCatalog.ENGINE}").isDirectory
        }

    /**
     * The voices system TTS speaks for [locales] other than English when no
     * alias names one: the voice of [speakable] (the voices this install
     * advertises, [advertisableAtStart])
     * [MarmaladeTtsService.localeDefaultVoice] picks for each language. A
     * screen reader reading French through a Kokoro French voice nothing
     * else names keeps it this way, and it stops counting once a voice
     * system TTS prefers for that language (its Pocket) is installed.
     * English is left out: system TTS speaks it with the primary alias, else
     * (1.3.x) Kitten's Bella, the unset default ([defaultVoiceAtUpdate]), so
     * the aliases and the default already name it; a region match here
     * (an en-GB phone → Kokoro's British voices) would keep a voice it
     * never spoke.
     */
    fun systemVoices(locales: List<Locale>, speakable: List<VoiceMeta>): Set<String> =
        locales.filter { TtsLocales.toIso2Language(it.language) != TtsLocales.BASELINE_LANGUAGE }
            .mapNotNullTo(LinkedHashSet()) { MarmaladeTtsService.localeDefaultVoice(it.language, it.country, speakable)?.id }

    /**
     * Of [rows] (the voice table), the ones system TTS would advertise at
     * start-up, judged on disk: an on-device system engine's voice whose
     * files are there ([canSpeakOnDisk]), not retired for this install
     * ([isRetiredOnDisk]; before the decision a Kitten/Kokoro voice on disk
     * counts as kept, so 1.3.x's picks are in), not of a hidden language and,
     * for a VITS voice, released. The same rules as
     * [MarmaladeTtsService.advertisableVoices], without the engine instances.
     */
    fun advertisableAtStart(rows: List<VoiceMeta>, filesDir: File): List<VoiceMeta> = rows.filter {
        EngineRegistry.isSystemTtsEngine(it.engine) && it.engine != CloudApiVoiceCatalog.ENGINE &&
            canSpeakOnDisk(filesDir, it.id) && !isRetiredOnDisk(it.id, filesDir) &&
            !HiddenLanguages.hidesVoice(it.id) && (it.engine != VitsVoiceCatalog.ENGINE || isVoiceReleased(it))
    }

    /** The phone's languages, most preferred first. */
    fun phoneLocales(): List<Locale> = LocaleList.getAdjustedDefault().let { list -> List(list.size()) { list[it] } }

    /**
     * Whether the Pocket engine [engine] can speak on this install: its
     * default voice's files are there and it holds no voice encoder (what
     * `PocketEngine.isInstalled` asks of a download). Every 1.3.x download
     * predates v35: it has no speaker projection (and an encoder), so 1.4.0
     * can't speak with it until it is updated (#241). Such a Pocket doesn't
     * count as having Pocket, or its screen-reader user would move onto a
     * voice that says nothing.
     */
    fun pocketSpeaks(filesDir: File, engine: String): Boolean {
        val dir = File(filesDir, "engines/$engine")
        return PocketVoiceFiles.has(dir, PocketLanguages.defaultVoiceKeyFor(engine)) &&
            dir.listFiles().orEmpty().none { it.name.endsWith(".onnx") && "encoder" in it.name }
    }

    /** What the phone says at the decision. */
    data class Phone(val screenReaderOn: Boolean, val marmaladeIsDefaultEngine: Boolean)

    /**
     * The voices to keep, out of [referenced] (the voices an alias or the
     * default voice names): a Kitten/Kokoro voice whose engine is still on
     * disk ([engineOnDisk]) and whose language has no installed Pocket engine
     * ([pocketInstalled]; with [POCKET_FOR_VOICE_LANGUAGE] off, any Pocket
     * engine counts for every voice). Empty unless a screen reader is on
     * (and, with [ONLY_WHERE_MARMALADE_IS_DEFAULT_ENGINE], Marmalade is the
     * default engine). A voice not kept moves at the update like everyone's.
     */
    fun decide(
        referenced: Set<String>,
        phone: Phone,
        engineOnDisk: (engine: String) -> Boolean,
        pocketInstalled: (engine: String) -> Boolean,
    ): Set<String> {
        if (!phone.screenReaderOn) return emptySet()
        if (ONLY_WHERE_MARMALADE_IS_DEFAULT_ENGINE && !phone.marmaladeIsDefaultEngine) return emptySet()
        val anyPocket by lazy { (listOf(PocketVoiceCatalog.ENGINE) + PocketLanguages.engineNames).any(pocketInstalled) }
        return referenced.filterTo(LinkedHashSet()) { voiceId ->
            isGraceEngineVoice(voiceId) && engineOnDisk(engineOf(voiceId)) && run {
                if (!POCKET_FOR_VOICE_LANGUAGE) return@run !anyPocket
                val pocket = languageOf(voiceId)?.let(::pocketEngineFor)
                pocket == null || !pocketInstalled(pocket)
            }
        }
    }

    /** The stored kept voices; null when not decided yet. */
    fun read(filesDir: File): Set<String>? {
        val file = File(filesDir, STATE_FILE)
        if (!file.isFile) return null
        return runCatching { file.readLines().map { it.trim() }.filterTo(LinkedHashSet()) { it.isNotEmpty() } }
            .getOrElse { emptySet() }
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
     * Whether [voiceId] is a kept voice: what system TTS and the in-app
     * resolver ask per request ([liveVoiceId]). Before the first start has
     * decided, a Kitten/Kokoro voice whose engine is on disk counts as kept,
     * so a screen reader's first requests after the update, which can come
     * before the decision, still speak; nothing is deleted before it either.
     */
    fun isKept(filesDir: File, voiceId: String): Boolean {
        if (!isGraceEngineVoice(voiceId)) return false
        val kept = read(filesDir) ?: return File(filesDir, "engines/${engineOf(voiceId)}").isDirectory
        return voiceId in kept
    }

    /** The engines the kept voices are on: their files stay. espeak-ng's data stays while this is non-empty. */
    fun protectedEngines(kept: Set<String>): Set<String> = kept.mapTo(HashSet(), ::engineOf)

    /**
     * The start-up step: decide on the first start ([decide], with [phone]
     * asked only then), else drop the kept voices [referenced] no longer
     * names. Stores and returns the kept voices.
     */
    fun updateAtStart(
        filesDir: File,
        referenced: Set<String>,
        phone: () -> Phone,
        pocketInstalled: (engine: String) -> Boolean = { pocketSpeaks(filesDir, it) },
    ): Set<String> {
        val stored = read(filesDir)
        val kept = if (stored == null) {
            val p = phone()
            decide(referenced, p, { File(filesDir, "engines/$it").isDirectory }, pocketInstalled).also {
                Log.i(TAG, "decided: screenReader=${p.screenReaderOn} defaultEngine=${p.marmaladeIsDefaultEngine} kept=$it")
            }
        } else {
            (stored intersect referenced).also { if (it != stored) Log.i(TAG, "kept $stored -> $it") }
        }
        if (kept != stored) write(filesDir, kept)
        return kept
    }

    /**
     * A screen reader is on: explore-by-touch, or an enabled accessibility
     * service that gives spoken feedback (TalkBack, Jieshuo, Commentary…).
     * Neither needs a permission.
     */
    fun screenReaderOn(context: Context): Boolean {
        val am = context.getSystemService(AccessibilityManager::class.java) ?: return false
        return am.isTouchExplorationEnabled ||
            am.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_SPOKEN).isNotEmpty()
    }

    /** The packages of the enabled spoken-feedback accessibility services (for [WARN_ON_ANY_CALLER] off). */
    fun screenReaderPackages(context: Context): Set<String> =
        context.getSystemService(AccessibilityManager::class.java)
            ?.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_SPOKEN)
            ?.mapNotNullTo(HashSet()) { it.resolveInfo?.serviceInfo?.packageName }
            .orEmpty()

    /** Marmalade is the phone's default speech engine (what `TextToSpeech` itself reads). */
    fun marmaladeIsDefaultEngine(context: Context): Boolean =
        Settings.Secure.getString(context.contentResolver, Settings.Secure.TTS_DEFAULT_SYNTH) == context.packageName

    fun phone(context: Context): Phone = Phone(screenReaderOn(context), marmaladeIsDefaultEngine(context))
}
