package app.hermes.android

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue

class PhoneAssistActivity : ComponentActivity() {
    private var resumeVersion by mutableIntStateOf(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val page = PhoneAssist.page(intent)
        if (page !is PhoneAssistPage.Pick && page !is PhoneAssistPage.Preview) {
            PhoneAssist.notice(this, "本次协助已结束")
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
                    is PhoneAssistPage.Pick ->
                        PhoneAssistPicker(
                            resumeVersion,
                            page.reply != null,
                            ::finish,
                            { PhoneAssist.openSettings(this) },
                        ) { target -> openTarget(target, page) }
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
    ) {
        if (PhoneAssist.page(intent) !== page) {
            PhoneAssist.notice(this, "本次协助已结束")
            finish()
            return
        }
        val service = PhoneAssistService.active
        if (service == null) {
            PhoneAssist.notice(this, "手机协助尚未连接，请检查系统设置后重试")
            return
        }
        if (!service.begin(target, page.reply, action = page.action)) {
            PhoneAssist.notice(this, "未能开始协助，请核对目标应用、当前任务和权限")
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
