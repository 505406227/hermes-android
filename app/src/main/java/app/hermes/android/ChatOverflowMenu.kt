package app.hermes.android

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.hermes.android.designsystem.HermesIcon
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

internal enum class ChatEdit { Rename, Delete }

@Composable
internal fun MinimalConversationMenu(
    onNew: () -> Unit,
    navigate: (HomeTab) -> Unit,
    openDirectory: () -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        HermesIconButton(
            AppIconName.More,
            stringResource(R.string.parity_menu_more),
            { expanded = true },
            selected = expanded,
        )
        ContextActionMenu(expanded, { expanded = false }) {
            ContextActionItem(stringResource(R.string.parity_chat_new), simpleIcon(AppIconName.NewChat)) {
                expanded = false
                onNew()
            }
            ContextActionItem(stringResource(R.string.parity_menu_manage), simpleIcon(AppIconName.Settings)) {
                expanded = false
                navigate(HomeTab.Management)
            }
            HorizontalDivider()
            ContextActionItem(stringResource(R.string.parity_menu_open_index), simpleIcon(AppIconName.Menu)) {
                expanded = false
                openDirectory()
            }
            for (tab in HomeTab.entries) {
                if (tab != HomeTab.Management) {
                    val itemLabel = stringResource(R.string.parity_menu_standard, tab.localizedTitle())
                    ContextActionItem(itemLabel, tab.icon.drawableRes) {
                        expanded = false
                        navigate(tab)
                    }
                }
            }
        }
    }
}

@Composable
internal fun HomeTab.localizedTitle(): String = stringResource(titleRes)

@Composable
private fun shelfLabel(
    @StringRes actionRes: Int,
    issue: ControlIssue?,
): String {
    val label = stringResource(actionRes)
    val reason =
        when (issue) {
            null -> return label
            ControlIssue.Checking -> R.string.parity_menu_loading
            ControlIssue.Offline -> R.string.parity_menu_offline
            ControlIssue.Restricted -> R.string.parity_menu_restricted
            ControlIssue.Unknown -> R.string.parity_menu_unknown
            ControlIssue.Denied -> R.string.parity_menu_denied
            ControlIssue.Unsupported -> R.string.parity_menu_unsupported
            ControlIssue.Model -> R.string.parity_menu_model
            ControlIssue.Missing -> R.string.parity_menu_missing
            ControlIssue.NewSession -> R.string.parity_menu_after_start
            ControlIssue.Busy -> R.string.parity_menu_busy
        }
    return stringResource(R.string.parity_menu_unavailable, label, stringResource(reason))
}

internal enum class ChatReviewAction(
    @param:StringRes val labelRes: Int,
    val icon: HermesIcon,
    val overlay: ParityChatOverlay,
) {
    Timeline(R.string.parity_menu_timeline, HermesIcon.Clock, ParityChatOverlay.Timeline),
    Input(R.string.parity_menu_input, HermesIcon.Edit, ParityChatOverlay.InputHistory),
    Results(R.string.parity_menu_results, HermesIcon.Folder, ParityChatOverlay.ArtifactDiscovery),
}

/** The three private readers have different owners. Recheck the displayed one before leaving the menu. */
internal class ChatReview(
    private val session: SessionState,
    private val current: () -> Boolean,
    private val timeline: () -> Boolean,
    private val input: () -> Boolean,
    private val results: () -> Boolean,
) {
    private val origin = TimelineLocation(session.key, null).boundTo(session)

    fun allows(action: ChatReviewAction): Boolean {
        if (session.hostedRoomKey != null || !origin.belongsTo(session) || !current()) return false
        return when (action) {
            ChatReviewAction.Timeline -> timeline()
            ChatReviewAction.Input -> input()
            ChatReviewAction.Results -> results()
        }
    }

    fun open(
        action: ChatReviewAction,
        visit: (ParityChatOverlay) -> Unit,
    ) {
        if (allows(action)) visit(action.overlay)
    }
}

