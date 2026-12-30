package app.hermes.android

import android.os.Bundle
import android.view.KeyEvent
import android.view.MotionEvent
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
        PhoneAssistService.initStoppedAutonomousStore(this)
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
        val page = PhoneAssist.page(intent)
        if (page !is PhoneAssistPage.Pick && page !is PhoneAssistPage.Preview) {
            finish()
            return
        }
        setContent {
            // Anti-self-escalation guard: block automated reads/clicks while this setup/preview screen is open.
            SelfAppControlGuard.ProtectScreen()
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
                            val stoppedRevision = PhoneAssistService.stoppedAutonomousRevision
                            val autonomousActive =
                                remember(source, resumeVersion, stoppedRevision) {
                                    val store = MobileGrantStore.forContext(this@PhoneAssistActivity)
                                    val subjects =
                                        resolveAllScreenControlGrantSubjects(
                                            this@PhoneAssistActivity,
                                            source.account.api,
                                            source.account,
                                            source.profile,
                                        )
                                    val primarySubject =
                                        resolveScreenControlGrantSubject(
                                            this@PhoneAssistActivity,
                                            source.account.api,
                                            source.account,
                                            source.profile,
                                        )
                                    evaluateScreenControlHealth(
                                        store = store,
                                        subjects = subjects,
                                        primarySubject = primarySubject,
                                        stoppedKeyCheck = { grant, guide ->
                                            isScreenControlGrantStopped(
                                                accountIdentity = source.account.storage.identity,
                                                profile = source.profile,
                                                grant = grant,
                                                guide = guide,
                                            )
                                        },
                                    ).health == PhoneControlGrantHealth.FullActive
                                }
                            GuideSetup(
                                bot = source.displayName,
                                location = if (api.phone != null) "本机" else api.origin.host,
                                serviceEnabled = rememberPhoneAssistEnabled(resumeVersion),
                                route = route,
                                retryRoute = { retry++ },
                                resumeVersion = resumeVersion,
                                back = ::finish,
                                openSettings = { PhoneAssist.openSettings(this) },
                                loadTargets = { withContext(Dispatchers.IO) { phoneAssistTargets(this@PhoneAssistActivity) } },
                                autonomousActive = autonomousActive,
                                currentAccountIdentity = source.account.storage.identity,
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

    override fun dispatchTouchEvent(ev: MotionEvent?): Boolean {
        if (ev != null && shouldNoteSelfAppTouchAction(ev.actionMasked)) {
            PhoneAssistService.noteSelfAppUserInteraction()
        }
        return super.dispatchTouchEvent(ev)
    }

    override fun dispatchGenericMotionEvent(ev: MotionEvent?): Boolean {
        if (ev != null && shouldNoteSelfAppGenericMotionAction(ev.actionMasked)) {
            PhoneAssistService.noteSelfAppUserInteraction()
        }
        return super.dispatchGenericMotionEvent(ev)
    }

    override fun dispatchTrackballEvent(ev: MotionEvent?): Boolean {
        if (ev != null && shouldNoteSelfAppTrackballAction(ev.actionMasked)) {
            PhoneAssistService.noteSelfAppUserInteraction()
        }
        return super.dispatchTrackballEvent(ev)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (shouldNoteSelfAppKeyAction(event.action)) {
            PhoneAssistService.noteSelfAppUserInteraction()
        }
        return super.dispatchKeyEvent(event)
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
                val primarySubject = resolveScreenControlGrantSubject(this, source.account.api, source.account, source.profile)
                val isFullActive =
                    evaluateScreenControlHealth(
                        store = store,
                        subjects = subjects,
                        primarySubject = primarySubject,
                        stoppedKeyCheck = { grant, guide ->
                            isScreenControlGrantStopped(
                                accountIdentity = source.account.storage.identity,
                                profile = source.profile,
                                grant = grant,
                                guide = guide,
                            )
                        },
                    ).health == PhoneControlGrantHealth.FullActive
                if (isFullActive) {
                    PhoneAssist.notice(this, "已在设置中开启「允许操控手机」")
                    finish()
                    return
                }
                if (service.guiding) {
                    PhoneAssist.notice(this, "当前已有手机操控会话正在运行")
                    return
                }
                if (!grant.valid) return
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
