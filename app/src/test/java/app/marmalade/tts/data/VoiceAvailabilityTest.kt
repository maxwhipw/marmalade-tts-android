package app.marmalade.tts.data

import app.marmalade.tts.data.db.VoiceMeta
import app.marmalade.tts.install.VoicePackCatalog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The per-pack voice filter — the rule that had to exist before VITS Marmalade
 * could leave developer-only.
 *
 * The bug it replaces: the engine verifies as installed the moment ANY of its
 * per-language packs is on disk, so an engine-level filter listed all 26
 * voices after a single 18 MB download, and picking an absent one failed at
 * synthesis with `EngineNotInstalledException`. Every case below is one shape
 * of that mistake.
 */
class VoiceAvailabilityTest {

    private val vits = VitsVoiceCatalog.ENGINE

    private fun vitsRow(voiceKey: String) = VitsVoiceCatalog.voices
        .first { it.id == VitsVoiceCatalog.voiceId(voiceKey) }

    private fun row(engine: String, id: String) = VoiceMeta(
        id = id,
        engine = engine,
        displayName = "test",
        languageCode = "en-US",
        sampleRate = 24_000,
        gender = null,
    )

    @Test
    fun aVitsVoiceNeedsItsOwnPackNotJustItsEngine() {
        val assets = InstalledVoiceAssets(
            engines = setOf(vits),
            packs = setOf("uk-lada-x_low"),
        )
        assertTrue(isVoiceAvailable(vitsRow("uk-lada-x_low"), assets))
        // Same engine, different pack, not downloaded → not offered.
        assertFalse(isVoiceAvailable(vitsRow("sv-nst-medium"), assets))
        assertFalse(isVoiceAvailable(vitsRow("kk-issai-high#1"), assets))
    }

    @Test
    fun everySpeakerOfAnInstalledMultiSpeakerPackIsAvailable() {
        // One checkpoint, six speakers: installing the pack must light up all
        // six rows, not just the first.
        val assets = InstalledVoiceAssets(engines = setOf(vits), packs = setOf("kk-issai-high"))
        val kazakh = VoicePackCatalog.KK_ISSAI_HIGH.voices
        assertEquals(6, kazakh.size)
        for (voice in kazakh) {
            assertTrue(voice.voiceKey, isVoiceAvailable(vitsRow(voice.voiceKey), assets))
        }
    }

    @Test
    fun noPacksMeansNoVitsVoicesAtAll() {
        val assets = InstalledVoiceAssets(engines = setOf(vits), packs = emptySet())
        assertTrue(VitsVoiceCatalog.voices.none { isVoiceAvailable(it, assets) })
    }

    @Test
    fun anUninstalledEngineHidesItsVoicesEvenWithAPackOnDisk() {
        // Belt and braces: a leftover pack directory under an engine whose own
        // layout check fails must not resurrect its voices.
        val assets = InstalledVoiceAssets(engines = emptySet(), packs = setOf("uk-lada-x_low"))
        assertFalse(isVoiceAvailable(vitsRow("uk-lada-x_low"), assets))
    }

    @Test
    fun aNonPackEngineIsStillFilteredByEngineAlone() {
        // The per-pack rule must not leak onto Kitten/cloud rows, whose
        // voices all arrive in one bundle (or none at all).
        val assets = InstalledVoiceAssets(engines = setOf("kitten-direct-v0_8"))
        assertTrue(isVoiceAvailable(row("kitten-direct-v0_8", "kitten-direct-v0_8:Bella"), assets))
        val cloud = CloudApiVoiceCatalog.ENGINE
        assertFalse(isVoiceAvailable(row(cloud, "$cloud:venice:tts-kokoro:af_heart"), assets))
    }

    @Test
    fun aVitsRowWithNoParseablePackIsTreatedAsUnavailable() {
        // Nothing can route this row, so listing it would only buy the user a
        // synthesis failure.
        val assets = InstalledVoiceAssets(engines = setOf(vits), packs = setOf("uk-lada-x_low"))
        assertFalse(isVoiceAvailable(row(vits, vits), assets))
        assertFalse(isVoiceAvailable(row(vits, "$vits:"), assets))
        assertFalse(isVoiceAvailable(row(vits, "totally-wrong"), assets))
    }

    @Test
    fun filterAvailableKeepsOrderAndDropsTheRest() {
        val assets = InstalledVoiceAssets(engines = setOf(vits), packs = setOf("is-salka-medium"))
        val kept = VitsVoiceCatalog.voices.filterAvailable(assets)
        assertEquals(listOf(VitsVoiceCatalog.voiceId("is-salka-medium")), kept.map { it.id })
    }

