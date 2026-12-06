package app.marmalade.tts.lang

import app.marmalade.tts.data.EmptyVoice
import app.marmalade.tts.data.EmptyVoiceCheck
import app.marmalade.tts.data.InstalledVoiceAssets
import app.marmalade.tts.data.PocketLanguage
import app.marmalade.tts.data.PocketLanguages
import app.marmalade.tts.data.PocketVoiceCatalog
import app.marmalade.tts.data.VitsVoiceCatalog
import app.marmalade.tts.data.db.VoiceAlias
import app.marmalade.tts.install.VoicePackCatalog
import app.marmalade.tts.ui.screen.FakeAliasDao
import app.marmalade.tts.ui.screen.FakeDao
import app.marmalade.tts.ui.screen.FakeSettings
import app.marmalade.tts.ui.screen.fakePrimaryAliases
import java.io.File
import java.util.Locale
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [LanguageVoiceSelector] end to end over fakes — the decision a plain-text
 * share gets (Max, 2026-09-28): detected once on the whole shared text, then
 * [VoiceForLanguage]'s order. The reader goes through the same selector.
 */
class LanguageVoiceSelectorTest {

    private var locale: Locale = Locale.ENGLISH
    private val pocket = PocketVoiceCatalog.ENGINE
    private val vits = VitsVoiceCatalog.ENGINE
    private val pocketDe = PocketLanguages.GERMAN.engine

    /** Chinese is the VITS Chaowen pack's since Kokoro's Mandarin retired (#171, #173). */
    private val chaowenPack = VoicePackCatalog.ZH_CHAOWEN_MEDIUM.id
    private val chaowen = VitsVoiceCatalog.voiceId(chaowenPack)

    /** The English primary: Pocket's, since Kokoro's English voices retired (#171). */
    private val heart = VoiceAlias(
        id = "id-heart",
        name = "id-heart",
        engine = pocket,
        voiceId = PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID,
        speed = 1.0f,
        effectPreset = "NONE",
        createdAt = 1,
    )

    private val chinese = "这是一个关于果酱的故事。我们今天去市场买了很多橙子，他们说这个应用可以读出文章。"
    private val english = "This is a story about marmalade, and the oranges we bought at the market today."

    /** An encyclopedia-style opening, English names and all — what the reader gets (#59). */
    private val german = "Bremen ist eine Hansestadt im Nordwesten Deutschlands und liegt an der Weser. " +
        "Die Altstadt mit dem Rathaus und dem Roland gehört seit 2004 zum Weltkulturerbe der UNESCO. " +
        "Bekannt ist die Stadt auch durch das Märchen von den Bremer Stadtmusikanten, " +
        "das die Brüder Grimm im Jahr 1819 veröffentlichten."
    private val germanAlias = alias("id-german", PocketLanguages.GERMAN, createdAt = 3)
    private val bothEngines = InstalledVoiceAssets(engines = setOf(pocket, pocketDe))

    /** Chinese is hidden for now (#264): Chaowen on disk is no Chinese voice. Was: moves to it. */
    @Test
    fun `a shared Chinese text on an English primary stays there, Chaowen's pack on disk or not`() = runBlocking {
        val choice = selector(heart).select(chinese, "share", "ShareVoice")

        assertEquals(VoiceChoice.Primary, choice)
    }

    /** The VITS engine installed with another pack doesn't speak Chinese. */
    @Test
    fun `without the Chaowen pack a shared Chinese text stays on the primary`() = runBlocking {
        val ukrainianPackOnly = InstalledVoiceAssets(
            engines = setOf(pocket, vits),
            packs = setOf(VoicePackCatalog.UK_UKRAINIAN_TTS_MEDIUM.id),
        )
        assertEquals(VoiceChoice.Primary, selector(heart, assets = ukrainianPackOnly).select(chinese, "share", "ShareVoice"))
    }

    @Test
    fun `a shared text in the primary's language stays on the primary`() = runBlocking {
        assertEquals(VoiceChoice.Primary, selector(heart).select(english, "share", "ShareVoice"))
    }

    @Test
    fun `an alias that speaks the shared text's language beats an installed voice`() = runBlocking {
        val de = germanAlias.copy(speed = 0.9f)

        val choice = selector(heart, de, assets = bothEngines).select(german, "share", "ShareVoice")

        assertEquals(VoiceChoice.Alias(de.id, de.voiceId, pocketDe, 0.9f), choice)
    }

