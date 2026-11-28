package app.marmalade.tts.data

import app.marmalade.tts.install.VoicePackCatalog
import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #253 (Max, 2026-11-21): no share-alike voice ships. A voice made from a
 * recording carries the recording's licence into the speech it makes, so a
 * CC BY-SA, NC-SA or other copyleft recording can't be a voice.
 * data-curator marks such voices `blocked`.
 *
 * #254 adds two more, not from that ruling: non-commercial and research-only
 * terms (CC BY-NC), by the project's long-standing practice of shipping only
 * material that allows commercial use (data-curator lists its NC voices as
 * pending-max, commercial=false; they stay out until Max says otherwise), and
 * no-derivatives (CC BY-ND), since every shipped clip is edited. The rule is
 * the same as scripts/voice-library/licences.py; change both together.
 * `sync_library.py` refuses such voices; this guards every way
 * a voice reaches the app: the library, the hand-kept voices (Alba), a
 * language's own voices, the voice packs, and the licence table it publishes.
 */
class ShareAlikeVoicesTest {

    // CC's SA, NC and ND elements, the GPL family and ODbL as licence-name parts, or the same in words.
    private val shareAlike = Regex(
        """\b(SA|NC|ND|GPL|LGPL|AGPL|ODbL)\b|(?i:share[- ]?alike|\bnon[- ]?commercial|\bno[- ]?deriv|copyleft|research[- ](use[- ])?only)""",
    )

    @Test
    fun `the check knows a share-alike licence when it sees one`() {
        for (licence in listOf(
            "CC BY-SA 4.0", "CC-BY-SA-4.0", "CC BY-NC-SA 4.0", "Attribution-ShareAlike 4.0",
            "CC BY-NC 4.0", "CC-BY-NC-4.0", "Attribution-NonCommercial 4.0", "GPL-3.0-or-later",
            "CC BY-NC-SA (version not stated); research use only",
            "CC BY-ND 4.0", "CC-BY-NC-ND-4.0", "Attribution-NoDerivatives 4.0",
        )) {
            assertTrue(licence, shareAlike.containsMatchIn(licence))
        }
        for (licence in listOf("CC BY 4.0", "CC-BY-4.0", "CC0", "CC0-1.0", "CC BY 3.0", "Apache 2.0", "Custom attribution", "piano derivative")) {
            assertFalse(licence, shareAlike.containsMatchIn(licence))
        }
    }

    @Test
    fun `no shared Pocket voice is share-alike`() {
        for (voice in SharedVoices.all) {
            for (licence in listOfNotNull(voice.licenseId, voice.credit?.license)) {
                assertFalse("${voice.key}: $licence", shareAlike.containsMatchIn(licence))
            }
        }
    }

    @Test
    fun `no voice any engine lists is share-alike`() {
        val voices = PocketVoiceCatalog.voices + PocketLanguages.all.flatMap { it.voices } + SmallPocket.voices +
            VitsVoiceCatalog.voices
        for (voice in voices) {
            val licence = VoiceCredits.forVoice(voice)?.license ?: continue
            assertFalse("${voice.id}: $licence", shareAlike.containsMatchIn(licence))
        }
        for (pack in VoicePackCatalog.all) {
            val licence = pack.credit?.license ?: continue
            assertFalse("${pack.id}: $licence", shareAlike.containsMatchIn(licence))
        }
    }

    @Test
    fun `the published voice licence table lists no share-alike voice`() {
        val rows = File("../LICENSES/pocket-voices.md").readLines().filter { it.startsWith("| `") }
        assertTrue("no voice rows found", rows.size > 40)   // 50 since #274 held the uncleared voices out
        for (row in rows) {
            val licence = row.split(" | ")[3]
            assertFalse(row, shareAlike.containsMatchIn(licence))
        }
    }
}
