package app.marmalade.tts.service

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import app.marmalade.tts.engine.api.CloudHttpException
import java.io.IOException
import java.net.NoRouteToHostException
import java.net.UnknownHostException

/** What Android says about the internet, for a cloud voice that may not be reachable (#317, #319). */
internal object NetworkState {

    /** No network at all. Not "unvalidated": a network that blocks Android's own check can still reach a provider. */
    fun none(context: Context): Boolean = manager(context).activeNetwork == null

    /**
     * Whether [failure] of a cloud voice looks like no internet rather than
     * the provider's doing: nothing answered, and either the host couldn't be
     * found or Android hasn't validated the connection. An HTTP error, a
     * missing key or bad audio never does.
     */
    fun looksOffline(context: Context, failure: Throwable): Boolean {
        val causes = generateSequence(failure) { it.cause }.take(5).toList()
        if (causes.any { it is CloudHttpException } || causes.none { it is IOException }) return false
        return causes.any { it is UnknownHostException || it is NoRouteToHostException } || !validated(context)
    }

    private fun validated(context: Context): Boolean = manager(context).run {
        getNetworkCapabilities(activeNetwork)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
    }

    private fun manager(context: Context) = context.getSystemService(ConnectivityManager::class.java)
}
