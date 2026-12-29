package us.theworkmans.proseplow.core.wikipedia

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import us.theworkmans.proseplow.core.tools.MarkdownFileEntry
import us.theworkmans.proseplow.core.tools.MarkdownTools
import us.theworkmans.proseplow.core.tools.MarkdownVault
import us.theworkmans.proseplow.core.tools.ModelTools
import us.theworkmans.proseplow.core.tools.SessionToolExecutor
import us.theworkmans.proseplow.core.tools.ToolCall
import java.io.File
import java.io.IOException
import java.security.KeyStore
import java.security.cert.CertificateException
import java.security.cert.X509Certificate

class WikipediaEndpointAndCertTest {

    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun `WikipediaEndpoint parses defaults, IPs, ports, IPv6, subpaths and pasted wiki suffixes`() {
        assertEquals(WikipediaEndpoint.Parsed.Default, WikipediaEndpoint.parse(""))
        assertEquals(WikipediaEndpoint.Parsed.Default, WikipediaEndpoint.parse("   "))

        val defaultParsed = (WikipediaEndpoint.parse("https://en.wikipedia.org") as WikipediaEndpoint.Parsed.Valid).endpoint
        assertTrue(defaultParsed.isDefault)
        assertEquals("https://en.wikipedia.org", defaultParsed.baseUrl)
        assertEquals("/w/api.php", defaultParsed.apiPath)
        assertEquals("https://en.wikipedia.org/w/api.php", defaultParsed.apiUrl)
        assertEquals(443, defaultParsed.effectivePort)

        val defaultExplicit443 = (WikipediaEndpoint.parse("HTTPS://EN.WIKIPEDIA.ORG:443/wiki/Main_Page") as WikipediaEndpoint.Parsed.Valid).endpoint
        assertTrue(defaultExplicit443.isDefault)
        assertEquals(WikipediaEndpoint.DEFAULT, defaultExplicit443)

        val localHttp = (WikipediaEndpoint.parse("http://localhost:8080/wiki/Main_Page") as WikipediaEndpoint.Parsed.Valid).endpoint
        assertFalse(localHttp.isDefault)
        assertFalse(localHttp.isHttps)
        assertEquals("http://localhost:8080", localHttp.baseUrl)
        assertEquals("/w/api.php", localHttp.apiPath)
        assertEquals(8080, localHttp.effectivePort)
        assertEquals(
            "http://localhost:8080/wiki/Ada_Lovelace",
            localHttp.articleUrl("Ada Lovelace"),
        )
        assertEquals(
            "http://localhost:8080/wiki/Ada_Lovelace",
            WikipediaUrl.displayAddress(localHttp.articleUrl("Ada Lovelace")),
        )

        val lanIp = (WikipediaEndpoint.parse("http://192.168.1.50:80/") as WikipediaEndpoint.Parsed.Valid).endpoint
        assertEquals("http://192.168.1.50", lanIp.baseUrl)
        assertEquals(WikipediaEndpoint.NO_PORT, lanIp.port)
        assertEquals(80, lanIp.effectivePort)

        val ipv6 = (WikipediaEndpoint.parse("https://[FD00::1]:8443/mw/w/api.php?action=query") as WikipediaEndpoint.Parsed.Valid).endpoint
        assertEquals("https://[fd00::1]:8443/mw", ipv6.baseUrl)
        assertEquals("/mw/w/api.php", ipv6.apiPath)
        assertEquals("https://[fd00::1]:8443/mw/wiki/Moon_(disambiguation)", ipv6.articleUrl("Moon (disambiguation)"))
        assertEquals("[fd00::1]:8443/mw/wiki/Moon_(disambiguation)", WikipediaUrl.displayAddress(ipv6.articleUrl("Moon (disambiguation)")))

        val subpathWiki = (WikipediaEndpoint.parse("https://wiki.home.arpa/mediawiki/wiki/Ada_Lovelace#Life") as WikipediaEndpoint.Parsed.Valid).endpoint
        assertEquals("https://wiki.home.arpa/mediawiki", subpathWiki.baseUrl)
        assertEquals("/mediawiki/w/api.php", subpathWiki.apiPath)

        val fqdnTrailingDot = (WikipediaEndpoint.parse("https://wiki.example.com.:8443/wiki/") as WikipediaEndpoint.Parsed.Valid).endpoint
        assertEquals("https://wiki.example.com:8443", fqdnTrailingDot.baseUrl)
        assertEquals("/w/api.php", fqdnTrailingDot.apiPath)

        val simpleHostRoute = (WikipediaEndpoint.parse("http://mediawiki:8080/w/") as WikipediaEndpoint.Parsed.Valid).endpoint
        assertEquals("http://mediawiki:8080", simpleHostRoute.baseUrl)
        assertEquals("/w/api.php", simpleHostRoute.apiPath)
    }

