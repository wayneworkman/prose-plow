package us.theworkmans.proseplow.network

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import us.theworkmans.proseplow.BuildConfig
import us.theworkmans.proseplow.core.web.WebAddressGuard
import us.theworkmans.proseplow.core.web.WebContentKind
import us.theworkmans.proseplow.core.web.WebFetchTransport
import us.theworkmans.proseplow.core.web.WebHopRequest
import us.theworkmans.proseplow.core.web.WebHopResponse
import us.theworkmans.proseplow.core.web.WebHtmlExtractor
import us.theworkmans.proseplow.core.web.WebUrl
import us.theworkmans.proseplow.core.wikipedia.LocalNetworkHost
import us.theworkmans.proseplow.core.wikipedia.TrustedCertificate
import us.theworkmans.proseplow.core.wikipedia.WikipediaEmail
import java.io.ByteArrayOutputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.Socket
import java.net.URI
import java.net.URLConnection
import java.net.UnknownHostException
import java.security.KeyStore
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.zip.GZIPInputStream
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.TrustManager
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509ExtendedTrustManager
import javax.net.ssl.X509TrustManager

/**
 * Single-hop HTTP(S) GET client ([WebFetchTransport]) invoked only when a tool-capable model's Web
 * fetch switch is on and the target URL has passed both the user's `Allowed domains` policy and
 * URL provenance verification (or explicit user approval).
 *
 * Security invariants:
 * - Automatic HTTP redirect following is disabled (`instanceFollowRedirects = false`): every `3xx`
 *   hop is returned as [WebHopResponse.Redirect] to `WebFetchService` so `https -> http`
 *   downgrades are refused, hop counts are capped, SSRF checks re-run on the redirect target, and
 *   cross-host redirects to unlisted domains require explicit user confirmation.
 * - When [WebHopRequest.blockPrivateAddresses] is enabled (the default), both host literals and
 *   all DNS-resolved [InetAddress] entries for the target host are checked against
 *   [WebAddressGuard] before opening a connection, blocking loopback, RFC 1918 private LAN,
 *   link-local (`169.254.0.0/16`, `fe80::/10`), CGNAT (`100.64.0.0/10`), IPv6 ULA (`fc00::/7`),
 *   multicast, unspecified, and IPv4-embedded IPv6 addresses.
 * - HTTPS connections verify certificates against Android's system CAs (never OS-wide
 *   user-installed CAs via `network_security_config.xml`) plus any user-pinned leaf certificates
 *   in the encrypted store matching the exact `(host, port)`, using a fresh [SSLContext] per hop.
 * - Cookies, HTTP caches, `WebView` and JavaScript execution are never used (`useCaches = false`,
 *   no `CookieHandler`). Binary `Content-Type` responses disconnect before reading the body, and
 *   response streams are strictly capped at [maxResponseBytes] (`1 MiB` by default, on both wire
 *   and decompressed bytes).
 */
