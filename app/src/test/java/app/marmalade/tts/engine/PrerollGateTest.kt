package app.marmalade.tts.engine

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Pins [PrerollGate], the speed-aware pre-roll behind the Kokoro-at-2×
 * between-sentence underrun fix (measured 2026-09-19 on the Pixel 8a:
 * warm RTF 0.51–0.56 on the engine clock ≈ realtime with no headroom
 * once a 2× time-stretch halves the played duration).
 */
class PrerollGateTest {

    /** Feed [renders] as (renderMs, audioMs) chunks; return emit counts after each. */
    private fun emitsPerChunk(
        playbackRate: Float,
        renders: List<Pair<Long, Long>>,
    ): Pair<PrerollGate<Int>, List<Int>> {
        val gate = PrerollGate<Int>(playbackRate, totalChunks = renders.size)
        val counts = renders.mapIndexed { idx, (renderMs, audioMs) ->
            gate.onChunkRendered(idx, renderMs, audioMs).size
        }
        return gate to counts
    }

    @Test
    fun `realtime headroom at 1x keeps K at 1 and emits as rendered`() {
        // The measured 8a warm case: RTF ~0.55, no stretch.
        val (gate, counts) = emitsPerChunk(1.0f, List(4) { 550L to 1000L })
        assertEquals(1, gate.prerollChunks)
        assertEquals(listOf(1, 1, 1, 1), counts)
        assertEquals(0, gate.drain().size)
    }

    @Test
    fun `same engine at 1_5x still has headroom so K stays 1`() {
        // 0.55 × 1.5 = 0.825 played RTF, under the 0.9 margin: no arbitrary
        // speed threshold, the decision falls out of the measured rate.
        val (gate, counts) = emitsPerChunk(1.5f, List(3) { 550L to 1000L })
        assertEquals(1, gate.prerollChunks)
        assertEquals(listOf(1, 1, 1), counts)
    }

    @Test
    fun `the measured 2x underrun case holds a chunk once the text is long enough`() {
        // RTF 0.56 → played RTF 1.12, deficit 0.22 per chunk. Two or three
        // chunks add up to under half a chunk (0.22, 0.44): play at once.
        // Four chunks reach 0.66: bank one.
        for (n in 2..3) {
            val (gate, counts) = emitsPerChunk(2.0f, List(n) { 1120L to 2000L })
            assertEquals("n=$n", 1, gate.prerollChunks)
            assertEquals(List(n) { 1 }, counts)
        }
        val (gate, counts) = emitsPerChunk(2.0f, List(4) { 1120L to 2000L })
        assertEquals(2, gate.prerollChunks)
        assertEquals(listOf(0, 2, 1, 1), counts)
    }

    @Test
    fun `a hair over the margin at 1x no longer costs a whole chunk`() {
        // Device case (thermally throttled 8a, 2026-09-28): chunk 0 rendered
        // 4297 ms for 4712 ms of audio, played RTF 0.91 at 1.0× over a
        // 5-chunk paragraph. Shortfall 4 × 0.012 ≈ 0.05 chunk-lengths —
        // ceil held a whole ~4.3 s chunk for it (K=2); round keeps K=1.
        val (gate, counts) = emitsPerChunk(1.0f, List(5) { 4297L to 4712L })
        assertEquals(1, gate.prerollChunks)
        assertEquals(listOf(1, 1, 1, 1, 1), counts)
    }

    @Test
    fun `RTF 0_6 at 2x over five chunks banks one chunk not two`() {
        // Played RTF 1.2, deficit 0.3, shortfall 4 × 0.3 = 1.2 chunk-lengths:
        // round → K=2 where ceil gave 3.
        val (gate, counts) = emitsPerChunk(2.0f, List(5) { 600L to 1000L })
        assertEquals(2, gate.prerollChunks)
        assertEquals(listOf(0, 2, 1, 1, 1), counts)
    }

