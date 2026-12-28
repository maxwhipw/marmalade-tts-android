package app.marmalade.tts.install

import app.marmalade.tts.R
import app.marmalade.tts.engine.pocket.PocketVoiceLatents
import app.marmalade.tts.engine.pocket.PocketVoiceLatentsTest
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorOutputStream
import java.util.zip.GZIPOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Unit tests for [EngineInstaller].
 *
 * Drives the installer against an in-memory [FakeHttpFetcher] (no real
 * sockets — `com.sun.net.httpserver` isn't on the Android unit test
 * classpath). The fetcher serves synthetic tar.bz2 archives built with
 * commons-compress, which is also the library the installer uses for
 * extraction, so any compat mismatch surfaces here.
 *
 * The installer is exercised via the `TestInstaller` wrapper (which
 * exposes the `installViaDescriptor` and `verifyDescriptor` internal
 * helpers as public methods). The production `install(name)` path
 * lookups against `EngineCatalog` are covered by [EngineCatalogTest].
 *
 * Robolectric for the real org.json: the post-install layout check reads
 * the Pocket fixture's `bundle.json` with it, and the install meta is
 * written and read with it. (Kitten's check, which read no JSON, let this run
 * on the plain JVM until #235.)
 */
@RunWith(RobolectricTestRunner::class)
class EngineInstallerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var filesDir: File
    private lateinit var installer: TestInstaller
    private lateinit var fakeEngine: FakeNativeEngineHandle
    private lateinit var fetcher: FakeHttpFetcher
    private val filesChanged = mutableListOf<String>()

    @Before
    fun setUp() {
        filesDir = tempFolder.newFolder("files")
        fakeEngine = FakeNativeEngineHandle()
        fetcher = FakeHttpFetcher()
        installer = TestInstaller(
            filesDir = EngineFilesDir { filesDir },
            engine = fakeEngine,
            fetcher = fetcher,
            filesChanged = { filesChanged += it },
        )
    }

    // -- happy path --------------------------------------------------------

    @Test
    fun installDownloadsArchiveVerifiesShaExtractsAndAtomicallyRenames() = runTest {
        val descriptor = stageBundle(BUNDLE_LAYOUT)

        val progressEvents = mutableListOf<InstallState.Downloading>()
        val result = installer.install(descriptor) { progress ->
            progressEvents += progress
        }

        assertTrue("install should succeed, got $result", result.isSuccess)
        val engineDir = File(filesDir, "engines/${descriptor.name}")
        assertTrue("engine dir should exist after install", engineDir.isDirectory)
        // Spot-check a few extracted files.
        assertTrue(File(engineDir, "flow_lm_main.onnx").length() >= 1L * 1024L * 1024L)
        assertEquals("tokenizer", File(engineDir, "tokenizer.model").readText())
        assertTrue(File(engineDir, "bundle.json").isFile)
        // Scratch dir + archive scratch cleaned up.
        assertFalse(File(filesDir, "engines/${descriptor.name}.tmp").exists())
        assertFalse(File(filesDir, "engines/${descriptor.name}.archive.tmp").exists())
        // Progress reported at least once.
        assertTrue(
            "should have reported progress, got ${progressEvents.size} events",
            progressEvents.isNotEmpty(),
        )
        // Final progress emission should equal totalBytes (so the UI bar
        // hits 100% before flipping to Extracting).
        val last = progressEvents.last()
        assertEquals(last.totalBytes, last.bytesFetched)
    }

    // -- sha mismatch ------------------------------------------------------

    @Test
    fun shaMismatchFailsAndCleansScratch() = runTest {
        val archive = buildArchive(BUNDLE_LAYOUT, archiveRootName = ARCHIVE_ROOT)
        val descriptor = engineDescriptor(
            name = "ferret",
            url = "https://test/ferret.tar.bz2",
            archiveBytes = archive,
            // Wrong hash — bytes are valid but the catalog claims a
            // different sha256.
            shaOverride = "deadbeef".repeat(8),
        )
        fetcher.payloads[descriptor.archive.url] = archive

        val result = installer.install(descriptor) {}

        assertTrue("expected failure for sha mismatch", result.isFailure)
        val msg = result.exceptionOrNull()?.message ?: ""
        assertTrue("expected SHA mismatch reason in '$msg'", msg.contains("SHA-256 mismatch"))
        assertFalse(File(filesDir, "engines/ferret.tmp").exists())
        assertFalse(File(filesDir, "engines/ferret").exists())
        assertFalse(File(filesDir, "engines/ferret.archive.tmp").exists())
    }

    /** Fa L13: a server that keeps sending past the catalog's size can't fill the disk. */
    @Test
    fun aBodyPastTheCatalogSizeStopsAndFailsTheShaCheck() = runTest {
        val archive = buildArchive(BUNDLE_LAYOUT, archiveRootName = ARCHIVE_ROOT)
        val descriptor = engineDescriptor(
            name = "ferret",
            url = "https://test/ferret.tar.bz2",
            archiveBytes = archive,
        )
        var served = 0L
        fetcher.streams[descriptor.archive.url] = {
            object : InputStream() {
                override fun read(): Int = 0.also { served++ }
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    java.util.Arrays.fill(b, off, off + len, 0)
                    served += len
                    return len
                }
            }
        }

        val result = installer.install(descriptor) {}

        assertTrue("expected failure", result.isFailure)
        assertTrue(result.exceptionOrNull()?.message.orEmpty().contains("SHA-256 mismatch"))
        assertTrue("read $served of ${archive.size}", served <= archive.size * 11 / 10 + 64 * 1024)
        assertFalse(File(filesDir, "engines/ferret.archive.tmp").exists())
        assertFalse(File(filesDir, "engines/ferret").exists())
    }

    /** R3 review M2: the size cap has a margin, so a catalog size a little low doesn't break the download. */
    @Test
    fun aCatalogSizeALittleLowStillInstalls() = runTest {
        val descriptor = stageBundle(BUNDLE_LAYOUT)
        val understated = descriptor.copy(
            archive = descriptor.archive.copy(sizeBytes = descriptor.archive.sizeBytes - 100),
            downloadSizeBytes = descriptor.archive.sizeBytes - 100,
        )

        assertTrue(installer.install(understated) {}.isSuccess)
    }

    // -- network failure mid-stream ---------------------------------------

    @Test
    fun httpErrorCleansUpScratch() = runTest {
        val archive = buildArchive(BUNDLE_LAYOUT, archiveRootName = ARCHIVE_ROOT)
        val descriptor = engineDescriptor(
            name = "weasel",
            url = "https://test/weasel.tar.bz2",
            archiveBytes = archive,
        )
        // Don't register the URL with the fetcher — it'll throw IOException,
        // simulating a 404 or transport error.

        val result = installer.install(descriptor) {}

        assertTrue("expected failure, got $result", result.isFailure)
        assertFalse(File(filesDir, "engines/weasel.tmp").exists())
        assertFalse(File(filesDir, "engines/weasel").exists())
        assertFalse(File(filesDir, "engines/weasel.archive.tmp").exists())
    }

    // -- zip-slip protection ----------------------------------------------

    @Test
    fun zipSlipEntryIsRejected() = runTest {
        // Build an archive whose entry name climbs out of the engine
        // directory. Use no archive root so the malicious path is the
        // entry's full name post-strip.
        val maliciousLayout = mapOf(
            "../../../../etc/pwned" to "haha".toByteArray(),
        )
        val archive = buildArchive(maliciousLayout, archiveRootName = "")
        val descriptor = engineDescriptor(
            name = "evil",
            url = "https://test/evil.tar.bz2",
            archiveBytes = archive,
            archiveRoot = "",
        )
        fetcher.payloads[descriptor.archive.url] = archive

        val result = installer.install(descriptor) {}

        assertTrue("zip-slip should fail install, got $result", result.isFailure)
        val msg = result.exceptionOrNull()?.message ?: ""
        assertTrue(
            "expected escape-detection in '$msg'",
            msg.contains("escapes destination", ignoreCase = true),
        )
        assertFalse(File(filesDir, "engines/evil").exists())
        assertFalse(File(filesDir, "engines/evil.tmp").exists())
        // The partial archive is intentionally RETAINED on a non-SHA failure
        // so a later attempt can resume the download (only a SHA mismatch wipes
        // it — see EngineInstaller.installViaDescriptor's catch). Zip-slip
        // happens during extraction, after a clean download, so the archive
        // scratch is kept by design.
        assertTrue(File(filesDir, "engines/evil.archive.tmp").exists())
    }

    // -- uninstall ---------------------------------------------------------

    @Test
    fun uninstallRemovesEngineDirAndReleasesNativeHandle() = runTest {
        // The installer derives the on-disk dir from the engine NAME
        // (engineDirFor → engines/<name>), so the dir must match the name we
        // uninstall.
        val engineDir = File(filesDir, "engines/$ENGINE_NAME")
        engineDir.mkdirs()
        File(engineDir, "flow_lm_main.onnx").writeText("dummy")

        val result = installer.uninstall(ENGINE_NAME)

        assertTrue("uninstall should succeed, got $result", result.isSuccess)
        assertFalse("engine dir should be removed", engineDir.exists())
        assertTrue("engineHandle.release() should have been called", fakeEngine.released)
        // Only the engine being removed — every other engine keeps reading.
        assertEquals(listOf(ENGINE_NAME), fakeEngine.releasedEngines)
    }

    @Test
    fun uninstallOnNotInstalledEngineIsNoop() = runTest {
        val result = installer.uninstall(ENGINE_NAME)
        assertTrue("uninstall should succeed on absent engine", result.isSuccess)
    }

    // -- verify ------------------------------------------------------------

    @Test
    fun verifyDistinguishesInstalledFromCorruptFromNotInstalled() = runTest {
        // verifyLayout dispatches on the engine name; English Pocket's routes
        // to verifyPocketLayout (bundle.json and the graphs it names, the
        // tokenizer, the BOS embedding and the default voice), so this test
        // uses that name + manually stages the layout.
        val descriptor = engineDescriptor(
            name = ENGINE_NAME,
            url = "https://test/pocket-tts-en.tar.bz2",
            archiveBytes = ByteArray(0), // unused — we only call verify
        )

        assertEquals(InstallState.NotInstalled, installer.verifyAgainst(descriptor))

        val dir = File(filesDir, "engines/${descriptor.name}")
        dir.mkdirs()
        // A bare install_meta-less dir fails the layout check → Corrupt.
        assertEquals(
            "empty dir should be Corrupt",
            InstallState.Corrupt,
            installer.verifyAgainst(descriptor),
        )

        stageBundleLayout(dir)
        assertEquals(InstallState.Installed, installer.verifyAgainst(descriptor))
        // A status check never writes (#313): no meta is stamped into the folder.
        assertFalse(File(dir, ".install_meta.json").exists())

        File(dir, PocketVoiceLatents.PROJECTION).delete()
        assertEquals("no speaker projection is Corrupt", InstallState.Corrupt, installer.verifyAgainst(descriptor))
        File(dir, PocketVoiceLatents.PROJECTION).writeText("damaged")
        assertEquals("a damaged projection is Corrupt", InstallState.Corrupt, installer.verifyAgainst(descriptor))
    }

    /**
     * #241: the app distributes no cloning capability. A Pocket download from
     * before engines release v35 (its own clips and embeddings, a voice
     * encoder, no speaker projection) can't speak: it is an update that must
     * be taken, not usable meanwhile; a current one with an encoder is Corrupt.
     */
    @Test
    fun aPreV35PocketDownloadIsAnUpdateThatMustBeTaken() = runTest {
        val descriptor = stageBundle(BUNDLE_LAYOUT)
        val dir = File(filesDir, "engines/${descriptor.name}").apply { mkdirs() }
        for ((name, bytes) in V34_LAYOUT) File(dir, name).apply { parentFile!!.mkdirs() }.writeBytes(bytes)
        File(dir, ".install_meta.json").writeText("""{"archive_sha256": "${"0".repeat(64)}"}""")

        val state = installer.verifyAgainst(descriptor)
        assertTrue("expected Outdated, got $state", state is InstallState.Outdated)
        assertFalse((state as InstallState.Outdated).usable)
        assertFalse(state.isUsableOnDisk)

        // The update path replaces it with the v35 layout, which speaks.
        assertTrue(installer.install(descriptor) {}.isSuccess)
        assertEquals(InstallState.Installed, installer.verifyAgainst(descriptor))
        assertFalse(File(dir, "mimi_encoder.onnx").exists())
        assertFalse(File(dir, "voice_cache").exists())
    }

    @Test
    fun anOutdatedV35DownloadStaysUsable() = runTest {
        val descriptor = stageBundle(BUNDLE_LAYOUT)
        val dir = File(filesDir, "engines/${descriptor.name}").apply { mkdirs() }
        stageBundleLayout(dir)
        File(dir, ".install_meta.json").writeText("""{"archive_sha256": "${"0".repeat(64)}"}""")
        val state = installer.verifyAgainst(descriptor)
        assertTrue("expected Outdated, got $state", state is InstallState.Outdated)
        assertTrue(state.isUsableOnDisk)
    }

    @Test
    fun aCurrentPocketDownloadHoldingAnEncoderIsCorrupt() = runTest {
        val descriptor = engineDescriptor(name = ENGINE_NAME, url = "https://test/pocket-tts-en.tar.gz", archiveBytes = ByteArray(0))
        val dir = File(filesDir, "engines/${descriptor.name}").apply { mkdirs() }
        stageBundleLayout(dir)
        assertEquals(InstallState.Installed, installer.verifyAgainst(descriptor))
        File(dir, "mimi_encoder.onnx").writeText("x")
        assertEquals(InstallState.Corrupt, installer.verifyAgainst(descriptor))
    }

    @Test
    fun verifyReturnsCorruptIfModelTooSmall() = runTest {
        val descriptor = engineDescriptor(
            name = ENGINE_NAME,
            url = "https://test/pocket-tts-en.tar.bz2",
            archiveBytes = ByteArray(0),
        )

        val dir = File(filesDir, "engines/${descriptor.name}").apply { mkdirs() }
        stageBundleLayout(dir)
        assertEquals(InstallState.Installed, installer.verifyAgainst(descriptor))
        // Overwrite the main graph with a sub-1-MB file — should flip to Corrupt.
        File(dir, "flow_lm_main.onnx").writeText("too small") // < 1 MB

        assertEquals(InstallState.Corrupt, installer.verifyAgainst(descriptor))
    }

    /** Write [BUNDLE_LAYOUT] into [dir], as an install would unpack it. */
    private fun stageBundleLayout(dir: File) {
        for ((name, bytes) in BUNDLE_LAYOUT) {
            File(dir, name).apply { parentFile!!.mkdirs() }.writeBytes(bytes)
        }
    }

    // -- idempotent re-install ---------------------------------------------

    @Test
    fun reinstallReplacesPreviousFilesAtomically() = runTest {
        // First install.
        val v1Layout = BUNDLE_LAYOUT.toMutableMap().apply {
            this["tokenizer.model"] = "v1".toByteArray()
        }
        val v1Descriptor = stageBundle(v1Layout)
        val first = installer.install(v1Descriptor) {}
        assertTrue("first install should succeed, got $first", first.isSuccess)
        assertEquals(
            "v1",
            File(filesDir, "engines/${v1Descriptor.name}/tokenizer.model").readText(),
        )

        // Second install with new content at the same URL.
        val v2Layout = BUNDLE_LAYOUT.toMutableMap().apply {
            this["tokenizer.model"] = "v2 fresh".toByteArray()
        }
        val v2Archive = buildArchive(v2Layout, archiveRootName = ARCHIVE_ROOT)
        fetcher.payloads[v1Descriptor.archive.url] = v2Archive
        val v2Descriptor = v1Descriptor.copy(
            archive = v1Descriptor.archive.copy(
                sha256 = sha256Hex(v2Archive),
                sizeBytes = v2Archive.size.toLong(),
            ),
            downloadSizeBytes = v2Archive.size.toLong(),
        )

        val second = installer.install(v2Descriptor) {}
        assertTrue("reinstall should succeed, got $second", second.isSuccess)

        assertEquals(
            "v2 fresh",
            File(filesDir, "engines/${v1Descriptor.name}/tokenizer.model").readText(),
        )
        // The native handle was released before the old files were deleted
        // (after the swap's renames, #313 L6).
        assertTrue(
            "reinstall should release the native handle before deleting model files",
            fakeEngine.released,
        )
    }

    /**
     * R3 review M1: an automatic update whose engine is in use at the swap is
     * deferred: the old install untouched, the verified archive kept, and the
     * next try swaps from it without the network.
     */
    @Test
    fun anAutomaticUpdateDefersItsSwapWhileTheEngineIsInUse() = runTest {
        val v1Descriptor = stageBundle(BUNDLE_LAYOUT.toMutableMap().apply { this["tokenizer.model"] = "v1".toByteArray() })
        assertTrue(installer.install(v1Descriptor) {}.isSuccess)
        val v2Archive = buildArchive(
            BUNDLE_LAYOUT.toMutableMap().apply { this["tokenizer.model"] = "v2".toByteArray() },
            archiveRootName = ARCHIVE_ROOT,
        )
        fetcher.payloads[v1Descriptor.archive.url] = v2Archive
        val v2Descriptor = v1Descriptor.copy(
            archive = v1Descriptor.archive.copy(sha256 = sha256Hex(v2Archive), sizeBytes = v2Archive.size.toLong()),
            downloadSizeBytes = v2Archive.size.toLong(),
        )
        val asked = mutableListOf<String>()
        val busy = InstallStop(swapIfIdle = { engine, _ -> asked += engine; false })

        val deferred = installer.installViaDescriptor(v2Descriptor, onProgress = {}, stop = busy)

        assertTrue("got $deferred", deferred.exceptionOrNull() is InstallDeferredException)
        assertEquals(listOf(ENGINE_NAME), asked)
        assertFalse("the engine in use wasn't released", fakeEngine.released)
        assertEquals("v1", File(filesDir, "engines/$ENGINE_NAME/tokenizer.model").readText())
        assertEquals(v2Archive.size.toLong(), File(filesDir, "engines/$ENGINE_NAME.archive.tmp").length())
        assertFalse(File(filesDir, "engines/$ENGINE_NAME.tmp").exists())
        assertTrue(installer.state(ENGINE_NAME).value !is InstallState.Failed)

        val fetches = fetcher.requested.size
        val idle = InstallStop()
        assertTrue(installer.installViaDescriptor(v2Descriptor, onProgress = {}, stop = idle).isSuccess)
        assertEquals("v2", File(filesDir, "engines/$ENGINE_NAME/tokenizer.model").readText())
        assertEquals("swapped from the kept archive", fetches, fetcher.requested.size)
        assertTrue(fakeEngine.released)
        assertFalse(File(filesDir, "engines/$ENGINE_NAME.archive.tmp").exists())
    }

    /**
     * Issue #38: an update replaces the whole directory. No file of the old
     * install survives next to the new weights (#241: an older download's
     * encoder and voice files go with it); a file the new archive ships is the
     * archive's.
     */
    @Test
    fun anUpdateLeavesNoFileFromTheOldInstallBehind() = runTest {
        val v1Descriptor = stageBundle(BUNDLE_LAYOUT)
        assertTrue(installer.install(v1Descriptor) {}.isSuccess)
        val dir = File(filesDir, "engines/${v1Descriptor.name}")
        File(dir, "voice_cache").mkdirs()
        File(dir, "voice_cache/mary.emb").writeText("old weights")
        File(dir, "stray.txt").writeText("old")

        val v2Archive = buildArchive(
            BUNDLE_LAYOUT + ("NOTICE.md" to "shipped with v2".toByteArray()),
            archiveRootName = ARCHIVE_ROOT,
        )
        fetcher.payloads[v1Descriptor.archive.url] = v2Archive
        val v2Descriptor = v1Descriptor.copy(
            archive = v1Descriptor.archive.copy(sha256 = sha256Hex(v2Archive), sizeBytes = v2Archive.size.toLong()),
            downloadSizeBytes = v2Archive.size.toLong(),
        )
        assertTrue(installer.install(v2Descriptor) {}.isSuccess)

        assertEquals("shipped with v2", File(dir, "NOTICE.md").readText())
        assertFalse("the old install's files must not survive", File(dir, "voice_cache").exists())
        assertFalse(File(dir, "stray.txt").exists())
    }

    @Test
    fun leftoverFullyDownloadedArchiveInstallsWithoutRefetching() = runTest {
        // A previous attempt downloaded the whole archive, then failed after
        // the download (e.g. disk full during extraction — the installer
        // keeps the archive for resume). A resume request for
        // `bytes=<totalBytes>-` would be HTTP 416 from a real server; the
        // installer must skip the network entirely. Prove it by NOT
        // registering the URL — any fetch attempt throws. English Pocket's
        // name so post-install layout verification routes to
        // verifyPocketLayout (same convention as stageBundle).
        val archive = buildArchive(BUNDLE_LAYOUT, archiveRootName = ARCHIVE_ROOT)
        val descriptor = engineDescriptor(
            name = ENGINE_NAME,
            url = "https://test/pocket-tts-en/bundle.tar.bz2",
            archiveBytes = archive,
        )
        val archiveTmp = File(filesDir, "engines/${descriptor.name}.archive.tmp")
        archiveTmp.parentFile!!.mkdirs()
        archiveTmp.writeBytes(archive)

        val result = installer.install(descriptor) {}

        assertTrue("install from leftover archive should succeed, got $result", result.isSuccess)
        assertTrue(File(filesDir, "engines/${descriptor.name}/flow_lm_main.onnx").isFile)
        assertFalse("archive scratch should be consumed", archiveTmp.exists())
    }

    @Test
    fun failedUpdateKeepsExistingEngineIntact() = runTest {
        val v1Descriptor = stageBundle(BUNDLE_LAYOUT)
        val first = installer.install(v1Descriptor) {}
        assertTrue("first install should succeed, got $first", first.isSuccess)
        val engineDir = File(filesDir, "engines/${v1Descriptor.name}")
        markOutdated(engineDir)

        // Update attempt whose download fails (URL no longer registered).
        fetcher.payloads.remove(v1Descriptor.archive.url)
        val second = installer.install(v1Descriptor) {}
        assertTrue("expected update failure, got $second", second.isFailure)

        // The previously-working engine must survive the failed update.
        assertTrue("engine dir should survive a failed update", engineDir.isDirectory)
        assertEquals("tokenizer", File(engineDir, "tokenizer.model").readText())
        assertTrue(installer.verifyAgainst(v1Descriptor).isUsableOnDisk)
    }

    // -- voice packs -------------------------------------------------------

    @Test
    fun packInstallLandsUnderTheEnginesPacksDirAndVerifies() = runTest {
        val pack = stagePack(VITS_PACK_LAYOUT)

        val progressEvents = mutableListOf<InstallState.Downloading>()
        val result = installer.installPack(pack) { progressEvents += it }

        assertTrue("pack install should succeed, got $result", result.isSuccess)
        // The whole point of the pack path: payload nests one level deeper so
        // several languages coexist, instead of landing in the engine root.
        val packDir = File(filesDir, "engines/${pack.engine}/packs/${pack.id}")
        assertTrue("pack dir should exist after install", packDir.isDirectory)
        assertTrue(File(packDir, "model.onnx").length() >= 1L * 1024L * 1024L)
        assertEquals(PACK_CONFIG_JSON, File(packDir, "model.onnx.json").readText())
        assertTrue(File(packDir, "MODEL_CARD").isFile)
        assertFalse(File(filesDir, "engines/${pack.engine}/packs/${pack.id}.tmp").exists())
        assertFalse(File(filesDir, "engines/${pack.engine}/packs/${pack.id}.archive.tmp").exists())
        assertTrue(progressEvents.isNotEmpty())
        assertEquals(InstallState.Installed, installer.verifyPackAgainst(pack))
    }

    // -- EngineFilesChanged (#40: drop the engine's measured RTF) -----------

    @Test
    fun aSuccessfulInstallReportsTheEngineAsChanged() = runTest {
        val descriptor = stageBundle(BUNDLE_LAYOUT)

        assertTrue(installer.install(descriptor) {}.isSuccess)

        assertEquals(listOf(descriptor.name), filesChanged)
    }

    @Test
    fun aSuccessfulPackInstallReportsItsEngineAsChanged() = runTest {
        val pack = stagePack(VITS_PACK_LAYOUT)

        assertTrue(installer.installPack(pack) {}.isSuccess)

        assertEquals(listOf(pack.engine), filesChanged)
    }

    @Test
    fun aFailedInstallReportsNothing() = runTest {
        val archive = buildArchive(BUNDLE_LAYOUT, archiveRootName = ARCHIVE_ROOT)
        val descriptor = engineDescriptor(
            name = "stoat",
            url = "https://test/stoat.tar.bz2",
            archiveBytes = archive,
            shaOverride = "deadbeef".repeat(8),
        )
        fetcher.payloads[descriptor.archive.url] = archive

        assertTrue(installer.install(descriptor) {}.isFailure)

        assertTrue("old files still in place: $filesChanged", filesChanged.isEmpty())
    }

    @Test
    fun aThrowingListenerDoesNotFailTheInstall() = runTest {
        val throwing = TestInstaller(
            filesDir = EngineFilesDir { filesDir },
            engine = fakeEngine,
            fetcher = fetcher,
            filesChanged = { throw IOException("datastore unavailable") },
        )
        val descriptor = stageBundle(BUNDLE_LAYOUT)

        assertTrue(throwing.install(descriptor) {}.isSuccess)
        assertEquals(InstallState.Installed, throwing.state(descriptor.name).value)
    }

    @Test
    fun packShaMismatchFailsAndLeavesNothingInstalled() = runTest {
        val archive = buildArchive(VITS_PACK_LAYOUT, archiveRootName = VITS_PACK_ROOT)
        val pack = voicePack(archive, shaOverride = "deadbeef".repeat(8))
        fetcher.payloads[pack.archive.url] = archive

        val result = installer.installPack(pack) {}

        assertTrue("expected failure for sha mismatch", result.isFailure)
        assertTrue(
            "expected SHA mismatch reason in '${result.exceptionOrNull()?.message}'",
            result.exceptionOrNull()?.message?.contains("SHA-256 mismatch") == true,
        )
        val packsDir = File(filesDir, "engines/${pack.engine}/packs")
        assertFalse(File(packsDir, pack.id).exists())
        assertFalse(File(packsDir, "${pack.id}.tmp").exists())
        // Known-bad bytes are wiped so the retry doesn't resume onto them.
        assertFalse(File(packsDir, "${pack.id}.archive.tmp").exists())
    }

    @Test
    fun aPackMissingItsConfigVerifiesAsCorrupt() = runTest {
        // model.onnx.json carries the sample rate, scales and phoneme map —
        // without it the pack is unusable, so it must not read as Installed.
        val pack = voicePack(ByteArray(0))
        val packDir = File(filesDir, "engines/${pack.engine}/packs/${pack.id}")

        assertEquals(InstallState.NotInstalled, installer.verifyPackAgainst(pack))

        packDir.mkdirs()
        File(packDir, "model.onnx").writeBytes(ByteArray(2 * 1024 * 1024) { 0x42 })
        assertEquals(InstallState.Corrupt, installer.verifyPackAgainst(pack))

        File(packDir, "model.onnx.json").writeText(PACK_CONFIG_JSON)
        assertEquals(InstallState.Installed, installer.verifyPackAgainst(pack))

        // A truncated model (headers landed, body didn't) is corrupt too.
        File(packDir, "model.onnx").writeText("too small")
        assertEquals(InstallState.Corrupt, installer.verifyPackAgainst(pack))
    }

    @Test
    fun aDamagedPackWhoseDownloadIsOutdatedIsAnUpdateButCantSpeak() = runTest {
        // #307 L12: engines had this right; a pack counted any older download as usable.
        val pack = voicePack(ByteArray(0))
        val packDir = File(filesDir, "engines/${pack.engine}/packs/${pack.id}").apply { mkdirs() }
        File(packDir, ".install_meta.json").writeText("""{"archive_sha256":"older","archive_url":"x"}""")
        File(packDir, "model.onnx").writeBytes(ByteArray(2 * 1024 * 1024) { 0x42 }) // no config

        val damaged = installer.verifyPackAgainst(pack)
        assertTrue("got $damaged", damaged is InstallState.Outdated && !damaged.usable)
        assertFalse(damaged.isUsableOnDisk)
        // Nor does it make its engine usable.
        assertEquals(InstallState.Corrupt, installer.verify(pack.engine))

        File(packDir, "model.onnx.json").writeText(PACK_CONFIG_JSON)
        val whole = installer.verifyPackAgainst(pack)
        assertTrue("got $whole", whole is InstallState.Outdated && whole.usable)
        assertEquals(InstallState.Installed, installer.verify(pack.engine))
    }

    @Test
    fun anUpdateIsOnlyForAnEngineBundleOrAPack() = runTest {
        // #307 M1: AutoUpdates' entry point; a pack-based engine updates through its packs.
        val result = installer.update(VoicePackCatalog.VITS_MARMALADE_ENGINE, isPack = false, stop = InstallStop())
        assertTrue("got $result", result.exceptionOrNull()?.message?.contains("Not an engine bundle") == true)
        assertTrue(installer.update("not-a-pack", isPack = true, stop = InstallStop()).isFailure)
        assertTrue("nothing fetched: ${fetcher.requested}", fetcher.requested.isEmpty())
    }

    @Test
    fun aPacksStateStartsFromItsOwnFolder() {
        // #307 L13: it read engines/pack:<id>, which never exists, so a pack on disk flashed NotInstalled.
        val pack = voicePack(ByteArray(0))
        File(filesDir, "engines/${pack.engine}/packs/${pack.id}").mkdirs()

        assertEquals(InstallState.Installed, installer.packState(pack.id).value)
        assertEquals(InstallState.NotInstalled, installer.packState(VoicePackCatalog.ZH_CHAOWEN_MEDIUM.id).value)
    }

    @Test
    fun uninstallingOnePackKeepsTheOtherPacksOfTheEngine() = runTest {
        val pack = stagePack(VITS_PACK_LAYOUT)
        assertTrue(installer.installPack(pack) {}.isSuccess)
        // A second, hand-staged pack standing in for another language.
        val siblingDir = File(filesDir, "engines/${pack.engine}/packs/xx-sibling").apply { mkdirs() }
        File(siblingDir, "model.onnx").writeBytes(ByteArray(2 * 1024 * 1024) { 0x7 })

        val result = installer.uninstallPack(pack.id)

        assertTrue("pack uninstall should succeed, got $result", result.isSuccess)
        assertFalse(File(filesDir, "engines/${pack.engine}/packs/${pack.id}").exists())
        assertTrue("sibling pack must survive", File(siblingDir, "model.onnx").isFile)
        // Only that pack: releasing the engine killed a read in another (#119).
        assertEquals(listOf("${pack.engine}:${pack.id}"), fakeEngine.releasedPacks)
        assertTrue(fakeEngine.releasedEngines.isEmpty())
        assertEquals(InstallState.NotInstalled, installer.verifyPackAgainst(pack))
    }

    @Test
    fun uninstallingAnUnknownPackFailsRatherThanDeletingSomething() = runTest {
        val result = installer.uninstallPack("not-a-pack")
        assertTrue("unknown pack uninstall should fail", result.isFailure)
    }

    // -- targeted native release (E4) ------------------------------------

    @Test
    fun theRoutingHandleReleasesOnlyTheNamedEngine() {
        val released = mutableListOf<String>()
        val handle = NativeEngineHandle.routing(
            mapOf(
                "pocket-tts-de" to { released += "german" },
                "pocket-tts-en-v2026_04" to { released += "pocket" },
            ),
        )

        handle.release("pocket-tts-en-v2026_04")
        assertEquals(listOf("pocket"), released)

        // A name nothing claims releases everything rather than deleting a
        // mapped model out from under an unwired engine.
        released.clear()
        handle.release("some-future-engine")
        assertEquals(listOf("german", "pocket"), released)
    }

    @Test
    fun theRoutingHandleReleasesOnlyTheNamedPack() {
        val released = mutableListOf<String>()
        val handle = NativeEngineHandle.routing(
            mapOf(
                "vits" to { released += "vits" },
                "pocket" to { released += "pocket" },
            ),
            mapOf("vits" to { id: String -> released += "vits:$id" }),
        )

        handle.releasePack("vits", "zh-chaowen")
        assertEquals(listOf("vits:zh-chaowen"), released)

        // An engine with no pack releaser releases as a whole.
        released.clear()
        handle.releasePack("pocket", "x")
        assertEquals(listOf("pocket"), released)
    }

    @Test
    fun anUpdateReleasesOnlyTheEngineBeingReplaced() = runTest {
        val descriptor = stageBundle(BUNDLE_LAYOUT)
        assertTrue(installer.install(descriptor) {}.isSuccess)
        // Fresh install: nothing to replace, so nothing released.
        assertTrue(fakeEngine.releasedEngines.isEmpty())
        markOutdated(File(filesDir, "engines/${descriptor.name}"))

        assertTrue(installer.install(descriptor) {}.isSuccess)

        assertEquals(listOf(descriptor.name), fakeEngine.releasedEngines)
    }

    @Test
    fun aPackUpdateReleasesOnlyThatPack() = runTest {
        val pack = stagePack(VITS_PACK_LAYOUT)
        assertTrue(installer.installPack(pack) {}.isSuccess)
        markOutdated(File(filesDir, "engines/${pack.engine}/packs/${pack.id}"))

        assertTrue(installer.installPack(pack) {}.isSuccess)

        // Not the engine: that killed a read in another pack (#119).
        assertEquals(listOf("${pack.engine}:${pack.id}"), fakeEngine.releasedPacks)
        assertTrue(fakeEngine.releasedEngines.isEmpty())
    }

    // -- failure kinds, free space, leftovers (L7 / L9) -------------------

    @Test
    fun aMissingReleaseAssetFailsAsNotAvailable() = runTest {
        val pack = voicePack(ByteArray(8))
        fetcher.streams[pack.archive.url] = {
            throw InstallException(InstallFailure.NOT_AVAILABLE, "This download isn't available yet.")
        }

        val result = installer.installPack(pack) {}

        assertTrue(result.isFailure)
        val state = installer.packState(pack.id).value as InstallState.Failed
        assertEquals(InstallFailure.NOT_AVAILABLE, state.failure)
        assertEquals(0L, state.partialDownloadBytes)
    }

    @Test
    fun notEnoughFreeSpaceFailsBeforeFetchingAByte() = runTest {
        val descriptor = stageBundle(BUNDLE_LAYOUT)
        // One byte short of download + unpacked size + margin.
        installer.usableSpaceOverride = descriptor.archive.sizeBytes +
            descriptor.installedSizeBytes + EngineInstaller.FREE_SPACE_MARGIN_BYTES - 1L

        val result = installer.install(descriptor) {}

        assertTrue(result.isFailure)
        assertEquals(InstallFailure.NO_SPACE, (result.exceptionOrNull() as InstallException).failure)
        val state = installer.state(descriptor.name).value as InstallState.Failed
        assertEquals(InstallFailure.NO_SPACE, state.failure)
        assertTrue("no request should be made", fetcher.requested.isEmpty())
        assertFalse(File(filesDir, "engines/${descriptor.name}").exists())
    }

    /** The free space an install of [descriptor] asks for. */
    private fun spaceFor(descriptor: EngineDescriptor): Long =
        descriptor.archive.sizeBytes + descriptor.installedSizeBytes + EngineInstaller.FREE_SPACE_MARGIN_BYTES

    /**
     * What an update from 1.3.4 finds on the phone: English Pocket as it was
     * (it can't speak in 2.0.0), a Kitten a screen-reader user keeps, German
     * Pocket from a later release that still speaks, settings and aliases.
     * Returns the English download's folder.
     */
    private fun stage134Files(descriptor: EngineDescriptor): File {
        fun put(path: String, bytes: ByteArray) = File(filesDir, path).apply { parentFile!!.mkdirs() }.writeBytes(bytes)
        val older = """{"archive_sha256": "${"0".repeat(64)}"}""".toByteArray()
        for ((name, bytes) in V34_LAYOUT) put("engines/${descriptor.name}/$name", bytes)
        put("engines/${descriptor.name}/.install_meta.json", older)
        put("engines/kitten-direct-v0_8/model.onnx", ByteArray(5_000))
        for ((name, bytes) in BUNDLE_LAYOUT) put("engines/pocket-tts-de/$name", bytes)
        put("engines/pocket-tts-de/.install_meta.json", older)
        put("datastore/settings.preferences_pb", ByteArray(700))
        put("secrets/cloud-api-keys.bin", ByteArray(90))
        return File(filesDir, "engines/${descriptor.name}")
    }

    /** Every file under [filesDir] but the English download's, with its bytes' hash. */
    private fun otherFiles(english: File): Map<String, String> =
        filesDir.walkTopDown().filter { it.isFile && !it.path.startsWith(english.path) }
            .associate { it.relativeTo(filesDir).path to sha256Hex(it.readBytes()) }

    private fun bytesUnder(dir: File): Long = dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }

    @Test
    fun anOldDownloadThatCantSpeakMakesRoomForItsReplacement() = runTest {
        // #424: 1.3.4's English Pocket held the space its own update lacked, and setup has no way past.
        val descriptor = stageBundle(BUNDLE_LAYOUT)
        val english = stage134Files(descriptor)
        val others = otherFiles(english)
        val oldSize = bytesUnder(english) - File(english, ".install_meta.json").length()
        // Room for the replacement only once the old files are gone.
        installer.diskOf = (bytesUnder(filesDir) + spaceFor(descriptor) - oldSize + 1_000L) to filesDir

        val result = installer.install(descriptor) {}

        assertTrue("got $result", result.isSuccess)
        assertEquals(InstallState.Installed, installer.verifyAgainst(descriptor))
        assertEquals("nothing else was touched", others, otherFiles(english))
    }

    @Test
    fun anOldDownloadThatCantSpeakStaysAnUpdateWhenItsReplacementFails() = runTest {
        val descriptor = stageBundle(BUNDLE_LAYOUT)
        val english = stage134Files(descriptor)
        val before = installer.verifyAgainst(descriptor)
        installer.diskOf = (bytesUnder(filesDir) + spaceFor(descriptor) - 1_000L) to filesDir
        fetcher.streams[descriptor.archive.url] = { throw IOException("HTTP 500") }

        assertTrue(installer.install(descriptor) {}.isFailure)

        assertEquals("setup and the Engines tab offer it as before", before, installer.verifyAgainst(descriptor))
        assertEquals(listOf(".install_meta.json"), english.list()!!.toList())
    }

    @Test
    fun anOldDownloadIsKeptWhenItSpeaksOrWouldNotMakeEnoughRoom() = runTest {
        val descriptor = stageBundle(BUNDLE_LAYOUT)
        val english = stage134Files(descriptor)
        val all = bytesUnder(filesDir)

        // Even without the old files there isn't room.
        installer.diskOf = (all + spaceFor(descriptor) - bytesUnder(english) - 1_000L) to filesDir
        assertEquals(InstallFailure.NO_SPACE, (installer.install(descriptor) {}.exceptionOrNull() as InstallException).failure)
        assertEquals("nothing was deleted", all, bytesUnder(filesDir) - File(filesDir, "engines/${descriptor.name}.archive.sha256").length())

        // A later download that speaks stays, however little is missing.
        english.deleteRecursively()
        english.mkdirs()
        stageBundleLayout(english)
        File(english, ".install_meta.json").writeText("""{"archive_sha256": "${"0".repeat(64)}"}""")
        installer.diskOf = (bytesUnder(filesDir) + spaceFor(descriptor) - 1L) to filesDir
        assertEquals(InstallFailure.NO_SPACE, (installer.install(descriptor) {}.exceptionOrNull() as InstallException).failure)
        assertTrue(installer.verifyAgainst(descriptor).isUsableOnDisk)
    }

    @Test
    fun aSecondInstallLeavesRoomForTheOneRunning() = runTest {
        // #446: setup starts one download per language. Each fitted alone, so both ran and then filled the disk.
        val descriptor = stageBundle(BUNDLE_LAYOUT)
        val pack = stagePack(mapOf("model.onnx" to ByteArray(1_100_000), "model.onnx.json" to PACK_CONFIG_JSON.toByteArray()))
        installer.usableSpaceOverride = spaceFor(descriptor)
        val english = fetcher.payloads.getValue(descriptor.archive.url)
        var second: Result<Unit>? = null
        fetcher.streams[descriptor.archive.url] = {
            // While the first one downloads.
            second = runBlocking { installer.installPack(pack) {} }
            java.io.ByteArrayInputStream(english)
        }

        assertTrue(installer.install(descriptor) {}.isSuccess)

        assertEquals(InstallFailure.NO_SPACE, (second!!.exceptionOrNull() as InstallException).failure)
        assertEquals("the second fetched nothing", listOf(descriptor.archive.url), fetcher.requested)

        // Finished, the first one holds nothing back: the tap that follows installs.
        assertEquals(Result.success(Unit), installer.installPack(pack) {})
    }

    @Test
    fun exactlyEnoughFreeSpaceInstalls() = runTest {
        val descriptor = stageBundle(BUNDLE_LAYOUT)
        installer.usableSpaceOverride = descriptor.archive.sizeBytes +
            descriptor.installedSizeBytes + EngineInstaller.FREE_SPACE_MARGIN_BYTES

        assertTrue(installer.install(descriptor) {}.isSuccess)
    }

    @Test
    fun aResumedDownloadOnlyNeedsRoomForTheRest() = runTest {
        // Half the archive is already on disk from an aborted attempt, so the
        // check must not demand room for the whole archive again.
        val descriptor = stageBundle(BUNDLE_LAYOUT)
        val archiveBytes = fetcher.payloads.getValue(descriptor.archive.url)
        val half = archiveBytes.size / 2
        val archiveTmp = File(filesDir, "engines/${descriptor.name}.archive.tmp")
        archiveTmp.parentFile!!.mkdirs()
        archiveTmp.writeBytes(archiveBytes.copyOf(half))
        installer.usableSpaceOverride = (descriptor.archive.sizeBytes - half) +
            descriptor.installedSizeBytes + EngineInstaller.FREE_SPACE_MARGIN_BYTES

        // The fake doesn't honour Range, so the partial is discarded and the
        // body re-fetched — what matters is that the check let it through.
        assertTrue(installer.install(descriptor) {}.isSuccess)
    }

    @Test
    fun aDiskFullFailureMidDownloadDeletesThePartialArchive() = runTest {
        val pack = voicePack(ByteArray(4096))
        fetcher.streams[pack.archive.url] = {
            FailingAfterStream(1024, IOException("write failed: ENOSPC (No space left on device)"))
        }

        val result = installer.installPack(pack) {}

        assertTrue(result.isFailure)
        val state = installer.packState(pack.id).value as InstallState.Failed
        assertEquals(InstallFailure.NO_SPACE, state.failure)
        assertEquals(0L, state.partialDownloadBytes)
        // The ENOSPC text stays out of the user-facing reason.
        assertFalse(state.reason.contains("ENOSPC"))
        val packsDir = File(filesDir, "engines/${pack.engine}/packs")
        assertFalse(File(packsDir, "${pack.id}.archive.tmp").exists())
    }

    @Test
    fun aDroppedConnectionKeepsThePartialAndRemoveDownloadDeletesIt() = runTest {
        val pack = voicePack(ByteArray(4096))
        fetcher.streams[pack.archive.url] = {
            FailingAfterStream(1024, IOException("connection reset"))
        }

        assertTrue(installer.installPack(pack) {}.isFailure)
        val failed = installer.packState(pack.id).value as InstallState.Failed
        assertEquals(null, failed.failure)
        assertEquals(1024L, failed.partialDownloadBytes)
        val archiveTmp = File(filesDir, "engines/${pack.engine}/packs/${pack.id}.archive.tmp")
        assertTrue("kept so a retry can resume", archiveTmp.isFile)

        assertTrue(installer.discardPackDownload(pack.id).isSuccess)

        assertFalse(archiveTmp.exists())
        assertEquals(InstallState.NotInstalled, installer.packState(pack.id).value)
    }

    // -- #144: a probe never publishes over Failed ------------------------

    @Test
    fun aProbeLeavesAFailedPackDownloadInPlace() = runTest {
        val pack = voicePack(ByteArray(4096))
        fetcher.streams[pack.archive.url] = { FailingAfterStream(1024, IOException("connection reset")) }
        assertTrue(installer.installPack(pack) {}.isFailure)
        val failed = installer.packState(pack.id).value as InstallState.Failed

        // A screen re-probing: the caller gets the disk, the row keeps its error.
        assertEquals(InstallState.NotInstalled, installer.verifyPackAgainst(pack))
        assertEquals(failed, installer.packState(pack.id).value)
    }

    @Test
    fun aProbeLeavesAFailedEngineDownloadInPlace() = runTest {
        val descriptor = stageBundle(BUNDLE_LAYOUT)
        fetcher.streams[descriptor.archive.url] = { FailingAfterStream(1024, IOException("connection reset")) }
        assertTrue(installer.install(descriptor) {}.isFailure)
        val failed = installer.state(descriptor.name).value as InstallState.Failed
        assertEquals(1024L, failed.partialDownloadBytes)

        assertEquals(InstallState.NotInstalled, installer.verifyAgainst(descriptor))
        assertEquals(failed, installer.state(descriptor.name).value)
    }

    @Test
    fun aProbeAfterAFailedUpdateReportsTheOldInstallButKeepsTheError() = runTest {
        val descriptor = stageBundle(BUNDLE_LAYOUT)
        assertTrue(installer.install(descriptor) {}.isSuccess)
        val update = descriptor.copy(
            archive = descriptor.archive.copy(url = "https://test/pocket-tts-en/v2.tar.bz2", sha256 = "f".repeat(64)),
        )
        fetcher.streams[update.archive.url] = { FailingAfterStream(1024, IOException("connection reset")) }
        assertTrue(installer.install(update) {}.isFailure)

        // The old files still speak (VoiceAvailability reads this), and the
        // card still shows the failed update.
        assertTrue(installer.verifyAgainst(descriptor).isUsableOnDisk)
        assertTrue(installer.state(descriptor.name).value is InstallState.Failed)
    }

    @Test
    fun aProbeDuringADownloadLeavesTheProgressAlone() = runTest {
        // U5: a screen re-probing mid-download used to publish NotInstalled
        // over the progress (the new files aren't on disk yet).
        val archive = buildArchive(VITS_PACK_LAYOUT, archiveRootName = VITS_PACK_ROOT)
        val pack = voicePack(archive)
        val gate = java.util.concurrent.CountDownLatch(1)
        fetcher.streams[pack.archive.url] = {
            gate.await()
            ByteArrayInputStream(archive)
        }

        val install = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default).async {
            installer.installPack(pack) {}
        }
        installer.packState(pack.id).first { it is InstallState.Downloading }

        val probed = installer.verifyPackAgainst(pack)

        assertTrue("probe should report the live download, got $probed", probed.isInFlight)
        assertTrue(installer.packState(pack.id).value.isInFlight)
        gate.countDown()
        assertTrue(install.await().isSuccess)
        assertEquals(InstallState.Installed, installer.verifyPackAgainst(pack))
    }

    @Test
    fun constructionSweepsStaleLeftoversButNotInstalls() {
        val engines = File(filesDir, "engines")
        val installed = File(engines, "pocket-tts-de").apply { mkdirs() }
        File(installed, "flow_lm_main.onnx").writeText("model")
        // A partial of no catalog engine, a scratch dir, and a hidden language's pack partial.
        val strayArchive = File(engines, "pocket-tts-en-v2026_04.archive.tmp").apply { writeText("partial") }
        val strayStamp = File(engines, "pocket-tts-en-v2026_04.archive.sha256").apply { writeText("abc") }
        val strayScratch = File(engines, "pocket-tts-en-v2026_04.tmp").apply { mkdirs() }
        File(strayScratch, "half.onnx").writeText("half")
        val packs = File(engines, "${VoicePackCatalog.VITS_MARMALADE_ENGINE}/packs").apply { mkdirs() }
        val installedPack = File(packs, "zh-chaowen-medium").apply { mkdirs() }
        // A pack the catalog no longer has, stamped as if current.
        val strayPackArchive = File(packs, "xx-gone-medium.archive.tmp").apply { writeText("partial") }
        File(packs, "xx-gone-medium.archive.sha256").writeText("0".repeat(64))

        TestInstaller(EngineFilesDir { filesDir }, FakeNativeEngineHandle(), FakeHttpFetcher())

        assertFalse(strayArchive.exists())
        assertFalse(strayStamp.exists())
        assertFalse(strayScratch.exists())
        assertFalse(strayPackArchive.exists())
        assertFalse(File(packs, "xx-gone-medium.archive.sha256").exists())
        assertTrue(File(installed, "flow_lm_main.onnx").isFile)
        assertTrue(installedPack.isDirectory)
    }

    // -- #313 M7a: a partial download survives a restart ------------------

    /** An engine the catalog offers, with a download of its own. */
    private val offeredEngine: EngineDescriptor
        get() = EngineCatalog.all.first { !it.isPackBased && !app.marmalade.tts.data.HiddenLanguages.hidesEngine(it.name) }

    private fun partialOf(name: String, sha: String?, ageMs: Long = 0L): File {
        val engines = File(filesDir, "engines").apply { mkdirs() }
        val partial = File(engines, "$name.archive.tmp").apply { writeText("partial") }
        partial.setLastModified(System.currentTimeMillis() - ageMs)
        if (sha != null) File(engines, "$name.archive.sha256").writeText(sha)
        return partial
    }

    private fun stampOf(partial: File) = File(partial.parentFile, partial.name.removeSuffix(".tmp") + ".sha256")

    @Test
    fun constructionKeepsAFreshPartialOfTheCatalogsCurrentDownload() {
        val engine = offeredEngine
        val partial = partialOf(engine.name, engine.archive.sha256)
        val scratch = File(filesDir, "engines/${engine.name}.tmp").apply { mkdirs() }

        TestInstaller(EngineFilesDir { filesDir }, FakeNativeEngineHandle(), FakeHttpFetcher())

        assertTrue("kept so the next tap resumes it", partial.isFile)
        assertTrue(stampOf(partial).isFile)
        assertFalse("scratch dirs always go", scratch.exists())
    }

    @Test
    fun constructionDeletesAPartialOfAnotherDownloadAnUnstampedOneOrAnOldOne() {
        val engine = offeredEngine
        for ((sha, age) in listOf(
            "0".repeat(64) to 0L,
            null to 0L,
            engine.archive.sha256 to EngineInstaller.PARTIAL_KEEP_MS + 60_000L,
        )) {
            val partial = partialOf(engine.name, sha, age)

            TestInstaller(EngineFilesDir { filesDir }, FakeNativeEngineHandle(), FakeHttpFetcher())

            assertFalse("sha=$sha age=$age", partial.exists())
            assertFalse("sha=$sha age=$age", stampOf(partial).exists())
        }
    }

    @Test
    fun constructionDeletesAHiddenLanguagesPackPartial() {
        val hidden = VoicePackCatalog.all.firstOrNull { app.marmalade.tts.data.HiddenLanguages.hidesPack(it.id) }
        org.junit.Assume.assumeTrue("no language is hidden", hidden != null)
        val packs = File(filesDir, "engines/${hidden!!.engine}/packs").apply { mkdirs() }
        val partial = File(packs, "${hidden.id}.archive.tmp").apply { writeText("partial") }
        stampOf(partial).writeText(hidden.archive.sha256)

        TestInstaller(EngineFilesDir { filesDir }, FakeNativeEngineHandle(), FakeHttpFetcher())

        assertFalse("no list offers it, so nothing can resume it", partial.exists())
        assertFalse(stampOf(partial).exists())
    }

    @Test
    fun constructionDeletesAStampWhosePartialIsGone() {
        val stamp = File(filesDir, "engines/${offeredEngine.name}.archive.sha256")
        stamp.parentFile!!.mkdirs()
        stamp.writeText(offeredEngine.archive.sha256)

        TestInstaller(EngineFilesDir { filesDir }, FakeNativeEngineHandle(), FakeHttpFetcher())

        assertFalse(stamp.exists())
    }

    @Test
    fun aDownloadStampsItsPartialAndASuccessfulInstallDeletesTheStamp() = runTest {
        val descriptor = stageBundle(BUNDLE_LAYOUT)
        fetcher.streams[descriptor.archive.url] = { FailingAfterStream(1024, IOException("connection reset")) }

        assertTrue(installer.install(descriptor) {}.isFailure)
        val partial = File(filesDir, "engines/${descriptor.name}.archive.tmp")
        assertTrue(partial.isFile)
        assertEquals(descriptor.archive.sha256, stampOf(partial).readText())

        fetcher.streams.remove(descriptor.archive.url)
        assertTrue(installer.install(descriptor) {}.isSuccess)
        assertFalse(partial.exists())
        assertFalse(stampOf(partial).exists())
    }

    @Test
    fun aPartialStampedForAnotherDownloadIsDiscardedBeforeResuming() = runTest {
        // The whole archive is on disk, which would install with no fetch,
        // but its stamp names another catalog download, so it's discarded
        // and fetched again. The URL isn't served: the fetch fails.
        val archive = buildArchive(BUNDLE_LAYOUT, archiveRootName = ARCHIVE_ROOT)
        val descriptor = engineDescriptor(ENGINE_NAME, "https://test/pocket-tts-en/bundle.tar.bz2", archive)
        val partial = File(filesDir, "engines/${descriptor.name}.archive.tmp")
        partial.parentFile!!.mkdirs()
        partial.writeBytes(archive)
        stampOf(partial).writeText("0".repeat(64))

        assertTrue(installer.install(descriptor) {}.isFailure)
        assertEquals(listOf(descriptor.archive.url), fetcher.requested)

        // Stamped for this download, the same bytes install with no fetch.
        partial.writeBytes(archive)
        stampOf(partial).writeText(descriptor.archive.sha256)
        fetcher.requested.clear()
        assertTrue(installer.install(descriptor) {}.isSuccess)
        assertEquals(emptyList<String>(), fetcher.requested)
    }

    // -- fixture machinery -------------------------------------------------

    /** Register a synthetic pack archive with the fake fetcher. */
    private fun stagePack(files: Map<String, ByteArray>): VoicePack {
        val archive = buildArchive(files, archiveRootName = VITS_PACK_ROOT)
        val pack = voicePack(archive)
        fetcher.payloads[pack.archive.url] = archive
        return pack
    }

    private fun voicePack(
        archiveBytes: ByteArray,
        shaOverride: String? = null,
    ): VoicePack = VoicePack(
        // The real catalog id, so the catalog-driven uninstallPack path
        // resolves to the same on-disk paths this synthetic archive installs
        // to (same convention as stageBundle using the real English Pocket name).
        id = VoicePackCatalog.UK_UKRAINIAN_TTS_MEDIUM.id,
        engine = VoicePackCatalog.VITS_MARMALADE_ENGINE,
        languageCode = "uk-UA",
        displayName = "Test (Ukrainian)",
        qualityTier = "x_low",
        quality = QualityGrade.BASIC,
        sampleRate = 16_000,
        gender = null,
        archive = EngineArchive(
            url = "https://test/vits/pack.tar.bz2",
            sha256 = shaOverride ?: sha256Hex(archiveBytes),
            sizeBytes = archiveBytes.size.toLong().coerceAtLeast(1L),
            archiveRoot = VITS_PACK_ROOT,
        ),
        installedSizeBytes = (archiveBytes.size.toLong() * 2L).coerceAtLeast(2L),
        licenseNotice = "n/a",
    )


    /**
     * Register a bundle's bytes with the fake fetcher and return a matching
     * descriptor. Uses English Pocket's engine name + archive-root convention
     * so the post-install verify routes to verifyPocketLayout.
     */
    private fun stageBundle(files: Map<String, ByteArray>): EngineDescriptor {
        val archive = buildArchive(files, archiveRootName = ARCHIVE_ROOT)
        val descriptor = engineDescriptor(
            name = ENGINE_NAME,
            url = "https://test/pocket-tts-en/bundle.tar.bz2",
            archiveBytes = archive,
        )
        fetcher.payloads[descriptor.archive.url] = archive
        return descriptor
    }

    private fun engineDescriptor(
        name: String,
        url: String,
        archiveBytes: ByteArray,
        shaOverride: String? = null,
        archiveRoot: String = ARCHIVE_ROOT,
    ): EngineDescriptor = EngineDescriptor(
        name = name,
        displayName = name,
        intro = EngineIntro.Credit(R.plurals.engine_pocket_card_line, R.plurals.engine_pocket_line),
        downloadSizeBytes = archiveBytes.size.toLong().coerceAtLeast(1L),
        installedSizeBytes = (archiveBytes.size.toLong() * 2L).coerceAtLeast(2L),
        isRecommended = false,
        archive = EngineArchive(
            url = url,
            sha256 = shaOverride ?: sha256Hex(archiveBytes),
            sizeBytes = archiveBytes.size.toLong().coerceAtLeast(1L),
            archiveRoot = archiveRoot,
        ),
        licenseNotice = "n/a",
        licenseSummaryRes = R.string.engine_pocket_license,
        languageCodes = listOf("en"),
    )

    companion object {
        /** Wrapper dir of a VITS pack archive (`<packId>/…`). */
        private val VITS_PACK_ROOT = "${VoicePackCatalog.UK_UKRAINIAN_TTS_MEDIUM.id}/"

        /** Stand-in pack config — the installer only checks it's non-empty. */
        private const val PACK_CONFIG_JSON = """{"audio":{"sample_rate":16000}}"""

        /** Minimal-but-valid pack payload: oversize model + config + card. */
        private val VITS_PACK_LAYOUT: Map<String, ByteArray> = buildMap {
            put("model.onnx", ByteArray(1_500_000) { (it and 0xFF).toByte() })
            put("model.onnx.json", PACK_CONFIG_JSON.toByteArray())
            put("MODEL_CARD", "# card".toByteArray())
            put("PROVENANCE.md", "# provenance".toByteArray())
        }

        /**
         * English Pocket's name: a real catalog engine, so the post-install
         * layout check routes to verifyPocketLayout (Kitten's did until #235).
         */
        internal const val ENGINE_NAME = "pocket-tts-en-v2026_04"

        // Wrapper directory name used by the production English Pocket archive.
        // The installer strips this prefix during extraction; the test
        // archives mirror the same layout.
        internal const val ARCHIVE_ROOT = "pocket-tts-en/"

        /**
         * Synthetic English Pocket payload that passes the post-install
         * verification, laid out like an engines release v35 download: a
         * parseable bundle.json, the graphs it names (flow_lm_main over the
         * 1 MB MIN_MODEL_BYTES floor), the tokenizer, the BOS embedding and
         * the speaker projection; no voices, no encoder.
         */
        internal val BUNDLE_LAYOUT: Map<String, ByteArray> = buildMap {
            put(
                "bundle.json",
                """{"sample_rate": 24000, "frame_rate": 12.5, "samples_per_frame": 1920, "latent_dim": 32,
                "conditioning_dim": 4, "max_token_per_chunk": 50, "model_recommended_frames_after_eos": null,
                "speaker_projection": "speaker_proj.npy",
                "onnx_files": {"text_conditioner": "text_conditioner.onnx",
                "mimi_decoder": "mimi_decoder.onnx", "flow_lm_main": "flow_lm_main.onnx",
                "flow_lm_flow": "flow_lm_flow.onnx"},
                "flow_lm_state_manifest": [], "mimi_state_manifest": []}""".toByteArray(),
            )
            put("tokenizer.model", "tokenizer".toByteArray())
            put("bos_before_voice.npy", "bos".toByteArray())
            for (graph in listOf("text_conditioner", "mimi_decoder", "flow_lm_flow")) {
                put("$graph.onnx", graph.toByteArray())
            }
            // 1.1 MB so it clears the MIN_MODEL_BYTES floor. Bytes don't
            // matter — the installer only checks the archive's sha, not the
            // graphs' contents.
            put("flow_lm_main.onnx", ByteArray(1_100_000) { (it and 0xFF).toByte() })
            // The voices are the APK's latents times this (#203).
            put(PocketVoiceLatents.PROJECTION, PocketVoiceLatentsTest.npy(intArrayOf(32, 4), FloatArray(32 * 4)))
        }

        /**
         * A pre-v35 download (1.3.x's): the same graphs plus `mimi_encoder`,
         * the default voice's WAV and every voice's embedding, no projection.
         */
        internal val V34_LAYOUT: Map<String, ByteArray> = buildMap {
            putAll(BUNDLE_LAYOUT - PocketVoiceLatents.PROJECTION)
            put(
                "bundle.json",
                String(BUNDLE_LAYOUT.getValue("bundle.json"))
                    .replace("\"speaker_projection\": \"speaker_proj.npy\",", "\"predefined_voices\": [\"alba\"],")
                    .replace("\"onnx_files\": {", "\"onnx_files\": {\"mimi_encoder\": \"mimi_encoder.onnx\", ")
                    .toByteArray(),
            )
            put("mimi_encoder.onnx", "mimi_encoder".toByteArray())
            put("voices/alba.wav", "voice-alba".toByteArray())
            put("voice_cache/alba.emb", "emb".toByteArray())
        }
    }
}

