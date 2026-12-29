package us.theworkmans.proseplow.settings

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuAnchorType
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import us.theworkmans.proseplow.R
import us.theworkmans.proseplow.chat.modelName
import us.theworkmans.proseplow.core.brave.BraveFreshness
import us.theworkmans.proseplow.core.brave.BraveSafeSearch
import us.theworkmans.proseplow.core.brave.BraveSearchPreferences
import us.theworkmans.proseplow.core.brave.BraveSearchRequest
import us.theworkmans.proseplow.core.brave.BraveSearchService
import us.theworkmans.proseplow.core.brave.BraveSearchTransport
import us.theworkmans.proseplow.data.BraveApiKeyStore
import us.theworkmans.proseplow.ui.NoPersonalizedLearning
import us.theworkmans.proseplow.ui.NoticeCard
import us.theworkmans.proseplow.ui.ProtectWindow
import us.theworkmans.proseplow.ui.SectionTitle
import us.theworkmans.proseplow.ui.discardObscuredTouches
import java.io.IOException

private val KeyCheckSuccessLight = Color(0xFF1B6E2D)
private val KeyCheckSuccessDark = Color(0xFF81C995)

/**
 * ViewModel for the API key controls and live connection probe on [BraveSearchSettingsScreen].
 *
 * Never holds the API key in ViewModel state: [saveApiKey] receives a [CharArray], seals it into
 * `brave-key.enc` on [ioDispatcher] through [BraveApiKeyStore], and wipes the array in `finally`
 * and on cancellation.
 */
