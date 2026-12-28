package app.marmalade.tts.service

import android.content.Intent
import app.marmalade.tts.service.LockScreenWatch.Companion.afterBroadcast
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** When the playback notification may quote the text again (#128, #308 L5). */
class LockScreenWatchTest {

    private val locked = { true }
    private val notLocked = { false }

    @Test
    fun `screen off hides the quote and USER_PRESENT brings it back`() {
        assertEquals(false, afterBroadcast(Intent.ACTION_SCREEN_OFF, true, notLocked))
        assertEquals(true, afterBroadcast(Intent.ACTION_USER_PRESENT, false, locked))
    }

    @Test
    fun `a screen woken inside the lock delay quotes again without USER_PRESENT`() {
        assertEquals(true, afterBroadcast(Intent.ACTION_SCREEN_ON, false, notLocked))
    }

    @Test
    fun `a screen woken onto the lock screen keeps the quote hidden`() {
        assertEquals(false, afterBroadcast(Intent.ACTION_SCREEN_ON, false, locked))
        assertNull(afterBroadcast(Intent.ACTION_SCREEN_ON, null, locked))
    }

    @Test
    fun `a late SCREEN_ON never undoes USER_PRESENT while the keyguard still reads locked`() {
        assertEquals(true, afterBroadcast(Intent.ACTION_SCREEN_ON, true, locked))
    }

    /** #477: the phone locks behind a screensaver with the screen still on. */
    @Test
    fun `a screensaver hides the quote until the phone is seen unlocked`() {
        assertEquals(false, afterBroadcast(Intent.ACTION_DREAMING_STARTED, true, notLocked))
        assertEquals(false, afterBroadcast(Intent.ACTION_DREAMING_STOPPED, false, locked))
        assertEquals(true, afterBroadcast(Intent.ACTION_DREAMING_STOPPED, false, notLocked))
        assertEquals(true, afterBroadcast(Intent.ACTION_USER_PRESENT, false, locked))
    }
}
