package us.theworkmans.proseplow

import android.text.format.DateUtils
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.dropUnlessResumed
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.navigation.NavController
import androidx.navigation.NavDestination.Companion.hasRoute
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.toRoute
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.serialization.Serializable
import us.theworkmans.proseplow.chat.ChatController
import us.theworkmans.proseplow.chat.ChatScreen
import us.theworkmans.proseplow.chat.ChatViewModel
import us.theworkmans.proseplow.chat.VoiceInputController
import us.theworkmans.proseplow.chat.VoiceOutputController
import us.theworkmans.proseplow.files.MarkdownFilesScreen
import us.theworkmans.proseplow.files.MarkdownFilesViewModel
import us.theworkmans.proseplow.lock.SecurityViewModel
import us.theworkmans.proseplow.security.AppLock
import us.theworkmans.proseplow.settings.AboutScreen
import us.theworkmans.proseplow.settings.AndroidRuntimePermissionPlatform
import us.theworkmans.proseplow.settings.BraveSearchHistoryScreen
import us.theworkmans.proseplow.settings.BraveSearchHistoryViewModel
import us.theworkmans.proseplow.settings.BraveSearchSettingsScreen
import us.theworkmans.proseplow.settings.BraveSearchSettingsViewModel
import us.theworkmans.proseplow.settings.ModelSettingsScreen
import us.theworkmans.proseplow.settings.PermissionsScreen
import us.theworkmans.proseplow.settings.PermissionsViewModel
import us.theworkmans.proseplow.settings.RuntimePermissionPlatform
import us.theworkmans.proseplow.settings.SettingsScreen
import us.theworkmans.proseplow.settings.SettingsViewModel
import us.theworkmans.proseplow.settings.ThirdPartyNoticesScreen
import us.theworkmans.proseplow.settings.ThirdPartyNoticesViewModel
import us.theworkmans.proseplow.settings.TrustedCertificatesScreen
import us.theworkmans.proseplow.settings.TrustedCertificatesViewModel
import us.theworkmans.proseplow.settings.WebFetchAllowedDomainsScreen
import us.theworkmans.proseplow.settings.WebFetchSettingsScreen
import us.theworkmans.proseplow.settings.WikipediaEndpointProbeViewModel
import us.theworkmans.proseplow.settings.WikipediaSettingsScreen
import us.theworkmans.proseplow.settings.readThirdPartyNotices
import us.theworkmans.proseplow.terms.TermsRecordScreen
import us.theworkmans.proseplow.timers.SchedulesTimersScreen
import us.theworkmans.proseplow.timers.SchedulesTimersViewModel
import us.theworkmans.proseplow.usb.UsbShareController
import us.theworkmans.proseplow.usb.UsbShareScreen
import us.theworkmans.proseplow.usb.UsbShareViewModel

@Serializable
private data object ChatRoute

@Serializable
private data object SettingsRoute

@Serializable
private data object WikipediaSettingsRoute

@Serializable
private data object BraveSearchSettingsRoute

@Serializable
private data object BraveSearchHistoryRoute

@Serializable
private data object WebFetchSettingsRoute

@Serializable
private data object WebFetchAllowedDomainsRoute

@Serializable
private data object MarkdownFilesRoute

@Serializable
private data object SchedulesTimersRoute

@Serializable
private data object TrustedCertificatesRoute

@Serializable
private data object PermissionsRoute

/** The page of one model's settings. The id is a catalogue id, which is no secret; nothing else of a model is in the route. */
@Serializable
private data class ModelSettingsRoute(val modelId: String)

@Serializable
private data object AboutRoute

@Serializable
private data object ThirdPartyNoticesRoute

/** The terms that were agreed to, and when: the same screen from About and from the chat screen's "Information". */
@Serializable
private data object TermsRoute

@Serializable
private data object UsbShareRoute

/**
 * The unlocked app: the chat, with Settings, About, the third-party notices and the terms that
 * were agreed to behind it. It is
 * composed only while [session] is open, under a ViewModelStoreOwner that is the session's, so a
 * lock clears every screen's ViewModel. The chats and the reply that may be running are not in
 * any ViewModel: they are the session's ([AppSession.chat]) and carry on whichever screen is in
 * front.
 *
 * Two things here belong to the whole unlocked app rather than to one screen:
 * - The screen stays on while a reply is being written, on any of the screens.
 * - When the app leaves the screen, what is waiting to be written is written at once, because
 *   the process may be killed before the lock gets to close the session.
 */
