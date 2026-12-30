package us.theworkmans.proseplow

import androidx.lifecycle.ViewModelStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import us.theworkmans.proseplow.background.AnswerEvents
import us.theworkmans.proseplow.chat.AudioCaptureSource
import us.theworkmans.proseplow.chat.AudioPlaybackSink
import us.theworkmans.proseplow.chat.ChatController
import us.theworkmans.proseplow.chat.ModelRequestSettings
import us.theworkmans.proseplow.chat.OpenChat
import us.theworkmans.proseplow.chat.VoiceInputController
import us.theworkmans.proseplow.chat.VoiceOutputController
import us.theworkmans.proseplow.chat.VoicePermissionGate
import us.theworkmans.proseplow.core.brave.BraveSearchDecision
import us.theworkmans.proseplow.core.brave.BraveSearchService
import us.theworkmans.proseplow.core.brave.BraveSearchTools
import us.theworkmans.proseplow.core.brave.BraveSearchTransport
import us.theworkmans.proseplow.core.chat.Clock
import us.theworkmans.proseplow.core.chat.IdSource
import us.theworkmans.proseplow.core.chat.MessageLifetime
import us.theworkmans.proseplow.core.chat.PinnedChatLifetime
import us.theworkmans.proseplow.core.chat.RandomIds
import us.theworkmans.proseplow.core.chat.SystemClock
import us.theworkmans.proseplow.core.engine.DeviceContextLimits
import us.theworkmans.proseplow.core.engine.EngineState
import us.theworkmans.proseplow.core.engine.InferenceEngine
import us.theworkmans.proseplow.core.model.ModelSpec
import us.theworkmans.proseplow.core.speech.SpeechEngineFactory
import us.theworkmans.proseplow.core.speech.SpeechModelSpec
import us.theworkmans.proseplow.core.speech.SpeechModels
import us.theworkmans.proseplow.core.speech.TtsEngineFactory
import us.theworkmans.proseplow.core.speech.VoiceDraftAppender
import us.theworkmans.proseplow.core.tools.MarkdownTools
import us.theworkmans.proseplow.core.tools.ModelTools
import us.theworkmans.proseplow.core.tools.ScheduleTools
import us.theworkmans.proseplow.core.tools.SessionToolExecutor
import us.theworkmans.proseplow.core.tools.StopwatchBook
import us.theworkmans.proseplow.core.tools.TimerTools
import us.theworkmans.proseplow.core.usb.PpbBackupValidator
import us.theworkmans.proseplow.core.web.WebFetchDecision
import us.theworkmans.proseplow.core.web.WebFetchService
import us.theworkmans.proseplow.core.web.WebFetchTools
import us.theworkmans.proseplow.core.web.WebFetchTransport
import us.theworkmans.proseplow.core.wikipedia.CertificateFetcher
import us.theworkmans.proseplow.core.wikipedia.TrustedCertificate
import us.theworkmans.proseplow.core.wikipedia.WikipediaEndpoint
import us.theworkmans.proseplow.core.wikipedia.WikipediaService
import us.theworkmans.proseplow.core.wikipedia.WikipediaTools
import us.theworkmans.proseplow.core.wikipedia.WikipediaTransport
import us.theworkmans.proseplow.core.wikipedia.WikipediaTransportFactory
import us.theworkmans.proseplow.data.AppSettings
import us.theworkmans.proseplow.data.ArmedJobStagingStore
import us.theworkmans.proseplow.data.ArmedScheduleStore
import us.theworkmans.proseplow.data.BraveApiKeyStore
import us.theworkmans.proseplow.data.CoalescingWriter
import us.theworkmans.proseplow.data.InboxKeyStore
import us.theworkmans.proseplow.data.MarkdownFileStore
import us.theworkmans.proseplow.data.MemoryStore
import us.theworkmans.proseplow.data.ModelMemoryFiles
import us.theworkmans.proseplow.data.ModelMemoryPlatform
import us.theworkmans.proseplow.data.PendingInboxStore
import us.theworkmans.proseplow.data.SealedDirectory
import us.theworkmans.proseplow.data.SealedFile
import us.theworkmans.proseplow.data.SealedStreamFile
import us.theworkmans.proseplow.data.ScheduleStore
import us.theworkmans.proseplow.data.SessionStore
import us.theworkmans.proseplow.data.SettingsStore
import us.theworkmans.proseplow.data.TimerAlarmRegistrar
import us.theworkmans.proseplow.data.TimerStore
import us.theworkmans.proseplow.data.TrustedCertificateStore
import us.theworkmans.proseplow.lock.MessageLifetimeSetting
import us.theworkmans.proseplow.lock.ModelMemorySetting
import us.theworkmans.proseplow.security.AppFiles
import us.theworkmans.proseplow.security.DataCipher
import us.theworkmans.proseplow.security.KeyDestroyedException
import us.theworkmans.proseplow.security.KeyId
import us.theworkmans.proseplow.security.KeyUnavailableException
import us.theworkmans.proseplow.security.KeyVault
import us.theworkmans.proseplow.security.Purposes
import us.theworkmans.proseplow.security.SessionClose
import us.theworkmans.proseplow.security.UndecryptableException
import us.theworkmans.proseplow.security.UnlockedSession
import us.theworkmans.proseplow.usb.UsbHostPlatform
import us.theworkmans.proseplow.usb.UsbShareController
import java.io.File
import java.io.IOException
import java.security.GeneralSecurityException
import java.time.ZoneId
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Where the stores of an unlocked session keep their files, and the purposes they seal them
 * with. Every encrypted file's name ends in `.enc` (see [AppFiles]): that is how the lock knows
 * that data exists, and never makes a new key over it.
 */
class DataLayout(files: AppFiles) {
    /** The settings, one blob sealed with [SETTINGS_PURPOSE]. */
    val settings = File(files.filesDir, "settings.enc")

    /** The unpinned chat sessions, one `<id>.enc` file each, sealed with [sessionPurpose]. */
    val sessions = File(files.filesDir, "sessions")

    /**
     * The pinned chat sessions, one `<id>.enc` file each, sealed with [sessionPurpose] so they
     * share the same authenticated purpose as [sessions] while locked expiry ([us.theworkmans.proseplow.data.ExpiredFiles])
     * can distinguish them without the data key.
     */
    val pinnedSessions = File(files.filesDir, "pinned-sessions")

    /** The list of chat sessions, one blob sealed with [SESSION_INDEX_PURPOSE]. */
    val sessionIndex = File(files.filesDir, "session-index.enc")

    /**
     * Exact copies of files that could not be read completely, made before anything was written
     * over them. Each is still sealed for the purpose of the file it is a copy of.
     */
    val kept = File(files.filesDir, "kept")

    /**
     * The model's saved memory: at most one `<chat id>.enc`, a sealed stream for the purpose
     * [MemoryStore.purposeOf] (see [ModelMemoryFiles]). Under the files directory and outside
     * `security/`, with the encrypted suffix, so the lock counts it as data and a reset deletes it.
     */
    val modelMemory = File(files.filesDir, "model-memory")

