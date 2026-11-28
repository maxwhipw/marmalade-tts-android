package app.marmalade.tts.data

import app.marmalade.tts.service.MarmaladeTtsService
import app.marmalade.tts.data.db.VoiceMeta
import app.marmalade.tts.engine.pocket.PocketVoiceLatents
import java.io.File
import java.nio.file.Files
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** #266: who keeps Kitten or Kokoro through 1.4.0's screen-reader grace period, and when it ends. */
class ScreenReaderGraceTest {

    private val bella = KittenDirectVoiceCatalog.voiceId("Bella")
    private val leo = KittenDirectVoiceCatalog.voiceId("Leo")
    private val siwis = KokoroDirectVoiceCatalog.voiceId("ff_siwis")
    private val dora = KokoroDirectVoiceCatalog.voiceId("pf_dora")
    private val thorsten = KokoroGermanVoiceCatalog.DEFAULT_VOICE_ID
    private val mary = PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID

    private val talkBack = ScreenReaderGrace.Phone(screenReaderOn = true, marmaladeIsDefaultEngine = true)
    private val allOnDisk: (String) -> Boolean = { true }
    private val noPocket: (String) -> Boolean = { false }

    private fun dir(): File = Files.createTempDirectory("grace").toFile().also { it.deleteOnExit() }

    private fun File.withEngines(vararg engines: String) = apply { engines.forEach { File(this, "engines/$it").mkdirs() } }

    @Test
    fun `a screen-reader user on Kitten with no Pocket keeps the Kitten voices they use`() {
        assertEquals(setOf(bella), ScreenReaderGrace.decide(setOf(bella, mary), talkBack, allOnDisk, noPocket))
    }

    @Test
    fun `no screen reader, or another default engine, keeps nothing`() {
        assertEquals(emptySet<String>(), ScreenReaderGrace.decide(setOf(bella), talkBack.copy(screenReaderOn = false), allOnDisk, noPocket))
        assertEquals(emptySet<String>(), ScreenReaderGrace.decide(setOf(bella), talkBack.copy(marmaladeIsDefaultEngine = false), allOnDisk, noPocket))
    }

    @Test
    fun `Pocket for the voice's language moves that voice at the update, other languages stay`() {
        val englishPocket = { engine: String -> engine == PocketVoiceCatalog.ENGINE }
        // Kitten is English: English Pocket moves it; Kokoro's French voice has no French Pocket.
        assertEquals(setOf(siwis), ScreenReaderGrace.decide(setOf(bella, siwis), talkBack, allOnDisk, englishPocket))
        val frenchPocket = { engine: String -> engine == PocketLanguages.FRENCH.engine }
        assertEquals(setOf(bella, dora), ScreenReaderGrace.decide(setOf(bella, siwis, dora), talkBack, allOnDisk, frenchPocket))
        val germanPocket = { engine: String -> engine == PocketLanguages.GERMAN.engine }
        assertEquals(emptySet<String>(), ScreenReaderGrace.decide(setOf(thorsten), talkBack, allOnDisk, germanPocket))
    }

    @Test
    fun `a voice whose engine is gone from disk is not kept`() {
        val onlyKokoro = { engine: String -> engine == KokoroDirectVoiceCatalog.ENGINE }
        assertEquals(setOf(siwis), ScreenReaderGrace.decide(setOf(bella, siwis), talkBack, onlyKokoro, noPocket))
    }

    @Test
    fun `the voice languages and their Pocket engines`() {
        assertEquals("en", ScreenReaderGrace.languageOf(bella))
        assertEquals("fr", ScreenReaderGrace.languageOf(siwis))
        assertEquals("pt", ScreenReaderGrace.languageOf(dora))
        assertEquals("de", ScreenReaderGrace.languageOf(thorsten))
        assertNull(ScreenReaderGrace.languageOf(mary))
        assertEquals(PocketVoiceCatalog.ENGINE, ScreenReaderGrace.pocketEngineFor("en"))
        assertEquals(PocketLanguages.PORTUGUESE.engine, ScreenReaderGrace.pocketEngineFor("pt"))
        assertNull(ScreenReaderGrace.pocketEngineFor("zh"))
        // Pocket Hindi is hidden in 1.4.0 (#264): it doesn't count as having Pocket.
        assertNull(ScreenReaderGrace.pocketEngineFor("hi"))
    }