internal class RoomResultReview(
    val room: HostedGroupRoom,
    private val retained: () -> Boolean,
) {
    fun current(): Boolean = room.created && room.members.isNotEmpty() && retained()

    private fun includes(item: TaskResult): Boolean =
        item.source.kind == ResultKind.Group && item.source.profile == room.profile && item.source.owner == room.key

    fun entries(items: List<TaskResult>): List<TaskResult> = if (current()) items.filter(::includes) else emptyList()
}

@Composable
internal fun RoomResultTool(
    review: RoomResultReview,
    results: List<TaskResult>,
    onResult: (TaskResult) -> Unit,
) {
    var opened by remember(review.room.key) { mutableStateOf<RoomResultReview?>(null) }
    val shown = opened
    if (review.current()) {
        DirectoryRow(stringResource(R.string.parity_menu_group_results), HermesIcon.Inbox) {
            if (review.current()) opened = review
        }
    }
    if (shown == null) return
    if (!review.current() || !shown.current()) {
        SideEffect { if (opened === shown) opened = null }
        return
    }
    val visible = shown.entries(results)
    ResultHistoryDialog(
        results = visible,
        group = true,
        onResult = { item ->
            if (opened === shown && shown.current() && review.current() && item in visible) {
                opened = null
                onResult(item)
            }
        },
        onDismiss = { if (opened === shown) opened = null },
    )
}

private enum class ConversationToolGroup(
    @param:StringRes val titleRes: Int,
    val icon: HermesIcon,
) {
    Read(R.string.parity_menu_review, HermesIcon.Clock),
    Create(R.string.parity_menu_create, HermesIcon.Prompt),
    Organize(R.string.parity_menu_sort, HermesIcon.Group),
}

/** These are actions on the current conversation. Opening the chooser never changes the recipient. */
@Composable
internal fun ConversationTools(
    profile: String?,
    review: ChatReview?,
    editable: Boolean,
    canUseQueue: Boolean,
    openOverlay: (ParityChatOverlay) -> Unit,
    openPage: (ParityRoute) -> Unit,
) {
    var expanded by remember { mutableStateOf<ConversationToolGroup?>(null) }
    val locale = LocalHermesLocale.current
    val resources = LocalResources.current
    val separator = locale.listSeparator()
    val readers = review?.let { ChatReviewAction.entries.filter(it::allows) }.orEmpty()
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        for (group in ConversationToolGroup.entries) {
            if (group == ConversationToolGroup.Read) {
                if (readers.isEmpty()) continue
                if (readers.size == 1) {
                    val entry = readers.single()
                    DirectoryRow(stringResource(entry.labelRes), entry.icon) { review?.open(entry, openOverlay) }
                    continue
                }
            }
            val open = expanded == group
            val summary =
                when (group) {
                    ConversationToolGroup.Read ->
                        if (readers.size == ChatReviewAction.entries.size) {
                            stringResource(R.string.parity_menu_review_hint)
                        } else {
                            readers.joinToString(separator) { resources.getString(it.labelRes) }
                        }
                    ConversationToolGroup.Create ->
                        buildList {
                            if (canUseQueue) add(stringResource(R.string.parity_menu_queue))
                            if (editable) add(stringResource(R.string.parity_menu_paste))
                            add(stringResource(R.string.parity_menu_templates))
                        }.joinToString(separator)
                    ConversationToolGroup.Organize ->
                        stringResource(
                            if (profile == null) R.string.parity_menu_batch else R.string.parity_menu_sort_hint,
                        )
                }
            DirectoryRow(stringResource(group.titleRes), group.icon, summary, expanded = open) {
                expanded = if (open) null else group
            }
            if (!open) continue
            Column(Modifier.padding(start = 12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                when (group) {
                    ConversationToolGroup.Read -> {
                        for (entry in readers) {
                            DirectoryRow(stringResource(entry.labelRes), entry.icon) {
                                review?.open(entry, openOverlay)
                            }
                        }
                    }
                    ConversationToolGroup.Create -> {
                        if (canUseQueue) {
                            DirectoryRow(stringResource(R.string.parity_menu_send_queue), HermesIcon.Inbox) {
                                openOverlay(ParityChatOverlay.QueueAndStop)
                            }
                        }
                        if (editable) {
                            DirectoryRow(stringResource(R.string.parity_menu_voice), HermesIcon.Mic) {
                                openPage(ParityRoute.LiveVoice)
                            }
                            DirectoryRow(stringResource(R.string.parity_menu_media), HermesIcon.Image) {
                                openOverlay(ParityChatOverlay.SmartPasteAndRichMedia)
                            }
                        }
                        DirectoryRow(stringResource(R.string.parity_menu_templates), HermesIcon.Prompt) {
                            openPage(ParityRoute.TaskTemplates)
                        }
                    }
                    ConversationToolGroup.Organize -> {
                        if (profile != null) {
                            DirectoryRow(stringResource(R.string.parity_menu_assistant), HermesIcon.Bot) {
                                openOverlay(ParityChatOverlay.AgentQuickPanel(profile))
                            }
                        }
                        DirectoryRow(stringResource(R.string.parity_menu_batch_chats), HermesIcon.Group) {
                            openOverlay(ParityChatOverlay.SessionBatch)
                        }
                    }
                }
            }
        }
    }
}

