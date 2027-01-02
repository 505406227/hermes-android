package app.hermes.android

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import okhttp3.HttpUrl

/** Keep draft destinations, archive checks and the final receipt on the same directory identities. */
internal class ShareDirectorySnapshot(
    state: ChatState,
    archived: Collection<DirectorySession> = emptyList(),
) {
    private val entries = state.directory.sessions()
    private val originals = entries.groupBy { it.storedSessionId }
    private val sessions = state.sessions.values.toList()
    val index = SessionIdentityIndex.from(state.directory, archived, state.knownForkLinks)
    private val archivedKeys =
        (entries.filter { it.archived } + archived).flatMapTo(mutableSetOf()) {
            index.normalizedForRouting(it).routingKeys(index.forkChildKeys)
        }

    /** Keep the original row for equality. Only the selected branch can authorize access to an editor. */
    fun originalFor(row: DirectorySession): DirectorySession? =
        originals[row.storedSessionId]?.singleOrNull()?.takeIf { index.normalizedForRouting(it) == row }

    fun accessKeys(entry: DirectorySession): Set<String> =
        entry.branchAccessKeys(index.normalizedForRouting(entry), index.forkChildKeys, index.forkParentsByChild)

    fun isOpen(session: SessionState): Boolean =
        !session.archivedKnown &&
            session.writePolicy != SessionWritePolicy.ReadOnly(ReadOnlyReason.Archived) &&
            !index.crossesForkBoundary(session) &&
            session.knownSessionKeys().none(archivedKeys::contains)

    fun isOpen(entry: DirectorySession): Boolean =
        !entry.archived && index.normalizedForRouting(entry).routingKeys(index.forkChildKeys).none(archivedKeys::contains)

    fun matches(
        entry: DirectorySession,
        canonical: String?,
        editor: SessionState?,
        routed: DirectorySession = index.normalizedForRouting(entry),
    ): Boolean =
        originalFor(routed) == entry &&
            isOpen(entry) &&
            index.canonicalKey(entry) == canonical &&
            index.findLocalSession(entry, sessions) === editor &&
            (editor == null || isOpen(editor))
}

/** Selection is a receipt for one editor, room or directory entry, never just a visible title. */
internal data class ShareRecipient(
    val key: String,
    val owner: TaskOwner,
    val editor: AttachmentOwner? = null,
    val slot: PrivateDraftRecipient? = null,
    val entry: DirectorySession? = null,
    val canonical: String? = null,
    val accessKeys: Set<String> = entry?.allKnownKeys().orEmpty(),
    val routed: DirectorySession? = null,
    val group: HostedGroupRoom? = null,
    val binding: HostedGroups.AttachmentScope? = null,
)

internal fun formatShareAccount(
    origin: HttpUrl,
    userId: String?,
    account: AuthAccountInfo?,
    locale: HermesLocale = HermesLocale.ZH_CN,
    context: Context? = null,
): String {
    // The device identity is an internal runtime key, not a user-facing login.
    if (origin == phoneOrigin) {
        return if (context != null) ShareText.LOCAL.localized(context, locale) else ShareText.LOCAL.localized(locale)
    }
    val site = locale.isolateTitle(origin.toString().removeSuffix("/"))
    val id = userId?.takeIf { it.isNotBlank() }
    val verified = account?.takeIf { id != null && it.authenticated && it.subject == id && it.serverHost == origin.host }

    fun readable(value: String): Boolean =
        value.isNotBlank() &&
            value.none {
                it.isISOControl() ||
                    it == '\u061c' ||
                    it in '\u200e'..'\u200f' ||
                    it in '\u2028'..'\u202e' ||
                    it in '\u2066'..'\u2069'
            }

    val name = verified?.primaryLabel?.takeIf { it != id && it.length <= 64 && readable(it) }
    val email = verified?.email?.takeIf { it.length <= 64 && '@' in it && readable(it) }
    val label =
        when {
            name != null && email != null && !name.contains(email, ignoreCase = true) ->
                if (context != null) {
                    context.forHermesLocale(locale).resources.getString(
                        R.string.sys_misc_share_account_name_email,
                        locale.isolateTitle(name),
                        locale.isolateTitle(email),
                    )
                } else if (locale == HermesLocale.ZH_CN ||
                    locale == HermesLocale.SYSTEM
                ) {
                    "$name（$email）"
                } else {
                    "${locale.isolateTitle(name)} (${locale.isolateTitle(email)})"
                }
            name != null -> locale.isolateTitle(name)
            email != null -> locale.isolateTitle(email)
            id == null || !readable(id) -> {
                val unverified =
                    if (context != null) {
                        ShareText.UNVERIFIED.localized(context, locale)
                    } else {
                        ShareText.UNVERIFIED.localized(locale)
                    }
                return "$unverified · $site"
            }
            id.length > 16 -> locale.isolateTitle("${id.take(8)}…${id.takeLast(4)}")
            else -> locale.isolateTitle(id)
        }
    val accountWord = if (context != null) ShareText.ACCOUNT.localized(context, locale) else ShareText.ACCOUNT.localized(locale)
    return "$accountWord $label · $site"
}

