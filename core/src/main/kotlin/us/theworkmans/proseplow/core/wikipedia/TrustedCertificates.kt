package us.theworkmans.proseplow.core.wikipedia

import java.io.ByteArrayInputStream
import java.io.IOException
import java.net.InetAddress
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.CertificateParsingException
import java.security.cert.X509Certificate
import java.security.interfaces.DSAPublicKey
import java.security.interfaces.ECPublicKey
import java.security.interfaces.RSAPublicKey
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Base64
import javax.security.auth.x500.X500Principal

/**
 * Normalised `https` `host:port` target from which the user asks to inspect a TLS server
 * certificate in the Trusted certificates panel.
 *
 * @property host normalised lower-case DNS host, IPv4 address or bracketed IPv6 literal.
 * @property port explicit TCP port (`1..65535`), defaulting to `443`.
 */
data class CertificateTarget(
    val host: String,
    val port: Int = WikipediaEndpoint.DEFAULT_HTTPS_PORT,
) {
    init {
        require(host.isNotEmpty()) { "Host must not be empty" }
        require(port in 1..WikipediaEndpoint.MAX_PORT) { "Invalid port: $port" }
    }

    /** Host and port as always displayed on certificate records (for example `"192.168.1.50:8443"` or `"wiki.lan:443"`). */
    val hostPort: String get() = "$host:$port"

    /** Authority portion of an `https://` URI (`host` on port 443, `host:port` otherwise). */
    val authority: String
        get() = if (port == WikipediaEndpoint.DEFAULT_HTTPS_PORT) host else "$host:$port"

    /** True when [host] is a private/local IP address or LAN hostname subject to Android 17's local-network permission. */
    val usesLocalNetwork: Boolean get() = LocalNetworkHost.isLocalOrPrivateHost(host)

    /** Why an entered address could not be used to fetch an HTTPS certificate. */
    enum class InvalidReason {
        CLEARTEXT_HTTP,
        UNSUPPORTED_SCHEME,
        MISSING_HOST,
        USER_INFO_FORBIDDEN,
        INVALID_PORT,
        INVALID_SYNTAX,
    }

    /** Result of parsing user input in the Trusted certificates panel. */
    sealed interface Parsed {
        data object Blank : Parsed
        data class Valid(val target: CertificateTarget) : Parsed
        data class Invalid(val reason: InvalidReason) : Parsed
    }

    companion object {
        /**
         * Parses [raw] into a [CertificateTarget].
         *
         * Accepts either a full `https://...` URL (ignoring any path, query or fragment) or a bare
         * `host` / `host:port` shorthand (defaulting to port `443`). Explicit `http://` input is
         * rejected with [InvalidReason.CLEARTEXT_HTTP] because cleartext endpoints present no TLS
         * certificate.
         */
        fun parse(raw: String): Parsed {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return Parsed.Blank
            if (trimmed.length > WikipediaEndpoint.MAX_INPUT_LENGTH || WikipediaEndpoint.containsForbiddenChars(trimmed)) {
                return Parsed.Invalid(InvalidReason.INVALID_SYNTAX)
            }
            val schemeSep = trimmed.indexOf("://")
            val afterScheme = if (schemeSep >= 0) {
                val scheme = trimmed.substring(0, schemeSep).lowercase()
                when (scheme) {
                    "http" -> return Parsed.Invalid(InvalidReason.CLEARTEXT_HTTP)
                    "https" -> trimmed.substring(schemeSep + 3)
                    else -> return Parsed.Invalid(InvalidReason.UNSUPPORTED_SCHEME)
                }
            } else {
                trimmed
            }
            if (afterScheme.isEmpty()) return Parsed.Invalid(InvalidReason.MISSING_HOST)
            val authorityEnd = afterScheme.indexOfFirst { it == '/' || it == '?' || it == '#' }
                .let { if (it < 0) afterScheme.length else it }
            val rawAuthority = afterScheme.substring(0, authorityEnd)
            if ('@' in rawAuthority) return Parsed.Invalid(InvalidReason.USER_INFO_FORBIDDEN)

            return when (val parsed = WikipediaEndpoint.parseHostAndPort(rawAuthority)) {
                is WikipediaEndpoint.Companion.HostPortResult.Ok -> {
                    val effectivePort = if (parsed.port == WikipediaEndpoint.NO_PORT) {
                        WikipediaEndpoint.DEFAULT_HTTPS_PORT
                    } else {
                        parsed.port
                    }
                    Parsed.Valid(CertificateTarget(host = parsed.host, port = effectivePort))
                }
                is WikipediaEndpoint.Companion.HostPortResult.Fail -> Parsed.Invalid(
                    when (parsed.reason) {
                        WikipediaEndpoint.InvalidReason.MISSING_HOST -> InvalidReason.MISSING_HOST
                        WikipediaEndpoint.InvalidReason.INVALID_PORT -> InvalidReason.INVALID_PORT
                        else -> InvalidReason.INVALID_SYNTAX
                    },
                )
            }
        }
    }
}

