package app.hermes.android

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.util.SizeF
import android.view.View
import android.widget.RemoteViews
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

class WorkspaceWidgetProvider : AppWidgetProvider() {
    override fun onReceive(
        context: Context,
        intent: Intent?,
    ) {
        if (intent == null) return
        super.onReceive(context, intent)
        if (intent.action == Intent.ACTION_LOCALE_CHANGED) {
            WorkspaceWidgets.refresh(context, redraw = true)
        }
    }

    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray,
    ) = WorkspaceWidgets.refresh(context, redraw = true)

    override fun onAppWidgetOptionsChanged(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetId: Int,
        newOptions: Bundle,
    ) = WorkspaceWidgets.refresh(context, redraw = true)

    override fun onDeleted(
        context: Context,
        appWidgetIds: IntArray,
    ) = WorkspaceWidgets.refresh(context)

    override fun onDisabled(context: Context) = WorkspaceWidgets.detach()
}

/** Process-local, redacted view only. The logged-in account revokes it even after the activity leaves. */
internal object WorkspaceWidgets {
    private var ids = intArrayOf()
    private var last: WorkspaceWidgetState? = null
    private var lastLocale: HermesLocale? = null
    private var owner: DashboardAccount? = null
    private var release: (() -> Unit)? = null
    private var initialized = false
    var enabled by mutableStateOf(false)
        private set

    fun refresh(
        context: Context,
        redraw: Boolean = false,
        locale: HermesLocale? = null,
    ) {
        val manager = AppWidgetManager.getInstance(context) ?: return
        val found = manager.getAppWidgetIds(ComponentName(context, WorkspaceWidgetProvider::class.java))
        initialized = true
        if (found.isEmpty()) return detach()
        val changed = !found.contentEquals(ids)
        val resolved = locale ?: resolveTakeoverLocale(context)
        ids = found
        enabled = true
        if (redraw || changed || lastLocale != resolved) render(context, resolved)
    }

    fun detach() {
        release?.invoke()
        release = null
        owner = null
        last = null
        lastLocale = null
        ids = intArrayOf()
        enabled = false
    }

    fun clear(context: Context) {
        if (context is MainActivity) context.intent?.let { take(context, it) }
        if (!initialized) refresh(context)
        if (owner == null && last == null) return
        release?.invoke()
        release = null
        owner = null
        last = null
        lastLocale = null
        if (enabled) render(context, resolveTakeoverLocale(context))
    }

    fun publish(
        context: Context,
        account: DashboardAccount,
        state: WorkspaceWidgetState,
        locale: HermesLocale? = null,
    ) {
        if (!enabled) return
        val app = context.applicationContext
        if (owner !== account) {
            release?.invoke()
            owner = account
            last = null
            lastLocale = null
            release = account.attachView { if (owner === account) clear(app) }
        }
        val resolved = locale ?: resolveTakeoverLocale(app)
        if (last == state && lastLocale == resolved) return
        last = state
        render(app, resolved)
    }

    private fun render(
        context: Context,
        locale: HermesLocale,
    ) {
        try {
            draw(context, locale)
        } catch (_: RuntimeException) {
            // A launcher can disappear between discovery and publishing. Never interrupt account revocation.
            last = null
            lastLocale = null
        }
    }

    private fun draw(
        context: Context,
        locale: HermesLocale,
    ) {
        val manager = AppWidgetManager.getInstance(context) ?: return
        val data = last ?: WorkspaceWidgetState()
        val layout = WorkspaceWidgetViews(context, data, locale)
        val sizes =
            mapOf(
                SizeF(180f, 48f) to layout.views(wide = false, tall = false),
                SizeF(264f, 48f) to layout.views(wide = true, tall = false),
                SizeF(180f, 104f) to layout.views(wide = false, tall = true),
                SizeF(264f, 104f) to layout.views(wide = true, tall = true),
            )
        manager.updateAppWidget(ids, RemoteViews(sizes))
        lastLocale = locale
    }

    private fun prefix(context: Context) = context.packageName + ".WORKSPACE_WIDGET."

    fun take(
        context: Context,
        intent: Intent,
    ): String? {
        val action = intent.action?.takeIf { it.startsWith(prefix(context)) } ?: return null
        intent.action = null
        val token = action.removePrefix(prefix(context))
        if (token != WIDGET_MESSAGES && token != WIDGET_NEW && !token.matches(Regex("[0-9a-f]{64}"))) return null
        return token
    }

