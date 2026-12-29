package us.theworkmans.proseplow.data

import us.theworkmans.proseplow.core.chat.MessageExpiry
import us.theworkmans.proseplow.core.chat.MessageLifetime
import us.theworkmans.proseplow.core.chat.PinnedChatLifetime
import us.theworkmans.proseplow.security.AppFiles
import us.theworkmans.proseplow.security.ExpiredDataSweep
import us.theworkmans.proseplow.security.LockConfig
import us.theworkmans.proseplow.security.syncDirectory
import us.theworkmans.proseplow.security.tempFileFor
import java.io.File
import java.io.IOException

/**
 * The expiry of chats as far as it can go without the data key, by the dates of the files alone;
 * the lock runs it while the app is locked ([ExpiredDataSweep]).
 *
 * A chat's file is dated by its first (oldest) message ([SessionStore.save]), so a chat whose
 * file is past the limit has reached its whole-chat lifetime, and it is deleted whole:
 * - `sessions/<id>.enc` past the limit goes, with what an interrupted write left beside it
 *   and every kept copy of that chat, whatever the copies' own dates;
 * - a kept copy of a chat, or of the list of chats, past the limit by its own date goes (a copy
 *   keeps the date of the file it was made from);
 * - what interrupted writes of chats, of kept copies or of the list of chats left behind
 *   (`*.enc.tmp`) goes once its own date is past the limit.
 *
 * The list of chats names the chats deleted here until the next unlock corrects it. A file whose
 * date cannot be read (0) is left alone. Every deletion is tried even when one before it failed;
 * what is left is tried again at the next run.
 *
 * The model's saved memory goes first, by the rules of [ModelMemoryFiles.sweep]: a temporary
 * file always, a memory whose chat file is not there always, and one whose date is past the
 * limit; and a memory goes before its chat when the chat is deleted here. The first two need no
 * limit, so they run whatever the readable copy of the limit says, with "Never" and with a copy
 * that names no choice.
 *
 * @param sessionsDir the unpinned chats, one `<id>.enc` file each.
 * @param keptDir the kept copies ([SealedFile.keepCopy]).
 * @param indexFile the list of chats.
 * @param memory the model's saved memory.
 * @param pinnedSessionsDir the pinned chats, one `<id>.enc` file each, exempt from regular chat
 *   expiry and governed only by the pinned-chat lifetime ceiling.
 */
