package app.marmalade.tts.preprocessing

import app.marmalade.tts.data.CloudApiVoiceCatalog
import app.marmalade.tts.data.KittenDirectVoiceCatalog
import app.marmalade.tts.data.PocketLanguages
import app.marmalade.tts.data.PocketVoiceCatalog
import app.marmalade.tts.data.ScreenReaderGrace
import app.marmalade.tts.data.SmallPocket
import app.marmalade.tts.data.VitsVoiceCatalog
import app.marmalade.tts.engine.EngineRegistry
import app.marmalade.tts.install.VoicePackCatalog
import java.lang.Character.UnicodeScript
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Skipping what a voice can't read (#295, Max 2026-12-02), per voice class. */
class ReadableTextTest {

    private val preprocessor = Preprocessor(PreprocessingRules.ALL.associateBy { it.name })

    private fun prepare(text: String, engine: String, voiceId: String = "$engine:x"): PreparedText =
        preprocessor.prepare(text, EngineProfiles.forUtterance(engine, voiceId, EngineProfiles.defaultsFor(engine), null), engine, voiceId)

    private fun english(text: String) = prepare(text, PocketVoiceCatalog.ENGINE).text
    private fun german(text: String) = prepare(text, PocketLanguages.GERMAN.engine).text
    private fun japanese(text: String) = prepare(text, PocketLanguages.JAPANESE.engine).text
    private fun hindi(text: String) = prepare(text, PocketLanguages.HINDI.engine).text

    // -- the sets ------------------------------------------------------------

    @Test
    fun `every engine's scripts, or none for a voice nothing is skipped for`() {
        val latin = setOf(UnicodeScript.LATIN)
        fun of(engine: String, voiceId: String = "$engine:x") = ReadableText.scriptsOf(engine, voiceId)
        assertEquals(latin, of(PocketVoiceCatalog.ENGINE))
        assertEquals(latin, of(SmallPocket.ENGINE))
        for (l in PocketLanguages.all - PocketLanguages.JAPANESE - PocketLanguages.HINDI) assertEquals(l.code, latin, of(l.engine))
        assertEquals(setOf(UnicodeScript.DEVANAGARI, UnicodeScript.LATIN), of(PocketLanguages.HINDI.engine))
        assertEquals(setOf(UnicodeScript.HIRAGANA, UnicodeScript.KATAKANA, UnicodeScript.HAN, UnicodeScript.LATIN), of(PocketLanguages.JAPANESE.engine))
        fun pack(p: app.marmalade.tts.install.VoicePack) = of(VitsVoiceCatalog.ENGINE, VitsVoiceCatalog.voiceId(p.voices.first().voiceKey))
        assertEquals(setOf(UnicodeScript.HAN, UnicodeScript.LATIN), pack(VoicePackCatalog.ZH_CHAOWEN_MEDIUM))
        assertEquals(setOf(UnicodeScript.CYRILLIC), pack(VoicePackCatalog.UK_UKRAINIAN_TTS_MEDIUM))
        assertNull(of(CloudApiVoiceCatalog.ENGINE))
        assertTrue(ScreenReaderGrace.ENGINES.isNotEmpty())
        for (grace in ScreenReaderGrace.ENGINES) assertNull(grace, of(grace))
        // Exactly those are exempt.
        assertEquals(ScreenReaderGrace.ENGINES + CloudApiVoiceCatalog.ENGINE, EngineRegistry.ENGINE_NAMES.filter { of(it) == null }.sortedBy { it == CloudApiVoiceCatalog.ENGINE })
    }

