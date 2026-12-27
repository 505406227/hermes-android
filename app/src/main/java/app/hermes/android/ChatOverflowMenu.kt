package app.hermes.android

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
import androidx.compose.ui.platform.testTag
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
        HermesIconButton(AppIconName.More, hermesString(AppStringKey.MENU_MORE), { expanded = true }, selected = expanded)
        ContextActionMenu(expanded, { expanded = false }) {
            ContextActionItem(hermesString(AppStringKey.CHAT_NEW), simpleIcon(AppIconName.NewChat)) {
                expanded = false
                onNew()
            }
            ContextActionItem(hermesString(AppStringKey.MENU_MANAGE), simpleIcon(AppIconName.Settings)) {
                expanded = false
                navigate(HomeTab.Management)
            }
            HorizontalDivider()
            ContextActionItem(hermesString(AppStringKey.MENU_OPEN_INDEX), simpleIcon(AppIconName.Menu)) {
                expanded = false
                openDirectory()
            }
            for (tab in HomeTab.entries) {
                if (tab != HomeTab.Management) {
                    ContextActionItem(hermesString(AppStringKey.MENU_STANDARD, tab.localizedTitle()), tab.icon.drawableRes) {
                        expanded = false
                        navigate(tab)
                    }
                }
            }
        }
    }
}

@Composable
internal fun HomeTab.localizedTitle(): String = hermesString(titleKey)

@Composable
private fun shelfLabel(
    action: AppStringKey,
    issue: ControlIssue?,
): String {
    val label = hermesString(action)
    val reason =
        when (issue) {
            null -> return label
            ControlIssue.Checking -> AppStringKey.MENU_LOADING
            ControlIssue.Offline -> AppStringKey.MENU_OFFLINE
            ControlIssue.Restricted -> AppStringKey.MENU_RESTRICTED
            ControlIssue.Unknown -> AppStringKey.MENU_UNKNOWN
            ControlIssue.Denied -> AppStringKey.MENU_DENIED
            ControlIssue.Unsupported -> AppStringKey.MENU_UNSUPPORTED
            ControlIssue.Model -> AppStringKey.MENU_MODEL
            ControlIssue.Missing -> AppStringKey.MENU_MISSING
            ControlIssue.NewSession -> AppStringKey.MENU_AFTER_START
            ControlIssue.Busy -> AppStringKey.MENU_BUSY
        }
    return hermesString(AppStringKey.MENU_UNAVAILABLE, label, hermesString(reason))
}