class ExpiredFiles(
    private val sessionsDir: File,
    private val keptDir: File,
    private val indexFile: File,
    private val memory: ModelMemoryFiles,
    private val pinnedSessionsDir: File = File(sessionsDir.parentFile, "pinned-sessions"),
    private val pendingInboxDir: File = File(sessionsDir.parentFile, "pending-inbox"),
    private val armedJobsDir: File = File(sessionsDir.parentFile, "armed-jobs"),
) : ExpiredDataSweep {

    override fun sweep(lifetimeHours: Int, nowMillis: Long) =
        sweep(lifetimeHours, nowMillis, LockConfig.DEFAULT_PINNED_LIFETIME_HOURS)

    override fun sweep(lifetimeHours: Int, nowMillis: Long, pinnedLifetimeHours: Int) {
        val lifetime = MessageLifetime.fromStoredHours(lifetimeHours)
        val pinnedLifetime = PinnedChatLifetime.fromStoredHours(pinnedLifetimeHours)
        val pinnedAsMessageLifetime = pinnedLifetime?.asMessageLifetime
        // The memory first, and also without a limit: its name rules need none.
        memory.sweep(lifetime, nowMillis, pinnedLifetime)
        if (lifetime?.limitMillis == null && pinnedAsMessageLifetime?.limitMillis == null) return

        var keptChanged = false
        val sessionsChanged = sweepSessionDirectory(sessionsDir, pinnedSessionsDir, lifetime, nowMillis) { keptChanged = true }
        val pinnedChanged = sweepSessionDirectory(pinnedSessionsDir, sessionsDir, pinnedAsMessageLifetime, nowMillis) { keptChanged = true }

        val fallbackLimit = lifetime?.takeIf { it.limitMillis != null } ?: pinnedAsMessageLifetime
        for (file in keptDir.listFiles().orEmpty()) {
            val name = file.name
            val ofMessages = name.startsWith(SESSION_KEPT_PREFIX) &&
                (name.endsWith(AppFiles.ENCRYPTED_SUFFIX) || name.endsWith(AppFiles.ENCRYPTED_SUFFIX + TEMP_SUFFIX))
            if (!ofMessages) continue
            val applicableLimit = keptFileLifetime(name, lifetime, pinnedAsMessageLifetime, fallbackLimit)
            if (expiredUnder(file, applicableLimit, nowMillis)) keptChanged = file.delete() || keptChanged
        }
        val indexTemp = tempFileFor(indexFile)
        val indexTempDeleted = indexTemp.exists() && expiredUnder(indexTemp, fallbackLimit, nowMillis) && indexTemp.delete()
        val inboxChanged = sweepPendingInbox(lifetime, nowMillis)
        val armedTempsChanged = sweepArmedJobTemps(fallbackLimit, nowMillis)
        // The names are gone from the page cache; a power loss must not bring them back.
        if (sessionsChanged) syncDirectory(sessionsDir)
        if (pinnedChanged) syncDirectory(pinnedSessionsDir)
        if (keptChanged) syncDirectory(keptDir)
        if (inboxChanged) syncDirectory(pendingInboxDir)
        if (armedTempsChanged) syncDirectory(armedJobsDir)
        if (indexTempDeleted) indexFile.absoluteFile.parentFile?.let(::syncDirectory)
    }

    private fun sweepPendingInbox(limit: MessageLifetime?, nowMillis: Long): Boolean {
        if (limit?.limitMillis == null || !pendingInboxDir.isDirectory) return false
        var changed = false
        for (file in pendingInboxDir.listFiles().orEmpty()) {
            val name = file.name
            val isInboxBlob = name.endsWith(AppFiles.ENCRYPTED_SUFFIX) ||
                name.endsWith(AppFiles.ENCRYPTED_SUFFIX + TEMP_SUFFIX)
            if (!isInboxBlob || !expiredUnder(file, limit, nowMillis)) continue
            tempFileFor(file).delete()
            changed = file.delete() || changed
        }
        return changed
    }

    private fun sweepArmedJobTemps(limit: MessageLifetime?, nowMillis: Long): Boolean {
        if (limit?.limitMillis == null || !armedJobsDir.isDirectory) return false
        var changed = false
        for (file in armedJobsDir.listFiles().orEmpty()) {
            val name = file.name
            if ((name.endsWith(AppFiles.ENCRYPTED_SUFFIX + TEMP_SUFFIX) || name.endsWith(".json" + TEMP_SUFFIX)) &&
                expiredUnder(file, limit, nowMillis)
            ) {
                changed = file.delete() || changed
            }
        }
        return changed
    }

    private fun sweepSessionDirectory(
        dir: File,
        counterpartDir: File,
        limit: MessageLifetime?,
        nowMillis: Long,
        onKeptDeleted: () -> Unit,
    ): Boolean {
        if (limit?.limitMillis == null) return false
        var changed = false
        for (file in dir.listFiles().orEmpty()) {
            val name = file.name
            when {
                name.endsWith(AppFiles.ENCRYPTED_SUFFIX) -> {
                    val id = name.removeSuffix(AppFiles.ENCRYPTED_SUFFIX)
                    if (!SealedDirectory.isValidId(id) || !expiredUnder(file, limit, nowMillis)) continue
                    val counterpartExists = File(counterpartDir, name).exists()
                    if (!counterpartExists) {
                        // The memory of the chat before anything of the chat itself.
                        try {
                            memory.deleteFor(id)
                        } catch (_: IOException) {
                            // Its chat file goes below: the name rule takes the memory at the next run.
                        }
                        // The copies first: should this stop half-way, no copy outlives its chat unnoticed.
                        for (copy in keptCopiesOf(id)) {
                            if (copy.delete()) onKeptDeleted()
                        }
                    }
                    tempFileFor(file).delete()
                    changed = file.delete() || changed
                }
                name.endsWith(AppFiles.ENCRYPTED_SUFFIX + TEMP_SUFFIX) && expiredUnder(file, limit, nowMillis) ->
                    changed = file.delete() || changed
            }
        }
        return changed
    }

    private fun keptFileLifetime(
        name: String,
        lifetime: MessageLifetime?,
        pinnedAsMessageLifetime: MessageLifetime?,
        fallbackLimit: MessageLifetime?,
    ): MessageLifetime? {
        if (name.startsWith("session-index.")) return lifetime
        if (name.startsWith("$SESSION_KEPT_PREFIX-")) {
            val id = name.removePrefix("$SESSION_KEPT_PREFIX-").substringBefore('.')
            if (SealedDirectory.isValidId(id)) {
                if (File(pinnedSessionsDir, id + AppFiles.ENCRYPTED_SUFFIX).exists()) return pinnedAsMessageLifetime
                if (File(sessionsDir, id + AppFiles.ENCRYPTED_SUFFIX).exists()) return lifetime
                return fallbackLimit
            }
        }
        return fallbackLimit
    }

    private fun expiredUnder(file: File, limit: MessageLifetime?, nowMillis: Long): Boolean {
        val active = limit ?: return false
        if (active.limitMillis == null) return false
        val date = file.lastModified()
        return date > 0 && MessageExpiry.fileExpired(date, active, nowMillis)
    }

    /** The kept copies of the chat [id]: `session-<id>.<digest>.enc` (and any unfinished `.tmp`), as [SealedDirectory] names them. */
    private fun keptCopiesOf(id: String): List<File> =
        keptDir.listFiles { candidate ->
            candidate.name.startsWith("$SESSION_KEPT_PREFIX-$id.") &&
                (candidate.name.endsWith(AppFiles.ENCRYPTED_SUFFIX) || candidate.name.endsWith(AppFiles.ENCRYPTED_SUFFIX + TEMP_SUFFIX))
        }?.toList().orEmpty()

    companion object {
        /**
         * The beginning of the name of every kept copy that holds message text: the copies of a
         * chat (`session-<id>.`) and of the list of chats (`session-index.`), as the session's
         * stores are named in `DataLayout`. The copies of the settings hold no message and stay.
         */
        const val SESSION_KEPT_PREFIX = "session"
        private const val TEMP_SUFFIX = ".tmp"
    }
}
