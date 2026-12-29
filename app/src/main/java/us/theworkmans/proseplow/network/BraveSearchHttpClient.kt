package us.theworkmans.proseplow.network

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import us.theworkmans.proseplow.BuildConfig
import us.theworkmans.proseplow.core.brave.BraveApiKeyProvider
import us.theworkmans.proseplow.core.brave.BraveFreshness
import us.theworkmans.proseplow.core.brave.BraveSearchRequest
import us.theworkmans.proseplow.core.brave.BraveSearchTransport
import us.theworkmans.proseplow.core.wikipedia.WikipediaEmail
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.URI
import java.net.URLEncoder
import java.security.KeyStore
import java.security.SecureRandom
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.TrustManager
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/**
 * HTTPS GET client strictly confined to `https://api.search.brave.com/res/v1/web/search`
 * ([BraveSearchTransport]), invoked only when a model's Brave Search tool switch is on and the user
 * has approved the outgoing search query (or when the user taps "Test API key" in Settings).
 *
 * Security invariants:
 * - Production instances connect exclusively over HTTPS to `api.search.brave.com` at the exact path
 *   `/res/v1/web/search`. Cleartext HTTP and HTTP redirects (`3xx`) are never permitted
 *   (`instanceFollowRedirects = false`).
 * - TLS certificates are verified strictly against Android's system CAs (never OS-wide
 *   user-installed CAs via `network_security_config.xml` and never custom user-pinned certificates)
 *   using a fresh [SSLContext] per request.
 * - The user's Brave API key is decrypted per request inside [BraveApiKeyProvider.useKey], copied
 *   through a temporary [CharArray] that is wiped with zeros in `finally`, and never echoed in any
 *   exception message.
 * - Cookies and caches are disabled (`useCaches = false`, no `CookieHandler`), the Wikipedia
 *   contact email is never sent (`WikipediaEmail.formatUserAgent(BuildConfig.VERSION_NAME, null)`),
 *   timeouts are bounded, and responses exceeding [maxResponseBytes] are aborted before buffering.
 */