internal fun HermesLocale.questionDestination(
    account: String,
    profile: String?,
    context: Context? = null,
): String {
    val botWord = if (context != null) ShareText.BOT.localized(context, this) else ShareText.BOT.localized(this)
    return "$account · $botWord ${isolateTitle(profile.orEmpty())}"
}

internal fun formatShareChoiceSubtitle(
    profile: String,
    rawId: String?,
    disambiguate: Boolean,
    locale: HermesLocale = HermesLocale.ZH_CN,
): String {
    val cleanId = rawId?.trim()?.takeIf(String::isNotEmpty)
    if (!disambiguate || cleanId == null) return locale.isolateTitle(profile)
    val suffix = if (cleanId.length > 10) "…${cleanId.takeLast(6)}" else cleanId
    return "${locale.isolateTitle(profile)} · ${locale.isolateTitle(suffix)}"
}

@Composable
internal fun ShareNoticeDialog(
    message: ShareMessage,
    dismiss: () -> Unit,
) {
    val context = LocalContext.current
    val locale = LocalHermesLocale.current
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text(ShareText.TITLE.localized(context, locale)) },
        text = { Text(message.localized(context, locale)) },
        confirmButton = { TextButton(onClick = dismiss) { Text(stringResource(R.string.parity_menu_dismiss)) } },
    )
}

private class ShareChoice(
    val recipient: ShareRecipient,
    val title: String,
    val select: () -> Unit,
) {
    val key: String get() = recipient.key
    val profile: String get() = recipient.owner.profile
    val rawId: String?
        get() =
            recipient.entry?.storedSessionId?.rawSessionId()
                ?: recipient.editor?.session?.sessionId
                ?: recipient.group?.id
    val searchSubtitle: String get() {
        val id = rawId
        return if (id.isNullOrBlank()) profile else "$profile · $id"
    }
}

private fun SharedContentInbox.reviewBatch(showFirstQuestion: Boolean): SharedContentBatch? =
    batches.firstOrNull { !it.isFirstQuestion } ?: batches.firstOrNull { showFirstQuestion && it.isFirstQuestion }

