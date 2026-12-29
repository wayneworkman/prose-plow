package us.theworkmans.proseplow.security

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Test

/**
 * Verifies the pure-Kotlin [Argon2id] and BLAKE2b implementation against the official RFC 7693
 * Appendix A and RFC 9106 Section 5.3 test vectors, multi-block variable-length tags, multi-lane
 * and multi-address-block derivations, and parameter bound rejections.
 */
class Argon2idTest {

    private fun fromHex(hex: String): ByteArray {
        require(hex.length % 2 == 0)
        return ByteArray(hex.length / 2) { i ->
            hex.substring(2 * i, 2 * i + 2).toInt(16).toByte()
        }
    }

    @Test
    fun blake2bMatchesRfc7693AppendixAAndEmptyDigest() {
        val expectedAbc = fromHex(
            "ba80a53f981c4d0d6a2797b69f12f6e94c212f14685ac4b74b12bb6fdbffa2d1" +
                "7d87c5392aab792dc252d5de4533cc9518d38aa8dbf1925ab92386edd4009923",
        )
        assertArrayEquals(expectedAbc, Argon2id.blake2b("abc".toByteArray(Charsets.UTF_8), 64))

        val expectedEmpty = fromHex(
            "786a02f742015903c6c6fd852552d272912f4740e15847618a86e217f71f5419" +
                "d25e1031afee585313896444934eb04b903a685b1448b755d56f701afe9be2ce",
        )
        assertArrayEquals(expectedEmpty, Argon2id.blake2b(ByteArray(0), 64))
    }

    @Test
    fun argon2idMatchesOfficialRfc9106Section53TestVector() {
        val password = ByteArray(32) { 0x01 }
        val salt = ByteArray(16) { 0x02 }
        val secret = ByteArray(8) { 0x03 }
        val associatedData = ByteArray(12) { 0x04 }
        val expected = fromHex("0d640df58d78766c08c037a34a8b53c9d01ef0452d75b65eb52520e96b01e659")

        val actual = Argon2id.deriveRaw(
            password = password,
            salt = salt,
            secret = secret,
            associatedData = associatedData,
            memoryKiB = 32,
            iterations = 3,
            parallelism = 4,
            lengthBytes = 32,
        )
        assertArrayEquals(expected, actual)
    }

    @Test
    fun argon2idStandardDerivationIsDeterministicSensitiveToEveryInputAndSupportsLongTags() {
        val pw = "correct horse battery staple".toByteArray(Charsets.UTF_8)
        val salt = ByteArray(16) { (0x10 + it).toByte() }

        val expectedTag32 = fromHex("6bbea221d26268de7c455b3f689c21b7b64a4d4d8335940131dd00f4821393f7")
        val a = Argon2id.derive(pw, salt, memoryKiB = 64, iterations = 3, parallelism = 1, lengthBytes = 32)
        val b = Argon2id.derive(pw, salt, memoryKiB = 64, iterations = 3, parallelism = 1, lengthBytes = 32)
        assertArrayEquals(expectedTag32, a)
        assertArrayEquals(a, b)

        val flippedSalt = salt.copyOf().also { it[15] = (it[15].toInt() xor 1).toByte() }
        val diffSalt = Argon2id.derive(pw, flippedSalt, memoryKiB = 64, iterations = 3, parallelism = 1, lengthBytes = 32)
        assertFalse(a.contentEquals(diffSalt))

        val diffPass = Argon2id.derive("correct horse battery staplf".toByteArray(Charsets.UTF_8), salt, 64, 3, 1, 32)
        assertFalse(a.contentEquals(diffPass))

        val diffMem = Argon2id.derive(pw, salt, memoryKiB = 128, iterations = 3, parallelism = 1, lengthBytes = 32)
        assertFalse(a.contentEquals(diffMem))

        val expectedTag100 = fromHex(
            "99be6dde1e5d836308b1bb25d9f3437b2e63727cc61569acc321a9c47f2c6f4a" +
                "2d90ccb602b9fc69587b64a70417a06d8a2b9b5c920e27a771a3b5cb1374a8cc" +
                "cd20b4cc46a9f2f7dbf233c687cc4e03fe2ac92e62466f9479845ce48853e9f0" +
                "f3187eea",
        )
        val longTag = Argon2id.derive(pw, salt, memoryKiB = 64, iterations = 2, parallelism = 1, lengthBytes = 100)
        assertEquals(100, longTag.size)
        assertArrayEquals(expectedTag100, longTag)

        // Multi-address-block segment (4,096 KiB, p = 1 -> segmentLength = 1,024 > 128).
        val multiAddr = Argon2id.derive(pw, salt, memoryKiB = 4096, iterations = 2, parallelism = 1, lengthBytes = 32)
        assertEquals(32, multiAddr.size)
    }

    @Test
    fun argon2idRejectsOutOfRangeParameters() {
        val pw = "passphrase".toByteArray(Charsets.UTF_8)
        val salt = ByteArray(16) { it.toByte() }

        assertThrows(IllegalArgumentException::class.java) {
            Argon2id.derive(pw, ByteArray(7), memoryKiB = 64, iterations = 3, parallelism = 1, lengthBytes = 32)
        }
        assertThrows(IllegalArgumentException::class.java) {
            Argon2id.derive(pw, salt, memoryKiB = 64, iterations = 0, parallelism = 1, lengthBytes = 32)
        }
        assertThrows(IllegalArgumentException::class.java) {
            Argon2id.derive(pw, salt, memoryKiB = 64, iterations = 3, parallelism = 0, lengthBytes = 32)
        }
        assertThrows(IllegalArgumentException::class.java) {
            Argon2id.derive(pw, salt, memoryKiB = 256, iterations = 3, parallelism = 9, lengthBytes = 32)
        }
        assertThrows(IllegalArgumentException::class.java) {
            Argon2id.derive(pw, salt, memoryKiB = 15, iterations = 3, parallelism = 2, lengthBytes = 32)
        }
        assertThrows(IllegalArgumentException::class.java) {
            Argon2id.derive(pw, salt, memoryKiB = Argon2id.MAX_MEMORY_KIB + 1, iterations = 3, parallelism = 1, lengthBytes = 32)
        }
        assertThrows(IllegalArgumentException::class.java) {
            Argon2id.derive(pw, salt, memoryKiB = 64, iterations = 3, parallelism = 1, lengthBytes = 3)
        }
        assertThrows(IllegalArgumentException::class.java) {
            Argon2id.derive(pw, salt, memoryKiB = 64, iterations = 3, parallelism = 1, lengthBytes = 1025)
        }
    }
}
