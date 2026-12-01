package app.marmalade.tts.audio

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the streaming DSP's **chunked == whole** guarantee: feeding a buffer
 * through [StreamingEffectChain] in pieces produces the exact same samples as
 * one big chunk. This is the cross-chunk state-continuity contract — if a
 * reverb ring buffer, echo delay line, or biquad filter memory reset at a seam,
 * the split result would diverge.
 *
 * Holds for every deterministic block (reverb/echo/bandpass/EQ/vol/overdrive,
 * and the Pitch/Tempo passthrough stubs). [EffectChain.applyChain] just runs
 * this engine whole-buffer, so it inherits the same output.
 *
 * Pure DSP — no `org.json`, no Android — so this runs on the plain JVM.
 */
class StreamingEffectChainTest {

    private val sr = 24_000

    private fun signal(n: Int): ShortArray =
        ShortArray(n) { i -> (1000.0 * sin(2.0 * PI * 220.0 * i / sr)).toInt().toShort() }

    private fun streamWhole(blocks: List<EffectBlock>, pcm: ShortArray): ShortArray {
        val chain = StreamingEffectChain(blocks, sr)
        return chain.process(pcm) + chain.flush()
    }

    private fun streamChunked(blocks: List<EffectBlock>, pcm: ShortArray, chunk: Int): ShortArray {
        val chain = StreamingEffectChain(blocks, sr)
        val out = ArrayList<Short>()
        var off = 0
        while (off < pcm.size) {
            val end = minOf(off + chunk, pcm.size)
            for (s in chain.process(pcm.copyOfRange(off, end))) out.add(s)
            off = end
        }
        for (s in chain.flush()) out.add(s)
        return out.toShortArray()
    }

    /**
     * #309 L16: a filter set above the voice's Nyquist frequency (the editor's
     * Lowpass slider reaches 12 kHz; VITS voices run at 16 and 22.05 kHz) was
     * unstable: a burst, then NaN. At exactly half the rate its poles sat on
     * the unit circle. The factories clamp to 0.45 × the sample rate.
     */
    @Test
    fun `filters above Nyquist stay stable`() {
        for (rate in listOf(16_000, 22_050, 24_000)) {
            val pcm = ShortArray(rate * 2) { i -> (1000.0 * sin(2.0 * PI * 220.0 * i / rate)).toInt().toShort() }
            for (block in listOf(EffectBlock.Lowpass(12_000f), EffectBlock.Highpass(12_000f), EffectBlock.Mid(12_000f, 6f), EffectBlock.Lowpass(rate / 2f))) {
                val chain = StreamingEffectChain(listOf(block), rate)
                val out = chain.process(pcm) + chain.flush()
                val peak = out.maxOf { abs(it.toInt()) }
                assertTrue("$block at $rate Hz peaked at $peak", peak <= 2_000)
                assertTrue("$block at $rate Hz went silent (NaN)", block is EffectBlock.Highpass || out.takeLast(rate / 10).any { it != 0.toShort() })
            }
        }
    }

    @Test
    fun `cave chunked equals whole`() {
        val pcm = signal(20_000)
        assertArrayEquals(
            streamWhole(EffectChain.CAVE_BLOCKS, pcm),
            streamChunked(EffectChain.CAVE_BLOCKS, pcm, 1024),
        )
    }

    @Test
    fun `telephone chunked equals whole with odd chunk size`() {
        // 777-sample chunks land seams at arbitrary offsets to stress the
        // bandpass biquad + overdrive state carry-over.
        val pcm = signal(20_000)
        assertArrayEquals(
            streamWhole(EffectChain.TELEPHONE_BLOCKS, pcm),
            streamChunked(EffectChain.TELEPHONE_BLOCKS, pcm, 777),
        )
    }

