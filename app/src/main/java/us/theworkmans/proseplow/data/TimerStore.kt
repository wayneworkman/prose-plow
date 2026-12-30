package us.theworkmans.proseplow.data

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import us.theworkmans.proseplow.core.brave.BraveApiKeyProvider
import us.theworkmans.proseplow.core.brave.BraveSearchPreferences
import us.theworkmans.proseplow.core.chat.ChatSession
import us.theworkmans.proseplow.core.chat.Clock
import us.theworkmans.proseplow.core.chat.IdSource
import us.theworkmans.proseplow.core.chat.RandomIds
import us.theworkmans.proseplow.core.chat.promptHistory
import us.theworkmans.proseplow.core.chat.stageRecentPromptMessages
import us.theworkmans.proseplow.core.engine.DeviceContextLimits
import us.theworkmans.proseplow.core.model.ModelCatalog
import us.theworkmans.proseplow.core.model.ModelSpec
import us.theworkmans.proseplow.core.model.SamplingParams
import us.theworkmans.proseplow.core.prompt.PromptMessage
import us.theworkmans.proseplow.core.prompt.PromptRole
import us.theworkmans.proseplow.core.prompt.PromptWhitespace
import us.theworkmans.proseplow.core.tools.ArmedTimerSummary
import us.theworkmans.proseplow.core.tools.ScheduleCadence
import us.theworkmans.proseplow.core.tools.TimerBackend
import us.theworkmans.proseplow.core.tools.TimerSetOutcome
import us.theworkmans.proseplow.core.tools.TimerSetRequest
import us.theworkmans.proseplow.core.tools.TimerTargetContext
import us.theworkmans.proseplow.core.tools.TimerTools
import us.theworkmans.proseplow.core.web.WebAddressGuard
import us.theworkmans.proseplow.core.web.WebFetchPreferences
import us.theworkmans.proseplow.core.wikipedia.TrustedCertificate
import us.theworkmans.proseplow.security.AppFiles
import us.theworkmans.proseplow.security.KeyDestroyedException
import us.theworkmans.proseplow.security.KeyId
import us.theworkmans.proseplow.security.KeyUnavailableException
import us.theworkmans.proseplow.security.KeyVault
import us.theworkmans.proseplow.security.UndecryptableException
import us.theworkmans.proseplow.security.deleteOrThrow
import us.theworkmans.proseplow.security.syncDirectory
import us.theworkmans.proseplow.security.tempFileFor
import us.theworkmans.proseplow.security.writeAtomically
import java.io.File
import java.io.IOException
import java.security.GeneralSecurityException
import java.time.ZoneId

/**
 * How an armed wakeup timer targeting an existing conversation handles prior turns if it fires
 * while the app is locked (and the master data key is absent from memory).
 */
@Serializable
enum class LockedContextMode {
    /**
     * Include recent chat context (default): stages only the recent context-fitting turns of the
     * target chat inside `files/armed-jobs/<jobId>.enc` under the timer's scoped Keystore key
     * `proseplow.job.<jobId>`, refreshed when locking.
     */
    RECENT_CONTEXT,

    /**
     * Standalone prompt only (stricter): stages no prior chat messages under the per-job Keystore
     * key; if the timer fires while locked, the model runs with its system prompt and the timer's
     * prompt only, and the resulting turn is appended to the target chat on next unlock.
     */
    STANDALONE,
}

/**
 * Canonical user-visible record of one armed countdown wakeup timer, stored encrypted under the
 * master data key in `files/timers.enc` (purpose `timers`).
 */
@Serializable
data class ArmedTimerRecord(
    val id: String,
    val label: String = "",
    val prompt: String,
    val modelId: String,
    val targetChatId: String,
    val createsNewChat: Boolean = false,
    val ownerChatId: String? = null,
    val contextMode: LockedContextMode = LockedContextMode.RECENT_CONTEXT,
    val durationSeconds: Long,
    val createdAtWallMillis: Long,
    val fireAtWallMillis: Long,
    val unattendedDepth: Int = 0,
) {
    /** Converts this record to a chat-scoped [ArmedTimerSummary] at [nowWallMillis]. */
    fun toSummary(nowWallMillis: Long): ArmedTimerSummary = ArmedTimerSummary(
        id = id,
        label = label,
        prompt = prompt,
        targetContext = if (createsNewChat) TimerTargetContext.NEW else TimerTargetContext.OWN,
        ownerChatId = ownerChatId,
        targetChatId = if (createsNewChat) null else targetChatId,
        fireAtWallMillis = fireAtWallMillis,
        remainingSeconds = ((fireAtWallMillis - nowWallMillis + 999L).coerceAtLeast(0L)) / 1_000L,
        unattendedDepth = unattendedDepth,
    )
}

/**
 * Minimal unencrypted OS alarm-registration entry stored in `files/armed-jobs/schedule.json` so
 * alarms can be re-registered after a device restart (and recurring schedules can compute their
 * next occurrence while locked) without decrypting prompts, labels, chat titles or model
 * identifiers.
 */
@Serializable
data class ArmedScheduleEntry(
    val jobId: String,
    val kind: String = KIND_TIMER,
    val fireAtWallMillis: Long,
    val createdAtWallMillis: Long,
    val recurrence: ScheduleCadence? = null,
) {
    fun isValid(): Boolean =
        KeyId.isValidJobId(jobId) &&
            fireAtWallMillis >= 0L &&
            createdAtWallMillis >= 0L &&
            when (kind) {
                KIND_TIMER -> true
                KIND_SCHEDULE -> recurrence != null && recurrence.isValid()
                else -> false
            }

    companion object {
        const val KIND_TIMER: String = "timer"
        const val KIND_SCHEDULE: String = "schedule"
    }
}

/** Root JSON document of `files/armed-jobs/schedule.json`. */
@Serializable
data class ArmedScheduleIndex(
    val schemaVersion: Int = SCHEMA_VERSION,
    val entries: List<ArmedScheduleEntry> = emptyList(),
) {
    companion object {
        const val SCHEMA_VERSION: Int = 1
    }
}

/**
 * Thread-safe atomic reader/writer for `files/armed-jobs/schedule.json`.
 *
 * Holds only opaque random `jobId` identifiers, job kinds and firing timestamps so `BOOT_COMPLETED`
 * re-registration needs no key and exposes no prompt, chat or model metadata on disk.
 */
class ArmedScheduleStore(private val directory: File) {
    private val file = File(directory, FILE_NAME)

    @Synchronized
    fun read(): ArmedScheduleIndex {
        if (!file.isFile) return ArmedScheduleIndex()
        return try {
            val decoded = json.decodeFromString(ArmedScheduleIndex.serializer(), file.readText(Charsets.UTF_8))
            decoded.copy(entries = decoded.entries.filter(ArmedScheduleEntry::isValid).distinctBy { it.jobId })
        } catch (_: IOException) {
            ArmedScheduleIndex()
        } catch (_: SerializationException) {
            ArmedScheduleIndex()
        } catch (_: IllegalArgumentException) {
            ArmedScheduleIndex()
        }
    }

    @Synchronized
    @Throws(IOException::class)
    fun upsert(entry: ArmedScheduleEntry) {
        require(entry.isValid()) { "Invalid armed schedule entry" }
        val current = read().entries.filterNot { it.jobId == entry.jobId }
        val updated = (current + entry).sortedWith(compareBy<ArmedScheduleEntry> { it.fireAtWallMillis }.thenBy { it.jobId })
        writeIndex(updated)
    }

    @Synchronized
    fun remove(jobId: String): Boolean {
        if (!file.isFile) return false
        val current = read().entries
        val filtered = current.filterNot { it.jobId == jobId }
        if (filtered.size == current.size) return false
        return try {
            if (filtered.isEmpty()) {
                deleteOrThrow(tempFileFor(file))
                deleteOrThrow(file)
                if (directory.isDirectory) syncDirectory(directory)
            } else {
                writeIndex(filtered)
            }
            true
        } catch (_: IOException) {
            false
        }
    }

    @Throws(IOException::class)
    private fun writeIndex(entries: List<ArmedScheduleEntry>) {
        val bytes = json.encodeToString(
            ArmedScheduleIndex.serializer(),
            ArmedScheduleIndex(entries = entries),
        ).toByteArray(Charsets.UTF_8)
        writeAtomically(file, bytes)
    }

    companion object {
        const val FILE_NAME: String = "schedule.json"

        private val json = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
        }
    }
}

