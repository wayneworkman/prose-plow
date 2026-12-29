package us.theworkmans.proseplow.security

import java.math.BigInteger
import java.nio.ByteBuffer
import java.security.GeneralSecurityException
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.PublicKey
import java.security.SecureRandom
import java.security.interfaces.ECPrivateKey
import java.security.interfaces.ECPublicKey
import java.security.spec.ECFieldFp
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * NIST P-256 (`secp256r1`) keypair backing the locked-state pending-inbox drop-box.
 *
 * The X.509 SPKI public key ([publicKeySpki]) is stored unencrypted in `lock.json` so background
 * wakeup runs can seal outputs while the app is locked without the master [DataKey]; the PKCS#8
 * private key ([privateKeyPkcs8]) is stored sealed under [DataKey] in `files/inbox-priv.enc` and
 * wiped with [wipePrivate] immediately after sealing or ingestion.
 */
class InboxKeyPair(
    val publicKeySpki: ByteArray,
    val privateKeyPkcs8: ByteArray,
) {
    /** Overwrites [privateKeyPkcs8] in place with zeros. */
    fun wipePrivate() {
        privateKeyPkcs8.fill(0)
    }
}

/**
 * Asymmetric public-key sealing for `files/pending-inbox/<id>.enc` while the app is locked, using
 * NIST P-256 (`EC` `secp256r1`) ephemeral-static `ECDH` + RFC 5869 `HKDF-SHA256` + `AES-256-GCM`,
 * padded to an exact multiple of [BUCKET_BYTES] (`16,384` bytes, 16 KiB) on disk so file sizes do
 * not leak reply lengths.
 *
 * Wire format (total length always `k * 16,384` bytes, `k >= 1`):
 * ```
 * "PPI" (3 bytes)
 * | version (1 byte, 0x01)
 * | ephemSpkiLen (2 bytes big-endian unsigned)
 * | ephemSpki (ephemSpkiLen bytes, X.509 SPKI ephemeral P-256 public key)
 * | nonce (12 bytes random GCM IV)
 * | AES-256-GCM ciphertext of [payloadLen (4 bytes big-endian) || payload || zeroPadding]
 * | GCM tag (16 bytes)
 * ```
 *
 * Built strictly on standard JCA primitives supported natively across Android API 28+ (`minSdk = 28`)
 * and OpenJDK 17 (`EC` `secp256r1`, `ECDH`, `HmacSHA256`, `AES/GCM/NoPadding`).
 */
object InboxCrypto {
    const val VERSION: Byte = 1
    const val BUCKET_BYTES: Int = 16_384
    const val NONCE_SIZE: Int = 12
    const val TAG_SIZE: Int = 16
    private const val AES_KEY_BYTES: Int = 32
    private const val PRIVATE_RECORD_MAGIC_0: Byte = 'P'.code.toByte()
    private const val PRIVATE_RECORD_MAGIC_1: Byte = 'K'.code.toByte()
    private const val PRIVATE_RECORD_VERSION: Byte = 1
    private const val CURVE_NAME: String = "secp256r1"
    private const val TRANSFORMATION: String = "AES/GCM/NoPadding"
    private const val AAD_PREFIX: String = "proseplow:"
    private const val HKDF_INFO_PREFIX: String = "proseplow:inbox:v1:"
    private const val MIN_KEY_DER_BYTES: Int = 64
    private const val MAX_KEY_DER_BYTES: Int = 256
    private const val MAX_PAYLOAD_BYTES: Int = 16 * 1024 * 1024

    private val MAGIC = byteArrayOf('P'.code.toByte(), 'P'.code.toByte(), 'I'.code.toByte())

    private val REFERENCE_PARAMS: ECParameterSpec by lazy {
        val generator = KeyPairGenerator.getInstance("EC")
        generator.initialize(ECGenParameterSpec(CURVE_NAME))
        (generator.generateKeyPair().public as ECPublicKey).params
    }

