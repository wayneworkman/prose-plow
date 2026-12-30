package us.theworkmans.proseplow.data

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import us.theworkmans.proseplow.core.brave.BraveApiKeyProvider
import us.theworkmans.proseplow.core.chat.ChatSession
import us.theworkmans.proseplow.core.chat.IdSource
import us.theworkmans.proseplow.core.chat.RandomIds
import us.theworkmans.proseplow.core.engine.DeviceContextLimits
import us.theworkmans.proseplow.core.model.ModelCatalog
import us.theworkmans.proseplow.core.model.ModelSpec
import us.theworkmans.proseplow.core.prompt.PromptWhitespace
import us.theworkmans.proseplow.core.tools.RecurringScheduleSummary
import us.theworkmans.proseplow.core.tools.ScheduleBackend
import us.theworkmans.proseplow.core.tools.ScheduleCadence
import us.theworkmans.proseplow.core.tools.ScheduleCreateOutcome
import us.theworkmans.proseplow.core.tools.ScheduleCreateRequest
import us.theworkmans.proseplow.core.tools.ScheduleTargetContext
import us.theworkmans.proseplow.core.tools.ScheduleTools
import us.theworkmans.proseplow.core.wikipedia.TrustedCertificate
import us.theworkmans.proseplow.security.KeyDestroyedException
import us.theworkmans.proseplow.security.KeyId
import java.io.IOException
import java.time.ZoneId

/**
 * Canonical user-editable record of one recurring background prompt schedule, stored encrypted
 * under the master data key in `files/schedules.enc` (purpose `schedules`).
 */
@Serializable
data class RecurringScheduleRecord(
    val id: String,
    val label: String = "",
    val prompt: String,
    val cadence: ScheduleCadence,
    val enabled: Boolean = true,
    val modelId: String,
    val targetChatId: String,
    val createsNewChat: Boolean = false,
    val ownerChatId: String? = null,
    val contextMode: LockedContextMode = LockedContextMode.RECENT_CONTEXT,
    val createdAtWallMillis: Long,
    val nextFireAtWallMillis: Long,
) {
    /** Converts this record into a chat-scoped [RecurringScheduleSummary]. */
    fun toSummary(): RecurringScheduleSummary = RecurringScheduleSummary(
        id = id,
        label = label,
        prompt = prompt,
        cadence = cadence,
        enabled = enabled,
        targetContext = if (createsNewChat) ScheduleTargetContext.NEW else ScheduleTargetContext.OWN,
        ownerChatId = ownerChatId,
        targetChatId = if (createsNewChat) null else targetChatId,
        nextFireAtWallMillis = nextFireAtWallMillis,
    )
}

/**
 * Encrypted store of recurring background prompt schedules (`files/schedules.enc`, purpose
 * `schedules`), paired with [ArmedJobStagingStore] and [TimerAlarmRegistrar].
 *
 * Key invariants:
 * - Each **enabled** schedule holds a non-user-authenticated per-schedule Keystore key
 *   (`proseplow.job.<scheduleId>`) sealing its [ArmedJobBundle] in
 *   `files/armed-jobs/<scheduleId>.enc` and a minimal timing entry (`kind = "schedule"`,
 *   non-secret `recurrence`) in `files/armed-jobs/schedule.json`.
 * - Disabling (`enabled = false`) or deleting a schedule immediately cancels its OS alarm and
 *   destroys `proseplow.job.<scheduleId>`, `files/armed-jobs/<scheduleId>.enc`, and its
 *   `schedule.json` entry.
 * - Model tool calls ([ScheduleBackend]) are strictly scoped to the calling conversation and are
 *   refused during unattended background wakeups.
 */
