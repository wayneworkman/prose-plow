package us.theworkmans.proseplow.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import us.theworkmans.proseplow.DataLayout
import us.theworkmans.proseplow.core.chat.FakeClock
import us.theworkmans.proseplow.core.chat.SequentialIds
import us.theworkmans.proseplow.core.tools.MarkdownFileEntry
import us.theworkmans.proseplow.core.tools.MarkdownVault
import us.theworkmans.proseplow.security.AppFiles
import us.theworkmans.proseplow.security.DataReset
import us.theworkmans.proseplow.security.TestKeys
import java.io.File

/**
 * The shared encrypted Markdown file vault: paths and contents stay encrypted on disk, orphan
 * notes are adopted after an interrupted index write, quotas and path rules hold, and a reset
 * removes everything.
 */
class MarkdownFileStoreTest {

    @get:Rule
    val temp = TemporaryFolder()

    private val cipher = TestKeys.cipher()
    private val clock = FakeClock(now = 10_000L)
    private val files by lazy { AppFiles(temp.newFolder("files"), temp.newFolder("cache")) }
    private val layout by lazy { DataLayout(files) }
    private var opens = 0

    private fun openStore(): MarkdownFileStore {
        val notesDir = SealedDirectory(layout.notes, DataLayout::notePurpose, cipher, layout.kept, "note")
        val indexFile = SealedFile(layout.noteIndex, DataLayout.NOTE_INDEX_PURPOSE, cipher, layout.kept, "note-index")
        return MarkdownFileStore.open(notesDir, indexFile, clock, SequentialIds("note${++opens}-"))
    }

    private fun diskContains(text: String): Boolean =
        files.filesDir.walkTopDown().filter { it.isFile }.any { String(it.readBytes(), Charsets.ISO_8859_1).contains(text) }

    @Test
    fun notesAndPathsAreEncryptedOnDiskAndSurviveReopen() {
        val store = openStore()
        assertEquals(emptyList<MarkdownFileEntry>(), store.listFiles(null))
        assertFalse(files.encryptedDataExists())

        store.writeFile("journal/secret-plan.md", "# Plan\nMeet at the oak tree at dawn.")
        clock.advance(5_000L)
        store.writeFile("todo.md", "- Buy oats")

        assertTrue("lock recognises vault files as encrypted data", files.encryptedDataExists())
        assertFalse("virtual directory name never appears in clear on disk", diskContains("journal"))
        assertFalse("virtual file name never appears in clear on disk", diskContains("secret-plan"))
        assertFalse("note body never appears in clear on disk", diskContains("oak tree"))

        val onDiskNames = layout.notes.listFiles()!!.map { it.name }.sorted()
        assertEquals(listOf("note1-1.enc", "note1-2.enc"), onDiskNames)

        val reopened = openStore()
        assertEquals(
            listOf("journal/secret-plan.md", "todo.md"),
            reopened.listFiles(null).map { it.path },
        )
        assertEquals(
            listOf("journal/secret-plan.md"),
            reopened.listFiles("journal").map { it.path },
        )
        assertEquals("# Plan\nMeet at the oak tree at dawn.", reopened.readFile("journal/secret-plan.md"))
        assertEquals("- Buy oats", reopened.readFile("todo.md"))

        clock.advance(2_000L)
        reopened.writeFile("todo.md", "- Buy oats\n- Sharpen plow")
        assertEquals("updating in place reuses the same encrypted note id", onDiskNames, layout.notes.listFiles()!!.map { it.name }.sorted())
        assertEquals("- Buy oats\n- Sharpen plow", openStore().readFile("todo.md"))

        assertTrue(reopened.deleteFile("journal/secret-plan.md"))
        assertFalse(reopened.deleteFile("journal/secret-plan.md"))
        assertNull(reopened.readFile("journal/secret-plan.md"))
        assertEquals(listOf("todo.md"), openStore().listFiles(null).map { it.path })

        assertTrue(DataReset.deleteAllData(files))
        assertFalse(files.encryptedDataExists())
        assertEquals(emptyList<MarkdownFileEntry>(), openStore().listFiles(null))
    }

