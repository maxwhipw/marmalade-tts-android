package app.marmalade.tts.data

import app.marmalade.tts.data.db.VoiceAlias
import app.marmalade.tts.di.engineFilesChanged
import app.marmalade.tts.engine.pocket.PocketVoiceLatents
import app.marmalade.tts.install.EngineFilesDir
import app.marmalade.tts.ui.screen.FakeAliasDao
import app.marmalade.tts.ui.screen.FakeDao
import app.marmalade.tts.ui.screen.FakeSettings
import app.marmalade.tts.ui.screen.fakePrimaryAliases
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test

/**
 * #359: when a screen-reader grace user's Siwis stops standing in for an
 * alias, the alias goes where its old Kokoro voice retires for everyone (its
 * own language's Pocket, by gender: Max 2026-11-27 "English men → Alba, women
 * → Kathleen"), when its own language's Pocket speaks (Max 2026-12-05 q1),
 * not to her first language's woman once all her languages have one. The
 * start-up steps run as `MarmaladeTtsApplication` runs them.
 */
class SiwisStandInsTest {

    private val files: File = Files.createTempDirectory("siwis-stand-ins").toFile()
    private val siwis = ScreenReaderGrace.SIWIS
    private val heart = KokoroDirectVoiceCatalog.voiceId("af_heart")
    private val adam = KokoroDirectVoiceCatalog.voiceId("am_adam")
    private val alpha = KokoroDirectVoiceCatalog.voiceId("jf_alpha")
    private val bella = KokoroDirectVoiceCatalog.voiceId("af_bella")
    private val kathleen = PocketVoiceCatalog.voiceId("kathleen")
    private val alba = PocketVoiceCatalog.voiceId("alba")
    private val japaneseWoman =
        PocketLanguages.JAPANESE.voiceId(PocketLanguages.fallbackKeysFor(PocketLanguages.JAPANESE.engine, "female").first())
    private val frenchWoman =
        PocketLanguages.FRENCH.voiceId(PocketLanguages.fallbackKeysFor(PocketLanguages.FRENCH.engine, "female").first())

    private fun alias(id: String, voiceId: String) = VoiceAlias(
        id = id, name = id, engine = voiceId.substringBefore(':'), voiceId = voiceId,
        speed = 1f, effectPreset = "none", createdAt = 0L,
    )

    @Before
    fun kokoroOnDisk() {
        // The production entry points read the const.
        assumeTrue(ScreenReaderGrace.SIWIS_CLEARED)
        File(files, "engines/${KokoroDirectVoiceCatalog.ENGINE}").mkdirs()
    }

    @After
    fun cleanUp() {
        files.deleteRecursively()
    }

    /** [engine]'s 2.0.0 download: its speaker projection makes the APK's latents its voices. */
    private fun install(engine: String) {
        File(files, "engines/$engine").apply { mkdirs() }.resolve(PocketVoiceLatents.PROJECTION).writeText("x")
    }

    /** Start-up's grace steps and retirements, in `MarmaladeTtsApplication`'s order. */
    private suspend fun start(
        aliases: FakeAliasDao,
        settings: FakeSettings,
        screenReader: Boolean = true,
        systemVoices: Set<String> = emptySet(),
        engineAliases: EngineAliasRepository? = null,
    ): ScreenReaderGrace.Start {
        val voices = FakeDao(emptyList())
        val grace = ScreenReaderGrace.updateAtStart(
            files,
            aliases.getAll().first().mapTo(HashSet()) { it.voiceId } + settings.defaultVoiceId.first() + systemVoices,
            { screenReader },
        )
        ScreenReaderGrace.recordSiwisOrigins(
            files, aliases.getAll().first().associate { it.id to it.voiceId }, settings.defaultVoiceId.first(), grace.moves,
        )
        migrateRetiredVoices(grace.moves, aliases, voices, settings)
        endSiwisStandIns(files, aliases, settings)
        val canSpeak = { voiceId: String -> canSpeakOnDisk(files, voiceId) }
        migrateRetiredVoices(
            resolveRetirements(movableRetirements - grace.kept, canSpeak), aliases, voices, settings,
            intended = movableRetiredVoices - grace.kept, canSpeak = canSpeak,
        )
        engineAliases?.ensure()
        return grace
    }

    private suspend fun FakeAliasDao.voiceOf(id: String) = getAll().first().single { it.id == id }.voiceId

