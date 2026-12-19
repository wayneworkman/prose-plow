package us.theworkmans.proseplow.files

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import us.theworkmans.proseplow.DataLayout
import us.theworkmans.proseplow.core.chat.FakeClock
import us.theworkmans.proseplow.core.chat.SequentialIds
import us.theworkmans.proseplow.core.tools.MarkdownTar
import us.theworkmans.proseplow.data.MarkdownFileStore
import us.theworkmans.proseplow.data.SealedDirectory
import us.theworkmans.proseplow.data.SealedFile
import us.theworkmans.proseplow.security.AppFiles
import us.theworkmans.proseplow.security.TestKeys
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

@OptIn(ExperimentalCoroutinesApi::class)
class MarkdownFilesViewModelTest {

    @get:Rule
    val temp = TemporaryFolder()

    private val testDispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun newStore(): MarkdownFileStore {
        val cipher = TestKeys.cipher()
        val files = AppFiles(temp.newFolder("files"), temp.newFolder("cache"))
        val layout = DataLayout(files)
        return MarkdownFileStore.open(
            notes = SealedDirectory(layout.notes, DataLayout::notePurpose, cipher, layout.kept, "note"),
            indexFile = SealedFile(layout.noteIndex, DataLayout.NOTE_INDEX_PURPOSE, cipher, layout.kept, "note-index"),
            clock = FakeClock(now = 1_000L),
            ids = SequentialIds("id-"),
        )
    }

    @Test
    fun createEditSaveRenameDeleteAndImportExportTar() = runTest(testDispatcher) {
        val store = newStore()
        val vm = MarkdownFilesViewModel(store, ioDispatcher = testDispatcher)
        runCurrent()

        // Create folder "study" and enter it.
        vm.showNewFolderDialog()
        vm.onDialogInputChange("study")
        vm.confirmNewFolder()
        runCurrent()
        assertEquals(listOf("study"), vm.state.value.listing.subdirectories.map { it.name })

        vm.openDirectory("study")
        runCurrent()
        assertEquals("study", vm.state.value.listing.directory)

        // Create file "notes" -> automatically becomes "study/notes.md" and opens in editor.
        vm.showNewFileDialog()
        vm.onDialogInputChange("notes")
        vm.confirmNewFile()
        runCurrent()
        assertEquals("study/notes.md", vm.state.value.editor?.path)
        assertFalse(vm.state.value.editor!!.dirty)

        // Type text, verify unsaved-changes guard on close, then save.
        vm.onEditorTextChange("# Study notes\nFirst line.")
        assertTrue(vm.state.value.editor!!.dirty)
        vm.requestCloseEditor()
        assertTrue(vm.state.value.dialog is MarkdownFilesViewModel.DialogState.DiscardChanges)

        vm.saveEditor(closeAfterSave = true)
        runCurrent()
        assertNull(vm.state.value.editor)
        assertEquals(MarkdownFilesViewModel.Notice.Saved, vm.notices.first())
        assertEquals("# Study notes\nFirst line.", store.readFile("study/notes.md"))

        // Rename file to "study/summary.md".
        vm.showRenameFileDialog("study/notes.md")
        vm.onDialogInputChange("study/summary")
        vm.confirmRenameFile()
        runCurrent()
        assertEquals(listOf("summary.md"), vm.state.value.listing.files.map { it.name })

        // Export .tar from vault root, delete folder, then re-import .tar + standalone .md.
        vm.openDirectory(null)
        runCurrent()
        val exported = ByteArrayOutputStream()
        vm.exportTar { exported }
        runCurrent()
        assertEquals(MarkdownFilesViewModel.Notice.Exported, vm.notices.first())

        vm.showDeleteFolderDialog("study", fileCount = 1)
        vm.confirmDeleteFolder()
        runCurrent()
        assertEquals(0, vm.state.value.listing.totalVaultFiles)

        val tarBytes = exported.toByteArray()
        vm.importDocuments(
            listOf(
                MarkdownFilesViewModel.IncomingDocument("backup.tar") { ByteArrayInputStream(tarBytes) },
                MarkdownFilesViewModel.IncomingDocument("extra.md") { ByteArrayInputStream("Extra body".toByteArray(Charsets.UTF_8)) },
            ),
        )
        runCurrent()
        val importedNotice = vm.notices.first() as MarkdownFilesViewModel.Notice.Imported
        assertEquals(2, importedNotice.fileCount)
        assertEquals("# Study notes\nFirst line.", store.readFile("study/summary.md"))
        assertEquals("Extra body", store.readFile("extra.md"))

        // Verify exported tar itself parses cleanly via MarkdownTar.
        val parsedExport = MarkdownTar.read(ByteArrayInputStream(tarBytes))
        assertEquals(listOf("study/summary.md"), parsedExport.files.map { it.path })
    }

