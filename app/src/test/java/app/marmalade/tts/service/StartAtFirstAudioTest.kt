package app.marmalade.tts.service

import android.media.AudioFormat
import android.speech.tts.TextToSpeech
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** A cloud voice starts the client's audio at its first sound, so a stand-in can have its own rate (#319). */
@RunWith(RobolectricTestRunner::class)
class StartAtFirstAudioTest {

    private val inner = FakeSynthesisCallback()
    private val callback = StartAtFirstAudio(inner)
    private val pcm = ByteArray(4)

    private fun declare(rate: Int) = callback.start(rate, AudioFormat.ENCODING_PCM_16BIT, 1)

    private fun startedRates() = inner.events.filterIsInstance<FakeSynthesisCallback.Event.Start>().map { it.sampleRate }

    @Test
    fun `nothing starts before the first audio, and then at the last rate declared`() {
        assertEquals(TextToSpeech.SUCCESS, declare(44_100))
        assertTrue(callback.hasStarted())
        assertEquals(emptyList<Any>(), inner.events)
        declare(24_000) // the stand-in's
        callback.audioAvailable(pcm, 0, 4)
        callback.audioAvailable(pcm, 0, 4)
        callback.done()
        assertEquals(listOf(24_000), startedRates())
        assertEquals(4, inner.events.size)
        assertEquals("too late", TextToSpeech.ERROR, declare(48_000))
    }

    /** A blank request speaks nothing and is a success: started, then done. */
    @Test
    fun `done with no audio starts first`() {
        declare(24_000)
        callback.done()
        assertEquals(listOf(24_000), startedRates())
        assertEquals(2, inner.events.size)
    }

    /** The framework only records an error before a start; done() is what tells the client. */
    @Test
    fun `an error before any audio is followed by done, with no start`() {
        declare(24_000)
        callback.error(TextToSpeech.ERROR_NETWORK)
        assertEquals(emptyList<Int>(), startedRates())
        assertEquals(2, inner.events.size)
        assertFalse(inner.events.last() is FakeSynthesisCallback.Event.Start)
    }

    /** Review L5: the service's own done() after an error isn't a second one for the client. */
    @Test
    fun `a done after an error is not passed on twice`() {
        declare(24_000)
        callback.error(TextToSpeech.ERROR_NOT_INSTALLED_YET)
        callback.done()
        assertEquals(1, inner.events.count { it == FakeSynthesisCallback.Event.Done })
    }

    @Test
    fun `an error after audio is passed on alone`() {
        declare(24_000)
        callback.audioAvailable(pcm, 0, 4)
        callback.error()
        assertEquals(3, inner.events.size)
    }
}
