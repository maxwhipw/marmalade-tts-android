package app.marmalade.tts.perf

import app.marmalade.tts.data.PocketLanguages
import app.marmalade.tts.data.PocketVoiceCatalog
import app.marmalade.tts.data.RetiredKitten
import app.marmalade.tts.data.VitsVoiceCatalog
import app.marmalade.tts.install.EngineCatalog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Policy coverage for [EngineRecommender] (issue #19): English Pocket
 * wears the pill on phones that keep up with it and is the recommendation
 * everywhere, warned about on slow phones (#235: Kitten was the slow phones'
 * pick until then); every other engine is offered with a fit but never the
 * pill, and there is at most one pill.
 *
 * Pure logic with no injected collaborators, so these tests construct the
 * probe directly — no DataStore, no fake SettingsRepository (whose
 * un-overridden flows never emit and would hang a `combine` for 60 s).
 *
 * Boundaries are probed with an epsilon on either side rather than at the
 * exact threshold: predictions arrive via a floating-point multiply.
 */
class EngineRecommenderTest {

    private val pocket = PocketVoiceCatalog.ENGINE
    /** A modelled engine that never takes the pill: a Pocket language speaks no English. */
    private val pocketDe = PocketLanguages.GERMAN.engine
    private val vits = VitsVoiceCatalog.ENGINE

    private val fdroid = EngineCatalog.visibleTo(showDeveloper = false, flavor = "fdroid").map { it.name }
    private val play = EngineCatalog.visibleTo(showDeveloper = false, flavor = "play").map { it.name }

    private fun cost(engine: String) = EngineRecommender.REFERENCE_COST.getValue(engine)

    /** A measured probe whose predicted RTF for [engine] is [rtf]. */
    private fun probeFor(engine: String, rtf: Double, fastCores: Boolean = true): DeviceProbe {
        val costs = if (fastCores) EngineRecommender.REFERENCE_COST else EngineRecommender.FOREGROUND_COST
        return DeviceProbe(
            measuredKittenRtf = rtf / costs.getValue(engine),
            computeScore = EngineRecommender.ANCHOR_COMPUTE_SCORE,
            readerOnFastCores = fastCores,
        )
    }

    /** The reference phone (Pixel 6a) as the app measured it. */
    private val referencePhone = DeviceProbe(EngineRecommender.ANCHOR_PROBE_RTF, EngineRecommender.ANCHOR_COMPUTE_SCORE)

    /** A phone twice as fast as the reference. */
    private val fastPhone = DeviceProbe(EngineRecommender.ANCHOR_PROBE_RTF / 2, 20.0)

    /** A phone three times as slow as the reference. */
    private val slowPhone = DeviceProbe(EngineRecommender.ANCHOR_PROBE_RTF * 3, 3.4)

    private fun EngineRecommendation.pills() = fits.filterValues { it == EngineFit.RECOMMENDED }.keys

    // -- the flavors' builds ------------------------------------------------------

    /** A build that doesn't offer English Pocket: no English engine at all. */
    private val noPocket = fdroid - pocket

    @Test
    fun bothFlavorsOfferPocket() {
        // Issue #29 (Max, 2026-10-09): Pocket ships on Play too, so the two
        // builds take the same recommendation.
        assertTrue(pocket in fdroid)
        assertTrue(pocket in play)
        assertFalse(RetiredKitten.ENGINE in fdroid)
        assertFalse(RetiredKitten.ENGINE in play)
    }

    // -- F-Droid ---------------------------------------------------------------------

    @Test
    fun fdroidReferencePhoneRecommendsPocket() {
        val rec = EngineRecommender.recommend(referencePhone, fdroid)!!
        assertEquals(pocket, rec.recommended)
        assertEquals(EngineFit.RECOMMENDED, rec.fits[pocket])
        // #264: VITS isn't listed while its only released pack (Chaowen) is hidden; listed, it's fine.
        assertNull(rec.fits[vits])
        assertEquals(EngineFit.FINE, EngineRecommender.recommend(referencePhone, fdroid + vits)!!.fits[vits])
        assertEquals(setOf(pocket), rec.pills())
    }

    @Test
    fun fdroidFastPhoneStillRecommendsPocket() {
        val rec = EngineRecommender.recommend(fastPhone, fdroid)!!
        assertEquals(pocket, rec.recommended)
        // Pocket German is offered, plainly, however fast the phone.
        assertEquals(EngineFit.FINE, rec.fits[pocketDe])
        assertEquals(setOf(pocket), rec.pills())
    }

    @Test
    fun fdroidSlowPhoneStillRecommendsPocketAndWarnsOnTheHeavyEngines() {
        // #235: no lighter English engine is left to fall back to, so English
        // Pocket stays the pick, warned about, with no pill.
        val rec = EngineRecommender.recommend(slowPhone, fdroid)!!
        assertEquals(pocket, rec.recommended)
        assertEquals(EngineFit.MAY_BE_SLOW, rec.fits[pocket])
        assertEquals(EngineFit.MAY_BE_SLOW, rec.fits[pocketDe])
        assertEquals(EngineFit.FINE, EngineRecommender.recommend(slowPhone, fdroid + vits)!!.fits[vits])
        assertTrue(rec.pills().isEmpty())
    }

    @Test
    fun pocketTakesThePillExactlyUpToTheComfortLine() {
        val eps = 1e-6
        val under = EngineRecommender.recommend(probeFor(pocket, EngineRecommender.RECOMMENDED_MAX_RTF - eps), fdroid)!!
        assertEquals(pocket, under.recommended)
        assertEquals(EngineFit.RECOMMENDED, under.fits[pocket])
        val over = EngineRecommender.recommend(probeFor(pocket, EngineRecommender.RECOMMENDED_MAX_RTF + eps), fdroid)!!
        // Still the recommendation (the one English engine), without the pill.
        assertEquals(pocket, over.recommended)
        assertEquals(EngineFit.FINE, over.fits[pocket])
        assertTrue(over.pills().isEmpty())
    }

    @Test
    fun theComfortLineIsTheSpeedWarningsHeadroom() {
        // A recommended engine never shows the speed-up warning at 1.0x.
        assertEquals(SpeedPerfWarning.EFFECTIVE_RTF_THRESHOLD, EngineRecommender.RECOMMENDED_MAX_RTF, 0.0)
    }

    @Test
    fun mayBeSlowStartsPastTheFineLine() {
        val eps = 1e-6
        assertEquals(
            EngineFit.FINE,
            EngineRecommender.recommend(probeFor(pocketDe, EngineRecommender.FINE_MAX_RTF - eps), fdroid)!!.fits[pocketDe],
        )
        assertEquals(
            EngineFit.MAY_BE_SLOW,
            EngineRecommender.recommend(probeFor(pocketDe, EngineRecommender.FINE_MAX_RTF + eps), fdroid)!!.fits[pocketDe],
        )
    }

    // -- Play: the same as F-Droid ------------------------------------------------

    @Test
    fun playReferencePhoneRecommendsPocket() {
        // The Pixel 6a: Pocket (v27) predicted at 0.35, under the comfort line.
        val rec = EngineRecommender.recommend(referencePhone, play)!!
        assertEquals(pocket, rec.recommended)
        assertEquals(setOf(pocket), rec.pills())
        assertEquals(0.35, EngineRecommender.predictedRtf(pocket, referencePhone)!!, 0.005)
        assertEquals(EngineRecommender.recommend(referencePhone, fdroid), rec)
    }

    @Test
    fun playFastPhoneRecommendsPocket() {
        val rec = EngineRecommender.recommend(fastPhone, play)!!
        assertEquals(pocket, rec.recommended)
        assertEquals(EngineFit.FINE, rec.fits[pocketDe])
    }

    @Test
    fun playSlowPhoneStillRecommendsPocket() {
        val rec = EngineRecommender.recommend(slowPhone, play)!!
        assertEquals(pocket, rec.recommended)
        assertEquals(EngineFit.MAY_BE_SLOW, rec.fits[pocket])
        assertEquals(EngineFit.MAY_BE_SLOW, rec.fits[pocketDe])
    }

    // -- a build without English Pocket: no recommendation -------------------------

    @Test
    fun withoutPocketNoPhoneGetsARecommendation() {
        // The Pocket languages speak no English, and Kitten, English's other
        // engine, left in #235: without English Pocket there is nothing to
        // recommend, and callers fall back to the catalog's static flags.
        for (phone in listOf(fastPhone, referencePhone, slowPhone)) {
            assertNull(EngineRecommender.recommend(phone, noPocket))
        }
    }

    // -- Android 11 and older: no TopAppHold, the pre-#52 costs (#52 review) --------

    /** The reference phone's speed on Android 11 or older: the reader stays on the slower cores. */
    private val referenceOnOldAndroid = referencePhone.copy(readerOnFastCores = false)

    @Test
    fun theCostTableFollowsWhereTheReaderRuns() {
        assertEquals(EngineRecommender.REFERENCE_COST, EngineRecommender.costs(referencePhone))
        assertEquals(EngineRecommender.FOREGROUND_COST, EngineRecommender.costs(referenceOnOldAndroid))
        assertEquals(EngineRecommender.REFERENCE_COST.keys, EngineRecommender.FOREGROUND_COST.keys)
        for (engine in EngineRecommender.REFERENCE_COST.keys) {
            assertTrue(engine, EngineRecommender.FOREGROUND_COST.getValue(engine) > cost(engine))
        }
    }

    @Test
    fun predictedRtfOnBothSidesOfAndroid12() {
        assertEquals(0.35, EngineRecommender.predictedRtf(pocket, referencePhone)!!, 0.005)
        assertEquals(0.49, EngineRecommender.predictedRtf(pocket, referenceOnOldAndroid)!!, 0.005)
    }

    @Test
    fun theReferencePhoneOnOlderAndroidStillRecommendsPocket() {
        val rec = EngineRecommender.recommend(referenceOnOldAndroid, fdroid)!!
        assertEquals(pocket, rec.recommended)
        assertEquals(EngineFit.RECOMMENDED, rec.fits[pocket])
        assertNull(EngineRecommender.recommend(referenceOnOldAndroid, noPocket))
    }

    @Test
    fun pocketsComfortLineOnBothSidesOfAndroid12() {
        val eps = 1e-6
        for (fast in listOf(true, false)) {
            val line = EngineRecommender.RECOMMENDED_MAX_RTF
            assertEquals("fast=$fast", EngineFit.RECOMMENDED, fitOfPocket(probeFor(pocket, line - eps, fast)))
            assertEquals("fast=$fast", EngineFit.FINE, fitOfPocket(probeFor(pocket, line + eps, fast)))
        }
        // A phone 1.5x as slow as the reference: the pill on Android 12+
        // (0.53), none before (0.74). Twice as slow: none on Android 12+
        // (0.70) since #54 lowered the line to the speed warning's 0.6, and a
        // warning before (0.98). Kitten took the pill below the line until #235.
        val slower = DeviceProbe(EngineRecommender.ANCHOR_PROBE_RTF * 1.5, 5.0)
        assertEquals(EngineFit.RECOMMENDED, fitOfPocket(slower))
        assertEquals(EngineFit.FINE, fitOfPocket(slower.copy(readerOnFastCores = false)))
        val twiceAsSlow = DeviceProbe(EngineRecommender.ANCHOR_PROBE_RTF * 2, 5.0)
        assertEquals(EngineFit.FINE, fitOfPocket(twiceAsSlow))
        assertEquals(EngineFit.MAY_BE_SLOW, fitOfPocket(twiceAsSlow.copy(readerOnFastCores = false)))
    }

    /** English Pocket's fit on [probe], and a check that it's the recommendation whatever the fit. */
    private fun fitOfPocket(probe: DeviceProbe): EngineFit? {
        val rec = EngineRecommender.recommend(probe, fdroid)!!
        assertEquals(pocket, rec.recommended)
        return rec.fits[pocket]
    }

    // -- invariants -------------------------------------------------------------

    @Test
    fun theSlowestPhoneStillGetsPocketWithAWarning() {
        // Kitten was never warned about and took this phone until #235.
        val rec = EngineRecommender.recommend(DeviceProbe(4.0, null), fdroid)!!
        assertEquals(pocket, rec.recommended)
        assertEquals(EngineFit.MAY_BE_SLOW, rec.fits[pocket])
        assertTrue(rec.pills().isEmpty())
    }

    @Test
    fun everyOfferedModelledEngineGetsAFit() {
        val rec = EngineRecommender.recommend(referencePhone, fdroid)!!
        for (engine in (listOf(pocket, vits) + PocketLanguages.engineNames).filter { it in fdroid }) {
            assertTrue("$engine has no fit", engine in rec.fits)
        }
    }

    @Test
    fun predictionsScaleTheReferenceCosts() {
        for ((engine, cost) in EngineRecommender.REFERENCE_COST) {
            assertEquals(
                EngineRecommender.ANCHOR_PROBE_RTF * cost,
                EngineRecommender.predictedRtf(engine, referencePhone)!!,
                1e-9,
            )
        }
        for ((engine, cost) in EngineRecommender.FOREGROUND_COST) {
            assertEquals(
                EngineRecommender.ANCHOR_PROBE_RTF * cost,
                EngineRecommender.predictedRtf(engine, referenceOnOldAndroid)!!,
                1e-9,
            )
        }
        assertNull(EngineRecommender.predictedRtf("no-such-engine", referencePhone))
    }

    @Test
    fun theEnginesRankAsMeasured() {
        // #18 / #52, Pixel 6a: VITS (Jenny) faster than Pocket. Kitten sat
        // between them until #235; its probe stays the unit, its row is gone.
        assertTrue(cost(vits) < cost(pocket))
        assertFalse(RetiredKitten.ENGINE in EngineRecommender.REFERENCE_COST)
        assertFalse(RetiredKitten.ENGINE in EngineRecommender.FOREGROUND_COST)
    }

    // -- Tier 1 (no measurement) ------------------------------------------------

    @Test
    fun tier1AtTheAnchorScoreIsTheAnchorPlusConservatism() {
        assertEquals(
            EngineRecommender.ANCHOR_PROBE_RTF * EngineRecommender.TIER1_CONSERVATISM,
            EngineRecommender.probeKittenRtf(DeviceProbe(null, EngineRecommender.ANCHOR_COMPUTE_SCORE))!!,
            1e-9,
        )
    }

    @Test
    fun tier1IsInverselyProportionalToScore() {
        val full = EngineRecommender.probeKittenRtf(DeviceProbe(null, EngineRecommender.ANCHOR_COMPUTE_SCORE))!!
        val half = EngineRecommender.probeKittenRtf(DeviceProbe(null, EngineRecommender.ANCHOR_COMPUTE_SCORE / 2))!!
        assertEquals(2.0, half / full, 1e-9)
    }

    @Test
    fun aMeasurementBeatsTheScore() {
        assertEquals(0.5, EngineRecommender.probeKittenRtf(DeviceProbe(0.5, 1000.0))!!, 0.0)
    }

    @Test
    fun noSignalMeansNoRecommendation() {
        assertNull(EngineRecommender.recommend(DeviceProbe(null, null), fdroid))
        assertNull(EngineRecommender.recommend(DeviceProbe(null, 0.0), fdroid))
        assertNull(EngineRecommender.recommend(DeviceProbe(null, -1.0), fdroid))
        assertNull(EngineRecommender.predictedRtf(pocket, DeviceProbe(null, null)))
    }
}