// -- shared test doubles --------------------------------------------------

/**
 * Test-only wrapper that exposes the internal `installViaDescriptor` /
 * `verifyDescriptor` helpers as public methods.
 */
internal class TestInstaller(
    filesDir: EngineFilesDir,
    engine: NativeEngineHandle,
    fetcher: HttpFetcher,
    filesChanged: EngineFilesChanged = EngineFilesChanged.NONE,
) : EngineInstaller(filesDir, engine, fetcher, filesChanged = filesChanged) {

    suspend fun install(
        descriptor: EngineDescriptor,
        onProgress: (InstallState.Downloading) -> Unit,
    ): Result<Unit> = installViaDescriptor(descriptor, onProgress)

    suspend fun verifyAgainst(descriptor: EngineDescriptor): InstallState =
        verifyDescriptor(descriptor)

    suspend fun installPack(
        pack: VoicePack,
        onProgress: (InstallState.Downloading) -> Unit,
    ): Result<Unit> = installPackInternal(pack, onProgress)

    suspend fun verifyPackAgainst(pack: VoicePack): InstallState = verifyPackInternal(pack)

    /** The pauses before each retry of a dropped download: none, so tests don't wait. */
    var retryPausesMs: List<Long> = listOf(0L, 0L, 0L)

    override val downloadRetryPausesMs: List<Long> get() = retryPausesMs

    /** When set, what the free-space check sees instead of the real volume. */
    var usableSpaceOverride: Long? = null

    /** When set, a disk this big that holds only [files]: what the check sees follows what's on it. */
    var diskOf: Pair<Long, File>? = null

    override fun usableSpaceBytes(dir: File): Long =
        diskOf?.let { (size, files) -> size - files.walkBottomUp().filter { it.isFile }.sumOf { it.length() } }
            ?: usableSpaceOverride
            ?: super.usableSpaceBytes(dir)

    /** When set, runs each folder rename of the final swap: `rename` does the real one. */
    var onRename: ((from: File, to: File, rename: () -> Boolean) -> Boolean)? = null

    override fun renameDir(from: File, to: File): Boolean =
        onRename?.invoke(from, to) { super.renameDir(from, to) } ?: super.renameDir(from, to)
}

