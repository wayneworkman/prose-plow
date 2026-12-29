package us.theworkmans.proseplow.core.wikipedia

import us.theworkmans.proseplow.core.chat.WikiSource
import us.theworkmans.proseplow.core.web.WebAddressGuard
import java.net.InetAddress
import java.net.URI
import java.net.URISyntaxException

/**
 * Validated base endpoint of a MediaWiki installation used by the Wikipedia tools.
 *
 * The default is English Wikipedia (`https://en.wikipedia.org`). A user-supplied endpoint may use
 * `http` or `https`, an IPv4 literal, a bracketed IPv6 literal, `localhost` or a domain name, an
 * optional explicit port and an optional base path before `/w/api.php` and `/wiki/`.
 *
 * @property scheme `"https"` or `"http"`, always lower case.
 * @property host normalised lower-case host name, IPv4 address or bracketed IPv6 literal.
 * @property port explicit non-default TCP port (`1..65535`), or [NO_PORT] when the scheme's
 *   standard port (`80` for `http`, `443` for `https`) applies.
 * @property basePath empty when MediaWiki sits at the server root, otherwise a normalised path
 *   beginning with `/` and without a trailing `/` (for example `"/wikipedia"`).
 */
data class WikipediaEndpoint(
    val scheme: String,
    val host: String,
    val port: Int = NO_PORT,
    val basePath: String = "",
) {
    init {
        require(scheme == "https" || scheme == "http") { "Unsupported scheme: $scheme" }
        require(host.isNotEmpty()) { "Host must not be empty" }
        require(port == NO_PORT || port in 1..MAX_PORT) { "Invalid port: $port" }
        require(basePath.isEmpty() || (basePath.startsWith('/') && !basePath.endsWith('/'))) {
            "Invalid base path: $basePath"
        }
    }

    /** Host and optional non-default port (`host` or `host:port`). */
    val authority: String get() = if (port == NO_PORT) host else "$host:$port"

    /** Effective TCP port (`443` for default `https`, `80` for default `http`, or [port]). */
    val effectivePort: Int
        get() = when {
            port != NO_PORT -> port
            scheme == "https" -> DEFAULT_HTTPS_PORT
            else -> DEFAULT_HTTP_PORT
        }

    /** Canonical base URL without a trailing slash (for example `"https://en.wikipedia.org"` or `"http://192.168.1.50:8080"`). */
    val baseUrl: String get() = "$scheme://$authority$basePath"

    /** Path of MediaWiki's Action API on this endpoint (for example `"/w/api.php"`). */
    val apiPath: String get() = "$basePath/w/api.php"

    /** Full URL of MediaWiki's Action API on this endpoint. */
    val apiUrl: String get() = "$baseUrl/w/api.php"

    /** Path prefix of human-readable article pages on this endpoint (for example `"/wiki/"`). */
    val articlePathPrefix: String get() = "$basePath/wiki/"

    /** True when this endpoint uses TLS (`https`). */
    val isHttps: Boolean get() = scheme == "https"

    /** True when this endpoint is the default English Wikipedia (`https://en.wikipedia.org`). */
    val isDefault: Boolean get() = this == DEFAULT

    /** True when [host] is a private/local IP address or LAN hostname subject to Android 17's local-network permission. */
    val usesLocalNetwork: Boolean get() = LocalNetworkHost.isLocalOrPrivateHost(host)

    /** Builds `<baseUrl>/wiki/<Title>` from MediaWiki's canonical [title]. */
    fun articleUrl(title: String): String = WikipediaUrl.articleUrl(title, this)

    /** Builds a [WikiSource] pointing at this endpoint for MediaWiki's canonical [title]. */
    fun sourceOf(title: String): WikiSource = WikipediaUrl.sourceOf(title, this)

    /** Why an entered Wikipedia endpoint string could not be used. */
    enum class InvalidReason {
        MISSING_SCHEME,
        UNSUPPORTED_SCHEME,
        MISSING_HOST,
        USER_INFO_FORBIDDEN,
        INVALID_PORT,
        INVALID_SYNTAX,
    }

    /** Result of parsing user input for the global Wikipedia endpoint setting. */
    sealed interface Parsed {
        /** Blank input: use [DEFAULT] (`https://en.wikipedia.org`). */
        data object Default : Parsed

        /** A valid endpoint normalised from the input. */
        data class Valid(val endpoint: WikipediaEndpoint) : Parsed

        /** Input that is not a valid `http://` or `https://` MediaWiki address. */
        data class Invalid(val reason: InvalidReason) : Parsed
    }

    companion object {
        const val NO_PORT: Int = -1
        const val DEFAULT_HTTP_PORT: Int = 80
        const val DEFAULT_HTTPS_PORT: Int = 443
        const val MAX_PORT: Int = 65_535
        const val MAX_INPUT_LENGTH: Int = 512

        val DEFAULT: WikipediaEndpoint = WikipediaEndpoint(
            scheme = "https",
            host = "en.wikipedia.org",
        )

        private val SAFE_SEGMENT_CHARS = Regex("""^[A-Za-z0-9._~!$&'()*+,;=:@%-]+$""")

        /**
         * Parses and normalises [raw] into a [WikipediaEndpoint].
         *
         * Blank text yields [Parsed.Default]. Pasted article links (`.../wiki/Main_Page`) and
         * Action API links (`.../w/api.php` or `.../w/index.php`) are trimmed back to the MediaWiki
         * base URL so pasting a browser address works directly.
         */
        fun parse(raw: String): Parsed {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return Parsed.Default
            if (trimmed.length > MAX_INPUT_LENGTH || containsForbiddenChars(trimmed)) {
                return Parsed.Invalid(InvalidReason.INVALID_SYNTAX)
            }
            val schemeSep = trimmed.indexOf("://")
            if (schemeSep <= 0) {
                return Parsed.Invalid(InvalidReason.MISSING_SCHEME)
            }
            val scheme = trimmed.substring(0, schemeSep).lowercase()
            if (scheme != "http" && scheme != "https") {
                return Parsed.Invalid(InvalidReason.UNSUPPORTED_SCHEME)
            }
            val afterScheme = trimmed.substring(schemeSep + 3)
            if (afterScheme.isEmpty()) {
                return Parsed.Invalid(InvalidReason.MISSING_HOST)
            }
            val authorityEnd = afterScheme.indexOfFirst { it == '/' || it == '?' || it == '#' }
                .let { if (it < 0) afterScheme.length else it }
            val rawAuthority = afterScheme.substring(0, authorityEnd)
            val rawTail = afterScheme.substring(authorityEnd)

            if ('@' in rawAuthority) {
                return Parsed.Invalid(InvalidReason.USER_INFO_FORBIDDEN)
            }
            val hostPort = parseHostAndPort(rawAuthority)
            val (host, rawPort) = when (hostPort) {
                is HostPortResult.Ok -> hostPort.host to hostPort.port
                is HostPortResult.Fail -> return Parsed.Invalid(hostPort.reason)
            }
            val normalizedPort = when {
                rawPort == NO_PORT -> NO_PORT
                scheme == "http" && rawPort == DEFAULT_HTTP_PORT -> NO_PORT
                scheme == "https" && rawPort == DEFAULT_HTTPS_PORT -> NO_PORT
                else -> rawPort
            }

            val basePath = normalizeTailToBasePath(rawTail)
                ?: return Parsed.Invalid(InvalidReason.INVALID_SYNTAX)

            val candidate = WikipediaEndpoint(
                scheme = scheme,
                host = host,
                port = normalizedPort,
                basePath = basePath,
            )
            return try {
                val checkUri = URI(candidate.apiUrl)
                if (checkUri.scheme != scheme || checkUri.host == null) {
                    Parsed.Invalid(InvalidReason.INVALID_SYNTAX)
                } else {
                    Parsed.Valid(candidate)
                }
            } catch (_: URISyntaxException) {
                Parsed.Invalid(InvalidReason.INVALID_SYNTAX)
            }
        }

        private fun normalizeTailToBasePath(rawTail: String): String? {
            if ('\\' in rawTail) return null
            val hasQueryOrFragment = '?' in rawTail || '#' in rawTail
            val rawPath = rawTail.substringBefore('#').substringBefore('?')
            val trimmedPath = rawPath.trimEnd('/')

            val strippedWikiSuffix: Pair<String, Boolean> = when {
                trimmedPath.endsWith("/w/api.php") ->
                    trimmedPath.removeSuffix("/w/api.php") to true
                trimmedPath.endsWith("/w/index.php") ->
                    trimmedPath.removeSuffix("/w/index.php") to true
                trimmedPath == "/w" ->
                    "" to true
                trimmedPath == "/wiki" ->
                    "" to true
                "/wiki/" in trimmedPath ->
                    trimmedPath.substringBefore("/wiki/") to true
                trimmedPath.endsWith("/wiki") ->
                    trimmedPath.removeSuffix("/wiki") to true
                else ->
                    trimmedPath to false
            }

            val base = strippedWikiSuffix.first.trimEnd('/')
            if (hasQueryOrFragment && !strippedWikiSuffix.second) {
                return null
            }
            if (base.isEmpty()) return ""
            if (!base.startsWith('/')) return null
            val segments = base.split('/').drop(1)
            if (segments.isEmpty()) return ""
            for (seg in segments) {
                if (seg.isEmpty() || seg == "." || seg == ".." || !SAFE_SEGMENT_CHARS.matches(seg)) {
                    return null
                }
            }
            return "/" + segments.joinToString("/")
        }

        internal sealed interface HostPortResult {
            data class Ok(val host: String, val port: Int) : HostPortResult
            data class Fail(val reason: InvalidReason) : HostPortResult
        }

        internal fun parseHostAndPort(rawAuthority: String): HostPortResult {
            if (rawAuthority.isEmpty()) return HostPortResult.Fail(InvalidReason.MISSING_HOST)
            if (rawAuthority.startsWith('[')) {
                val close = rawAuthority.indexOf(']')
                if (close <= 1) return HostPortResult.Fail(InvalidReason.INVALID_SYNTAX)
                val inside = rawAuthority.substring(1, close)
                if (':' !in inside || !inside.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' || it == ':' || it == '.' }) {
                    return HostPortResult.Fail(InvalidReason.INVALID_SYNTAX)
                }
                val bracketed = "[${inside.lowercase()}]"
                try {
                    val uri = URI("https://$bracketed")
                    if (uri.host == null) return HostPortResult.Fail(InvalidReason.INVALID_SYNTAX)
                } catch (_: URISyntaxException) {
                    return HostPortResult.Fail(InvalidReason.INVALID_SYNTAX)
                }
                val rest = rawAuthority.substring(close + 1)
                if (rest.isEmpty()) return HostPortResult.Ok(bracketed, NO_PORT)
                if (!rest.startsWith(':')) return HostPortResult.Fail(InvalidReason.INVALID_SYNTAX)
                val port = parsePort(rest.substring(1)) ?: return HostPortResult.Fail(InvalidReason.INVALID_PORT)
                return HostPortResult.Ok(bracketed, port)
            }

            val firstColon = rawAuthority.indexOf(':')
            if (firstColon != rawAuthority.lastIndexOf(':')) {
                // Unbracketed IPv6 literal or multiple port separators.
                return HostPortResult.Fail(InvalidReason.INVALID_SYNTAX)
            }
            val rawHost = if (firstColon < 0) rawAuthority else rawAuthority.substring(0, firstColon)
            val port = if (firstColon < 0) {
                NO_PORT
            } else {
                parsePort(rawAuthority.substring(firstColon + 1)) ?: return HostPortResult.Fail(InvalidReason.INVALID_PORT)
            }
            if (rawHost.isEmpty()) return HostPortResult.Fail(InvalidReason.MISSING_HOST)
            // Canonical DNS FQDNs may end with a single root dot (for example "wiki.example.com.").
            val unrootedHost = if (rawHost.endsWith('.') && !rawHost.endsWith("..") && rawHost.any { it !in '0'..'9' && it != '.' }) {
                rawHost.dropLast(1)
            } else {
                rawHost
            }
            if (unrootedHost.isEmpty() || unrootedHost.length > 253) return HostPortResult.Fail(InvalidReason.INVALID_SYNTAX)
            val host = unrootedHost.lowercase()
            if (host.startsWith('.') || host.endsWith('.')) return HostPortResult.Fail(InvalidReason.INVALID_SYNTAX)
            val labels = host.split('.')
            for (label in labels) {
                if (label.isEmpty() || label.length > 63 || label.startsWith('-') || label.endsWith('-')) {
                    return HostPortResult.Fail(InvalidReason.INVALID_SYNTAX)
                }
                if (!label.all { it in 'a'..'z' || it in '0'..'9' || it == '-' }) {
                    return HostPortResult.Fail(InvalidReason.INVALID_SYNTAX)
                }
            }
            // If every label is purely numeric, require a valid 4-octet IPv4 address (0..255 each).
            if (labels.all { label -> label.all { it in '0'..'9' } }) {
                if (labels.size != 4 || labels.any { it.length > 3 || (it.length > 1 && it.startsWith('0')) || (it.toIntOrNull() ?: 999) !in 0..255 }) {
                    return HostPortResult.Fail(InvalidReason.INVALID_SYNTAX)
                }
            }
            return HostPortResult.Ok(host, port)
        }

        private fun parsePort(rawPort: String): Int? {
            if (rawPort.length !in 1..5 || !rawPort.all { it in '0'..'9' }) return null
            val port = rawPort.toIntOrNull() ?: return null
            return port.takeIf { it in 1..MAX_PORT }
        }

        internal fun containsForbiddenChars(text: String): Boolean {
            var index = 0
            while (index < text.length) {
                val cp = text.codePointAt(index)
                if (cp <= 0x20 || cp in 0x7F..0x9F ||
                    cp == 0x061C || cp == 0x200E || cp == 0x200F ||
                    cp in 0x202A..0x202E || cp in 0x2066..0x2069
                ) {
                    return true
                }
                index += Character.charCount(cp)
            }
            return false
        }
    }
}