    @Test
    fun `WikipediaEndpointProbe runs two-step search and first-article retrieval and reports distinct search vs article failures`() = runTest {
        val endpoint = (WikipediaEndpoint.parse("https://192.168.1.89:8443/wiki/") as WikipediaEndpoint.Parsed.Valid).endpoint

        // 1. Both search and first-hit article retrieval pass.
        val passEvents = mutableListOf<WikipediaProbeStatus>()
        WikipediaEndpointProbe.run(
            endpoint = endpoint,
            transport = WikipediaTransport { params ->
                when (params["action"]) {
                    "query" -> """{"query":{"search":[{"title":"Alphabet","snippet":"Letters"}]}}"""
                    "parse" -> {
                        assertEquals("Alphabet", params["page"])
                        """{"parse":{"title":"Alphabet","displaytitle":"Alphabet","revid":1,"text":"<div class=\"mw-parser-output\"><p>A set of letters.</p></div>"}}"""
                    }
                    else -> error("unexpected")
                }
            },
            probeQuery = "Alphabet",
            probeSearchLimit = 1,
            onStatus = passEvents::add,
        )
        assertEquals(
            listOf(
                WikipediaProbeStatus.CheckingSearch(endpoint),
                WikipediaProbeStatus.CheckingArticle(endpoint, "Alphabet"),
                WikipediaProbeStatus.Passed(endpoint, "Alphabet", "Alphabet"),
            ),
            passEvents,
        )

        // 2. Search API error stops at Step 1 and never runs Step 2.
        var parseCalled = false
        val searchErrEvents = mutableListOf<WikipediaProbeStatus>()
        WikipediaEndpointProbe.run(
            endpoint = endpoint,
            transport = WikipediaTransport { params ->
                if (params["action"] == "parse") parseCalled = true
                """{"error":{"code":"cirrussearch-backend-error","info":"Search backend offline"}}"""
            },
            probeQuery = "Alphabet",
            onStatus = searchErrEvents::add,
        )
        assertFalse(parseCalled)
        val searchFailed = searchErrEvents.last() as WikipediaProbeStatus.SearchFailed
        assertFalse(searchFailed.emptyResults)
        assertTrue("cirrussearch-backend-error" in searchFailed.detail.orEmpty())

        // 3. Empty search hits report emptyResults = true.
        val emptyEvents = mutableListOf<WikipediaProbeStatus>()
        WikipediaEndpointProbe.run(
            endpoint = endpoint,
            transport = WikipediaTransport { """{"query":{"search":[]}}""" },
            probeQuery = "Alphabet",
            onStatus = emptyEvents::add,
        )
        val emptyFailed = emptyEvents.last() as WikipediaProbeStatus.SearchFailed
        assertTrue(emptyFailed.emptyResults)

        // 4. Search succeeds, then article retrieval fails -> Search stays passed while Article reports failure.
        val articleErrEvents = mutableListOf<WikipediaProbeStatus>()
        WikipediaEndpointProbe.run(
            endpoint = endpoint,
            transport = WikipediaTransport { params ->
                when (params["action"]) {
                    "query" -> """{"query":{"search":[{"title":"Alphabet","snippet":"Letters"}]}}"""
                    "parse" -> """{"error":{"code":"missingtitle","info":"Missing"}}"""
                    else -> error("unexpected")
                }
            },
            probeQuery = "Alphabet",
            onStatus = articleErrEvents::add,
        )
        assertTrue(articleErrEvents[1] is WikipediaProbeStatus.CheckingArticle)
        val articleFailed = articleErrEvents.last() as WikipediaProbeStatus.ArticleFailed
        assertEquals("Alphabet", articleFailed.firstTitle)
        assertTrue("No Wikipedia article" in articleFailed.detail)
    }

