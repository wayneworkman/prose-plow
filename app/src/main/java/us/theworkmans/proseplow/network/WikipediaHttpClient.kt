package us.theworkmans.proseplow.network

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import us.theworkmans.proseplow.BuildConfig
import us.theworkmans.proseplow.core.wikipedia.CertificateFetcher
import us.theworkmans.proseplow.core.wikipedia.CertificateTarget
import us.theworkmans.proseplow.core.wikipedia.LocalNetworkHost
import us.theworkmans.proseplow.core.wikipedia.TrustedCertificate
import us.theworkmans.proseplow.core.wikipedia.WikipediaEmail
import us.theworkmans.proseplow.core.wikipedia.WikipediaEndpoint
import us.theworkmans.proseplow.core.wikipedia.WikipediaTransport
import us.theworkmans.proseplow.core.wikipedia.WikipediaTransportFactory
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.Socket
import java.net.URI
import java.net.URLEncoder
import java.security.KeyStore
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.concurrent.atomic.AtomicReference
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
 * One of the three classes in the app that open a network connection (alongside
 * [BraveSearchHttpClient], pinned to `https://api.search.brave.com/res/v1/web/search`, and
 * [WebFetchHttpClient]):
 * - an HTTP(S) GET client confined to the currently configured [WikipediaEndpoint]'s `/w/api.php`
 *   path ([WikipediaTransport]), invoked only while the active model's Wikipedia tool switch is on;
 * - and a short handshake-only TLS leaf-certificate reader ([CertificateFetcher]) invoked only when
 *   the user explicitly submits an `https://` address in the Trusted certificates panel.
 *
 * Security invariants:
 * - API requests connect solely to the active [WikipediaEndpoint] (`scheme`, `host`, `port` and
 *   exact `apiPath`). HTTP redirects (`3xx`) are disabled (`instanceFollowRedirects = false`):
 *   MediaWiki resolves article redirects inside JSON (`redirects=1`), so an HTTP redirect can
 *   never steer a request to another host or scheme.
 * - Contact emails in `User-Agent` are sent only when [WikipediaEndpoint.isDefault]
 *   (`https://en.wikipedia.org`) is active, never to custom endpoints.
 * - HTTPS connections verify certificates against system CAs (never OS-wide user-installed CAs via
 *   `network_security_config.xml`) plus any user-trusted leaf certificates pinned in the app's
 *   encrypted store for the exact `(host, port)`. A fresh [SSLContext] is created per request so
 *   TLS session resumption can never keep a removed certificate trusted.
 * - Certificate inspection aborts the TLS handshake inside [X509TrustManager.checkServerTrusted]
 *   the moment the peer's certificate message arrives, before any HTTP request line or header is
 *   transmitted.
 * - Caches and cookies are disabled (`useCaches = false`, no `CookieHandler`), timeouts are
 *   strictly bounded, and responses larger than [maxResponseBytes] are aborted before buffering.
 */
