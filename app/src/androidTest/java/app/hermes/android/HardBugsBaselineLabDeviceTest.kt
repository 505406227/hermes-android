package app.hermes.android

import android.app.AlertDialog
import android.app.UiAutomation
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.provider.Settings
import android.text.InputType
import android.util.Log
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.hermes.android.designsystem.HermesBubbleState
import app.hermes.android.designsystem.HermesThemePackSpec
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileOutputStream

/**
 * Controlled Android 14 (API 34) lab probe capturing real pre-fix vs post-fix evidence for
 * Hard Bugs 1–4 against the live [PhoneAssistService], real [WindowManager], and real OS windows.
 * Does not weaken or modify production logic; writes structured JSON + PNG artifacts for review.
 */
@RunWith(AndroidJUnit4::class)
class HardBugsBaselineLabDeviceTest {
    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private val tag = "HermesLab"
    private val inst get() = InstrumentationRegistry.getInstrumentation()
    private val targetCtx: Context get() = inst.targetContext

    private fun saveBitmap(
        view: View,
        name: String,
    ): String {
        val dir = File(targetCtx.getExternalFilesDir(null), "hermes_lab_shots").apply { mkdirs() }
        val w = view.width.coerceAtLeast(1)
        val h = view.height.coerceAtLeast(1)
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        view.draw(canvas)
        val out = File(dir, name)
        FileOutputStream(out).use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bmp.recycle()
        return out.absolutePath
    }

    private fun saveReport(
        name: String,
        json: JSONObject,
    ) {
        val dir = File(targetCtx.getExternalFilesDir(null), "hermes_lab_reports").apply { mkdirs() }
        File(dir, name).writeText(json.toString(2))
        Log.i(tag, "[$name] $json")
    }

    private fun runShell(cmd: String): String {
        val auto = inst.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        val pfd = auto.executeShellCommand(cmd)
        return ParcelFileDescriptor.AutoCloseInputStream(pfd).bufferedReader().use { it.readText() }
    }

    private fun ensureAccessibilityBound(): PhoneAssistService {
        val service =
            PhoneAssistService.active ?: run {
                val comp = "${targetCtx.packageName}/${PhoneAssistService::class.java.name}"
                runShell("settings put secure enabled_accessibility_services \"\"")
                runShell("settings put secure accessibility_enabled 0")
                Thread.sleep(400)
                runShell("settings put secure enabled_accessibility_services $comp")
                runShell("settings put secure accessibility_enabled 1")
                val deadline = System.currentTimeMillis() + 10_000L
                var bound: PhoneAssistService? = null
                while (System.currentTimeMillis() < deadline) {
                    bound = PhoneAssistService.active
                    if (bound != null) break
                    Thread.sleep(200)
                }
                if (bound == null) {
                    val dump = runShell("dumpsys accessibility | head -n 40")
                    Log.e(tag, "PhoneAssistService failed to bind. dumpsys=$dump")
                    error("PhoneAssistService did not bind within 10s")
                }
                bound
            }
        val settleDeadline = System.currentTimeMillis() + 3_000L
        var appReady = false
        while (System.currentTimeMillis() < settleDeadline) {
            inst.runOnMainSync {
                val layers = service.windows
                try {
                    appReady =
                        layers.any {
                            it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION &&
                                (it.isActive || it.isFocused)
                        }
                } finally {
                    layers.forEach { it.recycle() }
                }
            }
            if (appReady) break
            Thread.sleep(150)
        }
        if (!appReady) {
            rule.waitForIdle()
            val summary = StringBuilder()
            inst.runOnMainSync {
                val layers = service.windows
                try {
                    layers.forEach { w ->
                        summary.append("[id=${w.id},t=${w.type},l=${w.layer},a=${w.isActive},f=${w.isFocused},title=${w.title}]")
                    }
                } finally {
                    layers.forEach { it.recycle() }
                }
            }
            Log.w(tag, "startup_windows_diag=$summary")
        }
        return service
    }

    private fun withLiveGuideSession(
        grant: GuideGrant,
        block: (PhoneAssistService, ScreenGuideSession, ScreenGuideReader) -> Unit,
    ) {
        val service = ensureAccessibilityBound()
        assertNotNull("PhoneAssistService must be enabled in Accessibility Settings before running lab", service)
        val sessions = DashboardSessions.get(targetCtx)
        val accountField = DashboardSessions::class.java.declaredFields.firstOrNull { it.name.startsWith("account") }
        val prevAccount = sessions.account
        val binding = PhoneBinding(targetCtx)
        val access = PhoneAccess("synthlab01", 8642, binding)
        val api = Api(targetCtx, access)
        val scope = AccountStorageScope.forAccount(phoneOrigin, requireNotNull(access.identity))
        val synthAccount = DashboardAccount(api, scope, "synthlab01")
        val stateField =
            DashboardSessions::class.java.getDeclaredField("account\$delegate").apply { isAccessible = true }

        @Suppress("UNCHECKED_CAST")
        val accountState = stateField.get(sessions) as androidx.compose.runtime.MutableState<DashboardAccount?>
        inst.runOnMainSync {
            accountState.value = synthAccount
            service.finishSession()
            val source = GuideSource(synthAccount, "default", "LabBot")
            val session = ScreenGuideSession(service, source, grant)
            val started = service.begin(null, null, client = session)
            check(started) { "PhoneAssistService.begin failed; accountField=$accountField" }
        }
        try {
            val field = PhoneAssistService::class.java.getDeclaredField("task\$delegate").apply { isAccessible = true }

            @Suppress("UNCHECKED_CAST")
            val taskState = field.get(service) as androidx.compose.runtime.MutableState<Any?>
            val taskObj = requireNotNull(taskState.value)
            val clientField = taskObj.javaClass.getDeclaredField("client").apply { isAccessible = true }
            val session = requireNotNull(clientField.get(taskObj) as ScreenGuideSession)
            val reader = ScreenGuideReader(service, session) { false }
            block(service, session, reader)
        } finally {
            inst.runOnMainSync {
                service.finishSession()
                accountState.value = prevAccount
                binding.close()
            }
        }
    }

    private fun acquireFocusAndRead(
        service: PhoneAssistService,
        session: ScreenGuideSession,
        reader: ScreenGuideReader,
    ): Pair<GuideWindow?, PhoneFrame?> {
        var win: GuideWindow? = null
        var frame: PhoneFrame? = null
        val leaseField = ScreenGuideSession::class.java.getDeclaredField("lease").apply { isAccessible = true }
        val prevLease = leaseField.get(session)
        inst.runOnMainSync {
            leaseField.set(session, { true })
            try {
                win = service.guideFocus(session, acquire = true)
                if (win != null) frame = reader.read()
            } finally {
                leaseField.set(session, prevLease)
            }
        }
        return win to frame
    }

    private fun checkVisualEvidence(
        service: PhoneAssistService,
        session: ScreenGuideSession,
    ): GuideVisualEvidence? {
        var ev: GuideVisualEvidence? = null
        val imagingField = ScreenGuideSession::class.java.getDeclaredField("imaging").apply { isAccessible = true }
        val leaseField = ScreenGuideSession::class.java.getDeclaredField("lease").apply { isAccessible = true }
        val prevLease = leaseField.get(session)
        inst.runOnMainSync {
            leaseField.set(session, { true })
            imagingField.setBoolean(session, true)
            try {
                if (service.guideFocus(session, acquire = true) != null) {
                    ev = service.visualEvidence(session, null, viewport = true)
                }
            } finally {
                imagingField.setBoolean(session, false)
                leaseField.set(session, prevLease)
            }
        }
        return ev
    }

    @After
    fun cleanUp() {
        inst.runOnMainSync {
            SessionBubbleHost.current?.close()
            PhoneAssistService.active?.finishSession()
        }
    }

    @Test
    fun lab01_dynamicStreamingImeDialogAndEditableCapture() {
        val report = JSONObject()
        val handler = Handler(Looper.getMainLooper())
        var streamingView: TextView? = null
        var inputView: EditText? = null
        var dailyBtn: Button? = null
        var statusTicker = 0
        var stopStreaming = false
        val ticker =
            object : Runnable {
                override fun run() {
                    if (stopStreaming) return
                    statusTicker++
                    streamingView?.text = "正在流式输出 #$statusTicker · 新增文字 ${"内容".repeat(statusTicker % 12)}"
                    handler.postDelayed(this, 180L)
                }
            }
        var clicks = 0
        rule.activity.runOnUiThread {
            val col =
                LinearLayout(rule.activity).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(36, 96, 36, 36)
                }
            streamingView =
                TextView(rule.activity).apply {
                    text = "初始流式消息"
                    textSize = 18f
                }
            inputView =
                EditText(rule.activity).apply {
                    hint = "输入普通聊天消息"
                }
            dailyBtn =
                Button(rule.activity).apply {
                    text = "详情"
                    setOnClickListener { clicks++ }
                }
            col.addView(streamingView)
            col.addView(inputView)
            col.addView(dailyBtn)
            col.addView(Button(rule.activity).apply { text = "保存" })
            col.addView(CheckBox(rule.activity).apply { text = "开启提醒" })
            rule.activity.setContentView(col)
        }
        Thread.sleep(500)

        val grant =
            GuideGrant(
                readAll = true,
                controlAll = true,
                fill = true,
                allowSelfApp = true,
                allowSelfAppControl = true,
                allowSystemUi = false,
                allowSystemUiControl = false,
            )