/** One prompt message captured inside an [ArmedJobBundle] for locked [LockedContextMode.RECENT_CONTEXT] execution. */
@Serializable
data class StagedPromptMessage(
    val role: PromptRole,
    val content: String,
) {
    fun toPromptMessage(): PromptMessage = PromptMessage(role, content)

    companion object {
        fun from(message: PromptMessage): StagedPromptMessage = StagedPromptMessage(message.role, message.content)
    }
}

/** One `host:port`-pinned leaf certificate staged inside an [ArmedJobBundle] for locked Web fetch TLS verification. */
@Serializable
data class StagedPinnedCertificate(
    val host: String,
    val port: Int,
    val derBase64: String,
)

/**
 * Self-contained payload of one armed background wakeup job, stored in
 * `files/armed-jobs/<jobId>.enc` sealed under the non-user-authenticated per-job Keystore key
 * `proseplow.job.<jobId>`.
 *
 * `.md` vault and recurring schedule creation/deletion tools are never staged for locked runs;
 * network tools (`wikipediaEnabled`, `braveSearchEnabled`, `webFetchEnabled`) and their credentials
 * or allow-lists are staged only when both the model's tool switch and that network tool's own
 * `"Allow while locked"` toggle in `settings.enc` are turned on.
 */
@Serializable
data class ArmedJobBundle(
    val schemaVersion: Int = SCHEMA_VERSION,
    val jobId: String,
    val kind: String = ArmedScheduleEntry.KIND_TIMER,
    val label: String = "",
    val prompt: String,
    val modelId: String,
    val targetChatId: String,
    val createsNewChat: Boolean = false,
    val ownerChatId: String? = null,
    val contextMode: LockedContextMode = LockedContextMode.RECENT_CONTEXT,
    val stagedHistory: List<StagedPromptMessage> = emptyList(),
    val systemPrompt: String? = null,
    val sampling: SamplingParams,
    val maxNewTokens: Int,
    val maxContextTokens: Int? = null,
    val calculatorEnabled: Boolean = false,
    val timersEnabled: Boolean = false,
    val wikipediaEnabled: Boolean = false,
    val wikipediaEndpointUrl: String? = null,
    val wikipediaPinnedCertDersBase64: List<String> = emptyList(),
    val braveSearchEnabled: Boolean = false,
    val braveApiKeyBytes: ByteArray? = null,
    val bravePreferences: BraveSearchPreferences = BraveSearchPreferences(),
    val webFetchEnabled: Boolean = false,
    val webFetchPreferences: WebFetchPreferences = WebFetchPreferences(),
    val webFetchPinnedCerts: List<StagedPinnedCertificate> = emptyList(),
    val createdAtWallMillis: Long,
    val fireAtWallMillis: Long,
    val unattendedDepth: Int = 0,
) {
    /** Overwrites any staged API token bytes in memory with zeros. */
    fun wipeSecrets() {
        braveApiKeyBytes?.fill(0)
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ArmedJobBundle) return false
        return schemaVersion == other.schemaVersion &&
            jobId == other.jobId &&
            kind == other.kind &&
            label == other.label &&
            prompt == other.prompt &&
            modelId == other.modelId &&
            targetChatId == other.targetChatId &&
            createsNewChat == other.createsNewChat &&
            ownerChatId == other.ownerChatId &&
            contextMode == other.contextMode &&
            stagedHistory == other.stagedHistory &&
            systemPrompt == other.systemPrompt &&
            sampling == other.sampling &&
            maxNewTokens == other.maxNewTokens &&
            maxContextTokens == other.maxContextTokens &&
            calculatorEnabled == other.calculatorEnabled &&
            timersEnabled == other.timersEnabled &&
            wikipediaEnabled == other.wikipediaEnabled &&
            wikipediaEndpointUrl == other.wikipediaEndpointUrl &&
            wikipediaPinnedCertDersBase64 == other.wikipediaPinnedCertDersBase64 &&
            braveSearchEnabled == other.braveSearchEnabled &&
            ((braveApiKeyBytes == null && other.braveApiKeyBytes == null) ||
                (braveApiKeyBytes != null && other.braveApiKeyBytes != null && braveApiKeyBytes.contentEquals(other.braveApiKeyBytes))) &&
            bravePreferences == other.bravePreferences &&
            webFetchEnabled == other.webFetchEnabled &&
            webFetchPreferences == other.webFetchPreferences &&
            webFetchPinnedCerts == other.webFetchPinnedCerts &&
            createdAtWallMillis == other.createdAtWallMillis &&
            fireAtWallMillis == other.fireAtWallMillis &&
            unattendedDepth == other.unattendedDepth
    }

    override fun hashCode(): Int {
        var result = schemaVersion
        result = 31 * result + jobId.hashCode()
        result = 31 * result + kind.hashCode()
        result = 31 * result + label.hashCode()
        result = 31 * result + prompt.hashCode()
        result = 31 * result + modelId.hashCode()
        result = 31 * result + targetChatId.hashCode()
        result = 31 * result + createsNewChat.hashCode()
        result = 31 * result + (ownerChatId?.hashCode() ?: 0)
        result = 31 * result + contextMode.hashCode()
        result = 31 * result + stagedHistory.hashCode()
        result = 31 * result + (systemPrompt?.hashCode() ?: 0)
        result = 31 * result + sampling.hashCode()
        result = 31 * result + maxNewTokens
        result = 31 * result + (maxContextTokens ?: 0)
        result = 31 * result + calculatorEnabled.hashCode()
        result = 31 * result + timersEnabled.hashCode()
        result = 31 * result + wikipediaEnabled.hashCode()
        result = 31 * result + (wikipediaEndpointUrl?.hashCode() ?: 0)
        result = 31 * result + wikipediaPinnedCertDersBase64.hashCode()
        result = 31 * result + braveSearchEnabled.hashCode()
        result = 31 * result + (braveApiKeyBytes?.contentHashCode() ?: 0)
        result = 31 * result + bravePreferences.hashCode()
        result = 31 * result + webFetchEnabled.hashCode()
        result = 31 * result + webFetchPreferences.hashCode()
        result = 31 * result + webFetchPinnedCerts.hashCode()
        result = 31 * result + createdAtWallMillis.hashCode()
        result = 31 * result + fireAtWallMillis.hashCode()
        result = 31 * result + unattendedDepth
        return result
    }

    /** Redacts prompt, label, staged chat history, system prompt, endpoints/domains and API key bytes. */
    override fun toString(): String =
        "ArmedJobBundle(jobId=$jobId, kind=$kind, modelId=$modelId, createsNewChat=$createsNewChat, " +
            "contextMode=$contextMode, stagedMessages=${stagedHistory.size}, " +
            "calculator=$calculatorEnabled, timers=$timersEnabled, wikipedia=$wikipediaEnabled, " +
            "braveSearch=$braveSearchEnabled, webFetch=$webFetchEnabled, " +
            "fireAtWallMillis=$fireAtWallMillis, unattendedDepth=$unattendedDepth)"

    companion object {
        const val SCHEMA_VERSION: Int = 1
    }
}

/**
 * Manages `files/armed-jobs/<jobId>.enc` bundles and their scoped per-job Keystore keys
 * (`proseplow.job.<jobId>`).
 *
 * Enforces immediate one-shot key destruction in [consumeOneShotJob]: unsealing a firing timer
 * deletes its Keystore key, its `.enc` bundle file and its `schedule.json` entry inside `finally`
 * before inference runs, so fired one-shot payloads can never be decrypted again.
 */
