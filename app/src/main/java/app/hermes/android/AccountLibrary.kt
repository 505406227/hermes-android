package app.hermes.android

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Compose observes the owner change even if the old and new library are both empty. */
internal fun LibraryArtifactIndex.observedOwner(profile: String): String? {
    change
    return sourceOwner(profile)
}

internal class LibraryActions(
    val owner: String,
    val canRead: (SafeLibraryArtifact) -> Boolean,
    val jump: (SafeLibraryArtifact) -> Unit,
    val setKept: (SafeLibraryArtifact, Boolean) -> Boolean,
    val dismiss: (SafeLibraryArtifact) -> Boolean,
    val undo: (SafeLibraryArtifact) -> Boolean,
    val downloadable: (SafeLibraryArtifact) -> Boolean,
    val download: suspend (SafeLibraryArtifact) -> ByteArray,
    val forward: ((LibraryDraft) -> Unit)? = null,
    val current: () -> Boolean = { false },
    val privateAllowed: (String, String) -> Boolean = { _, _ -> false },
    val deliveries: ServerDeliveryClient? = null,
    val confirmed: (DeliveryLookup) -> SafeLibraryArtifact? = { null },
    val reportExports: ReportExports? = null,
    val capture: (String, String) -> DeliveryPermission? = { _, _ -> null },
    val accessId: Any = owner,
    val resolveGenerated: (SafeLibraryArtifact) -> SafeLibraryArtifact? = { null },
    val editor: (SafeLibraryArtifact) -> LibraryFileLink? = { null },
    val services: ServiceAvailability? = null,
    val host: String? = null,
    val sourceOwner: (String) -> String? = { "" },
    val networkGrant: () -> DeliveryPermission = { { true } },
) {
    fun matchesReplyOwner(item: SafeLibraryArtifact) = sourceOwner(item.profile) == item.indexOwner

    /** Capture before the chooser, the first coroutine suspension or a thumbnail queue.
     * A fresh grant after revocation cannot finish a previously authorized operation. */
    fun captureItem(
        item: SafeLibraryArtifact,
        transfer: Boolean = false,
    ): DeliveryPermission {
        if (!canRead(item)) return { false }
        val prior = capture(item.profile, item.sessionId) ?: return { false }
        val generated = transfer && item.deliveryReference() != null
        val original = if (generated) editor(item) else null
        if (original?.edited == true) return { false }
        val route = if (generated || transfer && item.group?.file != null) networkGrant() else null
        val version =
            if (generated) {
                try {
                    deliveries?.lease(item) { prior() && canRead(item) } ?: return { false }
                } catch (_: ApiException) {
                    return { false }
                }
            } else {
                null
            }
        return {
            prior() &&
                route?.invoke() != false &&
                version?.current() != false &&
                original?.retained?.invoke() != false &&
                (!generated || editor(item)?.edited != true) &&
                canRead(item)
        }
    }
}

/** Holds the single pending library-to-draft handoff behind a live read check and identity clear. */
internal class LibraryPendingDraftState(
    private val canRead: (SafeLibraryArtifact) -> Boolean,
) {
    var pendingDraft by mutableStateOf<LibraryDraft?>(null)
        private set

    val hasPendingDraft: Boolean
        get() = pendingDraft != null

    fun requestForward(request: LibraryDraft): Boolean {
        if (!canRead(request.source)) return false
        pendingDraft = request
        return true
    }

    fun clearPendingDraft(expected: LibraryDraft) {
        if (pendingDraft === expected) pendingDraft = null
    }
}

