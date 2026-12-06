package app.marmalade.tts.ui.screen

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import app.marmalade.tts.R
import app.marmalade.tts.install.InstallFailure
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Each install failure's text on the engine cards, pack rows and setup (#349). */
@RunWith(RobolectricTestRunner::class)
class InstallFailureTextTest {

    private val context = ApplicationProvider.getApplicationContext<Context>()

    @Test
    fun `a connection problem says the server couldn't be reached`() {
        assertEquals(
            "Couldn't reach the download server. Check your connection and try again.",
            context.getString(installFailureRes(InstallFailure.CONNECTION)),
        )
    }

    @Test
    fun `other failures keep their text`() {
        assertEquals(R.string.install_error_not_available, installFailureRes(InstallFailure.NOT_AVAILABLE))
        assertEquals(R.string.install_error_no_space, installFailureRes(InstallFailure.NO_SPACE))
        assertEquals("Install failed", context.getString(installFailureRes(null)))
    }
}
