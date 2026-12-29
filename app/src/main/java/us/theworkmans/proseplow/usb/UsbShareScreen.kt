package us.theworkmans.proseplow.usb

import android.content.Context
import android.text.format.Formatter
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
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import us.theworkmans.proseplow.R
import us.theworkmans.proseplow.ui.NoticeCard
import us.theworkmans.proseplow.ui.SectionTitle

/**
 * Unlocked screen for installing a copy of Prose Plow directly onto another Android phone over a
 * USB-C cable via Android's `UsbManager` host mode and the ADB wire protocol, with `"App only (no
 * personal data)"` as the default and optional `"PPB"`-validated `.proseplow` backup attachment.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun UsbShareScreen(
    viewModel: UsbShareViewModel,
    onBack: () -> Unit,
    onRequestAttachBackup: () -> Unit = {},
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val context = LocalContext.current

    LifecycleResumeEffect(viewModel) {
        viewModel.refreshDevices()
        onPauseOrDispose { }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        stringResource(R.string.usb_share_title),
                        modifier = Modifier.semantics { heading() },
                    )
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            painterResource(R.drawable.ic_arrow_back),
                            contentDescription = stringResource(R.string.back),
                        )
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
                stringResource(R.string.usb_share_intro),
                style = MaterialTheme.typography.bodyMedium,
            )

            SectionTitle(stringResource(R.string.usb_share_prepare_heading))
            Text(stringResource(R.string.usb_share_step_1), style = MaterialTheme.typography.bodyMedium)
            Text(stringResource(R.string.usb_share_step_2), style = MaterialTheme.typography.bodyMedium)
            Text(stringResource(R.string.usb_share_step_3), style = MaterialTheme.typography.bodyMedium)
            Text(stringResource(R.string.usb_share_step_4), style = MaterialTheme.typography.bodyMedium)

            SectionTitle(stringResource(R.string.usb_share_what_heading))
            WhatToSendSection(
                state = state,
                context = context,
                onAttachBackup = onRequestAttachBackup,
                onRemoveBackup = viewModel::removeAttachedBackup,
            )

            SectionTitle(stringResource(R.string.usb_share_device_heading))
            TransferAndDeviceSection(
                state = state,
                context = context,
                onSelectDevice = viewModel::selectDevice,
                onRefresh = viewModel::refreshDevices,
                onStartInstall = viewModel::startTransfer,
                onCancel = viewModel::cancelTransfer,
                onDismissResult = viewModel::dismissResult,
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun WhatToSendSection(
    state: UsbShareUiState,
    context: Context,
    onAttachBackup: () -> Unit,
    onRemoveBackup: () -> Unit,
) {
    val attached = state.attachedBackup
    val apkSizeFormatted = if (state.apkTotalBytes > 0L) {
        Formatter.formatFileSize(context, state.apkTotalBytes)
    } else {
        null
    }

    if (attached == null) {
        Text(
            stringResource(R.string.usb_share_mode_app_only),
            style = MaterialTheme.typography.titleMedium,
        )
        Text(
            if (apkSizeFormatted != null) {
                stringResource(R.string.usb_share_mode_app_only_support, apkSizeFormatted)
            } else {
                stringResource(R.string.usb_share_mode_app_only_unknown_size)
            },
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        OutlinedButton(
            onClick = onAttachBackup,
            enabled = !state.isTransferRunning,
        ) {
            Text(stringResource(R.string.usb_share_attach_backup))
        }
        Text(
            stringResource(R.string.usb_share_attach_backup_support),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    } else {
        val backupSizeFormatted = Formatter.formatFileSize(context, attached.sizeBytes)
        Text(
            stringResource(R.string.usb_share_mode_with_backup),
            style = MaterialTheme.typography.titleMedium,
        )
        Text(
            stringResource(
                R.string.usb_share_mode_with_backup_support,
                apkSizeFormatted ?: Formatter.formatFileSize(context, 0L),
                attached.displayName,
                backupSizeFormatted,
            ),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OutlinedButton(
                onClick = onAttachBackup,
                enabled = !state.isTransferRunning,
            ) {
                Text(stringResource(R.string.usb_share_attach_backup))
            }
            OutlinedButton(
                onClick = onRemoveBackup,
                enabled = !state.isTransferRunning,
            ) {
                Text(stringResource(R.string.usb_share_remove_backup))
            }
        }
    }

    Column(modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) {
        when (state.backupError) {
            UsbBackupAttachError.INVALID_BACKUP_FILE -> Text(
                stringResource(R.string.usb_share_backup_invalid),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
            UsbBackupAttachError.IO_FAILED -> Text(
                stringResource(R.string.usb_share_backup_io_error),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
            null -> Unit
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TransferAndDeviceSection(
    state: UsbShareUiState,
    context: Context,
    onSelectDevice: (String) -> Unit,
    onRefresh: () -> Unit,
    onStartInstall: () -> Unit,
    onCancel: () -> Unit,
    onDismissResult: () -> Unit,
) {
    when (val stage = state.stage) {
        UsbTransferStage.Idle -> {
            val selected = state.selectedDevice
            if (selected == null) {
                Column(modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) {
                    Text(
                        stringResource(R.string.usb_share_no_device),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                OutlinedButton(onClick = onRefresh) {
                    Text(stringResource(R.string.usb_share_refresh))
                }
            } else {
                val defaultLabel = stringResource(R.string.usb_share_default_device_name)
                if (state.devices.size > 1) {
                    Column(modifier = Modifier.selectableGroup()) {
                        for (device in state.devices) {
                            val label = device.productLabel ?: defaultLabel
                            val isSelected = device.id == selected.id
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .selectable(
                                        selected = isSelected,
                                        role = Role.RadioButton,
                                        onClick = { onSelectDevice(device.id) },
                                    )
                                    .padding(vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                RadioButton(selected = isSelected, onClick = null)
                                Text(
                                    label,
                                    style = MaterialTheme.typography.bodyLarge,
                                    modifier = Modifier.padding(start = 8.dp),
                                )
                            }
                        }
                    }
                }
                val activeName = selected.productLabel ?: defaultLabel
                Column(modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) {
                    Text(
                        stringResource(R.string.usb_share_device_ready, activeName),
                        style = MaterialTheme.typography.bodyLarge,
                    )
                }
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Button(onClick = onStartInstall) {
                        Text(stringResource(R.string.usb_share_install_action))
                    }
                    OutlinedButton(onClick = onRefresh) {
                        Text(stringResource(R.string.usb_share_refresh))
                    }
                }
            }
        }

        UsbTransferStage.RequestingUsbPermission -> {
            Column(modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) {
                Text(
                    stringResource(R.string.usb_share_stage_usb_permission),
                    style = MaterialTheme.typography.bodyLarge,
                )
            }
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            OutlinedButton(onClick = onCancel) {
                Text(stringResource(R.string.cancel))
            }
        }

        UsbTransferStage.WaitingForPeerDebuggingAuth -> {
            Column(
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    stringResource(R.string.usb_share_stage_adb_auth),
                    style = MaterialTheme.typography.bodyLarge,
                )
                Text(
                    stringResource(R.string.usb_share_stage_adb_auth_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            OutlinedButton(onClick = onCancel) {
                Text(stringResource(R.string.cancel))
            }
        }

        is UsbTransferStage.InstallingApk -> {
            Column(modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) {
                Text(
                    stringResource(
                        if (stage.committing) {
                            R.string.usb_share_stage_committing
                        } else {
                            R.string.usb_share_stage_installing_apk
                        },
                    ),
                    style = MaterialTheme.typography.bodyLarge,
                )
            }
            ByteProgressSection(
                context = context,
                bytesSent = stage.bytesSent,
                totalBytes = stage.totalBytes,
                indeterminate = stage.committing || stage.totalBytes <= 0L,
            )
            OutlinedButton(onClick = onCancel) {
                Text(stringResource(R.string.cancel))
            }
        }

        is UsbTransferStage.PushingBackup -> {
            Column(modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) {
                Text(
                    stringResource(R.string.usb_share_stage_pushing_backup),
                    style = MaterialTheme.typography.bodyLarge,
                )
            }
            ByteProgressSection(
                context = context,
                bytesSent = stage.bytesSent,
                totalBytes = stage.totalBytes,
                indeterminate = stage.totalBytes <= 0L,
            )
            OutlinedButton(onClick = onCancel) {
                Text(stringResource(R.string.cancel))
            }
        }

        is UsbTransferStage.Completed -> {
            val detail = if (stage.pushedBackupFileName != null) {
                stringResource(R.string.usb_share_done_with_backup, stage.pushedBackupFileName)
            } else {
                stringResource(R.string.usb_share_done_app_only)
            }
            NoticeCard(
                title = stringResource(R.string.usb_share_done_title),
                detail = detail,
                problem = false,
            ) {
                TextButton(onClick = onDismissResult) {
                    Text(stringResource(R.string.usb_share_done_action))
                }
            }
        }

        is UsbTransferStage.Failed -> {
            NoticeCard(
                title = stringResource(R.string.usb_share_error_title),
                detail = stringResource(errorMessageRes(stage.error)),
                problem = true,
            ) {
                TextButton(onClick = onDismissResult) {
                    Text(stringResource(R.string.try_again))
                }
            }
        }
    }
}

@Composable
private fun ByteProgressSection(
    context: Context,
    bytesSent: Long,
    totalBytes: Long,
    indeterminate: Boolean,
) {
    val safeTotal = totalBytes.coerceAtLeast(1L)
    val clampedSent = bytesSent.coerceIn(0L, safeTotal)
    val fraction = (clampedSent.toDouble() / safeTotal.toDouble()).toFloat().coerceIn(0f, 1f)
    val percent = ((clampedSent * 100L) / safeTotal).toInt().coerceIn(0, 100)

    if (indeterminate) {
        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
    } else {
        LinearProgressIndicator(
            progress = { fraction },
            modifier = Modifier.fillMaxWidth(),
        )
    }
    if (totalBytes > 0L) {
        Text(
            stringResource(
                R.string.usb_share_progress_bytes,
                Formatter.formatFileSize(context, clampedSent),
                Formatter.formatFileSize(context, totalBytes),
                percent,
            ),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

private fun errorMessageRes(error: UsbTransferError): Int = when (error) {
    UsbTransferError.USB_PERMISSION_DENIED -> R.string.usb_share_error_usb_permission
    UsbTransferError.ADB_UNAUTHORIZED -> R.string.usb_share_error_unauthorized
    UsbTransferError.SIGNATURE_CONFLICT -> R.string.usb_share_error_signature
    UsbTransferError.INSUFFICIENT_STORAGE -> R.string.usb_share_error_storage
    UsbTransferError.INCOMPATIBLE_DEVICE -> R.string.usb_share_error_incompatible
    UsbTransferError.REJECTED_ON_PEER -> R.string.usb_share_error_rejected
    UsbTransferError.DISCONNECTED -> R.string.usb_share_error_disconnected
    UsbTransferError.BACKUP_PUSH_FAILED -> R.string.usb_share_error_backup_push
    UsbTransferError.GENERIC -> R.string.usb_share_error_generic
}