    @Test
    fun `an extra chunk is held from half a chunk of shortfall up`() {
        // Two chunks at 1.0×: shortfall = deficit = RTF − 0.9.
        assertEquals(1, emitsPerChunk(1.0f, List(2) { 1350L to 1000L }).first.prerollChunks) // 0.45
        assertEquals(2, emitsPerChunk(1.0f, List(2) { 1450L to 1000L }).first.prerollChunks) // 0.55
    }

    @Test
    fun `mild deficit on a long text banks one chunk not the whole text`() {
        // played RTF 1.02 over 8 chunks: 7 × 0.12 (vs the 0.9 margin) = 0.84
        // chunk-lengths of shortfall → K=2.
        val (gate, counts) = emitsPerChunk(2.0f, List(8) { 1020L to 2000L })
        assertEquals(2, gate.prerollChunks)
        assertEquals(listOf(0, 2, 1, 1, 1, 1, 1, 1), counts)
    }

    @Test
    fun `K is capped so TTFA stays bounded`() {
        // Grossly sub-realtime: uncapped K would be 1 + round(9 × 1.1) = 11.
        val (gate, _) = emitsPerChunk(2.0f, List(10) { 4000L to 2000L })
        assertEquals(PrerollGate.MAX_PREROLL_CHUNKS, gate.prerollChunks)
    }

    @Test
    fun `playback waits for at most one extra chunk`() {
        // Played RTF 1.4 over 5 chunks: shortfall 4 × 0.5 = 2 chunk-lengths
        // would round to K=3; the cap (Max, 2026-09-28) holds one chunk and
        // accepts short pauses between the sentences after it.
        val (gate, counts) = emitsPerChunk(2.0f, List(5) { 700L to 1000L })
        assertEquals(2, gate.prerollChunks)
        assertEquals(listOf(0, 2, 1, 1, 1), counts)
    }

    @Test
    fun `a single-chunk utterance never waits`() {
        val (gate, counts) = emitsPerChunk(2.0f, listOf(4000L to 2000L))
        assertEquals(listOf(1), counts)
        assertEquals(0, gate.drain().size)
    }

    @Test
    fun `last chunk always flushes even inside the preroll window`() {
        // K would be 3, but the text only has 2 chunks: chunk 1 is the last,
        // so it flushes rather than waiting for a chunk 2 that never comes.
        val gate = PrerollGate<Int>(playbackRate = 2.0f, totalChunks = 2, maxPreroll = 3)
        assertEquals(0, gate.onChunkRendered(0, 4000L, 2000L).size)
        assertEquals(2, gate.onChunkRendered(1, 4000L, 2000L).size)
    }

    @Test
    fun `drain returns held chunks when the producer ends early`() {
        // 3 nominal chunks, K=3, but chunk 2 phonemized to nothing so
        // onChunkRendered is never called for it: the flush never triggers
        // and drain() must hand back chunks 0 and 1 in order.
        val gate = PrerollGate<Int>(playbackRate = 2.0f, totalChunks = 3, maxPreroll = 3)
        gate.onChunkRendered(0, 4000L, 2000L)
        gate.onChunkRendered(1, 4000L, 2000L)
        assertEquals(listOf(0, 1), gate.drain())
        assertEquals(0, gate.drain().size)
    }

    @Test
    fun `zero-length audio on chunk 0 leaves K at 1`() {
        val gate = PrerollGate<Int>(playbackRate = 2.0f, totalChunks = 3)
        gate.onChunkRendered(0, 100L, 0L)
        assertEquals(1, gate.prerollChunks)
    }

    // -- prerollChunksFor: the gate's K as a pure function (#13 E) --

