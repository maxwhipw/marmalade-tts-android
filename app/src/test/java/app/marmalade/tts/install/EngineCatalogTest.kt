package app.marmalade.tts.install

import androidx.test.core.app.ApplicationProvider
import app.marmalade.tts.R
import app.marmalade.tts.data.KokoroDirectVoiceCatalog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Pins the static catalog data so a stray edit can't silently change
 * what's installable.
 *
 * The actual sha256 verification happens at install time against the
 * single archive bytes — this test only confirms the catalog schema is
 * well-formed (HTTPS URL, lower-case 64-hex sha256, non-zero sizes,
 * GPL disclosure present).
 *
 * Robolectric because the catalog's prose lives in string resources and
 * the GPL-disclosure check reads the resolved text.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class EngineCatalogTest {

    private val resources = ApplicationProvider
        .getApplicationContext<android.content.Context>()
        .resources

    @Test
    fun catalogContainsAllVariants() {
        // Order is the display order in onboarding + Settings → Engines.
        // Kitten Direct first (the static recommendation), then
        // Kokoro Direct, then Pocket. The clean-room Pocket diagnostic
        // engine is last because it's developer-only.
        assertEquals(
            listOf(
                "kitten-direct-v0_8",
                "kokoro-direct-v1_0",
                // The native German Kokoro fine-tune — a separate engine that
                // sits with the Kokoro family, ahead of Pocket.
                "kokoro-de-v1_0",
                "pocket-tts-en-v2026_04",
                // Pocket's language engines (#68), right after English Pocket.
                "pocket-tts-de",
                "pocket-tts-fr",
                "pocket-tts-es",
                "pocket-tts-pt",
                "pocket-tts-it",
                "pocket-tts-nl",
                // The community Pocket languages (#172).
                "pocket-tts-hi",
                "pocket-tts-ja",
                // Developer-only clean-room Pocket (diagnostic; shares the
                // production Pocket bundle payload).
                "pocket-tts-en-v2026_04-dev",
                // Developer-only while the pack UI is built out; pack-based,
                // so its archive/sizes mirror its default voice pack.
                "vits-marmalade-v1",
            ),
            EngineCatalog.all.map { it.name },
        )
    }

    @Test
    fun theUiNamesEachEngineShortly() {
        // #85 (Max): the UI says "Pocket TTS", not "Pocket TTS (English, 2026-09)";
        // names keep "TTS" where the engine's official name has it (Max, #83 lab round 2).
        // In-app copy, so Max signs off these exact names; the version or date lives on in
        // releaseName, shown only under the engine detail's About.
        assertEquals(
            mapOf(
                "kitten-direct-v0_8" to "Kitten TTS Nano",
                "kokoro-direct-v1_0" to "Kokoro",
                "kokoro-de-v1_0" to "Kokoro German",
                "pocket-tts-en-v2026_04" to "Pocket TTS",
                "pocket-tts-de" to "Pocket TTS German",
                "pocket-tts-fr" to "Pocket TTS French",
                "pocket-tts-es" to "Pocket TTS Spanish",
                "pocket-tts-pt" to "Pocket TTS Portuguese",
                "pocket-tts-it" to "Pocket TTS Italian",
                "pocket-tts-nl" to "Pocket TTS Dutch",
                "pocket-tts-hi" to "Pocket TTS Hindi",
                "pocket-tts-ja" to "Pocket TTS Japanese",
                "pocket-tts-en-v2026_04-dev" to "Pocket TTS Clean",
                "vits-marmalade-v1" to "VITS Marmalade",
            ),
            EngineCatalog.all.associate { it.name to it.displayName },
        )
        EngineCatalog.all.forEach {
            assertFalse("${it.name}: no version or date in the short name", it.displayName.contains('('))
        }
        assertEquals("Pocket TTS (English, 2026-09)", EngineCatalog.byName("pocket-tts-en-v2026_04")!!.releaseName)
    }

    @Test
    fun kittenDirectIsRecommended_othersAreNot() {
        // Exactly one recommended engine — the onboarding pre-selection
        // logic reads the boolean per engine; multiple recommendations
        // would over-pre-select on first launch.
        assertEquals(
            "exactly one recommended engine expected",
            1,
            EngineCatalog.all.count { it.isRecommended },
        )
        assertTrue(
            "kitten-direct-v0_8 should be the static recommendation (fastest, smallest download)",
            EngineCatalog.byName("kitten-direct-v0_8")!!.isRecommended,
        )
        // The recommended engine must always be visible to non-developers,
        // else fresh release installs would onboard with nothing pre-checked.
        assertTrue(
            "the recommended engine must not be developerOnly",
            EngineCatalog.all.none { it.isRecommended && it.developerOnly },
        )
    }

    @Test
    fun developerOnlyFlagsTheDiagnosticEngines() {
        // Developer-only = just the clean-room Pocket diagnostic engine now.
        // VITS Marmalade went user-visible for v1.1 (Max, 2026-09-22) — it
        // ships one reviewed pack (Jenny) and gates the rest per-pack via
        // VoicePack.released, so the engine itself no longer needs to hide.
        // The production direct-ORT engines + Pocket + VITS stay visible;
        // visibleTo(false) must drop exactly the one diagnostic engine.
        assertEquals(
            setOf("pocket-tts-en-v2026_04-dev"),
            EngineCatalog.developerOnlyNames,
        )
        assertEquals(
            "visibleTo(false) drops the developer-only engine",
            EngineCatalog.all.size - 1,
            EngineCatalog.visibleTo(showDeveloper = false, flavor = "fdroid").size,
        )
        // visibleTo(true) keeps every engine but sorts the developer-only
        // ones to the end — so it's the same set, ordered production-first.
        val visibleAll = EngineCatalog.visibleTo(showDeveloper = true, flavor = "fdroid")
        assertEquals(
            "visibleTo(true) contains the whole catalog",
            EngineCatalog.all.toSet(),
            visibleAll.toSet(),
        )
        val firstDeveloperIdx = visibleAll.indexOfFirst { it.developerOnly }
        assertTrue(
            "developer engines must sort after all production engines",
            firstDeveloperIdx == -1 || visibleAll.drop(firstDeveloperIdx).all { it.developerOnly },
        )
    }

    @Test
    fun onlyThePocketDevTwinIsFdroidOnly_pocketShipsOnBothFlavors() {
        // Max, 2026-09-06: the Play catalog is quality-controlled. Pocket
        // reached Play on 2026-10-09 (issue #29); its diagnostic twin stays
        // F-Droid-only. Both engines stay resolvable via byName so nothing
        // on disk ever orphans.
        assertEquals(
            setOf("pocket-tts-en-v2026_04-dev"),
            EngineCatalog.all.filter { it.fdroidOnly }.map { it.name }.toSet(),
        )
        for (showDeveloper in listOf(false, true)) {
            assertTrue(
                "play flavor must never list an fdroidOnly engine (showDeveloper=$showDeveloper)",
                EngineCatalog.visibleTo(showDeveloper, flavor = "play").none { it.fdroidOnly },
            )
        }
        for (flavor in listOf("play", "fdroid")) {
            assertTrue(
                "$flavor flavor lists Pocket without developer mode",
                EngineCatalog.visibleTo(showDeveloper = false, flavor = flavor)
                    .any { it.name == "pocket-tts-en-v2026_04" },
            )
        }
        assertEquals(
            "the flavors offer ordinary users the same engines",
            EngineCatalog.visibleTo(showDeveloper = false, flavor = "fdroid"),
            EngineCatalog.visibleTo(showDeveloper = false, flavor = "play"),
        )
        assertNotNull(EngineCatalog.byName("pocket-tts-en-v2026_04-dev"))
    }

    @Test
    fun unreleasedPacksShowOnlyInFdroidDeveloperMode() {
        // L8: Play hides unreleased packs even in developer mode, the way it
        // hides fdroidOnly engines; F-Droid developer mode shows them.
        assertTrue(VoicePackCatalog.showsUnreleased(showDeveloper = true, flavor = "fdroid"))
        assertFalse(VoicePackCatalog.showsUnreleased(showDeveloper = false, flavor = "fdroid"))
        assertFalse(VoicePackCatalog.showsUnreleased(showDeveloper = true, flavor = "play"))
        assertFalse(VoicePackCatalog.showsUnreleased(showDeveloper = false, flavor = "play"))
    }

    @Test
    fun developerModeRevealsNothingOnPlay() {
        // The Settings toggle is hidden where it would be a no-op.
        assertTrue(EngineCatalog.developerModeRevealsAnything(flavor = "fdroid"))
        assertFalse(EngineCatalog.developerModeRevealsAnything(flavor = "play"))
    }

    @Test
    fun developerModeIsOffOnPlayWhateverIsStored() {
        // The toggle is hidden on Play, so a stored true (F-Droid data carried
        // over, a tester) must not take effect with no way to turn it off.
        assertFalse(EngineCatalog.effectiveDeveloperMode(stored = true, flavor = "play"))
        assertFalse(EngineCatalog.effectiveDeveloperMode(stored = false, flavor = "play"))
        assertTrue(EngineCatalog.effectiveDeveloperMode(stored = true, flavor = "fdroid"))
        assertFalse(EngineCatalog.effectiveDeveloperMode(stored = false, flavor = "fdroid"))
    }

    @Test
    fun engineNameMatchesEngineKey() {
        // Engine identifier must match the directory name the engine class
        // uses (filesDir/engines/<name>). Catching a rename here saves us
        // from a silent install-vs-load mismatch.
        for (engine in EngineCatalog.all) {
            assertEquals(engine.name, EngineCatalog.byName(engine.name)!!.name)
        }
    }

    @Test
    fun everyArchiveUrlIsHttps() {
        for (engine in EngineCatalog.all) {
            assertTrue(
                "archive url for ${engine.name} must be HTTPS, was '${engine.archive.url}'",
                engine.archive.url.startsWith("https://"),
            )
        }
    }

    @Test
    fun everyArchiveShaIs64HexLowercase() {
        for (engine in EngineCatalog.all) {
            val sha = engine.archive.sha256
            assertEquals(
                "${engine.name}: sha256 must be 64 hex chars, was '$sha'",
                64,
                sha.length,
            )
            assertTrue(
                "${engine.name}: sha256 must be lowercase hex, was '$sha'",
                sha.all { it in '0'..'9' || it in 'a'..'f' },
            )
        }
    }

    @Test
    fun everyArchiveSizeIsPositiveAndReasonable() {
        for (engine in EngineCatalog.all) {
            // > 1 MB guards against a "0" or sentinel size slipping in;
            // we don't pin the upper bound because bundle refreshes change it.
            assertTrue(
                "${engine.name}: archive.sizeBytes must be > 1 MB, was ${engine.archive.sizeBytes}",
                engine.archive.sizeBytes > 1L * 1024L * 1024L,
            )
        }
    }

    @Test
    fun downloadSizeMatchesArchiveSize() {
        // The "download size" the UI shows the user is just the archive's
        // wire size — they're not allowed to drift. (installedSizeBytes is
        // bigger because it's the unpacked total.)
        for (engine in EngineCatalog.all) {
            assertEquals(
                "downloadSizeBytes for ${engine.name} should equal archive.sizeBytes",
                engine.archive.sizeBytes,
                engine.downloadSizeBytes,
            )
        }
    }

    @Test
    fun installedSizeIsLargerThanDownloadSize() {
        // Tar.bz2 is compressed — extracted total should always exceed
        // archive size. Sanity check that catches accidentally setting
        // installedSizeBytes to archive.sizeBytes.
        for (engine in EngineCatalog.all) {
            assertTrue(
                "${engine.name}: installedSizeBytes (${engine.installedSizeBytes}) " +
                    "should exceed downloadSizeBytes (${engine.downloadSizeBytes})",
                engine.installedSizeBytes > engine.downloadSizeBytes,
            )
        }
    }

    @Test
    fun everyArchiveRootEndsWithSlash() {
        // archiveRoot's contract is "directory prefix to strip" — if it
        // doesn't end with "/" the prefix match will eat partial filenames.
        // Empty string is allowed (means "no stripping").
        for (engine in EngineCatalog.all) {
            val root = engine.archive.archiveRoot
            if (root.isNotEmpty()) {
                assertTrue(
                    "${engine.name}: archiveRoot must end with '/', was '$root'",
                    root.endsWith("/"),
                )
            }
        }
    }

    @Test
    fun byNameLookupRoundtripsAndReturnsNullForUnknown() {
        for (engine in EngineCatalog.all) {
            assertNotNull(EngineCatalog.byName(engine.name))
        }
        assertNull(EngineCatalog.byName("not-an-engine"))
    }

    @Test
    fun licenseSummaryFlagsGplComponent() {
        // GPL disclosure is part of the install consent UX — the Kokoro/
        // Kitten direct engines ship espeak-ng (GPL-3.0) in their bundle, so
        // their licenseSummary must mention "GPL" so install cards reflect
        // it. Pocket runs on Microsoft onnxruntime-android directly and
        // has no GPL components, so it's exempt — and its licenseSummary
        // must explicitly state "no GPL" so users can see the difference.
        // Both Pocket variants (prod + clean-room dev) share the GPL-free payload.
        val pocketEngines = setOf("pocket-tts-en-v2026_04", "pocket-tts-en-v2026_04-dev")
        val gplEngines = EngineCatalog.all.filter { it.name !in pocketEngines }
        for (engine in gplEngines) {
            val summary = resources.getString(engine.licenseSummaryRes)
            assertTrue(
                "${engine.name} license summary should mention GPL — was '$summary'",
                summary.lowercase().contains("gpl"),
            )
        }
        val pocket = EngineCatalog.byName("pocket-tts-en-v2026_04")!!
        val pocketSummary = resources.getString(pocket.licenseSummaryRes)
        assertTrue(
            "pocket license summary should explicitly state it has no GPL — was '$pocketSummary'",
            pocketSummary.lowercase().contains("no gpl"),
        )
    }

    @Test
    fun emptyArchiveUrlIsRejected() {
        // The init block of EngineDescriptor should refuse to construct an
        // engine with no archive URL — protect that invariant.
        try {
            EngineDescriptor(
                name = "empty",
                displayName = "Empty",
                descriptionRes = R.string.engine_kitten_desc,
                downloadSizeBytes = 1L,
                installedSizeBytes = 1L,
                isRecommended = false,
                archive = EngineArchive(
                    url = "",
                    sha256 = "0".repeat(64),
                    sizeBytes = 1L,
                ),
                licenseNotice = "",
                licenseSummaryRes = R.string.engine_kitten_license,
                taglineRes = R.string.engine_kitten_tagline,
                speedTier = SpeedTier.FAST,
                quality = QualityGrade.GOOD,
                languageCodes = listOf("en"),
            )
            throw AssertionError("expected IllegalArgumentException for empty archive url")
        } catch (_: IllegalArgumentException) {
            // pass
        }
    }

    @Test
    fun zeroSizeArchiveIsRejected() {
        try {
            EngineDescriptor(
                name = "tiny",
                displayName = "Tiny",
                descriptionRes = R.string.engine_kitten_desc,
                downloadSizeBytes = 0L,
                installedSizeBytes = 0L,
                isRecommended = false,
                archive = EngineArchive(
                    url = "https://example.invalid/x.tar.bz2",
                    sha256 = "0".repeat(64),
                    sizeBytes = 0L,
                ),
                licenseNotice = "",
                licenseSummaryRes = R.string.engine_kitten_license,
                taglineRes = R.string.engine_kitten_tagline,
                speedTier = SpeedTier.FAST,
                quality = QualityGrade.GOOD,
                languageCodes = listOf("en"),
            )
            throw AssertionError("expected IllegalArgumentException for zero archive size")
        } catch (_: IllegalArgumentException) {
            // pass
        }
    }

    // -- A3 spec-column data ------------------------------------------------

    @Test
    fun kokoroLanguageCodesMatchVoiceCatalog() {
        // The languages the Kokoro card advertises (and its info dialog lists)
        // must be exactly the distinct locales its voice catalog exposes — so
        // the count can never drift from what the engine actually speaks.
        // English, Spanish, Hindi, Japanese and Mandarin left for Pocket, Kitten and VITS (#171), so it's 3.
        val fromVoices = KokoroDirectVoiceCatalog.voices
            .map { it.languageCode }
            .toSet()
        val fromDescriptor = EngineCatalog.byName("kokoro-direct-v1_0")!!.languageCodes
        assertEquals(
            "Kokoro descriptor languageCodes must match the voice catalog's distinct locales",
            fromVoices,
            fromDescriptor.toSet(),
        )
        assertEquals(
            "no duplicate language codes on the Kokoro descriptor",
            fromDescriptor.size,
            fromDescriptor.toSet().size,
        )
        assertEquals("Kokoro should advertise 3 languages", 3, fromDescriptor.size)
    }

    @Test
    fun kokoroCarriesTheGermanBulgarianPartialTier() {
        // Partial-support tier (Max, 2026-09-20, v1.1.0): the Kokoro voices
        // phonemize German + Bulgarian accented, with no trained voice. These
        // are the ONLY partial-language codes in the catalog; every other
        // engine must be empty so the "(accented)" chrome can't leak onto an
        // English-only card.
        assertEquals(
            listOf("de", "bg"),
            EngineCatalog.byName("kokoro-direct-v1_0")!!.partialLanguageCodes,
        )
        for (engine in EngineCatalog.all.filter { it.name != "kokoro-direct-v1_0" }) {
            assertTrue(
                "${engine.name} must have no partial languages",
                engine.partialLanguageCodes.isEmpty(),
            )
        }
        // The tier is phonemization-only: partial codes never double as
        // native (trained-voice) codes.
        val kokoro = EngineCatalog.byName("kokoro-direct-v1_0")!!
        assertTrue(
            "partial codes must not overlap native languageCodes",
            kokoro.partialLanguageCodes.none { it in kokoro.languageCodes },
        )
    }

    @Test
    fun speedTiersMatchTheDesign() {
        // The A3 spec-column card leads with speed; pin the tier per engine so
        // a stray edit can't silently demote the fastest default. Tiers are
        // #18's Pixel 6a bench (see SpeedTier).
        assertEquals(SpeedTier.FASTEST, EngineCatalog.byName("kitten-direct-v0_8")!!.speedTier)
        assertEquals(SpeedTier.MODERATE, EngineCatalog.byName("kokoro-direct-v1_0")!!.speedTier)
        assertEquals(SpeedTier.MODERATE, EngineCatalog.byName("kokoro-de-v1_0")!!.speedTier)
        assertEquals(SpeedTier.FASTEST, EngineCatalog.byName("vits-marmalade-v1")!!.speedTier)
        assertEquals(SpeedTier.FAST, EngineCatalog.byName("pocket-tts-en-v2026_04")!!.speedTier)
    }

    @Test
    fun everyEngineCarriesMaxsQualityGrade() {
        // DO NOT edit these to make a test pass. They are Max's listening
        // grades (2026-10-13, issue #78); changing one means he listened
        // again. Keyed on every catalog engine, so a new engine fails here
        // until Max grades it. The developer twin shares Pocket's grade.
        val expected = mapOf(
            "pocket-tts-en-v2026_04" to QualityGrade.EXCELLENT,
            "pocket-tts-en-v2026_04-dev" to QualityGrade.EXCELLENT,
            "kokoro-direct-v1_0" to QualityGrade.EXCELLENT,
            "kokoro-de-v1_0" to QualityGrade.EXCELLENT,
            "kitten-direct-v0_8" to QualityGrade.GOOD,
            "vits-marmalade-v1" to QualityGrade.BASIC,
        ) + listOf("de", "fr", "es", "pt", "it", "nl", "hi", "ja").associate {
            // PROVISIONAL (#68, 2026-10-24; hi and ja #172, 2026-11-10): Max has not
            // graded the Pocket languages yet. Replace with his grades, then drop this comment.
            "pocket-tts-$it" to QualityGrade.GOOD
        }
        assertEquals(expected, EngineCatalog.all.associate { it.name to it.quality })
        // Pocket and Kokoro fill the meter; Kitten is one below, VITS two.
        assertEquals(4, QualityGrade.EXCELLENT.meterFill)
        assertEquals(3, EngineCatalog.byName("kitten-direct-v0_8")!!.quality.meterFill)
        assertEquals(2, EngineCatalog.byName("vits-marmalade-v1")!!.quality.meterFill)
    }

    @Test
    fun theVitsEngineIsPackBasedAndMirrorsItsDefaultPack() {
        val vits = EngineCatalog.byName("vits-marmalade-v1")!!
        val defaultPack = VoicePackCatalog.byId(vits.defaultPackId!!)!!

        assertTrue("the VITS engine must be pack-based", vits.isPackBased)
        assertEquals("vits-marmalade-v1", defaultPack.engine)
        // The default pack is the released one (Jenny), so "install the engine"
        // fetches the user-visible voice — never a staged developer-only pack.
        assertEquals("en-jenny_dioco-medium", vits.defaultPackId)
        assertEquals(VoicePackCatalog.EN_JENNY_DIOCO_MEDIUM.archive, vits.archive)
        // The card's download/install sizes and the bytes the installer
        // actually fetches must be the default pack's, or the progress bar
        // lies and the sha check fails mid-install.
        assertEquals(defaultPack.archive, vits.archive)
        assertEquals(defaultPack.archive.sizeBytes, vits.downloadSizeBytes)
        assertEquals(defaultPack.installedSizeBytes, vits.installedSizeBytes)
        assertEquals(defaultPack.licenseNotice, vits.licenseNotice)
        // Every other engine is monolithic — a stray defaultPackId on one of
        // them would silently redirect its install to a packs/ subdirectory.
        assertEquals(
            listOf("vits-marmalade-v1"),
            EngineCatalog.all.filter { it.isPackBased }.map { it.name },
        )
    }

    @Test
    fun vitsLanguageCodesMatchItsReleasedPackCatalog() {
        // Same invariant as Kokoro's, but for a pack-based engine the card
        // advertises what an ordinary user can actually install — the RELEASED
        // packs: English (Jenny) and Mandarin (chaowen, #173); the staged packs'
        // other languages are reachable in developer mode, not on the card.
        val fromReleasedPacks = VoicePackCatalog.releasedForEngine("vits-marmalade-v1")
            .map { it.languageCode }
            .toSet()
        val fromDescriptor = EngineCatalog.byName("vits-marmalade-v1")!!.languageCodes
        assertEquals(fromReleasedPacks, fromDescriptor.toSet())
        assertEquals(setOf("en-GB", "zh-CN"), fromDescriptor.toSet())
        assertEquals(
            "no duplicate language codes on the VITS descriptor",
            fromDescriptor.size,
            fromDescriptor.toSet().size,
        )
    }

    @Test
    fun singleLanguageEnginesHaveExactlyOneCode() {
        // Kitten + Pocket are English-only; their card shows the language name,
        // not a count, so they must carry exactly one code.
        for (name in listOf("kitten-direct-v0_8", "pocket-tts-en-v2026_04")) {
            assertEquals(
                "$name should advertise exactly one language",
                1,
                EngineCatalog.byName(name)!!.languageCodes.size,
            )
        }
    }
}

