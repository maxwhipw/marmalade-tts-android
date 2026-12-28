package app.marmalade.tts.data

import android.app.Application
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.test.core.app.ApplicationProvider
import app.marmalade.tts.data.cloud.CloudJsonHttp
import app.marmalade.tts.data.cloud.CloudProviderStore
import app.marmalade.tts.ui.screen.FakeDao
import java.io.File
import java.io.IOException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The weekly budget system TTS's latency samples draw on ([VoiceLatencyTracker.recordMetered]). */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class VoiceLatencyMeteredTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    /** #445: a screen reader's "Home" and "Back" took the week's three slots and left nothing measured. */
    @Test
    fun `speech too short, too long or hung takes no slot of the week`() = runTest {
        val file = File(tempFolder.newFolder(), "settings.preferences_pb")
        val settings = SettingsRepository(PreferenceDataStoreFactory.create(scope = backgroundScope) { file })
        val store = CloudProviderStore(
            ApplicationProvider.getApplicationContext(),
            CloudJsonHttp { _, _ -> throw IOException("offline test") },
            FakeDao(emptyList()),
            settings,
        )
        val tracker = VoiceLatencyTracker(settings, store).apply { now = { 1_795_000_000_000L } }
        suspend fun heard(millis: Long, chars: Int) = tracker.recordMetered("$ENGINE:alba", ENGINE, millis, chars)

        heard(millis = 300, chars = 4)
        heard(millis = 900, chars = 2_000)
        heard(millis = 0, chars = 40)
        heard(millis = 61_000, chars = 40)
        for (millis in listOf(401L, 402L, 403L, 404L)) heard(millis, chars = 40)

        assertEquals(mapOf(ENGINE to listOf(401, 402, 403)), settings.latencySamples.first())
    }

    private companion object {
        const val ENGINE = "pocket-tts-en-v2026_04"
    }
}
