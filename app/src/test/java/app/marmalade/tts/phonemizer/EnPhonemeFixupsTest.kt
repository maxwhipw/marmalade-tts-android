package app.marmalade.tts.phonemizer

import app.marmalade.tts.phonemizer.EnPhonemeFixups.Model.KITTEN
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Regression tests for the "yeah" mispronunciation: espeak-ng has no
 * dictionary entry for it, and its letter-to-sound fallback emits /jɛh/
 * (a literal aspirated [h]). The raw inputs below are verbatim espeak
 * 1.51/1.52 sentence-mode output for the quoted text, as assembled by
 * espeak_jni.c (punctuation re-injected, space-joined).
 *
 * Targets are per model, chosen by ear (2026-07-27 A/B lab): Kitten
 * renders misaki's /jɛə/ poorly, so it gets flat /jæ/ (Kokoro, removed in
 * #209, got the faithful /jɛə/).
 */
class EnPhonemeFixupsTest {

    @Test
    fun `kitten standalone yeah becomes flat ya`() {
        // "Yeah."
        assertEquals("jˈæ . ", EnPhonemeFixups.apply("jˈɛh . ", KITTEN))
    }

    @Test
    fun `yeah before comma clause`() {
        // "Yeah, sure."
        assertEquals("jˈæ , ʃˈʊɹ . ", EnPhonemeFixups.apply("jˈɛh , ʃˈʊɹ . ", KITTEN))
    }

    @Test
    fun `mid-sentence yeah`() {
        // "I said yeah to that."
        assertEquals(
            "aɪ sˈɛd jˈæ tə ðˈæt . ",
            EnPhonemeFixups.apply("aɪ sˈɛd jˈɛh tə ðˈæt . ", KITTEN),
        )
    }

    @Test
    fun `possessive yeah's keeps trailing consonant`() {
        // "yeah's" — espeak appends /z/ directly, so the match must not
        // demand a right-hand word boundary.
        assertEquals("jˈæz", EnPhonemeFixups.apply("jˈɛhz", KITTEN))
    }

    @Test
    fun `secondary and no stress variants`() {
        assertEquals("jˌæ", EnPhonemeFixups.apply("jˌɛh", KITTEN))
        assertEquals("jæ", EnPhonemeFixups.apply("jɛh", KITTEN))
    }

    @Test
    fun `sequence inside a word is left alone`() {
        // Only word-initial /jɛh/ is the "yeah" LTS artifact.
        assertEquals("bəjˈɛh", EnPhonemeFixups.apply("bəjˈɛh", KITTEN))
    }

    @Test
    fun `unrelated words untouched`() {
        // "yes" /jˈɛs/, "yea" /jˈeɪ/, "hurrah" /hɚɹˈɑː/
        assertEquals("jˈɛs jˈeɪ hɚɹˈɑː", EnPhonemeFixups.apply("jˈɛs jˈeɪ hɚɹˈɑː", KITTEN))
    }

    @Test
    fun `VITS keeps espeak's raw yeah`() {
        assertEquals("jˈɛh , ʃˈʊɹ . ", EnPhonemeFixups.apply("jˈɛh , ʃˈʊɹ . ", EnPhonemeFixups.Model.VITS))
    }
}
