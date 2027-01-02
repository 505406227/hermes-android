package app.hermes.android

import android.app.Activity
import android.app.KeyguardManager
import android.app.UiAutomation
import android.content.ComponentName
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Color
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.text.InputFilter
import android.text.InputType
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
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
import java.util.UUID
import kotlin.math.roundToInt

/**
 * Zero-data, zero-network synthetic launcher target used exclusively by
 * [ReplyFillLiveServiceDeviceTest] to exercise live `ACTION_SET_TEXT` reply insertion through
 * [PhoneAssistService] without touching user or third-party applications.
 *
 * Registered after [LaunchReadinessSyntheticTargetActivity] in `app/src/androidTest/AndroidManifest.xml`
 * so `phoneAssistTargets(...).distinctBy { it.activityInfo.packageName }` continues resolving the
 * launch probe first for `app.hermes.android.debug.test`.
 */
class ReplyFillSyntheticTargetActivity : Activity() {
    private lateinit var normalField: EditText
    private lateinit var passwordField: EditText
    private lateinit var overflowField: EditText

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (intent?.getBooleanExtra(EXTRA_FINISH, false) == true) {
            finishAndRemoveTask()
            return
        }
        val root =
            LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.TOP
                setBackgroundColor(Color.WHITE)
                setPadding(dp(16), dp(72), dp(16), dp(24))
            }
        root.addView(
            TextView(this).apply {
                text = LABEL
                textSize = 18f
                setTextColor(Color.BLACK)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
                setPadding(0, 0, 0, dp(12))
            },
        )
        normalField =
            buildField(
                description = NORMAL_FIELD_DESC,
                fieldInputType = InputType.TYPE_CLASS_TEXT,
                fieldFilters = emptyArray(),
            )
        passwordField =
            buildField(
                description = PASSWORD_FIELD_DESC,
                fieldInputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD,
                fieldFilters = emptyArray(),
            )
        overflowField =
            buildField(
                description = OVERFLOW_FIELD_DESC,
                fieldInputType = InputType.TYPE_CLASS_TEXT,
                fieldFilters = arrayOf(InputFilter.LengthFilter(MAX_SHORT_LENGTH)),
            )
        addLabeledField(root, "Normal", normalField)
        addLabeledField(root, "Password", passwordField)
        addLabeledField(root, "Short (max $MAX_SHORT_LENGTH)", overflowField)
        setContentView(root)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.getBooleanExtra(EXTRA_FINISH, false)) {
            finishAndRemoveTask()
        }
    }

    fun resetFields(
        normal: String = "",
        password: String = "",
        overflow: String = "",
    ) {
        normalField.setText(normal)
        passwordField.setText(password)
        overflowField.setText(overflow)
    }

    fun focusNormal() {
        focusField(normalField)
    }

    fun focusPassword() {
        focusField(passwordField)
    }

    fun focusOverflow() {
        focusField(overflowField)
    }

    fun normalText(): String = normalField.text?.toString().orEmpty()

    fun passwordText(): String = passwordField.text?.toString().orEmpty()

    fun overflowText(): String = overflowField.text?.toString().orEmpty()

    private fun focusField(field: EditText) {
        field.requestFocus()
        field.setSelection(field.text?.length ?: 0)
    }

    private fun addLabeledField(
        parent: LinearLayout,
        title: String,
        field: EditText,
    ) {
        parent.addView(
            TextView(this).apply {
                text = title
                textSize = 14f
                setTextColor(Color.DKGRAY)
                setPadding(0, dp(8), 0, dp(2))
            },
        )
        parent.addView(
            field,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ),
        )
    }

    private fun buildField(
        description: String,
        fieldInputType: Int,
        fieldFilters: Array<InputFilter>,
    ): EditText =
        EditText(this).apply {
            contentDescription = description
            inputType = fieldInputType
            filters = fieldFilters
            isSaveEnabled = false
            isFocusable = true
            isFocusableInTouchMode = true
            isEnabled = true
            minimumHeight = dp(52)
            setTextColor(Color.BLACK)
            setBackgroundColor(Color.rgb(244, 244, 246))
            setPadding(dp(12), dp(10), dp(12), dp(10))
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
        }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).roundToInt()

    companion object {
        const val LABEL = "Hermes Reply Fill Probe"
        const val NORMAL_FIELD_DESC = "PH10 Normal Field"
        const val PASSWORD_FIELD_DESC = "PH10 Password Field"
        const val OVERFLOW_FIELD_DESC = "PH10 Short Field"
        const val MAX_SHORT_LENGTH = 8
        const val EXTRA_FINISH = "finish_reply_fill_probe"
    }
}

/**
 * Isolated API 34+ live [PhoneAssistService] verification for PH10 manual reply-fill invariants:
 * normal `ACTION_SET_TEXT` insertion, password refusal (`Private`), `maxLength` refusal (`TooLong`),
 * and pre-`beginInput` / pre-`applyTask` revocation refusal with clean overlay/task teardown.
 *
 * Note: Android instrumentation executes in the same UID/process as the target app even though
 * [ReplyFillSyntheticTargetActivity] is registered under the distinct `app.hermes.android.debug.test`
 * package. Third-party cross-process WebView and custom editor quirks therefore remain a real-device
 * smoke check.
 */
