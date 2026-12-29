package us.theworkmans.proseplow.core.chat

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import us.theworkmans.proseplow.core.engine.EngineError
import us.theworkmans.proseplow.core.engine.FinishReason
import us.theworkmans.proseplow.core.engine.GenerationEvent
import us.theworkmans.proseplow.core.engine.GenerationStats

class SessionCodecTest {

    private val clock = FakeClock(now = 1_700_000_000_000)
    private val stats = GenerationStats(promptTokens = 1, reusedPromptTokens = 0, generatedTokens = 1, promptMillis = 1, generationMillis = 1)

    private fun richSession(): ChatSession {
        val ids = SequentialIds()
        return ChatSession.create("model-a", clock, SequentialIds("s"))
            .withUserTurn("H\u00E9llo \uD83D\uDE00 \"quoted\" \\ back\nslash\u2028", clock, ids)
            .applyEvent("m2", GenerationEvent.TextDelta("Hi <|im_end|> there"), clock)
            .applyEvent("m2", GenerationEvent.Done(FinishReason.STOP_STRING, "<|im_end|>", "Hi", stats), clock)
            .withModel("model-b")
            .withUserTurn("Second", clock, ids)
            .applyEvent("m4", GenerationEvent.TextDelta("partial"), clock)
            .failed("m4", EngineError.PromptTooLong(promptTokens = 9000, contextSize = 4096), clock)
            .withDraft("unsent draft")
    }

    private fun readable(text: String): SessionCodec.Decoded.Readable {
        val decoded = SessionCodec.decode(text)
        assertTrue("expected a readable session, got $decoded", decoded is SessionCodec.Decoded.Readable)
        return decoded as SessionCodec.Decoded.Readable
    }

    private fun unreadable(text: String): String {
        val decoded = SessionCodec.decode(text)
        assertTrue("expected an unreadable session, got $decoded", decoded is SessionCodec.Decoded.Unreadable)
        return (decoded as SessionCodec.Decoded.Unreadable).reason
    }

    // --- Round trips ---

    @Test
    fun `a session survives the round trip unchanged`() {
        val session = richSession().withPinned(true)
        val decoded = readable(SessionCodec.encode(session))
        assertEquals(session, decoded.session)
        assertTrue(decoded.session.pinned)
        assertEquals(SessionCodec.SCHEMA_VERSION, decoded.schemaVersion)
        assertTrue(decoded.complete)
        assertFalse(decoded.fromNewerVersion)
        assertEquals(0, decoded.skippedMessages)
    }

    @Test
    fun `an empty session and a streaming one survive the round trip`() {
        val empty = ChatSession.create("model-a", clock, SequentialIds("s"))
        assertEquals(empty, readable(SessionCodec.encode(empty)).session)
        val streaming = empty.withUserTurn("Hello", clock, SequentialIds())
        // The codec stores what it is given; turning a streaming reply into a stopped one is restored()'s job.
        assertEquals(streaming, readable(SessionCodec.encode(streaming)).session)
        assertEquals(MessageStatus.STOPPED, readable(SessionCodec.encode(streaming)).session.restored().messages[1].status)
    }

    @Test
    fun `a reply that had text taken back is stored as the text that is left, in the same form as before`() {
        val session = ChatSession.create("shard-2", clock, SequentialIds("s"))
            .withUserTurn("The capital of France is ", clock, SequentialIds())
            .applyEvent("m2", GenerationEvent.TextDelta(" Nice. 198"), clock)
            .applyEvent("m2", GenerationEvent.TextReplaced(" Nice.", removed = 4), clock)
            .applyEvent("m2", GenerationEvent.Done(FinishReason.LENGTH, text = " Nice.", stats = stats, exactText = true), clock)
        val text = SessionCodec.encode(session)
        val decoded = readable(text)
        assertEquals(session, decoded.session)
        assertTrue(decoded.complete)
        assertEquals(" Nice.", decoded.session.messages[1].text)
        assertEquals("The capital of France is ", decoded.session.messages[0].text)
        // Nothing about the retraction is stored: the schema and the keys are what they were.
        assertEquals(1, decoded.schemaVersion)
        val message = Json.parseToJsonElement(text).jsonObject.getValue("session").jsonObject.getValue("messages").jsonArray[1].jsonObject
        assertEquals(
            setOf("id", "role", "text", "status", "finishReason", "modelId", "createdAtMillis", "toolName", "toolSummary", "toolFailed", "sources", "candidateSources"),
            message.keys,
        )
        assertFalse("198" in text)
    }

