package us.theworkmans.proseplow.settings

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import us.theworkmans.proseplow.AppSession
import us.theworkmans.proseplow.DataLayout
import us.theworkmans.proseplow.core.chat.Clock
import us.theworkmans.proseplow.core.engine.FakeInferenceEngine
import us.theworkmans.proseplow.core.model.ModelCatalog
import us.theworkmans.proseplow.core.tools.ScheduleCadence
import us.theworkmans.proseplow.core.web.WebHopRequest
import us.theworkmans.proseplow.core.web.WebHopResponse
import us.theworkmans.proseplow.core.wikipedia.CertificateInspector
import us.theworkmans.proseplow.core.wikipedia.CertificateTarget
import us.theworkmans.proseplow.core.wikipedia.WikipediaEndpoint
import us.theworkmans.proseplow.data.AppSettings
import us.theworkmans.proseplow.data.ArmedJobStagingStore
import us.theworkmans.proseplow.data.ArmedScheduleStore
import us.theworkmans.proseplow.data.CoalescingWriter
import us.theworkmans.proseplow.data.LockedContextMode
import us.theworkmans.proseplow.data.ScheduleStore
import us.theworkmans.proseplow.data.SealedFile
import us.theworkmans.proseplow.data.SettingsStore
import us.theworkmans.proseplow.data.TimerAlarmRegistrar
import us.theworkmans.proseplow.data.TimerStore
import us.theworkmans.proseplow.network.WebFetchHttpClient
import us.theworkmans.proseplow.network.WikipediaHttpClient
import us.theworkmans.proseplow.security.AppFiles
import us.theworkmans.proseplow.security.SessionClose
import us.theworkmans.proseplow.security.SoftwareKeyVault
import us.theworkmans.proseplow.security.TestKeys
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URL
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.X509TrustManager

@OptIn(ExperimentalCoroutinesApi::class)
class PermissionsViewModelTest {

    @get:Rule
    val temp = TemporaryFolder()

    private val mainDispatcher = StandardTestDispatcher()
    private val cipher = TestKeys.cipher()
    private val files by lazy { AppFiles(temp.newFolder("files"), temp.newFolder("cache")) }
    private val layout by lazy { DataLayout(files) }