    @Test
    fun `vol + treble + reverb chunked equals whole`() {
        // Exercises the high-shelf EQ (Treble) + reverb tail across seams. An
        // ad-hoc chain rather than a preset: no shipped built-in uses Treble
        // anymore (was the Whisper preset, removed in v9), but the editor can
        // still build one, so the shelf-EQ seam coverage is worth keeping.
        val pcm = signal(20_000)
        val chain = listOf(EffectBlock.Vol(0.4f), EffectBlock.Treble(4f), EffectBlock.Reverb(20f))
        assertArrayEquals(
            streamWhole(chain, pcm),
            streamChunked(chain, pcm, 512),
        )
    }

    @Test
    fun `deep (pitch + bass) chunked equals whole`() {
        // Pins the pitch-shifter's ring buffer + phase carry-over across seams.
        val pcm = signal(20_000)
        assertArrayEquals(
            streamWhole(EffectChain.DEEP_BLOCKS, pcm),
            streamChunked(EffectChain.DEEP_BLOCKS, pcm, 640),
        )
    }

    @Test
    fun `chipmunk (pitch + tempo) chunked equals whole`() {
        // Pins the WSOLA time-stretch's input/output accumulators + the pitch
        // shifter across seams (tempo changes the output length, so this also
        // checks the emission boundary is chunk-invariant).
        val pcm = signal(20_000)
        assertArrayEquals(
            streamWhole(EffectChain.CHIPMUNK_BLOCKS, pcm),
            streamChunked(EffectChain.CHIPMUNK_BLOCKS, pcm, 900),
        )
    }

    // ── live Tempo stage (the reader's session speed) ────────────────────────

    /** Run [pcm] through a live-tempo chain in 2400-sample slices, calling [atSlice] before each. */
    private fun streamLive(
        pcm: ShortArray,
        start: Float,
        blocks: List<EffectBlock> = emptyList(),
        atSlice: (StreamingEffectChain, Int) -> Unit = { _, _ -> },
    ): ShortArray {
        val chain = StreamingEffectChain(blocks, sr, liveTempo = start)
        val out = ArrayList<Short>()
        var off = 0
        var slice = 0
        while (off < pcm.size) {
            atSlice(chain, slice++)
            val end = minOf(off + 2400, pcm.size)
            for (s in chain.process(pcm.copyOfRange(off, end))) out.add(s)
            off = end
        }
        for (s in chain.flush()) out.add(s)
        return out.toShortArray()
    }

    @Test
    fun `a live tempo stage at a fixed factor matches a leading Tempo block`() {
        val pcm = signal(48_000)
        val effects = EffectChain.CAVE_BLOCKS
        assertArrayEquals(
            streamWhole(listOf(EffectBlock.Tempo(2.0f)) + effects, pcm),
            streamLive(pcm, start = 2.0f, blocks = effects),
        )
    }

    @Test
    fun `changing the live tempo mid-stream retimes only what follows`() {
        // 4 s of input: the first half at 2×, the second at 1× — the reader's
        // 2× → 1× switch. Expect ≈ 1 s + 2 s of output, against 2 s for 2×
        // throughout and 4 s for 1× throughout.
        val pcm = signal(96_000)
        val fast = streamLive(pcm, start = 2.0f)
        val slow = streamLive(pcm, start = 1.0f)
        val switched = streamLive(pcm, start = 2.0f) { chain, slice ->
            if (slice == 20) chain.setLiveTempo(1.0f) // 20 × 2400 = 48 000 samples in
        }

        val frame = 1024 // one Tempo frame of slack at each end
        assertEquals(48_000.0, fast.size.toDouble(), frame.toDouble())
        assertEquals(96_000.0, slow.size.toDouble(), frame.toDouble())
        assertEquals(72_000.0, switched.size.toDouble(), 2.0 * frame)
        assertEquals(1.0f, StreamingEffectChain(emptyList(), sr, 2.0f).apply { setLiveTempo(1.0f) }.liveTempo!!, 0f)
    }

