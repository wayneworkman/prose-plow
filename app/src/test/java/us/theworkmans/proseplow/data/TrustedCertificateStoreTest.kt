package us.theworkmans.proseplow.data

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import us.theworkmans.proseplow.DataLayout
import us.theworkmans.proseplow.core.wikipedia.CertificateInspector
import us.theworkmans.proseplow.core.wikipedia.TrustedCertificate
import us.theworkmans.proseplow.core.wikipedia.WikipediaEndpoint
import us.theworkmans.proseplow.security.AppFiles
import us.theworkmans.proseplow.security.DataReset
import us.theworkmans.proseplow.security.TestKeys
import java.io.File
import java.security.KeyStore
import java.security.cert.X509Certificate

@OptIn(ExperimentalCoroutinesApi::class)
class TrustedCertificateStoreTest {

    @get:Rule
    val temp = TemporaryFolder()

    private val cipher = TestKeys.cipher()
    private val files by lazy { AppFiles(temp.newFolder("files"), temp.newFolder("cache")) }
    private val layout by lazy { DataLayout(files) }

    private fun TestScope.makeWriter(): CoalescingWriter {
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        return CoalescingWriter(scope, lazyMillis = 1_000) { _, failure ->
            throw AssertionError("Unexpected write failure", failure)
        }
    }

    private fun TestScope.openCertStore(writer: CoalescingWriter = makeWriter()): TrustedCertificateStore =
        TrustedCertificateStore.open(
            SealedFile(layout.trustedCertificates, DataLayout.TRUSTED_CERTIFICATES_PURPOSE, cipher, layout.kept, "trusted-certs"),
            writer,
        )

    private fun generateCert(cn: String): X509Certificate {
        val ksFile = File(temp.root, "cert-${System.nanoTime()}.p12")
        val javaHome = System.getProperty("java.home")
        val keytool = File(javaHome, "bin/keytool").takeIf { it.isFile }?.absolutePath ?: "keytool"
        val proc = ProcessBuilder(
            keytool, "-genkeypair", "-alias", "srv", "-keyalg", "RSA", "-keysize", "2048",
            "-sigalg", "SHA256withRSA", "-storetype", "PKCS12",
            "-keystore", ksFile.absolutePath, "-storepass", "changeit", "-keypass", "changeit",
            "-dname", "CN=$cn", "-validity", "30",
        ).redirectErrorStream(true).start()
        val out = proc.inputStream.bufferedReader().readText()
        assertEquals("keytool failed: $out", 0, proc.waitFor())
        val ks = KeyStore.getInstance("PKCS12")
        ksFile.inputStream().use { ks.load(it, "changeit".toCharArray()) }
        return ks.getCertificate("srv") as X509Certificate
    }

    @Test
    fun `trusted certificates persist encrypted, detect tampering and support single, batch and remove-all deletion`() = runTest {
        val cert1 = CertificateInspector.fromDer("192.168.1.50", 8443, 1_700_000_001_000L, generateCert("wiki1.lan").encoded)
        val cert2 = CertificateInspector.fromDer("wiki2.lan", 443, 1_700_000_002_000L, generateCert("wiki2.lan").encoded)
        val cert3 = CertificateInspector.fromDer("[fd00::1]", 9443, 1_700_000_003_000L, generateCert("wiki3.lan").encoded)

        val store = openCertStore()
        assertTrue(store.certificates.value.isEmpty())
        assertNull(store.loadIssue.value)
        assertFalse(files.encryptedDataExists())

        store.trust(cert1)
        store.trust(cert2)
        store.trust(cert3)
        advanceUntilIdle()

        assertTrue(layout.trustedCertificates.isFile)
        assertTrue(files.encryptedDataExists())
        // Ciphertext on disk must never contain plaintext hostnames or certificate fingerprints.
        val rawOnDisk = layout.trustedCertificates.readBytes().toString(Charsets.ISO_8859_1)
        assertFalse("192.168.1.50" in rawOnDisk)
        assertFalse("wiki2.lan" in rawOnDisk)

        // Reopen from disk and verify exact order (most recently trusted first).
        val reopened = openCertStore()
        assertNull(reopened.loadIssue.value)
        assertEquals(listOf(cert3.key, cert2.key, cert1.key), reopened.certificates.value.map(TrustedCertificate::key))

        // Remove one, then remove selected, then remove all.
        reopened.remove(setOf(cert2.key))
        advanceUntilIdle()
        assertEquals(listOf(cert3.key, cert1.key), openCertStore().certificates.value.map(TrustedCertificate::key))

        reopened.removeAll()
        advanceUntilIdle()
        assertTrue(openCertStore().certificates.value.isEmpty())

        // Reset app data wipes trusted-certs.enc along with everything else.
        assertTrue(DataReset.deleteAllData(files))
        assertFalse(layout.trustedCertificates.exists())
    }