    @Before
    fun setUp() {
        Dispatchers.setMain(mainDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun TestScope.openSettingsStore(): SettingsStore {
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val writer = CoalescingWriter(scope, lazyMillis = 1_000) { _, failure ->
            throw AssertionError("Unexpected write failure", failure)
        }
        return SettingsStore.open(
            SealedFile(layout.settings, DataLayout.SETTINGS_PURPOSE, cipher, layout.kept, "settings"),
            writer,
        )
    }

    private class FakePermissionPlatform(
        override var sdkInt: Int,
        var notificationsOsGranted: Boolean = false,
        var localNetworkOsGranted: Boolean = false,
        var microphoneOsGranted: Boolean = false,
        var exactAlarmsOsGranted: Boolean = false,
    ) : RuntimePermissionPlatform {
        val pendingKillRevocations = LinkedHashSet<ManagedPermissionId>()
        val revokeOnKillCalls = ArrayList<ManagedPermissionId>()
        var pre33NotificationsBlocked = false
        var pre33MicrophoneBlocked = false
        var exactAlarmsBlocked = false
        var autoMicrophoneRevokeOnKillCalls = 0

        val localNetworkAllowedInSession: Boolean
            get() = sdkInt < 37 || (localNetworkOsGranted && ManagedPermissionId.LOCAL_NETWORK !in pendingKillRevocations)

        val notificationsAllowedInSession: Boolean
            get() = notificationsOsGranted &&
                ManagedPermissionId.NOTIFICATIONS !in pendingKillRevocations &&
                !pre33NotificationsBlocked

        val microphoneAllowedInSession: Boolean
            get() = microphoneOsGranted &&
                ManagedPermissionId.MICROPHONE !in pendingKillRevocations &&
                !pre33MicrophoneBlocked

        override fun isOsPermissionGranted(id: ManagedPermissionId): Boolean = when (id) {
            ManagedPermissionId.NOTIFICATIONS -> notificationsOsGranted
            ManagedPermissionId.LOCAL_NETWORK -> sdkInt >= 37 && localNetworkOsGranted
            ManagedPermissionId.MICROPHONE -> microphoneOsGranted
            ManagedPermissionId.EXACT_ALARMS -> sdkInt >= 31 && exactAlarmsOsGranted
        }

        override fun isPendingKillRevocation(id: ManagedPermissionId): Boolean =
            id in pendingKillRevocations

        override fun clearPendingKillRevocation(id: ManagedPermissionId) {
            pendingKillRevocations.remove(id)
        }

        override fun revokeOnKillAndBlockInSession(id: ManagedPermissionId) {
            pendingKillRevocations += id
            revokeOnKillCalls += id
        }

        override fun onPre33NotificationsBlockedInApp(blocked: Boolean) {
            pre33NotificationsBlocked = blocked
        }

        override fun onPre33MicrophoneBlockedInApp(blocked: Boolean) {
            pre33MicrophoneBlocked = blocked
        }

        override fun onExactAlarmsBlockedInApp(blocked: Boolean) {
            exactAlarmsBlocked = blocked
        }

        override fun ensureMicrophoneRevokeOnKill() {
            if (sdkInt >= 33 && microphoneOsGranted) {
                autoMicrophoneRevokeOnKillCalls++
            }
        }
    }

    @Test
    fun `API 28-32 blocks notifications in-app immediately, persists across sessions, offers App info fallback and clears once OS disables`() = runTest {
        val store = openSettingsStore()
        val platform = FakePermissionPlatform(sdkInt = 30, notificationsOsGranted = true)
        val vm = PermissionsViewModel(store, platform, CertificateInspector::formatUtcMillis)
        runCurrent()

        val initial = vm.state.value
        val notif0 = initial.items.single { it.id == ManagedPermissionId.NOTIFICATIONS }
        val lan0 = initial.items.single { it.id == ManagedPermissionId.LOCAL_NETWORK }
        assertEquals(PermissionGrantStatus.Granted, notif0.status)
        assertTrue(notif0.canRemove)
        assertFalse(notif0.showLockToFinish)
        assertFalse(notif0.showOpenAppInfo)
        assertTrue(notif0.showLastUsed)
        assertNull(notif0.lastUsedMillis)
        assertNull(notif0.formattedLastUsed)

        // Below Android 17, Local network is clearly shown as not a separate permission with no Remove/Add action.
        assertEquals(PermissionGrantStatus.NotSeparateOnThisAndroid, lan0.status)
        assertFalse(lan0.canRemove)
        assertFalse(lan0.showLockToFinish)
        assertFalse(lan0.showOpenAppInfo)
        assertFalse(lan0.showLastUsed)
        assertEquals(PermissionsSummary(grantedCount = 1), initial.summary)

        // Clicking Remove on Android 9-12 blocks optional notifications immediately without calling API 33+ revokeSelfPermissionOnKill.
        vm.removePermission(ManagedPermissionId.NOTIFICATIONS)
        runCurrent()

        assertTrue(platform.pre33NotificationsBlocked)
        assertFalse(platform.notificationsAllowedInSession)
        assertTrue(platform.revokeOnKillCalls.isEmpty())
        assertTrue("BG-09: notificationsAsked remains true so the app never auto-prompts", store.settings.value.notificationsAsked)
        assertTrue(store.settings.value.notificationsSuppressed)

        val afterRemove = vm.state.value
        val notif1 = afterRemove.items.single { it.id == ManagedPermissionId.NOTIFICATIONS }
        assertEquals(PermissionGrantStatus.BlockedInApp, notif1.status)
        assertFalse(notif1.canRemove)
        assertFalse(notif1.showLockToFinish)
        assertTrue(notif1.showOpenAppInfo)
        assertEquals(PermissionsSummary(blockedInAppCount = 1), afterRemove.summary)

        // Re-opening from encrypted storage in a fresh process while OS notifications are still enabled restores BlockedInApp.
        val reopenedStore = openSettingsStore()
        val freshPlatform = FakePermissionPlatform(sdkInt = 32, notificationsOsGranted = true)
        val reopenedVm = PermissionsViewModel(reopenedStore, freshPlatform, CertificateInspector::formatUtcMillis)
        runCurrent()
        assertTrue(freshPlatform.pre33NotificationsBlocked)
        assertEquals(
            PermissionGrantStatus.BlockedInApp,
            reopenedVm.state.value.items.single { it.id == ManagedPermissionId.NOTIFICATIONS }.status,
        )

        // User opens system App info, switches notifications off at the OS level, and returns (ON_RESUME -> refresh).
        freshPlatform.notificationsOsGranted = false
        reopenedVm.refresh()
        runCurrent()

        assertFalse(freshPlatform.pre33NotificationsBlocked)
        assertFalse("Persisted pre-33 suppression clears once OS notifications are off", reopenedStore.settings.value.notificationsSuppressed)
        val notifOff = reopenedVm.state.value.items.single { it.id == ManagedPermissionId.NOTIFICATIONS }
        assertEquals(PermissionGrantStatus.NotGranted, notifOff.status)
        assertFalse(notifOff.canRemove)
        assertFalse(notifOff.showOpenAppInfo)
        assertEquals(PermissionsSummary(), reopenedVm.state.value.summary)

        // If user later turns notifications back on in system App info, ON_RESUME detects the re-grant cleanly.
        freshPlatform.notificationsOsGranted = true
        reopenedVm.refresh()
        runCurrent()
        assertEquals(
            PermissionGrantStatus.Granted,
            reopenedVm.state.value.items.single { it.id == ManagedPermissionId.NOTIFICATIONS }.status,
        )
    }

    @Test
    fun `API 33-36 calls revokeSelfPermissionOnKill on Remove, shows Lock now to finish removing, and migrates pre-33 blocks`() = runTest {
        val store = openSettingsStore()
        val platform = FakePermissionPlatform(sdkInt = 34, notificationsOsGranted = false)
        val vm = PermissionsViewModel(store, platform, CertificateInspector::formatUtcMillis)
        runCurrent()

        // Initially not granted: zero Remove/Add actions, and removePermission is a strict no-op.
        assertEquals(
            PermissionGrantStatus.NotGranted,
            vm.state.value.items.single { it.id == ManagedPermissionId.NOTIFICATIONS }.status,
        )
        assertEquals(
            PermissionGrantStatus.NotSeparateOnThisAndroid,
            vm.state.value.items.single { it.id == ManagedPermissionId.LOCAL_NETWORK }.status,
        )
        vm.removePermission(ManagedPermissionId.NOTIFICATIONS)
        assertTrue(platform.revokeOnKillCalls.isEmpty())

        // User grants POST_NOTIFICATIONS in context -> ON_RESUME updates to Granted.
        platform.notificationsOsGranted = true
        vm.refresh()
        runCurrent()
        assertEquals(
            PermissionGrantStatus.Granted,
            vm.state.value.items.single { it.id == ManagedPermissionId.NOTIFICATIONS }.status,
        )

        // Clicking Remove calls revokeSelfPermissionOnKill, blocks in-session notifications, and offers Lock now to finish removing.
        vm.removePermission(ManagedPermissionId.NOTIFICATIONS)
        runCurrent()

        assertEquals(listOf(ManagedPermissionId.NOTIFICATIONS), platform.revokeOnKillCalls)
        assertFalse(platform.notificationsAllowedInSession)
        assertTrue(store.settings.value.notificationsAsked)
        assertFalse("API 33+ uses OS revokeSelfPermissionOnKill rather than pre-33 suppression", store.settings.value.notificationsSuppressed)

        val removing = vm.state.value.items.single { it.id == ManagedPermissionId.NOTIFICATIONS }
        assertEquals(PermissionGrantStatus.RemovedWhenLocked, removing.status)
        assertFalse(removing.canRemove)
        assertTrue(removing.showLockToFinish)
        assertFalse(removing.showOpenAppInfo)
        assertEquals(PermissionsSummary(removedWhenLockedCount = 1), vm.state.value.summary)

        // Process ends at lock -> OS strips POST_NOTIFICATIONS -> refresh transitions to NotGranted.
        platform.notificationsOsGranted = false
        vm.refresh()
        runCurrent()
        assertFalse(platform.isPendingKillRevocation(ManagedPermissionId.NOTIFICATIONS))
        assertEquals(
            PermissionGrantStatus.NotGranted,
            vm.state.value.items.single { it.id == ManagedPermissionId.NOTIFICATIONS }.status,
        )

        // Upgrade migration: an Android 12 device with notificationsSuppressed = true upgrades to Android 13+ with OS grant on.
        val preUpgradeJson = SettingsCodecForTest.withPre33Suppressed()
        layout.settings.writeBytes(cipher.seal(DataLayout.SETTINGS_PURPOSE, preUpgradeJson.toByteArray(Charsets.UTF_8)))
        val upgradedStore = openSettingsStore()
        val upgradedPlatform = FakePermissionPlatform(sdkInt = 33, notificationsOsGranted = true)
        val upgradedVm = PermissionsViewModel(upgradedStore, upgradedPlatform, CertificateInspector::formatUtcMillis)
        runCurrent()
        assertEquals(listOf(ManagedPermissionId.NOTIFICATIONS), upgradedPlatform.revokeOnKillCalls)
        assertFalse(upgradedStore.settings.value.notificationsSuppressed)
        assertEquals(
            PermissionGrantStatus.RemovedWhenLocked,
            upgradedVm.state.value.items.single { it.id == ManagedPermissionId.NOTIFICATIONS }.status,
        )
    }

    @Test
    fun `API 37+ audits both Notifications and Local network, blocks LAN clients immediately on Remove, records timestamps and detects re-grant`() = runTest {
        val testDispatcher = StandardTestDispatcher(testScheduler)
        var nowMillis = 1_765_000_000_000L
        val session = AppSession(
            cipher = cipher,
            layout = layout,
            engine = FakeInferenceEngine(),
            models = emptyList(),
            mainDispatcher = testDispatcher,
            ioDispatcher = testDispatcher,
            clock = Clock { nowMillis },
        )
        try {
            val platform = FakePermissionPlatform(
                sdkInt = 37,
                notificationsOsGranted = true,
                localNetworkOsGranted = true,
            )
            val vm = PermissionsViewModel(session.settings, platform, CertificateInspector::formatUtcMillis)
            runCurrent()

            assertEquals(PermissionsSummary(grantedCount = 2), vm.state.value.summary)

            // Wire WikipediaHttpClient and WebFetchHttpClient to the same session-level local-network gate and timestamp recorder.
            val lanServerHits = AtomicInteger(0)
            val recordLocalNetwork: () -> Unit = {
                if (platform.sdkInt >= 37 && platform.localNetworkAllowedInSession) {
                    session.recordPermissionUsed(AppSettings.PERMISSION_LOCAL_NETWORK)
                }
            }
            val wikiClient = WikipediaHttpClient(
                localNetworkAllowed = { platform.localNetworkAllowedInSession },
                onLocalNetworkUsed = recordLocalNetwork,
                dnsResolver = { host ->
                    if (host == "wiki.corp.example.com") {
                        arrayOf(InetAddress.getByAddress(host, byteArrayOf(192.toByte(), 168.toByte(), 1, 50)))
                    } else {
                        arrayOf(InetAddress.getByAddress(host, byteArrayOf(127, 0, 0, 1)))
                    }
                },
            )
            val emptyTrustManager = object : X509TrustManager {
                override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                    throw CertificateException("unused")
                }

                override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                    throw CertificateException("unused")
                }

                override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
            }
            val webClient = WebFetchHttpClient(
                ioDispatcher = Dispatchers.IO,
                trustedCertificates = { emptyList() },
                connectTimeoutMillis = 5_000,
                readTimeoutMillis = 5_000,
                maxResponseBytes = 4096,
                dnsResolver = { host ->
                    if (host == "intranet.example.com") {
                        arrayOf(InetAddress.getByAddress(host, byteArrayOf(192.toByte(), 168.toByte(), 1, 50)))
                    } else {
                        arrayOf(InetAddress.getByAddress(host, byteArrayOf(127, 0, 0, 1)))
                    }
                },
                systemTrustManagerProvider = { emptyTrustManager },
                connectionOpener = { uri ->
                    lanServerHits.incrementAndGet()
                    StubHttpConnection(uri.toURL(), "LAN page".toByteArray(Charsets.UTF_8))
                },
                localNetworkAllowed = { platform.localNetworkAllowedInSession },
                onLocalNetworkUsed = recordLocalNetwork,
            )

            // 1. Loopback (127.0.0.1, [::1] and [::ffff:127.0.0.1]) is NOT a LAN connection and does not stamp local_network.
            val loopbackPayload = webClient.fetchHop(
                WebHopRequest("http://127.0.0.1:8080/doc", blockPrivateAddresses = false),
            ) as WebHopResponse.Payload
            assertEquals("LAN page", loopbackPayload.body.toString(Charsets.UTF_8))
            webClient.fetchHop(WebHopRequest("http://[::1]:8080/doc", blockPrivateAddresses = false))
            webClient.fetchHop(WebHopRequest("http://[::ffff:127.0.0.1]:8080/doc", blockPrivateAddresses = false))
            runCurrent()
            assertNull(session.settings.settings.value.permissionLastUsed(AppSettings.PERMISSION_LOCAL_NETWORK))

            // 2. LAN WebFetch request (literal LAN IP, IPv4-mapped IPv6 LAN literal, and split-horizon DNS) stamps local_network.
            nowMillis = 1_765_000_060_000L
            val lanPayload = webClient.fetchHop(
                WebHopRequest("http://192.168.1.50:8080/doc", blockPrivateAddresses = false),
            ) as WebHopResponse.Payload
            assertEquals("LAN page", lanPayload.body.toString(Charsets.UTF_8))
            runCurrent()

            val lanItemAfterUse = vm.state.value.items.single { it.id == ManagedPermissionId.LOCAL_NETWORK }
            assertEquals(1_765_000_060_000L, lanItemAfterUse.lastUsedMillis)
            assertEquals(CertificateInspector.formatUtcMillis(1_765_000_060_000L), lanItemAfterUse.formattedLastUsed)

            nowMillis = 1_765_000_090_000L
            webClient.fetchHop(WebHopRequest("http://[::ffff:192.168.1.1]:8080/doc", blockPrivateAddresses = false))
            runCurrent()
            assertEquals(
                1_765_000_090_000L,
                vm.state.value.items.single { it.id == ManagedPermissionId.LOCAL_NETWORK }.lastUsedMillis,
            )

            nowMillis = 1_765_000_120_000L
            webClient.fetchHop(WebHopRequest("http://intranet.example.com:8080/doc", blockPrivateAddresses = false))
            runCurrent()
            assertEquals(
                1_765_000_120_000L,
                vm.state.value.items.single { it.id == ManagedPermissionId.LOCAL_NETWORK }.lastUsedMillis,
            )

            // 3. Notification posted stamps notifications with sessionClock.
            nowMillis = 1_765_000_180_000L
            session.recordPermissionUsed(AppSettings.PERMISSION_NOTIFICATIONS)
            runCurrent()
            val notifAfterUse = vm.state.value.items.single { it.id == ManagedPermissionId.NOTIFICATIONS }
            assertEquals(1_765_000_180_000L, notifAfterUse.lastUsedMillis)
            assertEquals(CertificateInspector.formatUtcMillis(1_765_000_180_000L), notifAfterUse.formattedLastUsed)

            // 4. User taps Remove on Local network: revokeSelfPermissionOnKill is queued, status becomes RemovedWhenLocked,
            // and BOTH WikipediaHttpClient (API + cert fetch) and WebFetchHttpClient immediately refuse LAN connections!
            val hitsBeforeRemove = lanServerHits.get()
            vm.removePermission(ManagedPermissionId.LOCAL_NETWORK)
            runCurrent()

            assertEquals(listOf(ManagedPermissionId.LOCAL_NETWORK), platform.revokeOnKillCalls)
            assertEquals(
                PermissionsSummary(grantedCount = 1, removedWhenLockedCount = 1),
                vm.state.value.summary,
            )
            val lanRemoving = vm.state.value.items.single { it.id == ManagedPermissionId.LOCAL_NETWORK }
            assertEquals(PermissionGrantStatus.RemovedWhenLocked, lanRemoving.status)
            assertTrue(lanRemoving.showLockToFinish)
            assertFalse(lanRemoving.canRemove)

            nowMillis = 1_765_000_999_000L
            val lanWikiEndpoint = (WikipediaEndpoint.parse("http://192.168.1.50:8080") as WikipediaEndpoint.Parsed.Valid).endpoint
            val splitHorizonWikiEndpoint = (WikipediaEndpoint.parse("https://wiki.corp.example.com") as WikipediaEndpoint.Parsed.Valid).endpoint
            assertThrowsIo { wikiClient.forEndpoint(lanWikiEndpoint).getJson(mapOf("action" to "query")) }
            assertThrowsIo { wikiClient.forEndpoint(splitHorizonWikiEndpoint).getJson(mapOf("action" to "query")) }
            assertThrowsIo { wikiClient.fetchLeafCertificate(CertificateTarget("192.168.1.50", 8443)) }
            assertThrowsIo { wikiClient.fetchLeafCertificate(CertificateTarget("wiki.corp.example.com", 8443)) }
            assertThrowsIo { webClient.fetchHop(WebHopRequest("http://192.168.1.50:8080/doc", blockPrivateAddresses = false)) }
            assertThrowsIo { webClient.fetchHop(WebHopRequest("http://[::ffff:192.168.1.1]:8080/doc", blockPrivateAddresses = false)) }
            assertThrowsIo { webClient.fetchHop(WebHopRequest("http://intranet.example.com:8080/doc", blockPrivateAddresses = false)) }
            assertEquals("Zero LAN requests may open a socket after Remove", hitsBeforeRemove, lanServerHits.get())
            assertEquals(
                "Refused LAN calls must not advance last-used timestamp",
                1_765_000_120_000L,
                vm.state.value.items.single { it.id == ManagedPermissionId.LOCAL_NETWORK }.lastUsedMillis,
            )

            // Loopback (IPv4, IPv6 and IPv4-mapped IPv6 loopback) continues to work even after Local network is removed.
            webClient.fetchHop(WebHopRequest("http://127.0.0.1:8080/doc", blockPrivateAddresses = false))
            webClient.fetchHop(WebHopRequest("http://[::1]:8080/doc", blockPrivateAddresses = false))
            webClient.fetchHop(WebHopRequest("http://[::ffff:127.0.0.1]:8080/doc", blockPrivateAddresses = false))

            // 5. OS completes revocation on lock/process kill -> NotGranted; user later re-grants in context -> Granted!
            platform.localNetworkOsGranted = false
            vm.refresh()
            runCurrent()
            assertEquals(
                PermissionGrantStatus.NotGranted,
                vm.state.value.items.single { it.id == ManagedPermissionId.LOCAL_NETWORK }.status,
            )

            platform.localNetworkOsGranted = true
            vm.refresh()
            runCurrent()
            val regranted = vm.state.value.items.single { it.id == ManagedPermissionId.LOCAL_NETWORK }
            assertEquals(PermissionGrantStatus.Granted, regranted.status)
            assertTrue(regranted.canRemove)
            assertEquals(PermissionsSummary(grantedCount = 2), vm.state.value.summary)
        } finally {
            session.close(SessionClose.IMMEDIATE)
        }
    }