    /**
     * #335's script veto rules a language out by the same table (Max
     * 2026-12-05): text it hands on from a language is text that language's
     * on-device voices would have skipped all of.
     */
    @Test
    fun `the script veto's table is every on-device voice's`() {
        for (l in PocketLanguages.all) assertEquals(l.code, ReadableText.scriptsOf(l.engine, "${l.engine}:x"), ReadableText.scriptsOfLanguage(l.code))
        assertEquals(ReadableText.scriptsOf(PocketVoiceCatalog.ENGINE, "x"), ReadableText.scriptsOfLanguage("en"))
        for (p in listOf(VoicePackCatalog.ZH_CHAOWEN_MEDIUM, VoicePackCatalog.UK_UKRAINIAN_TTS_MEDIUM)) {
            assertEquals(
                p.id,
                ReadableText.scriptsOf(VitsVoiceCatalog.ENGINE, VitsVoiceCatalog.voiceId(p.voices.first().voiceKey)),
                ReadableText.scriptsOfLanguage(p.voices.first().languageCode.substringBefore('-')),
            )
        }
        // What a language is written in (row 3, the veto) is part of what its voices read.
        for (l in listOf("en", "de", "es", "fr", "it", "pt", "nl", "ja", "zh", "hi", "uk", "bg")) {
            assertTrue(l, ReadableText.scriptsOfLanguage(l).containsAll(ReadableText.lettersOfLanguage(l)))
        }
        assertEquals(setOf(UnicodeScript.CYRILLIC, UnicodeScript.LATIN), ReadableText.letterScripts("Привет John 42 ✓"))
        assertEquals(emptySet<UnicodeScript>(), ReadableText.letterScripts("42 ✓ …"))
    }

    /** Review F3: one table says what each language is written in; Bulgarian and Ukrainian in Cyrillic. */
    @Test
    fun `what each language is written in`() {
        val cyrillic = setOf(UnicodeScript.CYRILLIC)
        assertEquals(cyrillic, ReadableText.lettersOfLanguage("bg"))
        assertEquals(cyrillic, ReadableText.lettersOfLanguage("uk"))
        assertEquals(setOf(UnicodeScript.HIRAGANA, UnicodeScript.KATAKANA, UnicodeScript.HAN), ReadableText.lettersOfLanguage("ja"))
        assertEquals(setOf(UnicodeScript.HAN), ReadableText.lettersOfLanguage("zh"))
        assertEquals(setOf(UnicodeScript.DEVANAGARI), ReadableText.lettersOfLanguage("hi"))
        for (l in listOf("en", "de", "es", "fr", "it", "pt", "nl")) assertEquals(l, setOf(UnicodeScript.LATIN), ReadableText.lettersOfLanguage(l))
    }

    // -- Latin voices --------------------------------------------------------

    @Test
    fun `mixed text loses only the other script, and neighbours don't fuse`() {
        assertEquals("Play for me.", english("Play 東京 for me."))
        assertEquals("Hello world.", english("Helloनमस्तेworld"))
        assertEquals("Hello. Next one.", english("Hello नमस्ते। Next one."))
        assertEquals("Das ist und das.", german("Das ist Москва und das."))
    }

    @Test
    fun `marks, joiners and length marks go with their letters`() {
        assertEquals("a b.", english("a हिन्दी‍क़ b"))
        assertEquals("a b.", english("a コーヒー b"))
        assertEquals("a b.", english("a مُحَمَّـد b"))
        // A Latin letter's own combining accent stays.
        assertEquals("café au lait.", english("café au lait"))
    }

    @Test
    fun `the gap is tidied`() {
        // The rules turn brackets into pauses before the skip, so the bracket cases go without them.
        fun tidied(text: String) = ReadableText.of(text, text, setOf(UnicodeScript.LATIN)).text
        assertEquals("Moscow; is big.", english("Moscow (Москва) is big."))
        // German quotes, both ways round, and quotes that only stand beside the gap.
        assertEquals("Er sagte und ging.", tidied("Er sagte „東京“ und ging."))
        assertEquals("Er sagte und ging.", tidied("Er sagte ‚東京‘ und ging."))
        assertEquals("Er sagte und ging.", tidied("Er sagte »東京« und ging."))
        assertEquals("«Oui» «non»", tidied("«Oui» 東京 «non»"))
        assertEquals("A (b) c.", tidied("A (b (Москва)) [привет [мир]] c."))
        assertEquals("Play, now.", english("Play, 東京, now"))
        assertEquals("Moscow is big.", tidied("Moscow (Москва) is big."))
        assertEquals("Moscow (the capital) is big.", tidied("Moscow (Москва, the capital) is big."))
        assertEquals("Moscow (the capital) is big.", tidied("Moscow (the capital, Москва) is big."))
        assertEquals("He said and left.", english("He said \"привет мир\" and left."))
        assertEquals("hello there.", english("привет, мир: hello there"))
        assertEquals("Hello there.", english("привет. Как дела? Хорошо. Hello there"))
        assertEquals("\"Yes\" \"no\".", english("\"Yes\" привет \"no\""))
        assertEquals("Er - ging.", german("Er - привет - ging"))
        assertEquals("-5 Grad.", german("Москва -5 Grad"))
        assertEquals("I live in.", english("I live in 東京."))
        assertEquals("Note.", english("Note: привет"))
        assertEquals("One. Two.", english("One. Привет. Мир! Two."))
        assertEquals("First.\n\nLast.", german("First.\n\nПривет мир.\n\nLast."))
    }