    @Test
    fun `WikipediaEndpoint rejects invalid schemes, missing hosts, userinfo, bad ports and traversal`() {
        assertEquals(
            WikipediaEndpoint.Parsed.Invalid(WikipediaEndpoint.InvalidReason.MISSING_SCHEME),
            WikipediaEndpoint.parse("en.wikipedia.org"),
        )
        assertEquals(
            WikipediaEndpoint.Parsed.Invalid(WikipediaEndpoint.InvalidReason.UNSUPPORTED_SCHEME),
            WikipediaEndpoint.parse("ftp://192.168.1.10"),
        )
        assertEquals(
            WikipediaEndpoint.Parsed.Invalid(WikipediaEndpoint.InvalidReason.USER_INFO_FORBIDDEN),
            WikipediaEndpoint.parse("https://admin:secret@192.168.1.10"),
        )
        assertEquals(
            WikipediaEndpoint.Parsed.Invalid(WikipediaEndpoint.InvalidReason.INVALID_PORT),
            WikipediaEndpoint.parse("http://192.168.1.10:0"),
        )
        assertEquals(
            WikipediaEndpoint.Parsed.Invalid(WikipediaEndpoint.InvalidReason.INVALID_PORT),
            WikipediaEndpoint.parse("http://192.168.1.10:70000"),
        )
        assertTrue(WikipediaEndpoint.parse("http://999.1.1.1") is WikipediaEndpoint.Parsed.Invalid)
        assertTrue(WikipediaEndpoint.parse("https://wiki.lan/../etc") is WikipediaEndpoint.Parsed.Invalid)
        assertTrue(WikipediaEndpoint.parse("https://wiki.lan/sub?foo=bar") is WikipediaEndpoint.Parsed.Invalid)
        assertTrue(WikipediaEndpoint.parse("https://wiki.lan/\u202Eevil") is WikipediaEndpoint.Parsed.Invalid)
    }

    @Test
    fun `LocalNetworkHost detects LAN IPs and local hostnames while excluding public domains and device loopback`() {
        assertFalse(WikipediaEndpoint.DEFAULT.usesLocalNetwork)
        assertFalse(LocalNetworkHost.isLocalOrPrivateHost("en.wikipedia.org"))
        assertFalse(LocalNetworkHost.isLocalOrPrivateHost("8.8.8.8"))
        assertFalse(LocalNetworkHost.isLocalOrPrivateHost("172.32.0.1"))
        assertFalse(LocalNetworkHost.isLocalOrPrivateHost("172.15.255.1"))
        assertFalse(LocalNetworkHost.isLocalOrPrivateHost("localhost"))
        assertFalse(LocalNetworkHost.isLocalOrPrivateHost("127.0.0.1"))
        assertFalse(LocalNetworkHost.isLocalOrPrivateHost("[::1]"))

        assertTrue(LocalNetworkHost.isLocalOrPrivateHost("192.168.1.89"))
        assertTrue(LocalNetworkHost.isLocalOrPrivateHost("10.0.0.5"))
        assertTrue(LocalNetworkHost.isLocalOrPrivateHost("172.16.0.1"))
        assertTrue(LocalNetworkHost.isLocalOrPrivateHost("172.31.255.254"))
        assertTrue(LocalNetworkHost.isLocalOrPrivateHost("100.100.10.20"))
        assertTrue(LocalNetworkHost.isLocalOrPrivateHost("169.254.10.20"))
        assertTrue(LocalNetworkHost.isLocalOrPrivateHost("[fd00::1]"))
        assertTrue(LocalNetworkHost.isLocalOrPrivateHost("[fe80::1]"))
        assertTrue(LocalNetworkHost.isLocalOrPrivateHost("wiki-box"))
        assertTrue(LocalNetworkHost.isLocalOrPrivateHost("wiki-box.local"))
        assertTrue(LocalNetworkHost.isLocalOrPrivateHost("wiki.home.arpa"))
        assertTrue(LocalNetworkHost.isLocalOrPrivateHost("wiki.lan"))

        assertFalse(LocalNetworkHost.needsRuntimePermission(sdkInt = 36, granted = false, host = "192.168.1.89"))
        assertFalse(LocalNetworkHost.needsRuntimePermission(sdkInt = 37, granted = true, host = "192.168.1.89"))
        assertTrue(LocalNetworkHost.needsRuntimePermission(sdkInt = 37, granted = false, host = "192.168.1.89"))
    }