    @Test
    fun `Microphone registers revokeSelfPermissionOnKill automatically on API 33+, blocks immediately on Remove, and migrates pre-33 suppression`() = runTest {
        val store34 = openSettingsStore()
        val platform34 = FakePermissionPlatform(sdkInt = 34, microphoneOsGranted = true)
        val vm34 = PermissionsViewModel(store34, platform34, CertificateInspector::formatUtcMillis)
        runCurrent()

        assertTrue(platform34.autoMicrophoneRevokeOnKillCalls >= 1)
        assertTrue(platform34.microphoneAllowedInSession)
        val micGranted = vm34.state.value.items.single { it.id == ManagedPermissionId.MICROPHONE }
        assertEquals(PermissionGrantStatus.Granted, micGranted.status)
        assertTrue(micGranted.canRemove)
        assertEquals(PermissionsSummary(grantedCount = 1), vm34.state.value.summary)

        // Tapping Remove stops active voice input, blocks in-session use, and shows RemovedWhenLocked.
        vm34.removePermission(ManagedPermissionId.MICROPHONE)
        runCurrent()

        assertEquals(listOf(ManagedPermissionId.MICROPHONE), platform34.revokeOnKillCalls)
        assertFalse(platform34.microphoneAllowedInSession)
        assertFalse(store34.settings.value.microphoneSuppressed)
        val micRemoving = vm34.state.value.items.single { it.id == ManagedPermissionId.MICROPHONE }
        assertEquals(PermissionGrantStatus.RemovedWhenLocked, micRemoving.status)
        assertFalse(micRemoving.canRemove)
        assertTrue(micRemoving.showLockToFinish)
        assertFalse(micRemoving.showOpenAppInfo)
        assertEquals(PermissionsSummary(removedWhenLockedCount = 1), vm34.state.value.summary)

        // Process ends at lock -> OS strips RECORD_AUDIO -> refresh transitions to NotGranted.
        platform34.microphoneOsGranted = false
        vm34.refresh()
        runCurrent()
        assertFalse(platform34.isPendingKillRevocation(ManagedPermissionId.MICROPHONE))
        assertEquals(
            PermissionGrantStatus.NotGranted,
            vm34.state.value.items.single { it.id == ManagedPermissionId.MICROPHONE }.status,
        )

        // Upgrade from Android 11/12 with microphoneSuppressed = true to Android 13+ migrates to RemovedWhenLocked.
        val preUpgradeJson = SettingsCodecForTest.withPre33MicrophoneSuppressed()
        layout.settings.writeBytes(cipher.seal(DataLayout.SETTINGS_PURPOSE, preUpgradeJson.toByteArray(Charsets.UTF_8)))
        val reopenedStore = openSettingsStore()
        val upgradedPlatform = FakePermissionPlatform(sdkInt = 34, microphoneOsGranted = true)
        val upgradedVm = PermissionsViewModel(reopenedStore, upgradedPlatform, CertificateInspector::formatUtcMillis)
        runCurrent()
        assertEquals(listOf(ManagedPermissionId.MICROPHONE), upgradedPlatform.revokeOnKillCalls)
        assertFalse(reopenedStore.settings.value.microphoneSuppressed)
        assertEquals(
            PermissionGrantStatus.RemovedWhenLocked,
            upgradedVm.state.value.items.single { it.id == ManagedPermissionId.MICROPHONE }.status,
        )
    }