class ArmedJobStagingStore(
    private val directory: File,
    private val vault: KeyVault,
    val scheduleStore: ArmedScheduleStore,
) {

    /** Monotonic per-process mutation counter guarding cross-thread advance/retime hops. */
    private var nextMutationSeq: Long = 1L
    private val jobMutationSeq = HashMap<String, Long>()

    /** Result of advancing a firing recurring schedule on the I/O thread before main-thread confirmation. */
    data class RecurringAdvanceOutcome(
        val bundle: ArmedJobBundle,
        val updatedEntry: ArmedScheduleEntry,
        val mutationSeq: Long,
    )

    /** Result of retiming an armed recurring schedule on a wall-clock or time-zone change. */
    data class RetimedScheduleOutcome(
        val jobId: String,
        val nextFireAtWallMillis: Long,
        val mutationSeq: Long,
    )

    fun jobFile(jobId: String): File {
        require(KeyId.isValidJobId(jobId)) { "Invalid job id" }
        return File(directory, jobId + AppFiles.ENCRYPTED_SUFFIX)
    }

    /** Marker file created when restoring a backup with unexpired countdown timers awaiting per-job Keystore staging. */
    fun restoredTimersMarkerFile(): File = File(directory, TimerStore.RESTORED_TIMERS_MARKER)

    /** Creates a fresh per-job Keystore key, seals [bundle] to disk, records its schedule entry, and optionally registers its OS alarm. */
    @Synchronized
    @Throws(IOException::class)
    fun stageNewJob(
        bundle: ArmedJobBundle,
        recurrence: ScheduleCadence? = null,
        alarmRegistrar: TimerAlarmRegistrar? = null,
    ) {
        require(KeyId.isValidJobId(bundle.jobId)) { "Invalid job id" }
        vault.createJobKey(bundle.jobId)
        try {
            writeSealedBundle(bundle)
            scheduleStore.upsert(
                ArmedScheduleEntry(
                    jobId = bundle.jobId,
                    kind = bundle.kind,
                    fireAtWallMillis = bundle.fireAtWallMillis,
                    createdAtWallMillis = bundle.createdAtWallMillis,
                    recurrence = if (bundle.kind == ArmedScheduleEntry.KIND_SCHEDULE) recurrence else null,
                ),
            )
            jobMutationSeq[bundle.jobId] = nextMutationSeq++
            alarmRegistrar?.schedule(bundle.jobId, bundle.fireAtWallMillis)
        } catch (e: Exception) {
            destroyJob(bundle.jobId, alarmRegistrar)
            if (e is IOException) throw e
            throw IOException("Could not stage armed job", e)
        }
    }

    /**
     * Refreshes an already-armed [bundle] on disk (for example when locking refreshes
     * [LockedContextMode.RECENT_CONTEXT] recent chat context or when an enabled schedule is edited)
     * under its per-job Keystore key.
     *
     * Unless [allowCreateKeyIfMissing] is true (used only by `ScheduleStore` while holding its own
     * lock for an enabled schedule), this refuses to mint a new Keystore key if the job was already
     * destroyed.
     */
    @Synchronized
    @Throws(IOException::class)
    fun refreshExistingJob(
        bundle: ArmedJobBundle,
        recurrence: ScheduleCadence? = null,
        alarmRegistrar: TimerAlarmRegistrar? = null,
        allowCreateKeyIfMissing: Boolean = false,
    ) {
        require(KeyId.isValidJobId(bundle.jobId)) { "Invalid job id" }
        if (!vault.hasJobKey(bundle.jobId)) {
            if (!allowCreateKeyIfMissing) {
                throw IOException("Per-job Keystore key no longer exists for ${bundle.jobId}")
            }
            vault.createJobKey(bundle.jobId)
        }
        writeSealedBundle(bundle)
        scheduleStore.upsert(
            ArmedScheduleEntry(
                jobId = bundle.jobId,
                kind = bundle.kind,
                fireAtWallMillis = bundle.fireAtWallMillis,
                createdAtWallMillis = bundle.createdAtWallMillis,
                recurrence = if (bundle.kind == ArmedScheduleEntry.KIND_SCHEDULE) recurrence else null,
            ),
        )
        jobMutationSeq[bundle.jobId] = nextMutationSeq++
        alarmRegistrar?.schedule(bundle.jobId, bundle.fireAtWallMillis)
    }

    /**
     * Unseals an active recurring schedule's [ArmedJobBundle] without deleting its per-schedule
     * Keystore key or staged `.enc` file, and immediately advances its next scheduled timestamp in
     * `schedule.json` past [nowWallMillis] in [zone]. Returns null if the schedule was disabled,
     * deleted or unreadable.
     */
    @Synchronized
    fun openRecurringJobAndAdvance(
        jobId: String,
        nowWallMillis: Long,
        zone: ZoneId,
    ): RecurringAdvanceOutcome? {
        if (!KeyId.isValidJobId(jobId)) return null
        val entry = scheduleStore.read().entries.firstOrNull {
            it.jobId == jobId && it.kind == ArmedScheduleEntry.KIND_SCHEDULE
        } ?: return null
        val recurrence = entry.recurrence ?: return null
        if (!vault.hasJobKey(jobId) || !jobFile(jobId).isFile) return null
        val bundle = peekArmedBundle(jobId) ?: return null
        if (bundle.createdAtWallMillis != entry.createdAtWallMillis) {
            bundle.wipeSecrets()
            return null
        }
        val nextFireAt = recurrence.nextFireAfterReArm(
            nowMillis = nowWallMillis,
            scheduledFireMillis = entry.fireAtWallMillis,
            zone = zone,
            anchorWallMillis = entry.createdAtWallMillis,
        ) ?: run {
            bundle.wipeSecrets()
            return null
        }
        val updatedEntry = entry.copy(fireAtWallMillis = nextFireAt)
        val updatedBundle = bundle.copy(fireAtWallMillis = nextFireAt)
        return try {
            writeSealedBundle(updatedBundle)
            scheduleStore.upsert(updatedEntry)
            val seq = nextMutationSeq++
            jobMutationSeq[jobId] = seq
            RecurringAdvanceOutcome(
                bundle = updatedBundle,
                updatedEntry = updatedEntry,
                mutationSeq = seq,
            )
        } catch (e: IOException) {
            if (isKeyFailure(e) || !vault.hasJobKey(jobId) || !jobFile(jobId).isFile) {
                bundle.wipeSecrets()
                return null
            }
            val stillMatching = scheduleStore.read().entries.firstOrNull { it.jobId == jobId } == entry
            if (!stillMatching) {
                bundle.wipeSecrets()
                return null
            }
            try {
                scheduleStore.upsert(updatedEntry)
            } catch (_: IOException) {
                bundle.wipeSecrets()
                return null
            }
            val seq = nextMutationSeq++
            jobMutationSeq[jobId] = seq
            RecurringAdvanceOutcome(
                bundle = bundle,
                updatedEntry = updatedEntry,
                mutationSeq = seq,
            )
        }
    }

    /**
     * Verifies under the shared staging lock that [expectedEntry] at [expectedMutationSeq] is still
     * armed (neither paused, deleted nor superseded by an edit during an `ioDispatcher ->
     * mainDispatcher` hop) and atomically schedules its next OS alarm.
     */
    @Synchronized
    fun confirmRecurringAdvanceAndSchedule(
        expectedEntry: ArmedScheduleEntry,
        expectedMutationSeq: Long,
        alarmRegistrar: TimerAlarmRegistrar,
    ): Boolean {
        val jobId = expectedEntry.jobId
        if (!KeyId.isValidJobId(jobId)) return false
        if (jobMutationSeq[jobId] != expectedMutationSeq) return false
        if (!vault.hasJobKey(jobId) || !jobFile(jobId).isFile) return false
        val current = scheduleStore.read().entries.firstOrNull { it.jobId == jobId } ?: return false
        if (current != expectedEntry) return false
        alarmRegistrar.schedule(jobId, expectedEntry.fireAtWallMillis)
        return true
    }

    /**
     * True when [jobId] is still armed at [expectedMutationSeq] with [expectedFireAtWallMillis]
     * (used by `ScheduleStore.onScheduleAdvanced` so stale advances never overwrite a newer edit,
     * pause or deletion).
     */
    @Synchronized
    fun matchesRecurringAdvance(
        jobId: String,
        expectedFireAtWallMillis: Long,
        expectedMutationSeq: Long,
    ): Boolean {
        if (!KeyId.isValidJobId(jobId)) return false
        if (jobMutationSeq[jobId] != expectedMutationSeq) return false
        if (!vault.hasJobKey(jobId) || !jobFile(jobId).isFile) return false
        return scheduleStore.read().entries.firstOrNull { it.jobId == jobId }?.fireAtWallMillis == expectedFireAtWallMillis
    }

    /**
     * Atomically registers a post-boot OS alarm for [jobId] only if it is still armed in
     * `schedule.json` with an existing Keystore key and `.enc` bundle.
     */
    @Synchronized
    fun scheduleBootEntryIfArmed(
        jobId: String,
        nowWallMillis: Long,
        alarmRegistrar: TimerAlarmRegistrar,
    ) {
        if (!KeyId.isValidJobId(jobId)) return
        val current = scheduleStore.read().entries.firstOrNull { it.jobId == jobId } ?: return
        if (!vault.hasJobKey(jobId) || !jobFile(jobId).isFile) return
        alarmRegistrar.schedule(jobId, current.fireAtWallMillis.coerceAtLeast(nowWallMillis))
    }

    /**
     * Atomically registers an OS alarm for [jobId] only if it is still armed (and matches
     * [expectedFireAtWallMillis] when provided).
     */
    @Synchronized
    fun scheduleIfStillArmed(
        jobId: String,
        expectedFireAtWallMillis: Long? = null,
        alarmRegistrar: TimerAlarmRegistrar,
    ): Boolean {
        if (!KeyId.isValidJobId(jobId)) return false
        val current = scheduleStore.read().entries.firstOrNull { it.jobId == jobId } ?: return false
        if (expectedFireAtWallMillis != null && current.fireAtWallMillis != expectedFireAtWallMillis) return false
        if (!vault.hasJobKey(jobId) || !jobFile(jobId).isFile) return false
        alarmRegistrar.schedule(jobId, current.fireAtWallMillis)
        return true
    }

    /**
     * Atomically retimes [expectedEntry] on `ACTION_TIME_CHANGED` / `ACTION_TIMEZONE_CHANGED` if
     * and only if [expectedEntry] is still present unchanged in `schedule.json` and its per-job
     * Keystore key and `.enc` bundle still exist. Never creates a new Keystore key.
     */
    @Synchronized
    fun retimeExistingJobIfArmed(
        expectedEntry: ArmedScheduleEntry,
        nowWallMillis: Long,
        zone: ZoneId,
        alarmRegistrar: TimerAlarmRegistrar,
    ): RetimedScheduleOutcome? {
        val jobId = expectedEntry.jobId
        if (!KeyId.isValidJobId(jobId)) return null
        val current = scheduleStore.read().entries.firstOrNull { it.jobId == jobId } ?: return null
        if (current != expectedEntry) return null
        if (!vault.hasJobKey(jobId) || !jobFile(jobId).isFile) return null
        if (current.kind == ArmedScheduleEntry.KIND_SCHEDULE && current.recurrence != null) {
            val nextFire = current.recurrence.nextFireAfter(
                afterMillis = nowWallMillis,
                zone = zone,
                anchorWallMillis = current.createdAtWallMillis,
            ) ?: current.fireAtWallMillis.coerceAtLeast(nowWallMillis)
            val existingBundle = peekArmedBundle(jobId) ?: return null
            try {
                if (existingBundle.createdAtWallMillis != current.createdAtWallMillis) return null
                try {
                    writeSealedBundle(existingBundle.copy(fireAtWallMillis = nextFire))
                } catch (e: IOException) {
                    if (isKeyFailure(e) || !vault.hasJobKey(jobId) || !jobFile(jobId).isFile) {
                        return null
                    }
                }
                val updatedEntry = current.copy(fireAtWallMillis = nextFire)
                try {
                    scheduleStore.upsert(updatedEntry)
                } catch (_: IOException) {
                    return null
                }
                val seq = nextMutationSeq++
                jobMutationSeq[jobId] = seq
                alarmRegistrar.schedule(jobId, nextFire)
                return RetimedScheduleOutcome(
                    jobId = jobId,
                    nextFireAtWallMillis = nextFire,
                    mutationSeq = seq,
                )
            } finally {
                existingBundle.wipeSecrets()
            }
        }
        alarmRegistrar.schedule(jobId, current.fireAtWallMillis.coerceAtLeast(nowWallMillis))
        return null
    }

    private fun isKeyFailure(error: IOException): Boolean {
        val cause = error.cause
        return cause is KeyUnavailableException || cause is GeneralSecurityException
    }

    /**
     * Unseals and reads an armed bundle without deleting its Keystore key or staged file (used on
     * unlock so `TimerStore` can adopt surviving chained timers that were armed during a locked
     * wakeup run and have not fired yet).
     */
    @Synchronized
    fun peekArmedBundle(jobId: String): ArmedJobBundle? {
        if (!KeyId.isValidJobId(jobId)) return null
        val file = jobFile(jobId)
        if (!file.isFile) return null
        var plaintext: ByteArray? = null
        return try {
            val wrapped = file.readBytes()
            plaintext = vault.openWithJobKey(jobId, aadFor(jobId), wrapped)
            val decoded = json.decodeFromString(ArmedJobBundle.serializer(), plaintext.toString(Charsets.UTF_8))
            if (decoded.jobId == jobId) {
                decoded
            } else {
                decoded.wipeSecrets()
                null
            }
        } catch (_: KeyUnavailableException) {
            null
        } catch (_: UndecryptableException) {
            null
        } catch (_: IOException) {
            null
        } catch (_: SerializationException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        } finally {
            plaintext?.fill(0)
        }
    }

    /**
     * Unseals and immediately destroys a firing one-shot job (`proseplow.job.<jobId>` Keystore key,
     * `files/armed-jobs/<jobId>.enc`, and `schedule.json` entry). Returns null if the job was
     * already cancelled, already consumed, or unreadable.
     */
    @Synchronized
    fun consumeOneShotJob(jobId: String): ArmedJobBundle? {
        if (!KeyId.isValidJobId(jobId)) return null
        val file = jobFile(jobId)
        var plaintext: ByteArray? = null
        return try {
            if (!file.isFile) return null
            val wrapped = file.readBytes()
            plaintext = vault.openWithJobKey(jobId, aadFor(jobId), wrapped)
            val decoded = json.decodeFromString(ArmedJobBundle.serializer(), plaintext.toString(Charsets.UTF_8))
            if (decoded.jobId == jobId) {
                decoded
            } else {
                decoded.wipeSecrets()
                null
            }
        } catch (_: KeyUnavailableException) {
            null
        } catch (_: UndecryptableException) {
            null
        } catch (_: IOException) {
            null
        } catch (_: SerializationException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        } finally {
            plaintext?.fill(0)
            destroyJob(jobId)
        }
    }

    /** Deletes the schedule entry, staged `.enc` file, per-job Keystore key and optional OS alarm for [jobId]. */
    @Synchronized
    fun destroyJob(jobId: String, alarmRegistrar: TimerAlarmRegistrar? = null) {
        if (!KeyId.isValidJobId(jobId)) return
        nextMutationSeq++
        jobMutationSeq.remove(jobId)
        alarmRegistrar?.cancel(jobId)
        scheduleStore.remove(jobId)
        val file = jobFile(jobId)
        val temp = tempFileFor(file)
        val hadFile = file.exists() || temp.exists()
        temp.delete()
        file.delete()
        if (hadFile && directory.isDirectory) {
            syncDirectory(directory)
        }
        try {
            vault.deleteJobKey(jobId)
        } catch (_: Exception) {
            // Cleaned up again by pruneOrphanKeysAndFiles or vault.deleteAll.
        }
    }

    /**
     * Deletes any per-job Keystore keys, staged `.enc` files or leftover `.tmp` files that are not
     * referenced by [keepJobIds].
     */
    @Synchronized
    fun pruneOrphanKeysAndFiles(keepJobIds: Set<String> = scheduleStore.read().entries.mapTo(HashSet()) { it.jobId }) {
        var dirChanged = false
        for (candidate in directory.listFiles().orEmpty()) {
            val name = candidate.name
            when {
                name.endsWith(AppFiles.ENCRYPTED_SUFFIX + ".tmp") || name.endsWith(".json.tmp") -> {
                    dirChanged = candidate.delete() || dirChanged
                }
                name.endsWith(AppFiles.ENCRYPTED_SUFFIX) -> {
                    val id = name.removeSuffix(AppFiles.ENCRYPTED_SUFFIX)
                    if (id !in keepJobIds) {
                        dirChanged = candidate.delete() || dirChanged
                    }
                }
            }
        }
        if (dirChanged && directory.isDirectory) {
            syncDirectory(directory)
        }
        val vaultIds = try {
            vault.jobKeyIds()
        } catch (_: Exception) {
            emptySet()
        }
        for (jobId in vaultIds) {
            if (jobId !in keepJobIds) {
                try {
                    vault.deleteJobKey(jobId)
                } catch (_: Exception) {
                    // Best effort.
                }
            }
        }
    }

    @Throws(IOException::class)
    private fun writeSealedBundle(bundle: ArmedJobBundle) {
        val raw = json.encodeToString(ArmedJobBundle.serializer(), bundle).toByteArray(Charsets.UTF_8)
        val wrapped = try {
            vault.sealWithJobKey(bundle.jobId, aadFor(bundle.jobId), raw)
        } catch (e: Exception) {
            throw IOException("Per-job Keystore key could not seal bundle", e)
        } finally {
            raw.fill(0)
        }
        val target = jobFile(bundle.jobId)
        writeAtomically(target, wrapped)
        if (bundle.createdAtWallMillis > 0L) {
            setLastModifiedAtLeast(target, bundle.createdAtWallMillis)
        }
    }

    companion object {
        /** Maximum total character budget staged for recent chat context under [LockedContextMode.RECENT_CONTEXT]. */
        const val MAX_STAGED_CONTEXT_CHARS: Int = 96_000

        /** Maximum number of recent prompt messages staged under [LockedContextMode.RECENT_CONTEXT]. */
        const val MAX_STAGED_CONTEXT_MESSAGES: Int = 64

        fun aadFor(jobId: String): ByteArray = "proseplow:job:$jobId:v1".toByteArray(Charsets.UTF_8)

        /**
         * Builds an [ArmedJobBundle] for [record] from current [settings], [models], [contextLimits],
         * optional [targetSession] (for [LockedContextMode.RECENT_CONTEXT] staging),
         * [trustedCertificates] and [braveApiKey].
         */
        fun buildBundle(
            record: ArmedTimerRecord,
            settings: AppSettings,
            models: List<ModelSpec>,
            contextLimits: DeviceContextLimits,
            targetSession: ChatSession?,
            trustedCertificates: List<TrustedCertificate> = emptyList(),
            braveApiKey: BraveApiKeyProvider = BraveApiKeyProvider.None,
        ): ArmedJobBundle = buildUnifiedBundle(
            jobId = record.id,
            kind = ArmedScheduleEntry.KIND_TIMER,
            label = record.label,
            prompt = record.prompt,
            requestedModelId = record.modelId,
            targetChatId = record.targetChatId,
            createsNewChat = record.createsNewChat,
            ownerChatId = record.ownerChatId,
            contextMode = record.contextMode,
            createdAtWallMillis = record.createdAtWallMillis,
            fireAtWallMillis = record.fireAtWallMillis,
            unattendedDepth = record.unattendedDepth,
            settings = settings,
            models = models,
            contextLimits = contextLimits,
            targetSession = targetSession,
            trustedCertificates = trustedCertificates,
            braveApiKey = braveApiKey,
        )

        /**
         * Builds an [ArmedJobBundle] for an enabled [RecurringScheduleRecord] from current
         * [settings], [models], [contextLimits], optional [targetSession] (for
         * [LockedContextMode.RECENT_CONTEXT] staging), [trustedCertificates] and [braveApiKey].
         */
        fun buildScheduleBundle(
            record: RecurringScheduleRecord,
            settings: AppSettings,
            models: List<ModelSpec>,
            contextLimits: DeviceContextLimits,
            targetSession: ChatSession?,
            trustedCertificates: List<TrustedCertificate> = emptyList(),
            braveApiKey: BraveApiKeyProvider = BraveApiKeyProvider.None,
        ): ArmedJobBundle = buildUnifiedBundle(
            jobId = record.id,
            kind = ArmedScheduleEntry.KIND_SCHEDULE,
            label = record.label,
            prompt = record.prompt,
            requestedModelId = record.modelId,
            targetChatId = record.targetChatId,
            createsNewChat = record.createsNewChat,
            ownerChatId = record.ownerChatId,
            contextMode = record.contextMode,
            createdAtWallMillis = record.createdAtWallMillis,
            fireAtWallMillis = record.nextFireAtWallMillis,
            unattendedDepth = 0,
            settings = settings,
            models = models,
            contextLimits = contextLimits,
            targetSession = targetSession,
            trustedCertificates = trustedCertificates,
            braveApiKey = braveApiKey,
        )

        private fun buildUnifiedBundle(
            jobId: String,
            kind: String,
            label: String,
            prompt: String,
            requestedModelId: String,
            targetChatId: String,
            createsNewChat: Boolean,
            ownerChatId: String?,
            contextMode: LockedContextMode,
            createdAtWallMillis: Long,
            fireAtWallMillis: Long,
            unattendedDepth: Int,
            settings: AppSettings,
            models: List<ModelSpec>,
            contextLimits: DeviceContextLimits,
            targetSession: ChatSession?,
            trustedCertificates: List<TrustedCertificate>,
            braveApiKey: BraveApiKeyProvider,
        ): ArmedJobBundle {
            val model = models.firstOrNull { it.id == requestedModelId }
                ?: models.firstOrNull { it.id == ModelCatalog.default.id }
                ?: models.firstOrNull()
                ?: ModelCatalog.default
            val chosen = contextLimits.chosen(model, settings.contextTokens(model.id))
            val contextLimit = contextLimits.limit(model, chosen)
            val maxNewTokens = settings.maxNewTokens(model, contextLimit)
            val modelTools = if (model.supportsTools) settings.tools(model.id) else null
            val stagedHistory = if (!createsNewChat &&
                contextMode == LockedContextMode.RECENT_CONTEXT &&
                targetSession != null
            ) {
                val history = targetSession.promptHistory(
                    exactText = model.family.continuesText,
                    includeTools = model.supportsTools,
                ).messages
                val charBudget = minOf(MAX_STAGED_CONTEXT_CHARS, (contextLimit.toLong() * 4L).coerceAtMost(MAX_STAGED_CONTEXT_CHARS.toLong()).toInt())
                stageRecentPromptMessages(
                    messages = history,
                    maxChars = charBudget,
                    maxMessages = MAX_STAGED_CONTEXT_MESSAGES,
                ).map(StagedPromptMessage::from)
            } else {
                emptyList()
            }

            val allowWiki = model.supportsTools && modelTools?.wikipedia == true && settings.wikipediaAllowWhileLocked
            val endpoint = settings.wikipediaEndpoint
            val wikiPinnedDers = if (allowWiki && endpoint.isHttps) {
                trustedCertificates
                    .filter { it.host.equals(endpoint.host, ignoreCase = true) && it.port == endpoint.effectivePort }
                    .map { it.derBase64 }
            } else {
                emptyList()
            }

            val braveKeyCopy: ByteArray? = if (
                model.supportsTools &&
                modelTools?.braveSearch == true &&
                settings.braveSearch.allowWhileLocked &&
                braveApiKey.isConfigured
            ) {
                try {
                    braveApiKey.useKey { keyBytes ->
                        if (keyBytes.isNotEmpty()) keyBytes.copyOf() else null
                    }
                } catch (e: KeyDestroyedException) {
                    throw e
                } catch (_: Exception) {
                    null
                }
            } else {
                null
            }
            val allowBrave = braveKeyCopy != null && braveKeyCopy.isNotEmpty()
            val stagedBravePrefs = if (allowBrave) {
                settings.braveSearch.copy(alwaysAllow = true)
            } else {
                BraveSearchPreferences()
            }

            val allowWeb = model.supportsTools && modelTools?.webFetch == true && settings.webFetch.allowWhileLocked
            val stagedWebPrefs = if (allowWeb) settings.webFetch else WebFetchPreferences()
            val stagedWebCerts = if (allowWeb) {
                trustedCertificates
                    .filter { cert ->
                        (stagedWebPrefs.allowAllDomains || stagedWebPrefs.isDomainAllowed(cert.host)) &&
                            (!stagedWebPrefs.blockPrivateAddresses || !WebAddressGuard.isBlockedHostLiteral(cert.host))
                    }
                    .map { cert ->
                        StagedPinnedCertificate(
                            host = cert.host,
                            port = cert.port,
                            derBase64 = cert.derBase64,
                        )
                    }
            } else {
                emptyList()
            }

            return ArmedJobBundle(
                jobId = jobId,
                kind = kind,
                label = label,
                prompt = prompt,
                modelId = model.id,
                targetChatId = targetChatId,
                createsNewChat = createsNewChat,
                ownerChatId = ownerChatId,
                contextMode = contextMode,
                stagedHistory = stagedHistory,
                systemPrompt = settings.systemPrompt(model.id).ifEmpty { null },
                sampling = settings.sampling(model),
                maxNewTokens = maxNewTokens,
                maxContextTokens = chosen,
                calculatorEnabled = modelTools?.calculator == true,
                timersEnabled = modelTools?.timers == true,
                wikipediaEnabled = allowWiki,
                wikipediaEndpointUrl = if (allowWiki) endpoint.baseUrl else null,
                wikipediaPinnedCertDersBase64 = wikiPinnedDers,
                braveSearchEnabled = allowBrave,
                braveApiKeyBytes = if (allowBrave) braveKeyCopy else null,
                bravePreferences = stagedBravePrefs,
                webFetchEnabled = allowWeb,
                webFetchPreferences = stagedWebPrefs,
                webFetchPinnedCerts = stagedWebCerts,
                createdAtWallMillis = createdAtWallMillis,
                fireAtWallMillis = fireAtWallMillis,
                unattendedDepth = unattendedDepth,
            )
        }

        private val json = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
        }
    }
}