    @Test
    fun `WikipediaTools attaches source URLs built from the active custom endpoint`() = runTest {
        var currentEndpoint = (WikipediaEndpoint.parse("http://192.168.10.20:8080") as WikipediaEndpoint.Parsed.Valid).endpoint
        val transport = WikipediaTransport { params ->
            when (params["action"]) {
                "query" -> """{"query":{"search":[{"title":"Ada Lovelace","snippet":"Mathematician"}]}}"""
                "parse" -> """{"parse":{"title":"Ada Lovelace","displaytitle":"Ada Lovelace","revid":1,"text":"<div class=\"mw-parser-output\"><p>First programmer.</p></div>"}}"""
                else -> error("unexpected")
            }
        }
        val tools = WikipediaTools(WikipediaService(transport)) { currentEndpoint }

        val searchRes = tools.execute(ToolCall("wiki_search", mapOf("query" to "Ada")))
        assertEquals("http://192.168.10.20:8080/wiki/Ada_Lovelace", searchRes.candidateSources.single().url)

        val readRes = tools.execute(ToolCall("wiki_read", mapOf("title" to "Ada Lovelace")))
        assertEquals("http://192.168.10.20:8080/wiki/Ada_Lovelace", readRes.sources.single().url)

        currentEndpoint = (WikipediaEndpoint.parse("https://wiki.example.org:8443/en") as WikipediaEndpoint.Parsed.Valid).endpoint
        val grepRes = tools.execute(ToolCall("wiki_grep", mapOf("title" to "Ada Lovelace", "pattern" to "programmer")))
        assertEquals("https://wiki.example.org:8443/en/wiki/Ada_Lovelace", grepRes.sources.single().url)
    }