    /** Shared encrypted Markdown files written by tools, one `<id>.enc` file each, sealed with [notePurpose]. */
    val notes = File(files.filesDir, "notes")

    /** The index of shared encrypted Markdown files, one blob sealed with [NOTE_INDEX_PURPOSE]. */
    val noteIndex = File(files.filesDir, "note-index.enc")

    /** User-trusted TLS leaf certificates pinned by `host:port`, one blob sealed with [TRUSTED_CERTIFICATES_PURPOSE]. */
    val trustedCertificates = File(files.filesDir, "trusted-certs.enc")

    /** User's Brave Search API subscription token, one zeroable blob sealed with [BRAVE_KEY_PURPOSE]. */
    val braveKey = File(files.filesDir, "brave-key.enc")

    /** NIST P-256 private keypair record for locked drop-box ingestion, sealed with [INBOX_PRIV_PURPOSE]. */
    val inboxPrivateKey = File(files.filesDir, "inbox-priv.enc")

    /** Active countdown wakeup timers, one blob sealed with [TIMERS_PURPOSE]. */
    val timers = File(files.filesDir, "timers.enc")

    /** Saved recurring background prompt schedules, one blob sealed with [SCHEDULES_PURPOSE]. */
    val schedules = File(files.filesDir, "schedules.enc")

    /** Per-job Keystore-sealed wakeup bundles (`<jobId>.enc`) and unencrypted minimal `schedule.json`. */
    val armedJobs = File(files.filesDir, "armed-jobs")

    /** Public-key sealed 16 KiB-padded wakeup outputs (`<id>.enc`) awaiting ingestion on unlock. */
    val pendingInbox = File(files.filesDir, "pending-inbox")

    companion object {
        val SETTINGS_PURPOSE = Purposes.of("settings")
        val SESSION_INDEX_PURPOSE = Purposes.of("session-index")
        val NOTE_INDEX_PURPOSE = Purposes.of("note-index")
        val TRUSTED_CERTIFICATES_PURPOSE = Purposes.of("trusted-certs")
        val BRAVE_KEY_PURPOSE = Purposes.of("brave-key")
        val INBOX_PRIV_PURPOSE = Purposes.of("inbox-priv")
        val TIMERS_PURPOSE = Purposes.of("timers")
        val SCHEDULES_PURPOSE = Purposes.of("schedules")

        fun sessionPurpose(id: String) = Purposes.of("session", id)

        fun notePurpose(id: String) = Purposes.of("note", id)

        fun pendingInboxPurpose(id: String) = Purposes.of("pending-inbox", id)
    }
}

/**
 * Everything that holds or reads decrypted data, created when the app is unlocked and ended when
 * it locks (or, when the app locked by itself in the middle of an answer and the user allows
 * it, as soon as that answer is finished behind the lock, and no later than the lock's ten
 * minutes): the encrypted stores and their writer, the chats with the generation that may be
 * running in them ([chat]), and the ViewModels of the screens ([viewModelStore], which outlives
 * a rotation because it lives here and not in the activity).
 *
 * The [engine] is not made here. It belongs to the process, because its model takes seconds to
 * load and holds nothing private once it has forgotten the conversation; the session is its only
 * user while the app is unlocked, and makes it forget when the session ends.
 *
 * Constructing a session reads the settings, the list of chats and the chat that was on screen
 * last, so it is done off the main thread, where the lock opens it. Before any chat is shown,
 * what has expired under the user's limit is removed from the stored chats
 * ([SessionStore.expireAll]), and the entries of chats the locked app deleted are dropped.
 *
 * @param cipher the cipher of this unlock. It works until [close] has returned.
 * @param models the models this build offers.
 * @param mainDispatcher where [chat] keeps its state; the screens' thread.
 * @param ioDispatcher where files are read and written.
 * @param writeTimeoutMillis how long [close] waits for the writes that are queued.
 * @param contextLimits how large the context of a model may become on this device under the
 *   user's choice of size; the longest reply is held to what follows from it, and the settings
 *   show the sizes and what they cost by it. A session that is given none assumes a device
 *   with plenty of memory.
 * @param clock the time messages are dated and aged by: the trusted time of the lock, so that a
 *   date set back on the phone neither stamps nor keeps a message.
 * @param expiryIntervalMillis how often expired chats are looked for while the session lives:
 *   [ChatController.EXPIRY_INTERVAL_MILLIS] in the app, none unless a unit test asks for it.
 * @param lockedMessageLifetimeHours the readable copy of how long chats are kept, as the lock
 *   holds it when it opens the session. It is the limit whenever the settings do not say one
 *   that could be read ([SettingsStore.open]), so that a settings file that cannot be read never
 *   makes the default delete what the user chose to keep.
 * @param lockedKeepModelMemory the readable copy of the switch "Keep the model's memory after
 *   locking", as the lock holds it when it opens the session. It is the setting whenever the
 *   settings do not say one that could be read ([SettingsStore.open]), so that a settings file
 *   that is missing or cannot be read never turns on again what the user switched off.
 * @param answerEvents told, on the main dispatcher, when an answer begins and ends being
 *   written and when one is finished: what keeps the process alive out of sight goes by it.
 * @param memoryFiles the files of the model's saved memory: one object for the whole process
 *   (see [ModelMemoryFiles]). At the opening, before anything else, what has expired of it goes
 *   by the rules that need no key; and every pruning, edit and deletion of a chat's stored
 *   messages deletes the chat's memory before the chat is written.
 * @param memoryPlatform what the store of the model's saved memory needs of the platform; null
 *   where the platform cannot keep that memory safely
 *   ([us.theworkmans.proseplow.data.ModelMemorySupport]). Without it, or with the setting off,
 *   nothing is saved or restored and any memory file found at the opening is deleted.
 * @param memorySaveBoundMillis how long a close for a lock by itself waits for the model's memory
 *   to be saved: the fourth bounded wait of [close].
 * @throws IOException from the constructor when what is stored cannot be looked at. The lock
 *   then shows that the data could not be opened, with Try again, instead of an empty app.
 */