@Composable
fun AppNavigation(
    session: AppSession,
    appLock: AppLock<*>,
    permissionPlatform: RuntimePermissionPlatform? = null,
) {
    KeepScreenOnWhileActive(session.chat, session.voiceInput, session.voiceOutput, session.usbShare)
    LifecycleStartEffect(session) {
        onStopOrDispose { session.flushWrites() }
    }

    val appContext = LocalContext.current.applicationContext
    val resolvedPermissionPlatform = remember(permissionPlatform, appContext) {
        permissionPlatform ?: AndroidRuntimePermissionPlatform(appContext)
    }
    val formatPermissionTime: (Long) -> String = remember(appContext) {
        { millis ->
            DateUtils.formatDateTime(
                appContext,
                millis,
                DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_YEAR or DateUtils.FORMAT_SHOW_TIME,
            )
        }
    }

    val navController = rememberNavController()
    val openUsbShareRequested by appLock.openUsbShareRequested.collectAsStateWithLifecycle()
    LaunchedEffect(openUsbShareRequested) {
        if (openUsbShareRequested) {
            appLock.usbShareOpenRequestConsumed()
            navController.navigate(UsbShareRoute) {
                launchSingleTop = true
            }
        }
    }
    DisposableEffect(navController, session) {
        val listener = NavController.OnDestinationChangedListener { _, destination, _ ->
            if (!destination.hasRoute<ChatRoute>()) {
                session.stopSpeechImmediately()
            }
        }
        navController.addOnDestinationChangedListener(listener)
        onDispose { navController.removeOnDestinationChangedListener(listener) }
    }
    NavHost(navController = navController, startDestination = ChatRoute) {
        composable<ChatRoute> {
            val chatViewModel: ChatViewModel = viewModel(
                factory = viewModelFactory {
                    initializer {
                        ChatViewModel(
                            controller = session.chat,
                            settings = session.settings,
                            writeFailure = session.writeFailure,
                            onWriteFailureShown = session::writeFailureShown,
                            voiceInput = session.voiceInput,
                            voiceOutput = session.voiceOutput,
                            activeTimersCount = combine(
                                session.timerStore.timers,
                                session.scheduleStore.schedules,
                            ) { timers, schedules ->
                                timers.size + schedules.count { it.enabled }
                            }.distinctUntilChanged(),
                            initialActiveTimerCount = session.timerStore.timers.value.size +
                                session.scheduleStore.schedules.value.count { it.enabled },
                        )
                    }
                },
            )
            val securityStatus by appLock.status.collectAsStateWithLifecycle()
            ChatScreen(
                viewModel = chatViewModel,
                onOpenSettings = dropUnlessResumed {
                    session.stopSpeechImmediately()
                    navController.navigate(SettingsRoute)
                },
                onOpenSchedulesTimers = dropUnlessResumed {
                    session.stopSpeechImmediately()
                    navController.navigate(SchedulesTimersRoute)
                },
                onOpenMarkdownFiles = dropUnlessResumed {
                    session.stopSpeechImmediately()
                    navController.navigate(MarkdownFilesRoute)
                },
                onOpenInformation = dropUnlessResumed {
                    session.stopSpeechImmediately()
                    navController.navigate(TermsRoute)
                },
                onLock = appLock::lock,
                onLockAndRequirePassphrase = if (securityStatus.biometricEnabled) appLock::lockAndRequirePassphrase else null,
            )
        }
        composable<SchedulesTimersRoute> {
            val timersViewModel: SchedulesTimersViewModel = viewModel(
                factory = viewModelFactory {
                    initializer {
                        SchedulesTimersViewModel(
                            timerStore = session.timerStore,
                            scheduleStore = session.scheduleStore,
                            settings = session.settings,
                            chat = session.chat,
                            models = session.models,
                            sdkInt = resolvedPermissionPlatform.sdkInt,
                            isOsExactAlarmGranted = {
                                resolvedPermissionPlatform.isOsPermissionGranted(
                                    us.theworkmans.proseplow.settings.ManagedPermissionId.EXACT_ALARMS,
                                )
                            },
                            onAllowExactAlarmsInApp = {
                                resolvedPermissionPlatform.onExactAlarmsBlockedInApp(false)
                            },
                            nowWallMillis = session.sessionClock::nowMillis,
                        )
                    }
                },
            )
            SchedulesTimersScreen(
                viewModel = timersViewModel,
                onBack = dropUnlessResumed { navController.popBackStack() },
            )
        }
        composable<MarkdownFilesRoute> {
            val filesViewModel: MarkdownFilesViewModel = viewModel(
                factory = viewModelFactory { initializer { MarkdownFilesViewModel(store = session.markdownVault) } },
            )
            MarkdownFilesScreen(
                viewModel = filesViewModel,
                onBack = dropUnlessResumed { navController.popBackStack() },
            )
        }
        composable<SettingsRoute> {
            val settingsViewModel: SettingsViewModel = viewModel(
                factory = viewModelFactory { initializer { SettingsViewModel(session.settings, session.models, contextLimits = session.contextLimits) } },
            )
            val securityViewModel: SecurityViewModel = viewModel(
                factory = viewModelFactory { initializer { SecurityViewModel(appLock, session, session) } },
            )
            val probeViewModel: WikipediaEndpointProbeViewModel = viewModel(
                factory = viewModelFactory {
                    initializer {
                        WikipediaEndpointProbeViewModel(
                            settings = session.settings,
                            trustedCertificates = session.trustedCertificateStore,
                            transportFactory = session.wikipediaTransportFactory,
                        )
                    }
                },
            )
            val permissionsViewModel: PermissionsViewModel = viewModel(
                factory = viewModelFactory {
                    initializer {
                        PermissionsViewModel(
                            settings = session.settings,
                            platform = resolvedPermissionPlatform,
                            formatTimestamp = formatPermissionTime,
                        )
                    }
                },
            )
            LifecycleResumeEffect(permissionsViewModel) {
                permissionsViewModel.refresh()
                onPauseOrDispose { }
            }
            val probeStatus by probeViewModel.status.collectAsStateWithLifecycle()
            val hasBraveApiKey by session.braveApiKeyStore.hasKey.collectAsStateWithLifecycle()
            val permissionsState by permissionsViewModel.state.collectAsStateWithLifecycle()
            val lifecycle = LocalLifecycleOwner.current.lifecycle
            SettingsScreen(
                viewModel = settingsViewModel,
                security = securityViewModel,
                probeStatus = probeStatus,
                hasBraveApiKey = hasBraveApiKey,
                permissionsSummary = permissionsState.summary,
                onBack = dropUnlessResumed { navController.popBackStack() },
                // As dropUnlessResumed does for the others: a second tap during the transition opens nothing.
                onOpenModel = { modelId -> if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) navController.navigate(ModelSettingsRoute(modelId)) },
                onOpenWikipedia = dropUnlessResumed { navController.navigate(WikipediaSettingsRoute) },
                onOpenBraveSearch = dropUnlessResumed { navController.navigate(BraveSearchSettingsRoute) },
                onOpenWebFetch = dropUnlessResumed { navController.navigate(WebFetchSettingsRoute) },
                onOpenPermissions = dropUnlessResumed { navController.navigate(PermissionsRoute) },
                onOpenUsbShare = dropUnlessResumed { navController.navigate(UsbShareRoute) },
                onOpenAbout = dropUnlessResumed { navController.navigate(AboutRoute) },
            )
        }
        composable<PermissionsRoute> {
            val permissionsViewModel: PermissionsViewModel = viewModel(
                factory = viewModelFactory {
                    initializer {
                        PermissionsViewModel(
                            settings = session.settings,
                            platform = resolvedPermissionPlatform,
                            formatTimestamp = formatPermissionTime,
                        )
                    }
                },
            )
            PermissionsScreen(
                viewModel = permissionsViewModel,
                onBack = dropUnlessResumed { navController.popBackStack() },
                onLockNow = appLock::lock,
            )
        }
        composable<WikipediaSettingsRoute> { entry ->
            val wikipediaViewModel: SettingsViewModel = viewModel(
                factory = viewModelFactory { initializer { SettingsViewModel(session.settings, session.models, contextLimits = session.contextLimits) } },
            )
            val probeOwner = remember(entry) {
                runCatching { navController.getBackStackEntry<SettingsRoute>() }.getOrDefault(entry)
            }
            val probeViewModel: WikipediaEndpointProbeViewModel = viewModel(
                viewModelStoreOwner = probeOwner,
                factory = viewModelFactory {
                    initializer {
                        WikipediaEndpointProbeViewModel(
                            settings = session.settings,
                            trustedCertificates = session.trustedCertificateStore,
                            transportFactory = session.wikipediaTransportFactory,
                        )
                    }
                },
            )
            val probeStatus by probeViewModel.status.collectAsStateWithLifecycle()
            val trustedCerts by session.trustedCertificateStore.certificates.collectAsStateWithLifecycle()
            WikipediaSettingsScreen(
                viewModel = wikipediaViewModel,
                probeStatus = probeStatus,
                probeQuery = probeViewModel.probeQuery,
                onRetestEndpoint = probeViewModel::retest,
                trustedCertificateCount = trustedCerts.size,
                onBack = dropUnlessResumed { navController.popBackStack() },
                onOpenTrustedCertificates = dropUnlessResumed { navController.navigate(TrustedCertificatesRoute) },
            )
        }
        composable<BraveSearchSettingsRoute> {
            val settingsViewModel: SettingsViewModel = viewModel(
                factory = viewModelFactory { initializer { SettingsViewModel(session.settings, session.models, contextLimits = session.contextLimits) } },
            )
            val braveViewModel: BraveSearchSettingsViewModel = viewModel(
                factory = viewModelFactory {
                    initializer {
                        BraveSearchSettingsViewModel(
                            keyStore = session.braveApiKeyStore,
                            transport = session.braveSearchTransport,
                        )
                    }
                },
            )
            BraveSearchSettingsScreen(
                viewModel = settingsViewModel,
                braveViewModel = braveViewModel,
                onBack = dropUnlessResumed { navController.popBackStack() },
                onOpenSearchHistory = dropUnlessResumed { navController.navigate(BraveSearchHistoryRoute) },
            )
        }
        composable<BraveSearchHistoryRoute> {
            val historyViewModel: BraveSearchHistoryViewModel = viewModel(
                factory = viewModelFactory {
                    initializer {
                        BraveSearchHistoryViewModel(
                            chat = session.chat,
                            settings = session.settings,
                            clock = session.sessionClock,
                            formatTimestamp = formatPermissionTime,
                        )
                    }
                },
            )
            BraveSearchHistoryScreen(
                viewModel = historyViewModel,
                onBack = dropUnlessResumed { navController.popBackStack() },
            )
        }
        composable<WebFetchSettingsRoute> {
            val webFetchViewModel: SettingsViewModel = viewModel(
                factory = viewModelFactory { initializer { SettingsViewModel(session.settings, session.models, contextLimits = session.contextLimits) } },
            )
            WebFetchSettingsScreen(
                viewModel = webFetchViewModel,
                onBack = dropUnlessResumed { navController.popBackStack() },
                onOpenAllowedDomains = dropUnlessResumed { navController.navigate(WebFetchAllowedDomainsRoute) },
            )
        }
        composable<WebFetchAllowedDomainsRoute> {
            val domainsViewModel: SettingsViewModel = viewModel(
                factory = viewModelFactory { initializer { SettingsViewModel(session.settings, session.models, contextLimits = session.contextLimits) } },
            )
            WebFetchAllowedDomainsScreen(
                viewModel = domainsViewModel,
                onBack = dropUnlessResumed { navController.popBackStack() },
            )
        }
        composable<TrustedCertificatesRoute> {
            val certsViewModel: TrustedCertificatesViewModel = viewModel(
                factory = viewModelFactory {
                    initializer {
                        TrustedCertificatesViewModel(
                            store = session.trustedCertificateStore,
                            fetcher = session.certificateFetcher,
                            clock = session.sessionClock,
                        )
                    }
                },
            )
            TrustedCertificatesScreen(
                viewModel = certsViewModel,
                onBack = dropUnlessResumed { navController.popBackStack() },
            )
        }
        composable<ModelSettingsRoute> { entry ->
            val modelId = entry.toRoute<ModelSettingsRoute>().modelId
            val model = session.models.firstOrNull { it.id == modelId }
            if (model == null) {
                // A page that came back from saved state for a model this build no longer has.
                LaunchedEffect(modelId) { navController.popBackStack() }
            } else {
                val modelViewModel: SettingsViewModel = viewModel(
                    factory = viewModelFactory { initializer { SettingsViewModel(session.settings, session.models, contextLimits = session.contextLimits) } },
                )
                ModelSettingsScreen(
                    viewModel = modelViewModel,
                    model = model,
                    onBack = dropUnlessResumed { navController.popBackStack() },
                    onOpenMarkdownFiles = dropUnlessResumed { navController.navigate(MarkdownFilesRoute) },
                    onOpenSchedulesTimers = dropUnlessResumed { navController.navigate(SchedulesTimersRoute) },
                )
            }
        }
        composable<AboutRoute> {
            AboutScreen(
                models = session.models,
                speechModels = session.speechModels,
                onBack = dropUnlessResumed { navController.popBackStack() },
                onOpenNotices = dropUnlessResumed { navController.navigate(ThirdPartyNoticesRoute) },
                onOpenTerms = dropUnlessResumed { navController.navigate(TermsRoute) },
                onOpenUsbShare = dropUnlessResumed { navController.navigate(UsbShareRoute) },
            )
        }
        composable<UsbShareRoute> {
            val usbViewModel: UsbShareViewModel = viewModel(
                factory = viewModelFactory { initializer { UsbShareViewModel(session.usbShare) } },
            )
            UsbShareScreen(
                viewModel = usbViewModel,
                onBack = dropUnlessResumed { navController.popBackStack() },
                onRequestAttachBackup = appLock::requestOpenUsbShareBackupDocument,
            )
        }
        composable<TermsRoute> {
            val status by appLock.status.collectAsStateWithLifecycle()
            TermsRecordScreen(agreement = status.termsAgreement, onBack = dropUnlessResumed { navController.popBackStack() })
        }
        composable<ThirdPartyNoticesRoute> {
            val resources = LocalResources.current
            val noticesViewModel: ThirdPartyNoticesViewModel = viewModel(
                factory = viewModelFactory { initializer { ThirdPartyNoticesViewModel(read = { readThirdPartyNotices(resources) }) } },
            )
            ThirdPartyNoticesScreen(viewModel = noticesViewModel, onBack = dropUnlessResumed { navController.popBackStack() })
        }
    }
}

