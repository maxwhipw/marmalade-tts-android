package app.marmalade.tts.ui.screen

import app.marmalade.tts.R
import app.marmalade.tts.data.PocketLanguages
import app.marmalade.tts.data.PocketVoiceCatalog
import app.marmalade.tts.data.RetiredKitten
import app.marmalade.tts.data.RetiredKokoro
import app.marmalade.tts.data.RetiredVoiceMove
import app.marmalade.tts.data.VitsVoiceCatalog
import app.marmalade.tts.data.db.VoiceAlias
import app.marmalade.tts.install.EngineCatalog
import app.marmalade.tts.install.VoicePackCatalog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** What the voices-changed card (#170) shows for a moves record. */
class VoiceChangeNoticeTest {

    // Retired ids (#209): where a move comes from.
    private val nicole = RetiredKokoro.voiceId("af_nicole")
    private val heart = RetiredKokoro.voiceId("af_heart")
    // Live voices: where a move lands, and what an alias is on now.
    private val stephen = PocketVoiceCatalog.voiceId("stephen")
    private val javert = PocketVoiceCatalog.voiceId("javert")
    private val azelma = PocketVoiceCatalog.voiceId("azelma")
    private val mary = PocketVoiceCatalog.voiceId("mary")
    private val alba = PocketVoiceCatalog.voiceId("alba")

    // A fallback on another engine than the intended voice: Kitten's Rosie,
    // which 1.3.x moved voices onto until Pocket arrived. No fallback is on
    // another engine since #235, but a record from then still reads.
    private val rosie = RetiredKitten.voiceId("Rosie")

    private val names = mapOf(stephen to "Stephen", javert to "Javert", mary to "Mary", alba to "Alba", rosie to "Rosie")

    private fun alias(name: String, voiceId: String) = VoiceAlias(
        id = "id-$name",
        name = name,
        engine = voiceId.substringBefore(':'),
        voiceId = voiceId,
        speed = 1f,
        effectPreset = "NONE",
        createdAt = 0L,
    )

    private fun notice(
        moves: List<RetiredVoiceMove>,
        aliases: List<VoiceAlias>,
        defaultVoiceId: String = javert,
        installed: (String) -> Boolean = { true },
    ) = voiceChangeNotice(moves, aliases, defaultVoiceId, names::get, installed)

    @Test
    fun `nothing recorded shows nothing`() {
        assertNull(notice(emptyList(), listOf(alias("Reading", stephen))))
    }

    @Test
    fun `an alias still on its replacement gets a line naming the new voice`() {
        val shown = notice(listOf(RetiredVoiceMove("Reading", nicole, stephen)), listOf(alias("Reading", stephen)))
        assertEquals(listOf(VoiceChangeLine("id-Reading", "Reading", stephen, "Stephen")), shown?.lines)
        assertEquals(emptyList<VoiceChangeDownload>(), shown?.downloads)
    }

    @Test
    fun `an alias changed since or deleted drops off, and with nothing left the card goes`() {
        val moves = listOf(RetiredVoiceMove("Reading", nicole, stephen), RetiredVoiceMove("Gone", nicole, stephen))
        assertNull(notice(moves, listOf(alias("Reading", javert))))
    }

    @Test
    fun `the default voice moving with an alias onto the same voice is one line`() {
        val moves = listOf(RetiredVoiceMove("Alba", azelma, mary), RetiredVoiceMove(null, azelma, mary))
        val shown = notice(moves, listOf(alias("Alba", mary)), defaultVoiceId = mary)
        assertEquals(listOf("Alba"), shown?.lines?.map { it.aliasName })
    }

    @Test
    fun `the default voice moving on its own gets its line, after the aliases`() {
        val moves = listOf(RetiredVoiceMove(null, azelma, mary), RetiredVoiceMove("Reading", nicole, stephen))
        val shown = notice(moves, listOf(alias("Reading", stephen)), defaultVoiceId = mary)
        assertEquals(
            listOf(VoiceChangeLine("id-Reading", "Reading", stephen, "Stephen"), VoiceChangeLine(null, null, mary, "Mary")),
            shown?.lines,
        )
    }

    @Test
    fun `a default voice the user has since changed has no line`() {
        assertNull(notice(listOf(RetiredVoiceMove(null, azelma, mary)), emptyList(), defaultVoiceId = alba))
    }

    @Test
    fun `a move onto a missing engine offers that engine's download with its size`() {
        val moves = listOf(RetiredVoiceMove("Reading", nicole, alba), RetiredVoiceMove("News", heart, mary))
        val pocket = EngineCatalog.byName(PocketVoiceCatalog.ENGINE)!!
        val shown = notice(
            moves,
            listOf(alias("Reading", alba), alias("News", mary)),
            installed = { it != PocketVoiceCatalog.ENGINE },
        )
        assertEquals(
            listOf(VoiceChangeDownload(pocket.name, pocket.displayName, pocket.downloadSizeBytes, voiceCount = 2)),
            shown?.downloads,
        )
        assertEquals(2, shown?.lines?.size)
    }

    @Test
    fun `no download once the engine is installed`() {
        val shown = notice(listOf(RetiredVoiceMove("Reading", nicole, alba)), listOf(alias("Reading", alba)))
        assertEquals(emptyList<VoiceChangeDownload>(), shown?.downloads)
    }

    @Test
    fun `a move within an engine the user removed offers no download`() {
        // #160: Azelma moved to Mary inside Pocket.
        val shown = notice(
            listOf(RetiredVoiceMove("Reading", azelma, mary)),
            listOf(alias("Reading", mary)),
            installed = { false },
        )
        assertEquals(emptyList<VoiceChangeDownload>(), shown?.downloads)
    }

    // -- #171: a move that landed on a fallback until its engine is downloaded --

    @Test
    fun `a voice on a fallback until Pocket arrives names both voices and offers Pocket`() {
        val moves = listOf(RetiredVoiceMove("Reading", nicole, rosie, mary), RetiredVoiceMove(null, nicole, rosie, mary))
        val pocket = EngineCatalog.byName(PocketVoiceCatalog.ENGINE)!!
        val shown = notice(moves, listOf(alias("Reading", rosie)), defaultVoiceId = rosie, installed = { it != pocket.name })
        assertEquals(
            listOf(VoiceChangeLine("id-Reading", "Reading", rosie, "Rosie", intendedVoiceName = "Mary", intendedEngineName = pocket.displayName)),
            shown?.lines,
        )
        assertEquals(
            listOf(VoiceChangeDownload(pocket.name, pocket.displayName, pocket.downloadSizeBytes, voiceCount = 1, speaksMeanwhile = true)),
            shown?.downloads,
        )
    }

    @Test
    fun `beside a voice that can't speak until then, the download doesn't promise speech meanwhile`() {
        val moves = listOf(RetiredVoiceMove("Reading", nicole, rosie, mary), RetiredVoiceMove("News", heart, mary))
        val shown = notice(
            moves,
            listOf(alias("Reading", rosie), alias("News", mary)),
            installed = { it != PocketVoiceCatalog.ENGINE },
        )
        assertEquals(listOf(false), shown?.downloads?.map { it.speaksMeanwhile })
        assertEquals(listOf(2), shown?.downloads?.map { it.voiceCount })
    }

    @Test
    fun `with the intended engine installed but its voice not yet there, the line is plain and nothing downloads`() {
        // #160 on an older Pocket download: Alba stands in for Mary until Pocket updates.
        val shown = notice(listOf(RetiredVoiceMove("Reading", azelma, alba, mary)), listOf(alias("Reading", alba)))
        assertEquals(listOf(VoiceChangeLine("id-Reading", "Reading", alba, "Alba")), shown?.lines)
        assertEquals(emptyList<VoiceChangeDownload>(), shown?.downloads)
    }

    // -- #171/#173: an intended voice in a VITS pack the phone lacks --
    // (Ukraine's staged pack: Chaowen, the one released pack, is hidden for now, #264.)

    private val ukPack = VoicePackCatalog.UK_UKRAINIAN_TTS_MEDIUM
    private val lada = VitsVoiceCatalog.voiceId("${ukPack.id}#0")
    private val xiaobei = RetiredKokoro.voiceId("zf_xiaobei")

    @Test
    fun `a VITS voice's download is its pack, a Pocket voice's its engine`() {
        assertEquals(ukPack.id, voiceChangeDownloadKey(lada))
        assertEquals(PocketVoiceCatalog.ENGINE, voiceChangeDownloadKey(mary))
        // A pack this build doesn't ship falls back to the engine.
        assertEquals(VitsVoiceCatalog.ENGINE, voiceChangeDownloadKey(VitsVoiceCatalog.voiceId("xx-gone")))
    }

    @Test
    fun `with VITS installed but not the voice's pack, the card offers the pack and its size`() {
        val moves = listOf(RetiredVoiceMove("Reading", xiaobei, rosie, lada))
        val shown = notice(
            moves,
            listOf(alias("Reading", rosie)),
            // The VITS engine (another pack) is installed; this voice's pack isn't.
            installed = { it != ukPack.id },
        )
        assertEquals(
            listOf(
                VoiceChangeLine(
                    "id-Reading", "Reading", rosie, "Rosie",
                    intendedVoiceName = "${ukPack.id}#0", intendedEngineName = ukPack.displayName, intendedInPack = true,
                ),
            ),
            shown?.lines,
        )
        assertEquals(
            listOf(
                VoiceChangeDownload(
                    VitsVoiceCatalog.ENGINE, ukPack.displayName, ukPack.archive.sizeBytes,
                    voiceCount = 1, speaksMeanwhile = true, packId = ukPack.id,
                ),
            ),
            shown?.downloads,
        )
        assertEquals(ukPack.id, shown?.downloads?.single()?.key)
    }

    @Test
    fun `once the pack is installed, nothing downloads`() {
        val shown = notice(
            listOf(RetiredVoiceMove("Reading", xiaobei, rosie, lada)),
            listOf(alias("Reading", rosie)),
            installed = { true },
        )
        assertEquals(emptyList<VoiceChangeDownload>(), shown?.downloads)
        assertNull(shown?.lines?.single()?.intendedVoiceName)
    }

    @Test
    fun `a voice that landed on a pack voice itself, with no pack, can't speak until the pack is downloaded`() {
        val shown = notice(
            listOf(RetiredVoiceMove("Reading", xiaobei, lada)),
            listOf(alias("Reading", lada)),
            installed = { it != ukPack.id },
        )
        assertEquals(listOf(ukPack.id to false), shown?.downloads?.map { it.key to it.speaksMeanwhile })
    }

    @Test
    fun `a Japanese voice on a fallback until Pocket Japanese arrives is offered that engine`() {
        val japanese = EngineCatalog.byName(PocketLanguages.JAPANESE.engine)!!
        val fm44 = PocketLanguages.JAPANESE.voiceId("fm44")
        val shown = notice(
            listOf(RetiredVoiceMove("Reading", RetiredKokoro.voiceId("jm_kumo"), rosie, fm44)),
            listOf(alias("Reading", rosie)),
            installed = { it != japanese.name },
        )
        assertEquals(japanese.displayName, shown?.lines?.single()?.intendedEngineName)
        assertEquals(
            listOf(VoiceChangeDownload(japanese.name, japanese.displayName, japanese.downloadSizeBytes, voiceCount = 1, speaksMeanwhile = true)),
            shown?.downloads,
        )
    }

    // -- #264: Hindi and Chinese are hidden; the card never names or offers them --

    @Test
    fun `a move a test build recorded onto Chaowen or Rasa is left off the card`() {
        val chaowen = VitsVoiceCatalog.voiceId(VoicePackCatalog.ZH_CHAOWEN_MEDIUM.id)
        val rasa = PocketLanguages.HINDI.voiceId("rasa_female")
        val moves = listOf(
            RetiredVoiceMove("Chinese", xiaobei, chaowen),
            RetiredVoiceMove("Hindi", RetiredKokoro.voiceId("hf_alpha"), rasa),
        )
        assertNull(notice(moves, listOf(alias("Chinese", chaowen), alias("Hindi", rasa)), installed = { false }))
    }

    @Test
    fun `a fallback waiting on a hidden voice reads as a plain move, with no download`() {
        val rasa = PocketLanguages.HINDI.voiceId("rasa_female")
        val shown = notice(
            listOf(RetiredVoiceMove("Reading", RetiredKokoro.voiceId("hf_alpha"), stephen, rasa)),
            listOf(alias("Reading", stephen)),
            installed = { it != PocketLanguages.HINDI.engine },
        )
        assertEquals(listOf(VoiceChangeLine("id-Reading", "Reading", stephen, "Stephen")), shown?.lines)
        assertEquals(emptyList<VoiceChangeDownload>(), shown?.downloads)
    }

    @Test
    fun `a voice without a catalog row is named by its key`() {
        val stray = PocketVoiceCatalog.voiceId("stray")
        val shown = notice(listOf(RetiredVoiceMove("Reading", nicole, stray)), listOf(alias("Reading", stray)))
        assertEquals("stray", shown?.lines?.single()?.voiceName)
    }

    @Test
    fun `a removal alone reads as before`() {
        val shown = notice(listOf(RetiredVoiceMove("Reading", azelma, mary)), listOf(alias("Reading", mary)))
        assertEquals(setOf(VoiceChangeReason.REMOVED), shown?.reasons)
        assertEquals(listOf(R.string.voice_change_body), bodyRes(shown!!.reasons))
    }

    // -- #235: a voice whose engine left the app --------------------------------

    @Test
    fun `Kitten's voices and the espeak packs' left with their engine, a consent removal or a live voice didn't`() {
        assertTrue(leftWithItsEngine(RetiredKitten.voiceId("Bella")))
        assertTrue(leftWithItsEngine("${RetiredKitten.MINI_ENGINE}:Kiki"))
        assertTrue(leftWithItsEngine(VitsVoiceCatalog.voiceId(VitsVoiceCatalog.JENNY_PACK_ID)))
        assertTrue(leftWithItsEngine(VitsVoiceCatalog.voiceId("kk-issai-high#1")))
        assertFalse(leftWithItsEngine(mary))
        assertFalse(leftWithItsEngine(azelma))
        assertFalse("Kokoro left for consent (#209)", leftWithItsEngine(nicole))
        assertFalse("NVCC left for consent (#160)", leftWithItsEngine(VitsVoiceCatalog.voiceId("no-nvcc-medium#0")))
        assertFalse(leftWithItsEngine(lada))
    }

    @Test
    fun `a move off Kitten is told as its engine leaving, not as a removal`() {
        val bella = RetiredKitten.voiceId("Bella")
        val shown = notice(listOf(RetiredVoiceMove(null, bella, mary)), emptyList(), defaultVoiceId = mary)
        assertEquals(setOf(VoiceChangeReason.ENGINE), shown?.reasons)
        assertEquals(listOf(R.string.voice_change_body_engine), bodyRes(shown!!.reasons))
    }

    @Test
    fun `a move off the Jenny pack is told as its engine leaving`() {
        val jenny = VitsVoiceCatalog.voiceId(VitsVoiceCatalog.JENNY_PACK_ID)
        val shown = notice(listOf(RetiredVoiceMove("Reading", jenny, mary)), listOf(alias("Reading", mary)))
        assertEquals(setOf(VoiceChangeReason.ENGINE), shown?.reasons)
    }

    @Test
    fun `with both reasons on the card, one body line each, the removal's first`() {
        val moves = listOf(
            RetiredVoiceMove("Kitten", RetiredKitten.voiceId("Leo"), stephen),
            RetiredVoiceMove("Reading", azelma, mary),
        )
        val shown = notice(moves, listOf(alias("Kitten", stephen), alias("Reading", mary)))
        assertEquals(setOf(VoiceChangeReason.ENGINE, VoiceChangeReason.REMOVED), shown?.reasons)
        assertEquals(listOf(R.string.voice_change_body, R.string.voice_change_body_engine), bodyRes(shown!!.reasons))
    }
}
