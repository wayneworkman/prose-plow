package us.theworkmans.proseplow.core.tools

import java.io.IOException
import java.text.Normalizer

/**
 * Metadata of one encrypted `.md` file stored in the shared [MarkdownVault].
 *
 * @property path normalised relative path inside the vault (always ending in `.md`, using `/`).
 * @property sizeBytes UTF-8 byte length of the plaintext Markdown content.
 * @property updatedAtMillis trusted timestamp of the latest write.
 */
data class MarkdownFileEntry(
    val path: String,
    val sizeBytes: Int,
    val updatedAtMillis: Long,
) {
    /** File name without its parent directory prefix. */
    val name: String get() = path.substringAfterLast('/')
}

/**
 * One immediate subdirectory inside a browsed directory of the Markdown vault.
 *
 * @property path normalised relative directory path (no leading or trailing `/`).
 * @property fileCount number of `.md` files anywhere under [path].
 */
data class MarkdownFolderEntry(
    val path: String,
    val fileCount: Int,
) {
    /** Folder name without its parent directory prefix. */
    val name: String get() = path.substringAfterLast('/')
}

/**
 * Snapshot of one directory level inside the Markdown vault for the file explorer UI.
 */
data class MarkdownDirectoryListing(
    val directory: String?,
    val subdirectories: List<MarkdownFolderEntry>,
    val files: List<MarkdownFileEntry>,
    val totalVaultFiles: Int,
    val totalVaultBytes: Long,
    val hasAnyContent: Boolean,
)

/**
 * Storage seam for the shared encrypted Markdown file workspace. Implementations keep both file
 * contents and file paths encrypted on disk; this interface deals only in validated relative
 * paths and UTF-8 text.
 */
interface MarkdownVault {

    /** All stored `.md` files whose path lies under [directory] (all files when null), sorted by path. */
    @Throws(IOException::class)
    fun listFiles(directory: String? = null): List<MarkdownFileEntry>

    /** The UTF-8 text of [path], or null when no such file exists. */
    @Throws(IOException::class)
    fun readFile(path: String): String?

    /** Creates or replaces [path] with [content], enforcing file-count and size limits. */
    @Throws(IOException::class)
    fun writeFile(path: String, content: String)

    /** Deletes [path]; returns true when the file existed. */
    @Throws(IOException::class)
    fun deleteFile(path: String): Boolean

    companion object {
        /** Maximum UTF-8 size of a single `.md` file: 512 KiB. */
        const val MAX_FILE_BYTES: Int = 512 * 1024

        /** Maximum number of `.md` files in the shared vault. */
        const val MAX_FILES: Int = 500

        /** Maximum combined UTF-8 size across all `.md` files in the vault: 32 MiB. */
        const val MAX_TOTAL_BYTES: Long = 32L * 1024L * 1024L
    }
}

/**
 * Validates and normalises relative paths inside the Markdown vault so that a model can organise
 * files freely in subdirectories without escaping the vault or creating ambiguous names.
 */
object MarkdownPath {

    const val MAX_PATH_LENGTH: Int = 200
    const val MAX_DEPTH: Int = 6

    private val INVALID_CHARS = setOf('\\', ':', '*', '?', '"', '<', '>', '|')

    /**
     * Normalises [raw] as a `.md` file path, or returns an error message explaining why it was
     * rejected. Leading `./` is stripped; leading `/`, `..` segments, empty segments, backslashes,
     * control characters and non-`.md` extensions are rejected. An uppercase `.MD` suffix is
     * normalised to `.md`.
     */
    fun normalizeFile(raw: String): Result<String> {
        val cleaned = normalizeCommon(raw)
            .getOrElse { return Result.failure(it) }
        if (cleaned.isEmpty()) {
            return Result.failure(IllegalArgumentException("Path must not be empty."))
        }
        val withLowerExt = if (cleaned.length > 3 && cleaned.endsWith(".md", ignoreCase = true) && !cleaned.endsWith(".md")) {
            cleaned.dropLast(3) + ".md"
        } else {
            cleaned
        }
        if (!withLowerExt.endsWith(".md") || withLowerExt.substringAfterLast('/').length <= 3) {
            return Result.failure(IllegalArgumentException("File path must end with .md (for example, notes.md or folder/notes.md)."))
        }
        return Result.success(withLowerExt)
    }

