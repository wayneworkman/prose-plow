package us.theworkmans.proseplow.data

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import us.theworkmans.proseplow.core.chat.Clock
import us.theworkmans.proseplow.core.chat.IdSource
import us.theworkmans.proseplow.core.chat.RandomIds
import us.theworkmans.proseplow.core.tools.MarkdownDirectoryListing
import us.theworkmans.proseplow.core.tools.MarkdownFileEntry
import us.theworkmans.proseplow.core.tools.MarkdownFolderEntry
import us.theworkmans.proseplow.core.tools.MarkdownPath
import us.theworkmans.proseplow.core.tools.MarkdownTar
import us.theworkmans.proseplow.core.tools.MarkdownVault
import us.theworkmans.proseplow.security.KeyDestroyedException
import java.io.IOException
import java.io.OutputStream

/**
 * The shared encrypted Markdown file vault (`notes/<id>.enc` + `note-index.enc`), implementing
 * [MarkdownVault] on top of [SealedDirectory] and [SealedFile].
 *
 * Neither file contents nor `.md` paths and subdirectory names appear in the clear on disk: every
 * file on disk is named by a random identifier (`<id>.enc`), sealed for `note:<id>`, while the
 * mapping between paths and ids (plus any empty subdirectories created in the file explorer) lives
 * inside `note-index.enc` (sealed for `note-index`) and inside each note's own encrypted envelope
 * so that [open] can reconcile an interrupted write or deletion in the same way
 * [SessionStore.open] reconciles chats:
 * - A note's own `<id>.enc` file is written first and `note-index.enc` afterwards; an unindexed
 *   file on disk is adopted at [open].
 * - A note is deleted by deleting its `<id>.enc` file first and updating `note-index.enc`
 *   afterwards; an index entry without a file on disk is dropped at [open].
 *
 * Unlike chats, Markdown notes are durable workspace files and do not expire with message age;
 * they are deleted when the user or a tool call deletes them, or when the app's data is reset.
 */