class WikipediaHttpClient(
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val endpoint: () -> WikipediaEndpoint = { WikipediaEndpoint.DEFAULT },
    private val contactEmail: () -> String? = { null },
    private val trustedCertificates: () -> List<TrustedCertificate> = { emptyList() },
    private val connectTimeoutMillis: Int = CONNECT_TIMEOUT_MILLIS,
    private val readTimeoutMillis: Int = READ_TIMEOUT_MILLIS,
    private val maxResponseBytes: Int = MAX_RESPONSE_BYTES,
    private val systemTrustManagerProvider: () -> X509TrustManager = ::defaultSystemTrustManager,
    private val localNetworkAllowed: () -> Boolean = { true },
    private val onLocalNetworkUsed: () -> Unit = {},
    private val dnsResolver: (String) -> Array<InetAddress> = InetAddress::getAllByName,
) : WikipediaTransport, WikipediaTransportFactory, CertificateFetcher {

    @Throws(IOException::class)
    override suspend fun getJson(params: Map<String, String>): String =
        getJsonFrom(endpoint(), params)

    override fun forEndpoint(endpoint: WikipediaEndpoint): WikipediaTransport =
        WikipediaTransport { params -> getJsonFrom(endpoint, params) }

    @Throws(IOException::class)
    private suspend fun getJsonFrom(
        activeEndpoint: WikipediaEndpoint,
        params: Map<String, String>,
    ): String = withContext(ioDispatcher) {
        val uri = buildApiUri(params, activeEndpoint)
        val uriPort = if (uri.port == -1) activeEndpoint.effectivePort else uri.port
        check(
            uri.scheme == activeEndpoint.scheme &&
                uri.host != null &&
                uri.host.equals(activeEndpoint.host, ignoreCase = true) &&
                uriPort == activeEndpoint.effectivePort &&
                uri.rawPath == activeEndpoint.apiPath,
        ) {
            "Refused URI outside configured Wikipedia API endpoint"
        }

        if (targetsLocalNetwork(activeEndpoint.host, isDefaultEndpoint = activeEndpoint.isDefault)) {
            if (!localNetworkAllowed()) {
                throw IOException(LOCAL_NETWORK_REMOVED_MESSAGE)
            }
            onLocalNetworkUsed()
        }

        val rawConnection = uri.toURL().openConnection()
        val connection = (rawConnection as? HttpURLConnection)
            ?: throw IOException("Expected HttpURLConnection.")
        if (activeEndpoint.isHttps) {
            val https = (connection as? HttpsURLConnection)
                ?: throw IOException("Expected HttpsURLConnection.")
            configureTls(
                connection = https,
                targetHost = activeEndpoint.host,
                targetPort = activeEndpoint.effectivePort,
                localNetworkAllowed = localNetworkAllowed(),
                allTrusted = trustedCertificates(),
                systemTrustManager = systemTrustManagerProvider(),
            )
        } else if (connection is HttpsURLConnection) {
            connection.disconnect()
            throw IOException("Unexpected TLS connection for http endpoint.")
        }

        try {
            connection.requestMethod = "GET"
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            connection.allowUserInteraction = false
            connection.connectTimeout = connectTimeoutMillis
            connection.readTimeout = readTimeoutMillis
            val emailForHeader = if (activeEndpoint.isDefault) contactEmail() else null
            connection.setRequestProperty(
                "User-Agent",
                WikipediaEmail.formatUserAgent(BuildConfig.VERSION_NAME, emailForHeader),
            )
            connection.setRequestProperty("Accept", "application/json")
            connection.setRequestProperty("Accept-Encoding", "identity")

            val status = try {
                connection.responseCode
            } catch (e: SSLHandshakeException) {
                val blockedCause = generateSequence<Throwable>(e) { it.cause }
                    .firstOrNull { it is CertificateException && it.message == LOCAL_NETWORK_REMOVED_MESSAGE }
                if (blockedCause != null) {
                    throw IOException(blockedCause.message, e)
                }
                throw e
            }
            val connectedPort = if (connection.url.port == -1) {
                if (connection.url.protocol == "https") WikipediaEndpoint.DEFAULT_HTTPS_PORT else WikipediaEndpoint.DEFAULT_HTTP_PORT
            } else {
                connection.url.port
            }
            val connectedHost = connection.url.host.orEmpty().removeSurrounding("[", "]")
            val expectedHost = activeEndpoint.host.removeSurrounding("[", "]")
            if (!connectedHost.equals(expectedHost, ignoreCase = true) ||
                connection.url.protocol != activeEndpoint.scheme ||
                connectedPort != activeEndpoint.effectivePort
            ) {
                throw IOException("Unexpected connection target.")
            }
            if (status == HTTP_TOO_MANY_REQUESTS) {
                throw IOException("Wikipedia rate-limited the request (HTTP 429); wait a moment and try again.")
            }
            if (status != HttpURLConnection.HTTP_OK) {
                throw IOException("Wikipedia returned HTTP $status.")
            }
            val declaredLength = connection.contentLengthLong
            if (declaredLength > maxResponseBytes) {
                throw IOException("Wikipedia response ($declaredLength bytes) exceeds the $maxResponseBytes-byte limit.")
            }
            connection.inputStream.use { stream ->
                readBoundedUtf8(stream, maxResponseBytes)
            }
        } finally {
            connection.disconnect()
        }
    }

    @Throws(IOException::class)
    override suspend fun fetchLeafCertificate(target: CertificateTarget): ByteArray = withContext(ioDispatcher) {
        val uri = URI("https://${target.authority}/")
        val uriPort = if (uri.port == -1) WikipediaEndpoint.DEFAULT_HTTPS_PORT else uri.port
        check(
            uri.scheme == "https" &&
                uri.host != null &&
                uri.host.equals(target.host, ignoreCase = true) &&
                uriPort == target.port,
        ) {
            "Refused invalid certificate inspection URI"
        }

        val allowLocal = localNetworkAllowed()
        if (targetsLocalNetwork(target.host, isDefaultEndpoint = target.host.equals(WikipediaEndpoint.DEFAULT.host, ignoreCase = true))) {
            if (!allowLocal) {
                throw IOException(LOCAL_NETWORK_REMOVED_MESSAGE)
            }
            onLocalNetworkUsed()
        }

        val capturedLeaf = AtomicReference<ByteArray?>(null)
        val captureTrustManager = object : X509ExtendedTrustManager() {
            private fun captureAndAbort(chain: Array<out X509Certificate>?): Nothing {
                val leaf = chain?.firstOrNull()?.encoded
                if (leaf != null && leaf.isNotEmpty()) {
                    capturedLeaf.compareAndSet(null, leaf)
                }
                throw CertificateException(CAPTURE_ABORT_MESSAGE)
            }

            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) =
                captureAndAbort(chain)

            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?, socket: Socket?) {
                val peerAddress = socket?.inetAddress
                if (!allowLocal && peerAddress != null && LocalNetworkHost.isLocalOrPrivateAddress(peerAddress)) {
                    throw CertificateException(LOCAL_NETWORK_REMOVED_MESSAGE)
                }
                captureAndAbort(chain)
            }

            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?, engine: SSLEngine?) {
                val peerHost = engine?.peerHost
                if (!allowLocal && peerHost != null && LocalNetworkHost.isLocalOrPrivateHost(peerHost)) {
                    throw CertificateException(LOCAL_NETWORK_REMOVED_MESSAGE)
                }
                captureAndAbort(chain)
            }

            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                throw CertificateException("Client certificates not used.")
            }

            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?, socket: Socket?) {
                throw CertificateException("Client certificates not used.")
            }

            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?, engine: SSLEngine?) {
                throw CertificateException("Client certificates not used.")
            }

            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }

        val sslContext = SSLContext.getInstance("TLS")
        sslContext.init(null, arrayOf<TrustManager>(captureTrustManager), SecureRandom())

        val connection = (uri.toURL().openConnection() as? HttpsURLConnection)
            ?: throw IOException("Expected HttpsURLConnection.")
        try {
            connection.requestMethod = "HEAD"
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            connection.allowUserInteraction = false
            connection.connectTimeout = connectTimeoutMillis
            connection.readTimeout = readTimeoutMillis
            connection.sslSocketFactory = sslContext.socketFactory
            connection.hostnameVerifier = HostnameVerifier { _, _ -> false }
            try {
                connection.connect()
            } catch (e: SSLHandshakeException) {
                val blockedCause = generateSequence<Throwable>(e) { it.cause }
                    .firstOrNull { it is CertificateException && it.message == LOCAL_NETWORK_REMOVED_MESSAGE }
                if (blockedCause != null) {
                    throw IOException(blockedCause.message, e)
                }
                capturedLeaf.get()?.let { return@withContext it }
                throw e
            } catch (e: IOException) {
                capturedLeaf.get()?.let { return@withContext it }
                throw e
            }
            capturedLeaf.get()?.let { return@withContext it }
            val fallback = connection.serverCertificates.firstOrNull()?.encoded
            if (fallback != null && fallback.isNotEmpty()) {
                return@withContext fallback
            }
            throw IOException("Server did not present an X.509 certificate.")
        } finally {
            connection.disconnect()
        }
    }

    private fun targetsLocalNetwork(host: String, isDefaultEndpoint: Boolean): Boolean {
        if (isDefaultEndpoint) return false
        if (LocalNetworkHost.isLocalOrPrivateHost(host)) return true
        val unbracketed = host.removeSurrounding("[", "]")
        val lower = unbracketed.lowercase()
        if (lower == "localhost" || lower.endsWith(".localhost")) return false
        if (host.startsWith('[') || unbracketed.all { it in '0'..'9' || it == '.' }) return false
        return try {
            dnsResolver(unbracketed).any(LocalNetworkHost::isLocalOrPrivateAddress)
        } catch (_: Exception) {
            false
        }
    }

    companion object {
        const val CONNECT_TIMEOUT_MILLIS: Int = 30_000
        const val READ_TIMEOUT_MILLIS: Int = 120_000
        const val MAX_RESPONSE_BYTES: Int = 16 * 1024 * 1024

        private const val HTTP_TOO_MANY_REQUESTS = 429
        private const val CAPTURE_ABORT_MESSAGE = "Certificate captured for user inspection."
        private const val LOCAL_NETWORK_REMOVED_MESSAGE = "Local network access has been removed."

        internal fun buildApiUri(
            params: Map<String, String>,
            endpoint: WikipediaEndpoint = WikipediaEndpoint.DEFAULT,
        ): URI {
            val query = params.entries.joinToString("&") { (key, value) ->
                encodeComponent(key) + "=" + encodeComponent(value)
            }
            return URI("${endpoint.apiUrl}${if (query.isEmpty()) "" else "?$query"}")
        }

        private fun encodeComponent(value: String): String =
            URLEncoder.encode(value, Charsets.UTF_8.name()).replace("+", "%20")

        private fun configureTls(
            connection: HttpsURLConnection,
            targetHost: String,
            targetPort: Int,
            localNetworkAllowed: Boolean,
            allTrusted: List<TrustedCertificate>,
            systemTrustManager: X509TrustManager,
        ) {
            val pinsForTarget = allTrusted.filter {
                it.host.equals(targetHost, ignoreCase = true) && it.port == targetPort
            }
            val trustManager = PinnedOrSystemTrustManager(
                targetHost = targetHost,
                targetPort = targetPort,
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
        internal fun readBoundedUtf8(input: InputStream, maxBytes: Int): String {
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(8 * 1024)
            var total = 0
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                if (read == 0) continue
                total += read
                if (total > maxBytes) {
                    throw IOException("Wikipedia response exceeded the $maxBytes-byte limit.")
                }
                out.write(buffer, 0, read)
            }
            return out.toByteArray().toString(Charsets.UTF_8)
        }
    }
}