private val directActions =
    listOf(ConversationActionId.Search, ConversationActionId.Share, ConversationActionId.Reference, ConversationActionId.Branches)

/** A visible read-only preview is never a mutation target, including a chat opened from the archive. */
internal fun SessionState.matchesChatMenu(
    current: SessionState,
    revision: Long,
): Boolean = this === current && accessRevision == revision && !directoryViewOnly && !directoryLegacy && hostedRoomKey == null

/** Use the same target and deletion review as the list, even before the archive refresh has reached the chat. */
internal fun SessionSidebarItem.withCurrentChatStatus(rows: SessionEditRows): SessionSidebarItem? {
    if (!selected || cloudArchived || directoryEntry?.archived == true) return null
    return rows.current(this)
}

/** One opening of the chat menu. A stable sidebar key can outlive its physical session. */
internal class ChatMenuTarget(
    item: SessionSidebarItem?,
    retain: ((String, Set<String>) -> () -> Boolean)?,
) {
    val physical = item?.takeIf { it.selected }?.let(::resolveSidebarPhysicalSessionId)
    private val retained =
        physical?.let { (profile, id) ->
            val keys = item?.deletionReviewKeys().orEmpty() + profileSessionKey(profile, id)
            retain?.invoke(profile, keys)
        }

    fun accepts(current: SessionSidebarItem?): Boolean =
        physical != null &&
            current != null &&
            current.selected &&
            resolveSidebarPhysicalSessionId(current) == physical &&
            retained?.invoke() != false

    fun applyShelf(
        action: ShelfAction,
        row: SessionSidebarItem?,
        shelf: SessionShelf?,
        mutations: SidebarMutationCallbacks,
    ): Boolean {
        if (row == null || !accepts(row)) return false
        val current = resolveSidebarRowActionPolicy(row, false, mutations, shelf)
        val archived = row.cloudArchived || shelf == SessionShelf.Archived
        val pinned = row.cloudPinned || shelf == SessionShelf.Pinned
        when (action) {
            ShelfAction.Pin, ShelfAction.Unpin -> {
                val next = action == ShelfAction.Pin
                if (!current.canPin || archived || pinned == next) return false
                val change = mutations.onCloudPin ?: return false
                change(row, next)
            }
            ShelfAction.Archive, ShelfAction.Restore -> {
                val next = action == ShelfAction.Archive
                if (!current.canArchive || archived == next) return false
                val change = mutations.onCloudArchive ?: return false
                change(row, next)
            }
        }
        return true
    }
}

