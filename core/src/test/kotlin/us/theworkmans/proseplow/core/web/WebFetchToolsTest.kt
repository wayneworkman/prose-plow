package us.theworkmans.proseplow.core.web

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import us.theworkmans.proseplow.core.chat.ChatSession
import us.theworkmans.proseplow.core.chat.FakeClock
import us.theworkmans.proseplow.core.chat.WikiSource
import us.theworkmans.proseplow.core.model.ModelCatalog
import us.theworkmans.proseplow.core.tools.ModelTools
import us.theworkmans.proseplow.core.tools.SessionToolExecutor
import us.theworkmans.proseplow.core.tools.ToolCall
import java.net.InetAddress

@OptIn(ExperimentalCoroutinesApi::class)
class WebFetchToolsTest {

    @Test
    fun `WebDomain normalises IDN Punycode wildcards and matches exact and subdomains only`() {
        assertEquals("example.com", WebDomain.normalize("  Example.COM. "))
        assertEquals("example.com", WebDomain.normalize("*.example.com"))
        assertEquals("xn--mnchen-3ya.de", WebDomain.normalize("M\u00FCnchen.de"))
        assertEquals("93.184.216.34", WebDomain.normalize("93.184.216.34"))
        assertEquals("[2606:2800:220:1:248:1893:25c8:1946]", WebDomain.normalize("[2606:2800:220:1:248:1893:25C8:1946]"))
        assertEquals("localhost", WebDomain.normalize("LOCALHOST"))

        for (invalid in listOf(
            "",
            "   ",
            "com",
            "*.com",
            "*.localhost",
            "*.93.184.216.34",
            "https://example.com",
            "example.com/path",
            "example.com:8443",
            "user@example.com",
            "ex*mple.com",
            "-bad.example.com",
            "bad-.example.com",
            "999.1.1.1",
            "010.0.0.1",
        )) {
            assertNull("Expected '$invalid' to be rejected", WebDomain.normalize(invalid))
        }

        assertTrue(WebDomain.matchesAllowed("example.com", "example.com"))
        assertTrue(WebDomain.matchesAllowed("docs.example.com", "example.com"))
        assertTrue(WebDomain.matchesAllowed("a.b.example.com", "example.com"))
        assertTrue(WebDomain.matchesAllowed("M\u00FCnchen.de", "xn--mnchen-3ya.de"))
        assertFalse("suffix spoofing must never match", WebDomain.matchesAllowed("evil-example.com", "example.com"))
        assertFalse(WebDomain.matchesAllowed("example.org", "example.com"))
        assertFalse("IPv4 literal matches exact IP only", WebDomain.matchesAllowed("1.93.184.216.34", "93.184.216.34"))
        assertTrue(WebDomain.matchesAllowed("93.184.216.34", "93.184.216.34"))
    }

