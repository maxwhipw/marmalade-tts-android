package app.marmalade.tts.di

import app.marmalade.tts.data.KittenDirectVoiceCatalog
import app.marmalade.tts.data.KokoroDirectVoiceCatalog
import app.marmalade.tts.data.PocketLanguages
import app.marmalade.tts.data.PocketVoiceCatalog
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
    private val bella = KokoroDirectVoiceCatalog.voiceId("af_bella")
    private val rosie = KittenDirectVoiceCatalog.voiceId("Rosie")
    private val mary = PocketVoiceCatalog.voiceId("mary")

    @After
    fun cleanUp() {
        files.deleteRecursively()
    }

    /** #171: the card's "Download Pocket TTS" finishes the move at once, even after its OK. */
    @Test
    fun `a Pocket download moves a voice waiting on Mary there, card dismissed or not`() = runTest {
        File(files, "engines/${KittenDirectVoiceCatalog.ENGINE}").mkdirs()
        val reader = VoiceAlias(
            id = "a1", name = "Reader", engine = KittenDirectVoiceCatalog.ENGINE, voiceId = rosie,
            speed = 1f, effectPreset = "none", createdAt = 0L,
        )
        val aliases = FakeAliasDao(listOf(reader))
        val settings = FakeSettings(rosie)
        settings.addRetiredVoiceMoves(listOf(RetiredVoiceMove("Reader", bella, rosie, mary), RetiredVoiceMove(null, bella, rosie, mary)))
        settings.clearRetiredVoiceMoves() // OK on the card
        val hook = engineFilesChanged(settings, aliases, EngineFilesDir { files })

        // Kitten reinstalled: Mary still can't speak, nothing moves.
        hook.onChanged(KittenDirectVoiceCatalog.ENGINE)
        assertEquals(rosie, aliases.getAll().first().single().voiceId)
        assertEquals(2, settings.pendingRetiredVoicePromotions.first().size)

        File(files, "engines/${PocketVoiceCatalog.ENGINE}/voices").apply { mkdirs() }.resolve("mary.wav").writeText("x")
        hook.onChanged(PocketVoiceCatalog.ENGINE)

        val moved = aliases.getAll().first().single()
        assertEquals(mary, moved.voiceId)
        assertEquals(PocketVoiceCatalog.ENGINE, moved.engine)
        assertEquals(mary, settings.defaultVoiceId.first())
        assertEquals(emptyList<RetiredVoiceMove>(), settings.pendingRetiredVoicePromotions.first())
        assertEquals("the card stays dismissed", emptyList<RetiredVoiceMove>(), settings.retiredVoiceMoves.first())
    }

    /** #173: the card's pack download (VITS already there, with its English pack) moves a Mandarin voice to Chaowen. */
    @Test
    fun `a Chaowen pack install moves a voice waiting on it there`() = runTest {
        File(files, "engines/${KittenDirectVoiceCatalog.ENGINE}").mkdirs()
        val vits = File(files, "engines/${VitsVoiceCatalog.ENGINE}")
        File(vits, "packs/${VoicePackCatalog.EN_JENNY_DIOCO_MEDIUM.id}").mkdirs()
        val chaowen = VitsVoiceCatalog.voiceId(VoicePackCatalog.ZH_CHAOWEN_MEDIUM.id)
        val xiaobei = KokoroDirectVoiceCatalog.voiceId("zf_xiaobei")
        val reader = VoiceAlias(
            id = "a1", name = "Reader", engine = KittenDirectVoiceCatalog.ENGINE, voiceId = rosie,
            speed = 1f, effectPreset = "none", createdAt = 0L,
        )
        val aliases = FakeAliasDao(listOf(reader))
        val settings = FakeSettings(rosie)
        settings.addRetiredVoiceMoves(listOf(RetiredVoiceMove("Reader", xiaobei, rosie, chaowen)))
        val hook = engineFilesChanged(settings, aliases, EngineFilesDir { files })

        // Another VITS pack arriving doesn't bring Chaowen.
        hook.onChanged(VitsVoiceCatalog.ENGINE)
        assertEquals(rosie, aliases.getAll().first().single().voiceId)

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
        File(files, "engines/${KittenDirectVoiceCatalog.ENGINE}").mkdirs()
        val japanese = PocketLanguages.JAPANESE
        val kurage = japanese.voiceId("kurage")
        val alpha = KokoroDirectVoiceCatalog.voiceId("jf_alpha")
        val reader = VoiceAlias(
            id = "a1", name = "Reader", engine = KittenDirectVoiceCatalog.ENGINE, voiceId = rosie,
            speed = 1f, effectPreset = "none", createdAt = 0L,
        )
        val aliases = FakeAliasDao(listOf(reader))
        val settings = FakeSettings(rosie)
        settings.addRetiredVoiceMoves(listOf(RetiredVoiceMove("Reader", alpha, rosie, kurage)))
        val hook = engineFilesChanged(settings, aliases, EngineFilesDir { files })

        // Another engine arriving doesn't bring Kurage.
        File(files, "engines/${PocketVoiceCatalog.ENGINE}/voices").apply { mkdirs() }.resolve("mary.wav").writeText("x")
        hook.onChanged(PocketVoiceCatalog.ENGINE)
        assertEquals(rosie, aliases.getAll().first().single().voiceId)

        File(files, "engines/${japanese.engine}/voices").apply { mkdirs() }.resolve("kurage.wav").writeText("x")
        hook.onChanged(japanese.engine)

        val moved = aliases.getAll().first().single()
        assertEquals(kurage, moved.voiceId)
        assertEquals(japanese.engine, moved.engine)
        assertEquals(emptyList<RetiredVoiceMove>(), settings.pendingRetiredVoicePromotions.first())
    }
}
