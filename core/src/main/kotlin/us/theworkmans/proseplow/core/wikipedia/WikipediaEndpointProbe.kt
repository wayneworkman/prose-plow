package us.theworkmans.proseplow.core.wikipedia

import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.cert.CertificateException
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException

/**
 * Factory creating a [WikipediaTransport] bound to a specific [WikipediaEndpoint], used by the
 * Settings connection check so a probe always tests the exact endpoint it was started for.
 */
fun interface WikipediaTransportFactory {
    fun forEndpoint(endpoint: WikipediaEndpoint): WikipediaTransport
}

/**
 * Live two-step health state of a custom [WikipediaEndpoint] in Settings:
 * 1. a MediaWiki Action API search (`action=query&list=search`) for the build's probe query; and
 * 2. if search succeeds, a full article fetch and HTML-to-Markdown render (`action=parse`) of the
 *    first article returned by that search.
 */
sealed interface WikipediaProbeStatus {

    /** Default `en.wikipedia.org` is active or no custom endpoint is being checked. */
    data object Idle : WikipediaProbeStatus

    /** Step 1 is running against [endpoint]. */
    data class CheckingSearch(val endpoint: WikipediaEndpoint) : WikipediaProbeStatus

    /**
     * Step 1 failed against [endpoint].
     *
     * @property detail human-readable failure reason, or null when [emptyResults] is true.
     * @property emptyResults true when the server answered valid JSON with zero search hits.
     */
    data class SearchFailed(
        val endpoint: WikipediaEndpoint,
        val detail: String?,
        val emptyResults: Boolean = false,
    ) : WikipediaProbeStatus

    /** Step 1 succeeded (first hit [firstTitle]); Step 2 is now retrieving that article. */
    data class CheckingArticle(
        val endpoint: WikipediaEndpoint,
        val firstTitle: String,
    ) : WikipediaProbeStatus

    /** Step 1 succeeded (first hit [firstTitle]), and Step 2 failed with [detail]. */
    data class ArticleFailed(
        val endpoint: WikipediaEndpoint,
        val firstTitle: String,
        val detail: String,
    ) : WikipediaProbeStatus

    /** Both Step 1 (search, first hit [firstTitle]) and Step 2 (article retrieval [retrievedTitle]) succeeded. */
    data class Passed(
        val endpoint: WikipediaEndpoint,
        val firstTitle: String,
        val retrievedTitle: String,
    ) : WikipediaProbeStatus
}

/**
 * Executes the two-step search + first-article-retrieval check against a custom
 * [WikipediaEndpoint], emitting intermediate and terminal [WikipediaProbeStatus] updates.
 */
object WikipediaEndpointProbe {

    suspend fun run(
        endpoint: WikipediaEndpoint,
        transport: WikipediaTransport,
        probeQuery: String,
        probeSearchLimit: Int = 1,
        onStatus: (WikipediaProbeStatus) -> Unit,
    ) {
        onStatus(WikipediaProbeStatus.CheckingSearch(endpoint))
        val service = WikipediaService(transport, cacheLimit = 1)
        val hits = try {
            service.search(probeQuery, limit = probeSearchLimit.coerceAtLeast(1))
        } catch (e: IOException) {
            onStatus(WikipediaProbeStatus.SearchFailed(endpoint, describeFailure(e, endpoint)))
            return
        } catch (e: IllegalArgumentException) {
            onStatus(WikipediaProbeStatus.SearchFailed(endpoint, describeFailure(e, endpoint)))
            return
        }
        val firstTitle = hits.firstOrNull()?.title?.trim()?.takeIf { it.isNotEmpty() }
        if (firstTitle == null) {
            onStatus(WikipediaProbeStatus.SearchFailed(endpoint, detail = null, emptyResults = true))
            return
        }

        onStatus(WikipediaProbeStatus.CheckingArticle(endpoint, firstTitle))
        val article = try {
            service.article(firstTitle).getOrElse { err ->
                onStatus(WikipediaProbeStatus.ArticleFailed(endpoint, firstTitle, describeFailure(err, endpoint)))
                return
            }
        } catch (e: IOException) {
            onStatus(WikipediaProbeStatus.ArticleFailed(endpoint, firstTitle, describeFailure(e, endpoint)))
            return
        }
        if (article.markdown.isBlank()) {
            onStatus(WikipediaProbeStatus.ArticleFailed(endpoint, firstTitle, "Article rendered empty text."))
            return
        }
        onStatus(WikipediaProbeStatus.Passed(endpoint, firstTitle, article.title))
    }

    internal fun describeFailure(error: Throwable, endpoint: WikipediaEndpoint): String {
        if (isCertificateTrustFailure(error)) {
            val detail = rootMessage(error)
            return if (detail != null) {
                "TLS certificate is not trusted ($detail)"
            } else {
                "TLS certificate is not trusted"
            }
        }
        return when (error) {
            is UnknownHostException -> "Could not resolve host ${endpoint.host}"
            is SocketTimeoutException -> error.message?.takeIf { it.isNotBlank() } ?: "Connection timed out"
            is ConnectException -> error.message?.takeIf { it.isNotBlank() } ?: "Connection refused"
            is SSLException -> error.message?.takeIf { it.isNotBlank() } ?: "TLS handshake failed"
            else -> error.message?.takeIf { it.isNotBlank() } ?: error.javaClass.simpleName
        }
    }

    private fun isCertificateTrustFailure(error: Throwable): Boolean {
        var cur: Throwable? = error
        var depth = 0
        while (cur != null && depth < 8) {
            if (cur is CertificateException || cur is SSLHandshakeException) return true
            val msg = cur.message.orEmpty()
            if ("CertPathValidatorException" in msg || "Trust anchor" in msg || "Untrusted" in msg) return true
            cur = cur.cause
            depth++
        }
        return false
    }

    private fun rootMessage(error: Throwable): String? {
        var cur: Throwable? = error
        var lastMsg: String? = null
        var depth = 0
        while (cur != null && depth < 8) {
            val m = cur.message?.trim()?.takeIf { it.isNotEmpty() }
            if (m != null) lastMsg = m
            cur = cur.cause
            depth++
        }
        return lastMsg
    }
}
