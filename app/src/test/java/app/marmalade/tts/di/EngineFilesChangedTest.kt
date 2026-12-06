package app.marmalade.tts.di

import app.marmalade.tts.data.HiddenLanguages
import app.marmalade.tts.data.PocketLanguages
import app.marmalade.tts.data.PocketVoiceCatalog
import app.marmalade.tts.data.RetiredKokoro
import app.marmalade.tts.data.RetiredVoiceMove
import app.marmalade.tts.data.VitsVoiceCatalog
import app.marmalade.tts.data.emptyVoiceOf
import app.marmalade.tts.data.db.VoiceAlias
import app.marmalade.tts.engine.pocket.PocketVoiceLatents
import app.marmalade.tts.install.EngineFilesDir
import app.marmalade.tts.install.EngineFilesSignal
import app.marmalade.tts.install.VoicePackCatalog
import app.marmalade.tts.ui.screen.FakeAliasDao
import app.marmalade.tts.ui.screen.FakeDao
import app.marmalade.tts.ui.screen.FakeSettings
import app.marmalade.tts.ui.screen.fakeEngineAliases
import app.marmalade.tts.ui.screen.fakePrimaryAliases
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
    private val kathleen = PocketVoiceCatalog.voiceId("kathleen")

    /** [engine]'s download on disk: its speaker projection, which makes the APK's latents its voices (#203). */
    private fun pocketDownload(engine: String = PocketVoiceCatalog.ENGINE) {
        File(files, "engines/$engine").apply { mkdirs() }.resolve(PocketVoiceLatents.PROJECTION).writeText("x")
    }

    @After
    fun cleanUp() {
        files.deleteRecursively()
    }

    /**
     * #294: aliases left with no primary while none could speak (an import
     * before its engine is downloaded, #288) get one once a download makes
     * one speak, and the screens are told to re-read the disk.
     */
    @Test
    fun `a download that makes an alias speak sets it as the missing primary, and signals`() = runTest {
        val hindi = VoiceAlias(
            id = "a1", name = "Priya", engine = RetiredKokoro.ENGINE, voiceId = RetiredKokoro.voiceId("hf_alpha"),
            speed = 1f, effectPreset = "none", createdAt = 0L,
        )
        val reader = VoiceAlias(
            id = "a2", name = "Reader", engine = PocketVoiceCatalog.ENGINE, voiceId = kathleen,
            speed = 1f, effectPreset = "none", createdAt = 1L,
        )
        val aliases = FakeAliasDao(listOf(hindi, reader))
        val settings = FakeSettings(kathleen)
        val signal = EngineFilesSignal()
        val primaries = fakePrimaryAliases(settings, aliases, works = { emptyVoiceOf(it, files) == null })
        val hook = engineFilesChanged(settings, aliases, EngineFilesDir { files }, signal, primaries::settle)

        // A VITS pack: neither alias speaks yet, so still no primary.
        File(files, "engines/${VitsVoiceCatalog.ENGINE}/packs/${VoicePackCatalog.UK_UKRAINIAN_TTS_MEDIUM.id}").mkdirs()
        hook.onChanged(VitsVoiceCatalog.ENGINE)
        assertEquals(emptyMap<String, String>(), settings.pointers.value.byLanguage)
        assertEquals(1, signal.changes.value)

        pocketDownload()
        hook.onChanged(PocketVoiceCatalog.ENGINE)
        // Reader, not the older Hindi alias, which can't speak.
        assertEquals(mapOf("en" to "a2"), settings.pointers.value.byLanguage)
        assertEquals(2, signal.changes.value)

        // A set primary is never changed, though its alias can't speak.
        settings.setOldPrimary("a1")
        hook.onChanged(PocketVoiceCatalog.ENGINE)
        assertEquals("a1", settings.pointers.value.byLanguage?.get("en"))
    }

    /**
     * #357: a download from the Engines tab (no walkthrough) gives its engine
     * an alias at once, which becomes its language's primary, so other apps
     * see that language (#343). A second install of it makes no other.
     */
    @Test
    fun `a download gives its engine an alias, which becomes the language's primary`() = runTest {
        val aliases = FakeAliasDao(emptyList())
        val settings = FakeSettings(javert)
        val works = { id: String -> emptyVoiceOf(id, files) == null }
        val primaries = fakePrimaryAliases(settings, aliases, works = works)
        val engineAliases = fakeEngineAliases(aliases, FakeDao(PocketVoiceCatalog.voices), works = works)
        val hook = engineFilesChanged(settings, aliases, EngineFilesDir { files }, EngineFilesSignal(), primaries::settle, { engineAliases.ensure() })

        pocketDownload()
        hook.onChanged(PocketVoiceCatalog.ENGINE)
        hook.onChanged(PocketVoiceCatalog.ENGINE)

        val made = aliases.getAll().first().single()
        assertEquals("Alba" to PocketVoiceCatalog.DEFAULT_VOICE_ID, made.name to made.voiceId)
        assertEquals(mapOf("en" to made.id), settings.pointers.value.byLanguage)
    }

    @Test
    fun `every install is passed on, so a Pocket one can take the install-Pocket notification down (#267)`() = runTest {
        val seen = mutableListOf<String>()
        val hook = engineFilesChanged(FakeSettings(javert), FakeAliasDao(emptyList()), EngineFilesDir { files }) { seen += it }
        hook.onChanged(PocketVoiceCatalog.ENGINE)
        hook.onChanged(VitsVoiceCatalog.ENGINE)
        assertEquals(listOf(PocketVoiceCatalog.ENGINE, VitsVoiceCatalog.ENGINE), seen)
    }

    /**
     * #171: the card's "Download Pocket TTS" finishes the move at once, even
     * after its OK. An English Kokoro man waits on Ramone with Javert meanwhile.
     */
    @Test
    fun `a Pocket download moves a voice waiting on Ramone there, card dismissed or not`() = runTest {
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

        pocketDownload()
        hook.onChanged(PocketVoiceCatalog.ENGINE)

        val moved = aliases.getAll().first().single()
        assertEquals(ramone, moved.voiceId)
        assertEquals(PocketVoiceCatalog.ENGINE, moved.engine)
        assertEquals(ramone, settings.defaultVoiceId.first())
        assertEquals(emptyList<RetiredVoiceMove>(), settings.pendingRetiredVoicePromotions.first())
        assertEquals("the card stays dismissed", emptyList<RetiredVoiceMove>(), settings.retiredVoiceMoves.first())
    }

    /**
     * #173: the card's pack download (VITS already there, with another pack) moves a voice waiting on the pack
     * there. Skips while Ukrainian is hidden (#307): nothing moves onto a hidden voice.
     */
    @Test
    fun `a pack install moves a voice waiting on it there`() = runTest {
        // Ukrainian: Chaowen, the case's pack until #264, is hidden with Chinese, and nothing moves onto it.
        org.junit.Assume.assumeFalse(HiddenLanguages.hidesPack(VoicePackCatalog.UK_UKRAINIAN_TTS_MEDIUM.id))
        pocketDownload()
        val vits = File(files, "engines/${VitsVoiceCatalog.ENGINE}")
        File(vits, "packs/${VoicePackCatalog.ZH_CHAOWEN_MEDIUM.id}").mkdirs()
        val lada = VitsVoiceCatalog.voiceId("${VoicePackCatalog.UK_UKRAINIAN_TTS_MEDIUM.id}#0")
        val oldLada = VitsVoiceCatalog.voiceId("uk-lada-x_low")
        val reader = VoiceAlias(
            id = "a1", name = "Reader", engine = PocketVoiceCatalog.ENGINE, voiceId = kathleen,
            speed = 1f, effectPreset = "none", createdAt = 0L,
        )
        val aliases = FakeAliasDao(listOf(reader))
        val settings = FakeSettings(kathleen)
        settings.addRetiredVoiceMoves(listOf(RetiredVoiceMove("Reader", oldLada, kathleen, lada)))
        val hook = engineFilesChanged(settings, aliases, EngineFilesDir { files })

        // Another VITS pack arriving doesn't bring the Ukrainian one.
        hook.onChanged(VitsVoiceCatalog.ENGINE)
        assertEquals(kathleen, aliases.getAll().first().single().voiceId)

        File(vits, "packs/${VoicePackCatalog.UK_UKRAINIAN_TTS_MEDIUM.id}").mkdirs()
        hook.onChanged(VitsVoiceCatalog.ENGINE)

        val moved = aliases.getAll().first().single()
        assertEquals(lada, moved.voiceId)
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
            id = "a1", name = "Reader", engine = PocketVoiceCatalog.ENGINE, voiceId = kathleen,
            speed = 1f, effectPreset = "none", createdAt = 0L,
        )
        val aliases = FakeAliasDao(listOf(reader))
        val settings = FakeSettings(kathleen)
        settings.addRetiredVoiceMoves(listOf(RetiredVoiceMove("Reader", alpha, kathleen, kurage)))
        val hook = engineFilesChanged(settings, aliases, EngineFilesDir { files })

        // Another engine arriving doesn't bring Kurage.
        pocketDownload()
        hook.onChanged(PocketVoiceCatalog.ENGINE)
        assertEquals(kathleen, aliases.getAll().first().single().voiceId)

        pocketDownload(japanese.engine)
        hook.onChanged(japanese.engine)

        val moved = aliases.getAll().first().single()
        assertEquals(kurage, moved.voiceId)
        assertEquals(japanese.engine, moved.engine)
        assertEquals(emptyList<RetiredVoiceMove>(), settings.pendingRetiredVoicePromotions.first())
    }
}
