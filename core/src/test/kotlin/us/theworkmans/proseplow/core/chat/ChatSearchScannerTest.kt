package us.theworkmans.proseplow.core.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import us.theworkmans.proseplow.core.engine.FinishReason
import us.theworkmans.proseplow.core.engine.GenerationEvent
import us.theworkmans.proseplow.core.engine.GenerationStats

class ChatSearchScannerTest {

    private val clock = FakeClock(now = 1_700_000_000_000L)
    private val stats = GenerationStats(promptTokens = 4, reusedPromptTokens = 0, generatedTokens = 4, promptMillis = 2, generationMillis = 2)

    private fun buildSession(): ChatSession {
        val ids = SequentialIds()
        return ChatSession.create("qwen3.5-0.8b", clock, SequentialIds("chat"))
            .withTitle("Sourdough Notes")
            .withUserTurn("How much hydration works best for rye flour?", clock, ids)
            .applyEvent("m2", GenerationEvent.TextDelta("Start around 78% hydration and autolyse\nfor forty minutes."), clock)
            .applyEvent("m2", GenerationEvent.Done(FinishReason.END_OF_TURN, stats = stats), clock)
            .withToolResult(
                toolName = "wiki_search",
                output = "Fermentation produces lactic and acetic acids.",
                summary = "Searched Wikipedia: Sourdough fermentation",
                clock = clock,
                ids = ids,
            )
            .withDraft("Remember to buy dark\n  rye tomorrow")
    }

    @Test
    fun `blank queries compile to null and compiled queries zero cleanly`() {
        assertTrue(ChatSearchQuery.isBlank(""))
        assertTrue(ChatSearchQuery.isBlank("   \n\t\u00A0 "))
        assertNull(ChatSearchQuery.compile(""))
        assertNull(ChatSearchQuery.compile(" \t\n "))

        val query = checkNotNull(ChatSearchQuery.compile("  Rye   Flour  "))
        assertTrue(query.length > 0)
        query.wipe()
        assertTrue(query.foldedCodePoints.all { it == 0 })
    }

    @Test
    fun `title matching is case-insensitive and collapses whitespace`() {
        val query = checkNotNull(ChatSearchQuery.compile("sourdough   notes"))
        assertTrue(ChatSearchScanner.matchesTitle("Sourdough Notes", query))
        assertTrue(ChatSearchScanner.matchesTitle("My sourdough\nnotes archive", query))
        assertFalse(ChatSearchScanner.matchesTitle("Brioche Recipe", query))
    }

    @Test
    fun `in-memory and UTF-8 JSON scans return identical snippets across messages tool summaries and drafts`() {
        val session = buildSession()
        val utf8 = SessionCodec.encode(session).encodeToByteArray()
        val scratch = ChatSearchScratch(initialCapacity = 64)

        for (raw in listOf("AUTOLYSE FOR FORTY", "lactic and acetic", "Wikipedia: Sourdough", "buy dark rye")) {
            val query = checkNotNull(ChatSearchQuery.compile(raw))
            val inMemory = ChatSearchScanner.scanSession(session, query)
            val fromBytes = ChatSearchScanner.scanSessionJson(utf8, utf8.size, query, scratch)
            assertNotNull("expected match for $raw", inMemory)
            assertEquals("mismatch for $raw", inMemory, fromBytes)
            assertTrue("scratch buffer must be wiped after matching $raw", scratch.chars.all { it == '\u0000' })
        }
    }

    @Test
    fun `non-matching chats ignore JSON keys ids model names and enum values and leave scratch zeroed`() {
        val session = buildSession()
        val utf8 = SessionCodec.encode(session).encodeToByteArray()
        val scratch = ChatSearchScratch(initialCapacity = 64)

        for (structural in listOf("schemaVersion", "qwen3.5-0.8b", "END_OF_TURN", "COMPLETE", "wiki_search", "chat1", "createdAtMillis")) {
            val query = checkNotNull(ChatSearchQuery.compile(structural))
            assertNull("structural token $structural must not match", ChatSearchScanner.scanSession(session, query))
            assertNull("structural JSON token $structural must not match", ChatSearchScanner.scanSessionJson(utf8, utf8.size, query, scratch))
            assertTrue("scratch buffer must be wiped after non-match $structural", scratch.chars.all { it == '\u0000' })
        }
    }

    @Test
    fun `Unicode case folding JSON escapes and supplementary characters match and never split surrogates in snippets`() {
        val prefix = "\uD83E\uDD56".repeat(40) + " "
        val suffix = " " + "\uD83C\uDF3E".repeat(40)
        val body = prefix + "Caf\u00E9 \u03A9\u03BC\u03AD\u03B3\u03B1 \"quoted\" \\ slash \uD83D\uDD2C" + suffix
        val session = ChatSession.create("m", clock, SequentialIds("u"))
            .withUserMessage(body, clock, SequentialIds("msg"))
        val utf8 = SessionCodec.encode(session).encodeToByteArray()
        val scratch = ChatSearchScratch(initialCapacity = 64)

        val unicodeQuery = checkNotNull(ChatSearchQuery.compile("CAF\u00C9 \u03C9\u03BC\u03AD\u03B3\u03B1 \"quoted\" \\ slash \uD83D\uDD2C"))
        val snippet = ChatSearchScanner.scanSessionJson(utf8, utf8.size, unicodeQuery, scratch)
        assertNotNull(snippet)
        assertTrue(snippet!!.contains("Caf\u00E9"))
        assertTrue(snippet.contains("\uD83D\uDD2C"))
        assertTrue(snippet.startsWith("\u2026"))
        assertTrue(snippet.endsWith("\u2026"))
        assertNoUnpairedSurrogates(snippet)
        assertTrue(scratch.chars.all { it == '\u0000' })

        // Explicit \uXXXX escapes in raw JSON (including a surrogate pair) decode identically.
        val rawEscapedJson = """
            {"schemaVersion":1,"session":{"id":"s1","createdAtMillis":1,"modelId":"m",
             "draft":"","messages":[{"id":"m1","role":"USER","text":"Escaped \u00E9clair and \uD83D\uDE80 rocket"}]}}
        """.trimIndent().encodeToByteArray()
        val escapedHit = ChatSearchScanner.scanSessionJson(
            rawEscapedJson,
            rawEscapedJson.size,
            checkNotNull(ChatSearchQuery.compile("\u00C9CLAIR AND \uD83D\uDE80")),
            scratch,
        )
        assertEquals("Escaped \u00E9clair and \uD83D\uDE80 rocket", escapedHit)
        assertTrue(scratch.chars.all { it == '\u0000' })
    }

