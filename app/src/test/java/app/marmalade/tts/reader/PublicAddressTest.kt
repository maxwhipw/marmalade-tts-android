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
        )
        for (ip in refused) assertFalse(ip, public(ip))
    }

    @Test
    fun `public addresses pass`() {
        val allowed = listOf(
            "93.184.216.34", "1.1.1.1", "8.8.8.8", "100.63.255.255", "100.128.0.1", "172.15.0.1",
            "172.32.0.1", "192.169.0.1", "2606:4700::1111", "2001:4860:4860::8888", "64:ff9b::808:808",
        )
        for (ip in allowed) assertEquals(ip, true, public(ip))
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
        assertEquals("example.com", PublicAddress.asciiHost("example.com"))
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
