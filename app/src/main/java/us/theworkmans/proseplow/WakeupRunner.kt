package us.theworkmans.proseplow

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import us.theworkmans.proseplow.chat.ChatController
import us.theworkmans.proseplow.chat.UnlockedWakeupResult
import java.util.concurrent.atomic.AtomicBoolean
import us.theworkmans.proseplow.core.brave.BraveApiKeyProvider
import us.theworkmans.proseplow.core.brave.BraveSearchDecision
import us.theworkmans.proseplow.core.brave.BraveSearchService
import us.theworkmans.proseplow.core.brave.BraveSearchTools
import us.theworkmans.proseplow.core.brave.BraveSearchTransport
import us.theworkmans.proseplow.core.chat.ChatErrorKind
import us.theworkmans.proseplow.core.chat.IdSource
import us.theworkmans.proseplow.core.chat.MessageStatus
import us.theworkmans.proseplow.core.chat.RandomIds
import us.theworkmans.proseplow.core.chat.Role
import us.theworkmans.proseplow.core.chat.promptHistory
import us.theworkmans.proseplow.core.chat.stageRecentPromptMessages
import us.theworkmans.proseplow.core.chat.toChatError
import us.theworkmans.proseplow.core.chat.wakeupGenerationRequest
import us.theworkmans.proseplow.core.engine.EngineError
import us.theworkmans.proseplow.core.engine.EngineState
import us.theworkmans.proseplow.core.engine.FinishReason
import us.theworkmans.proseplow.core.engine.GenerationEvent
import us.theworkmans.proseplow.core.engine.InferenceEngine
import us.theworkmans.proseplow.core.model.ModelCatalog
import us.theworkmans.proseplow.core.model.ModelSpec
import us.theworkmans.proseplow.core.prompt.PromptMessage
import us.theworkmans.proseplow.core.prompt.PromptRole
import us.theworkmans.proseplow.core.prompt.PromptWhitespace
import us.theworkmans.proseplow.core.tools.ArmedTimerSummary
import us.theworkmans.proseplow.core.tools.CalculatorTools
import us.theworkmans.proseplow.core.tools.ModelTools
import us.theworkmans.proseplow.core.tools.QwenToolFormat
import us.theworkmans.proseplow.core.tools.SessionToolExecutor
import us.theworkmans.proseplow.core.tools.StopwatchBook
import us.theworkmans.proseplow.core.tools.TimerBackend
import us.theworkmans.proseplow.core.tools.TimerSetOutcome
import us.theworkmans.proseplow.core.tools.TimerSetRequest
import us.theworkmans.proseplow.core.tools.TimerTargetContext
import us.theworkmans.proseplow.core.tools.TimerTools
import us.theworkmans.proseplow.core.chat.WikiSource
import us.theworkmans.proseplow.core.web.WebFetchDecision
import us.theworkmans.proseplow.core.web.WebFetchService
import us.theworkmans.proseplow.core.web.WebFetchTools
import us.theworkmans.proseplow.core.web.WebFetchTransport
import us.theworkmans.proseplow.core.web.WebUrl
import us.theworkmans.proseplow.core.wikipedia.CertificateInspector
import us.theworkmans.proseplow.core.wikipedia.TrustedCertificate
import us.theworkmans.proseplow.core.wikipedia.WikipediaEndpoint
import us.theworkmans.proseplow.core.wikipedia.WikipediaService
import us.theworkmans.proseplow.core.wikipedia.WikipediaTools
import us.theworkmans.proseplow.core.wikipedia.WikipediaTransport
import us.theworkmans.proseplow.data.ArmedJobBundle
import us.theworkmans.proseplow.data.ArmedJobStagingStore
import us.theworkmans.proseplow.data.ArmedScheduleEntry
import us.theworkmans.proseplow.data.ArmedScheduleStore
import us.theworkmans.proseplow.data.LockedContextMode
import us.theworkmans.proseplow.data.PendingInboxItem
import us.theworkmans.proseplow.data.PendingInboxStore
import us.theworkmans.proseplow.data.PendingTurnStep
import us.theworkmans.proseplow.data.StagedPromptMessage
import us.theworkmans.proseplow.data.TimerAlarmRegistrar
import us.theworkmans.proseplow.security.Clock
import us.theworkmans.proseplow.security.InboxCrypto
import us.theworkmans.proseplow.security.KeyId
import us.theworkmans.proseplow.security.LockConfigStore
import java.io.IOException
import java.time.ZoneId
import java.util.Base64

/**
 * Orchestrates background countdown wakeup runs and post-boot alarm re-registration.
 *
 * Key invariants:
 * - **FIFO behind foreground work:** queued wakeups wait sequentially until any active foreground
 *   or leased user generation finishes ([awaitForegroundIdle]), never cancelling or interrupting a
 *   user's reply.
 * - **Immediate one-shot key destruction:** [ArmedJobStagingStore.consumeOneShotJob] unseals
 *   `files/armed-jobs/<jobId>.enc` and deletes `proseplow.job.<jobId>`, the `.enc` bundle and the
 *   `schedule.json` entry before inference begins.
 * - **Locked isolation:** when no unlocked [AppSession] is open, the master data key stays absent;
 *   the `.md` vault and recurring schedule tools are strictly disabled (`null`), network tools run
 *   only when explicitly allowed while locked in their settings (`settings.enc`), inference is
 *   capped at [runTimeoutMillis] (`10` minutes), outputs are 16 KiB-padded and public-key sealed to
 *   `files/pending-inbox/<uuid>.enc`, native engine buffers are wiped via `engine.forget()`
 *   (`NAT-13`), the fixed generic ready notice is posted, keep-alive settles, and the process hold
 *   is released so `AppLock` (`END-01`) kills the process when locked and off-screen.
 */