    @Test
    fun `the first start decides and stores, later starts only drop voices nothing names`() {
        val files = dir().withEngines(KittenDirectVoiceCatalog.ENGINE)
        assertNull(ScreenReaderGrace.read(files))
        var asked = 0
        val phone = { asked++; talkBack }
        assertEquals(setOf(bella, leo), ScreenReaderGrace.updateAtStart(files, setOf(bella, leo, mary), phone))
        assertEquals(setOf(bella, leo), ScreenReaderGrace.read(files))
        // The user switched one alias to Pocket: Leo goes, and the phone isn't asked again.
        assertEquals(setOf(bella), ScreenReaderGrace.updateAtStart(files, setOf(bella, mary), phone))
        assertEquals(1, asked)
        // A Pocket install later doesn't end it; switching the last one does.
        speakingPocket(files, PocketVoiceCatalog.ENGINE)
        assertEquals(setOf(bella), ScreenReaderGrace.updateAtStart(files, setOf(bella, mary), phone))
        assertEquals(emptySet<String>(), ScreenReaderGrace.updateAtStart(files, setOf(mary), phone))
        assertEquals(emptySet<String>(), ScreenReaderGrace.read(files))
        // Over: Bella coming back (a client that saved her) doesn't restart it.
        assertEquals(emptySet<String>(), ScreenReaderGrace.updateAtStart(files, setOf(bella), phone))
    }

    @Test
    fun `an unset default is 1_3's Bella while Kitten is on disk, else 1_4's own`() {
        val files = dir()
        assertNull(ScreenReaderGrace.defaultVoiceAtUpdate(null, files))
        assertEquals(mary, ScreenReaderGrace.defaultVoiceAtUpdate(mary, files))
        files.withEngines(KittenDirectVoiceCatalog.ENGINE)
        assertEquals(KittenDirectVoiceCatalog.DEFAULT_VOICE_ID, ScreenReaderGrace.defaultVoiceAtUpdate(null, files))
        assertEquals(leo, ScreenReaderGrace.defaultVoiceAtUpdate(leo, files))
    }

    @Test
    fun `system TTS's voice for each phone language counts, until a voice it prefers is installed`() {
        val siwisRow = KokoroDirectVoiceCatalog.voices.single { it.id == siwis }
        val bellaRow = KittenDirectVoiceCatalog.voices.single { it.id == bella }
        // English is the aliases' and the default's (systemVoices leaves it out).
        val locales = listOf(Locale.FRANCE, Locale.US, Locale.UK)
        assertEquals(setOf(siwis), ScreenReaderGrace.systemVoices(locales, listOf(siwisRow, bellaRow)))
        val pocketFrench = PocketLanguages.FRENCH.voices.first()
        assertEquals(setOf(pocketFrench.id), ScreenReaderGrace.systemVoices(locales, listOf(siwisRow, bellaRow, pocketFrench)))
        assertEquals(emptySet<String>(), ScreenReaderGrace.systemVoices(listOf(Locale.JAPAN), listOf(siwisRow, bellaRow)))
    }

    @Test
    fun `at start-up, a kept-looking voice on disk is advertisable, a retired or missing one isn't`() {
        val files = dir().withEngines(KittenDirectVoiceCatalog.ENGINE)
        val rows = KittenDirectVoiceCatalog.voices + KokoroDirectVoiceCatalog.voices.single { it.id == siwis }
        // Undecided: Kitten's engine is on disk, so all its voices; Kokoro's isn't.
        assertEquals(KittenDirectVoiceCatalog.voices.map { it.id }, ScreenReaderGrace.advertisableAtStart(rows, files).map { it.id })
        ScreenReaderGrace.write(files, setOf(bella))
        assertEquals(listOf(bella), ScreenReaderGrace.advertisableAtStart(rows, files).map { it.id })
    }

    /** A v35-style Pocket download of [engine]: the speaker projection, no encoder. */
    private fun speakingPocket(files: File, engine: String): File =
        File(files, "engines/$engine").apply { mkdirs(); File(this, PocketVoiceLatents.PROJECTION).writeText("x") }

