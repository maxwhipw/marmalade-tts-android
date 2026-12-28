package app.marmalade.tts.engine

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import app.marmalade.tts.data.SettingsRepository
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.single
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Which figure a request's pace decides on: system TTS's own, only on system TTS (#404). */
@RunWith(RobolectricTestRunner::class)
class RenderModePaceTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val scope = CoroutineScope(Dispatchers.IO + Job())
    private lateinit var settings: SettingsRepository

    @Before
    fun setUp() {
        settings = SettingsRepository(PreferenceDataStoreFactory.create(scope = scope) { File(tmp.root, "pace.preferences_pb") }, 1)
        runBlocking {
            settings.recordEngineRtf("x", 0.3)
            settings.recordSystemTtsRtf("x", 0.9, seed = null)
        }
    }

    @After
    fun tearDown() = scope.cancel()

    private suspend fun mode(pieces: Int?): RenderMode =
        RenderMode.paceFor("x", settings, tmp.root, playbackRate = 1f, pieces = pieces).pieceMode()

    @Test
    fun `the app decides on its own figure and line`() = runBlocking {
        assertEquals(RenderMode(false, 0.3, "measured", 1f, 0.6, "keeps-up"), mode(pieces = 1))
    }

    @Test
    fun `with a meter in context a request decides on system TTS's`() = runBlocking {
        // As the service runs an engine: the meter flows up into its stream, across dispatchers.
        suspend fun onSystemTts(pieces: Int?) = flow { emit(mode(pieces)) }.flowOn(Dispatchers.Default).flowOn(RenderMeter()).single()
        assertEquals(RenderMode(true, 0.9, "system", 1f, 0.8, "one-piece"), onSystemTts(pieces = 1))
        assertEquals(RenderMode(false, 0.9, "system", 1f, 0.8, "first-piece"), onSystemTts(pieces = 2))
        assertEquals("a count nobody gave", RenderMode(true, 0.9, "system", 1f, 0.8, "past-limit"), onSystemTts(pieces = null))
    }
}
