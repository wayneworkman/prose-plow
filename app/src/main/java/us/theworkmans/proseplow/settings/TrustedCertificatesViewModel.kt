package us.theworkmans.proseplow.settings

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import us.theworkmans.proseplow.core.chat.Clock
import us.theworkmans.proseplow.core.chat.SystemClock
import us.theworkmans.proseplow.core.wikipedia.CertificateDetails
import us.theworkmans.proseplow.core.wikipedia.CertificateFetcher
import us.theworkmans.proseplow.core.wikipedia.CertificateInspector
import us.theworkmans.proseplow.core.wikipedia.CertificateTarget
import us.theworkmans.proseplow.core.wikipedia.TrustedCertificate
import us.theworkmans.proseplow.core.wikipedia.TrustedCertificateKey
import us.theworkmans.proseplow.data.TrustedCertificateStore
import java.io.IOException
import java.security.cert.CertificateException
import java.util.Base64

/**
 * Certificate fetched over TLS and awaiting the user's decision ("Reject" or "Trust certificate").
 */
data class InspectedCertificate(
    val target: CertificateTarget,
    val derBase64: String,
    val details: CertificateDetails,
    val alreadyTrusted: Boolean,
    val expired: Boolean,
    val notYetValid: Boolean,
    val hostMatches: Boolean,
)

/** Why fetching or parsing a server certificate failed in the Trusted certificates panel. */
sealed interface CertificateFetchError {
    /** User entered an `http://` address, which has no TLS certificate. */
    data object CleartextHttp : CertificateFetchError

    /** User entered a malformed host, port or unsupported scheme. */
    data object InvalidAddress : CertificateFetchError

    /** Android 17 local-network runtime permission was denied for a LAN/private address. */
    data object LocalNetworkDenied : CertificateFetchError

    /** Network connection or TLS handshake failed before a certificate arrived. */
    data class Network(val detail: String) : CertificateFetchError

    /** Server bytes could not be parsed as an X.509 certificate. */
    data class InvalidCertificate(val detail: String) : CertificateFetchError
}

/** Immutable UI state of [TrustedCertificatesScreen]. */
data class TrustedCertificatesUiState(
    val certificates: List<TrustedCertificate> = emptyList(),
    val selected: Set<TrustedCertificateKey> = emptySet(),
    val fetching: Boolean = false,
    val fetchError: CertificateFetchError? = null,
    val inspected: InspectedCertificate? = null,
    val confirmRemoveAll: Boolean = false,
    val loadIssue: TrustedCertificateStore.LoadIssue? = null,
    val nowMillis: Long = 0L,
)

/**
 * ViewModel of the Trusted certificates panel: fetches and inspects a server's public leaf
 * certificate over TLS, pins user-approved certificates in [TrustedCertificateStore], and removes
 * saved certificates individually, by selection or all at once.
 */