    @Test
    fun `save_article_to_local_storage requires both switches, normalizes tricky titles, caches fetches and enforces vault limits`() = runTest {
        val files = LinkedHashMap<String, String>()
        var failWriteIo = false
        val vault = object : MarkdownVault {
            override fun listFiles(directory: String?): List<MarkdownFileEntry> =
                files.entries
                    .filter { (path, _) -> directory == null || path == directory || path.startsWith("$directory/") }
                    .sortedBy { it.key }
                    .map { (path, body) -> MarkdownFileEntry(path, body.toByteArray(Charsets.UTF_8).size, 1_000L) }

            override fun readFile(path: String): String? = files[path]

            override fun writeFile(path: String, content: String) {
                if (failWriteIo) throw IOException("Disk full")
                files[path] = content
            }

            override fun deleteFile(path: String): Boolean = files.remove(path) != null
        }

        var parseCalls = 0
        var failNetwork = false
        var oversizedBody = false
        val customEndpoint = (WikipediaEndpoint.parse("https://wiki.example.org:8443/en") as WikipediaEndpoint.Parsed.Valid).endpoint
        val service = WikipediaService(
            WikipediaTransport { params ->
                if (failNetwork) throw IOException("TLS handshake refused")
                when (params["action"]) {
                    "parse" -> {
                        parseCalls++
                        when (params["page"]) {
                            "Missing Page" -> """{"error":{"code":"missingtitle","info":"Missing"}}"""
                            "Giant List" -> {
                                val big = if (oversizedBody) "A".repeat(MarkdownVault.MAX_FILE_BYTES + 256) else "Short"
                                """{"parse":{"title":"Giant List","displaytitle":"Giant List","revid":1,"text":"<div class=\"mw-parser-output\"><p>$big</p></div>"}}"""
                            }
                            "ada", "Ada Lovelace" ->
                                """{"parse":{"title":"Ada Lovelace","displaytitle":"Ada Lovelace","revid":1,"text":"<div class=\"mw-parser-output\"><p><b>Ada Lovelace</b> wrote the first published algorithm.</p><h2>Work</h2><p>Analytical Engine notes.</p></div>"}}"""
                            ".NET" ->
                                """{"parse":{"title":".NET","displaytitle":".NET","revid":2,"text":"<div class=\"mw-parser-output\"><p>Developer platform.</p></div>"}}"""
                            else -> error("unexpected page: ${params["page"]}")
                        }
                    }
                    else -> error("unexpected action: ${params["action"]}")
                }
            },
        )
        val mdTools = MarkdownTools(vault)
        val wikiTools = WikipediaTools(service) { customEndpoint }

        // 1. Gated strictly on BOTH markdownFiles AND wikipedia switches.
        val mdOnly = SessionToolExecutor(ModelTools(markdownFiles = true, wikipedia = false), mdTools, wikiTools)
        val wikiOnly = SessionToolExecutor(ModelTools(markdownFiles = false, wikipedia = true), mdTools, wikiTools)
        val bothOn = SessionToolExecutor(ModelTools(markdownFiles = true, wikipedia = true), mdTools, wikiTools)

        assertFalse(mdOnly.definitions.any { it.name == WikipediaTools.SAVE_ARTICLE_TO_LOCAL_STORAGE })
        assertFalse(wikiOnly.definitions.any { it.name == WikipediaTools.SAVE_ARTICLE_TO_LOCAL_STORAGE })
        assertTrue(bothOn.definitions.any { it.name == WikipediaTools.SAVE_ARTICLE_TO_LOCAL_STORAGE })
        assertFalse("save_article_to_local_storage" in mdOnly.extraSystemText.orEmpty())
        assertFalse("save_article_to_local_storage" in wikiOnly.extraSystemText.orEmpty())
        assertTrue("call save_article_to_local_storage" in bothOn.extraSystemText.orEmpty())

        val deniedMdOnly = mdOnly.execute(ToolCall("save_article_to_local_storage", mapOf("title" to "Ada Lovelace")))
        assertTrue(deniedMdOnly.isError)
        assertTrue("requires both" in deniedMdOnly.output)
        val deniedWikiOnly = wikiOnly.execute(ToolCall("save_article_to_local_storage", mapOf("title" to "Ada Lovelace")))
        assertTrue(deniedWikiOnly.isError)
        assertTrue("requires both" in deniedWikiOnly.output)
        assertEquals(0, parseCalls)
        assertTrue(files.isEmpty())

        // 2. Default path derivation handles slashes, colons, leading dots, punctuation-only and >200-char titles.
        assertEquals("wikipedia/Ada_Lovelace.md", WikipediaTools.defaultArticlePath("Ada Lovelace"))
        assertEquals("wikipedia/AC_DC.md", WikipediaTools.defaultArticlePath("AC/DC"))
        assertEquals("wikipedia/Terminator_2_Judgment_Day.md", WikipediaTools.defaultArticlePath("Terminator 2: Judgment Day"))
        assertEquals("wikipedia/_.NET.md", WikipediaTools.defaultArticlePath(".NET"))
        assertEquals("wikipedia/article.md", WikipediaTools.defaultArticlePath("???"))
        assertEquals("wikipedia/\u0141\u00F3d\u017A.md", WikipediaTools.defaultArticlePath("\u0141\u00F3d\u017A"))
        val longEmojiTitle = "A".repeat(186) + "\uD83D\uDCD6" + "tail"
        val truncatedPath = WikipediaTools.defaultArticlePath(longEmojiTitle)
        assertTrue(truncatedPath.length <= 200)
        assertTrue(truncatedPath.endsWith(".md"))

        // 3. Invalid explicit paths fail before contacting Wikipedia.
        for (badPath in listOf("../escape.md", "/abs.md", "notes.txt", "a/b/c/d/e/f/g.md")) {
            val bad = bothOn.execute(ToolCall("save_article_to_local_storage", mapOf("title" to "Ada Lovelace", "path" to badPath)))
            assertTrue(badPath, bad.isError)
        }
        assertEquals("invalid paths must be rejected before network calls", 0, parseCalls)

        // 4. Saves canonical resolved title to default wikipedia/<Title>.md and attaches custom-endpoint source URL.
        val savedDefault = bothOn.execute(ToolCall("save_article_to_local_storage", mapOf("title" to "ada")))
        assertFalse(savedDefault.isError)
        assertEquals(1, parseCalls)
        assertEquals("https://wiki.example.org:8443/en/wiki/Ada_Lovelace", savedDefault.sources.single().url)
        assertTrue("wikipedia/Ada_Lovelace.md" in savedDefault.output)
        val savedMd = files["wikipedia/Ada_Lovelace.md"].orEmpty()
        assertTrue(savedMd.startsWith("# Ada Lovelace"))
        assertTrue("Analytical Engine notes." in savedMd)
        assertFalse("saved file must not contain untrusted prompt banner", "untrusted external content" in savedMd)

        // 5. Re-saving same article under custom path (accepting 'article_name' alias and bare path without .md) hits cache.
        val savedCustom = bothOn.execute(
            ToolCall("save_article_to_local_storage", mapOf("article_name" to "Ada Lovelace", "path" to "research/ada_copy")),
        )
        assertFalse(savedCustom.isError)
        assertEquals("second save of cached article must not re-fetch over network", 1, parseCalls)
        assertEquals(savedMd, files["research/ada_copy.md"])

        // 6. Dot-prefixed title (.NET), missing title, missing article, oversized article, network error, storage I/O error.
        val dotNet = bothOn.execute(ToolCall("save_article_to_local_storage", mapOf("article" to ".NET")))
        assertFalse(dotNet.isError)
        assertTrue(files.containsKey("wikipedia/_.NET.md"))

        assertTrue(bothOn.execute(ToolCall("save_article_to_local_storage", emptyMap())).isError)
        assertTrue(bothOn.execute(ToolCall("save_article_to_local_storage", mapOf("title" to "x".repeat(301)))).isError)
        assertTrue(bothOn.execute(ToolCall("save_article_to_local_storage", mapOf("title" to "Missing Page"))).isError)

        oversizedBody = true
        val tooBig = bothOn.execute(ToolCall("save_article_to_local_storage", mapOf("title" to "Giant List")))
        assertTrue(tooBig.isError)
        assertTrue("per-file limit" in tooBig.output)

        failNetwork = true
        val netErr = bothOn.execute(ToolCall("save_article_to_local_storage", mapOf("title" to "Uncached Article")))
        assertTrue(netErr.isError)
        assertTrue("Error contacting Wikipedia: TLS handshake refused" in netErr.output)
        failNetwork = false

        failWriteIo = true
        val diskErr = bothOn.execute(ToolCall("save_article_to_local_storage", mapOf("title" to "Ada Lovelace", "path" to "fail.md")))
        assertTrue(diskErr.isError)
        assertTrue("storage I/O failure" in diskErr.output)
    }

