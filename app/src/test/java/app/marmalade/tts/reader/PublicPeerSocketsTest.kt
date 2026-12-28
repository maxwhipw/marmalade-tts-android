package app.marmalade.tts.reader

import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import javax.net.ssl.SSLSocketFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** #471: a name that turns out to lead home once connected gets no TLS hello. */
class PublicPeerSocketsTest {

    private val tls = SSLSocketFactory.getDefault() as SSLSocketFactory

    @Test
    fun `a peer that isn't public is closed before a byte is sent`() {
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
            val socket = Socket(server.inetAddress, server.localPort)
            server.accept().use { peer ->
                val sockets = PublicPeerSockets(tls) { PublicAddress.isPublic(it) }
                assertThrows(IOException::class.java) { sockets.createSocket(socket, "public.example", 443, true) }
                assertTrue(socket.isClosed)
                peer.soTimeout = 5_000
                assertEquals("closed, nothing sent", -1, peer.getInputStream().read())
            }
        }
    }

    @Test
    fun `a public peer gets its TLS socket`() {
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
            val socket = Socket(server.inetAddress, server.localPort)
            val seen = ArrayList<InetAddress>()
            PublicPeerSockets(tls) { seen += it; true }.createSocket(socket, "public.example", 443, true).close()
            assertEquals(listOf(server.inetAddress), seen)
        }
    }
}
