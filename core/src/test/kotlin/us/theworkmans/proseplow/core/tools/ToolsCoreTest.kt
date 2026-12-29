package us.theworkmans.proseplow.core.tools

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import us.theworkmans.proseplow.core.chat.ChatSession
import us.theworkmans.proseplow.core.chat.FakeClock
import us.theworkmans.proseplow.core.chat.Role
import us.theworkmans.proseplow.core.chat.WikiSource
import us.theworkmans.proseplow.core.chat.generationRequest
import us.theworkmans.proseplow.core.engine.FinishReason
import us.theworkmans.proseplow.core.engine.GenerationEvent
import us.theworkmans.proseplow.core.engine.GenerationStats
import us.theworkmans.proseplow.core.model.ModelCatalog
import us.theworkmans.proseplow.core.prompt.PromptInput
import us.theworkmans.proseplow.core.prompt.PromptMessage
import us.theworkmans.proseplow.core.prompt.PromptRole
import us.theworkmans.proseplow.core.prompt.PromptSegment
import us.theworkmans.proseplow.core.prompt.Qwen35ChatMlFormat
import us.theworkmans.proseplow.core.wikipedia.WikipediaEmail
import us.theworkmans.proseplow.core.wikipedia.WikipediaUrl

class ToolsCoreTest {

    private class InMemoryVault : MarkdownVault {
        private val files = LinkedHashMap<String, String>()

        override fun listFiles(directory: String?): List<MarkdownFileEntry> =
            files.entries
                .filter { (path, _) -> directory == null || path == directory || path.startsWith("$directory/") }
                .sortedBy { it.key }
                .map { (path, body) -> MarkdownFileEntry(path, body.toByteArray(Charsets.UTF_8).size, 1_000L) }

        override fun readFile(path: String): String? = files[path]

        override fun writeFile(path: String, content: String) {
            files[path] = content
        }

        override fun deleteFile(path: String): Boolean = files.remove(path) != null
    }

    @Test
    fun `QwenToolFormat parses multi-line Markdown parameters without losing blank lines`() {
        val raw = """
            <think>
            </think>

            Let me write that down.

            <tool_call>
            <function=write_file>
            <parameter=path>
            projects/plan.md
            </parameter>
            <parameter=content>
            # Plan

            - Step 1
            - Step 2
            </parameter>
            </function>
            </tool_call>
        """.trimIndent()

        val parsed = QwenToolFormat.parseAssistantReply(raw)
        assertEquals("Let me write that down.", parsed.prose)
        assertEquals(1, parsed.calls.size)
        val call = parsed.calls.single()
        assertEquals("write_file", call.name)
        assertEquals("projects/plan.md", call.arguments["path"])
        assertEquals("# Plan\n\n- Step 1\n- Step 2", call.arguments["content"])
        assertFalse(parsed.hadMalformedCall)
    }

    @Test
    fun `visibleText hides partial and complete tool call markup during streaming`() {
        assertEquals("Checking files...", QwenToolFormat.visibleText("Checking files...<tool_ca", streaming = true))
        assertEquals("Checking files...", QwenToolFormat.visibleText("Checking files...\n\n<tool_call>\n<function=list_files>", streaming = true))
        assertEquals("", QwenToolFormat.visibleText("<tool_call>\n<function=list_files>\n</function>\n</tool_call>", streaming = false))
    }

    @Test
    fun `Qwen35ChatMlFormat renders tools preamble before user system prompt and groups consecutive tool responses`() {
        val tools = MarkdownTools(InMemoryVault()).definitions.take(1)
        val preamble = checkNotNull(QwenToolFormat.renderSystemPreamble(tools))
        val input = PromptInput(
            messages = listOf(
                PromptMessage(PromptRole.USER, "Check my notes."),
                PromptMessage(PromptRole.ASSISTANT, "<tool_call>\n<function=list_files>\n</function>\n</tool_call>"),
                PromptMessage(PromptRole.TOOL, "Files (1):\n- a.md (5 bytes)"),
                PromptMessage(PromptRole.TOOL, "Second tool result"),
            ),
            systemPrompt = "Be concise.",
            extraSystemText = preamble,
        )
        val prompt = Qwen35ChatMlFormat.render(input)
        val rendered = prompt.text()
        assertTrue(rendered.startsWith("<|im_start|>system\n# Tools\n\nYou have access to the following functions:\n\n<tools>\n"))
        assertTrue("</IMPORTANT>\n\nBe concise.<|im_end|>\n" in rendered)
        assertTrue(
            "<|im_start|>user\n<tool_response>\nFiles (1):\n- a.md (5 bytes)\n</tool_response>\n<tool_response>\nSecond tool result\n</tool_response><|im_end|>\n" in rendered,
        )
        // Never two adjacent Text segments in Qwen3.5.
        for ((a, b) in prompt.segments.zipWithNext()) {
            assertFalse(a is PromptSegment.Text && b is PromptSegment.Text)
        }
    }