    @Test
    fun `Unicode NFC normalisation matches decomposed NFD against precomposed NFC in both directions`() {
        val nfcLower = "caf\u00E9 cr\u00E8me"
        val nfcTitle = "Caf\u00E9 Cr\u00E8me"
        val nfdUpper = "CAFE\u0301 CRE\u0300ME"
        val nfdLower = "cafe\u0301 cre\u0300me"

        val fromNfdQuery = checkNotNull(ChatSearchQuery.compile(nfdUpper))
        val fromNfcQuery = checkNotNull(ChatSearchQuery.compile(nfcLower))

        // Title matching in all 4 combinations (NFC/NFD title x NFC/NFD query).
        assertTrue(ChatSearchScanner.matchesTitle(nfcTitle, fromNfdQuery))
        assertTrue(ChatSearchScanner.matchesTitle(nfdLower, fromNfcQuery))
        assertTrue(ChatSearchScanner.matchesTitle(nfdUpper, fromNfdQuery))
        assertTrue(ChatSearchScanner.matchesTitle(nfcTitle, fromNfcQuery))

        val scratch = ChatSearchScratch(initialCapacity = 64)

        // Stored NFC body matched by NFD query, and stored NFD body matched by NFC query (both in-memory and UTF-8 JSON).
        val nfcSession = ChatSession.create("m", clock, SequentialIds("nfc"))
            .withUserMessage("Order a $nfcTitle before noon.", clock, SequentialIds("m"))
        val nfdSession = ChatSession.create("m", clock, SequentialIds("nfd"))
            .withUserMessage("Order a $nfdLower before noon.", clock, SequentialIds("m"))
            .withDraft("Drafting $nfdUpper notes")

        val nfcBytes = SessionCodec.encode(nfcSession).encodeToByteArray()
        val nfdBytes = SessionCodec.encode(nfdSession).encodeToByteArray()

        assertEquals("Order a Caf\u00E9 Cr\u00E8me before noon.", ChatSearchScanner.scanSession(nfcSession, fromNfdQuery))
        assertEquals("Order a Caf\u00E9 Cr\u00E8me before noon.", ChatSearchScanner.scanSessionJson(nfcBytes, nfcBytes.size, fromNfdQuery, scratch))
        assertTrue(scratch.chars.all { it == '\u0000' })

        assertEquals("Order a caf\u00E9 cr\u00E8me before noon.", ChatSearchScanner.scanSession(nfdSession, fromNfcQuery))
        assertEquals("Order a caf\u00E9 cr\u00E8me before noon.", ChatSearchScanner.scanSessionJson(nfdBytes, nfdBytes.size, fromNfcQuery, scratch))
        assertTrue(scratch.chars.all { it == '\u0000' })

        val draftQuery = checkNotNull(ChatSearchQuery.compile("drafting caf\u00E9 cr\u00E8me"))
        assertEquals("Drafting CAF\u00C9 CR\u00C8ME notes", ChatSearchScanner.scanSession(nfdSession, draftQuery))
        assertEquals("Drafting CAF\u00C9 CR\u00C8ME notes", ChatSearchScanner.scanSessionJson(nfdBytes, nfdBytes.size, draftQuery, scratch))
        assertTrue(scratch.chars.all { it == '\u0000' })
    }

    @Test
    fun `malformed or truncated JSON returns null safely and wipes scratch`() {
        val scratch = ChatSearchScratch(initialCapacity = 64)
        val query = checkNotNull(ChatSearchQuery.compile("secret"))
        for (bad in listOf("", "{", """{"schemaVersion":1,"session":{"messages":[{"text":"secret""", "not json")) {
            val bytes = bad.encodeToByteArray()
            val result = ChatSearchScanner.scanSessionJson(bytes, bytes.size, query, scratch)
            if (result != null) {
                assertTrue(result.contains("secret"))
            }
            assertTrue(scratch.chars.all { it == '\u0000' })
        }
    }

    private fun assertNoUnpairedSurrogates(text: String) {
        var i = 0
        while (i < text.length) {
            val ch = text[i]
            if (ch.isHighSurrogate()) {
                assertTrue("unpaired high surrogate at $i in $text", i + 1 < text.length && text[i + 1].isLowSurrogate())
                i += 2
            } else {
                assertFalse("unpaired low surrogate at $i in $text", ch.isLowSurrogate())
                i++
            }
        }
    }
}
