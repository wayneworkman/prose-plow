package us.theworkmans.proseplow.chat

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import us.theworkmans.proseplow.SessionFixture
import us.theworkmans.proseplow.background.AnswerEvents
import us.theworkmans.proseplow.close
import us.theworkmans.proseplow.core.chat.MessageStatus
import us.theworkmans.proseplow.core.chat.Role
import us.theworkmans.proseplow.core.chat.WikiSource
import us.theworkmans.proseplow.core.model.ModelCatalog
import us.theworkmans.proseplow.core.prompt.PromptRole
import us.theworkmans.proseplow.core.tools.ModelTools
import us.theworkmans.proseplow.core.tools.QwenToolFormat
import us.theworkmans.proseplow.core.wikipedia.WikipediaTransport
import us.theworkmans.proseplow.network.WikipediaHttpClient
import us.theworkmans.proseplow.openSession
import us.theworkmans.proseplow.settings.SettingsViewModel
import java.io.ByteArrayInputStream
import java.io.IOException

/**
 * End-to-end tests of per-model tool settings, multi-step tool execution, shared Markdown vault
 * access across models, mid-chat switching to a model without tools, and Wikipedia HTTP bounds.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ToolChatTest {

    @get:Rule
    val temp = TemporaryFolder()

    private val qwen = ModelCatalog.QWEN35_0_8B
    private val boris = ModelCatalog.BORIS_2_INSTRUCT

    @Test
    fun toolsDefaultToOffAndPersistPerModelWithoutBeingResetByRestoreDefaults() = runTest {
        val app = SessionFixture(temp.root, testScheduler)
        var session = app.open()
        runCurrent()
        var settingsVm = SettingsViewModel(session.settings, session.models)

        assertFalse(settingsVm.markdownFilesEnabled(qwen, settingsVm.stored.value))
        assertFalse(settingsVm.wikipediaEnabled(qwen, settingsVm.stored.value))
        assertFalse(settingsVm.markdownFilesEnabled(boris, settingsVm.stored.value))

        // Non-tool models ignore tool toggle attempts.
        settingsVm.onMarkdownFilesChange(boris.id, true)
        settingsVm.onWikipediaChange(boris.id, true)
        assertEquals(ModelTools(), session.settings.settings.value.tools(boris.id))

        // While off, no tool definitions are sent in extraSystemText and <tool_call> is not executed.
        val chatId = session.openSession.id
        app.engine.enqueueReply(
            listOf("<tool_call>\n<function=list_files>\n</function>\n</tool_call>"),
        )
        session.chat.send(chatId, "List files")
        runCurrent()
        assertNull(app.engine.requests.single().extraSystemText)
        assertEquals(2, session.openSession.messages.size)
        assertTrue(session.openSession.messages.none { it.role == Role.TOOL })

        // Turn on both tools for Qwen, set temperature, then restore defaults: tools stay on.
        settingsVm.onMarkdownFilesChange(qwen.id, true)
        settingsVm.onWikipediaChange(qwen.id, true)
        settingsVm.onTemperatureChange(qwen.id, "0.5")
        settingsVm.restoreDefaults(qwen.id)
        assertEquals("", settingsVm.temperature(qwen.id))
        assertEquals(ModelTools(markdownFiles = true, wikipedia = true), session.settings.settings.value.tools(qwen.id))

        session.close()
        assertFalse(app.diskContains("markdownFiles"))

        session = app.open()
        settingsVm = SettingsViewModel(session.settings, session.models)
        assertTrue(settingsVm.markdownFilesEnabled(qwen, settingsVm.stored.value))
        assertTrue(settingsVm.wikipediaEnabled(qwen, settingsVm.stored.value))
        session.close()
    }

    @Test
    fun multiRoundMarkdownAndWikipediaToolsRunAndShareVaultAcrossToolModels() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val secondToolModel = qwen.copy(id = "qwen-second", displayName = "Qwen Second", supportsTools = true)
            val app = SessionFixture(temp.root, testScheduler).apply {
                models = listOf(qwen, secondToolModel, boris)
                wikipediaTransport = WikipediaTransport { params ->
                    when {
                        params["list"] == "search" -> """
                            {"query":{"search":[{"title":"Ada Lovelace","snippet":"English mathematician and writer"}]}}
                        """.trimIndent()
                        params["action"] == "parse" -> """
                            {"parse":{"title":"Ada Lovelace","pageid":1,"text":"<div class=\"mw-parser-output\"><p><b>Ada Lovelace</b> worked on Charles Babbage's Analytical Engine.</p><h2>Work</h2><p>She wrote the first published algorithm.</p></div>"}}
                        """.trimIndent()
                        else -> throw IOException("Unexpected params: $params")
                    }
                }
            }
            var repliesFinished = 0
            val events = object : AnswerEvents {
                override fun onWriting(writing: Boolean) {}
                override fun onReplyFinished() {
                    repliesFinished++
                }
            }
            val session = app.open(answerEvents = events)
            runCurrent()
            val settingsVm = SettingsViewModel(session.settings, session.models)
            settingsVm.onMarkdownFilesChange(qwen.id, true)
            settingsVm.onWikipediaChange(qwen.id, true)
            settingsVm.onMarkdownFilesChange(secondToolModel.id, true)

            val chatVm = ChatViewModel(session.chat, session.settings, session.writeFailure, session::writeFailureShown)
            runCurrent()
            assertTrue("ChatUiState reports Wikipedia active for Qwen", chatVm.state.value.wikipediaOn)
            val chatId = session.openSession.id

            // Round 1: read Wikipedia and write a note.
            app.engine.enqueueReply(
                listOf(
                    "<tool_call>\n<function=wiki_read>\n<parameter=title>\nAda Lovelace\n</parameter>\n<parameter=section>\nWork\n</parameter>\n</function>\n</tool_call>\n" +
                        "<tool_call>\n<function=write_file>\n<parameter=path>\nresearch/ada.md\n</parameter>\n<parameter=content>\n# Ada Lovelace\nWrote the first published algorithm.\n</parameter>\n</function>\n</tool_call>",
                ),
            )
            // Round 2: final user-visible answer after inspecting both tool results.
            app.engine.enqueueReply(
                listOf("Saved summary of Ada Lovelace to `research/ada.md`."),
            )

            session.chat.send(chatId, "Look up Ada Lovelace and save a note.")
            runCurrent()

            assertEquals("onReplyFinished fires once at the end of the multi-round turn", 1, repliesFinished)
            assertEquals(2, app.engine.requests.size)
            val firstReq = app.engine.requests[0]
            assertTrue(firstReq.extraSystemText!!.contains("# Tools"))
            assertTrue(firstReq.extraSystemText!!.contains("\"write_file\""))
            assertTrue(firstReq.extraSystemText!!.contains("\"wiki_read\""))

            val secondReq = app.engine.requests[1]
            assertEquals(
                listOf(PromptRole.USER, PromptRole.ASSISTANT, PromptRole.TOOL, PromptRole.TOOL),
                secondReq.messages.map { it.role },
            )
            assertTrue(secondReq.messages[2].content.contains("first published algorithm"))
            assertTrue(secondReq.messages[3].content.contains("Wrote 'research/ada.md'"))

            // Stored chat contains USER, ASSISTANT (tool calls), TOOL, TOOL, ASSISTANT (final).
            val storedMessages = session.openSession.messages
            assertEquals(
                listOf(Role.USER, Role.ASSISTANT, Role.TOOL, Role.TOOL, Role.ASSISTANT),
                storedMessages.map { it.role },
            )
            assertEquals("", QwenToolFormat.visibleText(storedMessages[1].text, streaming = storedMessages[1].status == MessageStatus.STREAMING))
            assertEquals("Saved summary of Ada Lovelace to `research/ada.md`.", storedMessages.last().text)
            assertEquals(
                listOf(WikiSource("Ada Lovelace", "https://en.wikipedia.org/wiki/Ada_Lovelace")),
                storedMessages.last().sources,
            )

            // Downstream follow-up on Qwen: citing <sources>Ada Lovelace</sources> attaches the verified URL and hides the tag.
            app.engine.enqueueReply(
                listOf("She wrote the first published algorithm.\n<sources>Ada Lovelace | Fake Page</sources>"),
            )
            session.chat.send(chatId, "What did she write?")
            runCurrent()
            val followUpReply = session.openSession.messages.last()
            assertEquals("She wrote the first published algorithm.", QwenToolFormat.visibleText(followUpReply.text))
            assertEquals(
                listOf(WikiSource("Ada Lovelace", "https://en.wikipedia.org/wiki/Ada_Lovelace")),
                followUpReply.sources,
            )
            val transcript = checkNotNull(ModelText.copiedConversation(session.openSession))
            assertTrue(transcript.startsWith("user:\nLook up Ada Lovelace and save a note.\n\ntool:\nwiki_read(title=\"Ada Lovelace\", section=\"Work\")"))
            assertTrue(transcript.contains("assistant:\nSaved summary of Ada Lovelace to `research/ada.md`.\n\nSources:\n- Ada Lovelace: https://en.wikipedia.org/wiki/Ada_Lovelace"))
            assertTrue(transcript.endsWith("assistant:\nShe wrote the first published algorithm.\n\nSources:\n- Ada Lovelace: https://en.wikipedia.org/wiki/Ada_Lovelace"))
            assertFalse(transcript.contains("<sources>"))

            // Switch to the second tool-capable model: it shares the encrypted Markdown vault, and Wikipedia is off for it.
            session.chat.selectModel(chatId, secondToolModel.id)
            runCurrent()
            assertFalse("Wikipedia is per-model and off for secondToolModel", chatVm.state.value.wikipediaOn)
            app.engine.enqueueReply(
                listOf("<tool_call>\n<function=read_file>\n<parameter=path>\nresearch/ada.md\n</parameter>\n</function>\n</tool_call>"),
            )
            app.engine.enqueueReply(
                listOf("Read back the shared note about Ada Lovelace."),
            )
            session.chat.send(chatId, "Read the note.")
            runCurrent()
            assertEquals("Read back the shared note about Ada Lovelace.", session.openSession.messages.last().text)
            assertTrue(app.engine.requests.last().messages.any { it.role == PromptRole.TOOL && it.content.contains("1: # Ada Lovelace") })

            // Switch to Boris-2 (does not support tools): tool history and <tool_call> markup are stripped from its prompt.
            session.chat.selectModel(chatId, boris.id)
            runCurrent()
            app.engine.enqueueReply(listOf("Plain answer without tools."))
            session.chat.send(chatId, "Summarise so far.")
            runCurrent()
            val borisRequest = app.engine.requests.last()
            assertNull(borisRequest.extraSystemText)
            assertTrue(borisRequest.messages.none { it.role == PromptRole.TOOL })
            assertTrue(borisRequest.messages.none { it.content.contains("<tool_call>") })
            assertTrue(borisRequest.messages.none { it.content.contains("<sources>") })

            advanceTimeBy(1_000)
            runCurrent()
            assertFalse("vault contents never appear in cleartext on disk", app.diskContains("Ada Lovelace"))
            session.close()
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun wikipediaSwitchPromptsForOptionalEmailAndPersistsEncryptedHistory() = runTest {
        val app = SessionFixture(temp.root, testScheduler)
        var session = app.open()
        runCurrent()
        var settingsVm = SettingsViewModel(session.settings, session.models)

        // First switch-on with no active email opens the optional contact-email prompt.
        settingsVm.onWikipediaSwitchTap(qwen.id, true)
        assertEquals(SettingsViewModel.WikipediaEmailPrompt.Enabling(qwen.id), settingsVm.wikipediaEmailPrompt.value)
        assertFalse("Wikipedia stays off until confirmed", settingsVm.wikipediaEnabled(qwen, settingsVm.stored.value))

        // Invalid email is rejected.
        assertFalse(settingsVm.saveWikipediaEmailAndEnable(qwen.id, "invalid-email"))
        assertNotNull(settingsVm.wikipediaEmailPrompt.value)

        // Valid email saves both active email and history, enables Wikipedia, and closes prompt.
        assertTrue(settingsVm.saveWikipediaEmailAndEnable(qwen.id, "reader@example.org"))
        assertNull(settingsVm.wikipediaEmailPrompt.value)
        assertTrue(settingsVm.wikipediaEnabled(qwen, settingsVm.stored.value))
        assertEquals("reader@example.org", session.wikipediaContactEmail())
        assertEquals(listOf("reader@example.org"), settingsVm.stored.value.wikipediaEmailHistory)
        assertFalse("AppSettings.toString never leaks email address", settingsVm.stored.value.toString().contains("reader@example.org"))

        // Add a second email, then clear active email: history retains both in MRU order for dropdown reuse.
        settingsVm.openWikipediaEmailEditor()
        assertTrue(settingsVm.saveWikipediaEmail("second@example.org"))
        assertEquals(listOf("second@example.org", "reader@example.org"), settingsVm.stored.value.wikipediaEmailHistory)

        settingsVm.openWikipediaEmailEditor()
        settingsVm.clearWikipediaEmail()
        assertNull(session.wikipediaContactEmail())
        assertEquals(listOf("second@example.org", "reader@example.org"), settingsVm.stored.value.wikipediaEmailHistory)

        // Turning off and tapping on again with cleared email prompts again, and "Enable without email" works.
        settingsVm.onWikipediaSwitchTap(qwen.id, false)
        assertFalse(settingsVm.wikipediaEnabled(qwen, settingsVm.stored.value))
        settingsVm.onWikipediaSwitchTap(qwen.id, true)
        assertEquals(SettingsViewModel.WikipediaEmailPrompt.Enabling(qwen.id), settingsVm.wikipediaEmailPrompt.value)
        settingsVm.enableWikipediaWithoutEmail(qwen.id)
        assertTrue(settingsVm.wikipediaEnabled(qwen, settingsVm.stored.value))
        assertNull(session.wikipediaContactEmail())

        session.close()
        assertFalse("email history never stored in cleartext on disk", app.diskContains("reader@example.org"))

        session = app.open()
        settingsVm = SettingsViewModel(session.settings, session.models)
        assertEquals(listOf("second@example.org", "reader@example.org"), settingsVm.stored.value.wikipediaEmailHistory)
        session.close()
    }

    @Test
    fun wikipediaHttpClientConfinesUriAndCapsResponseSize() {
        val uri = WikipediaHttpClient.buildApiUri(
            linkedMapOf("action" to "query", "srsearch" to "C++ & Rust"),
        )
        assertEquals("https", uri.scheme)
        assertEquals("en.wikipedia.org", uri.host)
        assertEquals("/w/api.php", uri.rawPath)
        assertEquals("action=query&srsearch=C%2B%2B%20%26%20Rust", uri.rawQuery)

        val withinCap = ByteArrayInputStream("hello".toByteArray(Charsets.UTF_8))
        assertEquals("hello", WikipediaHttpClient.readBoundedUtf8(withinCap, maxBytes = 5))

        val overCap = ByteArrayInputStream("hello!".toByteArray(Charsets.UTF_8))
        assertThrows(IOException::class.java) {
            WikipediaHttpClient.readBoundedUtf8(overCap, maxBytes = 5)
        }

        // Empty query map produces bare endpoint; Unicode and '#'/'=' are percent-encoded safely.
        val bare = WikipediaHttpClient.buildApiUri(emptyMap())
        assertEquals("https://en.wikipedia.org/w/api.php", bare.toString())
        val special = WikipediaHttpClient.buildApiUri(linkedMapOf("page" to "\u0141\u00F3d\u017A#Section=1"))
        assertEquals("en.wikipedia.org", special.host)
        assertEquals("/w/api.php", special.rawPath)
        assertNull("fragment injection is impossible because '#' is percent-encoded", special.rawFragment)
        assertTrue(special.rawQuery.contains("%23Section%3D1"))

        // Multi-chunk UTF-8 stream (> 8 KiB buffer) reads cleanly within cap and aborts immediately past cap.
        val multiChunkText = "Wikipedia chunk line \u2014 \u017C\u00F3\u0142w.\n".repeat(700)
        val multiBytes = multiChunkText.toByteArray(Charsets.UTF_8)
        assertTrue(multiBytes.size > 16 * 1024)
        assertEquals(
            multiChunkText,
            WikipediaHttpClient.readBoundedUtf8(ByteArrayInputStream(multiBytes), maxBytes = multiBytes.size),
        )
        assertThrows(IOException::class.java) {
            WikipediaHttpClient.readBoundedUtf8(ByteArrayInputStream(multiBytes), maxBytes = multiBytes.size - 1)
        }
    }
}
