package us.theworkmans.proseplow.core.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import us.theworkmans.proseplow.core.engine.FinishReason
import us.theworkmans.proseplow.core.model.ModelCatalog

class ConversationTranscriptTest {

    @Test
    fun emptyOrBlankStreamingSessionProducesNull() {
        val empty = ChatSession(id = "c1", createdAtMillis = 0L, modelId = ModelCatalog.QWEN35_0_8B.id)
        assertNull(ConversationTranscript.format(empty))

        val blankStreaming = empty.copy(
            messages = listOf(
                ChatMessage(
                    id = "m1",
                    role = Role.ASSISTANT,
                    text = "<tool_c",
                    status = MessageStatus.STREAMING,
                    modelId = ModelCatalog.QWEN35_0_8B.id,
                ),
            ),
        )
        assertNull(ConversationTranscript.format(blankStreaming))
    }

    @Test
    fun plainConversationFormatsUserAndAssistantTurns() {
        val session = ChatSession(
            id = "c1",
            createdAtMillis = 0L,
            modelId = ModelCatalog.QWEN35_0_8B.id,
            messages = listOf(
                ChatMessage(id = "u1", role = Role.USER, text = "What is the capital of Australia?"),
                ChatMessage(
                    id = "a1",
                    role = Role.ASSISTANT,
                    text = "  The capital of Australia is Canberra.\n",
                    status = MessageStatus.COMPLETE,
                    finishReason = FinishReason.END_OF_TURN,
                    modelId = ModelCatalog.QWEN35_0_8B.id,
                ),
                ChatMessage(id = "u2", role = Role.USER, text = "And New Zealand?"),
                ChatMessage(
                    id = "a2",
                    role = Role.ASSISTANT,
                    text = "Wellington.",
                    status = MessageStatus.COMPLETE,
                    finishReason = FinishReason.END_OF_TURN,
                    modelId = ModelCatalog.QWEN35_0_8B.id,
                ),
            ),
        )
        assertEquals(
            """
            user:
            What is the capital of Australia?

            assistant:
            The capital of Australia is Canberra.

            user:
            And New Zealand?

            assistant:
            Wellington.
            """.trimIndent(),
            ConversationTranscript.format(session),
        )
    }

    @Test
    fun toolStepsAreCompactAndSourcesAppearUnderAssistant() {
        val session = ChatSession(
            id = "c1",
            createdAtMillis = 0L,
            modelId = ModelCatalog.QWEN35_0_8B.id,
            messages = listOf(
                ChatMessage(
                    id = "u1",
                    role = Role.USER,
                    text = "Find me a good Wikipedia article about life in Poland during WWII.",
                ),
                ChatMessage(
                    id = "a1",
                    role = Role.ASSISTANT,
                    text = "<tool_call>\n<function=wiki_search>\n<parameter=query>\nPoland World War II\n</parameter>\n</function>\n</tool_call>",
                    status = MessageStatus.COMPLETE,
                    finishReason = FinishReason.END_OF_TURN,
                    modelId = ModelCatalog.QWEN35_0_8B.id,
                ),
                ChatMessage(
                    id = "t1",
                    role = Role.TOOL,
                    text = "1. History of Poland (1939-1945) ... 4 KB search snippet ...",
                    toolName = "wiki_search",
                    toolSummary = "Searched Wikipedia for \"Poland World War II\" (5 results)",
                ),
                ChatMessage(
                    id = "a2",
                    role = Role.ASSISTANT,
                    text = "<tool_call>\n<function=wiki_read>\n<parameter=title>\nHistory of Poland (1939-1945)\n</parameter>\n</function>\n</tool_call>",
                    status = MessageStatus.COMPLETE,
                    finishReason = FinishReason.END_OF_TURN,
                    modelId = ModelCatalog.QWEN35_0_8B.id,
                ),
                ChatMessage(
                    id = "t2",
                    role = Role.TOOL,
                    text = "# History of Poland (1939-1945)\n" + "Very long article text. ".repeat(400),
                    toolName = "wiki_read",
                    toolSummary = "Read Wikipedia article \"History of Poland (1939-1945)\"",
                ),
                ChatMessage(
                    id = "a3",
                    role = Role.ASSISTANT,
                    text = "A good starting point is **History of Poland (1939-1945)**.\n<sources>History of Poland (1939-1945)</sources>",
                    status = MessageStatus.COMPLETE,
                    finishReason = FinishReason.END_OF_TURN,
                    modelId = ModelCatalog.QWEN35_0_8B.id,
                    sources = listOf(
                        WikiSource(
                            title = "History of Poland (1939-1945)",
                            url = "https://en.wikipedia.org/wiki/History_of_Poland_(1939-1945)",
                        ),
                    ),
                ),
            ),
        )

        val formatted = ConversationTranscript.format(session)
        assertEquals(
            """
            user:
            Find me a good Wikipedia article about life in Poland during WWII.

            tool:
            wiki_search(query="Poland World War II")
            Searched Wikipedia for "Poland World War II" (5 results)

            tool:
            wiki_read(title="History of Poland (1939-1945)")
            Read Wikipedia article "History of Poland (1939-1945)"

            assistant:
            A good starting point is **History of Poland (1939-1945)**.

            Sources:
            - History of Poland (1939-1945): https://en.wikipedia.org/wiki/History_of_Poland_(1939-1945)
            """.trimIndent(),
            formatted,
        )
    }

