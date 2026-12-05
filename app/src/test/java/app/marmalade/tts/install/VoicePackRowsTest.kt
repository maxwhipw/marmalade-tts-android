package app.marmalade.tts.install

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The pack-management list's derivation rules: grouping, per-row action and
 * progress, and the aggregate counts the engine card shows.
 *
 * Pure logic with sharp edges, which is why it's tested here rather than
 * through the UI: the action mapping decides whether a mid-download row offers
 * a second "Install" button, and the summary decides whether the engine card
 * claims packs the user hasn't got.
 */
class VoicePackRowsTest {

    private val engine = VoicePackCatalog.VITS_MARMALADE_ENGINE

    private val uk = VoicePackCatalog.UK_UKRAINIAN_TTS_MEDIUM
    private val chaowen = VoicePackCatalog.ZH_CHAOWEN_MEDIUM

    /**
     * Packs to drive the grouping and counts with: no list shows a pack in 2.0.0 (Chinese, #264, and
     * Ukrainian, #307, are hidden), so the logic is pinned on an explicit list, a second Ukrainian
     * pack included.
     */
    private val staged = listOf(uk, chaowen, uk.copy(id = "uk-second"))

    @Test
    fun noListShowsAPackIn140() {
        assertEquals(emptyList<VoicePackLanguageGroup>(), voicePackGroups(engine, emptyMap(), includeUnreleased = true))
        assertEquals(VoicePackSummary(0, 0, 0), voicePackSummary(engine, emptyMap(), includeUnreleased = true))
    }

    @Test
    fun packsAreGroupedByLanguageInCatalogOrder() {
        val groups = voicePackGroups(staged, emptyMap())
        // Languages in first-appearance order, each language's packs together.
        assertEquals(listOf("uk-UA", "zh-CN"), groups.map { it.languageCode })
        assertEquals(listOf(uk.id, "uk-second"), groups.first().rows.map { it.pack.id })
        assertEquals(staged.map { it.id }.sorted(), groups.flatMap { group -> group.rows.map { it.pack.id } }.sorted())
    }

    @Test
    fun aGroupCountsTheVoicesOfEveryPackBeneathIt() {
        val groups = voicePackGroups(staged, emptyMap())
        // Two packs of three speakers each.
        assertEquals(6, groups.first { it.languageCode == "uk-UA" }.voiceCount)
        assertEquals(1, groups.first { it.languageCode == "zh-CN" }.voiceCount)
    }

    @Test
    fun anUnprobedPackReadsAsNotInstalledRatherThanDisappearing() {
        // The section must draw its full list before the disk probe finishes —
        // an empty map is "we haven't looked yet", not "nothing exists".
        val rows = voicePackGroups(staged, emptyMap()).flatMap { it.rows }
        assertEquals(staged.size, rows.size)
        for (row in rows) {
            assertEquals(InstallState.NotInstalled, row.state)
            assertEquals(VoicePackAction.INSTALL, row.action)
            assertFalse(row.isUsable)
        }
    }

    @Test
    fun ordinaryUsersSeeOnlyTheReleasedPacks() {
        // The v1.1 release gate (Max, 2026-09-22): with developer mode off the
        // pack section shows exactly the released packs — chaowen (#173; Jenny
        // (Dioco) too until #235), hidden with Chinese for now (#264), so none.
        val groups = voicePackGroups(engine, emptyMap())
        assertEquals(emptyList<String>(), groups.flatMap { it.rows }.map { it.pack.id })
    }

    @Test
    fun eachStateMapsToExactlyOneAction() {
        val pack = VoicePackCatalog.UK_UKRAINIAN_TTS_MEDIUM
        assertEquals(
            VoicePackAction.INSTALL,
            VoicePackRow(pack, InstallState.NotInstalled).action,
        )
        assertEquals(
            VoicePackAction.UNINSTALL,
            VoicePackRow(pack, InstallState.Installed).action,
        )
        assertEquals(
            VoicePackAction.RETRY,
            VoicePackRow(pack, InstallState.Failed("no network")).action,
        )
        assertEquals(
            VoicePackAction.REINSTALL,
            VoicePackRow(pack, InstallState.Corrupt).action,
        )
        assertEquals(
            VoicePackAction.UPDATE,
            VoicePackRow(pack, InstallState.Outdated(null, "abc")).action,
        )
        // In-flight rows offer NO action — a second tap would start a
        // concurrent install of the same pack.
        assertNull(VoicePackRow(pack, InstallState.Downloading(1L, 2L, "")).action)
        assertNull(VoicePackRow(pack, InstallState.Extracting(1L, 2L)).action)
    }

    @Test
    fun busyAndUsableReadTheStateTheWayTheUiNeeds() {
        val pack = VoicePackCatalog.UK_UKRAINIAN_TTS_MEDIUM
        assertTrue(VoicePackRow(pack, InstallState.Downloading(0L, 0L, "")).isBusy)
        assertTrue(VoicePackRow(pack, InstallState.Extracting(0L, 1L)).isBusy)
        assertFalse(VoicePackRow(pack, InstallState.Installed).isBusy)

        assertTrue(VoicePackRow(pack, InstallState.Installed).isUsable)
        // Outdated = a newer archive was published, not a broken install. The
        // voices still speak, so they must not vanish from the picker.
        assertTrue(VoicePackRow(pack, InstallState.Outdated(null, "abc")).isUsable)
        assertFalse(VoicePackRow(pack, InstallState.Corrupt).isUsable)
        assertFalse(VoicePackRow(pack, InstallState.Failed("boom")).isUsable)
    }

