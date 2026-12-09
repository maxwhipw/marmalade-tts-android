package app.marmalade.tts.service

import app.marmalade.tts.data.CloudApiVoiceCatalog
import app.marmalade.tts.data.KittenDirectVoiceCatalog
import app.marmalade.tts.data.KokoroDirectVoiceCatalog
import app.marmalade.tts.data.PocketLanguages
import app.marmalade.tts.data.PocketVoiceCatalog
import app.marmalade.tts.data.PrimaryAliases
import app.marmalade.tts.data.ScreenReaderGrace
import app.marmalade.tts.data.VitsVoiceCatalog
import app.marmalade.tts.data.db.VoiceAlias
import app.marmalade.tts.data.db.VoiceMeta
import app.marmalade.tts.install.VoicePackCatalog
import app.marmalade.tts.lang.LangDetector
import app.marmalade.tts.lang.LanguageRoute
import java.io.File
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * [SpeakerResolver]'s two tables (#319), row by row: who is asked (1 to 6)
 * and who stands in (a to e). The phone speaks English and the request says
 * so too, unless a test says otherwise.
 */
@RunWith(RobolectricTestRunner::class)
class SpeakerResolverTest {

    private val english = "the weather is nice today and we are going to the park with the children"
    private val german = "das Wetter ist heute sehr schön und wir gehen mit den Kindern in den großen Park"
    private val french = "le temps est très beau et nous allons au grand parc avec les enfants de la voisine"
    private val dutch = "het weer is vandaag mooi en wij gaan met de kinderen naar het park, dat is niet ver"
    private val japanese = "今日はとても天気がいいです"
    private val chinese = "今天天气很好"
    private val russian = "Сегодня очень хорошая погода"
    private val name = "Max Weber"

    private val en = alias("en", PocketVoiceCatalog.voiceId("kathleen"))
    private val de = alias("de", PocketLanguages.GERMAN.defaultVoiceId)
    private val fr = alias("fr", PocketLanguages.FRENCH.defaultVoiceId)
    private val ja = alias("ja", PocketLanguages.JAPANESE.defaultVoiceId)
    private val nl = alias("nl", PocketLanguages.DUTCH.defaultVoiceId)
    /** A cloud alias in the phone's language, English (one language per alias, Max 2026-12-03 22:00). */
    private val cloud = alias("cloud", "cloud-api-v1:openai:gpt-4o-mini-tts:alloy")
    /** The same cloud alias given German. */
    private val cloudDe = cloud.withLanguage("de")
    private val kitten = alias("kitten", KittenDirectVoiceCatalog.DEFAULT_VOICE_ID)

    // -- 1: the app's own alias ----------------------------------------------

    /** Max 2026-12-03: a name always goes to the routed alias, ahead of the request's language. */
    @Test
    fun `row 1 - unclear text in a routed app is the routed alias's, whatever the request says`() {
        val all = rig(en, de, fr)
        for (text in listOf(name, "42", "ok", "")) {
            assertEquals(text, "fr", all.said(ask(text, app = fr, language = "deu")))
        }
    }

    @Test
    fun `row 1 - text in the routed alias's own language stays`() {
        assertEquals("fr", rig(en, de, fr).said(ask(french, app = fr)))
    }

    /** Max 2026-12-03: "that's the confidence system"; any routed alias, not just an auto-detect one. */
    @Test
    fun `row 1 - long text clearly in another language goes to that language's primary`() {
        assertEquals("en", rig(en, de, fr).said(ask(english, app = fr)))
        assertEquals("de", rig(en, de, fr).said(ask(german, app = fr)))
        // No alias of it: an installed voice, with the main alias's settings.
        val choice = rig(en, fr, installed = PocketLanguages.GERMAN.voices).choose(ask(german, app = fr))
        assertEquals(Speaker.OfVoice(PocketLanguages.GERMAN.defaultVoiceId, PocketLanguages.GERMAN.voices.first().displayName, en), choice.speaker)
        assertNull("the routed alias speaks; nobody stands for it", choice.standsFor)
    }

    /** "only on text after a certain length": under [SpeakerResolver.MIN_EVIDENCE_LETTERS] it stays. */
    @Test
    fun `row 1 - short text in another language stays with the routed alias`() {
        assertEquals("fr", rig(en, de, fr).said(ask("where are you now", app = fr)))
        assertEquals("fr", rig(en, de, fr).said(ask("das ist sehr gut", app = fr)))
    }

    @Test
    fun `row 1 - with nobody for the text's language the routed alias keeps it`() {
        val choice = rig(en, fr).choose(ask(german, app = fr))
        assertEquals("fr", who(choice))
        assertEquals("de", choice.language)
    }

    /** The letters rule: ones the routed voice can't read go to an on-device primary that reads them. */
    @Test
    fun `row 1 - letters the routed voice cannot read go to a primary that reads them`() {
        assertEquals("ja", rig(en, ja).said(ask("今日は", app = en)))
        // Nobody reads Russian: the routed alias is picked, and #295 keeps it quiet.
        assertEquals("en", rig(en, ja).said(ask(russian, app = en)))
    }

    /** PROVISIONAL (not put to Max): letters that settle the language need no minimum length. */
    @Test
    fun `PROVISIONAL row 1 - Japanese letters need no minimum length`() {
        assertEquals("ja", rig(en, ja).said(ask("はい", app = en)))
    }

    /**
     * Changed by Max's ruling of 2026-12-03 22:00, one language per alias:
     * until then a multilingual cloud alias routed to an app kept text in
     * every language (provisional). Now it hands clearly other-language text
     * on like an on-device one.
     */
    @Test
    fun `row 1 - a routed cloud alias hands clearly other-language text on`() {
        assertEquals("de", rig(en, de, cloud).said(ask(german, app = cloud)))
        assertEquals("cloud", rig(en, de, cloud).said(ask(english, app = cloud)))
        assertEquals("cloud", rig(en, de, cloud).said(ask(name, app = cloud)))
    }

    /**
     * Changed by Max's ruling of 2026-12-04 (#327, replacing #325 review L5's
     * keep), on an app routed to an English cloud alias that gets clearly
     * German text no voice on the phone speaks: "the English cloud alias must
     * NOT read it". Nobody: a screen reader hears #327's line, any other app
     * gets the silent "couldn't read some text". Its offline fallback doesn't
     * read it either. An on-device routed alias keeps such text, as before.
     */
    @Test
    fun `row 1 - a routed cloud alias never reads clearly other-language text nobody speaks`() {
        val nobody = rig(en, cloud).choose(ask(german, app = cloud))
        assertEquals(Speaker.Nobody, nobody.speaker)
        assertEquals("de", nobody.language)
        assertEquals("nobody", rig(en, cloud, offline = true).said(ask(german, app = cloud)))
        assertEquals("nobody", rig(en, cloud).said(ask(japanese, app = cloud)))
        // Its own language, and unclear text, it still reads.
        assertEquals("cloud", rig(en, cloud).said(ask(english, app = cloud)))
        assertEquals("cloud", rig(en, cloud).said(ask(name, app = cloud)))
        // An on-device routed alias: unchanged.
        assertEquals("fr", rig(en, fr).said(ask(german, app = fr)))
    }

    /**
     * #354 F1: when nobody may read Latin-letter text clearly in a language,
     * the choice names that language for #295's notice, which can't tell it
     * from the letters. Unclear text, and text whose letters say it
     * themselves ([app.marmalade.tts.lang.UnreadLanguage]), name none.
     */
    @Test
    fun `nobody - names the language Latin-letter text is clearly in, for its notice`() {
        assertEquals("de", rig(en, cloud).choose(ask(german, app = cloud)).unreadLanguage)
        assertEquals("en", rig(cloudDe).choose(ask(english, app = cloudDe)).unreadLanguage)
        assertNull(rig(en, cloud).choose(ask(japanese, app = cloud)).unreadLanguage)
        // Row 6, only cloud aliases: clear Italian names Italian; Russian and a short name don't.
        val onlyCloud = rig(cloudDe, pointers = mapOf("de" to cloudDe))
        assertEquals("it", onlyCloud.choose(ask("il tempo è molto bello e andiamo tutti al parco con i bambini dei vicini")).unreadLanguage)
        assertNull(onlyCloud.choose(ask(russian)).unreadLanguage)
        val unclear = onlyCloud.choose(ask("ok", language = null))
        assertEquals(Speaker.Nobody, unclear.speaker)
        assertNull(unclear.unreadLanguage)
        // Anyone speaking: none.
        assertNull(rig(en, de).choose(ask(german)).unreadLanguage)
    }

