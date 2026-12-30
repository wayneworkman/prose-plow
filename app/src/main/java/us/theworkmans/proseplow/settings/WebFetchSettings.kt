package us.theworkmans.proseplow.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import us.theworkmans.proseplow.R
import us.theworkmans.proseplow.chat.modelName
import us.theworkmans.proseplow.core.web.WebDomain
import us.theworkmans.proseplow.ui.NoPersonalizedLearning
import us.theworkmans.proseplow.ui.ProtectWindow
import us.theworkmans.proseplow.ui.SectionTitle

/**
 * Dedicated Web fetch panel opened from Settings -> Tools: configures private/local network SSRF
 * blocking (on by default), opens [WebFetchAllowedDomainsScreen] to manage allowed domains and the
 * `"Allow all domains"` override, configures `"Allow while locked"`, and provides per-model Web
 * fetch switches for every offered tool-capable model.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun WebFetchSettingsScreen(
    viewModel: SettingsViewModel,
    onBack: () -> Unit,
    onOpenAllowedDomains: () -> Unit,
) {
    ProtectWindow()
    val stored by viewModel.stored.collectAsStateWithLifecycle()
    val webFetch = stored.webFetch

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.tools_web_fetch), modifier = Modifier.semantics { heading() }) },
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
                stringResource(R.string.web_fetch_section_support),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            ToolSwitchRow(
                title = stringResource(R.string.web_fetch_block_private_title),
                support = stringResource(R.string.web_fetch_block_private_support),
                checked = webFetch.blockPrivateAddresses,
                onCheckedChange = viewModel::onWebFetchBlockPrivateChange,
            )

            AllowedDomainsRow(
                allowAllDomains = webFetch.allowAllDomains,
                domainCount = webFetch.allowedDomains.size,
                onClick = onOpenAllowedDomains,
            )

            ToolSwitchRow(
                title = stringResource(R.string.tool_allow_while_locked_title),
                support = stringResource(R.string.web_fetch_allow_locked_support),
                checked = webFetch.allowWhileLocked,
                onCheckedChange = viewModel::onWebFetchAllowWhileLockedChange,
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
                val support = stringResource(R.string.tools_web_fetch_support)
                for (model in toolModels) {
                    ToolSwitchRow(
                        title = modelName(model.id),
                        support = support,
                        checked = viewModel.webFetchEnabled(model, stored),
                        onCheckedChange = { viewModel.onWebFetchChange(model.id, it) },
                    )
                }
            }
        }
    }
}

@Composable
private fun AllowedDomainsRow(
    allowAllDomains: Boolean,
    domainCount: Int,
    onClick: () -> Unit,
) {
    val summary = when {
        allowAllDomains -> stringResource(R.string.web_fetch_domains_all)
        domainCount == 0 -> stringResource(R.string.web_fetch_domains_none)
        else -> pluralStringResource(R.plurals.web_fetch_domains_count, domainCount, domainCount)
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.medium)
            .clickable(
                onClickLabel = stringResource(R.string.web_fetch_allowed_domains_open),
                role = Role.Button,
                onClick = onClick,
            )
            .heightIn(min = 56.dp)
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(stringResource(R.string.web_fetch_allowed_domains_title), style = MaterialTheme.typography.titleMedium)
            Text(summary, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Icon(
            painterResource(R.drawable.ic_chevron_right),
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/**
 * Allowed domains sub-panel opened from [WebFetchSettingsScreen] (`Settings -> Tools -> Web fetch ->
 * Allowed domains`): manages the encrypted domain allow-list (`settings.enc`) and the `"Allow all
 * domains"` override (off by default, with an explicit indirect prompt-injection exfiltration
 * warning).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun WebFetchAllowedDomainsScreen(
    viewModel: SettingsViewModel,
    onBack: () -> Unit,
) {
    ProtectWindow()
    val stored by viewModel.stored.collectAsStateWithLifecycle()
    val webFetch = stored.webFetch

    var domainInput by remember { mutableStateOf("") }
    DisposableEffect(Unit) {
        onDispose { domainInput = "" }
    }
    val parsedDomain = remember(domainInput) { WebDomain.parse(domainInput) }
    val domainValid = parsedDomain is WebDomain.Parsed.Valid
    val domainInvalid = parsedDomain is WebDomain.Parsed.Invalid
    val submitDomain: () -> Unit = {
        if (viewModel.addWebFetchAllowedDomain(domainInput)) {
            domainInput = ""
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        stringResource(R.string.web_fetch_allowed_domains_title),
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
                stringResource(R.string.web_fetch_allowed_domains_support),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            ToolSwitchRow(
                title = stringResource(R.string.web_fetch_allow_all_title),
                support = stringResource(R.string.web_fetch_allow_all_support),
                checked = webFetch.allowAllDomains,
                onCheckedChange = viewModel::onWebFetchAllowAllDomainsChange,
            )

            NoPersonalizedLearning {
                OutlinedTextField(
                    value = domainInput,
                    onValueChange = { domainInput = it },
                    label = { Text(stringResource(R.string.web_fetch_domain_field_label)) },
                    placeholder = { Text(stringResource(R.string.web_fetch_domain_field_hint)) },
                    singleLine = true,
                    isError = domainInvalid,
                    supportingText = {
                        if (domainInvalid) {
                            Text(
                                stringResource(R.string.web_fetch_domain_field_invalid) + " " +
                                    stringResource(R.string.invalid_not_saved),
                                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                            )
                        } else {
                            Text(stringResource(R.string.web_fetch_domain_field_support))
                        }
                    },
                    keyboardOptions = KeyboardOptions(
                        capitalization = KeyboardCapitalization.None,
                        autoCorrectEnabled = false,
                        keyboardType = KeyboardType.Uri,
                        imeAction = ImeAction.Done,
                    ),
                    keyboardActions = KeyboardActions(
                        onDone = { if (domainValid) submitDomain() },
                    ),
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            Button(
                onClick = submitDomain,
                enabled = domainValid,
            ) {
                Text(stringResource(R.string.web_fetch_domain_add))
            }

            SectionTitle(stringResource(R.string.web_fetch_domains_list_heading))
            if (webFetch.allowedDomains.isEmpty()) {
                Text(
                    stringResource(R.string.web_fetch_domains_empty),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                for (domain in webFetch.allowedDomains) {
                    AllowedDomainItemRow(
                        domain = domain,
                        onRemove = { viewModel.removeWebFetchAllowedDomain(domain) },
                    )
                }
            }
        }
    }
}

@Composable
private fun AllowedDomainItemRow(
    domain: String,
    onRemove: () -> Unit,
) {
    val removeDescription = stringResource(R.string.web_fetch_domain_remove_named, domain)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.small)
            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f))
            .heightIn(min = 48.dp)
            .padding(start = 12.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = domain,
            style = MaterialTheme.typography.bodyMedium,
            fontFamily = FontFamily.Monospace,
            modifier = Modifier.weight(1f),
        )
        TextButton(
            onClick = onRemove,
            modifier = Modifier.semantics { contentDescription = removeDescription },
        ) {
            Text(stringResource(R.string.web_fetch_domain_remove))
        }
    }
}
