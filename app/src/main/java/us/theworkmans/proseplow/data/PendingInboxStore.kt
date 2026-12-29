package us.theworkmans.proseplow.data

import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import us.theworkmans.proseplow.core.chat.ChatError
import us.theworkmans.proseplow.core.chat.ChatErrorKind
import us.theworkmans.proseplow.core.chat.ChatMessage
import us.theworkmans.proseplow.core.chat.ChatSession
import us.theworkmans.proseplow.core.chat.Clock
import us.theworkmans.proseplow.core.chat.IdSource
import us.theworkmans.proseplow.core.chat.MessageExpiry
import us.theworkmans.proseplow.core.chat.MessageLifetime
import us.theworkmans.proseplow.core.chat.MessageStatus
import us.theworkmans.proseplow.core.chat.PinnedChatLifetime
import us.theworkmans.proseplow.core.chat.RandomIds
import us.theworkmans.proseplow.core.chat.Role
import us.theworkmans.proseplow.core.chat.WikiSource
import us.theworkmans.proseplow.core.engine.FinishReason
import us.theworkmans.proseplow.security.AppFiles
import us.theworkmans.proseplow.security.InboxCrypto
import us.theworkmans.proseplow.security.InboxKeyPair
import us.theworkmans.proseplow.security.UndecryptableException
import us.theworkmans.proseplow.security.deleteOrThrow
import us.theworkmans.proseplow.security.syncDirectory
import us.theworkmans.proseplow.security.tempFileFor
import us.theworkmans.proseplow.security.writeAtomically
import java.io.File
import java.io.IOException
import java.security.SecureRandom
import java.util.Base64

/**
 * Manages the NIST P-256 (`secp256r1`) keypair sealed under the master data key in
 * `files/inbox-priv.enc` (purpose `inbox-priv`).
 *
 * The private key is never held in memory across an unlocked session: [ensurePublicKeyBase64]
 * reads or generates the keypair once at session opening and wipes the PKCS#8 private-key bytes in
 * `finally`, while [withKeyPair] decrypts the private key solely for the duration of ingesting
 * `files/pending-inbox/<id>.enc` and zeroes it in `finally`.
 */
class InboxKeyStore(
    private val file: SealedFile,
    private val random: SecureRandom = SecureRandom(),
) {

    /**
     * Ensures `files/inbox-priv.enc` holds a valid P-256 keypair, creating one on first set-up or
     * on the first unlock of an upgraded install, and returns the Base64 X.509 SPKI public key to
     * record in `files/security/lock.json`. Wipes all private-key arrays before returning.
     */
    @Synchronized
    @Throws(IOException::class)
    fun ensurePublicKeyBase64(): String {
        val pair = loadOrGenerate()
        return try {
            Base64.getEncoder().encodeToString(pair.publicKeySpki)
        } finally {
            pair.wipePrivate()
        }
    }

    /**
     * Opens (or generates if missing) the P-256 keypair, runs [block], and zeroes the PKCS#8
     * private-key bytes in `finally`.
     */
    @Throws(IOException::class)
    inline fun <T> withKeyPair(block: (InboxKeyPair) -> T): T = synchronized(this) {
        val pair = loadOrGenerate()
        try {
            block(pair)
        } finally {
            pair.wipePrivate()
        }
    }

    @PublishedApi
    @Synchronized
    @Throws(IOException::class)
    internal fun loadOrGenerate(): InboxKeyPair {
        when (val read = file.read()) {
            is SealedRead.Opened -> {
                val parsed = try {
                    InboxCrypto.decodeKeyPairRecord(read.plaintext)
                } catch (_: UndecryptableException) {
                    null
                } finally {
                    read.plaintext.fill(0)
                }
                if (parsed != null) {
                    file.contentUnderstood()
                    return parsed
                }
                file.keepCopy()
            }
            SealedRead.Undecryptable -> {
                file.keepCopy()
            }
            SealedRead.Missing -> Unit
        }
        val generated = InboxCrypto.generateKeyPair(random)
        var encoded: ByteArray? = null
        try {
            encoded = InboxCrypto.encodeKeyPairRecord(generated)
            file.write(encoded)
            return generated
        } catch (e: Exception) {
            generated.wipePrivate()
            throw e
        } finally {
            encoded?.fill(0)
        }
    }
}

/**
 * One assistant or tool step recorded during a background wakeup turn before sealing into
 * `files/pending-inbox/<itemId>.enc`.
 */