    /** B4's S1 on the 6a: an en-US + ja-JP phone, English Kokoro Heart and a Japanese Kokoro alias, TalkBack on. */
    @Test
    fun `an en and ja phone's aliases each go to their own language's Pocket woman, as each is installed`() = runTest {
        val aliases = FakeAliasDao(listOf(alias("Heart", heart), alias("Sakura", alpha)))
        val settings = FakeSettings(initialId = heart)
        val hook = engineFilesChanged(settings, aliases, EngineFilesDir { files })

        assertEquals(setOf(siwis), start(aliases, settings).kept)
        assertEquals(siwis, aliases.voiceOf("Heart"))
        assertEquals(siwis, aliases.voiceOf("Sakura"))
        assertEquals(mapOf("Heart" to heart, "Sakura" to alpha, ScreenReaderGrace.DEFAULT_ORIGIN to heart), ScreenReaderGrace.siwisOrigins(files))

        // English Pocket: Heart's grace ends at the install, Sakura's doesn't.
        install(PocketVoiceCatalog.ENGINE)
        hook.onChanged(PocketVoiceCatalog.ENGINE)
        assertEquals(kathleen, aliases.voiceOf("Heart"))
        assertEquals(kathleen, settings.defaultVoiceId.first())
        assertEquals(siwis, aliases.voiceOf("Sakura"))
        assertTrue(ScreenReaderGrace.isKept(files, siwis))
        // The next start keeps her (and Kokoro's files) for Sakura.
        assertEquals(setOf(siwis), start(aliases, settings).kept)
        assertEquals(siwis, aliases.voiceOf("Sakura"))
        // Records stay while their aliases do (#360 L2).
        assertEquals(mapOf("Heart" to heart, "Sakura" to alpha, ScreenReaderGrace.DEFAULT_ORIGIN to heart), ScreenReaderGrace.siwisOrigins(files))

        // Japanese Pocket: Sakura goes to its first woman, not to French.
        install(PocketLanguages.JAPANESE.engine)
        hook.onChanged(PocketLanguages.JAPANESE.engine)
        assertEquals(japaneseWoman, aliases.voiceOf("Sakura"))
        val last = start(aliases, settings)
        assertEquals(emptySet<String>(), last.kept)
        assertEquals(listOf(kathleen, japaneseWoman), aliases.getAll().first().map { it.voiceId })
        // Kokoro's files go after this start; the next one forgets the records.
        assertTrue(KokoroDirectVoiceCatalog.ENGINE in RetiredEngineFiles.deletable(ScreenReaderGrace.protectedEngines(last.kept)))
        RetiredEngineFiles.delete(files, RetiredEngineFiles.deletable(ScreenReaderGrace.protectedEngines(last.kept)))
        start(aliases, settings)
        assertEquals(emptyMap<String, String>(), ScreenReaderGrace.siwisOrigins(files))
        // The voices-changed card has nothing of these moves.
        assertTrue(settings.voiceMoves.value.none { it.from == siwis })
    }

    @Test
    fun `a man's Kokoro voice comes back as the man, Alba`() = runTest {
        val aliases = FakeAliasDao(listOf(alias("Narrator", adam)))
        val settings = FakeSettings(initialId = adam)
        start(aliases, settings)
        assertEquals(siwis, aliases.voiceOf("Narrator"))
        install(PocketVoiceCatalog.ENGINE)
        // No install hook this time (the app was closed): the next start moves it.
        start(aliases, settings)
        assertEquals(alba, aliases.voiceOf("Narrator"))
        assertEquals(alba, settings.defaultVoiceId.first())
    }

    @Test
    fun `when every language is installed before a start, each alias still goes to its own language`() = runTest {
        val aliases = FakeAliasDao(listOf(alias("Heart", heart), alias("Sakura", alpha), alias("Adam", adam)))
        val settings = FakeSettings(initialId = bella)
        start(aliases, settings)
        install(PocketVoiceCatalog.ENGINE)
        install(PocketLanguages.JAPANESE.engine)
        assertFalse(ScreenReaderGrace.isKept(files, siwis))
        val next = start(aliases, settings)
        assertEquals(emptySet<String>(), next.kept)
        assertEquals(listOf(kathleen, japaneseWoman, alba), aliases.getAll().first().map { it.voiceId })
        // The default voice was Kokoro's Bella: an English woman.
        assertEquals(kathleen, settings.defaultVoiceId.first())
    }