    @Test
    fun multilineAndLongToolArgumentsAreShortenedWithoutRawDump() {
        val longBody = "# Notes\n" + "Line of text in markdown file.\n".repeat(20)
        val session = ChatSession(
            id = "c1",
            createdAtMillis = 0L,
            modelId = ModelCatalog.QWEN35_0_8B.id,
            messages = listOf(
                ChatMessage(id = "u1", role = Role.USER, text = "Save notes"),
                ChatMessage(
                    id = "a1",
                    role = Role.ASSISTANT,
                    text = "Saving your file now.\n<tool_call>\n<function=write_file>\n<parameter=path>\nnotes.md\n</parameter>\n<parameter=content>\n$longBody\n</parameter>\n</function>\n</tool_call>",
                    status = MessageStatus.COMPLETE,
                    finishReason = FinishReason.END_OF_TURN,
                    modelId = ModelCatalog.QWEN35_0_8B.id,
                ),
                ChatMessage(
                    id = "t1",
                    role = Role.TOOL,
                    text = "Wrote notes.md (608 bytes).",
                    toolName = "write_file",
                    toolSummary = "Wrote notes.md",
                ),
            ),
        )
        val formatted = checkNotNull(ConversationTranscript.format(session))
        assertTrue(formatted.contains("assistant:\nSaving your file now.\n\ntool:\nwrite_file(path=\"notes.md\", content=\"# Notes\\nLine of text in markdown file.\\n"))
        assertTrue(formatted.contains("...\")\nWrote notes.md"))
        assertTrue("raw multiline dump is omitted", formatted.length < 300)
    }

    @Test
    fun completionModelPreservesExactLeadingAndTrailingWhitespace() {
        val session = ChatSession(
            id = "c1",
            createdAtMillis = 0L,
            modelId = ModelCatalog.SHARD_2.id,
            messages = listOf(
                ChatMessage(id = "u1", role = Role.USER, text = "Once upon a "),
                ChatMessage(
                    id = "a1",
                    role = Role.ASSISTANT,
                    text = " time there was ",
                    status = MessageStatus.COMPLETE,
                    finishReason = FinishReason.LENGTH,
                    modelId = ModelCatalog.SHARD_2.id,
                ),
            ),
        )
        assertEquals(
            "user:\nOnce upon a \n\nassistant:\n time there was ",
            ConversationTranscript.format(session),
        )
    }

    @Test
    fun streamingReplyIncludesVisibleProseAndHidesIncompleteToolOrSourcesMarkup() {
        val streamingWithPartialTool = ChatSession(
            id = "c1",
            createdAtMillis = 0L,
            modelId = ModelCatalog.QWEN35_0_8B.id,
            messages = listOf(
                ChatMessage(id = "u1", role = Role.USER, text = "Check my notes"),
                ChatMessage(
                    id = "a1",
                    role = Role.ASSISTANT,
                    text = "Looking through your vault now...\n<tool_ca",
                    status = MessageStatus.STREAMING,
                    modelId = ModelCatalog.QWEN35_0_8B.id,
                ),
            ),
        )
        assertEquals(
            "user:\nCheck my notes\n\nassistant:\nLooking through your vault now...",
            ConversationTranscript.format(streamingWithPartialTool),
        )

        val streamingWithPartialSources = streamingWithPartialTool.copy(
            messages = listOf(
                ChatMessage(id = "u1", role = Role.USER, text = "Summarise"),
                ChatMessage(
                    id = "a1",
                    role = Role.ASSISTANT,
                    text = "Here is the summary.\n<sourc",
                    status = MessageStatus.STREAMING,
                    modelId = ModelCatalog.QWEN35_0_8B.id,
                ),
            ),
        )
        assertEquals(
            "user:\nSummarise\n\nassistant:\nHere is the summary.",
            ConversationTranscript.format(streamingWithPartialSources),
        )
    }