    @Test
    fun `a live tempo switch leaves no click at the seam`() {
        // Overlap-add keeps the output continuous: no sample-to-sample jump
        // bigger than the steady signal's own around the switch.
        val pcm = signal(96_000)
        val out = streamLive(pcm, start = 2.0f) { chain, slice ->
            if (slice == 20) chain.setLiveTempo(0.75f)
        }
        val steadyMaxStep = (1 until pcm.size).maxOf { abs(pcm[it] - pcm[it - 1]) }
        // Skip the Hann ramp-in at the very start.
        val maxStep = (2048 until out.size - 2048).maxOf { abs(out[it] - out[it - 1]) }
        assertTrue("max step $maxStep vs steady $steadyMaxStep", maxStep <= steadyMaxStep * 1.5)
    }

    @Test
    fun `tempo at 1x keeps every input sample, tail included`() {
        // Since fb3579a every on-device reader block runs through a live Tempo
        // stage even at 1.0×; the input left after the last whole frame (up to
        // ~21 ms) used to be dropped by flush(). Lengths off the hop grid
        // exercise the partial-frame remainder.
        for (n in listOf(20_000, 20_300, 24_000 + 777)) {
            val pcm = signal(n)
            pcm[n - 1] = 20_000 // the very last sample, which used to be lost
            val out = streamLive(pcm, start = 1.0f)
            assertEquals("length for n=$n", n, out.size)
            // At 1.0× the output is the input verbatim, bar the Hann ramp-in.
            for (i in 1024 until n) {
                assertTrue("n=$n sample $i: ${out[i]} vs ${pcm[i]}", abs(out[i] - pcm[i]) <= 1)
            }
        }
    }

    @Test
    fun `tempo output length is the input over the factor`() {
        // 0.25: the slow end of a one-shot's range (Tasker's EXTRA_SPEED);
        // the 4.0 end is covered by the above-2x test below.
        for (factor in listOf(2.0f, 1.5f, 0.75f, 0.25f)) {
            for (n in listOf(20_000, 20_300, 24_000 + 777)) {
                val out = streamLive(signal(n), start = factor)
                // Within a hop: the final half-frame plays at unit speed.
                assertEquals("length at ${factor}x, n=$n", n / factor.toDouble(), out.size.toDouble(), 512.0)
            }
        }
    }

    @Test
    fun `tempo ends a cleanly ending signal without a click`() {
        // Speech ends in a decay, not mid-waveform: fade the sine over its last
        // 20 ms. The recovered tail must not add a step the signal doesn't have.
        val n = 20_300
        val pcm = signal(n)
        for (i in n - 480 until n) pcm[i] = (pcm[i] * (n - i) / 480.0).toInt().toShort()
        val steadyMaxStep = (1 until n).maxOf { abs(pcm[it] - pcm[it - 1]) }
        for (factor in listOf(2.0f, 1.5f, 1.0f, 0.75f)) {
            val out = streamLive(pcm, start = factor)
            val tailMaxStep = (out.size - 1024 until out.size).maxOf { abs(out[it] - out[it - 1]) }
            assertTrue("tail step $tailMaxStep at ${factor}x", tailMaxStep <= steadyMaxStep * 1.5)
        }
    }

    @Test
    fun `tempo at 2x reaches the last input samples`() {
        // A burst in the final 300 input samples — past the last whole frame —
        // must still be heard at the end of the 2× output.
        val n = 20_300
        val pcm = ShortArray(n)
        for (i in n - 300 until n - 100) pcm[i] = (8000.0 * sin(2.0 * PI * 440.0 * i / sr)).toInt().toShort()
        val out = streamLive(pcm, start = 2.0f)
        val tailPeak = (out.size - 400 until out.size).maxOf { abs(out[it].toInt()) }
        assertTrue("tail peak $tailPeak", tailPeak > 4000)
    }

    @Test
    fun `tempo above 2x streams without running past its input`() {
        // Above 2× the analysis hop (512·factor) outgrows the 1024-sample
        // frame, so a hop can land past the input received so far. System TTS
        // reaches 4× (speech rate × alias speed, see SpeedFallback).
        for (factor in listOf(2.5f, 3.0f, 4.0f)) {
            for (n in listOf(20_000, 20_300)) {
                val chunked = streamChunked(listOf(EffectBlock.Tempo(factor)), signal(n), 900)
                assertEquals("length at ${factor}x, n=$n", n / factor.toDouble(), chunked.size.toDouble(), 1024.0)
                assertArrayEquals(streamWhole(listOf(EffectBlock.Tempo(factor)), signal(n)), chunked)
            }
        }
    }

