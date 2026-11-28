package app.marmalade.tts.engine

import app.marmalade.tts.data.CloudApiVoiceCatalog
import app.marmalade.tts.data.KittenDirectVoiceCatalog
import app.marmalade.tts.data.KokoroDirectVoiceCatalog
import app.marmalade.tts.data.KokoroGermanVoiceCatalog
import app.marmalade.tts.data.PocketLanguages
import app.marmalade.tts.data.PocketVoiceCatalog
import app.marmalade.tts.data.ScreenReaderGrace
import app.marmalade.tts.data.SmallPocket
import app.marmalade.tts.data.VitsVoiceCatalog
import app.marmalade.tts.engine.api.CloudApiEngine
import app.marmalade.tts.engine.kitten.KittenDirectEngine
import app.marmalade.tts.engine.kokoro.KokoroDirectEngine
import app.marmalade.tts.engine.kokoro.KokoroGermanEngine
import app.marmalade.tts.engine.vits.VitsDirectEngine
import app.marmalade.tts.install.EngineCatalog
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The one `engineName → TtsEngine` table.
 *
 * Every place that turns an engine name into an engine goes through here:
 * the in-app playback service, system TTS, [app.marmalade.tts.audio.Synthesizer],
 * residency, warm-up and the installer's native-handle release. They each
 * kept their own `when` table before, and the copies drifted — the cloud and
 * dev-Pocket engines once went missing from one of them, so an alias pointing
 * at them was silently synthesized with the default engine.
 *
 * Name rules are static ([Companion]) so pure code can narrow a name without
 * an instance; the instance maps names to the live engine singletons.
 */
@Singleton
class EngineRegistry internal constructor(engines: List<TtsEngine>) {

    @Inject
    constructor(
        pocket: PocketEngine,
        pocketLanguages: PocketLanguageEngines,
        pocketSmall: PocketSmallEngine,
        vits: VitsDirectEngine,
        cloudApi: CloudApiEngine,
        buildTypeEngines: Set<@JvmSuppressWildcards TtsEngine>,
        kitten: KittenDirectEngine,
        kokoro: KokoroDirectEngine,
        kokoroGerman: KokoroGermanEngine,
        graceWarning: GraceWarning,
    ) : this(
        listOf(pocket) + pocketLanguages.all +
            listOf(pocketSmall, vits, cloudApi) + buildTypeEngines +
            // The screen-reader grace period's engines (#266), behind its
            // warning: only a kept voice ever routes here (liveVoiceId).
            listOf(kitten, kokoro, kokoroGerman).filter { it.engineName in ScreenReaderGrace.ENGINES }.map(graceWarning::wrap),
    )

    private val table: Map<String, TtsEngine> = engines.associateByTo(LinkedHashMap()) { it.engineName }

    /**
     * Engines that hold a model in memory — every engine but the cloud one,
     * which has nothing to load or release. Residency evicts these, the
     * installer releases their native handles, and "release all" drops them.
     */
    val onDevice: List<TtsEngine> = table.values.filter { it.engineName != CloudApiVoiceCatalog.ENGINE }

    /**
     * What a warm-up loads: the on-device engines minus developer-only
     * diagnostic ones, which a regular user never routes to, and the debug
     * build's sideloaded [BuildTypeEngines] (two big models nobody asked for
     * unless an alias uses them; the first read loads them).
     */
    val warmable: List<TtsEngine> = onDevice.filter {
        it.engineName !in EngineCatalog.developerOnlyNames && it.engineName !in BuildTypeEngines.names
    }

    /** The engine named [engineName], or null when this registry has none by that name. */
    fun find(engineName: String): TtsEngine? = table[engineName]

    /**
     * The engine named [engineName]; any name this registry doesn't hold
     * degrades to [DEFAULT_ENGINE] — callers narrow names first, so this is
     * the defensive last resort.
     */
    operator fun get(engineName: String): TtsEngine = table[engineName] ?: table.getValue(DEFAULT_ENGINE)

