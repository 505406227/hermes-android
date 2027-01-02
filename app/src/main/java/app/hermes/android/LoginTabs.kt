package app.hermes.android

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.browser.customtabs.CustomTabsClient
import androidx.browser.customtabs.CustomTabsIntent
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import okhttp3.HttpUrl

/** Activity results report dismissal only. Neither their data nor their result code can authorize an account. */
internal fun interface LoginBrowser {
    suspend fun open(
        url: HttpUrl,
        dismissed: () -> Unit,
    ): LoginWindow
}

internal class LoginWindow(
    val inApp: Boolean,
    private val finish: () -> Unit,
) : AutoCloseable {
    private var closed = false

    override fun close() {
        if (closed) return
        closed = true
        finish()
    }
}

internal data class LoginTabStrings(
    val invalidUrl: String,
    val alreadyOpen: String,
    val interrupted: String,
    val chooseBrowser: String,
    val noCustomTabsToast: String,
    val noBrowserFound: String,
    val browserBlocked: String,
)

internal fun loginTabStrings(
    context: Context,
    locale: HermesLocale,
): LoginTabStrings {
    val resources = context.forHermesLocale(locale).resources
    return LoginTabStrings(
        invalidUrl = resources.getString(R.string.sys_misc_login_tab_invalid_url),
        alreadyOpen = resources.getString(R.string.sys_misc_login_tab_already_open),
        interrupted = resources.getString(R.string.sys_misc_login_tab_interrupted),
        chooseBrowser = resources.getString(R.string.sys_misc_login_tab_choose_browser),
        noCustomTabsToast = resources.getString(R.string.sys_misc_login_tab_no_custom_tabs_toast),
        noBrowserFound = resources.getString(R.string.sys_misc_login_tab_no_browser_found),
        browserBlocked = resources.getString(R.string.sys_misc_login_tab_browser_blocked),
    )
}

internal fun loginTabStrings(locale: HermesLocale): LoginTabStrings =
    when (locale) {
        HermesLocale.ZH_CN ->
            LoginTabStrings(
                invalidUrl = "授权地址无效，请重试。",
                alreadyOpen = "已有授权页打开，请先完成或取消本次授权。",
                interrupted = "登录已中断，请重试。",
                chooseBrowser = "选择浏览器",
                noCustomTabsToast = "浏览器不支持应用内标签页。授权后请返回 Hermes。",
                noBrowserFound = "未找到可用的系统浏览器，请安装或启用浏览器后重试。",
                browserBlocked = "系统未允许打开浏览器，请检查浏览器设置后重试。",
            )
        HermesLocale.AR ->
            LoginTabStrings(
                invalidUrl = "عنوان التفويض غير صالح. يُرجى إعادة المحاولة.",
                alreadyOpen = "هناك صفحة تفويض مفتوحة بالفعل. أكملها أو ألغها أولًا.",
                interrupted = "تمت مقاطعة تسجيل الدخول. يُرجى إعادة المحاولة.",
                chooseBrowser = "اختر متصفحًا",
                noCustomTabsToast = "لا يدعم هذا المتصفح علامات التبويب داخل التطبيق. ارجع إلى Hermes بعد التفويض.",
                noBrowserFound = "لم يُعثر على متصفح نظام متاح. ثبّت متصفحًا أو فعّله ثم أعد المحاولة.",
                browserBlocked = "لم يسمح النظام بفتح المتصفح. تحقّق من إعدادات المتصفح ثم أعد المحاولة.",
            )
        else ->
            LoginTabStrings(
                invalidUrl = "Invalid authorization URL. Please try again.",
                alreadyOpen = "An authorization page is already open. Finish or cancel it first.",
                interrupted = "Sign-in was interrupted. Please try again.",
                chooseBrowser = "Choose a browser",
                noCustomTabsToast = "This browser does not support in-app tabs. Return to Hermes after authorizing.",
                noBrowserFound = "No system browser found. Install or enable a browser and try again.",
                browserBlocked = "The system blocked opening the browser. Check browser settings and try again.",
            )
    }