    @Test
    fun `encoding is stable`() {
        assertEquals(SessionCodec.encode(richSession()), SessionCodec.encode(richSession()))
    }

    @Test
    fun `the stored form carries the schema version and every field, defaults included`() {
        val root = Json.parseToJsonElement(SessionCodec.encode(ChatSession.create("model-a", clock, SequentialIds("s")))).jsonObject
        assertEquals(setOf("schemaVersion", "session"), root.keys)
        assertEquals(1, root.getValue("schemaVersion").jsonPrimitive.content.toInt())
        assertEquals(
            setOf("id", "title", "createdAtMillis", "updatedAtMillis", "modelId", "draft", "messages", "error", "pinned"),
            root.getValue("session").jsonObject.keys,
        )
        val message = Json.parseToJsonElement(SessionCodec.encode(richSession())).jsonObject
            .getValue("session").jsonObject.getValue("messages").jsonArray[0].jsonObject
        assertEquals(
            setOf("id", "role", "text", "status", "finishReason", "modelId", "createdAtMillis", "toolName", "toolSummary", "toolFailed", "sources", "candidateSources"),
            message.keys,
        )
    }

    // --- Forward compatibility ---

    @Test
    fun `fields added by a later version are ignored everywhere`() {
        val text = """
            {"schemaVersion":1,"futureTopLevel":{"a":1},
             "session":{"id":"s1","title":"T","createdAtMillis":5,"updatedAtMillis":6,"modelId":"model-a","draft":"d",
               "archived":true,"folder":{"name":"work"},
               "messages":[
                 {"id":"m1","role":"USER","text":"Hello","status":"COMPLETE","createdAtMillis":5,"attachments":["a.jpg"],"edited":true},
                 {"id":"m2","role":"ASSISTANT","text":"Hi","status":"COMPLETE","finishReason":"END_OF_TURN","modelId":"model-a",
                  "createdAtMillis":6,"toolCalls":[{"name":"calc","arguments":{"expression":"1+1"}}]}
               ],
               "error":null}}
        """.trimIndent()
        val decoded = readable(text)
        assertTrue(decoded.complete)
        assertEquals(
            ChatSession(
                id = "s1", title = "T", createdAtMillis = 5, updatedAtMillis = 6, modelId = "model-a", draft = "d",
                messages = listOf(
                    ChatMessage(id = "m1", role = Role.USER, text = "Hello", createdAtMillis = 5),
                    ChatMessage(
                        id = "m2", role = Role.ASSISTANT, text = "Hi", finishReason = FinishReason.END_OF_TURN,
                        modelId = "model-a", createdAtMillis = 6,
                    ),
                ),
            ),
            decoded.session,
        )
    }

    @Test
    fun `a message with a role this version does not know is left out and the session still loads`() {
        val text = """
            {"schemaVersion":1,"session":{"id":"s1","createdAtMillis":5,"updatedAtMillis":6,"modelId":"model-a",
               "messages":[
                 {"id":"m1","role":"USER","text":"What is 17 + 25?"},
                 {"id":"m2","role":"ASSISTANT","text":"17 + 25 = ","status":"COMPLETE"},
                 {"id":"m3","role":"MODERATOR","text":"42"},
                 {"id":"m4","role":"ASSISTANT","text":"42."}
               ]}}
        """.trimIndent()
        val decoded = readable(text)
        assertEquals(listOf("m1", "m2", "m4"), decoded.session.messages.map { it.id })
        assertEquals(1, decoded.skippedMessages)
        assertFalse("the caller can tell that something was left out", decoded.complete)
    }

    @Test
    fun `a tool result message survives the round trip with its metadata`() {
        val session = ChatSession.create("qwen3.5-0.8b", clock, SequentialIds("s"))
            .withUserMessage("List my notes", clock, SequentialIds("u"))
            .withToolResult("list_files", "Files (1):\n- notes.md (12 bytes)", "Listed Markdown files (1)", failed = false, clock = clock, ids = SequentialIds("t"))
        val decoded = readable(SessionCodec.encode(session))
        assertTrue(decoded.complete)
        assertEquals(session, decoded.session)
        assertEquals(Role.TOOL, decoded.session.messages[1].role)
        assertEquals("list_files", decoded.session.messages[1].toolName)
        assertEquals("Listed Markdown files (1)", decoded.session.messages[1].toolSummary)
    }