    @Test
    fun `tempo keeps a voiced tone's level steady at every speed`() {
        // #91: plain overlap-add summed each pair of overlapping frames at
        // whatever phase the hop landed on, so a steady voice swelled and dipped
        // at the frame rate (~47 Hz): "vibratey and robotic" at any system
        // speech rate but 1.0. That measured 3.6–7.5 dB here; WSOLA aligns the
        // frames and holds it flat. A 150 Hz buzz with 8 harmonics stands in
        // for a held vowel; level is the RMS over one pitch period (160 samples).
        val n = 48_000
        val voiced = ShortArray(n) { i ->
            (1..8).sumOf { h -> 1000.0 / h * sin(2.0 * PI * 150.0 * h * i / sr) }.toInt().toShort()
        }
        for (factor in listOf(0.25f, 0.8f, 1.1f, 1.5f, 2.0f, 4.0f)) {
            val out = streamLive(voiced, start = factor)
            val levels = (4800 until out.size - 4800 - 160 step 40).map { from ->
                kotlin.math.sqrt((from until from + 160).sumOf { out[it].toDouble() * out[it] } / 160)
            }
            val rippleDb = 20 * kotlin.math.log10(levels.max() / levels.min())
            assertTrue("level ripple ${"%.2f".format(rippleDb)} dB at ${factor}x", rippleDb < 1.0)
        }
    }

    @Test
    fun `a chain without a live stage reports none`() {
        assertEquals(null, StreamingEffectChain(EffectChain.CAVE_BLOCKS, sr).liveTempo)
    }

    // ── new effect blocks (E-J) — all must stream chunk-invariantly ──────────

    @Test
    fun `mid + lowpass + highpass chunked equals whole`() {
        // Three biquads in series — pins the peaking-EQ coefficients + filter
        // state carry-over across seams.
        val pcm = signal(20_000)
        val chain = listOf(
            EffectBlock.Highpass(150f),
            EffectBlock.Mid(1000f, 6f),
            EffectBlock.Lowpass(6000f),
        )
        assertArrayEquals(streamWhole(chain, pcm), streamChunked(chain, pcm, 333))
    }

    @Test
    fun `tremolo chunked equals whole`() {
        // LFO phase must persist across chunks.
        val pcm = signal(20_000)
        val chain = listOf(EffectBlock.Tremolo(5f, 0.5f))
        assertArrayEquals(streamWhole(chain, pcm), streamChunked(chain, pcm, 512))
    }

    @Test
    fun `flanger chunked equals whole`() {
        // Modulated delay line + LFO phase across seams (no feedback).
        val pcm = signal(20_000)
        val chain = listOf(EffectBlock.Flanger(0.5f, 2f))
        assertArrayEquals(streamWhole(chain, pcm), streamChunked(chain, pcm, 640))
    }

    @Test
    fun `chorus chunked equals whole`() {
        val pcm = signal(20_000)
        val chain = listOf(EffectBlock.Chorus(0.25f, 2f))
        assertArrayEquals(streamWhole(chain, pcm), streamChunked(chain, pcm, 700))
    }

    @Test
    fun `phaser chunked equals whole`() {
        // Feedback path (decay) makes the delay-line state carry essential —
        // a reset at a seam would diverge immediately.
        val pcm = signal(20_000)
        val chain = listOf(EffectBlock.Phaser(0.5f, 0.4f))
        assertArrayEquals(streamWhole(chain, pcm), streamChunked(chain, pcm, 256))
    }

    @Test
    fun `compressor chunked equals whole`() {
        // Envelope-follower state must persist so gain reduction is identical
        // regardless of where the chunk boundaries fall.
        val pcm = signal(20_000)
        val chain = listOf(EffectBlock.Compressor(-20f, 4f))
        assertArrayEquals(streamWhole(chain, pcm), streamChunked(chain, pcm, 480))
    }