    @Test
    fun `only a Pocket 1_4 can speak with counts as having Pocket`() {
        val files = dir()
        val pocket = File(files, "engines/${PocketVoiceCatalog.ENGINE}").apply { mkdirs() }
        // A 1.3.x download (before v35): no speaker projection, a voice encoder.
        File(pocket, "mimi_encoder.onnx").writeText("x")
        assertFalse(ScreenReaderGrace.pocketSpeaks(files, PocketVoiceCatalog.ENGINE))
        File(pocket, PocketVoiceLatents.PROJECTION).writeText("x")
        assertFalse(ScreenReaderGrace.pocketSpeaks(files, PocketVoiceCatalog.ENGINE))
        File(pocket, "mimi_encoder.onnx").delete()
        assertTrue(ScreenReaderGrace.pocketSpeaks(files, PocketVoiceCatalog.ENGINE))
        // So a Kitten user with only an old Pocket keeps Kitten at the update.
        val old = dir().withEngines(KittenDirectVoiceCatalog.ENGINE, PocketVoiceCatalog.ENGINE)
        assertEquals(setOf(bella), ScreenReaderGrace.updateAtStart(old, setOf(bella), { talkBack }))
        val updated = dir().withEngines(KittenDirectVoiceCatalog.ENGINE).also { speakingPocket(it, PocketVoiceCatalog.ENGINE) }
        assertEquals(emptySet<String>(), ScreenReaderGrace.updateAtStart(updated, setOf(bella), { talkBack }))
    }

    @Test
    fun `a fresh install decides no grace and never asks again`() {
        val files = dir()
        assertEquals(emptySet<String>(), ScreenReaderGrace.updateAtStart(files, setOf(mary), { talkBack }))
        assertEquals(emptySet<String>(), ScreenReaderGrace.read(files))
    }

    @Test
    fun `before the decision a voice whose engine is on disk counts as kept, after it only a kept one`() {
        val files = dir().withEngines(KittenDirectVoiceCatalog.ENGINE)
        assertTrue(ScreenReaderGrace.isKept(files, bella))
        assertFalse(ScreenReaderGrace.isKept(files, siwis))
        assertFalse(ScreenReaderGrace.isKept(files, mary))
        ScreenReaderGrace.write(files, setOf(leo))
        assertFalse(ScreenReaderGrace.isKept(files, bella))
        assertTrue(ScreenReaderGrace.isKept(files, leo))
    }

    @Test
    fun `a kept voice is not retired for its user, so it is spoken and advertised, and its engine's files stay`() {
        val files = dir().withEngines(KittenDirectVoiceCatalog.ENGINE)
        ScreenReaderGrace.write(files, setOf(bella))
        assertEquals(bella, liveVoiceId(bella, files))
        assertFalse(isRetiredOnDisk(bella, files))
        // Kitten's other voices still retire.
        assertTrue(isRetiredOnDisk(leo, files))
        assertEquals(RetiredKitten.retirements.getValue(leo).target, liveVoiceId(leo, files))
        assertEquals(setOf(KittenDirectVoiceCatalog.ENGINE), ScreenReaderGrace.protectedEngines(setOf(bella)))
        assertFalse(KittenDirectVoiceCatalog.ENGINE in RetiredEngineFiles.deletable(ScreenReaderGrace.protectedEngines(setOf(bella))))
        assertTrue(RetiredKitten.MINI_ENGINE in RetiredEngineFiles.deletable(ScreenReaderGrace.protectedEngines(setOf(bella))))
        val row = VoiceMeta(id = bella, engine = KittenDirectVoiceCatalog.ENGINE, displayName = "Bella", languageCode = "en-US", sampleRate = 24_000, gender = "female")
        val advertised = MarmaladeTtsService.advertisableVoices(listOf(row), { true }, { emptySet() }, { emptySet() }) {
            isRetiredOnDisk(it, files)
        }
        assertEquals(listOf(row), advertised)
    }

    @Test
    fun `once the grace period is over Kitten retires like everyone's`() {
        val files = dir().withEngines(KittenDirectVoiceCatalog.ENGINE)
        ScreenReaderGrace.write(files, emptySet())
        assertTrue(isRetiredOnDisk(bella, files))
        assertEquals(RetiredKitten.retirements.getValue(bella).target, liveVoiceId(bella, files))
        assertEquals(RetiredEngineFiles.ENGINES, RetiredEngineFiles.deletable(ScreenReaderGrace.protectedEngines(emptySet())))
    }
}
