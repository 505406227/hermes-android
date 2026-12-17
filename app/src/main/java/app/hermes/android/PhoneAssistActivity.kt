package app.hermes.android

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue

class PhoneAssistActivity : ComponentActivity() {
    private var resumeVersion by mutableIntStateOf(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
        val page = PhoneAssist.page(intent)
        if (page !is PhoneAssistPage.Pick && page !is PhoneAssistPage.Preview) {
            finish()
            return
        }
        setContent {
            if (PhoneAssist.page(intent) !== page || !PhoneAssist.policy(this).permits(page)) {
                LaunchedEffect(Unit) { finish() }
                return@setContent
            }
            HermesTheme {
                when (page) {
                    is PhoneAssistPage.Preview ->
                        PhoneAssistPreview(page, ::finish) { text ->
                            if (!PhoneAssist.returnToChat(this, intent, text)) PhoneAssist.notice(this, "请重新读取当前页面")
                            finish()
                        }
                    is PhoneAssistPage.Pick -> {
                        val source = page.guide
                        var selected by remember(page) { mutableStateOf<PhoneAssistTarget?>(null) }
                        val target = selected
                        if (source != null && target != null) {
                            GuideSetup(source, target, { selected = null }) { goal -> openTarget(target, page, goal) }
                        } else {
                            PhoneAssistPicker(
                                resumeVersion,
                                page.reply != null,
                                ::finish,
                                { PhoneAssist.openSettings(this) },
                                guide = source != null,
                            ) { picked ->
                                if (source == null) openTarget(picked, page) else selected = picked
                            }
                        }
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        resumeVersion++
        val page = PhoneAssist.page(intent)
        if (page == null || !PhoneAssist.policy(this).permits(page)) finish()
    }

    override fun onDestroy() {
        if (isFinishing) PhoneAssist.dismiss(intent)
        super.onDestroy()
    }

    private fun openTarget(
        target: PhoneAssistTarget,
        page: PhoneAssistPage.Pick,
        goal: GuideGoal? = null,
    ) {
        if (PhoneAssist.page(intent) !== page) {
            finish()
            return
        }
        val service = PhoneAssistService.active
        if (service == null) {
            if (PhoneAssist.isEnabled(this)) {
                PhoneAssist.notice(this, "手机协助尚未就绪，请稍后再试")
            } else {
                PhoneAssist.openSettings(this)
            }
            return
        }
        val controller = page.guide?.let { source ->
            if (source.account !== DashboardSessions.get(this).account || goal == null) return finish()
            ScreenGuideSession(service, source, target, goal)
        }
        if (!service.begin(target, page.reply, client = controller, action = page.action)) {
            PhoneAssist.notice(this, "暂时无法打开协助，请重试")
            resumeVersion++
            return
        }
        try {
            target.launch(this)
            finish()
        } catch (_: android.content.ActivityNotFoundException) {
            service.finishSession()
            PhoneAssist.notice(this, "这个应用已不可用")
            resumeVersion++
        } catch (_: SecurityException) {
            service.finishSession()
            PhoneAssist.notice(this, "系统未允许打开这个应用")
        }
    }
}
