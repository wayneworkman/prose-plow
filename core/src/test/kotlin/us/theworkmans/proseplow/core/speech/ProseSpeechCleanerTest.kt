package us.theworkmans.proseplow.core.speech

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProseSpeechCleanerTest {

    @Test
    fun `hidden think tool and source blocks are stripped before speech cleaning`() {
        val raw = """
            <think>Let me check the notes first.</think>
            <tool_call>{"name":"read_file","arguments":{"path":"notes.md"}}</tool_call>
            <tool_response>{"content":"Project ships in 2026."}</tool_response>
            Here is the summary you asked for.
            <sources>1. notes.md</sources>
        """.trimIndent()

        assertTrue(ProseSpeechCleaner.hasSpeakableProse(raw))
        assertEquals(listOf("Here is the summary you asked for."), ProseSpeechCleaner.segmentSentences(raw))

        val thinkOnly = "<think>Still reasoning without visible prose"
        assertFalse(ProseSpeechCleaner.hasSpeakableProse(thinkOnly))
        assertEquals(emptyList<String>(), ProseSpeechCleaner.segmentSentences(thinkOnly))
    }

    @Test
    fun `implicit qwen thinking mentioning sources or tool_call tags never leaks reasoning or drops visible answer`() {
        val implicitThink =
            "I should check whether I need a <sources> tag or a <tool_call> block before replying.\n" +
                "</think>\n" +
                "The final visible answer is ready."

        assertTrue(ProseSpeechCleaner.hasSpeakableProse(implicitThink))
        assertEquals(
            listOf("The final visible answer is ready."),
            ProseSpeechCleaner.segmentSentences(implicitThink),
        )
    }

    @Test
    fun `markdown headings emphasis links citations bullets code fences and bare urls are cleaned`() {
        val markdown = """
            ## Release Plan

            - Read the **offline** [architecture guide](https://example.com/docs/arch) and [Design Note][1].
            - Also check [Rust](https://en.wikipedia.org/wiki/Rust_(programming_language))!
            - Run `prose_plow` locally without https://example.com/telemetry!

            ```kotlin
            val secretCodeOnly = 42
            ```

            ~~~bash
            echo "skipped tilde fence"
            ~~~

            [1]: md://Design%20Note.md
        """.trimIndent()

        val cleaned = ProseSpeechCleaner.cleanToSpokenEnglish(markdown)
        assertFalse("URL should not be spoken: $cleaned", "https" in cleaned || "example.com" in cleaned || "wikipedia" in cleaned)
        assertFalse("Markdown syntax should not remain: $cleaned", "##" in cleaned || "**" in cleaned || "```" in cleaned || "[1]" in cleaned)
        assertFalse("Fenced code block body should be skipped: $cleaned", "secretCodeOnly" in cleaned || "forty two" in cleaned || "skipped tilde" in cleaned)
        assertTrue("Heading should end cleanly: $cleaned", "Release Plan." in cleaned)
        assertTrue("Link labels and citations should remain: $cleaned", "architecture guide" in cleaned && "Design Note" in cleaned && "Rust" in cleaned)
        assertTrue("Inline code identifiers should remain spoken: $cleaned", "prose plow" in cleaned)

        val codeFenceOnly = "```python\ndef compute():\n    return 42\n```"
        assertFalse(ProseSpeechCleaner.hasSpeakableProse(codeFenceOnly))
        assertEquals(emptyList<String>(), ProseSpeechCleaner.segmentSentences(codeFenceOnly))
    }

    @Test
    fun `abbreviations numbers years ordinals currencies decimals and percentages expand to spoken words`() {
        val raw = "In 2026, Dr. Smith and Mrs. Jones placed 1st and 21st, saving $19.95 (45%) vs. $1,234 at 3.14 ms, e.g. No. 7."
        val cleaned = ProseSpeechCleaner.cleanToSpokenEnglish(raw)

        assertTrue(cleaned, "twenty twenty six" in cleaned)
        assertTrue(cleaned, "Doctor Smith" in cleaned)
        assertTrue(cleaned, "Missus Jones" in cleaned)
        assertTrue(cleaned, "first and twenty first" in cleaned)
        assertTrue(cleaned, "nineteen dollars and ninety five cents" in cleaned)
        assertTrue(cleaned, "forty five percent" in cleaned)
        assertTrue(cleaned, "versus" in cleaned)
        assertTrue(cleaned, "one thousand two hundred thirty four dollars" in cleaned)
        assertTrue(cleaned, "three point one four" in cleaned)
        assertTrue(cleaned, "for example" in cleaned)
        assertTrue(cleaned, "number seven" in cleaned)
    }

    @Test
    fun `long clauses are segmented within the target character budget`() {
        val longSentence = buildString {
            repeat(12) { idx ->
                if (idx > 0) append(", ")
                append("clause number ${idx + 1} explains how offline speech synthesis stays private on the phone")
            }
            append('.')
        }
        val chunks = ProseSpeechCleaner.segmentSentences(longSentence, maxChunkChars = 160)
        assertTrue("expected multiple chunks, got ${chunks.size}", chunks.size >= 5)
        for (chunk in chunks) {
            assertTrue("chunk exceeded 160 chars (${chunk.length}): $chunk", chunk.length <= 160)
        }
    }

    @Test
    fun `50 KB adversarial markdown link table quote rule and number inputs run linearly without stack overflow`() {
        val adversarialInputs = listOf(
            "|" + " --- |".repeat(8_500),
            "- ".repeat(25_000) + "x",
            "> ".repeat(25_000) + "quoted reply.",
            "See [x](" + "a(b)".repeat(12_000),
            "1" + ",234".repeat(12_500) + "x",
            "`".repeat(10_000) + "a".repeat(40_000),
            "*".repeat(10_000) + "b".repeat(40_000),
        )
        val t0 = System.nanoTime()
        for (input in adversarialInputs) {
            val speakable = ProseSpeechCleaner.hasSpeakableProse(input)
            val segments = ProseSpeechCleaner.segmentSentences(input)
            assertEquals(speakable, segments.isNotEmpty())
        }
        val elapsedMs = (System.nanoTime() - t0) / 1_000_000L
        assertTrue("expected linear O(N) cleaning under 1000 ms across 350 KB total, took ${elapsedMs} ms", elapsedMs < 1_000L)
    }
}