class BraveSearchSettingsViewModel(
    private val keyStore: BraveApiKeyStore,
    private val transport: BraveSearchTransport,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    val probeQuery: String = BraveSearchService.PROBE_QUERY,
) : ViewModel() {

    /** Status of the user-initiated "Test API key" probe against `api.search.brave.com`. */
    sealed interface KeyTestStatus {
        data object Idle : KeyTestStatus
        data object Checking : KeyTestStatus
        data class Passed(val resultCount: Int) : KeyTestStatus
        data class Failed(val detail: String) : KeyTestStatus
    }

    val hasKey: StateFlow<Boolean> = keyStore.hasKey
    val loadIssue: StateFlow<BraveApiKeyStore.LoadIssue?> = keyStore.loadIssue

    private val _testStatus = MutableStateFlow<KeyTestStatus>(KeyTestStatus.Idle)
    val testStatus: StateFlow<KeyTestStatus> = _testStatus.asStateFlow()

    private var keyMutationJob: Job? = null
    private var testJob: Job? = null

    fun loadIssueShown() = keyStore.loadIssueShown()

    /**
     * Seals [chars] into `brave-key.enc` on [ioDispatcher] and wipes [chars] immediately before
     * returning, plus the working copy once the background write finishes or is cancelled.
     */
    fun saveApiKey(chars: CharArray) {
        val copy = try {
            chars.copyOf()
        } finally {
            chars.fill('\u0000')
        }
        testJob?.cancel()
        testJob = null
        _testStatus.value = KeyTestStatus.Idle
        val previous = keyMutationJob
        val job = viewModelScope.launch {
            try {
                previous?.join()
                withContext(ioDispatcher) {
                    keyStore.save(copy)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: IOException) {
                val reason = e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
                _testStatus.value = KeyTestStatus.Failed(reason)
            } finally {
                copy.fill('\u0000')
            }
        }
        job.invokeOnCompletion {
            copy.fill('\u0000')
        }
        keyMutationJob = job
    }

    /** Deletes `brave-key.enc` and any `kept/brave-key.*.enc` backup copies on [ioDispatcher]. */
    fun clearApiKey() {
        testJob?.cancel()
        testJob = null
        _testStatus.value = KeyTestStatus.Idle
        val previous = keyMutationJob
        keyMutationJob = viewModelScope.launch {
            try {
                previous?.join()
                withContext(ioDispatcher) {
                    keyStore.clear()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: IOException) {
                val reason = e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
                _testStatus.value = KeyTestStatus.Failed(reason)
            }
        }
    }

    /**
     * Saves [chars] into `brave-key.enc` (wiping [chars] synchronously and the working copy on
     * completion or cancellation) and probes `api.search.brave.com` inside a single sequential
     * coroutine, aborting immediately with [KeyTestStatus.Failed] without probing any previously
     * saved key if the save fails or rejects [chars].
     */
    fun saveAndTestApiKey(chars: CharArray) {
        val copy = try {
            chars.copyOf()
        } finally {
            chars.fill('\u0000')
        }
        testJob?.cancel()
        testJob = null
        _testStatus.value = KeyTestStatus.Checking
        val previous = keyMutationJob
        val job = viewModelScope.launch {
            try {
                previous?.join()
                val saved = try {
                    withContext(ioDispatcher) {
                        keyStore.save(copy)
                    }
                } finally {
                    copy.fill('\u0000')
                }
                if (!saved) {
                    _testStatus.value = KeyTestStatus.Failed("Enter a single-line ASCII API token without spaces.")
                    return@launch
                }
                val service = BraveSearchService(transport)
                val hits = withContext(ioDispatcher) {
                    service.search(
                        BraveSearchRequest(
                            query = probeQuery,
                            count = 1,
                            safeSearch = BraveSafeSearch.MODERATE,
                            freshness = BraveFreshness.ANY,
                        ),
                    )
                }
                _testStatus.value = KeyTestStatus.Passed(hits.size)
            } catch (e: CancellationException) {
                throw e
            } catch (e: IOException) {
                val detail = e.message?.takeIf { it.isNotBlank() } ?: "Network request failed."
                _testStatus.value = KeyTestStatus.Failed(detail)
            } finally {
                copy.fill('\u0000')
            }
        }
        job.invokeOnCompletion {
            copy.fill('\u0000')
        }
        keyMutationJob = job
        testJob = job
    }

    /** Runs a single-result live query against `api.search.brave.com` using the saved API key. */
    fun testApiKey() {
        val pendingMutation = keyMutationJob
        if (pendingMutation == null && !keyStore.isConfigured) {
            _testStatus.value = KeyTestStatus.Failed("No Brave Search API key is saved.")
            return
        }
        testJob?.cancel()
        _testStatus.value = KeyTestStatus.Checking
        testJob = viewModelScope.launch {
            try {
                pendingMutation?.join()
                if (!keyStore.isConfigured) {
                    _testStatus.value = KeyTestStatus.Failed("No Brave Search API key is saved.")
                    return@launch
                }
                val service = BraveSearchService(transport)
                val hits = withContext(ioDispatcher) {
                    service.search(
                        BraveSearchRequest(
                            query = probeQuery,
                            count = 1,
                            safeSearch = BraveSafeSearch.MODERATE,
                            freshness = BraveFreshness.ANY,
                        ),
                    )
                }
                _testStatus.value = KeyTestStatus.Passed(hits.size)
            } catch (e: CancellationException) {
                throw e
            } catch (e: IOException) {
                val detail = e.message?.takeIf { it.isNotBlank() } ?: "Network request failed."
                _testStatus.value = KeyTestStatus.Failed(detail)
            }
        }
    }
}

/**
 * Dedicated Brave Search panel opened from Settings -> Tools: manages the zeroable encrypted Brave
 * Search API key (`files/brave-key.enc`) with a live "Test API key" check, configures default
 * result count, SafeSearch and freshness in `settings.enc`, and provides per-model enable switches
 * for every offered tool-capable model.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun BraveSearchSettingsScreen(
    viewModel: SettingsViewModel,
    braveViewModel: BraveSearchSettingsViewModel,
    onBack: () -> Unit,
) {
    ProtectWindow()
    val stored by viewModel.stored.collectAsStateWithLifecycle()
    val hasKey by braveViewModel.hasKey.collectAsStateWithLifecycle()
    val keyLoadIssue by braveViewModel.loadIssue.collectAsStateWithLifecycle()
    val testStatus by braveViewModel.testStatus.collectAsStateWithLifecycle()

    var keyInput by remember { mutableStateOf("") }
    DisposableEffect(Unit) {
        onDispose { keyInput = "" }
    }
    val keyTrimmedValid = remember(keyInput) { BraveApiKeyStore.isValidTokenText(keyInput) }
    val keyInputInvalid = keyInput.isNotEmpty() && !keyTrimmedValid

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.tools_brave_search), modifier = Modifier.semantics { heading() }) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(painterResource(R.drawable.ic_arrow_back), contentDescription = stringResource(R.string.back))
                    }
                },
            )
        },
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .consumeWindowInsets(innerPadding)
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            keyLoadIssue?.let {
                NoticeCard(
                    title = stringResource(R.string.brave_key_issue_title),
                    detail = stringResource(R.string.brave_key_issue_unreadable),
                ) {
                    TextButton(onClick = braveViewModel::loadIssueShown) {
                        Text(stringResource(R.string.ok))
                    }
                }
            }

            Text(
                stringResource(R.string.brave_section_support),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            Text(
                text = stringResource(
                    if (hasKey) R.string.brave_key_status_saved else R.string.brave_key_status_missing,
                ),
                style = MaterialTheme.typography.titleSmall,
                color = if (hasKey) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            )

            NoPersonalizedLearning {
                OutlinedTextField(
                    value = keyInput,
                    onValueChange = { keyInput = it },
                    label = { Text(stringResource(R.string.brave_key_field_label)) },
                    placeholder = { Text(stringResource(R.string.brave_key_field_hint)) },
                    singleLine = true,
                    isError = keyInputInvalid,
                    visualTransformation = remember { PasswordVisualTransformation('\u2022') },
                    supportingText = {
                        if (keyInputInvalid) {
                            Text(
                                stringResource(R.string.brave_key_field_invalid) + " " + stringResource(R.string.invalid_not_saved),
                                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                            )
                        } else {
                            Text(stringResource(R.string.brave_key_field_support))
                        }
                    },
                    keyboardOptions = KeyboardOptions(
                        capitalization = KeyboardCapitalization.None,
                        autoCorrectEnabled = false,
                        keyboardType = KeyboardType.Password,
                    ),
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Button(
                    onClick = {
                        val chars = keyInput.toCharArray()
                        keyInput = ""
                        braveViewModel.saveApiKey(chars)
                    },
                    enabled = keyTrimmedValid,
                ) {
                    Text(stringResource(R.string.brave_key_save))
                }
                OutlinedButton(
                    onClick = {
                        keyInput = ""
                        braveViewModel.clearApiKey()
                    },
                    enabled = hasKey || keyInput.isNotEmpty(),
                ) {
                    Text(stringResource(R.string.brave_key_clear))
                }
                OutlinedButton(
                    onClick = {
                        if (keyTrimmedValid) {
                            val chars = keyInput.toCharArray()
                            keyInput = ""
                            braveViewModel.saveAndTestApiKey(chars)
                        } else {
                            braveViewModel.testApiKey()
                        }
                    },
                    enabled = !keyInputInvalid && (hasKey || keyTrimmedValid) &&
                        testStatus !is BraveSearchSettingsViewModel.KeyTestStatus.Checking,
                ) {
                    Text(stringResource(R.string.brave_key_test))
                }
            }

            if (testStatus !is BraveSearchSettingsViewModel.KeyTestStatus.Idle) {
                BraveKeyTestIndicator(testStatus)
            }

            BraveResultCountPicker(
                selectedCount = stored.braveSearch.defaultCount,
                onSelect = viewModel::onBraveResultCountChange,
            )
            BraveSafeSearchPicker(
                selected = stored.braveSearch.safeSearch,
                onSelect = viewModel::onBraveSafeSearchChange,
            )
            BraveFreshnessPicker(
                selected = stored.braveSearch.freshness,
                onSelect = viewModel::onBraveFreshnessChange,
            )

            SectionTitle(stringResource(R.string.section_models))
            val toolModels = viewModel.toolCapableModels
            if (toolModels.isEmpty()) {
                Text(
                    stringResource(R.string.wikipedia_no_tool_models),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                val support = stringResource(R.string.tools_brave_search_support)
                for (model in toolModels) {
                    ToolSwitchRow(
                        title = modelName(model.id),
                        support = support,
                        checked = viewModel.braveSearchEnabled(model, stored),
                        onCheckedChange = { viewModel.onBraveSearchChange(model.id, it) },
                    )
                }
            }
        }
    }
}

@Composable
private fun BraveKeyTestIndicator(status: BraveSearchSettingsViewModel.KeyTestStatus) {
    val okColor = if (isSystemInDarkTheme()) KeyCheckSuccessDark else KeyCheckSuccessLight
    val errColor = MaterialTheme.colorScheme.error
    val neutralColor = MaterialTheme.colorScheme.onSurfaceVariant

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .semantics { liveRegion = LiveRegionMode.Polite },
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        when (status) {
            BraveSearchSettingsViewModel.KeyTestStatus.Idle -> Unit
            BraveSearchSettingsViewModel.KeyTestStatus.Checking -> {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                Text(
                    text = stringResource(R.string.brave_key_test_checking),
                    style = MaterialTheme.typography.bodySmall,
                    color = neutralColor,
                )
            }
            is BraveSearchSettingsViewModel.KeyTestStatus.Passed -> {
                Text(
                    text = pluralStringResource(
                        R.plurals.brave_key_test_ok,
                        status.resultCount,
                        status.resultCount,
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = okColor,
                )
            }
            is BraveSearchSettingsViewModel.KeyTestStatus.Failed -> {
                Text(
                    text = stringResource(R.string.brave_key_test_failed, status.detail),
                    style = MaterialTheme.typography.bodySmall,
                    color = errColor,
                )
            }
        }
    }
}

@Composable
private fun BraveResultCountPicker(selectedCount: Int, onSelect: (Int) -> Unit) {
    val choices = BraveSearchPreferences.COUNT_CHOICES
    val labels = choices.associateWith { count -> stringResource(R.string.brave_count_option, count) }
    BraveChoiceDropdown(
        label = stringResource(R.string.brave_count_label),
        support = stringResource(R.string.brave_count_support),
        choices = choices,
        labels = labels,
        selected = selectedCount,
        onSelect = onSelect,
    )
}

@Composable
private fun BraveSafeSearchPicker(selected: BraveSafeSearch, onSelect: (BraveSafeSearch) -> Unit) {
    val choices = BraveSafeSearch.entries
    val labels = mapOf(
        BraveSafeSearch.OFF to stringResource(R.string.brave_safesearch_off),
        BraveSafeSearch.MODERATE to stringResource(R.string.brave_safesearch_moderate),
        BraveSafeSearch.STRICT to stringResource(R.string.brave_safesearch_strict),
    )
    BraveChoiceDropdown(
        label = stringResource(R.string.brave_safesearch_label),
        support = stringResource(R.string.brave_safesearch_support),
        choices = choices,
        labels = labels,
        selected = selected,
        onSelect = onSelect,
    )
}

@Composable
private fun BraveFreshnessPicker(selected: BraveFreshness, onSelect: (BraveFreshness) -> Unit) {
    val choices = BraveFreshness.entries
    val labels = mapOf(
        BraveFreshness.ANY to stringResource(R.string.brave_freshness_any),
        BraveFreshness.PAST_DAY to stringResource(R.string.brave_freshness_day),
        BraveFreshness.PAST_WEEK to stringResource(R.string.brave_freshness_week),
        BraveFreshness.PAST_MONTH to stringResource(R.string.brave_freshness_month),
        BraveFreshness.PAST_YEAR to stringResource(R.string.brave_freshness_year),
    )
    BraveChoiceDropdown(
        label = stringResource(R.string.brave_freshness_label),
        support = stringResource(R.string.brave_freshness_support),
        choices = choices,
        labels = labels,
        selected = selected,
        onSelect = onSelect,
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun <T> BraveChoiceDropdown(
    label: String,
    support: String,
    choices: List<T>,
    labels: Map<T, String>,
    selected: T,
    onSelect: (T) -> Unit,
) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    ExposedDropdownMenuBox(expanded = expanded, onExpandedChange = { expanded = it }) {
        OutlinedTextField(
            value = labels[selected].orEmpty(),
            onValueChange = {},
            readOnly = true,
            singleLine = true,
            label = { Text(label) },
            supportingText = { Text(support) },
            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = expanded) },
            modifier = Modifier
                .menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable)
                .fillMaxWidth(),
        )
        ExposedDropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
            modifier = Modifier.discardObscuredTouches(),
        ) {
            ProtectWindow()
            for (choice in choices) {
                DropdownMenuItem(
                    text = { Text(labels[choice].orEmpty()) },
                    onClick = {
                        expanded = false
                        onSelect(choice)
                    },
                )
            }
        }
    }
}