/**
 * Seam through which `:core` or `:app` ViewModels fetch the raw X.509 leaf certificate presented by
 * a [CertificateTarget] without importing network classes outside `:app`'s `network` package.
 */
fun interface CertificateFetcher {
    /** Performs a short TLS handshake against [target] solely to capture its DER-encoded leaf certificate. */
    @Throws(IOException::class)
    suspend fun fetchLeafCertificate(target: CertificateTarget): ByteArray
}

/** Stable identifier of one pinned certificate entry (`host`, `port` and uppercase SHA-256 fingerprint). */
data class TrustedCertificateKey(
    val host: String,
    val port: Int,
    val sha256Fingerprint: String,
)

/**
 * Human-readable metadata extracted deterministically from a DER-encoded X.509 certificate.
 *
 * @property subject Distinguished Name of the certificate's subject.
 * @property issuer Distinguished Name of the certificate's issuer.
 * @property isSelfSigned true when subject and issuer principals match.
 * @property subjectAlternativeNames DNS names and IP literals listed in the certificate's SAN extension.
 * @property notBeforeMillis start of the certificate's validity window, in epoch milliseconds.
 * @property notAfterMillis end of the certificate's validity window, in epoch milliseconds.
 * @property notBeforeUtc deterministic UTC date string (`yyyy-MM-dd HH:mm UTC`) for [notBeforeMillis].
 * @property notAfterUtc deterministic UTC date string (`yyyy-MM-dd HH:mm UTC`) for [notAfterMillis].
 * @property publicKeyAlgorithm public-key algorithm name (for example `"RSA"` or `"EC"`).
 * @property publicKeyBits key size in bits when known, or null for algorithms without a bit length.
 * @property serialNumberHex colon-separated uppercase hexadecimal serial number.
 * @property sha256Fingerprint colon-separated uppercase 32-byte SHA-256 fingerprint of the DER certificate.
 */
data class CertificateDetails(
    val subject: String,
    val issuer: String,
    val isSelfSigned: Boolean,
    val subjectAlternativeNames: List<String>,
    val notBeforeMillis: Long,
    val notAfterMillis: Long,
    val notBeforeUtc: String,
    val notAfterUtc: String,
    val publicKeyAlgorithm: String,
    val publicKeyBits: Int?,
    val serialNumberHex: String,
    val sha256Fingerprint: String,
) {
    /** True when [nowMillis] is past [notAfterMillis]. */
    fun isExpired(nowMillis: Long): Boolean = nowMillis > notAfterMillis

    /** True when [nowMillis] is earlier than [notBeforeMillis]. */
    fun isNotYetValid(nowMillis: Long): Boolean = nowMillis < notBeforeMillis

    /**
     * Checks whether this certificate's SANs (or Subject Common Name when no SANs of that type
     * exist) cover [targetHost], so the UI can warn the user before pinning a mismatched cert.
     */
    fun matchesHost(targetHost: String): Boolean =
        CertificateInspector.certificateMatchesHost(targetHost, subject, subjectAlternativeNames)
}

/**
 * One user-trusted TLS leaf certificate stored encrypted in the app's private data and pinned
 * strictly to [host] and [port].
 */
data class TrustedCertificate(
    val host: String,
    val port: Int,
    val trustedAtMillis: Long,
    val derBase64: String,
    val details: CertificateDetails,
) {
    /** Unique key of this pinned certificate. */
    val key: TrustedCertificateKey get() = TrustedCertificateKey(host, port, details.sha256Fingerprint)

    /** Display label `host:port`. */
    val hostPort: String get() = "$host:$port"

    private val sha256Bytes: ByteArray = CertificateInspector.sha256Bytes(Base64.getDecoder().decode(derBase64))

    /** Raw DER-encoded X.509 certificate bytes. */
    fun derBytes(): ByteArray = Base64.getDecoder().decode(derBase64)

    /**
     * True when [targetHost] and [targetPort] match this pin's exact `host:port` and [peerLeafDer]
     * has the exact pinned SHA-256 digest (compared in constant time).
     */
    fun matchesPeerLeaf(targetHost: String, targetPort: Int, peerLeafDer: ByteArray): Boolean {
        if (!host.equals(targetHost, ignoreCase = true) || port != targetPort) return false
        val peerDigest = CertificateInspector.sha256Bytes(peerLeafDer)
        return MessageDigest.isEqual(sha256Bytes, peerDigest)
    }
}