    /**
     * Max's ruling, 2026-12-03 21:43 ("Yeah, that would, I agree with the head
     * on that"): text of an app routed to an on-device alias never goes to a
     * cloud alias, not even to a cloud primary of exactly its language (a
     * migrated 1.3.x one became that without a tap).
     */
    @Test
    fun `row 1 privacy - an on-device routed app's text never goes to a cloud primary`() {
        // The first on-device alias of the language.
        val both = rig(en, de, fr, cloudDe, pointers = mapOf("de" to cloudDe))
        assertEquals("de", both.said(ask(german, app = fr)))
        assertEquals("cloud", both.said(ask(german))) // an unrouted app's does
        // None: an installed voice of it.
        val installed = rig(en, fr, cloudDe, pointers = mapOf("de" to cloudDe), installed = PocketLanguages.GERMAN.voices).choose(ask(german, app = fr))
        assertEquals(PocketLanguages.GERMAN.defaultVoiceId, (installed.speaker as Speaker.OfVoice).voiceId)
        // Neither: it stays.
        assertEquals("fr", rig(en, fr, cloudDe, pointers = mapOf("de" to cloudDe)).said(ask(german, app = fr)))
        // Nor when the routed alias has no voice.
        val all = mapOf("de" to cloudDe)
        assertEquals("fr", rig(fr, cloudDe, pointers = all).said(ask(german, app = fr)))
        assertEquals("de", rig(de, fr, cloudDe, pointers = all, silent = setOf(fr)).said(ask(german, app = fr)))
        // Letters the routed voice can't read, clear or not.
        for (text in listOf(japanese, "今日は", russian)) assertEquals(text, "fr", rig(fr, cloudDe, pointers = all).said(ask(text, app = fr)))
        for (text in listOf(french, russian, name, japanese)) {
            assertEquals(text, "en", rig(en, cloudDe, pointers = mapOf("de" to cloudDe)).said(ask(text, app = en)))
        }
    }

    /** An app routed to a one-language cloud alias already sends its text to a provider: unchanged. */
    @Test
    fun `row 1 - a cloud routed app's text may go to a cloud primary`() {
        val siwis = alias("siwis", "cloud-api-v1:venice:tts-kokoro:ff_siwis")
        assertEquals("cloud", rig(en, siwis, cloudDe, pointers = mapOf("de" to cloudDe)).said(ask(german, app = siwis)))
    }

    /** #302 C: an app's alias with no voice. */
    @Test
    fun `row 1 - a routed alias that cannot speak is stood in for and named`() {
        val choice = rig(en, de, fr, silent = setOf(fr)).choose(ask(english, app = fr))
        assertEquals("en", who(choice))
        assertEquals(fr, choice.standsFor)
    }

    /** Review H1 (#325): cloud aliases only, none a primary: the text is nobody's (row 6), never the provider's. */
    @Test
    fun `row 6 - cloud aliases that are nobody's primary leave the text to nobody`() {
        assertEquals(Speaker.Nobody, rig(cloud).choose(ask(english)).speaker)
    }

    // -- 3: the primary of the text's language --------------------------------

    @Test
    fun `row 3 - each language is read by its own primary`() {
        val all = rig(en, de, fr)
        assertEquals("en", all.said(ask(english)))
        assertEquals("de", all.said(ask(german)))
        assertEquals("fr", all.said(ask(french)))
        // The second English alias is no primary; the pointer says which is.
        val ramone = alias("ramone", PocketVoiceCatalog.voiceId("ramone"))
        assertEquals("en", rig(en, ramone).said(ask(english)))
        assertEquals("ramone", rig(en, ramone, pointers = mapOf("en" to ramone)).said(ask(english)))
    }

    /** Max 2026-12-03: "yes the phones language". Android stamps it on a request that asks for nothing. */
    @Test
    fun `row 3 - unclear text of an unrouted app is the phone language's`() {
        for (text in listOf(name, "42", "ok", "das ist gut")) {
            assertEquals(text, "en", rig(en, de, fr).said(ask(text, language = null)))
            assertEquals(text, "de", rig(en, de, fr, home = "de").said(ask(text, language = null)))
            // A language no voice of the user's speaks: its stand-in, the phone language's primary here (#370).
            assertEquals(text, "de", rig(en, de, fr, home = "de").said(ask(text, language = "por")))
        }
    }

    /**
     * Max's ruling, 2026-12-03 21:40 ("if the app asked for a specific
     * language, then that's probably what we air towards"): the request's own
     * language comes before the phone's, when the user has a voice for it.
     */
    @Test
    fun `row 3 - unclear text takes the language the app asks for`() {
        assertEquals("fr", rig(en, de, fr).said(ask("chat", language = "fra")))
        assertEquals("de", rig(en, de, fr).said(ask(name, language = "de")))
        // Clear, long text goes by itself, whatever the request says.
        assertEquals("en", rig(en, de, fr).said(ask(english, language = "fra")))
    }

    /** Dutch isn't in the detection table: its words say so. */
    @Test
    fun `row 3 - Dutch is told by its everyday words`() {
        assertEquals("nl", rig(en, de, nl).said(ask(dutch)))
        assertEquals("nl", rig(en, de, nl, home = "nl").said(ask(dutch, language = "nld")))
        assertEquals("nl", rig(en, de, nl).said(ask(dutch, app = de)))
        // One word: not taken for German or English, and not moved either.
        val one = "Providers van persoonlijke netwerken bieden een goede manier om politieke censuur"
        assertEquals("nl", rig(en, de, nl, home = "nl").said(ask(one, language = "nld")))
        assertEquals("en", rig(en, de, nl).said(ask(one, app = en)))
        // English on a Dutch phone still switches.
        assertEquals("en", rig(en, nl, home = "nl").said(ask(english, language = "nld")))
        // With no Dutch voice it stays where it was.
        assertEquals("en", rig(en, de).said(ask(dutch, app = en)))
    }

    // -- 4: an installed voice of it -------------------------------------------

    @Test
    fun `row 4 - with no alias in the language an installed voice of it speaks`() {
        val choice = rig(en, installed = PocketLanguages.FRENCH.voices).choose(ask(french))
        val voice = choice.speaker as Speaker.OfVoice
        assertEquals(PocketLanguages.FRENCH.defaultVoiceId, voice.voiceId)
        assertEquals("with the main alias's speed and effect", en, voice.like)
    }

    /** Grace case of the first table: a kept Siwis reads a language with nothing else, under the kept alias. */
    @Test
    fun `row 4 - a grace user's Siwis reads French, as her alias`() {
        val siwis = alias("siwis", ScreenReaderGrace.SIWIS)
        val rig = rig(en, siwis, installed = KokoroDirectVoiceCatalog.voices.filter { it.id == ScreenReaderGrace.SIWIS })
        assertEquals("siwis", rig.said(ask(french)))
        assertEquals("a language with no alias and no voice of its own", "siwis", rig.said(ask(german)))
    }

    // -- 5 and 6: nobody of the language ---------------------------------------

    /** Grace: Kitten reads text in a language with no alias and no voice, phonemized in that language (#306 L10). */
    @Test
    fun `row 5 - a kept Kitten primary reads what nobody speaks, in its language`() {
        val choice = rig(kitten).choose(ask(german))
        assertEquals("kitten", who(choice))
        assertEquals("de", choice.language)
    }

    @Test
    fun `row 5 - the phone language's primary reads a language nobody has`() {
        assertEquals("en", rig(de, en, fr).said(ask("il tempo è molto bello e andiamo tutti al parco con i bambini dei vicini")))
    }

