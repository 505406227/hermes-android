package app.hermes.android

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource

/** Resolve a list editor again at the tap. Search-only rows need not occur in the most recent page. */
internal class SessionEditRows(
    private val state: ChatState,
    private val archives: Map<String, List<DirectorySession>>,
    private val listedArchive: List<SessionSidebarItem>,
    private val permitted: (String) -> Boolean,
) {
    private val listed = state.directory.sessions()

    fun current(shown: SessionSidebarItem): SessionSidebarItem? {
        if (shown.isQuarantined) return null
        val physical = resolveSidebarPhysicalSessionId(shown) ?: return null
        val (profile, id) = physical
        if (!permitted(profile)) return null
        val key = profileSessionKey(profile, id)
        val directory = state.directory
        val entries = directory.sessions()
        val past = archives[profile].orEmpty()
        val children = sessionForkChildKeys(entries.asSequence() + past.asSequence(), state.knownForkLinks)
        val forkParents = sessionForkParentMap(entries.asSequence() + past.asSequence(), state.knownForkLinks)

        // Unrefreshed rows may still list a parent and its confirmed forks as aliases.
        fun DirectorySession.routingIds(): Set<String> = routingKeys(children, forkParents)

        val shownEntry = shown.directoryEntry
        val known =
            when {
                shownEntry?.isRealFork(children) == true -> shownEntry.routingIds() + key
                shown.isFork || key in children -> setOf(key)
                else -> (shown.sessionIds - children) + shownEntry?.routingIds().orEmpty() + key
            }

        fun related(entry: DirectorySession): Boolean =
            entry.sessionId.sessionProfile() == profile && entry.routingIds().any(known::contains)

        val active = entries.filter(::related)
        val archived = past.filter(::related)
        if (active.size + archived.size > 1) return null
        val live = active.singleOrNull() ?: archived.singleOrNull()
        if (live == null && (listed.any(::related) || listedArchive.any { it.directoryEntry?.let(::related) == true })) return null
        if (live != null && (archived.isNotEmpty() || live.archived) != shown.cloudArchived) return null
        val entry = live ?: shown.directoryEntry
        if (entry != null && (entry.isExternalChannel || entry.isUnknownSource || entry.storedSessionId != key)) return null
        // The deletion scope can protect other editors, but never authorizes binding to them.
        val effectiveForkKeys = if (shown.isFork) children + key else children
        val normalizedEntry =
            when {
                entry == null -> null
                (shown.isFork || key in children) &&
                    entry.storedSessionId == key &&
                    entry.branchedFrom.isNullOrBlank() &&
                    entry.forkAfterRowId == null &&
                    entry.sessionId != key &&
                    entry.sessionId !in children ->
                    entry.copy(
                        sessionId = key,
                        aliases = setOf(key),
                        lineageRootId = key,
                        deletionLineage = entry.deletionLineage + entry.allKnownKeys() - setOf(key),
                    )
                else -> entry.normalizedForForks(effectiveForkKeys, forkParents)
            }
        val keys = normalizedEntry?.routingKeys(effectiveForkKeys, forkParents) ?: known
        val entriesForCheck =
            if (live != null && normalizedEntry != null && normalizedEntry !== live) {
                (entries + past).map { if (it === live) normalizedEntry else it }
            } else {
                entries + past
            }
        val scope = shown.deletionReviewKeys() + keys + entry?.allKnownKeys().orEmpty() + entry?.deletionLineage.orEmpty()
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
                    local.crossesForkBoundary(effectiveForkKeys, entriesForCheck, forkParents) ||
                    (
                        local.directoryViewOnly &&
                            !(
                                shown.cloudArchived &&
                                    local.receiptEditorKey == null &&
                                    local.writePolicy == SessionWritePolicy.ReadOnly(ReadOnlyReason.Archived)
                            )
                    )
            )
        ) {
            return null
        }

        fun overlaps(other: DirectorySession): Boolean =
            other.storedSessionId != key &&
                other.sessionId.sessionProfile() == profile &&
                (other.allKnownKeys().any(scope::contains) || other.deletionLineage.any(scope::contains))

        val activities = directory.activities
        val activity =
            normalizedEntry?.activityIn(activities, effectiveForkKeys)
                ?: activities[key]
                ?: NativeSessionActivity.Working.takeIf { normalizedEntry?.running == true }
        val blocked =
            when {
                editors.any { it.runJob?.isActive == true || it.live?.finished == false } ||
                    scope.any { activities[it]?.directoryStatus() != null } ||
                    entry?.running == true -> "请先停止回复"
                editors.any {
                    it.nativePending != null ||
                        it.observedNative != null ||
                        it.firstPhoneInput != null ||
                        it.desktopUnconfirmed
                } ->
                    "请先核对尚未确认的回复"
                entries.any(::overlaps) || past.any(::overlaps) ->
                    "删除范围包含其他会话，请刷新后核对。"
                else -> shown.deletionBlockedReason
            }
        val returnedEntry =
            normalizedEntry?.copy(
                deletionLineage = normalizedEntry.deletionLineage + (scope - normalizedEntry.allKnownKeys()),
            )
        return shown.copy(
            directoryEntry = returnedEntry,
            sessionIds = normalizedEntry?.routingKeys(effectiveForkKeys, forkParents) ?: known,
            isFork = shown.isFork || key in children || entry?.isRealFork(effectiveForkKeys) == true,
            title = normalizedEntry?.title ?: local?.title?.takeIf(String::isNotBlank) ?: shown.title,
            cloudPinned = normalizedEntry?.pinned ?: shown.cloudPinned,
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
    deleteTitle: String = stringResource(R.string.parity_menu_ask_delete),
    deleteLabel: String = stringResource(R.string.parity_action_delete),
    forkChildKeys: Set<String> = LocalShelfForkKeys.current,
    dismiss: () -> Unit,
) {
    fun current(): SessionSidebarItem? {
        val row = shown ?: return null
        val resolve = mutations.currentRow ?: return row
        return resolve(row)
    }

    fun policy(row: SessionSidebarItem?): SidebarRowActionPolicy {
        val knownForks = effectiveSidebarForkKeys(forkChildKeys, organization?.entries.orEmpty(), listOfNotNull(row))
        val shelf = row?.let { item -> organization?.entries?.firstOrNull { it.matches(item, knownForks) }?.shelf }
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
