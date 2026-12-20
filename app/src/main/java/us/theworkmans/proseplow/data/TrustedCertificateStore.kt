package us.theworkmans.proseplow.data

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import us.theworkmans.proseplow.core.wikipedia.CertificateInspector
import us.theworkmans.proseplow.core.wikipedia.TrustedCertificate
import us.theworkmans.proseplow.core.wikipedia.TrustedCertificateKey
import us.theworkmans.proseplow.core.wikipedia.WikipediaEndpoint
import us.theworkmans.proseplow.security.KeyDestroyedException
import java.io.IOException
import java.security.cert.CertificateException
import java.util.Base64

/**
 * Stored JSON representation of user-trusted TLS leaf certificates inside `trusted-certs.enc`.
 *
 * ```
 * {"schemaVersion": 1, "certificates": [
 *     {"host": "192.168.1.50", "port": 8443, "trustedAtMillis": 1700000000000,
 *      "sha256": "AA:BB:...", "derBase64": "..."}]}
 * ```
 *
 * Every entry is re-parsed as an X.509 DER certificate on load and checked against its stored
 * SHA-256 fingerprint so damaged records are detected, backed up to `kept/` and skipped rather
 * than silently accepted.
 */
object TrustedCertificatesCodec {

    const val SCHEMA_VERSION: Int = 1

    sealed interface Decoded {
        data class Readable(
            val certificates: List<TrustedCertificate>,
            val schemaVersion: Int,
            val skippedEntries: Int = 0,
        ) : Decoded {
            val complete: Boolean get() = skippedEntries == 0 && schemaVersion <= SCHEMA_VERSION
        }

        data object Unreadable : Decoded
    }

    fun encode(certificates: List<TrustedCertificate>): String = buildJsonObject {
        put("schemaVersion", SCHEMA_VERSION)
        putJsonArray("certificates") {
            for (cert in certificates) {
                add(
                    buildJsonObject {
                        put("host", cert.host)
                        put("port", cert.port)
                        put("trustedAtMillis", cert.trustedAtMillis)
                        put("sha256", cert.details.sha256Fingerprint)
                        put("derBase64", cert.derBase64)
                    },
                )
            }
        }
    }.toString()