    @Test
    fun packIdOfParsesTheVoiceIdAndRejectsOtherEngines() {
        assertEquals("uk-lada-x_low", VitsVoiceCatalog.packIdOf("$vits:uk-lada-x_low"))
        assertEquals("kk-issai-high", VitsVoiceCatalog.packIdOf("$vits:kk-issai-high#5"))
        // Parsed, not looked up: a pack this build no longer ships still yields
        // its id (and then reads as "not installed"), rather than null, which
        // would be indistinguishable from a malformed id.
        assertEquals("zz-retired-pack", VitsVoiceCatalog.packIdOf("$vits:zz-retired-pack#2"))
        assertNull(VitsVoiceCatalog.packIdOf("kitten-direct-v0_8:Bella"))
        assertNull(VitsVoiceCatalog.packIdOf(vits))
        assertNull(VitsVoiceCatalog.packIdOf("$vits:"))
        assertNull(VitsVoiceCatalog.packIdOf("$vits:#3"))
    }

    @Test
    fun anUninstalledUnreleasedPackCanNeverReachAnOrdinaryUser() {
        // The store-safety invariant (Max, 2026-09-22): a staged-but-unreleased
        // pack that isn't on disk must be unreachable two ways over for a non-
        // developer — it fails the availability check (not installed) AND the
        // release check. Only Jenny and chaowen are released, so every other
        // pack's voices are gated even before the disk probe runs.
        val nothing = InstalledVoiceAssets(engines = setOf(vits), packs = emptySet())
        for (voice in VitsVoiceCatalog.voices) {
            assertFalse("${voice.id} must be unavailable while uninstalled", isVoiceAvailable(voice, nothing))
        }
        // The released flag alone (independent of install state) exposes only
        // Jenny and chaowen; every staged pack's voices read as unreleased.
        val releasedIds = setOf("en-jenny_dioco-medium", "zh-chaowen-medium").map(VitsVoiceCatalog::voiceId)
        for (voice in VitsVoiceCatalog.voices) {
            val expectReleased = voice.id in releasedIds
            assertEquals("${voice.id} released", expectReleased, isVoiceReleased(voice))
        }
    }

    @Test
    fun nonVitsVoicesAreAlwaysReleased() {
        // The release gate is VITS-only: a Pocket/Kitten row has no pack, so it
        // must never be filtered by it.
        val pocket = PocketVoiceCatalog.ENGINE
        assertTrue(isVoiceReleased(row(pocket, "$pocket:javert")))
        assertTrue(isVoiceReleased(row("kitten-direct-v0_8", "kitten-direct-v0_8:Bella")))
    }

    @Test
    fun packVoiceOfResolvesTheCatalogEntryBehindARoomRow() {
        // How a picker row reaches the pack's quality grade.
        val iseke = VitsVoiceCatalog.packVoiceOf("$vits:kk-issai-high#1")!!
        assertEquals("Iseke (Kazakh)", iseke.displayName)
        assertEquals(VoicePackCatalog.KK_ISSAI_HIGH.quality, iseke.quality)
        // Unknown speaker / unknown pack / other engine resolve to nothing
        // rather than to a neighbouring speaker.
        assertNull(VitsVoiceCatalog.packVoiceOf("$vits:kk-issai-high#9"))
        assertNull(VitsVoiceCatalog.packVoiceOf("$vits:zz-retired-pack"))
        assertNull(VitsVoiceCatalog.packVoiceOf("kitten-direct-v0_8:Bella"))
    }

    @Test
    fun pickableVoicesGatesDeveloperEnginesAndUnreleasedPacksOnDeveloperMode() {
        // One rule for all three pickers (full-screen picker, alias editor,
        // onboarding): a diagnostic engine left installed and a staged VITS
        // pack are visible only in developer mode; a voice not on disk never is.
        val dev = PocketDevVoiceCatalog.ENGINE
        val devVoice = row(dev, "$dev:alba")
        val kitten = row("kitten-direct-v0_8", "kitten-direct-v0_8:Bella")
        val jenny = vitsRow("en-jenny_dioco-medium")
        val staged = vitsRow("uk-lada-x_low")
        val absent = vitsRow("sv-nst-medium")
        val assets = InstalledVoiceAssets(
            engines = setOf(dev, "kitten-direct-v0_8", vits),
            packs = setOf("en-jenny_dioco-medium", "uk-lada-x_low"),
        )
        val all = listOf(devVoice, kitten, jenny, staged, absent)

        assertEquals(
            listOf(kitten, jenny),
            all.pickableVoices(assets, showDeveloper = false, flavor = "fdroid"),
        )
        assertEquals(
            listOf(devVoice, kitten, jenny, staged),
            all.pickableVoices(assets, showDeveloper = true, flavor = "fdroid"),
        )
    }

