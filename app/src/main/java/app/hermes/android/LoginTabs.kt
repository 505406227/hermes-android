package app.hermes.android

import android.content.ActivityNotFoundException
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

/** A single login surface shared by Dashboard PKCE and the local model provider's device flow. */
internal class LoginTabs(
    private val activity: ComponentActivity,
) : LoginBrowser,
    DefaultLifecycleObserver {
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
        if (!url.isHttps || url.username.isNotEmpty() || url.password.isNotEmpty()) {
            throw NativeSignInException("授权地址无效，请重试。")
        }
        if (active != null) throw NativeSignInException("已有授权页打开，请先完成或取消本次授权。")
        if (activity.isFinishing || !activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
            throw NativeSignInException("登录已中断，请重试。")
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
                        throw NativeSignInException("登录已中断，请重试。")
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
                                "选择浏览器",
                            ).putExtra(Intent.EXTRA_INITIAL_INTENTS, choices.drop(1).toTypedArray())
                    }
                activity.startActivity(intent)
                Toast.makeText(activity, "浏览器不支持应用内标签页。授权后请返回 Hermes。", Toast.LENGTH_LONG).show()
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
            throw NativeSignInException("未找到可用的系统浏览器，请安装或启用浏览器后重试。")
        } catch (_: SecurityException) {
            throw NativeSignInException("系统未允许打开浏览器，请检查浏览器设置后重试。")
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