    /**
     * Normalises [raw] as a relative subdirectory path inside the vault. Rejects empty paths,
     * `.md` suffixes, and depths that would leave no room for a file inside the folder.
     */
    fun normalizeDirectory(raw: String): Result<String> {
        val cleaned = normalizeCommon(raw.trim().trimEnd('/'))
            .getOrElse { return Result.failure(it) }
        if (cleaned.isEmpty()) {
            return Result.failure(IllegalArgumentException("Folder name must not be empty."))
        }
        if (cleaned.endsWith(".md", ignoreCase = true)) {
            return Result.failure(IllegalArgumentException("Folder name must not end with .md."))
        }
        if (cleaned.split('/').size >= MAX_DEPTH) {
            return Result.failure(IllegalArgumentException("Folder path exceeds maximum directory depth of ${MAX_DEPTH - 1}."))
        }
        return Result.success(cleaned)
    }

    /**
     * Normalises [raw] as an optional directory prefix or `.md` file path for `list_files` and
     * `grep_files`. Blank or `.` means the root of the vault (`null`).
     */
    fun normalizeFilterPath(raw: String?): Result<String?> {
        if (raw == null) return Result.success(null)
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed == "." || trimmed == "./") return Result.success(null)
        val cleaned = normalizeCommon(trimmed.trimEnd('/'))
            .getOrElse { return Result.failure(it) }
        return Result.success(cleaned.ifEmpty { null })
    }

    private fun normalizeCommon(raw: String): Result<String> {
        val nfc = Normalizer.normalize(raw.trim(), Normalizer.Form.NFC)
        val stripped = if (nfc.startsWith("./")) nfc.removePrefix("./") else nfc
        if (stripped.length > MAX_PATH_LENGTH) {
            return Result.failure(IllegalArgumentException("Path exceeds $MAX_PATH_LENGTH characters."))
        }
        if (stripped.startsWith("/")) {
            return Result.failure(IllegalArgumentException("Path must be relative and must not start with '/'."))
        }
        for (ch in stripped) {
            if (ch.code < 32 || ch.code == 127 || ch in INVALID_CHARS) {
                return Result.failure(IllegalArgumentException("Path contains an invalid character."))
            }
        }
        if (stripped.isEmpty()) return Result.success("")
        val segments = stripped.split('/')
        if (segments.size > MAX_DEPTH) {
            return Result.failure(IllegalArgumentException("Path exceeds maximum directory depth of $MAX_DEPTH."))
        }
        for (segment in segments) {
            if (segment.isEmpty() || segment.startsWith(".")) {
                return Result.failure(IllegalArgumentException("Path must not contain empty or dot-prefixed segments."))
            }
            if (segment.trim() != segment) {
                return Result.failure(IllegalArgumentException("Path segments must not begin or end with spaces."))
            }
        }
        return Result.success(segments.joinToString("/"))
    }
}

/**
 * Qwen CLI-style local Markdown file tools backed by a [MarkdownVault]: listing, regex/literal
 * searching, line-ranged reading, full writing, targeted string replacement and deletion.
 */
class MarkdownTools(internal val vault: MarkdownVault) {