    @Test
    fun backNavigationDiscardGuardAndLiveVaultRefresh() = runTest(testDispatcher) {
        val store = newStore()
        store.writeFile("alpha/beta/doc.md", "Initial text")
        val vm = MarkdownFilesViewModel(store, ioDispatcher = testDispatcher)
        runCurrent()

        var exited = 0
        assertFalse(vm.handlesBack)
        vm.navigateUpOrBack { exited++ }
        assertEquals(1, exited)

        // Enter nested directory alpha/beta -> handlesBack is true and steps up one level at a time.
        vm.openDirectory("alpha/beta")
        runCurrent()
        assertTrue(vm.handlesBack)

        // Open file in editor -> clean close needs no confirmation; dirty close prompts DiscardChanges.
        vm.openFile("alpha/beta/doc.md")
        runCurrent()
        assertEquals("Initial text", vm.state.value.editor?.text)
        vm.navigateUpOrBack { exited++ }
        assertNull("clean editor closes immediately", vm.state.value.editor)
        assertEquals("alpha/beta", vm.state.value.listing.directory)

        vm.openFile("alpha/beta/doc.md")
        runCurrent()
        vm.onEditorTextChange("Unsaved draft")
        vm.navigateUpOrBack { exited++ }
        assertTrue(vm.state.value.dialog is MarkdownFilesViewModel.DialogState.DiscardChanges)

        // Dismissing the discard prompt keeps the unsaved draft open; confirming discard drops it without writing.
        vm.dismissDialog()
        assertNull(vm.state.value.dialog)
        assertEquals("Unsaved draft", vm.state.value.editor?.text)

        vm.requestCloseEditor()
        vm.discardEditorChanges()
        assertNull(vm.state.value.editor)
        assertEquals("Initial text", store.readFile("alpha/beta/doc.md"))

        // Step up alpha/beta -> alpha -> root -> exit screen.
        vm.navigateUpOrBack { exited++ }
        assertEquals("alpha", vm.state.value.listing.directory)
        vm.navigateUpOrBack { exited++ }
        assertNull(vm.state.value.listing.directory)
        assertFalse(vm.handlesBack)
        vm.navigateUpOrBack { exited++ }
        assertEquals(2, exited)

        // External tool writes and deletions (via store.changes) refresh the explorer live and step out of vanished implicit folders.
        vm.openDirectory("alpha/beta")
        runCurrent()
        store.writeFile("alpha/beta/from_ai.md", "# Generated by model")
        runCurrent()
        assertEquals(listOf("doc.md", "from_ai.md"), vm.state.value.listing.files.map { it.name })

        store.deleteFile("alpha/beta/doc.md")
        store.deleteFile("alpha/beta/from_ai.md")
        runCurrent()
        assertNull("explorer walks back to root when implicit folders vanish", vm.state.value.listing.directory)
    }

    @Test
    fun renamingAndDeletingOpenFilesOrFoldersUpdatesEditorAndCurrentFolder() = runTest(testDispatcher) {
        val store = newStore()
        store.writeFile("docs/nested/item.md", "Body")
        val vm = MarkdownFilesViewModel(store, ioDispatcher = testDispatcher)
        runCurrent()

        vm.openDirectory("docs/nested")
        vm.openFile("docs/nested/item.md")
        runCurrent()
        vm.onEditorTextChange("Edited before rename")

        // Renaming the open file updates editor.path while keeping unsaved text intact.
        vm.showRenameFileDialog("docs/nested/item.md")
        vm.onDialogInputChange("docs/nested/renamed")
        vm.confirmRenameFile()
        runCurrent()
        assertEquals("docs/nested/renamed.md", vm.state.value.editor?.path)
        assertEquals("Edited before rename", vm.state.value.editor?.text)

        vm.saveEditor(closeAfterSave = false)
        runCurrent()
        assertEquals(MarkdownFilesViewModel.Notice.Saved, vm.notices.first())
        assertFalse(vm.state.value.editor!!.dirty)
        assertEquals("Edited before rename", store.readFile("docs/nested/renamed.md"))

        // Renaming ancestor folder "docs" -> "handbook" while inside "docs/nested" updates currentDirectory.
        vm.requestCloseEditor()
        vm.showRenameFolderDialog("docs")
        vm.onDialogInputChange("handbook")
        vm.confirmRenameFolder()
        runCurrent()
        assertEquals("handbook/nested", vm.state.value.listing.directory)

        // Deleting a file currently open in the editor closes the editor.
        vm.createHelperFile(store, "handbook/nested/temp.md", "Temp")
        vm.openFile("handbook/nested/temp.md")
        runCurrent()
        vm.showDeleteFileDialog("handbook/nested/temp.md")
        vm.confirmDeleteFile()
        runCurrent()
        assertNull(vm.state.value.editor)

        // Deleting an ancestor folder closes any open file under it and steps currentDirectory above it.
        vm.openFile("handbook/nested/renamed.md")
        runCurrent()
        vm.showDeleteFolderDialog("handbook", fileCount = 1)
        vm.confirmDeleteFolder()
        runCurrent()
        assertNull(vm.state.value.editor)
        assertNull(vm.state.value.listing.directory)
    }

