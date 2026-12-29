package us.theworkmans.proseplow.network

import com.sun.net.httpserver.HttpServer
import com.sun.net.httpserver.HttpsConfigurator
import com.sun.net.httpserver.HttpsServer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import us.theworkmans.proseplow.core.web.WebHopRequest
import us.theworkmans.proseplow.core.web.WebHopResponse
import us.theworkmans.proseplow.core.wikipedia.CertificateInspector
import us.theworkmans.proseplow.core.wikipedia.TrustedCertificate
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URI
import java.security.KeyStore
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.GZIPOutputStream
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager

class WebFetchHttpClientTest {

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
    fun `SSRF guard blocks host literals and DNS-resolved private loopback link-local CGNAT ULA and mapped IPv6 addresses before connecting`() = runTest {
        val serverHits = AtomicInteger(0)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            serverHits.incrementAndGet()
            exchange.sendResponseHeaders(200, 2)
            exchange.responseBody.use { it.write("ok".toByteArray()) }
        }
        server.start()
        try {
            val port = server.address.port
            var resolvedRecords: Array<InetAddress> = emptyArray()
            val dnsQueries = ArrayList<String>()

            val client = WebFetchHttpClient(
                ioDispatcher = Dispatchers.IO,
                trustedCertificates = { emptyList() },
                connectTimeoutMillis = 5_000,
                readTimeoutMillis = 5_000,
                maxResponseBytes = 1024,
                dnsResolver = { host ->
                    dnsQueries += host
                    resolvedRecords
                },
                systemTrustManagerProvider = { emptySystemTrustManager },
            )

            // 1. Direct private / loopback / metadata literals are rejected before even calling dnsResolver.
            for (literalUrl in listOf(
                "http://127.0.0.1:$port/secret",
                "http://localhost:$port/secret",
                "http://10.0.0.5/internal",
                "http://192.168.1.1/router",
                "http://172.20.0.1/admin",
                "http://169.254.169.254/latest/meta-data/",
                "http://100.64.0.10/cgnat",
                "http://[::1]:$port/ipv6-loopback",
                "http://[fd00::1]/ula",
                "http://[fe80::1]/link-local",
            )) {
                val err = assertThrowsIo { client.fetchHop(WebHopRequest(literalUrl, blockPrivateAddresses = true)) }
                assertTrue("Expected SSRF error for $literalUrl, got ${err.message}", "private or local" in err.message.orEmpty())
            }
            assertTrue("Host literals must be rejected before DNS lookup", dnsQueries.isEmpty())
            assertEquals(0, serverHits.get())

            // 2. Public-looking domain resolving via DNS rebinding (including mixed public + private records!) is blocked.
            val publicIp = InetAddress.getByAddress("rebind.example.com", byteArrayOf(93, 184.toByte(), 216.toByte(), 34))
            val privateRecords = listOf(
                InetAddress.getByAddress("rebind.example.com", byteArrayOf(127, 0, 0, 1)),
                InetAddress.getByAddress("rebind.example.com", byteArrayOf(10, 1, 2, 3)),
                InetAddress.getByAddress("rebind.example.com", byteArrayOf(169.toByte(), 254.toByte(), 169.toByte(), 254.toByte())),
                InetAddress.getByAddress("rebind.example.com", byteArrayOf(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, -1, -1, 192.toByte(), 168.toByte(), 1, 1)),
            )
            for (priv in privateRecords) {
                resolvedRecords = arrayOf(publicIp, priv)
                val err = assertThrowsIo {
                    client.fetchHop(WebHopRequest("http://rebind.example.com:$port/steal", blockPrivateAddresses = true))
                }
                assertTrue("private or local" in err.message.orEmpty())
            }
            assertEquals("Zero socket connections allowed when DNS includes any private IP", 0, serverHits.get())
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `http client omits email returns manual redirects disconnects on binary Content-Type and caps raw and gzipped responses`() = runTest {
        val seenUserAgent = AtomicReference<String?>()
        val seenCookie = AtomicReference<String?>()
        val mode = AtomicReference("html")

        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/page") { exchange ->
            seenUserAgent.set(exchange.requestHeaders.getFirst("User-Agent"))
            seenCookie.set(exchange.requestHeaders.getFirst("Cookie"))
            exchange.responseHeaders.set("Set-Cookie", "tracking=12345; Path=/")
            when (mode.get()) {
                "redirect" -> {
                    exchange.responseHeaders.set("Location", "https://example.org/target")
                    exchange.sendResponseHeaders(302, -1)
                    exchange.close()
                }
                "binary" -> {
                    val pdfBytes = "%PDF-1.7 fake large binary".toByteArray(Charsets.UTF_8)
                    exchange.responseHeaders.set("Content-Type", "application/pdf")
                    exchange.sendResponseHeaders(200, pdfBytes.size.toLong())
                    exchange.responseBody.use { it.write(pdfBytes) }
                }
                "oversized" -> {
                    val huge = ByteArray(2048) { 'x'.code.toByte() }
                    exchange.responseHeaders.set("Content-Type", "text/plain")
                    exchange.sendResponseHeaders(200, huge.size.toLong())
                    exchange.responseBody.use { it.write(huge) }
                }
                "gzip_ok" -> {
                    val gz = gzip("Compressed prose payload".toByteArray(Charsets.UTF_8))
                    exchange.responseHeaders.set("Content-Type", "text/plain; charset=utf-8")
                    exchange.responseHeaders.set("Content-Encoding", "gzip")
                    exchange.sendResponseHeaders(200, gz.size.toLong())
                    exchange.responseBody.use { it.write(gz) }
                }
                "gzip_bomb" -> {
                    // Compresses well below 1024 bytes on the wire while expanding to 8192 bytes!
                    val gz = gzip(ByteArray(8192) { 'A'.code.toByte() })
                    assertTrue(gz.size < 1024)
                    exchange.responseHeaders.set("Content-Type", "text/plain")
                    exchange.responseHeaders.set("Content-Encoding", "gzip")
                    exchange.sendResponseHeaders(200, gz.size.toLong())
                    exchange.responseBody.use { it.write(gz) }
                }
                "429" -> {
                    exchange.sendResponseHeaders(429, -1)
                    exchange.close()
                }
                else -> {
                    val html = "<html><body><p>Hello world</p></body></html>".toByteArray(Charsets.UTF_8)
                    exchange.responseHeaders.set("Content-Type", "text/html; charset=utf-8")
                    exchange.sendResponseHeaders(200, html.size.toLong())
                    exchange.responseBody.use { it.write(html) }
                }
            }
        }
        server.start()
        try {
            val port = server.address.port
            val url = "http://127.0.0.1:$port/page"
            val client = WebFetchHttpClient(maxResponseBytes = 1024)

            // 1. Standard HTML payload with blockPrivateAddresses = false.
            val res1 = client.fetchHop(WebHopRequest(url, blockPrivateAddresses = false)) as WebHopResponse.Payload
            assertEquals(200, res1.statusCode)
            assertTrue(seenUserAgent.get().orEmpty().startsWith("ProsePlow/"))
            assertFalse("User-Agent must never carry a contact email", "@" in seenUserAgent.get().orEmpty())
            assertEquals(null, seenCookie.get())

            // Second request confirms Set-Cookie from first response was NOT stored or echoed!
            client.fetchHop(WebHopRequest(url, blockPrivateAddresses = false))
            assertEquals("Zero cookie persistence across requests", null, seenCookie.get())

            // 2. HTTP 302 returns Redirect without auto-following.
            mode.set("redirect")
            val redir = client.fetchHop(WebHopRequest(url, blockPrivateAddresses = false))
            assertEquals(WebHopResponse.Redirect(302, "https://example.org/target"), redir)

            // 3. Binary Content-Type returns empty body immediately without buffering PDF bytes.
            mode.set("binary")
            val bin = client.fetchHop(WebHopRequest(url, blockPrivateAddresses = false)) as WebHopResponse.Payload
            assertEquals("application/pdf", bin.contentType)
            assertEquals(0, bin.body.size)

            // 4. Oversized body (> 1024 bytes) fails cleanly.
            mode.set("oversized")
            val sizeErr = assertThrowsIo { client.fetchHop(WebHopRequest(url, blockPrivateAddresses = false)) }
            assertTrue("1024" in sizeErr.message.orEmpty())

            // 5. Small gzipped payload decompresses; gzip bomb exceeding decompressed cap is aborted!
            mode.set("gzip_ok")
            val gzOk = client.fetchHop(WebHopRequest(url, blockPrivateAddresses = false)) as WebHopResponse.Payload
            assertArrayEquals("Compressed prose payload".toByteArray(Charsets.UTF_8), gzOk.body)

            mode.set("gzip_bomb")
            val bombErr = assertThrowsIo { client.fetchHop(WebHopRequest(url, blockPrivateAddresses = false)) }
            assertTrue("1024" in bombErr.message.orEmpty())

            // 6. HTTP 429 reports rate limiting.
            mode.set("429")
            val rateErr = assertThrowsIo { client.fetchHop(WebHopRequest(url, blockPrivateAddresses = false)) }
            assertTrue("429" in rateErr.message.orEmpty())
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `https client honours host-port pinned TrustedCertificate and revokes trust immediately on removal`() = runTest {
        val (sslContext, _) = createSelfSignedSslContext()
        val server = HttpsServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.httpsConfigurator = HttpsConfigurator(sslContext)
        server.createContext("/doc") { exchange ->
            val body = "Pinned HTTPS doc".toByteArray(Charsets.UTF_8)
            exchange.responseHeaders.set("Content-Type", "text/plain; charset=utf-8")
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
        try {
            val port = server.address.port
            val url = "https://127.0.0.1:$port/doc"
            val trusted = mutableListOf<TrustedCertificate>()

            val client = WebFetchHttpClient(
                ioDispatcher = Dispatchers.IO,
                trustedCertificates = { trusted.toList() },
                connectTimeoutMillis = 5_000,
                readTimeoutMillis = 5_000,
                maxResponseBytes = 4096,
                dnsResolver = InetAddress::getAllByName,
                systemTrustManagerProvider = { emptySystemTrustManager },
            )

            // 1. Fails TLS verification before pinning.
            val errBefore = assertThrowsIo { client.fetchHop(WebHopRequest(url, blockPrivateAddresses = false)) }
            assertTrue("TLS certificate verification failed" in errBefore.message.orEmpty())

            // 2. Capture and pin certificate for exact (127.0.0.1, port) -> succeeds.
            val der = WikipediaHttpClient().fetchLeafCertificate(
                us.theworkmans.proseplow.core.wikipedia.CertificateTarget("127.0.0.1", port),
            )
            trusted += CertificateInspector.fromDer("127.0.0.1", port, 1_700_000_000_000L, der)

            val ok = client.fetchHop(WebHopRequest(url, blockPrivateAddresses = false)) as WebHopResponse.Payload
            assertEquals("Pinned HTTPS doc", ok.body.toString(Charsets.UTF_8))

            // 3. Removing pin revokes trust immediately on the next hop (fresh SSLContext per request).
            trusted.clear()
            val errAfter = assertThrowsIo { client.fetchHop(WebHopRequest(url, blockPrivateAddresses = false)) }
            assertTrue("TLS certificate verification failed" in errAfter.message.orEmpty())
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `DNS rebinding to loopback after pre-connect check is blocked on both HTTP and HTTPS`() = runTest {
        // 1. Cleartext HTTP: pre-connect DNS resolves to public IP 93.184.216.34, OS socket connects
        // to 127.0.0.1, and post-responseCode DNS re-verification sees 127.0.0.1 -> blocked before reading body!
        val httpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        httpServer.createContext("/secret") { exchange ->
            val body = "INTERNAL_ROUTER_SECRET".toByteArray(Charsets.UTF_8)
            exchange.responseHeaders.set("Content-Type", "text/plain; charset=utf-8")
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        httpServer.start()
        try {
            val httpPort = httpServer.address.port
            var dnsCalls = 0
            val httpClient = WebFetchHttpClient(
                ioDispatcher = Dispatchers.IO,
                trustedCertificates = { emptyList() },
                connectTimeoutMillis = 5_000,
                readTimeoutMillis = 5_000,
                maxResponseBytes = 4096,
                dnsResolver = { host ->
                    dnsCalls++
                    if (dnsCalls == 1) {
                        arrayOf(InetAddress.getByAddress(host, byteArrayOf(93, 184.toByte(), 216.toByte(), 34)))
                    } else {
                        arrayOf(InetAddress.getByAddress(host, byteArrayOf(127, 0, 0, 1)))
                    }
                },
                systemTrustManagerProvider = { emptySystemTrustManager },
                connectionOpener = { URI("http://127.0.0.1:$httpPort/secret").toURL().openConnection() },
            )
            val httpErr = assertThrowsIo {
                httpClient.fetchHop(
                    WebHopRequest("http://rebind.attacker.example:$httpPort/secret", blockPrivateAddresses = true),
                )
            }
            assertEquals(2, dnsCalls)
            assertTrue(
                "Expected SSRF block message, got: ${httpErr.message}",
                "Blocked private or local network address" in httpErr.message.orEmpty(),
            )
        } finally {
            httpServer.stop(0)
        }

        // 2. HTTPS: even when dnsResolver ALWAYS returns a public IP and the server's leaf certificate
        // is pinned, WebPinnedOrSystemTrustManager inspects the live TLS socket's remote InetAddress
        // (127.0.0.1) during the handshake and aborts BEFORE any HTTP request reaches the server!
        val (sslContext, cert) = createSelfSignedSslContext()
        val httpsHandlerHits = AtomicInteger(0)
        val httpsServer = HttpsServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        httpsServer.httpsConfigurator = HttpsConfigurator(sslContext)
        httpsServer.createContext("/doc") { exchange ->
            httpsHandlerHits.incrementAndGet()
            val body = "INTERNAL_TLS_SECRET".toByteArray(Charsets.UTF_8)
            exchange.responseHeaders.set("Content-Type", "text/plain; charset=utf-8")
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        httpsServer.start()
        try {
            val httpsPort = httpsServer.address.port
            val pin = CertificateInspector.fromDer(
                "rebind.attacker.example",
                httpsPort,
                1_700_000_000_000L,
                cert.encoded,
            )
            val httpsClient = WebFetchHttpClient(
                ioDispatcher = Dispatchers.IO,
                trustedCertificates = { listOf(pin) },
                connectTimeoutMillis = 5_000,
                readTimeoutMillis = 5_000,
                maxResponseBytes = 4096,
                dnsResolver = { host ->
                    arrayOf(InetAddress.getByAddress(host, byteArrayOf(93, 184.toByte(), 216.toByte(), 34)))
                },
                systemTrustManagerProvider = { emptySystemTrustManager },
                connectionOpener = { URI("https://127.0.0.1:$httpsPort/doc").toURL().openConnection() },
            )
            val httpsErr = assertThrowsIo {
                httpsClient.fetchHop(
                    WebHopRequest("https://rebind.attacker.example:$httpsPort/doc", blockPrivateAddresses = true),
                )
            }
            assertEquals("TLS handshake must abort before HTTP handler runs", 0, httpsHandlerHits.get())
            assertTrue(
                "Expected SSRF block message, got: ${httpsErr.message}",
                "Blocked private or local network address" in httpsErr.message.orEmpty(),
            )
        } finally {
            httpsServer.stop(0)
        }
    }

    private fun gzip(raw: ByteArray): ByteArray {
        val baos = ByteArrayOutputStream()
        GZIPOutputStream(baos).use { it.write(raw) }
        return baos.toByteArray()
    }

    private suspend fun assertThrowsIo(block: suspend () -> Unit): IOException {
        try {
            block()
        } catch (e: IOException) {
            return e
        }
        throw AssertionError("Expected IOException")
    }

    private fun createSelfSignedSslContext(): Pair<SSLContext, X509Certificate> {
        val ksFile = File(temp.root, "web-tls-${System.nanoTime()}.p12")
        val pass = "changeit".toCharArray()
        val javaHome = System.getProperty("java.home")
        val keytool = File(javaHome, "bin/keytool").takeIf { it.isFile }?.absolutePath ?: "keytool"
        val proc = ProcessBuilder(
            keytool, "-genkeypair", "-alias", "srv", "-keyalg", "RSA", "-keysize", "2048",
            "-sigalg", "SHA256withRSA", "-storetype", "PKCS12",
            "-keystore", ksFile.absolutePath, "-storepass", "changeit", "-keypass", "changeit",
            "-dname", "CN=self-hosted-docs.lan", "-validity", "30",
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
