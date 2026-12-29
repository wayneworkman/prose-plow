package us.theworkmans.proseplow.core.usb

import java.io.Closeable
import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Signature
import java.security.interfaces.RSAPublicKey
import java.security.spec.RSAKeyGenParameterSpec
import java.util.Base64

/**
 * Ephemeral in-memory 2,048-bit RSA keypair for one ADB USB host sharing session.
 *
 * The keypair exists strictly in memory and is never persisted to disk, so the host phone retains
 * no standing ADB credentials for the recipient phone once the transfer completes, is cancelled,
 * or locks. Calling [close] zeroes the encoded 524-byte Android public-key structure, destroys the
 * underlying [PrivateKey] where the JCA provider supports [javax.security.auth.Destroyable], drops
 * the private-key reference, and refuses all further signing or public-key export calls.
 *
 * Protocol invariants required by Android's `adbd`:
 * 1. `ADB_AUTH_SIGNATURE` (`arg0 = 2`): `adbd` passes the 20-byte `ADB_AUTH_TOKEN` directly as the
 *    pre-hashed SHA-1 digest into BoringSSL `RSA_verify(NID_sha1, token, 20, ...)`. Signing with
 *    `SHA1withRSA` would hash the 20-byte token a second time and fail verification; instead,
 *    [signToken] prepends the standard 15-byte PKCS#1 v1.5 SHA-1 `DigestInfo` DER prefix to the
 *    20-byte token (35 bytes in total) and signs with `NONEwithRSA`.
 * 2. `ADB_AUTH_RSAPUBLICKEY` (`arg0 = 3`): [publicKeyPayload] encodes the 524-byte little-endian
 *    AOSP `RSAPublicKey` structure (`modulus_size_words = 64`, Montgomery `n0inv = -n^-1 mod 2^32`,
 *    256-byte little-endian `modulus`, 256-byte little-endian `rr = 2^4096 mod n`, and
 *    `exponent = 65537`), Base64-encodes it, and appends `" proseplow@android\u0000"`.
 */