    @Test
    fun stoppedToolCallsFlushInOrderAndFallbackSummariesApply() {
        val session = ChatSession(
            id = "c1",
            createdAtMillis = 0L,
            modelId = ModelCatalog.QWEN35_0_8B.id,
            messages = listOf(
                ChatMessage(id = "u1", role = Role.USER, text = "Run two tools"),
                ChatMessage(
                    id = "a1",
                    role = Role.ASSISTANT,
                    text = "<tool_call>\n<function=list_files>\n</function>\n</tool_call>\n" +
                        "<tool_call>\n<function=read_file>\n<parameter=path>\ntodo.md\n</parameter>\n</function>\n</tool_call>",
                    status = MessageStatus.STOPPED,
                    modelId = ModelCatalog.QWEN35_0_8B.id,
                ),
                ChatMessage(
                    id = "t1",
                    role = Role.TOOL,
                    text = "Files (1): todo.md",
                    toolName = "list_files",
                    toolSummary = null,
                ),
                ChatMessage(id = "u2", role = Role.USER, text = "Orphan tool check"),
                ChatMessage(
                    id = "t2",
                    role = Role.TOOL,
                    text = "raw output",
                    toolName = null,
                    toolSummary = null,
                ),
            ),
        )
        assertEquals(
            """
            user:
            Run two tools

            tool:
            list_files()
            list_files

            tool:
            read_file(path="todo.md")

            user:
            Orphan tool check

            tool:
            Custom tool output
            """.trimIndent(),
            ConversationTranscript.format(session, defaultToolSummary = "Custom tool output"),
        )
    }

    @Test
    fun assistantWithMultipleSourcesOrSourcesOnlyFormatsCleanly() {
        val sources = listOf(
            WikiSource("Ada Lovelace", "https://en.wikipedia.org/wiki/Ada_Lovelace"),
            WikiSource("Analytical Engine", "https://en.wikipedia.org/wiki/Analytical_Engine"),
        )
        val session = ChatSession(
            id = "c1",
            createdAtMillis = 0L,
            modelId = ModelCatalog.QWEN35_0_8B.id,
            messages = listOf(
                ChatMessage(id = "u1", role = Role.USER, text = "Sources only"),
                ChatMessage(
                    id = "a1",
                    role = Role.ASSISTANT,
                    text = "<sources>Ada Lovelace | Analytical Engine</sources>",
                    status = MessageStatus.COMPLETE,
                    finishReason = FinishReason.END_OF_TURN,
                    modelId = ModelCatalog.QWEN35_0_8B.id,
                    sources = sources,
                ),
            ),
        )
        assertEquals(
            """
            user:
            Sources only

            assistant:
            Sources:
            - Ada Lovelace: https://en.wikipedia.org/wiki/Ada_Lovelace
            - Analytical Engine: https://en.wikipedia.org/wiki/Analytical_Engine
            """.trimIndent(),
            ConversationTranscript.format(session),
        )
    }

    @Test
    fun argumentFormattingEscapesSpecialCharactersAndNeverSplitsSurrogatePairs() {
        val bookEmoji = "\uD83D\uDCD6" // U+1F4D6, 2 UTF-16 code units per codepoint
        val eightyOneCodePoints = "a".repeat(79) + bookEmoji + "Z"
        val call = us.theworkmans.proseplow.core.tools.ToolCall(
            name = "write_file",
            arguments = linkedMapOf(
                "escaped" to "quote\"back\\tab\tcrlf\r\ncr\rend",
                "unicode" to eightyOneCodePoints,
            ),
        )
        val rendered = ConversationTranscript.formatCall(call)
        assertEquals(
            "write_file(escaped=\"quote\\\"back\\\\tab\\tcrlf\\ncr\\nend\", unicode=\"${"a".repeat(79)}$bookEmoji...\")",
            rendered,
        )
        assertTrue("no unpaired UTF-16 surrogates in shortened preview", rendered.none { it.isSurrogate() && !rendered.contains(bookEmoji) })
    }
}
