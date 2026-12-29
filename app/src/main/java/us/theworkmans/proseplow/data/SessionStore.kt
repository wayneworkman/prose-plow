package us.theworkmans.proseplow.data

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import us.theworkmans.proseplow.core.chat.ChatSearchQuery
import us.theworkmans.proseplow.core.chat.ChatSearchScanner
import us.theworkmans.proseplow.core.chat.ChatSearchScratch
import us.theworkmans.proseplow.core.chat.ChatSession
import us.theworkmans.proseplow.core.chat.MessageExpiry
import us.theworkmans.proseplow.core.chat.MessageLifetime
import us.theworkmans.proseplow.core.chat.PinnedChatLifetime
import us.theworkmans.proseplow.core.chat.SessionCodec
import us.theworkmans.proseplow.core.chat.SessionSummary
import us.theworkmans.proseplow.security.KeyDestroyedException
import us.theworkmans.proseplow.security.writeAtomically
import java.io.File
import java.io.IOException

/**
 * What the list of chats is drawn from without opening any of them: a summary of every stored
 * session, and which one was on screen last.
 *
 * It is a convenience, never the truth. The session files are the truth: [SessionStore.open]
 * corrects the index by them every time, so an index that is stale, missing or unreadable costs
 * nothing but the time to read the sessions once.
 *
 * @property activeId the session that was on screen last, or null when that was a chat with
 *   nothing in it yet.
 */
@Serializable
data class SessionIndex(val activeId: String? = null, val sessions: List<SessionSummary> = emptyList())

/**
 * The chat sessions on disk: one sealed file per session, and the sealed [SessionIndex] beside
 * them.
 *
 * What is kept in step with what, and in which order, so that a process that dies at any point
 * leaves something [open] can make sense of:
 * - A session is written to its own file first and listed in the index afterwards. A file the
 *   index does not list is therefore a chat whose listing did not make it, and [open] adopts it.
 * - A session is deleted by deleting its file. An index entry without a file is therefore a
 *   chat that was deleted, and [open] drops the entry.
 *
 * Nothing here ever replaces a file it could not read completely without keeping a copy
 * ([SealedFile]), and a session file that cannot be read at all is never written to: it stays as
 * it is until the user deletes that chat, or it expires by its date ([expire]).
 *
 * A session file is dated by its first (oldest) message: every [save] sets the file's
 * last-modified time to that message's date. That is what lets expired chats be deleted whole
 * while the app is locked, without the key (see [ExpiredFiles]).
 *
 * The model's saved memory of a chat ([MemoryStore]) never outlives a message it was made from.
 * Wherever this store removes or changes stored messages (an expiry, a [save] that says it does,
 * a deletion) the memory of that chat is deleted first ([memory]) and the chat is written
 * afterwards, so that a stop between the two leaves no memory rather than a memory of text that
 * is gone. A memory that cannot be deleted does not stop the chat's change: the checks of the
 * memory catch it before it could be used.
 *
 * All methods block; call them off the main thread.
 *
 * @param setFileDate sets a file's last-modified time and says whether that worked; replaced in
 *   the unit tests to make it fail.
 * @param memory deletes the saved memory of a chat, without the key.
 */
