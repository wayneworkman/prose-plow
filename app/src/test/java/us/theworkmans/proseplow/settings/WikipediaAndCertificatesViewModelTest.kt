package us.theworkmans.proseplow.settings

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import us.theworkmans.proseplow.DataLayout
import us.theworkmans.proseplow.core.chat.Clock
import us.theworkmans.proseplow.core.model.ModelCatalog
import us.theworkmans.proseplow.core.wikipedia.CertificateFetcher
import us.theworkmans.proseplow.core.wikipedia.CertificateInspector
import us.theworkmans.proseplow.core.wikipedia.WikipediaEndpoint
import us.theworkmans.proseplow.core.wikipedia.WikipediaProbeStatus
import us.theworkmans.proseplow.core.wikipedia.WikipediaTransport
import us.theworkmans.proseplow.core.wikipedia.WikipediaTransportFactory
import us.theworkmans.proseplow.data.CoalescingWriter
import us.theworkmans.proseplow.data.SealedFile
import us.theworkmans.proseplow.data.SettingsStore
import us.theworkmans.proseplow.data.TrustedCertificateStore
import us.theworkmans.proseplow.security.AppFiles
import us.theworkmans.proseplow.security.TestKeys
import java.io.File
import java.io.IOException
import java.security.KeyStore
import java.security.cert.X509Certificate

@OptIn(ExperimentalCoroutinesApi::class)
class WikipediaAndCertificatesViewModelTest {

    @get:Rule
    val temp = TemporaryFolder()

    private val mainDispatcher = StandardTestDispatcher()
    private val cipher = TestKeys.cipher()
    private val files by lazy { AppFiles(temp.newFolder("files"), temp.newFolder("cache")) }
    private val layout by lazy { DataLayout(files) }