class WakeupRunner(
    private val lockConfigStore: LockConfigStore,
    private val scheduleStore: ArmedScheduleStore,
    private val stagingStore: ArmedJobStagingStore,
    private val pendingInboxStore: PendingInboxStore,
    private val alarmRegistrar: TimerAlarmRegistrar,
    private val engine: InferenceEngine,
    private val availableModels: () -> List<ModelSpec>,
    private val clock: Clock,
    private val trustedNowMillis: () -> Long,
    private val ids: IdSource = RandomIds,
    private val liveSession: () -> AppSession?,
    private val awaitForegroundIdle: suspend () -> Unit,
    private val acquireProcessHold: () -> (() -> Unit),
    private val onKeepAliveActive: (Boolean) -> Unit,
    private val onNotifyReady: () -> Unit,
    private val awaitKeepAliveHandoff: suspend () -> Unit = {},
    private val mainDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val runTimeoutMillis: Long = MAX_WAKEUP_RUN_MILLIS,
    private val zoneProvider: () -> ZoneId = ZoneId::systemDefault,
    private val lockedWikipediaTransport: (WikipediaEndpoint, List<TrustedCertificate>) -> WikipediaTransport = { _, _ ->
        WikipediaTransport { throw IOException("Wikipedia transport unavailable") }
    },
    private val lockedBraveSearchTransport: (() -> BraveApiKeyProvider) -> BraveSearchTransport = { _ ->
        BraveSearchTransport { throw IOException("Brave Search transport unavailable") }
    },
    private val lockedWebFetchTransport: (List<TrustedCertificate>) -> WebFetchTransport = { _ ->
        WebFetchTransport { throw IOException("Web fetch transport unavailable") }
    },
) {
    private data class QueuedAlarm(
        val jobId: String,
        val releaseHold: () -> Unit,
        val finishBroadcastHandoff: () -> Unit,
    )

    private val scope = CoroutineScope(SupervisorJob() + mainDispatcher)
    private val queueLock = Any()
    private val queue = ArrayDeque<QueuedAlarm>()
    private val activeMaintenanceJobs = LinkedHashSet<Job>()
    private val executionMutex = Mutex()
    private var workerJob: Job? = null

    private val _lockedRunActive = MutableStateFlow(false)

    /** True while a locked wakeup run currently owns [engine] (through `engine.forget()`). */
    val isLockedRunActive: StateFlow<Boolean> = _lockedRunActive.asStateFlow()

    /** Suspends until any active locked wakeup run has completely released and forgotten [engine]. */
    suspend fun awaitLockedRunIdle() {
        if (_lockedRunActive.value) {
            _lockedRunActive.first { !it }
        }
    }

    @Volatile
    private var resetting = false

    /**
     * Enqueues a fired wakeup alarm for [jobId]. Main thread (called synchronously from
     * `WakeupAlarmReceiver.onReceive` so process hold and foreground-service keep-alive are
     * requested before the broadcast receiver finishes [onHandedOff]).
     */
    @OptIn(DelicateCoroutinesApi::class)
    fun enqueueAlarm(jobId: String, onHandedOff: () -> Unit = {}) {
        val handedOff = AtomicBoolean(false)
        val finishHandoff = {
            if (handedOff.compareAndSet(false, true)) {
                onHandedOff()
            }
        }
        if (resetting || !KeyId.isValidJobId(jobId)) {
            finishHandoff()
            return
        }
        val releaseHold = acquireProcessHold()
        val accepted = synchronized(queueLock) {
            if (resetting) {
                false
            } else {
                queue.addLast(
                    QueuedAlarm(
                        jobId = jobId,
                        releaseHold = releaseHold,
                        finishBroadcastHandoff = finishHandoff,
                    ),
                )
                if (workerJob?.isActive != true) {
                    workerJob = scope.launch { drainQueue() }
                }
                true
            }
        }
        if (!accepted) {
            finishHandoff()
            releaseHold()
            return
        }
        onKeepAliveActive(true)
        synchronized(queueLock) {
            if (resetting) {
                finishHandoff()
                return
            }
            val handoffJob = scope.launch(start = CoroutineStart.ATOMIC) {
                try {
                    if (!resetting) {
                        withTimeoutOrNull(HANDOFF_TIMEOUT_MILLIS) {
                            awaitKeepAliveHandoff()
                        }
                    }
                } finally {
                    finishHandoff()
                }
            }
            trackMaintenanceJobLocked(handoffJob)
        }
    }

    /**
     * Re-registers all remaining armed wakeup entries from `files/armed-jobs/schedule.json` after
     * `ACTION_BOOT_COMPLETED`, holding the process until `AlarmManager` registration finishes and
     * invoking [onFinished] before releasing the process hold. Main thread.
     */
    @OptIn(DelicateCoroutinesApi::class)
    fun rescheduleOnBoot(onFinished: () -> Unit = {}) {
        if (resetting) {
            onFinished()
            return
        }
        val releaseHold = acquireProcessHold()
        val launched = synchronized(queueLock) {
            if (resetting) {
                false
            } else {
                val job = scope.launch(start = CoroutineStart.ATOMIC) {
                    try {
                        if (!resetting) {
                            withContext(ioDispatcher) {
                                val now = clock.wallMillis().coerceAtLeast(0L)
                                val entries = scheduleStore.read().entries
                                for (entry in entries) {
                                    ensureActive()
                                    if (resetting) break
                                    stagingStore.scheduleBootEntryIfArmed(
                                        jobId = entry.jobId,
                                        nowWallMillis = now,
                                        alarmRegistrar = alarmRegistrar,
                                    )
                                }
                            }
                        }
                    } finally {
                        withContext(NonCancellable + mainDispatcher) {
                            try {
                                onFinished()
                            } finally {
                                releaseHold()
                            }
                        }
                    }
                }
                trackMaintenanceJobLocked(job)
                true
            }
        }
        if (!launched) {
            try {
                onFinished()
            } finally {
                releaseHold()
            }
        }
    }

    /**
     * Recomputes recurring schedule alarm times and re-registers surviving wakeup alarms when the
     * phone's clock or time zone changes (`ACTION_TIME_CHANGED`, `ACTION_TIMEZONE_CHANGED`). Main
     * thread.
     */
    @OptIn(DelicateCoroutinesApi::class)
    fun rescheduleOnTimeChange(onFinished: () -> Unit = {}) {
        if (resetting) {
            onFinished()
            return
        }
        val releaseHold = acquireProcessHold()
        val launched = synchronized(queueLock) {
            if (resetting) {
                false
            } else {
                val job = scope.launch(start = CoroutineStart.ATOMIC) {
                    try {
                        if (!resetting) {
                            withContext(ioDispatcher) {
                                val now = clock.wallMillis().coerceAtLeast(1L)
                                val zone = zoneProvider()
                                val entries = scheduleStore.read().entries
                                for (entry in entries) {
                                    ensureActive()
                                    if (resetting) break
                                    val retimed = stagingStore.retimeExistingJobIfArmed(
                                        expectedEntry = entry,
                                        nowWallMillis = now,
                                        zone = zone,
                                        alarmRegistrar = alarmRegistrar,
                                    )
                                    if (retimed != null) {
                                        liveSession()?.scheduleStore?.onScheduleAdvanced(
                                            scheduleId = retimed.jobId,
                                            nextFireAtWallMillis = retimed.nextFireAtWallMillis,
                                            expectedMutationSeq = retimed.mutationSeq,
                                        )
                                    }
                                }
                            }
                        }
                    } finally {
                        withContext(NonCancellable + mainDispatcher) {
                            try {
                                onFinished()
                            } finally {
                                releaseHold()
                            }
                        }
                    }
                }
                trackMaintenanceJobLocked(job)
                true
            }
        }
        if (!launched) {
            try {
                onFinished()
            } finally {
                releaseHold()
            }
        }
    }

    private fun trackMaintenanceJobLocked(job: Job) {
        if (!job.isCompleted) {
            activeMaintenanceJobs.add(job)
            job.invokeOnCompletion {
                synchronized(queueLock) {
                    activeMaintenanceJobs.remove(job)
                }
            }
        }
    }

    /**
     * Pauses incoming wakeup alarms and boot/time-change rescheduling (`resetting = true`), cancels
     * any queued or in-flight wakeup worker and maintenance jobs, and awaits idle so `DataReset` or
     * `.proseplow` Settings restore can cancel OS alarms and replace files without concurrent writes.
     * Pair with [resumeAfterReset] in a `finally` block once the reset or restore completes.
     */
    suspend fun pauseAndAwaitIdle() {
        val activeWorker: Job?
        val maintenanceJobs: List<Job>
        val drained: List<QueuedAlarm>
        synchronized(queueLock) {
            resetting = true
            drained = queue.toList()
            queue.clear()
            activeWorker = workerJob
            workerJob = null
            maintenanceJobs = activeMaintenanceJobs.toList()
            activeMaintenanceJobs.clear()
        }
        try {
            activeWorker?.cancelAndJoin()
            for (job in maintenanceJobs) {
                job.cancelAndJoin()
            }
        } finally {
            _lockedRunActive.value = false
            withContext(NonCancellable + mainDispatcher) {
                onKeepAliveActive(false)
                for (item in drained) {
                    item.finishBroadcastHandoff()
                    item.releaseHold()
                }
            }
        }
    }

    /** Re-enables wakeup alarm queuing and boot/time-change rescheduling after [pauseAndAwaitIdle]. */
    fun resumeAfterReset() {
        synchronized(queueLock) {
            resetting = false
        }
    }

    /**
     * Cancels any running or queued wakeup and rescheduling jobs, waits for in-flight work to stop,
     * and immediately resumes normal event acceptance.
     */
    suspend fun cancelAllAndAwaitIdle() {
        try {
            pauseAndAwaitIdle()
        } finally {
            resumeAfterReset()
        }
    }

    private suspend fun drainQueue() {
        while (true) {
            val next = synchronized(queueLock) {
                if (queue.isEmpty()) {
                    workerJob = null
                    null
                } else {
                    queue.removeFirst()
                }
            } ?: break

            try {
                if (!resetting) {
                    executionMutex.withLock {
                        processOneAlarm(next.jobId)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Never crash the process on an unexpected background wakeup error.
            } finally {
                withContext(NonCancellable + mainDispatcher) {
                    val moreQueued = synchronized(queueLock) { queue.isNotEmpty() }
                    if (!moreQueued) {
                        onKeepAliveActive(false)
                    }
                    next.finishBroadcastHandoff()
                    next.releaseHold()
                }
            }
        }
    }

    @Volatile
    internal var onBundleUnsealedForTest: ((ArmedJobBundle) -> Unit)? = null

    private suspend fun processOneAlarm(jobId: String) {
        // Queue FIFO behind any active foreground user generation or closing/leased session.
        awaitForegroundIdle()
        if (resetting) return

        val isRecurring = withContext(ioDispatcher) {
            scheduleStore.read().entries.firstOrNull { it.jobId == jobId }?.kind == ArmedScheduleEntry.KIND_SCHEDULE
        }

        var activeBundle: ArmedJobBundle? = null
        try {
            val bundle: ArmedJobBundle
            if (isRecurring) {
                // Keep per-schedule Keystore key and staged file intact, and re-arm the next occurrence at once.
                val advanced = withContext(ioDispatcher) {
                    stagingStore.openRecurringJobAndAdvance(
                        jobId = jobId,
                        nowWallMillis = clock.wallMillis().coerceAtLeast(1L),
                        zone = zoneProvider(),
                    )?.also {
                        activeBundle = it.bundle
                        onBundleUnsealedForTest?.invoke(it.bundle)
                    }
                } ?: return
                val confirmed = withContext(mainDispatcher) {
                    if (!stagingStore.confirmRecurringAdvanceAndSchedule(
                            expectedEntry = advanced.updatedEntry,
                            expectedMutationSeq = advanced.mutationSeq,
                            alarmRegistrar = alarmRegistrar,
                        )
                    ) {
                        false
                    } else {
                        liveSession()?.scheduleStore?.onScheduleAdvanced(
                            scheduleId = jobId,
                            nextFireAtWallMillis = advanced.updatedEntry.fireAtWallMillis,
                            expectedMutationSeq = advanced.mutationSeq,
                        )
                        true
                    }
                }
                if (!confirmed) {
                    return
                }
                // Allocate a fresh target chat id per run when a recurring schedule opens a new chat each time.
                bundle = if (advanced.bundle.createsNewChat) {
                    advanced.bundle.copy(targetChatId = newValidId())
                } else {
                    advanced.bundle
                }
            } else {
                // Unseal and immediately destroy the one-shot Keystore key + staged bundle file.
                bundle = withContext(ioDispatcher) {
                    stagingStore.consumeOneShotJob(jobId)?.also {
                        activeBundle = it
                        onBundleUnsealedForTest?.invoke(it)
                    }
                } ?: run {
                    liveSession()?.timerStore?.markConsumed(jobId)
                    return
                }
                liveSession()?.timerStore?.markConsumed(jobId)
            }

            activeBundle = bundle
            // Try live unlocked execution first when an unlocked session is open and idle.
            while (!resetting) {
                val bundleNow = checkNotNull(activeBundle)
                val session = withContext(mainDispatcher) {
                    liveSession()?.takeIf { !it.isClosingOrFinishingOnly }
                } ?: break
                when (
                    val outcome = session.chat.executeUnlockedWakeup(
                        targetChatId = bundleNow.targetChatId,
                        createsNewChat = bundleNow.createsNewChat,
                        modelId = bundleNow.modelId,
                        prompt = bundleNow.prompt,
                        unattendedDepth = bundleNow.unattendedDepth,
                        timeoutMillis = runTimeoutMillis,
                    )
                ) {
                    UnlockedWakeupResult.Completed -> return
                    is UnlockedWakeupResult.InterruptedByLock -> {
                        val prior = outcome.priorSession
                        if (!bundleNow.createsNewChat &&
                            bundleNow.contextMode == LockedContextMode.RECENT_CONTEXT &&
                            prior != null
                        ) {
                            val model = availableModels().firstOrNull { it.id == bundleNow.modelId }
                                ?: availableModels().firstOrNull { it.id == ModelCatalog.default.id }
                                ?: availableModels().firstOrNull()
                                ?: ModelCatalog.default
                            val history = prior.promptHistory(
                                exactText = model.family.continuesText,
                                includeTools = model.supportsTools,
                            ).messages
                            val updatedHistory = stageRecentPromptMessages(
                                messages = history,
                                maxChars = ArmedJobStagingStore.MAX_STAGED_CONTEXT_CHARS,
                                maxMessages = ArmedJobStagingStore.MAX_STAGED_CONTEXT_MESSAGES,
                            ).map(StagedPromptMessage::from)
                            activeBundle = bundleNow.copy(stagedHistory = updatedHistory)
                        }
                        awaitForegroundIdle()
                    }
                    UnlockedWakeupResult.NotStarted -> {
                        // Either a foreground turn just started or the session started locking; wait FIFO.
                        awaitForegroundIdle()
                    }
                }
            }

            if (resetting) return
            runLockedWakeup(checkNotNull(activeBundle))
        } finally {
            activeBundle?.wipeSecrets()
        }
    }

    private suspend fun runLockedWakeup(bundle: ArmedJobBundle) {
        val publicKeySpki = withContext(ioDispatcher) {
            val base64 = try {
                lockConfigStore.read()?.inboxPublicKey
            } catch (_: IOException) {
                null
            } ?: return@withContext null
            try {
                Base64.getDecoder().decode(base64).takeIf(InboxCrypto::isValidPublicKey)
            } catch (_: IllegalArgumentException) {
                null
            }
        } ?: return

        val models = availableModels()
        val model = models.firstOrNull { it.id == bundle.modelId }
            ?: models.firstOrNull { it.id == ModelCatalog.default.id }
            ?: models.firstOrNull()
            ?: return

        val startedAt = trustedNowMillis().coerceAtLeast(1L)
        val workingMessages = ArrayList<PromptMessage>()
        if (!bundle.createsNewChat && bundle.contextMode == LockedContextMode.RECENT_CONTEXT) {
            for (staged in bundle.stagedHistory) {
                workingMessages += staged.toPromptMessage()
            }
        }
        val promptContent = if (model.family.continuesText) bundle.prompt else PromptWhitespace.strip(bundle.prompt)
        workingMessages += PromptMessage(PromptRole.USER, promptContent)

        val steps = ArrayList<PendingTurnStep>()
        val turnReadSources = ArrayList<WikiSource>()
        val turnCandidateSources = ArrayList<WikiSource>()
        val turnWebSearchSources = ArrayList<WikiSource>()
        var errorKind: ChatErrorKind? = null
        var errorDetail: String? = null
        var completedNormally = false

        // Locked tool isolation: .md vault and schedule tools are strictly disabled while locked;
        // network tools run only when both the model switch and the tool's "Allow while locked"
        // toggle were active when the job bundle was staged.
        val lockedWikiEndpoint: WikipediaEndpoint? = if (
            model.supportsTools &&
            bundle.wikipediaEnabled &&
            !bundle.wikipediaEndpointUrl.isNullOrBlank()
        ) {
            when (val parsed = WikipediaEndpoint.parse(bundle.wikipediaEndpointUrl)) {
                WikipediaEndpoint.Parsed.Default -> WikipediaEndpoint.DEFAULT
                is WikipediaEndpoint.Parsed.Valid -> parsed.endpoint
                is WikipediaEndpoint.Parsed.Invalid -> null
            }
        } else {
            null
        }
        val lockedWikiService: WikipediaService? = lockedWikiEndpoint?.let { endpoint ->
            val pinnedCerts = if (endpoint.isHttps) {
                bundle.wikipediaPinnedCertDersBase64.mapNotNull { b64 ->
                    try {
                        CertificateInspector.fromDer(
                            endpoint.host,
                            endpoint.effectivePort,
                            0L,
                            Base64.getDecoder().decode(b64),
                        )
                    } catch (_: Exception) {
                        null
                    }
                }
            } else {
                emptyList()
            }
            WikipediaService(lockedWikipediaTransport(endpoint, pinnedCerts))
        }
        val lockedWikiTools: WikipediaTools? = if (lockedWikiService != null) {
            val endpoint = checkNotNull(lockedWikiEndpoint)
            WikipediaTools(lockedWikiService) { endpoint }
        } else {
            null
        }

        val lockedKeyProvider: LockedJobBraveApiKeyProvider? = if (
            model.supportsTools &&
            bundle.braveSearchEnabled &&
            bundle.braveApiKeyBytes != null &&
            bundle.braveApiKeyBytes.isNotEmpty()
        ) {
            LockedJobBraveApiKeyProvider(bundle.braveApiKeyBytes)
        } else {
            null
        }
        val lockedBraveService: BraveSearchService? = lockedKeyProvider?.let { provider ->
            BraveSearchService(lockedBraveSearchTransport { provider })
        }
        val lockedBraveTools: BraveSearchTools? = lockedKeyProvider?.let { provider ->
            BraveSearchTools(
                service = checkNotNull(lockedBraveService),
                apiKey = provider,
                preferences = { bundle.bravePreferences.copy(alwaysAllow = true) },
                confirmation = { BraveSearchDecision.DENY },
            )
        }

        val lockedWebFetchService: WebFetchService? = if (model.supportsTools && bundle.webFetchEnabled) {
            val webPinnedCerts = bundle.webFetchPinnedCerts.mapNotNull { cert ->
                try {
                    CertificateInspector.fromDer(
                        cert.host,
                        cert.port,
                        0L,
                        Base64.getDecoder().decode(cert.derBase64),
                    )
                } catch (_: Exception) {
                    null
                }
            }
            WebFetchService(lockedWebFetchTransport(webPinnedCerts))
        } else {
            null
        }
        val lockedWebFetchTools: WebFetchTools? = lockedWebFetchService?.let { webService ->
            WebFetchTools(
                service = webService,
                preferences = { bundle.webFetchPreferences },
                trustedProvenanceUrls = {
                    val userUrls = LinkedHashSet<String>()
                    for (msg in workingMessages) {
                        if (msg.role == PromptRole.USER) {
                            userUrls += WebUrl.extractProvenanceKeysFromText(msg.content)
                        }
                    }
                    userUrls + lockedBraveService?.verifiedUrls().orEmpty()
                },
                confirmation = { WebFetchDecision.DENY },
                onAlwaysAllowDomain = {},
            )
        }

        val enabledLockedTools = if (model.supportsTools) {
            ModelTools(
                markdownFiles = false,
                wikipedia = lockedWikiTools != null,
                calculator = bundle.calculatorEnabled,
                braveSearch = lockedBraveTools != null,
                webFetch = lockedWebFetchTools != null,
                timers = bundle.timersEnabled,
                schedules = false,
            )
        } else {
            ModelTools()
        }
        val runStopwatch = StopwatchBook(clock::elapsedMillis)
        val lockedTimerBackend = LockedWakeupTimerBackend(
            parentBundle = bundle,
            currentMessages = { workingMessages.toList() },
        )
        val lockedTimerTools = TimerTools(
            stopwatchForChat = { runStopwatch },
            backend = lockedTimerBackend,
            currentChatId = { bundle.targetChatId },
            currentModelId = { model.id },
            parentUnattendedDepth = { bundle.unattendedDepth },
        )
        val executor = if (enabledLockedTools.anyEnabled) {
            SessionToolExecutor(
                enabled = enabledLockedTools,
                markdownTools = null,
                wikipediaTools = lockedWikiTools,
                calculatorTools = CalculatorTools(),
                braveSearchTools = lockedBraveTools,
                webFetchTools = lockedWebFetchTools,
                timerTools = lockedTimerTools,
                scheduleTools = null,
            )
        } else {
            null
        }

        _lockedRunActive.value = true
        try {
            val finishedWithinCap = withTimeoutOrNull(runTimeoutMillis) {
                withContext(ioDispatcher) {
                    val currentEngineState = engine.state.value
                    if (currentEngineState !is EngineState.Ready || currentEngineState.modelId != model.id) {
                        engine.load(model)
                    }
                    val afterLoad = engine.state.value
                    if (afterLoad is EngineState.Failed && afterLoad.modelId == model.id) {
                        val mapped = afterLoad.error.toChatError(userMessageId = null)
                        errorKind = mapped.kind
                        errorDetail = mapped.detail
                        return@withContext
                    }

                    var round = 0
                    while (!resetting) {
                        val allowTools = round < ChatController.MAX_TOOL_ROUNDS
                        val request = wakeupGenerationRequest(
                            model = model,
                            messages = workingMessages.toList(),
                            systemPrompt = bundle.systemPrompt,
                            sampling = bundle.sampling,
                            maxNewTokens = bundle.maxNewTokens,
                            maxContextTokens = bundle.maxContextTokens,
                            extraSystemText = if (allowTools) executor?.extraSystemText else null,
                        )
                        val builder = StringBuilder()
                        var finishReason: FinishReason? = null
                        var exactText = false
                        var engineFailure: EngineError? = null

                        try {
                            engine.generate(request).collect { event ->
                                when (event) {
                                    is GenerationEvent.TextDelta -> builder.append(event.text)
                                    is GenerationEvent.TextReplaced -> {
                                        if (event.removed > 0) {
                                            val newLen = (builder.length - event.removed).coerceAtLeast(0)
                                            builder.setLength(newLen)
                                        }
                                    }
                                    is GenerationEvent.Done -> {
                                        finishReason = event.finishReason
                                        exactText = event.exactText
                                    }
                                    is GenerationEvent.Error -> {
                                        engineFailure = event.error
                                    }
                                    is GenerationEvent.PromptProgress,
                                    is GenerationEvent.HistoryTrimmed,
                                    is GenerationEvent.ContextGrown,
                                    is GenerationEvent.ContextLimited,
                                    -> Unit
                                }
                            }
                        } catch (e: CancellationException) {
                            val partial = builder.toString()
                            if (!PromptWhitespace.isBlank(partial)) {
                                steps += PendingTurnStep(
                                    role = Role.ASSISTANT,
                                    text = partial,
                                    createdAtMillis = trustedNowMillis().coerceAtLeast(startedAt),
                                    status = MessageStatus.STOPPED,
                                    finishReason = FinishReason.CANCELLED,
                                    modelId = model.id,
                                )
                            }
                            throw e
                        }

                        val stepTime = trustedNowMillis().coerceAtLeast(startedAt)
                        val rawReply = builder.toString()
                        val failure = engineFailure
                        if (failure != null) {
                            if (!PromptWhitespace.isBlank(rawReply)) {
                                steps += PendingTurnStep(
                                    role = Role.ASSISTANT,
                                    text = rawReply,
                                    createdAtMillis = stepTime,
                                    status = MessageStatus.STOPPED,
                                    finishReason = null,
                                    modelId = model.id,
                                )
                            }
                            val mapped = failure.toChatError(userMessageId = null)
                            errorKind = mapped.kind
                            errorDetail = mapped.detail
                            break
                        }

                        val reason = finishReason ?: FinishReason.CANCELLED
                        val finalStatus = if (reason == FinishReason.CANCELLED) MessageStatus.STOPPED else MessageStatus.COMPLETE
                        val cleanedReply = if (reason in ENDED_BY_ITSELF && !exactText) {
                            PromptWhitespace.stripEnd(rawReply)
                        } else {
                            rawReply
                        }
                        steps += PendingTurnStep(
                            role = Role.ASSISTANT,
                            text = cleanedReply,
                            createdAtMillis = stepTime,
                            status = finalStatus,
                            finishReason = reason,
                            modelId = model.id,
                        )
                        workingMessages += PromptMessage(PromptRole.ASSISTANT, PromptWhitespace.strip(cleanedReply))

                        val mayRunTools = executor != null &&
                            allowTools &&
                            finalStatus == MessageStatus.COMPLETE &&
                            reason in ENDED_BY_ITSELF
                        if (!mayRunTools) {
                            completedNormally = finalStatus == MessageStatus.COMPLETE
                            break
                        }
                        val parsed = QwenToolFormat.parseAssistantReply(cleanedReply)
                        if (parsed.calls.isEmpty() && !parsed.hadMalformedCall) {
                            completedNormally = true
                            break
                        }
                        if (parsed.hadMalformedCall && parsed.calls.isEmpty()) {
                            val errOut = "Error: malformed <tool_call> block. Reply with <tool_call><function=name><parameter=key>value</parameter></function></tool_call>."
                            steps += PendingTurnStep(
                                role = Role.TOOL,
                                text = errOut,
                                createdAtMillis = trustedNowMillis().coerceAtLeast(stepTime),
                                toolName = "tool_call",
                                toolSummary = "Invalid tool call",
                                toolFailed = true,
                            )
                            workingMessages += PromptMessage(PromptRole.TOOL, QwenToolFormat.sanitizeToolResponse(errOut))
                        } else {
                            for (call in parsed.calls) {
                                if (resetting) break
                                val result = executor.execute(call)
                                val toolTime = trustedNowMillis().coerceAtLeast(stepTime)
                                if (!result.isError) {
                                    turnReadSources += result.sources
                                    turnCandidateSources += result.candidateSources
                                    if (call.name == BraveSearchTools.BRAVE_SEARCH) {
                                        turnWebSearchSources += result.candidateSources
                                    }
                                }
                                steps += PendingTurnStep(
                                    role = Role.TOOL,
                                    text = result.output,
                                    createdAtMillis = toolTime,
                                    toolName = call.name,
                                    toolSummary = result.summary,
                                    toolFailed = result.isError,
                                    sources = result.sources,
                                    candidateSources = result.candidateSources,
                                )
                                workingMessages += PromptMessage(
                                    PromptRole.TOOL,
                                    QwenToolFormat.sanitizeToolResponse(PromptWhitespace.strip(result.output)),
                                )
                            }
                        }
                        round++
                    }
                }
            }
            if (finishedWithinCap == null && steps.isEmpty() && errorKind == null) {
                // Timed out before emitting any token (for example during prompt prefill or model load).
                steps += PendingTurnStep(
                    role = Role.ASSISTANT,
                    text = "",
                    createdAtMillis = trustedNowMillis().coerceAtLeast(startedAt),
                    status = MessageStatus.STOPPED,
                    finishReason = FinishReason.CANCELLED,
                    modelId = model.id,
                )
            }
        } finally {
            runStopwatch.clear()
            lockedWikiService?.clearCache()
            lockedBraveService?.clearVerifiedUrls()
            lockedWebFetchService?.clearCache()
            lockedKeyProvider?.close()
            bundle.wipeSecrets()
            try {
                // Always wipe native engine KV/recurrent buffers and checkpoints before releasing the engine barrier or hold.
                withContext(NonCancellable + ioDispatcher) {
                    forgetEngineSafely()
                }
            } finally {
                _lockedRunActive.value = false
            }
        }

        if (resetting) return

        if (completedNormally && (turnReadSources.isNotEmpty() || turnCandidateSources.isNotEmpty() || turnWebSearchSources.isNotEmpty())) {
            val lastAssistantIdx = steps.indexOfLast { it.role == Role.ASSISTANT && it.status == MessageStatus.COMPLETE }
            if (lastAssistantIdx >= 0) {
                val finalStep = steps[lastAssistantIdx]
                val resolvedSources = QwenToolFormat.resolveSources(
                    rawReplyText = finalStep.text,
                    turnReadSources = turnReadSources,
                    turnCandidateSources = turnCandidateSources,
                    sessionKnownSources = emptyList(),
                    turnWebSearchSources = turnWebSearchSources,
                )
                if (resolvedSources.isNotEmpty()) {
                    steps[lastAssistantIdx] = finalStep.copy(sources = resolvedSources)
                }
            }
        }

        val completedAt = trustedNowMillis().coerceAtLeast(startedAt)
        val item = PendingInboxItem(
            itemId = newValidId(),
            jobId = bundle.jobId,
            kind = bundle.kind,
            label = bundle.label,
            targetChatId = bundle.targetChatId,
            createsNewChat = bundle.createsNewChat,
            modelId = model.id,
            prompt = promptContent,
            steps = steps,
            errorKind = errorKind,
            errorDetail = errorDetail,
            startedAtWallMillis = startedAt,
            completedAtWallMillis = completedAt,
            unattendedDepth = bundle.unattendedDepth,
        )
        val sealed = withContext(ioDispatcher) {
            try {
                pendingInboxStore.sealWhileLocked(publicKeySpki, item)
                true
            } catch (_: IOException) {
                false
            }
        }
        if (!sealed) return

        // If the user unlocked the app while this locked wakeup was finishing, ingest immediately.
        liveSession()?.ingestPendingInboxAsync()

        if (completedNormally) {
            withContext(mainDispatcher) {
                onNotifyReady()
            }
        }
    }

    private suspend fun forgetEngineSafely() {
        try {
            engine.forget()
        } catch (e: CancellationException) {
            throw e
        } catch (_: RuntimeException) {
            try {
                engine.unload()
            } catch (e: CancellationException) {
                throw e
            } catch (_: RuntimeException) {
                // Nothing further can be asked of this engine instance.
            }
        }
    }

    private fun newValidId(): String {
        val cleaned = ids.newId().filter { it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' || it == '_' || it == '-' }.take(64)
        return cleaned.ifEmpty { RandomIds.newId() }
    }

    /**
     * Scoped [TimerBackend] used during a locked wakeup turn: sees and cancels only timers armed
     * within this locked run for `parentBundle.targetChatId`, and stages chained timers directly
     * into [ArmedJobStagingStore] without the master data key.
     */
    private inner class LockedWakeupTimerBackend(
        private val parentBundle: ArmedJobBundle,
        private val currentMessages: () -> List<PromptMessage>,
    ) : TimerBackend {
        private val armedInThisRun = LinkedHashMap<String, ArmedJobBundle>()

        override suspend fun setTimer(request: TimerSetRequest): TimerSetOutcome = synchronized(armedInThisRun) {
            val totalScheduled = scheduleStore.read().entries.count { it.kind == ArmedScheduleEntry.KIND_TIMER }
            if (totalScheduled >= TimerTools.MAX_ACTIVE_TIMERS) {
                return@synchronized TimerSetOutcome.Rejected("At most ${TimerTools.MAX_ACTIVE_TIMERS} active timers can be armed at once.")
            }
            val now = trustedNowMillis().coerceAtLeast(1L)
            val fireAt = now + request.durationSeconds * 1_000L
            val jobId = newValidId()
            val createsNew = request.targetContext == TimerTargetContext.NEW
            val targetChatId = if (createsNew) newValidId() else parentBundle.targetChatId
            val stagedHistory = if (!createsNew && parentBundle.contextMode == LockedContextMode.RECENT_CONTEXT) {
                stageRecentPromptMessages(
                    messages = currentMessages(),
                    maxChars = ArmedJobStagingStore.MAX_STAGED_CONTEXT_CHARS,
                    maxMessages = ArmedJobStagingStore.MAX_STAGED_CONTEXT_MESSAGES,
                ).map(StagedPromptMessage::from)
            } else {
                emptyList()
            }
            val childBundle = ArmedJobBundle(
                jobId = jobId,
                kind = ArmedScheduleEntry.KIND_TIMER,
                label = request.label,
                prompt = request.prompt,
                modelId = parentBundle.modelId,
                targetChatId = targetChatId,
                createsNewChat = createsNew,
                ownerChatId = parentBundle.targetChatId,
                contextMode = if (createsNew) LockedContextMode.STANDALONE else parentBundle.contextMode,
                stagedHistory = stagedHistory,
                systemPrompt = parentBundle.systemPrompt,
                sampling = parentBundle.sampling,
                maxNewTokens = parentBundle.maxNewTokens,
                maxContextTokens = parentBundle.maxContextTokens,
                calculatorEnabled = parentBundle.calculatorEnabled,
                timersEnabled = parentBundle.timersEnabled,
                wikipediaEnabled = parentBundle.wikipediaEnabled,
                wikipediaEndpointUrl = parentBundle.wikipediaEndpointUrl,
                wikipediaPinnedCertDersBase64 = parentBundle.wikipediaPinnedCertDersBase64,
                braveSearchEnabled = parentBundle.braveSearchEnabled,
                braveApiKeyBytes = parentBundle.braveApiKeyBytes?.copyOf(),
                bravePreferences = parentBundle.bravePreferences,
                webFetchEnabled = parentBundle.webFetchEnabled,
                webFetchPreferences = parentBundle.webFetchPreferences,
                webFetchPinnedCerts = parentBundle.webFetchPinnedCerts,
                createdAtWallMillis = now,
                fireAtWallMillis = fireAt,
                unattendedDepth = request.unattendedDepth,
            )
            try {
                stagingStore.stageNewJob(childBundle)
            } catch (_: IOException) {
                return@synchronized TimerSetOutcome.Rejected("Timer could not be staged while locked.")
            } finally {
                childBundle.wipeSecrets()
            }
            alarmRegistrar.schedule(jobId, fireAt)
            armedInThisRun[jobId] = childBundle
            val summary = ArmedTimerSummary(
                id = jobId,
                label = childBundle.label,
                prompt = childBundle.prompt,
                targetContext = request.targetContext,
                ownerChatId = childBundle.ownerChatId,
                targetChatId = if (createsNew) null else targetChatId,
                fireAtWallMillis = fireAt,
                remainingSeconds = request.durationSeconds,
                unattendedDepth = childBundle.unattendedDepth,
            )
            TimerSetOutcome.Armed(summary)
        }

        override suspend fun listTimersForChat(chatId: String): List<ArmedTimerSummary> = synchronized(armedInThisRun) {
            val now = trustedNowMillis()
            val activeIds = scheduleStore.read().entries.mapTo(HashSet()) { it.jobId }
            armedInThisRun.keys.retainAll(activeIds)
            armedInThisRun.values.map { bundle ->
                ArmedTimerSummary(
                    id = bundle.jobId,
                    label = bundle.label,
                    prompt = bundle.prompt,
                    targetContext = if (bundle.createsNewChat) TimerTargetContext.NEW else TimerTargetContext.OWN,
                    ownerChatId = bundle.ownerChatId,
                    targetChatId = if (bundle.createsNewChat) null else bundle.targetChatId,
                    fireAtWallMillis = bundle.fireAtWallMillis,
                    remainingSeconds = ((bundle.fireAtWallMillis - now + 999L).coerceAtLeast(0L)) / 1_000L,
                    unattendedDepth = bundle.unattendedDepth,
                )
            }.filter { it.isVisibleToChat(chatId) }
        }

        override suspend fun cancelTimerForChat(chatId: String, timerId: String): Boolean = synchronized(armedInThisRun) {
            val bundle = armedInThisRun[timerId] ?: return@synchronized false
            if (bundle.ownerChatId != chatId && bundle.targetChatId != chatId) return@synchronized false
            armedInThisRun.remove(timerId)
            alarmRegistrar.cancel(timerId)
            stagingStore.destroyJob(timerId)
            true
        }
    }

    /**
     * Scoped zeroable [BraveApiKeyProvider] backed by a single locked wakeup job's staged API key
     * bytes, copying into a fresh zeroed slice per request and refusing access once [close] runs.
     */
    private class LockedJobBraveApiKeyProvider(
        private val keyBytes: ByteArray,
    ) : BraveApiKeyProvider {
        private val lock = Any()
        private var closed = false

        override val isConfigured: Boolean
            get() = synchronized(lock) { !closed && keyBytes.isNotEmpty() }

        override fun <T> useKey(block: (ByteArray) -> T): T {
            val slice = synchronized(lock) {
                if (closed || keyBytes.isEmpty()) {
                    throw NoSuchElementException("Locked Brave Search API key is no longer available.")
                }
                keyBytes.copyOf()
            }
            return try {
                block(slice)
            } finally {
                slice.fill(0)
            }
        }

        fun close() {
            synchronized(lock) {
                closed = true
            }
        }
    }

    companion object {
        /** Hard 10-minute wall-clock cap on a single background wakeup turn. */
        const val MAX_WAKEUP_RUN_MILLIS: Long = 10L * 60_000L

        /** Upper bound on `WakeupAlarmReceiver.goAsync()` waiting for foreground keep-alive handoff. */
        const val HANDOFF_TIMEOUT_MILLIS: Long = 3_000L

        private val ENDED_BY_ITSELF = setOf(FinishReason.END_OF_TURN, FinishReason.STOP_STRING)
    }
}