@LargeTest
@RunWith(AndroidJUnit4::class)
class ReplyFillLiveServiceDeviceTest {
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
            syntheticAccount = createSyntheticAccount()
            syntheticPrefs = syntheticAccount.storage.chatPreferences(targetCtx)
            assertTrue(PhoneAssistPolicy(enabled = true, read = false, fill = true).save(syntheticPrefs))

            val sessions = DashboardSessions.get(targetCtx)
            val stateField =
                DashboardSessions::class.java.getDeclaredField("account\$delegate").apply { isAccessible = true }

            @Suppress("UNCHECKED_CAST")
            val state = stateField.get(sessions) as MutableState<DashboardAccount?>
            accountState = state
            inst.runOnMainSync {
                previousAccount = state.value
                state.value = syntheticAccount
                service.finishSession()
            }

            assertNotEquals(
                "Synthetic target package must differ from target app package",
                targetCtx.packageName,
                syntheticPkg,
            )
            val component = ComponentName(syntheticPkg, ReplyFillSyntheticTargetActivity::class.java.name)
            val inLaunchers =
                phoneAssistLaunchers(service, allowSelfApp = false, allowSystemUi = false).any {
                    it.activityInfo.packageName == syntheticPkg && it.activityInfo.name == component.className
                }
            assertTrue("Expected $component to be visible in phoneAssistLaunchers", inLaunchers)
            target = PhoneAssistTarget(component, ReplyFillSyntheticTargetActivity.LABEL)
        } catch (t: Throwable) {
            tearDown()
            throw t
        }
    }

    @After
    fun tearDown() {
        try {
            val active = if (::service.isInitialized) service else PhoneAssistService.active
            if (active != null) {
                runCatching { inst.runOnMainSync { active.finishSession() } }
            }
            val state = accountState
            if (state != null) {
                runCatching { inst.runOnMainSync { state.value = previousAccount } }
                accountState = null
            }
            if (::syntheticPrefs.isInitialized && ::syntheticAccount.isInitialized) {
                runCatching { syntheticPrefs.edit().clear().commit() }
                runCatching { targetCtx.deleteSharedPreferences(syntheticAccount.storage.chatFile) }
            }
        } finally {
            restoreAccessibilitySettings()
        }
    }

    @Test
    fun normalFieldFilledViaLiveServiceOverlayAndActionSetText() {
        val reply = "PH10_LIVE_REPLY_OK"
        withSyntheticTarget { activity ->
            inst.runOnMainSync {
                activity.resetFields(normal = "", password = "", overflow = "")
                activity.focusNormal()
            }
            awaitFocusedField(
                description = ReplyFillSyntheticTargetActivity.NORMAL_FIELD_DESC,
            ) { node ->
                node.contentDescription?.toString() == ReplyFillSyntheticTargetActivity.NORMAL_FIELD_DESC &&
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
            assertEquals(reply, readOnMain { activity.normalText() })

            // Phase B: prove full live PhoneAssistService.begin -> updateTarget -> overlay button -> applyTask path.
            inst.runOnMainSync {
                activity.resetFields(normal = "", password = "", overflow = "")
                activity.focusNormal()
            }
            awaitFocusedField(
                description = ReplyFillSyntheticTargetActivity.NORMAL_FIELD_DESC,
            ) { node ->
                node.contentDescription?.toString() == ReplyFillSyntheticTargetActivity.NORMAL_FIELD_DESC &&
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

            assertEquals(reply, readOnMain { activity.normalText() })
            assertNull("Accepted fill must finish PhoneAssistService task", currentTask())
            assertNull("Accepted fill must remove PhoneAssistOverlay", currentOverlay())
        }
    }

    @Test
    fun passwordFieldRefusedAsPrivateAndUnchanged() {
        val initial = "keep-pw-1"
        val reply = "PH10_LIVE_REPLY_OK"
        withSyntheticTarget { activity ->
            inst.runOnMainSync {
                activity.resetFields(normal = "", password = initial, overflow = "")
                activity.focusPassword()
            }
            awaitFocusedField(
                description = ReplyFillSyntheticTargetActivity.PASSWORD_FIELD_DESC,
            ) { node ->
                node.contentDescription?.toString() == ReplyFillSyntheticTargetActivity.PASSWORD_FIELD_DESC &&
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
            assertEquals(initial, readOnMain { activity.passwordText() })

            // Phase B: live PhoneAssistService overlay fill keeps password unchanged and leaves task active.
            val source = createReplySource(reply = reply, serverId = 102L)
            var started = false
            inst.runOnMainSync { started = service.begin(target, reply, replySource = source) }
            assertTrue("PhoneAssistService.begin must succeed", started)
            val fillButton = awaitOverlayFillButton()
            inst.runOnMainSync { fillButton.performClick() }

            assertEquals(initial, readOnMain { activity.passwordText() })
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
        withSyntheticTarget { activity ->
            inst.runOnMainSync {
                activity.resetFields(normal = "", password = "", overflow = initial)
                activity.focusOverflow()
            }
            awaitFocusedField(
                description = ReplyFillSyntheticTargetActivity.OVERFLOW_FIELD_DESC,
            ) { node ->
                node.contentDescription?.toString() == ReplyFillSyntheticTargetActivity.OVERFLOW_FIELD_DESC &&
                    !node.sensitive() &&
                    node.maxTextLength == ReplyFillSyntheticTargetActivity.MAX_SHORT_LENGTH &&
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
            assertEquals(initial, readOnMain { activity.overflowText() })

            // Phase B: live PhoneAssistService overlay fill keeps short field unchanged and leaves task active.
            val source = createReplySource(reply = reply, serverId = 103L)
            var started = false
            inst.runOnMainSync { started = service.begin(target, reply, replySource = source) }
            assertTrue("PhoneAssistService.begin must succeed", started)
            val fillButton = awaitOverlayFillButton()
            inst.runOnMainSync { fillButton.performClick() }

            assertEquals(initial, readOnMain { activity.overflowText() })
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
        withSyntheticTarget { activity ->
            inst.runOnMainSync {
                activity.resetFields(normal = initial, password = "", overflow = "")
                activity.focusNormal()
            }
            awaitFocusedField(
                description = ReplyFillSyntheticTargetActivity.NORMAL_FIELD_DESC,
            ) { node ->
                node.contentDescription?.toString() == ReplyFillSyntheticTargetActivity.NORMAL_FIELD_DESC &&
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
            assertEquals(initial, readOnMain { activity.normalText() })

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
            assertEquals(initial, readOnMain { activity.normalText() })
            inst.waitForIdleSync()
            assertNull("Queued onRevoked callback must remain a clean no-op", currentTask())
            assertNull(currentOverlay())
            assertEquals(initial, readOnMain { activity.normalText() })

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
            assertEquals(initial, readOnMain { activity.normalText() })
        }
    }

    private fun withSyntheticTarget(block: (ReplyFillSyntheticTargetActivity) -> Unit) {
        val intent =
            Intent
                .makeMainActivity(target.component)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        val activity = inst.startActivitySync(intent) as ReplyFillSyntheticTargetActivity
        try {
            block(activity)
        } finally {
            runCatching { inst.runOnMainSync { service.finishSession() } }
            runCatching { inst.runOnMainSync { activity.finishAndRemoveTask() } }
            inst.waitForIdleSync()
        }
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
                    val windowField =
                        PhoneAssistOverlay::class.java.getDeclaredField("window").apply { isAccessible = true }
                    val localeField =
                        PhoneAssistOverlay::class.java.getDeclaredField("activeLocale").apply { isAccessible = true }
                    val overlayWindow = windowField.get(overlayObj) as? AssistOverlayWindow ?: return@runOnMainSync
                    if (!overlayWindow.attached) return@runOnMainSync
                    val locale = (localeField.get(overlayObj) as? HermesLocale) ?: resolveTakeoverLocale(service)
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
                val apps = layers.filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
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

    private fun currentTaskOnMain(): Any? {
        val field = PhoneAssistService::class.java.getDeclaredField("task\$delegate").apply { isAccessible = true }

        @Suppress("UNCHECKED_CAST")
        return (field.get(service) as MutableState<Any?>).value
    }

    private fun currentOverlay(): Any? = readOnMain { currentOverlayOnMain() }

    private fun currentOverlayOnMain(): Any? {
        val field = PhoneAssistService::class.java.getDeclaredField("overlay").apply { isAccessible = true }
        return field.get(service)
    }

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
            runShell("settings put secure enabled_accessibility_services ${shellQuote(targetServices)}")
            runShell("settings put secure accessibility_enabled 1")
        }

        if (awaitServiceActive(4_000L) != null) return requireNotNull(PhoneAssistService.active)

        accessibilitySettingsModified = true
        runShell("settings put secure enabled_accessibility_services ''")
        runShell("settings put secure accessibility_enabled 0")
        Thread.sleep(400L)
        runShell("settings put secure enabled_accessibility_services ${shellQuote(targetServices)}")
        runShell("settings put secure accessibility_enabled 1")

        val bound = awaitServiceActive(10_000L)
        if (bound == null) {
            val dump = runShell("dumpsys accessibility | head -n 40")
            Log.e(tag, "PhoneAssistService failed to bind. dumpsys=$dump")
            error("PhoneAssistService did not bind within 10s")
        }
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
        runCatching {
            if (originalEnabledServices == "null") {
                runShell("settings delete secure enabled_accessibility_services")
            } else {
                runShell("settings put secure enabled_accessibility_services ${shellQuote(originalEnabledServices)}")
            }
        }
        runCatching {
            if (originalAccessibilityEnabled == "null") {
                runShell("settings delete secure accessibility_enabled")
            } else {
                runShell("settings put secure accessibility_enabled ${shellQuote(originalAccessibilityEnabled)}")
            }
        }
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

    private fun shellQuote(value: String): String = "'${value.replace("'", "'\\''")}'"
}
