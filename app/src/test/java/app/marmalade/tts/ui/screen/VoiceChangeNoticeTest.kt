package app.marmalade.tts.ui.screen

import app.marmalade.tts.R
import app.marmalade.tts.data.KittenDirectVoiceCatalog
import app.marmalade.tts.data.PocketLanguages
import app.marmalade.tts.data.PocketVoiceCatalog
import app.marmalade.tts.data.RetiredKokoro
import app.marmalade.tts.data.RetiredVoiceMove
import app.marmalade.tts.data.VitsVoiceCatalog
import app.marmalade.tts.data.db.VoiceAlias
import app.marmalade.tts.install.EngineCatalog
import app.marmalade.tts.install.VoicePackCatalog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** What the voices-changed card (#170) shows for a moves record. */
class VoiceChangeNoticeTest {

    // Retired ids (#209): where a move comes from.
    private val nicole = RetiredKokoro.voiceId("af_nicole")
    private val heart = RetiredKokoro.voiceId("af_heart")
    // Live voices: where a move lands, and what an alias is on now.
    private val bella = KittenDirectVoiceCatalog.voiceId("Bella")
    private val kiki = KittenDirectVoiceCatalog.voiceId("Kiki")
    private val azelma = PocketVoiceCatalog.voiceId("azelma")
    private val mary = PocketVoiceCatalog.voiceId("mary")
    private val alba = PocketVoiceCatalog.voiceId("alba")

    private val names = mapOf(bella to "Bella", kiki to "Kiki", mary to "Mary", alba to "Alba")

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
        defaultVoiceId: String = kiki,
        installed: (String) -> Boolean = { true },
    ) = voiceChangeNotice(moves, aliases, defaultVoiceId, names::get, installed)

    @Test
    fun `nothing recorded shows nothing`() {
        assertNull(notice(emptyList(), listOf(alias("Reading", bella))))
    }

    @Test
    fun `an alias still on its replacement gets a line naming the new voice`() {
        val shown = notice(listOf(RetiredVoiceMove("Reading", nicole, bella)), listOf(alias("Reading", bella)))
        assertEquals(listOf(VoiceChangeLine("id-Reading", "Reading", bella, "Bella")), shown?.lines)
        assertEquals(emptyList<VoiceChangeDownload>(), shown?.downloads)
    }

    @Test
    fun `an alias changed since or deleted drops off, and with nothing left the card goes`() {
        val moves = listOf(RetiredVoiceMove("Reading", nicole, bella), RetiredVoiceMove("Gone", nicole, bella))
        assertNull(notice(moves, listOf(alias("Reading", kiki))))
    }

    @Test
    fun `the default voice moving with an alias onto the same voice is one line`() {
        val moves = listOf(RetiredVoiceMove("Alba", azelma, mary), RetiredVoiceMove(null, azelma, mary))
        val shown = notice(moves, listOf(alias("Alba", mary)), defaultVoiceId = mary)
        assertEquals(listOf("Alba"), shown?.lines?.map { it.aliasName })
    }

    @Test
    fun `the default voice moving on its own gets its line, after the aliases`() {
        val moves = listOf(RetiredVoiceMove(null, azelma, mary), RetiredVoiceMove("Reading", nicole, bella))
        val shown = notice(moves, listOf(alias("Reading", bella)), defaultVoiceId = mary)
        assertEquals(
            listOf(VoiceChangeLine("id-Reading", "Reading", bella, "Bella"), VoiceChangeLine(null, null, mary, "Mary")),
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

    private val rosie = KittenDirectVoiceCatalog.voiceId("Rosie")

    @Test
    fun `a voice on Kitten until Pocket arrives names both voices and offers Pocket`() {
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

    private val chaowenPack = VoicePackCatalog.ZH_CHAOWEN_MEDIUM
    private val chaowen = VitsVoiceCatalog.voiceId(chaowenPack.id)
    private val xiaobei = RetiredKokoro.voiceId("zf_xiaobei")

    @Test
    fun `a VITS voice's download is its pack, a Pocket voice's its engine`() {
        assertEquals(chaowenPack.id, voiceChangeDownloadKey(chaowen))
        assertEquals(PocketVoiceCatalog.ENGINE, voiceChangeDownloadKey(mary))
        // A pack this build doesn't ship falls back to the engine.
        assertEquals(VitsVoiceCatalog.ENGINE, voiceChangeDownloadKey(VitsVoiceCatalog.voiceId("xx-gone")))
    }

    @Test
    fun `with VITS installed but not the Chaowen pack, the card offers the pack and its size`() {
        val moves = listOf(RetiredVoiceMove("Reading", xiaobei, rosie, chaowen))
        val shown = notice(
            moves,
            listOf(alias("Reading", rosie)),
            // The VITS engine (its English pack) is installed; Chaowen's pack isn't.
            installed = { it != chaowenPack.id },
        )
        assertEquals(
            listOf(
                VoiceChangeLine(
                    "id-Reading", "Reading", rosie, "Rosie",
                    intendedVoiceName = "zh-chaowen-medium", intendedEngineName = chaowenPack.displayName, intendedInPack = true,
                ),
            ),
            shown?.lines,
        )
        assertEquals(
            listOf(
                VoiceChangeDownload(
                    VitsVoiceCatalog.ENGINE, chaowenPack.displayName, chaowenPack.archive.sizeBytes,
                    voiceCount = 1, speaksMeanwhile = true, packId = chaowenPack.id,
                ),
            ),
            shown?.downloads,
        )
        assertEquals(chaowenPack.id, shown?.downloads?.single()?.key)
    }

    @Test
    fun `once the Chaowen pack is installed, nothing downloads`() {
        val shown = notice(
            listOf(RetiredVoiceMove("Reading", xiaobei, rosie, chaowen)),
            listOf(alias("Reading", rosie)),
            installed = { true },
        )
        assertEquals(emptyList<VoiceChangeDownload>(), shown?.downloads)
        assertNull(shown?.lines?.single()?.intendedVoiceName)
    }

    @Test
    fun `a voice that landed on Chaowen itself, with no pack, can't speak until the pack is downloaded`() {
        val shown = notice(
            listOf(RetiredVoiceMove("Reading", xiaobei, chaowen)),
            listOf(alias("Reading", chaowen)),
            installed = { it != chaowenPack.id },
        )
        assertEquals(listOf(chaowenPack.id to false), shown?.downloads?.map { it.key to it.speaksMeanwhile })
    }

    @Test
    fun `a Hindi voice on Kitten until Pocket Hindi arrives is offered that engine`() {
        val hindi = EngineCatalog.byName(PocketLanguages.HINDI.engine)!!
        val rasa = PocketLanguages.HINDI.voiceId("rasa_female")
        val shown = notice(
            listOf(RetiredVoiceMove("Reading", RetiredKokoro.voiceId("hf_alpha"), rosie, rasa)),
            listOf(alias("Reading", rosie)),
            installed = { it != hindi.name },
        )
        assertEquals(hindi.displayName, shown?.lines?.single()?.intendedEngineName)
        assertEquals(
            listOf(VoiceChangeDownload(hindi.name, hindi.displayName, hindi.downloadSizeBytes, voiceCount = 1, speaksMeanwhile = true)),
            shown?.downloads,
        )
    }

    @Test
    fun `a voice without a catalog row is named by its key`() {
        val stray = PocketVoiceCatalog.voiceId("stray")
        val shown = notice(listOf(RetiredVoiceMove("Reading", nicole, stray)), listOf(alias("Reading", stray)))
        assertEquals("stray", shown?.lines?.single()?.voiceName)
    }

    // -- #206: a voice one language can't speak --------------------------------

    private val hiJessica = PocketLanguages.HINDI.voiceId("jessica")
    private val hiCamille = PocketLanguages.HINDI.voiceId("camille")

    @Test
    fun `a move off a language's excluded voice is told as that, not as a removal`() {
        val shown = notice(listOf(RetiredVoiceMove("Hindi", hiJessica, hiCamille)), listOf(alias("Hindi", hiCamille)))
        assertEquals(setOf(VoiceChangeReason.LANGUAGE), shown?.reasons)
        assertEquals(R.string.voice_change_title_language, titleRes(shown!!.reasons))
        assertEquals(listOf(R.string.voice_change_body_language), bodyRes(shown.reasons))
    }

    @Test
    fun `with a removal on the card too, it keeps the removal's title and says both`() {
        val moves = listOf(RetiredVoiceMove("Hindi", hiJessica, hiCamille), RetiredVoiceMove("Reading", azelma, mary))
        val shown = notice(moves, listOf(alias("Hindi", hiCamille), alias("Reading", mary)))
        assertEquals(setOf(VoiceChangeReason.LANGUAGE, VoiceChangeReason.REMOVED), shown?.reasons)
        assertEquals(R.string.voice_change_title, titleRes(shown!!.reasons))
        assertEquals(listOf(R.string.voice_change_body, R.string.voice_change_body_language), bodyRes(shown.reasons))
    }

    @Test
    fun `a removal alone reads as before`() {
        val shown = notice(listOf(RetiredVoiceMove("Reading", azelma, mary)), listOf(alias("Reading", mary)))
        assertEquals(setOf(VoiceChangeReason.REMOVED), shown?.reasons)
        assertEquals(R.string.voice_change_title, titleRes(shown!!.reasons))
        assertEquals(listOf(R.string.voice_change_body), bodyRes(shown.reasons))
    }
}
