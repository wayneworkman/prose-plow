package us.theworkmans.proseplow.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import us.theworkmans.proseplow.BuildConfig
import us.theworkmans.proseplow.core.wikipedia.TrustedCertificateKey
import us.theworkmans.proseplow.core.wikipedia.WikipediaEndpoint
import us.theworkmans.proseplow.core.wikipedia.WikipediaEndpointProbe
import us.theworkmans.proseplow.core.wikipedia.WikipediaProbeStatus
import us.theworkmans.proseplow.core.wikipedia.WikipediaTransportFactory
import us.theworkmans.proseplow.data.SettingsStore
import us.theworkmans.proseplow.data.TrustedCertificateStore

/**
 * Runs the two-step search + article-retrieval health check whenever a valid non-default
 * [WikipediaEndpoint] is configured in Settings, or when the user trusts/removes a TLS certificate
 * or asks to test again.
 */
class WikipediaEndpointProbeViewModel(
    private val settings: SettingsStore,
    trustedCertificates: TrustedCertificateStore,
    private val transportFactory: WikipediaTransportFactory,
    val probeQuery: String = BuildConfig.WIKIPEDIA_PROBE_QUERY,
    private val probeSearchLimit: Int = BuildConfig.WIKIPEDIA_PROBE_SEARCH_LIMIT,
    private val debounceMillis: Long = DEFAULT_DEBOUNCE_MILLIS,
) : ViewModel() {

    private data class Trigger(
        val endpoint: WikipediaEndpoint,
        val certKeys: List<TrustedCertificateKey>,
    )

    private val _status = MutableStateFlow<WikipediaProbeStatus>(WikipediaProbeStatus.Idle)
    val status: StateFlow<WikipediaProbeStatus> = _status.asStateFlow()

    private var probeJob: Job? = null
    private var firstEmission = true

    init {
        viewModelScope.launch {
            combine(
                settings.settings.map { it.wikipediaEndpoint },
                trustedCertificates.certificates.map { list -> list.map { it.key } },
            ) { endpoint, certKeys ->
                Trigger(endpoint, certKeys)
            }
                .distinctUntilChanged()
                .collect { trigger ->
                    val immediate = firstEmission
                    firstEmission = false
                    startProbe(trigger.endpoint, immediate = immediate)
                }
        }
    }

    /** Immediately re-runs the two-step check against the active custom Wikipedia endpoint. */
    fun retest() {
        startProbe(settings.settings.value.wikipediaEndpoint, immediate = true)
    }

    private fun startProbe(endpoint: WikipediaEndpoint, immediate: Boolean) {
        probeJob?.cancel()
        probeJob = null
        if (endpoint.isDefault) {
            _status.value = WikipediaProbeStatus.Idle
            return
        }
        probeJob = viewModelScope.launch {
            if (!immediate && debounceMillis > 0L) {
                delay(debounceMillis)
            }
            WikipediaEndpointProbe.run(
                endpoint = endpoint,
                transport = transportFactory.forEndpoint(endpoint),
                probeQuery = probeQuery,
                probeSearchLimit = probeSearchLimit,
                onStatus = { _status.value = it },
            )
        }
    }

    companion object {
        const val DEFAULT_DEBOUNCE_MILLIS: Long = 500L
    }
}
