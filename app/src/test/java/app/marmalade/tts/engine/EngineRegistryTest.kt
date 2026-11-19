package app.marmalade.tts.engine

import app.marmalade.tts.data.CloudApiVoiceCatalog
import app.marmalade.tts.data.PocketDevVoiceCatalog
import app.marmalade.tts.data.SmallPocket
import app.marmalade.tts.data.PocketLanguages
import app.marmalade.tts.data.PocketVoiceCatalog
import app.marmalade.tts.data.RetiredKitten
import app.marmalade.tts.data.RetiredKokoro
import app.marmalade.tts.data.VitsVoiceCatalog
import app.marmalade.tts.engine.vits.VitsDirectEngine
import app.marmalade.tts.install.EngineCatalog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The one engine table. Narrowing is where the original bug was — the cloud
 * and dev-Pocket engines were absent from one of the duplicated dispatch
 * lists, so aliases pointing at them were synthesized with the default
 * engine (Kokoro then) and no error was raised anywhere.
 */
class EngineRegistryTest {

    private class NamedEngine(override val engineName: String) : TtsEngine {
        override val sampleRate: Int = 24_000
        override fun isInstalled(): Boolean = true
        override fun isLoaded(): Boolean = false
        override fun ensureModelLoaded() = Unit
        override suspend fun synthesize(
            text: String,
            voiceId: String,
            speed: Float,
            phonemizationLanguage: String?,
            expressiveness: Float?,
            sentencePauseMs: Int,
        ): SynthAudio = SynthAudio(ShortArray(0), sampleRate)
        override fun release() = Unit
    }

    private val all = EngineRegistry.ENGINE_NAMES.map(::NamedEngine)
    private val registry = EngineRegistry(all)

    @Test
    fun `every engine the app can alias survives narrowing`() {
        val engines = listOf(
            PocketVoiceCatalog.ENGINE,
            PocketDevVoiceCatalog.ENGINE,
            VitsVoiceCatalog.ENGINE,
            CloudApiVoiceCatalog.ENGINE,
        ) + PocketLanguages.engineNames
        for (engine in engines) {
            assertEquals(engine, EngineRegistry.knownEngineOrDefault(engine))
            assertEquals(engine, EngineRegistry.engineNameFor("$engine:voice"))
        }
    }

    @Test
    fun `unknown engine falls back to the default`() {
        assertEquals(EngineRegistry.DEFAULT_ENGINE, EngineRegistry.knownEngineOrDefault("piper-en-us-v1"))
        assertEquals(EngineRegistry.DEFAULT_ENGINE, EngineRegistry.knownEngineOrDefault(""))
        // English Pocket since #235 (Kitten before it, never Kokoro: Kokoro
        // spoke no English since #171).
        assertEquals(PocketVoiceCatalog.ENGINE, EngineRegistry.DEFAULT_ENGINE)
    }

    @Test
    fun `the removed Kokoro engines route to the default`() {
        // #209: a retired Kokoro voice id that slips past liveVoiceId lands on English Pocket.
        for (engine in RetiredKokoro.ENGINES) {
            assertFalse(engine, engine in EngineRegistry.ENGINE_NAMES)
            assertEquals(EngineRegistry.DEFAULT_ENGINE, EngineRegistry.knownEngineOrDefault(engine))
            assertEquals(EngineRegistry.DEFAULT_ENGINE, EngineRegistry.engineNameFor("$engine:voice"))
        }
        assertSame(registry[PocketVoiceCatalog.ENGINE], registry[RetiredKokoro.ENGINE])
    }

