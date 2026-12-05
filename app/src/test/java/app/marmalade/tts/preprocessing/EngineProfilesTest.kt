package app.marmalade.tts.preprocessing

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pinning tests for the per-engine default preprocessing profiles.
 *
 * Why pin these: each engine's default profile is a UX contract — a
 * user installing English Pocket today gets currency+numbers+url+… on, and
 * future profile-edits should be deliberate. A blunt equality test
 * catches accidental rule deletions in code review; named assertions
 * catch the "intentional choice" reversals (e.g. someone toggling
 * `emoji` ON for emojivoice would silently break the speaker-routing
 * feature).
 */
class EngineProfilesTest {

    @Test
    fun vits_includes_every_rule() {
        // VITS Marmalade's checkpoints normalize nothing upstream, so its
        // default profile, the full set, contains every rule we offer. This
        // is the CLI's invariant (its "kitten" profile; Kitten held it here
        // until #235); if someone trims it they should know it. `year` (#191)
        // joined it in #192.
        val profile = EngineProfiles.defaultsFor("vits-marmalade-v1")
        val allNames = PreprocessingRules.ALL.map { it.name }.toSet()
        assertEquals(allNames, profile)
    }

    @Test
    fun grace_engines_get_their_1_3_4_profiles() {
        // #266: Kitten and Kokoro are back for the screen-reader grace period, with 1.3.4's rules.
        val all = PreprocessingRules.ALL.map { it.name }.toSet()
        assertEquals(all, EngineProfiles.defaultsFor("kitten-direct-v0_8"))
        val kokoro = EngineProfiles.defaultsFor("kokoro-direct-v1_0")
        assertFalse("number" in kokoro)
        assertTrue("heteronym" in kokoro)
        assertFalse("currency" in EngineProfiles.defaultsFor("kokoro-de-v1_0"))
    }

    @Test
    fun grace_kokoro_reads_its_voices_language_with_only_the_structural_rules() {
        val all = PreprocessingRules.ALL.map { it.name }.toSet()
        val french = EngineProfiles.forUtterance("kokoro-direct-v1_0", "kokoro-direct-v1_0:ff_siwis", all, null)
        assertEquals(all intersect EngineProfiles.STRUCTURAL, french)
        // An alias that names English keeps every rule; a Mandarin voice never does.
        assertEquals(all, EngineProfiles.forUtterance("kokoro-direct-v1_0", "kokoro-direct-v1_0:ff_siwis", all, "en-us"))
        assertEquals(all intersect EngineProfiles.STRUCTURAL, EngineProfiles.forUtterance("kokoro-direct-v1_0", "kokoro-direct-v1_0:zf_xiaoni", all, null))
        // Kitten narrows only on an alias phonemizing another language.
        assertEquals(all, EngineProfiles.forUtterance("kitten-direct-v0_8", "kitten-direct-v0_8:Bella", all, null))
        assertEquals(all intersect EngineProfiles.STRUCTURAL, EngineProfiles.forUtterance("kitten-direct-v0_8", "kitten-direct-v0_8:Bella", all, "es"))
    }

    /** Review B M9: a cloud voice reading another language than English keeps only the structural rules. */
    @Test
    fun cloud_text_in_another_language_keeps_only_the_structural_rules() {
        val all = PreprocessingRules.ALL.map { it.name }.toSet()
        val voice = "cloud-api-v1:openai:gpt-4o-mini-tts:alloy"
        assertEquals(all intersect EngineProfiles.STRUCTURAL, EngineProfiles.forUtterance("cloud-api-v1", voice, all, "de"))
        assertEquals(all intersect EngineProfiles.STRUCTURAL, EngineProfiles.forUtterance("cloud-api-v1", voice, all, "ja"))
        assertEquals(all, EngineProfiles.forUtterance("cloud-api-v1", voice, all, "en"))
        assertEquals(all, EngineProfiles.forUtterance("cloud-api-v1", voice, all, null))
    }

    @Test
    fun emojivoice_intentionally_omits_emoji_rule() {
        // EmojiVoice consumes the emoji as its speaker-id signal. The
        // `emoji` rule strips them — running both would force every
        // utterance to the neutral speaker. This is the most important
        // intentional exclusion in the whole profile set.
        val profile = EngineProfiles.defaultsFor("emojivoice")
        assertFalse(
            "emojivoice MUST omit the emoji rule (speaker routing breaks otherwise)",
            "emoji" in profile,
        )
    }