    @Test
    fun playNeverOffersADeveloperEngineEvenWithDeveloperModeStored() {
        // A developer-mode flag carried over from F-Droid data must not make
        // a leftover diagnostic engine pickable on Play, where the toggle to
        // turn it off is hidden.
        val dev = PocketDevVoiceCatalog.ENGINE
        val devVoice = row(dev, "$dev:alba")
        val kitten = row("kitten-direct-v0_8", "kitten-direct-v0_8:Bella")
        val assets = InstalledVoiceAssets(engines = setOf(dev, "kitten-direct-v0_8"), packs = emptySet())

        assertEquals(
            listOf(kitten),
            listOf(devVoice, kitten).pickableVoices(assets, showDeveloper = true, flavor = "play"),
        )
    }

    @Test
    fun playNeverOffersAnUnreleasedPackEvenInDeveloperMode() {
        // L8 (Max, 2026-09-26): the Play build lists only what its store
        // listing covers — a staged pack left on disk stays out of the picker
        // there whatever the developer setting says.
        val kitten = row("kitten-direct-v0_8", "kitten-direct-v0_8:Bella")
        val jenny = vitsRow("en-jenny_dioco-medium")
        val staged = vitsRow("uk-lada-x_low")
        val assets = InstalledVoiceAssets(
            engines = setOf("kitten-direct-v0_8", vits),
            packs = setOf("en-jenny_dioco-medium", "uk-lada-x_low"),
        )
        val all = listOf(kitten, jenny, staged)

        for (showDeveloper in listOf(false, true)) {
            assertEquals(
                listOf(kitten, jenny),
                all.pickableVoices(assets, showDeveloper, flavor = "play"),
            )
        }
    }

    @Test
    fun playOffersPocketsVoicesButNeverAnFdroidOnlyEnginesVoices() {
        // Pocket ships on both flavors (issue #29). Its developer twin is
        // fdroidOnly: hidden from every user-facing list on Play, developer
        // mode or not, including voices left on disk by carried-over
        // F-Droid data.
        val pocket = PocketVoiceCatalog.ENGINE
        val pocketDev = PocketDevVoiceCatalog.ENGINE
        val pocketVoice = row(pocket, "$pocket:javert")
        val devVoice = row(pocketDev, "$pocketDev:javert")
        val kitten = row("kitten-direct-v0_8", "kitten-direct-v0_8:Bella")
        val assets = InstalledVoiceAssets(
            engines = setOf(pocket, pocketDev, "kitten-direct-v0_8"),
            packs = emptySet(),
        )
        val all = listOf(pocketVoice, devVoice, kitten)

        for (showDeveloper in listOf(false, true)) {
            assertEquals(
                listOf(pocketVoice, kitten),
                all.pickableVoices(assets, showDeveloper, flavor = "play"),
            )
        }
        assertEquals(listOf(pocketVoice, kitten), all.pickableVoices(assets, showDeveloper = false, flavor = "fdroid"))
        assertEquals(all, all.pickableVoices(assets, showDeveloper = true, flavor = "fdroid"))
    }

    // -- Pocket rows Room still holds after an upgrade ------------------------

    @Test
    fun aRetiredOrWithdrawnPocketRowIsNotOfferedEvenWithItsFilesOnDisk() {
        // The in-app twin of #180: on the first start after an upgrade the
        // pickers can read Room before start-up's migration and prune ran.
        val pocket = PocketVoiceCatalog.ENGINE
        val ja = PocketLanguages.JAPANESE.engine
        val retired = PocketVoiceCatalog.voiceId("marius")
        assertTrue(retired in allRetirements)
        val withdrawn = "$pocket:withdrawn"
        val jaWithdrawn = "$ja:withdrawn"
        val assets = InstalledVoiceAssets(
            engines = setOf(pocket, ja),
            pocketVoices = setOf("alba", "marius", "withdrawn"),
            pocketLanguageVoices = mapOf(ja to setOf("kurage", "withdrawn")),
        )
        assertFalse(isVoiceAvailable(row(pocket, retired), assets))
        assertFalse(isVoiceAvailable(row(pocket, withdrawn), assets))
        assertFalse(isVoiceAvailable(row(ja, jaWithdrawn), assets))
        assertTrue(isVoiceAvailable(row(pocket, PocketVoiceCatalog.voiceId("alba")), assets))
        assertTrue(isVoiceAvailable(row(ja, "$ja:kurage"), assets))
    }

    @Test
    fun theDeveloperTwinsOwnVoicesFollowItsEngine() {
        // The twin isn't one of the Pocket engines judged per file, so its
        // rows never meet the catalog check above.
        val dev = PocketDevVoiceCatalog.ENGINE
        val assets = InstalledVoiceAssets(engines = setOf(dev), pocketVoices = emptySet())
        assertTrue(PocketDevVoiceCatalog.voices.isNotEmpty())
        for (voice in PocketDevVoiceCatalog.voices) assertTrue(voice.id, isVoiceAvailable(voice, assets))
        assertFalse(isVoiceAvailable(PocketDevVoiceCatalog.voices.first(), InstalledVoiceAssets()))
    }
}
