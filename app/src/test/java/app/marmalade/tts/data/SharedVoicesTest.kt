package app.marmalade.tts.data

import app.marmalade.tts.data.db.VoiceMeta
import app.marmalade.tts.engine.pocket.PocketVoiceLatentsData
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * #175: one set of consented voices for the Pocket engines, each offered only
 * by its own language's engine (#259), the order the tiers would give once
 * cross-language use returns, and the guard that every shipped recording is
 * the one its record names.
 */
class SharedVoicesTest {

    private fun keys(engine: String) = SharedVoices.forEngine(engine).map { it.key }

    /** [engine]'s order if it offered every voice: the tiers cross-language use would bring back. */
    private fun everyVoice(engine: String) = SharedVoices.order(engine) { _, _ -> true }.map { it.key }
    private fun language(key: String) = SharedVoices.byKey(key)!!.language

    @Test
    fun `Mary and Stephen left the app, Kathleen is her ref8 clip, and no voice is a Kyutai VCTK preset`() {
        // Max, 2026-11-27 (#269): Mary (Unmute donor 3973) and Stephen are gone; Kathleen is English's default for women.
        assertNull(SharedVoices.byKey("mary"))
        assertNull(SharedVoices.byKey("stephen"))
        assertTrue(SharedVoices.all.none { it.sha256 in MARY_DONOR_3973 })
        assertEquals(KATHLEEN_REF8, SharedVoices.byKey("kathleen")!!.sha256)
        assertEquals("female", SharedVoices.byKey("kathleen")!!.gender)
        for (voice in SharedVoices.all) {
            assertFalse("${voice.key} is a Kyutai VCTK preset", voice.sha256 in KYUTAI_VCTK_SHA256)
            assertTrue(voice.key, Regex("[0-9a-f]{64}").matches(voice.sha256))
        }
        assertTrue(SharedVoices.all.none { it.key in PocketVoiceCatalog.VCTK_VOICE_KEYS })
        assertEquals(SharedVoices.all.size, SharedVoices.all.map { it.key }.toSet().size)
        assertEquals(SharedVoices.all.size, SharedVoices.all.map { it.sha256 }.toSet().size)
    }

    @Test
    fun `German offers only Thorsten in 2_0_0, and Kerstin stays in the app for later (#261)`() {
        val de = PocketLanguages.GERMAN
        assertEquals(listOf("thorsten"), keys(de.engine))
        assertEquals(listOf("thorsten"), de.voices.map { it.id.substringAfter(':') })
        assertEquals("thorsten", PocketLanguages.defaultVoiceKeyFor(de.engine))
        // Hidden, not deleted: her latent and credit still ship, and an alias on her moves to Thorsten.
        val kerstin = SharedVoices.byKey("kerstin")!!
        assertEquals("de", kerstin.language)
        assertTrue("kerstin" in PocketVoiceLatentsData.voices)
        assertFalse(SharedVoices.offers(kerstin, de.engine))
        assertEquals(de.voiceId("thorsten"), SharedVoices.ownLanguageRetirements[de.voiceId("kerstin")])
        // Every other language offers all of its own voices.
        for (language in PocketLanguages.all - de) {
            assertEquals(language.code, null, PocketLanguages.ONLY_VOICE_KEYS[language.code])
        }
    }

