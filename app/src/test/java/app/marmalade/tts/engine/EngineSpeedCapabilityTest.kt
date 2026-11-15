package app.marmalade.tts.engine

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import app.marmalade.tts.data.SettingsRepository
import app.marmalade.tts.engine.kitten.KittenDirectEngine
import app.marmalade.tts.phonemizer.SharedEspeakData
import app.marmalade.tts.ui.screen.NoOpPreferencesDataStore
import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Pins which engines honour `speed` themselves. Pocket can't — its graphs
 * take no speed input (issue #7) — and Kitten shouldn't, because its
 * speed tensor saturates and slurs (2026-09-12; Kokoro's did too, until
 * #209 removed it). Both let the services time-stretch instead (`applySpeedFallback`); the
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
    private val espeak = SharedEspeakData(
        targetDir = File(ctx.filesDir, "espeak-ng-data"),
        dataVersion = "test",
        copyAssets = { },
    )

    @Test
    fun `pocket cannot do speed natively`() {
        assertFalse(PocketEngine(ctx, settings).supportsNativeSpeed)
        assertFalse(PocketDevEngine(ctx).supportsNativeSpeed)
    }

    /**
     * Kitten saturates worse than Kokoro did (~2.2x for a requested 3.0x)
     * — 2.5x and 3.0x render
     * byte-identical audio at about 1.85x — so the user's rate is a
     * time-stretch too. Its per-voice priors are unaffected: they're the
     * voice's blessed pace, not a user rate, and stay in the tensor
     * (pinned by [KittenSpeedPriorTest]).
     */
    @Test
    fun `kitten defers user speed to the time-stretch`() {
        assertFalse(KittenDirectEngine(ctx, settings, espeak).supportsNativeSpeed)
    }
}