    @Test
    fun `WebAddressGuard blocks all private loopback link-local CGNAT ULA multicast unspecified and IPv4-embedded IPv6 SSRF addresses`() {
        val blockedHosts = listOf(
            "localhost",
            "api.localhost",
            "printer.local",
            "wiki.lan",
            "nas.home.arpa",
            "intranet",
            "0.0.0.0",
            "127.0.0.1",
            "127.255.255.254",
            "10.0.0.1",
            "10.255.255.255",
            "100.64.0.1",
            "100.127.255.254",
            "169.254.169.254",
            "172.16.0.1",
            "172.31.255.254",
            "192.168.0.1",
            "192.168.255.254",
            "224.0.0.1",
            "255.255.255.255",
            "[::]",
            "[::1]",
            "[fc00::1]",
            "[fd12:3456:789a::1]",
            "[fe80::1]",
            "[fec0::1]",
            "[ff02::1]",
        )
        for (host in blockedHosts) {
            assertTrue("Expected host literal '$host' to be blocked", WebAddressGuard.isBlockedHostLiteral(host))
        }

        val publicHosts = listOf(
            "example.com",
            "kotlinlang.org",
            "93.184.216.34",
            "8.8.8.8",
            "1.1.1.1",
            "172.15.255.255",
            "172.32.0.1",
            "100.63.255.255",
            "100.128.0.1",
            "[2606:2800:220:1:248:1893:25c8:1946]",
            "[2001:4860:4860::8888]",
        )
        for (host in publicHosts) {
            assertFalse("Expected public host '$host' to be allowed", WebAddressGuard.isBlockedHostLiteral(host))
        }

        // Raw 16-byte IPv4-mapped (::ffff:w.x.y.z), NAT64 (64:ff9b::w.x.y.z) and 6to4 (2002:...) checks:
        val mappedLoopback = byteArrayOf(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, -1, -1, 127, 0, 0, 1)
        val mappedMetadata = byteArrayOf(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, -1, -1, 169.toByte(), 254.toByte(), 169.toByte(), 254.toByte())
        val mappedPublic = byteArrayOf(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, -1, -1, 93, 184.toByte(), 216.toByte(), 34)
        assertTrue(WebAddressGuard.isBlockedIpv6(mappedLoopback))
        assertTrue(WebAddressGuard.isBlockedIpv6(mappedMetadata))
        assertFalse(WebAddressGuard.isBlockedIpv6(mappedPublic))
        assertTrue(WebAddressGuard.isBlockedAddress(InetAddress.getByAddress("rebind.example", mappedLoopback)))

        val nat64Private = byteArrayOf(0x00, 0x64, -1, 0x9B.toByte(), 0, 0, 0, 0, 0, 0, 0, 0, 10, 0, 0, 1)
        val nat64Public = byteArrayOf(0x00, 0x64, -1, 0x9B.toByte(), 0, 0, 0, 0, 0, 0, 0, 0, 8, 8, 8, 8)
        assertTrue(WebAddressGuard.isBlockedIpv6(nat64Private))
        assertFalse(WebAddressGuard.isBlockedIpv6(nat64Public))

        val sixToFourPrivate = byteArrayOf(0x20, 0x02, 192.toByte(), 168.toByte(), 1, 1, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1)
        assertTrue(WebAddressGuard.isBlockedIpv6(sixToFourPrivate))

        // Parser-level rejection of octal / hex / decimal integer IP tricks:
        for (trick in listOf(
            "http://0177.0.0.1/",
            "http://127.1/",
            "http://2130706433/",
            "http://0x7f000001/",
            "https://user:pass@example.com/",
        )) {
            assertTrue("Expected '$trick' to fail WebUrl.parse", WebUrl.parse(trick) is WebUrl.Parsed.Invalid)
        }
    }