    @Test
    fun `the app's voices match the manifest the bundle build checks recordings against`() {
        // build_bundles.py refuses any recording whose sha256 differs from
        // library.json (library voices) or config.json's `kept` (Alba, #172's).
        val library = File(SCRIPTS, "library.json").readText()
        val shipped = Regex(""""key": "([a-z0-9_]+)",\s*"language": "[a-z]+",\s*"sha256": "([0-9a-f]{64})"""")
            .findAll(library).associate { it.groupValues[1] to it.groupValues[2] }
        assertEquals(VoiceLibraryData.voices.associate { it.key to it.sha256 }, shipped)
        val config = File(SCRIPTS, "config.json").readText()
        val kept = Regex(""""([a-z0-9_]+)": \{\s*"sha256": "([0-9a-f]{64})"""")
            .findAll(config.substringAfter("\"kept\"")).associate { it.groupValues[1] to it.groupValues[2] }
        val handKept = SharedVoices.all.filter { it.key !in shipped }.associate { it.key to it.sha256 }
        assertEquals(handKept, kept.filterKeys { it !in shipped })
        assertTrue(VoiceLibraryData.SOURCE_COMMIT in library)
    }

    @Test
    fun `the APK's latents are exactly the voices the app offers, with the recordings it names`() {
        // build_latents.py's latents.json: a resync without a latents rebuild
        // (or a rebuild without a resync) fails here (#203). A withheld voice
        // (config.json) must have no latent at all.
        val latents = File(SCRIPTS, "latents.json").readText()
        val built = Regex(""""([a-z0-9_]+)": \{\s*"offset": \d+,\s*"frames": \d+,\s*"sha256": "[0-9a-f]{64}",\s*"recording_sha256": "([0-9a-f]{64})"""")
            .findAll(latents).associate { it.groupValues[1] to it.groupValues[2] }
        val expected = SharedVoices.all.filter { it.key !in WITHHELD }.associate { it.key to it.sha256 }
        assertEquals(expected, built)
        assertEquals(built.keys, PocketVoiceLatentsData.voices.keys)
        assertTrue(WITHHELD.none { it in PocketVoiceLatentsData.voices })
        assertTrue(VoiceLibraryData.SOURCE_COMMIT in latents)
    }

    @Test
    fun `every engine's default voice has a latent, unless it is withheld`() {
        for (engine in SharedVoices.engines) {
            val key = PocketLanguages.defaultVoiceKeyFor(engine)
            assertTrue("$engine: $key", key in PocketVoiceLatentsData.voices || key in WITHHELD)
        }
    }

    @Test
    fun `every voice the APK carries has its public source, and a change note unless CC0`() {
        for (key in PocketVoiceLatentsData.voices.keys) {
            val notice = VoiceLibraryData.notices[key]
            assertTrue("$key has no notice", notice != null)
            assertTrue("$key: ${notice!!.source}", notice.source.startsWith("https://") || notice.source.startsWith("http://"))
            val licence = SharedVoices.byKey(key)!!.credit?.license
            if (licence != null && licence != "CC0") assertTrue("$key ($licence) needs a change note", notice.change != null)
        }
    }

    @Test
    fun `a voice that left the library retires to its replacement where the engine offers it, else the engine's fallback for its gender, a man's for none`() {
        val en = PocketVoiceCatalog.ENGINE
        val ja = PocketLanguages.JAPANESE.engine
        val hi = PocketLanguages.HINDI.engine
        val es = PocketLanguages.SPANISH.engine
        val retired = SharedVoices.retirementsFor(mapOf("gone" to "zerocool", "gone_too" to null, "gone_ja" to "kurage"))
        assertEquals("$es:zerocool", retired["$es:gone"])
        assertEquals("Javier isn't Japanese's (#259): its first man, else its default", "$ja:mahiro", retired["$ja:gone"])
        assertEquals("$en:alba", retired["$en:gone_too"])
        // Null is for a man's voice (the sync checks): each engine's first man, not its default.
        assertEquals("$hi:rasa_male", retired["$hi:gone_too"])
        // FM44 (#274) and Matsukaze (#385) are withheld: Japanese has no man, so its default, Mahiro.
        assertEquals("$ja:mahiro", retired["$ja:gone_too"])
        assertEquals("$ja:kurage", retired["$ja:gone_ja"])
        assertEquals("kurage is Japanese's own; a woman's never Alba (#198)", "$en:kathleen", retired["$en:gone_ja"])
        assertEquals(3 * SharedVoices.engines.size, retired.size)
        // What ships: no retired key is still offered, every replacement is a library voice.
        assertTrue(VoiceLibraryData.retired.keys.none { SharedVoices.byKey(it) != null })
        assertTrue(VoiceLibraryData.retired.values.all { it == null || it in VoiceLibraryData.voices.map { v -> v.key } })
        assertTrue(SharedVoices.retiredVoices.keys.all { it in allRetirements })
    }

    @Test
    fun `a key starting with a digit works like any other`() {
        assertEquals("2181", SharedVoices.byKey("2181")!!.key)
        val row = VoiceMeta("${PocketVoiceCatalog.ENGINE}:2181", PocketVoiceCatalog.ENGINE, "2181", "x", 24000, null)
        assertEquals("fr", VoiceAccents.languageOf(row))
        assertTrue("2181" in PocketLanguages.FRENCH.voiceKeys)
    }

    @Test
    fun `each engine offers exactly the voices recorded in its language (#259)`() {
        for (engine in SharedVoices.engines) {
            val language = SharedVoices.languageOf(engine)
            // Except those its language holds back for now (#261: German offers only Thorsten).
            val only = PocketLanguages.ONLY_VOICE_KEYS[language]
            // And withheld ones (#274: the voices Max hasn't cleared), which no engine offers but a hidden one (#264).
            val own = SharedVoices.all.filter {
                it.language == language && (only == null || it.key in only) &&
                    (it.key !in VoiceLibraryData.withheld || language in HiddenLanguages.CODES)
            }
            assertEquals(engine, own.map { it.key }.toSet(), keys(engine).toSet())
        }
        // Javier, a Spanish speaker, is Spanish Pocket's; Ramone, recorded in English with a German accent, English Pocket's.
        assertTrue("zerocool" in keys(PocketLanguages.SPANISH.engine))
        assertFalse("zerocool" in keys(PocketVoiceCatalog.ENGINE))
        assertTrue("ramone" in keys(PocketVoiceCatalog.ENGINE))
        assertFalse("ramone" in keys(PocketLanguages.GERMAN.engine))
        // Alba: English Pocket only.
        assertEquals(listOf(PocketVoiceCatalog.ENGINE), SharedVoices.engines.filter { "alba" in keys(it) })
        assertTrue(SharedVoices.all.none { SharedVoices.isShared(it.key) })
    }

    @Test
    fun `a voice whose language has no Pocket engine is offered nowhere, yet still credited`() {
        val spoken = SharedVoices.engines.map(SharedVoices::languageOf).toSet()
        val nowhere = SharedVoices.all.filter { it.language !in spoken && it.key !in WITHHELD }
        assertTrue("main ships Bulgarian, Danish, … voices", nowhere.isNotEmpty())
        for (voice in nowhere) {
            assertTrue(voice.key, SharedVoices.engines.none { voice.key in keys(it) })
            // Its latent still ships (until a sync drops it), so the licence screen keeps its credit.
            assertTrue(voice.key, voice.key in PocketVoiceLatentsData.voices)
        }
    }

    @Test
    fun `English lists English speakers first, then its related languages in order, then the rest`() {
        // Jenny, Javert, Greggy and Bertram (#385) are withheld; the rest of #283's seven follow Ramone.
        assertEquals(listOf("alba", "kathleen", "ramone", "brokenhypocrite", "dwp", "robert", "sp46", "youfied"), keys(PocketVoiceCatalog.ENGINE))
        val en = everyVoice(PocketVoiceCatalog.ENGINE)
        assertEquals(listOf("alba", "javert", "kathleen", "ramone", "jenny"), en.take(5))
        assertGroups(en, "en", VoiceLibraryData.relatedLanguages.getValue("en"))
    }

    @Test
    fun `Spanish lists Spanish speakers first, Javier leading, then Portuguese, Galician and the other Romance speakers`() {
        // Javier (zerocool) is Spanish's featured voice, Max's default (2026-12-10, #385).
        assertEquals("zerocool", keys(PocketLanguages.SPANISH.engine).first())
        val es = everyVoice(PocketLanguages.SPANISH.engine)
        assertEquals("zerocool", es.first())
        assertEquals(listOf("pt", "ca", "gl", "it", "fr", "ro"), VoiceLibraryData.relatedLanguages.getValue("es"))
        assertGroups(es, "es", VoiceLibraryData.relatedLanguages.getValue("es"))
    }

    @Test
    fun `each language's featured voice leads its natives`() {
        assertEquals("estelle", keys(PocketLanguages.FRENCH.engine).first())
        assertEquals("thorsten", keys(PocketLanguages.GERMAN.engine).first())
        // Portuguese features no one since #274 withheld Edresson: its first in rank order.
        assertNull(VoiceLibraryData.featured["pt"])
        assertEquals("cadu", keys(PocketLanguages.PORTUGUESE.engine).first())
        for (language in PocketLanguages.all) {
            assertGroups(everyVoice(language.engine), language.code, VoiceLibraryData.relatedLanguages[language.code].orEmpty())
        }
    }

    @Test
    fun `with every voice offered, German would list Ramone, an English speaker with a German accent, right after its natives`() {
        assertEquals("en-DE", SharedVoices.byKey("ramone")!!.accent)
        assertEquals(listOf("thorsten", "kerstin", "ramone"), everyVoice(PocketLanguages.GERMAN.engine).take(3))
    }

    @Test
    fun `the accent-region tier moves no one on any other engine`() {
        // The order without #184's tier: natives, related languages in order, the rest.
        fun withoutTier(engine: String): List<String> {
            val language = SharedVoices.languageOf(engine)
            val related = VoiceLibraryData.relatedLanguages[language].orEmpty()
            val featured = VoiceLibraryData.featured[language]
            val rank = SharedVoices.all.map { it.key }
            return SharedVoices.order(engine) { _, _ -> true }.sortedWith(
                compareBy<SharedVoice>(
                    { if (it.language == language) 0 else related.indexOf(it.language).let { i -> if (i < 0) related.size + 1 else i + 1 } },
                    { it.key != featured },
                    { rank.indexOf(it.key) },
                ),
            ).map { it.key }
        }
        for (engine in SharedVoices.engines) {
            val expected = withoutTier(engine).toMutableList()
            if (engine == PocketLanguages.GERMAN.engine) {
                expected.remove("ramone")
                expected.add(2, "ramone")
            }
            assertEquals(engine, expected, everyVoice(engine))
        }
    }

    @Test
    fun `an accent region places a speaker only when their language isn't native there`() {
        assertEquals("de", SharedVoices.accentHome("en", "en-DE"))
        assertEquals("de", SharedVoices.accentHome("en", "en-at"))
        assertEquals("hi", SharedVoices.accentHome("en", "en-IN"))
        assertEquals("es", SharedVoices.accentHome("en", "en-MX"))
        assertNull("a Galician speaker", SharedVoices.accentHome("gl", "gl-ES"))
        assertNull("a Catalan speaker", SharedVoices.accentHome("ca", "ca-ES-valencia"))
        assertNull("a Tamil speaker", SharedVoices.accentHome("ta", "ta-IN"))
        assertNull("a native", SharedVoices.accentHome("es", "es-PE"))
        assertNull("a script subtag isn't a region", SharedVoices.accentHome("zh", "zh-Hant-TW"))
        assertNull("a region the table doesn't list", SharedVoices.accentHome("en", "en-GB-scotland"))
        assertNull(SharedVoices.accentHome("en", "en"))
        assertNull(SharedVoices.accentHome("en", null))
    }

    @Test
    fun `Hindi and Japanese offer their own voices only`() {
        // Ritsu and FM44 are withheld (#205, #274): in code, offered nowhere. Rasa too (#200), but Hindi is
        // hidden (#264), so its engine keeps them for the not-installed answer and no list offers them.
        assertEquals(listOf("rasa_female", "rasa_male"), keys(PocketLanguages.HINDI.engine))
        assertEquals(listOf("mahiro", "kurage", "ei"), keys(PocketLanguages.JAPANESE.engine))
        assertFalse(SharedVoices.isShared("kurage"))
        assertFalse("kurage" in keys(PocketVoiceCatalog.ENGINE))
    }

    @Test
    fun `HINDI HAS NO SPEAKABLE VOICE on this build (#259, #200)`() {
        // Hindi offers only its two Rasa voices, and both are withheld (no latent, data-curator #86),
        // so Pocket Hindi can't speak at all until #200/#256 bring the SYSPIN Hindi voices; Hindi is hidden
        // meanwhile (#264), the one engine that keeps a withheld voice (#274). When Hindi gets a voice this
        // fails: update it then.
        val speakable = keys(PocketLanguages.HINDI.engine).filter { it in PocketVoiceLatentsData.voices }
        assertEquals("Pocket Hindi's speakable voices", emptyList<String>(), speakable)
        assertTrue(keys(PocketLanguages.HINDI.engine).all { it in WITHHELD })
        // Every other engine's DEFAULT voice is speakable: a latent, not withheld.
        for (engine in SharedVoices.engines - PocketLanguages.HINDI.engine) {
            val default = PocketLanguages.defaultVoiceKeyFor(engine)
            assertTrue("$engine: $default", default in PocketVoiceLatentsData.voices && default !in WITHHELD)
        }
    }

    @Test
    fun `an engine that stopped offering a voice retires it to its own voice of the same gender (#259)`() {
        val en = PocketVoiceCatalog.ENGINE
        val de = PocketLanguages.GERMAN.engine
        val pt = PocketLanguages.PORTUGUESE.engine
        val italian = PocketLanguages.ITALIAN.engine
        val retired = SharedVoices.ownLanguageRetirements
        // The one released case: English Pocket's Rita (since v27) goes to its first woman (Max, 2026-11-23), Kathleen since #269.
        assertEquals("$en:kathleen", retired["$en:rita"])
        // German offers only Thorsten in 2.0.0 (#261): no woman, so its default.
        assertEquals("$de:thorsten", retired["$de:rita"])
        assertEquals("$de:thorsten", retired["$de:kerstin"])
        assertEquals("$de:thorsten", retired["$de:alba"])
        assertEquals("$de:thorsten", retired["$de:ramone"])
        // No woman on Portuguese, no man on Italian: the engine's default.
        assertEquals("$pt:cadu", retired["$pt:rita"])
        assertEquals("$italian:paola", retired["$italian:javert"])
        // Every voice an engine doesn't offer, and only those, onto a voice it offers.
        for (engine in SharedVoices.engines) {
            val offered = keys(engine).toSet()
            val here = retired.filterKeys { it.startsWith("$engine:") }
            assertEquals(engine, SharedVoices.all.map { it.key }.toSet() - offered, here.keys.map { it.substringAfter(':') }.toSet())
            assertTrue(engine, here.values.all { it.startsWith("$engine:") && it.substringAfter(':') in offered })
        }
        assertTrue(retired.keys.all { it in allRetirements })
        // Start-up moves them, except onto a hidden language's voice (#264: Hindi's go nowhere for now).
        assertTrue(retired.filterValues(HiddenLanguages::hidesVoice).keys.none { it in movableRetirements })
    }

    @Test
    fun `a voice on another language's engine carries its speaker's accent`() {
        // No offered row has a note under the 2.0.0 rule (#259); the note is kept for when cross-language use returns.
        fun row(engine: String, key: String) = VoiceMeta("$engine:$key", engine, key, "x", 24000, null)
        assertEquals("es", VoiceAccents.languageOf(row(PocketVoiceCatalog.ENGINE, "rita")))
        assertNull(VoiceAccents.languageOf(row(PocketLanguages.SPANISH.engine, "rita")))
        assertEquals("en", VoiceAccents.languageOf(row(PocketLanguages.SPANISH.engine, "kathleen")))
        assertNull(VoiceAccents.languageOf(row(PocketVoiceCatalog.ENGINE, "kathleen")))
        assertNull(VoiceAccents.languageOf(row(PocketLanguages.JAPANESE.engine, "kurage")))
        assertNull("a key we don't ship", VoiceAccents.languageOf(row(PocketVoiceCatalog.ENGINE, "unknown")))
        assertNull("not Pocket", VoiceAccents.languageOf(row(VitsVoiceCatalog.ENGINE, "zh-chaowen-medium")))
        // #184: no "English accent" on the engine of the speaker's accent region (DRAFT, Max picks the note).
        assertNull(VoiceAccents.languageOf(row(PocketLanguages.GERMAN.engine, "ramone")))
        assertEquals("en", VoiceAccents.languageOf(row(PocketLanguages.SPANISH.engine, "ramone")))
        assertNull(VoiceAccents.languageOf(row(PocketVoiceCatalog.ENGINE, "ramone")))
        // Javert is en-US (Max's ear): a native on English Pocket, no note; US places no one.
        assertEquals("en-US", SharedVoices.byKey("javert")!!.accent)
        assertNull(VoiceAccents.languageOf(row(PocketVoiceCatalog.ENGINE, "javert")))
        assertEquals("en", VoiceAccents.languageOf(row(PocketLanguages.GERMAN.engine, "javert")))
    }

    @Test
    fun `a library voice's picker credit names its source and licence, donors stay anonymous`() {
        assertEquals(VoiceCredit(donor = true, license = "CC0"), SharedVoices.byKey("ramone")!!.credit)
        assertEquals(VoiceCredit(source = "Kathleen (Rhasspy / Open Home Foundation voice-datasets)", license = "CC0"), SharedVoices.byKey("kathleen")!!.credit)
        assertEquals(VoiceCredit(source = "Dioco"), SharedVoices.byKey("jenny")!!.credit)
        assertEquals(VoiceCredit(source = "Alba MacKenna (Kyutai)", license = "CC BY 4.0"), SharedVoices.byKey("alba")!!.credit)
        for (voice in VoiceLibraryData.voices) {
            assertTrue(voice.key, voice.licenseId != null && LicenseCatalog.licenseFor(voice.licenseId!!) != null)
        }
    }

    /**
     * [keys]'s groups come in order: [native], then speakers whose accent
     * region is [native]'s (#184), then [related] in order, then the rest.
     */
    private fun assertGroups(keys: List<String>, native: String, related: List<String>) {
        val rank = keys.map { k ->
            when {
                language(k) == native -> 0
                SharedVoices.accentHome(SharedVoices.byKey(k)!!) == native -> 1
                language(k) in related -> related.indexOf(language(k)) + 2
                else -> related.size + 2
            }
        }
        assertEquals(keys.toString(), rank.sorted(), rank)
    }

    private companion object {
        /** Kathleen's reference, ref8 (Max's pick, 2026-11-23; data-curator library/voices/kathleen.json). */
        const val KATHLEEN_REF8 = "fdf24600a96b869ca0703f7d8678b3df6d16d4e9df6f3f54ec45b12303541747"

        /**
         * Unmute voice donation 3973, the clip Mary was (kyutai/tts-voices voice-donations/):
         * `3973_enhanced.wav`, the default from #187, or the plain `3973.wav`. Mary left the app in
         * #269 (Max, 2026-11-27): neither may ship.
         */
        val MARY_DONOR_3973 = setOf(
            "694eacb2d4201356f85c968da305ee931e04dc46804a1bbec70aca3184c755db",
            "13e481b8382fea920fb3757f3b972b95205f3c9664e3425f4cbac9a0c03396ad",
        )

        /**
         * kyutai/tts-voices `vctk/` clips behind Kyutai's language-folder
         * presets, which must never ship: p333 is its "mary", p303/p262/p244
         * the azelma/eponine/fantine the older bundles carried unread.
         */
        val KYUTAI_VCTK_SHA256 = setOf(
            "a35b0468382218e9f37a9a7494d1e4b74deaf18d7ced22265b4e325bb55c183f",
            "60e3d26cdf2efdec5df712152c839928f4d5522821e6554ae11fd96c57ab1026",
            "a13c27fb47627b05223691a0ef2974358a18c886e6c2f9d2762ff1d02c20926b",
            "5f07d4e2a3f20a15572aae885156b43ef3fc12ef3812996fd135680d9956448b",
        )

        /** Unit tests run in the app module's directory. */
        val SCRIPTS = File("../scripts/voice-library")

        /** config.json's `withheld`: voices whose recordings must not ship in any form (#203). */
        val WITHHELD: Set<String> = Regex(""""([a-z0-9_]+)": "[^"]*"""")
            .findAll(File(SCRIPTS, "config.json").readText().substringAfter("\"withheld\": {").substringBefore("}"))
            .mapTo(HashSet()) { it.groupValues[1] }
    }
}
