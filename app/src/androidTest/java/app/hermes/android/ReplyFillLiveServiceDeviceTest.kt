package app.hermes.android

import android.app.Activity
import android.app.KeyguardManager
import android.app.UiAutomation
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Log
import android.view.Display
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.Button
import androidx.compose.runtime.MutableState
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.LargeTest
import androidx.test.platform.app.InstrumentationRegistry
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.lang.reflect.Field
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Isolated API 34+ live [PhoneAssistService] verification for PH10 manual reply-fill invariants:
 * normal `ACTION_SET_TEXT` insertion, password refusal (`Private`), `maxLength` refusal (`TooLong`),
 * and pre-`beginInput` / pre-`applyTask` revocation refusal with clean overlay/task teardown.
 *
 * Drives [LaunchReadinessSyntheticTargetActivity] in `EXTRA_REPLY_FILL_MODE` over ordered broadcast
 * IPC because Android executes the test target APK (`app.hermes.android.debug.test`) in a separate
 * package/UID from `app.hermes.android.debug`. Third-party WebView and custom editor quirks remain
 * a real-device smoke check.
 */
@LargeTest
@RunWith(AndroidJUnit4::class)
class ReplyFillLiveServiceDeviceTest {
    private data class ProbeFields(
        val normal: String,
        val password: String,
        val overflow: String,
    )

    private val tag = "PH10ReplyFillLive"
    private val inst get() = InstrumentationRegistry.getInstrumentation()
    private val targetCtx get() = inst.targetContext
    private val syntheticPkg get() = inst.context.packageName

    private lateinit var service: PhoneAssistService
    private lateinit var syntheticAccount: DashboardAccount
    private lateinit var syntheticPrefs: SharedPreferences
    private lateinit var target: PhoneAssistTarget
    private var previousAccount: DashboardAccount? = null
    private var accountState: MutableState<DashboardAccount?>? = null
    private var ipcThread: HandlerThread? = null
    private var ipcHandler: Handler? = null
    private var accessibilitySnapshotSaved = false
    private var accessibilitySettingsModified = false
    private var originalEnabledServices = ""
    private var originalAccessibilityEnabled = ""

    @Before
    fun setUp() {
        try {
            // Ensure UiAutomation never suppresses PhoneAssistService during live binding.
            inst.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
            val keyguard = targetCtx.getSystemService(KeyguardManager::class.java)
            assertFalse(
                "Device screen must be unlocked to run live PhoneAssistService tests",
                keyguard?.isKeyguardLocked == true,
            )

            service = bindLivePhoneAssistService()
            val thread = HandlerThread("ph10-probe-ipc").apply { start() }
            ipcThread = thread
            ipcHandler = Handler(thread.looper)
            syntheticAccount = createSyntheticAccount()
            syntheticPrefs = syntheticAccount.storage.chatPreferences(targetCtx)
            assertTrue(PhoneAssistPolicy(enabled = true, read = false, fill = true).save(syntheticPrefs))

            val sessions = DashboardSessions.get(targetCtx)

            @Suppress("UNCHECKED_CAST")
            val state = DASHBOARD_ACCOUNT_FIELD.get(sessions) as MutableState<DashboardAccount?>
            inst.runOnMainSync {
                previousAccount = state.value
                accountState = state
                state.value = syntheticAccount
                service.finishSession()
            }

            assertNotEquals(
                "Synthetic target package must differ from target app package",
                targetCtx.packageName,
                syntheticPkg,
            )
            val component = ComponentName(syntheticPkg, LaunchReadinessSyntheticTargetActivity::class.java.name)
            val inLaunchers =
                phoneAssistLaunchers(service, allowSelfApp = false, allowSystemUi = false).any {
                    it.activityInfo.packageName == syntheticPkg && it.activityInfo.name == component.className
                }
            assertTrue("Expected $component to be visible in phoneAssistLaunchers", inLaunchers)
            target = PhoneAssistTarget(component, LaunchReadinessSyntheticTargetActivity.LABEL)
        } catch (t: Throwable) {
            try {
                tearDown()
            } catch (cleanupErr: Throwable) {
                t.addSuppressed(cleanupErr)
            }
            throw t
        }
    }