class AppSession(
    cipher: DataCipher,
    layout: DataLayout,
    private val engine: InferenceEngine,
    val models: List<ModelSpec>,
    private val mainDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    clock: Clock = SystemClock,
    ids: IdSource = RandomIds,
    private val writeTimeoutMillis: Long = WRITE_TIMEOUT_MILLIS,
    private val answerEvents: AnswerEvents = AnswerEvents.None,
    val contextLimits: DeviceContextLimits = DeviceContextLimits(),
    expiryIntervalMillis: Long? = null,
    lockedMessageLifetimeHours: Int? = null,
    lockedKeepModelMemory: Boolean? = null,
    val memoryFiles: ModelMemoryFiles = ModelMemoryFiles(layout.modelMemory, layout.sessions, layout.pinnedSessions),
    memoryPlatform: ModelMemoryPlatform? = null,
    memorySaveBoundMillis: Long = MEMORY_SAVE_BOUND_MILLIS,
    wikipediaTransport: WikipediaTransport = WikipediaTransport { throw IOException("Wikipedia transport unavailable") },
    val wikipediaTransportFactory: WikipediaTransportFactory = WikipediaTransportFactory { wikipediaTransport },
    val certificateFetcher: CertificateFetcher = CertificateFetcher { throw IOException("Certificate fetcher unavailable") },
    val braveSearchTransport: BraveSearchTransport = BraveSearchTransport { throw IOException("Brave Search transport unavailable") },
    val webFetchTransport: WebFetchTransport = WebFetchTransport { throw IOException("Web fetch transport unavailable") },
    lockedPinnedLifetimeHours: Int? = null,
    speechFactory: SpeechEngineFactory = SpeechEngineFactory.Unavailable,
    audioCaptureSource: AudioCaptureSource = AudioCaptureSource.Unavailable,
    voicePermissionGate: VoicePermissionGate = NoVoicePermissionGate,
    onWatchVoiceScreenOff: ((() -> Unit)?) -> Unit = {},
    ttsFactory: TtsEngineFactory = TtsEngineFactory.Unavailable,
    audioPlaybackSink: AudioPlaybackSink = AudioPlaybackSink.Unavailable,
    onWatchVoiceOutputScreenOff: ((() -> Unit)?) -> Unit = {},
    val speechModels: List<SpeechModelSpec> = buildList {
        if (speechFactory.isAvailable) {
            add(SpeechModels.WHISPER_BASE_EN)
            add(SpeechModels.SILERO_VAD)
        }
        if (ttsFactory.isAvailable) {
            add(SpeechModels.KOKORO_82M)
        }
    },
    private val onClosing: () -> Unit = {},
    keyVault: KeyVault? = null,
    armedScheduleStore: ArmedScheduleStore = ArmedScheduleStore(layout.armedJobs),
    armedJobStagingStore: ArmedJobStagingStore? = null,
    val alarmRegistrar: TimerAlarmRegistrar = TimerAlarmRegistrar.None,
    private val monotonicMillis: () -> Long = { System.nanoTime() / 1_000_000L },
    private val isExternalEngineActive: () -> Boolean = { false },
    private val awaitExternalEngineIdle: suspend () -> Unit = {},
    private val wallClockMillis: () -> Long = clock::nowMillis,
    private val zoneProvider: () -> ZoneId = ZoneId::systemDefault,
    usbHostPlatform: UsbHostPlatform = UsbHostPlatform.Unavailable,
    cacheDir: File = File(layout.settings.parentFile ?: File("."), "usb-cache"),
    minBackupMemoryKiB: Int = PpbBackupValidator.DEFAULT_MIN_MEMORY_KIB,
    onSettingsOpened: (AppSettings) -> Unit = {},
) : UnlockedSession, MessageLifetimeSetting, ModelMemorySetting {

    private val _writeFailure = MutableStateFlow<String?>(null)

    /**
     * What went wrong in the last write that failed (an exception's name), until the screen has
     * shown it ([writeFailureShown]). A write that throws (a full disk) must not crash the app;
     * the other writes go on, and the next change of the same file is a new attempt.
     */
    val writeFailure: StateFlow<String?> = _writeFailure.asStateFlow()

    private val writerScope = CoroutineScope(SupervisorJob() + ioDispatcher)

    /** Where [answerEvents] is told what the chats are doing. Ended in [close]. */
    private val watchScope = CoroutineScope(SupervisorJob() + mainDispatcher)

    /** Every write to the session's files goes through here. [close] gives it time to finish before the data key goes. */
    private val writer = CoalescingWriter(writerScope, LAZY_WRITE_MILLIS) { _, failure -> _writeFailure.value = failure.javaClass.simpleName }

    /** The encrypted settings. */
    val settings: SettingsStore

    /** The chats, and the reply that may be being written in one of them. */
    val chat: ChatController

    /** The shared encrypted Markdown vault for local file tools. */
    val markdownVault: MarkdownFileStore

    /** The encrypted store of user-trusted TLS leaf certificates pinned to `host:port`. */
    val trustedCertificateStore: TrustedCertificateStore

    /** The zeroable encrypted store holding the user's Brave Search API token (`brave-key.enc`). */
    val braveApiKeyStore: BraveApiKeyStore

    /** The encrypted store of armed countdown wakeup timers (`timers.enc`). */
    val timerStore: TimerStore

    /** The encrypted store of recurring background prompt schedules (`schedules.enc`). */
    val scheduleStore: ScheduleStore

    private val sessionStoreRef: SessionStore
    private val inboxKeyStore: InboxKeyStore
    private val pendingInboxStore: PendingInboxStore
    private val sessionIds: IdSource = ids
    private val stopwatches = ConcurrentHashMap<String, StopwatchBook>()
    private val inboxIngestMutex = Mutex()

    override val inboxPublicKeyBase64: String

    /** Clock used to timestamp newly trusted certificates and inspect their validity windows. */
    val sessionClock: Clock = clock

    private val wikipediaService = WikipediaService(wikipediaTransport)
    private val braveSearchService = BraveSearchService(braveSearchTransport)
    private val webFetchService = WebFetchService(webFetchTransport)

    /** Session-scoped on-device English voice-to-text coordinator. */
    val voiceInput: VoiceInputController

    /** Session-scoped on-device English text-to-voice readout coordinator. */
    val voiceOutput: VoiceOutputController

    /** Session-scoped phone-to-phone USB Host ADB APK sharing coordinator. */
    val usbShare: UsbShareController

    /** The saves of the model's memory; null where the platform cannot keep one ([memoryPlatform]). */
    private val memoryKeeper: ModelMemoryKeeper?

    /** Whether the app's screen is in front, as the activity last said ([cameOnScreen], [leftScreen]). Main thread only. */
    private var inSight = true

    /** Set while the session only finishes its answer behind the lock, and once it is ending. */
    @Volatile
    private var finishingOnly = false

    /** Set once [close] begins so background tasks do not submit or run new writes during teardown. */
    @Volatile
    private var closing = false

    /** True once [finishOnly] or [close] has begun on this session. */
    val isClosingOrFinishingOnly: Boolean
        get() = finishingOnly || closing

    /** Returns the session-scoped monotonic [StopwatchBook] for [chatId]. */
    fun stopwatchForChat(chatId: String): StopwatchBook =
        stopwatches.computeIfAbsent(chatId) { StopwatchBook(monotonicMillis) }

    init {
        try {
            val settingsStore = SettingsStore.open(
                SealedFile(layout.settings, DataLayout.SETTINGS_PURPOSE, cipher, layout.kept, "settings"),
                writer,
                knownMessageLifetime = lockedMessageLifetimeHours?.let(MessageLifetime::fromStoredHours),
                knownKeepModelMemory = lockedKeepModelMemory,
                knownPinnedLifetime = lockedPinnedLifetimeHours?.let(PinnedChatLifetime::fromStoredHours),
            )
            onSettingsOpened(settingsStore.settings.value)
            val sessionStore = SessionStore(
                sessions = SealedDirectory(layout.sessions, DataLayout::sessionPurpose, cipher, layout.kept, "session"),
                indexFile = SealedFile(layout.sessionIndex, DataLayout.SESSION_INDEX_PURPOSE, cipher, layout.kept, "session-index"),
                memory = memoryFiles,
                pinnedSessions = SealedDirectory(layout.pinnedSessions, DataLayout::sessionPurpose, cipher, layout.kept, "session"),
            )
            val noteStore = MarkdownFileStore.open(
                notes = SealedDirectory(layout.notes, DataLayout::notePurpose, cipher, layout.kept, "note"),
                indexFile = SealedFile(layout.noteIndex, DataLayout.NOTE_INDEX_PURPOSE, cipher, layout.kept, "note-index"),
                clock = clock,
                ids = ids,
            )
            val certStore = TrustedCertificateStore.open(
                file = SealedFile(layout.trustedCertificates, DataLayout.TRUSTED_CERTIFICATES_PURPOSE, cipher, layout.kept, "trusted-certs"),
                writer = writer,
            )
            val keyStore = BraveApiKeyStore.open(
                file = SealedFile(layout.braveKey, DataLayout.BRAVE_KEY_PURPOSE, cipher, layout.kept, "brave-key"),
            )
            val openedInboxKeys = InboxKeyStore(
                file = SealedFile(layout.inboxPrivateKey, DataLayout.INBOX_PRIV_PURPOSE, cipher, layout.kept, "inbox-priv"),
            )
            val ensuredPublicKeyBase64 = openedInboxKeys.ensurePublicKeyBase64()
            val inboxDropBox = PendingInboxStore(
                directory = layout.pendingInbox,
                purposeOf = DataLayout::pendingInboxPurpose,
            )
            val effectiveVault = keyVault ?: TransientSessionJobKeyVault()
            val stagingStore = armedJobStagingStore ?: ArmedJobStagingStore(
                directory = layout.armedJobs,
                vault = effectiveVault,
                scheduleStore = armedScheduleStore,
            )
            sessionStoreRef = sessionStore
            inboxKeyStore = openedInboxKeys
            pendingInboxStore = inboxDropBox
            inboxPublicKeyBase64 = ensuredPublicKeyBase64
            markdownVault = noteStore
            trustedCertificateStore = certStore
            braveApiKeyStore = keyStore
            val markdownTools = MarkdownTools(noteStore)
            val wikipediaTools = WikipediaTools(wikipediaService) { settingsStore.settings.value.wikipediaEndpoint }
            var controller: ChatController? = null
            val braveSearchTools = BraveSearchTools(
                service = braveSearchService,
                apiKey = keyStore,
                preferences = { settingsStore.settings.value.braveSearch },
                onAlwaysAllow = { settingsStore.update(urgent = true) { it.withBraveAlwaysAllow(true) } },
                confirmation = { query -> controller?.requestBraveSearchConfirmation(query) ?: BraveSearchDecision.DENY },
            )
            val webFetchTools = WebFetchTools(
                service = webFetchService,
                preferences = { settingsStore.settings.value.webFetch },
                trustedProvenanceUrls = { (controller?.activeTurnProvenanceUrls().orEmpty()) + braveSearchService.verifiedUrls() },
                confirmation = { req -> controller?.requestWebFetchConfirmation(req) ?: WebFetchDecision.DENY },
                onAlwaysAllowDomain = { domain -> settingsStore.update(urgent = true) { it.withAddedWebFetchDomain(domain) } },
            )
            settings = settingsStore
            settingsStore.whenWikipediaEndpointChanges(wikipediaService::clearCache)
            // Nothing else uses the files yet: what has expired goes before anything is shown or
            // restored, the model's memory first; and all of it where none may be kept now.
            val now = clock.nowMillis()
            val currentSettings = settingsStore.settings.value
            memoryFiles.sweep(currentSettings.messageLifetime, now, currentSettings.pinnedChatLifetime)
            if (memoryPlatform == null || !currentSettings.keepModelMemory) deleteMemoryFiles()
            val defaultModelId = models.firstOrNull()?.id ?: us.theworkmans.proseplow.core.model.ModelCatalog.default.id
            if (inboxDropBox.hasPendingItems()) {
                inboxDropBox.ingestAll(
                    keyStore = openedInboxKeys,
                    sessionStore = sessionStore,
                    defaultModelId = defaultModelId,
                    messageLifetime = currentSettings.messageLifetime,
                    pinnedLifetime = currentSettings.pinnedChatLifetime,
                    nowMillis = now,
                    ids = ids,
                )
            }
            val opened = sessionStore.expireAll(
                sessionStore.open(),
                currentSettings.messageLifetime,
                now,
                currentSettings.pinnedChatLifetime,
            )
            val survivingChatIds = opened.index.sessions.mapTo(HashSet()) { it.id }
            val loadChatForStaging: (String) -> us.theworkmans.proseplow.core.chat.ChatSession? = { chatId ->
                val activeController = controller
                if (activeController != null) {
                    activeController.snapshotForStaging(chatId)
                } else {
                    try {
                        (sessionStore.load(chatId) as? SessionStore.Loaded.Readable)?.session
                    } catch (e: KeyDestroyedException) {
                        throw e
                    } catch (_: IOException) {
                        null
                    }
                }
            }
            val openedSchedules = ScheduleStore.open(
                file = SealedFile(layout.schedules, DataLayout.SCHEDULES_PURPOSE, cipher, layout.kept, "schedules"),
                writer = writer,
                stagingStore = stagingStore,
                alarmRegistrar = alarmRegistrar,
                settingsProvider = { settingsStore.settings.value },
                trustedCertificatesProvider = { certStore.certificates.value },
                braveApiKeyProvider = keyStore,
                models = models,
                contextLimits = contextLimits,
                loadChatSession = loadChatForStaging,
                wallClockMillis = wallClockMillis,
                zoneProvider = zoneProvider,
                ids = ids,
                onExactAlarmUsed = { recordPermissionUsed(AppSettings.PERMISSION_EXACT_ALARMS) },
                survivingChatIds = survivingChatIds,
            )
            scheduleStore = openedSchedules
            val openedTimers = TimerStore.open(
                file = SealedFile(layout.timers, DataLayout.TIMERS_PURPOSE, cipher, layout.kept, "timers"),
                writer = writer,
                stagingStore = stagingStore,
                alarmRegistrar = alarmRegistrar,
                settingsProvider = { settingsStore.settings.value },
                trustedCertificatesProvider = { certStore.certificates.value },
                braveApiKeyProvider = keyStore,
                models = models,
                contextLimits = contextLimits,
                loadChatSession = loadChatForStaging,
                clock = clock,
                ids = ids,
                onExactAlarmUsed = { recordPermissionUsed(AppSettings.PERMISSION_EXACT_ALARMS) },
                survivingChatIds = survivingChatIds,
            )
            timerStore = openedTimers
            val timerTools = TimerTools(
                stopwatchForChat = ::stopwatchForChat,
                backend = openedTimers,
                currentChatId = { controller?.activeTurnSessionId() },
                currentModelId = { controller?.activeTurnModelId() ?: defaultModelId },
                parentUnattendedDepth = { controller?.activeTurnUnattendedDepth() },
            )
            val scheduleTools = ScheduleTools(
                backend = openedSchedules,
                currentChatId = { controller?.activeTurnSessionId() },
                currentModelId = { controller?.activeTurnModelId() ?: defaultModelId },
                unattendedDepth = { controller?.activeTurnUnattendedDepth()?.let { it + 1 } ?: 0 },
                zoneProvider = zoneProvider,
            )
            var keeper: ModelMemoryKeeper? = null
            val chats = ChatController(
                store = sessionStore,
                writer = writer,
                engine = engine,
                models = models,
                opened = opened,
                requestSettings = { model ->
                    val current = settingsStore.settings.value
                    val chosen = contextLimits.chosen(model, current.contextTokens(model.id))
                    val enabledTools = if (model.supportsTools) current.tools(model.id) else ModelTools()
                    val executor = if (enabledTools.anyEnabled) SessionToolExecutor(enabledTools, markdownTools, wikipediaTools, braveSearchTools = braveSearchTools, webFetchTools = webFetchTools, timerTools = timerTools, scheduleTools = scheduleTools) else null
                    ModelRequestSettings(
                        current.systemPrompt(model.id).ifEmpty { null },
                        current.sampling(model),
                        current.maxNewTokens(model, contextLimits.limit(model, chosen)),
                        chosen,
                        executor?.extraSystemText,
                        executor,
                    )
                },
                clock = clock,
                ids = ids,
                mainDispatcher = mainDispatcher,
                ioDispatcher = ioDispatcher,
                onReplyFinished = answerEvents::onReplyFinished,
                lifetime = { settingsStore.settings.value.messageLifetime },
                expiryIntervalMillis = expiryIntervalMillis,
                memoryVault = { keeper?.vault() },
                onTurnEnded = ::onTurnEnded,
                onMemoryRestored = { keeper?.noteRestored() },
                deleteSavedMemory = memoryFiles::deleteAll,
                // Never out of sight, and never behind the lock.
                mayReadAhead = { inSight && !finishingOnly },
                pinnedLifetime = { settingsStore.settings.value.pinnedChatLifetime },
                onChatRemoved = { removedId ->
                    stopwatches.remove(removedId)
                    openedTimers.onChatRemoved(removedId)
                    openedSchedules.onChatRemoved(removedId)
                },
                isExternalEngineActive = isExternalEngineActive,
                awaitExternalEngineIdle = awaitExternalEngineIdle,
            )
            controller = chats
            // A system prompt that is replaced or cleared stays neither in the saved memory nor
            // in what the store may save next.
            settingsStore.whenSystemPromptChanges(chats::systemPromptChanged)
            keeper = memoryPlatform?.let { platform ->
                val store = MemoryStore(
                    files = memoryFiles,
                    conversations = chats,
                    build = platform.build,
                    modelFileLength = platform.modelFileLength,
                    lifetime = { settingsStore.settings.value.messageLifetime },
                    clock = clock,
                    streamFile = { file, purpose -> SealedStreamFile(file, purpose, cipher) },
                    freeSpace = platform.freeSpace,
                    setFileDate = { file, millis -> file.setLastModified(millis) },
                    beforeAppend = platform.beforeAppend,
                    pinnedLifetime = { settingsStore.settings.value.pinnedChatLifetime },
                )
                ModelMemoryKeeper(
                    engine = engine,
                    store = store,
                    ioDispatcher = ioDispatcher,
                    heldConversation = chats::heldConversationKey,
                    requestsBuilt = { chats.requestsBuilt },
                    enabled = settingsStore.settings.value.keepModelMemory,
                    saveBoundMillis = memorySaveBoundMillis,
                )
            }
            chat = chats
            memoryKeeper = keeper
        } catch (e: Exception) {
            // The session was never opened: its writer must not stay behind.
            writerScope.cancel()
            watchScope.cancel()
            throw e
        }
        val chats = chat
        voiceInput = VoiceInputController(
            speechFactory = speechFactory,
            audioSource = audioCaptureSource,
            permissionGate = voicePermissionGate,
            onRecordPermissionUsed = { recordPermissionUsed(AppSettings.PERMISSION_MICROPHONE) },
            onWatchScreenOff = onWatchVoiceScreenOff,
            onDeliverFallbackDraft = { chatId, segment ->
                val existing = (chats.state.value.open.takeIf { it.id == chatId } as? OpenChat.Ready)?.session?.draft.orEmpty()
                chats.setDraft(chatId, VoiceDraftAppender.appendSegment(existing, segment))
            },
            mainDispatcher = mainDispatcher,
            captureDispatcher = ioDispatcher,
            transcribeDispatcher = ioDispatcher,
        )
        voiceOutput = VoiceOutputController(
            ttsFactory = ttsFactory,
            audioSink = audioPlaybackSink,
            onBeforeSpeak = voiceInput::abortImmediately,
            onWatchScreenOff = onWatchVoiceOutputScreenOff,
            mainDispatcher = mainDispatcher,
            synthDispatcher = ioDispatcher,
            playbackDispatcher = ioDispatcher,
        )
        usbShare = UsbShareController(
            platform = usbHostPlatform,
            cacheDir = cacheDir,
            minBackupMemoryKiB = minBackupMemoryKiB,
            wallClockMillis = wallClockMillis,
            mainDispatcher = mainDispatcher,
            ioDispatcher = ioDispatcher,
        )
        val savingOutOfSight = memoryKeeper?.savingOutOfSight ?: MutableStateFlow(false)
        watchScope.launch {
            // A save that an answer ending out of sight asked for counts as part of that answer:
            // the keep-alive that was running for it covers the save too.
            combine(chats.state.map { it.turn != null }, savingOutOfSight) { writing, saving -> writing || saving }
                .distinctUntilChanged()
                .collect { writing -> answerEvents.onWriting(writing) }
        }
        var lastStagingInputs = Triple(
            settings.settings.value,
            trustedCertificateStore.certificates.value,
            braveApiKeyStore.mutationVersion.value,
        )
        watchScope.launch {
            combine(
                settings.settings,
                trustedCertificateStore.certificates,
                braveApiKeyStore.mutationVersion,
            ) { currentSettings, certs, keyVer ->
                Triple(currentSettings, certs, keyVer)
            }.collect { currentInputs ->
                if (currentInputs != lastStagingInputs) {
                    lastStagingInputs = currentInputs
                    if (!closing) {
                        writer.submit(ARMED_JOBS_REFRESH_KEY, urgent = true) {
                            if (!closing) {
                                timerStore.refreshAllStagedBundles()
                                scheduleStore.refreshAllStagedBundles()
                            }
                        }
                    }
                }
            }
        }
    }

    /** Deletes the model's saved memory, without the key; what cannot be deleted now is tried again at the next opening. */
    private fun deleteMemoryFiles() {
        try {
            memoryFiles.deleteAll()
        } catch (_: IOException) {
            // See above.
        }
    }

    val viewModelStore = ViewModelStore()

    /** How long chats are kept, by the encrypted setting. */
    val messageLifetime: MessageLifetime get() = settings.settings.value.messageLifetime

    /** [messageLifetime] as the lock counts it, in hours; the lock copies it at every unlock. */
    override val messageLifetimeHours: Int get() = messageLifetime.storedHours

    override fun changeMessageLifetimeHours(hours: Int) {
        MessageLifetime.fromStoredHours(hours)?.let(::changeMessageLifetime)
    }

    /**
     * Makes [lifetime] how long messages are kept, and removes at once what has expired under
     * it. Main thread. The screen asks for confirmation before a limit that deletes messages now
     * (a shorter one, or any after Never); the readable copy of the lock is the caller's to write.
     */
    fun changeMessageLifetime(lifetime: MessageLifetime) {
        settings.update(urgent = true) { it.copy(messageLifetime = lifetime) }
        chat.expireMessages(urgent = true)
    }

    /** How long pinned chats are kept, by the encrypted setting. */
    val pinnedChatLifetime: PinnedChatLifetime get() = settings.settings.value.pinnedChatLifetime

    /** [pinnedChatLifetime] as the lock counts it, in hours; the lock copies it at every unlock. */
    override val pinnedLifetimeHours: Int get() = pinnedChatLifetime.storedHours

    override fun changePinnedLifetimeHours(hours: Int) {
        PinnedChatLifetime.fromStoredHours(hours)?.let(::changePinnedChatLifetime)
    }

    /**
     * Makes [lifetime] how long pinned chats are kept, and removes at once what has expired under
     * it. Main thread. The screen asks for confirmation before a limit that deletes pinned chats
     * now; the readable copy of the lock is the caller's to write.
     */
    fun changePinnedChatLifetime(lifetime: PinnedChatLifetime) {
        settings.update(urgent = true) { it.copy(pinnedChatLifetime = lifetime) }
        chat.expireMessages(urgent = true)
    }

    fun writeFailureShown() {
        _writeFailure.value = null
    }

    /** Active global MediaWiki endpoint configured for Wikipedia tools. */
    fun wikipediaEndpoint(): WikipediaEndpoint = settings.settings.value.wikipediaEndpoint

    /**
     * Optional contact email currently configured for `en.wikipedia.org` `User-Agent` headers.
     * Never returned when a custom endpoint is active.
     */
    fun wikipediaContactEmail(): String? {
        val current = settings.settings.value
        return if (current.wikipediaEndpoint.isDefault) current.wikipediaEmail.ifEmpty { null } else null
    }

    /** Snapshot of user-trusted TLS leaf certificates currently pinned in the encrypted store. */
    fun trustedCertificates(): List<TrustedCertificate> = trustedCertificateStore.certificates.value

    /** Exact web result URLs returned by non-failed Brave Search calls during this unlocked session. */
    fun verifiedBraveSearchUrls(): Set<String> = braveSearchService.verifiedUrls()

    /** True when optional notifications have been blocked inside the app on Android 9 to 12 (`settings.enc`). */
    fun notificationsSuppressed(): Boolean = settings.settings.value.notificationsSuppressed

    /** True when microphone voice input has been blocked inside the app on Android 9 to 12 (`settings.enc`). */
    fun microphoneSuppressed(): Boolean = settings.settings.value.microphoneSuppressed

    /** True when exact alarms have been blocked inside the app on Android 12+ (`settings.enc`). */
    fun exactAlarmsSuppressed(): Boolean = settings.settings.value.exactAlarmsSuppressed

    /** True when one or more sealed wakeup items currently wait in `files/pending-inbox/`. */
    fun hasPendingInboxItems(): Boolean = pendingInboxStore.hasPendingItems()

    /**
     * Asynchronously ingests any newly written `files/pending-inbox/<id>.enc` items into this live
     * unlocked session (for example when a locked wakeup finishes right after the user unlocks).
     */
    fun ingestPendingInboxAsync() {
        writerScope.launch {
            inboxIngestMutex.withLock {
                if (finishingOnly || !pendingInboxStore.hasPendingItems()) return@withLock
                val defaultModelId = models.firstOrNull()?.id ?: us.theworkmans.proseplow.core.model.ModelCatalog.default.id
                val ingested = ArrayList<us.theworkmans.proseplow.core.chat.ChatSession>()
                try {
                    pendingInboxStore.ingestAll(
                        keyStore = inboxKeyStore,
                        sessionStore = sessionStoreRef,
                        defaultModelId = defaultModelId,
                        messageLifetime = settings.settings.value.messageLifetime,
                        pinnedLifetime = settings.settings.value.pinnedChatLifetime,
                        nowMillis = sessionClock.nowMillis(),
                        ids = sessionIds,
                        resolveLiveSession = chat::sessionSnapshot,
                        onIngestedSession = { session -> ingested += session },
                    )
                } catch (_: IOException) {
                    return@withLock
                }
                if (ingested.isNotEmpty()) {
                    withContext(mainDispatcher) {
                        for (updated in ingested) {
                            chat.acceptIngestedSession(updated)
                        }
                    }
                }
            }
        }
    }

    /** Stops any active microphone capture and zeroes PCM buffers immediately. */
    fun stopVoiceInputImmediately() = voiceInput.abortImmediately()

    /** Stops any active voice input or voice readout and zeroes all PCM buffers immediately. */
    fun stopSpeechImmediately() {
        voiceInput.abortImmediately()
        voiceOutput.stopImmediately()
    }

    /** Records [sessionClock]'s monotonic timestamp for [permissionId] in `files/settings.enc`. */
    fun recordPermissionUsed(permissionId: String) {
        if (!AppSettings.isValidPermissionId(permissionId)) return
        val now = sessionClock.nowMillis()
        if (now <= 0L) return
        settings.update(urgent = true) { it.withPermissionLastUsed(permissionId, now) }
    }

    override val modelMemorySupported: Boolean get() = memoryKeeper != null

    override val keepModelMemory: Boolean get() = memoryKeeper != null && settings.settings.value.keepModelMemory

    /** The switch as the settings hold it, whatever the platform; the lock copies it at every unlock. */
    override val keepModelMemorySetting: Boolean get() = settings.settings.value.keepModelMemory

    /**
     * The switch "Keep the model's memory after locking". Main thread. Off deletes the saved
     * memory at once and stops a save that is running; nothing is then saved or restored until
     * it is turned on again. Does nothing where the platform cannot keep the memory.
     */
    override fun changeKeepModelMemory(keep: Boolean) {
        val keeper = memoryKeeper ?: return
        settings.update(urgent = true) { it.copy(keepModelMemory = keep) }
        keeper.setEnabled(keep)
    }

    /**
     * Hands everything that is waiting to be written to the disk now, without waiting for it.
     * Called when the app leaves the screen: the process may not live to see the lock.
     */
    fun flushWrites() = writer.flush()

    override suspend fun prepareForBackupExport() {
        withContext(ioDispatcher) {
            inboxIngestMutex.withLock {
                if (!finishingOnly && pendingInboxStore.hasPendingItems()) {
                    val defaultModelId = models.firstOrNull()?.id ?: us.theworkmans.proseplow.core.model.ModelCatalog.default.id
                    val ingested = ArrayList<us.theworkmans.proseplow.core.chat.ChatSession>()
                    try {
                        pendingInboxStore.ingestAll(
                            keyStore = inboxKeyStore,
                            sessionStore = sessionStoreRef,
                            defaultModelId = defaultModelId,
                            messageLifetime = settings.settings.value.messageLifetime,
                            pinnedLifetime = settings.settings.value.pinnedChatLifetime,
                            nowMillis = sessionClock.nowMillis(),
                            ids = sessionIds,
                            resolveLiveSession = chat::sessionSnapshot,
                            onIngestedSession = { session -> ingested += session },
                        )
                    } catch (_: IOException) {
                        // Best-effort ingestion before export.
                    }
                    if (ingested.isNotEmpty()) {
                        withContext(mainDispatcher) {
                            for (updated in ingested) {
                                chat.acceptIngestedSession(updated)
                            }
                        }
                    }
                }
            }
            withTimeoutOrNull(writeTimeoutMillis) { writer.awaitIdle() }
        }
    }

    /**
     * The app's screen has left the front for real (not for a rotation). Main thread. What is
     * waiting is written now ([flushWrites]), and, while the app is unlocked and no answer is
     * being written, the model's memory is saved if the engine finds enough new in it
     * ([us.theworkmans.proseplow.core.engine.SaveTrigger.LEFT_SCREEN]): the process may be frozen
     * or ended before the lock comes.
     */
    fun leftScreen() {
        voiceInput.abortImmediately()
        voiceOutput.stopImmediately()
        flushWrites()
        inSight = false
        // Nothing is read ahead out of sight; the save below would stop it in any case.
        chat.stopReadingAhead()
        saveIfIdle(outOfSight = false)
    }

    /** The app's screen is in front again. Main thread. */
    fun cameOnScreen() {
        inSight = true
    }

    /** A reply has ended ([ChatController]'s `onTurnEnded`); out of sight, the memory is saved as on leaving the screen. */
    private fun onTurnEnded() {
        if (!inSight) saveIfIdle(outOfSight = true)
    }

    /** Asks for a save on leaving the screen only while the session is unlocked and on its own, and nothing is being written. */
    private fun saveIfIdle(outOfSight: Boolean) {
        if (finishingOnly || chat.state.value.turn != null) return
        memoryKeeper?.saveOnLeaving(outOfSight)
    }

    /**
     * Clears the screens' ViewModels: when the app locks, and when the activity finishes (not for
     * a rotation). What the screens changed is already with the writer, which is told to hurry.
     * A reply that is being written goes on: it belongs to the session, and ends in [close].
     * The store can be used again afterwards.
     */
    override fun clearScreens() {
        viewModelStore.clear()
        writer.flush()
    }

    /**
     * Whether a close as [SessionClose.UNATTENDED] could keep the model's memory for the next
     * unlock: the platform keeps one and the switch is on, a model is loaded, the engine holds the
     * conversation of a chat whose text the store may save now ([ChatController.holdsSavableConversation]),
     * and that memory is not known to be on disk already, or a save of it is running
     * ([ModelMemoryKeeper.closeCouldSave]). Whether the engine finds it worth saving is the
     * engine's to say and is not asked: that would wait for the engine. Main thread; reads only
     * what is in memory.
     */
    override fun unattendedCloseKeeps(): Boolean {
        val keeper = memoryKeeper ?: return false
        return keeper.closeCouldSave() && engine.state.value is EngineState.Ready && chat.holdsSavableConversation()
    }

    /** The keep-alive has ended during the unattended close, or before it: the save is stopped and waited for no more ([ModelMemoryKeeper.hurry]). */
    override fun hurryClose() {
        memoryKeeper?.hurry()
    }

    /** An answer is being written, in whichever chat. */
    override fun hasUnfinishedWork(): Boolean = chat.state.value.turn != null

    override suspend fun awaitWorkFinished() {
        chat.state.first { it.turn == null }
    }

    override fun adoptStagedUsbShareBackup(displayName: String?, stagedFile: File) =
        usbShare.adoptValidatedBackupFile(displayName, stagedFile)

    override fun onUsbShareBackupPickFailed(invalidFile: Boolean) =
        usbShare.onExternalBackupPickFailed(invalidFile)

    /** Behind the lock: the answer that is being written is finished and saved; nothing else begins. */
    override fun finishOnly() {
        finishingOnly = true
        voiceInput.abortImmediately()
        voiceOutput.stopImmediately()
        usbShare.pauseForLease()
        chat.finishOnly()
    }

    override fun resume() {
        finishingOnly = false
        inSight = true
        usbShare.resumeFromLease()
        chat.resume()
    }

    /**
     * Ends the session, in this order (for "Lock now" and a reset, [SessionClose.IMMEDIATE], a
     * save of the model's memory under way is stopped first of all, as in step 2):
     * 1. The reply in flight is stopped, and a restore of the model's memory in progress with
     *    it. What was written of the reply is kept, marked as stopped, and handed to the writer
     *    with everything else that changed.
     * 2. The model's memory. For a close that nobody waits at ([SessionClose.UNATTENDED]: the app
     *    locked by itself, or an answer finished behind the lock has ended) a save that is
     *    running is joined, or one is started, and waited for at most the save bound (ten
     *    seconds). Then, and at once for "Lock now" and a reset ([SessionClose.IMMEDIATE]),
     *    whatever is still saving is stopped. Should the keep-alive end in the meantime, the lock
     *    says so ([hurryClose]): the save is stopped at that moment, wherever the close is, and the
     *    rest of it goes on as for [SessionClose.IMMEDIATE]. A memory saved before stays on disk
     *    either way.
     * 3. The engine forgets the conversation without deleting what was saved of it
     *    ([InferenceEngine.forgetKeepingSavedMemory]); the model stays loaded.
     * 4. The writer accepts nothing more and gets [writeTimeoutMillis] to finish what it was
     *    given.
     *
     * Then this returns, and the lock destroys the data key. Every step is bounded, so that a
     * native call or a write that hangs cannot keep the key alive for ever; and each step is
     * taken whatever became of the one before.
     *
     * A write that is stuck in the disk when the time is up is not waited for: it cannot be
     * interrupted, and the key must go. Its bytes were sealed before, so it may still reach the
     * disk when the disk lets it; everything queued behind it fails, because sealing needs the
     * key. [awaitStopped] waits for that last write, for the reset. Until it has ended, another
     * unlock can already be writing the same file, and the late write may then replace the
     * newer content with what this session had; the stores cannot tell the two apart. The
     * same holds for a save of the model's memory: its writer thread may still be writing
     * ciphertext, and [awaitStopped] waits for it as well.
     */
    override suspend fun close(how: SessionClose) {
        closing = true
        withContext(NonCancellable + mainDispatcher) {
            finishingOnly = true
            voiceInput.close()
            voiceOutput.close()
            usbShare.closeImmediately()
        }
        // "Lock now" and a reset keep nothing: a save under way is stopped before anything else,
        // so that the chats' shutdown below never waits behind it (a forgetting that is queued
        // for the engine waits for the engine, which a save stuck on the disk would hold).
        if (how == SessionClose.IMMEDIATE) memoryKeeper?.close(SessionClose.IMMEDIATE)
        try {
            chat.shutdown()
        } finally {
            // No answer is being written any more, said here in case the watcher was not yet told.
            watchScope.cancel()
            withContext(NonCancellable + mainDispatcher) { answerEvents.onWriting(false) }
            try {
                memoryKeeper?.close(how)
            } finally {
                try {
                    forgetConversation()
                } finally {
                    try {
                        withTimeoutOrNull(writeTimeoutMillis) {
                            withContext(ioDispatcher) {
                                timerStore.refreshAllStagedBundles()
                                scheduleStore.refreshAllStagedBundles()
                            }
                        }
                    } catch (_: Exception) {
                        // Best-effort refresh of RECENT_CONTEXT staged chat snapshots before key destruction.
                    }
                    stopwatches.clear()
                    wikipediaService.clearCache()
                    braveSearchService.clearVerifiedUrls()
                    webFetchService.clearCache()
                    onClosing()
                    withTimeoutOrNull(writeTimeoutMillis) { writer.closeAndJoin() }
                    // Not joined: a blocking write cannot be cancelled, and waiting for it here is
                    // what would keep the key alive.
                    writerScope.cancel()
                }
            }
        }
    }

    /**
     * Returns when the writer has really ended (the write that [close] may have left behind has
     * returned), and every writer thread of a save of the model's memory with it, however long
     * that takes. Nothing of this session writes a file after that. A deletion may still come:
     * the engine may delete the saved memory late (its thread was stuck and gets to a
     * forgetting only now), and turning the switch off deletes it on a thread of its own. Both
     * only ever delete, needing no key, which can do no harm to what follows.
     */
    override suspend fun awaitStopped() {
        writerScope.coroutineContext.job.join()
        memoryKeeper?.awaitStopped()
    }

    /**
     * Makes the engine drop the conversation, and waits for that, but not for ever. What was
     * saved of the memory stays for the next unlock: a memory that had to go was deleted when its
     * messages went. The request is made in a scope of its own: once made it is carried out even
     * if this session's close is given up on.
     */
    private suspend fun forgetConversation() {
        // When a locked wakeup is still finishing on the shared engine, this session never ran on
        // the engine and the locked wakeup's own finally block will call engine.forget().
        if (isExternalEngineActive()) return
        val forgetting = CoroutineScope(ioDispatcher).launch {
            try {
                engine.forgetKeepingSavedMemory()
            } catch (e: CancellationException) {
                throw e
            } catch (_: RuntimeException) {
                // Forgetting failed; freeing the model forgets for certain.
                try {
                    engine.unload()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: RuntimeException) {
                    // Nothing more can be asked of this engine.
                }
            }
        }
        withTimeoutOrNull(ChatController.ENGINE_TIMEOUT_MILLIS) { forgetting.join() }
    }

    private companion object {
        const val WRITE_TIMEOUT_MILLIS = 10_000L
        const val ARMED_JOBS_REFRESH_KEY = "armed-jobs-refresh"

        /** How long a close for a lock by itself waits for the model's memory to be saved. */
        const val MEMORY_SAVE_BOUND_MILLIS = SessionClose.KEEPING_WAIT_SECONDS * 1000L

        /** How far the files may lag behind a reply that is streaming or a text that is being typed. */
        const val LAZY_WRITE_MILLIS = 1_000L

        val NoVoicePermissionGate = object : VoicePermissionGate {
            override val isOsPermissionGranted: Boolean = false
            override val isRemovedWhenLocked: Boolean = false
            override val isBlockedInApp: Boolean = false
            override fun ensureRevokeOnKillRegistered() = Unit
        }
    }
}