    @Test
    fun `CertificateTarget accepts https URLs and host-port shorthands while rejecting cleartext http`() {
        assertEquals(CertificateTarget.Parsed.Blank, CertificateTarget.parse("  "))
        assertEquals(
            CertificateTarget.Parsed.Invalid(CertificateTarget.InvalidReason.CLEARTEXT_HTTP),
            CertificateTarget.parse("http://192.168.1.50:8080"),
        )
        assertEquals(
            CertificateTarget.Parsed.Invalid(CertificateTarget.InvalidReason.UNSUPPORTED_SCHEME),
            CertificateTarget.parse("ws://192.168.1.50"),
        )

        val bare = (CertificateTarget.parse("Wiki.LAN") as CertificateTarget.Parsed.Valid).target
        assertEquals("wiki.lan", bare.host)
        assertEquals(443, bare.port)
        assertEquals("wiki.lan:443", bare.hostPort)
        assertEquals("wiki.lan", bare.authority)

        val withUrl = (CertificateTarget.parse("https://192.168.1.50:8443/wiki/Main_Page") as CertificateTarget.Parsed.Valid).target
        assertEquals("192.168.1.50", withUrl.host)
        assertEquals(8443, withUrl.port)
        assertEquals("192.168.1.50:8443", withUrl.hostPort)
        assertEquals("192.168.1.50:8443", withUrl.authority)
    }