/**
 * Classifies hostnames and IP literals that route over a local network (RFC 1918, RFC 6598 CGNAT /
 * mesh VPNs, link-local, IPv6 ULA/link-local, single-label LAN hosts and mDNS/LAN suffixes), for
 * Android 17's `android.permission.ACCESS_LOCAL_NETWORK` runtime check.
 */
object LocalNetworkHost {

    const val ANDROID_17_API: Int = 37
    const val PERMISSION: String = "android.permission.ACCESS_LOCAL_NETWORK"

    private val IPV4_RE = Regex("""^(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})$""")
    private val LOCAL_SUFFIXES = listOf(
        ".local",
        ".lan",
        ".home.arpa",
        ".internal",
        ".intranet",
        ".localdomain",
        ".home",
    )

    /** True when [host] targets a LAN/private IP or local hostname (excluding device-local loopback). */
    fun isLocalOrPrivateHost(host: String): Boolean {
        val cleanHost = host.trim().lowercase().let { trimmed ->
            if (trimmed.endsWith('.') && !trimmed.endsWith("..")) trimmed.dropLast(1) else trimmed
        }
        if (cleanHost.isEmpty() || cleanHost == "localhost" || cleanHost.endsWith(".localhost")) return false

        if (':' in cleanHost) {
            val ipv6 = cleanHost.removeSurrounding("[", "]")
            if (ipv6.isEmpty() || !ipv6.all { it in '0'..'9' || it in 'a'..'f' || it == ':' || it == '.' }) {
                return false
            }
            val addr = try {
                InetAddress.getByName("[$ipv6]")
            } catch (_: Exception) {
                return false
            }
            return isLocalOrPrivateAddress(addr)
        }

        val ipv4 = IPV4_RE.matchEntire(cleanHost)
        if (ipv4 != null) {
            val a = ipv4.groupValues[1].toIntOrNull() ?: return false
            val b = ipv4.groupValues[2].toIntOrNull() ?: return false
            if (a == 127 || a == 0) return false
            return a == 10 ||
                (a == 172 && b in 16..31) ||
                (a == 192 && b == 168) ||
                (a == 169 && b == 254) ||
                (a == 100 && b in 64..127)
        }

        if ('.' !in cleanHost) return true
        return LOCAL_SUFFIXES.any { cleanHost.endsWith(it) }
    }