    @Test
    fun `text with nothing to skip comes back as before`() {
        val rules = EngineProfiles.defaultsFor(PocketVoiceCatalog.ENGINE)
        for (text in listOf("Hello, world!", "(a) \"b\" , c ;", "Ça va? Ñandú, Straße, ﬁne.", "𝐍𝐞𝐰 ª 5º µm", "50% & more…", "Say “hi” — now", "🎉 party 1️⃣")) {
            assertEquals(text, EmojiProsody.stripEmojis(preprocessor.apply(text, rules)), english(text))
        }
    }

    @Test
    fun `nothing readable leaves nothing, and says which letters went`() {
        val p = prepare("नमस्ते, दुनिया!", PocketVoiceCatalog.ENGINE)
        assertEquals("", p.text)
        assertEquals(setOf(UnicodeScript.DEVANAGARI), p.skipped.keys)
        assertTrue(p.unread!!.contains("नमस्ते"))
        assertEquals("", english("東京。"))
        assertEquals("", english("コーヒー"))
        assertEquals("", english("привет 👋"))
    }

    @Test
    fun `a word a rule wrote for a symbol isn't the text's own`() {
        // The ampersand rule writes "and" between two words the voice can't read.
        assertEquals("", english("राम & श्याम"))
        assertEquals("Tom and.", english("Tom & श्याम"))
    }

    @Test
    fun `partly read text is never unread`() {
        assertNull(prepare("Play 東京", PocketVoiceCatalog.ENGINE).unread)
        assertNull(prepare("東京 5", PocketVoiceCatalog.ENGINE).unread)
    }

    @Test
    fun `blank, emoji and punctuation alone are nothing to say, not unread text`() {
        for (text in listOf("…", "—", "...", "?!", "(\"\")", "🤣", "•", " ")) {
            assertEquals(text, PreparedText(""), prepare(text, PocketVoiceCatalog.ENGINE))
            assertEquals(text, PreparedText(""), prepare(text, PocketLanguages.JAPANESE.engine))
        }
        assertEquals(PreparedText(""), prepare("।", PocketLanguages.HINDI.engine))
    }

    @Test
    fun `numbers and the symbols an engine has words for stay alone`() {
        assertEquals("42.", german("42"))
        assertEquals("½.", german("½"))
        assertEquals("%.", german("%"))
        assertEquals("+.", german("+"))
    }

    @Test
    fun `digits of every script are read as numbers`() {
        assertEquals(english("42 apples"), english("४२ apples"))
        assertEquals(english("42 apples"), english("٤٢ apples"))
        assertEquals("42 Äpfel.", german("۴۲ Äpfel"))
        // Alone among unreadable letters, the number is still said.
        assertEquals("42.", german("४२ सेब"))
    }

    // -- what must never change the meaning (#295 review) --------------------

    private fun latin(text: String) = ReadableText.of(text, text, setOf(UnicodeScript.LATIN)).text

