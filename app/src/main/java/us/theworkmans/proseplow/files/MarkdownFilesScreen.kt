package us.theworkmans.proseplow.files

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.text.format.Formatter
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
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
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import us.theworkmans.proseplow.R
import us.theworkmans.proseplow.core.tools.MarkdownFileEntry
import us.theworkmans.proseplow.core.tools.MarkdownFolderEntry
import us.theworkmans.proseplow.ui.MarkCopiedTextSensitive
import us.theworkmans.proseplow.ui.ProtectWindow
import us.theworkmans.proseplow.ui.discardObscuredTouches
import us.theworkmans.proseplow.ui.plainSelectionMenu

/**
 * Dedicated workspace screen for viewing, creating, editing, renaming, deleting, importing
 * (`.md` and `.tar` / `.tar.gz`), and exporting (`.tar`) files in the shared encrypted Markdown
 * vault.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun MarkdownFilesScreen(
    viewModel: MarkdownFilesViewModel,
    onBack: () -> Unit,
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val resources = LocalResources.current
    val snackbarHostState = remember { SnackbarHostState() }

    val importLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenMultipleDocuments(),
    ) { uris: List<Uri> ->
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        val docs = uris.map { uri ->
            val name = resolveDisplayName(context, uri) ?: uri.lastPathSegment.orEmpty()
            MarkdownFilesViewModel.IncomingDocument(
                displayName = name,
                openStream = { context.contentResolver.openInputStream(uri) },
            )
        }
        viewModel.importDocuments(docs)
    }

    val exportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/x-tar"),
    ) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        viewModel.exportTar { context.contentResolver.openOutputStream(uri) }
    }

    LaunchedEffect(viewModel, resources) {
        viewModel.notices.collect { notice ->
            val message = when (notice) {
                MarkdownFilesViewModel.Notice.Saved -> resources.getString(R.string.md_saved)
                is MarkdownFilesViewModel.Notice.Imported -> when {
                    notice.fileCount > 0 && notice.skippedCount > 0 ->
                        resources.getQuantityString(R.plurals.md_imported_with_skipped, notice.fileCount, notice.fileCount, notice.skippedCount)
                    notice.fileCount > 0 ->
                        resources.getQuantityString(R.plurals.md_imported, notice.fileCount, notice.fileCount)
                    notice.folderCount > 0 ->
                        resources.getString(R.string.md_imported_folders_only)
                    else ->
                        resources.getString(R.string.md_import_nothing)
                }
                MarkdownFilesViewModel.Notice.UnsupportedImportType ->
                    resources.getString(R.string.md_import_unsupported)
                MarkdownFilesViewModel.Notice.Exported ->
                    resources.getString(R.string.md_exported)
                is MarkdownFilesViewModel.Notice.Error ->
                    resources.getString(R.string.md_io_failed, notice.detail)
            }
            snackbarHostState.showSnackbar(message)
        }
    }

    BackHandler(enabled = state.editor != null || state.listing.directory != null) {
        viewModel.navigateUpOrBack(onExitScreen = onBack)
    }

    val editor = state.editor
    Scaffold(
        topBar = {
            if (editor != null) {
                EditorTopBar(
                    editor = editor,
                    onBack = { viewModel.navigateUpOrBack(onExitScreen = onBack) },
                    onSave = { viewModel.saveEditor() },
                    onRename = { viewModel.showRenameFileDialog(editor.path) },
                    onDelete = { viewModel.showDeleteFileDialog(editor.path) },
                )
            } else {
                ExplorerTopBar(
                    state = state,
                    context = context,
                    onBack = { viewModel.navigateUpOrBack(onExitScreen = onBack) },
                )
            }
        },
        snackbarHost = { SnackbarHost(snackbarHostState) },
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .consumeWindowInsets(innerPadding)
                .imePadding(),
        ) {
            if (state.busy) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }
            if (editor != null) {
                PlainMarkdownEditor(
                    text = editor.text,
                    onTextChange = viewModel::onEditorTextChange,
                )
            } else {
                ExplorerContent(
                    state = state,
                    context = context,
                    onNewFile = viewModel::showNewFileDialog,
                    onNewFolder = viewModel::showNewFolderDialog,
                    onImport = { importLauncher.launch(arrayOf("*/*")) },
                    onExportTar = { exportLauncher.launch(MarkdownFilesViewModel.DEFAULT_EXPORT_FILENAME) },
                    onOpenFolder = viewModel::openDirectory,
                    onRenameFolder = viewModel::showRenameFolderDialog,
                    onDeleteFolder = viewModel::showDeleteFolderDialog,
                    onOpenFile = viewModel::openFile,
                    onRenameFile = viewModel::showRenameFileDialog,
                    onDeleteFile = viewModel::showDeleteFileDialog,
                )
            }
        }
    }

    when (val dialog = state.dialog) {
        is MarkdownFilesViewModel.DialogState.NewFile -> PathInputDialog(
            title = stringResource(R.string.md_new_file_title),
            label = stringResource(R.string.md_file_name_label),
            hint = stringResource(R.string.md_file_name_hint),
            confirmLabel = stringResource(R.string.md_create),
            value = dialog.input,
            error = dialog.error,
            onValueChange = viewModel::onDialogInputChange,
            onConfirm = viewModel::confirmNewFile,
            onDismiss = viewModel::dismissDialog,
        )
        is MarkdownFilesViewModel.DialogState.NewFolder -> PathInputDialog(
            title = stringResource(R.string.md_new_folder_title),
            label = stringResource(R.string.md_folder_name_label),
            hint = stringResource(R.string.md_folder_name_hint),
            confirmLabel = stringResource(R.string.md_create),
            value = dialog.input,
            error = dialog.error,
            onValueChange = viewModel::onDialogInputChange,
            onConfirm = viewModel::confirmNewFolder,
            onDismiss = viewModel::dismissDialog,
        )
        is MarkdownFilesViewModel.DialogState.RenameFile -> PathInputDialog(
            title = stringResource(R.string.md_rename_file_title),
            label = stringResource(R.string.md_file_name_label),
            hint = stringResource(R.string.md_file_name_hint),
            confirmLabel = stringResource(R.string.md_rename),
            value = dialog.input,
            error = dialog.error,
            onValueChange = viewModel::onDialogInputChange,
            onConfirm = viewModel::confirmRenameFile,
            onDismiss = viewModel::dismissDialog,
        )
        is MarkdownFilesViewModel.DialogState.RenameFolder -> PathInputDialog(
            title = stringResource(R.string.md_rename_folder_title),
            label = stringResource(R.string.md_folder_name_label),
            hint = stringResource(R.string.md_folder_name_hint),
            confirmLabel = stringResource(R.string.md_rename),
            value = dialog.input,
            error = dialog.error,
            onValueChange = viewModel::onDialogInputChange,
            onConfirm = viewModel::confirmRenameFolder,
            onDismiss = viewModel::dismissDialog,
        )
        is MarkdownFilesViewModel.DialogState.DeleteFile -> ConfirmDeleteDialog(
            title = stringResource(R.string.md_delete_file_title),
            message = stringResource(R.string.md_delete_file_message, dialog.path),
            onConfirm = viewModel::confirmDeleteFile,
            onDismiss = viewModel::dismissDialog,
        )
        is MarkdownFilesViewModel.DialogState.DeleteFolder -> ConfirmDeleteDialog(
            title = stringResource(R.string.md_delete_folder_title),
            message = if (dialog.fileCount == 0) {
                stringResource(R.string.md_delete_folder_empty_message, dialog.path)
            } else {
                pluralStringResource(R.plurals.md_delete_folder_message, dialog.fileCount, dialog.path, dialog.fileCount)
            },
            onConfirm = viewModel::confirmDeleteFolder,
            onDismiss = viewModel::dismissDialog,
        )
        is MarkdownFilesViewModel.DialogState.DiscardChanges -> DiscardChangesDialog(
            path = dialog.path,
            onSave = { viewModel.saveEditor(closeAfterSave = true) },
            onDiscard = viewModel::discardEditorChanges,
            onDismiss = viewModel::dismissDialog,
        )
        null -> Unit
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ExplorerTopBar(
    state: MarkdownFilesViewModel.UiState,
    context: Context,
    onBack: () -> Unit,
) {
    val dir = state.listing.directory
    val titleText = dir?.substringAfterLast('/') ?: stringResource(R.string.md_files_title)
    val subtitleText = if (dir != null) {
        dir
    } else if (state.listing.totalVaultFiles == 0) {
        stringResource(R.string.md_files_summary_empty)
    } else {
        pluralStringResource(
            R.plurals.md_files_summary,
            state.listing.totalVaultFiles,
            state.listing.totalVaultFiles,
            Formatter.formatShortFileSize(context, state.listing.totalVaultBytes),
        )
    }
    TopAppBar(
        navigationIcon = {
            IconButton(onClick = onBack) {
                Icon(painterResource(R.drawable.ic_arrow_back), contentDescription = stringResource(R.string.back))
            }
        },
        title = {
            Column {
                Text(
                    text = titleText,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.semantics { heading() },
                )
                Text(
                    text = subtitleText,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        },
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun EditorTopBar(
    editor: MarkdownFilesViewModel.EditorState,
    onBack: () -> Unit,
    onSave: () -> Unit,
    onRename: () -> Unit,
    onDelete: () -> Unit,
) {
    var menuOpen by remember { mutableStateOf(false) }
    TopAppBar(
        navigationIcon = {
            IconButton(onClick = onBack) {
                Icon(painterResource(R.drawable.ic_arrow_back), contentDescription = stringResource(R.string.back))
            }
        },
        title = {
            Column {
                Text(
                    text = editor.name,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.semantics { heading() },
                )
                editor.parentDirectory?.let { parent ->
                    Text(
                        text = parent,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        },
        actions = {
            TextButton(onClick = onSave, enabled = editor.dirty) {
                Text(stringResource(R.string.md_save))
            }
            Box {
                IconButton(onClick = { menuOpen = true }) {
                    Icon(painterResource(R.drawable.ic_more_vert), contentDescription = stringResource(R.string.more_options))
                }
                DropdownMenu(
                    expanded = menuOpen,
                    onDismissRequest = { menuOpen = false },
                    modifier = Modifier.discardObscuredTouches(),
                ) {
                    ProtectWindow()
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.md_rename)) },
                        leadingIcon = { Icon(painterResource(R.drawable.ic_edit), contentDescription = null) },
                        onClick = {
                            menuOpen = false
                            onRename()
                        },
                    )
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.delete)) },
                        leadingIcon = { Icon(painterResource(R.drawable.ic_delete), contentDescription = null) },
                        onClick = {
                            menuOpen = false
                            onDelete()
                        },
                    )
                }
            }
        },
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ExplorerContent(
    state: MarkdownFilesViewModel.UiState,
    context: Context,
    onNewFile: () -> Unit,
    onNewFolder: () -> Unit,
    onImport: () -> Unit,
    onExportTar: () -> Unit,
    onOpenFolder: (String) -> Unit,
    onRenameFolder: (String) -> Unit,
    onDeleteFolder: (String, Int) -> Unit,
    onOpenFile: (String) -> Unit,
    onRenameFile: (String) -> Unit,
    onDeleteFile: (String) -> Unit,
) {
    val listing = state.listing
    FlowRow(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        OutlinedButton(onClick = onNewFile, enabled = !state.busy) {
            Text(stringResource(R.string.md_files_new_file))
        }
        OutlinedButton(onClick = onNewFolder, enabled = !state.busy) {
            Text(stringResource(R.string.md_files_new_folder))
        }
        OutlinedButton(onClick = onImport, enabled = !state.busy) {
            Text(stringResource(R.string.md_files_import))
        }
        OutlinedButton(onClick = onExportTar, enabled = !state.busy && listing.hasAnyContent) {
            Text(stringResource(R.string.md_files_export_tar))
        }
    }
    HorizontalDivider()

    if (listing.subdirectories.isEmpty() && listing.files.isEmpty()) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(32.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = stringResource(R.string.md_files_empty),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
        }
    } else {
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(vertical = 4.dp),
        ) {
            items(listing.subdirectories, key = { "dir:${it.path}" }) { folder ->
                FolderRow(
                    folder = folder,
                    onOpen = { onOpenFolder(folder.path) },
                    onRename = { onRenameFolder(folder.path) },
                    onDelete = { onDeleteFolder(folder.path, folder.fileCount) },
                )
            }
            items(listing.files, key = { "file:${it.path}" }) { file ->
                FileRow(
                    file = file,
                    sizeLabel = Formatter.formatShortFileSize(context, file.sizeBytes.toLong()),
                    onOpen = { onOpenFile(file.path) },
                    onRename = { onRenameFile(file.path) },
                    onDelete = { onDeleteFile(file.path) },
                )
            }
        }
    }
}

