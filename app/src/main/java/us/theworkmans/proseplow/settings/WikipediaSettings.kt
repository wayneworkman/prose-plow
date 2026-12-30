package us.theworkmans.proseplow.settings

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import us.theworkmans.proseplow.BuildConfig
import us.theworkmans.proseplow.R
import us.theworkmans.proseplow.chat.modelName
import us.theworkmans.proseplow.core.wikipedia.WikipediaProbeStatus
import us.theworkmans.proseplow.ui.LocalNetworkPermission
import us.theworkmans.proseplow.ui.ProtectWindow
import us.theworkmans.proseplow.ui.SectionTitle

private val ProbeSuccessLight = Color(0xFF1B6E2D)
private val ProbeSuccessDark = Color(0xFF81C995)

/**
 * Dedicated Wikipedia panel opened from Settings -> Tools: configures the global MediaWiki
 * endpoint URL (defaulting to `https://en.wikipedia.org`), runs the live two-step connection check
 * (search + retrieval of the first search result) with manual retest and Android 17 local-network
 * permission request when needed, manages the optional `en.wikipedia.org` contact email, links to
 * [TrustedCertificatesScreen], configures `"Allow while locked"`, and provides per-model Wikipedia
 * enable switches for every offered tool-capable model.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun WikipediaSettingsScreen(
    viewModel: SettingsViewModel,
    probeStatus: WikipediaProbeStatus = WikipediaProbeStatus.Idle,
    probeQuery: String = BuildConfig.WIKIPEDIA_PROBE_QUERY,
    onRetestEndpoint: () -> Unit = {},
    trustedCertificateCount: Int = 0,
    onBack: () -> Unit,
    onOpenTrustedCertificates: () -> Unit = {},
) {
    ProtectWindow()
    val stored by viewModel.stored.collectAsStateWithLifecycle()
    val emailPrompt by viewModel.wikipediaEmailPrompt.collectAsStateWithLifecycle()
    val endpointText = viewModel.wikipediaEndpointText
    val invalid = viewModel.wikipediaEndpointInvalid
    val context = LocalContext.current
    var localNetworkGranted by remember { mutableStateOf(LocalNetworkPermission.isGranted(context)) }
    var localNetworkRemovedUntilKill by remember { mutableStateOf(LocalNetworkPermission.isRemovedUntilKill()) }
    LifecycleResumeEffect(context) {
        localNetworkGranted = LocalNetworkPermission.isGranted(context)
        localNetworkRemovedUntilKill = LocalNetworkPermission.isRemovedUntilKill()
        onPauseOrDispose { }
    }
    val localNetworkLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted ->
        val removed = LocalNetworkPermission.isRemovedUntilKill()
        localNetworkRemovedUntilKill = removed
        val hasPermission = (granted && !removed) || LocalNetworkPermission.isGranted(context)
        localNetworkGranted = hasPermission
        if (hasPermission) onRetestEndpoint()
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.tools_wikipedia), modifier = Modifier.semantics { heading() }) },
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
                stringResource(R.string.wikipedia_section_support),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            OutlinedTextField(
                value = endpointText,
                onValueChange = viewModel::onWikipediaEndpointChange,
                label = { Text(stringResource(R.string.wikipedia_endpoint_label)) },
                placeholder = { Text(stringResource(R.string.wikipedia_endpoint_hint)) },
                singleLine = true,
                isError = invalid,
                supportingText = {
                    if (invalid) {
                        Text(
                            stringResource(R.string.wikipedia_endpoint_invalid) + " " + stringResource(R.string.invalid_not_saved),
                            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                        )
                    } else if (stored.wikipediaEndpoint.isDefault) {
                        Text(stringResource(R.string.wikipedia_endpoint_support_default))
                    } else {
                        Text(
                            stringResource(
                                R.string.wikipedia_endpoint_support_custom,
                                stored.wikipediaEndpoint.baseUrl,
                                stored.wikipediaEndpoint.apiPath,
                            ),
                        )
                    }
                },
                trailingIcon = if (endpointText.isEmpty()) {
                    null
                } else {
                    {
                        IconButton(onClick = viewModel::useDefaultWikipediaEndpoint) {
                            Icon(
                                painterResource(R.drawable.ic_close),
                                contentDescription = stringResource(R.string.wikipedia_endpoint_use_default),
                            )
                        }
                    }
                },
                keyboardOptions = KeyboardOptions(
                    capitalization = KeyboardCapitalization.None,
                    autoCorrectEnabled = false,
                    keyboardType = KeyboardType.Uri,
                ),
                modifier = Modifier.fillMaxWidth(),
            )

            if (!invalid && !stored.wikipediaEndpoint.isDefault && probeStatus !is WikipediaProbeStatus.Idle) {
                WikipediaProbeIndicator(
                    status = probeStatus,
                    probeQuery = probeQuery,
                )
            }

            if (viewModel.canResetWikipediaEndpoint(stored)) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    OutlinedButton(onClick = viewModel::useDefaultWikipediaEndpoint) {
                        Text(stringResource(R.string.wikipedia_endpoint_reset))
                    }
                    val finishedProbe = probeStatus is WikipediaProbeStatus.Passed ||
                        probeStatus is WikipediaProbeStatus.SearchFailed ||
                        probeStatus is WikipediaProbeStatus.ArticleFailed
                    if (!invalid && !stored.wikipediaEndpoint.isDefault && finishedProbe) {
                        OutlinedButton(
                            onClick = onRetestEndpoint,
                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                        ) {
                            Text(
                                stringResource(R.string.wikipedia_probe_retest),
                                maxLines = 1,
                                softWrap = false,
                            )
                        }
                    }
                }
            }

            if (!stored.wikipediaEndpoint.isDefault && !localNetworkGranted) {
                if (localNetworkRemovedUntilKill) {
                    Text(
                        stringResource(R.string.permissions_removed_when_locked_note),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    Text(
                        stringResource(R.string.wikipedia_local_network_needed),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    OutlinedButton(onClick = { localNetworkLauncher.launch(LocalNetworkPermission.PERMISSION) }) {
                        Text(stringResource(R.string.wikipedia_local_network_allow))
                    }
                }
            }

            WikipediaEmailRow(
                email = stored.wikipediaEmail,
                isDefaultEndpoint = stored.wikipediaEndpoint.isDefault,
                onClick = viewModel::openWikipediaEmailEditor,
            )

            TrustedCertificatesRow(
                count = trustedCertificateCount,
                onClick = onOpenTrustedCertificates,
            )

            ToolSwitchRow(
                title = stringResource(R.string.tool_allow_while_locked_title),
                support = stringResource(R.string.wikipedia_allow_locked_support),
                checked = stored.wikipediaAllowWhileLocked,
                onCheckedChange = viewModel::onWikipediaAllowWhileLockedChange,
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
                val wikiSupport = if (stored.wikipediaEndpoint.isDefault) {
                    stringResource(R.string.tools_wikipedia_support)
                } else {
                    stringResource(R.string.tools_wikipedia_support_custom, stored.wikipediaEndpoint.baseUrl)
                }
                for (model in toolModels) {
                    ToolSwitchRow(
                        title = modelName(model.id),
                        support = wikiSupport,
                        checked = viewModel.wikipediaEnabled(model, stored),
                        onCheckedChange = { viewModel.onWikipediaSwitchTap(model.id, it) },
                    )
                }
            }
        }
    }

    emailPrompt?.let { prompt ->
        WikipediaEmailDialog(
            prompt = prompt,
            currentEmail = stored.wikipediaEmail,
            history = stored.wikipediaEmailHistory,
            onSaveAndEnable = { id, email -> viewModel.saveWikipediaEmailAndEnable(id, email) },
            onEnableWithoutEmail = viewModel::enableWikipediaWithoutEmail,
            onSaveEdit = { email -> viewModel.saveWikipediaEmail(email) },
            onClearEmail = viewModel::clearWikipediaEmail,
            onDismiss = viewModel::dismissWikipediaEmailPrompt,
        )
    }
}

@Composable
private fun WikipediaProbeIndicator(
    status: WikipediaProbeStatus,
    probeQuery: String,
) {
    val okColor = if (isSystemInDarkTheme()) ProbeSuccessDark else ProbeSuccessLight
    val errColor = MaterialTheme.colorScheme.error
    val neutralColor = MaterialTheme.colorScheme.onSurfaceVariant

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .semantics { liveRegion = LiveRegionMode.Polite },
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        when (status) {
            WikipediaProbeStatus.Idle -> Unit
            is WikipediaProbeStatus.CheckingSearch -> {
                Text(
                    text = stringResource(R.string.wikipedia_probe_searching),
                    style = MaterialTheme.typography.bodySmall,
                    color = neutralColor,
                )
            }
            is WikipediaProbeStatus.SearchFailed -> {
                val line = if (status.emptyResults) {
                    stringResource(R.string.wikipedia_probe_search_empty, probeQuery)
                } else {
                    stringResource(R.string.wikipedia_probe_search_failed, status.detail.orEmpty())
                }
                Text(
                    text = line,
                    style = MaterialTheme.typography.bodySmall,
                    color = errColor,
                )
            }
            is WikipediaProbeStatus.CheckingArticle -> {
                Text(
                    text = stringResource(R.string.wikipedia_probe_search_ok, status.firstTitle),
                    style = MaterialTheme.typography.bodySmall,
                    color = okColor,
                )
                Text(
                    text = stringResource(R.string.wikipedia_probe_article_checking, status.firstTitle),
                    style = MaterialTheme.typography.bodySmall,
                    color = neutralColor,
                )
            }
            is WikipediaProbeStatus.ArticleFailed -> {
                Text(
                    text = stringResource(R.string.wikipedia_probe_search_ok, status.firstTitle),
                    style = MaterialTheme.typography.bodySmall,
                    color = okColor,
                )
                Text(
                    text = stringResource(R.string.wikipedia_probe_article_failed, status.detail),
                    style = MaterialTheme.typography.bodySmall,
                    color = errColor,
                )
            }
            is WikipediaProbeStatus.Passed -> {
                Text(
                    text = stringResource(R.string.wikipedia_probe_search_ok, status.firstTitle),
                    style = MaterialTheme.typography.bodySmall,
                    color = okColor,
                )
                Text(
                    text = stringResource(R.string.wikipedia_probe_article_ok, status.retrievedTitle),
                    style = MaterialTheme.typography.bodySmall,
                    color = okColor,
                )
            }
        }
    }
}

/**
 * Clickable row showing the optional `User-Agent` contact email for `en.wikipedia.org` and whether
 * it is sent under the active endpoint.
 */