    val definitions: List<ToolDefinition> = listOf(
        ToolDefinition(
            name = LIST_FILES,
            description = "List encrypted .md files in the workspace (optionally under a subdirectory), with sizes in bytes.",
            parameters = listOf(
                ToolParameter("path", "string", "Optional relative subdirectory to list (omit for all files).", required = false),
            ),
        ),
        ToolDefinition(
            name = GREP_FILES,
            description = "Search inside .md files for a regex or text pattern and return matching lines with file paths and line numbers.",
            parameters = listOf(
                ToolParameter("pattern", "string", "Regular expression or literal text to search for.", required = true),
                ToolParameter("path", "string", "Optional relative .md file or subdirectory to restrict the search to.", required = false),
                ToolParameter("case_sensitive", "boolean", "Whether matching is case-sensitive (default false).", required = false),
            ),
        ),
        ToolDefinition(
            name = READ_FILE,
            description = "Read a .md file with 1-based line numbers. Use offset and limit to read sections of large files efficiently.",
            parameters = listOf(
                ToolParameter("path", "string", "Relative path of the .md file to read.", required = true),
                ToolParameter("offset", "integer", "1-based starting line number (default 1).", required = false),
                ToolParameter("limit", "integer", "Maximum number of lines to return (default 200, max 500).", required = false),
            ),
        ),
        ToolDefinition(
            name = WRITE_FILE,
            description = "Create a new .md file or overwrite an existing .md file with Markdown content.",
            parameters = listOf(
                ToolParameter("path", "string", "Relative path ending in .md (subdirectories are created automatically).", required = true),
                ToolParameter("content", "string", "Full Markdown text to write.", required = true),
            ),
        ),
        ToolDefinition(
            name = EDIT_FILE,
            description = "Replace an exact text snippet inside an existing .md file without rewriting the whole file.",
            parameters = listOf(
                ToolParameter("path", "string", "Relative path of the .md file to edit.", required = true),
                ToolParameter("old_string", "string", "Exact existing text to replace.", required = true),
                ToolParameter("new_string", "string", "Replacement text.", required = true),
                ToolParameter("replace_all", "boolean", "Replace every occurrence instead of requiring a unique match (default false).", required = false),
            ),
        ),
        ToolDefinition(
            name = DELETE_FILE,
            description = "Delete an existing .md file from the workspace.",
            parameters = listOf(
                ToolParameter("path", "string", "Relative path of the .md file to delete.", required = true),
            ),
        ),
    )

    fun handles(name: String): Boolean = name in NAMES

    fun execute(call: ToolCall): ToolResult = try {
        when (call.name) {
            LIST_FILES -> listFiles(call.arguments)
            GREP_FILES -> grepFiles(call.arguments)
            READ_FILE -> readFile(call.arguments)
            WRITE_FILE -> writeFile(call.arguments)
            EDIT_FILE -> editFile(call.arguments)
            DELETE_FILE -> deleteFile(call.arguments)
            else -> ToolResult("Unknown file tool: ${call.name}", summary = call.name, isError = true)
        }
    } catch (e: IllegalArgumentException) {
        ToolResult("Error: ${e.message ?: "invalid arguments"}", summary = "${call.name} failed", isError = true)
    } catch (_: IOException) {
        ToolResult("Error: storage I/O failure while accessing Markdown files.", summary = "${call.name} failed", isError = true)
    }

    private fun listFiles(args: Map<String, String>): ToolResult {
        val filter = MarkdownPath.normalizeFilterPath(args["path"]).getOrElse {
            return ToolResult("Error: ${it.message}", summary = "list_files failed", isError = true)
        }
        val entries = vault.listFiles(filter)
        if (entries.isEmpty()) {
            val where = if (filter == null) "workspace" else "'$filter'"
            return ToolResult("No .md files in $where.", summary = "Listed Markdown files (0)")
        }
        val body = buildString {
            append("Files (${entries.size}):\n")
            for (entry in entries) {
                append("- ").append(entry.path).append(" (").append(entry.sizeBytes).append(" bytes)\n")
            }
        }.trimEnd()
        return ToolResult(body, summary = "Listed Markdown files (${entries.size})")
    }