    @Test
    fun missingOrCorruptIndexReconcilesAgainstEncryptedNoteFiles() {
        val store = openStore()
        store.writeFile("alpha.md", "Alpha text")
        clock.advance(1_000L)
        store.writeFile("beta.md", "Beta text")

        // Simulate an interrupted deletion where alpha's note file went first before the index updated.
        assertTrue(File(layout.notes, "note1-1.enc").delete())
        val afterInterruptedDelete = openStore()
        assertEquals(listOf("beta.md"), afterInterruptedDelete.listFiles(null).map { it.path })

        // Simulate a missing index where an orphan note file exists on disk.
        assertTrue(layout.noteIndex.delete())
        val adoptedFromMissingIndex = openStore()
        assertEquals(listOf("beta.md"), adoptedFromMissingIndex.listFiles(null).map { it.path })
        assertEquals("Beta text", adoptedFromMissingIndex.readFile("beta.md"))
        assertTrue(layout.noteIndex.exists())

        // Simulate a damaged index file: kept copy is preserved and notes are adopted cleanly.
        layout.noteIndex.writeBytes(byteArrayOf(9, 8, 7, 6))
        val adoptedFromCorruptIndex = openStore()
        assertEquals(listOf("beta.md"), adoptedFromCorruptIndex.listFiles(null).map { it.path })
        assertEquals("Beta text", adoptedFromCorruptIndex.readFile("beta.md"))
        val kept = layout.kept.listFiles()!!.map { it.name }
        assertTrue("corrupt index is backed up into kept/", kept.any { it.startsWith("note-index.") })
    }

    @Test
    fun pathValidationAndSizeQuotasAreEnforced() {
        val store = openStore()
        for (bad in listOf("", "../escape.md", "/abs.md", "notes.txt", ".hidden.md", "dir/.secret.md", "a/b/c/d/e/f/g.md")) {
            assertThrows(bad, IllegalArgumentException::class.java) {
                store.writeFile(bad, "x")
            }
        }
        val oversized = "a".repeat(MarkdownVault.MAX_FILE_BYTES + 1)
        assertThrows(IllegalArgumentException::class.java) {
            store.writeFile("big.md", oversized)
        }
    }

    @Test
    fun directoriesRenamesAndTarRoundTripStayEncryptedOnDisk() {
        val store = openStore()
        store.createDirectory("projects/poland")
        store.createNewFile("projects/poland/overview.md", "# Overview")
        store.createNewFile("scratch.md", "Draft")

        assertFalse("explicit directory name never appears in clear on disk", diskContains("poland"))

        val rootListing = store.browse(null)
        assertEquals(listOf("projects"), rootListing.subdirectories.map { it.name })
        assertEquals(1, rootListing.subdirectories.single().fileCount)
        assertEquals(listOf("scratch.md"), rootListing.files.map { it.name })

        store.renameFile("scratch.md", "projects/notes.md")
        assertNull(store.readFile("scratch.md"))
        assertEquals("Draft", store.readFile("projects/notes.md"))

        store.renameDirectory("projects", "archive")
        assertFalse(store.hasDirectory("projects"))
        assertEquals("# Overview", store.readFile("archive/poland/overview.md"))
        assertEquals("Draft", store.readFile("archive/notes.md"))

        val tarBytes = java.io.ByteArrayOutputStream().also { store.exportTar(it) }.toByteArray()
        assertTrue(store.deleteDirectory("archive"))
        assertEquals(0, store.browse(null).totalVaultFiles)

        val unpacked = us.theworkmans.proseplow.core.tools.MarkdownTar.read(java.io.ByteArrayInputStream(tarBytes))
        assertEquals(2, store.importArchive(unpacked))
        assertEquals("# Overview", openStore().readFile("archive/poland/overview.md"))
        assertEquals("Draft", openStore().readFile("archive/notes.md"))
    }

