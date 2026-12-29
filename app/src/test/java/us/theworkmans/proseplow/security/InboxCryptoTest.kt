package us.theworkmans.proseplow.security

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.KeyPairGenerator
import java.security.SecureRandom
import java.security.spec.ECGenParameterSpec

class InboxCryptoTest {

    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun p256EcdhHkdfAesGcmRoundTripsAndPadsEveryBlobToAnExactMultipleOf16KiB() {
        val random = SecureRandom()
        val pair = InboxCrypto.generateKeyPair(random)
        assertTrue(InboxCrypto.isValidPublicKey(pair.publicKeySpki))

        val encodedRecord = InboxCrypto.encodeKeyPairRecord(pair)
        val decodedPair = InboxCrypto.decodeKeyPairRecord(encodedRecord)
        assertArrayEquals(pair.publicKeySpki, decodedPair.publicKeySpki)
        assertArrayEquals(pair.privateKeyPkcs8, decodedPair.privateKeyPkcs8)

        val sizes = listOf(0, 1, 512, 16_000, 16_384, 40_000)
        for (size in sizes) {
            val payload = ByteArray(size) { index -> ((index * 31 + 7) and 0xFF).toByte() }
            val sealed = InboxCrypto.seal(
                recipientPublicKeySpki = pair.publicKeySpki,
                purpose = "pending-inbox:item-$size",
                plaintext = payload,
                random = random,
            )
            assertTrue("blob must start with PPI magic", InboxCrypto.looksEncrypted(sealed))
            assertTrue("blob must be at least 16 KiB", sealed.size >= InboxCrypto.BUCKET_BYTES)
            assertEquals("blob size (${sealed.size}) must be a multiple of 16,384", 0, sealed.size % InboxCrypto.BUCKET_BYTES)

            val opened = InboxCrypto.open(
                recipientPrivateKeyPkcs8 = pair.privateKeyPkcs8,
                recipientPublicKeySpki = pair.publicKeySpki,
                purpose = "pending-inbox:item-$size",
                blob = sealed,
            )
            assertArrayEquals("round-trip failed for size $size", payload, opened)
        }

        // Small and medium replies up to ~16.2 KiB share the exact same 16,384-byte file size bucket.
        val tiny = InboxCrypto.seal(pair.publicKeySpki, "pending-inbox:a", "Short".toByteArray(), random)
        val medium = InboxCrypto.seal(pair.publicKeySpki, "pending-inbox:b", ByteArray(8_000) { 'x'.code.toByte() }, random)
        assertEquals(InboxCrypto.BUCKET_BYTES, tiny.size)
        assertEquals(InboxCrypto.BUCKET_BYTES, medium.size)

        pair.wipePrivate()
        assertTrue("wipePrivate zeroes PKCS#8 bytes", pair.privateKeyPkcs8.all { it == 0.toByte() })
        decodedPair.wipePrivate()
    }

    @Test
    fun rejectsWrongKeyWrongPurposeTamperingNon16KiBSizeAndNonP256Curve() {
        val random = SecureRandom()
        val alice = InboxCrypto.generateKeyPair(random)
        val bob = InboxCrypto.generateKeyPair(random)
        val sealed = InboxCrypto.seal(
            recipientPublicKeySpki = alice.publicKeySpki,
            purpose = "pending-inbox:1",
            plaintext = "Confidential timer answer".toByteArray(Charsets.UTF_8),
            random = random,
        )

        // Wrong recipient key fails authentication.
        assertThrows(UndecryptableException::class.java) {
            InboxCrypto.open(bob.privateKeyPkcs8, bob.publicKeySpki, "pending-inbox:1", sealed)
        }

        // Wrong purpose (e.g. renamed file id) fails AAD/HKDF authentication.
        assertThrows(UndecryptableException::class.java) {
            InboxCrypto.open(alice.privateKeyPkcs8, alice.publicKeySpki, "pending-inbox:2", sealed)
        }

        // Tampering with header, ephemeral key, nonce, ciphertext or GCM tag fails.
        for (offset in listOf(0, 3, 10, 40, 100, sealed.size / 2, sealed.lastIndex)) {
            val tampered = sealed.copyOf()
            tampered[offset] = (tampered[offset].toInt() xor 0x01).toByte()
            assertThrows("tampered offset $offset must fail", UndecryptableException::class.java) {
                InboxCrypto.open(alice.privateKeyPkcs8, alice.publicKeySpki, "pending-inbox:1", tampered)
            }
        }

        // Non-16-KiB-aligned blobs are rejected immediately.
        assertThrows(UndecryptableException::class.java) {
            InboxCrypto.open(alice.privateKeyPkcs8, alice.publicKeySpki, "pending-inbox:1", sealed.copyOf(sealed.size - 1))
        }
        assertThrows(UndecryptableException::class.java) {
            InboxCrypto.open(alice.privateKeyPkcs8, alice.publicKeySpki, "pending-inbox:1", sealed + byteArrayOf(0))
        }

        // P-384 key is rejected because only NIST P-256 (secp256r1) is accepted.
        val p384 = KeyPairGenerator.getInstance("EC").apply {
            initialize(ECGenParameterSpec("secp384r1"), random)
        }.generateKeyPair()
        assertFalse(InboxCrypto.isValidPublicKey(p384.public.encoded))
        assertThrows(UndecryptableException::class.java) {
            InboxCrypto.seal(p384.public.encoded, "pending-inbox:1", byteArrayOf(1, 2, 3), random)
        }

        alice.wipePrivate()
        bob.wipePrivate()
    }

    @Test
    fun perJobVaultKeysSurviveLockManagerStartAndAreWipedByReset() {
        val vault = SoftwareKeyVault()
        val clock = FakeClock()
        val configFile = File(temp.newFolder("security"), "lock.json")
        val store = LockConfigStore(configFile)
        val manager = LockManager(
            store = store,
            vault = vault,
            clock = clock,
            iterations = 1_000,
            minIterations = 1_000,
            encryptedDataExists = { false },
        )

        val setup = manager.setUp("correct horse battery".toCharArray())
        setup.key.destroy()

        // Record inbox P-256 public key in lock.json and validate LockConfig persistence.
        val inboxPair = InboxCrypto.generateKeyPair()
        val pubBase64 = inboxPair.publicKeySpki.base64()
        inboxPair.wipePrivate()
        manager.setInboxPublicKey(pubBase64)
        assertEquals(pubBase64, store.read()?.inboxPublicKey)

        // Create a scoped per-job key and seal an armed job bundle.
        vault.createJobKey("job-42")
        assertTrue(vault.hasJobKey("job-42"))
        val aad = "proseplow:job:job-42:v1".toByteArray(Charsets.UTF_8)
        val wrapped = vault.sealWithJobKey("job-42", aad, "prompt".toByteArray(Charsets.UTF_8))

        // Restarting LockManager cleans unreferenced binding/biometric keys WITHOUT deleting active job keys!
        assertEquals(StartResult.Locked, manager.start())
        assertTrue("active armed job key must survive LockManager.start()", vault.hasJobKey("job-42"))
        assertEquals("prompt", vault.openWithJobKey("job-42", aad, wrapped).toString(Charsets.UTF_8))
        assertEquals(pubBase64, manager.inboxPublicKey)

        // Reset wipes every binding, biometric, AND per-job key.
        val report = manager.reset { true }
        assertTrue(report.complete)
        assertFalse(vault.hasJobKey("job-42"))
        assertTrue(vault.jobKeyIds().isEmpty())
    }
}
