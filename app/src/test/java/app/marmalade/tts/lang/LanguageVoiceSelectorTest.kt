package app.marmalade.tts.lang

import app.marmalade.tts.data.InstalledVoiceAssets
import app.marmalade.tts.data.KokoroDirectVoiceCatalog
import app.marmalade.tts.data.KokoroGermanVoiceCatalog
import app.marmalade.tts.data.PocketVoiceCatalog
import app.marmalade.tts.data.VitsVoiceCatalog
import app.marmalade.tts.data.db.VoiceAlias
import app.marmalade.tts.install.VoicePackCatalog
import app.marmalade.tts.ui.screen.FakeAliasDao
import app.marmalade.tts.ui.screen.FakeDao
import app.marmalade.tts.ui.screen.FakeSettings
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

    private val kokoro = KokoroDirectVoiceCatalog.ENGINE
    private var locale: Locale = Locale.ENGLISH
    private val pocket = PocketVoiceCatalog.ENGINE
    private val vits = VitsVoiceCatalog.ENGINE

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
    private val thorsten = VoiceAlias(
        id = "id-thorsten",
        name = "Thorsten",
        engine = KokoroGermanVoiceCatalog.ENGINE,
        voiceId = KokoroGermanVoiceCatalog.DEFAULT_VOICE_ID,
        speed = 1.0f,
        effectPreset = "NONE",
        createdAt = 3,
    )
    private val bothEngines = InstalledVoiceAssets(engines = setOf(kokoro, pocket, KokoroGermanVoiceCatalog.ENGINE))

    @Test
    fun `a shared Chinese text on an English primary moves to an installed Chinese voice`() = runBlocking {
        val choice = selector(heart).select(chinese, "share", "ShareVoice")

        assertEquals(VoiceChoice.Installed(chaowen, vits), choice)
    }

    /** The VITS engine installed with another pack doesn't speak Chinese. */
    @Test
    fun `without the Chaowen pack a shared Chinese text stays on the primary`() = runBlocking {
        val englishPackOnly = InstalledVoiceAssets(
            engines = setOf(kokoro, pocket, vits),
            packs = setOf(VoicePackCatalog.EN_JENNY_DIOCO_MEDIUM.id),
        )
        assertEquals(VoiceChoice.Primary, selector(heart, assets = englishPackOnly).select(chinese, "share", "ShareVoice"))
    }

    @Test
    fun `a shared text in the primary's language stays on the primary`() = runBlocking {
        assertEquals(VoiceChoice.Primary, selector(heart).select(english, "share", "ShareVoice"))
    }

    @Test
    fun `an alias that speaks the shared text's language beats an installed voice`() = runBlocking {
        val zh = heart.copy(id = "id-zh", name = "id-zh", engine = vits, voiceId = chaowen, speed = 0.9f, createdAt = 2)

        val choice = selector(heart, zh).select(chinese, "share", "ShareVoice")

        assertEquals(VoiceChoice.Alias("id-zh", chaowen, vits, 0.9f), choice)
    }

    /** Nothing on disk speaks it: today's behaviour. */
    @Test
    fun `with no installed voice for the language the primary is kept`() = runBlocking {
        val choice = selector(heart, assets = InstalledVoiceAssets()).select(chinese, "share", "ShareVoice")

        assertEquals(VoiceChoice.Primary, choice)
    }

    @Test
    fun `the whole shared text is what gets detected`() = runBlocking {
        // An English lead-in longer than the reader's 2000-char article
        // sample; a share detects on all of it, so the Chinese majority wins.
        val text = english.repeat(30) + chinese.repeat(80)
        assertTrue(text.substring(0, 2_000).none { it in chinese })

        assertTrue(selector(heart).select(text, "share", "ShareVoice") is VoiceChoice.Installed)
    }

    @Test
    fun `a German article on a German primary stays on it`() = runBlocking {
        assertEquals(VoiceChoice.Primary, selector(thorsten, heart, assets = bothEngines).select(german, "article", "ReaderVoice"))
    }

    @Test
    fun `a German article on an English primary moves to the installed German voice`() = runBlocking {
        val choice = selector(heart, assets = bothEngines).select(german, "article", "ReaderVoice")

        assertEquals(VoiceChoice.Installed(KokoroGermanVoiceCatalog.DEFAULT_VOICE_ID, KokoroGermanVoiceCatalog.ENGINE), choice)
    }

    @Test
    fun `a German article on an English primary moves to a German alias first`() = runBlocking {
        val choice = selector(heart, thorsten, assets = bothEngines).select(german, "article", "ReaderVoice")

        assertEquals(VoiceChoice.Alias(thorsten.id, thorsten.voiceId, thorsten.engine, 1.0f), choice)
    }

    @Test
    fun `an English article on a German primary moves to an English voice`() = runBlocking {
        val choice = selector(thorsten, heart, assets = bothEngines).select(english.repeat(3), "article", "ReaderVoice")

        assertEquals(VoiceChoice.Alias(heart.id, heart.voiceId, pocket, 1.0f), choice)
    }

    /** Unclear text is the German voice's language (#134): it is never swapped for an English default. */
    @Test
    fun `text the detector can't place stays on a German primary`() = runBlocking {
        assertEquals(VoiceChoice.Primary, selector(thorsten, heart, assets = bothEngines).select("OK 42", "article", "ReaderVoice"))
    }

    /** #134: names carry no evidence ("Marco Polo" read as Italian before). */
    @Test
    fun `a share full of names stays on an English primary`() = runBlocking {
        val sara = alias("id-sara", "if_sara", createdAt = 2)
        assertEquals(VoiceChoice.Primary, selector(heart, sara).select("Marco Polo traveled to China.", "share", "ShareVoice"))
    }

    /** #134: unclear text is in the system locale's language when the primary's voice is English. */
    @Test
    fun `unclear text on an English primary follows the locale`() = runBlocking {
        locale = Locale.FRANCE
        val choice = selector(heart).select("OK 42", "share", "ShareVoice")

        choice as VoiceChoice.Installed
        assertEquals("fr-FR", KokoroDirectVoiceCatalog.languageFor(choice.voiceId.substringAfter(':')))
    }

    /** #44b: a primary voice in one non-English language keeps unclear text, whatever the locale. */
    @Test
    fun `unclear text stays on a French primary`() = runBlocking {
        val siwis = alias("id-siwis", "ff_siwis", createdAt = 1)
        assertEquals(VoiceChoice.Primary, selector(siwis, heart).select("OK 42", "share", "ShareVoice"))
    }

    // -- Helpers -------------------------------------------------------------------

    private fun selector(
        primary: VoiceAlias,
        vararg others: VoiceAlias,
        assets: InstalledVoiceAssets = InstalledVoiceAssets(engines = setOf(kokoro, pocket, vits), packs = setOf(chaowenPack)),
    ): LanguageVoiceSelector {
        val settings = FakeSettings(initialId = primary.voiceId)
        runBlocking { settings.setPrimaryAliasId(primary.id) }
        return LanguageVoiceSelector(
            route = LanguageRoute(LangDetector(File("src/main/assets/langdetect.tab").readLines(), systemCjk = null)) { locale },
            settings = settings,
            aliasDao = FakeAliasDao(initial = listOf(primary) + others),
            voiceDao = FakeDao(
                KokoroDirectVoiceCatalog.voices + KokoroGermanVoiceCatalog.voices + PocketVoiceCatalog.voices + VitsVoiceCatalog.voices,
            ),
            probeAssets = { assets },
        )
    }

    private fun alias(id: String, key: String, createdAt: Long, speed: Float = 1.0f) = VoiceAlias(
        id = id,
        name = id,
        engine = kokoro,
        voiceId = KokoroDirectVoiceCatalog.voiceId(key),
        speed = speed,
        effectPreset = "NONE",
        createdAt = createdAt,
    )
}