    @Test
    fun `an alias the user moved off Siwis keeps the voice they chose, and its record goes with the alias or with Kokoro`() = runTest {
        val aliases = FakeAliasDao(listOf(alias("Heart", heart), alias("Sakura", alpha)))
        val settings = FakeSettings(initialId = alba)
        start(aliases, settings)
        aliases.upsert(alias("Heart", alba))
        install(PocketVoiceCatalog.ENGINE)
        start(aliases, settings)
        assertEquals(alba, aliases.voiceOf("Heart"))
        // #360 L2: the record stays while the alias does.
        assertEquals(mapOf("Heart" to heart, "Sakura" to alpha), ScreenReaderGrace.siwisOrigins(files))
        aliases.delete("Heart")
        start(aliases, settings)
        assertEquals(mapOf("Sakura" to alpha), ScreenReaderGrace.siwisOrigins(files))
        File(files, "engines/${KokoroDirectVoiceCatalog.ENGINE}").deleteRecursively()
        endSiwisStandIns(files, aliases, settings)
        assertEquals(emptyMap<String, String>(), ScreenReaderGrace.siwisOrigins(files))
    }

    /**
     * #360 M1: Siwis on as herself (a 1.3.x alias on Kokoro's Siwis) serves
     * her own French, so English Pocket alone doesn't end her: the English
     * alias goes to Kathleen, the French one keeps Siwis, and Kokoro stays
     * until French Pocket speaks.
     */
    @Test
    fun `a French alias on Siwis herself keeps her until French Pocket speaks, whatever English Pocket does`() = runTest {
        val aliases = FakeAliasDao(listOf(alias("F", siwis), alias("X", heart)))
        val settings = FakeSettings(initialId = alba)
        val hook = engineFilesChanged(settings, aliases, EngineFilesDir { files })
        assertEquals(setOf(siwis), start(aliases, settings).kept)
        assertEquals(listOf(siwis, siwis), aliases.getAll().first().map { it.voiceId })
        assertEquals(setOf("en", "fr"), ScreenReaderGrace.siwisLanguagesKept(files))

        install(PocketVoiceCatalog.ENGINE)
        hook.onChanged(PocketVoiceCatalog.ENGINE)
        assertEquals(kathleen, aliases.voiceOf("X"))
        assertEquals(siwis, aliases.voiceOf("F"))
        assertTrue(ScreenReaderGrace.isKept(files, siwis))
        assertEquals(siwis, liveVoiceId(siwis, files))
        val next = start(aliases, settings)
        assertEquals(setOf(siwis), next.kept)
        assertEquals(siwis, aliases.voiceOf("F"))
        assertFalse(KokoroDirectVoiceCatalog.ENGINE in RetiredEngineFiles.deletable(ScreenReaderGrace.protectedEngines(next.kept)))

        install(PocketLanguages.FRENCH.engine)
        hook.onChanged(PocketLanguages.FRENCH.engine)
        assertEquals(frenchWoman, aliases.voiceOf("F"))
        assertEquals(kathleen, aliases.voiceOf("X"))
        val last = start(aliases, settings)
        assertEquals(emptySet<String>(), last.kept)
        assertTrue(KokoroDirectVoiceCatalog.ENGINE in RetiredEngineFiles.deletable(ScreenReaderGrace.protectedEngines(last.kept)))
        assertEquals(listOf(frenchWoman, kathleen), aliases.getAll().first().map { it.voiceId })
    }

    /** #360 M1: with French Pocket first, the French alias leaves her at once and the English one keeps her. */
    @Test
    fun `French Pocket first moves the French alias and keeps Siwis for the English one`() = runTest {
        val aliases = FakeAliasDao(listOf(alias("F", siwis), alias("X", heart)))
        val settings = FakeSettings(initialId = alba)
        val hook = engineFilesChanged(settings, aliases, EngineFilesDir { files })
        start(aliases, settings)
        install(PocketLanguages.FRENCH.engine)
        hook.onChanged(PocketLanguages.FRENCH.engine)
        assertEquals(frenchWoman, aliases.voiceOf("F"))
        assertEquals(siwis, aliases.voiceOf("X"))
        assertEquals(setOf(siwis), start(aliases, settings).kept)
        install(PocketVoiceCatalog.ENGINE)
        hook.onChanged(PocketVoiceCatalog.ENGINE)
        assertEquals(kathleen, aliases.voiceOf("X"))
        assertEquals(emptySet<String>(), start(aliases, settings).kept)
    }

