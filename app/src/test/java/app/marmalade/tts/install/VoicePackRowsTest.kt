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

    @Test
    fun packsAreGroupedByLanguageInCatalogOrder() {
        // Developer view (includeUnreleased) so the whole staged catalog is
        // present — this pins the grouping/order logic, not the release gate.
        val groups = voicePackGroups(engine, emptyMap(), includeUnreleased = true)
        // Languages in first-appearance order.
        assertEquals(listOf("uk-UA", "zh-CN"), groups.map { it.languageCode })
        val ukrainian = groups.first { it.languageCode == "uk-UA" }
        assertEquals(listOf("uk-ukrainian_tts-medium"), ukrainian.rows.map { it.pack.id })
        // Every catalog pack appears exactly once across the groups.
        assertEquals(
            VoicePackCatalog.forEngine(engine).map { it.id }.sorted(),
            groups.flatMap { group -> group.rows.map { it.pack.id } }.sorted(),
        )
    }

    @Test
    fun aGroupCountsTheVoicesOfEveryPackBeneathIt() {
        val groups = voicePackGroups(engine, emptyMap(), includeUnreleased = true)
        // One pack, three speakers.
        assertEquals(3, groups.first { it.languageCode == "uk-UA" }.voiceCount)
        // One single-speaker pack.
        assertEquals(1, groups.first { it.languageCode == "zh-CN" }.voiceCount)
    }

    @Test
    fun anUnprobedPackReadsAsNotInstalledRatherThanDisappearing() {
        // The section must draw its full list before the disk probe finishes —
        // an empty map is "we haven't looked yet", not "nothing exists".
        val groups = voicePackGroups(engine, emptyMap(), includeUnreleased = true)
        val rows = groups.flatMap { it.rows }
        assertEquals(VoicePackCatalog.forEngine(engine).size, rows.size)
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
        // (Dioco) too until #235) — never the staged-but-unreviewed Ukrainian one.
        val groups = voicePackGroups(engine, emptyMap())
        val rows = groups.flatMap { it.rows }
        assertEquals(listOf("zh-chaowen-medium"), rows.map { it.pack.id })
        assertEquals(listOf("zh-CN"), groups.map { it.languageCode })
    }

    @Test
    fun developerModeSeesEveryStagedPack() {
        val groups = voicePackGroups(engine, emptyMap(), includeUnreleased = true)
        assertEquals(
            VoicePackCatalog.forEngine(engine).size,
            groups.flatMap { it.rows }.size,
        )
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
        // Developer view: the full staged catalog is two packs in two languages.
        val all = voicePackSummary(engine, emptyMap(), includeUnreleased = true)
        assertEquals(2, all.packCount)
        assertEquals(2, all.languageCount)
        assertEquals(0, all.installedCount)

        val bothUsable = voicePackSummary(
            engine,
            mapOf(
                "uk-ukrainian_tts-medium" to InstallState.Installed,
                // Outdated still counts as installed — the files work.
                "zh-chaowen-medium" to InstallState.Outdated(null, "abc"),
            ),
            includeUnreleased = true,
        )
        assertEquals(2, bothUsable.packCount)
        assertEquals(2, bothUsable.installedCount)

        for (unusable in listOf(InstallState.Downloading(1L, 2L, ""), InstallState.Corrupt)) {
            val partial = voicePackSummary(
                engine,
                mapOf(
                    "uk-ukrainian_tts-medium" to InstallState.Installed,
                    // These do not count.
                    "zh-chaowen-medium" to unusable,
                ),
                includeUnreleased = true,
            )
            assertEquals("$unusable", 1, partial.installedCount)
        }
        // A retired pack's leftover state isn't a catalog pack (#235).
        val retired = voicePackSummary(engine, mapOf("uk-lada-x_low" to InstallState.Installed), includeUnreleased = true)
        assertEquals(0, retired.installedCount)
    }

    @Test
    fun theSummaryReflectsTheReleasedSetForOrdinaryUsers() {
        // With developer mode off the card's "N packs · M languages" line
        // counts only the released set: one pack, one language.
        val released = voicePackSummary(engine, emptyMap())
        assertEquals(1, released.packCount)
        assertEquals(1, released.languageCount)
        assertEquals(0, released.installedCount)

        // An installed staged pack does not inflate the ordinary-user count:
        // the Ukrainian pack is not released, so it stays out of the released summary.
        val stagedInstalled = voicePackSummary(
            engine,
            mapOf("uk-ukrainian_tts-medium" to InstallState.Installed),
        )
        assertEquals(1, stagedInstalled.packCount)
        assertEquals(0, stagedInstalled.installedCount)

        // Chaowen installed does count once it's on disk.
        val chaowenInstalled = voicePackSummary(
            engine,
            mapOf("zh-chaowen-medium" to InstallState.Installed),
        )
        assertEquals(1, chaowenInstalled.installedCount)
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