class TrustedCertificatesViewModel(
    private val store: TrustedCertificateStore,
    private val fetcher: CertificateFetcher,
    private val clock: Clock = SystemClock,
) : ViewModel() {

    private data class Local(
        val selected: Set<TrustedCertificateKey> = emptySet(),
        val fetching: Boolean = false,
        val fetchError: CertificateFetchError? = null,
        val inspected: InspectedCertificate? = null,
        val confirmRemoveAll: Boolean = false,
    )

    private val local = MutableStateFlow(Local())
    private var fetchJob: Job? = null

    /** Text currently typed in the HTTPS address field. */
    var addressInput: String by mutableStateOf("")
        private set

    val state: StateFlow<TrustedCertificatesUiState> = combine(
        store.certificates,
        store.loadIssue,
        local,
    ) { certificates, issue, loc ->
        val validKeys = certificates.mapTo(HashSet(certificates.size)) { it.key }
        val activeSelected = loc.selected.intersect(validKeys)
        val refreshedInspected = loc.inspected?.let { insp ->
            val key = TrustedCertificateKey(insp.target.host, insp.target.port, insp.details.sha256Fingerprint)
            insp.copy(alreadyTrusted = key in validKeys)
        }
        TrustedCertificatesUiState(
            certificates = certificates,
            selected = activeSelected,
            fetching = loc.fetching,
            fetchError = loc.fetchError,
            inspected = refreshedInspected,
            confirmRemoveAll = loc.confirmRemoveAll && certificates.isNotEmpty(),
            loadIssue = issue,
            nowMillis = clock.nowMillis(),
        )
    }.stateIn(
        viewModelScope,
        SharingStarted.Eagerly,
        TrustedCertificatesUiState(
            certificates = store.certificates.value,
            loadIssue = store.loadIssue.value,
            nowMillis = clock.nowMillis(),
        ),
    )

    /** Updates the HTTPS address field and clears any stale validation/fetch error. */
    fun onAddressChange(text: String) {
        addressInput = text
        local.update { it.copy(fetchError = null) }
    }

    /** Clears the HTTPS address field. */
    fun clearAddress() {
        addressInput = ""
        local.update { it.copy(fetchError = null) }
    }

    /** Records that Android 17 local-network runtime permission was denied for a local address. */
    fun onLocalNetworkDenied() {
        local.update { it.copy(fetching = false, fetchError = CertificateFetchError.LocalNetworkDenied, inspected = null) }
    }

    /** Connects to the entered HTTPS target, reads its leaf certificate and shows its details. */
    fun fetchCertificate() {
        val target = when (val parsed = CertificateTarget.parse(addressInput)) {
            CertificateTarget.Parsed.Blank -> return
            is CertificateTarget.Parsed.Invalid -> {
                val err = if (parsed.reason == CertificateTarget.InvalidReason.CLEARTEXT_HTTP) {
                    CertificateFetchError.CleartextHttp
                } else {
                    CertificateFetchError.InvalidAddress
                }
                local.update { it.copy(fetchError = err, inspected = null) }
                return
            }
            is CertificateTarget.Parsed.Valid -> parsed.target
        }

        fetchJob?.cancel()
        local.update { it.copy(fetching = true, fetchError = null, inspected = null) }
        fetchJob = viewModelScope.launch {
            try {
                val der = fetcher.fetchLeafCertificate(target)
                val details = CertificateInspector.inspect(der)
                val now = clock.nowMillis()
                val key = TrustedCertificateKey(target.host, target.port, details.sha256Fingerprint)
                val alreadyTrusted = store.certificates.value.any { it.key == key }
                val inspected = InspectedCertificate(
                    target = target,
                    derBase64 = Base64.getEncoder().encodeToString(der),
                    details = details,
                    alreadyTrusted = alreadyTrusted,
                    expired = details.isExpired(now),
                    notYetValid = details.isNotYetValid(now),
                    hostMatches = details.matchesHost(target.host),
                )
                local.update { it.copy(fetching = false, inspected = inspected) }
            } catch (e: CancellationException) {
                local.update { it.copy(fetching = false) }
                throw e
            } catch (e: CertificateException) {
                val detail = e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
                local.update { it.copy(fetching = false, fetchError = CertificateFetchError.InvalidCertificate(detail)) }
            } catch (e: IOException) {
                val detail = e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
                local.update { it.copy(fetching = false, fetchError = CertificateFetchError.Network(detail)) }
            }
        }
    }

    /** Cancels an in-flight certificate fetch. */
    fun cancelFetch() {
        fetchJob?.cancel()
        fetchJob = null
        local.update { it.copy(fetching = false) }
    }

    /** Discards the fetched certificate without trusting it. */
    fun rejectInspected() {
        local.update { it.copy(inspected = null) }
    }

    /** Pins the inspected certificate in [TrustedCertificateStore] for its exact `host:port`. */
    fun trustInspected() {
        val current = local.value.inspected ?: return
        val cert = try {
            val der = Base64.getDecoder().decode(current.derBase64)
            CertificateInspector.fromDer(
                host = current.target.host,
                port = current.target.port,
                trustedAtMillis = clock.nowMillis(),
                derBytes = der,
            )
        } catch (_: IllegalArgumentException) {
            return
        } catch (_: CertificateException) {
            return
        }
        store.trust(cert)
        local.update { it.copy(inspected = null) }
    }

    /** Toggles selection of one saved certificate for batch removal. */
    fun toggleSelection(key: TrustedCertificateKey) {
        local.update { current ->
            val next = if (key in current.selected) current.selected - key else current.selected + key
            current.copy(selected = next)
        }
    }

    /** Removes one saved certificate immediately. */
    fun removeCertificate(key: TrustedCertificateKey) {
        store.remove(setOf(key))
        local.update { it.copy(selected = it.selected - key) }
    }

    /** Removes all currently selected saved certificates. */
    fun removeSelected() {
        val keys = state.value.selected
        if (keys.isEmpty()) return
        store.remove(keys)
        local.update { it.copy(selected = emptySet()) }
    }

    /** Opens the confirmation dialog to remove all saved certificates. */
    fun requestRemoveAll() {
        if (store.certificates.value.isEmpty()) return
        local.update { it.copy(confirmRemoveAll = true) }
    }

    /** Closes the remove-all confirmation dialog without removing anything. */
    fun dismissRemoveAll() {
        local.update { it.copy(confirmRemoveAll = false) }
    }

    /** Removes every saved certificate from the encrypted store. */
    fun confirmRemoveAll() {
        store.removeAll()
        local.update { it.copy(selected = emptySet(), confirmRemoveAll = false) }
    }

    fun loadIssueShown() = store.loadIssueShown()
}
