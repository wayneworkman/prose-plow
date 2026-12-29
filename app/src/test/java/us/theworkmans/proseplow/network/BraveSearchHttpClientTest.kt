package us.theworkmans.proseplow.network

import com.sun.net.httpserver.HttpsConfigurator
import com.sun.net.httpserver.HttpsServer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import us.theworkmans.proseplow.DataLayout
import us.theworkmans.proseplow.core.brave.BraveFreshness
import us.theworkmans.proseplow.core.brave.BraveSafeSearch
import us.theworkmans.proseplow.core.brave.BraveSearchRequest
import us.theworkmans.proseplow.core.brave.BraveSearchService
import us.theworkmans.proseplow.data.BraveApiKeyStore
import us.theworkmans.proseplow.data.SealedFile
import us.theworkmans.proseplow.security.AppFiles
import us.theworkmans.proseplow.security.TestKeys
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.net.URI
import java.security.KeyStore
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

class BraveSearchHttpClientTest {

    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun `buildSearchUri pins https api_search_brave_com and rejects cleartext or wrong paths`() {
        val defaultReq = BraveSearchRequest(
            query = "C++ & Kotlin",
            count = 5,
            safeSearch = BraveSafeSearch.MODERATE,
            freshness = BraveFreshness.ANY,
        )
        val uri = BraveSearchHttpClient.buildSearchUri(defaultReq)
        assertEquals("https", uri.scheme)
        assertEquals("api.search.brave.com", uri.host)
        assertEquals("/res/v1/web/search", uri.rawPath)
        assertNull(uri.rawFragment)
        assertEquals("q=C%2B%2B%20%26%20Kotlin&count=5&safesearch=moderate", uri.rawQuery)

        val freshUri = BraveSearchHttpClient.buildSearchUri(
            defaultReq.copy(count = 10, safeSearch = BraveSafeSearch.STRICT, freshness = BraveFreshness.PAST_WEEK),
        )
        assertEquals("q=C%2B%2B%20%26%20Kotlin&count=10&safesearch=strict&freshness=pw", freshUri.rawQuery)

        // Non-https schemes, wrong paths, userinfo, queries, or fragments on baseUri are rejected.
        for (badBase in listOf(
            "http://api.search.brave.com/res/v1/web/search",
            "https://api.search.brave.com/other/path",
            "https://user:pass@api.search.brave.com/res/v1/web/search",
            "https://api.search.brave.com/res/v1/web/search#frag",
        )) {
            assertThrows(IllegalArgumentException::class.java) {
                BraveSearchHttpClient.buildSearchUri(defaultReq, URI(badBase))
            }
        }
    }