class WebFetchHttpClient internal constructor(
    private val ioDispatcher: CoroutineDispatcher,
    private val trustedCertificates: () -> List<TrustedCertificate>,
    private val connectTimeoutMillis: Int,
    private val readTimeoutMillis: Int,
    private val maxResponseBytes: Int,
    private val dnsResolver: (String) -> Array<InetAddress>,
    private val systemTrustManagerProvider: () -> X509TrustManager,
    private val connectionOpener: (URI) -> URLConnection = { it.toURL().openConnection() },
    private val localNetworkAllowed: () -> Boolean = { true },
    private val onLocalNetworkUsed: () -> Unit = {},
) : WebFetchTransport {

    constructor(
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
        trustedCertificates: () -> List<TrustedCertificate> = { emptyList() },
        connectTimeoutMillis: Int = CONNECT_TIMEOUT_MILLIS,
        readTimeoutMillis: Int = READ_TIMEOUT_MILLIS,
        maxResponseBytes: Int = MAX_RESPONSE_BYTES,
        localNetworkAllowed: () -> Boolean = { true },
        onLocalNetworkUsed: () -> Unit = {},
    ) : this(
        ioDispatcher = ioDispatcher,
        trustedCertificates = trustedCertificates,
        connectTimeoutMillis = connectTimeoutMillis,
        readTimeoutMillis = readTimeoutMillis,
        maxResponseBytes = maxResponseBytes,
        dnsResolver = InetAddress::getAllByName,
        systemTrustManagerProvider = ::defaultSystemTrustManager,
        localNetworkAllowed = localNetworkAllowed,
        onLocalNetworkUsed = onLocalNetworkUsed,
    )

    @Throws(IOException::class)
    override suspend fun fetchHop(request: WebHopRequest): WebHopResponse = withContext(ioDispatcher) {
        val target = when (val parsed = WebUrl.parse(request.url)) {
            is WebUrl.Parsed.Valid -> parsed.webUrl
            WebUrl.Parsed.Blank -> throw IOException("Missing web page URL.")
            is WebUrl.Parsed.Invalid -> throw IOException(parsed.reason)
        }

        if (request.blockPrivateAddresses) {
            verifyResolvedAddresses(target)
        } else if (targetsLocalNetwork(target)) {
            if (!localNetworkAllowed()) {
                throw IOException("Local network access has been removed for '${target.host}'.")
            }
            onLocalNetworkUsed()
        }

        val uri = try {
            URI(target.url)
        } catch (_: IllegalArgumentException) {
            throw IOException("Malformed URL '${target.url}'.")
        }
        val uriPort = if (uri.port == -1) target.effectivePort else uri.port
        check(
            uri.scheme == target.scheme &&
                uri.host != null &&
                uri.host.equals(target.host, ignoreCase = true) &&
                uriPort == target.effectivePort &&
                uri.rawUserInfo == null,
        ) {
            "Refused mismatched web fetch URI"
        }

        val rawConnection = connectionOpener(uri)
        val connection = (rawConnection as? HttpURLConnection)
            ?: throw IOException("Expected HttpURLConnection.")
        if (target.isHttps) {
            val https = (connection as? HttpsURLConnection)
                ?: throw IOException("Expected HttpsURLConnection.")
            configureTls(
                connection = https,
                targetHost = target.host,
                targetPort = target.effectivePort,
                blockPrivateAddresses = request.blockPrivateAddresses,
                localNetworkAllowed = localNetworkAllowed(),
                allTrusted = trustedCertificates(),
                systemTrustManager = systemTrustManagerProvider(),
            )
        } else if (connection is HttpsURLConnection) {
            connection.disconnect()
            throw IOException("Unexpected TLS connection for http address.")
        }

        try {
            connection.requestMethod = "GET"
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            connection.allowUserInteraction = false
            connection.connectTimeout = connectTimeoutMillis
            connection.readTimeout = readTimeoutMillis
            connection.setRequestProperty(
                "User-Agent",
                WikipediaEmail.formatUserAgent(BuildConfig.VERSION_NAME, email = null),
            )
            connection.setRequestProperty("Accept", ACCEPT_HEADER)
            connection.setRequestProperty("Accept-Encoding", "identity")

            val status = try {
                connection.responseCode
            } catch (e: SSLHandshakeException) {
                val blockedCause = generateSequence<Throwable>(e) { it.cause }
                    .firstOrNull {
                        it is CertificateException &&
                            (it.message?.startsWith("Blocked private or local network address") == true ||
                                it.message?.startsWith("Local network access has been removed") == true)
                    }
                if (blockedCause != null) {
                    throw IOException(blockedCause.message, e)
                }
                throw IOException("TLS certificate verification failed for ${target.host}.", e)
            }

            if (request.blockPrivateAddresses) {
                verifyResolvedAddresses(target)
            }

            val connectedPort = if (connection.url.port == -1) {
                if (connection.url.protocol == "https") WebUrl.DEFAULT_HTTPS_PORT else WebUrl.DEFAULT_HTTP_PORT
            } else {
                connection.url.port
            }
            val connectedHost = connection.url.host.orEmpty().removeSurrounding("[", "]")
            val expectedHost = target.unbracketedHost
            if (!connectedHost.equals(expectedHost, ignoreCase = true) ||
                connection.url.protocol != target.scheme ||
                connectedPort != target.effectivePort
            ) {
                throw IOException("Unexpected connection target.")
            }

            if (status in REDIRECT_STATUS_CODES) {
                val location = connection.getHeaderField("Location")?.trim()?.takeIf { it.isNotEmpty() }
                    ?: throw IOException("Server returned HTTP $status redirect without a Location header.")
                return@withContext WebHopResponse.Redirect(statusCode = status, location = location)
            }
            if (status == HTTP_TOO_MANY_REQUESTS) {
                throw IOException("Server rate-limited the request (HTTP 429); wait a moment and try again.")
            }
            if (status !in 200..299) {
                throw IOException("Server returned HTTP $status.")
            }

            val contentType = connection.contentType
            if (WebHtmlExtractor.classifyContentType(contentType) is WebContentKind.Binary) {
                return@withContext WebHopResponse.Payload(
                    statusCode = status,
                    contentType = contentType,
                    body = ByteArray(0),
                )
            }

            val declaredLength = connection.contentLengthLong
            if (declaredLength > maxResponseBytes) {
                throw IOException("Web page response ($declaredLength bytes) exceeds the $maxResponseBytes-byte limit.")
            }

            val contentEncoding = connection.contentEncoding?.trim()?.lowercase().orEmpty()
            val bodyBytes = connection.inputStream.use { rawStream ->
                when (contentEncoding) {
                    "", "identity" -> readBoundedBytes(rawStream, maxResponseBytes)
                    "gzip", "x-gzip" -> GZIPInputStream(BoundedInputStream(rawStream, maxResponseBytes)).use { gz ->
                        readBoundedBytes(gz, maxResponseBytes)
                    }
                    else -> throw IOException("Unsupported Content-Encoding '$contentEncoding'.")
                }
            }
            WebHopResponse.Payload(
                statusCode = status,
                contentType = contentType,
                body = bodyBytes,
            )
        } finally {
            connection.disconnect()
        }
    }

    @Throws(IOException::class)
    private fun verifyResolvedAddresses(target: WebUrl) {
        if (WebAddressGuard.isBlockedHostLiteral(target.host)) {
            throw IOException("Blocked private or local network address '${target.host}'.")
        }
        val resolved = try {
            dnsResolver(target.unbracketedHost)
        } catch (_: UnknownHostException) {
            throw IOException("Could not resolve host '${target.host}'.")
        } catch (_: SecurityException) {
            throw IOException("Network access to '${target.host}' was denied.")
        }
        if (resolved.isEmpty()) {
            throw IOException("Could not resolve host '${target.host}'.")
        }
        if (resolved.any(WebAddressGuard::isBlockedAddress)) {
            throw IOException("Blocked private or local network address for '${target.host}'.")
        }
    }

    private fun targetsLocalNetwork(target: WebUrl): Boolean {
        if (LocalNetworkHost.isLocalOrPrivateHost(target.host)) return true
        val lowerHost = target.unbracketedHost.lowercase()
        if (lowerHost == "localhost" || lowerHost.endsWith(".localhost")) return false
        if (target.host.startsWith('[') || target.host.all { it in '0'..'9' || it == '.' }) return false
        return try {
            dnsResolver(target.unbracketedHost).any(LocalNetworkHost::isLocalOrPrivateAddress)
        } catch (_: Exception) {
            false
        }
    }

    companion object {
        const val CONNECT_TIMEOUT_MILLIS: Int = 15_000
        const val READ_TIMEOUT_MILLIS: Int = 30_000
        const val MAX_RESPONSE_BYTES: Int = 1024 * 1024

        private const val HTTP_TOO_MANY_REQUESTS: Int = 429
        private const val ACCEPT_HEADER: String =
            "text/html,application/xhtml+xml,text/markdown,text/plain,application/json;q=0.9,*/*;q=0.5"
        private val REDIRECT_STATUS_CODES: Set<Int> = setOf(301, 302, 303, 307, 308)

        private fun configureTls(
            connection: HttpsURLConnection,
            targetHost: String,
            targetPort: Int,
            blockPrivateAddresses: Boolean,
            localNetworkAllowed: Boolean,
            allTrusted: List<TrustedCertificate>,
            systemTrustManager: X509TrustManager,
        ) {
            val pinsForTarget = allTrusted.filter {
                it.host.equals(targetHost, ignoreCase = true) && it.port == targetPort
            }
            val trustManager = WebPinnedOrSystemTrustManager(
                targetHost = targetHost,
                targetPort = targetPort,
                blockPrivateAddresses = blockPrivateAddresses,
                localNetworkAllowed = localNetworkAllowed,
                pinsForTarget = pinsForTarget,
                systemTrustManager = systemTrustManager,
            )
            val sslContext = SSLContext.getInstance("TLS")
            sslContext.init(null, arrayOf<TrustManager>(trustManager), SecureRandom())
            connection.sslSocketFactory = sslContext.socketFactory

            val defaultVerifier = HttpsURLConnection.getDefaultHostnameVerifier()
            val verifierHost = targetHost.removeSurrounding("[", "]")
            connection.hostnameVerifier = HostnameVerifier { _, session ->
                if (pinsForTarget.isNotEmpty()) {
                    val peerLeaf = try {
                        session.peerCertificates.firstOrNull()?.encoded
                    } catch (_: Exception) {
                        null
                    }
                    if (peerLeaf != null && pinsForTarget.any { it.matchesPeerLeaf(targetHost, targetPort, peerLeaf) }) {
                        return@HostnameVerifier true
                    }
                }
                defaultVerifier.verify(verifierHost, session)
            }
        }

        internal fun defaultSystemTrustManager(): X509TrustManager {
            val factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
            factory.init(null as KeyStore?)
            return factory.trustManagers.filterIsInstance<X509TrustManager>().firstOrNull()
                ?: throw IllegalStateException("No system X509TrustManager available.")
        }

        @Throws(IOException::class)
        internal fun readBoundedBytes(input: InputStream, maxBytes: Int): ByteArray {
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(8 * 1024)
            var total = 0
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                if (read == 0) continue
                total += read
                if (total > maxBytes) {
                    throw IOException("Web page response exceeded the $maxBytes-byte limit.")
                }
                out.write(buffer, 0, read)
            }
            return out.toByteArray()
        }
    }
}

