package us.theworkmans.proseplow.files

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import us.theworkmans.proseplow.core.tools.MarkdownDirectoryListing
import us.theworkmans.proseplow.core.tools.MarkdownPath
import us.theworkmans.proseplow.core.tools.MarkdownTar
import us.theworkmans.proseplow.data.MarkdownFileStore
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/**
 * State and actions of the shared encrypted Markdown files explorer and plain-text editor.
 *
 * Lives in the unlocked [us.theworkmans.proseplow.AppSession]'s ViewModel store, so open folders,
 * unsaved editor drafts and open dialogs survive device rotation while being wiped immediately
 * when the app locks.
 */
class MarkdownFilesViewModel(
    private val store: MarkdownFileStore,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : ViewModel() {

    data class EditorState(
        val path: String,
        val savedContent: String,
        val text: String,
    ) {
        val dirty: Boolean get() = text != savedContent
        val name: String get() = path.substringAfterLast('/')
        val parentDirectory: String? get() = path.substringBeforeLast('/', missingDelimiterValue = "").ifEmpty { null }
    }

    sealed interface DialogState {
        data class NewFile(val input: String = "", val error: String? = null) : DialogState
        data class NewFolder(val input: String = "", val error: String? = null) : DialogState
        data class RenameFile(val fromPath: String, val input: String, val error: String? = null) : DialogState
        data class RenameFolder(val fromPath: String, val input: String, val error: String? = null) : DialogState
        data class DeleteFile(val path: String) : DialogState
        data class DeleteFolder(val path: String, val fileCount: Int) : DialogState
        data class DiscardChanges(val path: String) : DialogState
    }

    sealed interface Notice {
        data object Saved : Notice
        data class Imported(val fileCount: Int, val folderCount: Int, val skippedCount: Int) : Notice
        data object UnsupportedImportType : Notice
        data object Exported : Notice
        data class Error(val detail: String) : Notice
    }

    data class IncomingDocument(
        val displayName: String,
        val openStream: () -> InputStream?,
    )

    data class UiState(
        val listing: MarkdownDirectoryListing,
        val editor: EditorState? = null,
        val dialog: DialogState? = null,
        val busy: Boolean = false,
    )

    private var currentDirectory: String? = null

    private val _state = MutableStateFlow(UiState(listing = store.browse(null)))
    val state: StateFlow<UiState> = _state.asStateFlow()

    private val _notices = Channel<Notice>(Channel.BUFFERED)
    val notices: Flow<Notice> = _notices.receiveAsFlow()

    init {
        viewModelScope.launch {
            store.changes.collect {
                refreshListing()
            }
        }
    }

    /** True when pressing system Back should be handled inside this screen instead of popping the route. */
    val handlesBack: Boolean
        get() {
            val current = _state.value
            return current.editor != null || current.listing.directory != null
        }

    /** Navigates one step back: closes the editor (prompting if unsaved) or steps up to the parent folder. */
    fun navigateUpOrBack(onExitScreen: () -> Unit) {
        val current = _state.value
        if (current.editor != null) {
            requestCloseEditor()
            return
        }
        val dir = current.listing.directory
        if (dir != null) {
            val parent = dir.substringBeforeLast('/', missingDelimiterValue = "").ifEmpty { null }
            openDirectory(parent)
        } else {
            onExitScreen()
        }
    }

    fun openDirectory(directory: String?) {
        currentDirectory = directory?.takeIf { it.isNotBlank() }
        refreshListing()
    }

    fun openFile(path: String) {
        viewModelScope.launch {
            try {
                val content = withContext(ioDispatcher) { store.readFile(path) }
                if (content == null) {
                    refreshListing()
                    return@launch
                }
                _state.update {
                    it.copy(
                        editor = EditorState(path = path, savedContent = content, text = content),
                        dialog = null,
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _notices.trySend(Notice.Error(e.message ?: e.javaClass.simpleName))
            }
        }
    }

    fun onEditorTextChange(newText: String) {
        _state.update { state ->
            val ed = state.editor ?: return@update state
            state.copy(editor = ed.copy(text = newText))
        }
    }

    fun saveEditor(closeAfterSave: Boolean = false) {
        val ed = _state.value.editor ?: return
        viewModelScope.launch {
            try {
                withContext(ioDispatcher) { store.writeFile(ed.path, ed.text) }
                _state.update { state ->
                    val currentEd = state.editor
                    val updatedEditor = when {
                        closeAfterSave -> null
                        currentEd != null && currentEd.path == ed.path -> currentEd.copy(savedContent = ed.text)
                        else -> currentEd
                    }
                    state.copy(editor = updatedEditor, dialog = null)
                }
                _notices.trySend(Notice.Saved)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _notices.trySend(Notice.Error(e.message ?: e.javaClass.simpleName))
            }
        }
    }

    fun requestCloseEditor() {
        val ed = _state.value.editor ?: return
        if (ed.dirty) {
            _state.update { it.copy(dialog = DialogState.DiscardChanges(ed.path)) }
        } else {
            _state.update { it.copy(editor = null, dialog = null) }
        }
    }

    fun discardEditorChanges() {
        _state.update { it.copy(editor = null, dialog = null) }
    }

    fun showNewFileDialog() {
        _state.update { it.copy(dialog = DialogState.NewFile()) }
    }

    fun showNewFolderDialog() {
        _state.update { it.copy(dialog = DialogState.NewFolder()) }
    }

    fun showRenameFileDialog(path: String) {
        _state.update { it.copy(dialog = DialogState.RenameFile(fromPath = path, input = path)) }
    }

    fun showRenameFolderDialog(path: String) {
        _state.update { it.copy(dialog = DialogState.RenameFolder(fromPath = path, input = path)) }
    }

    fun showDeleteFileDialog(path: String) {
        _state.update { it.copy(dialog = DialogState.DeleteFile(path)) }
    }

    fun showDeleteFolderDialog(path: String, fileCount: Int) {
        _state.update { it.copy(dialog = DialogState.DeleteFolder(path, fileCount)) }
    }

    fun dismissDialog() {
        _state.update { it.copy(dialog = null) }
    }

    fun onDialogInputChange(input: String) {
        _state.update { state ->
            val updated = when (val d = state.dialog) {
                is DialogState.NewFile -> d.copy(input = input, error = null)
                is DialogState.NewFolder -> d.copy(input = input, error = null)
                is DialogState.RenameFile -> d.copy(input = input, error = null)
                is DialogState.RenameFolder -> d.copy(input = input, error = null)
                else -> d
            }
            state.copy(dialog = updated)
        }
    }

    fun confirmNewFile() {
        val dialog = _state.value.dialog as? DialogState.NewFile ?: return
        val resolved = resolveNewFilePath(currentDirectory, dialog.input)
            .getOrElse { err ->
                _state.update { it.copy(dialog = dialog.copy(error = err.message)) }
                return
            }
        viewModelScope.launch {
            try {
                val created = withContext(ioDispatcher) { store.createNewFile(resolved, "") }
                val parent = created.substringBeforeLast('/', missingDelimiterValue = "").ifEmpty { null }
                currentDirectory = parent
                _state.update {
                    it.copy(
                        listing = store.browse(currentDirectory),
                        editor = EditorState(path = created, savedContent = "", text = ""),
                        dialog = null,
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: IllegalArgumentException) {
                _state.update { it.copy(dialog = dialog.copy(error = e.message)) }
            } catch (e: Exception) {
                _notices.trySend(Notice.Error(e.message ?: e.javaClass.simpleName))
            }
        }
    }

    fun confirmNewFolder() {
        val dialog = _state.value.dialog as? DialogState.NewFolder ?: return
        val resolved = resolveNewFolderPath(currentDirectory, dialog.input)
            .getOrElse { err ->
                _state.update { it.copy(dialog = dialog.copy(error = err.message)) }
                return
            }
        viewModelScope.launch {
            try {
                withContext(ioDispatcher) { store.createDirectory(resolved) }
                _state.update { it.copy(dialog = null) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: IllegalArgumentException) {
                _state.update { it.copy(dialog = dialog.copy(error = e.message)) }
            } catch (e: Exception) {
                _notices.trySend(Notice.Error(e.message ?: e.javaClass.simpleName))
            }
        }
    }

    fun confirmRenameFile() {
        val dialog = _state.value.dialog as? DialogState.RenameFile ?: return
        val resolved = resolveFullFilePath(dialog.input)
            .getOrElse { err ->
                _state.update { it.copy(dialog = dialog.copy(error = err.message)) }
                return
            }
        viewModelScope.launch {
            try {
                val renamed = withContext(ioDispatcher) { store.renameFile(dialog.fromPath, resolved) }
                _state.update { state ->
                    val ed = state.editor
                    val updatedEd = if (ed != null && ed.path == dialog.fromPath) ed.copy(path = renamed) else ed
                    state.copy(editor = updatedEd, dialog = null)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: IllegalArgumentException) {
                _state.update { it.copy(dialog = dialog.copy(error = e.message)) }
            } catch (e: Exception) {
                _notices.trySend(Notice.Error(e.message ?: e.javaClass.simpleName))
            }
        }
    }

    fun confirmRenameFolder() {
        val dialog = _state.value.dialog as? DialogState.RenameFolder ?: return
        val resolved = MarkdownPath.normalizeDirectory(dialog.input)
            .getOrElse { err ->
                _state.update { it.copy(dialog = dialog.copy(error = err.message)) }
                return
            }
        val dirBefore = currentDirectory
        viewModelScope.launch {
            try {
                val renamed = withContext(ioDispatcher) { store.renameDirectory(dialog.fromPath, resolved) }
                if (dirBefore == dialog.fromPath) {
                    currentDirectory = renamed
                } else if (dirBefore?.startsWith("${dialog.fromPath}/") == true) {
                    currentDirectory = "$renamed/" + dirBefore.removePrefix("${dialog.fromPath}/")
                }
                _state.update { state ->
                    val ed = state.editor
                    val updatedEd = if (ed != null && ed.path.startsWith("${dialog.fromPath}/")) {
                        ed.copy(path = "$renamed/" + ed.path.removePrefix("${dialog.fromPath}/"))
                    } else {
                        ed
                    }
                    state.copy(listing = store.browse(currentDirectory), editor = updatedEd, dialog = null)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: IllegalArgumentException) {
                _state.update { it.copy(dialog = dialog.copy(error = e.message)) }
            } catch (e: Exception) {
                _notices.trySend(Notice.Error(e.message ?: e.javaClass.simpleName))
            }
        }
    }

    fun confirmDeleteFile() {
        val dialog = _state.value.dialog as? DialogState.DeleteFile ?: return
        viewModelScope.launch {
            try {
                withContext(ioDispatcher) { store.deleteFile(dialog.path) }
                _state.update { state ->
                    val updatedEd = state.editor?.takeUnless { it.path == dialog.path }
                    state.copy(editor = updatedEd, dialog = null)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _notices.trySend(Notice.Error(e.message ?: e.javaClass.simpleName))
            }
        }
    }

    fun confirmDeleteFolder() {
        val dialog = _state.value.dialog as? DialogState.DeleteFolder ?: return
        viewModelScope.launch {
            try {
                withContext(ioDispatcher) { store.deleteDirectory(dialog.path) }
                var dir = currentDirectory
                if (dir == dialog.path || dir?.startsWith("${dialog.path}/") == true) {
                    dir = dialog.path.substringBeforeLast('/', missingDelimiterValue = "").ifEmpty { null }
                }
                while (dir != null && !store.hasDirectory(dir)) {
                    dir = dir.substringBeforeLast('/', missingDelimiterValue = "").ifEmpty { null }
                }
                currentDirectory = dir
                _state.update { state ->
                    val updatedEd = state.editor?.takeUnless { it.path.startsWith("${dialog.path}/") }
                    state.copy(listing = store.browse(currentDirectory), editor = updatedEd, dialog = null)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _notices.trySend(Notice.Error(e.message ?: e.javaClass.simpleName))
            }
        }
    }

    fun importDocuments(documents: List<IncomingDocument>) {
        if (documents.isEmpty() || _state.value.busy) return
        val targetDir = currentDirectory
        _state.update { it.copy(busy = true) }
        viewModelScope.launch {
            try {
                val result = withContext(ioDispatcher) {
                    val filesByPath = LinkedHashMap<String, MarkdownTar.ArchiveFile>()
                    val directories = LinkedHashSet<String>()
                    var skipped = 0
                    var unsupported = false

                    for (doc in documents) {
                        val lower = doc.displayName.trim().lowercase()
                        when {
                            lower.endsWith(".tar") || lower.endsWith(".tar.gz") || lower.endsWith(".tgz") -> {
                                val stream = doc.openStream() ?: throw IOException("Selected archive could not be opened.")
                                val unpacked = stream.use { MarkdownTar.read(it, baseDirectory = targetDir) }
                                for (f in unpacked.files) filesByPath[f.path] = f
                                directories.addAll(unpacked.directories)
                                skipped += unpacked.skippedEntries
                            }
                            lower.endsWith(".md") || lower.endsWith(".markdown") -> {
                                val stream = doc.openStream() ?: throw IOException("Selected file could not be opened.")
                                val content = stream.use { MarkdownTar.readBoundedMarkdownUtf8(it) }
                                val baseLeaf = doc.displayName.trim().substringAfterLast('/').substringAfterLast('\\')
                                val mdLeaf = if (baseLeaf.lowercase().endsWith(".markdown")) {
                                    baseLeaf.dropLast(".markdown".length) + ".md"
                                } else {
                                    baseLeaf
                                }
                                val rel = if (targetDir != null) "$targetDir/$mdLeaf" else mdLeaf
                                val norm = MarkdownPath.normalizeFile(rel).getOrThrow()
                                filesByPath[norm] = MarkdownTar.ArchiveFile(path = norm, content = content)
                            }
                            else -> {
                                unsupported = true
                            }
                        }
                    }

                    if (unsupported && filesByPath.isEmpty() && directories.isEmpty()) {
                        return@withContext null
                    }
                    if (unsupported) skipped++

                    val unpacked = MarkdownTar.UnpackedArchive(
                        files = filesByPath.values.toList(),
                        directories = directories.toList(),
                        skippedEntries = skipped,
                    )
                    val importedFiles = store.importArchive(unpacked)
                    Triple(importedFiles, directories.size, skipped)
                }

                if (result == null) {
                    _notices.trySend(Notice.UnsupportedImportType)
                } else {
                    _notices.trySend(Notice.Imported(result.first, result.second, result.third))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _notices.trySend(Notice.Error(e.message ?: e.javaClass.simpleName))
            } finally {
                _state.update { it.copy(busy = false) }
            }
        }
    }

    fun exportTar(openOutput: () -> OutputStream?) {
        if (_state.value.busy) return
        _state.update { it.copy(busy = true) }
        viewModelScope.launch {
            try {
                withContext(ioDispatcher) {
                    val out = openOutput() ?: throw IOException("Destination file could not be opened.")
                    out.use { store.exportTar(it) }
                }
                _notices.trySend(Notice.Exported)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _notices.trySend(Notice.Error(e.message ?: e.javaClass.simpleName))
            } finally {
                _state.update { it.copy(busy = false) }
            }
        }
    }

    private fun refreshListing() {
        var dir = currentDirectory
        while (dir != null && !store.hasDirectory(dir)) {
            dir = dir.substringBeforeLast('/', missingDelimiterValue = "").ifEmpty { null }
        }
        currentDirectory = dir
        val listing = store.browse(dir)
        _state.update { it.copy(listing = listing) }
    }

    companion object {
        const val DEFAULT_EXPORT_FILENAME: String = "prose-plow-markdown.tar"

        fun resolveNewFilePath(parentDirectory: String?, rawInput: String): Result<String> {
            val trimmed = rawInput.trim().trimStart('/')
            if (trimmed.isEmpty()) {
                return Result.failure(IllegalArgumentException("Enter a file name."))
            }
            val withExt = ensureMdSuffix(trimmed)
            val candidate = if (parentDirectory.isNullOrEmpty()) withExt else "$parentDirectory/$withExt"
            return MarkdownPath.normalizeFile(candidate)
        }

        fun resolveFullFilePath(rawInput: String): Result<String> {
            val trimmed = rawInput.trim().trimStart('/')
            if (trimmed.isEmpty()) {
                return Result.failure(IllegalArgumentException("Enter a file name."))
            }
            return MarkdownPath.normalizeFile(ensureMdSuffix(trimmed))
        }

        fun resolveNewFolderPath(parentDirectory: String?, rawInput: String): Result<String> {
            val trimmed = rawInput.trim().trim('/')
            if (trimmed.isEmpty()) {
                return Result.failure(IllegalArgumentException("Enter a folder name."))
            }
            val candidate = if (parentDirectory.isNullOrEmpty()) trimmed else "$parentDirectory/$trimmed"
            return MarkdownPath.normalizeDirectory(candidate)
        }

        private fun ensureMdSuffix(path: String): String =
            if (path.endsWith(".md", ignoreCase = true)) path else "$path.md"
    }
}
