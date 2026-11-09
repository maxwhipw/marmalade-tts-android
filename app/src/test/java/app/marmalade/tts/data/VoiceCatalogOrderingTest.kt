package app.marmalade.tts.data

import app.marmalade.tts.data.db.VoiceMeta
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Contracts introduced with `sortOrder` + pretty Kokoro names
 * (CATALOG_VERSION 32): ids keep the raw voice key while displayName is
 * cosmetic, and both catalogs carry an explicit curated order.
 */
class VoiceCatalogOrderingTest {

    @Test
    fun `kokoro displayName is flagged but id keeps the raw key`() {
        val bella = KokoroDirectVoiceCatalog.voices.first { it.id.endsWith(":af_bella") }
        assertEquals("🇺🇸 Bella", bella.displayName)
        assertEquals("kokoro-direct-v1_0:af_bella", bella.id)

        val alpha = KokoroDirectVoiceCatalog.voices.first { it.id.endsWith(":jf_alpha") }
        assertEquals("🇯🇵 Alpha", alpha.displayName)
    }

    @Test
    fun `speakerIdFor resolves raw keys to voices_bin rows`() {
        assertEquals(2, KokoroDirectVoiceCatalog.speakerIdFor("af_bella"))
        assertEquals(41, KokoroDirectVoiceCatalog.speakerIdFor("jm_kumo"))
        assertEquals(-1, KokoroDirectVoiceCatalog.speakerIdFor("🇺🇸 Bella"))
    }

    @Test
    fun `kokoro sortOrder equals speaker index`() {
        for (v in KokoroDirectVoiceCatalog.voices) {
            assertEquals(v.id, KokoroDirectVoiceCatalog.speakerIdFor(v.id.substringAfter(':')), v.sortOrder)
        }
    }

    @Test
    fun `sky is not offered but keeps its voices_bin row, and renders as heart`() {
        val sky = KokoroDirectVoiceCatalog.voiceId("af_sky")
        val heart = KokoroDirectVoiceCatalog.voiceId("af_heart")
        assertEquals(heart, KokoroDirectVoiceCatalog.retiredVoices[sky])
        assertTrue(KokoroDirectVoiceCatalog.voices.none { it.id == sky })
        // Removing Sky from the list must not shift the rows after it.
        assertEquals(10, KokoroDirectVoiceCatalog.speakerIdFor("af_sky"))
        assertEquals(11, KokoroDirectVoiceCatalog.speakerIdFor("am_adam"))
        assertEquals(52, KokoroDirectVoiceCatalog.speakerIdFor("zm_yunyang"))
        assertEquals("af_heart", KokoroDirectVoiceCatalog.liveVoiceKey("af_sky"))
        assertEquals("af_bella", KokoroDirectVoiceCatalog.liveVoiceKey("af_bella"))
        assertEquals("no_such_voice", KokoroDirectVoiceCatalog.liveVoiceKey("no_such_voice"))
    }

    /** #160: the 23 voices retired for consent and where each one went. */
    private val consentRetired = mapOf(
        "af_alloy" to "af_bella", "af_aoede" to "af_bella", "af_jessica" to "af_heart",
        "af_kore" to "af_heart", "af_nicole" to "af_bella", "af_nova" to "af_heart",
        "af_river" to "af_bella", "af_sarah" to "af_heart",
        "am_echo" to "am_santa", "am_eric" to "am_santa", "am_fenrir" to "am_santa",
        "am_liam" to "am_santa", "am_onyx" to "am_santa", "am_puck" to "am_santa",
        "bf_alice" to "bf_isabella", "bf_lily" to "bf_emma",
        "bm_daniel" to "bm_lewis", "bm_fable" to "bm_lewis", "bm_george" to "bm_lewis",
        "jf_gongitsune" to "jf_alpha", "jf_nezumi" to "jf_alpha", "jf_tebukuro" to "jf_alpha",
        "jm_kumo" to "jf_alpha",
    )

    @Test
    fun `the voices retired for consent are not offered and render as their replacement`() {
        val k = KokoroDirectVoiceCatalog
        assertEquals(
            consentRetired.entries.associate { (from, to) -> k.voiceId(from) to k.voiceId(to) } +
                (k.voiceId("af_sky") to k.voiceId("af_heart")),
            k.retiredVoices,
        )
        for ((from, to) in consentRetired) {
            assertTrue(from, k.voices.none { it.id == k.voiceId(from) })
            assertEquals(from, to, k.liveVoiceKey(from))
            // Same language and accent (the key's first letter).
            assertEquals(from, from.first(), to.first())
        }
        // What stays: the other 29, the three still under review among them.
        assertEquals(
            listOf(
                "af_bella", "af_heart", "am_adam", "am_michael", "am_santa",
                "bf_emma", "bf_isabella", "bm_lewis",
                "ef_dora", "em_alex", "ff_siwis", "hf_alpha", "hf_beta", "hm_omega", "hm_psi",
                "if_sara", "im_nicola", "jf_alpha", "pf_dora", "pm_alex", "pm_santa",
                "zf_xiaobei", "zf_xiaoni", "zf_xiaoxiao", "zf_xiaoyi",
                "zm_yunjian", "zm_yunxi", "zm_yunxia", "zm_yunyang",
            ),
            k.voices.map { it.id.substringAfter(':') },
        )
        // voices.bin rows don't move: Kumo is still row 41.
        assertEquals(41, k.speakerIdFor("jm_kumo"))
        assertEquals(37, k.speakerIdFor("jf_alpha"))
    }

    @Test
    fun `kitten voices are in the curated best-first order`() {
        assertEquals(
            listOf("Rosie", "Bruno", "Kiki", "Hugo", "Bella", "Jasper", "Luna", "Leo"),
            KittenDirectVoiceCatalog.voices.sortedBy { it.sortOrder }.map { it.displayName },
        )
    }

    @Test
    fun `spokenName strips the flag for speech`() {
        val flagged = KokoroDirectVoiceCatalog.voices.first { it.id.endsWith(":af_bella") }
        assertEquals("Bella", flagged.spokenName)

        val plain = VoiceMeta("kitten:Bella", "kitten", "Bella", "en-US", 24000, "female")
        assertEquals("Bella", plain.spokenName)
    }
}