@Serializable
data class PendingTurnStep(
    val role: Role,
    val text: String,
    val createdAtMillis: Long,
    val status: MessageStatus = MessageStatus.COMPLETE,
    val finishReason: FinishReason? = null,
    val modelId: String? = null,
    val toolName: String? = null,
    val toolSummary: String? = null,
    val toolFailed: Boolean = false,
    val sources: List<WikiSource> = emptyList(),
    val candidateSources: List<WikiSource> = emptyList(),
)

/**
 * Completed (or timed-out/failed) background wakeup turn sealed into
 * `files/pending-inbox/<itemId>.enc` while the app is locked, to be ingested into [SessionStore]
 * in chronological order on the next unlock.
 */
@Serializable
data class PendingInboxItem(
    val schemaVersion: Int = SCHEMA_VERSION,
    val itemId: String,
    val jobId: String,
    val kind: String = ArmedScheduleEntry.KIND_TIMER,
    val label: String = "",
    val targetChatId: String,
    val createsNewChat: Boolean = false,
    val modelId: String,
    val prompt: String,
    val steps: List<PendingTurnStep> = emptyList(),
    val errorKind: ChatErrorKind? = null,
    val errorDetail: String? = null,
    val startedAtWallMillis: Long,
    val completedAtWallMillis: Long,
    val unattendedDepth: Int = 0,
) {
    companion object {
        const val SCHEMA_VERSION: Int = 1
    }
}

/**
 * Public-key drop-box at `files/pending-inbox/` for outputs produced by background wakeup runs
 * while the app is locked.
 *
 * - **While locked ([sealWhileLocked]):** seals each [PendingInboxItem] to `lock.json`'s NIST P-256
 *   public key (`inboxPublicKey`) via [InboxCrypto.seal], producing an on-disk `<itemId>.enc` file
 *   whose size is an exact positive multiple of `16,384` bytes (16 KiB), written atomically with
 *   `fsync`.
 * - **On unlock ([ingestAll]):** opens `files/inbox-priv.enc` once, decrypts all `<itemId>.enc`
 *   files, sorts them chronologically, appends each turn to its target chat (in `sessions/` or
 *   `pinned-sessions/`, or creates a new chat when `createsNewChat` is true or the target chat was
 *   deleted/expired), deletes each ingested `<itemId>.enc`, and zeroes the private key in `finally`.
 */