private class BoundedInputStream(
    delegate: InputStream,
    private val maxBytes: Int,
) : FilterInputStream(delegate) {
    private var totalRead = 0

    override fun read(): Int {
        val b = super.read()
        if (b >= 0) {
            totalRead++
            if (totalRead > maxBytes) {
                throw IOException("Web page response exceeded the $maxBytes-byte limit.")
            }
        }
        return b
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        val n = super.read(b, off, len)
        if (n > 0) {
            totalRead += n
            if (totalRead > maxBytes) {
                throw IOException("Web page response exceeded the $maxBytes-byte limit.")
            }
        }
        return n
    }
}

/**
 * [X509ExtendedTrustManager] accepting a server certificate chain when either [pinsForTarget]
 * contains an explicit user-trusted leaf certificate matching `(targetHost, targetPort)` and the
 * peer leaf certificate's SHA-256 DER digest, or [systemTrustManager] accepts the chain under
 * standard system CA validation.
 */
private class WebPinnedOrSystemTrustManager(
    private val targetHost: String,
    private val targetPort: Int,
    private val blockPrivateAddresses: Boolean,
    private val localNetworkAllowed: Boolean,
    private val pinsForTarget: List<TrustedCertificate>,
    private val systemTrustManager: X509TrustManager,
) : X509ExtendedTrustManager() {

    private fun isPinnedLeaf(chain: Array<out X509Certificate>?): Boolean {
        if (pinsForTarget.isEmpty() || chain.isNullOrEmpty()) return false
        val leafDer = chain[0].encoded
        return pinsForTarget.any { it.matchesPeerLeaf(targetHost, targetPort, leafDer) }
    }

    private fun checkPeerSocketAddress(socket: Socket?) {
        val peerAddress = socket?.inetAddress ?: return
        if (blockPrivateAddresses) {
            if (WebAddressGuard.isBlockedAddress(peerAddress)) {
                throw CertificateException("Blocked private or local network address for '$targetHost'.")
            }
        } else if (!localNetworkAllowed && LocalNetworkHost.isLocalOrPrivateAddress(peerAddress)) {
            throw CertificateException("Local network access has been removed for '$targetHost'.")
        }
    }

    @Suppress("UNCHECKED_CAST")
    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
        if (isPinnedLeaf(chain)) return
        systemTrustManager.checkServerTrusted(chain as Array<X509Certificate>?, authType)
    }

    @Suppress("UNCHECKED_CAST")
    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?, socket: Socket?) {
        checkPeerSocketAddress(socket)
        if (isPinnedLeaf(chain)) return
        if (systemTrustManager is X509ExtendedTrustManager) {
            systemTrustManager.checkServerTrusted(chain as Array<X509Certificate>?, authType, socket)
        } else {
            systemTrustManager.checkServerTrusted(chain as Array<X509Certificate>?, authType)
        }
    }

    @Suppress("UNCHECKED_CAST")
    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?, engine: SSLEngine?) {
        val peerHost = engine?.peerHost
        if (blockPrivateAddresses) {
            if (peerHost != null && WebAddressGuard.isBlockedHostLiteral(peerHost)) {
                throw CertificateException("Blocked private or local network address for '$targetHost'.")
            }
        } else if (!localNetworkAllowed) {
            if (peerHost != null && LocalNetworkHost.isLocalOrPrivateHost(peerHost)) {
                throw CertificateException("Local network access has been removed for '$targetHost'.")
            }
        }
        if (isPinnedLeaf(chain)) return
        if (systemTrustManager is X509ExtendedTrustManager) {
            systemTrustManager.checkServerTrusted(chain as Array<X509Certificate>?, authType, engine)
        } else {
            systemTrustManager.checkServerTrusted(chain as Array<X509Certificate>?, authType)
        }
    }

    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
        throw CertificateException("Client certificates not supported.")
    }

    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?, socket: Socket?) {
        throw CertificateException("Client certificates not supported.")
    }

    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?, engine: SSLEngine?) {
        throw CertificateException("Client certificates not supported.")
    }

    override fun getAcceptedIssuers(): Array<X509Certificate> = systemTrustManager.acceptedIssuers
}