    @Test
    fun `API 28-32 blocks Microphone in-app immediately, persists across sessions, and clears once OS revokes`() = runTest {
        val store30 = openSettingsStore()
        val platform30 = FakePermissionPlatform(sdkInt = 30, microphoneOsGranted = true)
        val vm30 = PermissionsViewModel(store30, platform30, CertificateInspector::formatUtcMillis)
        runCurrent()
        assertEquals(
            PermissionGrantStatus.Granted,
            vm30.state.value.items.single { it.id == ManagedPermissionId.MICROPHONE }.status,
        )

        vm30.removePermission(ManagedPermissionId.MICROPHONE)
        runCurrent()

        assertTrue(platform30.pre33MicrophoneBlocked)
        assertFalse(platform30.microphoneAllowedInSession)
        assertTrue(store30.settings.value.microphoneSuppressed)
        val micBlocked30 = vm30.state.value.items.single { it.id == ManagedPermissionId.MICROPHONE }
        assertEquals(PermissionGrantStatus.BlockedInApp, micBlocked30.status)
        assertFalse(micBlocked30.canRemove)
        assertFalse(micBlocked30.showLockToFinish)
        assertTrue(micBlocked30.showOpenAppInfo)

        val reopenedStore = openSettingsStore()
        val freshPlatform = FakePermissionPlatform(sdkInt = 32, microphoneOsGranted = true)
        val reopenedVm = PermissionsViewModel(reopenedStore, freshPlatform, CertificateInspector::formatUtcMillis)
        runCurrent()
        assertTrue(freshPlatform.pre33MicrophoneBlocked)
        assertEquals(
            PermissionGrantStatus.BlockedInApp,
            reopenedVm.state.value.items.single { it.id == ManagedPermissionId.MICROPHONE }.status,
        )

        freshPlatform.microphoneOsGranted = false
        reopenedVm.refresh()
        runCurrent()
        assertFalse(freshPlatform.pre33MicrophoneBlocked)
        assertFalse(reopenedStore.settings.value.microphoneSuppressed)
        assertEquals(
            PermissionGrantStatus.NotGranted,
            reopenedVm.state.value.items.single { it.id == ManagedPermissionId.MICROPHONE }.status,
        )
    }

