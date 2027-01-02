package app.hermes.android

import android.content.Context
import android.content.res.Resources
import androidx.annotation.StringRes

/** Display text only. A locale change must not invalidate a running search or change its scope. */
internal class SessionSidebarLabels(
    private val locale: HermesLocale,
    private val resources: Resources,
) {
    private fun string(
        @StringRes resId: Int,
    ): String = resources.getString(resId)

    private fun number(count: Int): String = if (locale.isRtl) "\u2066$count\u2069" else count.toString()

    val tabs =
        listOf(
            string(R.string.chat_misc_sidebar_tab_private),
            string(R.string.chat_misc_sidebar_tab_groups),
            string(R.string.chat_misc_sidebar_tab_projects),
        )

    val emptyGroups = string(R.string.chat_misc_sidebar_empty_groups)
    val emptyChats = string(R.string.chat_misc_sidebar_empty_chats)
    val chatsUnavailable = string(R.string.chat_misc_sidebar_chats_unavailable)
    val reload = string(R.string.chat_misc_sidebar_reload)
    val emptyArchive = string(R.string.chat_misc_sidebar_empty_archive)
    val backToChats = string(R.string.chat_misc_sidebar_back_to_chats)
    val showArchive = string(R.string.chat_misc_sidebar_show_archive)
    val archived = string(R.string.chat_misc_sidebar_archived)
    val localOnly = string(R.string.chat_misc_sidebar_local_only)

    fun rowStatus(status: String): String =
        when (status) {
            "群聊" -> string(R.string.chat_misc_sidebar_row_group_chat)
            "仅查看" -> string(R.string.chat_misc_sidebar_row_view_only)
            "本机草稿" -> string(R.string.chat_misc_sidebar_row_local_draft)
            else ->
                SessionDisplayStatus.entries.firstOrNull { it.label == status }?.let { display ->
                    display.localizedLabel(resources)
                } ?: status
        }

    fun archiveCount(count: Int): String = resources.getString(R.string.chat_misc_sidebar_archive_count, number(count))

    fun localArchiveCount(count: Int): String =
        resources.getString(R.string.chat_misc_sidebar_local_archive_count, number(count))

    fun projectCount(count: Int): String =
        if (count == 0) {
            string(R.string.chat_misc_sidebar_projects_empty)
        } else {
            resources.getString(R.string.chat_misc_sidebar_projects_count, number(count))
        }

    val create = string(R.string.chat_misc_sidebar_create)
    val newProject = string(R.string.chat_misc_sidebar_new_project)
    val manage = string(R.string.chat_misc_sidebar_manage)
    val manageProjects = string(R.string.chat_misc_sidebar_manage_projects)
    val emptyProjects = string(R.string.chat_misc_sidebar_empty_projects)
    val repository = string(R.string.chat_misc_sidebar_repository)
    val unassigned = string(R.string.chat_misc_sidebar_unassigned)
    val expanded = string(R.string.chat_misc_sidebar_expanded)
    val collapsed = string(R.string.chat_misc_sidebar_collapsed)
    val noLinkedChats = string(R.string.chat_misc_sidebar_no_linked_chats)

    fun openProject(name: String): String =
        resources.getString(R.string.chat_misc_sidebar_open_project, locale.isolateTitle(name))

    val searchDevice = string(R.string.chat_misc_sidebar_search_device)
    val searchBoth = string(R.string.chat_misc_sidebar_search_both)
    val clear = string(R.string.chat_misc_sidebar_clear_search)
    val limit = string(R.string.chat_misc_sidebar_search_limit)
    val searchingDevice = string(R.string.chat_misc_sidebar_searching_device)
    val searchServer = string(R.string.chat_misc_sidebar_search_server)
    val searchAll = string(R.string.chat_misc_sidebar_search_all)
    val partial = string(R.string.chat_misc_sidebar_partial)
    val retry = string(R.string.chat_misc_sidebar_retry)
    val retryDevice = string(R.string.chat_misc_sidebar_retry_device)
    val unavailable = string(R.string.chat_misc_sidebar_unavailable)
    val storageHint = string(R.string.chat_misc_sidebar_storage_hint)
    val emptyServer = string(R.string.chat_misc_sidebar_empty_server)
    val emptyPartial = string(R.string.chat_misc_sidebar_empty_partial)
    val emptyDevice = string(R.string.chat_misc_sidebar_empty_device)
    val me = string(R.string.chat_misc_sidebar_me)
    val assistant = string(R.string.chat_misc_sidebar_assistant)

    fun scope(
        selectedProfile: String?,
        botLabels: Map<String, String>,
        participantCount: Int,
        includeExternalChannels: Boolean,
    ): String {
        val range =
            selectedProfile?.let { profile -> locale.isolateTitle(botLabels[profile]?.ifBlank { profile } ?: profile) }
                ?: resources.getQuantityString(
                    R.plurals.chat_misc_sidebar_scope_assistants,
                    participantCount,
                    number(participantCount),
                )
        val channels =
            if (includeExternalChannels) {
                string(R.string.chat_misc_sidebar_scope_channels_all)
            } else {
                string(R.string.chat_misc_sidebar_scope_channels_private)
            }
        return resources.getString(R.string.chat_misc_sidebar_scope_server, range, channels)
    }

    fun chats(count: Int): String = resources.getString(R.string.chat_misc_sidebar_chats_count, number(count))

    fun messages(count: Int): String = resources.getString(R.string.chat_misc_sidebar_messages_count, number(count))

    fun history(suffix: String): String =
        resources.getString(R.string.chat_misc_sidebar_history_tag, locale.isolateTitle(suffix))

    val findEarlier = string(R.string.chat_misc_sidebar_find_earlier)
    val hideEarlier = string(R.string.chat_misc_sidebar_hide_earlier)
    val earlierPage = string(R.string.chat_misc_sidebar_earlier_page)
    val earlierHint = string(R.string.chat_misc_sidebar_earlier_hint)
    val restricted = string(R.string.chat_misc_sidebar_restricted)
    val offline = string(R.string.chat_misc_sidebar_offline)
    val unverified = string(R.string.chat_misc_sidebar_unverified)
    val cancel = string(R.string.chat_misc_sidebar_cancel_loading)
    val retryPage = string(R.string.chat_misc_sidebar_retry_page)
    val chooseChat = string(R.string.chat_misc_sidebar_choose_chat)
    val noneAvailable = string(R.string.chat_misc_sidebar_none_available)
    val deviceMatches = string(R.string.chat_misc_sidebar_device_matches)
    val otherChats = string(R.string.chat_misc_sidebar_other_chats)
    val matched = string(R.string.chat_misc_sidebar_matched)
    val needsConnection = string(R.string.chat_misc_sidebar_needs_connection)
    val atStart = string(R.string.chat_misc_sidebar_at_start)

    fun pages(count: Int): String = resources.getString(R.string.chat_misc_sidebar_pages_read, number(count))

    fun remaining(count: Int): String = resources.getString(R.string.chat_misc_sidebar_remaining_chats, number(count))

    fun earlierResult(
        chat: String?,
        count: Int,
        matches: Int,
        reachedStart: Boolean,
    ): String {
        val title =
            chat?.let(locale::isolateTitle)
                ?: string(R.string.chat_misc_sidebar_selected_chat)
        if (count == 0 && reachedStart) {
            return resources.getString(R.string.chat_misc_sidebar_earlier_result_empty_start, title)
        }
        val resId =
            if (reachedStart) {
                R.string.chat_misc_sidebar_earlier_result_at_start
            } else {
                R.string.chat_misc_sidebar_earlier_result_updated
            }
        return resources.getString(resId, title, number(count), number(matches))
    }
}

internal fun HermesLocale.sidebarLabels(resources: Resources): SessionSidebarLabels = SessionSidebarLabels(this, resources)

internal fun HermesLocale.sidebarLabels(context: Context): SessionSidebarLabels =
    SessionSidebarLabels(this, context.forHermesLocale(this).resources)
