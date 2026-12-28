package app.marmalade.tts.reader

import android.content.Context
import android.net.ConnectivityManager
import android.os.Build
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface

/**
 * What [PublicAddress] can't tell from an address alone (#474): the phone's
 * own addresses and the home network it is on, which with IPv6 are globally
 * routed ones, and how an IPv6-only network wraps IPv4 addresses.
 */
internal class LocalNetwork(
    /** The phone's own IPv4 addresses, and the IPv6 networks it is on. */
    val here: List<Prefix> = emptyList(),
    /** The network's own NAT64 prefix, when it has one. */
    val nat64: Prefix? = null,
) {
    /** The addresses that share [address]'s first [length] bits. */
    class Prefix(address: InetAddress, val length: Int) {
        private val bytes = address.address

        operator fun contains(address: InetAddress): Boolean {
            val other = address.address
            if (other.size != bytes.size) return false
            return (0 until length).all { bit ->
                val mask = 0x80 shr (bit % 8)
                (bytes[bit / 8].toInt() and mask) == (other[bit / 8].toInt() and mask)
            }
        }
    }

    companion object {
        /** As the phone is connected right now; what can't be read is left out. */
        fun now(context: Context): LocalNetwork = LocalNetwork(
            here = runCatching {
                NetworkInterface.getNetworkInterfaces().toList().flatMap { it.interfaceAddresses }.mapNotNull {
                    it.address?.let { own -> prefixOf(own, it.networkPrefixLength.toInt()) }
                }
            }.getOrDefault(emptyList()),
            nat64 = runCatching { nat64(context) }.getOrNull(),
        )

        /**
         * What [own], one of the phone's addresses, rules out. For IPv6 its whole
         * network, a /64 at the widest: the devices at home. For IPv4 only the
         * address itself: private ranges are refused anyway, and where phones get
         * public IPv4 addresses (a campus) the neighbours can be ordinary websites.
         */
        fun prefixOf(own: InetAddress, networkLength: Int): Prefix =
            if (own is Inet4Address) Prefix(own, 32) else Prefix(own, networkLength.coerceIn(64, 128))

        /** Android says from 11 on. Before that only the well-known prefixes are recognised. */
        private fun nat64(context: Context): Prefix? {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
            val manager = context.getSystemService(ConnectivityManager::class.java)
            return manager.getLinkProperties(manager.activeNetwork)?.nat64Prefix?.let { Prefix(it.address, it.prefixLength) }
        }
    }
}
