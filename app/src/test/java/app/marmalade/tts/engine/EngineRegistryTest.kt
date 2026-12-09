package app.marmalade.tts.engine

import app.marmalade.tts.data.CloudApiVoiceCatalog
import app.marmalade.tts.data.SmallPocket
import app.marmalade.tts.data.PocketLanguages
import app.marmalade.tts.data.PocketVoiceCatalog
import app.marmalade.tts.data.RetiredKitten
import app.marmalade.tts.data.RetiredKokoro
import app.marmalade.tts.data.KittenDirectVoiceCatalog
import app.marmalade.tts.data.KokoroDirectVoiceCatalog
import app.marmalade.tts.data.KokoroGermanVoiceCatalog
import app.marmalade.tts.data.ScreenReaderGrace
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
            SmallPocket.ENGINE,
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
    fun `Kokoro routes to itself for the screen-reader grace period`() {
        // #209 removed Kokoro; #266 keeps it registered for 2.0.0's grace
        // period, so a kept voice speaks. Everyone else's Kokoro ids move
        // before routing (liveVoiceId), and its files are deleted. With
        // Siwis held (#272) multilingual Kokoro isn't registered; Kokoro
        // German is.
        assertTrue(KokoroGermanVoiceCatalog.ENGINE in ScreenReaderGrace.ENGINES)
        for (engine in RetiredKokoro.ENGINES) {
            if (engine in ScreenReaderGrace.ENGINES) {
                assertTrue(engine, engine in EngineRegistry.ENGINE_NAMES)
                assertEquals(engine, EngineRegistry.engineNameFor("$engine:voice"))
                assertEquals(engine, registry[engine].engineName)
            } else {
                assertFalse(engine, engine in EngineRegistry.ENGINE_NAMES)
                assertNull(registry.find(engine))
            }
        }
    }

    @Test
    fun `Kitten routes to itself for the grace period, Kitten Mini to the default`() {
        // #235 removed Kitten; #266 keeps it registered for 2.0.0's grace
        // period. Kitten Mini stays gone: a 1.3.x id of it that slips past
        // liveVoiceId lands on English Pocket.
        assertEquals(RetiredKitten.ENGINE, EngineRegistry.engineNameFor(RetiredKitten.voiceId("Bella")))
        assertEquals(RetiredKitten.ENGINE, registry.find(RetiredKitten.ENGINE)?.engineName)
        assertFalse(RetiredKitten.MINI_ENGINE in EngineRegistry.ENGINE_NAMES)
        assertEquals(EngineRegistry.DEFAULT_ENGINE, EngineRegistry.engineNameFor("${RetiredKitten.MINI_ENGINE}:Bella"))
        assertSame(registry[PocketVoiceCatalog.ENGINE], registry[RetiredKitten.MINI_ENGINE])
        assertNull(registry.find(RetiredKitten.MINI_ENGINE))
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
        // Small Pocket while it's developer-only (#219). Everything else,
        // cloud included, is a system-TTS engine.
        assertFalse(EngineRegistry.isSystemTtsEngine(SmallPocket.ENGINE))
        assertEquals(
            EngineRegistry.DEFAULT_ENGINE,
            EngineRegistry.systemTtsEngineNameFor(SmallPocket.voiceId("alba")),
        )
        assertEquals(
            EngineRegistry.ENGINE_NAMES - SmallPocket.ENGINE,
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
            // Kitten and Kokoro too (#266): a grace user's kept engine warms
            // as in 1.3.x; everyone else's files are gone, so theirs skip.
            listOf(PocketVoiceCatalog.ENGINE) + PocketLanguages.engineNames + VitsVoiceCatalog.ENGINE +
                ScreenReaderGrace.ENGINES,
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
        // The missing engine with its language (#370): not just the family name.
        assertEquals("Pocket TTS English", EngineRegistry.displayName(PocketVoiceCatalog.ENGINE))
        assertEquals("Cloud", EngineRegistry.displayName(CloudApiVoiceCatalog.ENGINE))
        assertEquals("mystery", EngineRegistry.displayName("mystery"))
        // Every other engine as the rest of the UI names it (#85).
        EngineCatalog.all.forEach { assertEquals(it.fullName, EngineRegistry.displayName(it.name)) }
        EngineCatalog.all.filter { it.name != PocketVoiceCatalog.ENGINE }.forEach { assertEquals(it.displayName, it.fullName) }
        // The grace engines (#266), in no catalog, by the names 1.3.4's catalog gave them (#278).
        assertEquals("Kitten TTS Nano", EngineRegistry.displayName(KittenDirectVoiceCatalog.ENGINE))
        assertEquals("Kokoro", EngineRegistry.displayName(KokoroDirectVoiceCatalog.ENGINE))
        assertEquals("Kokoro German", EngineRegistry.displayName(KokoroGermanVoiceCatalog.ENGINE))
    }
}