/**
 * Fallback in-memory per-job [KeyVault] used only when an isolated unit test constructs
 * [AppSession] directly without passing a platform or test [KeyVault].
 */
private class TransientSessionJobKeyVault : KeyVault {
    private val keys = ConcurrentHashMap<String, SecretKey>()

    override fun createBindingKey(generation: Int) = throw UnsupportedOperationException()
    override fun bind(generation: Int, input: ByteArray): ByteArray = throw UnsupportedOperationException()
    override fun createBiometricKey(generation: Int) = throw UnsupportedOperationException()
    override fun biometricEncryptCipher(generation: Int): Cipher = throw UnsupportedOperationException()
    override fun biometricDecryptCipher(generation: Int, iv: ByteArray): Cipher = throw UnsupportedOperationException()
    override fun keys(): Set<KeyId> = emptySet()
    override fun delete(key: KeyId) = Unit

    override fun createJobKey(jobId: String) {
        require(KeyId.isValidJobId(jobId)) { "Invalid job id" }
        val secret = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        keys[jobId] = secret
    }

    override fun sealWithJobKey(jobId: String, aad: ByteArray, plaintext: ByteArray): ByteArray {
        val secret = keys[jobId] ?: throw KeyUnavailableException("Missing transient job key $jobId")
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, secret)
        if (aad.isNotEmpty()) cipher.updateAAD(aad)
        return cipher.iv + cipher.doFinal(plaintext)
    }

    override fun openWithJobKey(jobId: String, aad: ByteArray, wrapped: ByteArray): ByteArray {
        val secret = keys[jobId] ?: throw KeyUnavailableException("Missing transient job key $jobId")
        if (wrapped.size < 12 + 16) throw UndecryptableException("Truncated transient job bundle")
        val iv = wrapped.copyOfRange(0, 12)
        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, secret, GCMParameterSpec(128, iv))
            if (aad.isNotEmpty()) cipher.updateAAD(aad)
            cipher.doFinal(wrapped, 12, wrapped.size - 12)
        } catch (e: GeneralSecurityException) {
            throw UndecryptableException("Transient job bundle decryption failed", e)
        }
    }

    override fun hasJobKey(jobId: String): Boolean = keys.containsKey(jobId)

    override fun deleteJobKey(jobId: String) {
        keys.remove(jobId)
    }

    override fun jobKeyIds(): Set<String> = keys.keys.toSet()

    override fun deleteAll() {
        keys.clear()
    }
}
