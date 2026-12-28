package app.marmalade.tts.reader

import java.net.InetAddress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** #128 (SEC-6): which addresses a link from another app may reach. IP literals only, so no DNS. */
class PublicAddressTest {

    private fun public(ip: String) = PublicAddress.isPublic(InetAddress.getByName(ip))

    @Test
    fun `the phone, the home network and private ranges are refused`() {
        val refused = listOf(
            "127.0.0.1", "127.8.9.10", "0.0.0.0", "10.0.0.1", "172.16.0.1", "172.31.255.255",
            "192.168.1.1", "169.254.169.254", "100.64.0.1", "100.100.100.100", "100.127.255.254",
            "192.0.0.8", "198.18.0.1", "224.0.0.251", "255.255.255.255", "240.0.0.1",
            "::1", "::", "fe80::1", "fc00::1", "fd12:3456::1", "ff02::1", "::ffff:192.168.0.1",
            "64:ff9b::a00:1", "64:ff9b::c0a8:101",
            // #474: a network's own NAT64 prefix, and IPv6 the public internet doesn't use.
            "64:ff9b:1::a00:1", "64:ff9b:1::c0a8:101", "64:ff9b:1:c0a8:1:100::", "64:ff9b:1:c0a8:1:100:808:808", "::a00:1", "100::1", "4000::1",
        )
        for (ip in refused) assertFalse(ip, public(ip))
    }

    @Test
    fun `public addresses pass`() {
        val allowed = listOf(
            "93.184.216.34", "1.1.1.1", "8.8.8.8", "100.63.255.255", "100.128.0.1", "172.15.0.1",
            "172.32.0.1", "192.169.0.1", "2606:4700::1111", "2001:4860:4860::8888", "64:ff9b::808:808", "64:ff9b:1::808:808", "64:ff9b:1:808:8:800::",
        )
        for (ip in allowed) assertEquals(ip, true, public(ip))
    }

    private fun at(ip: String) = InetAddress.getByName(ip)

    /** #474: with IPv6 the phone and the devices at home have global addresses. */
    @Test
    fun `the phone's own addresses and its home network are refused`() {
        val home = LocalNetwork(
            here = listOf(
                LocalNetwork.prefixOf(at("2001:db8:1:2:aaaa::5"), 64),
                LocalNetwork.prefixOf(at("2001:db8:9::7"), 128),
                LocalNetwork.prefixOf(at("2001:db8:7::7"), 48), // wider than a /64: only the phone's /64
                LocalNetwork.prefixOf(at("93.184.216.34"), 24),
            ),
        )
        for (ip in listOf("2001:db8:1:2:aaaa::5", "2001:db8:1:2::1", "2001:db8:9::7", "2001:db8:7::1", "93.184.216.34")) {
            assertFalse(ip, PublicAddress.isPublic(at(ip), home))
        }
        for (ip in listOf("2001:db8:1:3::1", "2001:db8:9::8", "2001:db8:7:1::1", "2606:4700::1111", "93.184.216.35", "1.1.1.1")) {
            assertTrue(ip, PublicAddress.isPublic(at(ip), home))
        }
    }

    /** #474: an IPv6-only network may wrap IPv4 under a prefix of its own. */
    @Test
    fun `behind the network's own NAT64 prefix the IPv4 address inside is judged`() {
        fun network(prefix: String, length: Int) = LocalNetwork(nat64 = LocalNetwork.Prefix(at(prefix), length))
        val wide = network("2001:db8:64::", 96)
        assertFalse(PublicAddress.isPublic(at("2001:db8:64::c0a8:101"), wide))
        assertTrue(PublicAddress.isPublic(at("2001:db8:64::808:808"), wide))
        assertTrue("a private prefix of the network's own still reaches public sites", PublicAddress.isPublic(at("fd00:64::808:808"), network("fd00:64::", 96)))
        val inside = LocalNetwork(listOf(LocalNetwork.prefixOf(at("2001:db8:64::5"), 64)), nat64 = LocalNetwork.Prefix(at("2001:db8:64::"), 96))
        assertTrue("also when the prefix lies in the phone's own /64", PublicAddress.isPublic(at("2001:db8:64::808:808"), inside))
        // RFC 6052: under a /48 the IPv4 address surrounds byte 8.
        val short = network("2001:db8:64::", 48)
        assertFalse(PublicAddress.isPublic(at("2001:db8:64:c0a8:1:100::"), short))
        assertTrue(PublicAddress.isPublic(at("2001:db8:64:808:8:800::"), short))
    }

    @Test
    fun `hosts are judged by what they resolve to`() {
        assertFalse(PublicAddress.isPublicHost("127.0.0.1"))
        assertFalse(PublicAddress.isPublicHost("[::1]"))
        assertFalse(PublicAddress.isPublicHost("localhost"))
        assertFalse(PublicAddress.isPublicHost(""))
        assertEquals(true, PublicAddress.isPublicHost("93.184.216.34"))
    }

    @Test
    fun `a Unicode host is looked up in punycode, as the connection will`() {
        assertEquals("xn--bcher-kva.de", PublicAddress.asciiHost("bücher.de"))
        assertEquals("example.com", PublicAddress.asciiHost("Example.COM"))
        assertEquals("::1", PublicAddress.asciiHost("[::1]"))
        assertEquals(null, PublicAddress.asciiHost(""))
    }

    @Test
    fun `user info or a backslash in the authority is ambiguous, wherever it sits`() {
        val ambiguous = listOf(
            "https://127.0.0.1\\@public.example/x",
            "https://user:pw@public.example/",
            "HTTPS://127.0.0.1@public.example",
            "//127.0.0.1\\@public.example/x", // a scheme-relative Location
            "https://public.example\\.127.0.0.1/",
            "  https://a@public.example/",
        )
        val plain = listOf(
            "https://medium.com/@writer/post",
            "https://public.example/?next=https://a@b.example/",
            "https://public.example/#me@here",
            "/@writer/post",
            "relative\\path@x",
            "https://public.example:8443/x",
        )
        for (link in ambiguous) assertTrue(link, PublicAddress.hasAmbiguousAuthority(link))
        for (link in plain) assertFalse(link, PublicAddress.hasAmbiguousAuthority(link))
    }
}