internal fun SharedContentInbox?.receiverVisible(showFirstQuestion: Boolean): Boolean =
    this != null && (notice != null || reviewBatch(showFirstQuestion) != null)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SharedContentDestination(
    inbox: SharedContentInbox?,
    page: MobilePageDestination?,
    state: ChatState,
    store: ComposerAttachmentStore,
    rooms: List<HostedGroupRoom>,
    currentRoom: HostedGroupRoom?,
    canEdit: (SessionState, ShareDirectorySnapshot) -> Boolean,
    canDisplayProfile: (String?) -> Boolean,
    canUseEntry: (DirectorySession, ShareDirectorySnapshot) -> Boolean,
    newDrafts: List<PrivateDraftRecipient>,
    access: TaskAccess,
    intake: AttachmentIntake,
    groupScope: (String) -> HostedGroups.AttachmentScope,
    server: String?,
    onNew: (PrivateDraftRecipient, SharedContentBatch) -> Unit,
    onLocal: (SessionState, SharedContentBatch) -> Unit,
    onRemote: (DirectorySession, SharedContentBatch) -> Unit,
    onGroup: (HostedGroupRoom, SharedContentBatch) -> Unit,
    library: LibraryDraft? = null,
    cancelLibrary: () -> Unit = {},
    showFirstQuestion: Boolean = true,
    postponeFirstQuestion: () -> Unit = {},
    currentDirectory: () -> ShareDirectorySnapshot = { ShareDirectorySnapshot(state) },
) {
    val context = LocalContext.current
    val locale = LocalHermesLocale.current
    val batch = page?.batch ?: library?.batch ?: inbox?.reviewBatch(showFirstQuestion)
    if (batch == null || !state.logged || !state.queueRestoreReady) {
        if (page == null && library == null && inbox != null) {
            inbox.notice?.let { ShareNoticeDialog(it, inbox::dismissNotice) }
        }
        return
    }
    val notice =
        when {
            page != null -> page.notice
            library != null -> library.notice
            else -> inbox?.notice?.localized(context, locale)
        }
    val current = state.current
    val currentId = "current:${current.botProfile}:${current.key}:${current.hostedRoomKey.orEmpty()}"
    val directory = currentDirectory()
    val recent =
        sessionSidebarItems(
            state,
            onLocal = {},
            onRemote = {},
            canDisplayProfile = canDisplayProfile,
            includeCached = true,
            index = directory.index,
        )
    val choices =
        buildList {
            val currentOwner = current.botProfile?.let(access::owner)
            val currentEditor = intake.dropOwner(current)
            if (currentOwner != null && currentEditor != null && canEdit(current, directory)) {
                val label =
                    currentRoom?.name ?: current.displayTitle.ifBlank { stringResource(R.string.parity_chat_new) }
                val id = ShareRecipient(currentId, currentOwner, editor = currentEditor, group = currentRoom)
                add(
                    ShareChoice(id, "${ShareText.CURRENT.localized(context, locale)} · ${locale.isolateTitle(label)}") {
                        if (state.current ===
                            current
                        ) {
                            onLocal(current, batch)
                        }
                    },
                )
            }
            for (draft in newDrafts) {
                val profile = draft.owner.profile
                if (current === state.composer && current.botProfile == profile && currentRoom == null) continue
                val id = ShareRecipient("new:$profile", draft.owner, slot = draft)
                add(ShareChoice(id, ShareText.PRIVATE.localized(context, locale)) { onNew(draft, batch) })
            }
            for (row in recent) {
                if (row.selected || row.key == "local:${state.composer.key}" || row.cloudArchived) continue
                if (row.isExternalChannelItem() || row.hasUnknownSourceChannel()) continue
                val profile = row.resolvedProfileName() ?: continue
                val owner = access.owner(profile) ?: continue
                val routed = row.directoryEntry
                val entry = routed?.let(directory::originalFor)
                if (routed != null && entry == null) continue
                val local =
                    when {
                        entry != null -> directory.index.findLocalSession(entry, state.sessions.values)
                        row.key.startsWith("local:") -> state.sessions[row.key.removePrefix("local:")]
                        else ->
                            state.sessions.values.singleOrNull {
                                val id = it.sessionId
                                id != null && it.botProfile == profile && profileSessionKey(profile, id) in row.sessionIds
                            }
                    }
                val editor = local?.let(intake::dropOwner)
                if (local != null && (editor == null || !canEdit(local, directory) || local.botProfile != profile)) continue
                if (entry == null && local == null) continue
                if (entry != null && (!directory.isOpen(entry) || !canUseEntry(entry, directory))) continue
                if (!canDisplayProfile(profile) || row.sessionIds.any { it.sessionProfile() != profile }) continue
                val address = "private:$profile:${entry?.storedSessionId ?: row.key}"
                val id =
                    ShareRecipient(
                        address,
                        owner,
                        editor = editor,
                        entry = entry,
                        routed = routed,
                        canonical = entry?.let { directory.index.canonicalKey(it) },
                        accessKeys = entry?.let(directory::accessKeys).orEmpty(),
                    )
                add(
                    ShareChoice(id, row.title) {
                        if (entry != null) {
                            onRemote(entry, batch)
                        } else if (local != null) {
                            onLocal(local, batch)
                        }
                    },
                )
            }
            for (group in rooms) {
                if (group.key == currentRoom?.key || group.members.isEmpty() || !canDisplayProfile(group.profile)) continue
                val owner = access.owner(group.profile) ?: continue
                val id = ShareRecipient("group:${group.profile}:${group.key}", owner, group = group, binding = groupScope(group.key))
                add(ShareChoice(id, group.name) { onGroup(group, batch) })
            }
        }
    var chosen by remember(inbox, batch) {
        mutableStateOf(if (library == null && !batch.isFirstQuestion) choices.singleOrNull { it.key == currentId }?.recipient else null)
    }
    var query by remember(inbox, batch.id) { mutableStateOf("") }
    val duplicatePairs =
        choices
            .groupingBy { it.profile to it.title }
            .eachCount()
            .filterValues { it > 1 }
            .keys
    val matches =
        if (query.isBlank()) {
            choices
        } else {
            val search = query.trim()
            choices.filter { it.title.contains(search, true) || it.searchSubtitle.contains(search, true) }
        }
    // Removing a chosen row, changing the Bot for new conversations or filtering the list cannot retarget a share.
    var election by remember(inbox, batch) { mutableStateOf(0L) }
    val permission =
        remember(access, chosen, election) {
            chosen?.let { receipt ->
                val keys =
                    buildSet<String> {
                        addAll(receipt.accessKeys)
                        receipt.editor
                            ?.session
                            ?.historySessionId
                            ?.let { add(it) }
                    }
                access.captureDirectoryPermission(receipt.owner, keys)
            }
        }
    var stale by remember(inbox, batch, election) { mutableStateOf(false) }
    val revoked = chosen != null && (stale || permission?.invoke() != true || choices.none { it.recipient == chosen })
    if (revoked && !stale) SideEffect { stale = true }
    val selected = if (revoked) null else matches.singleOrNull { it.recipient == chosen }
    val existing = selected?.recipient?.let { target -> (target.editor?.session ?: target.slot?.editor)?.draftAttachments }
    val versionNotice =
        remember(batch, existing, store, context, locale) {
            existing?.let { shareVersionNoticeLocalized(batch, it, context, locale, store::hasFile) }
        }

    fun confirm() {
        val choice = selected ?: return
        val receipt = choice.recipient
        val currentSelection =
            receipt == chosen &&
                permission?.invoke() == true &&
                access.retains(receipt.owner) &&
                receipt.editor?.let(intake::owns) != false &&
                receipt.binding?.let { groupScope(it.slot) == it } != false &&
                receipt.entry?.let { entry ->
                    val routed = receipt.routed
                    val snapshot = currentDirectory()
                    routed != null &&
                        snapshot.matches(entry, receipt.canonical, receipt.editor?.session, routed) &&
                        access.captureDirectoryPermission(receipt.owner, snapshot.accessKeys(entry))() &&
                        canUseEntry(entry, snapshot)
                } != false
        if (currentSelection) choice.select() else stale = true
    }
    val dismiss: () -> Unit =
        when {
            batch.isFirstQuestion -> postponeFirstQuestion
            page != null -> page.dismiss
            library != null -> cancelLibrary
            else -> ({ inbox?.discard(batch.id) })
        }
    val title =
        when {
            page != null -> ShareText.PAGE
            library?.content?.draftAction == LibraryDraftAction.Attach -> ShareText.ATTACHMENT
            batch.isFirstQuestion -> ShareText.ASK_WHERE
            batch.attachments.isEmpty() -> ShareText.TEXT
            batch.attachments.all { it.isImage } -> ShareText.IMAGES
            else -> ShareText.PDF
        }.localized(context, locale)
    ModalBottomSheet(
        onDismissRequest = dismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        dragHandle = { HermesBottomSheetHandle() },
        containerColor = MaterialTheme.colorScheme.surface,
    ) {
        Column(Modifier.fillMaxWidth().imePadding().padding(horizontal = 20.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            if (server != null) Text(server, style = MaterialTheme.typography.bodySmall)
            LazyColumn(Modifier.fillMaxWidth().weight(1f, fill = false).heightIn(max = 460.dp)) {
                item {
                    SharedContentPreviews(batch, store)
                    if (notice != null) {
                        Text(notice, color = LocalPalette.current.accent)
                    } else if (versionNotice != null) {
                        Text(versionNotice, style = MaterialTheme.typography.bodySmall)
                    }
                    if (revoked) Text(ShareText.STALE.localized(context, locale), color = MaterialTheme.colorScheme.error)
                    if (choices.size > 6 || query.isNotEmpty()) {
                        OutlinedTextField(
                            value = query,
                            onValueChange = { query = it },
                            singleLine = true,
                            label = { Text(ShareText.SEARCH.localized(context, locale)) },
                            modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
                        )
                    }
                    if (matches.isEmpty()) {
                        Text(
                            (if (query.isBlank()) ShareText.UNAVAILABLE else ShareText.NO_MATCH).localized(context, locale),
                            modifier = Modifier.padding(vertical = 12.dp),
                        )
                    }
                }
                items(matches, key = { it.key }) { row ->
                    val disambiguate = (row.profile to row.title) in duplicatePairs
                    ShareTargetRow(row, disambiguate, !revoked && chosen == row.recipient) {
                        if (library?.busy != true) {
                            chosen = row.recipient
                            election++
                        }
                    }
                }
            }
            Row(
                Modifier.fillMaxWidth().padding(vertical = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(onClick = dismiss) {
                    Text(
                        if (batch.isFirstQuestion) {
                            ShareText.LATER.localized(context, locale)
                        } else {
                            stringResource(R.string.parity_action_cancel)
                        },
                    )
                }
                HermesButton(
                    text = (if (library?.busy == true) ShareText.READING else ShareText.ADD).localized(context, locale),
                    onClick = ::confirm,
                    maxLines = 3,
                    enabled = selected != null && library?.busy != true,
                    style = HermesButtonStyle.Primary,
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

private fun shareVersionNoticeLocalized(
    batch: SharedContentBatch,
    draft: List<ComposerAttachment>,
    context: Context,
    locale: HermesLocale,
    readable: (ComposerAttachment) -> Boolean,
): String? {
    var repeated = false
    for (file in batch.attachments) {
        if (draft.any { it.sameImport(file, readable) }) {
            repeated = true
        } else if (draft.any { it.name == file.name || file.sourceUri != null && it.sourceUri == file.sourceUri }) {
            return ShareText.VERSIONS.localized(context, locale)
        }
    }
    return if (repeated) ShareText.DUPLICATE.localized(context, locale) else null
}

private fun processedPhotoNoticeLocalized(
    context: Context,
    items: Collection<ComposerAttachment>,
    locale: HermesLocale,
): String {
    val processed = items.filter { it.processedCopy && it.isImage }
    if (processed.isEmpty()) return ShareText.ORIGINAL_KEPT.localized(context, locale)
    val states = processed.map { classifyProcessedPhotoOriginal(it.sourceUri) }.toSet()
    val copy =
        when {
            states == setOf(ProcessedPhotoOriginalState.EXTERNAL_SOURCE) -> ShareText.ORIGINAL_KEPT
            states == setOf(ProcessedPhotoOriginalState.IN_APP_DELETED) -> ShareText.ORIGINAL_REMOVED
            ProcessedPhotoOriginalState.IN_APP_DELETED in states -> ShareText.SOME_REMOVED
            else -> ShareText.UNKNOWN_ORIGINAL
        }
    return copy.localized(context, locale)
}

@Composable
private fun SharedContentPreviews(
    batch: SharedContentBatch,
    store: ComposerAttachmentStore,
) {
    val p = LocalPalette.current
    val context = LocalContext.current
    val locale = LocalHermesLocale.current
    val importMessage =
        batch.skipped?.localized(context, locale) ?: batch.importNotice?.let {
            if (locale == HermesLocale.ZH_CN || locale == HermesLocale.SYSTEM) it else ShareText.MISSING.localized(context, locale)
        }
    importMessage?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
    val processed = batch.attachments.filter { it.isImage && it.processedCopy }
    if (processed.isNotEmpty()) {
        val count =
            context
                .forHermesLocale(locale)
                .resources
                .getQuantityString(R.plurals.sys_misc_share_processed_count, processed.size, processed.size)
        val notice = processedPhotoNoticeLocalized(context, processed, locale)
        val separator = if (locale == HermesLocale.ZH_CN || locale == HermesLocale.JA) "" else " "
        Text(
            count + separator + notice,
            color = p.ink,
            style = MaterialTheme.typography.bodySmall,
        )
    }
    if (batch.text.isNotBlank()) {
        Text(batch.text, Modifier.padding(bottom = 8.dp), color = p.ink, maxLines = 4, overflow = TextOverflow.Ellipsis)
    }
    LazyRow(Modifier.padding(bottom = 8.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        items(batch.attachments, key = { it.id }) { item ->
            if (item.isImage) {
                val uri = remember(store, item) { store.previewUri(item) }
                Column {
                    ComposerPicture(uri, 128, p, Modifier.size(54.dp).clip(RoundedCornerShape(8.dp)), ContentScale.Crop, item.name)
                    if (item.processedCopy) {
                        Text(
                            ShareText.COPY.localized(context, locale),
                            color = p.ink,
                            style = MaterialTheme.typography.labelSmall,
                        )
                    }
                }
            } else {
                Text(item.name, maxLines = 2, overflow = TextOverflow.Ellipsis, color = p.ink)
            }
        }
    }
}

@Composable
private fun ShareTargetRow(
    choice: ShareChoice,
    disambiguate: Boolean,
    selected: Boolean,
    onClick: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().selectable(selected, role = Role.RadioButton, onClick = onClick).heightIn(min = 48.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected, onClick = null)
        Column {
            Text(choice.title, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(
                formatShareChoiceSubtitle(choice.profile, choice.rawId, disambiguate, LocalHermesLocale.current),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}