    /** True when [prefix] begins with the `"PPI"` magic header of a sealed drop-box file. */
    fun looksEncrypted(prefix: ByteArray): Boolean =
        prefix.size >= MAGIC.size && MAGIC.indices.all { prefix[it] == MAGIC[it] }

    /** Generates a fresh NIST P-256 (`secp256r1`) keypair. */
    fun generateKeyPair(random: SecureRandom = SecureRandom()): InboxKeyPair {
        val generator = KeyPairGenerator.getInstance("EC")
        generator.initialize(ECGenParameterSpec(CURVE_NAME), random)
        val pair = generator.generateKeyPair()
        val spki = pair.public.encoded ?: throw GeneralSecurityException("EC public key has no X.509 encoding")
        val pkcs8 = pair.private.encoded ?: throw GeneralSecurityException("EC private key has no PKCS#8 encoding")
        return InboxKeyPair(publicKeySpki = spki, privateKeyPkcs8 = pkcs8)
    }

    /**
     * Serialises [pair] into a zeroable binary record (`"PK" | 0x01 | spkiLen(2) | spki | pkcs8`)
     * suitable for sealing inside `files/inbox-priv.enc`.
     */
    fun encodeKeyPairRecord(pair: InboxKeyPair): ByteArray {
        val spki = pair.publicKeySpki
        val pkcs8 = pair.privateKeyPkcs8
        require(spki.size in MIN_KEY_DER_BYTES..MAX_KEY_DER_BYTES) { "Unexpected SPKI length ${spki.size}" }
        require(pkcs8.size in MIN_KEY_DER_BYTES..512) { "Unexpected PKCS#8 length ${pkcs8.size}" }
        val out = ByteArray(5 + spki.size + pkcs8.size)
        out[0] = PRIVATE_RECORD_MAGIC_0
        out[1] = PRIVATE_RECORD_MAGIC_1
        out[2] = PRIVATE_RECORD_VERSION
        out[3] = ((spki.size ushr 8) and 0xFF).toByte()
        out[4] = (spki.size and 0xFF).toByte()
        spki.copyInto(out, destinationOffset = 5)
        pkcs8.copyInto(out, destinationOffset = 5 + spki.size)
        return out
    }

    /**
     * Decodes an [InboxKeyPair] written by [encodeKeyPairRecord], validating both the P-256 public
     * and private keys. Caller owns the returned [InboxKeyPair] and must call [InboxKeyPair.wipePrivate].
     *
     * @throws UndecryptableException when [record] is malformed or holds invalid key material.
     */
    fun decodeKeyPairRecord(record: ByteArray): InboxKeyPair {
        if (record.size < 5 + MIN_KEY_DER_BYTES * 2) {
            throw UndecryptableException("Inbox keypair record is truncated")
        }
        if (record[0] != PRIVATE_RECORD_MAGIC_0 || record[1] != PRIVATE_RECORD_MAGIC_1 || record[2] != PRIVATE_RECORD_VERSION) {
            throw UndecryptableException("Unsupported inbox keypair record header")
        }
        val spkiLen = ((record[3].toInt() and 0xFF) shl 8) or (record[4].toInt() and 0xFF)
        val pkcs8Len = record.size - 5 - spkiLen
        if (spkiLen !in MIN_KEY_DER_BYTES..MAX_KEY_DER_BYTES || pkcs8Len !in MIN_KEY_DER_BYTES..512) {
            throw UndecryptableException("Invalid key lengths in inbox keypair record")
        }
        val spki = record.copyOfRange(5, 5 + spkiLen)
        val pkcs8 = record.copyOfRange(5 + spkiLen, record.size)
        try {
            parseValidatedPublicKey(spki)
            parseValidatedPrivateKey(pkcs8)
            return InboxKeyPair(publicKeySpki = spki, privateKeyPkcs8 = pkcs8)
        } catch (e: Exception) {
            pkcs8.fill(0)
            if (e is UndecryptableException) throw e
            throw UndecryptableException("Invalid EC keypair in inbox record", e)
        }
    }