class ScheduleStore private constructor(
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
    private val wallClockMillis: () -> Long,
    private val zoneProvider: () -> ZoneId,
    private val ids: IdSource,
    private val onExactAlarmUsed: () -> Unit,
    initial: List<RecurringScheduleRecord>,
) : ScheduleBackend {

    private val _schedules = MutableStateFlow(sorted(initial))

    /** Saved recurring schedules (enabled first in soonest-firing order, then paused). */
    val schedules: StateFlow<List<RecurringScheduleRecord>> = _schedules.asStateFlow()

    /** Outcome of creating or editing a schedule. */
    sealed interface SaveResult {
        data class Saved(val record: RecurringScheduleRecord) : SaveResult
        data class Rejected(val reason: String) : SaveResult
    }

    /**
     * Creates a new recurring schedule from the **Schedules & Timers** UI panel.
     *
     * @param targetChatId existing chat identifier, or null to open a new chat on each run.
     */
    @Synchronized
    fun createFromUi(
        label: String,
        cadence: ScheduleCadence,
        prompt: String,
        modelId: String,
        targetChatId: String?,
        contextMode: LockedContextMode,
        enabled: Boolean = true,
    ): SaveResult {
        val cleanPrompt = PromptWhitespace.strip(prompt)
        if (cleanPrompt.isEmpty() || cleanPrompt.length > ScheduleTools.MAX_PROMPT_CHARS) {
            return SaveResult.Rejected("Prompt must be non-empty and at most ${ScheduleTools.MAX_PROMPT_CHARS} characters.")
        }
        if (!cadence.isValid()) {
            return SaveResult.Rejected("Enter a valid schedule cadence.")
        }
        val current = _schedules.value
        if (current.size >= MAX_STORED_SCHEDULES) {
            return SaveResult.Rejected("At most $MAX_STORED_SCHEDULES recurring schedules can be saved.")
        }
        if (enabled && activeEnabledCount(current) >= ScheduleTools.MAX_ACTIVE_SCHEDULES) {
            return SaveResult.Rejected("At most ${ScheduleTools.MAX_ACTIVE_SCHEDULES} active recurring schedules can be enabled at once.")
        }
        val now = wallClockMillis().coerceAtLeast(1L)
        val nextFire = cadence.nextFireAfter(now, zoneProvider(), anchorWallMillis = now)
            ?: return SaveResult.Rejected("Schedule cadence has no future occurrence.")
        val cleanLabel = label.trim().replace('\r', ' ').replace('\n', ' ').take(ScheduleTools.MAX_SCHEDULE_LABEL_CHARS)
        val chosenModel = resolveModel(modelId)
        val createsNew = targetChatId.isNullOrBlank()
        val resolvedTargetChatId = if (createsNew) newValidJobOrChatId() else targetChatId.trim()
        val jobId = newValidJobOrChatId()
        val record = RecurringScheduleRecord(
            id = jobId,
            label = cleanLabel,
            prompt = cleanPrompt,
            cadence = cadence,
            enabled = enabled,
            modelId = chosenModel.id,
            targetChatId = resolvedTargetChatId,
            createsNewChat = createsNew,
            ownerChatId = null,
            contextMode = if (createsNew) LockedContextMode.STANDALONE else contextMode,
            createdAtWallMillis = now,
            nextFireAtWallMillis = nextFire,
        )
        if (enabled) {
            if (!stageAndSchedule(record, isNew = true)) {
                return SaveResult.Rejected("Schedule could not be saved to encrypted storage.")
            }
        }
        val updated = sorted(current + record)
        _schedules.value = updated
        persist(updated, urgent = true)
        return SaveResult.Saved(record)
    }

    /**
     * Updates an existing recurring schedule [scheduleId] from the **Schedules & Timers** UI panel.
     */
    @Synchronized
    fun updateFromUi(
        scheduleId: String,
        label: String,
        cadence: ScheduleCadence,
        prompt: String,
        modelId: String,
        targetChatId: String?,
        contextMode: LockedContextMode,
    ): SaveResult {
        val current = _schedules.value
        val existing = current.firstOrNull { it.id == scheduleId }
            ?: return SaveResult.Rejected("That schedule no longer exists.")
        val cleanPrompt = PromptWhitespace.strip(prompt)
        if (cleanPrompt.isEmpty() || cleanPrompt.length > ScheduleTools.MAX_PROMPT_CHARS) {
            return SaveResult.Rejected("Prompt must be non-empty and at most ${ScheduleTools.MAX_PROMPT_CHARS} characters.")
        }
        if (!cadence.isValid()) {
            return SaveResult.Rejected("Enter a valid schedule cadence.")
        }
        val now = wallClockMillis().coerceAtLeast(1L)
        val nextFire = cadence.nextFireAfter(now, zoneProvider(), anchorWallMillis = now)
            ?: return SaveResult.Rejected("Schedule cadence has no future occurrence.")
        val cleanLabel = label.trim().replace('\r', ' ').replace('\n', ' ').take(ScheduleTools.MAX_SCHEDULE_LABEL_CHARS)
        val chosenModel = resolveModel(modelId)
        val createsNew = targetChatId.isNullOrBlank()
        val resolvedTargetChatId = when {
            !createsNew -> targetChatId.trim()
            existing.createsNewChat -> existing.targetChatId
            else -> newValidJobOrChatId()
        }
        val updatedRecord = existing.copy(
            label = cleanLabel,
            prompt = cleanPrompt,
            cadence = cadence,
            modelId = chosenModel.id,
            targetChatId = resolvedTargetChatId,
            createsNewChat = createsNew,
            contextMode = if (createsNew) LockedContextMode.STANDALONE else contextMode,
            createdAtWallMillis = if (cadence != existing.cadence) now else existing.createdAtWallMillis,
            nextFireAtWallMillis = nextFire,
        )
        if (updatedRecord.enabled) {
            if (!stageAndSchedule(updatedRecord, isNew = false)) {
                return SaveResult.Rejected("Schedule could not be saved to encrypted storage.")
            }
        } else {
            stagingStore.destroyJob(scheduleId, alarmRegistrar)
        }
        val updatedList = sorted(current.map { if (it.id == scheduleId) updatedRecord else it })
        _schedules.value = updatedList
        persist(updatedList, urgent = true)
        return SaveResult.Saved(updatedRecord)
    }

    /**
     * Enables or pauses [scheduleId]. Disabling immediately destroys `proseplow.job.<scheduleId>`,
     * `files/armed-jobs/<scheduleId>.enc`, its `schedule.json` entry and its pending OS alarm;
     * re-enabling generates a fresh per-schedule Keystore key, stages the bundle and registers the
     * next future OS alarm.
     */
    @Synchronized
    fun setEnabled(scheduleId: String, enabled: Boolean): SaveResult {
        val current = _schedules.value
        val existing = current.firstOrNull { it.id == scheduleId }
            ?: return SaveResult.Rejected("That schedule no longer exists.")
        if (existing.enabled == enabled) {
            return SaveResult.Saved(existing)
        }
        if (!enabled) {
            stagingStore.destroyJob(scheduleId, alarmRegistrar)
            val paused = existing.copy(enabled = false)
            val updatedList = sorted(current.map { if (it.id == scheduleId) paused else it })
            _schedules.value = updatedList
            persist(updatedList, urgent = true)
            return SaveResult.Saved(paused)
        }
        if (activeEnabledCount(current) >= ScheduleTools.MAX_ACTIVE_SCHEDULES) {
            return SaveResult.Rejected("At most ${ScheduleTools.MAX_ACTIVE_SCHEDULES} active recurring schedules can be enabled at once.")
        }
        val now = wallClockMillis().coerceAtLeast(1L)
        val nextFire = existing.cadence.nextFireAfter(
            afterMillis = now,
            zone = zoneProvider(),
            anchorWallMillis = existing.createdAtWallMillis,
        ) ?: return SaveResult.Rejected("Schedule cadence has no future occurrence.")
        val resumed = existing.copy(enabled = true, nextFireAtWallMillis = nextFire)
        if (!stageAndSchedule(resumed, isNew = true)) {
            return SaveResult.Rejected("Schedule could not be armed in encrypted storage.")
        }
        val updatedList = sorted(current.map { if (it.id == scheduleId) resumed else it })
        _schedules.value = updatedList
        persist(updatedList, urgent = true)
        return SaveResult.Saved(resumed)
    }

    /** Permanently deletes [scheduleId], cancelling its alarm and destroying its Keystore key and staged file. */
    @Synchronized
    fun deleteSchedule(scheduleId: String): Boolean {
        val current = _schedules.value
        if (current.none { it.id == scheduleId }) return false
        stagingStore.destroyJob(scheduleId, alarmRegistrar)
        val updated = current.filterNot { it.id == scheduleId }
        _schedules.value = updated
        persist(updated, urgent = true)
        return true
    }

    override suspend fun createSchedule(request: ScheduleCreateRequest): ScheduleCreateOutcome = synchronized(this) {
        val current = _schedules.value
        if (current.size >= MAX_STORED_SCHEDULES || activeEnabledCount(current) >= ScheduleTools.MAX_ACTIVE_SCHEDULES) {
            return@synchronized ScheduleCreateOutcome.Rejected(
                "At most ${ScheduleTools.MAX_ACTIVE_SCHEDULES} active recurring schedules can be enabled at once.",
            )
        }
        val now = wallClockMillis().coerceAtLeast(1L)
        val nextFire = request.cadence.nextFireAfter(now, zoneProvider(), anchorWallMillis = now)
            ?: return@synchronized ScheduleCreateOutcome.Rejected("Schedule cadence has no future occurrence.")
        val chosenModel = resolveModel(request.modelId)
        val createsNew = request.targetContext == ScheduleTargetContext.NEW
        val targetChatId = if (createsNew) newValidJobOrChatId() else request.chatId
        val record = RecurringScheduleRecord(
            id = newValidJobOrChatId(),
            label = request.label,
            prompt = request.prompt,
            cadence = request.cadence,
            enabled = true,
            modelId = chosenModel.id,
            targetChatId = targetChatId,
            createsNewChat = createsNew,
            ownerChatId = request.chatId,
            contextMode = if (createsNew) LockedContextMode.STANDALONE else LockedContextMode.RECENT_CONTEXT,
            createdAtWallMillis = now,
            nextFireAtWallMillis = nextFire,
        )
        if (!stageAndSchedule(record, isNew = true)) {
            return@synchronized ScheduleCreateOutcome.Rejected("Schedule could not be saved to encrypted storage.")
        }
        val updated = sorted(current + record)
        _schedules.value = updated
        persist(updated, urgent = true)
        ScheduleCreateOutcome.Created(record.toSummary())
    }

    override suspend fun listSchedulesForChat(chatId: String): List<RecurringScheduleSummary> = synchronized(this) {
        _schedules.value
            .map(RecurringScheduleRecord::toSummary)
            .filter { it.isVisibleToChat(chatId) }
    }

    override suspend fun deleteScheduleForChat(chatId: String, scheduleId: String): Boolean = synchronized(this) {
        val existing = _schedules.value.firstOrNull { it.id == scheduleId } ?: return false
        if (!existing.toSummary().isVisibleToChat(chatId)) return false
        deleteSchedule(scheduleId)
    }

    /**
     * Updates the live unlocked store when `WakeupRunner` advances [scheduleId] to
     * [nextFireAtWallMillis] at [expectedMutationSeq] upon firing or time-change retiming.
     */
    @Synchronized
    fun onScheduleAdvanced(
        scheduleId: String,
        nextFireAtWallMillis: Long,
        expectedMutationSeq: Long,
    ) {
        if (!stagingStore.matchesRecurringAdvance(scheduleId, nextFireAtWallMillis, expectedMutationSeq)) {
            return
        }
        val current = _schedules.value
        val existing = current.firstOrNull { it.id == scheduleId && it.enabled } ?: return
        if (existing.nextFireAtWallMillis == nextFireAtWallMillis) return
        val updated = sorted(
            current.map {
                if (it.id == scheduleId) it.copy(nextFireAtWallMillis = nextFireAtWallMillis) else it
            },
        )
        _schedules.value = updated
        persist(updated, urgent = true)
    }

    /**
     * Detaches any saved schedule targeting or owned by a deleted or expired chat [chatId], and
     * immediately re-seals any enabled schedule's staged `files/armed-jobs/<scheduleId>.enc`
     * bundle with empty `stagedHistory` so deleted chat turns never linger on disk.
     */
    @Synchronized
    fun onChatRemoved(chatId: String) {
        val current = _schedules.value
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
                if (targetsRemoved && detached.enabled) {
                    val refreshedBundle = try {
                        ArmedJobStagingStore.buildScheduleBundle(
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
                            stagingStore.refreshExistingJob(refreshedBundle, recurrence = detached.cadence)
                        } catch (_: IOException) {
                            // Best-effort disk update; refreshAllStagedBundles also sees createsNewChat = true.
                        } finally {
                            refreshedBundle.wipeSecrets()
                        }
                    }
                }
                detached
            }
        }
        if (changed) {
            _schedules.value = sorted(updated)
            persist(_schedules.value, urgent = true)
        }
    }

    /**
     * Refreshes all enabled staged schedule bundles in `files/armed-jobs/` right before locking so
     * [LockedContextMode.RECENT_CONTEXT] snapshots reflect the latest turns, model settings, and
     * opted-in Wikipedia endpoint / pinned certificates.
     */
    @Synchronized
    fun refreshAllStagedBundles() {
        val currentSettings = settingsProvider()
        val certs = trustedCertificatesProvider()
        for (record in _schedules.value) {
            if (!record.enabled) continue
            val bundle = try {
                val targetSession = if (!record.createsNewChat && record.contextMode == LockedContextMode.RECENT_CONTEXT) {
                    loadChatSession(record.targetChatId)
                } else {
                    null
                }
                ArmedJobStagingStore.buildScheduleBundle(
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
                stagingStore.refreshExistingJob(bundle, recurrence = record.cadence)
            } catch (_: IOException) {
                // Keep previously staged bundle if disk is temporarily full.
            } finally {
                bundle.wipeSecrets()
            }
        }
    }

    /**
     * Re-registers all enabled recurring schedules with [alarmRegistrar] (for example when
     * exact-alarm access changes, or with [recomputeFromWallClock] true when the phone's clock or
     * time zone changes).
     */
    @Synchronized
    fun rescheduleAllAlarms(recomputeFromWallClock: Boolean = false) {
        val current = _schedules.value
        val enabledList = current.filter { it.enabled }
        if (enabledList.isEmpty()) return
        val now = wallClockMillis().coerceAtLeast(1L)
        val zone = zoneProvider()
        var changed = false
        val updated = if (recomputeFromWallClock) {
            val currentSettings = settingsProvider()
            val certs = trustedCertificatesProvider()
            current.map { record ->
                if (!record.enabled) {
                    record
                } else {
                    val nextFire = record.cadence.nextFireAfter(
                        afterMillis = now,
                        zone = zone,
                        anchorWallMillis = record.createdAtWallMillis,
                    ) ?: record.nextFireAtWallMillis
                    val moved = if (nextFire != record.nextFireAtWallMillis) {
                        changed = true
                        record.copy(nextFireAtWallMillis = nextFire)
                    } else {
                        record
                    }
                    val bundle = try {
                        val targetSession = if (!moved.createsNewChat && moved.contextMode == LockedContextMode.RECENT_CONTEXT) {
                            loadChatSession(moved.targetChatId)
                        } else {
                            null
                        }
                        ArmedJobStagingStore.buildScheduleBundle(
                            record = moved,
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
                        stagingStore.refreshExistingJob(
                            bundle,
                            recurrence = moved.cadence,
                            alarmRegistrar = alarmRegistrar,
                            allowCreateKeyIfMissing = true,
                        )
                    } catch (_: IOException) {
                        // Best effort.
                    } finally {
                        bundle.wipeSecrets()
                    }
                    moved
                }
            }
        } else {
            for (record in enabledList) {
                stagingStore.scheduleIfStillArmed(
                    jobId = record.id,
                    expectedFireAtWallMillis = record.nextFireAtWallMillis,
                    alarmRegistrar = alarmRegistrar,
                )
            }
            current
        }
        if (changed) {
            _schedules.value = sorted(updated)
            persist(_schedules.value, urgent = true)
        }
        if (alarmRegistrar.canScheduleExactAlarms()) {
            onExactAlarmUsed()
        }
    }

    private fun activeEnabledCount(current: List<RecurringScheduleRecord>): Int {
        val inMemoryEnabled = current.count { it.enabled }
        val inScheduleIndex = stagingStore.scheduleStore.read().entries.count {
            it.kind == ArmedScheduleEntry.KIND_SCHEDULE
        }
        return maxOf(inMemoryEnabled, inScheduleIndex)
    }

    private fun resolveModel(modelId: String): ModelSpec =
        models.firstOrNull { it.id == modelId }
            ?: models.firstOrNull { it.id == ModelCatalog.default.id }
            ?: models.firstOrNull()
            ?: ModelCatalog.default

    private fun stageAndSchedule(record: RecurringScheduleRecord, isNew: Boolean): Boolean {
        val bundle = try {
            val targetSession = if (!record.createsNewChat && record.contextMode == LockedContextMode.RECENT_CONTEXT) {
                loadChatSession(record.targetChatId)
            } else {
                null
            }
            ArmedJobStagingStore.buildScheduleBundle(
                record = record,
                settings = settingsProvider(),
                models = models,
                contextLimits = contextLimits,
                targetSession = targetSession,
                trustedCertificates = trustedCertificatesProvider(),
                braveApiKey = braveApiKeyProvider,
            )
        } catch (_: IOException) {
            return false
        }
        try {
            if (isNew) {
                stagingStore.stageNewJob(
                    bundle,
                    recurrence = record.cadence,
                    alarmRegistrar = alarmRegistrar,
                )
            } else {
                stagingStore.refreshExistingJob(
                    bundle,
                    recurrence = record.cadence,
                    alarmRegistrar = alarmRegistrar,
                    allowCreateKeyIfMissing = true,
                )
            }
        } catch (_: IOException) {
            return false
        } finally {
            bundle.wipeSecrets()
        }
        if (alarmRegistrar.canScheduleExactAlarms()) {
            onExactAlarmUsed()
        }
        return true
    }

    private fun newValidJobOrChatId(): String {
        val candidate = ids.newId().filter { it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' || it == '_' || it == '-' }.take(64)
        return candidate.ifEmpty { RandomIds.newId() }
    }

    private fun persist(records: List<RecurringScheduleRecord>, urgent: Boolean) {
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
    private data class StoredSchedules(
        val schemaVersion: Int = SCHEMA_VERSION,
        val schedules: List<RecurringScheduleRecord> = emptyList(),
    )

    companion object {
        const val WRITER_KEY: String = "schedules"
        const val MAX_STORED_SCHEDULES: Int = 64
        private const val SCHEMA_VERSION: Int = 1

        private val json = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
        }

        private fun sorted(records: List<RecurringScheduleRecord>): List<RecurringScheduleRecord> =
            records.sortedWith(
                compareByDescending<RecurringScheduleRecord> { it.enabled }
                    .thenBy { if (it.enabled) it.nextFireAtWallMillis else Long.MAX_VALUE }
                    .thenBy { it.createdAtWallMillis }
                    .thenBy { it.id },
            )

        private fun encodeRecords(records: List<RecurringScheduleRecord>): String =
            json.encodeToString(StoredSchedules.serializer(), StoredSchedules(schedules = records))

        /**
         * Opens `files/schedules.enc`, reconciles enabled and paused schedules against
         * `files/armed-jobs/schedule.json` and [survivingChatIds], destroys any orphaned recurring
         * `schedule.json` entries, and ensures OS alarms are registered for enabled schedules.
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
            wallClockMillis: () -> Long,
            zoneProvider: () -> ZoneId = ZoneId::systemDefault,
            ids: IdSource = RandomIds,
            onExactAlarmUsed: () -> Unit = {},
            survivingChatIds: Set<String>? = null,
        ): ScheduleStore {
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
                        json.decodeFromString(StoredSchedules.serializer(), read.plaintext.toString(Charsets.UTF_8))
                    } catch (_: SerializationException) {
                        null
                    } catch (_: IllegalArgumentException) {
                        null
                    } finally {
                        read.plaintext.fill(0)
                    }
                    if (parsed != null && parsed.schemaVersion <= SCHEMA_VERSION) {
                        file.contentUnderstood()
                        parsed.schedules
                    } else {
                        try {
                            file.keepCopy()
                        } catch (_: IOException) {
                            // Preserved on first write.
                        }
                        parsed?.schedules.orEmpty()
                    }
                }
            }

            val now = wallClockMillis().coerceAtLeast(1L)
            val zone = zoneProvider()
            val currentSettings = settingsProvider()
            val certs = trustedCertificatesProvider()
            val activeScheduleEntriesById = stagingStore.scheduleStore.read().entries
                .filter { it.kind == ArmedScheduleEntry.KIND_SCHEDULE }
                .associateBy { it.jobId }

            val validRecords = storedRecords
                .filter { KeyId.isValidJobId(it.id) && it.cadence.isValid() }
                .distinctBy { it.id }

            val enabledKnownIds = HashSet<String>()
            val reconciled = validRecords.map { rawRecord ->
                val targetsMissing = survivingChatIds != null &&
                    !rawRecord.createsNewChat &&
                    rawRecord.targetChatId !in survivingChatIds
                val ownerMissing = survivingChatIds != null &&
                    rawRecord.ownerChatId != null &&
                    rawRecord.ownerChatId !in survivingChatIds
                val chatReconciled = if (!targetsMissing && !ownerMissing) {
                    rawRecord
                } else {
                    val freshTarget = if (targetsMissing) {
                        ids.newId().filter { it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' || it == '_' || it == '-' }.take(64).ifEmpty { RandomIds.newId() }
                    } else {
                        rawRecord.targetChatId
                    }
                    rawRecord.copy(
                        targetChatId = freshTarget,
                        createsNewChat = if (targetsMissing) true else rawRecord.createsNewChat,
                        ownerChatId = if (ownerMissing) null else rawRecord.ownerChatId,
                        contextMode = if (targetsMissing) LockedContextMode.STANDALONE else rawRecord.contextMode,
                    )
                }

                if (!chatReconciled.enabled) {
                    if (chatReconciled.id in activeScheduleEntriesById) {
                        stagingStore.destroyJob(chatReconciled.id, alarmRegistrar)
                    }
                    chatReconciled
                } else {
                    enabledKnownIds += chatReconciled.id
                    val stagedEntry = activeScheduleEntriesById[chatReconciled.id]
                    val resolvedNextFire = when {
                        stagedEntry != null && stagedEntry.fireAtWallMillis > now -> stagedEntry.fireAtWallMillis
                        chatReconciled.nextFireAtWallMillis > now -> chatReconciled.nextFireAtWallMillis
                        else -> chatReconciled.cadence.nextFireAfter(
                            afterMillis = now,
                            zone = zone,
                            anchorWallMillis = chatReconciled.createdAtWallMillis,
                        ) ?: chatReconciled.nextFireAtWallMillis
                    }
                    val updatedRecord = chatReconciled.copy(nextFireAtWallMillis = resolvedNextFire)
                    val needsRestage = targetsMissing ||
                        stagedEntry == null ||
                        stagedEntry.fireAtWallMillis != resolvedNextFire ||
                        !stagingStore.jobFile(updatedRecord.id).isFile ||
                        stagingStore.peekArmedBundle(updatedRecord.id)?.also { it.wipeSecrets() } == null
                    if (needsRestage) {
                        val targetSession = if (!updatedRecord.createsNewChat && updatedRecord.contextMode == LockedContextMode.RECENT_CONTEXT) {
                            try {
                                loadChatSession(updatedRecord.targetChatId)
                            } catch (e: KeyDestroyedException) {
                                throw e
                            } catch (_: IOException) {
                                null
                            }
                        } else {
                            null
                        }
                        val bundle = ArmedJobStagingStore.buildScheduleBundle(
                            record = updatedRecord,
                            settings = currentSettings,
                            models = models,
                            contextLimits = contextLimits,
                            targetSession = targetSession,
                            trustedCertificates = certs,
                            braveApiKey = braveApiKeyProvider,
                        )
                        try {
                            stagingStore.refreshExistingJob(
                                bundle,
                                recurrence = updatedRecord.cadence,
                                allowCreateKeyIfMissing = true,
                            )
                        } catch (_: IOException) {
                            // Best effort on open.
                        } finally {
                            bundle.wipeSecrets()
                        }
                    }
                    updatedRecord
                }
            }

            // Destroy any orphaned recurring schedule entries not present as enabled in schedules.enc.
            for (jobId in activeScheduleEntriesById.keys) {
                if (jobId !in enabledKnownIds) {
                    stagingStore.destroyJob(jobId, alarmRegistrar)
                }
            }

            val store = ScheduleStore(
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
                wallClockMillis = wallClockMillis,
                zoneProvider = zoneProvider,
                ids = ids,
                onExactAlarmUsed = onExactAlarmUsed,
                initial = reconciled,
            )
            val shouldRemoveEmptyFile = store.schedules.value.isEmpty() && file.file.exists()
            if (shouldRemoveEmptyFile || (reconciled != storedRecords && (file.file.exists() || reconciled.isNotEmpty()))) {
                store.persist(store.schedules.value, urgent = shouldRemoveEmptyFile)
            }
            for (record in store.schedules.value) {
                if (record.enabled) {
                    stagingStore.scheduleIfStillArmed(
                        jobId = record.id,
                        expectedFireAtWallMillis = record.nextFireAtWallMillis,
                        alarmRegistrar = alarmRegistrar,
                    )
                }
            }
            return store
        }
    }
}
