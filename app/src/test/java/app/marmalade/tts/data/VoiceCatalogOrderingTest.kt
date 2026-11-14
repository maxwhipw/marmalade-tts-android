package app.marmalade.tts.data

import app.marmalade.tts.data.db.VoiceMeta
import app.marmalade.tts.install.VoicePackCatalog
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
        val siwis = KokoroDirectVoiceCatalog.voices.first { it.id.endsWith(":ff_siwis") }
        assertEquals("🇫🇷 Siwis", siwis.displayName)
        assertEquals("kokoro-direct-v1_0:ff_siwis", siwis.id)

        val dora = KokoroDirectVoiceCatalog.voices.first { it.id.endsWith(":pf_dora") }
        assertEquals("🇧🇷 Dora", dora.displayName)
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

    /** #171's provisional table, by accent and gender (Max reviews it). */
    private val english: Map<String, String> = buildMap {
        val p = PocketVoiceCatalog::voiceId
        "alloy aoede bella heart jessica kore nicole nova river sarah sky".split(' ').forEach { put("af_$it", p("mary")) }
        "adam echo eric fenrir liam michael onyx puck santa".split(' ').forEach { put("am_$it", p("stephen")) }
        "alice emma isabella lily".split(' ').forEach { put("bf_$it", p("jenny")) }
        "daniel fable george lewis".split(' ').forEach { put("bm_$it", p("ramone")) }
    }

    @Test
    fun `every English, Spanish, Hindi, Japanese and Mandarin Kokoro voice retires to a consented voice on another engine`() {
        val k = KokoroDirectVoiceCatalog
        val targets = k.retirements.mapValues { it.value.target }
        assertEquals(28, english.size)
        for ((key, to) in english) assertEquals(key, to, targets[k.voiceId(key)])
        val rita = "pocket-tts-es:rita"
        assertEquals(rita, targets[k.voiceId("ef_dora")])
        assertEquals(rita, targets[k.voiceId("em_alex")])
        // Without the donor: the other woman donor (women; never Alba, #198) or Javert (men), then Kitten of the same gender.
        assertEquals(
            listOf(PocketVoiceCatalog.voiceId("jenny"), KittenDirectVoiceCatalog.voiceId("Rosie")),
            k.retirements.getValue(k.voiceId("af_bella")).fallbacks,
        )
        assertEquals(
            listOf(PocketVoiceCatalog.voiceId("mary"), KittenDirectVoiceCatalog.voiceId("Rosie")),
            k.retirements.getValue(k.voiceId("bf_emma")).fallbacks,
        )
        assertEquals(
            listOf(PocketVoiceCatalog.voiceId("javert"), KittenDirectVoiceCatalog.voiceId("Bruno")),
            k.retirements.getValue(k.voiceId("bm_lewis")).fallbacks,
        )
        // Spanish has no listed fallback: Retirement.LAST_RESORT (Kitten) takes it.
        assertEquals(emptyList<String>(), k.retirements.getValue(k.voiceId("ef_dora")).fallbacks)
        assertEquals(KittenDirectVoiceCatalog.voiceId("Rosie"), Retirement.LAST_RESORT)
        // Hindi and Japanese to their Pocket engines by gender (#172), #160's Japanese four included.
        val hi = PocketLanguages.HINDI::voiceId
        val ja = PocketLanguages.JAPANESE::voiceId
        val pocketTargets = mapOf(
            "hf_alpha" to hi("rasa_female"), "hf_beta" to hi("rasa_female"),
            "hm_omega" to hi("rasa_male"), "hm_psi" to hi("rasa_male"),
            "jf_alpha" to ja("kurage"), "jf_gongitsune" to ja("kurage"), "jf_nezumi" to ja("kurage"),
            "jf_tebukuro" to ja("kurage"), "jm_kumo" to ja("fm44"),
        )
        for ((key, to) in pocketTargets) assertEquals(key, Retirement(to), k.retirements[k.voiceId(key)])
        // Mandarin, men included, to the single-speaker Chaowen pack (#173); no listed fallback either.
        val chaowen = VitsVoiceCatalog.voiceId(VoicePackCatalog.ZH_CHAOWEN_MEDIUM.id)
        val mandarin = k.retirements.filterKeys { it.substringAfter(':').startsWith("z") }
        assertEquals(8, mandarin.size)
        for ((key, retirement) in mandarin) assertEquals(key, Retirement(chaowen), retirement)
        assertEquals(28 + 2 + 4 + 5 + 8, k.retirements.size)
        assertTrue(k.voices.none { it.id in k.retirements })
    }

    @Test
    fun `Kokoro offers only the languages still waiting for a substitute`() {
        val k = KokoroDirectVoiceCatalog
        assertEquals(
            listOf(
                "ff_siwis", "if_sara", "im_nicola", "pf_dora", "pm_alex", "pm_santa",
            ),
            k.voices.map { it.id.substringAfter(':') },
        )
        assertEquals(setOf("fr-FR", "it-IT", "pt-BR"), k.voices.map { it.languageCode }.toSet())
        // voices.bin rows don't move: retired voices keep theirs.
        assertEquals(2, k.speakerIdFor("af_bella"))
        assertEquals(10, k.speakerIdFor("af_sky"))
        assertEquals(41, k.speakerIdFor("jm_kumo"))
        assertEquals(52, k.speakerIdFor("zm_yunyang"))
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
        val flagged = KokoroDirectVoiceCatalog.voices.first { it.id.endsWith(":ff_siwis") }
        assertEquals("Siwis", flagged.spokenName)

        val plain = VoiceMeta("kitten:Bella", "kitten", "Bella", "en-US", 24000, "female")
        assertEquals("Bella", plain.spokenName)
    }
}