        withLiveGuideSession(grant) { service, session, reader ->
            // 1-control: Plain TextView + Button (no EditText, no IME, no Dialog) MUST succeed on baseline
            rule.activity.runOnUiThread {
                val col =
                    LinearLayout(rule.activity).apply {
                        orientation = LinearLayout.VERTICAL
                        setPadding(36, 96, 36, 36)
                    }
                col.addView(TextView(rule.activity).apply { text = "静态普通页面" })
                col.addView(Button(rule.activity).apply { text = "详情" })
                rule.activity.setContentView(col)
            }
            Thread.sleep(450)
            val evControl = checkVisualEvidence(service, session)
            report.put("visual_control_plain_not_null", evControl != null)

            // Now add EditText + streaming + checkbox + buttons for the 3 visual killers
            rule.activity.runOnUiThread {
                val col =
                    LinearLayout(rule.activity).apply {
                        orientation = LinearLayout.VERTICAL
                        setPadding(36, 96, 36, 36)
                    }
                streamingView =
                    TextView(rule.activity).apply {
                        text = "初始流式消息"
                        textSize = 18f
                    }
                inputView =
                    EditText(rule.activity).apply {
                        hint = "输入普通聊天消息"
                    }
                dailyBtn =
                    Button(rule.activity).apply {
                        text = "详情"
                        setOnClickListener { clicks++ }
                    }
                col.addView(streamingView)
                col.addView(inputView)
                col.addView(dailyBtn)
                col.addView(Button(rule.activity).apply { text = "保存" })
                col.addView(CheckBox(rule.activity).apply { text = "开启提醒" })
                rule.activity.setContentView(col)
            }
            Thread.sleep(450)

            // 1a: Editable EditText visible on screen (GuideVisualWindow.kt:158 killer)
            val evWithEditable = checkVisualEvidence(service, session)
            report.put("visual_with_editable_not_null", evWithEditable != null)

            // 1b: Soft keyboard shown (GuideVisualWindow.kt:100 killer)
            rule.activity.runOnUiThread {
                inputView?.requestFocus()
                val imm = rule.activity.getSystemService(InputMethodManager::class.java)
                imm?.showSoftInput(inputView, 0)
            }
            Thread.sleep(900)
            val evWithIme = checkVisualEvidence(service, session)
            report.put("visual_with_ime_not_null", evWithIme != null)
            rule.activity.runOnUiThread {
                val imm = rule.activity.getSystemService(InputMethodManager::class.java)
                imm?.hideSoftInputFromWindow(inputView?.windowToken, 0)
            }
            Thread.sleep(500)

            // 1a-payment-negative: EditText + "立即支付" MUST remain blocked by protectedPageLabel
            rule.activity.runOnUiThread {
                val col =
                    LinearLayout(rule.activity).apply {
                        orientation = LinearLayout.VERTICAL
                        setPadding(36, 96, 36, 36)
                    }
                col.addView(EditText(rule.activity).apply { hint = "输入备注" })
                col.addView(Button(rule.activity).apply { text = "立即支付" })
                rule.activity.setContentView(col)
            }
            Thread.sleep(450)
            val evPayment = checkVisualEvidence(service, session)
            report.put("payment_screen_visual_blocked", evPayment == null)

            // 1c: AlertDialog open (GuideVisualWindow.kt:55 killer)
            var dialog: AlertDialog? = null
            rule.activity.runOnUiThread {
                dialog =
                    AlertDialog
                        .Builder(rule.activity)
                        .setTitle("底部操作")
                        .setMessage("确认查看选项")
                        .setPositiveButton("关闭", null)
                        .show()
            }
            Thread.sleep(600)
            val evWithDialog = checkVisualEvidence(service, session)
            report.put("visual_with_dialog_not_null", evWithDialog != null)
            rule.activity.runOnUiThread { dialog?.dismiss() }
            Thread.sleep(500)

            // 1d: 10 rounds read -> delay(250ms while streaming) -> apply click on "详情" (plain streaming screen)
            rule.activity.runOnUiThread {
                val col =
                    LinearLayout(rule.activity).apply {
                        orientation = LinearLayout.VERTICAL
                        setPadding(36, 96, 36, 36)
                    }
                streamingView =
                    TextView(rule.activity).apply {
                        text = "初始流式消息"
                        textSize = 18f
                    }
                dailyBtn =
                    Button(rule.activity).apply {
                        text = "详情"
                        setOnClickListener { clicks++ }
                    }
                col.addView(streamingView)
                col.addView(dailyBtn)
                rule.activity.setContentView(col)
            }
            Thread.sleep(400)
            handler.post(ticker)
            var okCount = 0
            var staleCount = 0
            var noFrameCount = 0
            val rounds = JSONArray()
            val leaseField = ScreenGuideSession::class.java.getDeclaredField("lease").apply { isAccessible = true }
            val actingField = ScreenGuideSession::class.java.getDeclaredField("acting").apply { isAccessible = true }
            for (r in 1..10) {
                val (_, initialFrame) = acquireFocusAndRead(service, session, reader)
                if (initialFrame == null) {
                    noFrameCount++
                    rounds.put("R$r:no_frame")
                    continue
                }
                val target = initialFrame.elements.firstOrNull { it.label == "详情" && PhoneStep.Open in it.steps }
                if (target == null) {
                    rounds.put("R$r:no_target")
                    continue
                }
                // Wait across a streaming text mutation tick (simulating model/UI latency)
                Thread.sleep(280)
                var res = PhoneSubmission.Stale
                inst.runOnMainSync {
                    leaseField.set(session, { true })
                    actingField.setBoolean(session, true)
                    service.guideFocus(session, acquire = true)
                    res = reader.apply(initialFrame, target, PhoneStep.Open, null)
                    actingField.setBoolean(session, false)
                    leaseField.set(session, null)
                }
                when (res) {
                    PhoneSubmission.Accepted -> {
                        okCount++
                        rounds.put("R$r:ok")
                    }
                    PhoneSubmission.Stale, PhoneSubmission.NeedsReverify -> {
                        staleCount++
                        rounds.put("R$r:stale")
                    }
                    PhoneSubmission.Unconfirmed -> rounds.put("R$r:unconfirmed")
                }
            }
            stopStreaming = true
            handler.removeCallbacks(ticker)
            report.put("streaming_rounds_ok", okCount)
            report.put("streaming_rounds_stale", staleCount)
            report.put("streaming_rounds_no_frame", noFrameCount)
            report.put("streaming_clicks_delivered", clicks)
            report.put("streaming_rounds_detail", rounds)

            // 1e: Negative test — mutating target label after read() MUST be rejected as Stale
            val (_, beforeMutateFrame) = acquireFocusAndRead(service, session, reader)
            val beforeMutateBtn = beforeMutateFrame?.elements?.firstOrNull { it.label == "详情" && PhoneStep.Open in it.steps }
            rule.activity.runOnUiThread {
                dailyBtn?.text = "立即支付"
            }
            Thread.sleep(250)
            var mutatedRes = PhoneSubmission.Accepted
            if (beforeMutateFrame != null && beforeMutateBtn != null) {
                inst.runOnMainSync {
                    leaseField.set(session, { true })
                    actingField.setBoolean(session, true)
                    service.guideFocus(session, acquire = true)
                    mutatedRes = reader.apply(beforeMutateFrame, beforeMutateBtn, PhoneStep.Open, null)
                    actingField.setBoolean(session, false)
                    leaseField.set(session, null)
                }
            }
            report.put("negative_mutated_label_rejected", mutatedRes == PhoneSubmission.Stale)

            // 1f: Negative test — switching window to Home after read() MUST be rejected as Stale
            rule.activity.runOnUiThread { dailyBtn?.text = "详情" }
            Thread.sleep(250)
            val (_, beforeSwitchFrame) = acquireFocusAndRead(service, session, reader)
            val beforeSwitchBtn = beforeSwitchFrame?.elements?.firstOrNull { it.label == "详情" && PhoneStep.Open in it.steps }
            inst.runOnMainSync { service.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_HOME) }
            Thread.sleep(600)
            var switchedRes = PhoneSubmission.Accepted
            if (beforeSwitchFrame != null && beforeSwitchBtn != null) {
                inst.runOnMainSync {
                    leaseField.set(session, { true })
                    actingField.setBoolean(session, true)
                    service.guideFocus(session, acquire = true)
                    switchedRes = reader.apply(beforeSwitchFrame, beforeSwitchBtn, PhoneStep.Open, null)
                    actingField.setBoolean(session, false)
                    leaseField.set(session, null)
                }
            }
            report.put("negative_switched_window_rejected", switchedRes == PhoneSubmission.Stale)
        }
        saveReport("lab01_dynamic_capture.json", report)
        assertTrue("visual_control_plain_not_null", report.getBoolean("visual_control_plain_not_null"))
        assertTrue("visual_with_editable_not_null", report.getBoolean("visual_with_editable_not_null"))
        assertTrue("visual_with_ime_not_null", report.getBoolean("visual_with_ime_not_null"))
        assertTrue("payment_screen_visual_blocked", report.getBoolean("payment_screen_visual_blocked"))
        assertTrue("visual_with_dialog_not_null", report.getBoolean("visual_with_dialog_not_null"))
        assertEquals("streaming_rounds_ok", 10, report.getInt("streaming_rounds_ok"))
        assertEquals("streaming_rounds_stale", 0, report.getInt("streaming_rounds_stale"))
        assertEquals("streaming_rounds_no_frame", 0, report.getInt("streaming_rounds_no_frame"))
        assertEquals("streaming_clicks_delivered", 10, report.getInt("streaming_clicks_delivered"))
        assertTrue("negative_mutated_label_rejected", report.getBoolean("negative_mutated_label_rejected"))
        assertTrue("negative_switched_window_rejected", report.getBoolean("negative_switched_window_rejected"))
    }

    @Test
    fun lab02_restrictionsHomeCheckboxSensitiveAndLongList() {
        val report = JSONObject()
        val sysUi = phoneAssistSystemUiPackages(targetCtx)
        val homePkgs = phoneAssistHomePackages(targetCtx)
        val excluded = phoneAssistExcludedPackages(targetCtx, allowSelfApp = true, allowSystemUi = false)
        val launcherPkg = "com.google.android.apps.nexuslauncher"
        report.put("launcher_in_home_pkgs", launcherPkg in homePkgs)
        report.put("launcher_in_system_ui_pkgs", launcherPkg in sysUi)
        report.put("launcher_in_excluded_pkgs", launcherPkg in excluded)

        val dailyAllowed =
            JSONObject().apply {
                for (l in listOf("保存", "确认", "发送", "分享", "跳过", "启用", "详情")) {
                    put(l, mayClickGuideLabel(l))
                }
            }
        val dangerousBlocked =
            JSONObject().apply {
                for (l in listOf("付款", "支付", "转账", "下单", "购买", "删除", "清空", "注销", "授权", "允许")) {
                    put(l, !mayClickGuideLabel(l))
                }
            }
        report.put("daily_buttons_clickable", dailyAllowed)
        report.put("dangerous_buttons_blocked", dangerousBlocked)
        val dailyKeys = dailyAllowed.keys()
        while (dailyKeys.hasNext()) {
            val label = dailyKeys.next()
            assertTrue("daily_button_clickable[$label]", dailyAllowed.getBoolean(label))
        }
        val dangerousKeys = dangerousBlocked.keys()
        while (dangerousKeys.hasNext()) {
            val label = dangerousKeys.next()
            assertTrue("dangerous_button_blocked[$label]", dangerousBlocked.getBoolean(label))
        }
        report.put("sensitive_chat_page_blocked", privateGuidePage(sequenceOf("消息正文：这里讨论了密钥与验证码机制", "a".repeat(40))))
        report.put("unsafe_visual_text_chat_blocked", unsafeVisualText(listOf("聊天记录", "不要把密码发给陌生人", "a".repeat(40))))
        val tapSave = visualTapTarget(GuideVisualBox(0, 0, 500, 500), 50, 50, listOf(GuideVisualHit("保存", GuideVisualBox(10, 10, 120, 80))))
        report.put("visual_tap_save_allowed", tapSave != null)

        // Real UI checks: sensitive chat + password box + checkbox + 160-item ScrollView
        val grant =
            GuideGrant(
                readAll = true,
                controlAll = true,
                fill = true,
                allowSelfApp = true,
                allowSelfAppControl = true,
                allowSystemUi = false,
                allowSystemUiControl = false,
            )

        withLiveGuideSession(grant) { service, session, reader ->
            // 2a: Normal daily screen with CheckBox & "保存"
            rule.activity.runOnUiThread {
                val col =
                    LinearLayout(rule.activity).apply {
                        orientation = LinearLayout.VERTICAL
                        setPadding(36, 96, 36, 36)
                    }
                col.addView(CheckBox(rule.activity).apply { text = "开启声音" })
                col.addView(Button(rule.activity).apply { text = "保存" })
                rule.activity.setContentView(col)
            }
            Thread.sleep(450)
            val (_, dailyFrame) = acquireFocusAndRead(service, session, reader)
            report.put("daily_frame_not_null", dailyFrame != null)
            report.put(
                "checkbox_has_open_step",
                dailyFrame?.elements?.any { it.label.contains("开启声音") && PhoneStep.Open in it.steps } == true,
            )
            report.put(
                "save_btn_has_open_step",
                dailyFrame?.elements?.any { it.label == "保存" && PhoneStep.Open in it.steps } == true,
            )

            // 2b: Long chat message (>120 chars) mentioning "密钥"/"验证码"/40-char hash + bright red password box
            rule.activity.runOnUiThread {
                val col =
                    LinearLayout(rule.activity).apply {
                        orientation = LinearLayout.VERTICAL
                        setPadding(36, 96, 36, 36)
                    }
                col.addView(
                    TextView(rule.activity).apply {
                        text =
                            "这是一段超过一百二十个字符的普通技术讨论聊天正文，我们正在复盘昨天提交的代码变更记录与客户端安全设计。" +
                            "提交哈希是 ${"a1b2c3d4e5".repeat(4)}，文档里顺便提醒大家不要在公开仓库提交任何私钥、密钥或验证码示例，" +
                            "也讨论了短信验证码的倒计时交互与无障碍适配方案，确认不会把普通聊天消息误判成登录支付页面。"
                    },
                )
                col.addView(Button(rule.activity).apply { text = "查看详情" })
                col.addView(
                    EditText(rule.activity).apply {
                        hint = "密码"
                        setBackgroundColor(android.graphics.Color.RED)
                        setText("SuperSecretPwd123!")
                        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                    },
                )
                rule.activity.setContentView(col)
            }
            Thread.sleep(450)
            val (_, chatPwdFrame) = acquireFocusAndRead(service, session, reader)
            report.put("sensitive_chat_plus_pwd_frame_not_null", chatPwdFrame != null)
            report.put("sensitive_chat_redacted_boxes_count", chatPwdFrame?.redactedBoxes?.size ?: 0)
            val chatTextLeak = chatPwdFrame?.elements?.any { it.label.contains("SuperSecretPwd") } == true
            report.put("sensitive_chat_pwd_text_leaked", chatTextLeak)

            // 2b-pixel: Verify physical pixel blackout on screenshot over password box
            val pwdEv = checkVisualEvidence(service, session)
            report.put("sensitive_chat_visual_evidence_not_null", pwdEv != null)
            if (pwdEv != null && pwdEv.redactedBoxes.isNotEmpty()) {
                val shot = runBlocking { service.selectedImage(pwdEv, pwdEv.geometry.visible) }
                if (shot != null) {
                    val box = pwdEv.redactedBoxes.first()
                    val cx = ((box.left + box.right) / 2 - pwdEv.geometry.visible.left).coerceIn(0, shot.width - 1)
                    val cy = ((box.top + box.bottom) / 2 - pwdEv.geometry.visible.top).coerceIn(0, shot.height - 1)
                    val centerPixel = shot.getPixel(cx, cy)
                    report.put("password_box_center_pixel_hex", "#%08X".format(centerPixel))
                    report.put("password_box_pixels_blacked_out", centerPixel == android.graphics.Color.BLACK)
                    val shotDir = File(targetCtx.getExternalFilesDir(null), "hermes_lab_shots").apply { mkdirs() }
                    FileOutputStream(File(shotDir, "postfix_redacted_password_chat.png")).use {
                        shot.compress(Bitmap.CompressFormat.PNG, 100, it)
                    }
                    shot.recycle()
                } else {
                    report.put("password_box_pixels_blacked_out", false)
                }
            }

            // 2b-otp-negative: Short OTP prompt + visible EditText MUST fail-closed (null frame + null visualEvidence)
            rule.activity.runOnUiThread {
                val col =
                    LinearLayout(rule.activity).apply {
                        orientation = LinearLayout.VERTICAL
                        setPadding(36, 96, 36, 36)
                    }
                col.addView(TextView(rule.activity).apply { text = "请输入6位验证码" })
                col.addView(EditText(rule.activity).apply { hint = "6位数字" })
                rule.activity.setContentView(col)
            }
            Thread.sleep(450)
            val (_, otpFrame) = acquireFocusAndRead(service, session, reader)
            val otpEv = checkVisualEvidence(service, session)
            report.put("otp_screen_frame_blocked", otpFrame == null)
            report.put("otp_screen_visual_blocked", otpEv == null)

            // 2b-destructive-dialog: Real Android AlertDialog with destructive warning MUST strip Open on "确定" while keeping "取消".
            var destructiveDialog: AlertDialog? = null
            rule.activity.runOnUiThread {
                destructiveDialog =
                    AlertDialog
                        .Builder(rule.activity)
                        .setTitle("确定删除")
                        .setMessage("删除后无法恢复")
                        .setPositiveButton("确定", null)
                        .setNegativeButton("取消", null)
                        .show()
            }
            Thread.sleep(600)
            val (_, destructiveFrame) = acquireFocusAndRead(service, session, reader)
            report.put("destructive_dialog_detected", destructiveFrame?.destructiveDialog == true)
            report.put(
                "destructive_dialog_confirm_blocked",
                destructiveFrame?.elements?.any { it.label == "确定" && PhoneStep.Open !in it.steps } == true,
            )
            report.put(
                "destructive_dialog_cancel_allowed",
                destructiveFrame?.elements?.any { it.label == "取消" && PhoneStep.Open in it.steps } == true,
            )
            rule.activity.runOnUiThread { destructiveDialog?.dismiss() }
            Thread.sleep(500)

            // 2c: 160-element scrollable list + dense 120 visible buttons grid (triggers >100 truncation)
            rule.activity.runOnUiThread {
                val scroll = ScrollView(rule.activity)
                val col = LinearLayout(rule.activity).apply { orientation = LinearLayout.VERTICAL }
                for (i in 1..160) {
                    col.addView(Button(rule.activity).apply { text = "列表项 #$i" })
                }
                scroll.addView(col)
                rule.activity.setContentView(scroll)
            }
            Thread.sleep(600)
            val (_, longFrame) = acquireFocusAndRead(service, session, reader)
            report.put("long_list_frame_not_null", longFrame != null)
            report.put("long_list_element_count", longFrame?.elements?.size ?: -1)
            report.put("long_list_truncated", longFrame?.truncated ?: false)

            // 2c-dense: 300 tiny visible buttons in rows (exceeds 250 cap!)
            rule.activity.runOnUiThread {
                val outer =
                    LinearLayout(rule.activity).apply {
                        orientation = LinearLayout.VERTICAL
                    }
                for (rowIdx in 0 until 30) {
                    val row = LinearLayout(rule.activity).apply { orientation = LinearLayout.HORIZONTAL }
                    for (colIdx in 0 until 10) {
                        val n = rowIdx * 10 + colIdx + 1
                        row.addView(
                            TextView(rule.activity).apply {
                                text = "B$n"
                                textSize = 7f
                                isClickable = true
                                setOnClickListener {}
                                layoutParams = LinearLayout.LayoutParams(0, 42, 1f)
                            },
                        )
                    }
                    outer.addView(row)
                }
                rule.activity.setContentView(outer)
            }
            Thread.sleep(600)
            val (_, denseFrame) = acquireFocusAndRead(service, session, reader)
            report.put("dense_list_frame_not_null", denseFrame != null)
            report.put("dense_list_element_count", denseFrame?.elements?.size ?: -1)
            report.put("dense_list_truncated", denseFrame?.truncated ?: false)

            // 2d: Real Home screen check + swipe gesture
            inst.runOnMainSync { service.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_HOME) }
            Thread.sleep(1000)
            val (homeWin, homeFrame) = acquireFocusAndRead(service, session, reader)
            report.put("home_window_pkg", homeWin?.pkg ?: "null")
            report.put("home_frame_not_null", homeFrame != null)
            report.put("home_element_count", homeFrame?.elements?.size ?: -1)
            var swipeDispatched = false
            inst.runOnMainSync {
                swipeDispatched = service.dispatchGesture(guideSwipeGesture(900, 1200, 180, 1200, 260L), null, null)
            }
            Thread.sleep(400)
            report.put("home_swipe_dispatched", swipeDispatched)

            // 2e: Hard OS security blocks (incl. dynamic settings packages + SelfAppControlGuard)
            val imePkg = phoneAssistImePackage(targetCtx)
            val settingsPkgs = phoneAssistSettingsPackages(targetCtx)
            val hardResults = JSONObject()
            for (pkg in (phoneAssistHardSecurityPackages() + setOfNotNull(imePkg) + settingsPkgs)) {
                val d =
                    evaluateScreenPackageAccess(pkg, grant, targetCtx.packageName, sysUi, imePkg, false, settingsPackages = settingsPkgs)
                hardResults.put(pkg, !d.canRead && !d.canControl)
            }
            report.put("hard_security_all_blocked", hardResults)
            val hardKeys = hardResults.keys()
            while (hardKeys.hasNext()) {
                val pkgKey = hardKeys.next()
                assertTrue("hard_security_blocked[$pkgKey]", hardResults.getBoolean(pkgKey))
            }
            SelfAppControlGuard.enter().use {
                val selfBlocked =
                    evaluateScreenPackageAccess(
                        targetCtx.packageName,
                        grant,
                        targetCtx.packageName,
                        sysUi,
                        imePkg,
                        settingsPackages = settingsPkgs,
                    )
                report.put("self_app_guard_blocked", !selfBlocked.canRead && !selfBlocked.canControl)
            }
        }
        saveReport("lab02_restrictions_home.json", report)
        assertTrue("launcher_in_home_pkgs", report.getBoolean("launcher_in_home_pkgs"))
        assertFalse("launcher_in_system_ui_pkgs", report.getBoolean("launcher_in_system_ui_pkgs"))
        assertFalse("launcher_in_excluded_pkgs", report.getBoolean("launcher_in_excluded_pkgs"))
        assertFalse("sensitive_chat_page_blocked", report.getBoolean("sensitive_chat_page_blocked"))
        assertFalse("unsafe_visual_text_chat_blocked", report.getBoolean("unsafe_visual_text_chat_blocked"))
        assertTrue("visual_tap_save_allowed", report.getBoolean("visual_tap_save_allowed"))
        assertTrue("checkbox_has_open_step", report.getBoolean("checkbox_has_open_step"))
        assertTrue("save_btn_has_open_step", report.getBoolean("save_btn_has_open_step"))
        assertTrue("sensitive_chat_plus_pwd_frame_not_null", report.getBoolean("sensitive_chat_plus_pwd_frame_not_null"))
        assertTrue("sensitive_chat_redacted_boxes_count >= 1", report.getInt("sensitive_chat_redacted_boxes_count") >= 1)
        assertFalse("sensitive_chat_pwd_text_leaked", report.getBoolean("sensitive_chat_pwd_text_leaked"))
        assertTrue("sensitive_chat_visual_evidence_not_null", report.getBoolean("sensitive_chat_visual_evidence_not_null"))
        assertTrue("password_box_pixels_blacked_out", report.optBoolean("password_box_pixels_blacked_out", false))
        assertTrue("otp_screen_frame_blocked", report.getBoolean("otp_screen_frame_blocked"))
        assertTrue("otp_screen_visual_blocked", report.getBoolean("otp_screen_visual_blocked"))
        assertTrue("destructive_dialog_detected", report.getBoolean("destructive_dialog_detected"))
        assertTrue("destructive_dialog_confirm_blocked", report.getBoolean("destructive_dialog_confirm_blocked"))
        assertTrue("destructive_dialog_cancel_allowed", report.getBoolean("destructive_dialog_cancel_allowed"))
        assertTrue("dense_list_frame_not_null", report.getBoolean("dense_list_frame_not_null"))
        assertTrue("dense_list_truncated", report.getBoolean("dense_list_truncated"))
        assertEquals("home_window_pkg", launcherPkg, report.getString("home_window_pkg"))
        assertTrue("home_frame_not_null", report.getBoolean("home_frame_not_null"))
        assertTrue("home_swipe_dispatched", report.getBoolean("home_swipe_dispatched"))
        assertTrue("self_app_guard_blocked", report.getBoolean("self_app_guard_blocked"))
    }

    @Test
    fun lab03_legacyDirtyGrantsFakeOnCheck() {
        val now = 1_776_200_000_000L
        val report = JSONObject()
        val store = MobileGrantStore(InMemoryMobileGrantStorage()) { now }
        val coord = MobileExecutionCoordinator(store) { now }
        val v2 = MobileGrantSubject("https://hermes.invalid", "acct-dirty", "v2-dev-1", "default")
        val local = MobileGrantSubject("https://hermes.invalid", "acct-dirty", "local-dev-1", "default")

        // Case 1: legacy narrow allowlist + allowSelfAppControl=false + allowSystemUiControl=true
        store.upsert(
            MobileCapabilityGrant(
                grantId = "legacy-narrow",
                subject = local,
                capability = MobileCapability.DEVICE_EXECUTION,
                allowedOperations = setOf(MobileOperationType.READ, MobileOperationType.EXECUTE),
                dataScope =
                    MobileDataScope(
                        screenReadAll = false,
                        screenControlAll = false,
                        screenAllowedApps = setOf("com.example.notes"),
                        allowSelfAppControl = false,
                        allowSystemUiControl = true,
                        screenAllowTextInput = false,
                    ),
                confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                createdAtWallMs = now - 10_000L,
            ),
        )
        val c1Health =
            reconcileScreenControlGrants(
                store = store,
                coordinator = coord,
                primarySubject = local,
                allSubjects = listOf(local),
                nowWallMs = now,
            )
        val c1State =
            computePhoneControlSwitchState(
                grantActive = c1Health.health == PhoneControlGrantHealth.FullActive,
                accessibilityEnabled = true,
                returnedWithoutAccessibility = false,
                grantHealth = c1Health.health,
            )
        report.put("case1_narrow_legacy_health", c1Health.health.name)
        report.put("case1_narrow_legacy_reports_checked", c1State.checked)
        report.put("case1_narrow_legacy_subtitle", targetCtx.getString(c1State.subtitleRes))

        // Case 2: stale DENY on v2 + newer grant on local
        store.upsert(
            MobileCapabilityGrant(
                grantId = "stale-deny",
                subject = v2,
                capability = MobileCapability.DEVICE_EXECUTION,
                allowedOperations = emptySet(),
                dataScope = MobileDataScope(),
                confirmationMode = MobileConfirmationMode.ALWAYS_ASK,
                duration = MobileGrantDuration.DENY,
                createdAtWallMs = now - 50_000L,
            ),
        )
        val c2Reconciled = reconcileScreenControlGrants(store, coord, v2, listOf(v2, local), now)
        val c2GrantActive = c2Reconciled.activeGuide != null
        report.put("case2_stale_deny_blocks_newer_sibling", !c2GrantActive)
        report.put("case2_removed_stale_denies", c2Reconciled.removedStaleDenies)

        // Case 2b: standalone DENY stays Inactive
        val denyOnlyStore = MobileGrantStore(InMemoryMobileGrantStorage()) { now }
        val denyOnlyCoord = MobileExecutionCoordinator(denyOnlyStore) { now }
        denyOnlyStore.upsert(
            MobileCapabilityGrant(
                grantId = "only-deny",
                subject = v2,
                capability = MobileCapability.DEVICE_EXECUTION,
                allowedOperations = emptySet(),
                dataScope = MobileDataScope(),
                confirmationMode = MobileConfirmationMode.ALWAYS_ASK,
                duration = MobileGrantDuration.DENY,
                createdAtWallMs = now - 1_000L,
            ),
        )
        val c2b = reconcileScreenControlGrants(denyOnlyStore, denyOnlyCoord, v2, listOf(v2), now)
        report.put("case2b_standalone_deny_health", c2b.health.name)

        // Case 3: dual subjects both holding active grants -> converge to 1 on primary
        val dualStore = MobileGrantStore(InMemoryMobileGrantStorage()) { now }
        val dualCoord = MobileExecutionCoordinator(dualStore) { now }
        dualStore.upsert(buildUnifiedPhoneControlGrant(local, nowWallMs = now - 10_000L, grantId = "local-active"))
        dualStore.upsert(buildUnifiedPhoneControlGrant(v2, nowWallMs = now - 5_000L, grantId = "v2-active"))
        val c3Reconciled = reconcileScreenControlGrants(dualStore, dualCoord, v2, listOf(v2, local), now)
        val c3Count =
            listOf(v2, local).sumOf { subj ->
                dualStore.activeGrantsFor(subj, now).count { it.capability == MobileCapability.DEVICE_EXECUTION }
            }
        report.put("case3_dual_active_count", c3Count)
        report.put("case3_revoked_duplicates", c3Reconciled.revokedDuplicates)

        // Case 4: clean OFF
        val offStore = MobileGrantStore(InMemoryMobileGrantStorage()) { now }
        val offCoord = MobileExecutionCoordinator(offStore) { now }
        val c4 = reconcileScreenControlGrants(offStore, offCoord, local, listOf(local), now)
        report.put("case4_clean_off_active", c4.health != PhoneControlGrantHealth.Inactive)

        // Case 5: v49 full grant with allowSystemUiControl=true -> auto-tightened to false
        val v49Store = MobileGrantStore(InMemoryMobileGrantStorage()) { now }
        val v49Coord = MobileExecutionCoordinator(v49Store) { now }
        v49Store.upsert(
            MobileCapabilityGrant(
                grantId = "v49-full",
                subject = v2,
                capability = MobileCapability.DEVICE_EXECUTION,
                allowedOperations = setOf(MobileOperationType.READ, MobileOperationType.EXECUTE),
                dataScope =
                    MobileDataScope(
                        screenReadAll = true,
                        screenControlAll = true,
                        allowSelfAppControl = true,
                        allowSystemUiControl = true,
                        screenAllowTextInput = true,
                    ),
                confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                createdAtWallMs = now - 2_000L,
            ),
        )
        val c5 = reconcileScreenControlGrants(v49Store, v49Coord, v2, listOf(v2), now)
        report.put("case5_v49_tightened", c5.tightenedLegacySystemUi)
        report.put("case5_v49_health", c5.health.name)
        report.put("case5_v49_sys_ui_now_false", c5.activeGuide?.allowSystemUiControl == false)

        saveReport("lab03_dirty_grants.json", report)
        assertEquals(
            "case1_narrow_legacy_health",
            PhoneControlGrantHealth.LegacyRestricted.name,
            report.getString("case1_narrow_legacy_health"),
        )
        assertFalse("case1_narrow_legacy_reports_checked", report.getBoolean("case1_narrow_legacy_reports_checked"))
        assertFalse("case2_stale_deny_blocks_newer_sibling", report.getBoolean("case2_stale_deny_blocks_newer_sibling"))
        assertEquals(
            "case2b_standalone_deny_health",
            PhoneControlGrantHealth.Inactive.name,
            report.getString("case2b_standalone_deny_health"),
        )
        assertEquals("case3_dual_active_count", 1, report.getInt("case3_dual_active_count"))
        assertFalse("case4_clean_off_active", report.getBoolean("case4_clean_off_active"))
        assertTrue("case5_v49_tightened", report.getBoolean("case5_v49_tightened"))
        assertEquals("case5_v49_health", PhoneControlGrantHealth.FullActive.name, report.getString("case5_v49_health"))
        assertTrue("case5_v49_sys_ui_now_false", report.getBoolean("case5_v49_sys_ui_now_false"))
    }

    @Test
    fun lab04_bubbleTruncationAndOverlayModes() {
        val report = JSONObject()
        val longText =
            buildString {
                repeat(15) { i ->
                    append("第${i + 1}段：这是一条用于验证极简悬浮气泡 V3 长文完整阅读、无滚动条底露半行渐隐与双边缘拖拽的中文回复。\n")
                }
            }.trimEnd()
        val shortText = "好的，已帮你查好明天的日程。"
        report.put("source_text_length", longText.length)
        val overlayAllowed = Settings.canDrawOverlays(targetCtx)
        report.put("system_alert_window_granted", overlayAllowed)

        fun probeMode(
            label: String,
            hostCtx: Context,
        ): JSONObject {
            val out = JSONObject()
            var bubble: GuideBubble? = null
            inst.runOnMainSync {
                val created = GuideBubble(hostCtx, close = {}, write = {}, appearance = HermesThemePackSpec())
                bubble = created
                val shown = created.show()
                out.put("attached", shown)
                if (shown) {
                    created.update(BubblePresentation(longText, HermesBubbleState.Reading, HermesThemePackSpec()))
                }
            }
            Thread.sleep(600)
            inst.runOnMainSync {
                val b = bubble ?: return@runOnMainSync
                val rootField = GuideBubble::class.java.getDeclaredField("root").apply { isAccessible = true }
                val root = rootField.get(b) as LinearLayout
                val tvField = GuideBubble::class.java.getDeclaredField("message").apply { isAccessible = true }
                val tv = tvField.get(b) as TextView
                val fadeField = GuideBubble::class.java.getDeclaredField("scrollFadeBottom").apply { isAccessible = true }
                val fade = fadeField.get(b) as View
                val topField = GuideBubble::class.java.getDeclaredField("topDragStrip").apply { isAccessible = true }
                val bottomField = GuideBubble::class.java.getDeclaredField("bottomDragStrip").apply { isAccessible = true }
                val topStrip = topField.get(b) as View
                val bottomStrip = bottomField.get(b) as View
                out.put("max_lines", tv.maxLines)
                out.put("rendered_text_len", tv.text.length)
                out.put("top_drag_strip_clickable", topStrip.isClickable)
                out.put("bottom_drag_strip_clickable", bottomStrip.isClickable)
                val scroll = findFirstScrollView(root)
                out.put("has_scroll_view", scroll != null)
                if (scroll != null) {
                    out.put("vertical_scrollbar_enabled", scroll.isVerticalScrollBarEnabled)
                    out.put("scroll_fade_visible_before_scroll", fade.visibility == View.VISIBLE)
                    val beforeY = scroll.scrollY
                    scroll.scrollTo(0, 480)
                    out.put("scroll_before_y", beforeY)
                    out.put("scroll_after_y", scroll.scrollY)
                    val child = scroll.getChildAt(0)
                    val bottomTarget = ((child?.height ?: 0) + scroll.paddingTop + scroll.paddingBottom - scroll.height).coerceAtLeast(0)
                    scroll.scrollTo(0, bottomTarget)
                    out.put("scroll_fade_visible_at_bottom", fade.visibility == View.VISIBLE)
                    scroll.scrollTo(0, 0)
                }
                val windowField = GuideBubble::class.java.getDeclaredField("window").apply { isAccessible = true }
                val overlayWin = windowField.get(b) as AssistOverlayWindow
                out.put("focus_toggle_true_ok", overlayWin.setFocusable(true))
                out.put("focus_toggle_false_ok", overlayWin.setFocusable(false))
                out.put("shot_path", saveBitmap(root, "v3_bubble_$label.png"))
                b.close()
            }
            return out
        }

        val service = runCatching { ensureAccessibilityBound() }.getOrNull()
        if (service != null) {
            report.put("type_accessibility_overlay", probeMode("a11y_overlay", service))
            var darkA11y: GuideBubble? = null
            inst.runOnMainSync {
                val darkSpec = HermesThemePackSpec(themeMode = app.hermes.android.designsystem.HermesThemeMode.Dark)
                val created = GuideBubble(service, close = {}, write = {}, appearance = darkSpec)
                darkA11y = created
                if (created.show()) created.update(BubblePresentation(longText, HermesBubbleState.Reading, darkSpec))
            }
            Thread.sleep(450)
            inst.runOnMainSync {
                val b = darkA11y ?: return@runOnMainSync
                val rootField = GuideBubble::class.java.getDeclaredField("root").apply { isAccessible = true }
                saveBitmap(rootField.get(b) as LinearLayout, "v3_bubble_a11y_overlay_dark.png")
                b.close()
            }
        }
        if (overlayAllowed) {
            report.put("type_application_overlay", probeMode("app_overlay", targetCtx))

            // Dark-mode multi-paragraph long reading shot
            var darkBubble: GuideBubble? = null
            inst.runOnMainSync {
                val darkSpec = HermesThemePackSpec(themeMode = app.hermes.android.designsystem.HermesThemeMode.Dark)
                val created =
                    GuideBubble(
                        context = targetCtx,
                        close = {},
                        write = {},
                        appearance = darkSpec,
                        inlineReplySupported = true,
                        onInlineSend = { _, onResult -> onResult(true, null) },
                    )
                darkBubble = created
                if (created.show()) {
                    created.update(BubblePresentation(longText, HermesBubbleState.Reading, darkSpec))
                }
            }
            Thread.sleep(500)
            inst.runOnMainSync {
                val b = darkBubble ?: return@runOnMainSync
                val rootField = GuideBubble::class.java.getDeclaredField("root").apply { isAccessible = true }
                val root = rootField.get(b) as LinearLayout
                saveBitmap(root, "v3_bubble_app_overlay_dark.png")
                b.close()
            }

            // Expanded single-row `[回复… 🎤/↑]` pill (Mic when empty, Send when filled) opened via REAL MotionEvent tap!
            var inlineBubble: GuideBubble? = null
            inst.runOnMainSync {
                val lightSpec = HermesThemePackSpec(themeMode = app.hermes.android.designsystem.HermesThemeMode.Light)
                val created =
                    GuideBubble(
                        context = targetCtx,
                        close = {},
                        write = {},
                        appearance = lightSpec,
                        inlineReplySupported = true,
                        onInlineSend = { _, onResult -> onResult(true, null) },
                    )
                inlineBubble = created
                if (created.show()) {
                    created.update(
                        BubblePresentation(
                            longText,
                            HermesBubbleState.Reading,
                            lightSpec,
                        ),
                    )
                }
            }
            Thread.sleep(450)
            inst.runOnMainSync {
                val b = inlineBubble ?: return@runOnMainSync
                val scrollField = GuideBubble::class.java.getDeclaredField("bodyScroll").apply { isAccessible = true }
                val scroll = scrollField.get(b) as ScrollView
                val downTime = android.os.SystemClock.uptimeMillis()
                val x = (scroll.width / 2f).coerceAtLeast(10f)
                val y = (scroll.height / 2f).coerceAtLeast(10f)
                val down = android.view.MotionEvent.obtain(downTime, downTime, android.view.MotionEvent.ACTION_DOWN, x, y, 0)
                val up = android.view.MotionEvent.obtain(downTime, downTime + 40L, android.view.MotionEvent.ACTION_UP, x, y, 0)
                scroll.dispatchTouchEvent(down)
                scroll.dispatchTouchEvent(up)
                down.recycle()
                up.recycle()
            }
            // Wait long enough for posted mPerformClick to run and prove zero double-toggle!
            Thread.sleep(500)
            inst.runOnMainSync {
                val b = inlineBubble ?: return@runOnMainSync
                val editingField = GuideBubble::class.java.getDeclaredField("inlineEditing").apply { isAccessible = true }
                val panelField = GuideBubble::class.java.getDeclaredField("inlinePanel").apply { isAccessible = true }
                val actionBtnField = GuideBubble::class.java.getDeclaredField("inlineActionButton").apply { isAccessible = true }
                val inputField = GuideBubble::class.java.getDeclaredField("inlineInput").apply { isAccessible = true }
                val rootField = GuideBubble::class.java.getDeclaredField("root").apply { isAccessible = true }
                val panel = panelField.get(b) as View
                val actionBtn = actionBtnField.get(b) as View
                val input = inputField.get(b) as EditText
                val root = rootField.get(b) as LinearLayout
                val fadeField = GuideBubble::class.java.getDeclaredField("scrollFadeBottom").apply { isAccessible = true }
                val fade = fadeField.get(b) as View
                report.put("inline_editing_active", editingField.getBoolean(b))
                report.put("inline_panel_visible", panel.visibility == View.VISIBLE)
                report.put("inline_scroll_fade_visible", fade.visibility == View.VISIBLE)
                report.put("inline_empty_action_desc", actionBtn.contentDescription?.toString().orEmpty())
                report.put("inline_action_padding_left_px", actionBtn.paddingLeft)
                report.put("inline_action_width_px", actionBtn.width)
                saveBitmap(root, "v3_bubble_inline_mic.png")
                input.setText("黑色款加购物车，别点结算")
                input.setSelection(input.text.length)
                report.put("inline_filled_action_desc", actionBtn.contentDescription?.toString().orEmpty())
                root.measure(
                    View.MeasureSpec.makeMeasureSpec(root.width, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(targetCtx.resources.displayMetrics.heightPixels * 2 / 3, View.MeasureSpec.AT_MOST),
                )
                root.layout(0, 0, root.measuredWidth, root.measuredHeight)
                saveBitmap(root, "v3_bubble_inline_send.png")
                b.close()
            }

            // Accessibility overlay tap falls back to foreground sheet (`write`), never inline composer.
            if (service != null) {
                var a11yFallbackCalled = 0
                var a11yTapBubble: GuideBubble? = null
                inst.runOnMainSync {
                    val created =
                        GuideBubble(
                            context = service,
                            close = {},
                            write = { a11yFallbackCalled++ },
                            appearance = HermesThemePackSpec(),
                            inlineReplySupported = false,
                        )
                    a11yTapBubble = created
                    if (created.show()) {
                        created.update(BubblePresentation(shortText, HermesBubbleState.Reading, HermesThemePackSpec()))
                    }
                }
                Thread.sleep(300)
                inst.runOnMainSync {
                    val b = a11yTapBubble ?: return@runOnMainSync
                    val msgField = GuideBubble::class.java.getDeclaredField("message").apply { isAccessible = true }
                    val msg = msgField.get(b) as TextView
                    msg.performClick()
                    report.put("a11y_fallback_calls", a11yFallbackCalled)
                    b.close()
                }
            }

            // Short reply, direct Approval [拒绝]/[允许], edit-routing, Clarify raw option, tight-IME guard, Thinking, Standby
            var approveCalls = 0
            var denyCalls = 0
            var openSessionCalls = 0
            var clarifyPicked = ""
            var statesBubble: GuideBubble? = null
            inst.runOnMainSync {
                val lightSpec = HermesThemePackSpec(themeMode = app.hermes.android.designsystem.HermesThemeMode.Light)
                val created =
                    GuideBubble(
                        context = targetCtx,
                        close = {},
                        write = { openSessionCalls++ },
                        appearance = lightSpec,
                        inlineReplySupported = true,
                        openSession = { openSessionCalls++ },
                        onInlineSend = { _, onResult -> onResult(true, null) },
                        onApproveChoice = { _, choice ->
                            when (choice) {
                                "once" -> approveCalls++
                                "deny" -> denyCalls++
                            }
                        },
                        onClarifyOption = { _, _, raw -> clarifyPicked = raw },
                    )
                statesBubble = created
                if (created.show()) {
                    created.update(BubblePresentation(shortText, HermesBubbleState.Reading, lightSpec))
                }
            }
            Thread.sleep(350)
            inst.runOnMainSync {
                val b = statesBubble ?: return@runOnMainSync
                val rootField = GuideBubble::class.java.getDeclaredField("root").apply { isAccessible = true }
                saveBitmap(rootField.get(b) as LinearLayout, "v3_bubble_short_reply.png")
                b.update(
                    BubblePresentation(
                        text = "将「云声Pro（¥779）」加入购物车？",
                        state = HermesBubbleState.Approval,
                        appearance = HermesThemePackSpec(),
                        directApproval = BubbleDirectApproval("req-1", "将「云声Pro（¥779）」加入购物车？", canApproveInline = true),
                    ),
                )
            }
            Thread.sleep(350)
            inst.runOnMainSync {
                val b = statesBubble ?: return@runOnMainSync
                val rootField = GuideBubble::class.java.getDeclaredField("root").apply { isAccessible = true }
                val actionsField = GuideBubble::class.java.getDeclaredField("directActions").apply { isAccessible = true }
                val actions = actionsField.get(b) as LinearLayout
                report.put("direct_approval_visible", actions.visibility == View.VISIBLE)
                saveBitmap(rootField.get(b) as LinearLayout, "v3_bubble_approval.png")
                val row = actions.getChildAt(0) as LinearLayout
                val denyBtn = row.getChildAt(0)
                val allowBtn = row.getChildAt(1)
                report.put("approval_buttons_filter_obscured", denyBtn.filterTouchesWhenObscured && allowBtn.filterTouchesWhenObscured)
                denyBtn.performClick() // deny
                allowBtn.performClick() // once
                val evDownTime = android.os.SystemClock.uptimeMillis()
                val props =
                    arrayOf(
                        android.view.MotionEvent.PointerProperties().apply {
                            id = 0
                            toolType = android.view.MotionEvent.TOOL_TYPE_FINGER
                        },
                    )
                val coords =
                    arrayOf(
                        android.view.MotionEvent.PointerCoords().apply {
                            x = (allowBtn.width / 2f).coerceAtLeast(4f)
                            y = (allowBtn.height / 2f).coerceAtLeast(4f)
                            pressure = 1f
                            size = 1f
                        },
                    )

                fun synthEvent(
                    action: Int,
                    timeOffsetMs: Long,
                    flags: Int,
                ): android.view.MotionEvent =
                    android.view.MotionEvent.obtain(
                        evDownTime,
                        evDownTime + timeOffsetMs,
                        action,
                        1,
                        props,
                        coords,
                        0,
                        0,
                        1f,
                        1f,
                        0,
                        0,
                        android.view.InputDevice.SOURCE_TOUCHSCREEN,
                        flags,
                    )
                val evDown = synthEvent(android.view.MotionEvent.ACTION_DOWN, 0L, 0)
                val evMove =
                    synthEvent(
                        android.view.MotionEvent.ACTION_MOVE,
                        16L,
                        android.view.MotionEvent.FLAG_WINDOW_IS_PARTIALLY_OBSCURED,
                    )
                val evUp = synthEvent(android.view.MotionEvent.ACTION_UP, 32L, 0)
                // Synthetic unobscured ACTION_DOWN arriving before posted mPerformClick must NOT clear latched obscurity!
                val evPrematureDown = synthEvent(android.view.MotionEvent.ACTION_DOWN, 40L, 0)
                allowBtn.dispatchTouchEvent(evDown)
                allowBtn.dispatchTouchEvent(evMove)
                allowBtn.dispatchTouchEvent(evUp)
                allowBtn.dispatchTouchEvent(evPrematureDown)
                evDown.recycle()
                evMove.recycle()
                evUp.recycle()
                evPrematureDown.recycle()
            }
            Thread.sleep(150)
            inst.runOnMainSync {
                val b = statesBubble ?: return@runOnMainSync
                report.put("obscured_approve_diverted", approveCalls == 1 && openSessionCalls == 1)
                if (openSessionCalls == 1) openSessionCalls = 0
                // Also verify denyBtn diverts when partially obscured.
                val actionsField = GuideBubble::class.java.getDeclaredField("directActions").apply { isAccessible = true }
                val denyBtn = ((actionsField.get(b) as LinearLayout).getChildAt(0) as LinearLayout).getChildAt(0)
                val dTime = android.os.SystemClock.uptimeMillis()
                val props =
                    arrayOf(
                        android.view.MotionEvent.PointerProperties().apply {
                            id = 0
                            toolType = android.view.MotionEvent.TOOL_TYPE_FINGER
                        },
                    )
                val coords =
                    arrayOf(
                        android.view.MotionEvent.PointerCoords().apply {
                            x = (denyBtn.width / 2f).coerceAtLeast(4f)
                            y = (denyBtn.height / 2f).coerceAtLeast(4f)
                            pressure = 1f
                            size = 1f
                        },
                    )
                val dDown =
                    android.view.MotionEvent.obtain(
                        dTime,
                        dTime,
                        android.view.MotionEvent.ACTION_DOWN,
                        1,
                        props,
                        coords,
                        0,
                        0,
                        1f,
                        1f,
                        0,
                        0,
                        android.view.InputDevice.SOURCE_TOUCHSCREEN,
                        android.view.MotionEvent.FLAG_WINDOW_IS_PARTIALLY_OBSCURED,
                    )
                val dUp =
                    android.view.MotionEvent.obtain(
                        dTime,
                        dTime + 20L,
                        android.view.MotionEvent.ACTION_UP,
                        1,
                        props,
                        coords,
                        0,
                        0,
                        1f,
                        1f,
                        0,
                        0,
                        android.view.InputDevice.SOURCE_TOUCHSCREEN,
                        0,
                    )
                denyBtn.dispatchTouchEvent(dDown)
                denyBtn.dispatchTouchEvent(dUp)
                dDown.recycle()
                dUp.recycle()
            }
            Thread.sleep(150)
            inst.runOnMainSync {
                val b = statesBubble ?: return@runOnMainSync
                report.put("obscured_deny_diverted", denyCalls == 1 && openSessionCalls == 1)
                if (openSessionCalls == 1) openSessionCalls = 0
                // Edit preview must route to session instead of inline approve
                b.update(
                    BubblePresentation(
                        text = "修改文件 a.kt",
                        state = HermesBubbleState.Approval,
                        appearance = HermesThemePackSpec(),
                        directApproval =
                            BubbleDirectApproval(
                                "req-edit",
                                "修改文件 a.kt",
                                canApproveInline = false,
                                isEditPreview = true,
                            ),
                    ),
                )
            }
            Thread.sleep(250)
            inst.runOnMainSync {
                val b = statesBubble ?: return@runOnMainSync
                val actionsField = GuideBubble::class.java.getDeclaredField("directActions").apply { isAccessible = true }
                val row = (actionsField.get(b) as LinearLayout).getChildAt(0) as LinearLayout
                row.getChildAt(1).performClick() // 查看修改 -> openSession
                // Tight IME budget suppresses inline approval (prevents blind tap when summary collapses <44dp)
                b.update(
                    BubblePresentation(
                        text = "删除临时文件",
                        state = HermesBubbleState.Approval,
                        appearance = HermesThemePackSpec(),
                        directApproval = BubbleDirectApproval("req-tight", "删除临时文件", canApproveInline = true),
                    ),
                )
                val imeField = GuideBubble::class.java.getDeclaredField("imeBottomPx").apply { isAccessible = true }
                val editingField = GuideBubble::class.java.getDeclaredField("inlineEditing").apply { isAccessible = true }
                editingField.setBoolean(b, true)
                imeField.setInt(b, targetCtx.resources.displayMetrics.heightPixels)
                GuideBubble::class.java
                    .getDeclaredMethod("layout")
                    .apply { isAccessible = true }
                    .invoke(b)
                val suppressedField = GuideBubble::class.java.getDeclaredField("promptSummarySuppressed").apply { isAccessible = true }
                report.put("tight_ime_prompt_suppressed", suppressedField.getBoolean(b))
                val suppressedBtn = (actionsField.get(b) as LinearLayout).getChildAt(0) as? TextView
                report.put("tight_ime_fallback_text", suppressedBtn?.text?.toString().orEmpty())
                // Unsuppress transition back to normal clarify height must work cleanly.
                editingField.setBoolean(b, false)
                imeField.setInt(b, 0)
                b.update(
                    BubblePresentation(
                        text = "云声 Pro 要加哪个配色？",
                        state = HermesBubbleState.Clarify,
                        appearance = HermesThemePackSpec(),
                        directClarify =
                            BubbleDirectClarify(
                                requestId = "clr-1",
                                questionId = "color",
                                question = "云声 Pro 要加哪个配色？",
                                options = listOf("黑色（现货，次日达）", "米白色（预计 3 天发货）"),
                                rawOptions = listOf("black_raw", "cream_raw"),
                            ),
                    ),
                )
                report.put("clarify_unsuppressed_ok", !suppressedField.getBoolean(b))
                // Overflowing long approval summary MUST suppress inline [允许] via real update() (no manual layout()).
                b.update(
                    BubblePresentation(
                        text = longText,
                        state = HermesBubbleState.Approval,
                        appearance = HermesThemePackSpec(),
                        directApproval = BubbleDirectApproval("req-overflow", longText, canApproveInline = true),
                    ),
                )
                report.put("overflow_approval_suppressed", suppressedField.getBoolean(b))
                // Short approval immediately after must unsuppress back cleanly via update().
                b.update(
                    BubblePresentation(
                        text = "将「云声Pro（¥779）」加入购物车？",
                        state = HermesBubbleState.Approval,
                        appearance = HermesThemePackSpec(),
                        directApproval = BubbleDirectApproval("req-short-after", "将「云声Pro（¥779）」加入购物车？", canApproveInline = true),
                    ),
                )
                report.put("short_approval_unsuppressed_ok", !suppressedField.getBoolean(b))
                // Mid-typing Clarify -> Approval transition must collapse inlineEditing cleanly.
                b.update(
                    BubblePresentation(
                        text = "云声Pro要加哪个配色？",
                        state = HermesBubbleState.Clarify,
                        appearance = HermesThemePackSpec(),
                        directClarify =
                            BubbleDirectClarify(
                                requestId = "clr-mid",
                                questionId = "color",
                                question = "云声Pro要加哪个配色？",
                                options = listOf("黑色", "米白色"),
                            ),
                    ),
                )
                GuideBubble::class.java
                    .getDeclaredMethod("openInlineEditor")
                    .apply { isAccessible = true }
                    .invoke(b)
                val openedOnClarify = editingField.getBoolean(b)
                b.update(
                    BubblePresentation(
                        text = "删除临时文件",
                        state = HermesBubbleState.Approval,
                        appearance = HermesThemePackSpec(),
                        directApproval = BubbleDirectApproval("req-mid", "删除临时文件", canApproveInline = true),
                    ),
                )
                report.put("clarify_to_approval_collapsed_inline", openedOnClarify && !editingField.getBoolean(b))
                // Reading(long) -> Reading(short) must hide scrollFadeBottom synchronously before post().
                val fadeField = GuideBubble::class.java.getDeclaredField("scrollFadeBottom").apply { isAccessible = true }
                val fadeView = fadeField.get(b) as View
                b.update(BubblePresentation(longText, HermesBubbleState.Reading, HermesThemePackSpec()))
                val fadeVisibleOnLong = fadeView.visibility == View.VISIBLE
                b.update(BubblePresentation(shortText, HermesBubbleState.Reading, HermesThemePackSpec()))
                report.put("reading_long_to_short_sync_fade_hidden", fadeVisibleOnLong && fadeView.visibility != View.VISIBLE)
                // Restore clarify for screenshot + raw callback assertion.
                b.update(
                    BubblePresentation(
                        text = "云声Pro要加哪个配色？",
                        state = HermesBubbleState.Clarify,
                        appearance = HermesThemePackSpec(),
                        directClarify =
                            BubbleDirectClarify(
                                requestId = "clr-1",
                                questionId = "color",
                                question = "云声Pro要加哪个配色？",
                                options = listOf("黑色（现货，次日达）", "米白色（预计 3 天发货）"),
                                rawOptions = listOf("black_raw", "cream_raw"),
                            ),
                    ),
                )
            }
            Thread.sleep(350)
            inst.runOnMainSync {
                val b = statesBubble ?: return@runOnMainSync
                val rootField = GuideBubble::class.java.getDeclaredField("root").apply { isAccessible = true }
                val actionsField = GuideBubble::class.java.getDeclaredField("directActions").apply { isAccessible = true }
                saveBitmap(rootField.get(b) as LinearLayout, "v3_bubble_clarify.png")
                val actions = actionsField.get(b) as LinearLayout
                val clarifyScroll = findFirstScrollView(actions)
                val list = clarifyScroll?.getChildAt(0) as? LinearLayout
                list?.getChildAt(0)?.performClick()
                report.put("approval_once_calls", approveCalls)
                report.put("approval_deny_calls", denyCalls)
                report.put("edit_open_session_calls", openSessionCalls)
                report.put("clarify_picked_raw", clarifyPicked)
                b.update(BubblePresentation("", HermesBubbleState.Thinking, HermesThemePackSpec()))
            }
            Thread.sleep(350)
            inst.runOnMainSync {
                val b = statesBubble ?: return@runOnMainSync
                val rootField = GuideBubble::class.java.getDeclaredField("root").apply { isAccessible = true }
                saveBitmap(rootField.get(b) as LinearLayout, "v3_bubble_thinking.png")
                GuideBubble::class.java
                    .getDeclaredMethod("displayHandle", Boolean::class.javaPrimitiveType)
                    .apply { isAccessible = true }
                    .invoke(b, true)
            }
            Thread.sleep(350)
            inst.runOnMainSync {
                val b = statesBubble ?: return@runOnMainSync
                val rootField = GuideBubble::class.java.getDeclaredField("root").apply { isAccessible = true }
                saveBitmap(rootField.get(b) as LinearLayout, "v3_bubble_standby.png")
                b.close()
            }

            // Thinking + inlineEditing must keep full composer width and leave zero running ValueAnimators on close().
            var thinkingInlineBubble: GuideBubble? = null
            inst.runOnMainSync {
                val created =
                    GuideBubble(
                        context = targetCtx,
                        close = {},
                        write = {},
                        appearance = HermesThemePackSpec(),
                        inlineReplySupported = true,
                        onInlineSend = { _, onResult -> onResult(true, null) },
                    )
                thinkingInlineBubble = created
                if (created.show()) {
                    created.update(BubblePresentation("", HermesBubbleState.Thinking, HermesThemePackSpec()))
                }
            }
            Thread.sleep(200)
            inst.runOnMainSync {
                val b = thinkingInlineBubble ?: return@runOnMainSync
                GuideBubble::class.java
                    .getDeclaredMethod("openInlineEditor")
                    .apply { isAccessible = true }
                    .invoke(b)
                val topField = GuideBubble::class.java.getDeclaredField("topDragStrip").apply { isAccessible = true }
                val topStrip = topField.get(b) as View
                report.put("thinking_inline_width_px", topStrip.layoutParams.width)
                b.close()
                val animField = GuideBubble::class.java.getDeclaredField("dotAnimators").apply { isAccessible = true }
                val anims = animField.get(b) as List<*>
                report.put("thinking_inline_close_animators", anims.size)
            }

            // Dark-mode captures for remaining V3 states (short_reply, approval, clarify, thinking, inline_mic, inline_send)
            var darkStatesBubble: GuideBubble? = null
            inst.runOnMainSync {
                val darkSpec = HermesThemePackSpec(themeMode = app.hermes.android.designsystem.HermesThemeMode.Dark)
                val created =
                    GuideBubble(
                        context = targetCtx,
                        close = {},
                        write = {},
                        appearance = darkSpec,
                        inlineReplySupported = true,
                        onInlineSend = { _, onResult -> onResult(true, null) },
                    )
                darkStatesBubble = created
                if (created.show()) {
                    created.update(BubblePresentation(shortText, HermesBubbleState.Reading, darkSpec))
                }
            }
            Thread.sleep(300)
            inst.runOnMainSync {
                val b = darkStatesBubble ?: return@runOnMainSync
                val rootField = GuideBubble::class.java.getDeclaredField("root").apply { isAccessible = true }
                val darkSpec = HermesThemePackSpec(themeMode = app.hermes.android.designsystem.HermesThemeMode.Dark)
                saveBitmap(rootField.get(b) as LinearLayout, "v3_bubble_short_reply_dark.png")
                b.update(
                    BubblePresentation(
                        text = "将「云声Pro（¥779）」加入购物车？",
                        state = HermesBubbleState.Approval,
                        appearance = darkSpec,
                        directApproval = BubbleDirectApproval("req-d1", "将「云声Pro（¥779）」加入购物车？", canApproveInline = true),
                    ),
                )
            }
            Thread.sleep(250)
            inst.runOnMainSync {
                val b = darkStatesBubble ?: return@runOnMainSync
                val rootField = GuideBubble::class.java.getDeclaredField("root").apply { isAccessible = true }
                val darkSpec = HermesThemePackSpec(themeMode = app.hermes.android.designsystem.HermesThemeMode.Dark)
                saveBitmap(rootField.get(b) as LinearLayout, "v3_bubble_approval_dark.png")
                b.update(
                    BubblePresentation(
                        text = "云声Pro要加哪个配色？",
                        state = HermesBubbleState.Clarify,
                        appearance = darkSpec,
                        directClarify =
                            BubbleDirectClarify(
                                requestId = "clr-d1",
                                questionId = "color",
                                question = "云声Pro要加哪个配色？",
                                options = listOf("黑色（现货，次日达）", "米白色（预计 3 天发货）"),
                                rawOptions = listOf("black_raw", "cream_raw"),
                            ),
                    ),
                )
            }
            Thread.sleep(250)
            inst.runOnMainSync {
                val b = darkStatesBubble ?: return@runOnMainSync
                val rootField = GuideBubble::class.java.getDeclaredField("root").apply { isAccessible = true }
                val darkSpec = HermesThemePackSpec(themeMode = app.hermes.android.designsystem.HermesThemeMode.Dark)
                saveBitmap(rootField.get(b) as LinearLayout, "v3_bubble_clarify_dark.png")
                b.update(BubblePresentation("", HermesBubbleState.Thinking, darkSpec))
            }
            Thread.sleep(250)
            inst.runOnMainSync {
                val b = darkStatesBubble ?: return@runOnMainSync
                val rootField = GuideBubble::class.java.getDeclaredField("root").apply { isAccessible = true }
                val darkSpec = HermesThemePackSpec(themeMode = app.hermes.android.designsystem.HermesThemeMode.Dark)
                saveBitmap(rootField.get(b) as LinearLayout, "v3_bubble_thinking_dark.png")
                GuideBubble::class.java
                    .getDeclaredMethod("displayHandle", Boolean::class.javaPrimitiveType)
                    .apply { isAccessible = true }
                    .invoke(b, true)
            }
            Thread.sleep(200)
            inst.runOnMainSync {
                val b = darkStatesBubble ?: return@runOnMainSync
                val rootField = GuideBubble::class.java.getDeclaredField("root").apply { isAccessible = true }
                val darkSpec = HermesThemePackSpec(themeMode = app.hermes.android.designsystem.HermesThemeMode.Dark)
                saveBitmap(rootField.get(b) as LinearLayout, "v3_bubble_standby_dark.png")
                GuideBubble::class.java
                    .getDeclaredMethod("displayHandle", Boolean::class.javaPrimitiveType)
                    .apply { isAccessible = true }
                    .invoke(b, false)
                b.update(
                    BubblePresentation(
                        longText,
                        HermesBubbleState.Reading,
                        darkSpec,
                    ),
                )
                GuideBubble::class.java
                    .getDeclaredMethod("openInlineEditor")
                    .apply { isAccessible = true }
                    .invoke(b)
            }
            Thread.sleep(300)
            inst.runOnMainSync {
                val b = darkStatesBubble ?: return@runOnMainSync
                val rootField = GuideBubble::class.java.getDeclaredField("root").apply { isAccessible = true }
                val inputField = GuideBubble::class.java.getDeclaredField("inlineInput").apply { isAccessible = true }
                val root = rootField.get(b) as LinearLayout
                val input = inputField.get(b) as EditText
                saveBitmap(root, "v3_bubble_inline_mic_dark.png")
                input.setText("黑色款加购物车，别点结算")
                input.setSelection(input.text.length)
                root.measure(
                    View.MeasureSpec.makeMeasureSpec(root.width, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(targetCtx.resources.displayMetrics.heightPixels * 2 / 3, View.MeasureSpec.AT_MOST),
                )
                root.layout(0, 0, root.measuredWidth, root.measuredHeight)
                saveBitmap(root, "v3_bubble_inline_send_dark.png")
                b.close()
            }
        }
        saveReport("lab04_bubble_modes.json", report)
        assertTrue("system_alert_window_granted", overlayAllowed)
        for (modeKey in listOf("type_accessibility_overlay", "type_application_overlay")) {
            val mode = report.getJSONObject(modeKey)
            assertTrue("$modeKey attached", mode.optBoolean("attached", false))
            assertEquals("$modeKey rendered_text_len", longText.length, mode.optInt("rendered_text_len", -1))
            assertFalse("$modeKey vertical_scrollbar_enabled", mode.optBoolean("vertical_scrollbar_enabled", true))
            assertTrue("$modeKey scroll_fade_visible_before_scroll", mode.optBoolean("scroll_fade_visible_before_scroll", false))
            assertFalse("$modeKey scroll_fade_visible_at_bottom", mode.optBoolean("scroll_fade_visible_at_bottom", true))
            assertTrue("$modeKey top_drag_strip_clickable", mode.optBoolean("top_drag_strip_clickable", false))
            assertTrue("$modeKey bottom_drag_strip_clickable", mode.optBoolean("bottom_drag_strip_clickable", false))
            assertTrue("$modeKey scroll_after_y > 0", mode.optInt("scroll_after_y", 0) > 0)
            assertTrue("$modeKey focus_toggle_true_ok", mode.optBoolean("focus_toggle_true_ok", false))
            assertTrue("$modeKey focus_toggle_false_ok", mode.optBoolean("focus_toggle_false_ok", false))
        }
        assertTrue("inline_editing_active", report.optBoolean("inline_editing_active", false))
        assertTrue("inline_panel_visible", report.optBoolean("inline_panel_visible", false))
        assertTrue("inline_scroll_fade_visible", report.optBoolean("inline_scroll_fade_visible", false))
        assertEquals("inline_empty_action_desc", "语音输入", report.optString("inline_empty_action_desc"))
        assertTrue(
            "inline_action_padding_left_px >= 13dp",
            report.optInt("inline_action_padding_left_px", 0) >= (13f * targetCtx.resources.displayMetrics.density).toInt(),
        )
        assertTrue(
            "inline_action_width_px >= 46dp",
            report.optInt("inline_action_width_px", 0) >= (46f * targetCtx.resources.displayMetrics.density).toInt(),
        )
        assertEquals("inline_filled_action_desc", "发送", report.optString("inline_filled_action_desc"))
        assertEquals("a11y_fallback_calls", 1, report.optInt("a11y_fallback_calls", 0))
        assertTrue("direct_approval_visible", report.optBoolean("direct_approval_visible", false))
        assertTrue("approval_buttons_filter_obscured", report.optBoolean("approval_buttons_filter_obscured", false))
        assertTrue("obscured_approve_diverted", report.optBoolean("obscured_approve_diverted", false))
        assertTrue("obscured_deny_diverted", report.optBoolean("obscured_deny_diverted", false))
        assertEquals("approval_once_calls", 1, report.optInt("approval_once_calls", 0))
        assertEquals("approval_deny_calls", 1, report.optInt("approval_deny_calls", 0))
        assertEquals("edit_open_session_calls", 1, report.optInt("edit_open_session_calls", 0))
        assertTrue("tight_ime_prompt_suppressed", report.optBoolean("tight_ime_prompt_suppressed", false))
        assertEquals("tight_ime_fallback_text", "查看详情", report.optString("tight_ime_fallback_text"))
        assertTrue("clarify_unsuppressed_ok", report.optBoolean("clarify_unsuppressed_ok", false))
        assertTrue("overflow_approval_suppressed", report.optBoolean("overflow_approval_suppressed", false))
        assertTrue("short_approval_unsuppressed_ok", report.optBoolean("short_approval_unsuppressed_ok", false))
        assertTrue("clarify_to_approval_collapsed_inline", report.optBoolean("clarify_to_approval_collapsed_inline", false))
        assertTrue("reading_long_to_short_sync_fade_hidden", report.optBoolean("reading_long_to_short_sync_fade_hidden", false))
        assertTrue(
            "thinking_inline_width_px >= 2/3 viewport",
            report.optInt("thinking_inline_width_px", 0) >= targetCtx.resources.displayMetrics.widthPixels * 2 / 3 - 4,
        )
        assertEquals("thinking_inline_close_animators", 0, report.optInt("thinking_inline_close_animators", -1))
        assertEquals("clarify_picked_raw", "black_raw", report.optString("clarify_picked_raw"))
    }

    private fun findFirstScrollView(view: View): ScrollView? {
        if (view is ScrollView) return view
        if (view is android.view.ViewGroup) {
            for (i in 0 until view.childCount) {
                findFirstScrollView(view.getChildAt(i))?.let { return it }
            }
        }
        return null
    }
}