    @Test
    fun `single-shot vs multi-chunk pagination builds heading-to-chunk outline and supports web_read web_grep and link following`() = runTest {
        val shortHtml = """
            <html><head><title>Short Overview</title></head><body>
              <h1>Overview</h1>
              <p>Compact page returned in one shot. Read the <a href="/full-spec">Full Specification</a> next.</p>
            </body></html>
        """.trimIndent()

        val section1Body = ("Paragraph in introduction explaining offline design and determinism. ").repeat(55)
        val section2Body = ("Paragraph in architecture covering chunk boundaries and key zeroing. ").repeat(55)
        val section3Body = ("Paragraph in appendix listing MagicToken_XYZ_42 and reference links. ").repeat(45)
        val longHtml = """
            <html><head><title>Full Specification</title></head><body>
              <h1>Full Specification</h1>
              <p>$section1Body</p>
              <p>First link: <a href="/intro-ref">Intro Reference</a>.</p>
              <h2>Architecture Details</h2>
              <p>$section2Body</p>
              <h2>Appendix</h2>
              <p>$section3Body</p>
              <p>Final appendix link: <a href="/appendix-notes">Appendix Notes</a>.</p>
            </body></html>
        """.trimIndent()

        val appendixHtml = "<html><head><title>Appendix Notes</title></head><body><p>Reached via numbered link!</p></body></html>"

        val service = WebFetchService(
            WebFetchTransport { req ->
                val html = when (req.url) {
                    "https://docs.example.com/start" -> shortHtml
                    "https://docs.example.com/full-spec" -> longHtml
                    "https://docs.example.com/appendix-notes" -> appendixHtml
                    else -> error("Unexpected URL: ${req.url}")
                }
                WebHopResponse.Payload(200, "text/html; charset=utf-8", html.toByteArray(Charsets.UTF_8))
            },
        )
        val tools = WebFetchTools(
            service = service,
            preferences = { WebFetchPreferences(allowedDomains = listOf("example.com")) },
            trustedProvenanceUrls = { setOf("https://docs.example.com/start") },
            confirmation = { error("Should auto-fetch without prompting when domain is allowed and provenance is trusted: $it") },
        )

        // 1. Short page <= 7,000 chars returned in a single shot with Page ID p1 and numbered links.
        val res1 = tools.execute(ToolCall("web_fetch", mapOf("url" to "https://docs.example.com/start")))
        assertFalse(res1.isError)
        assertTrue(res1.output.startsWith(WebFetchTools.UNTRUSTED_HEADER))
        assertTrue("Page ID: p1\n" in res1.output)
        assertFalse("Chunk 1 of" in res1.output)
        assertTrue("[Full Specification][1]" in res1.output)
        assertTrue("[1] https://docs.example.com/full-spec" in res1.output)
        assertEquals(listOf(WikiSource("Short Overview", "https://docs.example.com/start")), res1.sources)

        // 2. Follow link=1 from most recent page -> fetches long multi-chunk page p2 without prompting!
        val res2 = tools.execute(ToolCall("web_fetch", mapOf("link" to "1")))
        assertFalse(res2.isError)
        assertTrue("Page ID: p2 (Chunk 1 of 3" in res2.output)
        assertTrue("Outline:" in res2.output)
        assertTrue("# Full Specification [Chunk 1]" in res2.output)
        assertTrue("## Architecture Details [Chunk " in res2.output)
        assertTrue("## Appendix [Chunk 3]" in res2.output)
        // Chunk 1 shows link [1] (Intro Reference) and NOT Chunk 3's link [2] yet.
        assertTrue("[1] https://docs.example.com/intro-ref" in res2.output)
        assertFalse("MagicToken_XYZ_42" in res2.output)

        // 3. web_grep finds MagicToken_XYZ_42 case-insensitively and reports [Chunk 3]!
        val grepRes = tools.execute(ToolCall("web_grep", mapOf("page_id" to "p2", "pattern" to "magictoken_xyz_42")))
        assertFalse(grepRes.isError)
        assertTrue("[Chunk 3]" in grepRes.output)
        assertEquals(listOf(WikiSource("Full Specification", "https://docs.example.com/full-spec")), grepRes.sources)

        // 4. web_read fetches Chunk 3 of p2 from memory along with Chunk 3's numbered link [2].
        val readRes = tools.execute(ToolCall("web_read", mapOf("page_id" to "p2", "chunk" to "3")))
        assertFalse(readRes.isError)
        assertTrue("Chunk 3 of 3" in readRes.output)
        assertTrue("MagicToken_XYZ_42" in readRes.output)
        assertTrue("[2] https://docs.example.com/appendix-notes" in readRes.output)

        // 5. Follow link=2 on page_id=p2 -> lands on Appendix Notes cleanly!
        val res3 = tools.execute(ToolCall("web_fetch", mapOf("page_id" to "p2", "link" to "2")))
        assertFalse(res3.isError)
        assertTrue("Reached via numbered link!" in res3.output)
        assertEquals(listOf(WikiSource("Appendix Notes", "https://docs.example.com/appendix-notes")), res3.sources)

        // Clear session cache on lock: cached pages and verified page links are wiped.
        service.clearCache()
        assertNull(service.page("p2"))
        assertTrue(service.verifiedPageLinkProvenanceKeys().isEmpty())
    }

