package app.marmalade.tts.install

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.util.Log
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.distinctUntilChanged

/** Whether the phone's network may carry an automatic update ([AutoUpdates], #270). */
interface NetworkMeter {
    /** True while the default network is unmetered, validated, and not mobile data or roaming; false otherwise. */
    val unmetered: Flow<Boolean>
}

/**
 * An automatic update's network test (#270): unmetered
 * (NET_CAPABILITY_NOT_METERED, which a metered Wi-Fi hotspot lacks), not
 * roaming, not mobile data even on a plan the carrier marks unmetered, and
 * validated (NET_CAPABILITY_VALIDATED: Android reached the internet through
 * it), so a captive portal's Wi-Fi doesn't start a download that can only
 * fail (#307 L11).
 */
internal fun allowsAutoUpdate(notMetered: Boolean, notRoaming: Boolean, cellular: Boolean, validated: Boolean): Boolean =
    notMetered && notRoaming && !cellular && validated

/**
 * [NetworkMeter] on Android's default-network callback. Reading a network's
 * capabilities needs ACCESS_NETWORK_STATE; without it this reports false for
 * good, so nothing updates by itself.
 */
@Singleton
class AndroidNetworkMeter @Inject constructor(@ApplicationContext private val context: Context) : NetworkMeter {

    // Lint can't see the permission in the manifest until it's declared; the
    // check below keeps every call here behind it.
    @SuppressLint("MissingPermission")
    override val unmetered: Flow<Boolean> = callbackFlow {
        val granted = context.checkSelfPermission(Manifest.permission.ACCESS_NETWORK_STATE) == PackageManager.PERMISSION_GRANTED
        val manager = context.getSystemService(ConnectivityManager::class.java)
        if (!granted || manager == null) {
            Log.i(TAG, "can't read the network type (no ACCESS_NETWORK_STATE): no automatic updates")
            trySend(false)
            awaitClose { }
            return@callbackFlow
        }
        trySend(false)
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                trySend(
                    allowsAutoUpdate(
                        notMetered = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED),
                        notRoaming = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_ROAMING),
                        cellular = caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR),
                        validated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED),
                    ),
                )
            }

            override fun onLost(network: Network) {
                trySend(false)
            }
        }
        manager.registerDefaultNetworkCallback(callback)
        awaitClose { manager.unregisterNetworkCallback(callback) }
    }.distinctUntilChanged()

    private companion object {
        const val TAG = "NetworkMeter"
    }
}
