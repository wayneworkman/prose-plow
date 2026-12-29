package us.theworkmans.proseplow.data

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import us.theworkmans.proseplow.DataLayout
import us.theworkmans.proseplow.security.AppFiles
import us.theworkmans.proseplow.security.Envelope
import us.theworkmans.proseplow.security.KeyDestroyedException
import us.theworkmans.proseplow.security.TestKeys
import us.theworkmans.proseplow.security.UndecryptableException

class BraveApiKeyStoreTest {

    @get:Rule
    val temp = TemporaryFolder()

    private val cipher = TestKeys.cipher()
    private val files by lazy { AppFiles(temp.newFolder("files"), temp.newFolder("cache")) }
    private val layout by lazy { DataLayout(files) }

    private fun openStore(): BraveApiKeyStore =
        BraveApiKeyStore.open(
            SealedFile(layout.braveKey, DataLayout.BRAVE_KEY_PURPOSE, cipher, layout.kept, "brave-key"),
        )

    @Test
    fun `seals under brave-key purpose wipes input arrays and zeroes useKey buffer even on exception`() {
        val store = openStore()
        assertFalse(store.hasKey.value)
        assertFalse(store.isConfigured)
        assertNull(store.loadIssue.value)

        // Saving invalid input wipes the caller's CharArray and leaves disk untouched.
        val invalidChars = "  bad token with spaces\r\n ".toCharArray()
        assertFalse(store.save(invalidChars))
        assertTrue("caller input buffer must be wiped even on validation failure", invalidChars.all { it == '\u0000' })
        assertFalse(layout.braveKey.exists())

        // Saving valid input trims whitespace, seals under brave-key purpose, and zeroes caller's CharArray.
        val secret = "BSA_live_secret_token_2026"
        val inputChars = "  $secret \t ".toCharArray()
        assertTrue(store.save(inputChars))
        assertTrue("caller input buffer must be wiped after save", inputChars.all { it == '\u0000' })
        assertTrue(store.hasKey.value)
        assertTrue(store.isConfigured)
        assertFalse("toString must never leak the API key", store.toString().contains("BSA_"))

        val onDisk = layout.braveKey.readBytes()
        assertTrue(Envelope.looksEncrypted(onDisk))
        assertFalse("plaintext token must never appear on disk", String(onDisk, Charsets.ISO_8859_1).contains("BSA_"))
        assertThrows(UndecryptableException::class.java) {
            cipher.open(DataLayout.SETTINGS_PURPOSE, onDisk)
        }
        assertArrayEquals(secret.toByteArray(Charsets.US_ASCII), cipher.open(DataLayout.BRAVE_KEY_PURPOSE, onDisk))

        // useKey hands the exact trimmed bytes to block and zeroes that exact ByteArray in finally.
        var leakedReference: ByteArray? = null
        val extracted = store.useKey { keyBytes ->
            leakedReference = keyBytes
            String(keyBytes, Charsets.US_ASCII)
        }
        assertEquals(secret, extracted)
        assertTrue("useKey buffer must be zeroed on normal return", leakedReference!!.all { it == 0.toByte() })

        // Even when block throws an exception, useKey zeroes the ByteArray before propagating.
        var exceptionBuffer: ByteArray? = null
        assertThrows(IllegalStateException::class.java) {
            store.useKey<Unit> { keyBytes ->
                exceptionBuffer = keyBytes
                throw IllegalStateException("simulated failure")
            }
        }
        assertTrue("useKey buffer must be zeroed when block throws", exceptionBuffer!!.all { it == 0.toByte() })

        // Re-opening at the next unlock reports hasKey = true without retaining plaintext.
        val reopened = openStore()
        assertTrue(reopened.hasKey.value)
        assertNull(reopened.loadIssue.value)
        assertEquals(secret, reopened.useKey { String(it, Charsets.US_ASCII) })
    }

    @Test
    fun `undecryptable file is backed up to kept and clear deletes both brave-key and kept copies`() {
        val damaged = byteArrayOf(9, 8, 7, 6, 5)
        layout.braveKey.writeBytes(damaged)

        val brokenStore = openStore()
        assertFalse(brokenStore.hasKey.value)
        assertEquals(BraveApiKeyStore.LoadIssue.UNREADABLE, brokenStore.loadIssue.value)
        val keptBefore = layout.kept.listFiles { f -> f.name.startsWith("brave-key.") }?.toList().orEmpty()
        assertEquals(1, keptBefore.size)
        assertArrayEquals(damaged, keptBefore.single().readBytes())

        // Saving a fresh key replaces brave-key.enc while keeping the damaged backup until explicit clear().
        val newBytes = "BSA_replacement_key".toByteArray(Charsets.US_ASCII)
        assertTrue(brokenStore.save(newBytes))
        assertTrue(newBytes.all { it == 0.toByte() })
        assertTrue(brokenStore.hasKey.value)
        assertNull(brokenStore.loadIssue.value)
        assertTrue(layout.braveKey.exists())
        assertEquals(1, layout.kept.listFiles { f -> f.name.startsWith("brave-key.") }?.size ?: 0)

        // clear() deletes brave-key.enc AND all kept/brave-key.*.enc copies!
        brokenStore.clear()
        assertFalse(brokenStore.hasKey.value)
        assertFalse(layout.braveKey.exists())
        assertEquals(
            0,
            layout.kept.listFiles { f -> f.name.startsWith("brave-key.") }?.size ?: 0,
        )
        assertThrows(NoSuchElementException::class.java) {
            brokenStore.useKey { }
        }
    }

    @Test
    fun `destroyed session key refuses useKey and save`() {
        val ephemeralCipher = TestKeys.cipher()
        val file = SealedFile(layout.braveKey, DataLayout.BRAVE_KEY_PURPOSE, ephemeralCipher, layout.kept, "brave-key")
        val store = BraveApiKeyStore.open(file)
        assertTrue(store.save("BSA_ephemeral".toCharArray()))

        ephemeralCipher.destroy()
        assertThrows(KeyDestroyedException::class.java) {
            store.useKey { }
        }
        val attempt = "BSA_after_lock".toCharArray()
        assertThrows(KeyDestroyedException::class.java) {
            store.save(attempt)
        }
        assertTrue("input chars are still wiped if cipher throws KeyDestroyedException", attempt.all { it == '\u0000' })
    }
}