    @Test
    fun `tampered ciphertext or purpose-swapped blob is rejected as UNREADABLE and backed up before overwrite`() = runTest {
        val cert = CertificateInspector.fromDer("192.168.1.50", 8443, 1_700_000_000_000L, generateCert("wiki.lan").encoded)
        val store = openCertStore()
        store.trust(cert)
        advanceUntilIdle()

        // Flip a byte at the end (authentication tag) to simulate external tampering.
        val tampered = layout.trustedCertificates.readBytes()
        tampered[tampered.lastIndex] = (tampered[tampered.lastIndex].toInt() xor 0x55).toByte()
        layout.trustedCertificates.writeBytes(tampered)

        val afterTamper = openCertStore()
        assertTrue(afterTamper.certificates.value.isEmpty())
        assertEquals(TrustedCertificateStore.LoadIssue.UNREADABLE, afterTamper.loadIssue.value)
        val kept = layout.kept.listFiles()?.toList().orEmpty()
        assertEquals(1, kept.size)

        // Swapping settings.enc bytes into trusted-certs.enc fails purpose AAD check.
        val wrongPurpose = cipher.seal(DataLayout.SETTINGS_PURPOSE, TrustedCertificatesCodec.encode(listOf(cert)).toByteArray())
        layout.trustedCertificates.writeBytes(wrongPurpose)
        val afterSwap = openCertStore()
        assertTrue(afterSwap.certificates.value.isEmpty())
        assertEquals(TrustedCertificateStore.LoadIssue.UNREADABLE, afterSwap.loadIssue.value)
    }

    @Test
    fun `TrustedCertificatesCodec skips entries with mismatched SHA-256 or corrupt DER and marks partly read`() {
        val valid = CertificateInspector.fromDer("192.168.1.50", 8443, 1_700_000_000_000L, generateCert("good.lan").encoded)
        val json = """
            {
              "schemaVersion": 1,
              "certificates": [
                {
                  "host": "${valid.host}",
                  "port": ${valid.port},
                  "trustedAtMillis": ${valid.trustedAtMillis},
                  "sha256": "${valid.details.sha256Fingerprint}",
                  "derBase64": "${valid.derBase64}"
                },
                {
                  "host": "bad-sha.lan",
                  "port": 443,
                  "trustedAtMillis": 100,
                  "sha256": "00:00:00:00",
                  "derBase64": "${valid.derBase64}"
                },
                {
                  "host": "bad-der.lan",
                  "port": 443,
                  "trustedAtMillis": 100,
                  "derBase64": "bm90LWEtY2VydA=="
                }
              ]
            }
        """.trimIndent()
        val decoded = TrustedCertificatesCodec.decode(json) as TrustedCertificatesCodec.Decoded.Readable
        assertEquals(listOf(valid.key), decoded.certificates.map(TrustedCertificate::key))
        assertEquals(2, decoded.skippedEntries)
        assertFalse(decoded.complete)
    }

    @Test
    fun `SettingsStore encodes custom WikipediaEndpoint, omits default, hides URL from toString and fires cache-clear listener`() = runTest {
        assertFalse(SettingsCodec.encode(AppSettings()).contains("wikipediaEndpoint"))

        val custom = (WikipediaEndpoint.parse("http://192.168.1.88:8080/wiki/Main_Page") as WikipediaEndpoint.Parsed.Valid).endpoint
        val withCustom = AppSettings().withWikipediaEndpoint(custom)
        assertFalse("toString must never leak private endpoint URLs", "192.168.1.88" in withCustom.toString())
        assertTrue("wikipediaCustomEndpoint=true" in withCustom.toString())

        val encoded = SettingsCodec.encode(withCustom)
        assertTrue("\"wikipediaEndpoint\":\"http://192.168.1.88:8080\"" in encoded)
        val decoded = SettingsCodec.decode(encoded) as SettingsCodec.Decoded.Readable
        assertEquals(custom, decoded.settings.wikipediaEndpoint)
        assertTrue(decoded.complete)

        val invalidStored = SettingsCodec.decode(
            """{"schemaVersion":1,"settings":{"wikipediaEndpoint":"ftp://not-http"}}""",
        ) as SettingsCodec.Decoded.Readable
        assertEquals(WikipediaEndpoint.DEFAULT, invalidStored.settings.wikipediaEndpoint)
        assertEquals(1, invalidStored.skippedEntries)

        val writer = makeWriter()
        val store = SettingsStore.open(
            SealedFile(layout.settings, DataLayout.SETTINGS_PURPOSE, cipher, layout.kept, "settings"),
            writer,
        )
        var endpointChanges = 0
        store.whenWikipediaEndpointChanges { endpointChanges++ }
        store.update(urgent = true) { it.withWikipediaEndpoint(custom) }
        assertEquals(1, endpointChanges)
        // Updating to the same endpoint must not fire again.
        store.update(urgent = true) { it.withWikipediaEndpoint(custom) }
        assertEquals(1, endpointChanges)
        store.update(urgent = true) { it.withWikipediaEndpoint(WikipediaEndpoint.DEFAULT) }
        assertEquals(2, endpointChanges)
    }
}
