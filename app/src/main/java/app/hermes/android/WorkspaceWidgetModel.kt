package app.hermes.android

import okio.ByteString.Companion.encodeUtf8

internal const val WIDGET_MESSAGES = "messages"
internal const val WIDGET_NEW = "new"

internal enum class WidgetReason { Approval, Input, Result, Failed }

/** A one-way projection. No message text, session titles, avatar bitmaps or action payloads. */
internal class WidgetConversation(
    val key: String,
    val profile: String,
    val time: Long,
    val unread: Int,
    val reason: WidgetReason?,
    val group: Boolean = false,
    val archived: Boolean = false,
)

internal data class WidgetShortcut(
    val label: String,
    val token: String,
    val reason: WidgetReason? = null,
) {
    override fun toString() = "WidgetShortcut($reason)"
}

internal data class WorkspaceWidgetState(
    val bots: List<WidgetShortcut> = emptyList(),
    val items: List<WidgetShortcut> = emptyList(),
    val unread: Int = 0,
    val newChat: String = WIDGET_NEW,
) {
    override fun toString() = "WorkspaceWidgetState(bots=${bots.size},items=${items.size})"
}

// Bind each launch to the account, Bot and destination it showed. Widget hosts get only opaque tokens.
internal fun widgetOwner(account: String): String = "widget:$account".encodeUtf8().sha256().hex().take(16)

internal fun widgetToken(
    account: String,
    profile: String,
    row: String? = null,
): String {
    val target = listOfNotNull(account, profile, row).joinToString("") { "${it.length}:$it" }
    return widgetOwner(account) + target.encodeUtf8().sha256().hex().take(48)
}

private fun String.widgetLabel(): String {
    val line = filterNot { it.isISOControl() || it in '\u202A'..'\u202E' || it in '\u2066'..'\u2069' }.trim()
    return line.substring(0, line.offsetByCodePoints(0, minOf(32, line.codePointCount(0, line.length))))
}

internal fun workspaceWidgetState(
    account: String,
    preferred: String?,
    labels: Map<String, String>,
    rows: List<WidgetConversation>,
    minimal: Boolean,
    unread: Int? = null,
): WorkspaceWidgetState {
    if (account.isBlank()) return WorkspaceWidgetState()
    val bots =
        labels
            .mapValues { (_, label) -> label.widgetLabel() }
            .filter { it.key.isNotBlank() && it.value.isNotEmpty() }
    if (bots.isEmpty()) return WorkspaceWidgetState()
    val visible = rows.filter { it.profile in bots && !(minimal && it.group) }.distinctBy { it.key }
    val active = visible.filterNot { it.archived }
    val recent = active.filterNot { it.group }.groupBy { it.profile }
    val last = recent.mapValues { (_, conversations) -> conversations.maxBy { it.time } }
    val chosen =
        bots.keys
            .sortedWith(
                compareByDescending<String> { it == preferred }
                    .thenByDescending { recent[it]?.size ?: 0 }
                    .thenByDescending { last[it]?.time ?: 0L },
            ).take(2)
    val shortcuts =
        chosen.map { profile ->
            WidgetShortcut(bots.getValue(profile), widgetToken(account, profile, last[profile]?.key))
        }
    val items =
        active
            .filter { it.reason != null }
            .sortedWith(
                compareBy<WidgetConversation> {
                    when (it.reason) {
                        WidgetReason.Approval -> 0
                        WidgetReason.Input -> 1
                        else -> 2
                    }
                }.thenByDescending { it.time },
            ).take(2)
            .map { WidgetShortcut(bots.getValue(it.profile), widgetToken(account, it.profile, it.key), it.reason) }
    val count = if (minimal || unread == null) visible.sumOf { it.unread } else unread
    return WorkspaceWidgetState(
        bots = shortcuts,
        items = items,
        unread = count.coerceAtLeast(0),
        newChat = chosen.firstOrNull()?.let { widgetToken(account, it) } ?: WIDGET_NEW,
    )
}