/** One permission check for workbench, split pane, search and all result callbacks. */
internal class AccountLibrary(
    private val controller: Wave2WorkspaceController,
    private val groups: HostedGroups,
    private val current: () -> Boolean,
    private val canDisplay: (String) -> Boolean,
    private val denied: (String, String) -> Boolean,
    private val aliases: (String, String) -> Set<String>,
    private val photos: SentPhotoStore? = null,
) {
    private val index = controller.libraryIndex
    private val pendingDraftState = LibraryPendingDraftState(::canRead)

    val pendingDraft: LibraryDraft?
        get() = pendingDraftState.pendingDraft

    val hasPendingDraft: Boolean
        get() = pendingDraftState.hasPendingDraft

    fun requestForward(request: LibraryDraft): Boolean = pendingDraftState.requestForward(request)

    fun clearPendingDraft(expected: LibraryDraft) = pendingDraftState.clearPendingDraft(expected)

    init {
        groups.deliveryOwner = index::observedOwner
    }

    private val rooms by derivedStateOf { groups.rooms.filter { it.created && canDisplay(it.profile) && groups.canReadRoom(it) } }

    fun room(item: SafeLibraryArtifact): HostedGroupRoom? = item.sourceRoom(rooms, groups::canReadRoom)

    private fun authorized(item: SafeLibraryArtifact): Boolean = current() && item.accessibleInLibrary(canDisplay, denied, aliases, ::room)

    val visible by derivedStateOf {
        val permissions = mutableMapOf<Pair<String, String>, Boolean>()
        controller.libraryArtifacts
            .filter { item ->
                if (item.group != null || item.kind == LibraryArtifactKind.ATTACHMENT) {
                    authorized(item)
                } else {
                    permissions.getOrPut(item.profile to item.sessionId) { authorized(item) }
                }
            }.mapNotNull(::sanitizeLibraryArtifactForDisplay)
    }

    fun canRead(item: SafeLibraryArtifact): Boolean =
        authorized(item) &&
            index.sourceOwner(item.profile) == item.indexOwner &&
            visible.any { it.id == item.id && it.copy(kept = item.kept) == item }

    fun detailFor(
        item: SafeLibraryArtifact,
        access: TaskAccess,
    ): HermesWorkspace.Library? {
        val owner = access.owner(item.profile) ?: return null
        if (!canRead(item)) return null
        return HermesWorkspace.Library(item.profile, item.id, owner, item)
    }

    fun forgetRoom(room: HostedGroupRoom) {
        index.removeSession(room.profile, room.key)
        controller.refreshLibraryArtifacts()
    }

    suspend fun collectGroupResults() {
        var previous = emptyMap<Pair<String, String>, List<HostedGroupEvent>>()
        snapshotFlow {
            rooms.associateWith { room ->
                val owner = index.observedOwner(room.profile)
                groups.history(room).events.filter {
                    it.memberReply && !it.notice && !it.mine && it.sourceOwner.orEmpty() == owner
                }
            }
        }.collect { history ->
            for ((room, events) in history) {
                if (!current()) return@collect
                val old = previous[room.profile to room.key].orEmpty().associateBy { it.id }
                val arrivals = events.filter { old[it.id] != it }
                if (arrivals.isEmpty()) continue
                val grant = capture(room.profile, room.key) ?: continue
                if (!grant()) continue
                val prepared =
                    withContext(Dispatchers.Default) {
                        index.groupDeliveries(room, arrivals, setOf(room.profile))
                    }
                if (!grant() || room !in rooms || !groups.canReadRoom(room)) continue
                val now = groups.history(room).events.associateBy { it.id }
                val matched =
                    prepared.filter { item ->
                        val source = item.group ?: return@filter false
                        now[source.eventId]?.let { it.sourceOwner.orEmpty() == item.indexOwner && source.matches(it) } == true
                    }
                if (index.recordDeliveries(matched)) controller.refreshLibraryArtifacts()
            }
            previous = history.mapKeys { it.key.profile to it.key.key }
        }
    }

    private fun changed(updated: Boolean): Boolean {
        if (updated) controller.refreshLibraryArtifacts()
        return updated
    }

    fun keepGroup(
        room: HostedGroupRoom,
        event: HostedGroupEvent,
        file: HostedGroupFile?,
    ): Boolean {
        if (!current() || room !in rooms || !groups.canReadRoom(room)) return false
        val original = groups.history(room).events.singleOrNull { it.id == event.id && it.seq == event.seq }
        if (original != event || event.sourceOwner.orEmpty() != index.sourceOwner(room.profile)) return false
        return changed(index.keepGroupMessage(room, event, file, setOf(room.profile)))
    }

    fun keep(
        profile: String,
        session: String,
        conversation: SessionState,
        message: ChatMsg,
        text: String,
        photo: UserBubbleAttachment?,
    ): Boolean {
        val owner = index.sourceOwner(profile) ?: return false
        val row = message.serverId ?: return false
        if (conversation.directoryLegacy ||
            conversation.showingPreview ||
            conversation.historySessionId != session ||
            conversation.botProfile != profile ||
            message.nativeFailure != null ||
            !message.completedReply
        ) {
            return false
        }
        val original = conversation.messages.singleOrNull { it.role == message.role && it.serverId == row } ?: return false
        if (original.plainText != message.plainText || original.attachmentNames != message.attachmentNames) return false
        val history = profileSessionKey(profile, session)
        if (!original.matchesArtifactSource(history, owner) || !message.matchesArtifactSource(history, owner)) return false
        val title = conversation.displayTitle
        val item =
            if (photo != null) {
                val source = photos?.source(profile, session, original, photo) ?: return false
                val time = message.sentAt.takeIf { it > 0L } ?: System.currentTimeMillis()
                keptPrivatePicture(profile, session, title, row, time, photo.name, source)
            } else {
                keptPrivateText(profile, session, title, original, text)
            } ?: return false
        return authorized(item) && changed(index.keepFromMessage(item.copy(indexOwner = owner)))
    }

    /** Resolve only attachments of an actual selected row. This never adds a library entry. */
    fun transcriptImage(
        conversation: SessionState,
        room: HostedGroupRoom?,
        entry: TranscriptEntry,
        index: Int,
        currentSource: () -> Boolean,
        attachments: (ChatMsg) -> List<UserBubbleAttachment>,
    ): TranscriptImage? {
        if (!current() || !currentSource() || index !in entry.files.indices) return null
        if (room != null) {
            if (room !in rooms || !groups.canReadRoom(room)) return null
            val event = groups.history(room).events.singleOrNull { it.id == entry.groupEvent && it.seq == entry.sequence } ?: return null
            if (event.excerptOnly || event.notice || event.scheduled || !groups.ownsDelivery(room, event)) return null
            val file = event.files.getOrNull(index) ?: return null
            if (file.id.isBlank() ||
                file.name != entry.files[index] ||
                file.size !in 1L..MAX_COMPOSER_ATTACHMENT_BYTES.toLong() ||
                file.mime.lowercase() !in setOf("image/jpeg", "image/png", "image/gif", "image/webp") ||
                event.files.count { it.id == file.id } != 1
            ) {
                return null
            }

            val read = groups.captureDownload(room)

            fun available() =
                current() &&
                    currentSource() &&
                    read() &&
                    groups.ownsDelivery(room, event) &&
                    room in rooms &&
                    groups.canReadRoom(room) &&
                    groups.supports(room.profile, "groups.attachment.download") &&
                    groups.history(room).let { it.driver && it.events.singleOrNull { row -> row.id == event.id } == event }
            if (!available()) return null
            return TranscriptImage(::available, fromGroup = true) {
                withContext(Dispatchers.Main.immediate) {
                    check(available())
                    groups.download(room, event, file, ::available).also { check(available()) }
                }
            }
        }
        val store = photos ?: return null
        val profile = conversation.botProfile ?: return null
        val owner = this.index.sourceOwner(profile) ?: return null
        val id = conversation.historySessionId ?: return null
        val history = profileSessionKey(profile, id)
        val row = entry.row?.server ?: return null
        if (!entry.mine || conversation.directoryLegacy || conversation.showingPreview) return null
        val original = conversation.messages.singleOrNull { it.serverId == row && it.role == "user" } ?: return null
        if (original.nativeFailure != null ||
            !original.completedReply ||
            !original.matchesArtifactSource(history, owner) ||
            original.attachmentNames.getOrNull(index) != entry.files[index]
        ) {
            return null
        }
        val photo = attachments(original).getOrNull(index) ?: return null
        val source = store.source(profile, id, original, photo) ?: return null
        val lookingAt =
            keptPrivatePicture(profile, id, "", row, original.sentAt, photo.name, source)?.copy(indexOwner = owner) ?: return null

        fun available() =
            currentSource() &&
                conversation.botProfile == profile &&
                conversation.historySessionId == id &&
                !conversation.directoryLegacy &&
                !conversation.showingPreview &&
                this.index.sourceOwner(profile) == owner &&
                authorized(lookingAt) &&
                store.available(lookingAt) &&
                conversation.messages.singleOrNull { it.role == "user" && it.serverId == row }?.let {
                    it.matchesArtifactSource(history, owner) &&
                        it.attachmentNames == original.attachmentNames &&
                        it.attachmentIds == original.attachmentIds &&
                        it.plainText == original.plainText
                } == true
        if (!available()) return null
        return TranscriptImage(::available, thumbnailUri = photo.localUri) {
            check(available())
            store.read(lookingAt).also { check(available()) }
        }
    }

    private fun downloadable(item: SafeLibraryArtifact): Boolean {
        item.deliveryReference()?.let { return !it.large && canRead(item) }
        if (item.picture != null) return canRead(item) && photos?.available(item) == true
        val file = item.group?.file ?: return false
        return file.size in 1L..MAX_COMPOSER_ATTACHMENT_BYTES.toLong() &&
            canRead(item) &&
            groups.supports(item.profile, "groups.attachment.download")
    }

    private suspend fun download(
        item: SafeLibraryArtifact,
        original: DeliveryPermission,
    ): ByteArray {
        val grant = checkNotNull(capture(item.profile, item.sessionId))
        val route = if (item.picture == null) controller.captureFileRoute() else null

        fun permitted() = grant() && route?.invoke() != false && downloadable(item) && original()
        check(permitted()) { "当前无法读取原件" }
        if (item.deliveryReference() != null) return controller.serverDeliveries.download(item, ::permitted)
        if (item.picture != null) {
            val bytes = withContext(Dispatchers.IO) { requireNotNull(photos).read(item) }
            check(permitted()) { "文件来源已不可访问" }
            return bytes
        }
        val room = checkNotNull(room(item))
        val source = requireNotNull(item.group)
        val event = groups.sourceEvent(room, GroupEventLocation(room.key, source.eventId), source.sequence)
        check(event.sourceOwner.orEmpty() == item.indexOwner && source.matches(event) && permitted()) { "原始附件已变化或不可访问" }
        val bytes = groups.download(room, event, requireNotNull(source.file), ::permitted)
        check(permitted()) { "文件来源已不可访问" }
        return bytes
    }

    val owner get() = controller.accountKey

    fun capture(
        profile: String,
        session: String,
    ): DeliveryPermission? {
        val permitted = controller.captureDelivery(profile, session)
        if (session.startsWith("group:")) {
            val room = rooms.singleOrNull { it.key == session && it.profile == profile } ?: return null
            val group = groups.captureDownload(room)
            return { permitted() && group() && current() }
        }
        return {
            permitted() &&
                current() &&
                canDisplay(profile) &&
                privateLibrarySourceAllowed(profile, session, denied, aliases)
        }
    }

    private fun resolveGenerated(reply: SafeLibraryArtifact): SafeLibraryArtifact? {
        if (!authorized(reply)) return null
        // A reply may predate the history proof. Use only a matching canonical
        // receipt and validate its stronger fingerprint, never the unstamped row.
        return visible.singleOrNull { it.sameDeliveryAs(reply) }?.takeIf(index::currentReceipt)
    }

    fun actions(
        fileLink: (LibraryEditProof) -> LibraryFileLink? = { null },
        forward: ((LibraryDraft) -> Unit)? = null,
        open: (SafeLibraryArtifact) -> Unit,
    ): LibraryActions {
        fun editorFor(item: SafeLibraryArtifact): LibraryFileLink? {
            val ref = item.deliveryReference()
            if (ref?.canEditPreview != true || !authorized(item) || index.sourceOwner(item.profile) != item.indexOwner) return null
            if (!canRead(item) || !index.currentReceipt(item)) {
                val probe = fileLink(LibraryEditProof(item, controller.serverDeliveries) { false })
                return if (probe?.edited == true) LibraryFileLink(true, { false }, { false }) else null
            }
            return capture(item.profile, item.sessionId)?.let { grant ->
                fileLink(
                    LibraryEditProof(item, controller.serverDeliveries) {
                        grant() && canRead(item) && index.currentReceipt(item)
                    },
                )
            }
        }
        return LibraryActions(
            owner = controller.accountKey,
            canRead = ::canRead,
            jump = { if (canRead(it)) open(it) },
            setKept = { item, kept -> canRead(item) && changed(index.setKept(item, kept)) },
            dismiss = { canRead(it) && changed(index.dismiss(it)) },
            undo = { authorized(it) && changed(index.restoreDismissed(it)) },
            downloadable = { item -> downloadable(item) && editorFor(item)?.edited != true },
            download = { item ->
                check(editorFor(item)?.edited != true) { "原文件已在手机上更新" }
                download(item) { editorFor(item)?.edited != true }
            },
            forward = forward,
            current = current,
            deliveries = controller.serverDeliveries,
            confirmed = controller.confirmedDeliveries::get,
            reportExports = controller.reportExports,
            capture = ::capture,
            accessId = this,
            resolveGenerated = ::resolveGenerated,
            editor = ::editorFor,
            services = controller.libraryServices,
            host = controller.libraryHost,
            sourceOwner = index::observedOwner,
            networkGrant = controller::captureFileRoute,
            privateAllowed = { profile, session ->
                current() && canDisplay(profile) && privateLibrarySourceAllowed(profile, session, denied, aliases)
            },
        )
    }
}

