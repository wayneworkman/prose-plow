package us.theworkmans.proseplow.core.web

import kotlinx.serialization.Serializable
import java.net.IDN
import java.net.InetAddress
import java.net.URI

/**
 * Normalisation, validation and subdomain-aware matching for entries in the user's encrypted Web
 * fetch `Allowed domains` list.
 *
 * A DNS domain entry such as `"example.com"` matches both `"example.com"` and any subdomain
 * `"*.example.com"` (for example `"docs.example.com"`), while never matching unrelated suffixes
 * such as `"badexample.com"`. IPv4 literals, bracketed IPv6 literals and `"localhost"` match only
 * themselves.
 */
object WebDomain {

    const val MAX_DOMAIN_LENGTH: Int = 253
    const val MAX_ALLOWED_DOMAINS: Int = 500

    private val IPV4_RE = Regex("""^(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})$""")

    /** Outcome of parsing user input in the Allowed domains panel. */
    sealed interface Parsed {
        data object Blank : Parsed
        data class Valid(val domain: String) : Parsed
        data object Invalid : Parsed
    }

    /** Parses [raw] into a canonical lowercase ASCII domain (or IPv4 / bracketed IPv6 literal). */
    fun parse(raw: String): Parsed {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return Parsed.Blank
        val normalized = normalize(trimmed) ?: return Parsed.Invalid
        return Parsed.Valid(normalized)
    }

    /**
     * Normalises [raw] to a canonical lowercase ASCII host suitable for `allowedDomains`, or
     * returns null when [raw] is not a valid domain or IP literal (for example if it includes a
     * scheme, port, path, userinfo, spaces or bare top-level domain).
     */
    fun normalize(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed.length > MAX_DOMAIN_LENGTH + 4) return null
        if (WebUrl.containsForbiddenChars(trimmed)) return null
        if ("://" in trimmed || '/' in trimmed || '?' in trimmed || '#' in trimmed || '@' in trimmed || '\\' in trimmed) {
            return null
        }

        if (trimmed.startsWith('[')) {
            if (!trimmed.endsWith(']')) return null
            return normalizeBracketedIpv6(trimmed)
        }
        if (':' in trimmed) return null

        val withoutWildcard = if (trimmed.startsWith("*.")) trimmed.substring(2) else trimmed
        val unrooted = if (withoutWildcard.endsWith('.') && !withoutWildcard.endsWith("..") &&
            withoutWildcard.any { it !in '0'..'9' && it != '.' }
        ) {
            withoutWildcard.dropLast(1)
        } else {
            withoutWildcard
        }
        if (unrooted.isEmpty()) return null
        if (unrooted.equals("localhost", ignoreCase = true)) {
            return if (trimmed.startsWith("*.")) null else "localhost"
        }

        // Purely numeric dot-separated labels must be a canonical 4-octet IPv4 address.
        if (unrooted.all { it in '0'..'9' || it == '.' }) {
            if (trimmed.startsWith("*.")) return null
            return normalizeIpv4Literal(unrooted)
        }