internal fun localizeLoginTabMessage(
    context: Context,
    message: String?,
    locale: HermesLocale,
): String? {
    if (message == null) return null
    val target = loginTabStrings(context, locale)
    val catalogs =
        HermesLocale.explicitLocales.map { loginTabStrings(context, it) } +
            listOf(
                loginTabStrings(HermesLocale.ZH_CN),
                loginTabStrings(HermesLocale.EN),
                loginTabStrings(HermesLocale.AR),
            )
    return when {
        catalogs.any { it.invalidUrl == message } -> target.invalidUrl
        catalogs.any { it.alreadyOpen == message } -> target.alreadyOpen
        catalogs.any { it.interrupted == message } -> target.interrupted
        catalogs.any { it.noBrowserFound == message } -> target.noBrowserFound
        catalogs.any { it.browserBlocked == message } -> target.browserBlocked
        else -> message
    }
}

internal fun localizeLoginTabMessage(
    message: String?,
    locale: HermesLocale,
): String? {
    if (message == null) return null
    val target = loginTabStrings(locale)
    val catalogs =
        listOf(
            loginTabStrings(HermesLocale.ZH_CN),
            loginTabStrings(HermesLocale.EN),
            loginTabStrings(HermesLocale.AR),
        )
    return when {
        catalogs.any { it.invalidUrl == message } -> target.invalidUrl
        catalogs.any { it.alreadyOpen == message } -> target.alreadyOpen
        catalogs.any { it.interrupted == message } -> target.interrupted
        catalogs.any { it.noBrowserFound == message } -> target.noBrowserFound
        catalogs.any { it.browserBlocked == message } -> target.browserBlocked
        else -> message
    }
}