@Composable
internal fun BindAccountLibraryEffects(
    accountLibrary: AccountLibrary,
    groups: HostedGroups,
    templates: TaskTemplateStore,
) {
    DisposableEffect(accountLibrary, groups, templates) {
        groups.onForgetRoom = { room ->
            templates.retireRoom(room.profile, room.key)
            accountLibrary.forgetRoom(room)
        }
        onDispose { groups.onForgetRoom = null }
    }
    LaunchedEffect(accountLibrary) { accountLibrary.collectGroupResults() }
}

internal fun routeRootLibraryArtifact(
    item: SafeLibraryArtifact,
    roomFor: (SafeLibraryArtifact) -> HostedGroupRoom?,
    openGroup: (HostedGroupRoom) -> Unit,
    requestGroupEvent: (GroupEventLocation) -> Unit,
    revealDestinationChat: () -> Unit,
    openWorkspaceSession: (id: String, rowId: Long?, profile: String) -> Unit,
) {
    val source = item.group
    if (source != null) {
        roomFor(item)?.let { room ->
            openGroup(room)
            requestGroupEvent(GroupEventLocation(room.key, source.eventId))
            revealDestinationChat()
        }
    } else {
        openWorkspaceSession(item.sessionId, item.messageId, item.profile)
    }
}

internal fun buildRootLibraryActions(
    accountLibrary: AccountLibrary,
    parity: ParityRootState,
    taskAccess: TaskAccess,
    minimal: Boolean,
    openGroup: (HostedGroupRoom) -> Unit,
    inboxState: RootResultAndInboxState,
    revealDestinationChat: () -> Unit,
    sessionNavigation: SessionNavigationCoordinator,
): LibraryActions =
    accountLibrary.actions(
        fileLink = { parity.fileLink(it, taskAccess) },
        forward =
            if (minimal) {
                null
            } else {
                { draft -> accountLibrary.requestForward(draft) }
            },
    ) { item ->
        routeRootLibraryArtifact(
            item = item,
            roomFor = accountLibrary::room,
            openGroup = openGroup,
            requestGroupEvent = { location -> inboxState.requestGroupEvent(location) },
            revealDestinationChat = revealDestinationChat,
            openWorkspaceSession = { id, rowId, profile ->
                sessionNavigation.openWorkspaceSession(
                    id = id,
                    rowId = rowId,
                    profile = profile,
                )
            },
        )
    }