    @Before
    fun setUp() {
        Dispatchers.setMain(mainDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun TestScope.makeWriter(): CoalescingWriter {
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        return CoalescingWriter(scope, lazyMillis = 1_000) { _, failure ->
            throw AssertionError("Unexpected write failure", failure)
        }
    }

    private fun generateCert(dname: String, san: String?, startDate: String, validityDays: Int): ByteArray {
        val ksFile = File(temp.root, "vm-cert-${System.nanoTime()}.p12")
        val javaHome = System.getProperty("java.home")
        val keytool = File(javaHome, "bin/keytool").takeIf { it.isFile }?.absolutePath ?: "keytool"
        val cmd = mutableListOf(
            keytool, "-genkeypair", "-alias", "srv", "-keyalg", "RSA", "-keysize", "2048",
            "-sigalg", "SHA256withRSA", "-storetype", "PKCS12",
            "-keystore", ksFile.absolutePath, "-storepass", "changeit", "-keypass", "changeit",
            "-dname", dname, "-startdate", startDate, "-validity", validityDays.toString(),
        )
        if (san != null) cmd += listOf("-ext", "SAN=$san")
        val proc = ProcessBuilder(cmd).redirectErrorStream(true).start()
        val out = proc.inputStream.bufferedReader().readText()
        assertEquals("keytool failed: $out", 0, proc.waitFor())
        val ks = KeyStore.getInstance("PKCS12")
        ksFile.inputStream().use { ks.load(it, "changeit".toCharArray()) }
        return (ks.getCertificate("srv") as X509Certificate).encoded
    }

    @Test
    fun `SettingsViewModel normalises custom Wikipedia endpoints, preserves last valid on invalid input and skips email dialog on custom endpoints`() = runTest {
        val writer = makeWriter()
        val settingsStore = SettingsStore.open(
            SealedFile(layout.settings, DataLayout.SETTINGS_PURPOSE, cipher, layout.kept, "settings"),
            writer,
        )
        val qwen = ModelCatalog.QWEN35_0_8B
        val vm = SettingsViewModel(settingsStore, listOf(qwen))

        assertEquals("", vm.wikipediaEndpointText)
        assertFalse(vm.wikipediaEndpointInvalid)
        assertEquals(WikipediaEndpoint.DEFAULT, vm.stored.value.wikipediaEndpoint)

        // Default endpoint with no email opens contact-email dialog when turning Wikipedia on.
        vm.onWikipediaSwitchTap(qwen.id, true)
        assertEquals(SettingsViewModel.WikipediaEmailPrompt.Enabling(qwen.id), vm.wikipediaEmailPrompt.value)
        vm.dismissWikipediaEmailPrompt()
        assertFalse(vm.stored.value.tools(qwen.id).wikipedia)

        // Setting a custom endpoint normalises pasted /wiki/Main_Page and skips the email prompt.
        vm.onWikipediaEndpointChange("http://192.168.1.42:8080/wiki/Main_Page")
        assertFalse(vm.wikipediaEndpointInvalid)
        assertEquals("http://192.168.1.42:8080", vm.stored.value.wikipediaEndpoint.baseUrl)
        assertTrue(vm.canResetWikipediaEndpoint(vm.stored.value))

        vm.onWikipediaSwitchTap(qwen.id, true)
        assertNull(vm.wikipediaEmailPrompt.value)
        assertTrue(vm.stored.value.tools(qwen.id).wikipedia)

        // Invalid input flags error while keeping the last valid endpoint stored.
        vm.onWikipediaEndpointChange("not a url")
        assertTrue(vm.wikipediaEndpointInvalid)
        assertEquals("http://192.168.1.42:8080", vm.stored.value.wikipediaEndpoint.baseUrl)

        // Reset restores default https://en.wikipedia.org.
        vm.useDefaultWikipediaEndpoint()
        assertEquals("", vm.wikipediaEndpointText)
        assertFalse(vm.wikipediaEndpointInvalid)
        assertEquals(WikipediaEndpoint.DEFAULT, vm.stored.value.wikipediaEndpoint)
    }

    @Test
    fun `TrustedCertificatesViewModel inspects warnings, rejects or trusts certificates and supports single, selected and all removal`() = runTest {
        val writer = makeWriter()
        val store = TrustedCertificateStore.open(
            SealedFile(layout.trustedCertificates, DataLayout.TRUSTED_CERTIFICATES_PURPOSE, cipher, layout.kept, "trusted-certs"),
            writer,
        )
        val expiredMismatchedDer = generateCert("CN=other.lan", null, "-60d", 10)
        val validMatchedDer = generateCert("CN=wiki.lan", "dns:wiki.lan", "-1d", 30)

        var nextResponse: () -> ByteArray = { expiredMismatchedDer }
        val fetcher = CertificateFetcher { nextResponse() }
        val now = System.currentTimeMillis()
        val vm = TrustedCertificatesViewModel(store, fetcher, Clock { now })

        // Cleartext http:// is rejected with explicit CleartextHttp error.
        vm.onAddressChange("http://192.168.1.50:8080")
        vm.fetchCertificate()
        advanceUntilIdle()
        assertEquals(CertificateFetchError.CleartextHttp, vm.state.value.fetchError)

        // Malformed input is rejected with InvalidAddress error.
        vm.onAddressChange("https://999.999.999.999")
        vm.fetchCertificate()
        advanceUntilIdle()
        assertEquals(CertificateFetchError.InvalidAddress, vm.state.value.fetchError)

        // Local-network runtime permission denial on Android 17 reports LocalNetworkDenied.
        vm.onLocalNetworkDenied()
        advanceUntilIdle()
        assertEquals(CertificateFetchError.LocalNetworkDenied, vm.state.value.fetchError)

        // Network failure reports Network error.
        nextResponse = { throw IOException("Connection refused") }
        vm.onAddressChange("https://192.168.1.50:8443")
        vm.fetchCertificate()
        advanceUntilIdle()
        assertEquals(CertificateFetchError.Network("Connection refused"), vm.state.value.fetchError)

        // Fetch expired + host-mismatched cert: flags warnings, Reject discards without saving.
        nextResponse = { expiredMismatchedDer }
        vm.fetchCertificate()
        advanceUntilIdle()
        val inspected1 = vm.state.value.inspected
        assertNotNull(inspected1)
        assertTrue(inspected1!!.expired)
        assertFalse(inspected1.hostMatches)
        assertFalse(inspected1.alreadyTrusted)
        vm.rejectInspected()
        advanceUntilIdle()
        assertNull(vm.state.value.inspected)
        assertTrue(vm.state.value.certificates.isEmpty())

        // Fetch again and explicitly trust despite warnings.
        vm.fetchCertificate()
        advanceUntilIdle()
        vm.trustInspected()
        advanceUntilIdle()
        assertNull(vm.state.value.inspected)
        assertEquals(1, vm.state.value.certificates.size)
        assertEquals("192.168.1.50:8443", vm.state.value.certificates.single().hostPort)

        // Add a second valid certificate for wiki.lan:443.
        nextResponse = { validMatchedDer }
        vm.onAddressChange("wiki.lan")
        vm.fetchCertificate()
        advanceUntilIdle()
        val inspected2 = vm.state.value.inspected!!
        assertFalse(inspected2.expired)
        assertTrue(inspected2.hostMatches)
        vm.trustInspected()
        advanceUntilIdle()
        assertEquals(2, vm.state.value.certificates.size)

        // Select one and removeSelected().
        val firstKey = vm.state.value.certificates.first().key
        vm.toggleSelection(firstKey)
        advanceUntilIdle()
        assertEquals(setOf(firstKey), vm.state.value.selected)
        vm.removeSelected()
        advanceUntilIdle()
        assertEquals(1, vm.state.value.certificates.size)
        assertTrue(vm.state.value.selected.isEmpty())

        // Remove all with confirmation flow.
        vm.requestRemoveAll()
        advanceUntilIdle()
        assertTrue(vm.state.value.confirmRemoveAll)
        vm.dismissRemoveAll()
        advanceUntilIdle()
        assertFalse(vm.state.value.confirmRemoveAll)
        assertEquals(1, vm.state.value.certificates.size)

        vm.requestRemoveAll()
        advanceUntilIdle()
        vm.confirmRemoveAll()
        advanceUntilIdle()
        assertTrue(vm.state.value.certificates.isEmpty())
        assertFalse(vm.state.value.confirmRemoveAll)
    }

    @Test
    fun `WikipediaEndpointProbeViewModel probes custom endpoints, re-runs automatically when a certificate is trusted and resets to Idle on default`() = runTest {
        val writer = makeWriter()
        val settingsStore = SettingsStore.open(
            SealedFile(layout.settings, DataLayout.SETTINGS_PURPOSE, cipher, layout.kept, "settings"),
            writer,
        )
        val certStore = TrustedCertificateStore.open(
            SealedFile(layout.trustedCertificates, DataLayout.TRUSTED_CERTIFICATES_PURPOSE, cipher, layout.kept, "trusted-certs"),
            writer,
        )
        val certDer = generateCert("CN=192.168.1.89", "ip:192.168.1.89", "-1d", 30)

        val factory = WikipediaTransportFactory { target ->
            WikipediaTransport { params ->
                val pinned = certStore.certificates.value.any { it.host == target.host && it.port == target.effectivePort }
                if (target.isHttps && !pinned) {
                    throw javax.net.ssl.SSLHandshakeException("Trust anchor for certification path not found.")
                }
                when (params["action"]) {
                    "query" -> """{"query":{"search":[{"title":"Alphabet","snippet":"Letters"}]}}"""
                    "parse" -> """{"parse":{"title":"Alphabet","displaytitle":"Alphabet","revid":1,"text":"<div class=\"mw-parser-output\"><p>Letters.</p></div>"}}"""
                    else -> error("unexpected")
                }
            }
        }

        val probeVm = WikipediaEndpointProbeViewModel(
            settings = settingsStore,
            trustedCertificates = certStore,
            transportFactory = factory,
            probeQuery = "Alphabet",
            probeSearchLimit = 1,
            debounceMillis = 0L,
        )
        advanceUntilIdle()
        assertEquals(WikipediaProbeStatus.Idle, probeVm.status.value)

        // User enters custom HTTPS endpoint before trusting its self-signed cert -> red SearchFailed.
        val custom = (WikipediaEndpoint.parse("https://192.168.1.89:8443/wiki/") as WikipediaEndpoint.Parsed.Valid).endpoint
        settingsStore.update { it.withWikipediaEndpoint(custom) }
        advanceUntilIdle()
        val failed = probeVm.status.value as WikipediaProbeStatus.SearchFailed
        assertTrue("TLS certificate is not trusted" in failed.detail.orEmpty())

        // User trusts the self-signed cert -> probe automatically re-runs and flips to Passed!
        certStore.trust(CertificateInspector.fromDer("192.168.1.89", 8443, 1_700_000_000_000L, certDer))
        advanceUntilIdle()
        assertEquals(
            WikipediaProbeStatus.Passed(custom, "Alphabet", "Alphabet"),
            probeVm.status.value,
        )

        // Resetting to default returns probe status to Idle.
        settingsStore.update { it.withWikipediaEndpoint(WikipediaEndpoint.DEFAULT) }
        advanceUntilIdle()
        assertEquals(WikipediaProbeStatus.Idle, probeVm.status.value)
    }

    @Test
    fun `WikipediaEndpointProbeViewModel debounces rapid typing and supports immediate manual retest`() = runTest {
        val writer = makeWriter()
        val settingsStore = SettingsStore.open(
            SealedFile(layout.settings, DataLayout.SETTINGS_PURPOSE, cipher, layout.kept, "settings"),
            writer,
        )
        val certStore = TrustedCertificateStore.open(
            SealedFile(layout.trustedCertificates, DataLayout.TRUSTED_CERTIFICATES_PURPOSE, cipher, layout.kept, "trusted-certs"),
            writer,
        )

        val probedUrls = mutableListOf<String>()
        var failArticle = true
        val factory = WikipediaTransportFactory { target ->
            WikipediaTransport { params ->
                when (params["action"]) {
                    "query" -> {
                        probedUrls += target.baseUrl
                        """{"query":{"search":[{"title":"Alphabet","snippet":"Letters"}]}}"""
                    }
                    "parse" -> {
                        if (failArticle) throw IOException("Temporary PHP worker timeout")
                        """{"parse":{"title":"Alphabet","displaytitle":"Alphabet","revid":1,"text":"<div class=\"mw-parser-output\"><p>Letters.</p></div>"}}"""
                    }
                    else -> error("unexpected")
                }
            }
        }

        val probeVm = WikipediaEndpointProbeViewModel(
            settings = settingsStore,
            trustedCertificates = certStore,
            transportFactory = factory,
            probeQuery = "Alphabet",
            probeSearchLimit = 1,
            debounceMillis = 500L,
        )
        runCurrent()

        // Simulate typing three valid URLs within 200 ms: intermediate edits must not fire probes.
        val e1 = (WikipediaEndpoint.parse("http://192.168.1.1") as WikipediaEndpoint.Parsed.Valid).endpoint
        val e2 = (WikipediaEndpoint.parse("http://192.168.1.89") as WikipediaEndpoint.Parsed.Valid).endpoint
        val e3 = (WikipediaEndpoint.parse("http://192.168.1.89:8080/wiki/") as WikipediaEndpoint.Parsed.Valid).endpoint

        settingsStore.update { it.withWikipediaEndpoint(e1) }
        runCurrent()
        advanceTimeBy(100)
        settingsStore.update { it.withWikipediaEndpoint(e2) }
        runCurrent()
        advanceTimeBy(100)
        settingsStore.update { it.withWikipediaEndpoint(e3) }
        runCurrent()
        assertTrue("No probe should fire before debounce completes", probedUrls.isEmpty())

        advanceTimeBy(500)
        advanceUntilIdle()
        assertEquals(listOf("http://192.168.1.89:8080"), probedUrls)
        val articleFailed = probeVm.status.value as WikipediaProbeStatus.ArticleFailed
        assertEquals("Alphabet", articleFailed.firstTitle)
        assertTrue("Temporary PHP worker timeout" in articleFailed.detail)

        // Manual retest() fires immediately without waiting 500 ms and transitions to Passed.
        failArticle = false
        probeVm.retest()
        runCurrent()
        assertEquals(2, probedUrls.size)
        assertEquals(WikipediaProbeStatus.Passed(e3, "Alphabet", "Alphabet"), probeVm.status.value)
    }

    @Test
    fun `Wikipedia panel coordinates per-model toggles, empty-model builds, Trusted certificates count and Settings summary`() = runTest {
        val writer = makeWriter()
        val settingsStore = SettingsStore.open(
            SealedFile(layout.settings, DataLayout.SETTINGS_PURPOSE, cipher, layout.kept, "settings"),
            writer,
        )
        val certStore = TrustedCertificateStore.open(
            SealedFile(layout.trustedCertificates, DataLayout.TRUSTED_CERTIFICATES_PURPOSE, cipher, layout.kept, "trusted-certs"),
            writer,
        )
        val certDer = generateCert("CN=192.168.1.99", "ip:192.168.1.99", "-1d", 30)

        val qwen = ModelCatalog.QWEN35_0_8B
        val secondToolModel = qwen.copy(id = "qwen3.5-extra", displayName = "Qwen3.5 Extra")
        val peacebell = ModelCatalog.PEACEBELL_V1_291M
        val offeredModels = listOf(qwen, peacebell, secondToolModel)

        val settingsVm = SettingsViewModel(settingsStore, offeredModels)
        val wikipediaVm = SettingsViewModel(settingsStore, offeredModels)
        val noModelsVm = SettingsViewModel(settingsStore, emptyList())
        assertEquals(listOf(qwen, secondToolModel), wikipediaVm.toolCapableModels)
        assertTrue(noModelsVm.toolCapableModels.isEmpty())

        val factory = WikipediaTransportFactory { target ->
            WikipediaTransport { params ->
                val pinned = certStore.certificates.value.any { it.host == target.host && it.port == target.effectivePort }
                if (target.isHttps && !pinned) {
                    throw javax.net.ssl.SSLHandshakeException("Trust anchor for certification path not found.")
                }
                when (params["action"]) {
                    "query" -> """{"query":{"search":[{"title":"Alphabet","snippet":"Letters"}]}}"""
                    "parse" -> """{"parse":{"title":"Alphabet","displaytitle":"Alphabet","revid":1,"text":"<div class=\"mw-parser-output\"><p>Letters.</p></div>"}}"""
                    else -> error("unexpected")
                }
            }
        }
        val probeVm = WikipediaEndpointProbeViewModel(
            settings = settingsStore,
            trustedCertificates = certStore,
            transportFactory = factory,
            probeQuery = "Alphabet",
            probeSearchLimit = 1,
            debounceMillis = 0L,
        )
        val now = 1_700_000_000_000L
        val certsVm = TrustedCertificatesViewModel(certStore, CertificateFetcher { certDer }, Clock { now })
        advanceUntilIdle()

        // Configure custom HTTPS endpoint in the Wikipedia panel before trusting its certificate.
        wikipediaVm.onWikipediaEndpointChange("https://192.168.1.99:8443")
        advanceUntilIdle()
        assertEquals(0, certStore.certificates.value.size)
        assertEquals(
            SettingsViewModel.WikipediaSummary(
                endpointUrl = "https://192.168.1.99:8443",
                enabledModelCount = 0,
                probe = SettingsViewModel.WikipediaProbeSummary.FAILED,
            ),
            settingsVm.wikipediaSummary(settingsVm.stored.value, probeVm.status.value),
        )

        // Toggle both tool-capable models on from the Wikipedia panel (non-tool models are ignored).
        wikipediaVm.onWikipediaSwitchTap(peacebell.id, true)
        assertFalse(settingsVm.stored.value.tools(peacebell.id).wikipedia)

        wikipediaVm.onWikipediaSwitchTap(qwen.id, true)
        assertEquals(1, settingsVm.wikipediaSummary(settingsVm.stored.value, probeVm.status.value).enabledModelCount)
        assertEquals(0, noModelsVm.wikipediaSummary(noModelsVm.stored.value, probeVm.status.value).enabledModelCount)

        wikipediaVm.onWikipediaSwitchTap(secondToolModel.id, true)
        assertEquals(2, settingsVm.wikipediaSummary(settingsVm.stored.value, probeVm.status.value).enabledModelCount)

        // Navigate to Trusted certificates, fetch and trust the self-signed certificate -> count becomes 1 and probe turns CONNECTED.
        certsVm.onAddressChange("https://192.168.1.99:8443")
        certsVm.fetchCertificate()
        advanceUntilIdle()
        assertNotNull(certsVm.state.value.inspected)
        certsVm.trustInspected()
        advanceUntilIdle()

        assertEquals(1, certStore.certificates.value.size)
        assertEquals(
            SettingsViewModel.WikipediaSummary(
                endpointUrl = "https://192.168.1.99:8443",
                enabledModelCount = 2,
                probe = SettingsViewModel.WikipediaProbeSummary.CONNECTED,
            ),
            settingsVm.wikipediaSummary(settingsVm.stored.value, probeVm.status.value),
        )

        // Editing contact email from the Wikipedia panel opens Editing mode and stores history.
        wikipediaVm.openWikipediaEmailEditor()
        assertEquals(SettingsViewModel.WikipediaEmailPrompt.Editing, wikipediaVm.wikipediaEmailPrompt.value)
        assertTrue(wikipediaVm.saveWikipediaEmail("Wiki@Example.com"))
        assertNull(wikipediaVm.wikipediaEmailPrompt.value)
        assertEquals("Wiki@Example.com", settingsVm.stored.value.wikipediaEmail)
    }
}
