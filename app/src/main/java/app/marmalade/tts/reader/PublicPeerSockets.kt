package app.marmalade.tts.reader

import java.io.IOException
import java.net.InetAddress
import java.net.Socket
import javax.net.ssl.SSLSocketFactory

/**
 * Starts TLS only with a peer whose address [isPublic] (#471). The reader
 * checks a host's addresses before it connects, but Android's HTTP client
 * looks the name up again, and an attacker's DNS server may answer
 * differently the second time. The client hands each connected socket here
 * before a byte is sent, so such a connection is closed unused.
 *
 * The connection itself has been made by then, which this can't prevent:
 * Android's client offers no way to choose the address. The lookup being
 * cached for about two seconds keeps that to an unlucky or well-timed moment.
 */
internal class PublicPeerSockets(
    private val tls: SSLSocketFactory,
    private val isPublic: (InetAddress) -> Boolean,
) : SSLSocketFactory() {

    override fun createSocket(socket: Socket, host: String?, port: Int, autoClose: Boolean): Socket {
        if (!isPublic(socket.inetAddress)) {
            socket.close()
            throw IOException("The host's address changed to one that isn't public")
        }
        return tls.createSocket(socket, host, port, autoClose)
    }

    override fun getDefaultCipherSuites(): Array<String> = tls.defaultCipherSuites
    override fun getSupportedCipherSuites(): Array<String> = tls.supportedCipherSuites

    // Would connect by themselves, unchecked. An HTTP client only layers TLS over its own socket.
    override fun createSocket(host: String?, port: Int): Socket = refuse()
    override fun createSocket(host: String?, port: Int, localHost: InetAddress?, localPort: Int): Socket = refuse()
    override fun createSocket(host: InetAddress?, port: Int): Socket = refuse()
    override fun createSocket(address: InetAddress?, port: Int, localAddress: InetAddress?, localPort: Int): Socket = refuse()
    private fun refuse(): Nothing = throw IOException("Only over a connected socket")
}