    @Test
    fun explicitVsImplicitDirectoriesPartialIndexBackupTamperDetectionAndAtomicImportQuota() {
        val store = openStore()
        store.createDirectory("explicit_empty")
        store.writeFile("explicit_empty/a.md", "In explicit")
        store.writeFile("implicit_only/b.md", "In implicit")

        // Moving files out keeps explicit folders in browse(), whereas implicit folders vanish once empty.
        store.renameFile("explicit_empty/a.md", "moved_a.md")
        store.renameFile("implicit_only/b.md", "moved_b.md")
        assertEquals(listOf("explicit_empty"), store.browse(null).subdirectories.map { it.name })
        assertEquals(0, store.browse(null).subdirectories.single().fileCount)

        // Cannot move a folder inside itself.
        assertThrows(IllegalArgumentException::class.java) {
            store.renameDirectory("explicit_empty", "explicit_empty/child")
        }

        // Atomic importArchive: exceeding MAX_FILES writes zero files and leaves existing vault untouched.
        val tooManyFiles = (1..MarkdownVault.MAX_FILES).map {
            us.theworkmans.proseplow.core.tools.MarkdownTar.ArchiveFile("bulk/f$it.md", "x")
        }
        assertThrows(IllegalArgumentException::class.java) {
            store.importArchive(
                us.theworkmans.proseplow.core.tools.MarkdownTar.UnpackedArchive(tooManyFiles, emptyList(), skippedEntries = 0),
            )
        }
        assertEquals(listOf("moved_a.md", "moved_b.md"), store.listFiles(null).map { it.path })

        // Partially damaged index JSON backs up a copy into kept/ while preserving valid files and valid directories.
        val currentIds = layout.notes.listFiles()!!.map { it.name.removeSuffix(".enc") }.sorted()
        val damagedIndexJson = """
            {"schemaVersion":1,
             "files":[
               {"id":"${currentIds[0]}","path":"moved_a.md","sizeBytes":11,"updatedAtMillis":10000},
               {"id":"","path":"broken.md","sizeBytes":-1,"updatedAtMillis":null}
             ],
             "directories":["explicit_empty", 42, ""]}
        """.trimIndent()
        layout.noteIndex.writeBytes(cipher.seal(DataLayout.NOTE_INDEX_PURPOSE, damagedIndexJson.toByteArray(Charsets.UTF_8)))

        val reopened = openStore()
        assertTrue("partially damaged index is backed up into kept/", layout.kept.listFiles()!!.any { it.name.startsWith("note-index.") })
        assertEquals(listOf("moved_a.md", "moved_b.md"), reopened.listFiles(null).map { it.path })
        assertTrue(reopened.hasDirectory("explicit_empty"))

        // Swapping two note envelopes on disk is caught by per-note AEAD purpose / header binding.
        val fileA = File(layout.notes, "${currentIds[0]}.enc")
        val fileB = File(layout.notes, "${currentIds[1]}.enc")
        val bytesA = fileA.readBytes()
        fileA.writeBytes(fileB.readBytes())
        fileB.writeBytes(bytesA)
        assertThrows( java.io.IOException::class.java ) {
            openStore().readFile("moved_a.md")
        }

        // Deleting all files and explicit folders removes note-index.enc so encryptedDataExists returns false (ignoring kept/).
        layout.kept.deleteRecursively()
        val clean = openStore()
        for (entry in clean.listFiles(null)) clean.deleteFile(entry.path)
        assertTrue(clean.deleteDirectory("explicit_empty"))
        assertFalse("empty vault removes note-index.enc", layout.noteIndex.exists())
        assertFalse(files.encryptedDataExists())
    }
}