    /** True when [spki] decodes to a valid NIST P-256 point on `secp256r1` (not point at infinity). */
    fun isValidPublicKey(spki: ByteArray): Boolean = try {
        parseValidatedPublicKey(spki)
        true
    } catch (_: Exception) {
        false
    }

    /**
     * Seals [plaintext] to [recipientPublicKeySpki] for [purpose], padding the output blob to an
     * exact positive multiple of [BUCKET_BYTES] (`16,384` bytes).
     */
    fun seal(
        recipientPublicKeySpki: ByteArray,
        purpose: String,
        plaintext: ByteArray,
        random: SecureRandom = SecureRandom(),
    ): ByteArray {
        require(plaintext.size <= MAX_PAYLOAD_BYTES) { "Inbox payload exceeds limit (${plaintext.size} bytes)" }
        val recipientPub = parseValidatedPublicKey(recipientPublicKeySpki)
        val generator = KeyPairGenerator.getInstance("EC")
        generator.initialize(ECGenParameterSpec(CURVE_NAME), random)
        val ephemeral = generator.generateKeyPair()
        val ephemSpki = ephemeral.public.encoded
            ?: throw GeneralSecurityException("Ephemeral EC public key has no X.509 encoding")
        require(ephemSpki.size in MIN_KEY_DER_BYTES..MAX_KEY_DER_BYTES) { "Unexpected ephemeral SPKI length" }

        val prefixSize = MAGIC.size + 1 + 2 + ephemSpki.size
        val fixedOverhead = prefixSize + NONCE_SIZE + TAG_SIZE
        val minPlaintext = 4 + plaintext.size
        val minTotal = fixedOverhead + minPlaintext
        val targetTotal = (((minTotal + BUCKET_BYTES - 1) / BUCKET_BYTES) * BUCKET_BYTES).coerceAtLeast(BUCKET_BYTES)
        val paddedPlaintextSize = targetTotal - fixedOverhead

        val prefix = ByteArray(prefixSize)
        MAGIC.copyInto(prefix, 0)
        prefix[3] = VERSION
        prefix[4] = ((ephemSpki.size ushr 8) and 0xFF).toByte()
        prefix[5] = (ephemSpki.size and 0xFF).toByte()
        ephemSpki.copyInto(prefix, 6)

        val paddedPlaintext = ByteArray(paddedPlaintextSize)
        var sharedSecret: ByteArray? = null
        var aesKeyBytes: ByteArray? = null
        try {
            ByteBuffer.wrap(paddedPlaintext, 0, 4).putInt(plaintext.size)
            plaintext.copyInto(paddedPlaintext, destinationOffset = 4)

            sharedSecret = deriveSharedSecret(ephemeral.private, recipientPub)
            aesKeyBytes = hkdfSha256(
                ikm = sharedSecret,
                salt = ephemSpki + recipientPublicKeySpki,
                info = (HKDF_INFO_PREFIX + purpose).toByteArray(Charsets.UTF_8),
            )
            val nonce = ByteArray(NONCE_SIZE).also(random::nextBytes)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(aesKeyBytes, "AES"), GCMParameterSpec(TAG_SIZE * 8, nonce))
            cipher.updateAAD(aad(prefix, purpose))

            val out = ByteArray(targetTotal)
            prefix.copyInto(out, 0)
            nonce.copyInto(out, prefixSize)
            val written = cipher.doFinal(paddedPlaintext, 0, paddedPlaintext.size, out, prefixSize + NONCE_SIZE)
            check(prefixSize + NONCE_SIZE + written == targetTotal) { "Unexpected ciphertext length" }
            return out
        } finally {
            paddedPlaintext.fill(0)
            sharedSecret?.fill(0)
            aesKeyBytes?.fill(0)
        }
    }

    /**
     * Opens a 16 KiB-padded [blob] sealed by [seal] for [purpose] using [recipientPrivateKeyPkcs8]
     * and [recipientPublicKeySpki]. Does not modify [recipientPrivateKeyPkcs8]; caller wipes it
     * when finished ingesting all pending items.
     *
     * @throws UndecryptableException when [blob] is not a valid 16 KiB-multiple drop-box envelope,
     *   its ephemeral key is invalid, authentication fails, or padding is corrupted.
     */
    fun open(
        recipientPrivateKeyPkcs8: ByteArray,
        recipientPublicKeySpki: ByteArray,
        purpose: String,
        blob: ByteArray,
    ): ByteArray {
        if (blob.size < BUCKET_BYTES || blob.size % BUCKET_BYTES != 0 || !looksEncrypted(blob)) {
            throw UndecryptableException("Not a valid 16 KiB-aligned inbox envelope")
        }
        if (blob[MAGIC.size] != VERSION) {
            throw UndecryptableException("Unsupported inbox format version ${blob[MAGIC.size]}")
        }
        val ephemSpkiLen = ((blob[4].toInt() and 0xFF) shl 8) or (blob[5].toInt() and 0xFF)
        if (ephemSpkiLen !in MIN_KEY_DER_BYTES..MAX_KEY_DER_BYTES) {
            throw UndecryptableException("Invalid ephemeral public key length")
        }
        val prefixSize = MAGIC.size + 1 + 2 + ephemSpkiLen
        if (blob.size < prefixSize + NONCE_SIZE + 4 + TAG_SIZE) {
            throw UndecryptableException("Truncated inbox envelope")
        }
        val prefix = blob.copyOfRange(0, prefixSize)
        val ephemSpki = blob.copyOfRange(6, prefixSize)
        val ephemPub = parseValidatedPublicKey(ephemSpki)
        // Also validate the recipient public key bytes supplied for HKDF salt binding.
        parseValidatedPublicKey(recipientPublicKeySpki)
        val recipientPriv = parseValidatedPrivateKey(recipientPrivateKeyPkcs8)

        var sharedSecret: ByteArray? = null
        var aesKeyBytes: ByteArray? = null
        var paddedPlaintext: ByteArray? = null
        try {
            sharedSecret = deriveSharedSecret(recipientPriv, ephemPub)
            aesKeyBytes = hkdfSha256(
                ikm = sharedSecret,
                salt = ephemSpki + recipientPublicKeySpki,
                info = (HKDF_INFO_PREFIX + purpose).toByteArray(Charsets.UTF_8),
            )
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(
                Cipher.DECRYPT_MODE,
                SecretKeySpec(aesKeyBytes, "AES"),
                GCMParameterSpec(TAG_SIZE * 8, blob, prefixSize, NONCE_SIZE),
            )
            cipher.updateAAD(aad(prefix, purpose))
            val ciphertextOffset = prefixSize + NONCE_SIZE
            paddedPlaintext = cipher.doFinal(blob, ciphertextOffset, blob.size - ciphertextOffset)
            if (paddedPlaintext.size < 4) {
                throw UndecryptableException("Decrypted inbox payload missing length header")
            }
            val payloadLen = ByteBuffer.wrap(paddedPlaintext, 0, 4).int
            if (payloadLen < 0 || payloadLen > paddedPlaintext.size - 4) {
                throw UndecryptableException("Invalid inbox payload length $payloadLen")
            }
            var nonZeroPadding = 0
            for (index in (4 + payloadLen) until paddedPlaintext.size) {
                nonZeroPadding = nonZeroPadding or (paddedPlaintext[index].toInt() and 0xFF)
            }
            if (nonZeroPadding != 0) {
                throw UndecryptableException("Corrupted inbox padding")
            }
            return paddedPlaintext.copyOfRange(4, 4 + payloadLen)
        } catch (e: UndecryptableException) {
            throw e
        } catch (e: GeneralSecurityException) {
            throw UndecryptableException("Inbox decryption failed", e)
        } finally {
            paddedPlaintext?.fill(0)
            sharedSecret?.fill(0)
            aesKeyBytes?.fill(0)
        }
    }

    private fun deriveSharedSecret(privateKey: PrivateKey, publicKey: PublicKey): ByteArray {
        val agreement = KeyAgreement.getInstance("ECDH")
        agreement.init(privateKey)
        agreement.doPhase(publicKey, true)
        return agreement.generateSecret()
    }

    /** RFC 5869 HKDF-SHA256 deriving a single 32-byte AES-256 key and zeroing the PRK. */
    private fun hkdfSha256(ikm: ByteArray, salt: ByteArray, info: ByteArray): ByteArray {
        val extract = Mac.getInstance("HmacSHA256")
        extract.init(SecretKeySpec(salt, "HmacSHA256"))
        val prk = extract.doFinal(ikm)
        try {
            val expand = Mac.getInstance("HmacSHA256")
            expand.init(SecretKeySpec(prk, "HmacSHA256"))
            expand.update(info)
            expand.update(0x01.toByte())
            val okm = expand.doFinal()
            return if (okm.size == AES_KEY_BYTES) {
                okm
            } else {
                try {
                    okm.copyOf(AES_KEY_BYTES)
                } finally {
                    okm.fill(0)
                }
            }
        } finally {
            prk.fill(0)
        }
    }

    private fun aad(prefix: ByteArray, purpose: String): ByteArray =
        prefix + "$AAD_PREFIX$purpose".toByteArray(Charsets.UTF_8)

    private fun parseValidatedPublicKey(spki: ByteArray): ECPublicKey {
        if (spki.size !in MIN_KEY_DER_BYTES..MAX_KEY_DER_BYTES) {
            throw UndecryptableException("Unexpected EC public key size")
        }
        val key = try {
            KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(spki)) as? ECPublicKey
        } catch (e: Exception) {
            throw UndecryptableException("Malformed EC public key", e)
        } ?: throw UndecryptableException("Public key is not an ECPublicKey")

        val ref = REFERENCE_PARAMS
        val refField = ref.curve.field as? ECFieldFp ?: throw UndecryptableException("Unexpected reference curve field")
        val keyField = key.params.curve.field as? ECFieldFp ?: throw UndecryptableException("EC key does not use prime field")
        if (keyField.p != refField.p ||
            key.params.curve.a != ref.curve.a ||
            key.params.curve.b != ref.curve.b ||
            key.params.order != ref.order ||
            key.params.cofactor != ref.cofactor ||
            key.params.generator != ref.generator
        ) {
            throw UndecryptableException("EC public key is not on secp256r1")
        }
        val point = key.w
        if (point == ECPoint.POINT_INFINITY) {
            throw UndecryptableException("EC public key is point at infinity")
        }
        val p = refField.p
        val x = point.affineX
        val y = point.affineY
        if (x == null || y == null || x < BigInteger.ZERO || x >= p || y < BigInteger.ZERO || y >= p) {
            throw UndecryptableException("EC public key coordinates out of field range")
        }
        val lhs = y.multiply(y).mod(p)
        val rhs = x.modPow(BigInteger.valueOf(3L), p)
            .add(ref.curve.a.multiply(x))
            .add(ref.curve.b)
            .mod(p)
        if (lhs != rhs) {
            throw UndecryptableException("EC public key point is not on secp256r1")
        }
        return key
    }

    private fun parseValidatedPrivateKey(pkcs8: ByteArray): ECPrivateKey {
        if (pkcs8.size !in MIN_KEY_DER_BYTES..512) {
            throw UndecryptableException("Unexpected EC private key size")
        }
        val key = try {
            KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(pkcs8)) as? ECPrivateKey
        } catch (e: Exception) {
            throw UndecryptableException("Malformed EC private key", e)
        } ?: throw UndecryptableException("Private key is not an ECPrivateKey")

        val ref = REFERENCE_PARAMS
        val s = key.s
        if (s == null || s <= BigInteger.ZERO || s >= ref.order) {
            throw UndecryptableException("EC private scalar out of range")
        }
        return key
    }
}