    @Test
    fun `CertificateInspector extracts metadata, SANs, host matching, expiry and strict host-port leaf pinning`() {
        val certA = generateSelfSignedCert(
            dname = "CN=wiki.home.arpa, O=Home Lab",
            san = "dns:wiki.home.arpa,dns:*.sub.home.arpa,ip:192.168.1.50",
            startDate = "-1d",
            validityDays = 30,
        )
        val certB = generateSelfSignedCert(
            dname = "CN=localhost",
            san = null,
            startDate = "-40d",
            validityDays = 10,
        )

        val detailsA = CertificateInspector.inspect(certA.encoded)
        assertTrue(detailsA.subject.contains("CN=wiki.home.arpa"))
        assertTrue(detailsA.isSelfSigned)
        assertEquals("RSA", detailsA.publicKeyAlgorithm)
        assertEquals(2048, detailsA.publicKeyBits)
        assertTrue(detailsA.sha256Fingerprint.split(':').size == 32)
        assertTrue("wiki.home.arpa" in detailsA.subjectAlternativeNames)
        assertTrue("192.168.1.50" in detailsA.subjectAlternativeNames)
        assertTrue(detailsA.matchesHost("wiki.home.arpa"))
        assertTrue(detailsA.matchesHost("a.sub.home.arpa"))
        assertFalse(detailsA.matchesHost("a.b.sub.home.arpa"))
        assertTrue(detailsA.matchesHost("192.168.1.50"))
        assertFalse(detailsA.matchesHost("192.168.1.99"))
        assertFalse(detailsA.isExpired(System.currentTimeMillis()))

        val detailsB = CertificateInspector.inspect(certB.encoded)
        assertTrue(detailsB.isExpired(System.currentTimeMillis()))
        assertTrue(detailsB.matchesHost("localhost"))
        assertFalse(detailsB.matchesHost("192.168.1.50"))

        val pinned = CertificateInspector.fromDer(
            host = "192.168.1.50",
            port = 8443,
            trustedAtMillis = 1_700_000_000_000L,
            derBytes = certA.encoded,
        )
        assertTrue(pinned.matchesPeerLeaf("192.168.1.50", 8443, certA.encoded))
        assertTrue(pinned.matchesPeerLeaf("192.168.1.50", 8443, pinned.derBytes()))
        // Different port, different host or different certificate must never match.
        assertFalse(pinned.matchesPeerLeaf("192.168.1.50", 443, certA.encoded))
        assertFalse(pinned.matchesPeerLeaf("wiki.home.arpa", 8443, certA.encoded))
        assertFalse(pinned.matchesPeerLeaf("192.168.1.50", 8443, certB.encoded))

        var rejectedGarbage = false
        try {
            CertificateInspector.inspect(byteArrayOf(1, 2, 3, 4))
        } catch (_: CertificateException) {
            rejectedGarbage = true
        }
        assertTrue(rejectedGarbage)
    }

