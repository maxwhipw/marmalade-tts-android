package app.marmalade.tts.install

import app.marmalade.tts.BuildConfig
import org.junit.Assert.assertEquals
import org.junit.Test

class EngineDownloadRouteTest {

    private val pocket = PocketBundleReleases.url("pocket-tts-de")

    @Test
    fun anRcWithABaseFetchesEveryCatalogDownloadFromTagAndFileUnderIt() {
        val base = "https://mirror.example/tts-rc-mirror"
        val release = PocketBundleReleases.byRoot.getValue("pocket-tts-de")
        assertEquals("$base/${PocketBundleReleases.TAG}/${release.file}", EngineDownloadRoute.resolve(pocket, base))
        // A trailing slash on the base doesn't double up.
        assertEquals("$base/${PocketBundleReleases.TAG}/${release.file}", EngineDownloadRoute.resolve(pocket, "$base/"))
        // Every catalog entry, all flavours and developer mode included (Small
        // Pocket's selected size), moves under the base.
        val urls = EngineCatalog.all.map { it.archive.url } + VoicePackCatalog.all.map { it.archive.url }
        urls.forEach { url ->
            val tagAndFile = url.removePrefix(EngineDownloadRoute.ENGINES_RELEASES)
            assertEquals(url, "$base/$tagAndFile", EngineDownloadRoute.resolve(url, base))
        }
    }

    @Test
    fun withoutABaseEveryUrlIsFetchedAsWritten() {
        assertEquals(pocket, EngineDownloadRoute.resolve(pocket, ""))
        // Unit tests build the debug variant, where the base is never set.
        assertEquals("", BuildConfig.RC_DOWNLOAD_BASE)
        assertEquals(pocket, EngineDownloadRoute.resolve(pocket))
    }

    @Test
    fun urlsOutsideTheEnginesReleasesAreNeverRerouted() {
        val base = "https://mirror.example/tts-rc-mirror"
        listOf(
            "https://raw.githubusercontent.com/maxwhipw/marmalade-tts-android-engines/main/cloud-providers.json",
            "https://github.com/someone-else/repo/releases/download/v1/file.tar.gz",
            "https://example.com/article",
        ).forEach { assertEquals(it, EngineDownloadRoute.resolve(it, base)) }
    }
}