    @Test
    fun `verified Wikipedia sources candidate sources and failed tool flags survive round trip and ignore damaged source entries`() {
        val verified = listOf(WikiSource("Ada Lovelace", "https://en.wikipedia.org/wiki/Ada_Lovelace"))
        val candidates = listOf(
            WikiSource("Ada Lovelace", "https://en.wikipedia.org/wiki/Ada_Lovelace"),
            WikiSource("Charles Babbage", "https://en.wikipedia.org/wiki/Charles_Babbage"),
        )
        val base = ChatSession.create("qwen3.5-0.8b", clock, SequentialIds("s"))
            .withUserMessage("Search Ada", clock, SequentialIds("u"))
            .withToolResult(
                toolName = "wiki_search",
                output = "1. Ada Lovelace",
                summary = "Searched Wikipedia: Ada",
                failed = true,
                candidateSources = candidates,
                clock = clock,
                ids = SequentialIds("t"),
            )
            .withAssistantPlaceholder(clock, SequentialIds("a"))
        val assistantId = checkNotNull(base.streamingMessageId)
        val session = base
            .applyEvent(assistantId, GenerationEvent.TextDelta("Ada Lovelace worked with Babbage."), clock)
            .applyEvent(assistantId, GenerationEvent.Done(FinishReason.END_OF_TURN, stats = stats), clock)
            .withAssistantSources(assistantId, verified)

        val decoded = readable(SessionCodec.encode(session))
        assertTrue(decoded.complete)
        assertEquals(session, decoded.session)
        assertTrue(decoded.session.messages[1].toolFailed)
        assertEquals(candidates, decoded.session.messages[1].candidateSources)
        assertEquals(verified, decoded.session.messages[2].sources)

        // Unknown fields on WikiSource are ignored, while a message with a malformed sources array is skipped without losing other messages.
        val partialSourcesJson = """
            {"schemaVersion":1,"session":{"id":"s1","createdAtMillis":5,"modelId":"qwen3.5-0.8b",
               "messages":[
                 {"id":"a1","role":"ASSISTANT","text":"Valid answer","status":"COMPLETE",
                  "sources":[{"title":"Valid Page","url":"https://en.wikipedia.org/wiki/Valid_Page","futureField":true}]},
                 {"id":"a2","role":"ASSISTANT","text":"Damaged","status":"COMPLETE",
                  "sources":["not-an-object"]}
               ]}}
        """.trimIndent()
        val partialDecoded = readable(partialSourcesJson)
        assertEquals(1, partialDecoded.skippedMessages)
        assertEquals(
            listOf(WikiSource("Valid Page", "https://en.wikipedia.org/wiki/Valid_Page")),
            partialDecoded.session.messages.single().sources,
        )
    }

    @Test
    fun `an unknown status or finish reason falls back instead of losing the message`() {
        val text = """
            {"schemaVersion":1,"session":{"id":"s1","createdAtMillis":5,"modelId":"model-a",
               "messages":[
                 {"id":"m1","role":"USER","text":"Hello","status":"PINNED"},
                 {"id":"m2","role":"ASSISTANT","text":"calc(1+1)","status":"COMPLETE","finishReason":"TOOL_CALL"}
               ]}}
        """.trimIndent()
        val decoded = readable(text)
        assertEquals(0, decoded.skippedMessages)
        assertEquals(MessageStatus.COMPLETE, decoded.session.messages[0].status)
        assertNull(decoded.session.messages[1].finishReason)
        assertEquals("calc(1+1)", decoded.session.messages[1].text)
    }

    @Test
    fun `an error of an unknown kind is kept as unexpected, an unreadable error is dropped`() {
        val unknownKind = """
            {"schemaVersion":1,"session":{"id":"s1","createdAtMillis":5,"modelId":"model-a","messages":[],
               "error":{"kind":"TOOL_FAILED","detail":"calculator","userMessageId":"m1","retryAfter":3}}}
        """.trimIndent()
        val kept = readable(unknownKind)
        assertEquals(ChatError(ChatErrorKind.UNEXPECTED, "calculator", "m1"), kept.session.error)
        assertFalse(kept.errorDropped)

        val broken = """
            {"schemaVersion":1,"session":{"id":"s1","createdAtMillis":5,"modelId":"model-a","messages":[],"error":["not","an","object"]}}
        """.trimIndent()
        val dropped = readable(broken)
        assertNull(dropped.session.error)
        assertTrue(dropped.errorDropped)
        assertFalse(dropped.complete)
    }

