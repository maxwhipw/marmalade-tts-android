package app.marmalade.tts.engine.pocket

import app.marmalade.tts.engine.pocket.PocketBundle.StateDtype
import app.marmalade.tts.engine.pocket.PocketBundle.StateFill
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Test

/** #181: every Pocket engine shares one copy of each read-only init state set. */
class PocketInitStatesTest {

    private fun manifest(rows: Long) = listOf(
        PocketBundle.StateSpec(0, "state_0", "out_state_0", StateDtype.FLOAT32, StateFill.NAN, longArrayOf(2, 1, rows, 16, 64)),
        PocketBundle.StateSpec(1, "state_1", "out_state_1", StateDtype.FLOAT32, StateFill.EMPTY, longArrayOf(0)),
        PocketBundle.StateSpec(2, "state_2", "out_state_2", StateDtype.INT64, StateFill.ZEROS, longArrayOf(1)),
    )

    @Test
    fun `engines with the same manifest share one set until the last lets go`() {
        val pool = PocketInitStates()
        // Separate parses of the same bundle.json: equal content, distinct arrays.
        val spanish = pool.acquire(manifest(448))
        val french = pool.acquire(manifest(448))
        assertSame(spanish, french)
        assertEquals(1, pool.size)

        pool.release(spanish)
        assertEquals("French still holds it", 1, pool.size)
        assertSame(french, pool.acquire(manifest(448)))

        pool.release(french)
        pool.release(french)
        assertEquals(0, pool.size)
        assertNotSame("made again after the last release", french, pool.acquire(manifest(448)))
    }

    @Test
    fun `a different cache length is a different set`() {
        val pool = PocketInitStates()
        val short = pool.acquire(manifest(384))
        val long = pool.acquire(manifest(448))
        assertNotSame(short, long)
        assertEquals(2, pool.size)
        pool.release(short)
        assertEquals(1, pool.size)
    }

    @Test
    fun `releasing states the pool never handed out is ignored`() {
        val pool = PocketInitStates()
        pool.acquire(manifest(448))
        pool.release(initStates(manifest(448)))
        assertEquals(1, pool.size)
    }
}