    @Test
    fun `MarkdownTools enforces relative md paths and supports write, list, grep, read and edit`() = runTest {
        val vault = InMemoryVault()
        val tools = MarkdownTools(vault)
        val executor = SessionToolExecutor(ModelTools(markdownFiles = true, wikipedia = false), tools, null)

        // Path traversal and non-.md extensions are rejected.
        assertTrue(executor.execute(ToolCall("write_file", mapOf("path" to "../secret.md", "content" to "x"))).isError)
        assertTrue(executor.execute(ToolCall("write_file", mapOf("path" to "/abs.md", "content" to "x"))).isError)
        assertTrue(executor.execute(ToolCall("write_file", mapOf("path" to "notes.txt", "content" to "x"))).isError)

        val wrote = executor.execute(
            ToolCall("write_file", mapOf("path" to "./ideas/todo.md", "content" to "# Todo\n- Buy milk\n- Write tests\n")),
        )
        assertFalse(wrote.isError)

        val listed = executor.execute(ToolCall("list_files", emptyMap()))
        assertTrue("ideas/todo.md" in listed.output)

        val edited = executor.execute(
            ToolCall("edit_file", mapOf("path" to "ideas/todo.md", "old_string" to "- Buy milk", "new_string" to "- Buy oat milk")),
        )
        assertFalse(edited.isError)

        val grepped = executor.execute(ToolCall("grep_files", mapOf("pattern" to "oat milk")))
        assertTrue("ideas/todo.md:2: - Buy oat milk" in grepped.output)

        val read = executor.execute(ToolCall("read_file", mapOf("path" to "ideas/todo.md", "offset" to "1", "limit" to "2")))
        assertTrue("1: # Todo" in read.output)
        assertTrue("2: - Buy oat milk" in read.output)
    }

    @Test
    fun `switching a chat from Qwen to a non-tool model strips tool plumbing from the rendered history`() {
        val clock = FakeClock(1_000L)
        val stats = GenerationStats(1, 0, 1, 1, 1)
        val session = ChatSession.create(ModelCatalog.QWEN35_0_8B.id, clock)
            .withUserTurn("Read notes.md", clock)
        val firstAssistantId = checkNotNull(session.streamingMessageId)
        val afterCall = session
            .applyEvent(firstAssistantId, GenerationEvent.TextDelta("<tool_call>\n<function=read_file>\n<parameter=path>\nnotes.md\n</parameter>\n</function>\n</tool_call>"), clock)
            .applyEvent(firstAssistantId, GenerationEvent.Done(FinishReason.END_OF_TURN, stats = stats), clock)
            .withToolResult("read_file", "1: Secret note", "Read notes.md", failed = false, clock = clock)
            .withAssistantPlaceholder(clock)
        val secondAssistantId = checkNotNull(afterCall.streamingMessageId)
        val completed = afterCall
            .applyEvent(secondAssistantId, GenerationEvent.TextDelta("Your note says: Secret note."), clock)
            .applyEvent(secondAssistantId, GenerationEvent.Done(FinishReason.END_OF_TURN, stats = stats), clock)
            .withUserTurn("Follow-up question", clock)

        val qwenReq = completed.generationRequest(ModelCatalog.QWEN35_0_8B, systemPrompt = null, extraSystemText = "# Tools\n")
        assertEquals(5, qwenReq.messages.size)
        assertEquals("# Tools\n", qwenReq.extraSystemText)

        val borisReq = completed.withModel(ModelCatalog.BORIS_2_INSTRUCT.id)
            .generationRequest(ModelCatalog.BORIS_2_INSTRUCT, systemPrompt = null, extraSystemText = "# Tools\n")
        // Non-tool model sees only USER -> final prose ASSISTANT -> USER, and no tool definitions.
        assertEquals(
            listOf(
                PromptMessage(PromptRole.USER, "Read notes.md"),
                PromptMessage(PromptRole.ASSISTANT, "Your note says: Secret note."),
                PromptMessage(PromptRole.USER, "Follow-up question"),
            ),
            borisReq.messages,
        )
        assertNull(borisReq.extraSystemText)
        assertEquals(listOf(Role.USER, Role.ASSISTANT, Role.TOOL, Role.ASSISTANT, Role.USER, Role.ASSISTANT), completed.messages.map { it.role })
    }

