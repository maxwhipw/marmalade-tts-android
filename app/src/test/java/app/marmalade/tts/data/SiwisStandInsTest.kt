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
        migrateRetiredVoices(resolveRetirements(movableRetirements - grace.kept, canSpeak), aliases, voices, settings)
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
        assertEquals(mapOf("Sakura" to alpha), ScreenReaderGrace.siwisOrigins(files))

        // Japanese Pocket: Sakura goes to its first woman, not to French.
        install(PocketLanguages.JAPANESE.engine)
        hook.onChanged(PocketLanguages.JAPANESE.engine)
        assertEquals(japaneseWoman, aliases.voiceOf("Sakura"))
        val last = start(aliases, settings)
        assertEquals(emptySet<String>(), last.kept)
        assertEquals(listOf(kathleen, japaneseWoman), aliases.getAll().first().map { it.voiceId })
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
    fun `an alias the user moved off Siwis keeps the voice they chose, and its record goes`() = runTest {
        val aliases = FakeAliasDao(listOf(alias("Heart", heart)))
        val settings = FakeSettings(initialId = alba)
        start(aliases, settings)
        aliases.upsert(alias("Heart", alba))
        install(PocketVoiceCatalog.ENGINE)
        start(aliases, settings)
        assertEquals(alba, aliases.voiceOf("Heart"))
        assertEquals(emptyMap<String, String>(), ScreenReaderGrace.siwisOrigins(files))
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
        assertEquals(emptySet<String>(), start(aliases, settings, systemVoices = system, engineAliases = engineAliases).kept)
        assertEquals(listOf(kathleen, japaneseWoman), aliases.getAll().first().map { it.voiceId })
        assertEquals(emptyMap<String, String>(), ScreenReaderGrace.siwisOrigins(files))
    }
}