    @Test
    fun `Exact alarms is NotSeparate below API 31 and blocks in-app with system Alarms & reminders link on API 31+`() = runTest {
        val store30 = openSettingsStore()
        val platform30 = FakePermissionPlatform(sdkInt = 30, exactAlarmsOsGranted = true)
        val vm30 = PermissionsViewModel(store30, platform30, CertificateInspector::formatUtcMillis)
        runCurrent()
        val exact30 = vm30.state.value.items.single { it.id == ManagedPermissionId.EXACT_ALARMS }
        assertEquals(PermissionGrantStatus.NotSeparateOnThisAndroid, exact30.status)
        assertFalse(exact30.canRemove)
        assertFalse(exact30.showOpenAppInfo)

        val store34 = openSettingsStore()
        val platform34 = FakePermissionPlatform(sdkInt = 34, exactAlarmsOsGranted = true)
        val vm34 = PermissionsViewModel(store34, platform34, CertificateInspector::formatUtcMillis)
        runCurrent()
        val exactGranted = vm34.state.value.items.single { it.id == ManagedPermissionId.EXACT_ALARMS }
        assertEquals(PermissionGrantStatus.Granted, exactGranted.status)
        assertTrue(exactGranted.canRemove)

        vm34.removePermission(ManagedPermissionId.EXACT_ALARMS)
        runCurrent()
        assertTrue(platform34.exactAlarmsBlocked)
        assertTrue(store34.settings.value.exactAlarmsSuppressed)
        val exactBlocked = vm34.state.value.items.single { it.id == ManagedPermissionId.EXACT_ALARMS }
        assertEquals(PermissionGrantStatus.BlockedInApp, exactBlocked.status)
        assertTrue(exactBlocked.showOpenAppInfo)

        // Once the user disables exact alarms in system Alarms & reminders, ON_RESUME clears suppression to NotGranted.
        platform34.exactAlarmsOsGranted = false
        vm34.refresh()
        runCurrent()
        assertFalse(platform34.exactAlarmsBlocked)
        assertFalse(store34.settings.value.exactAlarmsSuppressed)
        assertEquals(
            PermissionGrantStatus.NotGranted,
            vm34.state.value.items.single { it.id == ManagedPermissionId.EXACT_ALARMS }.status,
        )
    }