/**
 * Make the install in [dir] read as an older download, so installing the same
 * archive again is an update: an install of a target already current fetches
 * nothing (#307 M1).
 */
internal fun markOutdated(dir: File) =
    File(dir, ".install_meta.json").writeText("""{"archive_sha256":"older","archive_url":"x"}""")

/** Native-handle double that records which engines were released. */
internal class FakeNativeEngineHandle : NativeEngineHandle {
    val releasedEngines: MutableList<String> = mutableListOf()

    /** `<engine>:<pack>` of every [releasePack]. */
    val releasedPacks: MutableList<String> = mutableListOf()

    val released: Boolean get() = releasedEngines.isNotEmpty()

    override fun release(engineName: String) {
        releasedEngines += engineName
    }

    override fun releasePack(engineName: String, packId: String) {
        releasedPacks += "$engineName:$packId"
    }
}

/**
 * In-memory HTTP fetcher. Tests register bytes for a URL; unregistered
 * URLs throw `IOException` (mirroring the 404 path in the real fetcher).
 */
internal class FakeHttpFetcher : HttpFetcher {
    val payloads: MutableMap<String, ByteArray> = mutableMapOf()

    /** Streams to hand out instead of [payloads] — for mid-download failures. */
    val streams: MutableMap<String, () -> InputStream> = mutableMapOf()

