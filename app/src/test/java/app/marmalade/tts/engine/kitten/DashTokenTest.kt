package app.marmalade.tts.engine.kitten

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * #43: a spaced en dash mid-sentence reaches the Kitten vocab as itself
 * and must not encode to PAD (token 0).
 *
 * espeak ends a clause at "– " (as at "— "), and the JNI shim
 * (espeak_jni.c) re-injects the glyph as " –" after that clause's phonemes.
 * The string below is shaped exactly that way; native espeak can't run in
 * a JVM test, so the path is driven from its post-espeak seam. The VITS
 * path splits dashes off before espeak instead (VitsPhonemeIdsTest).
 */
class DashTokenTest {

    private val emDash = encodePhonemes("—").single()

    private fun assertNoPad(ipa: String) {
        val ids = encodePhonemes(ipa)
        assertFalse("PAD in $ipa -> ${ids.toList()}", PAD_TOKEN in ids)
    }

    @Test
    fun `en dash encodes as the em dash pause`() {
        assertEquals(9, emDash)
        assertEquals(emDash, encodePhonemes("–").single())
    }

    @Test
    fun `kitten english, untied espeak with a re-injected en dash`() {
        assertNoPad("həlˈoʊ – wˈɜːld . ")
    }
}
