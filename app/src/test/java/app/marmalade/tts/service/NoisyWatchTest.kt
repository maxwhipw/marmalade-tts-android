package app.marmalade.tts.service

import android.content.Context
import android.content.Intent
import android.media.AudioManager
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.shadows.ShadowLooper

/** #309 M3: headphones unplugged mid-read pause it, and only while something is being read. */
@RunWith(RobolectricTestRunner::class)
class NoisyWatchTest {

    private val ctx: Context = ApplicationProvider.getApplicationContext()
    private var pauses = 0
    private val watch = NoisyWatch(ctx) { pauses++ }

    private fun unplug() {
        ctx.sendBroadcast(Intent(AudioManager.ACTION_AUDIO_BECOMING_NOISY))
        ShadowLooper.idleMainLooper()
    }

    @Test
    fun `becoming noisy pauses while listening`() {
        watch.listening = true
        unplug()
        assertEquals(1, pauses)
    }

    @Test
    fun `nothing is paused while not listening, before or after a read`() {
        unplug()
        watch.listening = true
        watch.listening = true // set twice: registered once
        watch.listening = false
        unplug()
        assertEquals(0, pauses)
    }
}
