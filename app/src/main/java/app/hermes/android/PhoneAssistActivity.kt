package app.hermes.android

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.LaunchedEffect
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
            HermesAppTheme(remember { HermesThemePreferences.create(applicationContext) }) {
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
                            LaunchedEffect(source) {
                                source.access.awaitRevocation()
                                PhoneAssist.notice(this@PhoneAssistActivity, "授权已变更，请重新选择 Bot")
                                finish()
                            }
                            val network = rememberNetworkRevision(this, lifecycle)
                            LaunchedEffect(source, retry, running, network, resumeVersion) {
                                route = GuideRouteStatus.Checking
                                if (!running) route = source.checkGuideRoute()
                            }
                            val autonomousActive =
                                remember(source, resumeVersion) {
                                    val store = MobileGrantStore.forContext(this@PhoneAssistActivity)
                                    val subjects =
                                        resolveAllScreenControlGrantSubjects(
                                            this@PhoneAssistActivity,
                                            source.account.api,
                                            source.account,
                                            source.profile,
                                        )
                                    hasActivePhoneControlGrant(store, subjects)
                                }
                            GuideSetup(
                                bot = source.displayName,
                                location = if (api.phone != null) "本机" else api.origin.host,
                                serviceEnabled = remember(resumeVersion) { PhoneAssist.isEnabled(this) },
                                route = route,
                                retryRoute = { retry++ },
                                resumeVersion = resumeVersion,
                                back = ::finish,
                                openSettings = { PhoneAssist.openSettings(this) },
                                loadTargets = { withContext(Dispatchers.IO) { phoneAssistTargets(this@PhoneAssistActivity) } },
                                autonomousActive = autonomousActive,
                            ) { target, goal ->
                                if (!autonomousActive && route == GuideRouteStatus.Ready) openTarget(target, page, goal)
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
        return source.account === DashboardSessions.get(this).account &&
            source.authorized()
    }

    override fun onDestroy() {
        if (isFinishing) PhoneAssist.dismiss(intent)
        super.onDestroy()
    }

    private fun openTarget(
        target: PhoneAssistTarget?,
        page: PhoneAssistPage.Pick,
        grant: GuideGrant? = null,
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
        val controller =
            page.guide?.let { source ->
                grant ?: return
                val store = MobileGrantStore.forContext(this)
                val subjects = resolveAllScreenControlGrantSubjects(this, source.account.api, source.account, source.profile)
                if (hasActivePhoneControlGrant(store, subjects)) {
                    PhoneAssist.notice(this, "已在设置中开启「允许操控手机」")
                    finish()
                    return
                }
                if (service.guiding || !grant.valid) return
                if (target != null && target.pkg !in grant.apps) return
                if (!source.authorized()) {
                    PhoneAssist.notice(this, "请重新选择 Bot")
                    finish()
                    return
                }
                ScreenGuideSession(service, source, grant)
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