    fun click(
        context: Context,
        token: String,
    ): PendingIntent {
        val intent =
            Intent(context, MainActivity::class.java)
                .setAction(prefix(context) + token)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        return PendingIntent.getActivity(context, 0, intent, PendingIntent.FLAG_IMMUTABLE)
    }
}

private class WorkspaceWidgetViews(
    private val context: Context,
    private val content: WorkspaceWidgetState,
    locale: HermesLocale,
) {
    private val res = context.forHermesLocale(locale).resources
    private val actions = mutableMapOf<String, PendingIntent>()

    private fun RemoteViews.button(
        id: Int,
        token: String,
        description: String,
    ) {
        setOnClickPendingIntent(id, actions.getOrPut(token) { WorkspaceWidgets.click(context, token) })
        setContentDescription(id, description)
    }

    private fun RemoteViews.visible(
        id: Int,
        show: Boolean,
    ) = setViewVisibility(id, if (show) View.VISIBLE else View.GONE)

    fun views(
        wide: Boolean,
        tall: Boolean,
    ): RemoteViews =
        RemoteViews(context.packageName, R.layout.workspace_widget).apply {
            val count = content.unread
            val messagesLabel = res.getString(R.string.workspace_widget_messages)
            visible(R.id.widget_unread, count > 0)
            setTextViewText(R.id.widget_unread, if (count > 99) "99+" else count.toString())
            button(
                R.id.widget_messages,
                WIDGET_MESSAGES,
                if (count > 0) {
                    res.getQuantityString(R.plurals.workspace_widget_messages_unread, count, count)
                } else {
                    messagesLabel
                },
            )
            button(R.id.widget_new, content.newChat, res.getString(R.string.workspace_widget_new))
            val first = content.bots.firstOrNull()
            setTextViewText(R.id.widget_primary, first?.label ?: res.getString(R.string.workspace_widget_brand))
            button(R.id.widget_primary, first?.token ?: WIDGET_MESSAGES, first?.label ?: messagesLabel)
            val second = content.bots.getOrNull(1)?.takeIf { wide }
            visible(R.id.widget_secondary, second != null)
            visible(R.id.widget_divider, second != null)
            setTextViewText(R.id.widget_secondary, second?.label.orEmpty())
            button(R.id.widget_secondary, second?.token ?: WIDGET_MESSAGES, second?.label.orEmpty())
            val expanded = tall && content.items.isNotEmpty()
            visible(R.id.widget_items, expanded)
            val firstItem = content.items.firstOrNull()?.takeIf { expanded }
            val other = content.items.getOrNull(1)?.takeIf { expanded }
            visible(R.id.widget_second, other != null)
            item(R.id.widget_first, R.id.widget_first_icon, R.id.widget_first_text, firstItem, wide)
            item(R.id.widget_second, R.id.widget_second_icon, R.id.widget_second_text, other, wide)
        }

    private fun RemoteViews.item(
        view: Int,
        icon: Int,
        title: Int,
        shortcut: WidgetShortcut?,
        wide: Boolean,
    ) {
        // RemoteViews may be reapplied to an existing host tree. Clear hidden text and click targets too.
        if (shortcut == null) {
            setTextViewText(title, "")
            button(view, WIDGET_MESSAGES, "")
            return
        }
        val (symbol, labelRes) =
            when (shortcut.reason) {
                WidgetReason.Approval -> R.drawable.workspace_widget_approval to R.string.workspace_widget_reason_approval
                WidgetReason.Input -> R.drawable.ic_comment to R.string.workspace_widget_reason_input
                WidgetReason.Result -> R.drawable.ic_check to R.string.workspace_widget_reason_result
                WidgetReason.Failed -> R.drawable.ic_inbox to R.string.workspace_widget_reason_failed
                null -> return
            }
        val label = res.getString(labelRes)
        setImageViewResource(icon, symbol)
        setTextViewText(
            title,
            if (wide) res.getString(R.string.workspace_widget_item_title, label, shortcut.label) else label,
        )
        button(view, shortcut.token, res.getString(R.string.workspace_widget_item_cd, shortcut.label, label))
    }
}
