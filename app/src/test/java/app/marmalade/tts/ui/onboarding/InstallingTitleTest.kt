package app.marmalade.tts.ui.onboarding

import app.marmalade.tts.R
import app.marmalade.tts.install.InstallState
import org.junit.Assert.assertEquals
import org.junit.Test

/** [installingTitleRes]: the progress step's title tells the truth (#148). */
class InstallingTitleTest {

    private val failed = InstallState.Failed("offline")
    private val downloading = InstallState.Downloading(1L, 10L, "")

    @Test
    fun whileAnythingDownloadsItSaysInstalling() {
        assertEquals(R.string.onboarding_installing_engines, installingTitleRes(listOf(InstallState.Installed, downloading)))
        assertEquals(R.string.onboarding_installing_engines, installingTitleRes(listOf(failed, null)))
    }

    @Test
    fun whenEveryDownloadFailedItSaysSo() {
        assertEquals(R.string.onboarding_install_failed, installingTitleRes(listOf(failed)))
        assertEquals(R.string.onboarding_install_failed, installingTitleRes(listOf(failed, failed)))
    }

    @Test
    fun oneInstalledEngineCompletesSetup() {
        assertEquals(R.string.onboarding_setup_complete, installingTitleRes(listOf(InstallState.Installed)))
        assertEquals(R.string.onboarding_setup_complete, installingTitleRes(listOf(failed, InstallState.Installed)))
    }

    @Test
    fun nothingToInstallIsComplete() {
        assertEquals(R.string.onboarding_setup_complete, installingTitleRes(emptyList()))
    }
}