    @Test
    fun `WikipediaUrl and WikipediaEmail build deterministic URLs and safe User-Agent headers`() {
        assertEquals(
            WikiSource("Poland in World War II", "https://en.wikipedia.org/wiki/Poland_in_World_War_II"),
            WikipediaUrl.sourceOf("Poland in World War II"),
        )
        assertEquals(
            "https://en.wikipedia.org/wiki/C%2B%2B_(programming_language)",
            WikipediaUrl.articleUrl("C++ (programming_language)"),
        )
        assertEquals(
            "en.wikipedia.org/wiki/Ada_Lovelace",
            WikipediaUrl.displayAddress("https://en.wikipedia.org/wiki/Ada_Lovelace"),
        )

        assertTrue(WikipediaEmail.isValid("reader@example.org"))
        assertTrue(WikipediaEmail.isValid("  first.last+wiki@sub.domain.co.uk  "))
        assertFalse(WikipediaEmail.isValid(""))
        assertFalse(WikipediaEmail.isValid("not-an-email"))
        assertFalse(WikipediaEmail.isValid("bad@domain"))
        assertFalse(WikipediaEmail.isValid("evil@example.com\r\nX-Injected: 1"))
        assertFalse(WikipediaEmail.isValid("semi;colon@example.com"))

        assertEquals(
            "ProsePlow/0.1.0 (https://github.com/wayneworkman/prose-plow)",
            WikipediaEmail.formatUserAgent("0.1.0", null),
        )
        assertEquals(
            "ProsePlow/0.1.0 (https://github.com/wayneworkman/prose-plow; mailto:reader@example.org)",
            WikipediaEmail.formatUserAgent("0.1.0", " reader@example.org "),
        )
        assertEquals(
            "ProsePlow/0.1.0 (https://github.com/wayneworkman/prose-plow)",
            WikipediaEmail.formatUserAgent("0.1.0", "bad@header\r\n"),
        )
    }

    @Test
    fun `QwenToolFormat strips sources tags from visible text and resolves only verified Wikipedia sources`() {
        val poland = WikipediaUrl.sourceOf("Poland in World War II")
        val uprising = WikipediaUrl.sourceOf("Warsaw Uprising")

        // Streaming partial <sources prefix is hidden cleanly.
        assertEquals("Answer text", QwenToolFormat.visibleText("Answer text\n<sourc", streaming = true))
        assertEquals("Answer text", QwenToolFormat.visibleText("Answer text\n<sources>Poland in World War II</sources>", streaming = false))
        assertEquals("Answer text", QwenToolFormat.stripToolCalls("Answer text\n<sources>Poland in World War II</sources>"))

        // Same-turn read sources are always attached, and fake cited titles are ignored.
        val sameTurn = QwenToolFormat.resolveSources(
            rawReplyText = "Summary.\n<sources>Nonexistent Fake Article</sources>",
            turnReadSources = listOf(poland),
            turnCandidateSources = emptyList(),
            sessionKnownSources = emptyList(),
        )
        assertEquals(listOf(poland), sameTurn)

        // Downstream turn resolves <sources> against earlier verified session sources, ignoring unknown titles.
        val downstream = QwenToolFormat.resolveSources(
            rawReplyText = "Follow-up answer.\n<sources>Warsaw Uprising | Invented Title</sources>",
            turnReadSources = emptyList(),
            turnCandidateSources = emptyList(),
            sessionKnownSources = listOf(poland, uprising),
        )
        assertEquals(listOf(uprising), downstream)

        // Unrelated downstream turn without <sources> attaches nothing.
        val unrelated = QwenToolFormat.resolveSources(
            rawReplyText = "A short poem about rain.",
            turnReadSources = emptyList(),
            turnCandidateSources = emptyList(),
            sessionKnownSources = listOf(poland, uprising),
        )
        assertEquals(emptyList<WikiSource>(), unrelated)

        // Search candidate sources are resolved when explicitly cited in <sources>.
        val fromCandidates = QwenToolFormat.resolveSources(
            rawReplyText = "Recommended article.\n<sources>poland_in_world_war_ii</sources>",
            turnReadSources = emptyList(),
            turnCandidateSources = listOf(poland),
            sessionKnownSources = emptyList(),
        )
        assertEquals(listOf(poland), fromCandidates)
    }

    @Test
    fun `MarkdownPath normalizes directories and uppercase MD suffixes and rejects unsafe paths`() {
        assertEquals("Notes.md", MarkdownPath.normalizeFile("  ./Notes.MD  ").getOrThrow())
        assertEquals("sub/ReadMe.md", MarkdownPath.normalizeFile("sub/ReadMe.Md").getOrThrow())
        // Decomposed e + combining acute normalises to NFC U+00E9.
        assertEquals("caf\u00E9.md", MarkdownPath.normalizeFile("cafe\u0301.md").getOrThrow())

        for (badFile in listOf("", ".md", "dir/.md", "a//b.md", "dir/ space.md", "space /file.md", "bad:name.md", "bad*name.md", "a/b/c/d/e/f/g.md")) {
            assertTrue(badFile, MarkdownPath.normalizeFile(badFile).isFailure)
        }

        assertEquals("projects/2026", MarkdownPath.normalizeDirectory(" ./projects/2026/ ").getOrThrow())
        assertEquals("a/b/c/d/e", MarkdownPath.normalizeDirectory("a/b/c/d/e").getOrThrow())
        for (badDir in listOf("", "/", "./", "notes.md", "NOTES.MD", "../up", "a/b/c/d/e/f", ".hidden", "a/.hidden", "bad|dir")) {
            assertTrue(badDir, MarkdownPath.normalizeDirectory(badDir).isFailure)
        }

        assertNull(MarkdownPath.normalizeFilterPath(null).getOrThrow())
        assertNull(MarkdownPath.normalizeFilterPath("  ./ ").getOrThrow())
        assertEquals("projects", MarkdownPath.normalizeFilterPath("projects/").getOrThrow())
    }