    @Test
    fun `onSettingsOpened applies exactAlarmsSuppressed before ScheduleStore and TimerStore open, and unblocking reschedules active jobs`() = runTest {
        val testDispatcher = StandardTestDispatcher(testScheduler)
        var nowMillis = 1_765_500_000_000L
        val vault = SoftwareKeyVault()
        val armedScheduleStore = ArmedScheduleStore(layout.armedJobs)
        val stagingStore = ArmedJobStagingStore(layout.armedJobs, vault, armedScheduleStore)
        val liveSession = AtomicReference<AppSession?>(null)
        var osExactGranted = true

        lateinit var platform: AndroidRuntimePermissionPlatform
        val scheduleCalls = ArrayList<Pair<String, Boolean>>()
        val registrar = object : TimerAlarmRegistrar {
            override fun canScheduleExactAlarms(): Boolean = osExactGranted && platform.allowsExactAlarms()
            override fun schedule(jobId: String, fireAtWallMillis: Long) {
                scheduleCalls += jobId to canScheduleExactAlarms()
            }
            override fun cancel(jobId: String) = Unit
        }
        platform = AndroidRuntimePermissionPlatform(
            sdkInt = 34,
            isOsGranted = { id -> id == ManagedPermissionId.EXACT_ALARMS && osExactGranted },
            rescheduleActiveTimers = {
                val active = liveSession.get()
                active?.timerStore?.rescheduleAllAlarms()
                active?.scheduleStore?.rescheduleAllAlarms()
            },
        )

        // Session 1: arm an active timer and an enabled recurring schedule, then persist
        // exactAlarmsSuppressed = true with permissionLastUsedMillis cleared (as in a backup where
        // exact alarms were never used or suppressed before arming).
        val session1 = AppSession(
            cipher = cipher,
            layout = layout,
            engine = FakeInferenceEngine(),
            models = listOf(ModelCatalog.QWEN35_0_8B),
            mainDispatcher = testDispatcher,
            ioDispatcher = testDispatcher,
            clock = Clock { nowMillis },
            keyVault = vault,
            armedScheduleStore = armedScheduleStore,
            armedJobStagingStore = stagingStore,
            alarmRegistrar = registrar,
            wallClockMillis = { nowMillis },
        )
        val timerCreated = session1.timerStore.createFromUi(
            label = "SuppressedOpenTimer",
            durationSeconds = 600L,
            prompt = "Check timer",
            modelId = ModelCatalog.QWEN35_0_8B.id,
            targetChatId = null,
            contextMode = LockedContextMode.STANDALONE,
        ) as TimerStore.CreateResult.Created
        val scheduleCreated = session1.scheduleStore.createFromUi(
            label = "SuppressedOpenSchedule",
            cadence = ScheduleCadence.Daily(9, 0),
            prompt = "Check schedule",
            modelId = ModelCatalog.QWEN35_0_8B.id,
            targetChatId = null,
            contextMode = LockedContextMode.STANDALONE,
        ) as ScheduleStore.SaveResult.Saved
        session1.settings.update(urgent = true) {
            it.copy(
                exactAlarmsSuppressed = true,
                permissionLastUsedMillis = emptyMap(),
            )
        }
        runCurrent()
        session1.close(SessionClose.IMMEDIATE)

        // Simulate a cold start (or prior session where exactAlarmsBlocked was false) opening
        // AppSession with exactAlarmsSuppressed = true in settings.enc.
        platform = AndroidRuntimePermissionPlatform(
            sdkInt = 34,
            isOsGranted = { id -> id == ManagedPermissionId.EXACT_ALARMS && osExactGranted },
            rescheduleActiveTimers = {
                val active = liveSession.get()
                active?.timerStore?.rescheduleAllAlarms()
                active?.scheduleStore?.rescheduleAllAlarms()
            },
        )
        assertTrue("Cold-start platform begins with allowsExactAlarms() == true", platform.allowsExactAlarms())
        scheduleCalls.clear()

        val session2 = AppSession(
            cipher = cipher,
            layout = layout,
            engine = FakeInferenceEngine(),
            models = listOf(ModelCatalog.QWEN35_0_8B),
            mainDispatcher = testDispatcher,
            ioDispatcher = testDispatcher,
            clock = Clock { nowMillis },
            keyVault = vault,
            armedScheduleStore = armedScheduleStore,
            armedJobStagingStore = stagingStore,
            alarmRegistrar = registrar,
            wallClockMillis = { nowMillis },
            onSettingsOpened = { loaded ->
                PermissionsViewModel.syncPlatformOnSettingsOpened(platform, loaded)
            },
        ).also { opened ->
            liveSession.set(opened)
            PermissionsViewModel.migrateSessionPermissionsOnOpen(platform, opened.settings)
        }
        try {
            assertFalse(platform.allowsExactAlarms())
            assertEquals(
                setOf(scheduleCreated.record.id, timerCreated.record.id),
                scheduleCalls.map { it.first }.toSet(),
            )
            assertTrue(
                "Every alarm registered during ScheduleStore.open and TimerStore.open must be inexact",
                scheduleCalls.all { (_, exact) -> !exact },
            )
            assertNull(
                "No false PERMISSION_EXACT_ALARMS timestamp may be recorded when exactAlarmsSuppressed is true",
                session2.settings.settings.value.permissionLastUsed(AppSettings.PERMISSION_EXACT_ALARMS),
            )

            // Transitioning onExactAlarmsBlockedInApp true -> false reschedules both active timer
            // and enabled recurring schedule back to exact and stamps PERMISSION_EXACT_ALARMS.
            scheduleCalls.clear()
            nowMillis = 1_765_500_120_000L
            session2.settings.update(urgent = true) { it.withExactAlarmsSuppressed(false) }
            platform.onExactAlarmsBlockedInApp(false)
            runCurrent()

            assertTrue(platform.allowsExactAlarms())
            assertEquals(
                setOf(timerCreated.record.id, scheduleCreated.record.id),
                scheduleCalls.map { it.first }.toSet(),
            )
            assertTrue(
                "Unblocking exact alarms must re-register active timers and schedules as exact",
                scheduleCalls.all { (_, exact) -> exact },
            )
            assertEquals(
                1_765_500_120_000L,
                session2.settings.settings.value.permissionLastUsed(AppSettings.PERMISSION_EXACT_ALARMS),
            )
        } finally {
            liveSession.set(null)
            session2.close(SessionClose.IMMEDIATE)
        }
    }