@Composable
internal fun WikipediaEmailRow(
    email: String,
    isDefaultEndpoint: Boolean = true,
    onClick: () -> Unit,
) {
    val subtitle = when {
        isDefaultEndpoint && email.isNotEmpty() -> stringResource(R.string.wikipedia_email_row_set, email)
        isDefaultEndpoint -> stringResource(R.string.wikipedia_email_row_unset)
        email.isNotEmpty() -> stringResource(R.string.wikipedia_email_row_custom_set, email)
        else -> stringResource(R.string.wikipedia_email_row_custom_unset)
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.small)
            .clickable(onClickLabel = stringResource(R.string.wikipedia_email_row_open), role = Role.Button, onClick = onClick)
            .heightIn(min = 48.dp)
            .padding(vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Text(
            stringResource(R.string.wikipedia_email_row_title),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.primary,
        )
        Text(
            subtitle,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun TrustedCertificatesRow(
    count: Int,
    onClick: () -> Unit,
) {
    val summary = if (count == 0) {
        stringResource(R.string.trusted_certs_row_none)
    } else {
        pluralStringResource(R.plurals.trusted_certs_row_count, count, count)
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.medium)
            .clickable(onClickLabel = stringResource(R.string.trusted_certs_open), role = Role.Button, onClick = onClick)
            .heightIn(min = 56.dp)
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(stringResource(R.string.trusted_certs_title), style = MaterialTheme.typography.titleMedium)
            Text(summary, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Icon(
            painterResource(R.drawable.ic_chevron_right),
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
