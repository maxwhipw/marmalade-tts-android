package app.marmalade.tts.service

import app.marmalade.tts.data.KittenDirectVoiceCatalog
import app.marmalade.tts.data.KokoroGermanVoiceCatalog
import app.marmalade.tts.data.PocketVoiceCatalog
import app.marmalade.tts.engine.EngineRegistry
import app.marmalade.tts.engine.SynthAudio
import app.marmalade.tts.engine.TtsEngine
import org.junit.Assert.assertEquals
import org.junit.Test

class EngineWarmupTest {

    private val loaded = ArrayList<String>()

    private inner class Engine(override val engineName: String) : TtsEngine {
        override val sampleRate: Int = 24_000
        override fun isInstalled(): Boolean = true
        override fun isLoaded(): Boolean = engineName in loaded
        override fun ensureModelLoaded() {
            loaded += engineName
        }
        override suspend fun synthesize(
            text: String,
            voiceId: String,
            speed: Float,
            phonemizationLanguage: String?,
            sentencePauseMs: Int,
        ): SynthAudio = SynthAudio(ShortArray(0), sampleRate)
        override fun release() = Unit
    }

    private val registry = EngineRegistry(
        listOf(PocketVoiceCatalog.ENGINE, KittenDirectVoiceCatalog.ENGINE, KokoroGermanVoiceCatalog.ENGINE).map { Engine(it) },
    )

    /**
     * #306 L1: on 1.4.0's first start the grace engines were warmed with the
     * rest, before start-up deleted the files of the ones nobody kept, and a
     * loaded model stayed until the process died.
     */
    @Test
    fun `only the grace engines a kept voice is on are warmed`() {
        EngineWarmup(registry, keptGraceEngines = { emptySet() }).warmInstalled()
        assertEquals(listOf(PocketVoiceCatalog.ENGINE), loaded)

        loaded.clear()
        EngineWarmup(registry, keptGraceEngines = { setOf(KittenDirectVoiceCatalog.ENGINE) }).warmInstalled()
        assertEquals(listOf(PocketVoiceCatalog.ENGINE, KittenDirectVoiceCatalog.ENGINE), loaded)
    }
}
