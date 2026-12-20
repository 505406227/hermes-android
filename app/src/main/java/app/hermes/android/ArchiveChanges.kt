package app.hermes.android

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

internal data class ArchiveTarget(
    val profile: String,
    val id: String,
    val group: Boolean,
) {
    companion object {
        fun from(item: SessionSidebarItem): ArchiveTarget? {
            if (item.key.startsWith("group:")) {
                val bot = item.resolvedProfileName() ?: return null
                if (!item.key.startsWith("group:${bot.length}:$bot:")) return null
                return ArchiveTarget(bot, item.key, true)
            }
            val (bot, id) = resolveSidebarPhysicalSessionId(item) ?: return null
            val ids = item.sessionIds + item.directoryEntry?.allKnownKeys().orEmpty()
            if (ids.any { it.sessionProfile() != bot } || id.isBlank()) return null
            return ArchiveTarget(bot, id, false)
        }
    }
}

internal enum class ShelfAction(
    val label: String,
    val archived: Boolean? = null,
    val pinned: Boolean? = null,
) {
    Archive("归档", archived = true),
    Restore("恢复", archived = false),
    Pin("置顶", pinned = true),
    Unpin("取消置顶", pinned = false),
}

internal data class ShelfChange(
    val target: ArchiveTarget,
    val row: SessionSidebarItem,
    val action: ShelfAction,
    val order: Long,
    val grant: Long,
    val previous: SessionShelf?,
    val saving: Boolean = true,
    val failure: String? = null,
    val serverApplied: Boolean = false,
) {
    val undo get() = !saving && failure == null && action == ShelfAction.Archive
    val summary get() =
        when {
            saving -> "正在${action.label}"
            failure != null -> "${action.label}失败"
            else -> "已归档"
        } + " · " + row.title.ifBlank { "未命名会话" }
}

/** Each account owns a short history. Compare operation objects, not just names or session ids:
 * a late completion for an earlier request must never replace or dismiss a later action. */
internal class ArchiveChanges {
    var items by mutableStateOf(emptyList<ShelfChange>())
        private set
    private var sequence = 0L
    private val restrictions = mutableStateMapOf<ArchiveTarget, Pair<Long, ControlIssue>>()
    private val routes = mutableStateMapOf<String, Long>()

    fun route(profile: String) = routes[profile] ?: 0L

    fun reconnected(profile: String) {
        routes[profile] = route(profile) + 1L
        restrictions.keys.removeAll { it.profile == profile }
    }

    fun restrict(
        change: ShelfChange,
        route: Long,
        issue: ControlIssue,
    ) {
        if (!change.target.group && current(change) && this.route(change.target.profile) == route) {
            restrictions[change.target] = change.grant to issue
        }
    }

    fun restriction(
        target: ArchiveTarget,
        grant: Long,
    ): ControlIssue? = restrictions[target]?.takeIf { it.first == grant }?.second

    val notices get() = items.filterNot { it.saving }

    fun current(change: ShelfChange) = items.any { it === change }

    fun begin(
        row: SessionSidebarItem,
        action: ShelfAction,
        grant: Long,
        previous: SessionShelf?,
    ): ShelfChange? {
        val target = ArchiveTarget.from(row) ?: return null
        if (items.any {
                it.target == target &&
                    (it.saving || it.undo && action == ShelfAction.Archive)
            }
        ) {
            return null
        }
        val next = ShelfChange(target, row.copy(onSelect = {}), action, ++sequence, grant, previous)
        items = listOf(next) + items.filterNot { it.target == target }
        return next
    }

    fun retry(shown: ShelfChange): ShelfChange? {
        if (shown.saving || !current(shown)) return null
        val next =
            shown.copy(
                action = if (shown.undo) ShelfAction.Restore else shown.action,
                saving = true,
                failure = null,
            )
        replace(shown, next)
        return next
    }

    fun applied(change: ShelfChange): Boolean {
        if (!current(change) || !change.saving) return false
        if (change.action ==
            ShelfAction.Archive
        ) {
            replace(change, change.copy(saving = false, serverApplied = false))
        } else {
            remove(change)
        }
        return true
    }

    fun failed(
        change: ShelfChange,
        reason: String,
        serverApplied: Boolean = false,
    ) {
        if (change.saving && current(change)) {
            replace(
                change,
                change.copy(saving = false, failure = reason, serverApplied = serverApplied),
            )
        }
    }

    private fun replace(
        old: ShelfChange,
        next: ShelfChange,
    ) {
        var completed = 0
        items = items.map { if (it === old) next else it }.filter { it.saving || ++completed <= 8 }
    }

    fun remove(change: ShelfChange) {
        if (current(change)) items = items.filterNot { it === change }
    }

    fun forget(
        profile: String,
        id: String? = null,
    ) {
        restrictions.keys.removeAll { it.profile == profile && (id == null || it.id == id) }
        items =
            items.filterNot { change ->
                val target = change.target
                !target.group &&
                    target.profile == profile &&
                    (
                        id == null ||
                            target.id == id ||
                            profileSessionKey(profile, id) in change.row.sessionIds
                    )
            }
    }

