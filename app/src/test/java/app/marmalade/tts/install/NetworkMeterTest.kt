package app.marmalade.tts.install

import android.Manifest
import android.app.Application
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** The automatic updates' network check (#270): without its permission, never unmetered. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class NetworkMeterTest {

    @Test
    fun `without ACCESS_NETWORK_STATE every network counts as metered`() = runTest {
        val app: Application = ApplicationProvider.getApplicationContext()
        // The merged manifest declares it (#270); deny it as a build without it would.
        shadowOf(app).denyPermissions(Manifest.permission.ACCESS_NETWORK_STATE)
        assertEquals(false, AndroidNetworkMeter(app).unmetered.first())
    }
}
