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
import us.theworkmans.proseplow.core.chat.MessageStatus
import us.theworkmans.proseplow.core.chat.Role
import us.theworkmans.proseplow.core.chat.WikiSource
import us.theworkmans.proseplow.core.chat.ConversationTranscript
import us.theworkmans.proseplow.core.model.ModelCatalog
import us.theworkmans.proseplow.core.prompt.PromptRole
import us.theworkmans.proseplow.core.tools.ModelTools
import us.theworkmans.proseplow.core.tools.QwenToolFormat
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
}
