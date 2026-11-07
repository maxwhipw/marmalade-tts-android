package app.marmalade.tts.audio

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * #154: a Pocket clone's reference goes through the same normalisation in the
 * app as in the CLI (marmalade-tts-cli #56, `normalise_loudness`). The
 * fixtures in `test/resources/loudness/` are synthetic 24 kHz clips (16-bit
 * WAV in) and the CLI's float32 output for each (`.out.f32`, little-endian),
 * with its measured loudness and true peak in `loudness-parity.json`, at the
 * clone target the JSON names (-19 LUFS, -1 dBTP; `PocketReferenceTest`
 * checks the app's constants against it):
 * - `quiet`: -41 LUFS, raised by a flat gain, no peak near the ceiling;
 * - `peaky`: three clicks near full scale, so the limiter works on them;
 * - `hot-dc`: -15 LUFS on a 0.05 DC offset, turned down after the DC goes;
 * - `near-silent`: noise at about -78 LUFS, under the absolute gate;
 * - `short`: 0.3 s, shorter than one 400 ms block.
 * The last two have no loudness and come back as the DC-free copy.
 *
 * Tolerances: integrated loudness is the same to 0.001 LU (biquads here, the
 * CLI filters by FFT). True peak differs by up to 0.1 dB, because the CLI
 * oversamples the whole clip by FFT and we use a 64-tap filter: the largest
 * gap is `hot-dc`'s input, whose DC step at the clip's ends rings in the
 * FFT. Output samples agree within 1e-3 (1.5e-4 where the limiter works,
 * bit for bit elsewhere).
 *
 * `org.json` needs Robolectric (the plain-JVM stub returns empty objects).
 */
@RunWith(RobolectricTestRunner::class)
class LoudnessParityTest {

    private fun resource(name: String): File =
        File(checkNotNull(javaClass.classLoader?.getResource("loudness/$name")) { "missing test resource loudness/$name" }.toURI())

    private fun readF32(file: File): FloatArray {
        val buf = ByteBuffer.wrap(file.readBytes()).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
        return FloatArray(buf.remaining()).also { buf.get(it) }
    }

    /** The fixtures' WAVs: mono 16-bit PCM with a plain 44-byte header. */
    private fun readWav16(file: File): FloatArray {
        val buf = ByteBuffer.wrap(file.readBytes(), 44, file.length().toInt() - 44).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        return FloatArray(buf.remaining()) { buf.get() / 32768f }
    }

    private fun JSONObject.dbOrNull(key: String): Double? = if (isNull(key)) null else getDouble(key)

    @Test
    fun theAppNormalisesEveryFixtureLikeTheCli() {
        val json = JSONObject(resource("loudness-parity.json").readText())
        val rate = json.getInt("sample_rate")
        val target = json.getDouble("target_lufs")
        val ceiling = json.getDouble("ceiling_dbtp")
        val cases = json.getJSONArray("cases")
        assertEquals(5, cases.length())
        for (i in 0 until cases.length()) {
            val c = cases.getJSONObject(i)
            val name = c.getString("name")
            val samples = readWav16(resource(c.getString("input")))
            val want = readF32(resource(c.getString("output")))

            val lufsIn = c.dbOrNull("lufs_in")
            val measured = Loudness.measure(samples, rate)
            if (lufsIn == null) assertNull(name, measured.integratedLufs) else assertEquals(name, lufsIn, measured.integratedLufs!!, 0.001)
            assertEquals("$name true peak", c.getDouble("true_peak_in"), measured.truePeakDbtp, 0.1)

            val got = Loudness.normalize(samples, rate, target, ceiling)
            assertEquals(name, want.size, got.pcm.size)
            var maxDiff = 0f
            for (k in want.indices) maxDiff = maxOf(maxDiff, abs(want[k] - got.pcm[k]))
            assertTrue("$name: output differs from the CLI's by $maxDiff", maxDiff <= 1e-3f)

            val lufsOut = c.dbOrNull("lufs_out")
            if (lufsOut == null) assertNull(name, got.output.integratedLufs) else assertEquals(name, lufsOut, got.output.integratedLufs!!, 0.001)
            assertEquals("$name output true peak", c.getDouble("true_peak_out"), got.output.truePeakDbtp, 0.1)
            assertTrue("$name over the ceiling", got.output.truePeakDbtp <= ceiling + 1e-6 || lufsOut == null)
        }
    }
}
