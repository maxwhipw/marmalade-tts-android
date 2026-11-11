package app.marmalade.tts.ui.screen

import app.marmalade.tts.data.KittenDirectVoiceCatalog
import app.marmalade.tts.data.KokoroDirectVoiceCatalog
import app.marmalade.tts.data.PocketVoiceCatalog
import app.marmalade.tts.data.RetiredVoiceMove
import app.marmalade.tts.data.db.VoiceAlias
import app.marmalade.tts.install.EngineCatalog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** What the voices-changed card (#170) shows for a moves record. */
class VoiceChangeNoticeTest {

    private val nicole = KokoroDirectVoiceCatalog.voiceId("af_nicole")
    private val bella = KokoroDirectVoiceCatalog.voiceId("af_bella")
    private val heart = KokoroDirectVoiceCatalog.voiceId("af_heart")
    private val azelma = PocketVoiceCatalog.voiceId("azelma")
    private val mary = PocketVoiceCatalog.voiceId("mary")
    private val alba = PocketVoiceCatalog.voiceId("alba")

    private val names = mapOf(bella to "Bella", heart to "Heart", mary to "Mary", alba to "Alba")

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
        defaultVoiceId: String = heart,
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
        assertNull(notice(moves, listOf(alias("Reading", heart))))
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
        val shown = notice(
            listOf(RetiredVoiceMove("Reading", nicole, bella)),
            listOf(alias("Reading", bella)),
            installed = { false },
        )
        assertEquals(emptyList<VoiceChangeDownload>(), shown?.downloads)
    }

    // -- #171: a move that landed on a fallback until its engine is downloaded --

    private val rosie = KittenDirectVoiceCatalog.voiceId("Rosie")

    @Test
    fun `a voice on Kitten until Pocket arrives names both voices and offers Pocket`() {
        val moves = listOf(RetiredVoiceMove("Reading", bella, rosie, mary), RetiredVoiceMove(null, bella, rosie, mary))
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
        val moves = listOf(RetiredVoiceMove("Reading", bella, rosie, mary), RetiredVoiceMove("News", heart, mary))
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

    @Test
    fun `a voice without a catalog row is named by its key`() {
        val stray = KokoroDirectVoiceCatalog.voiceId("af_stray")
        val shown = notice(listOf(RetiredVoiceMove("Reading", nicole, stray)), listOf(alias("Reading", stray)))
        assertEquals("af_stray", shown?.lines?.single()?.voiceName)
    }
}