        val ascii = try {
            IDN.toASCII(unrooted, IDN.ALLOW_UNASSIGNED).lowercase()
        } catch (_: IllegalArgumentException) {
            return null
        }
        if (ascii.isEmpty() || ascii.length > MAX_DOMAIN_LENGTH) return null
        if (ascii.startsWith('.') || ascii.endsWith('.')) return null
        val labels = ascii.split('.')
        if (labels.size < 2) return null
        for (label in labels) {
            if (label.isEmpty() || label.length > 63 || label.startsWith('-') || label.endsWith('-')) {
                return null
            }
            if (!label.all { it in 'a'..'z' || it in '0'..'9' || it == '-' }) {
                return null
            }
        }
        val tld = labels.last()
        if (tld.length < 2 || tld.all { it in '0'..'9' }) return null
        return ascii
    }

    /**
     * True when [rawHost] is covered by [allowedDomain] (both normalised: exact match for IPv4,
     * IPv6 and `localhost`, and exact or `*.domain` subdomain match for DNS domains).
     */
    fun matchesAllowed(rawHost: String, allowedDomain: String): Boolean {
        val normAllowed = normalize(allowedDomain) ?: return false
        val normHost = normalizeHostForMatch(rawHost) ?: return false
        if (normHost == normAllowed) return true
        if (isExactOnlyEntry(normAllowed)) return false
        return normHost.length > normAllowed.length + 1 && normHost.endsWith(".$normAllowed")
    }

    private fun isExactOnlyEntry(normalized: String): Boolean =
        normalized == "localhost" ||
            (normalized.startsWith('[') && normalized.endsWith(']')) ||
            IPV4_RE.matches(normalized)

    private fun normalizeHostForMatch(rawHost: String): String? {
        val trimmed = rawHost.trim()
        if (trimmed.isEmpty()) return null
        if (trimmed.startsWith('[') && trimmed.endsWith(']')) return normalizeBracketedIpv6(trimmed)
        if (trimmed.all { it in '0'..'9' || it == '.' }) return normalizeIpv4Literal(trimmed)
        val unrooted = if (trimmed.endsWith('.') && !trimmed.endsWith("..")) trimmed.dropLast(1) else trimmed
        if (unrooted.equals("localhost", ignoreCase = true)) return "localhost"
        return try {
            IDN.toASCII(unrooted, IDN.ALLOW_UNASSIGNED).lowercase()
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    internal fun normalizeIpv4Literal(raw: String): String? {
        val match = IPV4_RE.matchEntire(raw) ?: return null
        for (idx in 1..4) {
            val part = match.groupValues[idx]
            if (part.length > 1 && part.startsWith('0')) return null
            val num = part.toIntOrNull() ?: return null
            if (num !in 0..255) return null
        }
        return raw
    }

    internal fun normalizeBracketedIpv6(raw: String): String? {
        if (!raw.startsWith('[') || !raw.endsWith(']') || raw.length <= 2) return null
        val inside = raw.substring(1, raw.length - 1)
        if (':' !in inside || '%' in inside) return null
        if (!inside.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' || it == ':' || it == '.' }) {
            return null
        }
        return try {
            val uri = URI("https://[${inside.lowercase()}]")
            if (uri.host == null) null else "[${inside.lowercase()}]"
        } catch (_: Exception) {
            null
        }
    }
}

/**
 * User-configured preferences for the Web fetch tool stored encrypted in `settings.enc`.
 *
 * @property allowedDomains normalised lowercase ASCII domains (matching exact host and subdomains).
 * @property allowAllDomains when true, waives both the allowed-domains gate and the URL-provenance
 *   confirmation prompt (**off** by default).
 * @property blockPrivateAddresses when true, blocks loopback, RFC 1918 LAN, link-local, CGNAT,
 *   multicast, unspecified and IPv6 ULA/local addresses on every hop (**on** by default).
 * @property allowWhileLocked when true, lets armed countdown timers and recurring schedules for
 *   models with Web fetch turned on fetch URLs permitted without a confirmation prompt while the
 *   app is locked (**off** by default).
 */
@Serializable
data class WebFetchPreferences(
    val allowedDomains: List<String> = emptyList(),
    val allowAllDomains: Boolean = false,
    val blockPrivateAddresses: Boolean = true,
    val allowWhileLocked: Boolean = false,
) {
    /** True when all Web fetch settings match their secure defaults so nothing needs to be written to `settings.enc`. */
    val isDefault: Boolean
        get() = allowedDomains.isEmpty() && !allowAllDomains && blockPrivateAddresses && !allowWhileLocked

    /** True when [host] matches at least one entry in [allowedDomains]. */
    fun isDomainAllowed(host: String): Boolean =
        allowedDomains.any { entry -> WebDomain.matchesAllowed(host, entry) }
}

/**
 * Validated `https://` or `http://` web URL with canonical host, port and provenance key,
 * preventing userinfo credentials, control/bidirectional characters, non-HTTP schemes, and
 * non-canonical numeric IP bypasses (`0177.0.0.1`, `127.1`, `2130706433`, `0x7f000001`).
 */
data class WebUrl(
    val scheme: String,
    val host: String,
    val port: Int = NO_PORT,
    val rawPath: String = "/",
    val rawQuery: String? = null,
) {
    init {
        require(scheme == "https" || scheme == "http") { "Unsupported scheme: $scheme" }
        require(host.isNotEmpty()) { "Host must not be empty" }
        require(port == NO_PORT || port in 1..MAX_PORT) { "Invalid port: $port" }
        require(rawPath.startsWith('/')) { "Path must start with '/'" }
    }

    /** Unbracketed hostname or IP literal suitable for DNS resolution (`InetAddress.getAllByName`). */
    val unbracketedHost: String
        get() = host.removeSurrounding("[", "]")

    /** True when this URL uses TLS (`https`). */
    val isHttps: Boolean
        get() = scheme == "https"

    /** Effective TCP port (`443` for default `https`, `80` for default `http`, or [port]). */
    val effectivePort: Int
        get() = when {
            port != NO_PORT -> port
            isHttps -> DEFAULT_HTTPS_PORT
            else -> DEFAULT_HTTP_PORT
        }

    /** Authority (`host` on standard port, `host:port` otherwise). */
    val authority: String
        get() = if (port == NO_PORT) host else "$host:$port"

    /** Canonical wire URL without any client-side `#fragment`. */
    val url: String
        get() = buildString {
            append(scheme).append("://").append(authority).append(rawPath)
            if (rawQuery != null) append('?').append(rawQuery)
        }

    /**
     * Exact comparison key for URL provenance checks: normalises scheme, host and default port,
     * treats bare root `https://example.com` and `https://example.com/` identically, and preserves
     * every non-root path character and query parameter verbatim so any model mutation fails
     * provenance.
     */
    val provenanceKey: String
        get() = buildString {
            append(scheme).append("://").append(authority)
            if (rawPath != "/") append(rawPath)
            if (rawQuery != null) append('?').append(rawQuery)
        }

    /** Short readable address omitting `https://` while keeping `http://` visible. */
    val displayAddress: String
        get() = url.removePrefix("https://")

    /** Outcome of [parse]. */
    sealed interface Parsed {
        data object Blank : Parsed
        data class Valid(val webUrl: WebUrl) : Parsed
        data class Invalid(val reason: String) : Parsed
    }

    companion object {
        const val NO_PORT: Int = -1
        const val DEFAULT_HTTP_PORT: Int = 80
        const val DEFAULT_HTTPS_PORT: Int = 443
        const val MAX_PORT: Int = 65_535
        const val MAX_URL_LENGTH: Int = 2_048

        private val URL_IN_TEXT_RE = Regex("""https?://[^\s<>"'`\[\]]+""", RegexOption.IGNORE_CASE)
        private val IGNORED_LINK_PREFIXES = listOf(
            "javascript:",
            "mailto:",
            "tel:",
            "data:",
            "blob:",
            "about:",
            "file:",
            "vbscript:",
            "intent:",
        )
        private val TRAILING_PROSE_PUNCT = charArrayOf('.', ',', ';', ':', '!', '?')

        /** Parses and validates [raw] into a canonical [WebUrl], stripping any `#fragment`. */
        fun parse(raw: String): Parsed {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return Parsed.Blank
            if (trimmed.length > MAX_URL_LENGTH) {
                return Parsed.Invalid("URL exceeds $MAX_URL_LENGTH characters.")
            }
            if (containsForbiddenChars(trimmed)) {
                return Parsed.Invalid("URL contains spaces or control characters.")
            }
            val schemeSep = trimmed.indexOf("://")
            if (schemeSep <= 0) {
                return Parsed.Invalid("URL must begin with https:// or http://.")
            }
            val scheme = trimmed.substring(0, schemeSep).lowercase()
            if (scheme != "https" && scheme != "http") {
                return Parsed.Invalid("Unsupported URL scheme '$scheme' (only https:// and http:// are supported).")
            }
            val withoutFragment = trimmed.substringBefore('#')
            val afterScheme = withoutFragment.substring(schemeSep + 3)
            if (afterScheme.isEmpty()) {
                return Parsed.Invalid("URL is missing a host.")
            }
            val authorityEnd = afterScheme.indexOfFirst { it == '/' || it == '?' }
                .let { if (it < 0) afterScheme.length else it }
            val rawAuthority = afterScheme.substring(0, authorityEnd)
            if ('@' in rawAuthority) {
                return Parsed.Invalid("URLs with embedded credentials (user@host) are not allowed.")
            }
            val (host, parsedPort) = parseHostPort(rawAuthority)
                ?: return Parsed.Invalid("Invalid host or port in URL.")
            val normalizedPort = when {
                parsedPort == NO_PORT -> NO_PORT
                scheme == "https" && parsedPort == DEFAULT_HTTPS_PORT -> NO_PORT
                scheme == "http" && parsedPort == DEFAULT_HTTP_PORT -> NO_PORT
                else -> parsedPort
            }

            val tail = afterScheme.substring(authorityEnd)
            val qIndex = tail.indexOf('?')
            val rawPathPart = if (qIndex < 0) tail else tail.substring(0, qIndex)
            val rawQueryPart = if (qIndex < 0) null else tail.substring(qIndex + 1)
            if ('\\' in rawPathPart) {
                return Parsed.Invalid("Backslashes are not allowed in URL paths.")
            }
            val normalizedPath = when {
                rawPathPart.isEmpty() -> "/"
                rawPathPart.startsWith('/') -> rawPathPart
                else -> return Parsed.Invalid("Invalid URL path.")
            }

            val candidate = WebUrl(
                scheme = scheme,
                host = host,
                port = normalizedPort,
                rawPath = normalizedPath,
                rawQuery = rawQueryPart,
            )
            return try {
                val asciiUri = URI(candidate.url).toASCIIString()
                val reparsed = URI(asciiUri)
                if (reparsed.scheme != scheme || reparsed.rawUserInfo != null) {
                    Parsed.Invalid("Malformed URL syntax.")
                } else {
                    Parsed.Valid(
                        candidate.copy(
                            rawPath = reparsed.rawPath?.takeIf { it.isNotEmpty() } ?: "/",
                            rawQuery = reparsed.rawQuery,
                        ),
                    )
                }
            } catch (_: Exception) {
                Parsed.Invalid("Malformed URL syntax.")
            }
        }

        /**
         * Resolves an HTML `<a href="...">` or HTTP `Location` [rawRef] against [base], returning
         * null for fragment-only links, `javascript:` / `mailto:` / `data:` schemes, intra-page
         * `#fragment` jumps, or malformed URLs.
         */
        fun resolveReference(base: WebUrl, rawRef: String, ignoreSamePageFragment: Boolean = true): WebUrl? {
            val trimmed = rawRef.trim()
            if (trimmed.isEmpty() || trimmed.startsWith('#')) return null
            val lower = trimmed.lowercase()
            if (IGNORED_LINK_PREFIXES.any { lower.startsWith(it) }) return null
            if (containsForbiddenChars(trimmed)) return null

            val candidateString = if (trimmed.startsWith("//")) {
                "${base.scheme}:$trimmed"
            } else {
                try {
                    URI(base.url).resolve(trimmed).toASCIIString()
                } catch (_: Exception) {
                    return null
                }
            }
            val resolved = (parse(candidateString) as? Parsed.Valid)?.webUrl ?: return null
            if (ignoreSamePageFragment && '#' in trimmed && resolved.provenanceKey == base.provenanceKey) {
                return null
            }
            return resolved
        }

        /**
         * Extracts and normalises every valid `http(s)://` URL written inside a user message
         * [text] (handling prose punctuation, Markdown `[label](url)`, `<url>`, and balanced
         * parentheses such as Wikipedia `/wiki/Title_(disambiguation)`), returning their exact
         * [provenanceKey]s.
         */
        fun extractProvenanceKeysFromText(text: String): Set<String> {
            if ("http" !in text && "HTTP" !in text && !text.contains("http", ignoreCase = true)) {
                return emptySet()
            }
            val out = LinkedHashSet<String>()
            for (match in URL_IN_TEXT_RE.findAll(text)) {
                val cleaned = stripTrailingProsePunctuation(match.value)
                val parsed = parse(cleaned)
                if (parsed is Parsed.Valid) {
                    out += parsed.webUrl.provenanceKey
                }
            }
            return out
        }

        /** Converts a collection of verified URLs into normalised [provenanceKey]s. */
        fun provenanceKeysOf(urls: Iterable<String>): Set<String> {
            val out = LinkedHashSet<String>()
            for (raw in urls) {
                val parsed = parse(raw)
                if (parsed is Parsed.Valid) {
                    out += parsed.webUrl.provenanceKey
                }
            }
            return out
        }

        private fun stripTrailingProsePunctuation(raw: String): String {
            var end = raw.length
            while (end > 0) {
                val ch = raw[end - 1]
                if (ch in TRAILING_PROSE_PUNCT) {
                    end--
                    continue
                }
                if (ch == ')') {
                    val sub = raw.substring(0, end)
                    val opens = sub.count { it == '(' }
                    val closes = sub.count { it == ')' }
                    if (closes > opens) {
                        end--
                        continue
                    }
                }
                break
            }
            return raw.substring(0, end)
        }

        private fun parseHostPort(rawAuthority: String): Pair<String, Int>? {
            if (rawAuthority.isEmpty()) return null
            if (rawAuthority.startsWith('[')) {
                val close = rawAuthority.indexOf(']')
                if (close <= 1) return null
                val bracketed = WebDomain.normalizeBracketedIpv6(rawAuthority.substring(0, close + 1))
                    ?: return null
                val rest = rawAuthority.substring(close + 1)
                if (rest.isEmpty()) return bracketed to NO_PORT
                if (!rest.startsWith(':')) return null
                val port = parsePort(rest.substring(1)) ?: return null
                return bracketed to port
            }
            val colon = rawAuthority.indexOf(':')
            if (colon != rawAuthority.lastIndexOf(':')) return null
            val rawHost = if (colon < 0) rawAuthority else rawAuthority.substring(0, colon)
            val port = if (colon < 0) {
                NO_PORT
            } else {
                parsePort(rawAuthority.substring(colon + 1)) ?: return null
            }
            if (rawHost.isEmpty()) return null
            // Reject octal/hex/short numeric IP tricks (e.g. 0177.0.0.1, 127.1, 2130706433, 0x7f000001).
            if (rawHost.all { it in '0'..'9' || it == '.' }) {
                val ipv4 = WebDomain.normalizeIpv4Literal(rawHost) ?: return null
                return ipv4 to port
            }
            if ('.' !in rawHost) {
                val lower = rawHost.lowercase()
                if (lower.length > 63 || lower[0] !in 'a'..'z' || lower.endsWith('-')) return null
                if (!lower.all { it in 'a'..'z' || it in '0'..'9' || it == '-' }) return null
                return lower to port
            }
            val unrooted = if (rawHost.endsWith('.') && !rawHost.endsWith("..")) rawHost.dropLast(1) else rawHost
            val ascii = try {
                IDN.toASCII(unrooted, IDN.ALLOW_UNASSIGNED).lowercase()
            } catch (_: IllegalArgumentException) {
                return null
            }
            if (ascii.isEmpty() || ascii.length > WebDomain.MAX_DOMAIN_LENGTH) return null
            if (ascii.startsWith('.') || ascii.endsWith('.')) return null
            val labels = ascii.split('.')
            for (label in labels) {
                if (label.isEmpty() || label.length > 63 || label.startsWith('-') || label.endsWith('-')) {
                    return null
                }
                if (!label.all { it in 'a'..'z' || it in '0'..'9' || it == '-' }) return null
            }
            if (labels.last().all { it in '0'..'9' }) return null
            return ascii to port
        }

        private fun parsePort(rawPort: String): Int? {
            if (rawPort.length !in 1..5 || !rawPort.all { it in '0'..'9' }) return null
            return rawPort.toIntOrNull()?.takeIf { it in 1..MAX_PORT }
        }

        internal fun containsForbiddenChars(text: String): Boolean {
            var i = 0
            while (i < text.length) {
                val cp = text.codePointAt(i)
                i += Character.charCount(cp)
                if (cp <= 0x20 || cp in 0x7F..0x9F || Character.isWhitespace(cp) || Character.isSpaceChar(cp)) {
                    return true
                }
                val type = Character.getType(cp)
                if (type == Character.CONTROL.toInt() ||
                    type == Character.FORMAT.toInt() ||
                    type == Character.SURROGATE.toInt() ||
                    type == Character.PRIVATE_USE.toInt()
                ) {
                    return true
                }
            }
            return false
        }
    }
}

/**
 * SSRF classifier blocking loopback, RFC 1918 private LAN, link-local (including cloud metadata
 * `169.254.169.254`), CGNAT (`100.64.0.0/10`), IPv6 Unique Local (`fc00::/7`), IPv6 link-local
 * (`fe80::/10`), site-local (`fec0::/10`), multicast, unspecified (`0.0.0.0`, `::`), reserved, and
 * IPv4-embedded IPv6 addresses (`::ffff:...`, `::w.x.y.z`, `64:ff9b::...`, `2002:...`).
 */
object WebAddressGuard {

    private val LOCAL_HOST_SUFFIXES = listOf(
        ".localhost",
        ".local",
        ".lan",
        ".home.arpa",
        ".internal",
        ".intranet",
        ".localdomain",
        ".home",
    )

    /**
     * Pre-DNS check on a normalised URL [host] (`WebUrl.host`): returns true when [host] is a
     * local/single-label hostname (`localhost`, `*.localhost`, `.local`, `.lan`, etc.) or an IPv4
     * or bracketed IPv6 literal belonging to a non-public range.
     */
    fun isBlockedHostLiteral(host: String): Boolean {
        val clean = host.trim().lowercase()
        if (clean.isEmpty() || clean == "localhost") return true
        if (clean.startsWith('[') && clean.endsWith(']')) {
            val inside = clean.substring(1, clean.length - 1)
            val addr = try {
                InetAddress.getByName(inside)
            } catch (_: Exception) {
                return true
            }
            return isBlockedAddress(addr)
        }
        if (WebDomain.normalizeIpv4Literal(clean) != null) {
            val parts = clean.split('.')
            val bytes = ByteArray(4) { idx -> (parts[idx].toInt() and 0xFF).toByte() }
            return isBlockedIpv4(bytes)
        }
        if ('.' !in clean) return true
        return LOCAL_HOST_SUFFIXES.any { clean.endsWith(it) }
    }

    /** True when [address] belongs to any private, loopback, link-local, CGNAT, ULA or non-unicast range. */
    fun isBlockedAddress(address: InetAddress): Boolean {
        val raw = address.address ?: return true
        val blockedByBytes = when (raw.size) {
            4 -> isBlockedIpv4(raw)
            16 -> isBlockedIpv6(raw)
            else -> true
        }
        if (blockedByBytes) return true
        return address.isAnyLocalAddress ||
            address.isLoopbackAddress ||
            address.isLinkLocalAddress ||
            address.isSiteLocalAddress ||
            address.isMulticastAddress
    }

    /** Classifies raw 4-byte IPv4 network-order [bytes]. */
    fun isBlockedIpv4(bytes: ByteArray): Boolean {
        if (bytes.size != 4) return true
        val a = bytes[0].toInt() and 0xFF
        val b = bytes[1].toInt() and 0xFF
        // 0.0.0.0/8 (unspecified / this network)
        if (a == 0) return true
        // 10.0.0.0/8 (RFC 1918)
        if (a == 10) return true
        // 100.64.0.0/10 (RFC 6598 CGNAT / shared address space)
        if (a == 100 && b in 64..127) return true
        // 127.0.0.0/8 (loopback)
        if (a == 127) return true
        // 169.254.0.0/16 (link-local / cloud metadata)
        if (a == 169 && b == 254) return true
        // 172.16.0.0/12 (RFC 1918)
        if (a == 172 && b in 16..31) return true
        // 192.168.0.0/16 (RFC 1918)
        if (a == 192 && b == 168) return true
        // 224.0.0.0/4 (multicast) and 240.0.0.0/4 (reserved / broadcast)
        if (a >= 224) return true
        return false
    }

    /** Classifies raw 16-byte IPv6 network-order [bytes], including embedded IPv4 transitions. */
    fun isBlockedIpv6(bytes: ByteArray): Boolean {
        if (bytes.size != 16) return true
        val b0 = bytes[0].toInt() and 0xFF
        val b1 = bytes[1].toInt() and 0xFF

        // Unspecified :: (all 16 bytes zero) or loopback ::1 (first 15 bytes zero, last byte 1).
        val first12Zero = (0..11).all { bytes[it].toInt() == 0 }
        if (first12Zero) {
            val tailZero = bytes[12].toInt() == 0 && bytes[13].toInt() == 0 && bytes[14].toInt() == 0
            if (tailZero && (bytes[15].toInt() == 0 || bytes[15].toInt() == 1)) return true
            // Deprecated IPv4-compatible ::w.x.y.z
            return isBlockedIpv4(bytes.copyOfRange(12, 16))
        }

        // IPv4-mapped ::ffff:w.x.y.z (0..9 == 0, 10 == 0xff, 11 == 0xff)
        if ((0..9).all { bytes[it].toInt() == 0 } &&
            (bytes[10].toInt() and 0xFF) == 0xFF &&
            (bytes[11].toInt() and 0xFF) == 0xFF
        ) {
            return isBlockedIpv4(bytes.copyOfRange(12, 16))
        }

        // IPv4-translated ::ffff:0:w.x.y.z (RFC 2765)
        if ((0..7).all { bytes[it].toInt() == 0 } &&
            (bytes[8].toInt() and 0xFF) == 0xFF &&
            (bytes[9].toInt() and 0xFF) == 0xFF &&
            bytes[10].toInt() == 0 &&
            bytes[11].toInt() == 0
        ) {
            return isBlockedIpv4(bytes.copyOfRange(12, 16))
        }

        // NAT64 well-known prefix 64:ff9b::/96 (00 64 ff 9b 00 00 00 00 00 00 00 00 + IPv4)
        if (b0 == 0x00 && b1 == 0x64 &&
            (bytes[2].toInt() and 0xFF) == 0xFF &&
            (bytes[3].toInt() and 0xFF) == 0x9B &&
            (4..11).all { bytes[it].toInt() == 0 }
        ) {
            return isBlockedIpv4(bytes.copyOfRange(12, 16))
        }

        // 6to4 2002:wwxx:yyzz::/16 embeds an IPv4 address in bytes 2..5.
        if (b0 == 0x20 && b1 == 0x02) {
            if (isBlockedIpv4(bytes.copyOfRange(2, 6))) return true
        }

        // Unique Local Address (ULA) fc00::/7 (fc00..fdff)
        if ((b0 and 0xFE) == 0xFC) return true
        // Link-local fe80::/10 (fe80..febf)
        if (b0 == 0xFE && (b1 and 0xC0) == 0x80) return true
        // Deprecated site-local fec0::/10 (fec0..feff)
        if (b0 == 0xFE && (b1 and 0xC0) == 0xC0) return true
        // Multicast ff00::/8
        if (b0 == 0xFF) return true

        return false
    }
}