    @Test
    fun `row 5 - ABC text never goes to a Japanese primary when there is an English one`() {
        assertEquals("en", rig(ja, en, home = "ja").said(ask("ok cool", language = "jpn")))
        assertEquals("en", rig(ja, en, home = "ja").said(ask(name, language = "jpn")))
        // Alone, the Japanese primary reads it.
        assertEquals("ja", rig(ja, home = "ja").said(ask("ok cool", language = "jpn")))
        assertEquals("ja", rig(ja, en).said(ask(japanese)))
    }

    /**
     * No primary of the phone's language: the first primary in the alias
     * list reads it (#370, Max 2026-12-08, replacing the voice the text
     * sounded closest to). Text clearly in a language with a voice still
     * goes to that voice (row 3).
     */
    @Test
    fun `row 5 - with no primary of the phone's language the first in the list reads it`() {
        val rig = rig(de, fr, home = "it")
        assertEquals("fr", rig.said(ask("nous sommes très contents avec vous", language = null)))
        assertEquals("de", rig.said(ask(name, language = null)))
        assertEquals("fr", rig(fr, de, home = "it").said(ask(name, language = null)))
    }

    /** The head's privacy rule: German made primary on a cloud voice doesn't send it Russian or unclear text. */
    @Test
    fun `row 5 privacy - a cloud primary of another language never gets unclear or foreign text`() {
        val rig = rig(en, cloudDe, pointers = mapOf("de" to cloudDe))
        for (text in listOf(russian, name, "42", french, japanese)) assertEquals(text, "en", rig.said(ask(text)))
        assertEquals("cloud", rig.said(ask(german)))
        // Not by its request's label either, in letters German isn't written in.
        assertEquals("en", rig.said(ask(russian, language = "deu")))
    }

    /**
     * Changed by Max's ruling of 2026-12-03 21:53 (#325), "cloud voices aren't
     * used as fallbacks": until then a multilingual cloud primary of the
     * phone's language took what nobody else speaks (#320, as it was).
     */
    @Test
    fun `row 5 - a cloud primary of the phone's language never takes a language nobody speaks`() {
        val rig = rig(de, cloud, pointers = mapOf("en" to cloud))
        assertEquals("the German primary reads the letters", "de", rig.said(ask(french)))
        assertEquals("nobody reads them: row 6, quiet", "de", rig.said(ask(russian)))
        assertEquals("de", rig.said(ask("Σήμερα ο καιρός είναι πολύ ωραίος")))
        assertEquals("de", rig.said(ask(german)))
        // Its own language, and unclear text (the phone's language), are still its.
        assertEquals("cloud", rig.said(ask(english)))
        assertEquals("cloud", rig.said(ask(name)))
        assertEquals("cloud", rig.said(ask("42")))
    }

    /** #325: the first on-device alias of the cloud primary's language takes its place in rows 5 and 6. */
    @Test
    fun `rows 5 and 6 - an on-device alias of the cloud primary's language takes its place`() {
        val rig = rig(de, en, cloud, pointers = mapOf("en" to cloud))
        assertEquals("en", rig.said(ask("il tempo è molto bello e andiamo tutti al parco con i bambini dei vicini")))
        assertEquals("en", rig.said(ask(russian)))
        assertEquals("cloud", rig.said(ask(english)))
    }

    /**
     * #325's case (Max 2026-12-03 21:53): Japanese turned off on the cloud
     * primary of English, and no Japanese voice. The Japanese text never
     * reaches the provider: an on-device voice that can't read it is picked,
     * and #295 keeps it quiet with its notice.
     */
    @Test
    fun `row 6 - a language turned off on a cloud alias never reaches it`() {
        assertEquals("en", rig(en, cloud, pointers = mapOf("en" to cloud)).said(ask(japanese)))
        assertEquals("en", rig(en, cloud, pointers = mapOf("en" to cloud)).said(ask(japanese, language = "jpn")))
    }

    @Test
    fun `row 6 - letters nobody reads stay on the phone language's primary`() {
        assertEquals("en", rig(de, en).said(ask(russian)))
    }

    /** #325: only cloud voices, and text in no language they are primary for: nobody, never the cloud voice. */
    @Test
    fun `row 6 - with no on-device voice at all, text that isn't a cloud voice's is nobody's`() {
        val rig = rig(cloud, pointers = mapOf("en" to cloud))
        for (text in listOf(russian, japanese, "Σήμερα ο καιρός είναι πολύ ωραίος")) {
            assertEquals(text, Speaker.Nobody, rig.choose(ask(text)).speaker)
        }
        assertEquals(Speaker.Nobody, rig.choose(ask("il tempo è molto bello e andiamo tutti al parco con i bambini dei vicini")).speaker)
        assertEquals("cloud", rig.said(ask(english)))
        assertEquals("cloud", rig.said(ask(name)))
        // A cloud voice listed for system TTS isn't spoken by itself either.
        val listed = VoiceMeta(cloud.voiceId, CloudApiVoiceCatalog.ENGINE, "Alloy", "en-US", 24_000, null)
        assertEquals(PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID, rig(installed = listOf(listed)).said(ask(english)))
    }

    @Test
    fun `with no alias at all an installed voice speaks`() {
        val choice = rig(installed = PocketVoiceCatalog.voices).choose(ask(english))
        assertEquals(PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID, (choice.speaker as Speaker.OfVoice).voiceId)
    }

    // -- a to e: who stands in --------------------------------------------------

    private val ramone = alias("ramone", PocketVoiceCatalog.voiceId("ramone"))

    @Test
    fun `row a - the picked fallback speaks when it speaks the language`() {
        val sky = cloud.copy(fallbackAliasId = ramone.id)
        assertEquals("ramone", rig(en, ramone, sky).standIn(sky, ask(english), "en"))
        // Stored as a name until v1.1.0.
        val old = cloud.copy(fallbackAliasId = ramone.name)
        assertEquals("ramone", rig(en, ramone, old).standIn(old, ask(english), "en"))
    }

    /** Wrong language, deleted, no voice, or itself a cloud alias: it counts as not picked. */
    @Test
    fun `row a - a picked fallback that cannot take this text counts as not picked`() {
        val sky = cloud.copy(fallbackAliasId = ramone.id)
        assertEquals("another language", "de", rig(en, ramone, de, sky).standIn(sky, ask(german), "de"))
        assertEquals("no voice", "en", rig(en, ramone, sky, silent = setOf(ramone)).standIn(sky, ask(english), "en"))
        val deleted = cloud.copy(fallbackAliasId = "gone")
        assertEquals("deleted", "en", rig(en, deleted).standIn(deleted, ask(english), "en"))
        val toCloud = cloud.copy(fallbackAliasId = "cloud2")
        val cloud2 = cloud.copy(id = "cloud2", name = "cloud2")
        assertEquals("a cloud voice never rescues", "en", rig(en, toCloud, cloud2).standIn(toCloud, ask(english), "en"))
    }

    @Test
    fun `row b - none picked - the language's primary, else the first alias in the list`() {
        assertEquals("ramone", rig(en, ramone, cloud, pointers = mapOf("en" to ramone)).standIn(cloud, ask(english), "en"))
        // The cloud voice is the language's primary itself: the first on-device alias of the language.
        assertEquals("en", rig(en, ramone, cloud, pointers = mapOf("en" to cloud)).standIn(cloud, ask(english), "en"))
    }

    @Test
    fun `row c - no alias of the language - an installed voice of it, with the asked alias's settings`() {
        val speaker = rig(en, cloud, installed = PocketLanguages.GERMAN.voices).resolver.standIn(cloud, ask(german), "de")
        assertEquals(PocketLanguages.GERMAN.defaultVoiceId, (speaker as Speaker.OfVoice).voiceId)
        assertEquals(cloud, speaker.like)
    }

    @Test
    fun `row d - an on-device alias with no voice and nobody in its language gets another on-device primary`() {
        val choice = rig(en, fr, silent = setOf(fr)).choose(ask(name, app = fr))
        assertEquals("en", who(choice))
        assertEquals(fr, choice.standsFor)
        // Never a cloud one (Max 2026-12-02): nobody stands in, and the alias is named for its notice.
        val alone = rig(fr, cloud, silent = setOf(fr), pointers = mapOf("en" to cloud)).choose(ask(name, app = fr))
        assertEquals("fr", who(alone))
        assertEquals(fr, alone.empty)
    }

