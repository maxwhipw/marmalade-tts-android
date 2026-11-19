package app.marmalade.tts.di

import app.marmalade.tts.data.PocketLanguages
import app.marmalade.tts.data.PocketVoiceCatalog
import app.marmalade.tts.data.RetiredKokoro
import app.marmalade.tts.data.RetiredVoiceMove
import app.marmalade.tts.data.VitsVoiceCatalog
import app.marmalade.tts.data.db.VoiceAlias
import app.marmalade.tts.install.EngineFilesDir
import app.marmalade.tts.install.VoicePackCatalog
import app.marmalade.tts.ui.screen.FakeAliasDao
import app.marmalade.tts.ui.screen.FakeSettings
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test

/** What an install runs after it puts new files under an engine ([engineFilesChanged]). */
class EngineFilesChangedTest {

    private val files: File = Files.createTempDirectory("files-changed").toFile()
    private val george = RetiredKokoro.voiceId("bm_george")
    private val javert = PocketVoiceCatalog.voiceId("javert")
    private val ramone = PocketVoiceCatalog.voiceId("ramone")
    private val mary = PocketVoiceCatalog.voiceId("mary")

    /** English Pocket's files for [keys], as a download puts them on disk. */
    private fun pocketVoices(vararg keys: String) {
        val voices = File(files, "engines/${PocketVoiceCatalog.ENGINE}/voices").apply { mkdirs() }
        keys.forEach { voices.resolve("$it.wav").writeText("x") }
    }

    @After
    fun cleanUp() {
        files.deleteRecursively()
    }

    /**
     * #171: the card's "Download Pocket TTS" finishes the move at once, even
     * after its OK. An English Kokoro man waits on Ramone with Javert meanwhile
     * (a v21 download has only Alba and Javert).
     */
    @Test
    fun `a Pocket download moves a voice waiting on Ramone there, card dismissed or not`() = runTest {
        pocketVoices("alba", "javert")
        val reader = VoiceAlias(
            id = "a1", name = "Reader", engine = PocketVoiceCatalog.ENGINE, voiceId = javert,
            speed = 1f, effectPreset = "none", createdAt = 0L,
        )
        val aliases = FakeAliasDao(listOf(reader))
        val settings = FakeSettings(javert)
        settings.addRetiredVoiceMoves(listOf(RetiredVoiceMove("Reader", george, javert, ramone), RetiredVoiceMove(null, george, javert, ramone)))
        settings.clearRetiredVoiceMoves() // OK on the card
        val hook = engineFilesChanged(settings, aliases, EngineFilesDir { files })

        // A VITS pack arriving: Ramone still can't speak, nothing moves.
        File(files, "engines/${VitsVoiceCatalog.ENGINE}/packs/${VoicePackCatalog.UK_UKRAINIAN_TTS_MEDIUM.id}").mkdirs()
        hook.onChanged(VitsVoiceCatalog.ENGINE)
        assertEquals(javert, aliases.getAll().first().single().voiceId)
        assertEquals(2, settings.pendingRetiredVoicePromotions.first().size)

        pocketVoices("ramone")
        hook.onChanged(PocketVoiceCatalog.ENGINE)

        val moved = aliases.getAll().first().single()
        assertEquals(ramone, moved.voiceId)
        assertEquals(PocketVoiceCatalog.ENGINE, moved.engine)
        assertEquals(ramone, settings.defaultVoiceId.first())
        assertEquals(emptyList<RetiredVoiceMove>(), settings.pendingRetiredVoicePromotions.first())
        assertEquals("the card stays dismissed", emptyList<RetiredVoiceMove>(), settings.retiredVoiceMoves.first())
    }

    /** #173: the card's pack download (VITS already there, with its Ukrainian pack) moves a Mandarin voice to Chaowen. */
    @Test
    fun `a Chaowen pack install moves a voice waiting on it there`() = runTest {
        pocketVoices("mary")
        val vits = File(files, "engines/${VitsVoiceCatalog.ENGINE}")
        File(vits, "packs/${VoicePackCatalog.UK_UKRAINIAN_TTS_MEDIUM.id}").mkdirs()
        val chaowen = VitsVoiceCatalog.voiceId(VoicePackCatalog.ZH_CHAOWEN_MEDIUM.id)
        val xiaobei = RetiredKokoro.voiceId("zf_xiaobei")
        val reader = VoiceAlias(
            id = "a1", name = "Reader", engine = PocketVoiceCatalog.ENGINE, voiceId = mary,
            speed = 1f, effectPreset = "none", createdAt = 0L,
        )
        val aliases = FakeAliasDao(listOf(reader))
        val settings = FakeSettings(mary)
        settings.addRetiredVoiceMoves(listOf(RetiredVoiceMove("Reader", xiaobei, mary, chaowen)))
        val hook = engineFilesChanged(settings, aliases, EngineFilesDir { files })

        // Another VITS pack arriving doesn't bring Chaowen.
        hook.onChanged(VitsVoiceCatalog.ENGINE)
        assertEquals(mary, aliases.getAll().first().single().voiceId)

        File(vits, "packs/${VoicePackCatalog.ZH_CHAOWEN_MEDIUM.id}").mkdirs()
        hook.onChanged(VitsVoiceCatalog.ENGINE)

        val moved = aliases.getAll().first().single()
        assertEquals(chaowen, moved.voiceId)
        assertEquals(VitsVoiceCatalog.ENGINE, moved.engine)
        assertEquals(emptyList<RetiredVoiceMove>(), settings.pendingRetiredVoicePromotions.first())
    }

    /** #172: the card's "Download Pocket TTS Japanese" moves a Japanese voice waiting on Kurage there. */
    @Test
    fun `a Pocket Japanese install moves a voice waiting on Kurage there`() = runTest {
        val japanese = PocketLanguages.JAPANESE
        val kurage = japanese.voiceId("kurage")
        val alpha = RetiredKokoro.voiceId("jf_alpha")
        val reader = VoiceAlias(
            id = "a1", name = "Reader", engine = PocketVoiceCatalog.ENGINE, voiceId = mary,
            speed = 1f, effectPreset = "none", createdAt = 0L,
        )
        val aliases = FakeAliasDao(listOf(reader))
        val settings = FakeSettings(mary)
        settings.addRetiredVoiceMoves(listOf(RetiredVoiceMove("Reader", alpha, mary, kurage)))
        val hook = engineFilesChanged(settings, aliases, EngineFilesDir { files })

        // Another engine arriving doesn't bring Kurage.
        pocketVoices("mary")
        hook.onChanged(PocketVoiceCatalog.ENGINE)
        assertEquals(mary, aliases.getAll().first().single().voiceId)

        File(files, "engines/${japanese.engine}/voices").apply { mkdirs() }.resolve("kurage.wav").writeText("x")
        hook.onChanged(japanese.engine)

        val moved = aliases.getAll().first().single()
        assertEquals(kurage, moved.voiceId)
        assertEquals(japanese.engine, moved.engine)
        assertEquals(emptyList<RetiredVoiceMove>(), settings.pendingRetiredVoicePromotions.first())
    }
}
