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

    // The two packs #235 left: Ukrainian (three speakers, developer-only) and
    // Chaowen (one speaker, released), both hidden in 1.4.0 (#264, #307).
    private val uk = VoicePackCatalog.UK_UKRAINIAN_TTS_MEDIUM.id
    private val zh = VoicePackCatalog.ZH_CHAOWEN_MEDIUM.id

    /** A non-pack, non-developer engine's row: Pocket German, read by engine alone when no voice files were probed. */
    private val de = PocketLanguages.GERMAN.engine
    private val german = row(de, "$de:thorsten")

    @Test
    fun aVitsVoiceNeedsItsOwnPackNotJustItsEngine() {
        val assets = InstalledVoiceAssets(
            engines = setOf(vits),
            packs = setOf(uk),
        )
        assertTrue(isVoiceAvailable(vitsRow("$uk#0"), assets))
        // Same engine, different pack, not downloaded → not offered.
        assertFalse(isVoiceAvailable(vitsRow(zh), assets))
    }

    @Test
    fun everySpeakerOfAnInstalledMultiSpeakerPackIsAvailable() {
        // One checkpoint, three speakers: installing the pack must light up
        // all three rows, not just the first.
        val assets = InstalledVoiceAssets(engines = setOf(vits), packs = setOf(uk))
        val ukrainian = VoicePackCatalog.UK_UKRAINIAN_TTS_MEDIUM.voices
        assertEquals(3, ukrainian.size)
        for (voice in ukrainian) {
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
        val assets = InstalledVoiceAssets(engines = emptySet(), packs = setOf(zh))
        assertFalse(isVoiceAvailable(vitsRow(zh), assets))
    }

    @Test
    fun aNonPackEngineIsStillFilteredByEngineAlone() {
        // The per-pack rule must not leak onto Pocket language/cloud rows,
        // whose voices all arrive in one bundle (or none at all).
        val assets = InstalledVoiceAssets(engines = setOf(de))
        assertTrue(isVoiceAvailable(german, assets))
        val cloud = CloudApiVoiceCatalog.ENGINE
        assertFalse(isVoiceAvailable(row(cloud, "$cloud:venice:tts-kokoro:af_heart"), assets))
    }

    @Test
    fun aVitsRowWithNoParseablePackIsTreatedAsUnavailable() {
        // Nothing can route this row, so listing it would only buy the user a
        // synthesis failure.
        val assets = InstalledVoiceAssets(engines = setOf(vits), packs = setOf(zh))
        assertFalse(isVoiceAvailable(row(vits, vits), assets))
        assertFalse(isVoiceAvailable(row(vits, "$vits:"), assets))
        assertFalse(isVoiceAvailable(row(vits, "totally-wrong"), assets))
    }

    @Test
    fun filterAvailableKeepsOrderAndDropsTheRest() {
        val assets = InstalledVoiceAssets(engines = setOf(vits), packs = setOf(uk))
        val kept = VitsVoiceCatalog.voices.filterAvailable(assets)
        assertEquals((0..2).map { VitsVoiceCatalog.voiceId("$uk#$it") }, kept.map { it.id })
    }

    @Test
    fun packIdOfParsesTheVoiceIdAndRejectsOtherEngines() {
        assertEquals(zh, VitsVoiceCatalog.packIdOf("$vits:$zh"))
        assertEquals(uk, VitsVoiceCatalog.packIdOf("$vits:$uk#2"))
        // Parsed, not looked up: a pack this build no longer ships still yields
        // its id (and then reads as "not installed"), rather than null, which
        // would be indistinguishable from a malformed id.
        assertEquals("kk-issai-high", VitsVoiceCatalog.packIdOf("$vits:kk-issai-high#5"))
        assertNull(VitsVoiceCatalog.packIdOf(PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID))
        assertNull(VitsVoiceCatalog.packIdOf(vits))
        assertNull(VitsVoiceCatalog.packIdOf("$vits:"))
        assertNull(VitsVoiceCatalog.packIdOf("$vits:#3"))
    }

    @Test
    fun anUninstalledUnreleasedPackCanNeverReachAnOrdinaryUser() {
        // The store-safety invariant (Max, 2026-09-22): a staged-but-unreleased
        // pack that isn't on disk must be unreachable two ways over for a non-
        // developer — it fails the availability check (not installed) AND the
        // release check. Only Chaowen is released (Jenny was too, until #235),
        // so every other pack's voices are gated even before the disk probe runs.
        val nothing = InstalledVoiceAssets(engines = setOf(vits), packs = emptySet())
        for (voice in VitsVoiceCatalog.voices) {
            assertFalse("${voice.id} must be unavailable while uninstalled", isVoiceAvailable(voice, nothing))
        }
        // The released flag alone (independent of install state) exposes only
        // Chaowen; every staged pack's voices read as unreleased.
        val releasedIds = setOf(VitsVoiceCatalog.voiceId(zh))
        for (voice in VitsVoiceCatalog.voices) {
            val expectReleased = voice.id in releasedIds
            assertEquals("${voice.id} released", expectReleased, isVoiceReleased(voice))
        }
    }

    @Test
    fun nonVitsVoicesAreAlwaysReleased() {
        // The release gate is VITS-only: a Pocket row has no pack, so it
        // must never be filtered by it.
        val pocket = PocketVoiceCatalog.ENGINE
        assertTrue(isVoiceReleased(row(pocket, "$pocket:javert")))
        assertTrue(isVoiceReleased(german))
    }

    @Test
    fun packVoiceOfResolvesTheCatalogEntryBehindARoomRow() {
        // How a picker row reaches the pack's quality grade.
        val mykyta = VitsVoiceCatalog.packVoiceOf("$vits:$uk#1")!!
        assertEquals("Mykyta (Ukrainian)", mykyta.displayName)
        assertEquals(VoicePackCatalog.UK_UKRAINIAN_TTS_MEDIUM.quality, mykyta.quality)
        // Unknown speaker / unknown pack / other engine resolve to nothing
        // rather than to a neighbouring speaker.
        assertNull(VitsVoiceCatalog.packVoiceOf("$vits:$uk#9"))
        assertNull(VitsVoiceCatalog.packVoiceOf("$vits:zz-retired-pack"))
        assertNull(VitsVoiceCatalog.packVoiceOf("$vits:${VitsVoiceCatalog.JENNY_PACK_ID}"))
        assertNull(VitsVoiceCatalog.packVoiceOf(PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID))
    }

    @Test
    fun pickableVoicesGatesDeveloperEnginesAndUnreleasedPacksOnDeveloperMode() {
        // One rule for all three pickers (full-screen picker, alias editor,
        // onboarding): a diagnostic engine left installed and a staged VITS
        // pack are visible only in developer mode; a voice not on disk never is.
        val dev = SmallPocket.ENGINE
        val devVoice = row(dev, SmallPocket.voiceId("alba"))
        val chaowen = vitsRow(zh)
        val staged = vitsRow("$uk#0")
        val assets = InstalledVoiceAssets(
            engines = setOf(dev, de, vits),
            packs = setOf(zh, uk),
        )
        val all = listOf(devVoice, german, chaowen, staged)

        // Chaowen, the released pack, is hidden with Chinese for now (#264), and the staged
        // Ukrainian pack with Ukrainian (#307): never pickable, developer mode included.
        assertEquals(
            listOf(german),
            all.pickableVoices(assets, showDeveloper = false, flavor = "fdroid"),
        )
        assertEquals(
            listOf(devVoice, german),
            all.pickableVoices(assets, showDeveloper = true, flavor = "fdroid"),
        )
        // Neither pack on disk: neither pack's voices, developer mode or not.
        val noPacks = assets.copy(packs = emptySet())
        assertEquals(listOf(devVoice, german), all.pickableVoices(noPacks, showDeveloper = true, flavor = "fdroid"))
    }

    @Test
    fun playNeverOffersADeveloperEngineEvenWithDeveloperModeStored() {
        // A developer-mode flag carried over from F-Droid data must not make
        // a leftover diagnostic engine pickable on Play, where the toggle to
        // turn it off is hidden.
        val dev = SmallPocket.ENGINE
        val devVoice = row(dev, SmallPocket.voiceId("alba"))
        val assets = InstalledVoiceAssets(engines = setOf(dev, de), packs = emptySet())

        assertEquals(
            listOf(german),
            listOf(devVoice, german).pickableVoices(assets, showDeveloper = true, flavor = "play"),
        )
    }

    @Test
    fun playNeverOffersAnUnreleasedPackEvenInDeveloperMode() {
        // L8 (Max, 2026-09-26): the Play build lists only what its store
        // listing covers — a staged pack left on disk stays out of the picker
        // there whatever the developer setting says.
        val chaowen = vitsRow(zh)
        val staged = vitsRow("$uk#0")
        val assets = InstalledVoiceAssets(
            engines = setOf(de, vits),
            packs = setOf(zh, uk),
        )
        val all = listOf(german, chaowen, staged)

        for (showDeveloper in listOf(false, true)) {
            assertEquals(
                listOf(german), // Chaowen is hidden for now (#264)
                all.pickableVoices(assets, showDeveloper, flavor = "play"),
            )
        }
    }

    @Test
    fun playOffersPocketsVoicesButNeverAnFdroidOnlyEnginesVoices() {
        // Pocket ships on both flavors (issue #29). Small Pocket is
        // fdroidOnly: hidden from every user-facing list on Play, developer
        // mode or not, including voices left on disk by carried-over
        // F-Droid data.
        val pocket = PocketVoiceCatalog.ENGINE
        val pocketDev = SmallPocket.ENGINE
        val pocketVoice = row(pocket, "$pocket:ramone")
        val devVoice = row(pocketDev, SmallPocket.voiceId("ramone"))
        val assets = InstalledVoiceAssets(
            engines = setOf(pocket, pocketDev, de),
            packs = emptySet(),
            pocketVoices = setOf("ramone"),
        )
        val all = listOf(pocketVoice, devVoice, german)

        for (showDeveloper in listOf(false, true)) {
            assertEquals(
                listOf(pocketVoice, german),
                all.pickableVoices(assets, showDeveloper, flavor = "play"),
            )
        }
        assertEquals(listOf(pocketVoice, german), all.pickableVoices(assets, showDeveloper = false, flavor = "fdroid"))
        assertEquals(all, all.pickableVoices(assets, showDeveloper = true, flavor = "fdroid"))
    }

    @Test
    fun aGraceUsersKeptVoicesAreNeverPickable() {
        // #266/#274: a screen-reader grace user's Kitten, Kokoro (Siwis) and
        // Kokoro German voices keep speaking, but no picker offers them, even
        // with their engines on disk and developer mode on. #278 changed only
        // how an already-kept voice is named.
        val graceVoices = KittenDirectVoiceCatalog.voices + KokoroDirectVoiceCatalog.voices + KokoroGermanVoiceCatalog.voices
        val assets = InstalledVoiceAssets(engines = ScreenReaderGrace.enginesFor(siwisCleared = true).toSet() + de, packs = emptySet())
        for (flavor in listOf("fdroid", "play")) {
            for (showDeveloper in listOf(false, true)) {
                assertEquals(listOf(german), (graceVoices + german).pickableVoices(assets, showDeveloper, flavor))
            }
        }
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
    fun smallPocketsVoicesFollowItsEngine() {
        // Small Pocket isn't one of the Pocket engines judged per file (its
        // voices are the APK's latents), so its rows never meet the catalog
        // check above.
        val dev = SmallPocket.ENGINE
        val assets = InstalledVoiceAssets(engines = setOf(dev), pocketVoices = emptySet())
        assertTrue(SmallPocket.voices.isNotEmpty())
        for (voice in SmallPocket.voices) assertTrue(voice.id, isVoiceAvailable(voice, assets))
        assertFalse(isVoiceAvailable(SmallPocket.voices.first(), InstalledVoiceAssets()))
    }
}