    @Test
    fun `https client sends X-Subscription-Token omits contact email blocks redirects caps bytes and never leaks key in errors`() = runTest {
        val (serverSsl, trustManager) = createLoopbackTls()
        val seenToken = AtomicReference<String?>()
        val seenUserAgent = AtomicReference<String?>()
        val seenAccept = AtomicReference<String?>()
        val seenQuery = AtomicReference<String?>()
        val mode = AtomicReference("ok")

        val server = HttpsServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.httpsConfigurator = HttpsConfigurator(serverSsl)
        server.createContext("/res/v1/web/search") { exchange ->
            seenToken.set(exchange.requestHeaders.getFirst("X-Subscription-Token"))
            seenUserAgent.set(exchange.requestHeaders.getFirst("User-Agent"))
            seenAccept.set(exchange.requestHeaders.getFirst("Accept"))
            seenQuery.set(exchange.requestURI.rawQuery)
            when (mode.get()) {
                "401" -> {
                    // Server even tries to echo the token in error body: client must never read or echo it!
                    val body = "Invalid key BSA_TOP_SECRET_999".toByteArray(Charsets.UTF_8)
                    exchange.sendResponseHeaders(401, body.size.toLong())
                    exchange.responseBody.use { it.write(body) }
                }
                "403" -> {
                    exchange.sendResponseHeaders(403, -1)
                    exchange.close()
                }
                "429" -> {
                    exchange.sendResponseHeaders(429, -1)
                    exchange.close()
                }
                "redirect" -> {
                    exchange.responseHeaders.set("Location", "https://evil.invalid/steal")
                    exchange.sendResponseHeaders(302, -1)
                    exchange.close()
                }
                "oversized" -> {
                    val big = ByteArray(2048) { 'x'.code.toByte() }
                    exchange.sendResponseHeaders(200, big.size.toLong())
                    exchange.responseBody.use { it.write(big) }
                }
                else -> {
                    val json = """{"web":{"results":[{"title":"Brave Result","url":"https://brave.com/search/","description":"Private web search"}]}}"""
                        .toByteArray(Charsets.UTF_8)
                    exchange.responseHeaders.set("Content-Type", "application/json; charset=utf-8")
                    exchange.sendResponseHeaders(200, json.size.toLong())
                    exchange.responseBody.use { it.write(json) }
                }
            }
        }
        server.start()
        try {
            val port = server.address.port
            val files = AppFiles(temp.newFolder("files"), temp.newFolder("cache"))
            val layout = DataLayout(files)
            val keyStore = BraveApiKeyStore.open(
                SealedFile(layout.braveKey, DataLayout.BRAVE_KEY_PURPOSE, TestKeys.cipher(), layout.kept, "brave-key"),
            )
            val secretToken = "BSA_TOP_SECRET_999"

            val client = BraveSearchHttpClient(
                ioDispatcher = Dispatchers.IO,
                apiKey = { keyStore },
                baseUri = URI("https://127.0.0.1:$port/res/v1/web/search"),
                connectTimeoutMillis = 5_000,
                readTimeoutMillis = 5_000,
                maxResponseBytes = 1024,
                systemTrustManagerProvider = { trustManager },
            )

            // 1. Before saving a key, searchJson fails cleanly without opening any connection.
            val missingErr = assertThrowsIo { client.searchJson(BraveSearchRequest("kotlin")) }
            assertTrue("No Brave Search API key" in missingErr.message.orEmpty())
            assertNull(seenToken.get())

            // 2. Save key and run end-to-end HTTPS query through BraveSearchService.
            assertTrue(keyStore.save(secretToken.toCharArray()))
            val hits = BraveSearchService(client).search(
                BraveSearchRequest("kotlin multiplatform", count = 3, safeSearch = BraveSafeSearch.STRICT, freshness = BraveFreshness.PAST_DAY),
            )
            assertEquals(1, hits.size)
            assertEquals("Brave Result", hits.single().title)
            assertEquals("https://brave.com/search/", hits.single().url)
            assertEquals(secretToken, seenToken.get())
            assertEquals("application/json", seenAccept.get())
            assertTrue(seenUserAgent.get().orEmpty().startsWith("ProsePlow/"))
            assertFalse("User-Agent must never include an email address", "mailto:" in seenUserAgent.get().orEmpty())
            assertEquals("q=kotlin%20multiplatform&count=3&safesearch=strict&freshness=pd", seenQuery.get())

            // 3. HTTP 401, 403, 429, 302 redirect, and >1024-byte responses fail cleanly and NEVER leak secretToken.
            mode.set("401")
            val err401 = assertThrowsIo { client.searchJson(BraveSearchRequest("kotlin")) }
            assertTrue("HTTP 401" in err401.message.orEmpty())
            assertFalse("exception must never echo API key", secretToken in err401.message.orEmpty())

            mode.set("403")
            val err403 = assertThrowsIo { client.searchJson(BraveSearchRequest("kotlin")) }
            assertTrue("HTTP 403" in err403.message.orEmpty())
            assertFalse(secretToken in err403.message.orEmpty())

            mode.set("429")
            val err429 = assertThrowsIo { client.searchJson(BraveSearchRequest("kotlin")) }
            assertTrue("429" in err429.message.orEmpty())
            assertFalse(secretToken in err429.message.orEmpty())

            mode.set("redirect")
            val errRedirect = assertThrowsIo { client.searchJson(BraveSearchRequest("kotlin")) }
            assertTrue("redirect" in errRedirect.message.orEmpty())
            assertFalse(secretToken in errRedirect.message.orEmpty())

            mode.set("oversized")
            val errSize = assertThrowsIo { client.searchJson(BraveSearchRequest("kotlin")) }
            assertTrue("1024" in errSize.message.orEmpty())
            assertFalse(secretToken in errSize.message.orEmpty())

            // 4. Untrusted TLS certificate fails closed without leaking the API key.
            val untrustedClient = BraveSearchHttpClient(
                ioDispatcher = Dispatchers.IO,
                apiKey = { keyStore },
                baseUri = URI("https://127.0.0.1:$port/res/v1/web/search"),
                connectTimeoutMillis = 5_000,
                readTimeoutMillis = 5_000,
                maxResponseBytes = 1024,
                systemTrustManagerProvider = {
                    object : X509TrustManager {
                        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) =
                            throw CertificateException("No client")
                        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) =
                            throw CertificateException("Untrusted server")
                        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
                    }
                },
            )
            val errTls = assertThrowsIo { untrustedClient.searchJson(BraveSearchRequest("kotlin")) }
            assertTrue("TLS certificate verification failed" in errTls.message.orEmpty())
            assertFalse(secretToken in errTls.message.orEmpty())
        } finally {
            server.stop(0)
        }
    }

    private suspend fun assertThrowsIo(block: suspend () -> Unit): IOException {
        try {
            block()
        } catch (e: IOException) {
            return e
        }
        throw AssertionError("Expected IOException")
    }

    private fun createLoopbackTls(): Pair<SSLContext, X509TrustManager> {
        val ksFile = File(temp.root, "brave-test-${System.nanoTime()}.p12")
        val pass = "changeit".toCharArray()
        val javaHome = System.getProperty("java.home")
        val keytool = File(javaHome, "bin/keytool").takeIf { it.isFile }?.absolutePath ?: "keytool"
        val proc = ProcessBuilder(
            keytool, "-genkeypair", "-alias", "srv", "-keyalg", "RSA", "-keysize", "2048",
            "-sigalg", "SHA256withRSA", "-storetype", "PKCS12",
            "-keystore", ksFile.absolutePath, "-storepass", "changeit", "-keypass", "changeit",
            "-dname", "CN=127.0.0.1", "-ext", "SAN=ip:127.0.0.1", "-validity", "30",
        ).redirectErrorStream(true).start()
        val out = proc.inputStream.bufferedReader().readText()
        assertEquals("keytool failed: $out", 0, proc.waitFor())

        val ks = KeyStore.getInstance("PKCS12")
        ksFile.inputStream().use { ks.load(it, pass) }
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
        kmf.init(ks, pass)
        val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        tmf.init(ks)
        val tm = tmf.trustManagers.filterIsInstance<X509TrustManager>().single()
        val ctx = SSLContext.getInstance("TLS")
        ctx.init(kmf.keyManagers, arrayOf(tm), SecureRandom())
        return ctx to tm
    }
}