    @Test
    fun `MarkdownTools handles replace_all, delete_file, literal grep fallback, empty files and disabled categories`() = runTest {
        val vault = InMemoryVault()
        val mdTools = MarkdownTools(vault)

        // Disabled tool categories are refused by SessionToolExecutor even if a model emits <tool_call>.
        val disabledExecutor = SessionToolExecutor(ModelTools(markdownFiles = false, wikipedia = false), mdTools, null)
        assertTrue(disabledExecutor.execute(ToolCall("list_files", emptyMap())).isError)
        assertTrue(disabledExecutor.execute(ToolCall("wiki_search", mapOf("query" to "Test"))).isError)

        val executor = SessionToolExecutor(ModelTools(markdownFiles = true, wikipedia = false), mdTools, null)
        assertFalse(executor.execute(ToolCall("write_file", mapOf("path" to "empty.md", "content" to ""))).isError)
        assertEquals("File: empty.md (empty)", executor.execute(ToolCall("read_file", mapOf("path" to "empty.md"))).output)

        assertFalse(
            executor.execute(
                ToolCall("write_file", mapOf("path" to "repeat.md", "content" to "item [alpha]\nitem [alpha]\nother line")),
            ).isError,
        )
        assertTrue("offset past EOF explains line count", "past end of file" in executor.execute(ToolCall("read_file", mapOf("path" to "repeat.md", "offset" to "10"))).output)

        // Non-unique old_string fails unless replace_all=true.
        val nonUnique = executor.execute(
            ToolCall("edit_file", mapOf("path" to "repeat.md", "old_string" to "item [alpha]", "new_string" to "item [beta]")),
        )
        assertTrue(nonUnique.isError)
        assertTrue("replace_all=true" in nonUnique.output)

        val replacedAll = executor.execute(
            ToolCall("edit_file", mapOf("path" to "repeat.md", "old_string" to "item [alpha]", "new_string" to "item [beta]", "replace_all" to "true")),
        )
        assertFalse(replacedAll.isError)
        assertTrue("2 replacements" in replacedAll.output)

        // Invalid regex pattern '[beta' falls back cleanly to literal search, restricted to repeat.md.
        val literalGrep = executor.execute(
            ToolCall("grep_files", mapOf("pattern" to "[beta", "path" to "repeat.md")),
        )
        assertFalse(literalGrep.isError)
        assertTrue("repeat.md:1: item [beta]" in literalGrep.output)
        assertTrue("repeat.md:2: item [beta]" in literalGrep.output)

        assertFalse(executor.execute(ToolCall("delete_file", mapOf("path" to "empty.md"))).isError)
        assertTrue("deleting again reports missing file", executor.execute(ToolCall("delete_file", mapOf("path" to "empty.md"))).isError)
    }

    @Test
    fun `SessionToolExecutor gates calculate behind calculator switch and renders calculator system rule`() = runTest {
        val vault = InMemoryVault()
        val mdTools = MarkdownTools(vault)

        val calcOff = SessionToolExecutor(ModelTools(markdownFiles = true, wikipedia = false, calculator = false), mdTools, null)
        assertTrue(calcOff.definitions.none { it.name == CalculatorTools.CALCULATE })
        val refused = calcOff.execute(ToolCall(CalculatorTools.CALCULATE, mapOf("expression" to "2 + 2")))
        assertTrue(refused.isError)
        assertTrue("not available" in refused.output)

        val calcOnly = SessionToolExecutor(ModelTools(calculator = true), mdTools, null)
        assertEquals(listOf(CalculatorTools.CALCULATE), calcOnly.definitions.map { it.name })
        assertTrue(checkNotNull(calcOnly.extraSystemText).contains("Calculator is enabled"))
        val computed = calcOnly.execute(ToolCall(CalculatorTools.CALCULATE, mapOf("expression" to "subtotal = 19.95 * 3\nsubtotal * 1.08")))
        assertFalse(computed.isError)
        assertEquals("64.638", computed.output)
        assertTrue(computed.summary.contains("64.638"))
    }
}
