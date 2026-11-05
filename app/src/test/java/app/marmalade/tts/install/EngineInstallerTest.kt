package app.marmalade.tts.install

import app.marmalade.tts.R
import app.marmalade.tts.data.KokoroDirectVoiceCatalog
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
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

/**
 * JVM unit tests for [EngineInstaller].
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
 */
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
        val descriptor = stageBundle(KITTEN_LAYOUT)

        val progressEvents = mutableListOf<InstallState.Downloading>()
        val result = installer.install(descriptor) { progress ->
            progressEvents += progress
        }

        assertTrue("install should succeed, got $result", result.isSuccess)
        val engineDir = File(filesDir, "engines/${descriptor.name}")
        assertTrue("engine dir should exist after install", engineDir.isDirectory)
        // Spot-check a few extracted files.
        assertTrue(File(engineDir, "planner.onnx").length() >= 1L * 1024L * 1024L)
        assertEquals("voice-bella", File(engineDir, "voices/bella.bin").readText())
        assertTrue(File(engineDir, "phonemizer/arm64-v8a/libttsespeak.so").isFile)
        assertTrue(File(engineDir, "phonemizer/espeak-ng-data").isDirectory)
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
        val archive = buildArchive(KITTEN_LAYOUT, archiveRootName = ARCHIVE_ROOT)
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

    // -- network failure mid-stream ---------------------------------------

    @Test
    fun httpErrorCleansUpScratch() = runTest {
        val archive = buildArchive(KITTEN_LAYOUT, archiveRootName = ARCHIVE_ROOT)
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
        val engineDir = File(filesDir, "engines/kitten-direct-v0_8")
        engineDir.mkdirs()
        File(engineDir, "kitten.onnx").writeText("dummy")

        val result = installer.uninstall("kitten-direct-v0_8")

        assertTrue("uninstall should succeed, got $result", result.isSuccess)
        assertFalse("engine dir should be removed", engineDir.exists())
        assertTrue("engineHandle.release() should have been called", fakeEngine.released)
        // Only the engine being removed — every other engine keeps reading.
        assertEquals(listOf("kitten-direct-v0_8"), fakeEngine.releasedEngines)
    }

    @Test
    fun uninstallOnNotInstalledEngineIsNoop() = runTest {
        val result = installer.uninstall("kitten-direct-v0_8")
        assertTrue("uninstall should succeed on absent engine", result.isSuccess)
    }

    // -- verify ------------------------------------------------------------

    @Test
    fun verifyDistinguishesInstalledFromCorruptFromNotInstalled() = runTest {
        // verifyLayout dispatches on the engine name; kitten-direct-v0_8 routes
        // to verifyKittenDirectLayout (planner.onnx + gen.onnx + voices/ and
        // genstats/<name>.bin for the 8 voices), so this test uses that name +
        // manually stages the layout.
        val descriptor = engineDescriptor(
            name = "kitten-direct-v0_8",
            url = "https://test/kitten-direct.tar.bz2",
            archiveBytes = ByteArray(0), // unused — we only call verify
        )

        assertEquals(InstallState.NotInstalled, installer.verifyAgainst(descriptor))

        val dir = File(filesDir, "engines/${descriptor.name}")
        dir.mkdirs()
        // A bare install_meta-less dir bootstraps a meta then fails the layout
        // check → Corrupt.
        assertEquals(
            "empty dir should be Corrupt",
            InstallState.Corrupt,
            installer.verifyAgainst(descriptor),
        )

        // Build the full expected KittenDirect layout: both oversize graphs
        // and the 8 voices' style and norm tables.
        stageKittenDirectLayout(dir)
        assertEquals(InstallState.Installed, installer.verifyAgainst(descriptor))
    }

    @Test
    fun verifyCallsThePreStreamingKittenLayoutCorrupt() = runTest {
        // Up to 1.1 (and the v22 download) Kitten was one kitten.onnx. The
        // streaming engine can't read it, so it must not pass as installed.
        val descriptor = engineDescriptor(
            name = "kitten-direct-v0_8",
            url = "https://test/kitten-direct.tar.bz2",
            archiveBytes = ByteArray(0),
        )
        val dir = File(filesDir, "engines/${descriptor.name}").apply { mkdirs() }
        File(dir, "kitten.onnx").writeBytes(ByteArray(2 * 1024 * 1024) { 0x42 })
        for (name in KITTEN_DIRECT_VOICES) {
            File(dir, "voices").mkdirs()
            File(dir, "voices/$name.bin").writeText("voice-$name")
        }
        assertEquals(InstallState.Corrupt, installer.verifyAgainst(descriptor))

        stageKittenDirectLayout(dir)
        File(dir, "genstats/leo.bin").delete()
        assertEquals("a missing norm table is Corrupt", InstallState.Corrupt, installer.verifyAgainst(descriptor))
    }

    @Test
    fun verifyReturnsCorruptIfModelTooSmall() = runTest {
        val descriptor = engineDescriptor(
            name = "kitten-direct-v0_8",
            url = "https://test/kitten-direct.tar.bz2",
            archiveBytes = ByteArray(0),
        )

        val dir = File(filesDir, "engines/${descriptor.name}").apply { mkdirs() }
        stageKittenDirectLayout(dir)
        // Overwrite a graph with a sub-1-MB file — should flip to Corrupt.
        File(dir, "gen.onnx").writeText("too small") // < 1 MB

        assertEquals(InstallState.Corrupt, installer.verifyAgainst(descriptor))
    }

    @Test
    fun verifyAcceptsEitherKokoroModelLayout() = runTest {
        // Issue #13 "E": the unsplit model.onnx (v23 and older) or the
        // streaming planner + gen + every voice's genstats (either graph may be .ort).
        val descriptor = engineDescriptor(
            name = "kokoro-direct-v1_0",
            url = "https://test/kokoro-direct.tar.bz2",
            archiveBytes = ByteArray(0),
        )
        val dir = File(filesDir, "engines/${descriptor.name}").apply { mkdirs() }
        val big = ByteArray(2 * 1024 * 1024) { 0x42 }
        File(dir, "voices.bin").writeText("voices")
        File(dir, "tokens.txt").writeText("tokens")
        File(dir, "lexicon-zh.txt").writeText("lexicon")
        File(dir, "openjtalk_dic").mkdirs()
        File(dir, "openjtalk_dic/sys.dic").writeText("dic")
        assertEquals("no model at all", InstallState.Corrupt, installer.verifyAgainst(descriptor))

        File(dir, "planner.onnx").writeBytes(big)
        File(dir, "gen.ort").writeBytes(big)
        assertEquals("no genstats/", InstallState.Corrupt, installer.verifyAgainst(descriptor))
        File(dir, "genstats").mkdirs()
        assertEquals("empty genstats/", InstallState.Corrupt, installer.verifyAgainst(descriptor))
        val keys = KokoroDirectVoiceCatalog.voices.map { it.id.substringAfter(':') }
        for (key in keys.drop(1)) File(dir, "genstats/$key.bin").writeText("stats")
        assertEquals("one voice missing", InstallState.Corrupt, installer.verifyAgainst(descriptor))
        File(dir, "genstats/${keys.first()}.bin").writeText("stats")
        assertEquals(InstallState.Installed, installer.verifyAgainst(descriptor))

        File(dir, "gen.ort").writeText("too small")
        assertEquals(InstallState.Corrupt, installer.verifyAgainst(descriptor))
        File(dir, "model.onnx").writeBytes(big)
        assertEquals("the unsplit model still installs", InstallState.Installed, installer.verifyAgainst(descriptor))
    }

    @Test
    fun verifyAcceptsTheV26KokoroPlanner() = runTest {
        // Issue #25: planner-rest + the text encoder every language uses replace the whole planner.
        // Neither phonemizer/ (the v26 bundle has none) nor model-format.txt is required.
        val descriptor = engineDescriptor(
            name = "kokoro-direct-v1_0",
            url = "https://test/kokoro-direct.tar.bz2",
            archiveBytes = ByteArray(0),
        )
        val dir = File(filesDir, "engines/${descriptor.name}").apply { mkdirs() }
        val big = ByteArray(2 * 1024 * 1024) { 0x42 }
        File(dir, "voices.bin").writeText("voices")
        File(dir, "tokens.txt").writeText("tokens")
        File(dir, "lexicon-zh.txt").writeText("lexicon")
        File(dir, "openjtalk_dic").mkdirs()
        File(dir, "openjtalk_dic/sys.dic").writeText("dic")
        File(dir, "gen.ort").writeBytes(big)
        File(dir, "genstats").mkdirs()
        for (key in KokoroDirectVoiceCatalog.voices.map { it.id.substringAfter(':') }) {
            File(dir, "genstats/$key.bin").writeText("stats")
        }
        File(dir, "planner-rest.ort").writeBytes(big)
        File(dir, "textenc-en.ort").writeBytes(big)
        assertEquals("no int8 ALBERT encoder", InstallState.Corrupt, installer.verifyAgainst(descriptor))
        File(dir, "textenc.ort").writeText("too small")
        assertEquals(InstallState.Corrupt, installer.verifyAgainst(descriptor))
        File(dir, "textenc.ort").writeBytes(big)
        assertEquals(InstallState.Installed, installer.verifyAgainst(descriptor))
    }

    /** A German Kokoro dir with what every layout needs: voices, tokens, model-format (no lexicon-zh, no openjtalk_dic). */
    private fun stageKokoroDeCommon(): Pair<EngineDescriptor, File> {
        val descriptor = engineDescriptor(
            name = "kokoro-de-v1_0",
            url = "https://test/kokoro-de.tar.gz",
            archiveBytes = ByteArray(0),
        )
        val dir = File(filesDir, "engines/${descriptor.name}").apply { mkdirs() }
        File(dir, "voices.bin").writeText("voices")
        File(dir, "tokens.txt").writeText("tokens")
        File(dir, "model-format.txt").writeText("qdq-int8")
        return descriptor to dir
    }

    @Test
    fun verifyAcceptsTheGermanKokoroWholeModel() = runTest {
        // The v25 German bundle: model.onnx, no streaming files.
        val (descriptor, dir) = stageKokoroDeCommon()
        assertEquals("no model at all", InstallState.Corrupt, installer.verifyAgainst(descriptor))
        File(dir, "model.onnx").writeText("too small")
        assertEquals(InstallState.Corrupt, installer.verifyAgainst(descriptor))
        File(dir, "model.onnx").writeBytes(ByteArray(2 * 1024 * 1024) { 0x42 })
        assertEquals(InstallState.Installed, installer.verifyAgainst(descriptor))
        File(dir, "model-format.txt").delete()
        assertEquals("model-format.txt is required", InstallState.Corrupt, installer.verifyAgainst(descriptor))
    }

    @Test
    fun verifyAcceptsTheGermanKokoroStreamingLayout() = runTest {
        // Issue #35: the v28 German bundle is the v26 layout with one voice's
        // stats (genstats/thorsten.bin), no textenc-en and no model.onnx.
        val (descriptor, dir) = stageKokoroDeCommon()
        val big = ByteArray(2 * 1024 * 1024) { 0x42 }
        File(dir, "planner-rest.ort").writeBytes(big)
        File(dir, "textenc.ort").writeBytes(big)
        File(dir, "gen.ort").writeBytes(big)
        assertEquals("no genstats/", InstallState.Corrupt, installer.verifyAgainst(descriptor))
        File(dir, "genstats").mkdirs()
        File(dir, "genstats/thorsten.bin").writeBytes(ByteArray(0))
        assertEquals("empty stats", InstallState.Corrupt, installer.verifyAgainst(descriptor))
        File(dir, "genstats/thorsten.bin").writeText("stats")
        assertEquals(InstallState.Installed, installer.verifyAgainst(descriptor))

        File(dir, "textenc.ort").delete()
        assertEquals("no text encoder", InstallState.Corrupt, installer.verifyAgainst(descriptor))
        File(dir, "textenc.onnx").writeBytes(big)
        assertEquals("a graph may be .onnx", InstallState.Installed, installer.verifyAgainst(descriptor))
        File(dir, "gen.ort").writeText("too small")
        assertEquals("graph-less", InstallState.Corrupt, installer.verifyAgainst(descriptor))
    }

    /** Write a complete KittenDirect on-disk layout into [dir]. */
    private fun stageKittenDirectLayout(dir: File) {
        File(dir, "planner.onnx").writeBytes(ByteArray(2 * 1024 * 1024) { 0x42 })
        File(dir, "gen.onnx").writeBytes(ByteArray(2 * 1024 * 1024) { 0x43 })
        File(dir, "genstats").mkdirs()
        for (name in KITTEN_DIRECT_VOICES) File(dir, "genstats/$name.bin").writeText("norms-$name")
        File(dir, "phonemizer/arm64-v8a").mkdirs()
        File(dir, "phonemizer/arm64-v8a/libttsespeak.so").writeText("elf")
        val dataDir = File(dir, "phonemizer/espeak-ng-data").apply { mkdirs() }
        // The core files English phonemization needs — verifyKittenDirectLayout
        // checks for these specifically (so the APK's old English-only tree
        // passes), not a raw entry count.
        for (f in listOf("phondata", "phonindex", "phontab", "intonations", "en_dict")) {
            File(dataDir, f).writeText(f)
        }
        File(dataDir, "lang").mkdirs()
        File(dataDir, "lang/en").writeText("en")
        File(dataDir, "voices").mkdirs()
        File(dataDir, "voices/f1").writeText("f1")
        val voicesDir = File(dir, "voices").apply { mkdirs() }
        for (name in listOf("bella", "jasper", "luna", "bruno", "rosie", "hugo", "kiki", "leo")) {
            File(voicesDir, "$name.bin").writeText("voice-$name")
        }
    }

    // -- idempotent re-install ---------------------------------------------

    @Test
    fun reinstallReplacesPreviousFilesAtomically() = runTest {
        // First install.
        val v1Layout = KITTEN_LAYOUT.toMutableMap().apply {
            this["voices/bella.bin"] = "v1".toByteArray()
        }
        val v1Descriptor = stageBundle(v1Layout)
        val first = installer.install(v1Descriptor) {}
        assertTrue("first install should succeed, got $first", first.isSuccess)
        assertEquals(
            "v1",
            File(filesDir, "engines/${v1Descriptor.name}/voices/bella.bin").readText(),
        )

        // Second install with new content at the same URL.
        val v2Layout = KITTEN_LAYOUT.toMutableMap().apply {
            this["voices/bella.bin"] = "v2 fresh".toByteArray()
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
            File(filesDir, "engines/${v1Descriptor.name}/voices/bella.bin").readText(),
        )
        // Native handle was released before the reinstall touched the
        // existing engine dir.
        assertTrue(
            "reinstall should release the native handle before deleting model files",
            fakeEngine.released,
        )
    }

    /**
     * Issue #38: a Pocket voice embedding (`voice_cache/<voice>.emb`) belongs
     * to one weights version. An update must never leave the old install's
     * cache next to the new weights: a file the app wrote itself is gone, and
     * one the new archive ships is the archive's.
     */
    @Test
    fun anUpdateLeavesNoFileFromTheOldInstallBehind() = runTest {
        val v1Descriptor = stageBundle(KITTEN_LAYOUT)
        assertTrue(installer.install(v1Descriptor) {}.isSuccess)
        val dir = File(filesDir, "engines/${v1Descriptor.name}")
        // Written by the app under the old weights, as PocketEngine does on first use.
        File(dir, "voice_cache").mkdirs()
        File(dir, "voice_cache/alba.emb").writeText("old weights")
        File(dir, "voice_cache/mary.emb").writeText("old weights")

        val v2Archive = buildArchive(
            KITTEN_LAYOUT + ("voice_cache/alba.emb" to "shipped with v2".toByteArray()),
            archiveRootName = ARCHIVE_ROOT,
        )
        fetcher.payloads[v1Descriptor.archive.url] = v2Archive
        val v2Descriptor = v1Descriptor.copy(
            archive = v1Descriptor.archive.copy(sha256 = sha256Hex(v2Archive), sizeBytes = v2Archive.size.toLong()),
            downloadSizeBytes = v2Archive.size.toLong(),
        )
        assertTrue(installer.install(v2Descriptor) {}.isSuccess)

        assertEquals("shipped with v2", File(dir, "voice_cache/alba.emb").readText())
        assertFalse("the old install's own cache file must not survive", File(dir, "voice_cache/mary.emb").exists())
    }

    @Test
    fun leftoverFullyDownloadedArchiveInstallsWithoutRefetching() = runTest {
        // A previous attempt downloaded the whole archive, then failed after
        // the download (e.g. disk full during extraction — the installer
        // keeps the archive for resume). A resume request for
        // `bytes=<totalBytes>-` would be HTTP 416 from a real server; the
        // installer must skip the network entirely. Prove it by NOT
        // registering the URL — any fetch attempt throws. kitten-direct
        // name so post-install layout verification routes to
        // verifyKittenDirectLayout (same convention as stageBundle).
        val archive = buildArchive(KITTEN_LAYOUT, archiveRootName = ARCHIVE_ROOT)
        val descriptor = engineDescriptor(
            name = "kitten-direct-v0_8",
            url = "https://test/kitten-direct/bundle.tar.bz2",
            archiveBytes = archive,
        )
        val archiveTmp = File(filesDir, "engines/${descriptor.name}.archive.tmp")
        archiveTmp.parentFile!!.mkdirs()
        archiveTmp.writeBytes(archive)

        val result = installer.install(descriptor) {}

        assertTrue("install from leftover archive should succeed, got $result", result.isSuccess)
        assertTrue(File(filesDir, "engines/${descriptor.name}/planner.onnx").isFile)
        assertFalse("archive scratch should be consumed", archiveTmp.exists())
    }

    @Test
    fun failedUpdateKeepsExistingEngineIntact() = runTest {
        val v1Descriptor = stageBundle(KITTEN_LAYOUT)
        val first = installer.install(v1Descriptor) {}
        assertTrue("first install should succeed, got $first", first.isSuccess)

        // Update attempt whose download fails (URL no longer registered).
        fetcher.payloads.remove(v1Descriptor.archive.url)
        val second = installer.install(v1Descriptor) {}
        assertTrue("expected update failure, got $second", second.isFailure)

        // The previously-working engine must survive the failed update.
        val engineDir = File(filesDir, "engines/${v1Descriptor.name}")
        assertTrue("engine dir should survive a failed update", engineDir.isDirectory)
        assertEquals("voice-bella", File(engineDir, "voices/bella.bin").readText())
        assertEquals(InstallState.Installed, installer.verifyAgainst(v1Descriptor))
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
        val descriptor = stageBundle(KITTEN_LAYOUT)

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
        val archive = buildArchive(KITTEN_LAYOUT, archiveRootName = ARCHIVE_ROOT)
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
        val descriptor = stageBundle(KITTEN_LAYOUT)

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
                "kokoro-direct-v1_0" to { released += "kokoro" },
                "pocket-tts-en-v2026_04" to { released += "pocket" },
            ),
        )

        handle.release("pocket-tts-en-v2026_04")
        assertEquals(listOf("pocket"), released)

        // A name nothing claims releases everything rather than deleting a
        // mapped model out from under an unwired engine.
        released.clear()
        handle.release("some-future-engine")
        assertEquals(listOf("kokoro", "pocket"), released)
    }

    @Test
    fun theRoutingHandleReleasesOnlyTheNamedPack() {
        val released = mutableListOf<String>()
        val handle = NativeEngineHandle.routing(
            mapOf(
                "vits" to { released += "vits" },
                "kokoro" to { released += "kokoro" },
            ),
            mapOf("vits" to { id: String -> released += "vits:$id" }),
        )

        handle.releasePack("vits", "en-jenny")
        assertEquals(listOf("vits:en-jenny"), released)

        // An engine with no pack releaser releases as a whole.
        released.clear()
        handle.releasePack("kokoro", "x")
        assertEquals(listOf("kokoro"), released)
    }

    @Test
    fun anUpdateReleasesOnlyTheEngineBeingReplaced() = runTest {
        val descriptor = stageBundle(KITTEN_LAYOUT)
        assertTrue(installer.install(descriptor) {}.isSuccess)
        // Fresh install: nothing to replace, so nothing released.
        assertTrue(fakeEngine.releasedEngines.isEmpty())

        assertTrue(installer.install(descriptor) {}.isSuccess)

        assertEquals(listOf(descriptor.name), fakeEngine.releasedEngines)
    }

    @Test
    fun aPackUpdateReleasesOnlyThatPack() = runTest {
        val pack = stagePack(VITS_PACK_LAYOUT)
        assertTrue(installer.installPack(pack) {}.isSuccess)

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
        val descriptor = stageBundle(KITTEN_LAYOUT)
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

    @Test
    fun exactlyEnoughFreeSpaceInstalls() = runTest {
        val descriptor = stageBundle(KITTEN_LAYOUT)
        installer.usableSpaceOverride = descriptor.archive.sizeBytes +
            descriptor.installedSizeBytes + EngineInstaller.FREE_SPACE_MARGIN_BYTES

        assertTrue(installer.install(descriptor) {}.isSuccess)
    }

    @Test
    fun aResumedDownloadOnlyNeedsRoomForTheRest() = runTest {
        // Half the archive is already on disk from an aborted attempt, so the
        // check must not demand room for the whole archive again.
        val descriptor = stageBundle(KITTEN_LAYOUT)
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
        val descriptor = stageBundle(KITTEN_LAYOUT)
        fetcher.streams[descriptor.archive.url] = { FailingAfterStream(1024, IOException("connection reset")) }
        assertTrue(installer.install(descriptor) {}.isFailure)
        val failed = installer.state(descriptor.name).value as InstallState.Failed
        assertEquals(1024L, failed.partialDownloadBytes)

        assertEquals(InstallState.NotInstalled, installer.verifyAgainst(descriptor))
        assertEquals(failed, installer.state(descriptor.name).value)
    }

    @Test
    fun aProbeAfterAFailedUpdateReportsTheOldInstallButKeepsTheError() = runTest {
        val descriptor = stageBundle(KITTEN_LAYOUT)
        assertTrue(installer.install(descriptor) {}.isSuccess)
        val update = descriptor.copy(archive = descriptor.archive.copy(url = "https://test/kitten-direct/v2.tar.bz2"))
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
        val installed = File(engines, "kitten-direct-v0_8").apply { mkdirs() }
        File(installed, "planner.onnx").writeText("model")
        val strayArchive = File(engines, "pocket-tts-en-v2026_04.archive.tmp").apply { writeText("partial") }
        val strayScratch = File(engines, "pocket-tts-en-v2026_04.tmp").apply { mkdirs() }
        File(strayScratch, "half.onnx").writeText("half")
        val packs = File(engines, "${VoicePackCatalog.VITS_MARMALADE_ENGINE}/packs").apply { mkdirs() }
        val installedPack = File(packs, "sv-nst-medium").apply { mkdirs() }
        val strayPackArchive = File(packs, "sv-nst-medium.archive.tmp").apply { writeText("partial") }

        TestInstaller(EngineFilesDir { filesDir }, FakeNativeEngineHandle(), FakeHttpFetcher())

        assertFalse(strayArchive.exists())
        assertFalse(strayScratch.exists())
        assertFalse(strayPackArchive.exists())
        assertTrue(File(installed, "planner.onnx").isFile)
        assertTrue(installedPack.isDirectory)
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
        // to (same convention as stageBundle using the real Kitten name).
        id = VoicePackCatalog.UK_LADA_X_LOW.id,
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
     * descriptor. Uses the KittenDirect engine name + archive-root convention
     * so the post-install verify routes to verifyKittenDirectLayout.
     */
    private fun stageBundle(files: Map<String, ByteArray>): EngineDescriptor {
        val archive = buildArchive(files, archiveRootName = ARCHIVE_ROOT)
        val descriptor = engineDescriptor(
            name = "kitten-direct-v0_8",
            url = "https://test/kitten-direct/bundle.tar.bz2",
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
        descriptionRes = R.string.engine_kitten_desc,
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
        licenseSummaryRes = R.string.engine_kitten_license,
        taglineRes = R.string.engine_kitten_tagline,
        speedTier = SpeedTier.FAST,
        quality = QualityGrade.GOOD,
        languageCodes = listOf("en"),
    )

    companion object {
        /** Wrapper dir of a VITS pack archive (`<packId>/…`). */
        private val VITS_PACK_ROOT = "${VoicePackCatalog.UK_LADA_X_LOW.id}/"

        /** Stand-in pack config — the installer only checks it's non-empty. */
        private const val PACK_CONFIG_JSON = """{"audio":{"sample_rate":16000}}"""

        /** Minimal-but-valid pack payload: oversize model + config + card. */
        private val VITS_PACK_LAYOUT: Map<String, ByteArray> = buildMap {
            put("model.onnx", ByteArray(1_500_000) { (it and 0xFF).toByte() })
            put("model.onnx.json", PACK_CONFIG_JSON.toByteArray())
            put("MODEL_CARD", "# card".toByteArray())
            put("PROVENANCE.md", "# provenance".toByteArray())
        }

        // Wrapper directory name used by the production Kitten Direct archive.
        // The installer strips this prefix during extraction; the test
        // archives mirror the same layout.
        internal const val ARCHIVE_ROOT = "kitten-direct-v0_8/"

        // The 8 KittenDirect voices (lowercased displayNames) the installer's
        // verifyKittenDirectLayout requires under voices/.
        private val KITTEN_DIRECT_VOICES =
            listOf("bella", "jasper", "luna", "bruno", "rosie", "hugo", "kiki", "leo")

        /**
         * Synthetic KittenDirect payload large enough to pass the post-install
         * verification: planner.onnx and gen.onnx > 1 MB and the 8 voices'
         * style and norm tables, plus the legacy phonemizer tree real bundles
         * still carry (ignored by the check).
         */
        internal val KITTEN_LAYOUT: Map<String, ByteArray> = buildMap {
            // 1.1 MB each so they clear the 1 MB MIN_MODEL_BYTES floor. Bytes
            // don't matter — the installer only checks the archive's sha, not
            // the graphs' contents.
            put("planner.onnx", ByteArray(1_100_000) { (it and 0xFF).toByte() })
            put("gen.onnx", ByteArray(1_100_000) { (it * 7 and 0xFF).toByte() })
            put("phonemizer/arm64-v8a/libttsespeak.so", "elf".toByteArray())
            // The core espeak files English phonemization needs — checked
            // specifically by verifyKittenDirectLayout (so the APK's old
            // English-only tree passes) rather than a raw entry count.
            for (f in listOf("phondata", "phonindex", "phontab", "intonations", "en_dict")) {
                put("phonemizer/espeak-ng-data/$f", f.toByteArray())
            }
            put("phonemizer/espeak-ng-data/lang/en", "en".toByteArray())
            put("phonemizer/espeak-ng-data/voices/f1", "f1".toByteArray())
            for (name in KITTEN_DIRECT_VOICES) {
                put("voices/$name.bin", "voice-$name".toByteArray())
                put("genstats/$name.bin", "norms-$name".toByteArray())
            }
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

    /** When set, what the free-space check sees instead of the real volume. */
    var usableSpaceOverride: Long? = null

    override fun usableSpaceBytes(dir: File): Long = usableSpaceOverride ?: super.usableSpaceBytes(dir)

    /** When set, runs each folder rename of the final swap: `rename` does the real one. */
    var onRename: ((from: File, to: File, rename: () -> Boolean) -> Boolean)? = null

    override fun renameDir(from: File, to: File): Boolean =
        onRename?.invoke(from, to) { super.renameDir(from, to) } ?: super.renameDir(from, to)
}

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
 * it — mirrors the production bundle's `kitten-direct-v0_8/` wrapper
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