    @After
    fun tearDown() {
        var failure: Throwable? = null

        fun record(t: Throwable) {
            val current = failure
            if (current == null) {
                failure = t
            } else {
                current.addSuppressed(t)
            }
        }

        fun runStep(block: () -> Unit) {
            try {
                block()
            } catch (t: Throwable) {
                record(t)
            }
        }

        val active = if (::service.isInitialized) service else PhoneAssistService.active
        if (active != null) {
            runStep { inst.runOnMainSync { active.finishSession() } }
        }
        val state = accountState
        if (state != null) {
            runStep { inst.runOnMainSync { state.value = previousAccount } }
            accountState = null
        }
        if (::syntheticPrefs.isInitialized && ::syntheticAccount.isInitialized) {
            runStep { syntheticPrefs.edit().clear().commit() }
            runStep { targetCtx.deleteSharedPreferences(syntheticAccount.storage.chatFile) }
        }
        runStep { ipcThread?.quitSafely() }
        ipcThread = null
        ipcHandler = null
        runStep { restoreAccessibilitySettings() }
        failure?.let { throw it }
    }

    @Test
    fun normalFieldFilledViaLiveServiceOverlayAndActionSetText() {
        val reply = "PH10_LIVE_REPLY_OK"
        withSyntheticTarget {
            configureProbe(
                normal = "",
                password = "",
                overflow = "",
                focus = LaunchReadinessSyntheticTargetActivity.FOCUS_NORMAL,
            )
            awaitFocusedField(
                description = LaunchReadinessSyntheticTargetActivity.NORMAL_FIELD_DESC,
            ) { node ->
                node.contentDescription?.toString() == LaunchReadinessSyntheticTargetActivity.NORMAL_FIELD_DESC &&
                    !node.sensitive() &&
                    node.maxTextLength < 0 &&
                    node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_SET_TEXT }
            }

            // Phase A: prove exact PhoneAssistFillResult.Filled via live AccessibilityNodeInfo ACTION_SET_TEXT.
            val directResult =
                withActiveAppRoot { root ->
                    assertEquals(syntheticPkg, root.packageName?.toString())
                    fillPhoneAssistField(root, syntheticPkg, reply)
                }
            assertEquals(PhoneAssistFillResult.Filled, directResult)
            assertEquals(reply, queryProbeFields().normal)

            // Phase B: prove full live PhoneAssistService.begin -> overlay button -> applyTask path.
            configureProbe(
                normal = "",
                password = "",
                overflow = "",
                focus = LaunchReadinessSyntheticTargetActivity.FOCUS_NORMAL,
            )
            awaitFocusedField(
                description = LaunchReadinessSyntheticTargetActivity.NORMAL_FIELD_DESC,
            ) { node ->
                node.contentDescription?.toString() == LaunchReadinessSyntheticTargetActivity.NORMAL_FIELD_DESC &&
                    !node.sensitive() &&
                    node.maxTextLength < 0 &&
                    node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_SET_TEXT }
            }
            val source = createReplySource(reply = reply, serverId = 101L)
            var started = false
            inst.runOnMainSync { started = service.begin(target, reply, replySource = source) }
            assertTrue("PhoneAssistService.begin must succeed for authorized external target", started)
            val fillButton = awaitOverlayFillButton()
            inst.runOnMainSync { fillButton.performClick() }