/**
 * [X509ExtendedTrustManager] that accepts a server chain when either:
 * 1. [pinsForTarget] contains an explicit user-trusted leaf certificate matching `(targetHost,
 *    targetPort)` and the peer leaf certificate's exact SHA-256 DER digest; or
 * 2. [systemTrustManager] accepts the chain under standard CA validation.
 */
private class PinnedOrSystemTrustManager(
    private val targetHost: String,
    private val targetPort: Int,
    private val localNetworkAllowed: Boolean,
    private val pinsForTarget: List<TrustedCertificate>,
    private val systemTrustManager: X509TrustManager,
) : X509ExtendedTrustManager() {

    private fun isPinnedLeaf(chain: Array<out X509Certificate>?): Boolean {
        if (pinsForTarget.isEmpty() || chain.isNullOrEmpty()) return false
        val leafDer = chain[0].encoded
        return pinsForTarget.any { it.matchesPeerLeaf(targetHost, targetPort, leafDer) }
    }

    @Suppress("UNCHECKED_CAST")
    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
        if (isPinnedLeaf(chain)) return
        systemTrustManager.checkServerTrusted(chain as Array<X509Certificate>?, authType)
    }

    @Suppress("UNCHECKED_CAST")
    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?, socket: Socket?) {
        val peerAddress = socket?.inetAddress
        if (!localNetworkAllowed && peerAddress != null && LocalNetworkHost.isLocalOrPrivateAddress(peerAddress)) {
            throw CertificateException("Local network access has been removed.")
        }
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
        if (!localNetworkAllowed && peerHost != null && LocalNetworkHost.isLocalOrPrivateHost(peerHost)) {
            throw CertificateException("Local network access has been removed.")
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