    @Test
    fun progressIsAFractionWhileBusyAndNullWhenTheTotalIsUnknown() {
        val pack = VoicePackCatalog.UK_UKRAINIAN_TTS_MEDIUM
        assertEquals(
            0.5f,
            VoicePackRow(pack, InstallState.Downloading(50L, 100L, "")).progress!!,
            1e-6f,
        )
        assertEquals(
            0.25f,
            VoicePackRow(pack, InstallState.Extracting(25L, 100L)).progress!!,
            1e-6f,
        )
        // A 0-byte total would divide by zero; null tells the UI to draw an
        // indeterminate bar rather than a stalled 0%.
        assertNull(VoicePackRow(pack, InstallState.Downloading(0L, 0L, "")).progress)
        // Over-report (the extraction estimate can undershoot) clamps instead
        // of overflowing the bar.
        assertEquals(
            1f,
            VoicePackRow(pack, InstallState.Extracting(300L, 100L)).progress!!,
            1e-6f,
        )
        assertNull(VoicePackRow(pack, InstallState.Installed).progress)
    }

    @Test
    fun theFailureReasonIsCarriedOnlyByAFailedRow() {
        val pack = VoicePackCatalog.UK_UKRAINIAN_TTS_MEDIUM
        assertEquals(
            "sha256 mismatch",
            VoicePackRow(pack, InstallState.Failed("sha256 mismatch")).failure?.reason,
        )
        assertNull(VoicePackRow(pack, InstallState.Installed).failure)
    }

    @Test
    fun removeDownloadIsOfferedOnlyWhenAFailureLeftAPartialArchive() {
        val pack = VoicePackCatalog.UK_UKRAINIAN_TTS_MEDIUM
        assertTrue(
            VoicePackRow(pack, InstallState.Failed("reset", partialDownloadBytes = 1L)).canRemoveDownload,
        )
        assertFalse(VoicePackRow(pack, InstallState.Failed("HTTP 500")).canRemoveDownload)
        assertFalse(VoicePackRow(pack, InstallState.Installed).canRemoveDownload)
    }

    @Test
    fun theSummaryCountsPacksLanguagesAndWhatIsActuallyOnDisk() {
        val packs = listOf(uk, chaowen)
        val all = voicePackSummary(packs, emptyMap())
        assertEquals(2, all.packCount)
        assertEquals(2, all.languageCount)
        assertEquals(0, all.installedCount)

        val usable = voicePackSummary(
            packs,
            mapOf(
                // Outdated still counts as installed — the files work.
                uk.id to InstallState.Outdated(null, "abc"),
                chaowen.id to InstallState.Installed,
            ),
        )
        assertEquals(2, usable.installedCount)

        for (unusable in listOf(InstallState.Downloading(1L, 2L, ""), InstallState.Corrupt, InstallState.Outdated(null, "abc", usable = false))) {
            // These do not count.
            assertEquals("$unusable", 0, voicePackSummary(packs, mapOf(uk.id to unusable)).installedCount)
        }
        // A retired pack's leftover state isn't a catalog pack (#235).
        assertEquals(0, voicePackSummary(packs, mapOf("uk-lada-x_low" to InstallState.Installed)).installedCount)
    }

    @Test
    fun theSummaryReflectsTheReleasedSetForOrdinaryUsers() {
        // With developer mode off the card's "N packs · M languages" line
        // counts only the released set: Chaowen, hidden for now (#264), so none.
        val released = voicePackSummary(engine, emptyMap())
        assertEquals(0, released.packCount)
        assertEquals(0, released.languageCount)
        assertEquals(0, released.installedCount)

        // An installed staged pack does not inflate the ordinary-user count:
        // the Ukrainian pack is not released, so it stays out of the released summary.
        val stagedInstalled = voicePackSummary(
            engine,
            mapOf("uk-ukrainian_tts-medium" to InstallState.Installed),
        )
        assertEquals(0, stagedInstalled.packCount)
        assertEquals(0, stagedInstalled.installedCount)

        // Nor does a hidden Chaowen on disk.
        val chaowenInstalled = voicePackSummary(
            engine,
            mapOf("zh-chaowen-medium" to InstallState.Installed),
        )
        assertEquals(0, chaowenInstalled.installedCount)
    }

    @Test
    fun anEngineWithNoPacksSummarisesToZeroRatherThanThrowing() {
        // The engine card asks for a summary per engine; a non-pack engine
        // (or an unknown name from a stale route) must be a quiet zero.
        val summary = voicePackSummary("pocket-tts-en-v2026_04", emptyMap())
        assertEquals(0, summary.packCount)
        assertEquals(0, summary.languageCount)
        assertEquals(0, summary.installedCount)
        assertTrue(voicePackGroups("not-an-engine", emptyMap()).isEmpty())
    }
}
