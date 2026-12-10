package app.marmalade.tts.data

import app.marmalade.tts.data.db.VoiceMeta
import app.marmalade.tts.engine.pocket.PocketTemperature
import app.marmalade.tts.engine.pocket.PocketVoiceLatentsData
import app.marmalade.tts.engine.pocket.PocketVoiceTemperatureData
import app.marmalade.tts.service.MarmaladeTtsService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * #274 (Max, 2026-11-27): 2.0.0 ships only the voices he has cleared. Every
 * voice data-curator doesn't mark `ready` is withheld (config.json, one switch
 * each): kept in code, offered by no list, with no latent, sample or credit.
 * And Kokoro's Siwis is the screen-reader grace period's bridge only: she
 * keeps speaking for the users who have her but is never offered to pick.
 *
 * #276 (Max, 2026-11-27): his native-voices-lab clone ratings are rulings, so a voice whose clone he rated "no"
 * is withheld too, but for three he cleared afterwards: Kathleen (rated on an older clip; she ships on ref8) and
 * Kurage and Ei (rated on the stock Japanese engine; cleared on the fine-tune 2.0.0 ships). What ships is
 * exactly data-curator's 2.0.0 release list's `ship` rows that the app carries (research/release-2.0.0-voices.tsv,
 * cdd0cc3).
 *
 * #283 (Max, 2026-11-29, data-curator 23d7164): his seven English shortlist picks ship in 2.0.0 too, so English
 * offers ten and 2.0.0 the 30 voices that list's `offer` column names. They go where the ordering rule puts them
 * (after Alba, Kathleen and Ramone, in library order); the English defaults stay Kathleen and Alba (#271 picks the
 * order, the defaults and the handles' names).
 */
class ClearedVoicesTest {

    private val flavors = listOf("play", "fdroid")

    /** The voices #274 holds out (data-curator 98b05b1: pending-max or blocked), on top of #203's four. */
    private val held = setOf(
        "aiste", "aurelie", "cll", "edresson", "edvardas", "fm44", "iago", "mic", "nic", "oleksa",
        "regina", "sabela", "sharvard_f", "sharvard_m", "siwis", "stoma_f", "stoma_m", "vladas",
    )

    /** The voices #276 holds out: Max rated their clone "no" (native-voices lab, 2026-11-21..24). */
    private val ratedNo = setOf(
        "a96a", "andrea", "antoine_vala", "breaking_1", "davefx", "enrique", "faber", "flemishguy", "javert", "jeff",
        "john_triguero", "richard_cuban", "rony", "tugao",
    )

    /** The voices #385 holds out of 2.0.0 (Max 2026-12-09, final listening pass; data-curator dc35130). */
    private val heldAfterListening = setOf("greggy", "pim", "ronnie", "ssa150803")

    /** The voices round 2 of that pass holds out (#385: Max 2026-12-10; data-curator 21b1ec8, 821d4a4). */
    private val heldAfterRound2 = setOf("manahen", "matsukaze", "midlands_bedfordshire_dialect", "rita", "yesid")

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
        assertEquals(held + ratedNo + heldAfterListening + heldAfterRound2 + setOf("jenny", "ritsu", "rasa_female", "rasa_male"), VoiceLibraryData.withheld)
        // Rated "no" too, but cleared by Max afterwards (#276): they ship.
        for (key in listOf("kathleen", "kurage", "ei")) assertFalse(key, key in VoiceLibraryData.withheld)
        for (key in VoiceLibraryData.withheld) {
            assertTrue(key, SharedVoices.byKey(key) != null)   // held, not deleted
            assertFalse(key, key in PocketVoiceLatentsData.voices)
        }
        assertTrue(VoiceSampleSet.voices.none { it.id.substringAfter(':') in VoiceLibraryData.withheld })
        // The licence screen's Pocket voice entries credit none of them: no source line, no name in a credit's list.
        val licenceLines = LicenseCatalog.components.filter { it.key.startsWith("pocket-") }.flatMap { it.copyright }
        for (key in held + ratedNo + heldAfterListening + heldAfterRound2) {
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

    @Test
    fun `each language offers exactly data-curator's 2_0_0 voices`() {
        // research/release-2.0.0-voices.tsv's `ship` rows the app carries, per engine, in the engine's order.
        fun keys(engine: String) = SharedVoices.forEngine(engine).map { it.key }
        assertEquals(
            listOf("alba", "kathleen", "ramone") + FIVE_ENGLISH,
            keys(PocketVoiceCatalog.ENGINE),
        )
        assertEquals(listOf("thorsten"), keys(PocketLanguages.GERMAN.engine))   // Kerstin held back (#261)
        assertEquals(listOf("estelle", "2181", "erick"), keys(PocketLanguages.FRENCH.engine))
        assertEquals(listOf("zerocool", "chujus"), keys(PocketLanguages.SPANISH.engine))
        assertEquals(listOf("cadu"), keys(PocketLanguages.PORTUGUESE.engine))
        assertEquals(listOf("paola"), keys(PocketLanguages.ITALIAN.engine))
        assertEquals(listOf("alex", "nathalie"), keys(PocketLanguages.DUTCH.engine))   // Pim and Ronnie held (#385)
        assertEquals(listOf("mahiro", "kurage", "ei"), keys(PocketLanguages.JAPANESE.engine))
        // 21 in all: data-curator's `offer` = yes rows at 821d4a4, which held Greggy, Nicolas (ssa150803), Ronnie and Pim,
        // then Bertram, Manahen, Matsukaze, Rita and Yesid (#385; hidden Hindi keeps Rasa's rows, #264, offered to no one).
        val visible = SharedVoices.engines.filter { SharedVoices.languageOf(it) !in HiddenLanguages.CODES }
        assertEquals(21, visible.flatMap { keys(it) }.toSet().size)
    }

    @Test
    fun `every offered voice Max picked a level for is locked at it, and only those`() {
        // #284 (data-curator, 2026-11-29): his shortlist-lab level picks are rulings, 0.3 included. Eleven of the
        // 21 offered voices have one (~/labs/_state/shortlist-lab.json, _at 2026-11-23T06:50:56Z; Siwis and d_29da
        // have picks too but no Pocket voice here, and the held voices' picks left the table with their latents,
        // #385: temperatures.py skips withheld voices; Estelle's 0.7 is Max's round-2 pick); the other ten sample
        // at the default.
        val picks = mapOf(
            "2181" to 0.7f, "brokenhypocrite" to 0.7f, "cadu" to 0.3f, "dwp" to 0.3f, "erick" to 0.3f, "estelle" to 0.7f,
            "paola" to 0.3f, "robert" to 0.3f, "sp46" to 0.5f, "youfied" to 1.0f, "zerocool" to 0.3f,
        )
        assertEquals(picks, PocketVoiceTemperatureData.byVoice)
        val visible = SharedVoices.engines.filter { SharedVoices.languageOf(it) !in HiddenLanguages.CODES }
        val offered = visible.flatMap { engine -> SharedVoices.forEngine(engine).map { it.key } }.toSet()
        assertTrue(offered.containsAll(picks.keys))
        for (key in offered - picks.keys) {
            assertEquals(key, PocketTemperature.Choice(PocketTemperature.DEFAULT, PocketTemperature.Source.DEFAULT), PocketTemperature.forVoice(key))
        }
        assertEquals(10, (offered - picks.keys).size)
    }

    @Test
    fun `the English picks still offered ship with their latents, trails and locked levels, and the defaults stay`() {
        val levels = mapOf(
            "brokenhypocrite" to 0.7f, "dwp" to 0.3f,
            "robert" to 0.3f, "sp46" to 0.5f, "youfied" to 1.0f,
        )
        assertEquals(FIVE_ENGLISH.toSet(), levels.keys)
        for (key in FIVE_ENGLISH) {
            val voice = SharedVoices.byKey(key)!!
            assertEquals(key, "en" to "male", voice.language to voice.gender)
            assertTrue(key, key in PocketVoiceLatentsData.voices)
            assertEquals(key, "records/datasets/kyutai-unmute-voice-donations.md", VoiceLibraryData.consentRecords[key])
            assertEquals(key, PocketTemperature.Choice(levels.getValue(key), PocketTemperature.Source.LOCKED), PocketTemperature.forVoice(key))
        }
        assertEquals("Robert", SharedVoices.byKey("robert")!!.displayName)   // capitalised until #271 names it
        assertEquals("kathleen", PocketLanguages.fallbackKeysFor(PocketVoiceCatalog.ENGINE, "female").single())
        assertEquals("alba", PocketLanguages.defaultVoiceKeyFor(PocketVoiceCatalog.ENGINE))
    }

    @Test
    fun `what named a voice rated no moves to its engine's first voice of that gender`() {
        fun first(engine: String, gender: String) = PocketLanguages.fallbackKeysFor(engine, gender).first()
        val es = PocketLanguages.SPANISH.engine
        // Javier, Max's Spanish default (2026-12-10), is featured, so he leads Spanish and is its first man; Rita
        // held (#385), Spanish has no woman, so its women get its default, Javier too.
        assertEquals("zerocool", first(es, "male"))
        assertEquals(listOf("zerocool"), PocketLanguages.fallbackKeysFor(es, "female"))
        assertEquals(listOf("cadu"), PocketLanguages.fallbackKeysFor(PocketLanguages.PORTUGUESE.engine, "male"))
        assertEquals(listOf("cadu"), PocketLanguages.fallbackKeysFor(PocketLanguages.PORTUGUESE.engine, "female"))
        assertEquals(listOf("mahiro", "kurage", "ei"), PocketLanguages.fallbackKeysFor(PocketLanguages.JAPANESE.engine, "female"))
        // Matsukaze held (#385): Japanese has no man left, so its men get its default, Mahiro.
        assertEquals(listOf("mahiro"), PocketLanguages.fallbackKeysFor(PocketLanguages.JAPANESE.engine, "male"))
        assertEquals(listOf("nathalie"), PocketLanguages.fallbackKeysFor(PocketLanguages.DUTCH.engine, "female"))
        // Ronnie and Pim held (#385): Dutch has no man left, so its men get its default, Alex.
        assertEquals(listOf("alex"), PocketLanguages.fallbackKeysFor(PocketLanguages.DUTCH.engine, "male"))
        assertEquals(listOf("alba", "ramone") + FIVE_ENGLISH, PocketLanguages.fallbackKeysFor(PocketVoiceCatalog.ENGINE, "male"))
        assertEquals(listOf("kathleen"), PocketLanguages.fallbackKeysFor(PocketVoiceCatalog.ENGINE, "female"))
        // Start-up moves an alias, the default voice or an app's request on one of them there.
        val retired = SharedVoices.ownLanguageRetirements
        assertEquals("$es:zerocool", retired["$es:a96a"])
        assertEquals("$es:zerocool", retired["$es:andrea"])
        assertEquals("${PocketVoiceCatalog.ENGINE}:alba", retired["${PocketVoiceCatalog.ENGINE}:javert"])
        val pt = PocketLanguages.PORTUGUESE.engine
        for (key in listOf("faber", "jeff", "tugao")) assertEquals("$pt:cadu", retired["$pt:$key"])
        val nl = PocketLanguages.DUTCH.engine
        assertEquals("$nl:alex", retired["$nl:flemishguy"])
    }

    private companion object {
        /** #283's seven but Greggy and Bertram (held, #385), in English Pocket's order (library order: by published name). */
        val FIVE_ENGLISH = listOf("brokenhypocrite", "dwp", "robert", "sp46", "youfied")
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