    /** Deleting the letter says something else: "20 μg" → "20 g" is a million times the dose (F1). Mu U+03BC, micro U+00B5, omega U+03A9, ohm U+2126. */
    @Test
    fun `a Greek letter used as a symbol stays in text the voice reads`() {
        val texts = listOf(
            "Take 20 μg now.", "20 µg", "5–10 μm", "10 kΩ", "10 kΩ", "10 Ω", "10 Ω.", "2πr", "πr²",
            "θ = 30°", "α-blocker", "β-carotene", "ΔT = 5", "H₂β", "x² + α₂β³", "ΔE₁₂", "Ναι means yes.", "The Δ, then Σ.", "ᵦ is 1",
        )
        for (text in texts) assertEquals(PreparedText(text), ReadableText.of(text, text, setOf(UnicodeScript.LATIN)))
        val ja = ReadableText.scriptsOf(PocketLanguages.JAPANESE.engine, "x")!!
        for (text in listOf("10μm", "β版", "δ株", "5Ωです", "プラスα", "Σは和")) assertEquals(PreparedText(text), ReadableText.of(text, text, ja))
        // Through the whole rule sets.
        assertTrue(english("Take 20 μg now"), "μg" in english("Take 20 μg now"))
        assertTrue(german("Der Wert ist 10 kΩ"), "kΩ" in german("Der Wert ist 10 kΩ"))
        assertTrue(japanese("20μgです"), "μg" in japanese("20μgです"))
        // Other skipped text around it doesn't take it along.
        assertEquals("Take 20 μg now", latin("Take 20 μg сейчас now"))
    }

    @Test
    fun `Greek words go, with the short ones beside them, and Greek alone is unread`() {
        assertEquals("means house", latin("Το σπίτι means house"))
        assertEquals("It means house and yard", latin("It means house and yard (το σπίτι και η αυλή)"))
        // A symbol in the same text is still one.
        assertEquals("20 μg daily", latin("20 μg φάρμακο daily"))
        assertEquals("10 kΩ", latin("10 kΩ αντίσταση"))
        assertEquals("10 Ω", latin("10 Ω αντίσταση"))
        assertEquals("means house. Take 20 μg", latin("Το σπίτι means house. Take 20 μg"))
        for (text in listOf("Ναι", "α", "Ω", "Ω", "μ", "α & β")) {
            val p = prepare(text, PocketVoiceCatalog.ENGINE)
            assertEquals(text, "", p.text)
            assertTrue(text, p.unread != null)
        }
    }

    @Test
    fun `a gap never changes a number`() {
        // A sign or a point of its own stays.
        assertEquals("Temp -5 °C", latin("Temp Москва -5 °C"))
        assertEquals("Temp −5 °C", latin("Temp Москва −5 °C"))
        assertEquals("Costs .5 kg", latin("Costs 東京 .5 kg"))
        assertEquals("One. .5 kg", latin("One. 東京 .5 kg"))
        assertEquals("+5 and ~5", latin("東京 +5 and ~5"))
        // A hyphen that joined a skipped word is no minus.
        assertEquals("10 landed", latin("Союз-10 landed"))
        assertEquals("The 154 landed", latin("The Ту-154 landed"))
        // After text written without spaces it is one, except in a range ("9時-17時").
        assertEquals("-5", latin("気温は-5度です"))
        assertEquals("-5°C today", latin("東京-5°C today"))
        assertEquals("Temp -5 today", latin("Temp อุณหภูมิ-5 today"))
        assertEquals("Open 9, 17", latin("Open 9時-17時"))
        // Two numbers stay two ("10 500" is one in French).
        assertEquals("10, 500 m", latin("10 東京 500 m"))
        assertEquals("2024, 3, 5", latin("2024年3月5日"))
        assertEquals("5 < 6 and 7 > 3", latin("5 < 6 東京 and 7 > 3"))
        assertEquals("5 < > 3", latin("5 < 東京 > 3"))
        // A price keeps a currency sign that Unicode gives a script.
        assertEquals("costs ৳500", latin("দাম costs ৳500"))
    }

    @Test
    fun `Arabic's number signs go with its digits`() {
        assertEquals(english("3.5 kg"), english("٣٫٥ kg"))
        assertEquals(german("3,5 kg"), german("٣٫٥ kg"))
        assertEquals(english("1000 kg"), english("١٬٠٠٠ kg"))
        assertEquals(german("50% mehr"), german("٥٠٪ mehr"))
    }