    @Test
    fun dialogValidationCollisionsAndImportExportEdgeCases() = runTest(testDispatcher) {
        val store = newStore()
        val vm = MarkdownFilesViewModel(store, ioDispatcher = testDispatcher)
        runCurrent()

        // Blank and invalid file names set dialog.error; typing clears the error.
        vm.showNewFileDialog()
        vm.confirmNewFile()
        assertTrue((vm.state.value.dialog as MarkdownFilesViewModel.DialogState.NewFile).error != null)
        vm.onDialogInputChange("bad:name")
        assertNull((vm.state.value.dialog as MarkdownFilesViewModel.DialogState.NewFile).error)
        vm.confirmNewFile()
        assertTrue((vm.state.value.dialog as MarkdownFilesViewModel.DialogState.NewFile).error != null)

        // Create inbox/first.md, then verify duplicate file and duplicate folder collisions show errors in the dialog.
        vm.onDialogInputChange("inbox/first.MD")
        vm.confirmNewFile()
        runCurrent()
        assertEquals("inbox/first.md", vm.state.value.editor?.path)
        assertEquals("inbox", vm.state.value.listing.directory)
        vm.requestCloseEditor()

        vm.showNewFileDialog()
        vm.onDialogInputChange("first")
        vm.confirmNewFile()
        runCurrent()
        assertTrue((vm.state.value.dialog as MarkdownFilesViewModel.DialogState.NewFile).error!!.contains("already exists"))
        vm.dismissDialog()

        vm.openDirectory(null)
        vm.showNewFolderDialog()
        vm.onDialogInputChange("inbox")
        vm.confirmNewFolder()
        runCurrent()
        assertTrue((vm.state.value.dialog as MarkdownFilesViewModel.DialogState.NewFolder).error!!.contains("already exists"))
        vm.dismissDialog()

        // Unsupported-only import emits UnsupportedImportType without changing vault.
        vm.openDirectory("inbox")
        vm.importDocuments(
            listOf(MarkdownFilesViewModel.IncomingDocument("archive.zip") { ByteArrayInputStream(ByteArray(4)) }),
        )
        runCurrent()
        assertEquals(MarkdownFilesViewModel.Notice.UnsupportedImportType, vm.notices.first())

        // Importing .markdown + .tgz + unsupported .png into current folder "inbox" converts .markdown -> .md and counts skipped.
        val innerTar = ByteArrayOutputStream().also { out ->
            MarkdownTar.write(listOf(MarkdownTar.ArchiveFile("sub/from_tgz.md", "From tgz")), emptyList(), out)
        }.toByteArray()
        val tgzBytes = ByteArrayOutputStream().also { raw ->
            java.util.zip.GZIPOutputStream(raw).use { gz -> gz.write(innerTar) }
        }.toByteArray()

        vm.importDocuments(
            listOf(
                MarkdownFilesViewModel.IncomingDocument("Article.markdown") { ByteArrayInputStream("Markdown ext".toByteArray(Charsets.UTF_8)) },
                MarkdownFilesViewModel.IncomingDocument("bundle.tgz") { ByteArrayInputStream(tgzBytes) },
                MarkdownFilesViewModel.IncomingDocument("ignored.png") { ByteArrayInputStream(byteArrayOf(1, 2, 3)) },
            ),
        )
        runCurrent()
        val imported = vm.notices.first() as MarkdownFilesViewModel.Notice.Imported
        assertEquals(2, imported.fileCount)
        assertEquals(1, imported.skippedCount)
        assertEquals("Markdown ext", store.readFile("inbox/Article.md"))
        assertEquals("From tgz", store.readFile("inbox/sub/from_tgz.md"))

        // Null input/output streams report Notice.Error and always reset busy to false.
        vm.importDocuments(listOf(MarkdownFilesViewModel.IncomingDocument("broken.md") { null }))
        runCurrent()
        assertTrue(vm.notices.first() is MarkdownFilesViewModel.Notice.Error)
        assertFalse(vm.state.value.busy)

        vm.exportTar { null }
        runCurrent()
        assertTrue(vm.notices.first() is MarkdownFilesViewModel.Notice.Error)
        assertFalse(vm.state.value.busy)
    }

    private fun MarkdownFilesViewModel.createHelperFile(store: MarkdownFileStore, path: String, body: String) {
        store.writeFile(path, body)
    }
}