    private fun grepFiles(args: Map<String, String>): ToolResult {
        val pattern = args["pattern"]?.takeIf { it.isNotEmpty() }
            ?: return ToolResult("Error: missing required parameter 'pattern'.", summary = "grep_files failed", isError = true)
        if (pattern.length > MAX_PATTERN_LENGTH) {
            return ToolResult("Error: pattern exceeds $MAX_PATTERN_LENGTH characters.", summary = "grep_files failed", isError = true)
        }
        val filter = MarkdownPath.normalizeFilterPath(args["path"]).getOrElse {
            return ToolResult("Error: ${it.message}", summary = "grep_files failed", isError = true)
        }
        val caseSensitive = args["case_sensitive"]?.trim()?.equals("true", ignoreCase = true) == true
        val regex = compileRegexOrLiteral(pattern, caseSensitive)

        val candidates = if (filter != null && filter.endsWith(".md")) {
            vault.listFiles(null).filter { it.path == filter }
        } else {
            vault.listFiles(filter)
        }
        if (candidates.isEmpty()) {
            return ToolResult("No matching .md files to search.", summary = "Searched Markdown files: $pattern")
        }

        val hits = ArrayList<String>()
        var totalHits = 0
        for (entry in candidates) {
            val content = vault.readFile(entry.path) ?: continue
            val lines = content.split('\n')
            for ((idx, rawLine) in lines.withIndex()) {
                val line = rawLine.trimEnd('\r')
                if (regex.containsMatchIn(line)) {
                    totalHits++
                    if (hits.size < MAX_GREP_HITS) {
                        val preview = if (line.length > MAX_LINE_CHARS) line.substring(0, MAX_LINE_CHARS) + "..." else line
                        hits += "${entry.path}:${idx + 1}: $preview"
                    }
                }
            }
        }
        if (totalHits == 0) {
            return ToolResult("No matches for '$pattern'.", summary = "Searched Markdown files: $pattern (0 matches)")
        }
        val body = buildString {
            for (hit in hits) append(hit).append('\n')
            if (totalHits > hits.size) {
                append("... (${totalHits - hits.size} more matches omitted; narrow 'pattern' or 'path')")
            }
        }.trimEnd()
        return ToolResult(body, summary = "Searched Markdown files: $pattern ($totalHits)")
    }

    private fun readFile(args: Map<String, String>): ToolResult {
        val path = MarkdownPath.normalizeFile(args["path"].orEmpty()).getOrElse {
            return ToolResult("Error: ${it.message}", summary = "read_file failed", isError = true)
        }
        val content = vault.readFile(path)
            ?: return ToolResult("Error: file '$path' does not exist.", summary = "Read $path (not found)", isError = true)
        val offset = (args["offset"]?.trim()?.toIntOrNull() ?: 1).coerceAtLeast(1)
        val limit = (args["limit"]?.trim()?.toIntOrNull() ?: DEFAULT_READ_LINES).coerceIn(1, MAX_READ_LINES)
        if (content.isEmpty()) {
            return ToolResult("File: $path (empty)", summary = "Read $path")
        }
        val lines = content.split('\n')
        val total = lines.size
        if (offset > total) {
            return ToolResult("File: $path has $total lines (requested offset $offset is past end of file).", summary = "Read $path")
        }
        val startIdx = offset - 1
        val endIdx = minOf(total, startIdx + limit)
        val body = buildString {
            append("File: $path (lines $offset-$endIdx of $total)\n")
            for (i in startIdx until endIdx) {
                val raw = lines[i].trimEnd('\r')
                val shown = if (raw.length > MAX_READ_LINE_CHARS) raw.substring(0, MAX_READ_LINE_CHARS) + "..." else raw
                append(i + 1).append(": ").append(shown).append('\n')
            }
            if (endIdx < total) {
                append("... (${total - endIdx} more lines; call read_file with offset=${endIdx + 1})")
            }
        }.trimEnd()
        return ToolResult(body, summary = "Read $path")
    }

    private fun writeFile(args: Map<String, String>): ToolResult {
        val path = MarkdownPath.normalizeFile(args["path"].orEmpty()).getOrElse {
            return ToolResult("Error: ${it.message}", summary = "write_file failed", isError = true)
        }
        val content = args["content"]
            ?: return ToolResult("Error: missing required parameter 'content'.", summary = "write_file failed", isError = true)
        val bytes = content.toByteArray(Charsets.UTF_8).size
        if (bytes > MarkdownVault.MAX_FILE_BYTES) {
            return ToolResult(
                "Error: content is $bytes bytes, exceeding the ${MarkdownVault.MAX_FILE_BYTES}-byte per-file limit.",
                summary = "write_file $path failed",
                isError = true,
            )
        }
        vault.writeFile(path, content)
        val lineCount = if (content.isEmpty()) 0 else content.count { it == '\n' } + 1
        return ToolResult("Wrote '$path' ($bytes bytes, $lineCount lines).", summary = "Wrote $path")
    }

