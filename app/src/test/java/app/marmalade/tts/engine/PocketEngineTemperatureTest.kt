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
            // No download on disk, so a voice it lacks renders as the engine's
            // default voice, and takes the default voice's lock, not its own.
            val default = PocketLanguages.defaultVoiceKeyFor(engine.engineName)
            val rendered = engine.voiceToRender("${engine.engineName}:not-downloaded")
            assertEquals(default, rendered)
            val locks = mapOf(default to 1.0f, "not-downloaded" to 0.5f)
            assertEquals(
                engine.engineName,
                PocketTemperature.Choice(1.0f, Source.LOCKED),
                engine.temperatureFor(rendered, locks),
            )
            assertEquals(
                engine.engineName,
                PocketTemperature.Choice(PocketTemperature.DEFAULT, Source.DEFAULT),
                engine.temperatureFor(rendered, locks = mapOf("someone-else" to 0.7f)),
            )
        }
    }
}