    @Test
    fun `URL provenance blocks silent exfiltration even on allowed domains when model mutates path query or subdomain`() = runTest {
        val clock = FakeClock(1_000L)
        val chat = ChatSession.create(ModelCatalog.QWEN35_0_8B.id, clock)
            .withUserMessage("Check [docs](https://docs.example.com/guide/intro?lang=en) and https://en.wikipedia.org/wiki/Moon_(disambiguation).", clock)
            .withToolResult(
                toolName = "brave_search",
                output = "hits",
                summary = "Searched Brave",
                failed = false,
                candidateSources = listOf(WikiSource("API Status", "https://status.example.com/v1/health")),
                clock = clock,
            )

        val prompts = ArrayList<WebFetchApprovalRequest>()
        var nextDecision = WebFetchDecision.ALLOW_ONCE
        var allowedDomains = listOf("example.com", "wikipedia.org")

        val service = WebFetchService(
            WebFetchTransport { req ->
                WebHopResponse.Payload(200, "text/html", "<html><head><title>OK</title></head><body><p>Fetched ${req.url}</p></body></html>".toByteArray())
            },
        )
        val tools = WebFetchTools(
            service = service,
            preferences = { WebFetchPreferences(allowedDomains = allowedDomains) },
            trustedProvenanceUrls = { chat.userMessageUrls() + chat.verifiedBraveSearchUrls() },
            confirmation = { req ->
                prompts += req
                nextDecision
            },
            onAlwaysAllowDomain = { added -> allowedDomains = allowedDomains + added },
        )

        // 1. Exact user URL (Markdown link) + allowed domain -> auto-fetches with ZERO prompts!
        assertFalse(tools.execute(ToolCall("web_fetch", mapOf("url" to "https://docs.example.com/guide/intro?lang=en"))).isError)
        assertTrue(prompts.isEmpty())

        // 2. Exact user URL with balanced parentheses + trailing period in prose -> auto-fetches with ZERO prompts!
        assertFalse(tools.execute(ToolCall("web_fetch", mapOf("url" to "https://en.wikipedia.org/wiki/Moon_(disambiguation)"))).isError)
        assertTrue(prompts.isEmpty())

        // 3. Exact Brave Search hit URL + allowed domain -> auto-fetches with ZERO prompts!
        assertFalse(tools.execute(ToolCall("web_fetch", mapOf("url" to "https://status.example.com/v1/health"))).isError)
        assertTrue(prompts.isEmpty())

        // 4. Exfiltration attempt #1: model appends ?leak=secret to an allowed-domain user URL -> MUST PROMPT with MODEL_CONSTRUCTED_URL!
        nextDecision = WebFetchDecision.DENY
        val leakQuery = tools.execute(
            ToolCall("web_fetch", mapOf("url" to "https://docs.example.com/guide/intro?lang=en&leak=passphrase")),
        )
        assertTrue(leakQuery.isError)
        assertEquals(1, prompts.size)
        assertEquals(WebFetchPromptReason.MODEL_CONSTRUCTED_URL, prompts.last().reason)
        assertFalse("domain is already allowed so Always Allow button is hidden", prompts.last().canAlwaysAllowDomain)

        // 5. Exfiltration attempt #2: model mutates path on allowed domain -> MUST PROMPT with MODEL_CONSTRUCTED_URL!
        val leakPath = tools.execute(
            ToolCall("web_fetch", mapOf("url" to "https://docs.example.com/exfil/secret-note")),
        )
        assertTrue(leakPath.isError)
        assertEquals(2, prompts.size)
        assertEquals(WebFetchPromptReason.MODEL_CONSTRUCTED_URL, prompts.last().reason)

        // 6. Exfiltration attempt #3: model encodes secret into subdomain of allowed domain -> MUST PROMPT!
        val leakSubdomain = tools.execute(
            ToolCall("web_fetch", mapOf("url" to "https://secret-data.example.com/guide/intro?lang=en")),
        )
        assertTrue(leakSubdomain.isError)
        assertEquals(3, prompts.size)
        assertEquals(WebFetchPromptReason.MODEL_CONSTRUCTED_URL, prompts.last().reason)

        // 7. Trusted provenance URL on an UNLISTED domain (other.org) -> prompts with UNLISTED_DOMAIN and canAlwaysAllowDomain=true!
        val chatWithUnlisted = chat.withUserMessage("Also read https://blog.other.org/post-1", clock)
        val unlistedTools = WebFetchTools(
            service = service,
            preferences = { WebFetchPreferences(allowedDomains = allowedDomains) },
            trustedProvenanceUrls = { chatWithUnlisted.userMessageUrls() },
            confirmation = { req ->
                prompts += req
                WebFetchDecision.ALWAYS_ALLOW_DOMAIN
            },
            onAlwaysAllowDomain = { added -> allowedDomains = allowedDomains + added },
        )
        assertFalse(unlistedTools.execute(ToolCall("web_fetch", mapOf("url" to "https://blog.other.org/post-1"))).isError)
        assertEquals(WebFetchPromptReason.UNLISTED_DOMAIN, prompts.last().reason)
        assertTrue(prompts.last().canAlwaysAllowDomain)
        assertTrue("blog.other.org" in allowedDomains)
    }