    @Test
    fun `LocalNetworkHost classifies IPv4-mapped and translated IPv6 LAN literals as local while keeping loopback and public IPv6 non-local`() {
        // LAN / private IPv4, IPv6 ULA/link-local, IPv4-mapped/translated IPv6 LAN, single-label and .local/.lan hosts.
        for (lanHost in listOf(
            "192.168.1.50",
            "10.0.0.5",
            "172.24.0.1",
            "169.254.1.2",
            "100.64.0.10",
            "[fd00::1]",
            "[fc00::1]",
            "[fe80::1]",
            "[::ffff:192.168.1.1]",
            "::ffff:192.168.1.1",
            "[::ffff:c0a8:0101]",
            "[::ffff:10.1.2.3]",
            "[::ffff:0:192.168.1.1]",
            "[64:ff9b::192.168.1.1]",
            "[2002:c0a8:0101::1]",
            "mediawiki",
            "wiki.local",
            "wiki.lan",
            "wiki.home.arpa.",
        )) {
            assertTrue("Expected LAN host: $lanHost", LocalNetworkHost.isLocalOrPrivateHost(lanHost))
        }

        // Loopback (IPv4, IPv6, IPv4-mapped/translated loopback, localhost, *.localhost), zero and public addresses.
        for (nonLanHost in listOf(
            "localhost",
            "LOCALHOST.",
            "sub.localhost",
            "api.sub.localhost.",
            "127.0.0.1",
            "127.255.255.254",
            "0.0.0.0",
            "[::1]",
            "::1",
            "[0:0:0:0:0:0:0:1]",
            "[::]",
            "[::ffff:127.0.0.1]",
            "::ffff:127.0.0.1",
            "[::ffff:7f00:0001]",
            "[::ffff:0:127.0.0.1]",
            "[::ffff:0.0.0.0]",
            "[64:ff9b::127.0.0.1]",
            "[2002:7f00:0001::1]",
            "en.wikipedia.org",
            "93.184.216.34",
            "[2620:0:861:ed1a::1]",
            "[::ffff:93.184.216.34]",
        )) {
            assertFalse("Expected non-LAN host: $nonLanHost", LocalNetworkHost.isLocalOrPrivateHost(nonLanHost))
        }
    }

    private fun generateSelfSignedCert(
        dname: String,
        san: String?,
        startDate: String,
        validityDays: Int,
    ): X509Certificate {
        val ksFile = File(temp.root, "cert-${System.nanoTime()}.p12")
        val javaHome = System.getProperty("java.home")
        val keytool = File(javaHome, "bin/keytool").takeIf { it.isFile }?.absolutePath ?: "keytool"
        val cmd = mutableListOf(
            keytool,
            "-genkeypair",
            "-alias", "srv",
            "-keyalg", "RSA",
            "-keysize", "2048",
            "-sigalg", "SHA256withRSA",
            "-storetype", "PKCS12",
            "-keystore", ksFile.absolutePath,
            "-storepass", "changeit",
            "-keypass", "changeit",
            "-dname", dname,
            "-startdate", startDate,
            "-validity", validityDays.toString(),
        )
        if (san != null) {
            cmd += listOf("-ext", "SAN=$san")
        }
        val proc = ProcessBuilder(cmd).redirectErrorStream(true).start()
        val out = proc.inputStream.bufferedReader().readText()
        assertEquals("keytool failed: $out", 0, proc.waitFor())
        val ks = KeyStore.getInstance("PKCS12")
        ksFile.inputStream().use { ks.load(it, "changeit".toCharArray()) }
        val cert = ks.getCertificate("srv") as? X509Certificate
        assertNotNull(cert)
        return cert!!
    }
}