@Composable
internal fun ChatOverflowMenu(
    actions: List<ConversationAction>,
    target: () -> SessionSidebarItem?,
    organization: SessionOrganization,
    mutations: SidebarMutationCallbacks,
    onNewChat: () -> Unit,
    onDirectory: () -> Unit,
    onRecents: () -> Unit,
    onBubble: (() -> Unit)? = null,
    bubbleOpen: Boolean = false,
    splitOpen: Boolean = false,
    onToggleSplit: (() -> Unit)? = null,
    forkChildKeys: Set<String> = LocalShelfForkKeys.current,
    tools: @Composable (List<ConversationAction>, () -> Unit) -> Unit,
) {
    var opening by remember { mutableStateOf<ChatMenuTarget?>(null) }
    val shown = opening
    val expanded = shown != null
    val mode = rememberInterfaceMode()
    var showAll by remember(mode) { mutableStateOf(false) }
    val currentMode by rememberUpdatedState(mode)
    val collapsed = mode != InterfaceMode.Full && !showAll
    var showLayout by rememberSaveable { mutableStateOf(false) }
    var showTools by remember { mutableStateOf(false) }
    var showBrowser by remember { mutableStateOf(false) }
    var edit by remember { mutableStateOf<Pair<ChatMenuTarget, ChatEdit>?>(null) }
    var shelfChanged by remember { mutableStateOf(false) }

    val shelfForkKeys = forkChildKeys

    fun currentShelf(row: SessionSidebarItem?): SessionShelf? {
        val current = row ?: return null
        val knownForks = effectiveSidebarForkKeys(shelfForkKeys, organization.entries, listOf(current))
        return organization.entries.firstOrNull { it.matches(current, knownForks) }?.shelf
    }

    // Resolve against the same permission-filtered row as the list only while the menu is in use.
    val item = (shown ?: edit?.first)?.let { owner -> target()?.takeIf(owner::accepts) }
    val shelf = currentShelf(item)
    val policy = resolveSidebarRowActionPolicy(item, false, mutations, shelf)
    val archived = item?.cloudArchived == true || shelf == SessionShelf.Archived
    val pinned = item?.cloudPinned == true || shelf == SessionShelf.Pinned
    val focused = directActions.mapNotNull { id -> actions.singleOrNull { it.id == id } }

    fun consume(): Boolean {
        if (shown == null || opening !== shown) return false
        opening = null
        return true
    }

    fun request(next: ChatEdit) {
        if (shown != null && consume()) edit = shown to next
    }

    fun organize(action: ShelfAction) {
        if (shown == null || !consume()) return
        val current = target()
        if (!shown.applyShelf(action, current, currentShelf(current), mutations)) shelfChanged = true
    }

    Box {
        HermesIconButton(
            icon = AppIconName.More,
            selected = expanded,
            contentDescription = stringResource(R.string.parity_menu_more),
            onClick = {
                showAll = false
                opening = if (opening == null) ChatMenuTarget(target(), mutations.retainEdit) else null
            },
        )
        ContextActionMenu(expanded, { consume() }) {
            ContextActionItem(stringResource(R.string.parity_chat_new), simpleIcon(AppIconName.NewChat)) {
                if (consume()) onNewChat()
            }
            for (action in focused) {
                val label =
                    when (action.id) {
                        ConversationActionId.Search -> stringResource(R.string.parity_menu_search)
                        ConversationActionId.Share -> stringResource(R.string.parity_action_share)
                        else -> continue
                    }
                ContextActionItem(label, action.iconRes) {
                    if (consume()) action.onClick()
                }
            }
            ContextActionItem(stringResource(R.string.parity_menu_tools), simpleIcon(AppIconName.Tool)) {
                if (consume()) showTools = true
            }
            // Keep active controls reachable even when the user prefers a short menu.
            if (splitOpen && onToggleSplit != null) {
                ContextActionItem(stringResource(R.string.parity_menu_close_split), simpleIcon(AppIconName.SplitV)) {
                    if (consume()) onToggleSplit()
                }
            }
            if (bubbleOpen && onBubble != null) {
                ContextActionItem(stringResource(R.string.parity_menu_close_bubble), R.drawable.ic_session_bubble) {
                    if (consume()) onBubble()
                }
            }
            HorizontalDivider()
            // Keep one menu item mounted when the disclosure changes to a layout shortcut.
            // A repeat of the same click before the next frame can only expand it.
            val layoutItem: @Composable () -> Unit = {
                val label =
                    when {
                        !collapsed -> mode.layoutValue()
                        mode == InterfaceMode.Simple -> stringResource(R.string.parity_menu_show_all)
                        else -> stringResource(R.string.parity_menu_organize)
                    }
                val icon = if (collapsed) simpleIcon(AppIconName.ChevronDown) else HermesIcon.Mode.drawableRes
                ContextActionItem(label, icon) {
                    if (shown != null && opening === shown && currentMode == mode) {
                        if (collapsed) {
                            showAll = true
                        } else if (consume()) {
                            showLayout = true
                        }
                    }
                }
            }
            if (mode != InterfaceMode.Advanced) {
                layoutItem()
                if (collapsed) return@ContextActionMenu
            }
            for (action in focused) {
                val label =
                    when (action.id) {
                        ConversationActionId.Reference -> stringResource(R.string.parity_menu_reference)
                        ConversationActionId.Branches -> stringResource(R.string.parity_menu_branches)
                        else -> continue
                    }
                ContextActionItem(label, action.iconRes) {
                    if (consume()) action.onClick()
                }
            }
            if (!splitOpen && onToggleSplit != null) {
                ContextActionItem(stringResource(R.string.parity_menu_split), simpleIcon(AppIconName.SplitV)) {
                    if (consume()) onToggleSplit()
                }
            }
            if (!bubbleOpen && onBubble != null) {
                ContextActionItem(stringResource(R.string.parity_menu_bubble), R.drawable.ic_session_bubble) {
                    if (consume()) onBubble()
                }
            }
            if (mode == InterfaceMode.Advanced) {
                layoutItem()
                if (collapsed) return@ContextActionMenu
            }
            if (policy.canRename) {
                ContextActionItem(stringResource(R.string.parity_menu_rename), R.drawable.ic_edit) {
                    request(ChatEdit.Rename)
                }
            }
            if (item != null && !archived && (policy.canPin || policy.shelfIssue != null)) {
                ContextActionItem(
                    shelfLabel(
                        if (pinned) R.string.parity_menu_unpin else R.string.parity_menu_pin,
                        policy.shelfIssue,
                    ),
                    R.drawable.ic_pin,
                    enabled = policy.canPin,
                ) {
                    organize(if (pinned) ShelfAction.Unpin else ShelfAction.Pin)
                }
            }
            if (item != null && (policy.canArchive || policy.shelfIssue != null)) {
                ContextActionItem(
                    shelfLabel(
                        if (archived) R.string.parity_menu_restore else R.string.parity_menu_archive,
                        policy.shelfIssue,
                    ),
                    R.drawable.ic_archive,
                    enabled = policy.canArchive,
                ) {
                    organize(if (archived) ShelfAction.Restore else ShelfAction.Archive)
                }
            }
            ContextActionItem(stringResource(R.string.parity_menu_browser), R.drawable.ic_browser) {
                if (consume()) showBrowser = true
            }
            ContextActionItem(stringResource(R.string.parity_menu_recents), simpleIcon(AppIconName.Comment)) {
                if (consume()) onRecents()
            }
            ContextActionItem(stringResource(R.string.parity_menu_directory), simpleIcon(AppIconName.Menu)) {
                if (consume()) onDirectory()
            }
            if (policy.canDelete) {
                HorizontalDivider()
                ContextActionItem(
                    stringResource(R.string.parity_menu_delete),
                    R.drawable.ic_delete,
                    destructive = true,
                ) {
                    request(ChatEdit.Delete)
                }
            }
        }
    }
    if (showLayout) InterfacePresetDialog { showLayout = false }
    if (showBrowser) BrowserDialog { showBrowser = false }
    if (showTools) tools(actions.filterNot { it.id in directActions }) { showTools = false }
    if (shelfChanged) SessionChangedDialog { shelfChanged = false }
    val (owner, operation) = edit ?: return
    SessionEditDialog(
        operation,
        item,
        owner.physical,
        mutations,
        policy,
        recheck = { review ->
            val current = target()
            current?.takeIf {
                owner.accepts(it) && review.allows(it, resolveSidebarRowActionPolicy(it, false, mutations, currentShelf(it)))
            }
        },
    ) { edit = null }
}