    @Test
    fun `bitcrush chunked equals whole`() {
        // Sample-and-hold counter + held value must persist across seams.
        val pcm = signal(20_000)
        val chain = listOf(EffectBlock.Bitcrush(6f, 6f))
        assertArrayEquals(streamWhole(chain, pcm), streamChunked(chain, pcm, 333))
    }

    @Test
    fun `ringmod chunked equals whole`() {
        // Carrier phase must persist; a reset at a seam would phase-jump.
        val pcm = signal(20_000)
        val chain = listOf(EffectBlock.RingMod(60f, 0.7f))
        assertArrayEquals(streamWhole(chain, pcm), streamChunked(chain, pcm, 512))
    }

    @Test
    fun `monotone chunked equals whole`() {
        // Every stage of the PSOLA flattener carries state across seams: the
        // sliding-YIN hop counter and its pitch-track ring, the analysis-mark
        // queue and peak-search cursor, and the overlap-add accumulator plus
        // its output cursor. All of it is keyed on absolute sample positions
        // precisely so this holds — a single decision made from "how much
        // input arrived this call" would break it.
        val pcm = glide(20_000, 180.0, 260.0)
        val chain = listOf(EffectBlock.Monotone(160f))
        assertArrayEquals(streamWhole(chain, pcm), streamChunked(chain, pcm, 333))
    }

    @Test
    fun `monotone flattens a glide that starts after silence`() {
        // Real TTS output opens with a beat of silence, and that used to be
        // enough to disable the block entirely in whole-buffer mode. Marks
        // were gated on the input being *buffered* rather than *analysed*, so
        // handed the whole utterance at once they ran to the end of the buffer
        // while detection was still capped to its pitch-track ring. `f0At`
        // clamps a mark past the analysed region to the last analysed hop —
        // here, the silence — so every mark came out unvoiced, and unvoiced
        // marks are a passthrough by construction: Hann grains at their own
        // analysis spacing reconstruct the input exactly. The output was the
        // dry signal, sample for sample, and every existing test still passed
        // because the old fixture was voiced from sample 0.
        val lead = sr / 2
        val pcm = ShortArray(lead) + glide(48_000, 180.0, 260.0)
        val out = streamWhole(listOf(EffectBlock.Monotone(160f)), pcm)

        val dry = pcm.copyOfRange(lead, pcm.size)
        val shared = minOf(dry.size, out.size - lead)
        var diff = 0.0
        for (i in 0 until shared) diff += abs(dry[i] - out[lead + i].toInt()).toDouble()
        assertTrue("monotone must not degrade to a passthrough", diff / shared > 50.0)

        var checked = 0
        for (start in lead + sr / 4 until out.size - 2048 step 4096) {
            val hz = detectHz(out, start) ?: continue
            val cents = 1200.0 * kotlin.math.ln(hz / 160.0) / kotlin.math.ln(2.0)
            assertTrue(
                "output should sit on 160 Hz, got %.1f Hz (%.0f cents off) at %d".format(hz, cents, start),
                abs(cents) < 60.0,
            )
            checked++
        }
        assertTrue("expected several voiced measurements, got $checked", checked >= 5)
    }

    @Test
    fun `monotone flattens a pitch glide onto its target`() {
        // The contract nothing used to check: input F0 sweeps 180 → 260 Hz,
        // output must sit at the 160 Hz target throughout. The old
        // correction-chasing implementation passed everything faster than
        // ~200 ms straight through, so it would fail this by hundreds of
        // cents while still looking fine to the chunked==whole test.
        val pcm = glide(48_000, 180.0, 260.0)
        val out = streamWhole(listOf(EffectBlock.Monotone(160f)), pcm)

        // Skip the detector warm-up, then check across the whole sweep.
        val skip = sr / 4
        var checked = 0
        for (start in skip until out.size - 2048 step 4096) {
            val hz = detectHz(out, start) ?: continue
            val cents = 1200.0 * kotlin.math.ln(hz / 160.0) / kotlin.math.ln(2.0)
            assertTrue(
                "output should sit on 160 Hz, got %.1f Hz (%.0f cents off) at %d".format(hz, cents, start),
                kotlin.math.abs(cents) < 60.0,
            )
            checked++
        }
        assertTrue("expected several voiced measurements, got $checked", checked >= 5)
    }