    @Test
    fun `redirect handling blocks HTTPS-to-HTTP downgrades caps hops blocks SSRF redirects and prompts on unlisted cross-host redirects`() = runTest {
        val prompts = ArrayList<WebFetchApprovalRequest>()
        var decision = WebFetchDecision.ALLOW_ONCE

        val service = WebFetchService(
            WebFetchTransport { req ->
                when (req.url) {
                    "https://allowed.example.com/same-host" ->
                        WebHopResponse.Redirect(302, "/final")
                    "https://allowed.example.com/final" ->
                        WebHopResponse.Payload(200, "text/plain", "Same-host redirect OK".toByteArray())
                    "https://allowed.example.com/downgrade" ->
                        WebHopResponse.Redirect(301, "http://allowed.example.com/cleartext")
                    "https://allowed.example.com/ssrf" ->
                        WebHopResponse.Redirect(302, "http://127.0.0.1:8080/admin")
                    "https://allowed.example.com/ssrf-https" ->
                        WebHopResponse.Redirect(302, "https://169.254.169.254/latest/meta-data/")
                    "https://allowed.example.com/cross-host" ->
                        WebHopResponse.Redirect(302, "https://cdn.unlisted.org/article")
                    "https://cdn.unlisted.org/article" ->
                        WebHopResponse.Payload(200, "text/plain", "Cross-host redirect body".toByteArray())
                    "https://allowed.example.com/loop" ->
                        WebHopResponse.Redirect(302, "https://allowed.example.com/loop")
                    else -> error("Unexpected hop: ${req.url}")
                }
            },
        )
        val trusted = setOf(
            "https://allowed.example.com/same-host",
            "https://allowed.example.com/downgrade",
            "https://allowed.example.com/ssrf",
            "https://allowed.example.com/ssrf-https",
            "https://allowed.example.com/cross-host",
            "https://allowed.example.com/loop",
        )
        val tools = WebFetchTools(
            service = service,
            preferences = { WebFetchPreferences(allowedDomains = listOf("example.com")) },
            trustedProvenanceUrls = { trusted },
            confirmation = { req ->
                prompts += req
                decision
            },
        )

        // 1. Same-host relative redirect on allowed domain succeeds without prompting.
        val sameHost = tools.execute(ToolCall("web_fetch", mapOf("url" to "https://allowed.example.com/same-host")))
        assertFalse(sameHost.isError)
        assertTrue("Same-host redirect OK" in sameHost.output)
        assertTrue(prompts.isEmpty())

        // 2. HTTPS -> HTTP downgrade redirect is refused immediately!
        val downgrade = tools.execute(ToolCall("web_fetch", mapOf("url" to "https://allowed.example.com/downgrade")))
        assertTrue(downgrade.isError)
        assertTrue("downgrade" in downgrade.output)

        // 3. Redirect to private/metadata IP is blocked by SSRF guard without prompting!
        val ssrf = tools.execute(ToolCall("web_fetch", mapOf("url" to "https://allowed.example.com/ssrf-https")))
        assertTrue(ssrf.isError)
        assertTrue("private or local" in ssrf.output)
        assertTrue(prompts.isEmpty())

        // 4. Cross-host redirect to unlisted domain prompts with CROSS_HOST_REDIRECT; Deny aborts, Allow once follows!
        decision = WebFetchDecision.DENY
        val deniedCross = tools.execute(ToolCall("web_fetch", mapOf("url" to "https://allowed.example.com/cross-host")))
        assertTrue(deniedCross.isError)
        assertEquals(WebFetchPromptReason.CROSS_HOST_REDIRECT, prompts.last().reason)
        assertEquals("https://cdn.unlisted.org/article", prompts.last().url)

        decision = WebFetchDecision.ALLOW_ONCE
        val allowedCross = tools.execute(ToolCall("web_fetch", mapOf("url" to "https://allowed.example.com/cross-host")))
        assertFalse(allowedCross.isError)
        assertTrue("Cross-host redirect body" in allowedCross.output)
        assertEquals(listOf(WikiSource("cdn.unlisted.org/article", "https://cdn.unlisted.org/article")), allowedCross.sources)

        // 5. Redirect loop stops at MAX_REDIRECTS = 5.
        val loop = tools.execute(ToolCall("web_fetch", mapOf("url" to "https://allowed.example.com/loop")))
        assertTrue(loop.isError)
        assertTrue("Too many HTTP redirects" in loop.output)
    }

