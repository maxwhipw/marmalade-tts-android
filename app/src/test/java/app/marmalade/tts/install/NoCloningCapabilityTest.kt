package app.marmalade.tts.install

import app.marmalade.tts.data.SmallPocket
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #241 (Max, 2026-11-19): the app distributes no voice-cloning capability, so
 * no download it offers may carry a voice encoder. Every Pocket download the
 * catalog names must be one of the builds whose contents are checked
 * encoder-free before they go up: the v35 bundles (`build_bundles.py` writes
 * them without one, `pre_upload_check.py` fails a staged archive holding one)
 * and the small models (`build_small_bundles.py` refuses one). The engines
 * refuse an install holding one too (PocketEngineInstallCheckTest), and the
 * release gate fails an APK that holds or names `mimi_encoder`
 * (`scripts/release-smoke`).
 */
class NoCloningCapabilityTest {

    private val pocketDescriptors = EngineCatalog.all.filter { !it.isPackBased }

    @Test
    fun `every Pocket download the catalog offers is a checked encoder-free build`() {
        assertTrue(pocketDescriptors.isNotEmpty())
        val small = SmallPocket.SIZES.values.associateBy { it.sha256 }
        for (descriptor in pocketDescriptors) {
            val archive = descriptor.archive
            // No older archive (one with an encoder) may count as current.
            assertTrue(descriptor.name, archive.sameContentAs.isEmpty())
            if (descriptor.name == SmallPocket.ENGINE) {
                assertNotNull(descriptor.name, small[archive.sha256])
                continue
            }
            val root = archive.archiveRoot.trimEnd('/')
            val release = PocketBundleReleases.byRoot[root]
            assertNotNull("${descriptor.name}: not a v35 bundle", release)
            assertEquals(descriptor.name, PocketBundleReleases.url(root), archive.url)
            assertEquals(descriptor.name, release!!.sha256, archive.sha256)
        }
    }

    @Test
    fun `the catalog's bundles are the build that carries a speaker projection and no encoder`() {
        // bundles.json is build_bundles.py's record of what it built: every
        // bundle a projection (so its voices are the APK's latents), and the
        // catalog's sha256s are exactly its archives'.
        val built = File("../scripts/voice-library/bundles.json").readText()
        for ((root, release) in PocketBundleReleases.byRoot) {
            val entry = Regex("\"$root\": \\{([^}]*)\\}").find(built)?.groupValues?.get(1)
            assertNotNull(root, entry)
            assertTrue(root, "\"sha256\": \"${release.sha256}\"" in entry!!)
            assertTrue(root, "\"speaker_projection_sha256\"" in entry)
            assertFalse(root, "encoder" in entry)
        }
    }
}
