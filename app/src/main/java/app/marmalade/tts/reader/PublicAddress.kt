package app.marmalade.tts.reader

import java.net.Inet4Address
import java.net.Inet6Address
import java.net.IDN
import java.net.InetAddress

/**
 * Is a host on the public internet? The reader asks before every hop of
 * every link it fetches, the user's own shares included (#128 SEC-6, #144):
 * a link must not reach the phone itself, the home network, a VPN's private
 * range (Tailscale's 100.64/10) or any other address that isn't routed
 * publicly.
 *
 * The check resolves the name the same way the connection will
 * ([InetAddress.getAllByName]; Android caches the answer for a couple of
 * seconds, which keeps a DNS-rebinding window narrow but not closed) and
 * requires every address to be public. A name rebound to a private address
 * inside that window still gets no request: every hop is https, and the
 * device there can't present a certificate for the name, so the TLS
 * handshake fails before anything is sent (B L5).
 */
internal object PublicAddress {

    /**
     * Does [link]'s authority hold user info (`user@`) or a backslash? A link
     * from another app with either is refused: java.net.URL and the OkHttp
     * under Android's HttpURLConnection read such an authority differently.
     * For `https://127.0.0.1\@public.example/` Android's URL reports the host
     * public.example, which passes [isPublicHost], while OkHttp, treating
     * the backslash as a slash, connects to 127.0.0.1. A reader link never
     * needs either.
     *
     * Read from the raw string, not a parsed URL: parsers disagree here (the
     * JDK's URL rejects that link outright, Android's accepts it). [link] may
     * be a redirect's relative Location; one with no `//` authority has none.
     */
    fun hasAmbiguousAuthority(link: String): Boolean =
        authorityOf(link)?.let { '@' in it || '\\' in it } ?: false

    /** The `//authority` part of [link] as java.net.URL delimits it (up to `/`, `?` or `#`), or null. */
    fun authorityOf(link: String): String? = AUTHORITY.find(link.trim())?.groupValues?.get(1)

    private val AUTHORITY = Regex("""^(?:[A-Za-z][A-Za-z0-9+.-]*:)?//([^/?#]*)""")

    /**
     * Throws [java.net.UnknownHostException] when [host] doesn't resolve, and
     * a SecurityException where network access is revoked. Nothing is sent
     * either way; the reader reports them as a network failure, since being
     * offline is the usual cause and every share now passes through here.
     */
    fun isPublicHost(host: String): Boolean {
        val bare = asciiHost(host) ?: return false
        val addresses = InetAddress.getAllByName(bare)
        return addresses.isNotEmpty() && addresses.all(::isPublic)
    }

    /**
     * [host] as the connection will look it up: brackets off an IPv6 literal,
     * and a Unicode name in punycode (java.net.URL keeps `bücher.de` as typed;
     * the OkHttp that connects converts it). Null for an empty or invalid name.
     */
    fun asciiHost(host: String): String? {
        val bare = host.removePrefix("[").removeSuffix("]")
        if (bare.isEmpty()) return null
        if (':' in bare) return bare // an IPv6 literal
        return try {
            IDN.toASCII(bare).ifEmpty { null }
        } catch (e: IllegalArgumentException) {
            null
        }
    }

    fun isPublic(address: InetAddress): Boolean {
        if (address.isAnyLocalAddress || address.isLoopbackAddress || address.isLinkLocalAddress ||
            address.isSiteLocalAddress || address.isMulticastAddress
        ) {
            return false
        }
        val b = address.address.map { it.toInt() and 0xff }
        return when (address) {
            is Inet4Address -> isPublicV4(b)
            is Inet6Address -> when {
                (b[0] and 0xfe) == 0xfc -> false // fc00::/7, unique local
                // 64:ff9b::/96 (NAT64, IPv6-only networks): judge the IPv4 inside.
                b.take(12) == NAT64_PREFIX -> isPublicV4(b.takeLast(4))
                else -> true
            }
            else -> false
        }
    }

    /** Private ranges InetAddress doesn't flag itself. */
    private fun isPublicV4(b: List<Int>): Boolean = when {
        b[0] == 0 || b[0] == 10 || b[0] == 127 -> false
        b[0] == 100 && b[1] in 64..127 -> false // carrier-grade NAT, Tailscale
        b[0] == 169 && b[1] == 254 -> false
        b[0] == 172 && b[1] in 16..31 -> false
        b[0] == 192 && b[1] == 168 -> false
        b[0] == 192 && b[1] == 0 && b[2] == 0 -> false // IETF protocol assignments
        b[0] == 198 && b[1] in 18..19 -> false // benchmarking
        b[0] >= 224 -> false // multicast, reserved, broadcast
        else -> true
    }

    private val NAT64_PREFIX = listOf(0, 0x64, 0xff, 0x9b, 0, 0, 0, 0, 0, 0, 0, 0)
}
