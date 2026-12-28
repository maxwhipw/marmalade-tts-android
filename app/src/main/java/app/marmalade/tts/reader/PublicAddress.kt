package app.marmalade.tts.reader

import java.net.Inet4Address
import java.net.Inet6Address
import java.net.IDN
import java.net.InetAddress
import java.util.Locale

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
 * requires every address to be public. [PublicPeerSockets] checks again once
 * connected: a name rebound to a private address inside that window gets a
 * connection, but nothing is sent over it (#471).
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
    fun isPublicHost(host: String, isPublic: (InetAddress) -> Boolean = { PublicAddress.isPublic(it) }): Boolean {
        val bare = asciiHost(host) ?: return false
        val addresses = InetAddress.getAllByName(bare)
        return addresses.isNotEmpty() && addresses.all(isPublic)
    }

    /**
     * [host] as the connection will look it up: brackets off an IPv6 literal,
     * and a Unicode name in punycode (java.net.URL keeps `bücher.de` as typed;
     * the OkHttp that connects converts it), in lower case as it does too:
     * Android's address cache tells `A.example` from `a.example`, so the
     * connection would ask the DNS server afresh (#471). Null for an empty or
     * invalid name.
     */
    fun asciiHost(host: String): String? {
        val bare = host.removePrefix("[").removeSuffix("]")
        if (bare.isEmpty()) return null
        if (':' in bare) return bare // an IPv6 literal
        return try {
            IDN.toASCII(bare).lowercase(Locale.US).ifEmpty { null }
        } catch (e: IllegalArgumentException) {
            null
        }
    }

    /** [network]: where the phone is; without it only the address's own range is judged. */
    fun isPublic(address: InetAddress, network: LocalNetwork = LocalNetwork()): Boolean {
        if (address.isAnyLocalAddress || address.isLoopbackAddress || address.isLinkLocalAddress ||
            address.isSiteLocalAddress || address.isMulticastAddress
        ) {
            return false
        }
        val b = address.address.map { it.toInt() and 0xff }
        // NAT64 (IPv6-only networks) wraps an IPv4 address: judge that.
        if (network.nat64?.contains(address) == true) return isPublicV4(wrappedV4(b, network.nat64.length))
        if (network.here.any { address in it }) return false
        return when (address) {
            is Inet4Address -> isPublicV4(b)
            is Inet6Address -> when {
                b.take(12) == NAT64_PREFIX -> isPublicV4(b.takeLast(4))
                // The range for networks' own prefixes, this one's unknown: a /48 or a
                // /96, whose IPv4 addresses sit apart. The layout not used holds zeros.
                b.take(6) == NAT64_LOCAL_PREFIX ->
                    listOf(48, 96).map { wrappedV4(b, it) }.filter { it[0] != 0 }.let { it.isNotEmpty() && it.all(::isPublicV4) }
                // 2000::/3 is all the public internet uses; fc00::/7 and the rest aren't routed on it.
                else -> (b[0] and 0xe0) == 0x20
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

    /** The IPv4 address after a NAT64 prefix of [length] bits; byte 8 is always skipped (RFC 6052). */
    private fun wrappedV4(b: List<Int>, length: Int): List<Int> =
        b.indices.filter { it >= length / 8 && it != 8 }.take(4).map(b::get)

    private val NAT64_LOCAL_PREFIX = listOf(0, 0x64, 0xff, 0x9b, 0, 1)
    private val NAT64_PREFIX = listOf(0, 0x64, 0xff, 0x9b, 0, 0, 0, 0, 0, 0, 0, 0)
}