    @Test
    fun `the up-front K uses the gate's formula`() {
        fun k(rate: Float, chunks: Int, rtf: Double) = PrerollGate.prerollChunksFor(rate, chunks, rtf)
        assertEquals(1, k(1.0f, 4, 0.55))       // the 8a warm case at 1×
        assertEquals(1, k(1.5f, 3, 0.55))       // played 0.825, under the margin
        assertEquals(1, k(2.0f, 3, 0.56))       // shortfall 0.44
        assertEquals(2, k(2.0f, 4, 0.56))       // shortfall 0.66
        assertEquals(1, k(1.0f, 2, 1.35))       // shortfall 0.45
        assertEquals(2, k(1.0f, 2, 1.45))       // shortfall 0.55
        assertEquals(PrerollGate.MAX_PREROLL_CHUNKS, k(2.0f, 10, 2.0))
        assertEquals(3, PrerollGate.prerollChunksFor(2.0f, 5, 0.7, maxPreroll = 3))
    }

    @Test
    fun `a single chunk, an unknown RTF or no playback rate never waits`() {
        assertEquals(1, PrerollGate.prerollChunksFor(2.0f, 1, 4.0))
        assertEquals(1, PrerollGate.prerollChunksFor(2.0f, 5, Double.NaN))
        assertEquals(1, PrerollGate.prerollChunksFor(0f, 5, 4.0))
    }

    @Test
    fun `the gate decides the same K from chunk 0 as the function from its RTF`() {
        for (rate in listOf(0.5f, 1.0f, 1.25f, 1.5f, 2.0f, 3.0f)) {
            for (chunks in 1..8) {
                for (renderMs in listOf(200L, 450L, 550L, 700L, 900L, 1120L, 1450L, 4000L)) {
                    val gate = PrerollGate<Int>(rate, chunks)
                    gate.onChunkRendered(0, renderMs, 1000L)
                    assertEquals(
                        "rate=$rate chunks=$chunks render=$renderMs",
                        PrerollGate.prerollChunksFor(rate, chunks, renderMs / 1000.0),
                        gate.prerollChunks,
                    )
                }
            }
        }
    }

    // -- streamBankMs: pre-roll in banked audio (KokoroDirect streamed, #13) --

    @Test
    fun `no bank at or under the realtime margin`() {
        assertNear(0, PrerollGate.streamBankMs(1.0f, 0.85, 60_000))
        assertNear(0, PrerollGate.streamBankMs(1.0f, 0.9, 60_000))
        assertNear(0, PrerollGate.streamBankMs(1.5f, 0.55, 60_000)) // played 0.825
    }

    @Test
    fun `the bank covers the deficit of a short text`() {
        // 1.25x at RTF 0.85: played 1.0625; 4 s of audio plays in 3.2 s,
        // deficit 3.2 s x 0.1625 = 520 ms of render = 489 ms played.
        assertNear(489, PrerollGate.streamBankMs(1.25f, 0.85, 4_000))
        // 2x at RTF 0.6: played 1.2; 10 s of audio, 5 s played x 0.3 = 1.5 s render = 1.25 s played.
        assertNear(1_250, PrerollGate.streamBankMs(2.0f, 0.6, 10_000))
    }

    @Test
    fun `a long text's bank is capped in render time`() {
        // 1.5x at RTF 0.85: played 1.275. The cap renders 2 s = 1568 ms played,
        // however long the text.
        assertNear(1_568, PrerollGate.streamBankMs(1.5f, 0.85, 600_000))
        assertNear(1_568, PrerollGate.streamBankMs(1.5f, 0.85, 60_000))
        assertNear(784, PrerollGate.streamBankMs(1.5f, 0.85, 600_000, capRenderMs = 1_000))
    }

    @Test
    fun `an unknown RTF, no playback rate or no audio never banks`() {
        assertNear(0, PrerollGate.streamBankMs(2.0f, Double.NaN, 60_000))
        assertNear(0, PrerollGate.streamBankMs(0f, 4.0, 60_000))
        assertNear(0, PrerollGate.streamBankMs(2.0f, 4.0, 0))
    }

    private fun assertNear(expected: Long, actual: Long) =
        assertEquals(expected.toDouble(), actual.toDouble(), 1.0)
}
