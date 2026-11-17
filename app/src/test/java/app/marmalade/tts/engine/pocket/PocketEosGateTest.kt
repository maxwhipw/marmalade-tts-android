package app.marmalade.tts.engine.pocket

import org.junit.Assert.assertEquals
import org.junit.Test

/** Where Pocket's EOS head ends a mini-chunk (#101). */
class PocketEosGateTest {

    /** Frames rendered for [logits] (the frame [PocketEosGate.onFrame] says is last, plus one), or all of them. */
    private fun framesRendered(gate: PocketEosGate, logits: List<Float>): Int {
        for ((i, l) in logits.withIndex()) if (gate.onFrame(i, l)) return i + 1
        return logits.size
    }

    private val speech = List(20) { -10f }

    @Test
    fun `a real end stops framesAfterEos frames after its crossing, as upstream does`() {
        val logits = speech + listOf(12.9f, -9.5f, -10.8f) + List(10) { -10f }
        val gate = PocketEosGate(framesAfterEos = 3)
        assertEquals(23, framesRendered(gate, logits))
        assertEquals(20, gate.firedAt)
    }

    @Test
    fun `a crossing confirmed two frames later still ends on the crossing's schedule`() {
        // Real ends often cross just above -4 and jump on the next frames (desktop pt: -3.9, then 8.7).
        val logits = speech + listOf(-3.9f, -5f, 8.7f) + List(10) { -10f }
        val gate = PocketEosGate(framesAfterEos = 3)
        assertEquals(23, framesRendered(gate, logits))
        assertEquals(20, gate.firedAt)
    }

    @Test
    fun `a crossing that falls back is ignored and the chunk runs on to its real end`() {
        // "Bom dia." (desktop pt, javert): -3.4 for one frame at 1.18 frames per token, then the rest of the text.
        val logits = speech + listOf(-3.4f, -7.8f, -8.2f) + speech + listOf(13.1f) + List(10) { -10f }
        val gate = PocketEosGate(framesAfterEos = 3)
        assertEquals(46, framesRendered(gate, logits))
        assertEquals(43, gate.firedAt)
        assertEquals(listOf(20 to -3.4f), gate.rejected)
    }

    @Test
    fun `a crossing that holds above the threshold through the window is a real end`() {
        // Pocket Japanese (#207, aiste, seed 5 of the preview line): the logit jumps to just under 0 at the
        // end of the text and stays there; the peak never reaches the confirmation level.
        val logits = speech + listOf(-0.01f, -0.17f, -0.39f, -0.53f, -0.75f, -0.74f, -0.77f) + List(20) { -1.5f }
        val gate = PocketEosGate(framesAfterEos = 5)
        assertEquals(25, framesRendered(gate, logits))
        assertEquals(20, gate.firedAt)
        assertEquals(emptyList<Pair<Int, Float>>(), gate.rejected)
    }

    @Test
    fun `a crossing that dips below the threshold inside the window is still ignored`() {
        // Pocket Japanese (#207, anil, seed 15): a crossing mid-text that sinks on its third frame, then the real end.
        val logits = speech + listOf(-1.37f, -3.63f, -5.48f) + speech + listOf(-0.71f, -0.12f, -0.27f) + List(20) { -1f }
        val gate = PocketEosGate(framesAfterEos = 5)
        assertEquals(48, framesRendered(gate, logits))
        assertEquals(43, gate.firedAt)
        assertEquals(listOf(20 to -1.37f), gate.rejected)
    }

    @Test
    fun `the old rule is a confirmation level at the threshold`() {
        val logits = speech + listOf(-3.4f, -7.8f, -8.2f) + speech + listOf(13.1f)
        val gate = PocketEosGate(framesAfterEos = 3, confirmLogit = PocketEosGate.THRESHOLD)
        assertEquals(23, framesRendered(gate, logits))
        assertEquals(20, gate.firedAt)
    }

    @Test
    fun `short texts wait longer after the end but confirm in the same window`() {
        // framesAfterEos 5 (≤ 4 words): the frame after the window still can't confirm the crossing.
        val logits = speech + listOf(-2f, -6f, -6f, 9f) + List(10) { -10f }
        val gate = PocketEosGate(framesAfterEos = 5)
        assertEquals(28, framesRendered(gate, logits))
        assertEquals(23, gate.firedAt)
        assertEquals(listOf(20 to -2f), gate.rejected)
    }

    @Test
    fun `a bundle's shorter tail shrinks the window so the stop frame never moves`() {
        val logits = speech + listOf(-3f, 8f, 9f) + List(10) { -10f }
        val gate = PocketEosGate(framesAfterEos = 2)
        assertEquals(22, framesRendered(gate, logits))
        assertEquals(20, gate.firedAt)
    }

    @Test
    fun `no crossing runs to the frame cap`() {
        val gate = PocketEosGate(framesAfterEos = 3)
        assertEquals(20, framesRendered(gate, speech))
        assertEquals(-1, gate.firedAt)
    }

    // pocket-tts 4.x's rule for the small English models (#219): threshold -1, no end before frame 6.

    @Test
    fun `a small model's bundle ignores logits between -4 and -1`() {
        val logits = speech + listOf(-2f, -1.5f, -2f) + speech + listOf(-0.5f, 9f, 11f) + List(10) { -10f }
        val gate = PocketEosGate(framesAfterEos = 3, threshold = -1f, minFrame = 6)
        assertEquals(46, framesRendered(gate, logits))
        assertEquals(43, gate.firedAt)
        assertEquals(emptyList<Pair<Int, Float>>(), gate.rejected)
    }

    @Test
    fun `a small model's bundle ignores an end before frame 6`() {
        // A short text's model can fire on its first frames; 4.x counts EOS only from frame 6.
        val logits = listOf(-8f, 5f, 9f, -9f, -9f, -9f, -9f, -0.5f, 10f) + List(10) { -10f }
        val gate = PocketEosGate(framesAfterEos = 5, threshold = -1f, minFrame = 6)
        assertEquals(12, framesRendered(gate, logits))
        assertEquals(7, gate.firedAt)
    }

    @Test
    fun `at a small model's real end the gate stops where the plain 4x rule does`() {
        // #219's desktop traces: the logit passed -1, then reached +5.2 or more within 3 frames, every time.
        val logits = speech + listOf(-0.4f, 5.2f, 12f) + List(10) { -10f }
        val gated = PocketEosGate(framesAfterEos = 3, threshold = -1f, minFrame = 6)
        val plain = PocketEosGate(framesAfterEos = 3, confirmLogit = -1f, threshold = -1f, minFrame = 6)
        assertEquals(framesRendered(plain, logits), framesRendered(gated, logits))
        assertEquals(20, gated.firedAt)
    }
}