    /** Grace case of the second table: Bella, kept only because nothing else speaks (#302G), reads any language. */
    @Test
    fun `row d - a grace user's kept voice is the last stand-in and reads the text's language`() {
        val bella = KittenDirectVoiceCatalog.voices.filter { it.id == KittenDirectVoiceCatalog.DEFAULT_VOICE_ID }
        val choice = rig(fr, silent = setOf(fr), installed = bella).choose(ask(german))
        val voice = choice.speaker as Speaker.OfVoice
        assertEquals(KittenDirectVoiceCatalog.DEFAULT_VOICE_ID, voice.voiceId)
        assertTrue(voice.anyLanguage)
        assertEquals("de", choice.language)
    }

    /**
     * As it was on main, where a cloud alias's fallback armed itself (review
     * H1): its picked one, else who speaks the phone's language (its primary
     * if on-device, an alias, an installed voice), else the first working
     * on-device alias, else an installed voice.
     */
    @Test
    fun `row e - a cloud alias in a language no voice speaks is stood in for on-device`() {
        val automatic = rig(de, en, cloud, pointers = mapOf("en" to cloud))
        val swedish = ask("vädret är fint i dag", language = "swe")
        assertEquals("the phone's language, though its primary is the cloud alias", "en", automatic.standIn(cloud, swedish, "en"))
        assertEquals("en", automatic.standIn(cloud, ask(french), "fr"))
        // No English alias that works: an installed English voice, before the German alias.
        for (rig in listOf(
            rig(de, cloud, pointers = mapOf("en" to cloud), installed = PocketVoiceCatalog.voices),
            rig(de, en, cloud, pointers = mapOf("en" to cloud), silent = setOf(en), installed = PocketVoiceCatalog.voices.filter { it.id != en.voiceId }),
        )) assertTrue((rig.resolver.standIn(cloud, ask(french), "fr") as Speaker.OfVoice).voiceId.startsWith(PocketVoiceCatalog.ENGINE))
        assertEquals("nobody speaks English", "de", rig(de, cloud, pointers = mapOf("en" to cloud)).standIn(cloud, ask(french), "fr"))
        // The English alias can't read it: one that can, before her.
        assertEquals("ja", rig(de, en, ja, cloud, pointers = mapOf("en" to cloud)).standIn(cloud, ask(chinese), "zh"))
        assertEquals("the phone language's", "en", rig(de, en, cloud).standIn(cloud, ask(french), "fr"))
        assertEquals("en", rig(de, en, cloud, silent = setOf(de), pointers = mapOf("en" to cloud)).standIn(cloud, ask(french), "fr"))
        val picked = cloud.copy(fallbackAliasId = ramone.id)
        assertEquals("ramone", rig(en, ramone, picked).standIn(picked, ask(french), "fr"))
        assertEquals("ramone", rig(en, ramone, picked).standIn(picked, swedish, "en"))
        // One that reads the letters; with none the first is asked, and #295 keeps it quiet.
        assertEquals("ja", rig(en, ja, cloud).standIn(cloud, ask(chinese), "zh"))
        assertEquals("en", rig(en, ja, cloud).standIn(cloud, ask(russian), "ru"))
        // No on-device alias at all: an installed voice.
        val voice = rig(cloud, installed = PocketVoiceCatalog.voices).resolver.standIn(cloud, ask(french), "fr")
        assertEquals(PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID, (voice as Speaker.OfVoice).voiceId)
        assertNull("nothing on the phone speaks", rig(cloud).resolver.standIn(cloud, ask(french), "fr"))
    }

    // -- a grace user's Kokoro alias (review M3) -------------------------------

    /** An English Kokoro alias speaks as Siwis, French by birth: it stays English's primary, and a routed app's alias. */
    @Test
    fun `grace - English's primary on a Kokoro voice reads English, whatever else there is`() {
        val siwis = alias("siwis", ScreenReaderGrace.SIWIS)
        val rig = rig(kitten, siwis, pointers = mapOf("en" to siwis), installed = KokoroDirectVoiceCatalog.voices.filter { it.id == ScreenReaderGrace.SIWIS })
        for (text in listOf(english, name, french)) assertEquals(text, "siwis", rig.said(ask(text)))
        val kittens = rig(kitten, siwis, pointers = mapOf("en" to kitten))
        assertEquals("siwis", kittens.said(ask(english, app = siwis)))
        assertEquals("kitten", kittens.said(ask(english)))
    }

    // -- a cloud primary turned off (review M2) ---------------------------------

    /** Row 6: English turned off on a cloud alias that is still German's primary. */
    @Test
    fun `row 6 - text nobody is primary for goes to an installed voice before a cloud primary of another language`() {
        val german = rig(cloudDe, pointers = mapOf("de" to cloudDe), installed = PocketLanguages.FRENCH.voices)
        assertEquals(PocketLanguages.FRENCH.defaultVoiceId, german.said(ask(english)))
        assertEquals("cloud", german.said(ask(this.german)))
        // Changed by Max's ruling of 2026-12-03 21:53 (#325): with nothing else on the phone, nobody, never the cloud voice.
        assertEquals(Speaker.Nobody, rig(cloudDe, pointers = mapOf("de" to cloudDe)).choose(ask(english)).speaker)
    }

    // -- No network --------------------------------------------------------------

    /** #317: no notification (Max 2026-12-02), so [SpeakerChoice.standsFor] stays null. */
    @Test
    fun `with no network a cloud alias's stand-in is chosen at once and nobody is named`() {
        val choice = rig(en, cloud, pointers = mapOf("en" to cloud), offline = true).choose(ask(english))
        assertEquals("en", who(choice))
        assertNull(choice.standsFor)
        // Nobody to stand in: the cloud voice is tried, and fails.
        assertEquals("cloud", rig(cloud, pointers = mapOf("en" to cloud), offline = true).said(ask(english)))
    }

    /** #302: the primary the user chose has no voice and the next alias speaks for it. */
    @Test
    fun `a primary with no voice is named when the next alias speaks`() {
        val choice = rig(en, ramone, pointers = mapOf("en" to ramone), silent = setOf(ramone)).choose(ask(english))
        assertEquals("en", who(choice))
        assertEquals(ramone, choice.standsFor)
    }

    /** The language of a long text is judged on its start ([SpeakerResolver.JUDGED_CHARS]); its letters on all of it. */
    @Test
    fun `a long text that goes on in another language goes to the first one`() {
        val start = "$german. ".repeat(SpeakerResolver.JUDGED_CHARS / german.length + 1)
        val rest = "$english. ".repeat(40)
        assertTrue(rest.length > 2 * start.length)
        val rig = rig(en, de)
        assertEquals("de", rig.said(ask(start + rest)))
        assertEquals("de", rig.said(ask(start + rest, app = en)))
        assertEquals("en", rig.said(ask(rest + start, app = de)))
        // Mostly Japanese: only its voice reads it, whatever the start is.
        assertEquals("ja", rig(en, de, ja).said(ask(start + japanese.repeat(200))))
        // One word without a space in it.
        assertEquals("en", rig.said(ask("a".repeat(3000))))
    }

    // -- #327: the line a screen reader hears when nothing reads its text -------------

    private val hindi = "यह फ़ाइल तैयार है और हम सब आज शाम को पार्क में जा रहे हैं"

    /** The line as [SpeakerResolver.noVoiceLine] gets it: ours in English, French and Japanese only. */
    private val lines = mapOf("en" to "line in English", "fr" to "ligne en français", "ja" to "日本語の行")

    private fun Rig.line(ask: SpeechAsk, textLanguage: String = resolver.choose(ask).language) =
        resolver.noVoiceLine(ask, textLanguage) { lines[it] }

    /** Max 2026-12-04: "The voice for the phone's language (its primary there, offline or cloud) speaks a short line instead." */
    @Test
    fun `327 - Hindi text with no Hindi voice - the phone language's primary says the line in its language`() {
        val rig = rig(en, de)
        val line = rig.line(ask(hindi))!!
        assertEquals("en", who(line.choice))
        assertEquals("en", line.choice.language)
        assertEquals("line in English", line.ask.text)
        // Russian and Japanese letters nobody reads: the same.
        assertEquals("en", who(rig.line(ask(russian))!!.choice))
        assertEquals("en", who(rig.line(ask(japanese))!!.choice))
    }

