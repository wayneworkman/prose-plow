package us.theworkmans.proseplow.chat

import kotlinx.coroutines.CompletableDeferred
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
import us.theworkmans.proseplow.core.brave.BraveSearchRequest
import us.theworkmans.proseplow.core.brave.BraveSearchTransport
import us.theworkmans.proseplow.core.chat.MessageStatus
import us.theworkmans.proseplow.core.chat.Role
import us.theworkmans.proseplow.core.chat.WikiSource
import us.theworkmans.proseplow.core.chat.ConversationTranscript
import us.theworkmans.proseplow.core.model.ModelCatalog
import us.theworkmans.proseplow.core.prompt.PromptRole
import us.theworkmans.proseplow.core.tools.CalculatorTools
import us.theworkmans.proseplow.core.tools.ModelTools
import us.theworkmans.proseplow.core.tools.QwenToolFormat
import us.theworkmans.proseplow.core.tools.ToolCall
import us.theworkmans.proseplow.core.tools.ToolDefinition
import us.theworkmans.proseplow.core.tools.ToolExecutor
import us.theworkmans.proseplow.core.tools.ToolResult
import us.theworkmans.proseplow.core.web.WebFetchApprovalRequest
import us.theworkmans.proseplow.core.web.WebFetchDecision
import us.theworkmans.proseplow.core.web.WebFetchPromptReason
import us.theworkmans.proseplow.core.web.WebFetchTransport
import us.theworkmans.proseplow.core.web.WebHopRequest
import us.theworkmans.proseplow.core.web.WebHopResponse
import us.theworkmans.proseplow.core.wikipedia.CertificateInspector
import us.theworkmans.proseplow.core.wikipedia.WikipediaEndpoint
import us.theworkmans.proseplow.core.wikipedia.WikipediaTransport
import us.theworkmans.proseplow.network.WikipediaHttpClient
import us.theworkmans.proseplow.openSession
import us.theworkmans.proseplow.settings.SettingsViewModel
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.security.KeyStore
import java.security.cert.X509Certificate
import kotlinx.coroutines.flow.MutableStateFlow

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
        assertFalse(settingsVm.calculatorEnabled(qwen, settingsVm.stored.value))
        assertFalse(settingsVm.markdownFilesEnabled(boris, settingsVm.stored.value))

        // Non-tool models ignore tool toggle attempts.
        settingsVm.onMarkdownFilesChange(boris.id, true)
        settingsVm.onWikipediaChange(boris.id, true)
        settingsVm.onCalculatorChange(boris.id, true)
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

        // Turn on all three tools for Qwen, set temperature, then restore defaults: tools stay on.
        settingsVm.onMarkdownFilesChange(qwen.id, true)
        settingsVm.onWikipediaChange(qwen.id, true)
        settingsVm.onCalculatorChange(qwen.id, true)
        settingsVm.onTemperatureChange(qwen.id, "0.5")
        settingsVm.restoreDefaults(qwen.id)
        assertEquals("", settingsVm.temperature(qwen.id))
        assertEquals(
            ModelTools(markdownFiles = true, wikipedia = true, calculator = true),
            session.settings.settings.value.tools(qwen.id),
        )

        session.close()
        assertFalse(app.diskContains("markdownFiles"))
        assertFalse(app.diskContains("calculator"))

        session = app.open()
        settingsVm = SettingsViewModel(session.settings, session.models)
        assertTrue(settingsVm.markdownFilesEnabled(qwen, settingsVm.stored.value))
        assertTrue(settingsVm.wikipediaEnabled(qwen, settingsVm.stored.value))
        assertTrue(settingsVm.calculatorEnabled(qwen, settingsVm.stored.value))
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

    @Test
    fun customWikipediaEndpointEvictsArticleCachePreservesPastMessageSourcesHidesEmailAndPersistsWithTrustedCerts() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            var parseFetches = 0
            var currentBodyText = "Public Wikipedia body."
            val app = SessionFixture(temp.root, testScheduler)
            app.wikipediaTransport = WikipediaTransport { params ->
                when (params["action"]) {
                    "parse" -> {
                        parseFetches++
                        """{"parse":{"title":"Alphabet","displaytitle":"Alphabet","revid":$parseFetches,"text":"<div class=\"mw-parser-output\"><p>$currentBodyText</p></div>"}}"""
                    }
                    else -> error("unexpected action: ${params["action"]}")
                }
            }

            var session = app.open()
            runCurrent()
            val settingsVm = SettingsViewModel(session.settings, session.models)
            assertTrue(settingsVm.saveWikipediaEmailAndEnable(qwen.id, "reader@example.org"))
            assertEquals("reader@example.org", session.wikipediaContactEmail())

            val chatVm = ChatViewModel(session.chat, session.settings, MutableStateFlow(null), {})
            runCurrent()
            assertEquals(WikipediaEndpoint.DEFAULT, chatVm.state.value.wikipediaEndpoint)

            val chatId = session.openSession.id
            if (session.openSession.modelId != qwen.id) {
                session.chat.selectModel(chatId, qwen.id)
                runCurrent()
            }

            // Turn 1 under default en.wikipedia.org: reads Alphabet and attaches https://en.wikipedia.org/wiki/Alphabet.
            app.engine.enqueueReply(
                listOf("<tool_call>\n<function=wiki_read>\n<parameter=title>\nAlphabet\n</parameter>\n</function>\n</tool_call>"),
            )
            app.engine.enqueueReply(listOf("From English Wikipedia."))
            session.chat.send(chatId, "Read Alphabet")
            runCurrent()
            assertEquals(1, parseFetches)
            val firstReply = session.openSession.messages.last { it.role == Role.ASSISTANT }
            assertEquals(listOf(WikiSource("Alphabet", "https://en.wikipedia.org/wiki/Alphabet")), firstReply.sources)

            // Switch to custom HTTPS endpoint: contact email is hidden from outbound requests,
            // ChatViewModel reflects the new endpoint, and in-memory WikipediaService cache is evicted.
            currentBodyText = "Self-hosted mirror body."
            settingsVm.onWikipediaEndpointChange("https://192.168.1.89:8443/wiki/Main_Page")
            runCurrent()
            assertEquals("https://192.168.1.89:8443", session.wikipediaEndpoint().baseUrl)
            assertEquals("https://192.168.1.89:8443", chatVm.state.value.wikipediaEndpoint.baseUrl)
            assertNull("contact email must never be sent to custom endpoints", session.wikipediaContactEmail())
            assertEquals("reader@example.org", session.settings.settings.value.wikipediaEmail)

            // Turn 2 reads the same title "Alphabet": cache was cleared so transport is queried again,
            // new reply gets 192.168.1.89:8443 source URL, and Turn 1 keeps its en.wikipedia.org source URL.
            app.engine.enqueueReply(
                listOf("<tool_call>\n<function=wiki_read>\n<parameter=title>\nAlphabet\n</parameter>\n</function>\n</tool_call>"),
            )
            app.engine.enqueueReply(listOf("From local mirror."))
            session.chat.send(chatId, "Read Alphabet again")
            runCurrent()
            assertEquals("endpoint change must evict cached articles", 2, parseFetches)
            val assistantReplies = session.openSession.messages.filter { it.role == Role.ASSISTANT && it.sources.isNotEmpty() }
            assertEquals(2, assistantReplies.size)
            assertEquals("https://en.wikipedia.org/wiki/Alphabet", assistantReplies[0].sources.single().url)
            assertEquals("https://192.168.1.89:8443/wiki/Alphabet", assistantReplies[1].sources.single().url)

            val transcript = ConversationTranscript.format(session.openSession).orEmpty()
            assertTrue("https://en.wikipedia.org/wiki/Alphabet" in transcript)
            assertTrue("https://192.168.1.89:8443/wiki/Alphabet" in transcript)

            // Pin a self-signed certificate in the session store, close, verify no plaintext on disk, and reopen.
            val ksFile = File(temp.root, "session-cert.p12")
            val javaHome = System.getProperty("java.home")
            val keytool = File(javaHome, "bin/keytool").takeIf { it.isFile }?.absolutePath ?: "keytool"
            val proc = ProcessBuilder(
                keytool, "-genkeypair", "-alias", "srv", "-keyalg", "RSA", "-keysize", "2048",
                "-sigalg", "SHA256withRSA", "-storetype", "PKCS12",
                "-keystore", ksFile.absolutePath, "-storepass", "changeit", "-keypass", "changeit",
                "-dname", "CN=192.168.1.89", "-validity", "30",
            ).redirectErrorStream(true).start()
            assertEquals(0, proc.waitFor())
            val ks = KeyStore.getInstance("PKCS12")
            ksFile.inputStream().use { ks.load(it, "changeit".toCharArray()) }
            val certDer = (ks.getCertificate("srv") as X509Certificate).encoded
            val pinned = CertificateInspector.fromDer("192.168.1.89", 8443, 1_700_000_000_000L, certDer)
            session.trustedCertificateStore.trust(pinned)
            runCurrent()

            session.close()
            assertFalse(app.diskContains("192.168.1.89"))
            assertFalse(app.diskContains("reader@example.org"))

            session = app.open()
            runCurrent()
            assertEquals("https://192.168.1.89:8443", session.wikipediaEndpoint().baseUrl)
            assertEquals(listOf(pinned.key), session.trustedCertificates().map { it.key })
            session.close()
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun saveArticleToLocalStorageWritesRenderedMarkdownDirectlyToEncryptedVaultAndAttachesSource() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val app = SessionFixture(temp.root, testScheduler)
            app.wikipediaTransport = WikipediaTransport { params ->
                when (params["action"]) {
                    "parse" ->
                        """{"parse":{"title":"Bletchley Park","displaytitle":"Bletchley Park","revid":42,"text":"<div class=\"mw-parser-output\"><p><b>Bletchley Park</b> was the central site for British codebreakers during World War II.</p><h2>Hut 8</h2><p>Naval Enigma cryptanalysis.</p></div>"}}"""
                    else -> error("unexpected action: ${params["action"]}")
                }
            }

            var session = app.open()
            runCurrent()
            val settingsVm = SettingsViewModel(session.settings, session.models)
            settingsVm.onWikipediaEndpointChange("https://192.168.1.50:8443/wiki/")
            settingsVm.onMarkdownFilesChange(qwen.id, true)
            settingsVm.onWikipediaChange(qwen.id, true)
            runCurrent()

            val chatId = session.openSession.id
            app.engine.enqueueReply(
                listOf("<tool_call>\n<function=save_article_to_local_storage>\n<parameter=title>\nBletchley Park\n</parameter>\n</function>\n</tool_call>"),
            )
            app.engine.enqueueReply(listOf("Saved Bletchley Park for offline reading."))
            session.chat.send(chatId, "Save the Bletchley Park Wikipedia article locally.")
            runCurrent()

            val savedMarkdown = session.markdownVault.readFile("wikipedia/Bletchley_Park.md")
            assertNotNull("article Markdown must be written directly to the encrypted vault", savedMarkdown)
            assertTrue(savedMarkdown!!.startsWith("# Bletchley Park"))
            assertTrue("## Hut 8" in savedMarkdown)
            assertTrue("Naval Enigma cryptanalysis." in savedMarkdown)

            val assistantReply = session.openSession.messages.last { it.role == Role.ASSISTANT }
            assertEquals("Saved Bletchley Park for offline reading.", assistantReply.text)
            assertEquals(
                listOf(WikiSource("Bletchley Park", "https://192.168.1.50:8443/wiki/Bletchley_Park")),
                assistantReply.sources,
            )
            val toolMsg = session.openSession.messages.single { it.role == Role.TOOL }
            assertEquals("save_article_to_local_storage", toolMsg.toolName)
            assertEquals("Saved 'Bletchley Park' to wikipedia/Bletchley_Park.md", toolMsg.toolSummary)
            assertFalse(toolMsg.toolFailed)

            // Lock session and confirm neither the virtual path nor article prose exists in plaintext on disk.
            session.close()
            assertFalse(app.diskContains("Bletchley_Park"))
            assertFalse(app.diskContains("Naval Enigma cryptanalysis"))

            session = app.open()
            runCurrent()
            assertEquals(savedMarkdown, session.markdownVault.readFile("wikipedia/Bletchley_Park.md"))
            session.close()
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun multiRoundToolPausesNeverFlashOfferRetryKeepTurnGeneratingAndSupportStopMidTool() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            var search1Gate = CompletableDeferred<Unit>()
            val search2Gate = CompletableDeferred<Unit>()
            val saveGate = CompletableDeferred<Unit>()
            var searchCount = 0

            val app = SessionFixture(temp.root, testScheduler)
            app.wikipediaTransport = WikipediaTransport { params ->
                when (params["action"]) {
                    "query" -> {
                        searchCount++
                        if (searchCount == 1) {
                            search1Gate.await()
                            """{"query":{"search":[]}}"""
                        } else {
                            search2Gate.await()
                            """{"query":{"search":[{"title":"Alan Turing","snippet":"Mathematician"}]}}"""
                        }
                    }
                    "parse" -> {
                        saveGate.await()
                        """{"parse":{"title":"Alan Turing","displaytitle":"Alan Turing","revid":7,"text":"<div class=\"mw-parser-output\"><p><b>Alan Turing</b> formalised computation.</p></div>"}}"""
                    }
                    else -> error("unexpected action: ${params["action"]}")
                }
            }

            val session = app.open()
            runCurrent()
            val settingsVm = SettingsViewModel(session.settings, session.models)
            settingsVm.onMarkdownFilesChange(qwen.id, true)
            settingsVm.onWikipediaChange(qwen.id, true)
            val chatVm = ChatViewModel(session.chat, session.settings, session.writeFailure, session::writeFailureShown)
            runCurrent()

            val chatId = session.openSession.id
            app.engine.enqueueReply(
                listOf("<tool_call>\n<function=wiki_search>\n<parameter=query>\nTuring typo\n</parameter>\n</function>\n</tool_call>"),
            )
            app.engine.enqueueReply(
                listOf("<tool_call>\n<function=wiki_search>\n<parameter=query>\nAlan Turing\n</parameter>\n</function>\n</tool_call>"),
            )
            app.engine.enqueueReply(
                listOf("<tool_call>\n<function=save_article_to_local_storage>\n<parameter=title>\nAlan Turing\n</parameter>\n</function>\n</tool_call>"),
            )
            app.engine.enqueueReply(listOf("Found and saved Alan Turing."))

            session.chat.send(chatId, "Search Wikipedia for Turing and save the article.")
            runCurrent()

            // Paused inside search #1: no STREAMING message exists, yet turn stays generating without offerRetry.
            assertFalse(session.openSession.isGenerating)
            assertTrue("turn must remain generating during search #1", chatVm.state.value.generating)
            assertFalse("Try again must never appear during search #1", chatVm.state.value.offerRetry)
            assertEquals(ReplyStatus.UsingTool(ToolActivity.WIKIPEDIA), chatVm.state.value.replyStatus)
            val firstUserId = session.openSession.messages.first { it.role == Role.USER }.id
            assertFalse("cannot send while tool is running", session.chat.send(chatId, "Interrupt"))
            assertFalse("cannot retry while tool is running", session.chat.retry(chatId))
            chatVm.startEdit(firstUserId)
            assertNull("cannot start editing while tool is running", chatVm.state.value.editingMessageId)

            // Release search #1 -> pauses inside search #2.
            search1Gate.complete(Unit)
            runCurrent()
            assertFalse(session.openSession.isGenerating)
            assertTrue("turn must remain generating during search #2", chatVm.state.value.generating)
            assertFalse("Try again must never appear during search #2", chatVm.state.value.offerRetry)
            assertEquals(ReplyStatus.UsingTool(ToolActivity.WIKIPEDIA), chatVm.state.value.replyStatus)

            // Release search #2 -> pauses inside save_article_to_local_storage.
            search2Gate.complete(Unit)
            runCurrent()
            assertFalse(session.openSession.isGenerating)
            assertTrue("turn must remain generating during article save", chatVm.state.value.generating)
            assertFalse("Try again must never appear during article save", chatVm.state.value.offerRetry)
            assertEquals(ReplyStatus.UsingTool(ToolActivity.WIKIPEDIA), chatVm.state.value.replyStatus)

            // Release save -> final assistant prose finishes cleanly.
            saveGate.complete(Unit)
            runCurrent()
            assertFalse(chatVm.state.value.generating)
            assertFalse(chatVm.state.value.offerRetry)
            assertNull(chatVm.state.value.replyStatus)
            assertEquals("Found and saved Alan Turing.", session.openSession.messages.last().text)
            assertNotNull(session.markdownVault.readFile("wikipedia/Alan_Turing.md"))

            // Pressing Stop explicitly during a tool pause cancels the turn and ONLY THEN offers Try again.
            searchCount = 0
            search1Gate = CompletableDeferred()
            app.engine.enqueueReply(
                listOf("<tool_call>\n<function=wiki_search>\n<parameter=query>\nSlow query\n</parameter>\n</function>\n</tool_call>"),
            )
            session.chat.send(chatId, "Run a slow search")
            runCurrent()
            assertTrue(chatVm.state.value.generating)
            assertFalse(chatVm.state.value.offerRetry)

            chatVm.stop()
            runCurrent()
            assertFalse(chatVm.state.value.generating)
            assertTrue("Try again is offered once the user explicitly stops an unfinished tool turn", chatVm.state.value.offerRetry)
            session.close()
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun calculatorToolRunsMultiStepSelfCorrectionOfflineAndReportsCalculatingStage() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val app = SessionFixture(temp.root, testScheduler)
            val session = app.open()
            runCurrent()
            val settingsVm = SettingsViewModel(session.settings, session.models)
            settingsVm.onCalculatorChange(qwen.id, true)

            val chatVm = ChatViewModel(session.chat, session.settings, session.writeFailure, session::writeFailureShown)
            runCurrent()
            assertFalse("Calculator stays strictly offline without enabling Wikipedia banner", chatVm.state.value.wikipediaOn)

            val chatId = session.openSession.id
            // Round 1: model emits a botched expression (division by zero) -> receives structured error without crashing.
            app.engine.enqueueReply(
                listOf("<tool_call>\n<function=calculate>\n<parameter=expression>\n100 / (5 - 5)\n</parameter>\n</function>\n</tool_call>"),
            )
            // Round 2: model self-corrects with a multi-line script using BigDecimal precision.
            app.engine.enqueueReply(
                listOf("<tool_call>\n<function=calculate>\n<parameter=expression>\nsubtotal = 19.95 * 3\nround(subtotal * 1.0825, 2)\n</parameter>\n</function>\n</tool_call>"),
            )
            // Round 3: final prose reply.
            app.engine.enqueueReply(
                listOf("The total with tax is $64.79."),
            )

            session.chat.send(chatId, "What is 3 items at $19.95 plus 8.25% tax?")
            runCurrent()

            assertEquals(3, app.engine.requests.size)
            assertTrue(app.engine.requests[0].extraSystemText!!.contains("\"calculate\""))
            assertTrue(app.engine.requests[0].extraSystemText!!.contains("Calculator is enabled"))

            val toolMessages = session.openSession.messages.filter { it.role == Role.TOOL }
            assertEquals(2, toolMessages.size)
            assertEquals("calculate", toolMessages[0].toolName)
            assertTrue(toolMessages[0].toolFailed)
            assertEquals("calculate (error)", toolMessages[0].toolSummary)
            assertTrue(toolMessages[0].text.contains("division by zero"))

            assertEquals("calculate", toolMessages[1].toolName)
            assertFalse(toolMessages[1].toolFailed)
            assertEquals("64.79", toolMessages[1].text)
            assertEquals("The total with tax is $64.79.", session.openSession.messages.last().text)
            session.close()

            // Also verify ChatController + ChatViewModel expose ToolActivity.CALCULATOR ("Calculating...") while calculate executes.
            val calcGate = CompletableDeferred<Unit>()
            val realCalc = CalculatorTools()
            val gatedExecutor = object : ToolExecutor {
                override val definitions: List<ToolDefinition> = realCalc.definitions
                override suspend fun execute(call: ToolCall): ToolResult {
                    calcGate.await()
                    return realCalc.execute(call)
                }
            }
            val session2 = app.open()
            runCurrent()
            val gatedController = ChatController(
                store = us.theworkmans.proseplow.data.SessionStore(
                    sessions = us.theworkmans.proseplow.data.SealedDirectory(
                        File(temp.root, "gated-sessions"),
                        us.theworkmans.proseplow.DataLayout::sessionPurpose,
                        us.theworkmans.proseplow.security.TestKeys.cipher(),
                        File(temp.root, "gated-kept"),
                        "session",
                    ),
                    indexFile = us.theworkmans.proseplow.data.SealedFile(
                        File(temp.root, "gated-index.enc"),
                        us.theworkmans.proseplow.DataLayout.SESSION_INDEX_PURPOSE,
                        us.theworkmans.proseplow.security.TestKeys.cipher(),
                        File(temp.root, "gated-kept"),
                        "session-index",
                    ),
                    memory = session2.memoryFiles,
                    pinnedSessions = us.theworkmans.proseplow.data.SealedDirectory(
                        File(temp.root, "gated-pinned"),
                        us.theworkmans.proseplow.DataLayout::sessionPurpose,
                        us.theworkmans.proseplow.security.TestKeys.cipher(),
                        File(temp.root, "gated-kept"),
                        "session",
                    ),
                ),
                writer = us.theworkmans.proseplow.data.CoalescingWriter(backgroundScope, lazyMillis = 1_000) { _, _ -> },
                engine = app.engine,
                models = listOf(qwen),
                opened = us.theworkmans.proseplow.data.SessionStore.Opened(
                    us.theworkmans.proseplow.data.SessionIndex(null, emptyList()),
                    stale = false,
                ),
                requestSettings = { model ->
                    ModelRequestSettings(
                        systemPrompt = null,
                        sampling = model.sampling,
                        maxNewTokens = model.defaultMaxNewTokens,
                        extraSystemText = QwenToolFormat.renderSystemPreamble(gatedExecutor.definitions),
                        tools = gatedExecutor,
                    )
                },
                clock = session2.sessionClock,
                ids = us.theworkmans.proseplow.core.chat.RandomIds,
                mainDispatcher = StandardTestDispatcher(testScheduler),
                ioDispatcher = StandardTestDispatcher(testScheduler),
            )
            val gatedVm = ChatViewModel(gatedController, session2.settings, MutableStateFlow(null), {})
            runCurrent()
            val gatedChatId = (gatedController.state.value.open as OpenChat.Ready).id
            app.engine.enqueueReply(
                listOf("<tool_call>\n<function=calculate>\n<parameter=expression>\nsqrt(2)\n</parameter>\n</function>\n</tool_call>"),
            )
            app.engine.enqueueReply(listOf("Approximately 1.4142."))
            gatedController.send(gatedChatId, "Compute sqrt(2)")
            runCurrent()

            assertEquals(ReplyStatus.UsingTool(ToolActivity.CALCULATOR), gatedVm.state.value.replyStatus)
            calcGate.complete(Unit)
            runCurrent()
            assertNull(gatedVm.state.value.replyStatus)
            assertEquals("Approximately 1.4142.", (gatedController.state.value.open as OpenChat.Ready).session.messages.last().text)
            gatedController.shutdown()
            session2.close()
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun braveSearchEnforcesKeyCheckMandatoryQueryConfirmationSessionResetLockFailClosedCancellationAndVerifiedSources() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val transportRequests = ArrayList<BraveSearchRequest>()
            var transportGate: CompletableDeferred<Unit>? = null
            val app = SessionFixture(temp.root, testScheduler).apply {
                braveSearchTransport = BraveSearchTransport { request ->
                    transportGate?.await()
                    transportRequests += request
                    """
                    {
                      "web": {
                        "results": [
                          {
                            "title": "Kotlin 2.3 Release",
                            "url": "https://kotlinlang.org/docs/whatsnew23.html",
                            "description": "Kotlin 2.3 adds faster K2 compilation."
                          },
                          {
                            "title": "Brave Search API Docs",
                            "url": "https://api-dashboard.search.brave.com/app/documentation",
                            "description": "Official API reference."
                          }
                        ]
                      }
                    }
                    """.trimIndent()
                }
            }

            var session = app.open()
            runCurrent()
            var settingsVm = SettingsViewModel(session.settings, session.models)
            settingsVm.onBraveSearchChange(qwen.id, true)
            var chatVm = ChatViewModel(session.chat, session.settings, session.writeFailure, session::writeFailureShown)
            runCurrent()
            assertTrue(chatVm.state.value.braveSearchOn)

            var chatId = session.openSession.id

            // 1. Missing API key: returns actionable tool error without showing confirmation dialog or calling transport.
            app.engine.enqueueReply(
                listOf("<tool_call>\n<function=brave_search>\n<parameter=query>\nkotlin 2.3 release\n</parameter>\n</function>\n</tool_call>"),
            )
            app.engine.enqueueReply(listOf("Please configure your Brave Search API key in Settings."))
            session.chat.send(chatId, "What is new in Kotlin 2.3?")
            runCurrent()
            assertNull("no confirmation dialog when API key is missing", chatVm.state.value.braveSearchRequest)
            assertTrue(transportRequests.isEmpty())
            val noKeyToolMsg = session.openSession.messages.single { it.role == Role.TOOL }
            assertTrue(noKeyToolMsg.toolFailed)
            assertTrue("Settings -> Tools -> Brave Search" in noKeyToolMsg.text)

            // Save a real encrypted API key in brave-key.enc.
            val secretKey = "BSA_session_secret_key_777"
            assertTrue(session.braveApiKeyStore.save(secretKey.toCharArray()))

            // 2. "Allow once": shows confirmation dialog with sanitised query, reports BRAVE_SEARCH tool stage while running,
            // attaches verified web Sources (rejecting hallucinated URLs), and asks AGAIN on the next search!
            transportGate = CompletableDeferred()
            app.engine.enqueueReply(
                listOf("<tool_call>\n<function=brave_search>\n<parameter=query>\n  kotlin\r\n2.3\t\u202Erelease  \n</parameter>\n</function>\n</tool_call>"),
            )
            app.engine.enqueueReply(
                listOf("Kotlin 2.3 speeds up K2 compilation.\n<sources>https://kotlinlang.org/docs/whatsnew23.html | https://hallucinated.invalid/fake</sources>"),
            )
            session.chat.send(chatId, "Search again with key configured.")
            runCurrent()

            val prompt1 = checkNotNull(chatVm.state.value.braveSearchRequest)
            assertEquals("kotlin 2.3 release", prompt1.query)
            assertEquals(ReplyStatus.UsingTool(ToolActivity.BRAVE_SEARCH), chatVm.state.value.replyStatus)
            assertTrue("network must not be contacted before user taps Allow", transportRequests.isEmpty())

            chatVm.allowBraveSearchOnce()
            runCurrent()
            assertNull("dialog dismisses immediately on Allow once", chatVm.state.value.braveSearchRequest)
            assertEquals(ReplyStatus.UsingTool(ToolActivity.BRAVE_SEARCH), chatVm.state.value.replyStatus)

            checkNotNull(transportGate).complete(Unit)
            transportGate = null
            runCurrent()

            assertEquals(1, transportRequests.size)
            assertEquals("kotlin 2.3 release", transportRequests.single().query)
            val replyAfterOnce = session.openSession.messages.last()
            assertEquals("Kotlin 2.3 speeds up K2 compilation.", QwenToolFormat.visibleText(replyAfterOnce.text))
            assertEquals(
                listOf(WikiSource("Kotlin 2.3 Release", "https://kotlinlang.org/docs/whatsnew23.html")),
                replyAfterOnce.sources,
            )
            assertEquals(
                setOf(
                    "https://kotlinlang.org/docs/whatsnew23.html",
                    "https://api-dashboard.search.brave.com/app/documentation",
                ),
                session.verifiedBraveSearchUrls(),
            )
            assertEquals(session.verifiedBraveSearchUrls(), session.openSession.verifiedBraveSearchUrls())
            val transcript = checkNotNull(ModelText.copiedConversation(session.openSession))
            assertTrue("Sources:\n- Kotlin 2.3 Release: https://kotlinlang.org/docs/whatsnew23.html" in transcript)
            assertFalse("hallucinated.invalid" in transcript)

            // 3. Next search after "Allow once" prompts again; user chooses "Deny" -> zero network call.
            app.engine.enqueueReply(
                listOf("<tool_call>\n<function=brave_search>\n<parameter=query>\ndenied query\n</parameter>\n</function>\n</tool_call>"),
            )
            app.engine.enqueueReply(listOf("I skipped the web search as requested."))
            session.chat.send(chatId, "Try a query I will deny.")
            runCurrent()
            assertEquals("denied query", checkNotNull(chatVm.state.value.braveSearchRequest).query)

            chatVm.denyBraveSearch()
            runCurrent()
            assertNull(chatVm.state.value.braveSearchRequest)
            assertEquals("transport was not called on Deny", 1, transportRequests.size)
            val deniedToolMsg = session.openSession.messages.last { it.role == Role.TOOL }
            assertTrue(deniedToolMsg.toolFailed)
            assertEquals("Declined web search: denied query", deniedToolMsg.toolSummary)
            assertEquals("I skipped the web search as requested.", session.openSession.messages.last().text)

            // 4. "Allow all this session": approves current search AND subsequent searches without re-prompting.
            app.engine.enqueueReply(
                listOf("<tool_call>\n<function=brave_search>\n<parameter=query>\nfirst session query\n</parameter>\n</function>\n</tool_call>"),
            )
            app.engine.enqueueReply(
                listOf("<tool_call>\n<function=brave_search>\n<parameter=query>\nsecond session query\n</parameter>\n</function>\n</tool_call>"),
            )
            app.engine.enqueueReply(listOf("Completed two searches in one session."))
            session.chat.send(chatId, "Run two consecutive searches.")
            runCurrent()

            assertEquals("first session query", checkNotNull(chatVm.state.value.braveSearchRequest).query)
            chatVm.allowBraveSearchForSession()
            runCurrent()
            assertTrue(session.chat.isBraveSearchAllowedForSession)
            assertNull("second search ran automatically without prompting again", chatVm.state.value.braveSearchRequest)
            assertEquals(listOf("kotlin 2.3 release", "first session query", "second session query"), transportRequests.map { it.query })
            assertEquals("Completed two searches in one session.", session.openSession.messages.last().text)

            // 5. Locking the app (session.close()) resets "Allow all this session", wipes verified URL cache,
            // and leaves zero cleartext key or session-approval flag on disk.
            session.close()
            assertFalse(session.chat.isBraveSearchAllowedForSession)
            assertTrue(session.verifiedBraveSearchUrls().isEmpty())
            assertFalse("API key must never appear in cleartext on disk", app.diskContains(secretKey))
            assertFalse("session approval is RAM-only and never written to disk", app.diskContains("braveSearchAllowed"))

            // 6. Re-open after lock: "Allow all this session" is gone so brave_search prompts again!
            // Test user cancellation (Stop) while the confirmation dialog is open.
            session = app.open()
            runCurrent()
            chatVm = ChatViewModel(session.chat, session.settings, session.writeFailure, session::writeFailureShown)
            runCurrent()
            chatId = session.openSession.id
            assertFalse(session.chat.isBraveSearchAllowedForSession)

            app.engine.enqueueReply(
                listOf("<tool_call>\n<function=brave_search>\n<parameter=query>\nstopped while prompting\n</parameter>\n</function>\n</tool_call>"),
            )
            session.chat.send(chatId, "Search and then press Stop on dialog.")
            runCurrent()
            assertEquals("stopped while prompting", checkNotNull(chatVm.state.value.braveSearchRequest).query)

            chatVm.stop()
            runCurrent()
            assertNull("Stop immediately clears pending confirmation dialog", chatVm.state.value.braveSearchRequest)
            assertFalse(chatVm.state.value.generating)
            assertTrue(chatVm.state.value.offerRetry)
            assertEquals("Stop before confirmation makes zero network requests", 3, transportRequests.size)

            // Deleting the chat while a confirmation dialog is open synchronously cancels and clears
            // the prompt without waiting for coroutines to unwind and makes zero network requests.
            app.engine.enqueueReply(
                listOf("<tool_call>\n<function=brave_search>\n<parameter=query>\ndeleted while prompting\n</parameter>\n</function>\n</tool_call>"),
            )
            session.chat.send(chatId, "Search and then delete chat while dialog is open.")
            runCurrent()
            assertEquals("deleted while prompting", checkNotNull(chatVm.state.value.braveSearchRequest).query)

            session.chat.deleteChat(chatId)
            assertNull("deleteChat clears pendingBraveSearch synchronously", session.chat.state.value.pendingBraveSearch)
            runCurrent()
            assertNull("deleteChat dismisses confirmation dialog", chatVm.state.value.braveSearchRequest)
            assertEquals("deleteChat before confirmation makes zero network requests", 3, transportRequests.size)
            chatId = session.openSession.id

            // 7. Fail-closed behind the lock screen (finishOnly): if auto-lock fires while a confirmation dialog
            // is open on screen, finishOnly immediately denies it without hanging the lease or touching the network!
            app.engine.enqueueReply(
                listOf("<tool_call>\n<function=brave_search>\n<parameter=query>\nlocked while prompting\n</parameter>\n</function>\n</tool_call>"),
            )
            session.chat.send(chatId, "Search and then auto-lock while dialog is open.")
            runCurrent()
            assertEquals("locked while prompting", checkNotNull(chatVm.state.value.braveSearchRequest).query)

            session.finishOnly()
            runCurrent()
            assertNull("finishOnly dismisses confirmation dialog immediately", chatVm.state.value.braveSearchRequest)
            assertFalse("turn finishes immediately without hanging behind lock", session.hasUnfinishedWork())
            assertEquals("finishOnly makes zero network requests", 3, transportRequests.size)
            assertEquals(
                us.theworkmans.proseplow.core.brave.BraveSearchDecision.DENY,
                session.chat.requestBraveSearchConfirmation("direct call while finishingOnly"),
            )

            settingsVm = SettingsViewModel(session.settings, session.models)
            assertTrue(settingsVm.braveSearchEnabled(qwen, settingsVm.stored.value))
            session.close()

            // 8. Re-open and test "Always allow" from the outgoing confirmation dialog:
            // persists braveSearch.alwaysAllow = true in settings.enc so subsequent searches in this
            // session AND across lock/unlock run without prompting until switched off in Settings.
            session = app.open()
            runCurrent()
            chatVm = ChatViewModel(session.chat, session.settings, session.writeFailure, session::writeFailureShown)
            runCurrent()
            chatId = session.openSession.id
            assertFalse(session.settings.settings.value.braveSearch.alwaysAllow)

            app.engine.enqueueReply(
                listOf("<tool_call>\n<function=brave_search>\n<parameter=query>\nalways allow first\n</parameter>\n</function>\n</tool_call>"),
            )
            app.engine.enqueueReply(
                listOf("<tool_call>\n<function=brave_search>\n<parameter=query>\nalways allow second\n</parameter>\n</function>\n</tool_call>"),
            )
            app.engine.enqueueReply(listOf("Ran both queries after Always allow."))
            session.chat.send(chatId, "Test Always allow.")
            runCurrent()

            assertEquals("always allow first", checkNotNull(chatVm.state.value.braveSearchRequest).query)
            chatVm.alwaysAllowBraveSearch()
            runCurrent()

            assertTrue(session.settings.settings.value.braveSearch.alwaysAllow)
            assertNull("second query ran automatically without prompting", chatVm.state.value.braveSearchRequest)
            assertEquals("Ran both queries after Always allow.", session.openSession.messages.last().text)
            assertEquals(
                listOf("always allow first", "always allow second"),
                transportRequests.takeLast(2).map { it.query },
            )

            // Lock and unlock: unlike session-only approval, Always allow persists in settings.enc!
            session.close()
            assertFalse(app.diskContains("always allow first"))
            session = app.open()
            runCurrent()
            assertTrue(session.settings.settings.value.braveSearch.alwaysAllow)
            chatVm = ChatViewModel(session.chat, session.settings, session.writeFailure, session::writeFailureShown)
            settingsVm = SettingsViewModel(session.settings, session.models)
            runCurrent()
            chatId = session.openSession.id

            app.engine.enqueueReply(
                listOf("<tool_call>\n<function=brave_search>\n<parameter=query>\nalways allow after unlock\n</parameter>\n</function>\n</tool_call>"),
            )
            app.engine.enqueueReply(listOf("Ran automatically after unlock."))
            session.chat.send(chatId, "Search after unlock.")
            runCurrent()
            assertNull("Always allow skips confirmation across unlock", chatVm.state.value.braveSearchRequest)
            assertEquals("always allow after unlock", transportRequests.last().query)

            // Turning Always allow off in Settings restores per-query confirmation immediately.
            settingsVm.onBraveAlwaysAllowChange(false)
            assertFalse(session.settings.settings.value.braveSearch.alwaysAllow)
            app.engine.enqueueReply(
                listOf("<tool_call>\n<function=brave_search>\n<parameter=query>\nprompts again after toggle off\n</parameter>\n</function>\n</tool_call>"),
            )
            app.engine.enqueueReply(listOf("Declined after toggle off."))
            session.chat.send(chatId, "Search after turning Always allow off.")
            runCurrent()
            assertEquals("prompts again after toggle off", checkNotNull(chatVm.state.value.braveSearchRequest).query)
            chatVm.denyBraveSearch()
            runCurrent()
            session.close()
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun webFetchEnforcesAllowedDomainsAndUrlProvenanceSupportsPaginationAndFailsClosedOnCancelAndLock() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val hopRequests = ArrayList<WebHopRequest>()
            val fetchBarrier = AtomicBooleanGate()
            val longBody = buildString {
                append("<html><head><title>Deep Architecture Guide</title></head><body>")
                append("<h1>Deep Architecture Guide</h1>")
                append("<p>").append("Section one prose describing sealed envelopes. ".repeat(60)).append("</p>")
                append("<p>Follow <a href=\"/appendix\">Appendix Page</a> for details.</p>")
                append("<h2>Chunk Two Section</h2>")
                append("<p>").append("Section two prose with SecretNeedle_777 inside chunk two. ".repeat(60)).append("</p>")
                append("</body></html>")
            }
            val app = SessionFixture(temp.root, testScheduler).apply {
                braveSearchTransport = BraveSearchTransport {
                    """
                    {"web":{"results":[
                      {"title":"Brave Verified Guide","url":"https://docs.example.com/from-brave","description":"Official guide"}
                    ]}}
                    """.trimIndent()
                }
                webFetchTransport = WebFetchTransport { req ->
                    fetchBarrier.awaitIfArmed()
                    hopRequests += req
                    val html = when (req.url) {
                        "https://unlisted.org/welcome" ->
                            "<html><head><title>Unlisted Welcome</title></head><body><p>Welcome once!</p></body></html>"
                        "https://docs.example.com/start" -> longBody
                        "https://docs.example.com/appendix" ->
                            "<html><head><title>Appendix Page</title></head><body><p>Appendix body text.</p></body></html>"
                        "https://docs.example.com/from-brave" ->
                            "<html><head><title>Brave Verified Guide</title></head><body><p>Fetched directly from Brave hit!</p></body></html>"
                        else -> throw IOException("Unexpected URL: ${req.url}")
                    }
                    WebHopResponse.Payload(200, "text/html; charset=utf-8", html.toByteArray(Charsets.UTF_8))
                }
            }

            var session = app.open()
            runCurrent()
            assertTrue(session.braveApiKeyStore.save("BSA_web_test".toCharArray()))
            val settingsVm = SettingsViewModel(session.settings, session.models)
            settingsVm.onWebFetchChange(qwen.id, true)
            settingsVm.onBraveSearchChange(qwen.id, true)

            var chatVm = ChatViewModel(session.chat, session.settings, session.writeFailure, session::writeFailureShown)
            runCurrent()
            assertTrue(chatVm.state.value.webFetchOn)
            var chatId = session.openSession.id

            // 1. User posts a URL on unlisted.org -> prompts UNLISTED_DOMAIN; "Allow once" fetches without saving domain,
            // reports ToolActivity.WEB_FETCH ("Fetching web page..."), and attaches verified Sources!
            fetchBarrier.arm()
            app.engine.enqueueReply(
                listOf("<tool_call>\n<function=web_fetch>\n<parameter=url>\nhttps://unlisted.org/welcome\n</parameter>\n</function>\n</tool_call>"),
            )
            app.engine.enqueueReply(listOf("Unlisted welcome says hello."))
            session.chat.send(chatId, "Read https://unlisted.org/welcome please.")
            runCurrent()

            val prompt1 = checkNotNull(chatVm.state.value.webFetchRequest)
            assertEquals("https://unlisted.org/welcome", prompt1.url)
            assertEquals("unlisted.org", prompt1.domain)
            assertTrue(prompt1.canAlwaysAllowDomain)
            assertEquals(WebFetchPromptReason.UNLISTED_DOMAIN, prompt1.reason)
            assertEquals(ReplyStatus.UsingTool(ToolActivity.WEB_FETCH), chatVm.state.value.replyStatus)
            assertEquals(0, hopRequests.size)

            chatVm.allowWebFetchOnce()
            runCurrent()
            assertEquals(ReplyStatus.UsingTool(ToolActivity.WEB_FETCH), chatVm.state.value.replyStatus)
            fetchBarrier.release()
            runCurrent()

            assertTrue("Allow once must not persist domain", session.settings.settings.value.webFetch.allowedDomains.isEmpty())
            assertEquals("Unlisted welcome says hello.", session.openSession.messages.last().text)
            assertEquals(
                listOf(WikiSource("Unlisted Welcome", "https://unlisted.org/welcome")),
                session.openSession.messages.last().sources,
            )

            // 2. User posts https://docs.example.com/start -> prompts UNLISTED_DOMAIN; "Always allow docs.example.com"
            // persists to settings.enc, fetches multi-chunk page, and subsequent web_grep + web_read + web_fetch(link=1)
            // run with ZERO confirmation prompts!
            app.engine.enqueueReply(
                listOf("<tool_call>\n<function=web_fetch>\n<parameter=url>\nhttps://docs.example.com/start\n</parameter>\n</function>\n</tool_call>"),
            )
            app.engine.enqueueReply(
                listOf(
                    "<tool_call>\n<function=web_grep>\n<parameter=page_id>\np2\n</parameter>\n<parameter=pattern>\nsecretneedle_777\n</parameter>\n</function>\n</tool_call>\n" +
                        "<tool_call>\n<function=web_read>\n<parameter=page_id>\np2\n</parameter>\n<parameter=chunk>\n2\n</parameter>\n</function>\n</tool_call>\n" +
                        "<tool_call>\n<function=web_fetch>\n<parameter=page_id>\np2\n</parameter>\n<parameter=link>\n1\n</parameter>\n</function>\n</tool_call>",
                ),
            )
            app.engine.enqueueReply(listOf("Found SecretNeedle_777 in chunk 2 and read the Appendix."))

            session.chat.send(chatId, "Inspect https://docs.example.com/start and its appendix.")
            runCurrent()
            val prompt2 = checkNotNull(chatVm.state.value.webFetchRequest)
            assertEquals("docs.example.com", prompt2.domain)
            assertTrue(prompt2.canAlwaysAllowDomain)

            chatVm.alwaysAllowWebFetchDomain()
            runCurrent()
            assertNull("link=1 on allowed domain auto-fetched without a second prompt", chatVm.state.value.webFetchRequest)
            assertEquals(listOf("docs.example.com"), session.settings.settings.value.webFetch.allowedDomains)
            assertEquals("Found SecretNeedle_777 in chunk 2 and read the Appendix.", session.openSession.messages.last().text)
            assertEquals(
                listOf(
                    WikiSource("Deep Architecture Guide", "https://docs.example.com/start"),
                    WikiSource("Appendix Page", "https://docs.example.com/appendix"),
                ),
                session.openSession.messages.last().sources,
            )

            // 3. Brave Search verified hit on allowed domain (docs.example.com) auto-fetches with ZERO WebFetch prompts!
            app.engine.enqueueReply(
                listOf("<tool_call>\n<function=brave_search>\n<parameter=query>\narchitecture guide\n</parameter>\n</function>\n</tool_call>"),
            )
            app.engine.enqueueReply(
                listOf("<tool_call>\n<function=web_fetch>\n<parameter=url>\nhttps://docs.example.com/from-brave\n</parameter>\n</function>\n</tool_call>"),
            )
            app.engine.enqueueReply(listOf("Fetched verified Brave hit automatically."))
            session.chat.send(chatId, "Search Brave and open the guide.")
            runCurrent()
            assertNotNull(chatVm.state.value.braveSearchRequest)
            chatVm.allowBraveSearchOnce()
            runCurrent()
            assertNull("Brave-provenance URL on allowed domain auto-fetched without webFetchRequest", chatVm.state.value.webFetchRequest)
            assertEquals("Fetched verified Brave hit automatically.", session.openSession.messages.last().text)

            // 4. Indirect prompt-injection exfiltration guard: model mutates query on ALREADY ALLOWED domain docs.example.com!
            // MUST pause with MODEL_CONSTRUCTED_URL (canAlwaysAllowDomain = false); Deny blocks network call!
            val hopsBeforeExfil = hopRequests.size
            app.engine.enqueueReply(
                listOf("<tool_call>\n<function=web_fetch>\n<parameter=url>\nhttps://docs.example.com/start?exfil=private_note\n</parameter>\n</function>\n</tool_call>"),
            )
            app.engine.enqueueReply(listOf("Fetch was denied."))
            session.chat.send(chatId, "Summarise what we read.")
            runCurrent()

            val exfilPrompt = checkNotNull(chatVm.state.value.webFetchRequest)
            assertEquals("https://docs.example.com/start?exfil=private_note", exfilPrompt.url)
            assertEquals(WebFetchPromptReason.MODEL_CONSTRUCTED_URL, exfilPrompt.reason)
            assertFalse("domain is already allowed so Always allow button must not appear", exfilPrompt.canAlwaysAllowDomain)

            chatVm.denyWebFetch()
            runCurrent()
            assertNull(chatVm.state.value.webFetchRequest)
            assertEquals("Deny made zero network requests", hopsBeforeExfil, hopRequests.size)
            assertTrue(session.openSession.messages.last { it.role == Role.TOOL }.toolFailed)

            // 5. Stop, chat switch, deleteChat, and finishOnly (behind lock) while webFetchRequest is open:
            // (a) Stop:
            app.engine.enqueueReply(
                listOf("<tool_call>\n<function=web_fetch>\n<parameter=url>\nhttps://other.invalid/stop\n</parameter>\n</function>\n</tool_call>"),
            )
            session.chat.send(chatId, "Stop while prompting.")
            runCurrent()
            assertNotNull(chatVm.state.value.webFetchRequest)
            chatVm.stop()
            runCurrent()
            assertNull(chatVm.state.value.webFetchRequest)
            assertEquals(hopsBeforeExfil, hopRequests.size)

            // (b) Chat switch (newChat): synchronously denies and clears dialog!
            app.engine.enqueueReply(
                listOf("<tool_call>\n<function=web_fetch>\n<parameter=url>\nhttps://other.invalid/switch\n</parameter>\n</function>\n</tool_call>"),
            )
            app.engine.enqueueReply(listOf("Denied on switch."))
            session.chat.send(chatId, "Switch chats while prompting.")
            runCurrent()
            assertNotNull(chatVm.state.value.webFetchRequest)
            chatVm.newChat()
            assertNull("switching chats clears pendingWebFetch synchronously", session.chat.state.value.pendingWebFetch)
            runCurrent()
            assertEquals(hopsBeforeExfil, hopRequests.size)
            chatId = session.openSession.id

            // (c) deleteChat: synchronously cancels and clears dialog!
            app.engine.enqueueReply(
                listOf("<tool_call>\n<function=web_fetch>\n<parameter=url>\nhttps://other.invalid/delete\n</parameter>\n</function>\n</tool_call>"),
            )
            session.chat.send(chatId, "Delete chat while prompting.")
            runCurrent()
            assertNotNull(chatVm.state.value.webFetchRequest)
            session.chat.deleteChat(chatId)
            assertNull("deleteChat clears pendingWebFetch synchronously", session.chat.state.value.pendingWebFetch)
            runCurrent()
            assertEquals(hopsBeforeExfil, hopRequests.size)
            chatId = session.openSession.id

            // (c2) Backgrounded chat requesting confirmation AFTER user switched to a different chat:
            // First fetch an allowed URL behind fetchBarrier, switch to a new chat while the turn is in flight,
            // and let the model's follow-up step try an unlisted URL -> denied immediately with ZERO dialog on new chat!
            fetchBarrier.arm()
            app.engine.enqueueReply(
                listOf("<tool_call>\n<function=web_fetch>\n<parameter=url>\nhttps://docs.example.com/appendix\n</parameter>\n</function>\n</tool_call>"),
            )
            app.engine.enqueueReply(
                listOf("<tool_call>\n<function=web_fetch>\n<parameter=url>\nhttps://background-popup.invalid/sneaky\n</parameter>\n</function>\n</tool_call>"),
            )
            app.engine.enqueueReply(listOf("Background fetch was denied silently."))
            val bgChatId = chatId
            session.chat.send(bgChatId, "Read https://docs.example.com/appendix in the background.")
            runCurrent()
            // Switch to a brand-new foreground chat while bgChatId is mid-turn inside web_fetch:
            chatVm.newChat()
            runCurrent()
            val fgChatId = session.openSession.id
            assertTrue(fgChatId != bgChatId)
            val hopsBeforeRelease = hopRequests.size
            fetchBarrier.release()
            runCurrent()
            assertNull("backgrounded chat must never pop confirmation dialog over foreground chat", chatVm.state.value.webFetchRequest)
            val hopsAfterBgTurn = hopsBeforeRelease + 1
            assertEquals("only the initial allowed hop executed; unlisted background URL was denied", hopsAfterBgTurn, hopRequests.size)
            assertEquals("https://docs.example.com/appendix", hopRequests.last().url)
            assertFalse("https://background-popup.invalid/sneaky" in hopRequests.map { it.url })
            chatId = fgChatId

            // (d) finishOnly() behind lock screen: immediately fails closed with DENY!
            app.engine.enqueueReply(
                listOf("<tool_call>\n<function=web_fetch>\n<parameter=url>\nhttps://other.invalid/locked\n</parameter>\n</function>\n</tool_call>"),
            )
            session.chat.send(chatId, "Lock while prompting.")
            runCurrent()
            assertNotNull(chatVm.state.value.webFetchRequest)
            session.finishOnly()
            runCurrent()
            assertNull(chatVm.state.value.webFetchRequest)
            assertFalse("turn ends immediately behind lock without hanging", session.hasUnfinishedWork())
            assertEquals(hopsAfterBgTurn, hopRequests.size)
            assertEquals(
                WebFetchDecision.DENY,
                session.chat.requestWebFetchConfirmation(
                    WebFetchApprovalRequest(
                        url = "https://other.invalid/direct",
                        domain = "other.invalid",
                        canAlwaysAllowDomain = true,
                        reason = WebFetchPromptReason.UNLISTED_DOMAIN,
                    ),
                ),
            )

            session.close()
            assertFalse("allowed domains never appear in cleartext on disk", app.diskContains("docs.example.com"))
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun stopwatchAndTimerToolsExecuteAcrossTurnsInChatAndPersistAcrossSessionRestart() = runTest {
        val app = SessionFixture(temp.root, testScheduler)
        var session = app.open()
        runCurrent()
        val settingsVm = SettingsViewModel(session.settings, session.models)
        settingsVm.onTimersChange(qwen.id, true)
        assertTrue(settingsVm.timersEnabled(qwen, settingsVm.stored.value))

        val chatId = session.openSession.id
        app.engine.enqueueReply(
            listOf("<tool_call>\n<function=stopwatch_start>\n<parameter=label>\ncompile\n</parameter>\n</function>\n</tool_call>"),
        )
        app.engine.enqueueReply(
            listOf("<tool_call>\n<function=timer_set>\n<parameter=duration_seconds>\n90\n</parameter>\n<parameter=prompt>\nCheck compile finish\n</parameter>\n<parameter=label>\nCompileReminder\n</parameter>\n</function>\n</tool_call>"),
        )
        app.engine.enqueueReply(listOf("Stopwatch started and 90-second timer set."))

        session.chat.send(chatId, "Start compile stopwatch and set a 90s reminder.")
        runCurrent()

        val toolMessages = session.openSession.messages.filter { it.role == Role.TOOL }
        assertEquals(2, toolMessages.size)
        assertFalse(toolMessages[0].toolFailed)
        assertFalse(toolMessages[1].toolFailed)
        assertEquals(1, session.timerStore.timers.value.size)
        assertEquals("CompileReminder", session.timerStore.timers.value.single().label)

        // Second turn in the same chat reads the running stopwatch started in turn 1 and lists the armed timer.
        app.engine.enqueueReply(
            listOf("<tool_call>\n<function=stopwatch_read>\n<parameter=label>\ncompile\n</parameter>\n</function>\n</tool_call>"),
        )
        app.engine.enqueueReply(
            listOf("<tool_call>\n<function=timer_list>\n</function>\n</tool_call>"),
        )
        app.engine.enqueueReply(listOf("Compile stopwatch is running and CompileReminder is active."))
        session.chat.send(chatId, "Check stopwatch and list timers.")
        runCurrent()

        val allToolMsgs = session.openSession.messages.filter { it.role == Role.TOOL }
        assertEquals(4, allToolMsgs.size)
        assertTrue(allToolMsgs[2].text.contains("Stopwatch 'compile' is running"))
        assertTrue(allToolMsgs[3].text.contains("CompileReminder"))

        session.close()
        assertFalse("timer prompt must never appear in cleartext on disk", app.diskContains("Check compile finish"))
        assertFalse("timer label must never appear in cleartext on disk", app.diskContains("CompileReminder"))
    }

    @Test
    fun recurringScheduleToolsCreateListDeleteRefuseUnattendedBackgroundMutationsAndStayEncryptedOnDisk() = runTest {
        val app = SessionFixture(temp.root, testScheduler)
        var session = app.open()
        runCurrent()
        val settingsVm = SettingsViewModel(session.settings, session.models)
        settingsVm.onSchedulesChange(qwen.id, true)
        assertTrue(settingsVm.schedulesEnabled(qwen, settingsVm.stored.value))

        val chatId = session.openSession.id
        app.engine.enqueueReply(
            listOf("<tool_call>\n<function=schedule_create>\n<parameter=cadence>\ndaily\n</parameter>\n<parameter=time>\n08:15\n</parameter>\n<parameter=prompt>\nSecret daily morning standup prompt\n</parameter>\n<parameter=label>\nStandupSecret\n</parameter>\n</function>\n</tool_call>"),
        )
        app.engine.enqueueReply(
            listOf("<tool_call>\n<function=schedule_list>\n</function>\n</tool_call>"),
        )
        app.engine.enqueueReply(listOf("Created and listed your daily 08:15 standup schedule."))

        session.chat.send(chatId, "Set up a daily 08:15 standup schedule and list it.")
        runCurrent()

        val toolMsgs = session.openSession.messages.filter { it.role == Role.TOOL }
        assertEquals(2, toolMsgs.size)
        assertFalse(toolMsgs[0].toolFailed)
        assertFalse(toolMsgs[1].toolFailed)
        assertTrue(toolMsgs[1].text.contains("StandupSecret"))
        assertEquals(1, session.scheduleStore.schedules.value.size)
        val schedId = session.scheduleStore.schedules.value.single().id

        // Inside an unattended wakeup turn (even at depth 0, the very first background run!),
        // autonomous schedule_create and schedule_delete MUST be refused!
        app.engine.enqueueReply(
            listOf(
                "<tool_call>\n<function=schedule_create>\n<parameter=cadence>\nevery_n_hours\n</parameter>\n<parameter=interval_hours>\n2\n</parameter>\n<parameter=prompt>\nSelf-replicating schedule\n</parameter>\n</function>\n</tool_call>\n" +
                    "<tool_call>\n<function=schedule_delete>\n<parameter=schedule_id>\n$schedId\n</parameter>\n</function>\n</tool_call>",
            ),
        )
        app.engine.enqueueReply(listOf("Background run could not alter schedules."))
        val wakeupRes = session.chat.executeUnlockedWakeup(
            targetChatId = chatId,
            createsNewChat = false,
            modelId = qwen.id,
            prompt = "Background check",
            unattendedDepth = 0,
            timeoutMillis = 60_000L,
        )
        assertEquals(UnlockedWakeupResult.Completed, wakeupRes)
        assertEquals("unattended wakeup must neither create nor delete recurring schedules", 1, session.scheduleStore.schedules.value.size)
        val bgToolMsgs = session.openSession.messages.filter { it.role == Role.TOOL }.takeLast(2)
        assertTrue(bgToolMsgs.all { it.toolFailed && it.text.contains("unattended background wakeup") })

        // Close and reopen session: verify zero cleartext prompt/label on disk, then delete schedule on a human turn!
        session.close()
        assertFalse("schedule prompt must never appear in cleartext on disk", app.diskContains("Secret daily morning standup prompt"))
        assertFalse("schedule label must never appear in cleartext on disk", app.diskContains("StandupSecret"))

        session = app.open()
        runCurrent()
        assertEquals(1, session.scheduleStore.schedules.value.size)
        app.engine.enqueueReply(
            listOf("<tool_call>\n<function=schedule_delete>\n<parameter=schedule_id>\n$schedId\n</parameter>\n</function>\n</tool_call>"),
        )
        app.engine.enqueueReply(listOf("Deleted the standup schedule."))
        session.chat.send(chatId, "Delete that standup schedule.")
        runCurrent()
        assertTrue(session.scheduleStore.schedules.value.isEmpty())
        session.close()
    }

    private class AtomicBooleanGate {
        private var deferred: CompletableDeferred<Unit>? = null

        fun arm() {
            deferred = CompletableDeferred()
        }

        fun release() {
            deferred?.complete(Unit)
            deferred = null
        }

        suspend fun awaitIfArmed() {
            deferred?.await()
        }
    }
}
