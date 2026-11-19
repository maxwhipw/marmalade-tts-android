package app.marmalade.tts.engine

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import app.marmalade.tts.data.SettingsRepository
import app.marmalade.tts.ui.screen.NoOpPreferencesDataStore
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Pins which engines honour `speed` themselves. Pocket can't — its graphs
 * take no speed input (issue #7) — so it lets the services time-stretch
 * instead (`applySpeedFallback`; Kitten and Kokoro did too, their speed
 * tensors saturated and slurred, until #235 and #209 removed them). The
 * default in [TtsEngine] stays true for engines that do their own rate,
 * e.g. the cloud providers. Each value here is a decision, not an
 * accident: flipping one silently re-routes that engine's audio through
 * (or around) the Tempo stage.
 *
 * Robolectric only for a Context: constructing an engine touches nothing
 * but its own field initialisers, and no model is loaded here.
 */
@RunWith(RobolectricTestRunner::class)
class EngineSpeedCapabilityTest {

    private val ctx: Context = ApplicationProvider.getApplicationContext()
    private val settings = SettingsRepository(NoOpPreferencesDataStore)

    @Test
    fun `pocket cannot do speed natively`() {
        assertFalse(PocketEngine(ctx, settings).supportsNativeSpeed)
        assertFalse(PocketDevEngine(ctx).supportsNativeSpeed)
    }
}