    /** #264: a test build's alias on the hidden Chaowen is no Chinese voice either. */
    @Test
    fun `an alias on a hidden language's voice isn't chosen for its text`() = runBlocking {
        val zh = heart.copy(id = "id-zh", name = "id-zh", engine = vits, voiceId = chaowen, speed = 0.9f, createdAt = 2)

        assertEquals(VoiceChoice.Primary, selector(heart, zh).select(chinese, "share", "ShareVoice"))
    }

    /** Nothing on disk speaks the language: a primary that speaks is kept. */
    @Test
    fun `with no installed voice for the language the primary is kept`() = runBlocking {
        val choice = selector(heart, assets = InstalledVoiceAssets()).select(chinese, "share", "ShareVoice")

        assertEquals(VoiceChoice.Primary, choice)
    }

    /**
     * #368 (Max q14: no alias that has no voice): the primary's engine is
     * uninstalled and nothing else speaks. No voice, never a try of the
     * missing one, whatever the text's language.
     */
    @Test
    fun `a primary whose voice is not on the phone is no voice when nothing else speaks`() = runBlocking {
        val gone = EmptyVoiceCheck { id -> EmptyVoice.NotDownloaded(pocket).takeIf { id == heart.voiceId } }

        assertEquals(VoiceChoice.None, selector(heart, assets = InstalledVoiceAssets(), emptyVoice = gone).select(english, "share", "ShareVoice"))
        assertEquals(VoiceChoice.None, selector(heart, assets = InstalledVoiceAssets(), emptyVoice = gone).select(german, "article", "ReaderVoice"))
    }

    @Test
    fun `the whole shared text is what gets detected`() = runBlocking {
        // An English lead-in longer than the reader's 2000-char article
        // sample; a share detects on all of it, so the German majority (over
        // the routing share of leaning words, MIN_SHARE) wins.
        val text = english.repeat(30) + german.repeat(80)
        assertTrue("Bremen" !in text.substring(0, 2_000))

        assertTrue(selector(heart, assets = bothEngines).select(text, "share", "ShareVoice") is VoiceChoice.Installed)
    }

    /** #319: German's primary reads it on an English phone; on a German one it is the main alias too. */
    @Test
    fun `a German article is read by the German primary`() = runBlocking {
        val choice = selector(germanAlias, heart, assets = bothEngines).select(german, "article", "ReaderVoice")
        assertEquals(VoiceChoice.Alias(germanAlias.id, germanAlias.voiceId, pocketDe, 1.0f), choice)

        locale = Locale.GERMANY
        assertEquals(VoiceChoice.Primary, selector(germanAlias, heart, assets = bothEngines).select(german, "article", "ReaderVoice"))
    }

    /** In the primary's own Pocket voice (#175): an English voice reads German as German's default. */
    @Test
    fun `a German article on an English primary moves to the installed German voice`() = runBlocking {
        val choice = selector(heart, assets = bothEngines).select(german, "article", "ReaderVoice")

        // German's default: the primary's voice is English Pocket's alone (#259).
        assertEquals(VoiceChoice.Installed(PocketLanguages.GERMAN.defaultVoiceId, pocketDe), choice)
    }

    @Test
    fun `a German article on an English primary moves to a German alias first`() = runBlocking {
        val choice = selector(heart, germanAlias, assets = bothEngines).select(german, "article", "ReaderVoice")

        assertEquals(VoiceChoice.Alias(germanAlias.id, germanAlias.voiceId, germanAlias.engine, 1.0f), choice)
    }

    @Test
    fun `an English article on a German phone is read by the English primary`() = runBlocking {
        locale = Locale.GERMANY
        val choice = selector(germanAlias, heart, assets = bothEngines).select(english.repeat(3), "article", "ReaderVoice")

        assertEquals(VoiceChoice.Alias(heart.id, heart.voiceId, pocket, 1.0f), choice)
    }

    /** Unclear text is in the phone's language; with no alias or voice of it, in the main alias's (#319). */
    @Test
    fun `text the detector can't place is read by the phone language's primary`() = runBlocking {
        locale = Locale.GERMANY
        assertEquals(VoiceChoice.Primary, selector(germanAlias, heart, assets = bothEngines).select("OK 42", "article", "ReaderVoice"))

        locale = Locale.ENGLISH
        val onlyGerman = InstalledVoiceAssets(engines = setOf(pocketDe))
        assertEquals(VoiceChoice.Primary, selector(germanAlias, assets = onlyGerman).select("OK 42", "article", "ReaderVoice"))
    }

