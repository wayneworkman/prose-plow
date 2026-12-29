package us.theworkmans.proseplow.settings

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import us.theworkmans.proseplow.R
import us.theworkmans.proseplow.core.wikipedia.CertificateTarget
import us.theworkmans.proseplow.core.wikipedia.TrustedCertificate
import us.theworkmans.proseplow.data.TrustedCertificateStore
import us.theworkmans.proseplow.ui.LocalNetworkPermission
import us.theworkmans.proseplow.ui.NoticeCard
import us.theworkmans.proseplow.ui.ProtectWindow
import us.theworkmans.proseplow.ui.SectionTitle

/**
 * Dedicated screen for fetching and inspecting a server's public TLS leaf certificate before
 * trusting it, and for viewing and removing pinned certificates stored encrypted in
 * `files/trusted-certs.enc`.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun TrustedCertificatesScreen(
    viewModel: TrustedCertificatesViewModel,
    onBack: () -> Unit,
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val address = viewModel.addressInput
    val context = LocalContext.current
    var localNetworkGranted by remember { mutableStateOf(LocalNetworkPermission.isGranted(context)) }
    LifecycleResumeEffect(context) {
        localNetworkGranted = LocalNetworkPermission.isGranted(context)
        onPauseOrDispose { }
    }
    val localNetworkLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted ->
        val hasPermission = (granted && !LocalNetworkPermission.isRemovedUntilKill()) || LocalNetworkPermission.isGranted(context)
        localNetworkGranted = hasPermission
        val target = (CertificateTarget.parse(viewModel.addressInput) as? CertificateTarget.Parsed.Valid)?.target
        if (hasPermission || target?.usesLocalNetwork != true) {
            viewModel.fetchCertificate()
        } else {
            viewModel.onLocalNetworkDenied()
        }
    }
    val startFetch: () -> Unit = {
        val parsed = CertificateTarget.parse(viewModel.addressInput)
        val needsPrompt = !LocalNetworkPermission.isGranted(context) &&
            parsed is CertificateTarget.Parsed.Valid &&
            !parsed.target.host.equals("en.wikipedia.org", ignoreCase = true)
        if (needsPrompt && LocalNetworkPermission.isRemovedUntilKill()) {
            if (parsed.target.usesLocalNetwork) {
                viewModel.onLocalNetworkDenied()
            } else {
                viewModel.fetchCertificate()
            }
        } else if (needsPrompt) {
            localNetworkLauncher.launch(LocalNetworkPermission.PERMISSION)
        } else {
            viewModel.fetchCertificate()
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.trusted_certs_title), modifier = Modifier.semantics { heading() }) },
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
            state.loadIssue?.let { issue ->
                NoticeCard(
                    title = stringResource(R.string.trusted_certs_issue_title),
                    detail = stringResource(
                        when (issue) {
                            TrustedCertificateStore.LoadIssue.UNREADABLE -> R.string.trusted_certs_issue_unreadable
                            TrustedCertificateStore.LoadIssue.PARTLY_READ -> R.string.trusted_certs_issue_partly_read
                        },
                    ),
                ) {
                    TextButton(onClick = viewModel::loadIssueShown) { Text(stringResource(R.string.ok)) }
                }
            }

            Text(
                stringResource(R.string.trusted_certs_intro),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            OutlinedTextField(
                value = address,
                onValueChange = viewModel::onAddressChange,
                label = { Text(stringResource(R.string.trusted_certs_address_label)) },
                placeholder = { Text(stringResource(R.string.trusted_certs_address_hint)) },
                singleLine = true,
                enabled = !state.fetching,
                isError = state.fetchError != null,
                supportingText = state.fetchError?.let { error ->
                    {
                        val message = when (error) {
                            CertificateFetchError.CleartextHttp -> stringResource(R.string.trusted_certs_error_http)
                            CertificateFetchError.InvalidAddress -> stringResource(R.string.trusted_certs_error_address)
                            CertificateFetchError.LocalNetworkDenied -> stringResource(R.string.trusted_certs_error_local_network)
                            is CertificateFetchError.Network -> stringResource(R.string.trusted_certs_error_network, error.detail)
                            is CertificateFetchError.InvalidCertificate -> stringResource(R.string.trusted_certs_error_cert, error.detail)
                        }
                        Text(
                            message,
                            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                        )
                    }
                },
                trailingIcon = if (address.isEmpty() || state.fetching) {
                    null
                } else {
                    {
                        IconButton(onClick = viewModel::clearAddress) {
                            Icon(
                                painterResource(R.drawable.ic_close),
                                contentDescription = stringResource(R.string.trusted_certs_address_clear),
                            )
                        }
                    }
                },
                keyboardOptions = KeyboardOptions(
                    capitalization = KeyboardCapitalization.None,
                    autoCorrectEnabled = false,
                    keyboardType = KeyboardType.Uri,
                    imeAction = ImeAction.Go,
                ),
                keyboardActions = KeyboardActions(
                    onGo = { if (address.isNotBlank() && !state.fetching) startFetch() },
                ),
                modifier = Modifier.fillMaxWidth(),
            )

            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Button(
                    onClick = startFetch,
                    enabled = address.isNotBlank() && !state.fetching,
                ) {
                    Text(stringResource(R.string.trusted_certs_fetch))
                }
                if (state.fetching) {
                    OutlinedButton(onClick = viewModel::cancelFetch) {
                        Text(stringResource(R.string.cancel))
                    }
                }
            }

            if (state.fetching) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                Text(
                    stringResource(R.string.trusted_certs_fetching),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                )
            }

            state.inspected?.let { inspected ->
                InspectedCertificateCard(
                    inspected = inspected,
                    onReject = viewModel::rejectInspected,
                    onTrust = viewModel::trustInspected,
                )
            }

            SectionTitle(stringResource(R.string.trusted_certs_saved_heading))
            if (state.certificates.isEmpty()) {
                Text(
                    stringResource(R.string.trusted_certs_saved_empty),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedButton(
                        onClick = viewModel::removeSelected,
                        enabled = state.selected.isNotEmpty(),
                    ) {
                        Text(stringResource(R.string.trusted_certs_remove_selected, state.selected.size))
                    }
                    OutlinedButton(onClick = viewModel::requestRemoveAll) {
                        Text(stringResource(R.string.trusted_certs_remove_all))
                    }
                }
                for (cert in state.certificates) {
                    SavedCertificateCard(
                        certificate = cert,
                        selected = cert.key in state.selected,
                        expired = cert.details.isExpired(state.nowMillis),
                        onToggleSelect = { viewModel.toggleSelection(cert.key) },
                        onRemove = { viewModel.removeCertificate(cert.key) },
                    )
                }
            }
        }
    }

    if (state.confirmRemoveAll) {
        RemoveAllCertificatesDialog(
            onConfirm = viewModel::confirmRemoveAll,
            onDismiss = viewModel::dismissRemoveAll,
        )
    }
}

@Composable
private fun RemoveAllCertificatesDialog(
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.trusted_certs_remove_all_title)) },
        text = {
            ProtectWindow()
            Text(stringResource(R.string.trusted_certs_remove_all_body))
        },
        confirmButton = {
            TextButton(onClick = onConfirm) {
                Text(stringResource(R.string.trusted_certs_remove_all))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.cancel))
            }
        },
    )
}

@Composable
private fun InspectedCertificateCard(
    inspected: InspectedCertificate,
    onReject: () -> Unit,
    onTrust: () -> Unit,
) {
    val details = inspected.details
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.medium)
            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f))
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(
            stringResource(R.string.trusted_certs_inspect_heading),
            style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.semantics { heading() },
        )
        if (inspected.alreadyTrusted) {
            Text(
                stringResource(R.string.trusted_certs_already_trusted, inspected.target.hostPort),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.primary,
            )
        }
        if (inspected.expired) {
            Text(
                stringResource(R.string.trusted_certs_warn_expired, details.notAfterUtc),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }
        if (inspected.notYetValid) {
            Text(
                stringResource(R.string.trusted_certs_warn_not_yet_valid, details.notBeforeUtc),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }
        if (!inspected.hostMatches) {
            Text(
                stringResource(R.string.trusted_certs_warn_host_mismatch, inspected.target.host),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }

        SelectionContainer {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    stringResource(R.string.trusted_certs_field_host, inspected.target.hostPort),
                    style = MaterialTheme.typography.bodyMedium,
                )
                Text(
                    stringResource(R.string.trusted_certs_field_subject, details.subject),
                    style = MaterialTheme.typography.bodySmall,
                )
                Text(
                    if (details.isSelfSigned) {
                        stringResource(R.string.trusted_certs_field_issuer_self, details.issuer)
                    } else {
                        stringResource(R.string.trusted_certs_field_issuer, details.issuer)
                    },
                    style = MaterialTheme.typography.bodySmall,
                )
                Text(
                    if (details.subjectAlternativeNames.isEmpty()) {
                        stringResource(R.string.trusted_certs_field_sans_none)
                    } else {
                        stringResource(
                            R.string.trusted_certs_field_sans,
                            details.subjectAlternativeNames.joinToString(", "),
                        )
                    },
                    style = MaterialTheme.typography.bodySmall,
                )
                Text(
                    stringResource(R.string.trusted_certs_field_validity, details.notBeforeUtc, details.notAfterUtc),
                    style = MaterialTheme.typography.bodySmall,
                )
                Text(
                    if (details.publicKeyBits != null) {
                        stringResource(
                            R.string.trusted_certs_field_key_bits,
                            details.publicKeyAlgorithm,
                            details.publicKeyBits!!,
                        )
                    } else {
                        stringResource(R.string.trusted_certs_field_key, details.publicKeyAlgorithm)
                    },
                    style = MaterialTheme.typography.bodySmall,
                )
                Text(
                    stringResource(R.string.trusted_certs_field_serial, details.serialNumberHex),
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                )
                Text(
                    stringResource(R.string.trusted_certs_field_sha256, details.sha256Fingerprint),
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                )
            }
        }

        DisableSelection {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
            ) {
                OutlinedButton(onClick = onReject) {
                    Text(stringResource(R.string.trusted_certs_reject))
                }
                Button(onClick = onTrust) {
                    Text(stringResource(R.string.trusted_certs_trust))
                }
            }
        }
    }
}

@Composable
private fun SavedCertificateCard(
    certificate: TrustedCertificate,
    selected: Boolean,
    expired: Boolean,
    onToggleSelect: () -> Unit,
    onRemove: () -> Unit,
) {
    val details = certificate.details
    val selectLabel = stringResource(R.string.trusted_certs_select_item, certificate.hostPort)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.medium)
            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f))
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Checkbox(
                checked = selected,
                onCheckedChange = { onToggleSelect() },
                modifier = Modifier.semantics { contentDescription = selectLabel },
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(certificate.hostPort, style = MaterialTheme.typography.titleSmall)
                Text(
                    if (expired) {
                        stringResource(R.string.trusted_certs_expired_badge, details.notAfterUtc)
                    } else {
                        stringResource(R.string.trusted_certs_expires, details.notAfterUtc)
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = if (expired) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            TextButton(onClick = onRemove) {
                Text(stringResource(R.string.trusted_certs_remove_one))
            }
        }
        SelectionContainer {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    stringResource(R.string.trusted_certs_field_subject, details.subject),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    stringResource(R.string.trusted_certs_field_sha256, details.sha256Fingerprint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontFamily = FontFamily.Monospace,
                )
            }
        }
    }
}