            assertEquals(reply, queryProbeFields().normal)
            assertNull("Accepted fill must finish PhoneAssistService task", currentTask())
            assertNull("Accepted fill must remove PhoneAssistOverlay", currentOverlay())
        }
    }

    @Test
    fun passwordFieldRefusedAsPrivateAndUnchanged() {
        val initial = "keep-pw-1"
        val reply = "PH10_LIVE_REPLY_OK"
        withSyntheticTarget {
            configureProbe(
                normal = "",
                password = initial,
                overflow = "",
                focus = LaunchReadinessSyntheticTargetActivity.FOCUS_PASSWORD,
            )
            awaitFocusedField(
                description = LaunchReadinessSyntheticTargetActivity.PASSWORD_FIELD_DESC,
            ) { node ->
                node.contentDescription?.toString() == LaunchReadinessSyntheticTargetActivity.PASSWORD_FIELD_DESC &&
                    node.sensitive()
            }

            // Phase A: live fillPhoneAssistField returns Private and performs zero write.
            val directResult =
                withActiveAppRoot { root ->
                    assertEquals(syntheticPkg, root.packageName?.toString())
                    fillPhoneAssistField(root, syntheticPkg, reply)
                }
            assertEquals(PhoneAssistFillResult.Private, directResult)
            assertFalse(requireNotNull(directResult).accepted)
            assertEquals(initial, queryProbeFields().password)

            // Phase B: live PhoneAssistService overlay fill keeps password unchanged and leaves task active.
            val source = createReplySource(reply = reply, serverId = 102L)
            var started = false
            inst.runOnMainSync { started = service.begin(target, reply, replySource = source) }
            assertTrue("PhoneAssistService.begin must succeed", started)
            val fillButton = awaitOverlayFillButton()
            inst.runOnMainSync { fillButton.performClick() }

            assertEquals(initial, queryProbeFields().password)
            assertNotNull("Refused Private fill must keep session open so user can pick another field", currentTask())
            inst.runOnMainSync { service.finishSession() }
            assertNull(currentTask())
            assertNull(currentOverlay())
        }
    }

    @Test
    fun overflowFieldRefusedAsTooLongAndUnchanged() {
        val initial = "keep"
        val reply = "PH10_OVERFLOW_REPLY_12345"
        withSyntheticTarget {
            configureProbe(
                normal = "",
                password = "",
                overflow = initial,
                focus = LaunchReadinessSyntheticTargetActivity.FOCUS_OVERFLOW,
            )
            awaitFocusedField(
                description = LaunchReadinessSyntheticTargetActivity.OVERFLOW_FIELD_DESC,
            ) { node ->
                node.contentDescription?.toString() == LaunchReadinessSyntheticTargetActivity.OVERFLOW_FIELD_DESC &&
                    !node.sensitive() &&
                    node.maxTextLength == LaunchReadinessSyntheticTargetActivity.MAX_SHORT_LENGTH &&
                    node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_SET_TEXT }
            }

            // Phase A: live fillPhoneAssistField returns TooLong and performs zero write.
            val directResult =
                withActiveAppRoot { root ->
                    assertEquals(syntheticPkg, root.packageName?.toString())
                    fillPhoneAssistField(root, syntheticPkg, reply)
                }
            assertEquals(PhoneAssistFillResult.TooLong, directResult)
            assertFalse(requireNotNull(directResult).accepted)
            assertEquals(initial, queryProbeFields().overflow)

            // Phase B: live PhoneAssistService overlay fill keeps short field unchanged and leaves task active.
            val source = createReplySource(reply = reply, serverId = 103L)
            var started = false
            inst.runOnMainSync { started = service.begin(target, reply, replySource = source) }
            assertTrue("PhoneAssistService.begin must succeed", started)
            val fillButton = awaitOverlayFillButton()
            inst.runOnMainSync { fillButton.performClick() }

            assertEquals(initial, queryProbeFields().overflow)
            assertNotNull("Refused TooLong fill must keep session open so user can pick another field", currentTask())
            inst.runOnMainSync { service.finishSession() }
            assertNull(currentTask())
            assertNull(currentOverlay())
        }
    }

    @Test
    fun preBeginInputRevokeRefusesWriteAndClearsServiceSession() {
        val initial = "keep-orig"
        val reply = "PH10_REVOKED_REPLY"
        withSyntheticTarget {
            configureProbe(
                normal = initial,
                password = "",
                overflow = "",
                focus = LaunchReadinessSyntheticTargetActivity.FOCUS_NORMAL,
            )
            awaitFocusedField(
                description = LaunchReadinessSyntheticTargetActivity.NORMAL_FIELD_DESC,
            ) { node ->
                node.contentDescription?.toString() == LaunchReadinessSyntheticTargetActivity.NORMAL_FIELD_DESC &&
                    !node.sensitive() &&
                    node.maxTextLength < 0 &&
                    node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_SET_TEXT }
            }

            // Phase A: flipping replySource to revoked right inside beginInput refuses ACTION_SET_TEXT.
            val sourceA = createReplySource(reply = reply, serverId = 104L)
            val directResult =
                withActiveAppRoot { root ->
                    assertEquals(syntheticPkg, root.packageName?.toString())
                    fillPhoneAssistField(
                        root = root,
                        pkg = syntheticPkg,
                        reply = reply,
                        beginInput = {
                            sourceA.revoke()
                            sourceA.isAuthorized(syntheticAccount, PhoneAssist.policy(targetCtx))
                        },
                    )
                }
            assertTrue("sourceA must be revoked inside beginInput", sourceA.isRevoked)
            assertEquals(PhoneAssistFillResult.PickField, directResult)
            assertFalse(requireNotNull(directResult).accepted)
            assertNotNull(directResult.message)
            assertEquals(initial, queryProbeFields().normal)

            // Phase B: synchronous revoke before overlay applyTask triggers finishInvalidReplyFill with zero write.
            val sourceB = createReplySource(reply = reply, serverId = 105L)
            var startedB = false
            inst.runOnMainSync { startedB = service.begin(target, reply, replySource = sourceB) }
            assertTrue("PhoneAssistService.begin must succeed for sourceB", startedB)
            val fillButtonB = awaitOverlayFillButton()
            inst.runOnMainSync {
                // onRevoked posts asynchronously onto Handler, so applyTask sees revoked source immediately.
                sourceB.revoke()
                fillButtonB.performClick()
            }
            assertTrue(sourceB.isRevoked)
            assertNull("Revoked applyTask must clear task immediately", currentTask())
            assertNull("Revoked applyTask must remove overlay immediately", currentOverlay())
            assertEquals(initial, queryProbeFields().normal)
            inst.waitForIdleSync()
            assertNull("Queued onRevoked callback must remain a clean no-op", currentTask())
            assertNull(currentOverlay())
            assertEquals(initial, queryProbeFields().normal)

            // Revoked source cannot start a new service task either.
            var restartWithRevoked = true
            inst.runOnMainSync { restartWithRevoked = service.begin(target, reply, replySource = sourceB) }
            assertFalse("Already-revoked replySource must be rejected by begin()", restartWithRevoked)

            // Phase C: background revocation tears down live task and overlay without requiring a click.
            val sourceC = createReplySource(reply = reply, serverId = 106L)
            var startedC = false
            inst.runOnMainSync { startedC = service.begin(target, reply, replySource = sourceC) }
            assertTrue("PhoneAssistService.begin must succeed for sourceC", startedC)
            awaitOverlayFillButton()
            sourceC.revoke()
            assertTrue(
                "Async revocation must clear PhoneAssistService task and overlay",
                waitUntil(3_000L) { currentTask() == null && currentOverlay() == null },
            )
            assertEquals(initial, queryProbeFields().normal)
        }
    }

    private fun withSyntheticTarget(block: () -> Unit) {
        val componentName = target.component.flattenToString()
        val modeExtra = LaunchReadinessSyntheticTargetActivity.EXTRA_REPLY_FILL_MODE
        val amOut = runShell("am start -W -n $componentName --ez $modeExtra true")
        assertFalse(
            "am start failed for $componentName: $amOut",
            amOut.contains("Error:") || amOut.contains("Exception"),
        )
        try {
            val foregroundOk =
                waitUntil(8_000L) {
                    withActiveAppRoot { it.packageName?.toString() == syntheticPkg } == true
                }
            assertTrue("Timed out waiting for synthetic foreground window in $syntheticPkg", foregroundOk)
            val probeReady = waitUntil(5_000L) { sendProbeCommand(timeoutMs = 500L) != null }
            assertTrue("Timed out waiting for ordered-broadcast reply-fill probe response", probeReady)
            block()
        } finally {
            runCatching { inst.runOnMainSync { service.finishSession() } }
            runCatching {
                targetCtx.sendBroadcast(
                    Intent(LaunchReadinessSyntheticTargetActivity.ACTION_REPLY_FILL_CONTROL)
                        .setPackage(syntheticPkg)
                        .putExtra(LaunchReadinessSyntheticTargetActivity.EXTRA_FINISH, true),
                )
            }
            runCatching {
                runShell(
                    "am start -n $componentName --ez ${LaunchReadinessSyntheticTargetActivity.EXTRA_FINISH} true",
                )
            }
            waitUntil(2_000L) {
                withActiveAppRoot { it.packageName?.toString() != syntheticPkg } == true
            }
        }
    }

    private fun configureProbe(
        normal: String = "",
        password: String = "",
        overflow: String = "",
        focus: String,
    ) {
        val actual =
            sendProbeCommand(
                reset = true,
                normal = normal,
                password = password,
                overflow = overflow,
                focus = focus,
            )
        assertNotNull("Timed out waiting for reply-fill probe control response", actual)
        assertEquals(ProbeFields(normal = normal, password = password, overflow = overflow), actual)
    }

    private fun queryProbeFields(): ProbeFields {
        val fields = sendProbeCommand()
        return requireNotNull(fields) { "Timed out querying cross-process reply-fill probe fields" }
    }

    private fun sendProbeCommand(
        reset: Boolean = false,
        normal: String = "",
        password: String = "",
        overflow: String = "",
        focus: String? = null,
        timeoutMs: Long = 3_000L,
    ): ProbeFields? {
        val latch = CountDownLatch(1)
        val resultRef = AtomicReference<ProbeFields?>()
        val finalReceiver =
            object : BroadcastReceiver() {
                override fun onReceive(
                    context: Context,
                    intent: Intent,
                ) {
                    if (resultCode == Activity.RESULT_OK) {
                        val extras = getResultExtras(false)
                        val hasAllKeys =
                            extras != null &&
                                extras.containsKey(LaunchReadinessSyntheticTargetActivity.KEY_NORMAL) &&
                                extras.containsKey(LaunchReadinessSyntheticTargetActivity.KEY_PASSWORD) &&
                                extras.containsKey(LaunchReadinessSyntheticTargetActivity.KEY_OVERFLOW)
                        if (hasAllKeys) {
                            val bundle = requireNotNull(extras)
                            resultRef.set(
                                ProbeFields(
                                    normal =
                                        bundle
                                            .getString(LaunchReadinessSyntheticTargetActivity.KEY_NORMAL)
                                            .orEmpty(),
                                    password =
                                        bundle
                                            .getString(LaunchReadinessSyntheticTargetActivity.KEY_PASSWORD)
                                            .orEmpty(),
                                    overflow =
                                        bundle
                                            .getString(LaunchReadinessSyntheticTargetActivity.KEY_OVERFLOW)
                                            .orEmpty(),
                                ),
                            )
                        }
                    }
                    latch.countDown()
                }
            }
        val intent =
            Intent(LaunchReadinessSyntheticTargetActivity.ACTION_REPLY_FILL_CONTROL)
                .setPackage(syntheticPkg)
                .putExtra(LaunchReadinessSyntheticTargetActivity.EXTRA_RESET, reset)
                .putExtra(LaunchReadinessSyntheticTargetActivity.EXTRA_NORMAL_TEXT, normal)
                .putExtra(LaunchReadinessSyntheticTargetActivity.EXTRA_PASSWORD_TEXT, password)
                .putExtra(LaunchReadinessSyntheticTargetActivity.EXTRA_OVERFLOW_TEXT, overflow)
        if (focus != null) {
            intent.putExtra(LaunchReadinessSyntheticTargetActivity.EXTRA_FOCUS_FIELD, focus)
        }
        targetCtx.sendOrderedBroadcast(
            intent,
            null,
            finalReceiver,
            requireNotNull(ipcHandler),
            Activity.RESULT_CANCELED,
            null,
            null,
        )
        return if (latch.await(timeoutMs, TimeUnit.MILLISECONDS)) resultRef.get() else null
    }

    private fun awaitFocusedField(
        description: String,
        predicate: (AccessibilityNodeInfo) -> Boolean,
    ) {
        val ok =
            waitUntil(5_000L) {
                withActiveAppRoot { root ->
                    if (root.packageName?.toString() != syntheticPkg) return@withActiveAppRoot false
                    val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return@withActiveAppRoot false
                    try {
                        focused.packageName?.toString() == syntheticPkg &&
                            focused.windowId == root.windowId &&
                            focused.isVisibleToUser &&
                            focused.isEnabled &&
                            focused.isFocused &&
                            focused.isEditable &&
                            predicate(focused)
                    } finally {
                        focused.recycle()
                    }
                } == true
            }
        assertTrue("Timed out waiting for focused $description in $syntheticPkg", ok)
    }

    private fun awaitOverlayFillButton(): Button {
        var found: Button? = null
        val ok =
            waitUntil(5_000L) {
                inst.runOnMainSync {
                    val overlayObj = currentOverlayOnMain() ?: return@runOnMainSync
                    val overlayWindow =
                        OVERLAY_WINDOW_FIELD.get(overlayObj) as? AssistOverlayWindow ?: return@runOnMainSync
                    if (!overlayWindow.attached) return@runOnMainSync
                    val locale =
                        (OVERLAY_LOCALE_FIELD.get(overlayObj) as? HermesLocale)
                            ?: resolveTakeoverLocale(service)
                    val label =
                        service
                            .forHermesLocale(locale)
                            .resources
                            .getString(R.string.parity_phone_assist_fill_here)
                    val root = overlayWindow.root
                    for (i in 0 until root.childCount) {
                        val child = root.getChildAt(i)
                        if (child is Button && child.text?.toString() == label) {
                            found = child
                            break
                        }
                    }
                }
                found != null
            }
        assertTrue("Timed out waiting for attached PhoneAssistOverlay fill button", ok)
        return requireNotNull(found)
    }

    private fun <T> withActiveAppRoot(use: (AccessibilityNodeInfo) -> T?): T? {
        var out: T? = null
        inst.runOnMainSync {
            val layers = service.windows
            try {
                val apps =
                    layers.filter {
                        it.type == AccessibilityWindowInfo.TYPE_APPLICATION &&
                            it.displayId == Display.DEFAULT_DISPLAY
                    }
                val window =
                    apps.firstOrNull { it.isActive && it.isFocused }
                        ?: apps.firstOrNull { it.isFocused }
                        ?: apps.firstOrNull { it.isActive }
                        ?: return@runOnMainSync
                val root = window.root ?: return@runOnMainSync
                try {
                    if (root.windowId == window.id) {
                        out = use(root)
                    }
                } finally {
                    root.recycle()
                }
            } finally {
                layers.forEach { it.recycle() }
            }
        }
        return out
    }

    private fun currentTask(): Any? = readOnMain { currentTaskOnMain() }

    @Suppress("UNCHECKED_CAST")
    private fun currentTaskOnMain(): Any? = (SERVICE_TASK_FIELD.get(service) as MutableState<Any?>).value

    private fun currentOverlay(): Any? = readOnMain { currentOverlayOnMain() }

    private fun currentOverlayOnMain(): Any? = SERVICE_OVERLAY_FIELD.get(service)

    private fun <T> readOnMain(block: () -> T): T {
        var result: Any? = null
        inst.runOnMainSync { result = block() }

        @Suppress("UNCHECKED_CAST")
        return result as T
    }

    private fun createReplySource(
        reply: String,
        serverId: Long,
    ): PhoneAssistReplySource =
        PhoneAssistReplySource(
            account = syntheticAccount,
            profile = "synth-bot",
            sessionKey = "synth-session",
            messageServerId = serverId,
            reply = reply,
        )

    private fun createSyntheticAccount(): DashboardAccount {
        val origin = "https://synth-fill-${UUID.randomUUID()}.invalid".toHttpUrl()
        val identity = NativeAccountIdentity("synthfill", "synthetic")
        val transport =
            OkHttpClient
                .Builder()
                .addInterceptor { chain ->
                    Response
                        .Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(503)
                        .message("Offline synthetic")
                        .body("{}".toResponseBody("application/json".toMediaType()))
                        .build()
                }.build()
        val creds =
            object : NativeCredentialStore {
                private val current =
                    NativeCredentials(
                        accessToken = UUID.randomUUID().toString(),
                        refreshToken = UUID.randomUUID().toString(),
                        expiresAtSeconds = System.currentTimeMillis() / 1000 + 3600L,
                        userId = identity.userId,
                        provider = identity.provider,
                    )

                override fun read() = current

                override fun write(credentials: NativeCredentials?) = error("Synthetic test must not persist")
            }
        val api = Api(origin, transport, HermesNativeAuth(origin, transport, creds))
        val scope = AccountStorageScope.forAccount(origin, identity)
        return DashboardAccount(api, scope, identity.userId)
    }

    private fun bindLivePhoneAssistService(): PhoneAssistService {
        originalEnabledServices = runShell("settings get secure enabled_accessibility_services").trim()
        originalAccessibilityEnabled = runShell("settings get secure accessibility_enabled").trim()
        accessibilitySnapshotSaved = true

        val expectedComponent = ComponentName(targetCtx.packageName, PhoneAssistService::class.java.name)
        val flattened = "${targetCtx.packageName}/${PhoneAssistService::class.java.name}"
        val existingEntries =
            if (originalEnabledServices.isEmpty() || originalEnabledServices == "null") {
                emptyList()
            } else {
                originalEnabledServices.split(':').filter(String::isNotBlank)
            }
        val alreadyListed =
            existingEntries.any { ComponentName.unflattenFromString(it) == expectedComponent }
        val targetServices =
            if (alreadyListed) {
                existingEntries.joinToString(":")
            } else {
                (existingEntries + flattened).joinToString(":")
            }

        if (!alreadyListed || originalAccessibilityEnabled != "1") {
            accessibilitySettingsModified = true
            runShell("settings put secure enabled_accessibility_services $targetServices")
            runShell("settings put secure accessibility_enabled 1")
        }

        if (awaitServiceActive(4_000L) != null) {
            val active = requireNotNull(PhoneAssistService.active)
            service = active
            waitUntil(3_000L) { withActiveAppRoot { true } == true }
            return active
        }

        accessibilitySettingsModified = true
        val otherServices =
            existingEntries.filterNot { ComponentName.unflattenFromString(it) == expectedComponent }
        if (otherServices.isEmpty()) {
            runShell("settings delete secure enabled_accessibility_services")
            runShell("settings put secure accessibility_enabled 0")
        } else {
            runShell("settings put secure enabled_accessibility_services ${otherServices.joinToString(":")}")
        }
        Thread.sleep(400L)
        runShell("settings put secure enabled_accessibility_services $targetServices")
        runShell("settings put secure accessibility_enabled 1")

        val bound = awaitServiceActive(10_000L)
        if (bound == null) {
            val dump = runShell("dumpsys accessibility").lineSequence().take(40).joinToString("\n")
            Log.e(tag, "PhoneAssistService failed to bind. dumpsys=$dump")
            error("PhoneAssistService did not bind within 10s")
        }
        service = bound
        waitUntil(3_000L) { withActiveAppRoot { true } == true }
        return bound
    }

    private fun awaitServiceActive(timeoutMs: Long): PhoneAssistService? {
        var bound: PhoneAssistService? = null
        waitUntil(timeoutMs) {
            bound = PhoneAssistService.active
            bound != null
        }
        return bound
    }

    private fun restoreAccessibilitySettings() {
        if (!accessibilitySnapshotSaved) return
        val shouldRestore = accessibilitySettingsModified
        accessibilitySnapshotSaved = false
        accessibilitySettingsModified = false
        if (!shouldRestore) return
        val originalServicesEmpty = originalEnabledServices.isEmpty() || originalEnabledServices == "null"
        val originalEnabledEmpty = originalAccessibilityEnabled.isEmpty() || originalAccessibilityEnabled == "null"
        if (originalServicesEmpty) {
            runShell("settings delete secure enabled_accessibility_services")
        } else {
            runShell("settings put secure enabled_accessibility_services $originalEnabledServices")
        }
        if (originalEnabledEmpty) {
            runShell("settings delete secure accessibility_enabled")
        } else {
            runShell("settings put secure accessibility_enabled $originalAccessibilityEnabled")
        }
        var observedServices = ""
        var observedEnabled = ""
        val restored =
            waitUntil(2_000L) {
                observedServices = runShell("settings get secure enabled_accessibility_services").trim()
                observedEnabled = runShell("settings get secure accessibility_enabled").trim()
                val servicesOk =
                    if (originalServicesEmpty) {
                        observedServices.isEmpty() || observedServices == "null"
                    } else {
                        observedServices == originalEnabledServices
                    }
                val enabledOk =
                    if (originalEnabledEmpty) {
                        observedEnabled.isEmpty() || observedEnabled == "null"
                    } else {
                        observedEnabled == originalAccessibilityEnabled
                    }
                servicesOk && enabledOk
            }
        assertTrue(
            "Accessibility settings restore mismatch: services=$observedServices " +
                "(expected=$originalEnabledServices), enabled=$observedEnabled " +
                "(expected=$originalAccessibilityEnabled)",
            restored,
        )
    }

    private fun waitUntil(
        timeoutMs: Long,
        intervalMs: Long = 50L,
        condition: () -> Boolean,
    ): Boolean {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (SystemClock.uptimeMillis() < deadline) {
            if (condition()) return true
            Thread.sleep(intervalMs)
        }
        return condition()
    }

    private fun runShell(cmd: String): String {
        val auto = inst.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        val pfd = auto.executeShellCommand(cmd)
        return ParcelFileDescriptor.AutoCloseInputStream(pfd).bufferedReader().use { it.readText() }
    }

    companion object {
        private val DASHBOARD_ACCOUNT_FIELD: Field =
            DashboardSessions::class.java.getDeclaredField("account\$delegate").apply { isAccessible = true }
        private val OVERLAY_WINDOW_FIELD: Field =
            PhoneAssistOverlay::class.java.getDeclaredField("window").apply { isAccessible = true }
        private val OVERLAY_LOCALE_FIELD: Field =
            PhoneAssistOverlay::class.java.getDeclaredField("activeLocale").apply { isAccessible = true }
        private val SERVICE_TASK_FIELD: Field =
            PhoneAssistService::class.java.getDeclaredField("task\$delegate").apply { isAccessible = true }
        private val SERVICE_OVERLAY_FIELD: Field =
            PhoneAssistService::class.java.getDeclaredField("overlay").apply { isAccessible = true }
    }
}