    /** Sawtooth-ish harmonic tone whose F0 sweeps [fromHz] → [toHz]. */
    private fun glide(n: Int, fromHz: Double, toHz: Double): ShortArray {
        var phase = 0.0
        return ShortArray(n) { i ->
            val f = fromHz + (toHz - fromHz) * i / n
            phase += 2.0 * PI * f / sr
            var v = 0.0
            for (h in 1..6) v += sin(h * phase) / h
            (3000.0 * v).toInt().toShort()
        }
    }

    /**
     * Normalized-autocorrelation pitch detector, for asserting on output only.
     * Takes the FIRST lag to clear the threshold rather than the strongest —
     * raw autocorrelation peaks just as hard at 2× the period, and picking the
     * max reports an octave down.
     */
    private fun detectHz(pcm: ShortArray, start: Int): Double? {
        val n = 2048
        val minTau = sr / 400
        val maxTau = sr / 80
        val len = n - maxTau
        var e0 = 0.0
        for (i in 0 until len) e0 += pcm[start + i].toDouble() * pcm[start + i]
        if (e0 / len < 200.0 * 200.0) return null
        var bestTau = -1
        var bestR = 0.0
        for (tau in minTau..maxTau) {
            var sum = 0.0
            var eT = 0.0
            for (i in 0 until len) {
                val a = pcm[start + i].toDouble()
                val b = pcm[start + i + tau].toDouble()
                sum += a * b
                eT += b * b
            }
            val r = if (eT > 0) sum / kotlin.math.sqrt(e0 * eT) else 0.0
            if (r > 0.85) return sr.toDouble() / tau
            if (r > bestR) { bestR = r; bestTau = tau }
        }
        return if (bestTau > 0 && bestR > 0.5) sr.toDouble() / bestTau else null
    }

    @Test
    fun `empty chain is a passthrough`() {
        val pcm = signal(1_000)
        val chain = StreamingEffectChain(emptyList(), sr)
        assertTrue(chain.isEmpty)
        assertArrayEquals(pcm, chain.process(pcm))
        assertEquals(0, chain.flush().size)
    }

    @Test
    fun `cave emits a reverb + echo tail`() {
        // The streamed output must be longer than the dry input — the reverb
        // rings out (decay-aware flush) and the echo tap trails the last input.
        val pcm = signal(4_000)
        val out = streamWhole(EffectChain.CAVE_BLOCKS, pcm)
        assertTrue("expected a tail beyond the input, got ${out.size} vs ${pcm.size}", out.size > pcm.size)
    }

    @Test
    fun `drainLiveTempo pushes the held frame out at 1x without ending the reverb`() {
        val chain = StreamingEffectChain(EffectChain.CAVE_BLOCKS, sr, liveTempo = 1f)
        val pcm = signal(4_000)
        val shaped = chain.process(pcm)
        assertTrue("Tempo holds the end back: ${shaped.size} < ${pcm.size}", shaped.size < pcm.size)
        val drained = chain.drainLiveTempo()
        assertEquals("at 1x the whole input is out", pcm.size, shaped.size + drained.size)
        assertEquals("nothing held twice", 0, chain.drainLiveTempo().size)
        assertTrue("the reverb still rings out at the end", chain.flush().isNotEmpty())
    }

    @Test
    fun `drainLiveTempo is empty without a live Tempo stage`() {
        val chain = StreamingEffectChain(EffectChain.CAVE_BLOCKS, sr)
        chain.process(signal(4_000))
        assertEquals(0, chain.drainLiveTempo().size)
    }
}
