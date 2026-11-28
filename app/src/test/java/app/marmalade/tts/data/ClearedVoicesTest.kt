package app.marmalade.tts.data

import app.marmalade.tts.data.db.VoiceMeta
import app.marmalade.tts.engine.pocket.PocketVoiceLatentsData
import app.marmalade.tts.service.MarmaladeTtsService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * #274 (Max, 2026-11-27): 1.4.0 ships only the voices he has cleared. Every
 * voice data-curator doesn't mark `ready` is withheld (config.json, one switch
 * each): kept in code, offered by no list, with no latent, sample or credit.
 * And Kokoro's Siwis is the screen-reader grace period's bridge only: she
 * keeps speaking for the users who have her but is never offered to pick.
 */
class ClearedVoicesTest {

    private val flavors = listOf("play", "fdroid")

    /** The voices #274 holds out (data-curator 98b05b1: pending-max or blocked), on top of #203's four. */
    private val held = setOf(
        "aiste", "aurelie", "cll", "edresson", "edvardas", "fm44", "iago", "mic", "nic", "oleksa",
        "regina", "sabela", "sharvard_f", "sharvard_m", "siwis", "stoma_f", "stoma_m", "vladas",
    )

    /** Withheld voices outside a hidden language ([HiddenLanguages]: Hindi's Rasa stays on hidden Hindi). */
    private val notOffered = VoiceLibraryData.withheld.filter { SharedVoices.byKey(it)!!.language !in HiddenLanguages.CODES }

    private fun row(id: String, engine: String = id.substringBefore(':')) =
        VoiceMeta(id = id, engine = engine, displayName = id, languageCode = "xx", sampleRate = 24_000, gender = null, sortOrder = 0)

    /** Each withheld voice's row on every Pocket engine, as a stale database could still hold it. */
    private val heldRows = SharedVoices.engines.flatMap { engine -> notOffered.map { row("$engine:$it", engine) } }

    /** Everything on disk: every Pocket engine with every withheld voice's files, and the grace engines. */
    private val everything = InstalledVoiceAssets(
        engines = SharedVoices.engines.toSet() + RetiredEngineFiles.ENGINES,
        pocketVoices = notOffered.toSet() + PocketVoiceCatalog.voices.map { it.id.substringAfter(':') },
        pocketLanguageVoices = PocketLanguages.engineNames.associateWith { notOffered.toSet() },
    )

    @Test
    fun `the app withholds every voice config_json holds, and nothing ships of them`() {
        assertTrue(held.all { it in VoiceLibraryData.withheld })
        assertEquals(held + setOf("jenny", "ritsu", "rasa_female", "rasa_male"), VoiceLibraryData.withheld)
        for (key in VoiceLibraryData.withheld) {
            assertTrue(key, SharedVoices.byKey(key) != null)   // held, not deleted
            assertFalse(key, key in PocketVoiceLatentsData.voices)
        }
        assertTrue(VoiceSampleSet.voices.none { it.id.substringAfter(':') in VoiceLibraryData.withheld })
        // The licence screen's Pocket voice entries credit none of them: no source line, no name in a credit's list.
        val licenceLines = LicenseCatalog.components.filter { it.key.startsWith("pocket-") }.flatMap { it.copyright }
        for (key in held) {
            val name = Regex.escape(SharedVoices.byKey(key)!!.displayName)
            val named = Regex("""(^$name: source |[(,] ?$name[,)])""")
            assertTrue("$key credited", licenceLines.none { named.containsMatchIn(it) })
        }
    }

    @Test
    fun `no held voice is offered by any engine, catalog or default, in either flavour`() {
        for (engine in SharedVoices.engines) {
            assertTrue(engine, SharedVoices.forEngine(engine).none { it.key in notOffered })
            assertFalse(engine, PocketLanguages.defaultVoiceKeyFor(engine) in notOffered)
            for (gender in listOf("female", "male", null)) {
                assertTrue("$engine $gender", PocketLanguages.fallbackKeysFor(engine, gender).none { it in notOffered })
            }
        }
        val catalogs = PocketVoiceCatalog.voices + SmallPocket.voices + PocketLanguages.all.flatMap { it.voices }
        assertTrue(catalogs.none { it.id.substringAfter(':') in notOffered })
        assertTrue(VoiceLibraryData.featured.values.none { it in VoiceLibraryData.withheld })
        for (flavor in flavors) for (developer in listOf(false, true)) {
            assertEquals("$flavor $developer", emptyList<VoiceMeta>(), heldRows.pickableVoices(everything, developer, flavor))
        }
        val advertised = MarmaladeTtsService.advertisableVoices(
            heldRows,
            isEngineInstalled = { true },
            installedPocketVoices = { notOffered },
            installedVitsPacks = { emptyList() },
        )
        assertEquals(emptyList<VoiceMeta>(), advertised)
    }

    private fun dir(): File = Files.createTempDirectory("c274").toFile().also { it.deleteOnExit() }

    @Test
    fun `Siwis is never offered to pick, on a grace device or any other`() {
        val siwis = KokoroDirectVoiceCatalog.voices.single { it.id == ScreenReaderGrace.SIWIS }
        val pocketSiwis = PocketLanguages.FRENCH.voiceId("siwis")
        // Her row, as start-up seeds it on a grace device; the grace engines' files on disk; every flavour and mode.
        val rows = listOf(siwis, row(pocketSiwis)) + KittenDirectVoiceCatalog.voices
        for (flavor in flavors) for (developer in listOf(false, true)) {
            assertEquals("$flavor $developer", emptyList<VoiceMeta>(), rows.pickableVoices(everything, developer, flavor))
        }
        // System TTS: a grace device (she is kept) advertises her, the bridge; any other device doesn't.
        fun advertisedOn(files: File) = MarmaladeTtsService.advertisableVoices(
            listOf(siwis),
            isEngineInstalled = { true },
            installedPocketVoices = { emptyList() },
            installedVitsPacks = { emptyList() },
            isRetired = { isRetiredOnDisk(it, files) },
        ).map { it.id }
        val grace = dir().also { File(it, "engines/${KokoroDirectVoiceCatalog.ENGINE}").mkdirs() }
        ScreenReaderGrace.write(grace, setOf(siwis.id))
        val other = dir().also { File(it, "engines/${KokoroDirectVoiceCatalog.ENGINE}").mkdirs() }
        ScreenReaderGrace.write(other, emptySet())
        if (ScreenReaderGrace.SIWIS_CLEARED) assertEquals(listOf(siwis.id), advertisedOn(grace))
        assertEquals(emptyList<String>(), advertisedOn(other))
        // Pocket French's Siwis is a held voice: offered nowhere, and Kokoro's retires past her.
        assertFalse(SharedVoices.offers(SharedVoices.byKey("siwis")!!, PocketLanguages.FRENCH.engine))
        assertFalse(RetiredKokoro.retirements.getValue(siwis.id).target == pocketSiwis)
        assertEquals(pocketSiwis to PocketLanguages.FRENCH.voiceId("estelle"), pocketSiwis to allRetiredVoices[pocketSiwis])
    }
}
