package app.marmalade.tts.reader

import android.content.Context
import android.util.Log
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.URI
import java.net.URL
import java.util.Locale
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Inject
import javax.inject.Singleton
import javax.net.ssl.HttpsURLConnection
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

// -----------------------------------------------------------------------------
// ArticleFetcher — hand-rolled HTTP GET for the reader-mode pipeline.
//
// Hand-rolled `HttpURLConnection` rather than a client library, matching the
// rest of the app (EngineInstaller, CloudApiEngine). The one thing the JDK
// client will not do for us is follow a redirect that changes protocol
// (http → https and back), which is exactly what publishers' canonical-URL
// chains do — hence the manual redirect loop below.
//
// HTTPS ONLY ON THE WIRE: the manifest sets usesCleartextTraffic="false", so
// an http:// request dies in the platform with UnknownServiceException — the
// user would be told the site is unreachable when it isn't. Rather than open
// cleartext up, every hop (the shared URL and each redirect target) is
// upgraded to https before it is requested. Nearly every site that still
// hands out http:// links serves the same page over TLS.
//
// TRACKING PARAMETERS (#128): utm_*, fbclid and the like are dropped from
// every hop before it is requested (TrackingParameters).
//
// PUBLIC HOSTS ONLY (#128 SEC-6, #144): every fetch refuses any hop, the
// first or a redirect, to a host that isn't on the public internet
// (PublicAddress): no link may point the reader at the phone or the home
// network. Nor may it carry user info or a backslash in its authority
// (PublicAddress.hasAmbiguousAuthority), where java.net.URL and the OkHttp
// that actually connects disagree on the host. The user's own shares get the
// same check: any app can send the share target a link, and Android can't
// tell that from a real share (Max, 2026-11-04: no setting to lift it).
//
// PRIVACY INVARIANT (F-Droid posture, see PRIVACY.md): this class contacts
// the URL the user shared and nothing else. There are no hardcoded
// endpoints here — no favicon service, no image proxy, no unshortener, no
// third-party reader API. The only hosts ever touched are the shared one and
// whatever it redirects to. Images referenced by the article are never
// fetched; the reader is text-only. Do not add a hostname to this file.
// (ReaderUserAgent's Wikimedia list only picks a hop's User-Agent; it is
// never a destination.)
// -----------------------------------------------------------------------------

/** Outcome of an [ArticleFetcher.fetch]. Callers get a value, never an exception. */
sealed class FetchResult {

    /**
     * Body fetched successfully.
     *
     * [bytes] is deliberately *undecoded*: charset detection belongs to the
     * extractor downstream, which weighs the BOM, [contentType]'s `charset=`
     * and the document's own `<meta charset>`. Decoding here would force a
     * guess and mangle every non-UTF-8 page.
     *
     * [finalUrl] is the URL after redirects — the correct base URI for
     * resolving relative links during extraction.
     */
    class Success(
        val bytes: ByteArray,
        val finalUrl: String,
        val statusCode: Int,
        val contentType: String?,
    ) : FetchResult()

    /** Server answered, but with a non-2xx status (404, 403 bot-wall, …). */
    data class HttpError(val code: Int) : FetchResult()

    /** DNS/TCP/TLS/timeout failure, or a URL we refuse to touch. */
    data class NetworkError(val reason: String) : FetchResult()

    /** Body exceeded [ArticleFetcher.MAX_BODY_BYTES]; reading was abandoned. */
    object TooLarge : FetchResult()

    /** Redirect chain exceeded [ArticleFetcher.MAX_REDIRECTS] hops. */
    object TooManyRedirects : FetchResult()

    /** A hop's host isn't on the public internet, or its authority is ambiguous; nothing was sent to it. */
    object NotPublic : FetchResult()

    /**
     * `Content-Type` says this is unambiguously not a web page (an image, a
     * PDF, a video). Ambiguous or absent types are *not* reported here — they
     * are fetched and handed to the extractor, which decides.
     */
    data class NotHtml(val contentType: String) : FetchResult()
}

