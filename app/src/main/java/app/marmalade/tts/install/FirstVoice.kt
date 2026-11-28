package app.marmalade.tts.install

import app.marmalade.tts.data.HiddenLanguages
import app.marmalade.tts.data.PocketLanguages
import app.marmalade.tts.data.PocketVoiceCatalog
import app.marmalade.tts.data.SmallPocket
import app.marmalade.tts.service.TtsLocales
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * The first voice, when the phone has none (#235). There is no built-in voice
 * any more, so a fresh install, and a 1.3.x install whose only engine was
 * Kitten or Kokoro, can't speak until the user downloads one. With Marmalade
 * as the system engine, TalkBack is silent meanwhile (it doesn't fall back on
 * another engine), an accepted rough edge of this release (Max, 2026-11-18):
 * no relay to another engine, no download without asking. The mitigation is a
 * one-tap offer: a card on Speak ([app.marmalade.tts.ui.screen.FirstVoicePrompt])
 * and, after an update, one notification
 * ([app.marmalade.tts.service.FirstVoiceNotification]), which since #267 goes
 * to everyone the update finds without Pocket ([pocketNeeded]).
 */
object FirstVoice {

    /**
     * The engine to offer: Pocket for [language] (the system's first
     * language), else English Pocket, which also covers a language no Pocket
     * model speaks or one that is hidden ([HiddenLanguages], #264: Hindi).
     */
    fun engineFor(language: String?): EngineDescriptor {
        val code = language?.lowercase()?.substringBefore('-')?.substringBefore('_')
        return PocketLanguages.all.firstOrNull { it.code == code }
            ?.let { EngineCatalog.byName(it.engine) }
            ?.takeIf { !it.developerOnly && !HiddenLanguages.hidesEngine(it.name) }
            ?: requireNotNull(EngineCatalog.byName(PocketVoiceCatalog.ENGINE))
    }

    /**
     * Whether the phone needs a first voice: no on-device engine is
     * [installed]. Any engine counts, not only Pocket, so someone with just
     * a VITS voice pack isn't told to download English; a hidden language's
     * engine ([HiddenLanguages], #264: Pocket Hindi from a test build) doesn't.
     */
    fun needed(installed: (engineName: String) -> Boolean): Boolean =
        EngineCatalog.all.none { !HiddenLanguages.hidesEngine(it.name) && installed(it.name) }

    /**
     * The Pocket engine that speaks [language] (ISO-639-1 or -3), or null when
     * there is none to install: no Pocket model speaks it, or it is hidden
     * ([HiddenLanguages], #264: Hindi, Chinese) or developer-only. Unlike
     * [engineFor], never English Pocket in another language's place.
     */
    fun pocketEngineFor(language: String?): EngineDescriptor? {
        val code = TtsLocales.toIso2Language(language) ?: return null
        if (code == TtsLocales.BASELINE_LANGUAGE) return EngineCatalog.byName(PocketVoiceCatalog.ENGINE)
        return PocketLanguages.all.firstOrNull { it.code == code }
            ?.let { EngineCatalog.byName(it.engine) }
            ?.takeIf { !it.developerOnly && !HiddenLanguages.hidesEngine(it.name) }
    }

    /** A Pocket engine: English Pocket, a language's, or Small Pocket (#219). */
    fun isPocket(engineName: String): Boolean = PocketLanguages.isPocket(engineName) || engineName == SmallPocket.ENGINE

    /**
     * Whether the phone lacks Pocket (#267): no Pocket engine ([isPocket])
     * is [installed], a hidden language's aside. What the update's
     * notification asks for, also of someone who still speaks with another
     * engine (a VITS pack, a screen-reader grace user's Kitten or Kokoro).
     */
    fun pocketNeeded(installed: (engineName: String) -> Boolean): Boolean =
        EngineCatalog.all.none { isPocket(it.name) && !HiddenLanguages.hidesEngine(it.name) && installed(it.name) }

    /**
     * The catalog engines whose files can speak now, each verified on disk
     * ([EngineInstaller.usableOnDisk]). For a check at process start, where
     * [EngineInstaller.state]'s first value only says the directory exists: a
     * Pocket download from before v35 has one but can't speak (#241).
     */
    suspend fun usableEngines(installer: EngineInstaller): Set<String> =
        EngineCatalog.all.map { it.name }.filterTo(HashSet()) { installer.usableOnDisk(it) }
}

/**
 * Starts first-voice downloads for the card and the notification, in a scope
 * of its own so leaving Speak doesn't cancel them. Progress and failure reach
 * every screen through [EngineInstaller.state], which the Engines screen
 * shares.
 */
@Singleton
class FirstVoiceDownloads internal constructor(
    private val installer: EngineInstaller,
    private val scope: CoroutineScope,
) {
    @Inject
    constructor(installer: EngineInstaller) : this(installer, CoroutineScope(SupervisorJob() + Dispatchers.IO))

    /** Downloads started and not yet finished, so a second tap doesn't start another. */
    private val starting = ConcurrentHashMap.newKeySet<String>()

    /** Download [engineName], unless it is already downloading. */
    fun download(engineName: String) {
        if (installer.state(engineName).value.isInFlight || !starting.add(engineName)) return
        scope.launch {
            try {
                installer.install(engineName) {}
            } finally {
                starting.remove(engineName)
            }
        }
    }
}