    @Test
    fun `the removed Kitten engines route to the default`() {
        // #235: Kitten is gone; a 1.3.x Kitten voice id that slips past
        // liveVoiceId lands on English Pocket.
        for (engine in RetiredKitten.ENGINES) {
            assertFalse(engine, engine in EngineRegistry.ENGINE_NAMES)
            assertEquals(EngineRegistry.DEFAULT_ENGINE, EngineRegistry.knownEngineOrDefault(engine))
            assertEquals(EngineRegistry.DEFAULT_ENGINE, EngineRegistry.engineNameFor("$engine:Bella"))
        }
        assertEquals(PocketVoiceCatalog.ENGINE, EngineRegistry.engineNameFor(RetiredKitten.voiceId("Bella")))
        assertSame(registry[PocketVoiceCatalog.ENGINE], registry[RetiredKitten.ENGINE])
        assertNull(registry.find(RetiredKitten.ENGINE))
    }

    @Test
    fun `malformed voice ids route to the default`() {
        assertEquals(EngineRegistry.DEFAULT_ENGINE, EngineRegistry.engineNameFor("no-separator"))
        assertEquals(EngineRegistry.DEFAULT_ENGINE, EngineRegistry.engineNameFor(":leading"))
        assertEquals(EngineRegistry.DEFAULT_ENGINE, EngineRegistry.systemTtsEngineNameFor(""))
        assertNull(EngineRegistry.enginePrefixOf("no-separator"))
    }

    @Test
    fun `system TTS never routes to the developer-only engine`() {
        assertFalse(EngineRegistry.isSystemTtsEngine(PocketDevVoiceCatalog.ENGINE))
        assertEquals(
            EngineRegistry.DEFAULT_ENGINE,
            EngineRegistry.systemTtsEngineNameFor("${PocketDevVoiceCatalog.ENGINE}:alba"),
        )
        // Nor to small Pocket while it's developer-only (#219). Everything
        // else, cloud included, is a system-TTS engine.
        assertFalse(EngineRegistry.isSystemTtsEngine(SmallPocket.ENGINE))
        assertEquals(
            EngineRegistry.ENGINE_NAMES - PocketDevVoiceCatalog.ENGINE - SmallPocket.ENGINE,
            EngineRegistry.SYSTEM_TTS_ENGINE_NAMES,
        )
        assertTrue(EngineRegistry.isSystemTtsEngine(CloudApiVoiceCatalog.ENGINE))
    }

    @Test
    fun `lookup returns the named engine and degrades unknown names to English Pocket`() {
        for (engine in all) assertSame(engine, registry[engine.engineName])
        assertSame(registry[PocketVoiceCatalog.ENGINE], registry["piper-en-us-v1"])
        assertNull(registry.find("piper-en-us-v1"))
    }

    @Test
    fun `on-device excludes only the cloud engine, warm-up also skips developer-only`() {
        assertEquals(
            EngineRegistry.ENGINE_NAMES - CloudApiVoiceCatalog.ENGINE,
            registry.onDevice.map { it.engineName },
        )
        assertEquals(
            listOf(PocketVoiceCatalog.ENGINE) + PocketLanguages.engineNames + VitsVoiceCatalog.ENGINE,
            registry.warmable.map { it.engineName },
        )
    }

    @Test
    fun `engine classes name themselves after their catalogs`() {
        // The registry keys instances by TtsEngine.engineName; a drift here
        // would silently route every request for that engine to English Pocket.
        assertEquals(PocketVoiceCatalog.ENGINE, PocketEngine.ENGINE_NAME)
        assertEquals(VitsVoiceCatalog.ENGINE, VitsDirectEngine.ENGINE_NAME)
    }

    @Test
    fun `display names for notification copy`() {
        assertEquals("Pocket TTS", EngineRegistry.displayName(PocketVoiceCatalog.ENGINE))
        assertEquals("Cloud", EngineRegistry.displayName(CloudApiVoiceCatalog.ENGINE))
        assertEquals("mystery", EngineRegistry.displayName("mystery"))
        // Notifications name an engine as the rest of the UI does (#85).
        EngineCatalog.all.forEach { assertEquals(it.displayName, EngineRegistry.displayName(it.name)) }
    }
}