/** A single login surface shared by Dashboard PKCE and the local model provider's device flow. */
internal class LoginTabs(
    private val activity: ComponentActivity,
) : LoginBrowser,
    DefaultLifecycleObserver {
    private fun currentLocale(): HermesLocale {
        val main = activity as? MainActivity
        main
            ?.localeManager
            ?.effectiveLocale
            ?.value
            ?.let { return it }
        val locales = activity.resources.configuration.locales
        return resolveEffectiveLocale(HermesLocale.SYSTEM, List(locales.size()) { locales[it] })
    }

    private class Visit(
        val request: Int,
        val dismissed: () -> Unit,
        val connection: LoginTabConnection?,
    )

    private var active: Visit? = null
    private var nextRequest = FIRST_REQUEST

    init {
        activity.lifecycle.addObserver(this)
    }

    override fun onDestroy(owner: LifecycleOwner) {
        active?.let { returned(it.request) }
    }

    // The platform's finishActivity requires the same request code. ActivityResultLauncher
    // does not expose it. Keep these below the AndroidX registry's 0x10000 lower bound.
    @Suppress("DEPRECATION")
    override suspend fun open(
        url: HttpUrl,
        dismissed: () -> Unit,
    ): LoginWindow {
        val strings = loginTabStrings(activity, currentLocale())
        if (!url.isHttps || url.username.isNotEmpty() || url.password.isNotEmpty()) {
            throw NativeSignInException(strings.invalidUrl)
        }
        if (active != null) throw NativeSignInException(strings.alreadyOpen)
        if (activity.isFinishing || !activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
            throw NativeSignInException(strings.interrupted)
        }
        val uri = Uri.parse(url.toString())
        try {
            // Query a neutral site, never the user's server or authorization URL. Restrict the
            // recipient to a browser, not another app that handles links for a specific site.
            val probe = Intent(Intent.ACTION_VIEW, Uri.parse("https://example.invalid/")).addCategory(Intent.CATEGORY_BROWSABLE)
            val manager = activity.packageManager
            val flags =
                PackageManager.ResolveInfoFlags.of(
                    (PackageManager.MATCH_DEFAULT_ONLY or PackageManager.GET_RESOLVED_FILTER).toLong(),
                )
            val browsers =
                manager
                    .queryIntentActivities(probe, flags)
                    .filter { it.filter?.countDataAuthorities() == 0 }
                    .mapNotNull { it.activityInfo?.takeIf { activity -> activity.exported }?.packageName }
                    .distinct()
            if (browsers.isEmpty()) throw ActivityNotFoundException()
            val preferred = manager.resolveActivity(probe, flags)?.activityInfo?.packageName
            val ordered = browsers.sortedByDescending { it == preferred }
            val provider = CustomTabsClient.getPackageName(activity, ordered, true)
            val connection = provider?.let { LoginTabConnection(activity.applicationContext, it) }
            val visit = Visit(nextRequest, dismissed, connection)
            nextRequest = if (nextRequest == LAST_REQUEST) FIRST_REQUEST else nextRequest + 1
            if (provider != null && connection != null) {
                active = visit
                var launched = false
                try {
                    val session = connection.session()
                    if (session == null) connection.close()
                    currentCoroutineContext().ensureActive()
                    // A delayed service connection must not open over a new task or a cancelled visit.
                    if (active !== visit || activity.isFinishing || !activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                        throw NativeSignInException(strings.interrupted)
                    }
                    val intent =
                        CustomTabsIntent
                            .Builder(session)
                            .setShowTitle(true)
                            .setShareState(CustomTabsIntent.SHARE_STATE_OFF)
                            .setSendToExternalDefaultHandlerEnabled(false)
                            .build()
                            .intent
                            .setPackage(provider)
                            .setData(uri)
                            .addCategory(Intent.CATEGORY_BROWSABLE)
                    if (session != null) intent.attachLoginTabService(activity)
                    activity.startActivityForResult(intent, visit.request)
                    launched = true
                } finally {
                    if (!launched) {
                        if (active === visit) active = null
                        connection.close()
                    }
                }
            } else {
                // A standalone browser can move the URL to an existing task. Never close that
                // task, or treat its immediate RESULT_CANCELED as an authorization refusal.
                val choices = ordered.map { Intent(probe).setData(uri).setPackage(it) }
                val intent =
                    if (choices.size == 1 || ordered.first() == preferred) {
                        choices.first()
                    } else {
                        Intent
                            .createChooser(
                                choices.first(),
                                strings.chooseBrowser,
                            ).putExtra(Intent.EXTRA_INITIAL_INTENTS, choices.drop(1).toTypedArray())
                    }
                activity.startActivity(intent)
                Toast.makeText(activity, strings.noCustomTabsToast, Toast.LENGTH_LONG).show()
                active = visit
            }
            return LoginWindow(provider != null) {
                if (active === visit) {
                    active = null
                    visit.connection?.close()
                    if (provider != null) {
                        activity.finishActivity(visit.request)
                        returnFromForwardedLoginTab(activity, provider)
                    }
                }
            }
        } catch (_: ActivityNotFoundException) {
            throw NativeSignInException(strings.noBrowserFound)
        } catch (_: SecurityException) {
            throw NativeSignInException(strings.browserBlocked)
        }
    }

    fun returned(request: Int) {
        val visit = active?.takeIf { it.request == request } ?: return
        active = null
        visit.connection?.close()
        visit.dismissed()
    }

    fun save(state: Bundle) {
        state.putInt(NEXT, nextRequest)
        if (active != null) state.putBoolean(PENDING, true)
    }

    fun restore(state: Bundle?): Boolean {
        nextRequest = state?.getInt(NEXT, FIRST_REQUEST) ?: FIRST_REQUEST
        // The verifier, listener, short code and authorization URL are deliberately memory-only.
        return state?.getBoolean(PENDING) == true
    }

    private companion object {
        const val FIRST_REQUEST = 0x6000
        const val LAST_REQUEST = 0x7fff
        const val NEXT = "hermes.login.next"
        const val PENDING = "hermes.login.pending"
    }
}