    /** A cloud primary of the phone's language gets only the line; offline, its fallback says it. */
    @Test
    fun `327 - a cloud primary of the phone's language says only the line, offline its fallback`() {
        val withFallback = cloud.copy(fallbackAliasId = en.id)
        val pointers = mapOf("en" to withFallback)
        val line = rig(withFallback, en, pointers = pointers).line(ask(hindi))!!
        assertEquals("cloud", who(line.choice))
        assertEquals("line in English", line.ask.text)
        val offline = rig(withFallback, en, pointers = pointers, offline = true).line(ask(hindi))!!
        assertEquals("en", who(offline.choice))
        assertEquals("line in English", offline.ask.text)
    }

    /**
     * Max (2026-12-04, decided on #327): the phone's language has no voice:
     * the first primary, on-device before cloud, says it in its own language,
     * where we have the line in it; quiet only when no voice can.
     */
    @Test
    fun `327 - no primary for the phone's language - the first primary, on-device first, in its own language`() {
        // A German phone (no German line), English and French primaries: English is first in the list.
        assertEquals("line in English", rig(en, fr, home = "de").line(ask(hindi))!!.ask.text)
        assertEquals("ligne en français", rig(fr, en, home = "de").line(ask(hindi))!!.ask.text)
        // On-device before cloud.
        val cloudEn = cloud.withLanguage("en")
        val cloudFirst = rig(cloudEn, fr, pointers = mapOf("en" to cloudEn), home = "de").line(ask(hindi))!!
        assertEquals(listOf("fr", "ligne en français"), listOf(who(cloudFirst.choice), cloudFirst.ask.text))
        // Only a cloud one: it says it.
        assertEquals("cloud", who(rig(cloudEn, pointers = mapOf("en" to cloudEn), home = "de").line(ask(hindi))!!.choice))
        // The phone language's primary first, though it has no line: the next primary that has one.
        assertEquals("line in English", rig(de, en, home = "de").line(ask(hindi))!!.ask.text)
    }

    @Test
    fun `327 - quiet when no voice can say it`() {
        // Only German and Dutch voices: we have the line in neither.
        assertNull(rig(de, nl, home = "de").line(ask(hindi)))
        // A cloud voice offline with nobody to stand in.
        assertNull(rig(cloud, pointers = mapOf("en" to cloud), offline = true).line(ask(hindi)))
        // An on-device primary with no voice.
        assertNull(rig(en, silent = setOf(en)).line(ask(hindi)))
    }

    /**
     * A cloud primary's stand-in says the line only in that primary's
     * language: a French cloud primary offline, with no French voice on the
     * phone, leaves it to the next primary, English, in English. Online, its
     * stand-in for a failure is the same: none here.
     */
    @Test
    fun `327 - a cloud primary's stand-in says the line only in its language, else the next primary`() {
        val cloudFr = cloud.withLanguage("fr")
        val pointers = mapOf("fr" to cloudFr)
        val offline = rig(cloudFr, en, pointers = pointers, home = "fr", offline = true).line(ask(hindi))!!
        assertEquals(listOf("en", "line in English"), listOf(who(offline.choice), offline.ask.text))
        val online = rig(cloudFr, en, pointers = pointers, home = "fr").line(ask(hindi))!!
        assertEquals(listOf("cloud", "ligne en français"), listOf(who(online.choice), online.ask.text))
        // Failing online with no French voice here, the next on-device voice says it in its own (#335 review F4; until then, nobody).
        val instead = online.ifCloudFails()!!
        assertEquals(listOf("en", "line in English"), listOf(who(instead.choice), instead.ask.text))
        // With a French on-device voice, that one stands in.
        val withFr = rig(cloudFr, fr, en, pointers = pointers, home = "fr").line(ask(hindi))!!
        assertEquals(fr, (withFr.ifCloudFails()!!.choice.speaker as Speaker.OfAlias).alias)
    }

    /** The text's language has a voice set up that couldn't speak now (offline, no voice): no line, which wouldn't tell it right. */
    @Test
    fun `327 - no line when the text's language has a voice set up`() {
        val cloudHi = cloud.withLanguage("hi")
        assertNull(rig(en, cloudHi, pointers = mapOf("hi" to cloudHi), offline = true).line(ask(hindi), "hi"))
        val hindiAlias = alias("hi", PocketLanguages.HINDI.defaultVoiceId)
        assertNull(rig(en, hindiAlias, pointers = mapOf("hi" to hindiAlias), silent = setOf(hindiAlias)).line(ask(hindi), "hi"))
    }

    /** Max 2026-12-04: an app routed to a cloud alias, clearly German text nobody speaks: a screen reader hears the line. */
    @Test
    fun `327 - a routed cloud alias's text nobody speaks gets the line from the phone language's primary`() {
        val rig = rig(en, cloud)
        val ask = ask(german, app = cloud)
        assertEquals(Speaker.Nobody, rig.choose(ask).speaker)
        assertEquals("en", who(rig.line(ask)!!.choice))
    }

    // -- #335 A: a script rules a language out (Max 2026-12-05) ---------------------

    private val shortRussian = "Привет"
    private val korean = "안녕하세요"
    private val ukrainian = "Привіт, як справи"
    private val cloudJa = cloud.withLanguage("ja")
    /**
     * Every Cyrillic-script language the app can name: one a request can
     * carry ([TtsLocales]: Bulgarian) or a voice pack speaks (Ukrainian).
     * A new one fails the F3 test until it has a case there.
     */
    private val cyrillicLanguagesTheAppCanName: Set<String> = run {
        val cyrillic = mapOf("ru" to "rus", "uk" to "ukr", "bg" to "bul", "sr" to "srp", "mk" to "mkd", "be" to "bel", "kk" to "kaz")
        val packs = VoicePackCatalog.all.flatMap { p -> p.voices.map { it.languageCode.substringBefore('-') } }.toSet()
        cyrillic.filter { (two, three) -> TtsLocales.toIso2Language(three) != null || two in packs }.keys
    }

    private val uk = alias("uk", VitsVoiceCatalog.voiceId(VoicePackCatalog.UK_UKRAINIAN_TTS_MEDIUM.voices.first().voiceKey))

    /**
     * Max 2026-12-05: "Text entirely in a script English is never written in
     * (e.g. Japanese, Korean, Russian, with no Latin letters at all) is
     * confidently NOT English, even when short, so it isn't read unless the
     * user has a voice for that language." A routed cloud alias, online or
     * not: nobody (the line for a screen reader, the notice for others).
     */
    @Test
    fun `335 A - a routed cloud alias never reads short text in letters its language is never written in`() {
        for (text in listOf(shortRussian, korean, russian)) {
            val choice = rig(en, cloud).choose(ask(text, app = cloud))
            assertEquals(text, Speaker.Nobody, choice.speaker)
            assertEquals(text, "en", choice.language)
            assertEquals(text, "nobody", rig(en, cloud, offline = true).said(ask(text, app = cloud)))
        }
        // A Japanese cloud alias: Russian and Korean letters are no Japanese either.
        for (text in listOf(shortRussian, korean)) assertEquals(text, "nobody", rig(en, cloudJa).said(ask(text, app = cloudJa)))
    }

    /** "it isn't read unless the user has a voice for that language": a Ukrainian voice gets Cyrillic, from either kind of routed alias. */
    @Test
    fun `335 A - letters of a language the user has a voice for go to its primary`() {
        val pointers = mapOf("en" to en, "uk" to uk)
        assertEquals("uk", rig(en, uk, cloud, pointers = pointers).said(ask(ukrainian, app = cloud)))
        assertEquals("uk", rig(en, uk, cloud, pointers = pointers).said(ask(shortRussian, app = cloud)))
        assertEquals("uk", rig(en, uk, pointers = pointers).said(ask(ukrainian, app = en)))
    }