/** A stable sidebar key can move to another physical tip after compression. */
internal class SessionEditReview(
    private val operation: ChatEdit,
    private val target: Pair<String, String>?,
    item: SessionSidebarItem?,
    retain: ((String, Set<String>) -> () -> Boolean)? = null,
) {
    val initialTitle = item?.title
    private val keys = item?.takeIf { operation == ChatEdit.Delete }?.deletionReviewKeys()

    private val retained =
        target?.let { (profile, id) ->
            retain?.invoke(profile, keys.orEmpty() + profileSessionKey(profile, id))
        }

    fun retains(item: SessionSidebarItem?): Boolean =
        target != null && item != null && resolveSidebarPhysicalSessionId(item) == target && retained?.invoke() != false

    fun allows(
        item: SessionSidebarItem?,
        policy: SidebarRowActionPolicy,
    ): Boolean {
        if (item == null || !retains(item)) return false
        return when (operation) {
            ChatEdit.Rename -> policy.canRename
            ChatEdit.Delete ->
                policy.canDelete &&
                    policy.deleteAssessment?.canDelete == true &&
                    policy.deleteAssessment.hasWarning &&
                    item.title == initialTitle &&
                    item.deletionReviewKeys() == keys
        }
    }
}

@Composable
private fun SessionChangedDialog(dismiss: () -> Unit) {
    HermesConfirmDialog(
        title = stringResource(R.string.parity_menu_changed),
        impact = stringResource(R.string.parity_menu_check),
        confirmLabel = stringResource(R.string.parity_menu_dismiss),
        onConfirm = dismiss,
        onDismiss = dismiss,
    )
}

