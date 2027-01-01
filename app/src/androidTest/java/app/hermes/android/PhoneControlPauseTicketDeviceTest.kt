package app.hermes.android

import android.app.UiAutomation
import android.content.ComponentName
import android.content.Context
import android.os.ParcelFileDescriptor
import android.provider.Settings
import android.util.Log
import android.view.WindowManager
import android.view.accessibility.AccessibilityWindowInfo
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.hermes.android.designsystem.HermesTheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.net.InetAddress
import java.net.Proxy
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

/**
 * API 34 instrumentation regression tests for pause-epoch ticket isolation,
 * scoped [GuideRunningRow] / [ChatComposer] paused-bar controls, and
 * cross-server same-name Bot origin disambiguation against a live [PhoneAssistService].
 */
@RunWith(AndroidJUnit4::class)
class PhoneControlPauseTicketDeviceTest {
    @get:Rule
    val ui = createAndroidComposeRule<ComponentActivity>()

    private val inst get() = InstrumentationRegistry.getInstrumentation()
    private val targetCtx: Context get() = inst.targetContext
    private val auto: UiAutomation
        get() = inst.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)

    private var savedServices: String? = null
    private var savedEnabled: String? = null
    private var settingsCaptured = false
    private var mutatedAccessibilitySettings = false
    private var usedServiceSession = false
    private var originalAccount: DashboardAccount? = null
    private var originalAccountCaptured = false
    private val bindings = mutableListOf<PhoneBinding>()

    private val serviceComponent: ComponentName
        get() = ComponentName(targetCtx.packageName, PhoneAssistService::class.java.name)

    private fun enabledServicesContainTarget(rawServices: String?): Boolean {
        if (rawServices.isNullOrBlank() || rawServices == "null") return false
        val target = serviceComponent
        return rawServices
            .split(':')
            .mapNotNull { entry -> ComponentName.unflattenFromString(entry.trim()) }
            .any { it == target }
    }

    private fun waitForServiceUnbound(contextLabel: String) {
        val deadline = System.currentTimeMillis() + 10_000L
        while (System.currentTimeMillis() < deadline && PhoneAssistService.active != null) {
            Thread.sleep(100L)
        }
        if (PhoneAssistService.active != null) {
            error("PhoneAssistService failed to unbind in 10s ($contextLabel)")
        }
    }

    private fun runShell(cmd: String): String {
        val pfd = auto.executeShellCommand(cmd)
        return ParcelFileDescriptor.AutoCloseInputStream(pfd).bufferedReader().use { it.readText().trim() }
    }

    private fun saveAccessibilitySettingsIfNeeded() {
        if (settingsCaptured) return
        savedServices = runShell("settings get secure enabled_accessibility_services")
        savedEnabled = runShell("settings get secure accessibility_enabled")
        settingsCaptured = true
    }

    private fun restoreAccessibilitySettings() {
        if (!settingsCaptured || !mutatedAccessibilitySettings) return
        mutatedAccessibilitySettings = false
        val services = savedServices
        if (services.isNullOrBlank() || services == "null") {
            runShell("settings delete secure enabled_accessibility_services")
        } else {
            require(services.none(Char::isWhitespace)) { "Unexpected whitespace in enabled_accessibility_services: $services" }
            runShell("settings put secure enabled_accessibility_services $services")
        }
        val enabled = savedEnabled
        if (enabled.isNullOrBlank() || enabled == "null") {
            runShell("settings delete secure accessibility_enabled")
        } else {
            require(enabled == "0" || enabled == "1") { "Unexpected accessibility_enabled value: $enabled" }
            runShell("settings put secure accessibility_enabled $enabled")
        }
        val shouldUnbind = enabled != "1" || !enabledServicesContainTarget(services)
        if (shouldUnbind) {
            waitForServiceUnbound("restoreAccessibilitySettings")
        }
    }

    private fun accountStateField(): MutableState<DashboardAccount?> {
        val sessions = DashboardSessions.get(targetCtx)
        val stateField =
            DashboardSessions::class.java
                .getDeclaredField("account\$delegate")
                .apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        return stateField.get(sessions) as MutableState<DashboardAccount?>
    }

    private fun remoteAccount(originUrl: String): DashboardAccount {
        val origin = originUrl.toHttpUrl()
        val identity = NativeAccountIdentity(UUID.randomUUID().toString(), "test")
        val transport =
            OkHttpClient
                .Builder()
                .addInterceptor { error("Pause ticket test must stay offline") }
                .build()
        val memory =
            object : NativeCredentialStore {
                private val synthetic =
                    NativeCredentials(
                        accessToken = UUID.randomUUID().toString(),
                        refreshToken = UUID.randomUUID().toString(),
                        expiresAtSeconds = System.currentTimeMillis() / 1000 + 3600L,
                        userId = identity.userId,
                        provider = identity.provider,
                    )

                override fun read() = synthetic

                override fun write(credentials: NativeCredentials?) = error("Pause ticket test must not persist credentials")
            }
        val api = Api(origin, transport, HermesNativeAuth(origin, transport, memory))
        return DashboardAccount(api, AccountStorageScope.forAccount(origin, identity), identity.userId)
    }

    private fun localPhoneAccount(): DashboardAccount {
        val binding = PhoneBinding(targetCtx).also { bindings += it }
        val access = PhoneAccess("synthpause01", 8642, binding)
        val api = Api(targetCtx, access)
        val scope = AccountStorageScope.forAccount(phoneOrigin, requireNotNull(access.identity))
        return DashboardAccount(api, scope, "synthpause01")
    }

    private fun ensureAccessibilityBound(): PhoneAssistService {
        saveAccessibilitySettingsIfNeeded()
        usedServiceSession = true
        val currentServices = runShell("settings get secure enabled_accessibility_services")
        val currentEnabled = runShell("settings get secure accessibility_enabled")
        val enabledInSettings = currentEnabled == "1" && enabledServicesContainTarget(currentServices)
        if (!enabledInSettings && PhoneAssistService.active != null) {
            waitForServiceUnbound("dying instance before re-enable")
        }
        var service = PhoneAssistService.active
        if (!enabledInSettings || service == null) {
            if (!enabledInSettings) {
                mutatedAccessibilitySettings = true
                if (!enabledServicesContainTarget(currentServices)) {
                    val existing = currentServices.takeUnless { it.isBlank() || it == "null" }
                    val services = listOfNotNull(existing, serviceComponent.flattenToString()).joinToString(":")
                    require(services.none(Char::isWhitespace))
                    runShell("settings put secure enabled_accessibility_services $services")
                }
                runShell("settings put secure accessibility_enabled 1")
            }
            val deadline = System.currentTimeMillis() + 10_000L
            while (System.currentTimeMillis() < deadline) {
                service = PhoneAssistService.active
                if (service != null) break
                Thread.sleep(150L)
            }
            if (service == null) {
                val dump = runShell("dumpsys accessibility").lineSequence().take(50).joinToString("\n")
                error("PhoneAssistService failed to bind in 10s. dumpsys=$dump")
            }
        }
        val settleDeadline = System.currentTimeMillis() + 3_000L
        while (System.currentTimeMillis() < settleDeadline) {
            var ready = false
            inst.runOnMainSync {
                val layers = service.windows
                try {
                    ready =
                        layers.any {
                            it.type == AccessibilityWindowInfo.TYPE_APPLICATION &&
                                (it.isActive || it.isFocused)
                        }
                } finally {
                    layers.forEach { it.recycle() }
                }
            }
            if (ready) break
            Thread.sleep(100L)
        }
        return service
    }

    private fun startGuideSession(
        service: PhoneAssistService,
        account: DashboardAccount,
        profile: String = "default",
        displayName: String = "Main",
    ): ScreenGuideSession {
        val accountState = accountStateField()
        val grant = GuideGrant(readAll = true).resolveForDevice(targetCtx.packageName, phoneAssistSystemUiPackages(targetCtx))
        lateinit var session: ScreenGuideSession
        inst.runOnMainSync {
            accountState.value = account
            service.finishSession()
            val source = GuideSource(account, profile, displayName)
            session = ScreenGuideSession(service, source, grant)
            check(service.begin(null, null, client = session)) { "PhoneAssistService.begin failed" }
        }
        return session
    }

    private fun fetchTextLayout(node: SemanticsNodeInteraction): TextLayoutResult {
        val layouts = mutableListOf<TextLayoutResult>()
        node.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { assertTrue(it(layouts)) }
        return layouts.single()
    }

    private data class TextLayoutMetrics(
        val maxLineWidth: Float,
        val ellipsized: Boolean,
        val heightDelta: Float,
        val summary: String,
    )

    private fun logTextLayoutMetrics(
        label: String,
        layout: TextLayoutResult,
    ): TextLayoutMetrics {
        val ellipsized = layout.lineCount > 0 && layout.isLineEllipsized(layout.lineCount - 1)
        val maxLineWidth =
            if (layout.lineCount == 0) 0f else (0 until layout.lineCount).maxOf { layout.getLineRight(it) - layout.getLineLeft(it) }
        val heightDelta = layout.multiParagraph.height - layout.size.height
        val summary =
            "$label lineCount=${layout.lineCount} size=${layout.size.width}x${layout.size.height} " +
                "mp=${layout.multiParagraph.width}x${layout.multiParagraph.height} " +
                "maxLineW=$maxLineWidth " +
                "overflowW=${layout.didOverflowWidth} overflowH=${layout.didOverflowHeight} " +
                "ellipsized=$ellipsized " +
                "didExceedMaxLines=${layout.multiParagraph.didExceedMaxLines} heightDelta=$heightDelta"
        Log.i("PauseTicketDeviceTest", summary)
        return TextLayoutMetrics(maxLineWidth, ellipsized, heightDelta, summary)
    }

    private fun assertNoRealTextClipping(
        label: String,
        layout: TextLayoutResult,
        checkMaxLinesTwo: Boolean = false,
    ) {
        val m = logTextLayoutMetrics(label, layout)
        assertTrue(
            "$label clipped horizontally (${m.summary})",
            m.maxLineWidth <= layout.size.width + 1.5f,
        )
        assertFalse("Exceeded maxLines: ${m.summary}", layout.multiParagraph.didExceedMaxLines)
        assertFalse("Ellipsized: ${m.summary}", m.ellipsized)
        if (checkMaxLinesTwo) {
            assertTrue("Exceeded 2 lines: ${m.summary}", layout.lineCount <= 2)
        }
        assertTrue("Vertical clipping (>1.5px): ${m.summary}", m.heightDelta <= 1.5f)
    }

    private fun assertNonOverlapping(
        first: Rect,
        second: Rect,
        label: String,
    ) {
        assertFalse("$label must not overlap ($first vs $second)", first.overlaps(second))
    }

    @Before
    fun setUp() {
        val accountState = accountStateField()
        if (!originalAccountCaptured) {
            originalAccount = accountState.value
            originalAccountCaptured = true
        }
        inst.runOnMainSync {
            ui.activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        ui.waitForIdle()
    }

    @After
    fun tearDown() {
        try {
            if (usedServiceSession) {
                inst.runOnMainSync {
                    PhoneAssistService.active?.finishSession()
                    if (originalAccountCaptured) {
                        accountStateField().value = originalAccount
                    }
                    for (binding in bindings) {
                        try {
                            binding.close()
                        } catch (_: Throwable) {
                            // Best-effort cleanup during test teardown.
                        }
                    }
                    bindings.clear()
                }
            }
        } finally {
            restoreAccessibilitySettings()
        }
    }

    /** Persist a grant for a fresh local device. The account rejects all network requests. */
    private inner class SavedGuide(
        val service: PhoneAssistService,
        val source: GuideSource,
        val store: MobileGrantStore,
        val saved: MobileCapabilityGrant,
    ) {
        val subject = saved.subject

        fun sync() = PhoneAssistService.syncAutonomousGuideGrant(source, store, subject)

        fun registered() = PhoneComputerAccess.lookup(subject.accountIdentity, subject.botProfile)

        fun rebind(previous: PhoneAssistService): PhoneAssistService {
            mutatedAccessibilitySettings = true
            inst.runOnMainSync { previous.disableSelf() }
            waitForServiceUnbound("paused guide")
            ui.waitUntil(10_000L) {
                !enabledServicesContainTarget(
                    Settings.Secure.getString(targetCtx.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES),
                )
            }
            assertNull(registered())
            // No explicit sync here. The service must apply the retained spec on connection.
            return ensureAccessibilityBound().also { assertFalse(it === previous) }
        }

        fun newRead(access: PhoneComputerAccess): PhoneExecution? {
            val scope = PhoneCallScope("synth-session", "epoch-1", NativeAdmission(UUID.randomUUID().toString(), 1L))
            return access.execution(scope, """{"action":"list_apps"}""", valid = { source.authorized() })
        }

        fun listApps(): JSONObject =
            driverResult(requireNotNull(newRead(requireNotNull(registered()))), "list_apps", """{"session":"hermes-0123456789ab"}""")

        fun driverResult(
            request: PhoneExecution,
            action: String,
            payload: String,
        ): JSONObject =
            runBlocking {
                withTimeout(10_000L) {
                    // The real driver protocol parses this as data. No command runs in a shell.
                    val socket = "/tmp/hcua-0123456789.sock"
                    val call = "touch $socket.alive; cua-driver call $action '$payload' --socket $socket"
                    val envelope = "source snapshot\neval '" + call.replace("'", "'\\''") + "\n\n__hermes_rc=0'\nexit 0"
                    try {
                        val output = request.execute(envelope, null, null, 10)
                        assertEquals(0, output.getInt("exit_code"))
                        JSONObject(output.getString("output"))
                    } finally {
                        request.dispose()
                    }
                }
            }
    }

    private fun withSavedGuide(test: SavedGuide.() -> Unit) {
        val service = ensureAccessibilityBound()
        val account = remoteAccount("https://guide-rebind.invalid/")
        val profile = "default"
        val subject = requireNotNull(resolveLocalScreenControlGrantSubject(targetCtx, account.api, account, profile))
        val storage = SharedPreferencesMobileGrantStorage(targetCtx)
        try {
            val store = MobileGrantStore(storage)
            val saved = store.upsert(buildUnifiedPhoneControlGrant(subject))
            val fixture = SavedGuide(service, GuideSource(account, profile), store, saved)
            inst.runOnMainSync {
                accountStateField().value = account
                fixture.sync()
                assertTrue(service.guiding)
                assertTrue(service.touchYield.isStandby)
                assertNotNull(fixture.registered())
            }
            fixture.test()
        } finally {
            inst.runOnMainSync {
                PhoneAssistService.clearAutonomousGuideGrant()
                PhoneAssistService.clearStoppedAutonomousGrants(account.storage.identity)
            }
            assertTrue(storage.remove(subject.storageKey()))
            assertFalse(subject.storageKey() in storage.namespaces())
            val device = UUID.nameUUIDFromBytes(subject.storageKey().toByteArray())
            val owner = UUID.nameUUIDFromBytes(account.storage.identity.toByteArray())
            targetCtx.deleteSharedPreferences(accountPreferenceName("mobile_grant_policy_v2", device))
            targetCtx.deleteSharedPreferences(accountPreferenceName("screen_control_device", owner))
        }
    }

    @Test
    fun pausedAutonomousGuideRejectsNewRequestsAcrossRebindUntilExplicitResume() {
        withSavedGuide {
            val old = requireNotNull(registered())
            val oldToken = requireNotNull(service.activeGuideToken)
            val oldEpoch =
                ui.runOnIdle {
                    assertTrue(service.touchYield.pause(GuidePauseReason.Manual))
                    service.guidePauseEpoch
                }
            val rebound = rebind(service)
            val current = requireNotNull(registered())
            assertFalse(current === old)
            assertNull(newRead(old))
            val paused = listApps()
            assertEquals("paused_by_user", paused.getString("code"))
            assertEquals("manual", paused.getString("reason"))
            assertFalse(paused.has("apps"))
            val restoredToken = requireNotNull(rebound.activeGuideToken)
            ui.runOnIdle {
                assertTrue(rebound.guidePaused)
                assertEquals(GuidePauseReason.Manual, rebound.guidePauseReason)
                assertFalse(rebound.resumeGuide(oldToken, oldEpoch))
                assertFalse(rebound.finishSession(oldToken))
                assertFalse(rebound.resumeGuide(restoredToken, rebound.guidePauseEpoch + 1L))
                assertTrue(rebound.guidePaused)
                assertFalse(rebound.touchYield.isMonitorEnabled)
            }
            ui.setContent { HermesTheme { GuideRunningRow(subject.accountIdentity) } }
            ui.onNodeWithText("继续操作").assertIsDisplayed().performClick()
            ui.runOnIdle {
                assertSame(restoredToken, rebound.activeGuideToken)
                assertFalse(rebound.guidePaused)
                assertTrue(rebound.touchYield.isStandby)
            }
            assertNotNull(listApps().optJSONArray("apps"))
            val resumed = rebind(rebound)
            ui.runOnIdle {
                assertFalse(resumed.guidePaused)
                assertTrue(resumed.touchYield.isStandby)
                assertTrue(resumed.touchYield.pause(GuidePauseReason.Manual))
            }
            ui.onNodeWithText("停止操作").assertIsDisplayed().performClick()
            ui.runOnIdle {
                assertFalse(resumed.guiding)
                sync()
                assertFalse(resumed.guiding)
                assertNull(registered())
            }
        }
    }

    @Test
    fun resumedGuideKeepsItsRegistrationButRejectsThePreTouchBatch() {
        withSavedGuide {
            val issuer = requireNotNull(registered())
            val scope = PhoneCallScope("synth-session", "epoch-1", NativeAdmission(UUID.randomUUID().toString(), 1L))
            val detail = """{"action":"run_steps","steps":[{"action":"key","keys":"enter"}]}"""
            val issued = requireNotNull(issuer.execution(scope, detail, valid = { source.authorized() }))
            ui.runOnIdle {
                assertTrue(service.touchYield.engage())
                assertTrue(service.touchYield.onOutsideTouch())
                assertTrue(service.resumeGuide(service.activeGuideToken, service.guidePauseEpoch))
                assertFalse(service.guidePaused)
                assertSame(issuer, registered())
            }
            // No capture and no valid window. Even a regression cannot send Enter to an app.
            val payload = """{"session":"hermes-0123456789ab","window_id":0,"pid":0,"key":"enter"}"""
            val stopped = driverResult(issued, "press_key", payload)
            assertEquals("paused_by_user", stopped.getString("code"))
            assertEquals("user_touch", stopped.getString("reason"))
            assertTrue(stopped.getBoolean("batch_stopped"))
            assertEquals(0, stopped.getInt("batch_actions_accepted"))
            assertNotNull(listApps().optJSONArray("apps"))
        }
    }

    @Test
    fun outsideTouchRemainsPausedWhenTheSavedGrantIsLoadedAgain() {
        withSavedGuide {
            val old = requireNotNull(service.activeGuideToken)
            ui.runOnIdle {
                assertTrue(service.touchYield.engage())
                assertTrue(service.touchYield.onOutsideTouch())
                assertEquals(GuidePauseReason.UserTouch, service.guidePauseReason)
                PhoneAssistService.clearAutonomousGuideGrant()
                assertFalse(service.guiding)
                assertNull(registered())
                val reopened = MobileGrantStore(SharedPreferencesMobileGrantStorage(targetCtx))
                assertEquals(saved, reopened.grantById(subject, saved.grantId))
                PhoneAssistService.syncAutonomousGuideGrant(source, reopened, subject)
                assertTrue(service.guidePaused)
                assertFalse(old === service.activeGuideToken)
                assertEquals(GuidePauseReason.UserTouch, service.guidePauseReason)
            }
            val paused = listApps()
            assertEquals("paused_by_user", paused.getString("code"))
            assertEquals(GuidePauseReason.UserTouch.wireName, paused.getString("reason"))
            assertFalse(paused.has("apps"))
        }
    }

    @Test
    fun revokingTheGrantRejectsThePauseTicketBeforeAnyUiRefreshAndAfterRebind() {
        withSavedGuide {
            val token = requireNotNull(service.activeGuideToken)
            ui.runOnIdle {
                assertTrue(service.touchYield.pause(GuidePauseReason.Manual))
                val epoch = service.guidePauseEpoch
                store.revokeGrant(subject, saved.grantId)
                assertTrue(source.authorized())
                assertFalse(service.resumeGuide(token, epoch))
            }
            val rebound = rebind(service)
            ui.runOnIdle {
                assertFalse(rebound.guiding)
                assertNull(registered())
                assertFalse(rebound.resumeGuide(token))
            }
        }
    }

    @Test
    fun aNewGrantGenerationRejectsTheOldTicketEvenWhenItsPauseEpochMatches() {
        withSavedGuide {
            val old = requireNotNull(service.activeGuideToken)
            ui.runOnIdle {
                assertTrue(service.touchYield.pause(GuidePauseReason.Manual))
                val priorEpoch = service.guidePauseEpoch
                val narrowed = store.upsert(saved.copy(dataScope = saved.dataScope.copy(screenAllowTextInput = false)))
                assertTrue(narrowed.revocationGeneration > saved.revocationGeneration)
                assertFalse(service.resumeGuide(old, priorEpoch))
                sync()
                val current = requireNotNull(service.activeGuideToken)
                assertFalse(current === old)
                assertFalse(service.guidePaused)
                assertTrue(service.touchYield.pause(GuidePauseReason.Manual))
                val epoch = service.guidePauseEpoch
                assertFalse(service.resumeGuide(old, epoch))
                assertFalse(service.finishSession(old))
                assertTrue(service.resumeGuide(current, epoch))
            }
            assertNotNull(listApps().optJSONArray("apps"))
        }
    }

    @Test
    fun guideNoticeTicketsRejectStaleResumeTicketAcrossPauseEpochs() {
        val tickets = GuideNoticeTickets()
        val watching = requireNotNull(tickets.change(paused = false, watching = true, active = false))
        assertEquals(GuideNoticeCommand.Pause, watching.primary)

        val pauseOne =
            requireNotNull(
                tickets.change(
                    paused = true,
                    watching = false,
                    active = false,
                    pauseReason = GuidePauseReason.Manual,
                ),
            )
        assertEquals(GuideNoticeCommand.Resume, pauseOne.primary)
        assertNull(tickets.consume(watching.id, watching.primary.name))

        val resumed = requireNotNull(tickets.change(paused = false, watching = true, active = true))
        assertEquals(GuideNoticeCommand.Pause, resumed.primary)
        assertNull(tickets.consume(pauseOne.id, GuideNoticeCommand.Resume.name))

        val pauseTwo =
            requireNotNull(tickets.change(paused = true, watching = false, active = false, pauseReason = GuidePauseReason.UserTouch))
        assertEquals(GuideNoticeCommand.Resume, pauseTwo.primary)
        assertNull(tickets.consume(pauseOne.id, GuideNoticeCommand.Resume.name))
        assertEquals(GuideNoticeCommand.Resume, tickets.consume(pauseTwo.id, GuideNoticeCommand.Resume.name))
        assertNull(tickets.consume(pauseTwo.id, GuideNoticeCommand.Resume.name))

        assertEquals(GuideNoticeCommand.Stop, tickets.consume(tickets.stopId, GuideNoticeCommand.Stop.name))
        assertNull(tickets.consume(tickets.stopId, GuideNoticeCommand.Stop.name))
        assertNull(tickets.change(paused = true, watching = false, active = false, pauseReason = GuidePauseReason.Manual))
    }

    @Test
    fun liveServicePauseEpochTicketsIsolateStaleEpochsAndTokens() {
        val service = ensureAccessibilityBound()
        val accountA = remoteAccount("https://alpha.invalid/")
        val sessionA = startGuideSession(service, accountA, profile = "default", displayName = "Main")
        var epochOne = 0L
        var epochTwo = 0L

        inst.runOnMainSync {
            assertTrue(service.touchYield.pause(GuidePauseReason.Manual))
            epochOne = service.guidePauseEpoch
            assertTrue(service.guidePaused)
            assertTrue(epochOne > 0L)
            assertSame(sessionA, service.activeGuideToken)

            assertTrue(service.resumeGuide(sessionA, epochOne))
            assertFalse(service.guidePaused)
            assertEquals(0L, service.guidePauseEpoch)

            assertTrue(service.touchYield.pause(GuidePauseReason.UserTouch))
            epochTwo = service.guidePauseEpoch
            assertTrue(epochTwo > epochOne)
            assertEquals(GuidePauseReason.UserTouch, service.guidePauseReason)

            // Stale epoch #1 ticket and wrong session token must both be rejected.
            assertFalse(service.resumeGuide(sessionA, epochOne))
            assertFalse(service.resumeGuide(Any(), epochTwo))
            assertTrue(service.guidePaused)
            assertEquals(epochTwo, service.guidePauseEpoch)
            assertEquals(GuidePauseReason.UserTouch, service.guidePauseReason)

            // Matching epoch #2 ticket resumes cleanly.
            assertTrue(service.resumeGuide(sessionA, epochTwo))
            assertFalse(service.guidePaused)
            assertEquals(0L, service.guidePauseEpoch)

            // Wrong stop token cannot stop the active session; global 0-arg stop remains available.
            assertFalse(service.finishSession(Any()))
            assertTrue(service.guiding)
            assertSame(sessionA, service.activeGuideToken)
            service.finishSession()
            assertFalse(service.guiding)
            assertNull(service.activeGuideToken)
        }
    }

    @Test
    fun guideRunningRowScopedActionsRejectStaleFrameAndTargetActiveSessionOnly() {
        val service = ensureAccessibilityBound()
        val accountA = remoteAccount("https://alpha.invalid/")
        val accountB = remoteAccount("https://beta.invalid/")
        val viewerIdentity = mutableStateOf(accountB.storage.identity)
        var backClicks = 0

        val sessionA = startGuideSession(service, accountA, profile = "default", displayName = "Main")
        var epochOne = 0L
        inst.runOnMainSync {
            assertTrue(service.touchYield.pause(GuidePauseReason.Manual))
            epochOne = service.guidePauseEpoch
        }

        ui.setContent {
            HermesTheme {
                GuideSetup(
                    bot = "Main",
                    location = "alpha.invalid",
                    serviceEnabled = true,
                    route = GuideRouteStatus.Ready,
                    retryRoute = {},
                    resumeVersion = 0,
                    back = { backClicks++ },
                    openSettings = {},
                    loadTargets = { emptyList() },
                    currentAccountIdentity = viewerIdentity.value,
                ) { _, _ -> }
            }
        }

        ui.onNodeWithText("Main · alpha.invalid · 已暂停").assertIsDisplayed()
        ui.onNodeWithText(GuidePauseReason.Manual.label).assertIsDisplayed()
        ui.onNodeWithText("继续操作").assertIsDisplayed()
        ui.onNodeWithText("停止操作").assertIsDisplayed()

        // Back button stays independent of the active session ticket; HermesTheme defaults LocalHermesLocale to ZH_CN.
        val backLabel = targetCtx.forHermesLocale(HermesLocale.ZH_CN).getString(R.string.parity_top_back)
        ui.onNodeWithContentDescription(backLabel).performClick()
        ui.runOnIdle { assertEquals(1, backClicks) }

        // Capture epoch #1 Resume closure and invoke it after epoch #2 begins, before recomposition.
        val staleResumeNode = ui.onNodeWithText("继续操作").fetchSemanticsNode()
        var epochTwo = 0L
        inst.runOnMainSync {
            val staleResume = staleResumeNode.config[SemanticsActions.OnClick].action
            assertNotNull(staleResume)
            assertTrue(service.resumeGuide(sessionA, epochOne))
            assertTrue(service.touchYield.pause(GuidePauseReason.UserTouch))
            epochTwo = service.guidePauseEpoch
            assertTrue(epochTwo > epochOne)
            // Compose's SemanticsActions.OnClick returns true when dispatched, not resumeGuide()'s result.
            assertTrue(staleResume!!.invoke())
            assertTrue(service.guidePaused)
            assertEquals(epochTwo, service.guidePauseEpoch)
            assertEquals(GuidePauseReason.UserTouch, service.guidePauseReason)
        }

        // Wait for recomposition, then real click on Resume transitions epoch #2 cleanly.
        ui.onNodeWithText(GuidePauseReason.UserTouch.label).assertIsDisplayed()
        ui.onNodeWithText("继续操作").performClick()
        ui.runOnIdle {
            assertFalse(service.guidePaused)
            assertEquals(0L, service.guidePauseEpoch)
            assertTrue(service.guiding)
        }
        ui.onAllNodesWithText("继续操作").assertCountEquals(0)
        ui.onNodeWithText("停止操作").assertIsDisplayed()

        // Pause again, capture session A's Resume and Stop closures, then replace with session B.
        inst.runOnMainSync {
            assertTrue(service.touchYield.pause(GuidePauseReason.Manual))
        }
        ui.onNodeWithText("继续操作").assertIsDisplayed()
        val staleSessionResumeNode = ui.onNodeWithText("继续操作").fetchSemanticsNode()
        val staleSessionStopNode = ui.onNodeWithText("停止操作").fetchSemanticsNode()
        var epochB = 0L
        inst.runOnMainSync {
            val staleSessionResume = staleSessionResumeNode.config[SemanticsActions.OnClick].action
            val staleSessionStop = staleSessionStopNode.config[SemanticsActions.OnClick].action
            assertNotNull(staleSessionResume)
            assertNotNull(staleSessionStop)

            accountStateField().value = accountB
            service.finishSession()
            val grant = GuideGrant(readAll = true).resolveForDevice(targetCtx.packageName, phoneAssistSystemUiPackages(targetCtx))
            val nextSession = ScreenGuideSession(service, GuideSource(accountB, "default", "Main"), grant)
            check(service.begin(null, null, client = nextSession))
            assertTrue(service.touchYield.pause(GuidePauseReason.GestureCancelled))
            epochB = service.guidePauseEpoch

            // Compose's SemanticsActions.OnClick returns true when dispatched, not the service guard result.
            assertTrue(staleSessionResume!!.invoke())
            assertTrue(staleSessionStop!!.invoke())
            assertTrue(service.guiding)
            assertSame(nextSession, service.activeGuideToken)
            assertTrue(service.guidePaused)
            assertEquals(epochB, service.guidePauseEpoch)
        }

        ui.runOnIdle { viewerIdentity.value = accountA.storage.identity }
        ui.onNodeWithText("Main · beta.invalid · 已暂停").assertIsDisplayed()
        ui.onNodeWithText(GuidePauseReason.GestureCancelled.label).assertIsDisplayed()

        ui.onNodeWithText("停止操作").performClick()
        ui.runOnIdle {
            assertFalse(service.guiding)
            assertNull(service.activeGuideToken)
        }

        // Start a fresh session to confirm global 0-arg finishSession() works independently of tickets.
        startGuideSession(service, accountA, profile = "default", displayName = "Main")
        ui.runOnIdle {
            assertTrue(service.guiding)
            service.finishSession()
            assertFalse(service.guiding)
            assertNull(service.activeGuideToken)
        }
    }

    @Test
    fun composerPausedBarRealClickTransitionsAndRejectsStaleTicket() {
        val service = ensureAccessibilityBound()
        val accountA = remoteAccount("https://alpha.invalid/")
        val accountB = remoteAccount("https://beta.invalid/")
        val viewerIdentity = mutableStateOf(accountB.storage.identity)
        val chatSession = SessionState("pause-ticket-test").apply { botProfile = "default" }

        val sessionA = startGuideSession(service, accountA, profile = "default", displayName = "Main")
        var epochOne = 0L
        inst.runOnMainSync {
            assertTrue(service.touchYield.pause(GuidePauseReason.Manual))
            epochOne = service.guidePauseEpoch
        }

        ui.setContent {
            HermesTheme {
                ProvideHermesLocaleLayoutDirection(effectiveLocale = HermesLocale.ZH_CN) {
                    CompositionLocalProvider(LocalSoftwareKeyboardController provides null) {
                        Column(Modifier.fillMaxWidth()) {
                            ChatComposer(
                                p = LocalPalette.current,
                                session = chatSession,
                                queue = ComposerQueue(),
                                actions = ComposerQueueActions({}, { _, _ -> }, {}, { _, _ -> }, { _, _ -> }, {}, {}, { _, _ -> }, {}),
                                runningInput = RunningInput.Queue,
                                onSend = {},
                                onStop = {},
                                phoneAssistAccountIdentity = viewerIdentity.value,
                            )
                        }
                    }
                }
            }
        }

        // Epoch #1 paused -> click Resume -> running -> bar dismissed.
        ui.onNodeWithTag("composer-phone-control-paused-bar").assertIsDisplayed()
        ui.onNodeWithTag("composer-phone-control-resume").performClick()
        ui.runOnIdle {
            assertFalse(service.guidePaused)
            assertEquals(0L, service.guidePauseEpoch)
            assertTrue(service.guiding)
        }
        ui.onAllNodesWithTag("composer-phone-control-paused-bar").assertCountEquals(0)

        // Epoch #2 paused -> capture stale Resume -> advance to epoch #3 -> stale click rejected.
        var epochTwo = 0L
        inst.runOnMainSync {
            assertTrue(service.touchYield.pause(GuidePauseReason.UserTouch))
            epochTwo = service.guidePauseEpoch
            assertTrue(epochTwo > epochOne)
        }
        ui.onNodeWithTag("composer-phone-control-paused-bar").assertIsDisplayed()
        val staleResumeNode = ui.onNodeWithTag("composer-phone-control-resume").fetchSemanticsNode()
        var epochThree = 0L
        inst.runOnMainSync {
            val staleResume = staleResumeNode.config[SemanticsActions.OnClick].action
            assertNotNull(staleResume)
            assertTrue(service.resumeGuide(sessionA, epochTwo))
            assertTrue(service.touchYield.pause(GuidePauseReason.GestureCancelled))
            epochThree = service.guidePauseEpoch
            assertTrue(epochThree > epochTwo)
            // Compose's SemanticsActions.OnClick returns true when dispatched, not resumeGuide()'s result.
            assertTrue(staleResume!!.invoke())
            assertTrue(service.guidePaused)
            assertEquals(epochThree, service.guidePauseEpoch)
            assertEquals(GuidePauseReason.GestureCancelled, service.guidePauseReason)
        }

        // Wait for recomposition, then active click resumes epoch #3.
        ui.onNodeWithText(GuidePauseReason.GestureCancelled.label, useUnmergedTree = true).assertIsDisplayed()
        ui.onNodeWithTag("composer-phone-control-resume").performClick()
        ui.runOnIdle {
            assertFalse(service.guidePaused)
            assertEquals(0L, service.guidePauseEpoch)
        }
        ui.onAllNodesWithTag("composer-phone-control-paused-bar").assertCountEquals(0)

        // Pause again, capture session A's Stop closure, switch to session B, stale Stop rejected.
        inst.runOnMainSync {
            assertTrue(service.touchYield.pause(GuidePauseReason.Manual))
        }
        ui.onNodeWithTag("composer-phone-control-paused-bar").assertIsDisplayed()
        val staleStopNode = ui.onNodeWithTag("composer-phone-control-stop").fetchSemanticsNode()
        var epochB = 0L
        inst.runOnMainSync {
            val staleStop = staleStopNode.config[SemanticsActions.OnClick].action
            assertNotNull(staleStop)
            accountStateField().value = accountB
            service.finishSession()
            val grant = GuideGrant(readAll = true).resolveForDevice(targetCtx.packageName, phoneAssistSystemUiPackages(targetCtx))
            val sessionB = ScreenGuideSession(service, GuideSource(accountB, "default", "Main"), grant)
            check(service.begin(null, null, client = sessionB))
            assertTrue(service.touchYield.pause(GuidePauseReason.UserInteraction))
            epochB = service.guidePauseEpoch

            // Compose's SemanticsActions.OnClick returns true when dispatched, not finishSession()'s result.
            assertTrue(staleStop!!.invoke())
            assertTrue(service.guiding)
            assertSame(sessionB, service.activeGuideToken)
            assertTrue(service.guidePaused)
            assertEquals(epochB, service.guidePauseEpoch)
        }

        ui.runOnIdle { viewerIdentity.value = accountA.storage.identity }
        val expectedHeadingB =
            targetCtx
                .forHermesLocale(HermesLocale.ZH_CN)
                .getString(R.string.parity_phone_control_paused_banner, "Main · beta.invalid")
        ui.onNodeWithText(expectedHeadingB, useUnmergedTree = true).assertIsDisplayed()

        // Active Stop click ends session B and dismisses the bar.
        ui.onNodeWithTag("composer-phone-control-stop").performClick()
        ui.runOnIdle {
            assertFalse(service.guiding)
            assertNull(service.activeGuideToken)
        }
        ui.onAllNodesWithTag("composer-phone-control-paused-bar").assertCountEquals(0)
    }

    @Test
    fun crossServerSameNameBotDisambiguatesOriginAndKeepsTouchTargetsReadable() {
        assertEquals(
            "alpha.invalid:8443",
            sanitizeGuideOriginLabel("https://alice:pw@alpha.invalid:8443/api/v1?param=val#frag"),
        )
        val service = ensureAccessibilityBound()
        val accountA = remoteAccount("https://alpha.invalid/")
        val accountB = remoteAccount("https://beta.invalid/")
        val localAccount = localPhoneAccount()
        val viewerIdentity = mutableStateOf(accountB.storage.identity)
        val locale = mutableStateOf(HermesLocale.ZH_CN)
        val fontScale = mutableStateOf(1.0f)
        val showGuideRow = mutableStateOf(false)
        val chatSession = SessionState("origin-disambiguation-test").apply { botProfile = "default" }

        val sessionA = startGuideSession(service, accountA, profile = "default", displayName = "Main")
        inst.runOnMainSync {
            assertTrue(service.touchYield.pause(GuidePauseReason.UserTouch))
        }

        ui.setContent {
            HermesTheme {
                val scaledDensity = Density(LocalDensity.current.density, fontScale.value)
                ProvideHermesLocaleLayoutDirection(effectiveLocale = locale.value) {
                    CompositionLocalProvider(
                        LocalDensity provides scaledDensity,
                        LocalSoftwareKeyboardController provides null,
                    ) {
                        Column(Modifier.fillMaxWidth()) {
                            if (showGuideRow.value) {
                                Box(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
                                    GuideRunningRow(currentAccountIdentity = viewerIdentity.value)
                                }
                            } else {
                                ChatComposer(
                                    p = LocalPalette.current,
                                    session = chatSession,
                                    queue = ComposerQueue(),
                                    actions = ComposerQueueActions({}, { _, _ -> }, {}, { _, _ -> }, { _, _ -> }, {}, {}, { _, _ -> }, {}),
                                    runningInput = RunningInput.Queue,
                                    onSend = {},
                                    onStop = {},
                                    phoneAssistAccountIdentity = viewerIdentity.value,
                                )
                            }
                        }
                    }
                }
            }
        }

        // ComposerPhoneControlPausedBar: remote A, remote B, and local phone same-name Bot.
        for (reason in listOf(GuidePauseReason.UserTouch, GuidePauseReason.Manual)) {
            inst.runOnMainSync {
                if (service.guidePaused && service.guidePauseReason != reason) {
                    assertTrue(service.resumeGuide(sessionA, service.guidePauseEpoch))
                }
                if (!service.guidePaused) {
                    assertTrue(service.touchYield.pause(reason))
                }
                assertTrue(service.guidePaused)
                assertEquals(reason, service.guidePauseReason)
            }
            for (scale in listOf(1.0f, 1.3f, 1.5f)) {
                for (lang in listOf(HermesLocale.ZH_CN, HermesLocale.EN)) {
                    ui.runOnIdle {
                        fontScale.value = scale
                        locale.value = lang
                        showGuideRow.value = false
                        viewerIdentity.value = accountB.storage.identity
                    }
                    val expectedHeading =
                        targetCtx
                            .forHermesLocale(lang)
                            .getString(R.string.parity_phone_control_paused_banner, "Main · alpha.invalid")
                    val expectedReason = reason.localizedLabel(targetCtx, lang)
                    val headingNode = ui.onNodeWithText(expectedHeading, useUnmergedTree = true).assertIsDisplayed()
                    val reasonNode = ui.onNodeWithText(expectedReason, useUnmergedTree = true).assertIsDisplayed()
                    ui.onAllNodesWithText("https://", substring = true, useUnmergedTree = true).assertCountEquals(0)

                    val headingLayout = fetchTextLayout(headingNode)
                    val reasonLayout = fetchTextLayout(reasonNode)
                    val maxHeadingLines = if (scale < 1.35f) 2 else 3
                    assertTrue(
                        "Heading exceeded $maxHeadingLines lines ($reason $lang@${scale}x): ${headingLayout.lineCount}",
                        headingLayout.lineCount <= maxHeadingLines,
                    )
                    assertNoRealTextClipping(
                        "PausedBar reason ($reason $lang@${scale}x)",
                        reasonLayout,
                        checkMaxLinesTwo = true,
                    )
                    assertNoRealTextClipping(
                        "PausedBar heading ($reason $lang@${scale}x)",
                        headingLayout,
                        checkMaxLinesTwo = scale < 1.35f,
                    )

                    val resumeNode = ui.onNodeWithTag("composer-phone-control-resume").assertIsDisplayed().assertHeightIsAtLeast(40.dp)
                    val stopNode = ui.onNodeWithTag("composer-phone-control-stop").assertIsDisplayed().assertHeightIsAtLeast(40.dp)
                    val resumeBounds = resumeNode.fetchSemanticsNode().boundsInRoot
                    val stopBounds = stopNode.fetchSemanticsNode().boundsInRoot
                    val headingBounds = headingNode.fetchSemanticsNode().boundsInRoot
                    val reasonBounds = reasonNode.fetchSemanticsNode().boundsInRoot
                    assertNonOverlapping(resumeBounds, stopBounds, "Paused bar Resume/Stop ($reason $lang@${scale}x)")
                    assertNonOverlapping(headingBounds, resumeBounds, "Paused bar heading/Resume ($reason $lang@${scale}x)")
                    assertNonOverlapping(headingBounds, stopBounds, "Paused bar heading/Stop ($reason $lang@${scale}x)")
                    assertNonOverlapping(reasonBounds, resumeBounds, "Paused bar reason/Resume ($reason $lang@${scale}x)")
                    assertNonOverlapping(reasonBounds, stopBounds, "Paused bar reason/Stop ($reason $lang@${scale}x)")
                    assertNonOverlapping(headingBounds, reasonBounds, "Paused bar heading/reason ($reason $lang@${scale}x)")
                }
            }
        }

        // Switch paused session to server B with identical Bot name and profile.
        startGuideSession(service, accountB, profile = "default", displayName = "Main")
        inst.runOnMainSync { assertTrue(service.touchYield.pause(GuidePauseReason.Manual)) }
        ui.runOnIdle {
            fontScale.value = 1.0f
            locale.value = HermesLocale.ZH_CN
            viewerIdentity.value = accountA.storage.identity
        }
        val expectedHeadingB =
            targetCtx
                .forHermesLocale(HermesLocale.ZH_CN)
                .getString(R.string.parity_phone_control_paused_banner, "Main · beta.invalid")
        ui.onNodeWithText(expectedHeadingB, useUnmergedTree = true).assertIsDisplayed()
        ui.onAllNodesWithText("alpha.invalid", substring = true, useUnmergedTree = true).assertCountEquals(0)

        // Switch paused session to local phone Bot viewed from remote account.
        startGuideSession(service, localAccount, profile = "default", displayName = "Main")
        inst.runOnMainSync { assertTrue(service.touchYield.pause(GuidePauseReason.Manual)) }
        for (lang in listOf(HermesLocale.ZH_CN, HermesLocale.EN)) {
            ui.runOnIdle {
                locale.value = lang
                viewerIdentity.value = accountA.storage.identity
            }
            val localized = targetCtx.forHermesLocale(lang)
            val thisPhone = localized.getString(R.string.parity_top_this_phone)
            val expectedLocal = localized.getString(R.string.parity_phone_control_paused_banner, "Main · $thisPhone")
            ui.onNodeWithText(expectedLocal, useUnmergedTree = true).assertIsDisplayed()
            ui.onAllNodesWithText("on-device.hermes.invalid", substring = true, useUnmergedTree = true).assertCountEquals(0)
        }

        // GuideRunningRow: verify non-overflowing heading/reason and non-overlapping >= 40.dp actions up to 1.5f.
        val guideRowSessionA = startGuideSession(service, accountA, profile = "default", displayName = "Main")
        for (reason in listOf(GuidePauseReason.UserTouch, GuidePauseReason.Manual)) {
            inst.runOnMainSync {
                if (service.guidePaused) {
                    assertTrue(service.resumeGuide(guideRowSessionA, service.guidePauseEpoch))
                }
                assertTrue(service.touchYield.pause(reason))
                assertTrue(service.guidePaused)
                assertEquals(reason, service.guidePauseReason)
            }
            for (scale in listOf(1.0f, 1.3f, 1.5f)) {
                ui.runOnIdle {
                    fontScale.value = scale
                    locale.value = HermesLocale.ZH_CN
                    showGuideRow.value = true
                    viewerIdentity.value = accountB.storage.identity
                }
                val headingNode = ui.onNodeWithText("Main · alpha.invalid · 已暂停").assertIsDisplayed()
                val reasonNode = ui.onNodeWithText(reason.label).assertIsDisplayed()
                ui.onAllNodesWithText("https://", substring = true).assertCountEquals(0)
                val headingLayout = fetchTextLayout(headingNode)
                val reasonLayout = fetchTextLayout(reasonNode)
                assertNoRealTextClipping(
                    "GuideRunningRow heading ($reason ${scale}x)",
                    headingLayout,
                    checkMaxLinesTwo = false,
                )
                assertNoRealTextClipping(
                    "GuideRunningRow reason ($reason ${scale}x)",
                    reasonLayout,
                    checkMaxLinesTwo = false,
                )

                val resumeNode = ui.onNodeWithText("继续操作").assertIsDisplayed().assertHeightIsAtLeast(40.dp)
                val stopNode = ui.onNodeWithText("停止操作").assertIsDisplayed().assertHeightIsAtLeast(40.dp)
                val resumeBounds = resumeNode.fetchSemanticsNode().boundsInRoot
                val stopBounds = stopNode.fetchSemanticsNode().boundsInRoot
                val headingBounds = headingNode.fetchSemanticsNode().boundsInRoot
                val reasonBounds = reasonNode.fetchSemanticsNode().boundsInRoot
                assertNonOverlapping(resumeBounds, stopBounds, "GuideRunningRow Resume/Stop ($reason ${scale}x)")
                assertNonOverlapping(headingBounds, resumeBounds, "GuideRunningRow heading/Resume ($reason ${scale}x)")
                assertNonOverlapping(headingBounds, stopBounds, "GuideRunningRow heading/Stop ($reason ${scale}x)")
                assertNonOverlapping(reasonBounds, resumeBounds, "GuideRunningRow reason/Resume ($reason ${scale}x)")
                assertNonOverlapping(reasonBounds, stopBounds, "GuideRunningRow reason/Stop ($reason ${scale}x)")
                assertNonOverlapping(headingBounds, reasonBounds, "GuideRunningRow heading/reason ($reason ${scale}x)")
            }
        }

        // GuideRunningRow local phone cross-account label uses TOP_THIS_PHONE without leaking internal origin.
        startGuideSession(service, localAccount, profile = "default", displayName = "Main")
        inst.runOnMainSync { assertTrue(service.touchYield.pause(GuidePauseReason.Manual)) }
        ui.runOnIdle {
            fontScale.value = 1.0f
            locale.value = HermesLocale.ZH_CN
            viewerIdentity.value = accountA.storage.identity
        }
        val zhThisPhone = targetCtx.forHermesLocale(HermesLocale.ZH_CN).getString(R.string.parity_top_this_phone)
        ui.onNodeWithText("Main · $zhThisPhone · 已暂停").assertIsDisplayed()
        ui.onAllNodesWithText("on-device.hermes.invalid", substring = true).assertCountEquals(0)
    }

    @Test
    fun approvingUnrelatedCardNeverResumesPausedGuideUntilExplicitResumeClicked() {
        val service = ensureAccessibilityBound()
        val accountA = remoteAccount("https://alpha.invalid/")
        val accountB = remoteAccount("https://beta.invalid/")
        val enManual =
            "Asked because approvals are set to Manual and no saved approval for this chat or profile covers this. " +
                "A session approval covers only the chat it was given in."
        val initialPrompt =
            Part.Approval(
                requestId = "unrelated-req-b",
                command = "computer_use: focus '轻聊'",
                description = "另一个会话的操作审批",
                choices = listOf("deny", "once", "session", "always"),
                allowPermanent = true,
                toolName = "computer_use",
                why = enManual,
            )

        val respondFrames = CopyOnWriteArrayList<JSONObject>()
        val readySeen = CompletableDeferred<Unit>()
        val cert = HeldCertificate.Builder().addSubjectAlternativeName("127.0.0.1").build()
        val serverKeys = HandshakeCertificates.Builder().heldCertificate(cert).build()
        val clientTrust = HandshakeCertificates.Builder().addTrustedCertificate(cert.certificate).build()
        val client =
            OkHttpClient
                .Builder()
                .sslSocketFactory(clientTrust.sslSocketFactory(), clientTrust.trustManager)
                .protocols(listOf(Protocol.HTTP_1_1))
                .proxy(Proxy.NO_PROXY)
                .build()
        val server = MockWebServer()
        server.useHttps(serverKeys.sslSocketFactory(), false)
        server.dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse =
                    MockResponse()
                        .addHeader("Sec-WebSocket-Protocol", "hermes-gateway-v1")
                        .withWebSocketUpgrade(
                            object : WebSocketListener() {
                                override fun onOpen(
                                    webSocket: WebSocket,
                                    response: Response,
                                ) {
                                    val ready =
                                        JSONObject()
                                            .put("jsonrpc", "2.0")
                                            .put("method", "event")
                                            .put(
                                                "params",
                                                JSONObject()
                                                    .put("type", "gateway.ready")
                                                    .put("payload", JSONObject().put("session_authority", true)),
                                            )
                                    webSocket.send(ready.toString())
                                }

                                override fun onMessage(
                                    webSocket: WebSocket,
                                    text: String,
                                ) {
                                    val req = JSONObject(text)
                                    val method = req.getString("method")
                                    val result =
                                        when (method) {
                                            "approval.respond" -> {
                                                val params = req.getJSONObject("params")
                                                respondFrames.add(params)
                                                JSONObject()
                                                    .put("prompt_id", params.getString("prompt_id"))
                                                    .put("status", "resolved")
                                                    .put(
                                                        "ref",
                                                        JSONObject()
                                                            .put("session_id", "session-b")
                                                            .put("profile", "default")
                                                            .put("choice", params.getString("choice"))
                                                            .put("status", "resolved")
                                                            .put("resolved", true),
                                                    )
                                            }
                                            else -> JSONObject()
                                        }
                                    webSocket.send(
                                        JSONObject()
                                            .put("jsonrpc", "2.0")
                                            .put("id", req.get("id"))
                                            .put("result", result)
                                            .toString(),
                                    )
                                }
                            },
                        )
            }
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        val transport = NativeGatewaySocket(10_000L, onUnused = NativeGatewaySocket::close, profile = "default")
        val listener =
            object : WebSocketListener() {
                override fun onOpen(
                    webSocket: WebSocket,
                    response: Response,
                ) = transport.onOpen(webSocket, response)

                override fun onMessage(
                    webSocket: WebSocket,
                    text: String,
                ) {
                    transport.onMessage(webSocket, text)
                    if (text.contains("gateway.ready")) readySeen.complete(Unit)
                }

                override fun onClosing(
                    webSocket: WebSocket,
                    code: Int,
                    reason: String,
                ) = transport.onClosing(webSocket, code, reason)

                override fun onClosed(
                    webSocket: WebSocket,
                    code: Int,
                    reason: String,
                ) = transport.onClosed(webSocket, code, reason)

                override fun onFailure(
                    webSocket: WebSocket,
                    t: Throwable,
                    response: Response?,
                ) {
                    transport.onFailure(webSocket, t, response)
                    if (!readySeen.isCompleted) readySeen.completeExceptionally(t)
                }
            }
        val socketClient =
            client.newWebSocket(
                Request
                    .Builder()
                    .url("wss://127.0.0.1:${server.port}/api/ws")
                    .header("Sec-WebSocket-Protocol", "hermes-gateway-v1")
                    .build(),
                listener,
            )
        val testScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        var connection: NativeGatewayConnection? = null
        try {
            runBlocking { withTimeout(5_000L) { readySeen.await() } }
            val conn =
                transport.acquire(receivePrompts = true).also {
                    it.subscription = NativeGatewaySubscription("session-b", "epoch-b")
                    connection = it
                }
            val stream =
                NativeTurnStream(NativeCheckpoint("epoch-b", 0L, "adm-b", maybeAccepted = true)).apply {
                    bind("adm-b", 1L)
                    this.connection = conn
                }
            val unrelatedTurn =
                LiveTurn().apply {
                    native = stream
                    parts = listOf(initialPrompt)
                    waitingApproval = true
                }
            val unrelatedSession =
                SessionState("session-b").apply {
                    sessionId = "session-b"
                    botProfile = "default"
                    live = unrelatedTurn
                }

            val sessionA = startGuideSession(service, accountA, profile = "default", displayName = "Main")
            var epochBefore = 0L
            inst.runOnMainSync {
                assertTrue(service.touchYield.pause(GuidePauseReason.UserTouch))
                epochBefore = service.guidePauseEpoch
                assertTrue(epochBefore > 0L)
            }

            ui.setContent {
                HermesTheme {
                    ProvideHermesLocaleLayoutDirection(effectiveLocale = HermesLocale.ZH_CN) {
                        CompositionLocalProvider(LocalSoftwareKeyboardController provides null) {
                            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
                                val currentPart = unrelatedTurn.parts.single() as Part.Approval
                                ApprovalMorphContent(
                                    p = LocalPalette.current,
                                    part = currentPart,
                                    busy = unrelatedSession.approvalBusy == currentPart.requestId,
                                    available = true,
                                    allowSession = true,
                                    allowPermanent = true,
                                    maxPanelHeight = 320.dp,
                                ) { choice ->
                                    answerNativeApproval(
                                        scope = testScope,
                                        session = unrelatedSession,
                                        turn = unrelatedTurn,
                                        prompt = currentPart,
                                        choice = choice,
                                    ) { true }
                                }
                                ChatComposer(
                                    p = LocalPalette.current,
                                    session = unrelatedSession,
                                    queue = ComposerQueue(),
                                    actions =
                                        ComposerQueueActions(
                                            {},
                                            { _, _ -> },
                                            {},
                                            { _, _ -> },
                                            { _, _ -> },
                                            {},
                                            {},
                                            { _, _ -> },
                                            {},
                                        ),
                                    runningInput = RunningInput.Queue,
                                    onSend = {},
                                    onStop = {},
                                    phoneAssistAccountIdentity = accountB.storage.identity,
                                )
                            }
                        }
                    }
                }
            }

            ui.onNodeWithTag("composer-phone-control-paused-bar").performScrollTo().assertIsDisplayed()
            ui.onNodeWithText("本会话允许").performScrollTo().performClick()
            ui.onNodeWithTag("approval-confirm-session").assertExists()
            ui
                .onNode(hasText("本会话允许") and hasAnyAncestor(hasTestTag("approval-confirm-session")))
                .assertIsDisplayed()
                .performClick()

            ui.waitUntil(5_000L) {
                (unrelatedTurn.parts.single() as Part.Approval).resolved == "session"
            }
            ui.runOnIdle {
                assertEquals(1, respondFrames.size)
                assertEquals("unrelated-req-b", respondFrames.single().getString("prompt_id"))
                assertEquals("session", respondFrames.single().getString("choice"))
                assertTrue("Unrelated approval must not resume paused guide", service.guidePaused)
                assertEquals(epochBefore, service.guidePauseEpoch)
                assertSame(sessionA, service.activeGuideToken)
            }
            ui.onNodeWithTag("composer-phone-control-paused-bar").performScrollTo().assertIsDisplayed()
            ui
                .onNodeWithTag("composer-phone-control-resume")
                .performScrollTo()
                .assertIsDisplayed()
                .performClick()

            ui.runOnIdle {
                assertFalse(service.guidePaused)
                assertEquals(0L, service.guidePauseEpoch)
                assertTrue(service.guiding)
                assertSame(sessionA, service.activeGuideToken)
            }
            ui.onAllNodesWithTag("composer-phone-control-paused-bar").assertCountEquals(0)
        } finally {
            testScope.cancel()
            runCatching { connection?.close() }
            runCatching { transport.close() }
            runCatching { socketClient.cancel() }
            runCatching { server.shutdown() }
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
        }
    }

    @Test
    fun chatComposerPromptMorphAndPausedBarCoexistAtTightAndLargeFontHeights() {
        val service = ensureAccessibilityBound()
        val accountA = remoteAccount("https://alpha.invalid/")
        val accountB = remoteAccount("https://beta.invalid/")
        val liveTurn =
            LiveTurn().apply {
                parts =
                    listOf(
                        Part.Approval(
                            requestId = "morph-coexist-1",
                            command = "computer_use: focus '轻聊'",
                            description = "操作审批",
                            choices = listOf("deny", "once", "session"),
                            toolName = "computer_use",
                        ),
                    )
            }
        val chatSession =
            SessionState("morph-coexist-chat").apply {
                botProfile = "default"
                live = liveTurn
            }
        val morph =
            ComposerPromptMorph(
                live = liveTurn,
                readState = null,
                allowSessionApproval = true,
                notices = emptyList(),
                busy = null,
                selected = null,
                onSelect = {},
                onApproval = { _, _, _ -> },
                onClarify = { _, _, _ -> },
            )
        val viewportHeight = mutableStateOf(360.dp)
        val fontScale = mutableStateOf(1.0f)

        val sessionA = startGuideSession(service, accountA, profile = "default", displayName = "Main")
        inst.runOnMainSync { assertTrue(service.touchYield.pause(GuidePauseReason.UserTouch)) }

        ui.setContent {
            HermesTheme {
                val baseDensity = LocalDensity.current.density
                ProvideHermesLocaleLayoutDirection(effectiveLocale = HermesLocale.ZH_CN) {
                    CompositionLocalProvider(
                        LocalDensity provides Density(baseDensity, fontScale.value),
                        LocalSoftwareKeyboardController provides null,
                    ) {
                        Box(Modifier.width(360.dp).height(viewportHeight.value)) {
                            ChatComposer(
                                p = LocalPalette.current,
                                session = chatSession,
                                queue = ComposerQueue(),
                                actions =
                                    ComposerQueueActions(
                                        {},
                                        { _, _ -> },
                                        {},
                                        { _, _ -> },
                                        { _, _ -> },
                                        {},
                                        {},
                                        { _, _ -> },
                                        {},
                                    ),
                                runningInput = RunningInput.Queue,
                                onSend = {},
                                onStop = {},
                                availableHeight = viewportHeight.value,
                                phoneAssistAccountIdentity = accountB.storage.identity,
                                promptMorph = morph,
                            )
                        }
                    }
                }
            }
        }

        // Case 1: keyboard-tight 360dp @ 1.0f keeps both paused bar and prompt morph non-overlapping & visible.
        val bar1 =
            ui
                .onNodeWithTag("composer-phone-control-paused-bar")
                .assertIsDisplayed()
                .fetchSemanticsNode()
                .boundsInRoot
        val resume1 =
            ui
                .onNodeWithTag("composer-phone-control-resume")
                .assertIsDisplayed()
                .fetchSemanticsNode()
                .boundsInRoot
        val prompt1 =
            ui
                .onNodeWithTag("chat-prompt-controls")
                .assertIsDisplayed()
                .fetchSemanticsNode()
                .boundsInRoot
        val stop1 =
            ui
                .onNodeWithTag("composer-phone-control-stop")
                .assertIsDisplayed()
                .fetchSemanticsNode()
                .boundsInRoot
        assertNonOverlapping(bar1, prompt1, "Paused bar vs prompt morph (360dp @ 1.0f)")
        assertNonOverlapping(resume1, prompt1, "Resume pill vs prompt morph (360dp @ 1.0f)")
        assertNonOverlapping(stop1, prompt1, "Stop pill vs prompt morph (360dp @ 1.0f)")
        assertTrue("Paused bar should sit below morphed prompt in thumb reach", bar1.top >= prompt1.bottom)

        // Case 2: large font 1.75f @ 520dp keeps measured stacked paused bar and prompt morph non-overlapping.
        ui.runOnIdle {
            viewportHeight.value = 520.dp
            fontScale.value = 1.75f
        }
        val bar2 =
            ui
                .onNodeWithTag("composer-phone-control-paused-bar")
                .assertIsDisplayed()
                .fetchSemanticsNode()
                .boundsInRoot
        val resume2 =
            ui
                .onNodeWithTag("composer-phone-control-resume")
                .assertIsDisplayed()
                .fetchSemanticsNode()
                .boundsInRoot
        val prompt2 =
            ui
                .onNodeWithTag("chat-prompt-controls")
                .assertIsDisplayed()
                .fetchSemanticsNode()
                .boundsInRoot
        val stop2 =
            ui
                .onNodeWithTag("composer-phone-control-stop")
                .assertIsDisplayed()
                .fetchSemanticsNode()
                .boundsInRoot
        assertNonOverlapping(bar2, prompt2, "Paused bar vs prompt morph (520dp @ 1.75f)")
        assertNonOverlapping(resume2, prompt2, "Resume pill vs prompt morph (520dp @ 1.75f)")
        assertNonOverlapping(stop2, prompt2, "Stop pill vs prompt morph (520dp @ 1.75f)")
        assertTrue("Paused bar should sit below morphed prompt at large font", bar2.top >= prompt2.bottom)

        // Explicit Resume click still resumes Bot A cleanly.
        ui.onNodeWithTag("composer-phone-control-resume").performClick()
        ui.runOnIdle {
            assertFalse(service.guidePaused)
            assertEquals(0L, service.guidePauseEpoch)
            assertSame(sessionA, service.activeGuideToken)
        }
        ui.onAllNodesWithTag("composer-phone-control-paused-bar").assertCountEquals(0)
    }
}