@Composable
private fun FolderRow(
    folder: MarkdownFolderEntry,
    onOpen: () -> Unit,
    onRename: () -> Unit,
    onDelete: () -> Unit,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .clickable(role = Role.Button, onClick = onOpen)
            .padding(start = 16.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = "${folder.name}/",
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.primary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = if (folder.fileCount == 0) {
                    stringResource(R.string.md_folder_empty)
                } else {
                    pluralStringResource(R.plurals.md_folder_file_count, folder.fileCount, folder.fileCount)
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Icon(
            painterResource(R.drawable.ic_chevron_right),
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(20.dp),
        )
        ItemOverflowMenu(
            itemName = "${folder.name}/",
            onRename = onRename,
            onDelete = onDelete,
        )
    }
}

@Composable
private fun FileRow(
    file: MarkdownFileEntry,
    sizeLabel: String,
    onOpen: () -> Unit,
    onRename: () -> Unit,
    onDelete: () -> Unit,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .clickable(role = Role.Button, onClick = onOpen)
            .padding(start = 16.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = file.name,
                style = MaterialTheme.typography.bodyLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = sizeLabel,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        ItemOverflowMenu(
            itemName = file.name,
            onRename = onRename,
            onDelete = onDelete,
        )
    }
}

@Composable
private fun ItemOverflowMenu(
    itemName: String,
    onRename: () -> Unit,
    onDelete: () -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { expanded = true }) {
            Icon(
                painterResource(R.drawable.ic_more_vert),
                contentDescription = stringResource(R.string.md_item_options, itemName),
            )
        }
        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
            modifier = Modifier.discardObscuredTouches(),
        ) {
            ProtectWindow()
            DropdownMenuItem(
                text = { Text(stringResource(R.string.md_rename)) },
                leadingIcon = { Icon(painterResource(R.drawable.ic_edit), contentDescription = null) },
                onClick = {
                    expanded = false
                    onRename()
                },
            )
            DropdownMenuItem(
                text = { Text(stringResource(R.string.delete)) },
                leadingIcon = { Icon(painterResource(R.drawable.ic_delete), contentDescription = null) },
                onClick = {
                    expanded = false
                    onDelete()
                },
            )
        }
    }
}

