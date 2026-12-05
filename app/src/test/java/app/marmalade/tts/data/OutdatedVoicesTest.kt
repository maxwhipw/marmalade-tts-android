package app.marmalade.tts.data

import app.marmalade.tts.data.db.VoiceMeta
import app.marmalade.tts.install.EngineInstaller
import app.marmalade.tts.install.InstallState
import app.marmalade.tts.install.VoicePackCatalog
import app.marmalade.tts.engine.pocket.PocketVoiceLatents
import java.io.File
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Issue #45: an engine whose download is Outdated (the catalog has published a
 * newer one) still speaks, so its voices stay pickable until the user takes
 * the update. 1.2 re-published Kokoro (removed in #209), Pocket and Kokoro
 * German, so a check that wanted `Installed` would have emptied the pickers
 * for nearly every user after updating the app. Only the offered voices the
 * installer reports on disk are listed (the VCTK three are no longer offered,
 * #160). A Pocket download from before engines release v35 is the exception
 * (#241): it can't speak, so its update must be taken and nothing is listed.
 */
class OutdatedVoicesTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val pocketDe = PocketLanguages.GERMAN.engine
    private val pocket = PocketVoiceCatalog.ENGINE
    private val pocketEs = PocketLanguages.SPANISH.engine

    /** The English Pocket voices the installer reports on disk. */
    private val v21PocketKeys = setOf("alba", "azelma", "eponine", "fantine", "javert")

    private val outdated = InstallState.Outdated(installedSha256 = "old", expectedSha256 = "new")

    /** Room's rows: every catalog voice, as the app seeds them. */
    private val allRows: List<VoiceMeta> =
        PocketVoiceCatalog.voices + PocketLanguages.all.flatMap { it.voices } + VitsVoiceCatalog.voices

    private fun engineOf(rows: List<VoiceMeta>, engine: String) = rows.filter { it.engine == engine }

    @Test
    fun `outdated Pocket Spanish, Pocket German and Pocket stay listed`() = runTest {
        val installer = FakeInstaller(
            engines = mapOf(pocketEs to outdated, pocketDe to outdated, pocket to outdated),
            pocketKeys = v21PocketKeys,
        )
        val assets = probeInstalledVoiceAssets(installer, anyCloudKeySet = false)
        assertEquals(setOf(pocketEs, pocketDe, pocket), assets.engines)

        val pickable = allRows.pickableVoices(assets, showDeveloper = false, flavor = "fdroid")
        assertEquals(PocketLanguages.SPANISH.voices, engineOf(pickable, pocketEs))
        assertEquals(PocketLanguages.GERMAN.voices, engineOf(pickable, pocketDe))
    }

    @Test
    fun `a Pocket download from before v35 lists nothing (#241)`() = runTest {
        val mustUpdate = outdated.copy(usable = false)
        val installer = FakeInstaller(engines = mapOf(pocket to mustUpdate, pocketDe to mustUpdate), pocketKeys = v21PocketKeys)
        val assets = probeInstalledVoiceAssets(installer, anyCloudKeySet = false)
        assertEquals(emptySet<String>(), assets.engines)
        assertEquals(emptyList<VoiceMeta>(), allRows.pickableVoices(assets, showDeveloper = false, flavor = "fdroid"))
    }

    @Test
    fun `an outdated Pocket lists only its voices still offered`() = runTest {
        val installer = FakeInstaller(engines = mapOf(pocket to outdated), pocketKeys = v21PocketKeys)
        val assets = probeInstalledVoiceAssets(installer, anyCloudKeySet = false)

        val pocketIds = engineOf(allRows.pickableVoices(assets, showDeveloper = false, flavor = "fdroid"), pocket)
            .map { it.id.substringAfter(':') }
        // v21's VCTK three are on disk but no longer offered (#160), nor is javert (withheld, #276).
        assertEquals(listOf("alba"), pocketIds)
        assertFalse("kathleen" in pocketIds)
    }

    @Test
    fun `a corrupt, failed or missing engine stays hidden`() = runTest {
        val installer = FakeInstaller(
            engines = mapOf(
                pocketDe to InstallState.Corrupt,
                pocket to InstallState.Failed("network"),
                pocketEs to InstallState.Installed,
            ),
            pocketKeys = v21PocketKeys,
        )
        val assets = probeInstalledVoiceAssets(installer, anyCloudKeySet = false)
        assertEquals(setOf(pocketEs), assets.engines)
        assertEquals(emptySet<String>(), assets.pocketVoices)

        val engines = allRows.pickableVoices(assets, showDeveloper = false, flavor = "fdroid").map { it.engine }.toSet()
        assertEquals(setOf(pocketEs), engines)
    }

    @Test
    fun `an outdated pack-based engine keeps its installed packs' voices`() = runTest {
        val vits = VitsVoiceCatalog.ENGINE
        // The Ukrainian pack in developer mode: Chaowen, the released one, is hidden for now (#264).
        val pack = VoicePackCatalog.UK_UKRAINIAN_TTS_MEDIUM.id
        val installer = FakeInstaller(
            engines = mapOf(vits to outdated),
            packs = mapOf(pack to InstallState.Installed),
        )
        val assets = probeInstalledVoiceAssets(installer, anyCloudKeySet = false)
        assertTrue(vits in assets.engines)
        assertEquals(setOf(pack), assets.packs)
        // Pickable only while a build lists the pack: Ukrainian is hidden in 2.0.0 (#307).
        if (VoicePackCatalog.listedForEngine(vits).any { it.id == pack }) {
            assertTrue(allRows.pickableVoices(assets, showDeveloper = true, flavor = "fdroid").any { it.engine == vits })
        }
    }

    @Test
    fun `the installer reads Pocket's voices from the APK's latents and the download's projection`() = runTest {
        val files = tmp.newFolder("files")
        val dir = File(files, "engines/$pocket")
        val voices = File(dir, "voices").apply { mkdirs() }
        // A v21 download's clips aren't voices any more (#241).
        for (v in v21PocketKeys + "marius") File(voices, "$v.wav").writeText("x")
        val installer = EngineInstaller(
            filesDir = { files },
            engineHandle = { },
            httpFetcher = { _ -> throw java.io.IOException("not used") },
        )
        assertEquals(emptySet<String>(), installer.pocketVoiceKeys())
        File(dir, PocketVoiceLatents.PROJECTION).writeText("x")
        val keys = installer.pocketVoiceKeys()
        assertTrue("alba" in keys && "kathleen" in keys)
        // marius and the VCTK three have no latent and aren't offered.
        assertFalse(keys.any { it in setOf("marius", "azelma", "eponine", "fantine") })
    }

    /** Reports fixed states; anything not listed is NotInstalled. */
    private class FakeInstaller(
        private val engines: Map<String, InstallState>,
        private val packs: Map<String, InstallState> = emptyMap(),
        private val pocketKeys: Set<String> = emptySet(),
    ) : EngineInstaller(
        filesDir = { File("/tmp/outdated-voices-test-unused") },
        engineHandle = { },
        httpFetcher = { _ -> throw java.io.IOException("not used") },
    ) {
        override suspend fun verify(engineName: String): InstallState =
            engines[engineName] ?: InstallState.NotInstalled

        override suspend fun verifyPack(packId: String): InstallState =
            packs[packId] ?: InstallState.NotInstalled

        override suspend fun pocketVoiceKeys(): Set<String> = pocketKeys

        /** A complete download: every voice the language engine offers. */
        override suspend fun pocketLanguageVoiceKeys(engine: String): Set<String> =
            PocketLanguages.byEngine(engine)!!.voiceKeys.toSet()
    }
}
