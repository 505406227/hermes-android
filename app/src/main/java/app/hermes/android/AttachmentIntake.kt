package app.hermes.android

import android.content.Context
import android.net.Uri
import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal enum class AttachmentSource { Camera, Photos, Files }

internal data class AttachmentOwner(
    val session: SessionState,
    val auth: Int,
    private val access: Long = session.accessRevision,
    private val profile: String? = session.botProfile,
    private val room: String? = session.hostedRoomKey,
    private val scope: HostedGroups.AttachmentScope? = null,
    private val grant: PhoneProfileAccess? = null,
    private val history: String? = session.historySessionId,
    private val slot: String = session.composerSlot,
) {
    fun validForRead(state: ChatState): Boolean =
        state.appScope.isActive &&
            state.logged &&
            state.authGeneration == auth &&
            session.accessRevision == access &&
            session.historySessionId == history &&
            session.composerSlot == slot &&
            grant?.current != false &&
            session.botProfile == profile &&
            session.hostedRoomKey == room &&
            (room == null || scope == null || scope.roomKey == room) &&
            (state.composer === session || state.sessions[session.key] === session)

    fun valid(state: ChatState): Boolean =
        validForRead(state) &&
            !session.previewUnavailable &&
            !session.directoryViewOnly &&
            !session.forkQuarantined &&
            session.writePolicy.canWrite
}

/** Keep the draft order for number badges. A lost local copy can be selected again. */
internal fun List<ComposerAttachment>.recentPhotoMarks(readable: (ComposerAttachment) -> Boolean): List<ComposerAttachment?> =
    filter { it.isImage }.map { photo -> photo.takeIf { it.sourceUri != null && readable(it) } }

/** Pin existing versions of this source while the user-selected photo is being read. */
internal class RecentPhotoSelection(
    private val source: String,
    draft: List<ComposerAttachment>,
) {
    val previous = draft.filter { it.sourceUri == source }
    val usesExistingSlot = previous.isNotEmpty()

    fun current(draft: List<ComposerAttachment>): Boolean = previous == draft.filter { it.sourceUri == source }

    fun accepts(file: ComposerAttachment): Boolean =
        file.isImage && file.sourceUri == source && (previous.isEmpty() || previous.count { it.sameImport(file) } == 1)
}

internal fun recentPhotoVersionNotice(
    context: Context,
    locale: HermesLocale,
): String = context.forHermesLocale(locale).resources.getString(R.string.chat_misc_recent_photo_version_notice)

private data class AttachmentSourceKey(
    val owner: AttachmentOwner,
    val uri: Uri,
)

private class DraftImport(
    val key: AttachmentSourceKey,
    photoOnly: Boolean,
    val usesExistingSlot: Boolean = false,
) {
    var reservesPhoto by mutableStateOf(photoOnly)
}

internal const val PHOTO_LIMIT_NOTICE = "一条消息最多可附 $MAX_COMPOSER_IMAGES 张图片"