    fun decode(text: String): Decoded {
        val root = try {
            Json.parseToJsonElement(text) as? JsonObject
        } catch (_: IllegalArgumentException) {
            null
        } ?: return Decoded.Unreadable
        val version = (root["schemaVersion"] as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull
            ?: return Decoded.Unreadable
        if (version < 1) return Decoded.Unreadable
        val storedList = root["certificates"] as? JsonArray ?: return Decoded.Unreadable

        var skipped = 0
        val out = ArrayList<TrustedCertificate>(storedList.size)
        val seenKeys = HashSet<TrustedCertificateKey>()

        for (item in storedList) {
            val obj = item as? JsonObject
            if (obj == null) {
                skipped++
                continue
            }
            val host = (obj["host"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim().orEmpty()
            val port = (obj["port"] as? JsonPrimitive)?.takeUnless { it.isString }?.content?.toIntOrNull()
            val trustedAt = (obj["trustedAtMillis"] as? JsonPrimitive)?.takeUnless { it.isString }?.content?.toLongOrNull()
            val derBase64 = (obj["derBase64"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim().orEmpty()
            val expectedSha = (obj["sha256"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()
            if (obj["sha256"] != null && expectedSha == null) {
                skipped++
                continue
            }
            if (host.isEmpty() || port == null || port !in 1..WikipediaEndpoint.MAX_PORT ||
                trustedAt == null || trustedAt < 0L || derBase64.isEmpty()
            ) {
                skipped++
                continue
            }
            val built = try {
                val der = Base64.getDecoder().decode(derBase64)
                CertificateInspector.fromDer(host, port, trustedAt, der)
            } catch (_: IllegalArgumentException) {
                null
            } catch (_: CertificateException) {
                null
            }
            if (built == null || (expectedSha != null && !expectedSha.equals(built.details.sha256Fingerprint, ignoreCase = true))) {
                skipped++
                continue
            }
            if (seenKeys.add(built.key)) {
                out += built
            }
        }
        return Decoded.Readable(out, version, skipped)
    }
}

/**
 * Encrypted store of user-trusted TLS leaf certificates (`files/trusted-certs.enc`), sealed with
 * AES-256-GCM under the `trusted-certs` purpose so certificates cannot be added, modified or
 * swapped outside an unlocked session.
 */
class TrustedCertificateStore private constructor(
    private val file: SealedFile,
    private val writer: CoalescingWriter,
    initial: List<TrustedCertificate>,
    issue: LoadIssue?,
) {
    /** What went wrong when loading `trusted-certs.enc` at unlock. */
    enum class LoadIssue {
        /** The file could not be decrypted or parsed; no custom certificates are trusted. */
        UNREADABLE,

        /** Some entries could not be read, or a newer version of the app wrote the file. */
        PARTLY_READ,
    }

    private val _certificates = MutableStateFlow(initial)
    val certificates: StateFlow<List<TrustedCertificate>> = _certificates.asStateFlow()

    private val _loadIssue = MutableStateFlow(issue)
    val loadIssue: StateFlow<LoadIssue?> = _loadIssue.asStateFlow()

    fun loadIssueShown() {
        _loadIssue.value = null
    }

    /** Pins [certificate] for its exact `host:port`, placing it first and persisting urgently. */
    @Synchronized
    fun trust(certificate: TrustedCertificate) {
        val current = _certificates.value
        val updated = buildList(current.size + 1) {
            add(certificate)
            for (existing in current) {
                if (existing.key != certificate.key) add(existing)
            }
        }
        if (updated == current) return
        persist(updated)
    }

    /** Removes every certificate whose key is in [keys] and persists urgently. */
    @Synchronized
    fun remove(keys: Set<TrustedCertificateKey>) {
        if (keys.isEmpty()) return
        val current = _certificates.value
        val updated = current.filterNot { it.key in keys }
        if (updated.size == current.size) return
        persist(updated)
    }

    /** Removes all user-trusted certificates and persists urgently. */
    @Synchronized
    fun removeAll() {
        if (_certificates.value.isEmpty()) return
        persist(emptyList())
    }

    private fun persist(updated: List<TrustedCertificate>) {
        _certificates.value = updated
        val encoded = TrustedCertificatesCodec.encode(updated).toByteArray(Charsets.UTF_8)
        writer.submit(WRITER_KEY, urgent = true) { file.write(encoded) }
    }

    companion object {
        const val WRITER_KEY: String = "trusted-certs"

        /** Reads and decrypts `trusted-certs.enc` when opening an unlocked session. */
        @Throws(IOException::class)
        fun open(
            file: SealedFile,
            writer: CoalescingWriter,
        ): TrustedCertificateStore {
            val decoded = when (val read = file.read()) {
                SealedRead.Missing -> return TrustedCertificateStore(file, writer, emptyList(), issue = null)
                SealedRead.Undecryptable -> TrustedCertificatesCodec.Decoded.Unreadable
                is SealedRead.Opened -> TrustedCertificatesCodec.decode(read.plaintext.toString(Charsets.UTF_8))
            }
            if (decoded is TrustedCertificatesCodec.Decoded.Readable && decoded.complete) {
                file.contentUnderstood()
                return TrustedCertificateStore(file, writer, decoded.certificates, issue = null)
            }
            try {
                file.keepCopy()
            } catch (e: KeyDestroyedException) {
                throw e
            } catch (_: IOException) {
                // First write will retry keepCopy() before replacing the file.
            }
            return when (decoded) {
                is TrustedCertificatesCodec.Decoded.Readable ->
                    TrustedCertificateStore(file, writer, decoded.certificates, LoadIssue.PARTLY_READ)
                TrustedCertificatesCodec.Decoded.Unreadable ->
                    TrustedCertificateStore(file, writer, emptyList(), LoadIssue.UNREADABLE)
            }
        }
    }
}