    @Test
    fun coqui_omits_number_but_keeps_abbreviation() {
        // Coqui handles basic numbers but no abbreviations. Stable selection
        // ported from the CLI's ENGINE_PROFILES.
        val profile = EngineProfiles.defaultsFor("coqui")
        assertFalse("coqui skips `number` (handled natively)", "number" in profile)
        assertTrue("coqui keeps `abbreviation`", "abbreviation" in profile)
    }

    @Test
    fun unknown_engine_falls_back_to_the_full_profile() {
        // Matches the CLI's `ENGINE_PROFILES.get(engine, ENGINE_PROFILES["kitten"])`
        // shape. A misspelled or future engine name shouldn't crash —
        // it should yield the "everything on" safe default.
        val unknown = EngineProfiles.defaultsFor("nonexistent-engine")
        assertEquals(PreprocessingRules.ALL.map { it.name }.toSet(), unknown)
        assertEquals(EngineProfiles.defaultsFor("vits-marmalade-v1"), unknown)
        assertEquals(unknown, EngineProfiles.defaultsFor("kitten-direct-v0_8"))
    }

    @Test
    fun every_default_profile_only_references_real_rules() {
        // Catch typo'd rule names early — if a profile lists
        // "abbreviations" (plural) the rule lookup silently no-ops at
        // runtime, which is exactly the kind of bug a test should pin.
        val realNames = PreprocessingRules.ALL.map { it.name }.toSet()
        for ((engine, profile) in EngineProfiles.DEFAULT_PROFILES) {
            for (rule in profile) {
                assertTrue(
                    "Engine '$engine' profile references unknown rule '$rule'",
                    rule in realNames,
                )
            }
        }
    }

    @Test
    fun linebreaks_and_parens_are_in_every_profile() {
        // Both rules are engine-agnostic in the CLI too — every engine gets
        // them regardless of its native phonemization.
        for ((engine, profile) in EngineProfiles.DEFAULT_PROFILES) {
            assertTrue("$engine must include linebreaks", "linebreaks" in profile)
            assertTrue("$engine must include parens", "parens" in profile)
        }
    }

    @Test
    fun heteronym_and_respell_only_in_espeak_backed_profiles() {
        // espeak-backed engines (the CLI's legacy ones; VITS Marmalade, whose
        // full profile keeps them, phonemized through espeak until #235) get
        // the espeak heteronym + respell fixups. The pocket-tts-* ORT engines
        // do their own phonemization with no espeak, so they must NOT — the
        // respellings are probe-verified against espeak specifically and would
        // corrupt Pocket.
        val espeakBacked = listOf(
            "vits-marmalade-v1",
            "piper", "coqui", "matcha", "emojivoice", "pocket",
        )
        for (engine in espeakBacked) {
            val profile = EngineProfiles.defaultsFor(engine)
            assertTrue("$engine must include heteronym", "heteronym" in profile)
            assertTrue("$engine must include respell", "respell" in profile)
        }
        val noEspeak = listOf("pocket-tts-en-v2026_04", "pocket-tts-en-small")
        for (engine in noEspeak) {
            val profile = EngineProfiles.defaultsFor(engine)
            assertFalse("$engine must NOT include heteronym", "heteronym" in profile)
            assertFalse("$engine must NOT include respell", "respell" in profile)
        }
    }

    @Test
    fun english_words_only_in_english_profiles() {
        // heart ("<3" → "heart") and number_sign ("#5" → "number 5", "C#" →
        // "C sharp") write English; "Ich <3 dich" read "Ich heart dich".
        val english = listOf(
            "pocket-tts-en-v2026_04",
            "pocket-tts-en-small", "vits-marmalade-v1", "piper", "coqui",
            "matcha", "emojivoice", "pocket",
        )
        for (engine in english) {
            val profile = EngineProfiles.defaultsFor(engine)
            assertTrue("$engine must include heart", "heart" in profile)
            assertTrue("$engine must include number_sign", "number_sign" in profile)
        }
        for (engine in app.marmalade.tts.data.PocketLanguages.engineNames) {
            val profile = EngineProfiles.defaultsFor(engine)
            assertFalse("$engine must NOT include heart", "heart" in profile)
            assertFalse("$engine must NOT include number_sign", "number_sign" in profile)
        }
    }

    @Test
    fun every_engine_in_catalog_has_a_profile_defined() {
        // Forward-compat with the install catalog — every engine the
        // user can install MUST have a non-fallback profile or Settings →
        // Text preprocessing renders an empty toggle list for it.
        for (engine in app.marmalade.tts.install.EngineCatalog.all) {
            assertNotNull(
                "engine '${engine.name}' has no entry in DEFAULT_PROFILES",
                EngineProfiles.DEFAULT_PROFILES[engine.name],
            )
        }
    }
}