    @Test
    fun `a session from a newer schema version is read and reported as such`() {
        val text = """{"schemaVersion":7,"session":{"id":"s1","createdAtMillis":5,"modelId":"model-a","messages":[{"id":"m1","role":"USER","text":"Hello"}]}}"""
        val decoded = readable(text)
        assertEquals(7, decoded.schemaVersion)
        assertTrue(decoded.fromNewerVersion)
        assertFalse(decoded.complete)
        assertEquals("Hello", decoded.session.messages.single().text)
    }

    // --- Damage ---

    @Test
    fun `missing or mistyped session fields take their defaults`() {
        val text = """{"schemaVersion":1,"session":{"id":"s1","title":42,"createdAtMillis":"yesterday","draft":null,"messages":"none","pinned":"yes"}}"""
        val decoded = readable(text)
        assertEquals(ChatSession(id = "s1", createdAtMillis = 0, updatedAtMillis = 0, modelId = ""), decoded.session)
        assertFalse(decoded.session.pinned)
    }

    @Test
    fun `a missing update time falls back to the creation time`() {
        val decoded = readable("""{"schemaVersion":1,"session":{"id":"s1","createdAtMillis":77,"modelId":"m"}}""")
        assertEquals(77L, decoded.session.updatedAtMillis)
    }

    @Test
    fun `one damaged message does not take the others with it`() {
        val text = """
            {"schemaVersion":1,"session":{"id":"s1","createdAtMillis":5,"modelId":"model-a",
               "messages":[
                 {"id":"m1","role":"USER","text":"kept"},
                 {"role":"USER","text":"no id"},
                 {"id":"","role":"USER","text":"empty id"},
                 {"id":"m4","role":"USER","text":{"not":"a string"}},
                 "not an object",
                 {"id":"m6","role":"ASSISTANT","text":"also kept","createdAtMillis":null}
               ]}}
        """.trimIndent()
        val decoded = readable(text)
        assertEquals(listOf("m1", "m6"), decoded.session.messages.map { it.id })
        assertEquals(4, decoded.skippedMessages)
    }

    @Test
    fun `text that is not a stored session is unreadable, with a reason that quotes none of it`() {
        assertEquals("not a JSON object", unreadable(""))
        assertEquals("not a JSON object", unreadable("secret text that is not JSON"))
        assertEquals("not a JSON object", unreadable("[1,2,3]"))
        assertEquals("no schema version", unreadable("""{"session":{"id":"s1"}}"""))
        assertEquals("no schema version", unreadable("""{"schemaVersion":"1","session":{"id":"s1"}}"""))
        assertEquals("invalid schema version", unreadable("""{"schemaVersion":0,"session":{"id":"s1"}}"""))
        assertEquals("no session", unreadable("""{"schemaVersion":1}"""))
        assertEquals("no session", unreadable("""{"schemaVersion":1,"session":[]}"""))
        assertEquals("session without an id", unreadable("""{"schemaVersion":1,"session":{"title":"x"}}"""))
        assertEquals("session without an id", unreadable("""{"schemaVersion":1,"session":{"id":""}}"""))
    }

    @Test
    fun `truncated text is unreadable rather than half a session`() {
        val text = SessionCodec.encode(richSession())
        for (length in listOf(1, text.length / 2, text.length - 1)) {
            assertEquals("not a JSON object", unreadable(text.substring(0, length)))
        }
    }

    // --- Summary ---

    @Test
    fun `a session summary can be stored on its own`() {
        val summary = richSession().withPinned(true).summary()
        assertTrue(summary.pinned)
        val json = Json { ignoreUnknownKeys = true }
        val text = json.encodeToString(SessionSummary.serializer(), summary)
        assertEquals(summary, json.decodeFromString(SessionSummary.serializer(), text))
        // Summaries written before pinned existed default to false, and later fields are ignored.
        val legacy = JsonObject(Json.parseToJsonElement(text).jsonObject - "pinned")
        assertFalse(json.decodeFromJsonElement(SessionSummary.serializer(), legacy).pinned)
        val extended = JsonObject(Json.parseToJsonElement(text).jsonObject + ("archived" to Json.parseToJsonElement("true")))
        assertEquals(summary, json.decodeFromJsonElement(SessionSummary.serializer(), extended))
    }
}