/**
 * Fetches the raw bytes of a user-shared article URL.
 *
 * Injected by constructor (no Hilt module entry needed — the graph can build
 * it directly). Stateless and thread-safe; [fetch] does its I/O on
 * [Dispatchers.IO].
 */
@Singleton
open class ArticleFetcher internal constructor(
    /**
     * Rewrites each hop's URL just before it is requested — [upgradeToHttps]
     * in the app. Injectable because the JVM tests drive a plaintext loopback
     * server, which an https upgrade would make unreachable.
     */
    private val secureHop: (URL) -> URL,
    /** [PublicAddress.isPublic] in the app, for every address a host resolves to and the one connected to. */
    private val isPublic: (InetAddress) -> Boolean = { PublicAddress.isPublic(it) },
    /** Injectable so a JVM test can stand a loopback host in for a public one. */
    private val isPublicHost: (String) -> Boolean = { PublicAddress.isPublicHost(it, isPublic) },
    /** The whole fetch, every hop and the body included; a test shortens it. */
    private val deadlineMs: Long = DEADLINE_MS,
    /** The languages each request asks for ([AcceptLanguage]): the phone's, in the app. */
    private val locales: () -> List<Locale>,
    /** Each hop's User-Agent, by its host: [ReaderUserAgent.forHost] in the app. */
    private val userAgentFor: (String) -> String = ReaderUserAgent::forHost,
) {

    @Inject
    constructor(@ApplicationContext context: Context) : this(
        secureHop = { upgradeToHttps(it) },
        isPublic = { PublicAddress.isPublic(it, LocalNetwork.now(context)) },
        locales = AcceptLanguage::deviceLocales,
    )

    private val publicPeerSockets by lazy { PublicPeerSockets(HttpsURLConnection.getDefaultSSLSocketFactory(), isPublic) }

    /**
     * GET [url], following redirects manually, and return the raw body.
     * Every hop to a host that isn't public is refused before anything is
     * sent to it.
     *
     * Never throws: every failure mode is a [FetchResult] variant. A cancel
     * (the user left the reader) still throws, after closing the connection.
     *
     * The connect and read timeouts are per call, so a server trickling bytes
     * could hold a fetch until the size cap: [deadlineMs] bounds the whole
     * fetch. Blocking I/O doesn't see a coroutine cancel, so on a cancel or
     * the deadline the open connection is disconnected from a watcher, and
     * the blocked read throws (C L3, Fa L14, B L4). A host-name lookup has no
     * connection to close: a cancel or the deadline waits for the resolver
     * there, then the result is the time-out.
     */
    open suspend fun fetch(url: String): FetchResult = withContext(Dispatchers.IO) {
        val live = AtomicReference<HttpURLConnection?>()
        val result = withTimeoutOrNull(deadlineMs) {
            coroutineScope {
                val watcher = launch(start = CoroutineStart.UNDISPATCHED) {
                    try {
                        awaitCancellation()
                    } finally {
                        live.getAndSet(null)?.disconnect()
                    }
                }
                try {
                    fetchHops(url, live)
                } finally {
                    watcher.cancel()
                }
            }
        }
        result ?: FetchResult.NetworkError("Timed out after ${deadlineMs / 1000} s")
    }

    private suspend fun kotlinx.coroutines.CoroutineScope.fetchHops(
        url: String,
        live: AtomicReference<HttpURLConnection?>,
    ): FetchResult {
        var current = url
        // One iteration per request: the initial GET plus up to MAX_REDIRECTS
        // hops. Falling out of the loop means the chain was longer than that.
        for (attempt in 0..MAX_REDIRECTS) {
            val link = TrackingParameters.strip(current)
            if (PublicAddress.hasAmbiguousAuthority(link)) return refuseNotPublic()
            val parsed = try {
                URL(link)
            } catch (e: Exception) {
                return FetchResult.NetworkError("Malformed URL: ${e.message}")
            }
            if (!isFetchableScheme(parsed.protocol)) {
                return FetchResult.NetworkError(
                    "Refusing non-http(s) URL scheme: ${parsed.protocol}",
                )
            }
            // What is actually requested — and so what a relative Location
            // resolves against and what finalUrl reports.
            val requested = secureHop(parsed)
            current = requested.toString()
            val isPublic = try {
                isPublicHost(requested.host)
            } catch (e: IOException) {
                // The name doesn't resolve: offline, usually. Nothing was sent.
                return FetchResult.NetworkError(e.message ?: "Unknown host")
            } catch (e: SecurityException) {
                return FetchResult.NetworkError(e.message ?: "Network access denied")
            }
            if (!isPublic) return refuseNotPublic()

            ensureActive()
            val conn = try {
                openConnection(requested)
            } catch (e: IOException) {
                return FetchResult.NetworkError(e.message ?: "Connection failed")
            }
            live.set(conn)
            // A cancel that landed before the set had no connection to close.
            ensureActive()

            try {
                val code = try {
                    conn.responseCode
                } catch (e: IOException) {
                    return FetchResult.NetworkError(e.message ?: "No response")
                } catch (e: SecurityException) {
                    // Hardened OSes (GrapheneOS "Network" toggle) surface a revoked
                    // INTERNET permission as an unchecked SecurityException from the
                    // socket/DNS layer, not an IOException. Treat it as offline.
                    return FetchResult.NetworkError(e.message ?: "Network access denied")
                }

                if (code in REDIRECT_CODES) {
                    val location = conn.getHeaderField("Location")
                        ?: return httpError(code, requested.host)
                    // Before resolving: the JDK's URL would reject some of
                    // these as malformed, Android's accepts them.
                    if (PublicAddress.hasAmbiguousAuthority(location)) {
                        return refuseNotPublic()
                    }
                    // Location is allowed to be relative ("/article/2026/x") —
                    // resolve it against the URL we just requested.
                    current = try {
                        URL(requested, location).toString()
                    } catch (e: Exception) {
                        return FetchResult.NetworkError(
                            "Bad redirect target: $location",
                        )
                    }
                    Log.d(TAG, "Redirect $code → $current")
                    continue
                }

                if (code !in 200..299) return httpError(code, requested.host)

                val contentType = conn.getHeaderField("Content-Type")
                rejectedMediaType(contentType)?.let {
                    return FetchResult.NotHtml(it)
                }

                val body = try {
                    readCapped(conn)
                } catch (e: IOException) {
                    return FetchResult.NetworkError(e.message ?: "Read failed")
                } catch (e: SecurityException) {
                    return FetchResult.NetworkError(e.message ?: "Network access denied")
                } ?: return FetchResult.TooLarge

                return FetchResult.Success(
                    bytes = body,
                    finalUrl = current,
                    statusCode = code,
                    contentType = contentType,
                )
            } finally {
                live.compareAndSet(conn, null)
                conn.disconnect()
            }
        }
        return FetchResult.TooManyRedirects
    }

    private fun openConnection(url: URL): HttpURLConnection =
        (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            // We drive redirects ourselves so we can cross http↔https, count
            // hops, and re-validate (and upgrade) the scheme of every target.
            instanceFollowRedirects = false
            // Behind a proxy the peer is the proxy, which may well be on the home network.
            if (this is HttpsURLConnection && isDirect(url)) sslSocketFactory = publicPeerSockets
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            setRequestProperty("User-Agent", userAgentFor(url.host))
            setRequestProperty("Accept", ACCEPT)
            AcceptLanguage.header(locales()).takeIf { it.isNotEmpty() }?.let { setRequestProperty("Accept-Language", it) }
        }

    /** Asked by host alone: a URI is stricter than a URL about what a path or query may hold. */
    private fun isDirect(url: URL): Boolean = runCatching {
        ProxySelector.getDefault()?.select(URI("https://${url.authority}/")).orEmpty().all { it.type() == Proxy.Type.DIRECT }
    }.getOrDefault(true)

    /**
     * Read the body, giving up as soon as it exceeds [MAX_BODY_BYTES].
     *
     * The counting loop is the point: `Content-Length` is advisory (chunked
     * responses omit it, and a hostile server can lie), so the cap has to be
     * enforced against bytes actually read. Returns `null` when the cap trips.
     */
    private fun readCapped(conn: HttpURLConnection): ByteArray? {
        val out = ByteArrayOutputStream(INITIAL_BUFFER_BYTES)
        conn.inputStream.use { input ->
            val buf = ByteArray(BUFFER_SIZE)
            var total = 0L
            while (true) {
                val read = input.read(buf)
                if (read == -1) break
                total += read
                if (total > MAX_BODY_BYTES) return null
                out.write(buf, 0, read)
            }
        }
        return out.toByteArray()
    }

    private fun isFetchableScheme(scheme: String?): Boolean =
        scheme != null && (scheme.equals("http", true) || scheme.equals("https", true))

    /**
     * Returns the offending media type when [contentType] is *clearly* not a
     * web page, else `null`.
     *
     * Absent, `application/octet-stream`, and anything unrecognised count as
     * "maybe HTML" on purpose: plenty of real sites serve articles with a
     * missing or sloppy Content-Type, and the extractor fails cheaply and
     * accurately on genuine non-HTML. Only types that could never be an
     * article are rejected here — before the body is read, so we don't pull
     * megabytes of a video down the wire.
     */
    private fun rejectedMediaType(contentType: String?): String? {
        if (contentType.isNullOrBlank()) return null
        val mediaType = contentType.substringBefore(';').trim().lowercase()
        val rejected = REJECTED_PREFIXES.any { mediaType.startsWith(it) } ||
            mediaType in REJECTED_TYPES
        return if (rejected) mediaType else null
    }

    /**
     * The reader shows every refused fetch alike ("the site refused the request"), so the status
     * goes to logcat, at Warn so the release build keeps it: a 429 (rate limit, bot filter) and a
     * 403 (blocked) call for different fixes (#353, Wikimedia's 429s in B6). Not the host: it says
     * what the user was reading, and logs get attached to bug reports (#481). Debug builds log it.
     */
    private fun httpError(code: Int, host: String): FetchResult {
        Log.w(TAG, "HTTP $code")
        Log.d(TAG, "HTTP $code from $host")
        return FetchResult.HttpError(code)
    }

    private fun refuseNotPublic(): FetchResult {
        Log.i(TAG, "Refusing a non-public or ambiguous host")
        return FetchResult.NotPublic
    }

    companion object {
        private const val TAG = "ArticleFetcher"

        /**
         * [url] with `http` swapped for `https`; anything else is returned
         * as-is. An explicit `:80` is dropped with the scheme — it is http's
         * default port, and TLS aimed at it would never connect. Any other
         * explicit port is kept.
         */
        internal fun upgradeToHttps(url: URL): URL {
            if (!url.protocol.equals("http", ignoreCase = true)) return url
            val authority = url.authority.orEmpty()
                .let { if (url.port == 80) it.removeSuffix(":80") else it }
            val ref = url.ref?.let { "#$it" }.orEmpty()
            return URL("https://$authority${url.file}$ref")
        }

        /** Max redirect hops before we assume a loop. Browsers use 20; 5 is plenty for articles. */
        const val MAX_REDIRECTS = 5

        /** Hard ceiling on body size. A long article is well under 1 MB of HTML. */
        const val MAX_BODY_BYTES: Long = 5L * 1024L * 1024L

        /** The whole fetch; inside [app.marmalade.tts.service.ArticleLoadHold]'s 90 s, with room to extract. */
        const val DEADLINE_MS = 60_000L

        private const val CONNECT_TIMEOUT_MS = 15_000
        private const val READ_TIMEOUT_MS = 15_000
        private const val BUFFER_SIZE = 32 * 1024
        private const val INITIAL_BUFFER_BYTES = 64 * 1024

        private const val ACCEPT =
            "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8"

        /** 308 and 307 preserve the method; for a GET all five are equivalent. */
        private val REDIRECT_CODES = setOf(301, 302, 303, 307, 308)

        private val REJECTED_PREFIXES = listOf("image/", "video/", "audio/", "font/")
        private val REJECTED_TYPES = setOf(
            "application/pdf",
            "application/zip",
            "application/epub+zip",
        )
    }
}