/** UI and system results reserve on Main. The mutex preserves request order across suspending file reads. */
internal class AttachmentIntake(
    private val state: ChatState,
    val store: ComposerAttachmentStore,
    private val canEdit: (SessionState) -> Boolean = { true },
    private val roomScope: (SessionState) -> HostedGroups.AttachmentScope? = { null },
    private val profileAccess: (SessionState) -> PhoneProfileAccess? = { null },
    private val locale: () -> HermesLocale = { HermesLocale.ZH_CN },
    private val context: Context? = null,
    private val onAdd: (SessionState, List<ComposerAttachment>) -> Boolean,
) {
    internal var launchSystem: ((AttachmentOwner, AttachmentSource) -> Unit)? = null
    internal var askPermission: (() -> Unit)? = null
    internal var pickerOwner: AttachmentOwner? = null
    var photoAccessRevision by mutableIntStateOf(0)
        internal set
    var cameraRecoveryRevision by mutableIntStateOf(0)
        internal set
    var recentPhotos by mutableStateOf<List<RecentComposerPhoto>?>(null)
        private set
    private val recentPhotoRead = Mutex()
    private var photoRevisionRead = -1
    private var lastPhotoRead = 0L

    suspend fun refreshRecentPhotos(context: Context) {
        val revision = photoAccessRevision
        recentPhotoRead.withLock {
            if (!canReadRecentPhotos(context)) {
                recentPhotos = emptyList()
                photoRevisionRead = -1
                return
            }
            if (revision == photoRevisionRead && SystemClock.elapsedRealtime() - lastPhotoRead < 5_000) return
            val photos = withContext(Dispatchers.IO) { recentComposerPhotos(context) }
            if (revision == photoAccessRevision && state.logged) {
                recentPhotos = if (canReadRecentPhotos(context)) photos else emptyList()
                photoRevisionRead = revision
                lastPhotoRead = SystemClock.elapsedRealtime()
            }
        }
    }

    private val pending = mutableStateMapOf<AttachmentSourceKey, DraftImport>()
    private val sending = mutableStateMapOf<AttachmentSourceKey, Unit>()
    private val pasting = mutableStateMapOf<AttachmentOwner, Unit>()
    private val order = Mutex()

    private fun ownerFor(session: SessionState) =
        AttachmentOwner(session, state.authGeneration, scope = roomScope(session), grant = profileAccess(session))

    fun owns(owner: AttachmentOwner) = owner.valid(state) && canEdit(owner.session) && owner == ownerFor(owner.session)

    fun dropOwner(session: SessionState) = ownerFor(session).takeIf(::owns)

    fun canRead(owner: AttachmentOwner): Boolean = owner.validForRead(state) && owner == ownerFor(owner.session)

    fun readOwner(session: SessionState): AttachmentOwner? = ownerFor(session).takeIf(::canRead)

    fun canPreview(session: SessionState): Boolean = readOwner(session) != null

    suspend fun markPhoto(
        session: SessionState,
        original: ComposerAttachment,
        marks: List<ScreenshotMark>,
    ): String? {
        val owner = ownerFor(session)

        fun stillSelected() = owns(owner) && original in session.draftAttachments
        if (!stillSelected()) return "这张图片已不在可编辑的草稿中"
        var copy: ComposerAttachment? = null
        try {
            withContext(Dispatchers.IO) { copy = store.markedCopy(original, marks) }
            if (!stillSelected()) return "这张图片已不在可编辑的草稿中"
            val edited = checkNotNull(copy)
            val attachments = session.draftAttachments.map { if (it.id == original.id) edited else it }
            // A failed disk commit can still publish in-memory preferences. Let normal pruning reconcile the file.
            copy = null
            return if (session.saveComposer(session.queue, session.input, attachments, rollbackOnFailure = true)) null else "标注副本未能保存到草稿"
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: AttachmentTooLarge) {
            return "标注副本太大，请选用较小的图片"
        } catch (_: Exception) {
            return "标注副本保存失败，请检查手机存储后重试"
        } finally {
            copy?.let { withContext(NonCancellable + Dispatchers.IO) { store.discard(it) } }
        }
    }

    internal val activeAccountKey: String?
        get() = state.drafts?.accountKey

    fun pendingCameraCaptures(session: SessionState): List<PendingCameraCapture> {
        val drafts = state.drafts ?: return emptyList()
        return PendingCameraCaptureStore.pendingForDraft(
            prefs = drafts.preferences,
            target = session,
            expectedAccountKey = drafts.accountKey,
            hasNonEmptyCapture = { store.hasNonEmptyCaptureFile(Uri.parse(it)) },
            hasStagedBlob = store::hasFile,
        )
    }

    fun retryPendingCameraCapture(
        session: SessionState,
        capture: PendingCameraCapture,
    ): Boolean {
        val drafts = state.drafts ?: return false
        if (!capture.matchesAccount(drafts.accountKey) || !capture.matchesDraft(session)) return false
        val owner = ownerFor(session)
        if (!owns(owner)) return false
        return deliverCapturedPhoto(
            requestId = capture.requestId,
            owner = owner,
            uri = Uri.parse(capture.captureUri),
            expectedAccountKey = drafts.accountKey,
        )
    }

    fun discardPendingCameraCapture(
        session: SessionState,
        capture: PendingCameraCapture,
    ): Boolean {
        val drafts = state.drafts ?: return false
        if (!capture.matchesAccount(drafts.accountKey) || !capture.matchesDraft(session)) return false
        val removed =
            PendingCameraCaptureStore.discardByUser(
                prefs = drafts.preferences,
                requestId = capture.requestId,
                store = store,
                expectedAccountKey = drafts.accountKey,
            )
        if (removed) {
            cameraRecoveryRevision++
        }
        return removed
    }

    fun openCamera(session: SessionState) = open(session, AttachmentSource.Camera)

    fun openPhotos(session: SessionState) = open(session, AttachmentSource.Photos)

    fun openFiles(session: SessionState) = open(session, AttachmentSource.Files)

    fun requestPhotoAccess() {
        askPermission?.invoke()
    }

    private fun open(
        session: SessionState,
        kind: AttachmentSource,
    ) {
        val owner = ownerFor(session)
        if (!owns(owner)) return
        val group = session.hostedRoomKey != null
        if ((kind == AttachmentSource.Camera || kind == AttachmentSource.Photos || group && kind == AttachmentSource.Files) &&
            remainingPhotoSlots(session) == 0
        ) {
            val limit = if (group) GROUP_ATTACHMENT_NOTICE else PHOTO_LIMIT_NOTICE
            if (kind == AttachmentSource.Camera) {
                session.queueNotice = limit
                return
            }
            val opening = state.currentKey
            val candidates =
                session.draftAttachments.filter {
                    it.sourceUri != null && it.contentDigest != null && (kind == AttachmentSource.Files || it.isImage)
                }
            state.appScope.launch {
                val missing = withContext(Dispatchers.IO) { candidates.firstOrNull { !store.hasFile(it) } }
                if (!owns(owner) || opening != state.currentKey) return@launch
                if (missing != null && missing in session.draftAttachments) {
                    launchSystem?.invoke(owner, kind)
                } else {
                    session.queueNotice = limit
                }
            }
            return
        }
        launchSystem?.invoke(owner, kind)
    }

    fun isImporting(session: SessionState): Boolean {
        val owner = ownerFor(session)
        return pasting.containsKey(owner) || pending.keys.any { it.owner == owner } || sending.keys.any { it.owner == owner }
    }

    fun isImporting(
        session: SessionState,
        uri: Uri,
    ): Boolean = pending.containsKey(AttachmentSourceKey(ownerFor(session), uri))

    fun remainingPhotoSlots(session: SessionState): Int {
        val owner = ownerFor(session)
        if (session.hostedRoomKey != null) {
            val reserved = pending.values.count { it.key.owner == owner && !it.usesExistingSlot }
            return (GROUP_ATTACHMENT_LIMIT - session.draftAttachments.size - reserved).coerceAtLeast(0)
        }
        val reserved = pending.values.count { it.key.owner == owner && it.reservesPhoto }
        return (MAX_COMPOSER_IMAGES - session.draftAttachments.count { it.isImage } - reserved).coerceAtLeast(0)
    }

    fun pasteClipboard(
        context: Context,
        session: SessionState,
    ): Boolean = paste(session) { inspectSystemClipboard(context.applicationContext) }

    internal fun paste(
        session: SessionState,
        read: () -> ClipboardPastePayload,
    ): Boolean {
        val owner = ownerFor(session)
        val target = PasteTarget(session)
        if (!owns(owner) || state.current !== session || !target.current(session) || isImporting(session)) {
            if (state.current === session) session.queueNotice = "请先处理当前草稿，再粘贴。"
            return false
        }
        pasting[owner] = Unit
        state.appScope.launch {
            var created: ComposerAttachment? = null

            fun current() = owns(owner) && state.current === session && target.current(session)

            fun fail(message: String) {
                if (owns(owner)) session.queueNotice = message
            }
            try {
                order.withLock {
                    if (!current()) return@withLock
                    val payload = withContext(Dispatchers.IO) { read() }
                    if (!current()) return@withLock fail("草稿已变化。请重新粘贴。")
                    when (payload) {
                        ClipboardPastePayload.Empty -> fail("剪贴板没有可用的文字或图片。")
                        is ClipboardPastePayload.Error -> fail(payload.message)
                        is ClipboardPastePayload.Images -> {
                            val images = payload.uris.filter(SmartPastePolicy::isSafeClipboardImageUri).map(Uri::parse)
                            if (!accept(owner, images, photoOnly = true) && session.queueNotice.isNullOrEmpty()) {
                                fail("图片未加入。请检查是否已经选过。")
                            }
                        }
                        is ClipboardPastePayload.InlineText -> {
                            if (!target.insert(payload.text)) fail("未能加入文字。请检查草稿和手机存储。")
                        }
                        is ClipboardPastePayload.CollapsedText -> {
                            val file =
                                withContext(Dispatchers.IO) {
                                    store.importPastedText(payload.attachment).also { created = it }
                                }
                            if (!current()) return@withLock fail("草稿已变化。请重新粘贴。")
                            if (onAdd(session, listOf(file)) && file in session.draftAttachments) {
                                created = null
                                session.queueNotice = "长文已加入附件。点按可预览或展开为正文。"
                            } else if (session.queueNotice.isNullOrBlank()) {
                                fail("长文未加入。请检查附件和手机存储。")
                            }
                        }
                    }
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                fail("无法粘贴。请重新复制或从文件选择。")
            } finally {
                pasting.remove(owner)
                created?.let { withContext(NonCancellable + Dispatchers.IO) { store.discard(it) } }
            }
        }
        return true
    }

    fun selectRecent(
        session: SessionState,
        uri: Uri,
    ): Boolean =
        accept(
            ownerFor(session),
            listOf(uri),
            photoOnly = true,
            recent = RecentPhotoSelection(uri.toString(), session.draftAttachments),
        )

    fun toggleRecent(
        session: SessionState,
        uri: Uri,
        selected: ComposerAttachment?,
        cancelImport: Boolean,
    ) {
        val owner = ownerFor(session)
        if (!owns(owner)) return
        val key = AttachmentSourceKey(owner, uri)
        if (cancelImport) {
            pending.remove(key)
            return
        }
        if (key in pending) return
        if (selected == null) {
            selectRecent(session, uri)
        } else if (selected.sourceUri == uri.toString() && selected in session.draftAttachments) {
            session.removeDraftAttachment(selected.id)
        }
    }

    fun addRecent(
        session: SessionState,
        photo: RecentComposerPhoto,
    ) {
        selectRecent(session, photo.uri)
    }

    /** A drop is its own message. Ownership transfers only when the sender has durably accepted the single attachment. */
    fun sendRecent(
        session: SessionState,
        uri: Uri,
        review: PhotoDropReview,
        onReady: suspend (SessionState, ComposerAttachment) -> Boolean,
    ): Boolean {
        val owner = ownerFor(session)
        if (!owns(owner)) return false
        val key = AttachmentSourceKey(owner, uri)
        if (sending.keys.any { it.owner == owner }) return false
        sending[key] = Unit
        state.appScope.launch {
            var privateCopy: ComposerAttachment? = null
            try {
                val attachment =
                    order.withLock {
                        if (!owns(owner)) return@launch
                        val existing = session.draftAttachments.lastOrNull { it.isImage && it.sourceUri == uri.toString() }
                        if (existing == null) {
                            val error = readSelected(uri, photoOnly = true, captured = false) { privateCopy = it }
                            if (!owns(owner)) return@launch
                            if (error != null) {
                                session.feedback.report(SessionIssue.Attachments, "图片未发送，$error")
                                return@launch
                            }
                        }
                        existing ?: checkNotNull(privateCopy)
                    }
                // Never block another conversation's imports while the user reads the preview.
                val action = review.confirm(attachment) ?: return@launch
                if (!owns(owner) || !review.current || action != session.photoDropDelivery()) return@launch
                if (privateCopy == null && attachment !in session.draftAttachments) {
                    session.feedback.report(SessionIssue.Attachments, "原图片已经改变，请重新选择")
                    return@launch
                }
                if (action != PhotoDropDelivery.Unavailable) {
                    try {
                        val previous = session.queueFeedback
                        if (onReady(session, attachment)) {
                            session.feedback.resolve(SessionIssue.Attachments)
                            privateCopy = null
                        } else if (session.queueFeedback === previous) {
                            session.feedback.report(SessionIssue.Attachments, "图片未发送或加入待发队列，请重试")
                        }
                    } catch (cancelled: CancellationException) {
                        // The sender can be cancelled after publishing its checkpoint.
                        privateCopy = null
                        if (owns(owner)) session.feedback.report(SessionIssue.Attachments, "图片投递已中断，请检查本会话")
                        throw cancelled
                    } catch (_: Exception) {
                        // A checkpoint may already reference this file. Normal pruning reconciles any unreferenced copy.
                        privateCopy = null
                        session.feedback.report(SessionIssue.Attachments, "无法确认图片是否已发送，请检查本会话")
                    }
                }
            } finally {
                try {
                    privateCopy?.let { withContext(NonCancellable + Dispatchers.IO) { store.discard(it) } }
                } finally {
                    sending.remove(key)
                }
            }
        }
        return true
    }

    internal fun deliverCapturedPhoto(
        requestId: String,
        owner: AttachmentOwner,
        uri: Uri,
        expectedAccountKey: String? = null,
    ): Boolean {
        val prefs = state.drafts?.preferences ?: return accept(owner, listOf(uri), photoOnly = true, captured = true)
        if (!owns(owner)) return false
        val session = owner.session
        val key = AttachmentSourceKey(owner, uri)
        if (key in pending) return false
        val reservation = DraftImport(key, photoOnly = true)
        pending[key] = reservation
        state.appScope.launch {
            try {
                order.withLock {
                    val existing = PendingCameraCaptureStore.allPending(prefs).firstOrNull { it.requestId == requestId }
                    if (existing == null) return@withLock
                    if (!existing.matchesAccount(expectedAccountKey)) return@withLock
                    val staged =
                        existing.stagedAttachment?.takeIf(store::hasFile)
                            ?: run {
                                val imported =
                                    withContext(Dispatchers.IO) {
                                        runCatching { store.importUri(uri, photoOnly = true, captured = true) }
                                    }
                                val file =
                                    imported.getOrElse { error ->
                                        if (error is CancellationException) throw error
                                        val msg = error.message?.takeIf { it.isNotBlank() } ?: "照片读取失败，已保留原图，可重试。"
                                        PendingCameraCaptureStore.markFailedRetryable(prefs, requestId, msg)
                                        session.queueNotice = msg
                                        session.feedback.report(SessionIssue.Attachments, msg)
                                        return@withLock
                                    }
                                val saved = PendingCameraCaptureStore.attachStagedBlob(prefs, requestId, file)
                                if (saved == null) {
                                    withContext(NonCancellable + Dispatchers.IO) { store.discard(file) }
                                    val msg = "照片暂无法登记，已保留原图，请重试。"
                                    PendingCameraCaptureStore.markFailedRetryable(prefs, requestId, msg)
                                    session.queueNotice = msg
                                    session.feedback.report(SessionIssue.Attachments, msg)
                                    return@withLock
                                }
                                file
                            }
                    if (!owns(owner)) {
                        PendingCameraCaptureStore.markFailedRetryable(prefs, requestId, "原会话已切换，照片已保留。")
                        return@withLock
                    }
                    when (
                        val result =
                            PendingCameraCaptureStore.handOffToTargetDraft(
                                prefs = prefs,
                                requestId = requestId,
                                target = session,
                                store = store,
                                canEdit = { canEdit(it) && owns(owner) },
                                expectedAccountKey = expectedAccountKey,
                                expectedRequestId = requestId,
                            )
                    ) {
                        is CaptureHandoffResult.Succeeded -> {
                            session.queueNotice = null
                            session.feedback.resolve(SessionIssue.Attachments)
                        }
                        is CaptureHandoffResult.RetryableFailure -> {
                            session.queueNotice = result.reason
                            session.feedback.report(SessionIssue.Attachments, result.reason)
                        }
                        CaptureHandoffResult.NotFoundOrMismatch -> {
                            if (staged.id.isNotBlank()) {
                                session.queueNotice = "照片已保留，返回原会话后可重试加入草稿。"
                            }
                        }
                    }
                }
            } finally {
                if (pending[key] === reservation) pending.remove(key)
                cameraRecoveryRevision++
            }
        }
        return true
    }

    internal fun accept(
        owner: AttachmentOwner?,
        uris: List<Uri>,
        photoOnly: Boolean,
        captured: Boolean = false,
        recent: RecentPhotoSelection? = null,
    ): Boolean {
        if (owner == null || !owns(owner)) {
            return false
        }
        val session = owner.session
        val group = session.hostedRoomKey != null
        var available = remainingPhotoSlots(session)
        val selected = session.draftAttachments.mapNotNull { it.sourceUri }.toHashSet()
        val requests = mutableListOf<DraftImport>()
        // Resolve a URI once per picker result. A later result can contain a new version.
        val unique = uris.distinct().filter { uri -> AttachmentSourceKey(owner, uri) !in pending }
        if (group && unique.count { it.toString() !in selected } > available) {
            session.queueNotice = GROUP_ATTACHMENT_NOTICE
            return false
        }
        for (uri in unique) {
            val key = AttachmentSourceKey(owner, uri)
            val reserve = photoOnly && uri.toString() !in selected
            if (reserve && available == 0) {
                session.queueNotice = PHOTO_LIMIT_NOTICE
                continue
            }
            val request = DraftImport(key, reserve, usesExistingSlot = recent?.usesExistingSlot == true)
            pending[key] = request
            requests += request
            if (reserve) available--
        }
        if (requests.isEmpty()) return false
        state.appScope.launch {
            val imported = mutableMapOf<DraftImport, ComposerAttachment>()
            var deliveredToDraft = false
            try {
                order.withLock {
                    val failures = mutableSetOf<String>()
                    for (request in requests) {
                        if (!owns(owner)) return@withLock
                        if (pending[request.key] !== request) continue
                        if (recent != null) {
                            if (!recent.current(session.draftAttachments)) return@withLock
                            if (recent.usesExistingSlot) {
                                val missing = withContext(Dispatchers.IO) { recent.previous.filterNot(store::hasFile) }
                                if (!owns(owner) || !recent.current(session.draftAttachments)) return@withLock
                                if (pending[request.key] !== request) continue
                                if (missing.isEmpty()) return@withLock
                                if (missing.none { it.isImage && it.contentDigest != null }) {
                                    val noticeContext =
                                        checkNotNull(context) {
                                            "AttachmentIntake context is required for recent photo notices"
                                        }
                                    session.queueNotice = recentPhotoVersionNotice(noticeContext, locale())
                                    return@withLock
                                }
                            }
                        }
                        val failure = readSelected(request.key.uri, photoOnly, captured) { imported[request] = it }
                        if (!owns(owner)) return@withLock
                        if (pending[request.key] !== request) continue
                        if (failure != null) {
                            failures += failure
                            pending.remove(request.key)
                            continue
                        }
                        val file = imported.getValue(request)
                        if (recent != null) {
                            if (!recent.current(session.draftAttachments)) return@withLock
                            if (!recent.accepts(file)) {
                                val noticeContext =
                                    checkNotNull(context) {
                                        "AttachmentIntake context is required for recent photo notices"
                                    }
                                failures += recentPhotoVersionNotice(noticeContext, locale())
                                pending.remove(request.key)
                                continue
                            }
                        }
                        val matches = session.draftAttachments.filter { it.sameImport(file) }
                        if (matches.isNotEmpty()) {
                            // A replacement uses the original position and does not need another photo slot.
                            val present = withContext(Dispatchers.IO) { matches.any(store::hasFile) }
                            if (!owns(owner)) return@withLock
                            if (pending[request.key] !== request) continue
                            if (present || matches.none { it in session.draftAttachments }) pending.remove(request.key)
                        } else if (!group && !request.reservesPhoto && file.isImage) {
                            // A general document picker can return an image. Allocate its slot once the real format is known.
                            if (remainingPhotoSlots(session) > 0) {
                                request.reservesPhoto = true
                            } else {
                                failures += PHOTO_LIMIT_NOTICE
                                pending.remove(request.key)
                            }
                        }
                    }
                    if (!owns(owner) || recent?.current(session.draftAttachments) == false) return@withLock
                    val ready = requests.filter { pending[it.key] === it }.mapNotNull(imported::get)
                    if (ready.isEmpty() || onAdd(session, ready)) {
                        val kept = session.draftAttachments.toSet()
                        imported.values.removeAll(kept)
                        deliveredToDraft = ready.isNotEmpty() && kept.containsAll(ready)
                        if (failures.isNotEmpty()) {
                            session.feedback.report(SessionIssue.Attachments, failures.joinToString("。"))
                        } else if (ready.isNotEmpty()) {
                            session.feedback.resolve(SessionIssue.Attachments)
                        }
                    } else if (session.queueNotice == null) {
                        session.queueNotice = "附件未能保存，请重新选择"
                    }
                }
            } finally {
                for (request in requests) {
                    if (pending[request.key] === request) pending.remove(request.key)
                }
                withContext(NonCancellable + Dispatchers.IO) {
                    imported.values.forEach(store::discard)
                    if (captured && deliveredToDraft) requests.forEach { store.discardCapture(it.key.uri) }
                }
            }
        }
        return true
    }

    private suspend fun readSelected(
        uri: Uri,
        photoOnly: Boolean,
        captured: Boolean,
        keep: (ComposerAttachment) -> Unit,
    ): String? =
        withContext(Dispatchers.IO) {
            try {
                // Keep ownership inside the IO block, even if the caller is cancelled before resuming on Main.
                keep(store.importUri(uri, photoOnly, captured))
                null
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                val failureContext =
                    checkNotNull(context) {
                        "AttachmentIntake context is required for attachment failure messages"
                    }
                attachmentFailure(failureContext, error, locale())
            }
        }
}