    /** Every URL requested, in order. */
    val requested: MutableList<String> = mutableListOf()

    override fun open(url: String): InputStream {
        requested += url
        streams[url]?.let { return it() }
        val payload = payloads[url]
            ?: throw IOException("HTTP 404 fetching $url")
        return ByteArrayInputStream(payload)
    }
}

/** Serves [prefixBytes] of zeros, then fails every read with [failure]. */
internal class FailingAfterStream(
    private val prefixBytes: Int,
    private val failure: IOException,
) : InputStream() {
    private var served = 0

    override fun read(): Int {
        if (served >= prefixBytes) throw failure
        served++
        return 0
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (served >= prefixBytes) throw failure
        val n = minOf(len, prefixBytes - served)
        java.util.Arrays.fill(b, off, off + n, 0)
        served += n
        return n
    }
}

/**
 * Build a tar.bz2 archive (tar.gz with [gzip]) in-memory from a
 * {entry-name -> bytes} map.
 *
 * If [archiveRootName] is non-empty, every entry name is prefixed with
 * it — mirrors the production bundle's `pocket-tts-en/` wrapper
 * directory.
 */
internal fun buildArchive(
    files: Map<String, ByteArray>,
    archiveRootName: String,
    gzip: Boolean = false,
): ByteArray {
    val out = ByteArrayOutputStream()
    (if (gzip) GZIPOutputStream(out) else BZip2CompressorOutputStream(out)).use { compOut ->
        TarArchiveOutputStream(compOut).use { tarOut ->
            tarOut.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX)
            for ((name, bytes) in files) {
                val entryName = if (archiveRootName.isNotEmpty()) {
                    archiveRootName + name
                } else {
                    name
                }
                val entry = TarArchiveEntry(entryName)
                entry.size = bytes.size.toLong()
                tarOut.putArchiveEntry(entry)
                tarOut.write(bytes)
                tarOut.closeArchiveEntry()
            }
            tarOut.finish()
        }
    }
    return out.toByteArray()
}

internal fun sha256Hex(bytes: ByteArray): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
    val sb = StringBuilder(digest.size * 2)
    for (b in digest) {
        val v = b.toInt() and 0xFF
        sb.append("0123456789abcdef"[v ushr 4])
        sb.append("0123456789abcdef"[v and 0x0F])
    }
    return sb.toString()
}
