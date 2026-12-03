package app.marmalade.tts.service

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.test.core.app.ApplicationProvider
import app.marmalade.tts.engine.api.CloudHttpException
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowNetworkCapabilities
import java.io.IOException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

@RunWith(RobolectricTestRunner::class)
class NetworkStateTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val manager = context.getSystemService(ConnectivityManager::class.java)

    private fun validated(yes: Boolean) {
        val capabilities = ShadowNetworkCapabilities.newInstance()
        if (yes) shadowOf(capabilities).addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        shadowOf(manager).setNetworkCapabilities(manager.activeNetwork, capabilities)
    }

    @Test
    fun `a failure looks offline when the host can't be found or Android hasn't validated the connection`() {
        validated(true)
        assertTrue(NetworkState.looksOffline(context, UnknownHostException("x")))
        assertTrue(NetworkState.looksOffline(context, RuntimeException(NoRouteToHostException("x"))))
        assertFalse(NetworkState.looksOffline(context, SocketTimeoutException("x")))
        validated(false)
        assertTrue(NetworkState.looksOffline(context, SocketTimeoutException("x")))
    }

    @Test
    fun `an answer from the provider, a missing key or bad audio never does`() {
        validated(false)
        assertFalse(NetworkState.looksOffline(context, CloudHttpException(503)))
        assertFalse(NetworkState.looksOffline(context, IOException("wrapped", CloudHttpException(401))))
        assertFalse(NetworkState.looksOffline(context, IllegalStateException("no key")))
    }

    @Test
    fun `no network is none at all, not an unvalidated one`() {
        validated(false)
        assertFalse(NetworkState.none(context))
        shadowOf(manager).setDefaultNetworkActive(false)
        assertTrue(NetworkState.none(context))
    }
}
