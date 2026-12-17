package app.hermes.android

import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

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
            if (!permitted(page)) {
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
                        if (source != null) {
                            val api = source.account.api
                            var route by remember(source) { mutableStateOf(GuideRouteStatus.Checking) }
                            var retry by remember(source) { mutableIntStateOf(0) }
                            val running = PhoneAssistService.active?.guiding == true
                            LaunchedEffect(source, retry, running) {
                                route = GuideRouteStatus.Checking
                                if (!running) route = source.checkGuideRoute()
                            }
                            val prefs = remember(source) { source.account.storage.chatPreferences(this) }
                            var readEnabled by remember(source) { mutableStateOf(PhoneAssist.policy(this).canRead) }
                            DisposableEffect(prefs) {
                                val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
                                    if (PhoneAssistPolicy.affectsPolicy(key)) readEnabled = PhoneAssist.policy(this@PhoneAssistActivity).canRead
                                }
                                prefs.registerOnSharedPreferenceChangeListener(listener)
                                readEnabled = PhoneAssist.policy(this@PhoneAssistActivity).canRead
                                onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
                            }
                            GuideSetup(
                                bot = source.displayName,
                                location = if (api.phone != null) "本机" else api.origin.host,
                                serviceEnabled = remember(resumeVersion) { PhoneAssist.isEnabled(this) },
                                readEnabled = readEnabled,
                                changeRead = { allow ->
                                    if (permitted(page)) PhoneAssist.update(this, source.account) { it.withPageRead(allow) }
                                    readEnabled = PhoneAssist.policy(this).canRead
                                },
                                route = route,
                                retryRoute = { retry++ },
                                resumeVersion = resumeVersion,
                                back = ::finish,
                                openSettings = { PhoneAssist.openSettings(this) },
                                loadTargets = { withContext(Dispatchers.IO) { phoneAssistTargets(this@PhoneAssistActivity) } },
                            ) { target, goal ->
                                if (route == GuideRouteStatus.Ready) openTarget(target, page, goal)
                            }
                        } else {
                            PhoneAssistPicker(
                                resumeVersion,
                                page.reply != null,
                                ::finish,
                                { PhoneAssist.openSettings(this) },
                            ) { picked -> openTarget(picked, page) }
                        }
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        resumeVersion++
        if (!permitted(PhoneAssist.page(intent))) finish()
    }

    private fun permitted(page: PhoneAssistPage?): Boolean {
        if (page == null || PhoneAssist.page(intent) !== page || !PhoneAssist.policy(this).permits(page)) return false
        val source = (page as? PhoneAssistPage.Pick)?.guide ?: return true
        return Build.VERSION.SDK_INT >= 30 &&
            source.account === DashboardSessions.get(this).account && source.account.api.hasSession() &&
            source.authentication == source.account.api.nativeGateway.authenticationGeneration
    }

    override fun onDestroy() {
        if (isFinishing) PhoneAssist.dismiss(intent)
        super.onDestroy()
    }

    private fun openTarget(
        target: PhoneAssistTarget?,
        page: PhoneAssistPage.Pick,
        goal: GuideGoal? = null,
    ) {
        if (isFinishing || !permitted(page)) {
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
            val grant = goal?.grant ?: return
            if (service.guiding || !grant.valid || !PhoneAssist.policy(this).canRead) return
            if (target != null && target.pkg !in grant.apps) return
            if (!source.authorized()) {
                PhoneAssist.notice(this, "请在「自动化」里重新选择 Bot 或模型")
                finish()
                return
            }
            ScreenGuideSession(service, source, target, goal)
        }
        if (!service.begin(target, page.reply, client = controller, action = page.action)) {
            PhoneAssist.notice(this, "暂时无法打开协助，请重试")
            resumeVersion++
            return
        }
        try {
            target?.launch(this)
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
