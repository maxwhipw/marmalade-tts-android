package app.marmalade.tts.service

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** C L2: a stop that comes before a start reaches startForeground waits for it. */
class KeepalivePendingStartsTest {

    @Test
    fun `with no start on its way a stop stops at once`() {
        val p = PendingStarts()
        assertTrue(p.stopNow())
        p.started()
        assertFalse(p.foregrounded())
        assertTrue(p.stopNow())
    }

    @Test
    fun `a stop during a start is left to the service, which stops once foreground`() {
        val p = PendingStarts()
        p.started()
        assertFalse("stopService now would crash the app", p.stopNow())
        assertTrue("the service stops itself", p.foregrounded())
        assertTrue(p.stopNow())
    }

    @Test
    fun `the last request wins - a start after the stop keeps the service`() {
        val p = PendingStarts()
        p.started()
        assertFalse(p.stopNow())
        p.started()
        assertFalse(p.foregrounded())
        assertFalse(p.foregrounded())
    }

    @Test
    fun `with two starts on their way the stop waits for the second`() {
        val p = PendingStarts()
        p.started()
        p.started()
        assertFalse(p.stopNow())
        assertFalse(p.foregrounded())
        assertTrue(p.foregrounded())
    }
}