    /** #360 L1: an install finishing between start-up's record and its move doesn't lose the record. */
    @Test
    fun `an install between the record and the move keeps the record`() = runTest {
        val aliases = FakeAliasDao(listOf(alias("X", heart)))
        val settings = FakeSettings(initialId = alba)
        val hook = engineFilesChanged(settings, aliases, EngineFilesDir { files })
        val grace = ScreenReaderGrace.updateAtStart(files, setOf(heart, alba), { true })
        ScreenReaderGrace.recordSiwisOrigins(files, mapOf("X" to heart), alba, grace.moves)
        hook.onChanged(PocketLanguages.JAPANESE.engine)
        migrateRetiredVoices(grace.moves, aliases, FakeDao(emptyList()), settings)
        endSiwisStandIns(files, aliases, settings)
        assertEquals(siwis, aliases.voiceOf("X"))
        assertEquals(mapOf("X" to heart), ScreenReaderGrace.siwisOrigins(files))
        install(PocketVoiceCatalog.ENGINE)
        hook.onChanged(PocketVoiceCatalog.ENGINE)
        assertEquals(kathleen, aliases.voiceOf("X"))
    }

    /** #360 L2: an editor opened before the move and saved after it puts the alias back on Siwis; it moves again. */
    @Test
    fun `an alias put back on Siwis after its move moves again from the same record`() = runTest {
        val aliases = FakeAliasDao(listOf(alias("X", heart), alias("Sakura", alpha)))
        val settings = FakeSettings(initialId = alba)
        val hook = engineFilesChanged(settings, aliases, EngineFilesDir { files })
        start(aliases, settings)
        install(PocketVoiceCatalog.ENGINE)
        hook.onChanged(PocketVoiceCatalog.ENGINE)
        assertEquals(kathleen, aliases.voiceOf("X"))
        // The stale editor saves.
        aliases.upsert(alias("X", siwis))
        assertEquals(setOf(siwis), start(aliases, settings).kept)
        assertEquals(kathleen, aliases.voiceOf("X"))
        aliases.upsert(alias("X", siwis))
        hook.onChanged(PocketVoiceCatalog.ENGINE)
        assertEquals(kathleen, aliases.voiceOf("X"))
        assertEquals(siwis, aliases.voiceOf("Sakura"))
    }

    /**
     * #360 L3: a phone that ran an RC before #359 has its aliases on Siwis
     * unrecorded; while her languages are other than French they go to the
     * first one's Pocket woman when she ends, as before #359, not to French.
     */
    @Test
    fun `an unrecorded alias on Siwis serving English goes to Kathleen when she ends`() = runTest {
        val aliases = FakeAliasDao(listOf(alias("X", siwis)))
        val settings = FakeSettings(initialId = siwis)
        val hook = engineFilesChanged(settings, aliases, EngineFilesDir { files })
        ScreenReaderGrace.write(files, setOf(siwis))
        File(files, ScreenReaderGrace.SIWIS_LANGUAGES_FILE).writeText("en")
        assertEquals(setOf(siwis), start(aliases, settings).kept)
        assertEquals(siwis, aliases.voiceOf("X"))
        install(PocketVoiceCatalog.ENGINE)
        hook.onChanged(PocketVoiceCatalog.ENGINE)
        assertEquals(kathleen, aliases.voiceOf("X"))
        assertEquals(kathleen, settings.defaultVoiceId.first())
    }

    /** #360 L3: the same with the install hook missed: the next start moves them, not the retirements to French. */
    @Test
    fun `an unrecorded alias on Siwis serving English goes to Kathleen at the next start too`() = runTest {
        val aliases = FakeAliasDao(listOf(alias("X", siwis)))
        val settings = FakeSettings(initialId = alba)
        ScreenReaderGrace.write(files, setOf(siwis))
        File(files, ScreenReaderGrace.SIWIS_LANGUAGES_FILE).writeText("en")
        install(PocketVoiceCatalog.ENGINE)
        assertEquals(emptySet<String>(), start(aliases, settings).kept)
        assertEquals(kathleen, aliases.voiceOf("X"))
    }

