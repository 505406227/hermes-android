package app.hermes.android

import androidx.compose.runtime.Composable

/** Resolve a list editor again at the tap. Search-only rows need not occur in the most recent page. */
internal class SessionEditRows(
    private val state: ChatState,
    private val archives: Map<String, List<DirectorySession>>,
    private val listedArchive: List<SessionSidebarItem>,
    private val permitted: (String) -> Boolean,
) {
    private val listed = state.directory.sessions()

    fun current(shown: SessionSidebarItem): SessionSidebarItem? {
        val physical = resolveSidebarPhysicalSessionId(shown) ?: return null
        val (profile, id) = physical
        if (!permitted(profile)) return null
        val key = profileSessionKey(profile, id)
        val known = shown.sessionIds + shown.directoryEntry?.allKnownKeys().orEmpty() + key

        fun related(entry: DirectorySession): Boolean =
            entry.sessionId.sessionProfile() == profile && entry.allKnownKeys().any(known::contains)

        val active = state.directory.sessions().filter(::related)
        val archived = archives[profile].orEmpty().filter(::related)
        if (active.size + archived.size > 1) return null
        val live = active.singleOrNull() ?: archived.singleOrNull()
        if (live == null && (listed.any(::related) || listedArchive.any { it.directoryEntry?.let(::related) == true })) return null
        if (live != null && (archived.isNotEmpty() || live.archived) != shown.cloudArchived) return null
        val entry = live ?: shown.directoryEntry
        if (entry != null && (entry.isExternalChannel || entry.isUnknownSource || entry.storedSessionId != key)) return null
        // The deletion scope can protect other editors, but never authorizes binding to them.
        val keys = entry?.sidebarIds() ?: known
        val scope = shown.deletionReviewKeys() + keys + entry?.deletionLineage.orEmpty()
        val editors =
            (state.sessions.values + state.composer).distinct().filter { candidate ->
                candidate.botProfile == profile && candidate.knownSessionKeys().any(scope::contains)
            }
        val locals = editors.filter { candidate -> candidate.knownSessionKeys().any(keys::contains) }
        if (locals.size > 1 || (shown.localHistoryKey != null && locals.isEmpty())) return null
        val local = locals.singleOrNull()
        if (local != null &&
            (
                local.historySessionId != id ||
                    local.hostedRoomKey != null ||
                    local.previewUnavailable ||
                    local.stale ||
                    local.directoryLegacy ||
                    isExternalChannelSource(local.sourceChannel) ||
                    (local.directoryViewOnly && !shown.cloudArchived)
            )
        ) {
            return null
        }

        fun overlaps(other: DirectorySession): Boolean =
            other.storedSessionId != key &&
                other.sessionId.sessionProfile() == profile &&
                (other.allKnownKeys().any(scope::contains) || other.deletionLineage.any(scope::contains))

        val activities = state.directory.activities
        val activity = entry?.activityIn(activities) ?: activities[key] ?: NativeSessionActivity.Working.takeIf { entry?.running == true }
        val blocked =
            when {
                editors.any { it.runJob?.isActive == true || it.live?.finished == false } ||
                    scope.any { activities[it]?.directoryStatus() != null } ||
                    entry?.running == true -> "请先停止回复"
                editors.any { it.nativePending != null || it.observedNative != null || it.desktopUnconfirmed } ->
                    "请先核对尚未确认的回复"
                state.directory.sessions().any(::overlaps) || archives[profile].orEmpty().any(::overlaps) ->
                    "删除范围包含其他会话，请刷新后核对。"
                else -> shown.deletionBlockedReason
            }
        return shown.copy(
            directoryEntry = entry,
            sessionIds = live?.sidebarIds() ?: shown.sessionIds,
            title = entry?.title ?: local?.title?.takeIf(String::isNotBlank) ?: shown.title,
            cloudPinned = live?.pinned ?: shown.cloudPinned,
            status = local?.directoryStatus(activity) ?: activity.directoryStatus() ?: shown.status,
            hasPendingApproval = shown.hasPendingApproval || editors.any { it.live?.hasOpenApproval == true },
            deletionBlockedReason = blocked,
            hasLocalDraft = shown.hasLocalDraft || editors.any { it.hasComposerDraft || it.pendingText.isNotEmpty() },
        )
    }
}

@Composable
internal fun SessionListEditDialog(
    operation: ChatEdit,
    shown: SessionSidebarItem?,
    editingId: Pair<String, String>?,
    mutations: SidebarMutationCallbacks,
    organization: SessionOrganization?,
    deleteTitle: String = "删除会话？",
    deleteLabel: String = "删除",
    dismiss: () -> Unit,
) {
    fun current(): SessionSidebarItem? {
        val row = shown ?: return null
        val resolve = mutations.currentRow ?: return row
        return resolve(row)
    }

    fun policy(row: SessionSidebarItem?): SidebarRowActionPolicy {
        val shelf = row?.let { item -> organization?.entries?.firstOrNull { it.matches(item) }?.shelf }
        return resolveSidebarRowActionPolicy(row, organization != null, mutations, shelf)
    }

    val item = current()
    SessionEditDialog(
        operation = operation,
        item = item,
        editingId = editingId,
        mutations = mutations,
        policy = policy(item),
        deleteTitle = deleteTitle,
        deleteLabel = deleteLabel,
        recheck = { review -> current()?.takeIf { review.allows(it, policy(it)) } },
        dismiss = dismiss,
    )
}