    /** True when [address] belongs to a non-loopback local or private network subject to [PERMISSION] on Android 17. */
    fun isLocalOrPrivateAddress(address: InetAddress): Boolean {
        if (address.isLoopbackAddress || address.isAnyLocalAddress) return false
        val raw = address.address ?: return false
        if (raw.size == 4 && ((raw[0].toInt() and 0xFF) == 127 || (raw[0].toInt() and 0xFF) == 0)) return false
        if (raw.size == 16 && isEmbeddedIpv4LoopbackOrZero(raw)) return false
        return WebAddressGuard.isBlockedAddress(address)
    }

    private fun isEmbeddedIpv4LoopbackOrZero(bytes: ByteArray): Boolean {
        val b0 = bytes[0].toInt() and 0xFF
        val b1 = bytes[1].toInt() and 0xFF
        val firstIpv4Octet = when {
            // IPv4-mapped ::ffff:w.x.y.z
            (0..9).all { bytes[it].toInt() == 0 } &&
                (bytes[10].toInt() and 0xFF) == 0xFF &&
                (bytes[11].toInt() and 0xFF) == 0xFF -> bytes[12].toInt() and 0xFF
            // Deprecated IPv4-compatible ::w.x.y.z
            (0..11).all { bytes[it].toInt() == 0 } -> bytes[12].toInt() and 0xFF
            // RFC 2765 IPv4-translated ::ffff:0:w.x.y.z
            (0..7).all { bytes[it].toInt() == 0 } &&
                (bytes[8].toInt() and 0xFF) == 0xFF &&
                (bytes[9].toInt() and 0xFF) == 0xFF &&
                bytes[10].toInt() == 0 &&
                bytes[11].toInt() == 0 -> bytes[12].toInt() and 0xFF
            // NAT64 well-known prefix 64:ff9b::/96
            b0 == 0x00 && b1 == 0x64 &&
                (bytes[2].toInt() and 0xFF) == 0xFF &&
                (bytes[3].toInt() and 0xFF) == 0x9B &&
                (4..11).all { bytes[it].toInt() == 0 } -> bytes[12].toInt() and 0xFF
            // 6to4 2002:wwxx:yyzz::/16
            b0 == 0x20 && b1 == 0x02 -> bytes[2].toInt() and 0xFF
            else -> return false
        }
        return firstIpv4Octet == 127 || firstIpv4Octet == 0
    }

    /** True when Android [sdkInt] requires requesting [PERMISSION] before contacting [host]. */
    fun needsRuntimePermission(sdkInt: Int, granted: Boolean, host: String): Boolean =
        sdkInt >= ANDROID_17_API && !granted && isLocalOrPrivateHost(host)
}