@Composable
private fun PlainMarkdownEditor(
    text: String,
    onTextChange: (String) -> Unit,
) {
    OutlinedTextField(
        value = text,
        onValueChange = onTextChange,
        placeholder = { Text(stringResource(R.string.md_editor_hint)) },
        textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
        modifier = Modifier
            .fillMaxSize()
            .padding(12.dp),
    )
}

@Composable
private fun PathInputDialog(
    title: String,
    label: String,
    hint: String,
    confirmLabel: String,
    value: String,
    error: String?,
    onValueChange: (String) -> Unit,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            ProtectWindow()
            MarkCopiedTextSensitive {
                Column(
                    modifier = Modifier.plainSelectionMenu(),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedTextField(
                        value = value,
                        onValueChange = onValueChange,
                        label = { Text(label) },
                        placeholder = { Text(hint) },
                        singleLine = true,
                        isError = error != null,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (error != null) {
                        Text(
                            text = error,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onConfirm) { Text(confirmLabel) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
        },
    )
}

@Composable
private fun ConfirmDeleteDialog(
    title: String,
    message: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            ProtectWindow()
            Text(message)
        },
        confirmButton = {
            TextButton(
                onClick = onConfirm,
                colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
            ) {
                Text(stringResource(R.string.delete))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
        },
    )
}

@Composable
private fun DiscardChangesDialog(
    path: String,
    onSave: () -> Unit,
    onDiscard: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.md_discard_title)) },
        text = {
            ProtectWindow()
            Text(stringResource(R.string.md_discard_message, path))
        },
        confirmButton = {
            TextButton(onClick = onSave) { Text(stringResource(R.string.md_save)) }
            TextButton(
                onClick = onDiscard,
                colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
            ) {
                Text(stringResource(R.string.md_discard))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
        },
    )
}

private fun resolveDisplayName(context: Context, uri: Uri): String? = try {
    context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
        if (cursor.moveToFirst()) {
            val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (idx >= 0 && !cursor.isNull(idx)) cursor.getString(idx) else null
        } else {
            null
        }
    }
} catch (_: Exception) {
    null
}