    /**
     * "Latin-letter text too short to identify stays with the phone's
     * language (and routed apps as now)": Latin letters rule nothing out, and
     * mixed text with some is handled as before. A Japanese or Chinese alias
     * given only Latin letters keeps them: Japanese text mixes them in
     * ("iPhone"), and its voice reads them.
     */
    @Test
    fun `335 A - Latin letters rule nothing out`() {
        assertEquals("cloud", rig(en, cloud).said(ask("Привет John", app = cloud)))
        assertEquals("cloud", rig(en, cloudJa).said(ask("iPhone", app = cloudJa)))
        assertEquals("cloud", rig(en, cloudJa).said(ask(name, app = cloudJa)))
        assertEquals("ja", rig(en, ja).said(ask("iPhone", app = ja)))
        assertEquals("cloud", rig(en, cloud).said(ask(name, app = cloud)))
    }

    /**
     * Review F3: the veto and row 3 read one table of what each language is
     * written in ([app.marmalade.tts.preprocessing.ReadableText.lettersOfLanguage]).
     * A cloud alias of each Cyrillic language the app can name, routed to an
     * app, reads that language's text, short or long.
     */
    @Test
    fun `335 A F3 - a routed cloud alias of a Cyrillic language reads its own text`() {
        val texts = mapOf("uk" to listOf("Привіт", "Сьогодні дуже гарна погода, і ми йдемо до парку"), "bg" to listOf("Здравей", "Днес времето е много хубаво и отиваме в парка"))
        assertEquals(cyrillicLanguagesTheAppCanName, texts.keys)
        for ((language, says) in texts) {
            val routed = cloud.withLanguage(language)
            for (text in says) assertEquals("$language: $text", "cloud", rig(en, routed).said(ask(text, app = routed)))
            // Latin-letter text too short to tell stays with it as well.
            assertEquals(language, "cloud", rig(en, routed).said(ask(name, app = routed)))
        }
    }

    /**
     * An on-device routed alias keeps such text when no voice of the user's
     * has its letters, as before: its voice reads none of them (the same
     * table as #295's, [app.marmalade.tts.preprocessing.ReadableText.scriptsOfLanguage]),
     * so it is quiet with the notice, and a screen reader hears the line.
     */
    @Test
    fun `335 A - an on-device routed alias keeps letters nobody reads, and the line follows`() {
        val rig = rig(en, ja)
        val ask = ask(korean, app = en)
        assertEquals("en", rig.said(ask))
        assertEquals("en", who(rig.line(ask)!!.choice))
    }

    /** Guards, true before #335: a primary already gets only text mostly in its language's letters, so the veto holds there too. */
    @Test
    fun `335 A - a primary never gets text in letters its language is never written in`() {
        assertEquals("en", rig(en, cloudJa, pointers = mapOf("en" to en, "ja" to cloudJa)).said(ask(korean, language = "jpn")))
        assertEquals("en", rig(cloud, en, pointers = mapOf("en" to cloud)).said(ask(shortRussian)))
        assertEquals("nobody", rig(cloud, pointers = mapOf("en" to cloud)).said(ask(shortRussian)))
    }

    // -- #335 B2: "…whose online voice isn't available" (Max 2026-12-05) -----------

    private val lines2 = mapOf("en" to "online line in English", "fr" to "ligne en ligne en français")

    private fun Rig.unavailable(cloud: VoiceAlias, ask: SpeechAsk, language: String) =
        resolver.unavailableLine(cloud, ask, language) { lines2[it] }

    /**
     * Max 2026-12-05: "when the language's alias is a cloud voice that can't
     * be reached AND it has no offline fallback". Offline, the choice says
     * so at once; online, a failed call asks the same.
     */
    @Test
    fun `335 B2 - a cloud primary that can't be reached, with no voice of its language - the line`() {
        val pointers = mapOf("en" to en, "ja" to cloudJa)
        val japaneseAsk = ask(japanese, language = "jpn")
        val offline = rig(en, cloudJa, pointers = pointers, offline = true)
        val choice = offline.choose(japaneseAsk)
        assertEquals(cloudJa, choice.unreachable)
        assertEquals("ja", choice.language)
        val line = offline.unavailable(cloudJa, japaneseAsk, "ja")!!
        assertEquals(listOf("en", "en", "online line in English"), listOf(who(line.choice), line.choice.language, line.ask.text))
        val online = rig(en, cloudJa, pointers = pointers)
        assertEquals("cloud", who(online.choose(japaneseAsk)))
        assertNull(online.choose(japaneseAsk).unreachable)
        assertEquals("en", who(online.unavailable(cloudJa, japaneseAsk, "ja")!!.choice))
        // A routed cloud alias offline, in its own language, and only voices that can't read the letters: the same.
        assertEquals(cloudJa, rig(fr, cloudJa, offline = true).choose(ask(japanese, app = cloudJa)).unreachable)
    }

    /** "with an offline fallback, the fallback just reads it as usual": its picked one or Automatic's, of its language. */
    @Test
    fun `335 B2 - a voice of its language stands in - no line`() {
        val japaneseAsk = ask(japanese, language = "jpn")
        val automatic = rig(en, ja, cloudJa, pointers = mapOf("en" to en, "ja" to cloudJa), offline = true)
        assertEquals("ja", automatic.said(japaneseAsk))
        assertNull(automatic.choose(japaneseAsk).unreachable)
        assertNull(automatic.unavailable(cloudJa, japaneseAsk, "ja"))
        val picked = cloudJa.copy(fallbackAliasId = ja.id)
        val withPicked = rig(en, ja, picked, pointers = mapOf("en" to en, "ja" to picked), offline = true)
        assertNull(withPicked.choose(japaneseAsk).unreachable)
        assertNull(withPicked.unavailable(picked, japaneseAsk, "ja"))
    }

    /**
     * Review F2, Max 2026-12-05: "with an offline fallback, the fallback just
     * reads it as usual". A fallback the user picked counts whatever its
     * language (old data can hold one of another language): it reads the
     * text, with no line. When it can read none of the letters, nothing is
     * overridden, and the line tells the screen reader why.
     */
    @Test
    fun `335 B2 F2 - a picked fallback of another language reads the text as usual`() {
        val cloudFr = cloud.withLanguage("fr").copy(fallbackAliasId = en.id)
        val frenchAsk = ask(french, language = "fra")
        val offline = rig(en, cloudFr, pointers = mapOf("en" to en, "fr" to cloudFr), offline = true)
        assertEquals("en", offline.said(frenchAsk))
        assertNull(offline.choose(frenchAsk).unreachable)
        assertNull(offline.unavailable(cloudFr, frenchAsk, "fr"))
        assertNull(rig(en, cloudFr, pointers = mapOf("en" to en, "fr" to cloudFr)).unavailable(cloudFr, frenchAsk, "fr"))
        // It can read none of Japanese: the line.
        val pickedEn = cloudJa.copy(fallbackAliasId = en.id)
        val japaneseAsk = ask(japanese, language = "jpn")
        val other = rig(en, pickedEn, pointers = mapOf("en" to en, "ja" to pickedEn), offline = true)
        assertEquals(pickedEn, other.choose(japaneseAsk).unreachable)
        assertEquals("en", who(other.unavailable(pickedEn, japaneseAsk, "ja")!!.choice))
    }

    /**
     * Review F4: the line's sayer is a cloud voice whose call fails too (a
     * bad key for both). With no voice of its language here, the first
     * on-device voice that has the line says it, in its own language, never
     * silence ("fall back as usual").
     */
    @Test
    fun `335 B2 F4 - a cloud sayer that fails too leaves the line to an on-device voice`() {
        val japaneseCloud = alias("ja-cloud", "cloud-api-v1:openai:gpt-4o-mini-tts:nova").withLanguage("ja")
        val rig = rig(cloud, japaneseCloud, fr, pointers = mapOf("en" to cloud, "ja" to japaneseCloud, "fr" to fr))
        val line = rig.unavailable(japaneseCloud, ask(japanese, language = "jpn"), "ja")!!
        assertEquals(listOf("cloud", "online line in English"), listOf(who(line.choice), line.ask.text))
        val instead = line.ifCloudFails()!!
        assertEquals(listOf("fr", "fr", "ligne en ligne en français"), listOf(who(instead.choice), instead.choice.language, instead.ask.text))
    }

