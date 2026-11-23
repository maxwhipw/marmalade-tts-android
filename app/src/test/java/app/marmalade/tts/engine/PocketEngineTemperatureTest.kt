package app.marmalade.tts.engine

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import app.marmalade.tts.data.PocketLanguages
import app.marmalade.tts.data.PocketVoiceCatalog
import app.marmalade.tts.data.SettingsRepository
import app.marmalade.tts.data.SmallPocket
import app.marmalade.tts.engine.pocket.PocketTemperature
import app.marmalade.tts.engine.pocket.PocketTemperature.Source
import app.marmalade.tts.ui.screen.NoOpPreferencesDataStore
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * #232: every Pocket engine (English, each language, Small Pocket) samples a
 * voice at its lock, by the key it renders, and at the default without one.
 */
@RunWith(RobolectricTestRunner::class)
class PocketEngineTemperatureTest {

    private val ctx: Context = ApplicationProvider.getApplicationContext()
    private val settings = SettingsRepository(NoOpPreferencesDataStore)

    private fun everyPocketEngine(): List<PocketEngine> =
        listOf(PocketEngine(ctx, settings), PocketSmallEngine(ctx, settings)) +
            PocketLanguages.all.map { PocketEngine(ctx, settings, it.engine) }

    @Test
    fun `every Pocket engine uses the voice's lock, unclipped, and the default without one`() {
        val engines = everyPocketEngine()
        assertEquals(
            setOf(PocketVoiceCatalog.ENGINE, SmallPocket.ENGINE) + PocketLanguages.all.map { it.engine },
            engines.map { it.engineName }.toSet(),
        )
        for (engine in engines) {
            // No download on disk, so any voice renders as the engine's default voice.
            val key = PocketLanguages.defaultVoiceKeyFor(engine.engineName)
            val voiceId = "${engine.engineName}:$key"
            assertEquals(key, engine.voiceToRender(voiceId))
            assertEquals(
                engine.engineName,
                PocketTemperature.Choice(1.0f, Source.LOCKED),
                engine.temperatureFor(voiceId, locks = mapOf(key to 1.0f)),
            )
            assertEquals(
                engine.engineName,
                PocketTemperature.Choice(PocketTemperature.DEFAULT, Source.DEFAULT),
                engine.temperatureFor(voiceId, locks = mapOf("someone-else" to 0.7f)),
            )
        }
    }
}
