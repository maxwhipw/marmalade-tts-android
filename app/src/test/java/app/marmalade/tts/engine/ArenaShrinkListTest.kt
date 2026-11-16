package app.marmalade.tts.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Pins when a run asks ORT to shrink the CPU arena (#216): never in a 32-bit
 * process, which has no arena, so the request would fail every run.
 */
class ArenaShrinkListTest {

    @Test
    fun `a 32-bit process never asks to shrink`() {
        assertNull(arenaShrinkList(requested = true, is64BitProcess = false))
    }

    @Test
    fun `a 64-bit process shrinks the CPU arena when asked`() {
        assertEquals("cpu:0", arenaShrinkList(requested = true, is64BitProcess = true))
    }

    @Test
    fun `no request, no shrink`() {
        assertNull(arenaShrinkList(requested = false, is64BitProcess = true))
        assertNull(arenaShrinkList(requested = false, is64BitProcess = false))
    }
}
