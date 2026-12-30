package us.theworkmans.proseplow.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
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
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import us.theworkmans.proseplow.R
import us.theworkmans.proseplow.chat.ChatController
import us.theworkmans.proseplow.chat.ChatState
import us.theworkmans.proseplow.chat.OpenChat
import us.theworkmans.proseplow.chat.modelName
import us.theworkmans.proseplow.core.brave.BraveFreshness
import us.theworkmans.proseplow.core.brave.BraveSafeSearch
import us.theworkmans.proseplow.core.brave.BraveSearchHistory
import us.theworkmans.proseplow.core.brave.BraveSearchHistoryEntry
import us.theworkmans.proseplow.core.brave.BraveSearchPreferences
import us.theworkmans.proseplow.core.brave.BraveSearchRequest
import us.theworkmans.proseplow.core.brave.BraveSearchService
import us.theworkmans.proseplow.core.brave.BraveSearchTransport
import us.theworkmans.proseplow.core.chat.ChatSession
import us.theworkmans.proseplow.core.chat.Clock
import us.theworkmans.proseplow.core.chat.MessageExpiry
import us.theworkmans.proseplow.core.chat.SessionSummary
import us.theworkmans.proseplow.data.AppSettings
import us.theworkmans.proseplow.data.BraveApiKeyStore
import us.theworkmans.proseplow.data.SettingsStore
import us.theworkmans.proseplow.security.KeyDestroyedException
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
 * result count, SafeSearch, freshness, "Always allow" and "Allow while locked" in `settings.enc`,
 * opens [BraveSearchHistoryScreen] to view searches derived from current conversations, and provides
 * per-model enable switches for every offered tool-capable model.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun BraveSearchSettingsScreen(
    viewModel: SettingsViewModel,
    braveViewModel: BraveSearchSettingsViewModel,
    onBack: () -> Unit,
    onOpenSearchHistory: () -> Unit = {},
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

            ToolSwitchRow(
                title = stringResource(R.string.brave_always_allow_title),
                support = stringResource(R.string.brave_always_allow_support),
                checked = stored.braveSearch.alwaysAllow,
                onCheckedChange = viewModel::onBraveAlwaysAllowChange,
            )

            ToolSwitchRow(
                title = stringResource(R.string.tool_allow_while_locked_title),
                support = stringResource(R.string.brave_allow_locked_support),
                checked = stored.braveSearch.allowWhileLocked,
                onCheckedChange = viewModel::onBraveAllowWhileLockedChange,
            )

            BraveSearchHistoryRow(onClick = onOpenSearchHistory)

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

@Composable
private fun BraveSearchHistoryRow(onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.medium)
            .clickable(
                onClickLabel = stringResource(R.string.brave_history_open),
                role = Role.Button,
                onClick = onClick,
            )
            .heightIn(min = 56.dp)
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(stringResource(R.string.brave_history_title), style = MaterialTheme.typography.titleMedium)
            Text(
                stringResource(R.string.brave_history_row_support),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Icon(
            painterResource(R.drawable.ic_chevron_right),
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/**
 * One formatted row shown on [BraveSearchHistoryScreen].
 *
 * @property messageId unique identifier of the tool message that recorded this search.
 * @property sessionId identifier of the chat containing this search.
 * @property chatTitle chat title as stored or derived (empty when untitled).
 * @property query sanitised single-line search query sent to Brave Search.
 * @property modelId identifier of the model that issued the `brave_search` call.
 * @property timestampMillis trusted epoch-millisecond timestamp of the search.
 * @property formattedTime [timestampMillis] formatted in the user's locale.
 * @property resultCount number of search results returned, or null when [failed] is true.
 * @property failed true when the search was sent to Brave Search and failed with an API or network error.
 */
data class BraveSearchHistoryItem(
    val messageId: String,
    val sessionId: String,
    val chatTitle: String,
    val query: String,
    val modelId: String,
    val timestampMillis: Long,
    val formattedTime: String,
    val resultCount: Int?,
    val failed: Boolean,
)

/** Immutable screen state published by [BraveSearchHistoryViewModel]. */
data class BraveSearchHistoryUiState(
    val loading: Boolean = false,
    val items: List<BraveSearchHistoryItem> = emptyList(),
)

/**
 * ViewModel for [BraveSearchHistoryScreen], deriving Brave Search history directly from the live
 * and stored [ChatSession] conversations in [ChatController] without writing or maintaining any
 * separate history file.
 *
 * Unloaded encrypted chats are decrypted on [ioDispatcher] through [ChatController.sessionSnapshot],
 * checked against [MessageExpiry] under [SettingsStore]'s active unpinned and pinned chat lifetimes
 * at [clock]'s trusted time, and cached only as extracted [BraveSearchHistoryEntry] summaries for
 * the lifetime of this ViewModel (cleared when leaving the screen or locking).
 */
class BraveSearchHistoryViewModel(
    private val chat: ChatController,
    private val settings: SettingsStore,
    private val clock: Clock,
    private val formatTimestamp: (Long) -> String,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : ViewModel() {

    private data class CachedUnloadedSession(
        val updatedAtMillis: Long,
        val oldestMessageAtMillis: Long?,
        val pinned: Boolean,
        val title: String,
        val fileMillis: Long,
        val incomplete: Boolean,
        val firstMessageMillis: Long?,
        val entries: List<BraveSearchHistoryEntry>,
    )

    private val _state = MutableStateFlow(BraveSearchHistoryUiState())
    val state: StateFlow<BraveSearchHistoryUiState> = _state.asStateFlow()

    private val unloadedCache = HashMap<String, CachedUnloadedSession>()
    private var scanJob: Job? = null
    private var inFlightUnloadedIds: Set<String> = emptySet()
    private var keyDestroyed: Boolean = false

    init {
        rebuild(chat.state.value, settings.settings.value)
        viewModelScope.launch {
            combine(chat.state, settings.settings) { chatState, appSettings ->
                chatState to appSettings
            }.collect { (chatState, appSettings) ->
                rebuild(chatState, appSettings)
            }
        }
    }

    /** Re-evaluates search history and chat expiry against the current trusted time. */
    fun refresh() {
        rebuild(chat.state.value, settings.settings.value)
    }

    override fun onCleared() {
        scanJob?.cancel()
        scanJob = null
        inFlightUnloadedIds = emptySet()
        unloadedCache.clear()
        super.onCleared()
    }

    private fun rebuild(chatState: ChatState, appSettings: AppSettings) {
        if (keyDestroyed) return
        val summaries = chatState.chats
        val listedIds = summaries.mapTo(HashSet()) { it.id }
        unloadedCache.keys.retainAll(listedIds)

        val missingSummaries = ArrayList<SessionSummary>()
        for (summary in summaries) {
            if (chat.isLoaded(summary.id)) {
                unloadedCache.remove(summary.id)
            } else {
                val cached = unloadedCache[summary.id]
                if (cached == null ||
                    cached.updatedAtMillis != summary.updatedAtMillis ||
                    cached.oldestMessageAtMillis != summary.oldestMessageAtMillis ||
                    cached.pinned != summary.pinned ||
                    cached.title != summary.title
                ) {
                    unloadedCache.remove(summary.id)
                    missingSummaries += summary
                }
            }
        }

        if (missingSummaries.isEmpty()) {
            scanJob?.cancel()
            scanJob = null
            inFlightUnloadedIds = emptySet()
            _state.value = BraveSearchHistoryUiState(
                loading = false,
                items = collectCurrentItems(chatState, appSettings),
            )
            return
        }

        val requestedIds = missingSummaries.mapTo(LinkedHashSet()) { it.id }
        _state.value = BraveSearchHistoryUiState(
            loading = true,
            items = collectCurrentItems(chatState, appSettings),
        )
        if (scanJob?.isActive == true && inFlightUnloadedIds == requestedIds) {
            return
        }
        scanJob?.cancel()
        inFlightUnloadedIds = requestedIds
        val targets = missingSummaries.toList()
        val job = viewModelScope.launch {
            var abortedByKeyDestruction = false
            val loadedBatch = withContext(ioDispatcher) {
                val now = clock.nowMillis()
                val out = ArrayList<Pair<String, CachedUnloadedSession>>(targets.size)
                for (summary in targets) {
                    ensureActive()
                    val snapshot = try {
                        chat.readSessionForHistory(summary.id)
                    } catch (_: KeyDestroyedException) {
                        abortedByKeyDestruction = true
                        break
                    }
                    ensureActive()
                    if (snapshot == null) {
                        out += summary.id to CachedUnloadedSession(
                            updatedAtMillis = summary.updatedAtMillis,
                            oldestMessageAtMillis = summary.oldestMessageAtMillis,
                            pinned = summary.pinned,
                            title = summary.title,
                            fileMillis = summary.updatedAtMillis,
                            incomplete = false,
                            firstMessageMillis = summary.oldestMessageAtMillis,
                            entries = emptyList(),
                        )
                    } else {
                        val normalised = MessageExpiry.normalised(
                            session = snapshot.session,
                            nowMillis = now,
                            fileMillis = snapshot.fileMillis,
                        )
                        val firstMillis = normalised.messages.minOfOrNull { it.createdAtMillis }
                        val extracted = BraveSearchHistory.extractFromSession(normalised)
                        out += summary.id to CachedUnloadedSession(
                            updatedAtMillis = summary.updatedAtMillis,
                            oldestMessageAtMillis = summary.oldestMessageAtMillis,
                            pinned = summary.pinned,
                            title = summary.title,
                            fileMillis = snapshot.fileMillis,
                            incomplete = snapshot.incomplete,
                            firstMessageMillis = firstMillis,
                            entries = extracted,
                        )
                    }
                }
                out
            }
            inFlightUnloadedIds = emptySet()
            scanJob = null
            if (abortedByKeyDestruction) {
                keyDestroyed = true
                unloadedCache.clear()
                _state.value = BraveSearchHistoryUiState(loading = false, items = emptyList())
                return@launch
            }
            for ((id, cachedSession) in loadedBatch) {
                val currentSummary = chat.state.value.chats.firstOrNull { it.id == id }
                if (currentSummary != null &&
                    !chat.isLoaded(id) &&
                    currentSummary.updatedAtMillis == cachedSession.updatedAtMillis &&
                    currentSummary.oldestMessageAtMillis == cachedSession.oldestMessageAtMillis &&
                    currentSummary.pinned == cachedSession.pinned &&
                    currentSummary.title == cachedSession.title
                ) {
                    unloadedCache[id] = cachedSession
                }
            }
            rebuild(chat.state.value, settings.settings.value)
        }
        scanJob = job
    }

    private fun collectCurrentItems(
        chatState: ChatState,
        appSettings: AppSettings,
    ): List<BraveSearchHistoryItem> {
        val now = clock.nowMillis()
        val unpinnedLifetime = appSettings.messageLifetime
        val pinnedLifetime = appSettings.pinnedChatLifetime.asMessageLifetime
        val openReady = (chatState.open as? OpenChat.Ready)?.session
        val seenIds = HashSet<String>()
        val perSessionEntries = ArrayList<List<BraveSearchHistoryEntry>>()

        fun addLoadedSession(raw: ChatSession) {
            if (!seenIds.add(raw.id)) return
            val activeLimit = if (raw.pinned) pinnedLifetime else unpinnedLifetime
            val normalised = MessageExpiry.normalised(raw, now, fileMillis = raw.updatedAtMillis)
            if (MessageExpiry.isExpired(normalised, activeLimit, now)) return
            val extracted = BraveSearchHistory.extractFromSession(normalised)
            if (extracted.isNotEmpty()) {
                perSessionEntries += extracted
            }
        }

        for (summary in chatState.chats) {
            if (openReady != null && openReady.id == summary.id) {
                addLoadedSession(openReady)
            } else if (chat.isLoaded(summary.id)) {
                chat.sessionSnapshot(summary.id)?.let(::addLoadedSession)
            } else {
                val cached = unloadedCache[summary.id] ?: continue
                if (!seenIds.add(summary.id)) continue
                val activeLimit = if (cached.pinned) pinnedLifetime else unpinnedLifetime
                val firstMillis = cached.firstMessageMillis
                val messageExpired = firstMillis != null && MessageExpiry.fileExpired(firstMillis, activeLimit, now)
                if (messageExpired && (!cached.incomplete || MessageExpiry.fileExpired(cached.fileMillis, activeLimit, now))) {
                    continue
                }
                if (cached.entries.isNotEmpty()) {
                    perSessionEntries += cached.entries
                }
            }
        }
        if (openReady != null && openReady.id !in seenIds) {
            addLoadedSession(openReady)
        }

        return BraveSearchHistory.sortNewestFirst(perSessionEntries).map { entry ->
            BraveSearchHistoryItem(
                messageId = entry.messageId,
                sessionId = entry.sessionId,
                chatTitle = entry.chatTitle,
                query = entry.query,
                modelId = entry.modelId,
                timestampMillis = entry.timestampMillis,
                formattedTime = formatTimestamp(entry.timestampMillis),
                resultCount = entry.resultCount,
                failed = entry.failed,
            )
        }
    }
}

/**
 * Search history sub-panel opened from [BraveSearchSettingsScreen]
 * (`Settings -> Tools -> Brave Search -> Search history`), listing executed Brave Search queries
 * newest-first with their formatted date and time, the model that issued the search, result count
 * (or failure status), and conversation title.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BraveSearchHistoryScreen(
    viewModel: BraveSearchHistoryViewModel,
    onBack: () -> Unit,
) {
    ProtectWindow()
    val state by viewModel.state.collectAsStateWithLifecycle()

    LifecycleResumeEffect(viewModel) {
        viewModel.refresh()
        onPauseOrDispose { }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        stringResource(R.string.brave_history_title),
                        modifier = Modifier.semantics { heading() },
                    )
                },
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
            Text(
                stringResource(R.string.brave_history_intro),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            if (state.loading) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                Text(
                    stringResource(R.string.brave_history_loading),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                )
            }

            if (!state.loading && state.items.isEmpty()) {
                Text(
                    stringResource(R.string.brave_history_empty),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                for (item in state.items) {
                    key(item.sessionId to item.messageId) {
                        BraveSearchHistoryCard(item = item)
                    }
                }
            }
        }
    }
}

@Composable
private fun BraveSearchHistoryCard(item: BraveSearchHistoryItem) {
    val chatLabel = item.chatTitle.ifEmpty { stringResource(R.string.chat_untitled) }
    val outcomeText = if (item.failed) {
        stringResource(R.string.brave_history_failed)
    } else {
        val count = item.resultCount ?: 0
        pluralStringResource(R.plurals.brave_history_results, count, count)
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.medium)
            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f))
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        SelectionContainer {
            Text(
                text = item.query,
                style = MaterialTheme.typography.bodyLarge,
                fontFamily = FontFamily.Monospace,
            )
        }
        Text(
            text = stringResource(
                R.string.brave_history_time_and_model,
                item.formattedTime,
                modelName(item.modelId),
            ),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text = stringResource(
                R.string.brave_history_outcome_and_chat,
                outcomeText,
                chatLabel,
            ),
            style = MaterialTheme.typography.bodySmall,
            color = if (item.failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