/**
 * Platform-free OS alarm registration seam used by [TimerStore] and `WakeupRunner`.
 */
interface TimerAlarmRegistrar {
    /** True when exact alarms are currently permitted by the OS and app settings. */
    fun canScheduleExactAlarms(): Boolean = true

    /** Registers or updates the OS wakeup alarm for [jobId] at [fireAtWallMillis]. */
    fun schedule(jobId: String, fireAtWallMillis: Long)

    /** Cancels any pending OS wakeup alarm for [jobId]. */
    fun cancel(jobId: String)

    object None : TimerAlarmRegistrar {
        override fun schedule(jobId: String, fireAtWallMillis: Long) = Unit
        override fun cancel(jobId: String) = Unit
    }
}

/**
 * Encrypted store of active countdown wakeup timers (`files/timers.enc`, purpose `timers`), paired
 * with [ArmedJobStagingStore] and [TimerAlarmRegistrar].
 *
 * Also implements [TimerBackend] for model tool calls (`timer_set`, `timer_list`, `timer_cancel`),
 * enforcing chat-scoped visibility and cancellation so one conversation never sees or cancels
 * timers belonging to another conversation.
 */
class TimerStore private constructor(
    private val file: SealedFile,
    private val writer: CoalescingWriter,
    private val stagingStore: ArmedJobStagingStore,
    private val alarmRegistrar: TimerAlarmRegistrar,
    private val settingsProvider: () -> AppSettings,
    private val trustedCertificatesProvider: () -> List<TrustedCertificate>,
    private val braveApiKeyProvider: BraveApiKeyProvider,
    private val models: List<ModelSpec>,
    private val contextLimits: DeviceContextLimits,
    private val loadChatSession: (String) -> ChatSession?,
    private val clock: Clock,
    private val ids: IdSource,
    private val onExactAlarmUsed: () -> Unit,
    initial: List<ArmedTimerRecord>,
) : TimerBackend {

    private val _timers = MutableStateFlow(sorted(initial))

    /** Active armed countdown timers, ordered soonest-firing first. */
    val timers: StateFlow<List<ArmedTimerRecord>> = _timers.asStateFlow()

    /** Outcome of creating a timer from the UI panel or a tool call. */
    sealed interface CreateResult {
        data class Created(val record: ArmedTimerRecord) : CreateResult
        data class Rejected(val reason: String) : CreateResult
    }

    /**
     * Arms a new one-shot wakeup timer from the **Schedules & Timers** UI panel (human-initiated,
     * `unattendedDepth = 0`).
     *
     * @param targetChatId existing chat identifier, or null to create a new chat when the timer fires.
     */
    @Synchronized
    fun createFromUi(
        label: String,
        durationSeconds: Long,
        prompt: String,
        modelId: String,
        targetChatId: String?,
        contextMode: LockedContextMode,
    ): CreateResult {
        val cleanPrompt = PromptWhitespace.strip(prompt)
        if (cleanPrompt.isEmpty() || cleanPrompt.length > TimerTools.MAX_PROMPT_CHARS) {
            return CreateResult.Rejected("Prompt must be non-empty and at most ${TimerTools.MAX_PROMPT_CHARS} characters.")
        }
        if (durationSeconds !in TimerTools.MIN_DURATION_SECONDS..TimerTools.MAX_DURATION_SECONDS) {
            return CreateResult.Rejected("Duration must be between ${TimerTools.MIN_DURATION_SECONDS} seconds and 30 days.")
        }
        val cleanLabel = label.trim().replace('\r', ' ').replace('\n', ' ').take(TimerTools.MAX_TIMER_LABEL_CHARS)
        val chosenModelId = models.firstOrNull { it.id == modelId }?.id
            ?: models.firstOrNull { it.id == ModelCatalog.default.id }?.id
            ?: models.firstOrNull()?.id
            ?: modelId
        val createsNew = targetChatId.isNullOrBlank()
        val resolvedTargetChatId = if (createsNew) newValidJobOrChatId() else targetChatId.trim()
        return armInternal(
            label = cleanLabel,
            durationSeconds = durationSeconds,
            prompt = cleanPrompt,
            modelId = chosenModelId,
            targetChatId = resolvedTargetChatId,
            createsNewChat = createsNew,
            ownerChatId = null,
            contextMode = if (createsNew) LockedContextMode.STANDALONE else contextMode,
            unattendedDepth = 0,
        )
    }

    override suspend fun setTimer(request: TimerSetRequest): TimerSetOutcome {
        val createsNew = request.targetContext == TimerTargetContext.NEW
        val targetChatId = if (createsNew) newValidJobOrChatId() else request.chatId
        val result = armInternal(
            label = request.label,
            durationSeconds = request.durationSeconds,
            prompt = request.prompt,
            modelId = request.modelId,
            targetChatId = targetChatId,
            createsNewChat = createsNew,
            ownerChatId = request.chatId,
            contextMode = if (createsNew) LockedContextMode.STANDALONE else LockedContextMode.RECENT_CONTEXT,
            unattendedDepth = request.unattendedDepth,
        )
        return when (result) {
            is CreateResult.Created -> TimerSetOutcome.Armed(result.record.toSummary(clock.nowMillis()))
            is CreateResult.Rejected -> TimerSetOutcome.Rejected(result.reason)
        }
    }

    override suspend fun listTimersForChat(chatId: String): List<ArmedTimerSummary> {
        val now = clock.nowMillis()
        return synchronized(this) {
            _timers.value
                .map { it.toSummary(now) }
                .filter { it.isVisibleToChat(chatId) }
        }
    }

    override suspend fun cancelTimerForChat(chatId: String, timerId: String): Boolean = synchronized(this) {
        val existing = _timers.value.firstOrNull { it.id == timerId } ?: return false
        val summary = existing.toSummary(clock.nowMillis())
        if (!summary.isVisibleToChat(chatId)) return false
        cancelTimer(timerId)
    }

    /** Cancels and deletes [timerId] (called from the UI panel or scoped tool cancellation). */
    @Synchronized
    fun cancelTimer(timerId: String): Boolean {
        val current = _timers.value
        if (current.none { it.id == timerId }) return false
        stagingStore.destroyJob(timerId, alarmRegistrar)
        val updated = current.filterNot { it.id == timerId }
        _timers.value = updated
        persist(updated, urgent = true)
        return true
    }

    /**
     * Removes a one-shot timer from the live store once `WakeupRunner` has consumed and executed it
     * while the app is unlocked.
     */
    @Synchronized
    fun markConsumed(timerId: String) {
        val current = _timers.value
        if (current.none { it.id == timerId }) return
        val updated = current.filterNot { it.id == timerId }
        _timers.value = updated
        persist(updated, urgent = true)
    }

    /**
     * Detaches any active timer targeting or owned by a deleted or expired chat [chatId] and
     * immediately re-seals its staged `files/armed-jobs/<jobId>.enc` bundle with empty
     * `stagedHistory` so messages of a deleted or expired chat never linger on disk.
     */
    @Synchronized
    fun onChatRemoved(chatId: String) {
        val current = _timers.value
        if (current.isEmpty()) return
        val currentSettings = settingsProvider()
        val certs = trustedCertificatesProvider()
        var changed = false
        val updated = current.map { record ->
            val targetsRemoved = !record.createsNewChat && record.targetChatId == chatId
            val ownedByRemoved = record.ownerChatId == chatId
            if (!targetsRemoved && !ownedByRemoved) {
                record
            } else {
                changed = true
                val detached = record.copy(
                    targetChatId = if (targetsRemoved) newValidJobOrChatId() else record.targetChatId,
                    createsNewChat = if (targetsRemoved) true else record.createsNewChat,
                    ownerChatId = if (ownedByRemoved) null else record.ownerChatId,
                    contextMode = if (targetsRemoved) LockedContextMode.STANDALONE else record.contextMode,
                )
                if (targetsRemoved) {
                    val refreshedBundle = try {
                        ArmedJobStagingStore.buildBundle(
                            record = detached,
                            settings = currentSettings,
                            models = models,
                            contextLimits = contextLimits,
                            targetSession = null,
                            trustedCertificates = certs,
                            braveApiKey = braveApiKeyProvider,
                        )
                    } catch (_: KeyDestroyedException) {
                        null
                    }
                    if (refreshedBundle != null) {
                        try {
                            stagingStore.refreshExistingJob(refreshedBundle)
                        } catch (_: IOException) {
                            // Best-effort disk update; refreshAllStagedBundles will also see createsNewChat = true.
                        } finally {
                            refreshedBundle.wipeSecrets()
                        }
                    }
                }
                detached
            }
        }
        if (changed) {
            _timers.value = updated
            persist(updated, urgent = true)
        }
    }

    /**
     * Refreshes all active staged job bundles in `files/armed-jobs/` right before locking so Option
     * A (`RECENT_CONTEXT`) snapshots reflect the latest turns and current model settings.
     */
    @Synchronized
    fun refreshAllStagedBundles() {
        val currentSettings = settingsProvider()
        val certs = trustedCertificatesProvider()
        for (record in _timers.value) {
            val bundle = try {
                val targetSession = if (!record.createsNewChat && record.contextMode == LockedContextMode.RECENT_CONTEXT) {
                    loadChatSession(record.targetChatId)
                } else {
                    null
                }
                ArmedJobStagingStore.buildBundle(
                    record = record,
                    settings = currentSettings,
                    models = models,
                    contextLimits = contextLimits,
                    targetSession = targetSession,
                    trustedCertificates = certs,
                    braveApiKey = braveApiKeyProvider,
                )
            } catch (_: KeyDestroyedException) {
                return
            }
            try {
                stagingStore.refreshExistingJob(bundle)
            } catch (_: IOException) {
                // Keep previously staged bundle if disk is temporarily full.
            } finally {
                bundle.wipeSecrets()
            }
        }
    }

    /** Re-registers all active armed timers with [alarmRegistrar] (for example after exact-alarm access changes). */
    @Synchronized
    fun rescheduleAllAlarms() {
        val list = _timers.value
        if (list.isEmpty()) return
        val exact = alarmRegistrar.canScheduleExactAlarms()
        var anyScheduled = false
        for (record in list) {
            anyScheduled = stagingStore.scheduleIfStillArmed(
                jobId = record.id,
                expectedFireAtWallMillis = record.fireAtWallMillis,
                alarmRegistrar = alarmRegistrar,
            ) || anyScheduled
        }
        if (exact && anyScheduled) onExactAlarmUsed()
    }

    @Synchronized
    private fun armInternal(
        label: String,
        durationSeconds: Long,
        prompt: String,
        modelId: String,
        targetChatId: String,
        createsNewChat: Boolean,
        ownerChatId: String?,
        contextMode: LockedContextMode,
        unattendedDepth: Int,
    ): CreateResult {
        val current = _timers.value
        val scheduledCount = maxOf(current.size, stagingStore.scheduleStore.read().entries.count { it.kind == ArmedScheduleEntry.KIND_TIMER })
        if (scheduledCount >= TimerTools.MAX_ACTIVE_TIMERS) {
            return CreateResult.Rejected("At most ${TimerTools.MAX_ACTIVE_TIMERS} active timers can be armed at once.")
        }
        val jobId = newValidJobOrChatId()
        val now = clock.nowMillis()
        val fireAt = now + durationSeconds * 1_000L
        val record = ArmedTimerRecord(
            id = jobId,
            label = label,
            prompt = prompt,
            modelId = modelId,
            targetChatId = targetChatId,
            createsNewChat = createsNewChat,
            ownerChatId = ownerChatId,
            contextMode = contextMode,
            durationSeconds = durationSeconds,
            createdAtWallMillis = now,
            fireAtWallMillis = fireAt,
            unattendedDepth = unattendedDepth,
        )
        val bundle = try {
            val targetSession = if (!createsNewChat && contextMode == LockedContextMode.RECENT_CONTEXT) {
                loadChatSession(targetChatId)
            } else {
                null
            }
            ArmedJobStagingStore.buildBundle(
                record = record,
                settings = settingsProvider(),
                models = models,
                contextLimits = contextLimits,
                targetSession = targetSession,
                trustedCertificates = trustedCertificatesProvider(),
                braveApiKey = braveApiKeyProvider,
            )
        } catch (_: IOException) {
            return CreateResult.Rejected("Timer could not be saved to encrypted storage.")
        }
        try {
            stagingStore.stageNewJob(bundle, alarmRegistrar = alarmRegistrar)
        } catch (_: IOException) {
            return CreateResult.Rejected("Timer could not be saved to encrypted storage.")
        } finally {
            bundle.wipeSecrets()
        }
        if (alarmRegistrar.canScheduleExactAlarms()) {
            onExactAlarmUsed()
        }
        val updated = sorted(current + record)
        _timers.value = updated
        persist(updated, urgent = true)
        return CreateResult.Created(record)
    }

    private fun newValidJobOrChatId(): String {
        val candidate = ids.newId().filter { it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' || it == '_' || it == '-' }.take(64)
        return candidate.ifEmpty { RandomIds.newId() }
    }

    private fun persist(records: List<ArmedTimerRecord>, urgent: Boolean) {
        if (records.isEmpty()) {
            writer.submit(WRITER_KEY, urgent) {
                file.removeKeepingUnreadCopy()
            }
            return
        }
        val encoded = encodeRecords(records)
        writer.submit(WRITER_KEY, urgent) {
            val bytes = encoded.toByteArray(Charsets.UTF_8)
            try {
                file.write(bytes)
            } finally {
                bytes.fill(0)
            }
        }
    }

    @Serializable
    private data class StoredTimers(
        val schemaVersion: Int = SCHEMA_VERSION,
        val timers: List<ArmedTimerRecord> = emptyList(),
    )

    companion object {
        const val WRITER_KEY: String = "timers"
        const val RESTORED_TIMERS_MARKER: String = "restored-timers.pending"
        private const val SCHEMA_VERSION: Int = 1

        private val json = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
        }

        private fun sorted(records: List<ArmedTimerRecord>): List<ArmedTimerRecord> =
            records.sortedWith(
                compareBy<ArmedTimerRecord> { it.fireAtWallMillis }
                    .thenBy { it.createdAtWallMillis }
                    .thenBy { it.id },
            )

        private fun encodeRecords(records: List<ArmedTimerRecord>): String =
            json.encodeToString(StoredTimers.serializer(), StoredTimers(timers = records))

        /**
         * Parses `timers.enc` plaintext during a backup restore, keeping only valid timers whose
         * [ArmedTimerRecord.fireAtWallMillis] lies strictly after [nowWallMillis] so restoring an
         * older backup never fires past-due one-shot countdown alarms. Returns null when no
         * unexpired timers remain, or throws [us.theworkmans.proseplow.security.InvalidBackupBundleException]
         * if [plaintext] is not a valid timers payload.
         */
        internal fun filterUnexpiredTimersPlaintext(plaintext: ByteArray, nowWallMillis: Long): ByteArray? {
            val parsed = try {
                json.decodeFromString(StoredTimers.serializer(), plaintext.toString(Charsets.UTF_8))
            } catch (e: SerializationException) {
                throw us.theworkmans.proseplow.security.InvalidBackupBundleException("Malformed timers record in backup", e)
            } catch (e: IllegalArgumentException) {
                throw us.theworkmans.proseplow.security.InvalidBackupBundleException("Invalid timers record in backup", e)
            }
            if (parsed.schemaVersion < 1) {
                throw us.theworkmans.proseplow.security.InvalidBackupBundleException("Invalid timers schema version")
            }
            val unexpired = parsed.timers
                .filter { KeyId.isValidJobId(it.id) && it.fireAtWallMillis > nowWallMillis }
                .distinctBy { it.id }
                .take(TimerTools.MAX_ACTIVE_TIMERS)
            if (unexpired.isEmpty()) return null
            return encodeRecords(sorted(unexpired)).toByteArray(Charsets.UTF_8)
        }

        /**
         * Opens `files/timers.enc`, reconciles it against `files/armed-jobs/schedule.json`
         * (dropping one-shot timers that already fired and consumed their staged job while locked,
         * and adopting any surviving chained timers set during a locked wakeup run whose bundle is
         * still armed!), prunes orphan Keystore job keys, and ensures OS alarms are registered.
         */
        @Throws(IOException::class)
        fun open(
            file: SealedFile,
            writer: CoalescingWriter,
            stagingStore: ArmedJobStagingStore,
            alarmRegistrar: TimerAlarmRegistrar,
            settingsProvider: () -> AppSettings,
            trustedCertificatesProvider: () -> List<TrustedCertificate> = { emptyList() },
            braveApiKeyProvider: BraveApiKeyProvider = BraveApiKeyProvider.None,
            models: List<ModelSpec>,
            contextLimits: DeviceContextLimits,
            loadChatSession: (String) -> ChatSession?,
            clock: Clock,
            ids: IdSource = RandomIds,
            onExactAlarmUsed: () -> Unit = {},
            survivingChatIds: Set<String>? = null,
        ): TimerStore {
            val storedRecords = when (val read = file.read()) {
                SealedRead.Missing -> emptyList()
                SealedRead.Undecryptable -> {
                    try {
                        file.keepCopy()
                    } catch (_: IOException) {
                        // Preserved on first write.
                    }
                    emptyList()
                }
                is SealedRead.Opened -> {
                    val parsed = try {
                        json.decodeFromString(StoredTimers.serializer(), read.plaintext.toString(Charsets.UTF_8))
                    } catch (_: SerializationException) {
                        null
                    } catch (_: IllegalArgumentException) {
                        null
                    } finally {
                        read.plaintext.fill(0)
                    }
                    if (parsed != null && parsed.schemaVersion <= SCHEMA_VERSION) {
                        file.contentUnderstood()
                        parsed.timers
                    } else {
                        try {
                            file.keepCopy()
                        } catch (_: IOException) {
                            // Preserved on first write.
                        }
                        parsed?.timers.orEmpty()
                    }
                }
            }

            val restoredMarker = stagingStore.restoredTimersMarkerFile()
            val reprovisionRestored = restoredMarker.isFile
            val nowMillis = clock.nowMillis()
            val scheduleEntries = stagingStore.scheduleStore.read().entries
            val activeTimerScheduleById = scheduleEntries
                .filter { it.kind == ArmedScheduleEntry.KIND_TIMER }
                .associateBy { it.jobId }
            val allScheduledIds = scheduleEntries.mapTo(HashSet()) { it.jobId }

            // Keep stored timers that are still armed in schedule.json (or unexpired restored
            // timers awaiting fresh per-job Keystore staging on the first unlock after a restore).
            val surviving = ArrayList<ArmedTimerRecord>()
            val knownIds = HashSet<String>()
            for (record in storedRecords) {
                if (!KeyId.isValidJobId(record.id) || record.id in knownIds) continue
                val armedInSchedule = record.id in activeTimerScheduleById
                val restoredUnexpired = reprovisionRestored && record.fireAtWallMillis > nowMillis
                if (armedInSchedule || restoredUnexpired) {
                    surviving += record
                    knownIds += record.id
                    if (restoredUnexpired) allScheduledIds += record.id
                }
            }

            // Adopt any chained timer armed while locked that is still pending in armed-jobs/.
            for ((jobId, entry) in activeTimerScheduleById) {
                if (jobId in knownIds) continue
                val jobFile = stagingStore.jobFile(jobId)
                if (!jobFile.isFile) {
                    stagingStore.destroyJob(jobId)
                    continue
                }
                val adopted = try {
                    val plain = stagingStore.peekArmedBundle(jobId)
                    try {
                        plain?.let { bundle ->
                            ArmedTimerRecord(
                                id = bundle.jobId,
                                label = bundle.label,
                                prompt = bundle.prompt,
                                modelId = bundle.modelId,
                                targetChatId = bundle.targetChatId,
                                createsNewChat = bundle.createsNewChat,
                                ownerChatId = bundle.ownerChatId,
                                contextMode = bundle.contextMode,
                                durationSeconds = ((bundle.fireAtWallMillis - bundle.createdAtWallMillis).coerceAtLeast(30_000L)) / 1_000L,
                                createdAtWallMillis = bundle.createdAtWallMillis,
                                fireAtWallMillis = bundle.fireAtWallMillis,
                                unattendedDepth = bundle.unattendedDepth,
                            )
                        }
                    } finally {
                        plain?.wipeSecrets()
                    }
                } catch (_: Exception) {
                    null
                }
                if (adopted != null) {
                    surviving += adopted
                    knownIds += jobId
                } else {
                    stagingStore.destroyJob(jobId)
                    allScheduledIds -= jobId
                }
            }

            stagingStore.pruneOrphanKeysAndFiles(allScheduledIds)

            val reconciled = if (survivingChatIds == null) {
                surviving
            } else {
                val currentSettings = settingsProvider()
                val certs = trustedCertificatesProvider()
                surviving.map { record ->
                    val targetsMissing = !record.createsNewChat && record.targetChatId !in survivingChatIds
                    val ownerMissing = record.ownerChatId != null && record.ownerChatId !in survivingChatIds
                    if (!targetsMissing && !ownerMissing) {
                        record
                    } else {
                        val freshTarget = if (targetsMissing) {
                            ids.newId().filter { it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' || it == '_' || it == '-' }.take(64).ifEmpty { RandomIds.newId() }
                        } else {
                            record.targetChatId
                        }
                        val detached = record.copy(
                            targetChatId = freshTarget,
                            createsNewChat = if (targetsMissing) true else record.createsNewChat,
                            ownerChatId = if (ownerMissing) null else record.ownerChatId,
                            contextMode = if (targetsMissing) LockedContextMode.STANDALONE else record.contextMode,
                        )
                        if (targetsMissing) {
                            val refreshedBundle = ArmedJobStagingStore.buildBundle(
                                record = detached,
                                settings = currentSettings,
                                models = models,
                                contextLimits = contextLimits,
                                targetSession = null,
                                trustedCertificates = certs,
                                braveApiKey = braveApiKeyProvider,
                            )
                            try {
                                stagingStore.refreshExistingJob(refreshedBundle)
                            } catch (_: IOException) {
                                // Best effort on open.
                            } finally {
                                refreshedBundle.wipeSecrets()
                            }
                        }
                        detached
                    }
                }
            }

            if (reprovisionRestored) {
                val currentSettings = settingsProvider()
                val certs = trustedCertificatesProvider()
                var allRestaged = true
                for (record in reconciled) {
                    val needsRestage = record.id !in activeTimerScheduleById ||
                        !stagingStore.jobFile(record.id).isFile ||
                        stagingStore.peekArmedBundle(record.id)?.also { it.wipeSecrets() } == null
                    if (needsRestage) {
                        val bundle = try {
                            val targetSession = if (!record.createsNewChat && record.contextMode == LockedContextMode.RECENT_CONTEXT) {
                                loadChatSession(record.targetChatId)
                            } else {
                                null
                            }
                            ArmedJobStagingStore.buildBundle(
                                record = record,
                                settings = currentSettings,
                                models = models,
                                contextLimits = contextLimits,
                                targetSession = targetSession,
                                trustedCertificates = certs,
                                braveApiKey = braveApiKeyProvider,
                            )
                        } catch (e: KeyDestroyedException) {
                            throw e
                        } catch (_: Exception) {
                            allRestaged = false
                            null
                        }
                        if (bundle != null) {
                            try {
                                stagingStore.stageNewJob(bundle)
                            } catch (_: Exception) {
                                allRestaged = false
                            } finally {
                                bundle.wipeSecrets()
                            }
                        }
                    }
                }
                if (allRestaged) {
                    restoredMarker.delete()
                }
            }

            val store = TimerStore(
                file = file,
                writer = writer,
                stagingStore = stagingStore,
                alarmRegistrar = alarmRegistrar,
                settingsProvider = settingsProvider,
                trustedCertificatesProvider = trustedCertificatesProvider,
                braveApiKeyProvider = braveApiKeyProvider,
                models = models,
                contextLimits = contextLimits,
                loadChatSession = loadChatSession,
                clock = clock,
                ids = ids,
                onExactAlarmUsed = onExactAlarmUsed,
                initial = reconciled,
            )
            val shouldRemoveEmptyFile = store.timers.value.isEmpty() && file.file.exists()
            if (shouldRemoveEmptyFile || (reconciled != storedRecords && (file.file.exists() || reconciled.isNotEmpty()))) {
                store.persist(store.timers.value, urgent = shouldRemoveEmptyFile)
            }
            for (record in store.timers.value) {
                stagingStore.scheduleIfStillArmed(
                    jobId = record.id,
                    expectedFireAtWallMillis = record.fireAtWallMillis,
                    alarmRegistrar = alarmRegistrar,
                )
            }
            return store
        }
    }
}