    companion object {
        /**
         * Where a name the app can't dispatch to lands: English Pocket, the
         * engine of the default voice ([PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID]).
         * Unlike Kitten, which held this role until #235, it is a download
         * that may not be installed, so this is only a routing answer: the
         * engine then reports itself not installed, and system TTS answers
         * "no voice yet" rather than speaking with something else. A retired
         * engine's id (Kitten Mini's, the Pocket developer twin's) that slips
         * past [app.marmalade.tts.data.liveVoiceId] lands here too; Kitten's
         * and Kokoro's route to themselves for 1.4.0's screen-reader grace
         * period (#266), and everyone else's ids of theirs are moved first.
         */
        const val DEFAULT_ENGINE: String = PocketVoiceCatalog.ENGINE

        /**
         * Every engine the app can dispatch to, in-app ([BuildTypeEngines]:
         * debug only). Kitten and Kokoro ([ScreenReaderGrace.ENGINES], #266)
         * are here for a screen-reader user's kept voices only; no catalog,
         * picker or download list has them, and everyone else's voices of
         * theirs are retired before they reach dispatch.
         */
        val ENGINE_NAMES: List<String> = listOf(
            PocketVoiceCatalog.ENGINE,
        ) + PocketLanguages.engineNames + listOf(
            SmallPocket.ENGINE,
            VitsVoiceCatalog.ENGINE,
            CloudApiVoiceCatalog.ENGINE,
        ) + BuildTypeEngines.names + ScreenReaderGrace.ENGINES

        /**
         * The engines system TTS dispatches to and advertises: every engine
         * except the developer-only diagnostic ones, which are never offered
         * to other apps.
         */
        val SYSTEM_TTS_ENGINE_NAMES: List<String> =
            ENGINE_NAMES.filter { it !in EngineCatalog.developerOnlyNames }

        /**
         * [name] if the app can dispatch to it, else [DEFAULT_ENGINE]. A name
         * missing from [ENGINE_NAMES] doesn't fail; it silently synthesizes
         * with the default — which for a cloud alias would mean the wrong engine
         * and an unusable voice id with no error anywhere, hence one list.
         */
        fun knownEngineOrDefault(name: String): String =
            if (name in ENGINE_NAMES) name else DEFAULT_ENGINE

        /** System TTS's narrowing: [SYSTEM_TTS_ENGINE_NAMES] or [DEFAULT_ENGINE]. */
        fun systemTtsEngineOrDefault(name: String): String =
            if (name in SYSTEM_TTS_ENGINE_NAMES) name else DEFAULT_ENGINE

        /** True for an engine system TTS may route to. */
        fun isSystemTtsEngine(name: String): Boolean = name in SYSTEM_TTS_ENGINE_NAMES

        /**
         * The engine prefix of a voice id (`"<engine>:<voice>"`), unnarrowed;
         * null for a malformed id (no `:` or nothing before it).
         */
        fun enginePrefixOf(voiceId: String): String? {
            val sep = voiceId.indexOf(':')
            return if (sep <= 0) null else voiceId.substring(0, sep)
        }

        /** In-app engine for [voiceId]; malformed or unknown → [DEFAULT_ENGINE]. */
        fun engineNameFor(voiceId: String): String =
            enginePrefixOf(voiceId)?.let(::knownEngineOrDefault) ?: DEFAULT_ENGINE

        /** System-TTS engine for [voiceId]; malformed, unknown or developer-only → [DEFAULT_ENGINE]. */
        fun systemTtsEngineNameFor(voiceId: String): String =
            enginePrefixOf(voiceId)?.let(::systemTtsEngineOrDefault) ?: DEFAULT_ENGINE

        /**
         * Human-friendly engine label for notification copy: the catalog's
         * short name, as everywhere else in the UI (#85). Unknown → the raw name.
         */
        fun displayName(engineName: String): String =
            EngineCatalog.byName(engineName)?.displayName
                ?: when (engineName) {
                    CloudApiVoiceCatalog.ENGINE -> "Cloud"
                    KittenDirectVoiceCatalog.ENGINE -> "Kitten"
                    KokoroDirectVoiceCatalog.ENGINE -> "Kokoro"
                    KokoroGermanVoiceCatalog.ENGINE -> "Kokoro German"
                    else -> BuildTypeEngines.displayName(engineName) ?: engineName
                }
    }
}