    /** U1: an alias on Siwis is in its old voice's language, so apps see it there and it stays that language's primary. */
    @Test
    fun `an alias on Siwis is in the language of the voice it had`() = runTest {
        val aliases = FakeAliasDao(listOf(alias("Heart", heart), alias("Sakura", alpha)))
        val settings = FakeSettings(initialId = heart)
        start(aliases, settings)
        val primaries = fakePrimaryAliases(
            settings, aliases,
            live = { liveVoiceId(it, files) },
            siwisOrigin = { ScreenReaderGrace.siwisOriginOf(files, it) },
        )
        val onSiwis = aliases.getAll().first()
        assertEquals(listOf("en", "ja"), onSiwis.map(primaries::languageOf))
        assertEquals(mapOf("en" to "Heart", "ja" to "Sakura"), primaries.now().byLanguage.mapValues { it.value.id })
    }

    /**
     * #357: 1.3.4 read Japanese with Kokoro's Alpha, a system voice no alias
     * named, kept as Siwis. Her Japanese gets an alias of its own, so apps
     * still reach her once Heart leaves her at the English install, and it
     * goes to Japanese Pocket's woman when that is installed.
     */
    @Test
    fun `Siwis kept for a system voice with no alias gets an alias in its language, which moves with the rest`() = runTest {
        val aliases = FakeAliasDao(listOf(alias("Heart", heart)))
        val settings = FakeSettings(initialId = heart)
        val engineAliases = EngineAliasRepository(aliases, FakeDao(emptyList()), EngineFilesDir { files }, { settings.defaultVoiceId.first() }, { emptyList() })
        val hook = engineFilesChanged(settings, aliases, EngineFilesDir { files }, ensureAliases = { engineAliases.ensure() })
        val primaries = fakePrimaryAliases(
            settings, aliases,
            live = { liveVoiceId(it, files) },
            siwisOrigin = { ScreenReaderGrace.siwisOriginOf(files, it) },
        )
        val system = setOf(alpha)

        assertEquals(setOf(siwis), start(aliases, settings, systemVoices = system, engineAliases = engineAliases).kept)
        val japanese = aliases.getAll().first().single { it.id != "Heart" }
        assertEquals("Siwis" to siwis, japanese.name to japanese.voiceId)
        assertEquals(alpha, ScreenReaderGrace.siwisOriginOf(files, japanese.id))
        assertEquals(listOf("en", "ja"), aliases.getAll().first().map(primaries::languageOf))
        // A second start makes no other.
        start(aliases, settings, systemVoices = system, engineAliases = engineAliases)
        assertEquals(2, aliases.getAll().first().size)
        // Deleted, it is made again at once (as the Aliases page runs ensure), for Japanese.
        aliases.delete(japanese.id)
        val again = engineAliases.ensure().single()
        assertEquals(alpha, ScreenReaderGrace.siwisOriginOf(files, again.id))
        val japaneseNow = again

        // English Pocket: Heart goes to Kathleen; Japanese still reaches Siwis.
        install(PocketVoiceCatalog.ENGINE)
        hook.onChanged(PocketVoiceCatalog.ENGINE)
        assertEquals(kathleen, aliases.voiceOf("Heart"))
        assertEquals(siwis, aliases.voiceOf(japaneseNow.id))
        assertEquals(mapOf("en" to "Heart", "ja" to japaneseNow.id), primaries.now().byLanguage.mapValues { it.value.id })
        start(aliases, settings, systemVoices = system, engineAliases = engineAliases)
        assertEquals(2, aliases.getAll().first().size)

        // Japanese Pocket: it goes to the Japanese woman, and nothing new is made for Siwis.
        install(PocketLanguages.JAPANESE.engine)
        hook.onChanged(PocketLanguages.JAPANESE.engine)
        assertEquals(japaneseWoman, aliases.voiceOf(japaneseNow.id))
        val last = start(aliases, settings, systemVoices = system, engineAliases = engineAliases)
        assertEquals(emptySet<String>(), last.kept)
        assertEquals(listOf(kathleen, japaneseWoman), aliases.getAll().first().map { it.voiceId })
        // Kokoro's files go after this start; the next one forgets the records (#360 L2) and makes nothing.
        RetiredEngineFiles.delete(files, RetiredEngineFiles.deletable(ScreenReaderGrace.protectedEngines(last.kept)))
        start(aliases, settings, systemVoices = system, engineAliases = engineAliases)
        assertEquals(emptyMap<String, String>(), ScreenReaderGrace.siwisOrigins(files))
        assertEquals(2, aliases.getAll().first().size)
    }