class BraveSearchHttpClient internal constructor(
    private val ioDispatcher: CoroutineDispatcher,
    private val apiKey: () -> BraveApiKeyProvider,
    private val baseUri: URI,
    private val connectTimeoutMillis: Int,
    private val readTimeoutMillis: Int,
    private val maxResponseBytes: Int,
    private val systemTrustManagerProvider: () -> X509TrustManager,
) : BraveSearchTransport {

    constructor(
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
        apiKey: () -> BraveApiKeyProvider = { BraveApiKeyProvider.None },
        connectTimeoutMillis: Int = CONNECT_TIMEOUT_MILLIS,
        readTimeoutMillis: Int = READ_TIMEOUT_MILLIS,
        maxResponseBytes: Int = MAX_RESPONSE_BYTES,
    ) : this(
        ioDispatcher = ioDispatcher,
        apiKey = apiKey,
        baseUri = PINNED_BASE_URI,
        connectTimeoutMillis = connectTimeoutMillis,
        readTimeoutMillis = readTimeoutMillis,
        maxResponseBytes = maxResponseBytes,
        systemTrustManagerProvider = ::defaultSystemTrustManager,
    )

    init {
        require(
            baseUri.scheme == SCHEME &&
                !baseUri.host.isNullOrEmpty() &&
                baseUri.rawPath == PATH &&
                baseUri.rawQuery == null &&
                baseUri.rawUserInfo == null &&
                baseUri.rawFragment == null,
        ) {
            "BraveSearchHttpClient baseUri must be https://<host>$PATH"
        }
    }

    @Throws(IOException::class)
    override suspend fun searchJson(request: BraveSearchRequest): String = withContext(ioDispatcher) {
        val uri = buildSearchUri(request, baseUri)
        val expectedHost = checkNotNull(baseUri.host)
        val expectedPort = if (baseUri.port == -1) DEFAULT_HTTPS_PORT else baseUri.port
        val uriPort = if (uri.port == -1) DEFAULT_HTTPS_PORT else uri.port
        check(
            uri.scheme == SCHEME &&
                uri.host != null &&
                uri.host.equals(expectedHost, ignoreCase = true) &&
                uriPort == expectedPort &&
                uri.rawPath == PATH &&
                uri.rawUserInfo == null &&
                uri.rawFragment == null,
        ) {
            "Refused URI outside Brave Search API endpoint"
        }

        val provider = apiKey()
        if (!provider.isConfigured) {
            throw IOException("No Brave Search API key is saved.")
        }

        val connection = (uri.toURL().openConnection() as? HttpsURLConnection)
            ?: throw IOException("Expected HttpsURLConnection.")
        try {
            configureSystemTls(
                connection = connection,
                targetHost = expectedHost,
                systemTrustManager = systemTrustManagerProvider(),
            )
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
            connection.setRequestProperty("Accept", "application/json")
            connection.setRequestProperty("Accept-Encoding", "identity")
            try {
                provider.useKey { keyBytes ->
                    val chars = CharArray(keyBytes.size)
                    try {
                        for (i in keyBytes.indices) {
                            val b = keyBytes[i].toInt() and 0xFF
                            if (b !in 0x21..0x7E) {
                                throw IOException("Stored Brave Search API key contains invalid characters.")
                            }
                            chars[i] = b.toChar()
                        }
                        connection.setRequestProperty(HEADER_SUBSCRIPTION_TOKEN, String(chars))
                    } finally {
                        chars.fill('\u0000')
                    }
                }
            } catch (_: NoSuchElementException) {
                throw IOException("No Brave Search API key is saved.")
            }

            val status = try {
                connection.responseCode
            } catch (_: SSLHandshakeException) {
                throw IOException("TLS certificate verification failed for $expectedHost.")
            } catch (e: IOException) {
                val safeKind = e.javaClass.simpleName.ifEmpty { "Network error" }
                throw IOException("Could not reach Brave Search ($safeKind).")
            }

            val connectedPort = if (connection.url.port == -1) DEFAULT_HTTPS_PORT else connection.url.port
            val connectedHost = connection.url.host.orEmpty().removeSurrounding("[", "]")
            val cleanExpectedHost = expectedHost.removeSurrounding("[", "]")
            if (!connectedHost.equals(cleanExpectedHost, ignoreCase = true) ||
                connection.url.protocol != SCHEME ||
                connectedPort != expectedPort ||
                connection.url.path != PATH
            ) {
                throw IOException("Unexpected Brave Search connection target.")
            }
            if (status == HttpsURLConnection.HTTP_UNAUTHORIZED || status == HttpsURLConnection.HTTP_FORBIDDEN) {
                throw IOException("Brave Search rejected the API key (HTTP $status).")
            }
            if (status == HTTP_TOO_MANY_REQUESTS) {
                throw IOException("Brave Search rate-limited the request (HTTP 429); wait a moment and try again.")
            }
            if (status in 300..399) {
                throw IOException("Brave Search returned an unexpected redirect (HTTP $status).")
            }
            if (status != HttpsURLConnection.HTTP_OK) {
                throw IOException("Brave Search returned HTTP $status.")
            }
            val declaredLength = connection.contentLengthLong
            if (declaredLength > maxResponseBytes) {
                throw IOException("Brave Search response ($declaredLength bytes) exceeds the $maxResponseBytes-byte limit.")
            }
            connection.inputStream.use { stream ->
                readBoundedUtf8(stream, maxResponseBytes)
            }
        } finally {
            connection.disconnect()
        }
    }

    companion object {
        const val SCHEME: String = "https"
        const val HOST: String = "api.search.brave.com"
        const val DEFAULT_HTTPS_PORT: Int = 443
        const val PATH: String = "/res/v1/web/search"
        const val ENDPOINT_URL: String = "https://api.search.brave.com/res/v1/web/search"
        const val HEADER_SUBSCRIPTION_TOKEN: String = "X-Subscription-Token"

        const val CONNECT_TIMEOUT_MILLIS: Int = 15_000
        const val READ_TIMEOUT_MILLIS: Int = 30_000
        const val MAX_RESPONSE_BYTES: Int = 512 * 1024

        private const val HTTP_TOO_MANY_REQUESTS: Int = 429
        private val PINNED_BASE_URI: URI = URI(ENDPOINT_URL)

        internal fun buildSearchUri(
            request: BraveSearchRequest,
            baseUri: URI = PINNED_BASE_URI,
        ): URI {
            require(
                baseUri.scheme == SCHEME &&
                    !baseUri.host.isNullOrEmpty() &&
                    baseUri.rawPath == PATH &&
                    baseUri.rawUserInfo == null &&
                    baseUri.rawFragment == null,
            ) {
                "Invalid Brave Search base URI"
            }
            val params = LinkedHashMap<String, String>(4)
            params["q"] = request.query
            params["count"] = request.count.toString()
            params["safesearch"] = request.safeSearch.apiValue
            if (request.freshness != BraveFreshness.ANY) {
                params["freshness"] = request.freshness.apiValue
            }
            val query = params.entries.joinToString("&") { (key, value) ->
                encodeComponent(key) + "=" + encodeComponent(value)
            }
            val authority = if (baseUri.port == -1) baseUri.host else "${baseUri.host}:${baseUri.port}"
            return URI("$SCHEME://$authority$PATH?$query")
        }

        private fun encodeComponent(value: String): String =
            URLEncoder.encode(value, Charsets.UTF_8.name()).replace("+", "%20")

        internal fun defaultSystemTrustManager(): X509TrustManager {
            val factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
            factory.init(null as KeyStore?)
            return factory.trustManagers.filterIsInstance<X509TrustManager>().firstOrNull()
                ?: throw IllegalStateException("No system X509TrustManager available")
        }

        private fun configureSystemTls(
            connection: HttpsURLConnection,
            targetHost: String,
            systemTrustManager: X509TrustManager,
        ) {
            val sslContext = SSLContext.getInstance("TLS")
            sslContext.init(null, arrayOf<TrustManager>(systemTrustManager), SecureRandom())
            connection.sslSocketFactory = sslContext.socketFactory
            val defaultVerifier = HttpsURLConnection.getDefaultHostnameVerifier()
            val verifierHost = targetHost.removeSurrounding("[", "]")
            connection.hostnameVerifier = HostnameVerifier { _, session ->
                defaultVerifier.verify(verifierHost, session)
            }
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
                    throw IOException("Brave Search response exceeded the $maxBytes-byte limit.")
                }
                out.write(buffer, 0, read)
            }
            return out.toByteArray().toString(Charsets.UTF_8)
        }
    }
}