class AdbRsaKey private constructor(
    privateKey: PrivateKey,
    val publicKey: RSAPublicKey,
) : Closeable {

    private val lock = Any()
    private var privateKeyRef: PrivateKey? = privateKey
    private val androidPubkeyStruct: ByteArray = encodeAndroidPublicKeyStruct(publicKey)

    @Volatile
    private var wiped: Boolean = false

    /** True once [close] has wiped this session keypair. */
    val isWiped: Boolean
        get() = wiped

    /**
     * Signs a 20-byte `ADB_AUTH_TOKEN` payload using PKCS#1 v1.5 type-01 padding over the 15-byte
     * SHA-1 `DigestInfo` DER header concatenated with the raw 20-byte [token].
     */
    fun signToken(token: ByteArray): ByteArray = synchronized(lock) {
        check(!wiped) { "ADB ephemeral RSA key has been wiped" }
        val priv = checkNotNull(privateKeyRef) { "ADB ephemeral RSA key has been wiped" }
        require(token.size == ADB_TOKEN_BYTES) {
            "ADB auth token must be $ADB_TOKEN_BYTES bytes, got ${token.size}"
        }
        val digestInfo = ByteArray(SHA1_DIGEST_INFO_PREFIX.size + ADB_TOKEN_BYTES)
        try {
            SHA1_DIGEST_INFO_PREFIX.copyInto(digestInfo, destinationOffset = 0)
            token.copyInto(digestInfo, destinationOffset = SHA1_DIGEST_INFO_PREFIX.size)
            val signer = Signature.getInstance("NONEwithRSA")
            signer.initSign(priv)
            signer.update(digestInfo)
            val signature = signer.sign()
            check(signature.size == RSA_MODULUS_BYTES) {
                "Unexpected RSA-2048 signature length ${signature.size}"
            }
            signature
        } finally {
            digestInfo.fill(0)
        }
    }

    /** Returns a defensive copy of the 524-byte little-endian Android `RSAPublicKey` structure. */
    fun androidPublicKeyBytes(): ByteArray = synchronized(lock) {
        check(!wiped) { "ADB ephemeral RSA key has been wiped" }
        androidPubkeyStruct.copyOf()
    }

    /**
     * Returns the null-terminated `ADB_AUTH_RSAPUBLICKEY` wire payload:
     * `Base64(524-byte RSAPublicKey) + " " + comment + "\u0000"`.
     */
    fun publicKeyPayload(comment: String = DEFAULT_KEY_COMMENT): ByteArray = synchronized(lock) {
        check(!wiped) { "ADB ephemeral RSA key has been wiped" }
        require(comment.isNotEmpty() && comment.all { it.code in 0x21..0x7E }) {
            "ADB public-key comment must be non-empty printable ASCII without whitespace"
        }
        val encoded = Base64.getEncoder().encodeToString(androidPubkeyStruct)
        "$encoded $comment\u0000".toByteArray(Charsets.US_ASCII)
    }

    /** Zeroes cached encoded key material and drops the in-memory private key. */
    override fun close() = synchronized(lock) {
        wiped = true
        androidPubkeyStruct.fill(0)
        val priv = privateKeyRef
        privateKeyRef = null
        if (priv != null) {
            runCatching { priv.destroy() }
        }
    }

    companion object {
        const val RSA_MODULUS_BITS: Int = 2048
        const val RSA_MODULUS_BYTES: Int = RSA_MODULUS_BITS / 8
        const val RSA_MODULUS_WORDS: Int = RSA_MODULUS_BYTES / 4
        const val ANDROID_PUBKEY_STRUCT_BYTES: Int = 4 + 4 + RSA_MODULUS_BYTES + RSA_MODULUS_BYTES + 4
        const val ADB_TOKEN_BYTES: Int = 20
        const val DEFAULT_KEY_COMMENT: String = "proseplow@android"

        private val TWO_POW_32: BigInteger = BigInteger.ONE.shiftLeft(32)
        private val TWO_POW_4096: BigInteger = BigInteger.ONE.shiftLeft(RSA_MODULUS_BITS * 2)
        private val EXPONENT_F4: BigInteger = BigInteger.valueOf(65537L)
        private val EXPONENT_3: BigInteger = BigInteger.valueOf(3L)

        /**
         * ASN.1 DER `DigestInfo` header for SHA-1 (RFC 8017 Section 9.2):
         * `30 21 30 09 06 05 2b 0e 03 02 1a 05 00 04 14` (15 bytes).
         */
        internal val SHA1_DIGEST_INFO_PREFIX: ByteArray = byteArrayOf(
            0x30,
            0x21,
            0x30,
            0x09,
            0x06,
            0x05,
            0x2b,
            0x0e,
            0x03,
            0x02,
            0x1a,
            0x05,
            0x00,
            0x04,
            0x14,
        )

        /** Generates a fresh ephemeral 2,048-bit RSA keypair (`e = 65537`) in RAM. */
        fun generate(random: SecureRandom = SecureRandom()): AdbRsaKey {
            val generator = KeyPairGenerator.getInstance("RSA")
            generator.initialize(RSAKeyGenParameterSpec(RSA_MODULUS_BITS, RSAKeyGenParameterSpec.F4), random)
            val pair = generator.generateKeyPair()
            val pub = pair.public as? RSAPublicKey
                ?: throw IllegalStateException("RSA KeyPairGenerator did not produce an RSAPublicKey")
            return AdbRsaKey(pair.private, pub)
        }

        /**
         * Encodes [publicKey] into the exact 524-byte little-endian `RSAPublicKey` structure
         * expected by AOSP `libcrypto_utils` (`android_pubkey_decode`).
         */
        fun encodeAndroidPublicKeyStruct(publicKey: RSAPublicKey): ByteArray {
            val n = publicKey.modulus
            val e = publicKey.publicExponent
            require(n.signum() > 0 && n.bitLength() == RSA_MODULUS_BITS && n.testBit(0)) {
                "ADB requires an odd $RSA_MODULUS_BITS-bit RSA modulus, got ${n.bitLength()} bits"
            }
            require(e == EXPONENT_F4 || e == EXPONENT_3) {
                "ADB RSAPublicKey supports exponent 3 or 65537, got $e"
            }

            // Montgomery parameter: n * n0inv == -1 (mod 2^32), so n0inv = (-n)^-1 mod 2^32.
            val negNMod32 = BigInteger.ZERO.subtract(n).mod(TWO_POW_32)
            val n0invLong = negNMod32.modInverse(TWO_POW_32).toLong() and 0xFFFFFFFFL
            val lowWordProduct = ((n.toLong() and 0xFFFFFFFFL) * n0invLong) and 0xFFFFFFFFL
            check(lowWordProduct == 0xFFFFFFFFL) { "Montgomery n0inv invariant failed" }

            val rr = TWO_POW_4096.mod(n)
            val modulusLe = bigIntToLittleEndian(n, RSA_MODULUS_BYTES)
            val rrLe = bigIntToLittleEndian(rr, RSA_MODULUS_BYTES)

            val out = ByteArray(ANDROID_PUBKEY_STRUCT_BYTES)
            ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN).apply {
                putInt(RSA_MODULUS_WORDS)
                putInt(n0invLong.toInt())
                put(modulusLe)
                put(rrLe)
                putInt(e.toInt())
            }
            return out
        }

        internal fun bigIntToLittleEndian(value: BigInteger, sizeBytes: Int): ByteArray {
            require(value.signum() >= 0) { "Negative BigInteger cannot be encoded unsigned" }
            val be = value.toByteArray()
            val start = if (be.size > 1 && be[0] == 0.toByte()) 1 else 0
            val significant = be.size - start
            require(significant <= sizeBytes) {
                "BigInteger requires $significant bytes, exceeding $sizeBytes-byte field"
            }
            val le = ByteArray(sizeBytes)
            for (i in 0 until significant) {
                le[i] = be[be.size - 1 - i]
            }
            return le
        }
    }
}