class PendingInboxStore(
    private val directory: File,
    private val purposeOf: (id: String) -> String,
    private val random: SecureRandom = SecureRandom(),
) {

    fun itemFile(itemId: String): File {
        require(SealedDirectory.isValidId(itemId)) { "Invalid pending-inbox item id" }
        return File(directory, itemId + AppFiles.ENCRYPTED_SUFFIX)
    }

    /** True when at least one `<id>.enc` drop-box item awaits ingestion. */
    fun hasPendingItems(): Boolean =
        directory.listFiles()?.any {
            it.isFile &&
                it.name.endsWith(AppFiles.ENCRYPTED_SUFFIX) &&
                SealedDirectory.isValidId(it.name.removeSuffix(AppFiles.ENCRYPTED_SUFFIX))
        } == true

    /**
     * Seals [item] to [recipientPublicKeySpki] (16 KiB-padded P-256 ECDH + HKDF-SHA256 +
     * AES-256-GCM) and writes `files/pending-inbox/<itemId>.enc` atomically.
     */
    @Synchronized
    @Throws(IOException::class)
    fun sealWhileLocked(recipientPublicKeySpki: ByteArray, item: PendingInboxItem): File {
        require(SealedDirectory.isValidId(item.itemId)) { "Invalid pending-inbox item id" }
        val raw = json.encodeToString(PendingInboxItem.serializer(), item).toByteArray(Charsets.UTF_8)
        val sealed = try {
            InboxCrypto.seal(
                recipientPublicKeySpki = recipientPublicKeySpki,
                purpose = purposeOf(item.itemId),
                plaintext = raw,
                random = random,
            )
        } finally {
            raw.fill(0)
        }
        check(sealed.size % InboxCrypto.BUCKET_BYTES == 0) { "Inbox blob is not 16 KiB aligned" }
        val target = itemFile(item.itemId)
        writeAtomically(target, sealed)
        if (item.startedAtWallMillis > 0L) {
            setLastModifiedAtLeast(target, item.startedAtWallMillis)
        }
        return target
    }

    /**
     * Decrypts and ingests every pending drop-box file in `files/pending-inbox/` in chronological
     * order, wiping the P-256 private key bytes in `finally`.
     *
     * @param resolveLiveSession optional hook returning an in-memory [ChatSession] from a live
     *   unlocked `ChatController` so live ingestion preserves unsent drafts and open state.
     * @param onIngestedSession optional callback invoked for each updated or newly created
     *   [ChatSession] when ingesting into an already-open session.
     * @return number of drop-box items successfully ingested into chats.
     */
    @Synchronized
    @Throws(IOException::class)
    fun ingestAll(
        keyStore: InboxKeyStore,
        sessionStore: SessionStore,
        defaultModelId: String,
        messageLifetime: MessageLifetime,
        pinnedLifetime: PinnedChatLifetime,
        nowMillis: Long,
        ids: IdSource = RandomIds,
        resolveLiveSession: ((String) -> ChatSession?)? = null,
        onIngestedSession: ((ChatSession) -> Unit)? = null,
    ): Int {
        sweepTempFiles()
        val files = directory.listFiles()
            ?.filter {
                it.isFile &&
                    it.name.endsWith(AppFiles.ENCRYPTED_SUFFIX) &&
                    SealedDirectory.isValidId(it.name.removeSuffix(AppFiles.ENCRYPTED_SUFFIX))
            }
            .orEmpty()
        if (files.isEmpty()) return 0

        data class DecodedFile(val file: File, val item: PendingInboxItem)

        return keyStore.withKeyPair { pair ->
            val decoded = ArrayList<DecodedFile>(files.size)
            var deletedAny = false
            for (candidate in files) {
                val id = candidate.name.removeSuffix(AppFiles.ENCRYPTED_SUFFIX)
                var plain: ByteArray? = null
                try {
                    val blob = candidate.readBytes()
                    plain = InboxCrypto.open(
                        recipientPrivateKeyPkcs8 = pair.privateKeyPkcs8,
                        recipientPublicKeySpki = pair.publicKeySpki,
                        purpose = purposeOf(id),
                        blob = blob,
                    )
                    val parsed = json.decodeFromString(PendingInboxItem.serializer(), plain.toString(Charsets.UTF_8))
                    if (parsed.itemId == id) {
                        decoded += DecodedFile(candidate, parsed)
                    } else {
                        deletedAny = deleteQuietly(candidate) || deletedAny
                    }
                } catch (_: UndecryptableException) {
                    // Corrupted or tampered drop-box envelope: remove so it cannot block unlocks.
                    deletedAny = deleteQuietly(candidate) || deletedAny
                } catch (_: SerializationException) {
                    deletedAny = deleteQuietly(candidate) || deletedAny
                } catch (_: IllegalArgumentException) {
                    deletedAny = deleteQuietly(candidate) || deletedAny
                } finally {
                    plain?.fill(0)
                }
            }

            decoded.sortWith(
                compareBy<DecodedFile> { it.item.completedAtWallMillis }
                    .thenBy { it.item.startedAtWallMillis }
                    .thenBy { it.item.itemId },
            )

            var ingestedCount = 0
            for (entry in decoded) {
                val item = entry.item
                val saved = applyItemToSessions(
                    item = item,
                    sessionStore = sessionStore,
                    defaultModelId = defaultModelId,
                    messageLifetime = messageLifetime,
                    pinnedLifetime = pinnedLifetime,
                    nowMillis = nowMillis,
                    ids = ids,
                    resolveLiveSession = resolveLiveSession,
                )
                if (saved != null) {
                    onIngestedSession?.invoke(saved)
                    ingestedCount++
                }
                deletedAny = deleteQuietly(entry.file) || deletedAny
            }
            if (deletedAny && directory.isDirectory) {
                syncDirectory(directory)
            }
            ingestedCount
        }
    }

    private fun applyItemToSessions(
        item: PendingInboxItem,
        sessionStore: SessionStore,
        defaultModelId: String,
        messageLifetime: MessageLifetime,
        pinnedLifetime: PinnedChatLifetime,
        nowMillis: Long,
        ids: IdSource,
        resolveLiveSession: ((String) -> ChatSession?)?,
    ): ChatSession? {
        val targetId = item.targetChatId.takeIf(SealedDirectory::isValidId)
        val liveExisting = if (!item.createsNewChat) targetId?.let { resolveLiveSession?.invoke(it) } else null
        val loadedExisting = when {
            item.createsNewChat -> SessionStore.Loaded.Missing
            liveExisting != null -> SessionStore.Loaded.Readable(liveExisting)
            targetId != null -> sessionStore.load(targetId)
            else -> SessionStore.Loaded.Missing
        }

        val existingSession: ChatSession? = when (loadedExisting) {
            is SessionStore.Loaded.Readable -> {
                val candidate = loadedExisting.session
                val activeLimit = if (candidate.pinned) pinnedLifetime.asMessageLifetime else messageLifetime
                if (activeLimit.limitMillis != null && candidate.messages.isNotEmpty() &&
                    MessageExpiry.isExpired(MessageExpiry.normalised(candidate, nowMillis, candidate.updatedAtMillis), activeLimit, nowMillis)
                ) {
                    sessionStore.delete(candidate.id)
                    null
                } else {
                    candidate
                }
            }
            SessionStore.Loaded.Missing, SessionStore.Loaded.Unreadable -> null
        }

        // If creating a new unpinned chat and the item itself has already aged past messageLifetime, drop it.
        val startedAt = item.startedAtWallMillis.coerceIn(1L, nowMillis.coerceAtLeast(1L))
        val completedAt = item.completedAtWallMillis.coerceIn(startedAt, nowMillis.coerceAtLeast(startedAt))
        if (existingSession == null && messageLifetime.limitMillis != null &&
            MessageExpiry.fileExpired(startedAt, messageLifetime, nowMillis)
        ) {
            return null
        }

        val resolvedModelId = item.modelId.ifEmpty { existingSession?.modelId ?: defaultModelId }
        val baseSession = existingSession ?: run {
            val freshId = if (targetId != null &&
                resolveLiveSession?.invoke(targetId) == null &&
                sessionStore.load(targetId) == SessionStore.Loaded.Missing
            ) {
                targetId
            } else {
                ids.newId()
            }
            ChatSession(
                id = freshId,
                createdAtMillis = startedAt,
                updatedAtMillis = startedAt,
                modelId = resolvedModelId,
            )
        }

        val preservedDraft = baseSession.draft
        val withPrompt = baseSession.withUserMessage(
            text = item.prompt,
            clock = Clock { startedAt },
            ids = ids,
        )
        val appendedMessages = ArrayList<ChatMessage>(withPrompt.messages.size + item.steps.size)
        appendedMessages.addAll(withPrompt.messages)
        val promptMessageId = appendedMessages.lastOrNull()?.id
        for (step in item.steps) {
            val stepTime = step.createdAtMillis.coerceIn(startedAt, completedAt)
            appendedMessages += ChatMessage(
                id = ids.newId(),
                role = step.role,
                text = step.text,
                createdAtMillis = stepTime,
                status = if (step.status == MessageStatus.STREAMING) MessageStatus.STOPPED else step.status,
                finishReason = step.finishReason,
                modelId = step.modelId ?: if (step.role == Role.ASSISTANT) resolvedModelId else null,
                toolName = step.toolName,
                toolSummary = step.toolSummary,
                toolFailed = step.toolFailed,
                sources = step.sources,
                candidateSources = step.candidateSources,
            )
        }
        val chatError = if (item.errorKind != null) {
            ChatError(
                kind = item.errorKind,
                detail = item.errorDetail.orEmpty(),
                userMessageId = promptMessageId,
            )
        } else {
            null
        }
        val updated = withPrompt.copy(
            messages = appendedMessages,
            draft = preservedDraft,
            error = chatError,
            updatedAtMillis = completedAt,
        )
        sessionStore.save(updated, dropMemoryFirst = existingSession != null)
        return updated
    }

    private fun sweepTempFiles() {
        var deleted = false
        for (candidate in directory.listFiles().orEmpty()) {
            if (candidate.name.endsWith(AppFiles.ENCRYPTED_SUFFIX + ".tmp")) {
                deleted = candidate.delete() || deleted
            }
        }
        if (deleted && directory.isDirectory) {
            syncDirectory(directory)
        }
    }

    private fun deleteQuietly(file: File): Boolean = try {
        deleteOrThrow(tempFileFor(file))
        deleteOrThrow(file)
        true
    } catch (_: IOException) {
        file.delete()
    }

    companion object {
        private val json = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
        }
    }
}