    /**
     * #325 review M4 (Max 2026-12-03: unclear text counts as the phone's
     * language; 21:53: a cloud voice is never a fallback). An English phone
     * with no English voice, a cloud alias German's primary: unclear shared
     * text is English, never handed to the German cloud alias.
     */
    @Test
    fun `unclear text never goes to a cloud primary of another language than the phone's`() = runBlocking {
        val cloudDe = VoiceAlias(
            id = "id-cloud", name = "cloud", engine = "cloud-api-v1", voiceId = "cloud-api-v1:openai:gpt-4o-mini-tts:alloy",
            speed = 1.0f, effectPreset = "NONE", createdAt = 1, phonemizationLanguage = "de",
        )
        val choice = selector(cloudDe, assets = InstalledVoiceAssets(engines = setOf(pocketDe)), pointers = mapOf("de" to "id-cloud"))
            .select("OK 42", "share", "ShareVoice")
        assertTrue("$choice", choice != VoiceChoice.Primary && (choice as? VoiceChoice.Alias)?.aliasId != "id-cloud")
    }

    /** #134: names carry no evidence ("Marco Polo" read as Italian before). */
    @Test
    fun `a share full of names stays on an English primary`() = runBlocking {
        val sara = alias("id-sara", PocketLanguages.ITALIAN, createdAt = 2)
        assertEquals(VoiceChoice.Primary, selector(heart, sara).select("Marco Polo traveled to China.", "share", "ShareVoice"))
    }

    /** #134: unclear text is in the system locale's language when the primary's voice is English. */
    @Test
    fun `unclear text on an English primary follows the locale`() = runBlocking {
        locale = Locale.FRANCE
        val choice = selector(heart).select("OK 42", "share", "ShareVoice")

        choice as VoiceChoice.Installed
        assertEquals(PocketLanguages.FRENCH.engine, choice.engine)
    }

    /** The phone is French: so is the main alias. Was (#44b): the single French primary, whatever the locale. */
    @Test
    fun `unclear text stays on a French primary on a French phone`() = runBlocking {
        locale = Locale.FRANCE
        val siwis = alias("id-siwis", PocketLanguages.FRENCH, createdAt = 1)
        assertEquals(VoiceChoice.Primary, selector(siwis, heart).select("OK 42", "share", "ShareVoice"))
    }

    // -- Helpers -------------------------------------------------------------------

    private fun selector(
        primary: VoiceAlias,
        vararg others: VoiceAlias,
        assets: InstalledVoiceAssets = InstalledVoiceAssets(
            engines = setOf(pocket, vits, PocketLanguages.FRENCH.engine, PocketLanguages.ITALIAN.engine),
            packs = setOf(chaowenPack),
        ),
        pointers: Map<String, String>? = null,
        emptyVoice: EmptyVoiceCheck = EmptyVoiceCheck.NONE,
    ): LanguageVoiceSelector {
        val settings = FakeSettings(initialId = primary.voiceId)
        if (pointers == null) settings.setOldPrimary(primary.id) else settings.pointers.value = app.marmalade.tts.data.PrimaryPointers(pointers, oneLanguage = true)
        val route = LanguageRoute(LangDetector(File("src/main/assets/langdetect.tab").readLines(), systemCjk = null)) { locale }
        return LanguageVoiceSelector(
            route = route,
            settings = settings,
            primaryAliases = fakePrimaryAliases(settings, FakeAliasDao(initial = listOf(primary) + others), home = route::localeLanguage),
            voiceDao = FakeDao(
                PocketVoiceCatalog.voices + PocketLanguages.all.flatMap { it.voices } + VitsVoiceCatalog.voices,
            ),
            probeAssets = { assets },
            emptyVoice = emptyVoice,
        )
    }

    /** An alias on [language]'s Pocket, in its default voice. */
    private fun alias(id: String, language: PocketLanguage, createdAt: Long, speed: Float = 1.0f) = VoiceAlias(
        id = id,
        name = id,
        engine = language.engine,
        voiceId = language.defaultVoiceId,
        speed = speed,
        effectPreset = "NONE",
        createdAt = createdAt,
    )
}