internal enum class ChatReviewAction(
    val label: AppStringKey,
    val icon: HermesIcon,
    val overlay: ParityChatOverlay,
) {
    Timeline(AppStringKey.MENU_TIMELINE, HermesIcon.Clock, ParityChatOverlay.Timeline),
    Input(AppStringKey.MENU_INPUT, HermesIcon.Edit, ParityChatOverlay.InputHistory),
    Results(AppStringKey.MENU_RESULTS, HermesIcon.Folder, ParityChatOverlay.ArtifactDiscovery),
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
        DirectoryRow(hermesString(AppStringKey.MENU_GROUP_RESULTS), HermesIcon.Inbox) {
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
    val title: AppStringKey,
    val icon: HermesIcon,
) {
    Read(AppStringKey.MENU_REVIEW, HermesIcon.Clock),
    Create(AppStringKey.MENU_CREATE, HermesIcon.Prompt),
    Organize(AppStringKey.MENU_SORT, HermesIcon.Group),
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
    val separator = locale.listSeparator()
    val readers = review?.let { ChatReviewAction.entries.filter(it::allows) }.orEmpty()
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        for (group in ConversationToolGroup.entries) {
            if (group == ConversationToolGroup.Read) {
                if (readers.isEmpty()) continue
                if (readers.size == 1) {
                    val entry = readers.single()
                    DirectoryRow(hermesString(entry.label), entry.icon) { review?.open(entry, openOverlay) }
                    continue
                }
            }
            val open = expanded == group
            val summary =
                when (group) {
                    ConversationToolGroup.Read ->
                        if (readers.size == ChatReviewAction.entries.size) {
                            hermesString(AppStringKey.MENU_REVIEW_HINT)
                        } else {
                            readers.joinToString(separator) { AppStrings.resolve(locale, it.label) }
                        }
                    ConversationToolGroup.Create ->
                        buildList {
                            if (canUseQueue) add(hermesString(AppStringKey.MENU_QUEUE))
                            if (editable) add(hermesString(AppStringKey.MENU_PASTE))
                            add(hermesString(AppStringKey.MENU_TEMPLATES))
                        }.joinToString(separator)
                    ConversationToolGroup.Organize ->
                        hermesString(if (profile == null) AppStringKey.MENU_BATCH else AppStringKey.MENU_SORT_HINT)
                }
            DirectoryRow(hermesString(group.title), group.icon, summary, expanded = open) {
                expanded = if (open) null else group
            }
            if (!open) continue
            Column(Modifier.padding(start = 12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                when (group) {
                    ConversationToolGroup.Read -> {
                        for (entry in readers) {
                            DirectoryRow(hermesString(entry.label), entry.icon) { review?.open(entry, openOverlay) }
                        }
                    }
                    ConversationToolGroup.Create -> {
                        if (canUseQueue) {
                            DirectoryRow(hermesString(AppStringKey.MENU_SEND_QUEUE), HermesIcon.Inbox) {
                                openOverlay(ParityChatOverlay.QueueAndStop)
                            }
                        }
                        if (editable) {
                            DirectoryRow(hermesString(AppStringKey.MENU_VOICE), HermesIcon.Mic) { openPage(ParityRoute.LiveVoice) }
                            DirectoryRow(hermesString(AppStringKey.MENU_MEDIA), HermesIcon.Image) {
                                openOverlay(ParityChatOverlay.SmartPasteAndRichMedia)
                            }
                        }
                        DirectoryRow(hermesString(AppStringKey.MENU_TEMPLATES), HermesIcon.Prompt) { openPage(ParityRoute.TaskTemplates) }
                    }
                    ConversationToolGroup.Organize -> {
                        if (profile != null) {
                            DirectoryRow(hermesString(AppStringKey.MENU_ASSISTANT), HermesIcon.Bot) {
                                openOverlay(ParityChatOverlay.AgentQuickPanel(profile))
                            }
                        }
                        DirectoryRow(hermesString(AppStringKey.MENU_BATCH_CHATS), HermesIcon.Group) {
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
            contentDescription = hermesString(AppStringKey.MENU_MORE),
            onClick = {
                showAll = false
                opening = if (opening == null) ChatMenuTarget(target(), mutations.retainEdit) else null
            },
        )
        ContextActionMenu(expanded, { consume() }) {
            ContextActionItem(hermesString(AppStringKey.CHAT_NEW), simpleIcon(AppIconName.NewChat)) {
                if (consume()) onNewChat()
            }
            for (action in focused) {
                val label =
                    when (action.id) {
                        ConversationActionId.Search -> hermesString(AppStringKey.MENU_SEARCH)
                        ConversationActionId.Share -> hermesString(AppStringKey.ACTION_SHARE)
                        else -> continue
                    }
                ContextActionItem(label, action.iconRes) {
                    if (consume()) action.onClick()
                }
            }
            ContextActionItem(hermesString(AppStringKey.MENU_TOOLS), simpleIcon(AppIconName.Tool)) {
                if (consume()) showTools = true
            }
            // Keep active controls reachable even when the user prefers a short menu.
            if (splitOpen && onToggleSplit != null) {
                ContextActionItem(hermesString(AppStringKey.MENU_CLOSE_SPLIT), simpleIcon(AppIconName.SplitV)) {
                    if (consume()) onToggleSplit()
                }
            }
            if (bubbleOpen && onBubble != null) {
                ContextActionItem(hermesString(AppStringKey.MENU_CLOSE_BUBBLE), R.drawable.ic_session_bubble) {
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
                        mode == InterfaceMode.Simple -> hermesString(AppStringKey.MENU_SHOW_ALL)
                        else -> hermesString(AppStringKey.MENU_ORGANIZE)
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
                        ConversationActionId.Reference -> hermesString(AppStringKey.MENU_REFERENCE)
                        ConversationActionId.Branches -> hermesString(AppStringKey.MENU_BRANCHES)
                        else -> continue
                    }
                ContextActionItem(label, action.iconRes) {
                    if (consume()) action.onClick()
                }
            }
            if (!splitOpen && onToggleSplit != null) {
                ContextActionItem(hermesString(AppStringKey.MENU_SPLIT), simpleIcon(AppIconName.SplitV)) {
                    if (consume()) onToggleSplit()
                }
            }
            if (!bubbleOpen && onBubble != null) {
                ContextActionItem(hermesString(AppStringKey.MENU_BUBBLE), R.drawable.ic_session_bubble) {
                    if (consume()) onBubble()
                }
            }
            if (mode == InterfaceMode.Advanced) {
                layoutItem()
                if (collapsed) return@ContextActionMenu
            }
            if (policy.canRename) {
                ContextActionItem(hermesString(AppStringKey.MENU_RENAME), R.drawable.ic_edit) {
                    request(ChatEdit.Rename)
                }
            }
            if (item != null && !archived && (policy.canPin || policy.shelfIssue != null)) {
                ContextActionItem(
                    shelfLabel(if (pinned) AppStringKey.MENU_UNPIN else AppStringKey.MENU_PIN, policy.shelfIssue),
                    R.drawable.ic_pin,
                    enabled = policy.canPin,
                ) {
                    organize(if (pinned) ShelfAction.Unpin else ShelfAction.Pin)
                }
            }
            if (item != null && (policy.canArchive || policy.shelfIssue != null)) {
                ContextActionItem(
                    shelfLabel(if (archived) AppStringKey.MENU_RESTORE else AppStringKey.MENU_ARCHIVE, policy.shelfIssue),
                    R.drawable.ic_archive,
                    enabled = policy.canArchive,
                ) {
                    organize(if (archived) ShelfAction.Restore else ShelfAction.Archive)
                }
            }
            ContextActionItem(hermesString(AppStringKey.MENU_BROWSER), R.drawable.ic_browser) {
                if (consume()) showBrowser = true
            }
            ContextActionItem(hermesString(AppStringKey.MENU_RECENTS), simpleIcon(AppIconName.Comment)) {
                if (consume()) onRecents()
            }
            ContextActionItem(hermesString(AppStringKey.MENU_DIRECTORY), simpleIcon(AppIconName.Menu)) {
                if (consume()) onDirectory()
            }
            if (policy.canDelete) {
                HorizontalDivider()
                ContextActionItem(hermesString(AppStringKey.MENU_DELETE), R.drawable.ic_delete, destructive = true) {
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
                    policy.deleteAssessment.warningText.isNotBlank() &&
                    item.title == initialTitle &&
                    item.deletionReviewKeys() == keys
        }
    }
}

@Composable
private fun SessionChangedDialog(dismiss: () -> Unit) {
    HermesConfirmDialog(
        title = hermesString(AppStringKey.MENU_CHANGED),
        impact = hermesString(AppStringKey.MENU_CHECK),
        confirmLabel = hermesString(AppStringKey.MENU_DISMISS),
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
    deleteTitle: String = hermesString(AppStringKey.MENU_ASK_DELETE),
    deleteLabel: String = hermesString(AppStringKey.ACTION_DELETE),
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
    var error by remember(review) { mutableStateOf<AppStringKey?>(null) }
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
                error = if (deleting) AppStringKey.MENU_DELETE_CHECK else AppStringKey.MENU_RENAME_CHECK
            }
        }
    }

    AlertDialog(
        onDismissRequest = ::cancelEdit,
        containerColor = scheme.surfaceContainerHigh,
        shape = RoundedCornerShape(28.dp),
        title = {
            Text(
                if (deleting) deleteTitle else hermesString(AppStringKey.MENU_RENAME_TITLE),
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
                            policy.deleteAssessment?.warningText(LocalHermesLocale.current).orEmpty(),
                            style = MaterialTheme.typography.bodyMedium,
                            color = scheme.onSurfaceVariant,
                        )
                    } else {
                        if (item.title != review.initialTitle) {
                            Text(
                                hermesString(AppStringKey.MENU_RENAME_CHANGED, LocalHermesLocale.current.isolateTitle(item.title)),
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                        OutlinedTextField(
                            value = title,
                            onValueChange = { if (!busy) title = it },
                            enabled = !busy,
                            label = { Text(hermesString(AppStringKey.MENU_TITLE)) },
                            singleLine = true,
                            shape = RoundedCornerShape(16.dp),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
                val notice =
                    when (pause) {
                        ControlIssue.Offline -> hermesString(AppStringKey.MENU_PAUSE_OFFLINE)
                        ControlIssue.Restricted -> hermesString(AppStringKey.MENU_PAUSE_NETWORK)
                        ControlIssue.Unknown -> hermesString(AppStringKey.MENU_PAUSE_UNKNOWN)
                        null -> error?.let { hermesString(it) }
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
                    text = hermesString(AppStringKey.ACTION_CANCEL),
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
                            deleting && busy -> hermesString(AppStringKey.MENU_DELETING)
                            deleting -> deleteLabel
                            busy -> hermesString(AppStringKey.MENU_SAVING)
                            else -> hermesString(AppStringKey.ACTION_SAVE)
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