    @Test
    fun `API 33+ session open immediately migrates legacy notificationsSuppressed and microphoneSuppressed without opening PermissionsScreen`() = runTest {
        val testDispatcher = StandardTestDispatcher(testScheduler)
        val pre33BothSuppressed =
            """{"schemaVersion":1,"settings":{"systemPrompts":{},"models":{},"notificationsAsked":true,"notificationsSuppressed":true,"microphoneSuppressed":true}}"""
        layout.settings.writeBytes(cipher.seal(DataLayout.SETTINGS_PURPOSE, pre33BothSuppressed.toByteArray(Charsets.UTF_8)))

        var clearedNotifications = 0
        var stoppedVoiceInput = 0
        val grantedPlatform = AndroidRuntimePermissionPlatform(
            sdkInt = 34,
            isOsGranted = { id -> id == ManagedPermissionId.NOTIFICATIONS || id == ManagedPermissionId.MICROPHONE },
            clearReadyNotification = { clearedNotifications++ },
            stopActiveVoiceInput = { stoppedVoiceInput++ },
        )

        val sessionGranted = AppSession(
            cipher = cipher,
            layout = layout,
            engine = FakeInferenceEngine(),
            models = emptyList(),
            mainDispatcher = testDispatcher,
            ioDispatcher = testDispatcher,
            clock = Clock { 1_765_600_000_000L },
            onSettingsOpened = { loaded ->
                PermissionsViewModel.syncPlatformOnSettingsOpened(grantedPlatform, loaded)
            },
        ).also { opened ->
            PermissionsViewModel.migrateSessionPermissionsOnOpen(grantedPlatform, opened.settings)
        }
        try {
            runCurrent()
            assertFalse("Notifications must be blocked immediately on API 33+ session open", grantedPlatform.allowsAppNotifications())
            assertFalse("Microphone must be blocked immediately on API 33+ session open", grantedPlatform.allowsMicrophone())
            assertTrue(grantedPlatform.isPendingKillRevocation(ManagedPermissionId.NOTIFICATIONS))
            assertTrue(grantedPlatform.isPendingKillRevocation(ManagedPermissionId.MICROPHONE))
            assertEquals(1, clearedNotifications)
            assertEquals(1, stoppedVoiceInput)
            assertFalse("Legacy notificationsSuppressed flag must be cleared immediately", sessionGranted.notificationsSuppressed())
            assertFalse("Legacy microphoneSuppressed flag must be cleared immediately", sessionGranted.microphoneSuppressed())
        } finally {
            sessionGranted.close(SessionClose.IMMEDIATE)
        }

        // Also verify when OS permissions are NOT granted on API 33+ (e.g. fresh Android 14 phone
        // restoring an Android 11 backup): legacy flags clear without queueing pending revocations.
        layout.settings.writeBytes(cipher.seal(DataLayout.SETTINGS_PURPOSE, pre33BothSuppressed.toByteArray(Charsets.UTF_8)))
        val ungrantedPlatform = AndroidRuntimePermissionPlatform(
            sdkInt = 34,
            isOsGranted = { false },
        )
        val sessionUngranted = AppSession(
            cipher = cipher,
            layout = layout,
            engine = FakeInferenceEngine(),
            models = emptyList(),
            mainDispatcher = testDispatcher,
            ioDispatcher = testDispatcher,
            clock = Clock { 1_765_600_060_000L },
            onSettingsOpened = { loaded ->
                PermissionsViewModel.syncPlatformOnSettingsOpened(ungrantedPlatform, loaded)
            },
        ).also { opened ->
            PermissionsViewModel.migrateSessionPermissionsOnOpen(ungrantedPlatform, opened.settings)
        }
        try {
            runCurrent()
            assertFalse(ungrantedPlatform.isPendingKillRevocation(ManagedPermissionId.NOTIFICATIONS))
            assertFalse(ungrantedPlatform.isPendingKillRevocation(ManagedPermissionId.MICROPHONE))
            assertFalse(sessionUngranted.notificationsSuppressed())
            assertFalse(sessionUngranted.microphoneSuppressed())
        } finally {
            sessionUngranted.close(SessionClose.IMMEDIATE)
        }
    }

    private suspend fun assertThrowsIo(block: suspend () -> Unit): IOException {
        try {
            block()
        } catch (e: IOException) {
            return e
        }
        throw AssertionError("Expected IOException")
    }

    private object SettingsCodecForTest {
        fun withPre33Suppressed(): String =
            """{"schemaVersion":1,"settings":{"systemPrompts":{},"models":{},"notificationsSuppressed":true}}"""

        fun withPre33MicrophoneSuppressed(): String =
            """{"schemaVersion":1,"settings":{"systemPrompts":{},"models":{},"microphoneSuppressed":true}}"""
    }

    private class StubHttpConnection(
        targetUrl: URL,
        private val payload: ByteArray,
    ) : HttpURLConnection(targetUrl) {
        override fun connect() = Unit
        override fun disconnect() = Unit
        override fun usingProxy(): Boolean = false
        override fun getResponseCode(): Int = HTTP_OK
        override fun getContentType(): String = "text/plain; charset=utf-8"
        override fun getContentLengthLong(): Long = payload.size.toLong()
        override fun getInputStream(): InputStream = ByteArrayInputStream(payload)
    }
}