    /**
     * #362 M1: a 1.3.x user with no screen reader and an alias, and the
     * default voice, on Kokoro's Siwis has no grace period: the retirements
     * move them, so the alias keeps the record of what it had ("was Siwis",
     * #299) and the moves are recorded, not a quiet move to Estelle first.
     */
    @Test
    fun `with no grace period an alias on Siwis retires the normal way, with its records`() = runTest {
        val aliases = FakeAliasDao(listOf(alias("F", siwis)))
        val settings = FakeSettings(initialId = siwis)
        assertEquals(emptySet<String>(), start(aliases, settings, screenReader = false).kept)
        assertEquals(frenchWoman, aliases.voiceOf("F"))
        assertEquals(frenchWoman, settings.defaultVoiceId.first())
        val origins = settings.retiredVoiceOrigins.first()
        assertEquals(RetiredVoiceOrigin("F", siwis, frenchWoman), origins["F"])
        assertEquals(siwis, voiceTheAliasHad("F", frenchWoman, origins))
        assertEquals(
            listOf(RetiredVoiceMove("F", siwis, frenchWoman), RetiredVoiceMove(null, siwis, frenchWoman)),
            settings.retiredVoiceMoves.first().map { it.copy(intended = null) },
        )
    }

    /** #362 M1: the same with French Pocket installed: the moves are recorded, and the alias needs no "was" line. */
    @Test
    fun `with no grace period and French Pocket an alias on Siwis still records its move`() = runTest {
        install(PocketLanguages.FRENCH.engine)
        val aliases = FakeAliasDao(listOf(alias("F", siwis)))
        val settings = FakeSettings(initialId = alba)
        val hook = engineFilesChanged(settings, aliases, EngineFilesDir { files })
        // The install hook before the first start (a process that installs before start-up got there) leaves her to it.
        hook.onChanged(PocketLanguages.FRENCH.engine)
        assertEquals(siwis, aliases.voiceOf("F"))
        start(aliases, settings, screenReader = false)
        assertEquals(frenchWoman, aliases.voiceOf("F"))
        assertEquals(listOf(RetiredVoiceMove("F", siwis, frenchWoman)), settings.retiredVoiceMoves.first())
        assertEquals(emptyMap<String, RetiredVoiceOrigin>(), settings.retiredVoiceOrigins.first())
        hook.onChanged(PocketLanguages.FRENCH.engine)
        assertEquals(frenchWoman, aliases.voiceOf("F"))
    }

    /**
     * #362 (head's decision): an alias the app named after Siwis (#357's per
     * language alias, "Siwis", "Siwis 2") takes its new voice's name when it
     * leaves her, numbered when taken; one the user named keeps its name.
     */
    @Test
    fun `an alias named after Siwis is named after its new voice when it leaves her`() = runTest {
        val mahiro = PocketLanguages.JAPANESE.voices.single { it.id == japaneseWoman }.spokenName
        val aliases = FakeAliasDao(
            listOf(
                alias("a", alpha).copy(name = "Siwis"),
                alias("b", alpha).copy(name = "Siwis 2"),
                alias("c", alpha).copy(name = "Sakura"),
                alias("d", kathleen).copy(name = mahiro),
            ),
        )
        val settings = FakeSettings(initialId = alba)
        val hook = engineFilesChanged(settings, aliases, EngineFilesDir { files })
        start(aliases, settings)
        assertEquals(listOf(siwis, siwis, siwis), listOf("a", "b", "c").map { aliases.voiceOf(it) })
        install(PocketLanguages.JAPANESE.engine)
        hook.onChanged(PocketLanguages.JAPANESE.engine)
        val after = aliases.getAll().first().associate { it.id to (it.name to it.voiceId) }
        assertEquals("$mahiro 2" to japaneseWoman, after["a"])
        assertEquals("$mahiro 3" to japaneseWoman, after["b"])
        assertEquals("Sakura" to japaneseWoman, after["c"])
        assertEquals(mahiro to kathleen, after["d"])
    }
}
