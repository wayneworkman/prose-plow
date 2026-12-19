package us.theworkmans.proseplow.network

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import us.theworkmans.proseplow.BuildConfig
import us.theworkmans.proseplow.core.wikipedia.WikipediaEmail
import us.theworkmans.proseplow.core.wikipedia.WikipediaTransport
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.URI
import java.net.URLEncoder
import javax.net.ssl.HttpsURLConnection

/**
 * The single class in the app that opens a network connection: an HTTPS GET client confined to
 * `https://en.wikipedia.org/w/api.php`, implementing [WikipediaTransport].
 *
 * Security invariants:
 * - Only `https` and the exact host [ALLOWED_HOST] and path [ALLOWED_PATH] are ever constructed or
 *   contacted; Android's `network_security_config.xml` independently blocks cleartext and blocks
 *   TLS trust anchors for every other domain.
 * - HTTP redirects (`3xx`) are disabled (`instanceFollowRedirects = false`): MediaWiki resolves
 *   article redirects inside JSON (`redirects=1`), so an HTTP-level redirect can never steer the
 *   connection to another host.
 * - Caches and cookies are disabled (`useCaches = false`, no `CookieHandler`), timeouts are
 *   strictly bounded, and responses larger than [MAX_RESPONSE_BYTES] are aborted before buffering.
 * - Callers invoke this transport only when the active model's Wikipedia tool switch is on.
 */
class WikipediaHttpClient(
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val contactEmail: () -> String? = { null },
) : WikipediaTransport {

    @Throws(IOException::class)
    override suspend fun getJson(params: Map<String, String>): String = withContext(ioDispatcher) {
        val uri = buildApiUri(params)
        check(uri.scheme == ALLOWED_SCHEME && uri.host == ALLOWED_HOST && uri.rawPath == ALLOWED_PATH) {
            "Refused URI outside Wikipedia API allow-list"
        }
        val connection = (uri.toURL().openConnection() as? HttpsURLConnection)
            ?: throw IOException("Expected HttpsURLConnection.")
        try {
            connection.requestMethod = "GET"
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            connection.allowUserInteraction = false
            connection.connectTimeout = CONNECT_TIMEOUT_MILLIS
            connection.readTimeout = READ_TIMEOUT_MILLIS
            connection.setRequestProperty("User-Agent", WikipediaEmail.formatUserAgent(BuildConfig.VERSION_NAME, contactEmail()))
            connection.setRequestProperty("Accept", "application/json")
            connection.setRequestProperty("Accept-Encoding", "identity")

            val status = connection.responseCode
            // Verify the connected URL was never altered.
            val connectedHost = connection.url.host
            if (connectedHost != ALLOWED_HOST || connection.url.protocol != ALLOWED_SCHEME) {
                throw IOException("Unexpected connection target.")
            }
            if (status == HTTP_TOO_MANY_REQUESTS) {
                throw IOException("Wikipedia rate-limited the request (HTTP 429); wait a moment and try again.")
            }
            if (status != HttpsURLConnection.HTTP_OK) {
                throw IOException("Wikipedia returned HTTP $status.")
            }
            val declaredLength = connection.contentLengthLong
            if (declaredLength > MAX_RESPONSE_BYTES) {
                throw IOException("Wikipedia response ($declaredLength bytes) exceeds the ${MAX_RESPONSE_BYTES}-byte limit.")
            }
            connection.inputStream.use { stream ->
                readBoundedUtf8(stream, MAX_RESPONSE_BYTES)
            }
        } finally {
            connection.disconnect()
        }
    }

    companion object {
        const val ALLOWED_SCHEME: String = "https"
        const val ALLOWED_HOST: String = "en.wikipedia.org"
        const val ALLOWED_PATH: String = "/w/api.php"

        const val CONNECT_TIMEOUT_MILLIS: Int = 15_000
        const val READ_TIMEOUT_MILLIS: Int = 20_000
        const val MAX_RESPONSE_BYTES: Int = 8 * 1024 * 1024

        private const val HTTP_TOO_MANY_REQUESTS = 429

        internal fun buildApiUri(params: Map<String, String>): URI {
            val query = params.entries.joinToString("&") { (key, value) ->
                encodeComponent(key) + "=" + encodeComponent(value)
            }
            return URI("$ALLOWED_SCHEME://$ALLOWED_HOST$ALLOWED_PATH${if (query.isEmpty()) "" else "?$query"}")
        }

        private fun encodeComponent(value: String): String =
            URLEncoder.encode(value, Charsets.UTF_8.name()).replace("+", "%20")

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