    /** The cloud voice that can't be reached never says it: the next primary does, else nobody. */
    @Test
    fun `335 B2 - the unreachable cloud voice never says the line itself`() {
        val line = rig(cloud, fr, pointers = mapOf("en" to cloud, "fr" to fr)).unavailable(cloud, ask(russian), "en")!!
        assertEquals(listOf("fr", "ligne en ligne en français"), listOf(who(line.choice), line.ask.text))
        assertNull(rig(cloud, pointers = mapOf("en" to cloud)).unavailable(cloud, ask(russian), "en"))
    }

    /**
     * Review F1, decided by Max 2026-12-05: the language's cloud voice can't
     * be reached and it has no offline fallback, but a voice on the phone
     * reads the text's letters: that voice reads it, accent and all ("if
     * they have the German offline voice it should just read"). The line
     * plays only when no voice here reads the letters.
     */
    @Test
    fun `335 B2 F1 - a voice on the phone that reads the letters reads the text, no line`() {
        val cloudEs = alias("es-cloud", "cloud-api-v1:openai:gpt-4o-mini-tts:nova").withLanguage("es")
        val spanish = ask("hola a todos, hoy hace muy buen tiempo y vamos al parque con los niños", language = "spa")
        val offline = rig(en, cloudEs, pointers = mapOf("en" to en, "es" to cloudEs), offline = true)
        assertEquals("en", offline.said(spanish))
        assertNull(offline.choose(spanish).unreachable)
        assertNull(offline.unavailable(cloudEs, spanish, "es"))
        assertNull(rig(en, cloudEs, pointers = mapOf("en" to en, "es" to cloudEs)).unavailable(cloudEs, spanish, "es"))
        // A routed English cloud alias offline, with only a French voice here: French reads the English.
        assertNull(rig(fr, cloud, offline = true).choose(ask(english, app = cloud)).unreachable)
        // Letters no voice here reads: the line.
        assertEquals(cloudJa, rig(en, cloudJa, pointers = mapOf("en" to en, "ja" to cloudJa), offline = true).choose(ask(japanese, language = "jpn")).unreachable)
    }

    // -- #334: a clear paragraph in a language with no voice ----------------------

    private val italian = "oggi il tempo è molto bello e andiamo al parco con i bambini della nostra vicina"
    private val spanish = "hoy hace muy buen tiempo y vamos al parque grande con los niños de la vecina"
    private val portuguese = "hoje o tempo está muito bonito e nós vamos ao parque com as crianças da vizinha"
    private val bonjour = "She smiled and said Bonjour to the baker, then walked home through the rain with her bread"

    /**
     * Max 2026-12-05: a clear paragraph in Spanish, French, German, Italian,
     * Portuguese or Dutch with no voice for it is read by the voice there is,
     * accent and all, and the download hint names its language.
     */
    @Test
    fun `334 - a clear paragraph in one of the six languages with no voice for it - read by English, the hint names it`() {
        val rig = rig(en)
        for ((text, language) in listOf(italian to "it", spanish to "es", french to "fr", german to "de", portuguese to "pt", dutch to "nl")) {
            for (app in listOf(null, en)) {
                val ask = ask(text, app = app)
                val choice = rig.choose(ask)
                assertEquals("$language, routed=${app != null}", "en", who(choice))
                assertEquals("$language, routed=${app != null}", language, rig.hint(ask))
            }
        }
    }

    /** Short foreign bits inside a sentence ("Bonjour") are just read, as before: no hint. */
    @Test
    fun `334 - no hint for a foreign word in English text, English text, or a name`() {
        val rig = rig(en)
        for (text in listOf(bonjour, english, name, "ciao", "")) assertNull(text, rig.hint(ask(text)))
    }

    @Test
    fun `334 - no hint when an alias or an installed voice speaks the language`() {
        assertNull(rig(en, fr).hint(ask(french)))
        assertNull(rig(en, de).hint(ask(german, app = en)))
        assertNull(rig(en, installed = PocketLanguages.GERMAN.voices).hint(ask(german)))
        // A cloud alias of the language counts too.
        assertNull(rig(en, cloudDe).hint(ask(german)))
        // An alias of it whose voice is gone: its own notices say what to do.
        assertNull(rig(en, fr, silent = setOf(fr)).hint(ask(french)))
    }

    /** Text the reading voice can't read isn't read at all (#295's notice says so), so it gets no hint. */
    @Test
    fun `334 - no hint when nobody reads the text, or the voice can't read its letters`() {
        // A routed cloud alias never reads clearly other-language text nobody speaks (#327).
        assertNull(rig(en, cloud).hint(ask(german, app = cloud)))
        assertNull(rig(en).hint(ask(russian)))
        assertNull(rig(en).hint(ask(japanese)))
        assertNull(rig(en).hint(ask(hindi)))
        assertNull(rig(de, home = "de").hint(ask(japanese, language = "deu")))
    }

    /**
     * #339 (Max 2026-12-05): English and every other language the app
     * recognises join the hint, "a lot of our users are non-native English
     * speakers". A German-only phone reading a clear English article.
     */
    @Test
    fun `339 - clear English on a German-only phone - read by German, the hint names English`() {
        val rig = rig(de, home = "de")
        for (app in listOf(null, de)) {
            val ask = ask(english, app = app, language = "deu")
            assertEquals("routed=${app != null}", "de", who(rig.choose(ask)))
            assertEquals("routed=${app != null}", "en", rig.hint(ask))
        }
        // An English voice installed, or an English alias: no hint.
        assertNull(rig(de, home = "de", installed = PocketVoiceCatalog.voices).hint(ask(english, language = "deu")))
        assertNull(rig(de, en, home = "de").hint(ask(english, language = "deu")))
    }

    /** A Japanese voice reads Latin letters, so it reads the English, accent and all, and the hint comes. */
    @Test
    fun `339 - clear English on a Japanese-only phone - read by Japanese, the hint names English`() {
        val rig = rig(ja, home = "ja")
        val ask = ask(english, language = "jpn")
        assertEquals("ja", who(rig.choose(ask)))
        assertEquals("en", rig.hint(ask))
        // And French on it: any language the app recognises, not only English.
        assertEquals("fr", rig.hint(ask(french, language = "jpn")))
    }

    /**
     * A language the detector names but this build has no engine for
     * (Chinese, read by a Japanese voice): the resolver names it, and the
     * notice's catalog check ([SpeechNotices.offerFor]) posts nothing.
     */
    @Test
    fun `339 - a recognised language with no engine in the catalog is named here, and the catalog says no`() {
        assertEquals("zh", rig(ja, home = "ja").hint(ask(chinese, language = "jpn")))
        for (flavor in listOf("fdroid", "play")) assertNull(flavor, SpeechNotices.offerFor("zh", flavor))
    }

    /** An Italian phone with only an English voice: Italian text is in the phone's language, and still clearly Italian. */
    @Test
    fun `334 - the phone's own language counts when it has no voice`() {
        val rig = rig(en, home = "it")
        val ask = ask(italian, language = "ita")
        assertEquals("en", who(rig.choose(ask)))
        assertEquals("it", rig.hint(ask))
        assertNull(rig.hint(ask(english, language = "ita")))
        // The app's own alias (routed, or picked by name, #343) reads in its own language, not the phone's.
        val routed = ask(italian, app = en, language = "ita")
        assertEquals("en", who(rig.choose(routed)))
        assertEquals("it", rig.hint(routed))
    }

    // -- #370: one stand-in for a language with no voice ---------------------------

    /**
     * #366's phone (Max's rule, approved 2026-12-08): English's alias has no
     * voice; French, German and Japanese ones do. The phone's languages are
     * English and Japanese, and Japanese isn't written in ABC, so the alias
     * list decides: its first primary, French here. Short and long English
     * both go to her, for the English alias (its notice), in English.
     */
    @Test
    fun `370 - one voice reads all of a language with no voice, short or long`() {
        val rig = rig(en, fr, de, ja, silent = setOf(en), phone = listOf("en", "ja"))
        for (text in listOf(english, "ok, thanks", name, "42")) {
            val choice = rig.choose(ask(text))
            assertEquals(text, "fr", who(choice))
            assertEquals(text, en, choice.standsFor)
            assertEquals(text, "en", choice.language)
        }
        // The alias list's order decides, not the voice the text sounds closest to.
        assertEquals("de", rig(en, de, fr, ja, silent = setOf(en), phone = listOf("en", "ja")).said(ask(english)))
    }