class MarkdownFileStore private constructor(
    private val notes: SealedDirectory,
    private val indexFile: SealedFile,
    private val clock: Clock,
    private val ids: IdSource,
    initialEntries: List<IndexEntry>,
    initialDirectories: List<String>,
) : MarkdownVault {

    @Serializable
    private data class StoredIndex(
        val schemaVersion: Int = SCHEMA_VERSION,
        val files: List<IndexEntry> = emptyList(),
        val directories: List<String> = emptyList(),
    )

    @Serializable
    private data class IndexEntry(
        val id: String,
        val path: String,
        val sizeBytes: Int,
        val updatedAtMillis: Long,
    )

    @Serializable
    private data class StoredNote(
        val schemaVersion: Int = SCHEMA_VERSION,
        val id: String,
        val path: String,
        val updatedAtMillis: Long,
        val content: String,
    )

    private val byPath = LinkedHashMap<String, IndexEntry>().apply {
        for (entry in initialEntries.sortedBy { it.path }) {
            put(entry.path, entry)
        }
    }

    private val explicitDirectories = LinkedHashSet<String>().apply {
        for (dir in initialDirectories.sorted()) {
            add(dir)
        }
    }

    private val _changes = MutableStateFlow(0L)

    /** Increments whenever any file or directory in the vault changes. */
    val changes: StateFlow<Long> = _changes.asStateFlow()

    @Synchronized
    override fun listFiles(directory: String?): List<MarkdownFileEntry> {
        val filter = MarkdownPath.normalizeFilterPath(directory).getOrThrow()
        return byPath.values
            .filter { filter == null || it.path == filter || it.path.startsWith("$filter/") }
            .sortedBy { it.path }
            .map { MarkdownFileEntry(it.path, it.sizeBytes, it.updatedAtMillis) }
    }

    /**
     * Returns an atomic snapshot of the immediate subdirectories and `.md` files inside
     * [directory] (`null` for the root of the vault).
     */
    @Synchronized
    fun browse(directory: String? = null): MarkdownDirectoryListing {
        val current = if (directory.isNullOrBlank()) null else MarkdownPath.normalizeDirectory(directory).getOrThrow()
        val prefix = if (current == null) "" else "$current/"
        val childDirs = LinkedHashMap<String, Int>()

        for (dir in explicitDirectories) {
            if (current == null) {
                val child = dir.substringBefore('/')
                childDirs.putIfAbsent(child, 0)
            } else if (dir.startsWith(prefix)) {
                val rest = dir.removePrefix(prefix)
                if (rest.isNotEmpty()) {
                    val child = "$current/${rest.substringBefore('/')}"
                    childDirs.putIfAbsent(child, 0)
                }
            }
        }

        val directFiles = ArrayList<MarkdownFileEntry>()
        for (entry in byPath.values) {
            if (current == null) {
                val slash = entry.path.indexOf('/')
                if (slash < 0) {
                    directFiles += MarkdownFileEntry(entry.path, entry.sizeBytes, entry.updatedAtMillis)
                } else {
                    val child = entry.path.substring(0, slash)
                    childDirs[child] = (childDirs[child] ?: 0) + 1
                }
            } else if (entry.path.startsWith(prefix)) {
                val rest = entry.path.removePrefix(prefix)
                val slash = rest.indexOf('/')
                if (slash < 0) {
                    directFiles += MarkdownFileEntry(entry.path, entry.sizeBytes, entry.updatedAtMillis)
                } else {
                    val child = "$current/${rest.substring(0, slash)}"
                    childDirs[child] = (childDirs[child] ?: 0) + 1
                }
            }
        }

        val folders = childDirs.entries
            .sortedBy { it.key }
            .map { MarkdownFolderEntry(path = it.key, fileCount = it.value) }
        val sortedFiles = directFiles.sortedBy { it.path }
        val totalBytes = byPath.values.sumOf { it.sizeBytes.toLong() }
        return MarkdownDirectoryListing(
            directory = current,
            subdirectories = folders,
            files = sortedFiles,
            totalVaultFiles = byPath.size,
            totalVaultBytes = totalBytes,
            hasAnyContent = byPath.isNotEmpty() || explicitDirectories.isNotEmpty(),
        )
    }

    @Synchronized
    fun hasDirectory(path: String): Boolean {
        val norm = MarkdownPath.normalizeDirectory(path).getOrNull() ?: return false
        return norm in explicitDirectories ||
            explicitDirectories.any { it.startsWith("$norm/") } ||
            byPath.keys.any { it.startsWith("$norm/") }
    }

    @Synchronized
    @Throws(IOException::class)
    override fun readFile(path: String): String? {
        val normalized = MarkdownPath.normalizeFile(path).getOrThrow()
        val entry = byPath[normalized] ?: return null
        return readEntryContent(entry, normalized)
    }

    @Synchronized
    @Throws(IOException::class)
    override fun writeFile(path: String, content: String) {
        val normalized = MarkdownPath.normalizeFile(path).getOrThrow()
        writeInternal(normalized, content, allowOverwrite = true, persistIndex = true)
    }

    /** Creates [path] with [content], failing if a file already exists at [path]. */
    @Synchronized
    @Throws(IOException::class)
    fun createNewFile(path: String, content: String = ""): String {
        val normalized = MarkdownPath.normalizeFile(path).getOrThrow()
        require(normalized !in byPath) { "A file named '$normalized' already exists." }
        writeInternal(normalized, content, allowOverwrite = false, persistIndex = true)
        return normalized
    }

    /** Creates an empty subdirectory [path] inside the vault. */
    @Synchronized
    @Throws(IOException::class)
    fun createDirectory(path: String): String {
        val normalized = MarkdownPath.normalizeDirectory(path).getOrThrow()
        require(!hasDirectory(normalized)) { "A folder named '$normalized' already exists." }
        if (explicitDirectories.size >= MAX_EXPLICIT_DIRECTORIES) {
            throw IllegalArgumentException("Maximum number of folders reached.")
        }
        explicitDirectories += normalized
        saveIndex()
        notifyChanged()
        return normalized
    }

    /** Renames or moves a single `.md` file from [fromPath] to [toPath] without overwriting. */
    @Synchronized
    @Throws(IOException::class)
    fun renameFile(fromPath: String, toPath: String): String {
        val src = MarkdownPath.normalizeFile(fromPath).getOrThrow()
        val dst = MarkdownPath.normalizeFile(toPath).getOrThrow()
        val existing = byPath[src] ?: throw IllegalArgumentException("File '$src' was not found.")
        if (src == dst) return dst
        require(dst !in byPath) { "A file named '$dst' already exists." }

        val content = readEntryContent(existing, src) ?: throw IOException("File '$src' could not be read.")
        val now = clock.nowMillis()
        writeSealedNote(existing.id, dst, now, content, hadExistingFile = true)
        byPath.remove(src)
        byPath[dst] = existing.copy(path = dst, updatedAtMillis = now)
        val parent = src.substringBeforeLast('/', missingDelimiterValue = "")
        if (parent.isNotEmpty()) retainExplicitParentIfNeeded(parent)
        saveIndex()
        notifyChanged()
        return dst
    }

    /** Renames or moves a directory [fromDirectory] and everything inside it to [toDirectory]. */
    @Synchronized
    @Throws(IOException::class)
    fun renameDirectory(fromDirectory: String, toDirectory: String): String {
        val src = MarkdownPath.normalizeDirectory(fromDirectory).getOrThrow()
        val dst = MarkdownPath.normalizeDirectory(toDirectory).getOrThrow()
        require(hasDirectory(src)) { "Folder '$src' was not found." }
        if (src == dst) return dst
        require(!dst.startsWith("$src/")) { "Cannot move a folder inside itself." }
        require(!hasDirectory(dst)) { "A folder named '$dst' already exists." }

        val movingFiles = byPath.values.filter { it.path.startsWith("$src/") }
        val movingExplicitDirs = explicitDirectories.filter { it == src || it.startsWith("$src/") }

        val plannedFiles = movingFiles.map { entry ->
            val targetPath = "$dst/" + entry.path.removePrefix("$src/")
            val normTarget = MarkdownPath.normalizeFile(targetPath).getOrThrow()
            require(normTarget !in byPath || normTarget.startsWith("$src/")) {
                "A file named '$normTarget' already exists."
            }
            val content = readEntryContent(entry, entry.path)
                ?: throw IOException("File '${entry.path}' could not be read.")
            Triple(entry, normTarget, content)
        }
        val plannedDirs = movingExplicitDirs.map { dir ->
            val targetDir = if (dir == src) dst else "$dst/" + dir.removePrefix("$src/")
            MarkdownPath.normalizeDirectory(targetDir).getOrThrow()
        }

        val now = clock.nowMillis()
        for ((entry, normTarget, content) in plannedFiles) {
            writeSealedNote(entry.id, normTarget, now, content, hadExistingFile = true)
            byPath.remove(entry.path)
            byPath[normTarget] = entry.copy(path = normTarget, updatedAtMillis = now)
        }
        explicitDirectories.removeAll(movingExplicitDirs.toSet())
        explicitDirectories.addAll(plannedDirs)
        if (plannedFiles.isEmpty() && dst !in explicitDirectories) {
            explicitDirectories += dst
        }
        saveIndex()
        notifyChanged()
        return dst
    }

    @Synchronized
    @Throws(IOException::class)
    override fun deleteFile(path: String): Boolean {
        val normalized = MarkdownPath.normalizeFile(path).getOrThrow()
        val existing = byPath[normalized] ?: return false
        notes.file(existing.id).delete()
        byPath.remove(normalized)
        saveIndex()
        notifyChanged()
        return true
    }

    /** Deletes [directory] and every `.md` file and subfolder under it. */
    @Synchronized
    @Throws(IOException::class)
    fun deleteDirectory(directory: String): Boolean {
        val norm = MarkdownPath.normalizeDirectory(directory).getOrThrow()
        val filesToDelete = byPath.values.filter { it.path.startsWith("$norm/") }
        val dirsToDelete = explicitDirectories.filter { it == norm || it.startsWith("$norm/") }
        if (filesToDelete.isEmpty() && dirsToDelete.isEmpty()) return false

        for (entry in filesToDelete) {
            notes.file(entry.id).delete()
            byPath.remove(entry.path)
        }
        explicitDirectories.removeAll(dirsToDelete.toSet())
        saveIndex()
        notifyChanged()
        return true
    }

    /**
     * Imports unpacked `.md` files and directories into the vault atomically after validating
     * combined file-count and total-byte limits. Returns the number of `.md` files written.
     */
    @Synchronized
    @Throws(IOException::class)
    fun importArchive(unpacked: MarkdownTar.UnpackedArchive): Int {
        val prepared = unpacked.files.map { file ->
            val norm = MarkdownPath.normalizeFile(file.path).getOrThrow()
            val utf8 = file.content.toByteArray(Charsets.UTF_8)
            val bytes = utf8.size
            utf8.fill(0)
            require(bytes <= MarkdownVault.MAX_FILE_BYTES) {
                "'$norm' exceeds maximum size of ${MarkdownVault.MAX_FILE_BYTES} bytes."
            }
            Triple(norm, file.content, bytes)
        }
        val normDirs = unpacked.directories.map { MarkdownPath.normalizeDirectory(it).getOrThrow() }

        val finalPaths = HashSet(byPath.keys)
        for ((norm, _, _) in prepared) finalPaths += norm
        require(finalPaths.size <= MarkdownVault.MAX_FILES) {
            "Import exceeds the vault limit of ${MarkdownVault.MAX_FILES} Markdown files."
        }

        val incomingByPath = prepared.associate { (norm, _, bytes) -> norm to bytes }
        var mergedBytes = 0L
        for (entry in byPath.values) {
            if (entry.path !in incomingByPath) mergedBytes += entry.sizeBytes.toLong()
        }
        for (bytes in incomingByPath.values) mergedBytes += bytes.toLong()
        require(mergedBytes <= MarkdownVault.MAX_TOTAL_BYTES) {
            "Import exceeds the vault storage limit of ${MarkdownVault.MAX_TOTAL_BYTES / (1024 * 1024)} MiB."
        }

        if (explicitDirectories.size + normDirs.count { it !in explicitDirectories } > MAX_EXPLICIT_DIRECTORIES) {
            throw IllegalArgumentException("Maximum number of folders reached.")
        }

        val now = clock.nowMillis()
        for ((norm, content, bytes) in prepared) {
            val existing = byPath[norm]
            val id = existing?.id ?: newUniqueId()
            writeSealedNote(id, norm, now, content, hadExistingFile = existing != null)
            byPath[norm] = IndexEntry(id = id, path = norm, sizeBytes = bytes, updatedAtMillis = now)
        }
        explicitDirectories.addAll(normDirs)
        if (prepared.isNotEmpty() || normDirs.isNotEmpty()) {
            saveIndex()
            notifyChanged()
        }
        return prepared.size
    }

    /** Exports every `.md` file and explicit folder in the vault as a POSIX `.tar` archive. */
    @Synchronized
    @Throws(IOException::class)
    fun exportTar(out: OutputStream) {
        val files = byPath.values.sortedBy { it.path }.map { entry ->
            val content = readEntryContent(entry, entry.path)
                ?: throw IOException("Stored note '${entry.path}' could not be read.")
            MarkdownTar.ArchiveFile(
                path = entry.path,
                content = content,
                updatedAtMillis = entry.updatedAtMillis,
            )
        }
        MarkdownTar.write(files, explicitDirectories.sorted(), out)
    }

    private fun retainExplicitParentIfNeeded(parent: String) {
        // Explicit directories stay in explicitDirectories automatically; implicit ones disappear when empty.
        if (parent in explicitDirectories) return
    }

    @Throws(IOException::class)
    private fun readEntryContent(entry: IndexEntry, expectedPath: String): String? {
        val sealed = notes.file(entry.id)
        val plaintext = when (val read = sealed.read()) {
            SealedRead.Missing -> {
                byPath.remove(expectedPath)
                saveIndex()
                notifyChanged()
                return null
            }
            SealedRead.Undecryptable -> throw IOException("Stored note could not be decrypted.")
            is SealedRead.Opened -> read.plaintext
        }
        val stored = try {
            decodeNote(plaintext.toString(Charsets.UTF_8))
        } finally {
            plaintext.fill(0)
        } ?: throw IOException("Stored note could not be decoded.")
        if (stored.id != entry.id || stored.path != expectedPath) {
            throw IOException("Stored note header did not match its index entry.")
        }
        sealed.contentUnderstood()
        return stored.content
    }

    @Throws(IOException::class)
    private fun writeInternal(normalized: String, content: String, allowOverwrite: Boolean, persistIndex: Boolean) {
        val contentUtf8 = content.toByteArray(Charsets.UTF_8)
        val sizeBytes = contentUtf8.size
        contentUtf8.fill(0)
        require(sizeBytes <= MarkdownVault.MAX_FILE_BYTES) {
            "File exceeds maximum size of ${MarkdownVault.MAX_FILE_BYTES} bytes."
        }
        val existing = byPath[normalized]
        if (!allowOverwrite && existing != null) {
            throw IllegalArgumentException("A file named '$normalized' already exists.")
        }
        if (existing == null && byPath.size >= MarkdownVault.MAX_FILES) {
            throw IllegalArgumentException("Vault limit of ${MarkdownVault.MAX_FILES} Markdown files reached; delete unused files first.")
        }
        val otherBytes = byPath.values.sumOf { if (it.path == normalized) 0L else it.sizeBytes.toLong() }
        if (otherBytes + sizeBytes > MarkdownVault.MAX_TOTAL_BYTES) {
            throw IllegalArgumentException("Vault storage limit of ${MarkdownVault.MAX_TOTAL_BYTES} bytes reached; shorten or delete files first.")
        }

        val id = existing?.id ?: newUniqueId()
        val now = clock.nowMillis()
        writeSealedNote(id, normalized, now, content, hadExistingFile = existing != null)
        byPath[normalized] = IndexEntry(id = id, path = normalized, sizeBytes = sizeBytes, updatedAtMillis = now)
        if (persistIndex) {
            saveIndex()
            notifyChanged()
        }
    }

    @Throws(IOException::class)
    private fun writeSealedNote(id: String, path: String, updatedAtMillis: Long, content: String, hadExistingFile: Boolean) {
        val note = StoredNote(id = id, path = path, updatedAtMillis = updatedAtMillis, content = content)
        val encoded = writer.encodeToString(StoredNote.serializer(), note).toByteArray(Charsets.UTF_8)
        try {
            val file = notes.file(id)
            if (hadExistingFile) file.contentUnderstood()
            file.write(encoded)
        } finally {
            encoded.fill(0)
        }
    }

    private fun notifyChanged() {
        _changes.value += 1L
    }

    private fun newUniqueId(): String {
        val used = byPath.values.mapTo(HashSet()) { it.id }
        while (true) {
            val candidate = ids.newId()
            if (SealedDirectory.isValidId(candidate) && candidate !in used) return candidate
        }
    }

    @Throws(IOException::class)
    private fun saveIndex() {
        if (byPath.isEmpty() && explicitDirectories.isEmpty()) {
            if (indexFile.file.exists()) {
                indexFile.delete()
            }
            return
        }
        val snapshot = StoredIndex(
            files = byPath.values.sortedBy { it.path },
            directories = explicitDirectories.sorted(),
        )
        val bytes = writer.encodeToString(StoredIndex.serializer(), snapshot).toByteArray(Charsets.UTF_8)
        try {
            indexFile.write(bytes)
        } finally {
            bytes.fill(0)
        }
    }

    companion object {
        const val SCHEMA_VERSION: Int = 1
        private const val MAX_EXPLICIT_DIRECTORIES: Int = 250

        private val writer = Json { encodeDefaults = true }
        private val reader = Json { ignoreUnknownKeys = true }

        /**
         * Opens the vault, sweeping unfinished temporary files and reconciling `note-index.enc`
         * against the `<id>.enc` files actually on disk.
         */
        @Throws(IOException::class)
        fun open(
            notes: SealedDirectory,
            indexFile: SealedFile,
            clock: Clock,
            ids: IdSource = RandomIds,
        ): MarkdownFileStore {
            notes.sweepTemporaryFiles()
            val onDisk = notes.ids()
            val stored = readIndex(indexFile)
            val kept = LinkedHashMap<String, IndexEntry>()
            val seenIds = HashSet<String>()

            for (entry in stored?.entries.orEmpty()) {
                if (entry.id !in onDisk || !SealedDirectory.isValidId(entry.id)) continue
                val norm = MarkdownPath.normalizeFile(entry.path).getOrNull() ?: continue
                if (norm !in kept && seenIds.add(entry.id)) {
                    kept[norm] = entry.copy(path = norm)
                }
            }

            val keptDirs = stored?.directories.orEmpty()
                .mapNotNull { MarkdownPath.normalizeDirectory(it).getOrNull() }
                .distinct()

            var changed = stored == null && onDisk.isNotEmpty()
            if (stored != null && (kept.size != stored.entries.size || keptDirs.size != stored.directories.size)) {
                changed = true
            }

            for (orphanId in (onDisk - seenIds).sorted()) {
                val adopted = adoptNote(notes.file(orphanId), orphanId) ?: continue
                val prev = kept[adopted.path]
                if (prev == null || adopted.updatedAtMillis >= prev.updatedAtMillis) {
                    kept[adopted.path] = adopted
                    changed = true
                }
            }

            val store = MarkdownFileStore(notes, indexFile, clock, ids, kept.values.toList(), keptDirs)
            if (changed) {
                store.saveIndex()
            }
            return store
        }

        @Throws(IOException::class)
        private fun readIndex(indexFile: SealedFile): ParsedIndex? {
            val plaintext = when (val read = indexFile.read()) {
                SealedRead.Missing -> return ParsedIndex(emptyList(), emptyList(), complete = true)
                SealedRead.Undecryptable -> return null
                is SealedRead.Opened -> read.plaintext
            }
            val parsed = try {
                decodeIndex(plaintext.toString(Charsets.UTF_8))
            } finally {
                plaintext.fill(0)
            } ?: return null
            if (parsed.complete) {
                indexFile.contentUnderstood()
            } else {
                try {
                    indexFile.keepCopy()
                } catch (e: KeyDestroyedException) {
                    throw e
                } catch (_: IOException) {
                    // Left not understood so any future overwrite keeps a copy first.
                }
            }
            return parsed
        }

        @Throws(IOException::class)
        private fun adoptNote(file: SealedFile, expectedId: String): IndexEntry? {
            val plaintext = when (val read = file.read()) {
                SealedRead.Missing, SealedRead.Undecryptable -> return null
                is SealedRead.Opened -> read.plaintext
            }
            val stored = try {
                decodeNote(plaintext.toString(Charsets.UTF_8))
            } finally {
                plaintext.fill(0)
            } ?: return null
            if (stored.id != expectedId) return null
            val norm = MarkdownPath.normalizeFile(stored.path).getOrNull() ?: return null
            file.contentUnderstood()
            val utf8 = stored.content.toByteArray(Charsets.UTF_8)
            val size = utf8.size
            utf8.fill(0)
            return IndexEntry(id = expectedId, path = norm, sizeBytes = size, updatedAtMillis = stored.updatedAtMillis)
        }

        private class ParsedIndex(
            val entries: List<IndexEntry>,
            val directories: List<String>,
            val complete: Boolean,
        )

        private fun decodeIndex(text: String): ParsedIndex? {
            val root = try {
                reader.parseToJsonElement(text) as? JsonObject
            } catch (_: IllegalArgumentException) {
                null
            } ?: return null
            val version = (root["schemaVersion"] as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull ?: return null
            if (version < 1) return null

            var skipped = 0
            val entries = ArrayList<IndexEntry>()
            val array = root["files"] as? JsonArray
            if (array != null) {
                for (el in array) {
                    val obj = el as? JsonObject
                    val id = (obj?.get("id") as? JsonPrimitive)?.takeIf { it.isString }?.content
                    val path = (obj?.get("path") as? JsonPrimitive)?.takeIf { it.isString }?.content
                    val size = (obj?.get("sizeBytes") as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull
                    val updated = (obj?.get("updatedAtMillis") as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull
                    if (id.isNullOrEmpty() || path.isNullOrEmpty() || size == null || size < 0 || updated == null) {
                        skipped++
                    } else {
                        entries += IndexEntry(id, path, size, updated)
                    }
                }
            }

            val directories = ArrayList<String>()
            val dirArray = root["directories"] as? JsonArray
            if (dirArray != null) {
                for (el in dirArray) {
                    val dir = (el as? JsonPrimitive)?.takeIf { it.isString }?.content
                    if (dir.isNullOrEmpty()) {
                        skipped++
                    } else {
                        directories += dir
                    }
                }
            }

            return ParsedIndex(entries, directories, complete = skipped == 0 && version <= SCHEMA_VERSION)
        }

        private fun decodeNote(text: String): StoredNote? = try {
            reader.decodeFromString(StoredNote.serializer(), text)
        } catch (_: IllegalArgumentException) {
            null
        }
    }
}