/** Parses DER-encoded X.509 certificates and computes their fingerprints and host-match checks. */
object CertificateInspector {

    private const val SAN_DNS_NAME = 2
    private const val SAN_IP_ADDRESS = 7
    private const val HEX = "0123456789ABCDEF"

    private val UTC_FORMATTER: DateTimeFormatter =
        DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm 'UTC'").withZone(ZoneOffset.UTC)

    private val IPV4_RE = Regex("""^\d{1,3}(?:\.\d{1,3}){3}$""")

    /** Parses [derBytes] as an X.509 certificate and returns its [CertificateDetails]. */
    @Throws(CertificateException::class)
    fun inspect(derBytes: ByteArray): CertificateDetails {
        if (derBytes.isEmpty()) throw CertificateException("Empty certificate.")
        val factory = CertificateFactory.getInstance("X.509")
        val cert = (factory.generateCertificate(ByteArrayInputStream(derBytes)) as? X509Certificate)
            ?: throw CertificateException("Not an X.509 certificate.")
        // Re-hash the exact DER bytes provided so the fingerprint matches what was received on the wire.
        val sha256 = formatColonHex(sha256Bytes(derBytes))
        val subject = formatPrincipal(cert.subjectX500Principal)
        val issuer = formatPrincipal(cert.issuerX500Principal)
        val selfSigned = cert.subjectX500Principal == cert.issuerX500Principal
        val sans = extractSubjectAltNames(cert)
        val notBefore = cert.notBefore.time
        val notAfter = cert.notAfter.time
        val key = cert.publicKey
        val keyBits = when (key) {
            is RSAPublicKey -> key.modulus.bitLength()
            is ECPublicKey -> key.params?.order?.bitLength()
            is DSAPublicKey -> key.params?.p?.bitLength()
            else -> null
        }
        val serialBytes = cert.serialNumber.toByteArray().let { raw ->
            if (raw.size > 1 && raw[0].toInt() == 0) raw.copyOfRange(1, raw.size) else raw
        }
        return CertificateDetails(
            subject = subject.ifEmpty { "(empty)" },
            issuer = issuer.ifEmpty { "(empty)" },
            isSelfSigned = selfSigned,
            subjectAlternativeNames = sans,
            notBeforeMillis = notBefore,
            notAfterMillis = notAfter,
            notBeforeUtc = formatUtcMillis(notBefore),
            notAfterUtc = formatUtcMillis(notAfter),
            publicKeyAlgorithm = key.algorithm.orEmpty().ifEmpty { "Unknown" },
            publicKeyBits = keyBits,
            serialNumberHex = formatColonHex(serialBytes),
            sha256Fingerprint = sha256,
        )
    }

    /** Constructs a [TrustedCertificate] from validated `(host, port)` and raw [derBytes]. */
    @Throws(CertificateException::class)
    fun fromDer(host: String, port: Int, trustedAtMillis: Long, derBytes: ByteArray): TrustedCertificate {
        val target = when (val parsed = CertificateTarget.parse("https://${if (port == 443) host else "$host:$port"}")) {
            is CertificateTarget.Parsed.Valid -> parsed.target
            else -> throw CertificateException("Invalid certificate host or port: $host:$port")
        }
        val details = inspect(derBytes)
        val b64 = Base64.getEncoder().encodeToString(derBytes)
        return TrustedCertificate(
            host = target.host,
            port = target.port,
            trustedAtMillis = trustedAtMillis,
            derBase64 = b64,
            details = details,
        )
    }