/**
 * Keeps the screen on while a reply is being written, voice input is actively recording or
 * transcribing, voice readout is actively speaking, or an active USB app-sharing transfer is
 * running, so the phone does not fall asleep mid-answer, mid-dictation, mid-readout or
 * mid-transfer.
 */
@Composable
private fun KeepScreenOnWhileActive(
    chat: ChatController,
    voiceInput: VoiceInputController,
    voiceOutput: VoiceOutputController,
    usbShare: UsbShareController,
) {
    val generating by remember(chat) { chat.state.map { it.turn != null }.distinctUntilChanged() }
        .collectAsStateWithLifecycle(initialValue = false)
    val voiceActive by remember(voiceInput) { voiceInput.state.map { it.isActive }.distinctUntilChanged() }
        .collectAsStateWithLifecycle(initialValue = false)
    val readoutActive by remember(voiceOutput) { voiceOutput.state.map { it.isActive }.distinctUntilChanged() }
        .collectAsStateWithLifecycle(initialValue = false)
    val usbActive by usbShare.isTransferActive.collectAsStateWithLifecycle()
    val keepOn = generating || voiceActive || readoutActive || usbActive
    val view = LocalView.current
    DisposableEffect(view, keepOn) {
        view.keepScreenOn = keepOn
        onDispose { view.keepScreenOn = false }
    }
}