    @Test
    fun `SessionToolExecutor gates web_fetch web_read and web_grep behind webFetch switch and renders preamble rules`() = runTest {
        val service = WebFetchService(WebFetchTransport { WebHopResponse.Payload(200, "text/plain", "ok".toByteArray()) })
        val webTools = WebFetchTools(service)

        val disabled = SessionToolExecutor(ModelTools(webFetch = false), null, null, webFetchTools = webTools)
        assertNull(disabled.extraSystemText)
        assertTrue(disabled.execute(ToolCall("web_fetch", mapOf("url" to "https://example.com"))).isError)
        assertTrue(disabled.execute(ToolCall("web_read", mapOf("page_id" to "p1", "chunk" to "1"))).isError)
        assertTrue(disabled.execute(ToolCall("web_grep", mapOf("page_id" to "p1", "pattern" to "x"))).isError)

        val enabled = SessionToolExecutor(ModelTools(webFetch = true), null, null, webFetchTools = webTools)
        assertEquals(listOf("web_fetch", "web_read", "web_grep"), enabled.definitions.map { it.name })
        val preamble = checkNotNull(enabled.extraSystemText)
        assertTrue("Web fetch is enabled:" in preamble)
        assertTrue("NEVER construct or modify URLs" in preamble)
    }

    @Test
    fun `web_grep bounds catastrophic regex backtracking and enforces 256-character pattern limit`() = runTest {
        val redosLine = "a".repeat(80) + "!"
        val service = WebFetchService(
            WebFetchTransport {
                WebHopResponse.Payload(200, "text/plain; charset=utf-8", "$redosLine\nSafe literal line".toByteArray())
            },
        )
        val tools = WebFetchTools(
            service = service,
            preferences = { WebFetchPreferences(allowAllDomains = true) },
        )
        val fetched = tools.execute(ToolCall("web_fetch", mapOf("url" to "https://example.com/redos.txt")))
        assertFalse(fetched.isError)

        val startNs = System.nanoTime()
        // Classic 2-level (a+)+$ (memoised on JDK 21, exponential on ICU/Android) and 3-level ((a+)+)+$ /
        // polynomial-degree (.*a){12}z (exponential even on JDK 21) all return promptly without hanging.
        val fastOrAborted = tools.execute(
            ToolCall("web_grep", mapOf("page_id" to "p1", "pattern" to "(a+)+$")),
        )
        assertTrue(fastOrAborted.isError || "No matches" in fastOrAborted.output)

        val redos1 = tools.execute(
            ToolCall("web_grep", mapOf("page_id" to "p1", "pattern" to "((a+)+)+$")),
        )
        val redos2 = tools.execute(
            ToolCall("web_grep", mapOf("page_id" to "p1", "pattern" to "(.*a){12}z")),
        )
        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
        assertTrue("Catastrophic backtracking must abort with an error", redos1.isError)
        assertTrue("too complex" in redos1.output)
        assertTrue("Catastrophic backtracking must abort with an error", redos2.isError)
        assertTrue("too complex" in redos2.output)
        assertTrue("Expected prompt ReDoS abort (< 2000 ms), took ${elapsedMs} ms", elapsedMs < 2_000L)

        // Normal literal search on the same page still succeeds immediately.
        val literal = tools.execute(
            ToolCall("web_grep", mapOf("page_id" to "p1", "pattern" to "Safe literal")),
        )
        assertFalse(literal.isError)
        assertTrue("[Chunk 1] line 2: Safe literal line" in literal.output)

        // Pattern length boundary: 256 chars succeeds, 257 chars is rejected.
        val ok256 = tools.execute(
            ToolCall("web_grep", mapOf("page_id" to "p1", "pattern" to "x".repeat(WebFetchTools.MAX_GREP_PATTERN_CHARS))),
        )
        assertFalse(ok256.isError)

        val tooLong257 = tools.execute(
            ToolCall("web_grep", mapOf("page_id" to "p1", "pattern" to "x".repeat(WebFetchTools.MAX_GREP_PATTERN_CHARS + 1))),
        )
        assertTrue(tooLong257.isError)
        assertTrue("exceeds 256 characters" in tooLong257.output)
    }