class SessionStore(
    private val sessions: SealedDirectory,
    private val indexFile: SealedFile,
    private val setFileDate: (File, Long) -> Boolean = File::setLastModified,
    private val memory: SavedMemoryDeletion = SavedMemoryDeletion.None,
    private val pinnedSessions: SealedDirectory? = null,
) {

    /**
     * What of a stored session could not be read, when some of it could.
     *
     * @property skippedMessages messages that were left out.
     * @property errorDropped the stored error was left out.
     * @property fromNewerVersion the file was written by a newer version of the app, which may
     *   have stored things this version does not know of.
     */
    data class Incomplete(val skippedMessages: Int, val errorDropped: Boolean, val fromNewerVersion: Boolean)

    /** What [load] found. */
    sealed interface Loaded {

        /**
         * The session, as it must look after a restart (a reply that was being written when the
         * process died is a stopped one).
         *
         * @property incomplete what was left out, or null when [session] is everything stored.
         *   A copy of the file as it was has then been kept, if that was possible; saving the
         *   session is refused until it is.
         */
        data class Readable(val session: ChatSession, val incomplete: Incomplete? = null) : Loaded

        /** The file is there but is not a session this app can read. It has not been touched. */
        data object Unreadable : Loaded

        /** There is no such session. */
        data object Missing : Loaded
    }

    /**
     * The index as [open] made it.
     *
     * @property stale the index on disk says something else (or is not there), so it should be
     *   written again.
     */
    data class Opened(val index: SessionIndex, val stale: Boolean)

    /**
     * Reads the index and corrects it by the session files that are really there; see the class
     * comment. Called once, when a session is opened and nothing else is using the files yet.
     *
     * A session that has to be adopted is read for its summary. One that cannot be read is
     * listed all the same, without a title, so that the user can see that it exists and delete
     * it.
     *
     * @throws IOException when the directory cannot be listed or a file cannot be read from the
     *   disk. Without knowing what is stored the app must not go on as if nothing were.
     */
    @Throws(IOException::class)
    fun open(): Opened {
        sessions.sweepTemporaryFiles()
        pinnedSessions?.sweepTemporaryFiles()
        val stored = readIndex()
        val unpinnedIds = sessions.ids().toMutableSet()
        val pinnedIds = pinnedSessions?.ids().orEmpty().toMutableSet()
        if (pinnedSessions != null) {
            val duplicates = (unpinnedIds intersect pinnedIds).sorted()
            for (id in duplicates) {
                val indexPinned = stored?.sessions?.firstOrNull { it.id == id }?.pinned
                val keepPinned = resolveDuplicate(id, pinnedSessions, indexPinned)
                if (keepPinned) {
                    sessions.removeMovedFile(id)
                    unpinnedIds -= id
                } else {
                    pinnedSessions.removeMovedFile(id)
                    pinnedIds -= id
                }
            }
        }
        val onDisk = unpinnedIds + pinnedIds
        val listed = stored?.sessions.orEmpty()
            .filter { it.id in onDisk }
            .distinctBy { it.id }
            .map { summary ->
                if (pinnedSessions == null) {
                    summary
                } else {
                    val inPinned = summary.id in pinnedIds
                    if (summary.pinned == inPinned) summary else summary.copy(pinned = inPinned)
                }
            }
        val known = listed.mapTo(HashSet()) { it.id }
        val adopted = (onDisk - known).sorted().map { id -> summaryOf(id, inPinned = id in pinnedIds) }
        val index = SessionIndex(activeId = stored?.activeId?.takeIf { it in onDisk }, sessions = listed + adopted)
        // Nothing stored and nothing to list is not stale: a first start writes no file for it.
        return Opened(index, stale = index != (stored ?: SessionIndex()))
    }

    /**
     * Resolves an interrupted pin/unpin move that left `<id>.enc` in both [sessions] and
     * [pinnedDir], returning true when the copy in [pinnedDir] is kept and false when the copy in
     * [sessions] is kept. Any unread content or differing readable content (such as an unsent
     * draft or model switch with the same `updatedAtMillis`) on the losing side is preserved in
     * `kept/` before the caller removes the duplicate file.
     */
    @Throws(IOException::class)
    private fun resolveDuplicate(id: String, pinnedDir: SealedDirectory, indexPinned: Boolean?): Boolean {
        val pinnedLoaded = loadFromDirectory(id, pinnedDir, coercePinned = true)
        val unpinnedLoaded = loadFromDirectory(id, sessions, coercePinned = false)
        val pinnedMtime = pinnedDir.file(id).file.lastModified()
        val unpinnedMtime = sessions.file(id).file.lastModified()
        val keepPinned = when {
            pinnedLoaded is Loaded.Readable && unpinnedLoaded !is Loaded.Readable -> true
            unpinnedLoaded is Loaded.Readable && pinnedLoaded !is Loaded.Readable -> false
            pinnedLoaded is Loaded.Readable && unpinnedLoaded is Loaded.Readable &&
                pinnedLoaded.session.updatedAtMillis != unpinnedLoaded.session.updatedAtMillis ->
                pinnedLoaded.session.updatedAtMillis > unpinnedLoaded.session.updatedAtMillis
            indexPinned != null -> indexPinned
            pinnedMtime != unpinnedMtime -> pinnedMtime > unpinnedMtime
            else -> true
        }
        val winner = if (keepPinned) pinnedLoaded else unpinnedLoaded
        val loser = if (keepPinned) unpinnedLoaded else pinnedLoaded
        val loserDir = if (keepPinned) sessions else pinnedDir
        if (winner is Loaded.Readable && loser is Loaded.Readable &&
            loser.session.withPinned(winner.session.pinned) != winner.session
        ) {
            loserDir.file(id).keepCopy()
        } else {
            loserDir.file(id).keepCopyIfNotUnderstood()
        }
        return keepPinned
    }

    /**
     * Reads the session [id].
     *
     * @throws KeyDestroyedException when the app has locked meanwhile.
     * @throws IOException when the file could not be read from the disk.
     */
    @Synchronized
    @Throws(IOException::class)
    fun load(id: String): Loaded {
        if (!SealedDirectory.isValidId(id)) return Loaded.Missing
        val pinnedDir = pinnedSessions
        if (pinnedDir != null) {
            val fromPinned = loadFromDirectory(id, pinnedDir, coercePinned = true)
            if (fromPinned != Loaded.Missing) return fromPinned
            return loadFromDirectory(id, sessions, coercePinned = false)
        }
        return loadFromDirectory(id, sessions, coercePinned = null)
    }

    @Throws(IOException::class)
    private fun loadFromDirectory(id: String, dir: SealedDirectory, coercePinned: Boolean?): Loaded {
        val file = dir.file(id)
        val plaintext = when (val read = file.read()) {
            SealedRead.Missing -> return Loaded.Missing
            SealedRead.Undecryptable -> return Loaded.Unreadable
            is SealedRead.Opened -> read.plaintext
        }
        val decoded = try {
            SessionCodec.decode(plaintext.toString(Charsets.UTF_8)) as? SessionCodec.Decoded.Readable
                ?: return Loaded.Unreadable
        } finally {
            plaintext.fill(0)
        }
        // The purpose already ties the file to its id; a session inside that says otherwise was
        // not written by this store.
        if (decoded.session.id != id) return Loaded.Unreadable
        val restored = decoded.session.restored().let { session ->
            if (coercePinned == null) session else session.withPinned(coercePinned)
        }
        if (decoded.complete) {
            file.contentUnderstood()
            return Loaded.Readable(restored)
        }
        try {
            file.keepCopy()
        } catch (e: KeyDestroyedException) {
            throw e
        } catch (_: IOException) {
            // No room for the copy now. The file is still not understood, so the first save tries
            // again and fails rather than replace it.
        }
        return Loaded.Readable(
            restored,
            Incomplete(decoded.skippedMessages, decoded.errorDropped, decoded.fromNewerVersion),
        )
    }

    /**
     * Stores [session] in its file (`pinned-sessions/<id>.enc` when pinned and a pinned directory
     * is configured, `sessions/<id>.enc` otherwise), dates the file by its first (oldest) message,
     * and removes any file left in the counterpart directory by a pin/unpin change. When the date
     * cannot be set (or the chat has no message with a date yet, as for a draft-only chat) the
     * file keeps the time it was written, which is later than its first message: a deletion by the
     * date then comes later, never earlier.
     *
     * @param dropMemoryFirst true when this write removes or changes messages that were stored
     *   (see `ChatController.keepsSavedMemory`): the saved memory of the chat is deleted before
     *   anything is written.
     * @throws IOException when it was not stored.
     */
    @Synchronized
    @Throws(IOException::class)
    fun save(session: ChatSession, dropMemoryFirst: Boolean = false) {
        if (dropMemoryFirst) dropMemory(session.id)
        val pinnedDir = pinnedSessions
        val targetDir = if (session.pinned && pinnedDir != null) pinnedDir else sessions
        val otherDir = if (pinnedDir == null) null else if (session.pinned) sessions else pinnedDir
        if (otherDir != null && otherDir.hasFile(session.id)) {
            otherDir.file(session.id).keepCopyIfNotUnderstood()
        }
        val file = targetDir.file(session.id)
        val encoded = SessionCodec.encode(session).toByteArray(Charsets.UTF_8)
        try {
            file.write(encoded)
        } finally {
            encoded.fill(0)
        }
        MessageExpiry.oldestMessageMillis(session)?.let { setLastModifiedAtLeast(file.file, it, setFileDate) }
        otherDir?.removeMovedFile(session.id)
    }

    /**
     * Moves an unreadable stored chat file byte-for-byte between [sessions] and [pinnedSessions]
     * without touching its ciphertext (both directories seal for the same `session:<id>` purpose),
     * preserving its last-modified timestamp. Does nothing when [pinnedSessions] is not configured
     * or no file exists in the source directory.
     */
    @Synchronized
    @Throws(IOException::class)
    fun moveRaw(id: String, pinned: Boolean) {
        val pinnedDir = pinnedSessions ?: return
        if (!SealedDirectory.isValidId(id)) return
        val sourceDir = if (pinned) sessions else pinnedDir
        val targetDir = if (pinned) pinnedDir else sessions
        val sourceFile = sourceDir.file(id).file
        if (!sourceFile.isFile) return
        val bytes = sourceFile.readBytes()
        val date = sourceFile.lastModified()
        val targetFile = targetDir.file(id).file
        writeAtomically(targetFile, bytes)
        if (date > 0) setLastModifiedAtLeast(targetFile, date, setFileDate)
        sourceDir.removeMovedFile(id)
    }

    /**
     * Returns the last-modified timestamp of the stored file of [id], or null when no file exists
     * or its date cannot be read.
     */
    @Synchronized
    fun fileDate(id: String): Long? {
        if (!SealedDirectory.isValidId(id)) return null
        val file = activeFileFor(id) ?: return null
        return file.lastModified().takeIf { it > 0L }
    }

    /**
     * Decrypts the stored session [id] into a temporary [ByteArray], scans its conversation text,
     * tool summaries and unsent draft for [query] using [scratch] without allocating [String]s for
     * non-matching fields, and overwrites the decrypted bytes with zeros before returning.
     *
     * @return a concise match snippet [String], or null when nothing matches or the file is
     *   missing or unreadable.
     * @throws KeyDestroyedException when the app has locked meanwhile.
     * @throws IOException when the file exists on disk and could not be read.
     */
    @Synchronized
    @Throws(IOException::class)
    fun scanBody(id: String, query: ChatSearchQuery, scratch: ChatSearchScratch): String? {
        if (!SealedDirectory.isValidId(id)) return null
        val pinnedDir = pinnedSessions
        val read = if (pinnedDir != null && pinnedDir.hasFile(id)) {
            pinnedDir.file(id).read()
        } else {
            sessions.file(id).read()
        }
        val plaintext = (read as? SealedRead.Opened)?.plaintext ?: return null
        return try {
            ChatSearchScanner.scanSessionJson(plaintext, plaintext.size, query, scratch)
        } finally {
            plaintext.fill(0)
        }
    }

    /** What [expire] did to a stored session. */
    sealed interface Expiry {
        /** Nothing of it had expired, or it was not looked at; its file is as it was. */
        data object Unchanged : Expiry

        /**
         * It was read and has not expired. [oldestMessageAtMillis] is the date of its first
         * (oldest) message, for its entry in the list, so that a later pass need not read it
         * again before that date is past the limit.
         */
        data class Checked(val oldestMessageAtMillis: Long) : Expiry

        /** It is no longer stored: its first message had passed the limit, and the whole chat was deleted. */
        data object Deleted : Expiry

        /** There was no file. That is not an expiry in itself; see [expireAll]. */
        data object Missing : Expiry
    }

    /**
     * Applies whole-chat expiry ([MessageExpiry]) to the stored session [id] at [nowMillis]
     * (trusted time), for a session that nothing else is using:
     * - a readable session whose first (oldest) message is past the limit is deleted whole, with
     *   its saved memory and kept copies. A session without messages (only a draft) has nothing
     *   to date it by but its file, and is deleted when that is past the limit, as the locked
     *   clean-up does;
     * - message dates that cannot be used (none, or in the future) are made usable first, from
     *   the file's date and from now, and stored if the session survives;
     * - a surviving session that was read completely has its file's last-modified time set to its
     *   first message's date if it differed (migrating files written by earlier versions that
     *   dated files by their newest message);
     * - a session that cannot be read is deleted when its file is past the limit;
     * - a session that could only be read in part is deleted only when its file, too, is past the
     *   limit, so that fields or messages written by a newer version are never lost prematurely.
     *
     * Two calls exclude each other, so that two passes over the same chat (the periodic pass and
     * the one of a chat that is being opened) cannot undo each other's work.
     *
     * @throws IOException when the file could not be read, written or deleted; it is then as it
     *   was, or as far as the deletion got.
     */
    @Synchronized
    @Throws(IOException::class)
    fun expire(
        id: String,
        lifetime: MessageLifetime,
        nowMillis: Long,
        pinnedLifetime: PinnedChatLifetime = PinnedChatLifetime.DEFAULT,
    ): Expiry {
        if (!SealedDirectory.isValidId(id)) return Expiry.Unchanged
        val pinnedDir = pinnedSessions
        val inPinnedDir = pinnedDir?.hasFile(id) == true
        val dirLimit = if (inPinnedDir) pinnedLifetime.asMessageLifetime else lifetime
        if (pinnedDir != null && dirLimit.limitMillis == null) return Expiry.Unchanged
        if (pinnedDir == null && lifetime.limitMillis == null && pinnedLifetime.asMessageLifetime.limitMillis == null) {
            return Expiry.Unchanged
        }
        val file = (if (inPinnedDir) pinnedDir else sessions).file(id).file
        val fileDate = file.lastModified()
        val loaded = when (val read = load(id)) {
            Loaded.Missing -> return Expiry.Missing
            Loaded.Unreadable -> return if (MessageExpiry.fileExpired(fileDate, dirLimit, nowMillis)) deleted(id) else Expiry.Unchanged
            is Loaded.Readable -> read
        }
        val activeLimit = if (loaded.session.pinned) pinnedLifetime.asMessageLifetime else lifetime
        if (activeLimit.limitMillis == null) return Expiry.Unchanged
        val fileExpired = MessageExpiry.fileExpired(fileDate, activeLimit, nowMillis)
        if (loaded.session.messages.isEmpty()) return if (fileExpired) deleted(id) else Expiry.Unchanged
        val normalised = MessageExpiry.normalised(loaded.session, nowMillis, fileDate)
        if (MessageExpiry.isExpired(normalised, activeLimit, nowMillis)) {
            return if (loaded.incomplete == null || fileExpired) deleted(id) else checked(normalised)
        }
        if (normalised !== loaded.session) {
            // Message dates changed: any saved memory built with the old dates goes first.
            save(normalised, dropMemoryFirst = true)
        } else if (loaded.incomplete == null) {
            MessageExpiry.oldestMessageMillis(normalised)?.let { ensureFirstMessageDate(file, it) }
        }
        return checked(normalised)
    }

    /**
     * Whole-chat expiry applied to every listed session of [opened] whose summary does not rule
     * it out ([MessageExpiry.mayHaveExpired]), for the unlock, before any chat is shown. Entries
     * of deleted sessions are dropped quietly; one that was read and kept learns the date of its
     * first (oldest) message, so that the next pass can skip it, and surviving files whose
     * last-modified time was later than their recorded first message (written by an earlier
     * version that dated files by their newest message) are re-stamped so locked sweeps go by
     * their first message too. A session whose file could not be read, written or deleted now is
     * left as it is (it is tried again at the next pass).
     *
     * A file that is missing is dropped quietly only when its entry says the whole chat had
     * expired, which is what the locked clean-up leaves behind. Otherwise the entry stays: the
     * chat was not known to have expired, and opening it says that it is no longer on the phone.
     * Returns [opened] itself when nothing changed.
     */
    fun expireAll(
        opened: Opened,
        lifetime: MessageLifetime,
        nowMillis: Long,
        pinnedLifetime: PinnedChatLifetime = PinnedChatLifetime.DEFAULT,
    ): Opened {
        var changed = false
        val remaining = opened.index.sessions.mapNotNull { summary ->
            val activeLimit = if (summary.pinned) pinnedLifetime.asMessageLifetime else lifetime
            val knownOldest = summary.oldestMessageAtMillis
            if (activeLimit.limitMillis == null || !MessageExpiry.mayHaveExpired(knownOldest, activeLimit, nowMillis)) {
                if (knownOldest != null && knownOldest in 1..nowMillis && SealedDirectory.isValidId(summary.id)) {
                    activeFileFor(summary.id)?.let { restampLegacyNewerFileDate(it, knownOldest) }
                }
                return@mapNotNull summary
            }
            val expiry = try {
                expire(summary.id, lifetime, nowMillis, pinnedLifetime)
            } catch (_: IOException) {
                Expiry.Unchanged
            }
            when (expiry) {
                Expiry.Unchanged -> summary
                is Expiry.Checked ->
                    if (summary.oldestMessageAtMillis == expiry.oldestMessageAtMillis) summary
                    else summary.copy(oldestMessageAtMillis = expiry.oldestMessageAtMillis).also { changed = true }
                Expiry.Deleted -> null.also { changed = true }
                Expiry.Missing -> if (wholeChatExpired(summary, activeLimit, nowMillis)) null.also { changed = true } else summary
            }
        }
        if (!changed) return opened
        val ids = remaining.mapTo(HashSet()) { it.id }
        val index = SessionIndex(activeId = opened.index.activeId?.takeIf { it in ids }, sessions = remaining)
        return Opened(index, stale = true)
    }

    /** True when [summary] says the whole chat had expired: its first message (or its last change when none is recorded) is past the limit. */
    private fun wholeChatExpired(summary: SessionSummary, lifetime: MessageLifetime, nowMillis: Long): Boolean {
        val date = summary.oldestMessageAtMillis?.takeIf { it > 0 } ?: summary.updatedAtMillis
        return MessageExpiry.fileExpired(date, lifetime, nowMillis)
    }

    /** Re-stamps [file] to [oldestMillis] when [file] was decoded completely and its date differs from [oldestMillis]. */
    private fun ensureFirstMessageDate(file: File, oldestMillis: Long) {
        if (oldestMillis <= 0L || !file.exists()) return
        val roundedUp = roundedUpWholeSecond(oldestMillis)
        val current = file.lastModified()
        if (current != oldestMillis && current != roundedUp) {
            setLastModifiedAtLeast(file, oldestMillis, setFileDate)
        }
    }

    /**
     * Re-stamps the stored file of [id] down to [oldestMillis] when its last-modified time on
     * disk is later than [oldestMillis] (migrating files written by earlier versions that dated
     * files by their newest message).
     */
    @Synchronized
    fun restampLegacyFileDate(id: String, oldestMillis: Long) {
        if (!SealedDirectory.isValidId(id)) return
        activeFileFor(id)?.let { restampLegacyNewerFileDate(it, oldestMillis) }
    }

    private fun activeFileFor(id: String): File? {
        val pinnedFile = pinnedSessions?.file(id)?.file
        if (pinnedFile != null && pinnedFile.exists()) return pinnedFile
        val unpinnedFile = sessions.file(id).file
        return unpinnedFile.takeIf { it.exists() }
    }

    /** Re-stamps [file] down to [oldestMillis] when [file]'s date is later than [oldestMillis] (migrating legacy newest-message mtimes). */
    private fun restampLegacyNewerFileDate(file: File, oldestMillis: Long) {
        if (oldestMillis <= 0L || !file.exists()) return
        if (file.lastModified() > roundedUpWholeSecond(oldestMillis)) {
            setLastModifiedAtLeast(file, oldestMillis, setFileDate)
        }
    }

    private fun roundedUpWholeSecond(millis: Long): Long =
        if (millis > Long.MAX_VALUE - 999L) Long.MAX_VALUE else ((millis + 999L) / 1000L) * 1000L

    /** What was learned of [session], which was read and not changed. */
    private fun checked(session: ChatSession): Expiry =
        session.summary().oldestMessageAtMillis?.let(Expiry::Checked) ?: Expiry.Unchanged

    private fun deleted(id: String): Expiry {
        delete(id)
        return Expiry.Deleted
    }

    /**
     * Deletes the session [id] for good, readable or not, with every kept copy of it, and its
     * saved memory before anything else.
     * @throws IOException when something of it is still there.
     */
    @Synchronized
    @Throws(IOException::class)
    fun delete(id: String) {
        if (!SealedDirectory.isValidId(id)) return
        dropMemory(id)
        sessions.file(id).delete()
        pinnedSessions?.file(id)?.delete()
    }

    /** Deletes the saved memory of the chat [id]; a failure is let go (see the class comment). */
    private fun dropMemory(id: String) {
        try {
            memory.deleteFor(id)
        } catch (_: IOException) {
            // The memory's own checks and the clean-up by its name and date catch it.
        }
    }

    /** Stores the index. @throws IOException when it was not stored. */
    @Throws(IOException::class)
    fun saveIndex(index: SessionIndex) {
        indexFile.write(json.encodeToString(StoredIndex.serializer(), StoredIndex(INDEX_SCHEMA_VERSION, index)).toByteArray(Charsets.UTF_8))
    }

    /** The stored index, or null when there is none or it cannot be read. */
    private fun readIndex(): SessionIndex? {
        val plaintext = (indexFile.read() as? SealedRead.Opened)?.plaintext ?: return null
        val stored = try {
            json.decodeFromString(StoredIndex.serializer(), plaintext.toString(Charsets.UTF_8))
        } catch (_: IllegalArgumentException) {
            // A SerializationException is one. The index is rebuilt; the unread file is kept as a
            // copy when it is replaced, like any other.
            return null
        } finally {
            plaintext.fill(0)
        }
        // A newer version's index may hold more than this one knows; it is not understood.
        if (stored.schemaVersion == INDEX_SCHEMA_VERSION) indexFile.contentUnderstood()
        return stored.index
    }

    private fun summaryOf(id: String, inPinned: Boolean): SessionSummary {
        val pinnedDir = pinnedSessions
        val file = (if (inPinned && pinnedDir != null) pinnedDir else sessions).file(id).file
        return when (val loaded = load(id)) {
            is Loaded.Readable -> loaded.session.summary()
            Loaded.Unreadable, Loaded.Missing -> SessionSummary(
                id = id,
                createdAtMillis = file.lastModified(),
                updatedAtMillis = file.lastModified(),
                pinned = inPinned,
            )
        }
    }

    @Serializable
    private class StoredIndex(val schemaVersion: Int, val index: SessionIndex)

    private companion object {
        const val INDEX_SCHEMA_VERSION = 1

        val json = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
        }
    }
}
