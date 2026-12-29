package us.theworkmans.proseplow.network

import com.sun.net.httpserver.HttpServer
import com.sun.net.httpserver.HttpsConfigurator
import com.sun.net.httpserver.HttpsServer
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import us.theworkmans.proseplow.BuildConfig
import us.theworkmans.proseplow.core.tools.ToolCall
import us.theworkmans.proseplow.core.wikipedia.CertificateInspector
import us.theworkmans.proseplow.core.wikipedia.CertificateTarget
import us.theworkmans.proseplow.core.wikipedia.TrustedCertificate
import us.theworkmans.proseplow.core.wikipedia.WikipediaEndpoint
import us.theworkmans.proseplow.core.wikipedia.WikipediaEndpointProbe
import us.theworkmans.proseplow.core.wikipedia.WikipediaProbeStatus
import us.theworkmans.proseplow.core.wikipedia.WikipediaService
import us.theworkmans.proseplow.core.wikipedia.WikipediaTools
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.security.KeyStore
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager

class WikipediaHttpClientTest {

    @get:Rule
    val temp = TemporaryFolder()

    private val emptySystemTrustManager = object : X509TrustManager {
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
            throw CertificateException("No client trust")
        }

        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
            throw CertificateException("Untrusted by system CAs")
        }

        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }

    @Test
    fun `http custom endpoint serves MediaWiki requests, omits contact email, enforces redirects and caps response size`() = runTest {
        val lastUserAgent = AtomicReference<String?>()
        val lastQuery = AtomicReference<String?>()
        val mode = AtomicReference("ok")

        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/mw/w/api.php") { exchange ->
            lastUserAgent.set(exchange.requestHeaders.getFirst("User-Agent"))
            lastQuery.set(exchange.requestURI.rawQuery)
            when (mode.get()) {
                "redirect" -> {
                    exchange.responseHeaders.set("Location", "http://evil.invalid/w/api.php")
                    exchange.sendResponseHeaders(302, -1)
                    exchange.close()
                }
                "rate_limit" -> {
                    exchange.sendResponseHeaders(429, -1)
                    exchange.close()
                }
                "oversized" -> {
                    val big = ByteArray(4096) { 'a'.code.toByte() }
                    exchange.sendResponseHeaders(200, big.size.toLong())
                    exchange.responseBody.use { it.write(big) }
                }
                else -> {
                    val body = """{"query":{"search":[{"title":"Local Page","snippet":"From custom endpoint"}]}}"""
                        .toByteArray(Charsets.UTF_8)
                    exchange.responseHeaders.set("Content-Type", "application/json; charset=utf-8")
                    exchange.sendResponseHeaders(200, body.size.toLong())
                    exchange.responseBody.use { it.write(body) }
                }
            }
        }
        server.start()
        try {
            val port = server.address.port
            val endpoint = (WikipediaEndpoint.parse("http://127.0.0.1:$port/mw/wiki/Main_Page") as WikipediaEndpoint.Parsed.Valid).endpoint
            val client = WikipediaHttpClient(
                endpoint = { endpoint },
                contactEmail = { "private@example.org" },
                maxResponseBytes = 1024,
            )

            val hits = WikipediaService(client).search("Local")
            assertEquals("Local Page", hits.single().title)
            assertTrue(lastQuery.get()!!.contains("srsearch=Local"))
            // Custom endpoints must never receive the user's contact email in User-Agent.
            assertFalse("private@example.org" in lastUserAgent.get().orEmpty())
            assertTrue(lastUserAgent.get().orEmpty().startsWith("ProsePlow/"))

            mode.set("redirect")
            assertThrowsIo { client.getJson(mapOf("action" to "query")) }

            mode.set("rate_limit")
            val rateErr = assertThrowsIo { client.getJson(mapOf("action" to "query")) }
            assertTrue("429" in rateErr.message.orEmpty())

            mode.set("oversized")
            val sizeErr = assertThrowsIo { client.getJson(mapOf("action" to "query")) }
            assertTrue("1024" in sizeErr.message.orEmpty())
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `https self-signed certificate inspection sends no HTTP request, pins strictly to host-port and stops trusting on removal`() = runTest {
        val (sslContextA, certA) = createSelfSignedSslContext(
            // Deliberately expired and mismatched CN to prove explicit host:port leaf pinning works.
            dname = "CN=mismatched.invalid, O=Home Wiki",
            startDate = "-60d",
            validityDays = 10,
        )
        val (sslContextB, _) = createSelfSignedSslContext(
            dname = "CN=other-server.invalid",
            startDate = "-1d",
            validityDays = 30,
        )

        val httpRequestsSeenA = AtomicInteger(0)
        val serverA = HttpsServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        serverA.httpsConfigurator = HttpsConfigurator(sslContextA)
        serverA.createContext("/") { exchange ->
            httpRequestsSeenA.incrementAndGet()
            val body = """{"query":{"search":[{"title":"Pinned TLS Page","snippet":"Trusted self-signed"}]}}"""
                .toByteArray(Charsets.UTF_8)
            exchange.responseHeaders.set("Content-Type", "application/json; charset=utf-8")
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        val serverB = HttpsServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        serverB.httpsConfigurator = HttpsConfigurator(sslContextB)
        serverB.createContext("/") { exchange ->
            exchange.sendResponseHeaders(200, 2)
            exchange.responseBody.use { it.write("{}".toByteArray()) }
        }

        serverA.start()
        serverB.start()
        try {
            val portA = serverA.address.port
            val portB = serverB.address.port
            var activeEndpoint = (WikipediaEndpoint.parse("https://127.0.0.1:$portA") as WikipediaEndpoint.Parsed.Valid).endpoint
            val trusted = mutableListOf<TrustedCertificate>()

            val client = WikipediaHttpClient(
                endpoint = { activeEndpoint },
                trustedCertificates = { trusted.toList() },
                systemTrustManagerProvider = { emptySystemTrustManager },
            )

            // 1. Before trusting, HTTPS request fails TLS verification and sends no HTTP request.
            assertThrowsIo { client.getJson(mapOf("action" to "query")) }
            assertEquals(0, httpRequestsSeenA.get())

            // 2. Fetch leaf certificate for user inspection: returns exact DER bytes and sends zero HTTP requests.
            val fetchedDer = client.fetchLeafCertificate(CertificateTarget("127.0.0.1", portA))
            assertEquals(0, httpRequestsSeenA.get())
            val inspected = CertificateInspector.inspect(fetchedDer)
            assertEquals(
                CertificateInspector.inspect(certA.encoded).sha256Fingerprint,
                inspected.sha256Fingerprint,
            )
            assertTrue(inspected.isExpired(System.currentTimeMillis()))
            assertFalse(inspected.matchesHost("127.0.0.1"))

            // 3. User trusts the certificate for 127.0.0.1:portA.
            val pinned = CertificateInspector.fromDer("127.0.0.1", portA, 1_700_000_000_000L, fetchedDer)
            trusted += pinned

            val hits = WikipediaService(client).search("Pinned")
            assertEquals("Pinned TLS Page", hits.single().title)
            assertEquals(1, httpRequestsSeenA.get())

            // 4. Pin is strictly bound to 127.0.0.1:portA: connecting via localhost:portA or 127.0.0.1:portB must fail!
            activeEndpoint = (WikipediaEndpoint.parse("https://localhost:$portA") as WikipediaEndpoint.Parsed.Valid).endpoint
            assertThrowsIo { client.getJson(mapOf("action" to "query")) }

            activeEndpoint = (WikipediaEndpoint.parse("https://127.0.0.1:$portB") as WikipediaEndpoint.Parsed.Valid).endpoint
            assertThrowsIo { client.getJson(mapOf("action" to "query")) }

            // 5. Removing the trusted certificate immediately revokes trust (no TLS session resumption bypass).
            activeEndpoint = (WikipediaEndpoint.parse("https://127.0.0.1:$portA") as WikipediaEndpoint.Parsed.Valid).endpoint
            trusted.clear()
            assertThrowsIo { client.getJson(mapOf("action" to "query")) }
        } finally {
            serverA.stop(0)
            serverB.stop(0)
        }
    }

    @Test
    fun `live localhost 8080 MediaWiki mirror works end-to-end through WikipediaHttpClient and WikipediaTools when running`() = runTest {
        val reachable = try {
            Socket().use { sock ->
                sock.connect(InetSocketAddress("127.0.0.1", 8080), 500)
                true
            }
        } catch (_: IOException) {
            false
        }
        assumeTrue("localhost:8080 MediaWiki mirror not running; skipping live check", reachable)

        val endpoint = (WikipediaEndpoint.parse("http://localhost:8080/wiki/Main_Page") as WikipediaEndpoint.Parsed.Valid).endpoint
        val client = WikipediaHttpClient(endpoint = { endpoint })
        val tools = WikipediaTools(WikipediaService(client)) { endpoint }

        val readRes = tools.execute(ToolCall("wiki_read", mapOf("title" to "Moon (disambiguation)")))
        assertFalse("wiki_read failed: ${readRes.output}", readRes.isError)
        assertTrue("# Moon (disambiguation)" in readRes.output)
        assertEquals("http://localhost:8080/wiki/Moon_(disambiguation)", readRes.sources.single().url)

        val grepRes = tools.execute(ToolCall("wiki_grep", mapOf("title" to "Moon (disambiguation)", "pattern" to "Virginia")))
        assertFalse(grepRes.isError)
        assertTrue("Virginia" in grepRes.output)

        val missingRes = tools.execute(ToolCall("wiki_read", mapOf("title" to "Nonexistent_Page_ProsePlow_Test_9999")))
        assertTrue(missingRes.isError)
        assertTrue("No Wikipedia article titled" in missingRes.output)
    }

    @Test
    fun `forEndpoint and WikipediaEndpointProbe run end-to-end over real HTTPS with self-signed certificate pinning`() = runTest {
        val (sslContext, _) = createSelfSignedSslContext(
            dname = "CN=self-hosted-wiki.lan",
            startDate = "-1d",
            validityDays = 30,
        )
        val server = HttpsServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.httpsConfigurator = HttpsConfigurator(sslContext)
        server.createContext("/w/api.php") { exchange ->
            val q = exchange.requestURI.rawQuery.orEmpty()
            val json = if ("action=query" in q) {
                """{"query":{"search":[{"title":"Alphabet","snippet":"Writing system"}]}}"""
            } else {
                """{"parse":{"title":"Alphabet","displaytitle":"Alphabet","revid":42,"text":"<div class=\"mw-parser-output\"><p>An alphabet is a standard set of letters.</p></div>"}}"""
            }
            val bytes = json.toByteArray(Charsets.UTF_8)
            exchange.responseHeaders.set("Content-Type", "application/json; charset=utf-8")
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            val port = server.address.port
            val targetEndpoint = (WikipediaEndpoint.parse("https://127.0.0.1:$port/wiki/") as WikipediaEndpoint.Parsed.Valid).endpoint
            val trusted = mutableListOf<TrustedCertificate>()
            val client = WikipediaHttpClient(
                trustedCertificates = { trusted.toList() },
                systemTrustManagerProvider = { emptySystemTrustManager },
            )

            val untrustedStatuses = mutableListOf<WikipediaProbeStatus>()
            WikipediaEndpointProbe.run(
                endpoint = targetEndpoint,
                transport = client.forEndpoint(targetEndpoint),
                probeQuery = BuildConfig.WIKIPEDIA_PROBE_QUERY,
                probeSearchLimit = BuildConfig.WIKIPEDIA_PROBE_SEARCH_LIMIT,
                onStatus = untrustedStatuses::add,
            )
            val failed = untrustedStatuses.last() as WikipediaProbeStatus.SearchFailed
            assertTrue("TLS certificate is not trusted" in failed.detail.orEmpty())

            val leafDer = client.fetchLeafCertificate(CertificateTarget("127.0.0.1", port))
            trusted += CertificateInspector.fromDer("127.0.0.1", port, 1_700_000_000_000L, leafDer)

            val trustedStatuses = mutableListOf<WikipediaProbeStatus>()
            WikipediaEndpointProbe.run(
                endpoint = targetEndpoint,
                transport = client.forEndpoint(targetEndpoint),
                probeQuery = BuildConfig.WIKIPEDIA_PROBE_QUERY,
                probeSearchLimit = BuildConfig.WIKIPEDIA_PROBE_SEARCH_LIMIT,
                onStatus = trustedStatuses::add,
            )
            assertEquals(
                WikipediaProbeStatus.Passed(targetEndpoint, "Alphabet", "Alphabet"),
                trustedStatuses.last(),
            )
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `live localhost 8443 HTTPS MediaWiki mirror passes self-signed certificate capture, probe and tools when running`() = runTest {
        val reachable = try {
            Socket().use { sock ->
                sock.connect(InetSocketAddress("127.0.0.1", 8443), 500)
                true
            }
        } catch (_: IOException) {
            false
        }
        assumeTrue("localhost:8443 HTTPS MediaWiki mirror not running; skipping live TLS check", reachable)

        val endpoint = (WikipediaEndpoint.parse("https://127.0.0.1:8443/wiki/Main_Page") as WikipediaEndpoint.Parsed.Valid).endpoint
        val trusted = mutableListOf<TrustedCertificate>()
        val client = WikipediaHttpClient(
            endpoint = { endpoint },
            trustedCertificates = { trusted.toList() },
        )

        // Capture live self-signed certificate and pin it for 127.0.0.1:8443.
        val der = client.fetchLeafCertificate(CertificateTarget("127.0.0.1", 8443))
        trusted += CertificateInspector.fromDer("127.0.0.1", 8443, System.currentTimeMillis(), der)

        // Run the build's two-step health probe ("Alphabet" search + first-hit article retrieval).
        val probeEvents = mutableListOf<WikipediaProbeStatus>()
        WikipediaEndpointProbe.run(
            endpoint = endpoint,
            transport = client.forEndpoint(endpoint),
            probeQuery = BuildConfig.WIKIPEDIA_PROBE_QUERY,
            probeSearchLimit = BuildConfig.WIKIPEDIA_PROBE_SEARCH_LIMIT,
            onStatus = probeEvents::add,
        )
        assertTrue("Expected Passed, got ${probeEvents.last()}", probeEvents.last() is WikipediaProbeStatus.Passed)

        // Execute wiki_read and wiki_grep through WikipediaTools over pinned TLS.
        val tools = WikipediaTools(WikipediaService(client)) { endpoint }
        val readRes = tools.execute(ToolCall("wiki_read", mapOf("title" to "Moon (disambiguation)")))
        assertFalse("wiki_read failed: ${readRes.output}", readRes.isError)
        assertEquals("https://127.0.0.1:8443/wiki/Moon_(disambiguation)", readRes.sources.single().url)
    }

    @Test
    fun `split-horizon DNS resolving custom MediaWiki or certificate host to LAN IP stamps local network and refuses when removed`() = runTest {
        var allowed = false
        val usedCalls = AtomicInteger(0)
        val dnsCalls = AtomicInteger(0)
        val client = WikipediaHttpClient(
            localNetworkAllowed = { allowed },
            onLocalNetworkUsed = { usedCalls.incrementAndGet() },
            dnsResolver = { host ->
                dnsCalls.incrementAndGet()
                when (host) {
                    "wiki.corp.example.com" -> arrayOf(
                        InetAddress.getByAddress(host, byteArrayOf(192.toByte(), 168.toByte(), 1, 50)),
                    )
                    else -> arrayOf(
                        InetAddress.getByAddress(host, byteArrayOf(127, 0, 0, 1)),
                    )
                }
            },
        )

        val splitHorizonEndpoint = (WikipediaEndpoint.parse("https://wiki.corp.example.com/wiki/") as WikipediaEndpoint.Parsed.Valid).endpoint
        assertFalse("Domain syntax alone looks public before DNS", splitHorizonEndpoint.usesLocalNetwork)

        // While removed (!allowed), both API GET and TLS certificate fetch abort before opening any socket.
        val apiErr = assertThrowsIo { client.forEndpoint(splitHorizonEndpoint).getJson(mapOf("action" to "query")) }
        assertTrue("removed" in apiErr.message.orEmpty())
        val certErr = assertThrowsIo { client.fetchLeafCertificate(CertificateTarget("wiki.corp.example.com", 8443)) }
        assertTrue("removed" in certErr.message.orEmpty())
        assertEquals(0, usedCalls.get())
        assertEquals(2, dnsCalls.get())

        // IPv4-mapped IPv6 LAN literals ([::ffff:192.168.1.1]) are also refused immediately without DNS lookup.
        val mappedLanEndpoint = (WikipediaEndpoint.parse("http://[::ffff:192.168.1.1]:8080") as WikipediaEndpoint.Parsed.Valid).endpoint
        assertTrue(mappedLanEndpoint.usesLocalNetwork)
        val mappedErr = assertThrowsIo { client.forEndpoint(mappedLanEndpoint).getJson(mapOf("action" to "query")) }
        assertTrue("removed" in mappedErr.message.orEmpty())
        assertEquals("IPv6 literal must not invoke DNS resolver", 2, dnsCalls.get())
    }

    private suspend fun assertThrowsIo(block: suspend () -> Unit): IOException {
        try {
            block()
        } catch (e: IOException) {
            return e
        }
        throw AssertionError("Expected IOException")
    }

    private fun createSelfSignedSslContext(
        dname: String,
        startDate: String,
        validityDays: Int,
    ): Pair<SSLContext, X509Certificate> {
        val ksFile = File(temp.root, "tls-${System.nanoTime()}.p12")
        val pass = "changeit".toCharArray()
        val javaHome = System.getProperty("java.home")
        val keytool = File(javaHome, "bin/keytool").takeIf { it.isFile }?.absolutePath ?: "keytool"
        val proc = ProcessBuilder(
            keytool, "-genkeypair", "-alias", "srv", "-keyalg", "RSA", "-keysize", "2048",
            "-sigalg", "SHA256withRSA", "-storetype", "PKCS12",
            "-keystore", ksFile.absolutePath, "-storepass", "changeit", "-keypass", "changeit",
            "-dname", dname, "-startdate", startDate, "-validity", validityDays.toString(),
        ).redirectErrorStream(true).start()
        val out = proc.inputStream.bufferedReader().readText()
        assertEquals("keytool failed: $out", 0, proc.waitFor())

        val ks = KeyStore.getInstance("PKCS12")
        ksFile.inputStream().use { ks.load(it, pass) }
        val cert = ks.getCertificate("srv") as X509Certificate
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
        kmf.init(ks, pass)
        val ctx = SSLContext.getInstance("TLS")
        ctx.init(kmf.keyManagers, null, SecureRandom())
        return ctx to cert
    }
}
