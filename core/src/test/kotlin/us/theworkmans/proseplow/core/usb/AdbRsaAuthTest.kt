package us.theworkmans.proseplow.core.usb

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.Signature
import java.util.Base64

class AdbRsaAuthTest {

    @Test
    fun androidPublicKeyStructMatches524ByteLittleEndianMontgomerySpecification() {
        AdbRsaKey.generate().use { key ->
            val struct = key.androidPublicKeyBytes()
            assertEquals(524, struct.size)

            val buf = ByteBuffer.wrap(struct).order(ByteOrder.LITTLE_ENDIAN)
            val modulusSizeWords = buf.int
            val n0invUnsigned = buf.int.toLong() and 0xFFFFFFFFL
            val modulusLe = ByteArray(256).also(buf::get)
            val rrLe = ByteArray(256).also(buf::get)
            val exponent = buf.int

            assertEquals(64, modulusSizeWords)
            assertEquals(65537, exponent)

            val reconstructedN = littleEndianToUnsignedBigInt(modulusLe)
            val reconstructedRr = littleEndianToUnsignedBigInt(rrLe)
            val actualN = key.publicKey.modulus

            assertEquals(actualN, reconstructedN)
            assertEquals(BigInteger.valueOf(65537L), key.publicKey.publicExponent)

            // Least-significant byte of n is at offset 8 (modulusLe[0]); most-significant at offset 263.
            assertEquals((actualN.toInt() and 0xFF).toByte(), struct[8])
            assertTrue("2048-bit modulus MSB must have top bit or non-zero byte at offset 263", struct[263] != 0.toByte())

            // Montgomery identity: (n * n0inv) mod 2^32 == 2^32 - 1 (0xFFFFFFFF).
            val lowWordProduct = ((actualN.toLong() and 0xFFFFFFFFL) * n0invUnsigned) and 0xFFFFFFFFL
            assertEquals(0xFFFFFFFFL, lowWordProduct)

            val twoPow32 = BigInteger.ONE.shiftLeft(32)
            val bigProductMod = actualN.multiply(BigInteger.valueOf(n0invUnsigned)).mod(twoPow32)
            assertEquals(twoPow32.subtract(BigInteger.ONE), bigProductMod)

            // Montgomery R^2 identity: rr == (2^2048)^2 mod n == 2^4096 mod n.
            val expectedRr = BigInteger.ONE.shiftLeft(4096).mod(actualN)
            assertEquals(expectedRr, reconstructedRr)
        }
    }

    @Test
    fun publicKeyPayloadIsNullTerminatedBase64WithComment() {
        AdbRsaKey.generate().use { key ->
            val payload = key.publicKeyPayload()
            assertTrue(payload.isNotEmpty())
            assertEquals("Payload must be NUL-terminated for adbd", 0.toByte(), payload.last())

            val textWithoutNul = String(payload, 0, payload.size - 1, Charsets.US_ASCII)
            val parts = textWithoutNul.split(' ')
            assertEquals(2, parts.size)
            assertEquals("proseplow@android", parts[1])

            val decoded = Base64.getDecoder().decode(parts[0])
            assertArrayEquals(key.androidPublicKeyBytes(), decoded)
        }
    }

    @Test
    fun tokenSignatureProducesExactPkcs1V15Type01PreHashedSha1DigestInfo() {
        AdbRsaKey.generate().use { key ->
            val rawToken = ByteArray(20) { index -> (0xA5 xor (index * 13)).toByte() }
            val signature = key.signToken(rawToken)
            assertEquals(256, signature.size)

            // Simulate BoringSSL RSA_verify(NID_sha1, rawToken, 20, sig, 256, rsa):
            // compute s^e mod n and pad to 256 big-endian bytes.
            val s = BigInteger(1, signature)
            val m = s.modPow(key.publicKey.publicExponent, key.publicKey.modulus)
            val paddedBlock = toFixedBigEndian(m, 256)

            // Exact PKCS#1 v1.5 EMSA block-type 01 layout:
            // 0x00 || 0x01 || (218 bytes of 0xFF) || 0x00 || 15-byte SHA-1 DigestInfo || 20-byte rawToken
            assertEquals(0x00.toByte(), paddedBlock[0])
            assertEquals(0x01.toByte(), paddedBlock[1])
            for (i in 2 until 220) {
                assertEquals("Padding byte at $i must be 0xFF", 0xFF.toByte(), paddedBlock[i])
            }
            assertEquals(0x00.toByte(), paddedBlock[220])

            val expectedDigestInfo = byteArrayOf(
                0x30, 0x21, 0x30, 0x09, 0x06, 0x05, 0x2b, 0x0e, 0x03, 0x02, 0x1a, 0x05, 0x00, 0x04, 0x14,
            )
            assertArrayEquals(expectedDigestInfo, paddedBlock.copyOfRange(221, 236))
            assertArrayEquals(rawToken, paddedBlock.copyOfRange(236, 256))

            // Prove we did NOT double-hash rawToken with SHA1withRSA.
            val doubleHashVerifier = Signature.getInstance("SHA1withRSA")
            doubleHashVerifier.initVerify(key.publicKey)
            doubleHashVerifier.update(rawToken)
            assertFalse(
                "SHA1withRSA over the already-hashed 20-byte token would double-hash and fail adbd",
                doubleHashVerifier.verify(signature),
            )
        }
    }

    @Test
    fun closeWipesKeyMaterialAndRefusesSubsequentOperations() {
        val key = AdbRsaKey.generate()
        assertFalse(key.isWiped)
        val token = ByteArray(20) { it.toByte() }
        assertEquals(256, key.signToken(token).size)

        key.close()
        assertTrue(key.isWiped)
        // Idempotent second close.
        key.close()

        assertThrows(IllegalStateException::class.java) { key.signToken(token) }
        assertThrows(IllegalStateException::class.java) { key.androidPublicKeyBytes() }
        assertThrows(IllegalStateException::class.java) { key.publicKeyPayload() }
    }

    @Test
    fun rejectsWrongTokenSizesAndInvalidComments() {
        AdbRsaKey.generate().use { key ->
            assertThrows(IllegalArgumentException::class.java) { key.signToken(ByteArray(19)) }
            assertThrows(IllegalArgumentException::class.java) { key.signToken(ByteArray(32)) }
            assertThrows(IllegalArgumentException::class.java) { key.publicKeyPayload("") }
            assertThrows(IllegalArgumentException::class.java) { key.publicKeyPayload("has space") }
            assertThrows(IllegalArgumentException::class.java) { key.publicKeyPayload("nul\u0000byte") }
        }
    }

    private fun littleEndianToUnsignedBigInt(le: ByteArray): BigInteger {
        val be = ByteArray(le.size + 1)
        for (i in le.indices) {
            be[be.size - 1 - i] = le[i]
        }
        return BigInteger(be)
    }

    private fun toFixedBigEndian(value: BigInteger, sizeBytes: Int): ByteArray {
        val raw = value.toByteArray()
        val start = if (raw.size > 1 && raw[0] == 0.toByte()) 1 else 0
        val len = raw.size - start
        check(len <= sizeBytes)
        val out = ByteArray(sizeBytes)
        raw.copyInto(out, destinationOffset = sizeBytes - len, startIndex = start, endIndex = raw.size)
        return out
    }
}