    private fun editFile(args: Map<String, String>): ToolResult {
        val path = MarkdownPath.normalizeFile(args["path"].orEmpty()).getOrElse {
            return ToolResult("Error: ${it.message}", summary = "edit_file failed", isError = true)
        }
        val oldString = args["old_string"]
            ?: return ToolResult("Error: missing required parameter 'old_string'.", summary = "edit_file failed", isError = true)
        val newString = args["new_string"]
            ?: return ToolResult("Error: missing required parameter 'new_string'.", summary = "edit_file failed", isError = true)
        if (oldString.isEmpty()) {
            return ToolResult("Error: 'old_string' must not be empty.", summary = "edit_file $path failed", isError = true)
        }
        val existing = vault.readFile(path)
            ?: return ToolResult("Error: file '$path' does not exist.", summary = "Edited $path (not found)", isError = true)
        val occurrences = countOccurrences(existing, oldString)
        if (occurrences == 0) {
            return ToolResult(
                "Error: 'old_string' was not found in '$path'. Read the file first to check exact text and whitespace.",
                summary = "edit_file $path failed",
                isError = true,
            )
        }
        val replaceAll = args["replace_all"]?.trim()?.equals("true", ignoreCase = true) == true
        if (occurrences > 1 && !replaceAll) {
            return ToolResult(
                "Error: 'old_string' matched $occurrences places in '$path'. Include more surrounding context or set replace_all=true.",
                summary = "edit_file $path failed",
                isError = true,
            )
        }
        val updated = if (replaceAll) existing.replace(oldString, newString) else existing.replaceFirst(oldString, newString)
        val bytes = updated.toByteArray(Charsets.UTF_8).size
        if (bytes > MarkdownVault.MAX_FILE_BYTES) {
            return ToolResult(
                "Error: edited file is $bytes bytes, exceeding the ${MarkdownVault.MAX_FILE_BYTES}-byte per-file limit.",
                summary = "edit_file $path failed",
                isError = true,
            )
        }
        vault.writeFile(path, updated)
        val replaced = if (replaceAll) occurrences else 1
        return ToolResult("Updated '$path' ($replaced replacement${if (replaced == 1) "" else "s"}, $bytes bytes).", summary = "Edited $path")
    }

    private fun deleteFile(args: Map<String, String>): ToolResult {
        val path = MarkdownPath.normalizeFile(args["path"].orEmpty()).getOrElse {
            return ToolResult("Error: ${it.message}", summary = "delete_file failed", isError = true)
        }
        val deleted = vault.deleteFile(path)
        return if (deleted) {
            ToolResult("Deleted '$path'.", summary = "Deleted $path")
        } else {
            ToolResult("Error: file '$path' does not exist.", summary = "Delete $path (not found)", isError = true)
        }
    }

    private fun countOccurrences(text: String, target: String): Int {
        var count = 0
        var index = text.indexOf(target)
        while (index >= 0) {
            count++
            index = text.indexOf(target, index + target.length)
        }
        return count
    }

    private fun compileRegexOrLiteral(pattern: String, caseSensitive: Boolean): Regex {
        val options = if (caseSensitive) emptySet() else setOf(RegexOption.IGNORE_CASE)
        return try {
            Regex(pattern, options)
        } catch (_: IllegalArgumentException) {
            Regex(Regex.escape(pattern), options)
        }
    }

    companion object {
        const val LIST_FILES = "list_files"
        const val GREP_FILES = "grep_files"
        const val READ_FILE = "read_file"
        const val WRITE_FILE = "write_file"
        const val EDIT_FILE = "edit_file"
        const val DELETE_FILE = "delete_file"

        private val NAMES = setOf(LIST_FILES, GREP_FILES, READ_FILE, WRITE_FILE, EDIT_FILE, DELETE_FILE)

        private const val DEFAULT_READ_LINES = 200
        private const val MAX_READ_LINES = 500
        private const val MAX_READ_LINE_CHARS = 2_000
        private const val MAX_GREP_HITS = 50
        private const val MAX_LINE_CHARS = 200
        private const val MAX_PATTERN_LENGTH = 500
    }
}