@Composable
internal fun SessionEditDialog(
    operation: ChatEdit,
    item: SessionSidebarItem?,
    editingId: Pair<String, String>?,
    mutations: SidebarMutationCallbacks,
    policy: SidebarRowActionPolicy,
    initialTitle: String? = null,
    onSaved: () -> Unit = {},
    deleteTitle: String = stringResource(R.string.parity_menu_ask_delete),
    deleteLabel: String = stringResource(R.string.parity_action_delete),
    recheck: ((SessionEditReview) -> SessionSidebarItem?)? = null,
    dismiss: () -> Unit,
) {
    val deleting = operation == ChatEdit.Delete
    val review = remember(operation, editingId) { SessionEditReview(operation, editingId, item, mutations.retainEdit) }
    var expired by remember(review) { mutableStateOf(false) }
    val current by rememberUpdatedState(!expired && review.allows(item, policy))
    // Keep the draft visible only while the same authorized target remains readable.
    val pause =
        policy.shelfIssue.renamePause()?.takeIf {
            !expired && !deleting && mutations.onRename != null && review.retains(item)
        }
    val latestPause by rememberUpdatedState(pause)
    if (item == null || (!current && pause == null)) {
        // Once withdrawn, a confirmation cannot reappear when access or an old row returns.
        SideEffect { expired = true }
        SessionChangedDialog(dismiss)
        return
    }
    val scope = rememberCoroutineScope()
    val scheme = MaterialTheme.colorScheme
    val haptics = LocalHapticFeedback.current
    val largeText = LocalDensity.current.fontScale >= 1.5f
    var title by remember(review) { mutableStateOf(initialTitle?.takeIf { it.isNotBlank() } ?: item.title) }
    var error by remember(review) { mutableStateOf<Int?>(null) }
    var busy by remember(review) { mutableStateOf(false) }
    var finished by remember(review) { mutableStateOf(false) }

    fun canSubmit(): Boolean =
        latestPause == null &&
            !busy &&
            !finished &&
            !expired &&
            if (deleting) error == null else title.isNotBlank() && title.trim() != item.title

    fun cancelEdit() {
        if (busy || finished) return
        finished = true
        dismiss()
    }

    fun writableItem(): SessionSidebarItem? {
        if (latestPause != null) return null
        val latest = if (recheck == null) item else recheck(review)
        if (!current || latest == null || !review.allows(item, policy)) {
            expired = true
            return null
        }
        // Let the refreshed title and overwrite warning render before accepting another tap.
        return latest.takeIf { deleting || it.title == item.title }
    }

    fun submit() {
        if (!canSubmit() || writableItem() == null) return
        val requested = title.trim()
        busy = true
        error = null
        if (deleting) haptics.performHapticFeedback(HapticFeedbackType.LongPress)
        scope.launch {
            val result =
                try {
                    val latest = writableItem() ?: return@launch
                    if (deleting) {
                        mutations.onDelete?.invoke(latest)
                    } else {
                        mutations.onRename?.invoke(latest, requested)
                    }
                } catch (stop: CancellationException) {
                    throw stop
                } catch (failure: Exception) {
                    Result.failure(failure)
                } finally {
                    busy = false
                }
            // A temporary pause prevents another write. It does not invalidate a confirmed receipt.
            if (expired || (!current && latestPause == null) || (!deleting && !review.retains(item))) return@launch
            if (result?.isSuccess == true) {
                finished = true
                onSaved()
                dismiss()
            } else if (result?.exceptionOrNull() is SessionDeletionReviewChanged) {
                expired = true
            } else {
                error = if (deleting) R.string.parity_menu_delete_check else R.string.parity_menu_rename_check
            }
        }
    }

    AlertDialog(
        onDismissRequest = ::cancelEdit,
        containerColor = scheme.surfaceContainerHigh,
        shape = RoundedCornerShape(28.dp),
        title = {
            Text(
                if (deleting) deleteTitle else stringResource(R.string.parity_menu_rename_title),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                color = scheme.onSurface,
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Column(
                    modifier = Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()).testTag("session-edit-body"),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (deleting) {
                        Text(
                            policy.deleteAssessment
                                ?.warningText(LocalResources.current, LocalHermesLocale.current)
                                .orEmpty(),
                            style = MaterialTheme.typography.bodyMedium,
                            color = scheme.onSurfaceVariant,
                        )
                    } else {
                        if (item.title != review.initialTitle) {
                            Text(
                                stringResource(
                                    R.string.parity_menu_rename_changed,
                                    LocalHermesLocale.current.isolateTitle(item.title),
                                ),
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                        OutlinedTextField(
                            value = title,
                            onValueChange = { if (!busy) title = it },
                            enabled = !busy,
                            label = { Text(stringResource(R.string.parity_menu_title)) },
                            singleLine = true,
                            shape = RoundedCornerShape(16.dp),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
                val notice =
                    when (pause) {
                        ControlIssue.Offline -> stringResource(R.string.parity_menu_pause_offline)
                        ControlIssue.Restricted -> stringResource(R.string.parity_menu_pause_network)
                        ControlIssue.Unknown -> stringResource(R.string.parity_menu_pause_unknown)
                        null -> error?.let { stringResource(it) }
                        else -> pause.reason
                    }
                notice?.let {
                    Text(
                        it,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                        style = MaterialTheme.typography.bodySmall,
                        color = scheme.error,
                    )
                }
            }
        },
        confirmButton = {
            val cancel: @Composable (Modifier) -> Unit = { modifier ->
                HermesButton(
                    text = stringResource(R.string.parity_action_cancel),
                    style = HermesButtonStyle.Tonal,
                    enabled = !busy,
                    onClick = ::cancelEdit,
                    modifier = modifier,
                )
            }
            val confirm: @Composable (Modifier) -> Unit = { modifier ->
                HermesButton(
                    text =
                        when {
                            deleting && busy -> stringResource(R.string.parity_menu_deleting)
                            deleting -> deleteLabel
                            busy -> stringResource(R.string.parity_menu_saving)
                            else -> stringResource(R.string.parity_action_save)
                        },
                    style = if (deleting) HermesButtonStyle.Danger else HermesButtonStyle.Primary,
                    enabled = canSubmit(),
                    onClick = ::submit,
                    modifier = modifier,
                    maxLines = Int.MAX_VALUE,
                    centerWrappedLabel = true,
                )
            }
            if (largeText) {
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    confirm(Modifier.fillMaxWidth())
                    cancel(Modifier.fillMaxWidth())
                }
            } else {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    cancel(Modifier.weight(1f))
                    confirm(Modifier.weight(1f))
                }
            }
        },
    )
}
