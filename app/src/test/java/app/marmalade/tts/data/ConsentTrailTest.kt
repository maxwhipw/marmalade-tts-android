package app.marmalade.tts.data

import app.marmalade.tts.engine.pocket.PocketVoiceLatentsData
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #276 (Max, 2026-11-27): data-curator curates the voices. The app ships exactly the `ship` rows of its release
 * list, and makes no consent or clearance judgment of its own, so every voice an engine offers, in either flavour,
 * traces back to a data-curator record ([VoiceLibraryData.consentRecords], written by the sync from that list,
 * which stops on a shipped voice without a `ship` row) or to a documented exception (config.json's
 * `consent_exceptions`, none yet).
 */
class ConsentTrailTest {

    /** Every Pocket voice any engine's catalog lists, and every voice its shared list offers (hidden languages offer none). */
    private val offered: Set<String> =
        (PocketVoiceCatalog.voices + SmallPocket.voices + PocketLanguages.all.flatMap { it.voices }).map { it.id.substringAfter(':') }
            .toSet() + SharedVoices.engines.filter { SharedVoices.languageOf(it) !in HiddenLanguages.CODES }
            .flatMap { engine -> SharedVoices.forEngine(engine).map { it.key } }

    @Test
    fun `every voice an engine offers has a consent trail`() {
        val untraced = offered.filter { VoiceLibraryData.consentRecords[it].isNullOrBlank() }.filter { key ->
            // Hidden Hindi's rows stay in its catalog (#264) but no list offers them; they're withheld anyway.
            key !in VoiceLibraryData.withheld
        }
        assertEquals(emptyList<String>(), untraced)
    }

    @Test
    fun `every latent the APK carries has a trail, and no withheld voice has one`() {
        assertEquals(PocketVoiceLatentsData.voices.keys, VoiceLibraryData.consentRecords.keys)
        assertTrue(VoiceLibraryData.consentRecords.keys.none { it in VoiceLibraryData.withheld })
    }

    /** config.json's consent_exceptions, by key: none yet (Gaijin's goes in both places when it lands in the app). */
    private val documentedExceptions = emptySet<String>()

    @Test
    fun `a trail is a data-curator record, but for a documented exception`() {
        for ((key, record) in VoiceLibraryData.consentRecords - documentedExceptions) {
            assertTrue("$key: $record", Regex("""records/[a-z]+/[a-z0-9.-]+\.md""").matches(record))
        }
    }
}