    /** "prefer the voice for the phone's system locale (German if the phone is set to German)". */
    @Test
    fun `370 - the phone language's voice stands in first`() {
        val rig = rig(en, fr, de, ja, silent = setOf(en), home = "de", phone = listOf("de", "en"))
        for (text in listOf(english, "ok, thanks", name)) assertEquals(text, "de", rig.said(ask(text)))
        assertEquals("de", rig.standInFor("en", ""))
    }

    /** The phone's other languages, all of them in its order; a voice of a language written in the text's letters first. */
    @Test
    fun `370 - the phone's other languages next, the same alphabet first`() {
        val rig = rig(en, fr, de, ja, silent = setOf(en), home = "ja", phone = listOf("ja", "es", "de", "fr"))
        assertEquals("de", rig.said(ask(english)))
        assertEquals("de", rig.said(ask("ok, thanks")))
        assertEquals("an app's question, in English's own letters", "de", rig.standInFor("en", ""))
        // Only a voice that merely reads the letters: it does.
        assertEquals("ja", rig(en, ja, silent = setOf(en), phone = listOf("en")).said(ask(english)))
    }

    /** "cloud voices never stand in"; nobody when no on-device voice reads the letters. */
    @Test
    fun `370 - never a cloud voice, and nobody when no voice reads the letters`() {
        val rig = rig(en, cloudDe, fr, silent = setOf(en), pointers = mapOf("de" to cloudDe), home = "de", phone = listOf("de", "en"))
        assertEquals("fr", rig.said(ask(english)))
        assertEquals("fr", rig.standInFor("en", ""))
        val cloudOnly = rig(en, cloudDe, silent = setOf(en), pointers = mapOf("de" to cloudDe), phone = listOf("en", "de"))
        assertNull(cloudOnly.standInFor("en", english))
        assertEquals(en, cloudOnly.choose(ask(english)).empty)
        assertNull(rig(en, fr, silent = setOf(en)).standInFor("ru", russian))
    }

    /**
     * With no English alias at all, the stand-in reads English with its own
     * voice, and the text stays English: the choice's language (its notices,
     * its lines) and the download hint, "Tap to download English", which a
     * short line doesn't get. Until the head's review of #370, text that
     * matched the expected language counted as unclear and took the
     * stand-in's (text=fr on the 6a).
     */
    @Test
    fun `370 - the stand-in reads the text in the text's own language`() {
        val rig = rig(fr, de, ja, phone = listOf("en", "ja"))
        for (text in listOf(english, "ok, thanks", name)) {
            val choice = rig.choose(ask(text))
            assertEquals(text, "fr", who(choice))
            assertEquals(text, "en", choice.language)
        }
        assertEquals("en", rig.hint(ask(english)))
        assertNull(rig.hint(ask("ok, thanks")))
        // A request that asks for nothing: the phone's language, English, still.
        assertEquals("en", rig.choose(ask(english, language = null)).language)
    }

    /**
     * The review of #370 (Fable, findings 1 and 2; the head's call): when
     * the language an app asks for has no voice of its own, text that isn't
     * clearly in another language (short, or with no letters) goes to that
     * language's stand-in too, never the phone language's primary: one
     * voice, the one apps are told. A French phone whose French primary is a
     * cloud voice, and a Japanese phone with Japanese and German voices.
     */
    @Test
    fun `370 - short text and numbers of a language with no voice go to its stand-in, not the phone's primary`() {
        val cloudFr = cloud.withLanguage("fr")
        val french = rig(cloudFr, de, pointers = mapOf("fr" to cloudFr), home = "fr", phone = listOf("fr"))
        val japanese = rig(ja, de, home = "ja", phone = listOf("ja", "de"))
        for ((phone, rig) in listOf("fr" to french, "ja" to japanese)) {
            assertEquals(phone, "de", rig.standInFor("en", ""))
            for (text in listOf("ok, thanks", "Hello", "42", "12:30", english)) {
                val choice = rig.choose(ask(text))
                assertEquals("$phone: $text", "de", who(choice))
                assertEquals("$phone: $text", "en", choice.language)
            }
        }
        // Where the asked language has a voice, unclear text is still its, and the phone's own is still the phone's.
        assertEquals("cloud", french.said(ask("ok, thanks", language = "fra")))
        assertEquals("ja", japanese.said(ask("42", language = "jpn")))
    }

    /** What apps are told is the voice that reads: a stand-in is only one apps see (review 5a). */
    @Test
    fun `370 - the stand-in is a voice apps are told of`() {
        val rig = rig(fr, de, phone = listOf("en"), unlisted = setOf(fr))
        assertEquals("de", rig.standInFor("en", ""))
        assertEquals("de", rig.said(ask(english)))
    }

    /** "Text clearly in another language that has its own voice still goes to that voice." */
    @Test
    fun `370 - text in a language with a voice still goes to it`() {
        val rig = rig(en, fr, de, ja, silent = setOf(en), phone = listOf("en", "ja"))
        assertEquals("de", rig.said(ask(german)))
        assertEquals("ja", rig.said(ask(japanese)))
    }

    // -- Helpers -------------------------------------------------------------------

    private class Rig(val resolver: SpeakerResolver) {
        fun choose(ask: SpeechAsk) = resolver.choose(ask)
        fun said(ask: SpeechAsk) = who(resolver.choose(ask))
        fun hint(ask: SpeechAsk) = resolver.downloadHint(ask, resolver.choose(ask))
        fun standIn(alias: VoiceAlias, ask: SpeechAsk, language: String) =
            (resolver.standIn(alias, ask, language) as? Speaker.OfAlias)?.alias?.id
        fun standInFor(language: String?, text: String) = resolver.standInFor(language, text)?.second?.id
    }

    private fun rig(
        vararg aliases: VoiceAlias,
        pointers: Map<String, VoiceAlias> = emptyMap(),
        silent: Set<VoiceAlias> = emptySet(),
        installed: List<VoiceMeta> = emptyList(),
        home: String = "en",
        offline: Boolean = false,
        phone: List<String> = listOf(home),
        unlisted: Set<VoiceAlias> = emptySet(),
    ): Rig {
        val works = { voiceId: String -> silent.none { it.voiceId == voiceId } }
        // As PrimaryAliasRepository.languageOf: every alias speaks one language.
        val languageOf = { alias: VoiceAlias ->
            if (PrimaryAliases.isCloud(alias)) alias.cloudLanguage ?: CloudApiVoiceCatalog.languageOf(alias.voiceId) ?: home
            else PrimaryAliases.onDeviceLanguageOf(alias.voiceId)
        }
        val primaries = kotlinx.coroutines.runBlocking {
            PrimaryAliases.of(
                app.marmalade.tts.data.PrimaryPointers(pointers.mapValues { it.value.id }.takeIf { it.isNotEmpty() }),
                aliases.toList(), emptySet(), home, languageOf, { works(it.voiceId) }, { setOf(home) }, phone,
            )
        }
        val route = LanguageRoute(detector) { Locale.forLanguageTag(home) }
        return Rig(
            SpeakerResolver(
                primaries, languageOf, works, live = { it }, installed = { installed }, route = route, offline = { offline },
                listed = { id -> unlisted.none { it.voiceId == id } },
            ),
        )
    }

    private fun ask(text: String, app: VoiceAlias? = null, language: String? = "eng") =
        SpeechAsk(text = text, appAlias = app, language = language)

    private fun alias(id: String, voiceId: String) = VoiceAlias(
        id = id, name = "name-$id", engine = voiceId.substringBefore(':'), voiceId = voiceId,
        speed = 1f, effectPreset = "NONE", createdAt = 0L,
    )

    private companion object {
        val detector = LangDetector(File("src/main/assets/langdetect.tab").readLines(), systemCjk = null)

        fun who(choice: SpeakerChoice): String = when (val s = choice.speaker) {
            is Speaker.OfAlias -> s.alias.id
            is Speaker.OfVoice -> s.voiceId
            Speaker.Nobody -> "nobody"
        }
    }
}