    @Test
    fun `canAlwaysAllowDomain is false when allowedDomains has reached MAX_ALLOWED_DOMAINS`() = runTest {
        val fullDomains = (1..WebDomain.MAX_ALLOWED_DOMAINS).map { "host$it.example.net" }
        val prompts = ArrayList<WebFetchApprovalRequest>()
        val added = ArrayList<String>()
        val service = WebFetchService(
            WebFetchTransport { req ->
                when (req.url) {
                    "https://host1.example.net/redirect" ->
                        WebHopResponse.Redirect(302, "https://overflow.unlisted.org/landing")
                    "https://overflow.unlisted.org/landing" ->
                        WebHopResponse.Payload(200, "text/plain", "Landed".toByteArray())
                    "https://direct.unlisted.org/page" ->
                        WebHopResponse.Payload(200, "text/plain", "Direct".toByteArray())
                    else -> error("Unexpected URL: ${req.url}")
                }
            },
        )
        val tools = WebFetchTools(
            service = service,
            preferences = { WebFetchPreferences(allowedDomains = fullDomains) },
            trustedProvenanceUrls = {
                setOf("https://direct.unlisted.org/page", "https://host1.example.net/redirect")
            },
            confirmation = { req ->
                prompts += req
                WebFetchDecision.ALWAYS_ALLOW_DOMAIN
            },
            onAlwaysAllowDomain = { added += it },
        )

        val directRes = tools.execute(ToolCall("web_fetch", mapOf("url" to "https://direct.unlisted.org/page")))
        assertFalse(directRes.isError)
        assertEquals(WebFetchPromptReason.UNLISTED_DOMAIN, prompts.last().reason)
        assertFalse("Always-allow must be disabled at MAX_ALLOWED_DOMAINS", prompts.last().canAlwaysAllowDomain)

        val redirRes = tools.execute(ToolCall("web_fetch", mapOf("url" to "https://host1.example.net/redirect")))
        assertFalse(redirRes.isError)
        assertEquals(WebFetchPromptReason.CROSS_HOST_REDIRECT, prompts.last().reason)
        assertFalse("Always-allow on redirect must be disabled at MAX_ALLOWED_DOMAINS", prompts.last().canAlwaysAllowDomain)
        assertTrue("onAlwaysAllowDomain must not be called past cap", added.isEmpty())
    }
}
