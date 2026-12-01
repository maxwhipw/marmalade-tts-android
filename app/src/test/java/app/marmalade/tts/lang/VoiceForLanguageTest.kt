package app.marmalade.tts.lang

import app.marmalade.tts.data.CloudApiVoiceCatalog
import app.marmalade.tts.data.PocketLanguages
import app.marmalade.tts.data.PocketVoiceCatalog
import app.marmalade.tts.data.VitsVoiceCatalog
import app.marmalade.tts.data.db.VoiceAlias
import app.marmalade.tts.data.db.VoiceMeta
import app.marmalade.tts.install.VoicePackCatalog
import app.marmalade.tts.lang.VoiceDecision.Reason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [VoiceForLanguage] — which voice reads an article or a shared text (Max,
 * 2026-09-28: "Reader should load a language-supported engine if the default
 * alias does not support it", then the same for plain-text shares). The
 * device evidence: Chinese text with primary alias "Heart" (kokoro af_heart,
 * English) was phonemized as Chinese but spoken by the English speaker.
 */
class VoiceForLanguageTest {


    // English is Pocket's since Kokoro's English voices retired (#171).
    private val heart = PocketVoiceCatalog.voices.first { it.id == PocketVoiceCatalog.voiceId("kathleen") }
    // A second English voice (Jenny until #274 withheld her).
    private val emma = PocketVoiceCatalog.voices.first { it.id == PocketVoiceCatalog.voiceId("ramone") }
        .copy(languageCode = "en-GB")
    // Mandarin is the VITS Chaowen pack's since Kokoro's Mandarin retired (#171,
    // #173); a second Mandarin voice, for the tests that need two, is made up.
    private val vits = VitsVoiceCatalog.ENGINE
    private val chaowen = VitsVoiceCatalog.voices.first { it.id == VitsVoiceCatalog.voiceId(VoicePackCatalog.ZH_CHAOWEN_MEDIUM.id) }
    private val secondZh = chaowen.copy(id = VitsVoiceCatalog.voiceId("zh-second"), displayName = "Second")
    private val portuguese = PocketLanguages.PORTUGUESE.voices.first()

    private val heartAlias = alias("id-heart", heart, speed = 1.1f, createdAt = 1)

    // -- Language matching --------------------------------------------------------

    @Test
    fun `regions of one language are the same language`() {
        assertTrue(VoiceForLanguage.speaks("en-US", "en"))
        assertTrue(VoiceForLanguage.speaks("en-GB", "en"))
        assertTrue(VoiceForLanguage.speaks("en_GB", "EN"))
        assertTrue(VoiceForLanguage.speaks("zh-CN", "zh"))
        assertFalse(VoiceForLanguage.speaks("en-US", "zh"))
        assertFalse(VoiceForLanguage.speaks(null, "en"))
        assertEquals("pt", VoiceForLanguage.languageOf("pt-BR"))
        assertNull(VoiceForLanguage.languageOf(" "))
    }

    /** A British primary reading an English article is not "unsupported". */
    @Test
    fun `a primary of another region of the language is kept`() {
        val decision = choose("en", alias("id-emma", emma), emma, pickable = listOf(heart))

        assertEquals(VoiceChoice.Primary, decision.voice)
        assertEquals(Reason.PrimarySupports, decision.reason)
    }

    // -- Choice order ---------------------------------------------------------------

    @Test
    fun `an unsupported language moves to an installed voice that speaks it`() {
        val decision = choose("zh", heartAlias, heart, pickable = listOf(heart, chaowen, secondZh))

        assertEquals(VoiceChoice.Installed(chaowen.id, vits), decision.voice)
        assertEquals(Reason.InstalledVoice, decision.reason)
    }

    @Test
    fun `another alias that speaks it beats an installed voice`() {
        val zhAlias = alias("id-ni", secondZh, speed = 0.9f, createdAt = 2)

        val decision = choose(
            "zh", heartAlias, heart,
            aliases = listOf(heartAlias, zhAlias),
            pickable = listOf(heart, chaowen, secondZh),
        )

        assertEquals(VoiceChoice.Alias("id-ni", secondZh.id, vits, 0.9f), decision.voice)
        assertEquals(Reason.OtherAlias, decision.reason)
    }

    /** The alias list's own order (createdAt), first match wins. */
    @Test
    fun `the first matching alias in list order wins`() {
        val first = alias("id-a", chaowen, createdAt = 2)
        val second = alias("id-b", secondZh, createdAt = 3)

        val decision = choose(
            "zh", heartAlias, heart,
            aliases = listOf(heartAlias, first, second),
            pickable = listOf(heart, chaowen, secondZh),
        )

        assertEquals("id-a", (decision.voice as VoiceChoice.Alias).aliasId)
    }

    /** An alias whose voice isn't on disk (engine uninstalled) can't speak anything. */
    @Test
    fun `an alias whose voice is not pickable is skipped`() {
        val stale = alias("id-stale", secondZh, createdAt = 2)

        val decision = choose(
            "zh", heartAlias, heart,
            aliases = listOf(heartAlias, stale),
            pickable = listOf(heart, chaowen),
        )

        assertEquals(VoiceChoice.Installed(chaowen.id, vits), decision.voice)
    }

    @Test
    fun `nothing that speaks it keeps the primary`() {
        val decision = choose("zh", heartAlias, heart, pickable = listOf(heart, portuguese))

        assertEquals(VoiceChoice.Primary, decision.voice)
        assertEquals(Reason.NoVoiceForLanguage, decision.reason)
    }

    @Test
    fun `a primary voice with no catalog row keeps the primary`() {
        val decision = choose("zh", heartAlias, primaryVoice = null, pickable = listOf(chaowen))

        assertEquals(VoiceChoice.Primary, decision.voice)
        assertEquals(Reason.PrimaryVoiceUnknown, decision.reason)
    }

    /** No primary alias: the service speaks its default (English Pocket Alba; Mary until #269, Kitten Bella until #235) voice. */
    @Test
    fun `no primary alias still moves off the service default voice`() {
        val serviceDefault = PocketVoiceCatalog.voices.first { it.id == PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID }

        val decision = choose("zh", primary = null, primaryVoice = serviceDefault, pickable = listOf(chaowen))

        assertEquals(VoiceChoice.Installed(chaowen.id, vits), decision.voice)
    }

    /**
     * Max's privacy rule: the auto-pick never sends text to a cloud provider
     * on its own — neither an installed cloud voice nor another alias that
     * uses one. Only a cloud alias the user made primary is used.
     */
    @Test
    fun `neither an installed cloud voice nor a cloud alias is picked`() {
        val cloudZh = VoiceMeta(
            id = "cloud-api-v1:venice:tts-kokoro:zf_xiaobei",
            engine = CloudApiVoiceCatalog.ENGINE,
            displayName = "Xiaobei",
            languageCode = "zh-CN",
            sampleRate = 24_000,
            gender = "female",
        )
        assertEquals(
            VoiceChoice.Primary,
            choose("zh", heartAlias, heart, pickable = listOf(heart, cloudZh)).voice,
        )

        val cloudAlias = alias("id-cloud", cloudZh, createdAt = 2)
        val decision = choose(
            "zh", heartAlias, heart,
            aliases = listOf(heartAlias, cloudAlias),
            pickable = listOf(heart, cloudZh),
        )
        assertEquals(VoiceChoice.Primary, decision.voice)
        assertEquals(Reason.NoVoiceForLanguage, decision.reason)

        // ...and a later on-device alias that speaks it still wins.
        val chaowenAlias = alias("id-chaowen", chaowen, createdAt = 3)
        val onDevice = choose(
            "zh", heartAlias, heart,
            aliases = listOf(heartAlias, cloudAlias, chaowenAlias),
            pickable = listOf(heart, cloudZh, chaowen),
        )
        assertEquals("id-chaowen", (onDevice.voice as VoiceChoice.Alias).aliasId)
    }

    /**
     * #314: the one alias rule the reader and system TTS share: list order,
     * never a cloud alias, never one whose voice doesn't [works].
     */
    @Test
    fun `aliasSpeaking takes the first working on-device alias of the language`() {
        val cloudZh = VoiceMeta(
            id = "cloud-api-v1:venice:tts-kokoro:zf_xiaobei",
            engine = CloudApiVoiceCatalog.ENGINE,
            displayName = "Xiaobei",
            languageCode = "zh-CN",
            sampleRate = 24_000,
            gender = "female",
        )
        val cloudAlias = alias("id-cloud", cloudZh, createdAt = 1)
        val first = alias("id-chaowen-1", chaowen, createdAt = 2)
        val second = alias("id-chaowen-2", chaowen, createdAt = 3)
        val aliases = listOf(heartAlias, cloudAlias, first, second)
        val voices = listOf(heart, cloudZh, chaowen)

        assertEquals(first, VoiceForLanguage.aliasSpeaking("zh", aliases, voices))
        // One whose voice can't speak is skipped for the next.
        assertEquals(second, VoiceForLanguage.aliasSpeaking("zh", aliases, voices) { it != first })
        // A cloud alias is never one, even alone.
        assertNull(VoiceForLanguage.aliasSpeaking("zh", listOf(cloudAlias), voices))
        // A voice not among [voices] (not installed) is none either.
        assertNull(VoiceForLanguage.aliasSpeaking("zh", aliases, listOf(heart)))
    }

    /** A cloud alias the user made primary is still used when it speaks the language. */
    @Test
    fun `a cloud primary alias is still used`() {
        val cloudZh = VoiceMeta(
            id = "cloud-api-v1:venice:tts-kokoro:zf_xiaobei",
            engine = CloudApiVoiceCatalog.ENGINE,
            displayName = "Xiaobei",
            languageCode = "zh-CN",
            sampleRate = 24_000,
            gender = "female",
        )
        val cloudPrimary = alias("id-cloud", cloudZh)

        val decision = choose("zh", cloudPrimary, cloudZh, pickable = listOf(cloudZh, chaowen))

        assertEquals(VoiceChoice.Primary, decision.voice)
        assertEquals(Reason.PrimarySupports, decision.reason)
    }

    /**
     * An OpenAI-style cloud voice speaks whatever it is sent; its row says
     * en-US only as a placeholder. As the primary it must not be judged
     * unable to read French and swapped for an on-device voice.
     */
    @Test
    fun `a multilingual cloud primary is kept for any language`() {
        val alloy = VoiceMeta(
            id = "cloud-api-v1:openai:gpt-4o-mini-tts:alloy",
            engine = CloudApiVoiceCatalog.ENGINE,
            displayName = "alloy",
            languageCode = "en-US",
            sampleRate = 24_000,
            gender = null,
        )
        val frenchVoice = PocketLanguages.FRENCH.voices.first()
        val cloudPrimary = alias("id-alloy", alloy, createdAt = 1)
        val frenchAlias = alias("id-fr", frenchVoice, createdAt = 2)

        val decision = choose(
            "fr", cloudPrimary, alloy,
            aliases = listOf(cloudPrimary, frenchAlias),
            pickable = listOf(alloy, frenchVoice),
        )

        assertEquals(VoiceChoice.Primary, decision.voice)
        assertEquals(Reason.PrimaryVoiceUnknown, decision.reason)
        assertNull(VoiceForLanguage.spokenLanguage(alloy))
    }

    /** A Kokoro-style cloud voice key does carry its language. */
    @Test
    fun `a kokoro-style cloud primary keeps its language`() {
        val cloudHeart = VoiceMeta(
            id = "cloud-api-v1:venice:tts-kokoro:af_heart",
            engine = CloudApiVoiceCatalog.ENGINE,
            displayName = "Heart",
            languageCode = "en-US",
            sampleRate = 24_000,
            gender = "female",
        )
        assertEquals("en-US", VoiceForLanguage.spokenLanguage(cloudHeart))

        val decision = choose("zh", alias("id-cloud-heart", cloudHeart), cloudHeart, pickable = listOf(chaowen))

        assertEquals(VoiceChoice.Installed(chaowen.id, vits), decision.voice)
    }

    @Test
    fun `German finds Pocket German, the voice shared with system TTS`() {
        // #59 made the detector return de; the reader and system TTS (#60)
        // both reach Pocket German through installedVoiceFor. A primary on
        // Pocket's Kathleen hears German's default: Kathleen is English Pocket's alone (#259).
        val pocketDe = PocketLanguages.GERMAN
        val german = pocketDe.voices
        val decision = choose("de", heartAlias, heart, pickable = listOf(heart, portuguese) + german)

        assertEquals(VoiceChoice.Installed(pocketDe.defaultVoiceId, pocketDe.engine), decision.voice)
        assertEquals(german.first(), VoiceForLanguage.installedVoiceFor("de", listOf(heart, portuguese) + german))
    }

    @Test
    fun `installedVoiceFor never returns a cloud voice`() {
        val cloudPortuguese = portuguese.copy(id = "cloud-api:p:m:pf_dora", engine = CloudApiVoiceCatalog.ENGINE)

        assertNull(VoiceForLanguage.installedVoiceFor("pt", listOf(heart, cloudPortuguese)))
        assertEquals(portuguese, VoiceForLanguage.installedVoiceFor("pt", listOf(cloudPortuguese, portuguese)))
    }

    // -- Log line ----------------------------------------------------------------

    @Test
    fun `the log line names the language, the primary and the choice`() {
        val decision = choose("zh", heartAlias, heart, pickable = listOf(chaowen))

        assertEquals(
            "article lang=zh primary=${heart.id} unsupported -> ${chaowen.id} (installed voice)",
            VoiceForLanguage.describe("article", decision, heart.id),
        )
    }

    // -- Helpers ------------------------------------------------------------------

    private fun choose(
        language: String,
        primary: VoiceAlias?,
        primaryVoice: VoiceMeta?,
        aliases: List<VoiceAlias> = listOfNotNull(primary),
        pickable: List<VoiceMeta>,
    ) = VoiceForLanguage.choose(language, primary, primaryVoice, aliases, pickable)

    private fun alias(id: String, voice: VoiceMeta, speed: Float = 1.0f, createdAt: Long = 0L) =
        VoiceAlias(
            id = id,
            name = id,
            engine = voice.engine,
            voiceId = voice.id,
            speed = speed,
            effectPreset = "NONE",
            createdAt = createdAt,
        )
}
