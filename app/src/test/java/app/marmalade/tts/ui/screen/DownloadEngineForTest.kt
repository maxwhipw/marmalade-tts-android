package app.marmalade.tts.ui.screen

import app.marmalade.tts.data.EmptyVoice
import app.marmalade.tts.data.RetiredKitten
import app.marmalade.tts.install.EngineCatalog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * An empty alias's note (#294): "Download" when its engine isn't on the phone
 * and Engines offers it (Max 2026-12-02 C), else "Pick a voice".
 */
class DownloadEngineForTest {

    private val visible = EngineCatalog.visibleTo(showDeveloper = false, flavor = "fdroid").mapTo(HashSet()) { it.name }
    private val listed = visible.first()

    @Test
    fun anEngineEnginesListsIsDownloaded() {
        assertEquals(listed, downloadEngineFor(EmptyVoice.NotDownloaded(listed), visible))
    }

    @Test
    fun aGraceEngineNothingOffersPicksAVoice() {
        assertNull(downloadEngineFor(EmptyVoice.NotDownloaded(RetiredKitten.ENGINE), visible))
    }

    @Test
    fun otherReasonsPickAVoice() {
        assertNull(downloadEngineFor(EmptyVoice.NoVoice, visible))
        assertNull(downloadEngineFor(EmptyVoice.HiddenLanguage("hi"), visible))
        assertNull(downloadEngineFor(null, visible))
    }
}