    /** Computes the raw 32-byte SHA-256 digest of [bytes]. */
    fun sha256Bytes(bytes: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(bytes)

    /** Formats epoch milliseconds as `yyyy-MM-dd HH:mm UTC`. */
    fun formatUtcMillis(epochMillis: Long): String =
        UTC_FORMATTER.format(Instant.ofEpochMilli(epochMillis))

    internal fun formatColonHex(bytes: ByteArray): String {
        if (bytes.isEmpty()) return ""
        val out = StringBuilder(bytes.size * 3 - 1)
        for ((index, raw) in bytes.withIndex()) {
            if (index > 0) out.append(':')
            val b = raw.toInt() and 0xFF
            out.append(HEX[b ushr 4]).append(HEX[b and 0x0F])
        }
        return out.toString()
    }

    private fun formatPrincipal(principal: X500Principal?): String =
        principal?.getName(X500Principal.RFC2253).orEmpty()

    private fun extractSubjectAltNames(cert: X509Certificate): List<String> {
        val rawCollection = try {
            cert.subjectAlternativeNames
        } catch (_: CertificateParsingException) {
            null
        } ?: return emptyList()
        val out = ArrayList<String>()
        for (entry in rawCollection) {
            if (entry == null || entry.size < 2) continue
            val type = entry[0] as? Int ?: continue
            val value = entry[1]?.toString()?.trim()?.takeIf { it.isNotEmpty() } ?: continue
            when (type) {
                SAN_DNS_NAME -> out += value.lowercase()
                SAN_IP_ADDRESS -> out += normalizeIpString(value)
            }
        }
        return out.distinct()
    }

    internal fun certificateMatchesHost(targetHost: String, subjectRfc2253: String, sans: List<String>): Boolean {
        val cleanHost = targetHost.trim().lowercase()
        val isIpv6 = cleanHost.startsWith('[') && cleanHost.endsWith(']')
        val unbracketedHost = if (isIpv6) cleanHost.substring(1, cleanHost.length - 1) else cleanHost
        val isIpLiteral = isIpv6 || IPV4_RE.matches(unbracketedHost)

        if (isIpLiteral) {
            val targetIp = normalizeIpString(unbracketedHost)
            if (sans.isNotEmpty()) {
                return sans.any { san -> normalizeIpString(san) == targetIp }
            }
            val cn = extractCommonName(subjectRfc2253)?.lowercase() ?: return false
            return normalizeIpString(cn.removeSurrounding("[", "]")) == targetIp
        }

        val dnsSans = sans.filterNot { IPV4_RE.matches(it) || ':' in it }
        if (dnsSans.isNotEmpty()) {
            return dnsSans.any { pattern -> dnsMatches(cleanHost, pattern.lowercase()) }
        }
        val cn = extractCommonName(subjectRfc2253)?.lowercase() ?: return false
        return dnsMatches(cleanHost, cn)
    }

    private fun normalizeIpString(raw: String): String = try {
        if (':' in raw || IPV4_RE.matches(raw)) {
            InetAddress.getByName(raw).hostAddress?.lowercase() ?: raw.lowercase()
        } else {
            raw.lowercase()
        }
    } catch (_: Exception) {
        raw.lowercase()
    }

    private fun dnsMatches(host: String, pattern: String): Boolean {
        if (host == pattern) return true
        if (pattern.startsWith("*.") && pattern.indexOf('.', startIndex = 2) > 2) {
            val suffix = pattern.substring(1) // ".example.com"
            if (host.endsWith(suffix)) {
                val prefix = host.substring(0, host.length - suffix.length)
                return prefix.isNotEmpty() && '.' !in prefix
            }
        }
        return false
    }

    private fun extractCommonName(rfc2253: String): String? {
        // RFC 2253 places the most specific RDN first, e.g. "CN=wiki.lan,O=Home".
        var i = 0
        while (i < rfc2253.length) {
            val start = i
            var escaped = false
            var inQuotes = false
            while (i < rfc2253.length) {
                val ch = rfc2253[i]
                if (escaped) {
                    escaped = false
                } else if (ch == '\\') {
                    escaped = true
                } else if (ch == '"') {
                    inQuotes = !inQuotes
                } else if ((ch == ',' || ch == '+') && !inQuotes) {
                    break
                }
                i++
            }
            val rdn = rfc2253.substring(start, i).trim()
            if (rdn.startsWith("CN=", ignoreCase = true)) {
                val rawVal = rdn.substring(3).trim().removeSurrounding("\"")
                val unescaped = StringBuilder(rawVal.length)
                var j = 0
                while (j < rawVal.length) {
                    if (rawVal[j] == '\\' && j + 1 < rawVal.length) {
                        unescaped.append(rawVal[j + 1])
                        j += 2
                    } else {
                        unescaped.append(rawVal[j])
                        j++
                    }
                }
                return unescaped.toString().takeIf { it.isNotEmpty() }
            }
            i++
        }
        return null
    }
}