    /** Only a directory read started after this operation can settle it. A missing row
     * on a partial page is not evidence of a restore or deletion. */
    fun reconcile(
        profile: String,
        before: List<ShelfChange>,
        rows: List<DirectorySession>,
    ) {
        for (change in before) {
            if (change.target.group ||
                change.target.profile != profile ||
                !current(change) ||
                change.saving ||
                change.serverApplied
            ) {
                continue
            }
            val id = profileSessionKey(profile, change.target.id)
            val row =
                rows.singleOrNull {
                    it.storedSessionId == id &&
                        it.sessionId.sessionProfile() == profile
                }
                    ?: continue
            when {
                change.undo && !row.archived -> remove(change)
                change.failure != null && change.action == ShelfAction.Archive && row.archived ->
                    replace(change, change.copy(failure = null))
                change.failure != null &&
                    (
                        change.action.archived == row.archived ||
                            change.action.pinned == row.pinned
                    ) ->
                    remove(change)
            }
        }
    }
}

internal fun ShelfChange.names(session: SessionState): Boolean {
    if (session.botProfile != target.profile || session.previewUnavailable) return false
    if (target.group) return session.hostedRoomKey == target.id
    val actual = session.knownSessionKeys()
    return session.hostedRoomKey == null &&
        (
            profileSessionKey(target.profile, target.id) in actual ||
                row.sessionIds.any(actual::contains)
        )
}

internal class ShelfActions(
    private val history: ArchiveChanges,
    private val organization: SessionOrganization,
    private val sprint: SprintWorkspaceController,
    private val auth: Int,
    private val grant: (String) -> Long?,
    private val allowed: (ArchiveTarget) -> Boolean,
    private val directoryIssue: () -> ControlIssue?,
    private val changed: (String) -> Unit,
    private val onUnauthorized: (Int) -> Unit,
) {
    /** All menus, gestures and delayed undo callbacks use the same current authority. */
    fun issue(row: SessionSidebarItem): ControlIssue? {
        val target = ArchiveTarget.from(row) ?: return ControlIssue.Missing
        val currentGrant = grant(target.profile) ?: return ControlIssue.Denied
        if (!allowed(target)) return ControlIssue.Denied
        if (target.group) return null
        if (sprint.isDirectoryDenied(target.profile) ||
            sprint.isPhysicalSessionDenied(target.profile, target.id) ||
            (row.sessionIds + row.directoryEntry?.allKnownKeys().orEmpty())
                .any { sprint.isPhysicalSessionDenied(target.profile, it) }
        ) {
            return ControlIssue.Denied
        }
        return directoryIssue() ?: history.restriction(target, currentGrant)
    }

    fun retained(change: ShelfChange): Boolean {
        val target = change.target
        if (grant(target.profile) != change.grant || !allowed(target)) return false
        if (target.group) {
            return !change.undo ||
                organization.entries.any {
                    it.shelf == SessionShelf.Archived &&
                        it.matches(change.row)
                }
        }
        return !sprint.isDirectoryDenied(target.profile) &&
            (
                change.row.sessionIds +
                    change.row.directoryEntry
                        ?.allKnownKeys()
                        .orEmpty()
            ).none { sprint.isPhysicalSessionDenied(target.profile, it) } &&
            !sprint.isPhysicalSessionDenied(target.profile, target.id)
    }

    fun archive(
        item: SessionSidebarItem,
        archived: Boolean,
    ) = begin(item, if (archived) ShelfAction.Archive else ShelfAction.Restore)

    fun pin(
        item: SessionSidebarItem,
        pinned: Boolean,
    ) = begin(item, if (pinned) ShelfAction.Pin else ShelfAction.Unpin)

    private fun begin(
        item: SessionSidebarItem,
        action: ShelfAction,
    ) {
        if (issue(item) != null) return
        val owner = item.resolvedProfileName() ?: return
        val previous = organization.entries.firstOrNull { it.matches(item) }?.shelf
        val change = history.begin(item, action, grant(owner) ?: return, previous) ?: return
        apply(change)
    }

    fun review(shown: ShelfChange) {
        if (!retained(shown)) return history.remove(shown)
        if (!shown.serverApplied && issue(shown.row) != null) return
        val task = history.retry(shown) ?: return
        apply(task)
    }

    private fun apply(change: ShelfChange) {
        if (!retained(change)) return history.remove(change)
        if (change.target.group) {
            val shelf =
                when (change.action) {
                    ShelfAction.Archive -> SessionShelf.Archived
                    ShelfAction.Restore -> change.previous?.takeIf { it == SessionShelf.Pinned }
                    ShelfAction.Pin -> SessionShelf.Pinned
                    ShelfAction.Unpin -> null
                }
            if (organization.change(change.row, shelf)) {
                history.applied(change)
            } else {
                history.failed(change, "本机整理记录未保存，请检查手机存储")
            }
            return
        }
        val route = history.route(change.target.profile)

        fun current() = history.current(change) && retained(change)

        fun complete() {
            if (!current()) return history.remove(change)
            if (organization.change(change.row, null)) {
                history.applied(change)
            } else {
                history.failed(change, "服务器已更新，本机整理记录未保存，请检查手机存储", serverApplied = true)
            }
            changed(change.target.profile)
        }
        if (change.serverApplied) return complete()
        sprint.patchRemoteShelf(
            change.row,
            change.action.pinned,
            change.action.archived,
            auth,
            onUpdated = ::complete,
            onRestriction = { issue -> if (current()) history.restrict(change, route, issue) },
            writable = {
                history.route(change.target.profile) == route && issue(change.row) == null
            },
            onHint = { reason ->
                if (current()) {
                    history.failed(change, reason)
                    changed(change.target.profile)
                } else {
                    history.remove(change)
                }
            },
            onUnauthorized = onUnauthorized,
            current = ::current,
            invalidate = { history.remove(change) },
        )
    }
}