    /** Only punctuation with no spoken value is silenced; every other symbol reaches the engine as before (F2). */
    @Test
    fun `symbols alone go to the engine as before`() {
        for (engine in listOf(PocketVoiceCatalog.ENGINE, PocketLanguages.GERMAN.engine, PocketLanguages.JAPANESE.engine, PocketLanguages.HINDI.engine)) {
            val rules = EngineProfiles.forUtterance(engine, "$engine:x", EngineProfiles.defaultsFor(engine), null)
            for (text in "# * / < > ~ ^ -> ¥ ¢ © ™ § → × ÷ − √ ∞ ≠ № ℃ ★ @ & % + = \$".split(' ')) {
                assertEquals("$engine $text", EmojiProsody.stripEmojis(preprocessor.apply(text, rules)), prepare(text, engine).text)
            }
        }
    }

    /** The notice's language comes from the text itself, not from what the rules wrote into it (F5). */
    @Test
    fun `unread text is the original, and markup is none of its words`() {
        fun language(text: String) = prepare(text, PocketVoiceCatalog.ENGINE).unread?.let(app.marmalade.tts.lang.UnreadLanguage::of)
        assertEquals("hi", language("राम & श्याम यहाँ हैं"))
        assertEquals("hi", language("<b>राम &amp; श्याम यहाँ हैं</b>"))
        assertEquals("", english("<b>राम &amp; श्याम</b>"))
    }

    // -- the other voice classes --------------------------------------------

    @Test
    fun `Japanese reads kana, kanji and Latin`() {
        assertEquals("東京タワーはTokyo Towerです。", japanese("東京タワーはTokyo Towerです。"))
        assertEquals("プラスα、ｶﾀｶﾅ、人々.", japanese("プラスα、ｶﾀｶﾅ、人々"))
        assertEquals("", japanese("नमस्ते"))
        assertEquals("", japanese("привет"))
        assertEquals("東京 です。", japanese("東京 Москва です。"))
    }

    @Test
    fun `Hindi reads Devanagari and Latin, which it spells out`() {
        // The terminal_punctuation rule doesn't know the danda, and adds its own full stop.
        assertEquals("यह PDF है।.", hindi("यह PDF है।"))
        assertEquals("यह है।.", hindi("यह 東京 है।"))
        assertEquals("", hindi("東京"))
    }

    @Test
    fun `Chinese reads Han and Latin letters, not kana, and Ukrainian only Cyrillic`() {
        fun pack(p: app.marmalade.tts.install.VoicePack, text: String) = prepare(text, VitsVoiceCatalog.ENGINE, VitsVoiceCatalog.voiceId(p.voices.first().voiceKey)).text
        assertEquals("我有PDF。", pack(VoicePackCatalog.ZH_CHAOWEN_MEDIUM, "我有PDF。"))
        assertEquals("", pack(VoicePackCatalog.ZH_CHAOWEN_MEDIUM, "コーヒー"))
        assertEquals("Привіт.", pack(VoicePackCatalog.UK_UKRAINIAN_TTS_MEDIUM, "Привіт hello."))
    }

    @Test
    fun `cloud and grace voices keep every script, and their punctuation and digits`() {
        val texts = listOf("नमस्ते दुनिया", "Hello привет 東京", "…", "४२")
        for (engine in ScreenReaderGrace.ENGINES + CloudApiVoiceCatalog.ENGINE) for (text in texts) {
            val rules = EngineProfiles.forUtterance(engine, "$engine:x", EngineProfiles.defaultsFor(engine), null)
            assertEquals("$engine $text", PreparedText(EmojiProsody.stripEmojis(preprocessor.apply(text, rules))), prepare(text, engine))
        }
        assertTrue(prepare("नमस्ते", KittenDirectVoiceCatalog.ENGINE).text.contains("नमस्ते"))
    }

    @Test
    fun `a long text with many gaps stays quick`() {
        val started = System.nanoTime()
        val out = prepare("(привет, мир) ; ".repeat(5_000) + "end", PocketLanguages.GERMAN.engine).text
        assertEquals("end.", out)
        assertTrue("took ${(System.nanoTime() - started) / 1_000_000} ms", System.nanoTime() - started < 10_000_000_000)
    }
}
