package app.hermes.android

import android.content.SharedPreferences
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.structuralEqualityPolicy
import androidx.compose.ui.text.TextRange
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.json.JSONObject
import java.util.IdentityHashMap
import java.util.concurrent.atomic.AtomicLong

private const val STOPPED_LABEL = "已停止"
private const val INTERRUPTED_LABEL = "已中断"

// ============================================================================
// 会话状态：多会话并行，每个会话各自持有消息 / live / run / 订阅 Job
// ============================================================================

class SessionState(
    val key: String,
) : LoadMoreHost {
    private data class ConfirmedComposerSnapshot(
        val store: ComposerDraftStore,
        val slot: String,
        val text: String,
        val attachments: List<ComposerAttachment>,
        val queue: ComposerQueue,
    )

    internal var archivedKnown by mutableStateOf(false)
    internal var botProfile by mutableStateOf<String?>(null)
    internal var hostedRoomKey: String? = null
    internal var groupSending by mutableStateOf(false)
    internal var groupSentRevision by mutableIntStateOf(0)
    internal var preparingPhonePrompt by mutableStateOf(false)
    var sessionId by mutableStateOf<String?>(null)
    internal var confirmedRealSid by mutableStateOf<String?>(null)
    internal var storedSessionId by mutableStateOf<String?>(null)
    internal var replacedDesktopRow: Pair<String, String>? = null
    internal var pendingReplacedDesktopRow: Pair<String, String>? = null
    internal var receiptEditorKey: String? = null
    internal var unmovedDraftSlot: String? = null
    internal var unmovedDraftSource: String? = null
    internal val hasPendingTaskState: Boolean
        get() =
            lastCreateKey.isNotBlank() ||
                pendingText.isNotBlank() ||
                nativePending != null ||
                observedNative != null ||
                firstPhoneInput != null ||
                desktopUnconfirmed
    internal val historySessionId: String? get() = if (placeholderSid) null else storedSessionId ?: sessionId
    internal var observedNative by mutableStateOf<NativeCheckpoint?>(null)

    internal var attachmentState by mutableStateOf(AttachmentState.Detached)
    internal var writePolicy by mutableStateOf<SessionWritePolicy>(SessionWritePolicy.Writable)
    internal var forkQuarantined by mutableStateOf(false)
    internal var directoryOpening: Boolean
        get() = attachmentState == AttachmentState.Attaching
        set(value) {
            attachmentState =
                when {
                    value -> AttachmentState.Attaching
                    attachmentState == AttachmentState.Attaching -> AttachmentState.Detached
                    else -> attachmentState
                }
        }
    internal var directoryLegacy by mutableStateOf(false)
    internal val directoryViewOnly: Boolean
        get() = receiptEditorKey != null || !writePolicy.canWrite
    internal var routineContinuationUnlocked by mutableStateOf(false)
    internal var sourceChannel by mutableStateOf<String?>(null)
    internal var localMessageActivityAt by mutableLongStateOf(0L)

    /** 服务器标题；拿到非空值才替换顶部栏的本地标题 */
    var title by mutableStateOf<String?>(null)
    internal var confirmedTitleRevision = 0L

    override var messages by mutableStateOf<List<ChatMsg>>(emptyList())
    private val inProcessCardScopeLock = Any()
    private val inProcessCardScopes = IdentityHashMap<ChatMsg, String>()
    private val nextInProcessCardScope = AtomicLong(1L)

    /** Allocates a non-persistable in-process scope key tied strictly to [message] object identity. */
    internal fun inProcessCardScope(message: ChatMsg): String =
        synchronized(inProcessCardScopeLock) {
            inProcessCardScopes.getOrPut(message) {
                "mem:${nextInProcessCardScope.getAndIncrement()}"
            }
        }

    internal fun pruneInProcessCardScopes() {
        synchronized(inProcessCardScopeLock) {
            if (inProcessCardScopes.isEmpty()) return
            val liveRefs = IdentityHashMap<ChatMsg, Boolean>(messages.size + cachedPreview.size)
            for (msg in messages) liveRefs[msg] = true
            for (msg in cachedPreview) liveRefs[msg] = true
            val iterator = inProcessCardScopes.entries.iterator()
            while (iterator.hasNext()) {
                if (!liveRefs.containsKey(iterator.next().key)) iterator.remove()
            }
        }
    }

    internal var referenceTarget by mutableStateOf<ReferenceTarget?>(null)
    internal var projectStart by mutableStateOf<ProjectOpening?>(null)
    internal var projectIssue by mutableStateOf<String?>(null)
    internal var pendingInquiry by mutableStateOf<ScheduledInquiry?>(null)
    internal val sentReferences = mutableStateMapOf<Long, SentReferences>()
    internal var forkPreview by mutableStateOf<List<SubagentTimelineMessage>>(emptyList())
    internal var cachedPreview by mutableStateOf<List<ChatMsg>>(emptyList())
    internal var previewUnavailable by mutableStateOf(false)
    internal var awaitingEarlierReply by mutableStateOf(false)
    internal val awaitingHistory: Boolean get() = messages.isEmpty() && appliedHistory == null && !previewUnavailable
    internal val showingPreview: Boolean get() = canShowCachedPreview() && cachedPreview.isNotEmpty()
    internal val displayHistory: List<ChatMsg> get() = if (showingPreview) cachedPreview else messages
    internal var pendingForkSnapshot: String? = null
    var live by mutableStateOf<LiveTurn?>(null)
    internal val composerEditor = TextFieldState()
    internal val keyboardEdits = KeyboardEditWitness(composerEditor)
    private var inputText: String
        get() = composerEditor.text.toString()
        set(value) {
            if (composerEditor.text.toString() != value) {
                keyboardEdits.invalidate()
                composerEditor.setTextAndPlaceCursorAtEnd(value)
            }
        }

    internal fun applyStartupSelection(
        expectedText: String,
        targetSelection: TextRange,
    ): Boolean {
        if (composerEditor.composition != null ||
            keyboardEdits.awaitingInput ||
            composerEditor.text.toString() != expectedText
        ) {
            return false
        }
        val length = composerEditor.text.length
        val clamped = TextRange(targetSelection.start.coerceIn(0, length), targetSelection.end.coerceIn(0, length))
        if (composerEditor.selection != clamped) {
            keyboardEdits.invalidate()
            val unchangedBeforeSelection =
                composerEditor.text.toString() == stagedInput && stagedEditorText === composerEditor.text
            composerEditor.edit { selection = clamped }
            if (unchangedBeforeSelection) stagedEditorText = composerEditor.text
        }
        return true
    }

    // Last editor change offered to local storage. A queued apply() is not a disk receipt.
    private var stagedInput = ""
    private var stagedEditorText: CharSequence? = composerEditor.text
    internal var draftEditVersion by mutableLongStateOf(0L)
        private set
    internal var awaitingDraftCommit = false
        private set
    private var draftCommitPending by mutableStateOf(false)
    private var uncommittedEditorApply by mutableStateOf(false)
    private var uncommittedRewriteApply by mutableStateOf(false)
    private var confirmedComposer by mutableStateOf<ConfirmedComposerSnapshot?>(null)
    private var confirmedRewrite by mutableStateOf<Triple<ComposerDraftStore, String, String>?>(null)
    private var inputDraftStore: ComposerDraftStore? = null
    private var inputSlot: String? = null
    internal var rewrite by mutableStateOf<InlineRewrite?>(null)
    internal var rewriteText by mutableStateOf<String?>(null)
        private set
    internal var rewriteReply by mutableStateOf<DraftReply?>(null)
        private set

    internal fun saveRewrite(
        edit: InlineRewrite,
        sync: Boolean = false,
    ): Boolean {
        if (rewrite !== edit || previewUnavailable || receiptEditorKey != null) return false
        val text = edit.editor.text.toString()
        val reply = edit.originalReply?.takeIf { text.isNotEmpty() }
        if (!sync && text == rewriteText && reply == rewriteReply) return true
        val store = inputDraftStore
        val slot = composerSlot
        if (store?.writeRewrite(slot, text, sync, reply) == false) {
            confirmedRewrite = null
            if (!sync) uncommittedRewriteApply = true
            return false
        }
        rewriteText = text.takeIf { it.isNotEmpty() }
        rewriteReply = reply
        if (sync && store != null) {
            uncommittedRewriteApply = false
            confirmedRewrite = if (text.isNotEmpty()) Triple(store, slot, text) else null
        } else {
            uncommittedRewriteApply = true
            confirmedRewrite = null
        }
        return true
    }

    internal fun finishRewrite(
        edit: InlineRewrite?,
        handedOff: Boolean,
    ) {
        if (rewrite !== edit) return
        if (!handedOff) {
            edit?.submitting = false
            edit?.failed = true
            return
        }
        rewrite = null
        rewriteText = null
        rewriteReply = null
        confirmedRewrite = null
        if (inputDraftStore?.writeRewrite(composerSlot, null, sync = true) == true) {
            uncommittedRewriteApply = false
        }
    }

    internal val composerSlot: String get() = inputSlot ?: newComposerSlot(botProfile)

    internal fun boundDraftSlot(
        store: ComposerDraftStore,
        profile: String,
    ): String? = inputSlot.takeIf { inputDraftStore === store && botProfile == profile }

    internal fun legacyDraftOffer(): LegacyDraftOffer? {
        val store = inputDraftStore ?: return null
        val profile = botProfile?.takeIf(nativeProfileName::matches) ?: return null
        if (sessionId != null ||
            hostedRoomKey != null ||
            lastCreateKey.isNotBlank() ||
            directoryViewOnly ||
            previewUnavailable ||
            inputSlot != store.newSlot(profile)
        ) {
            return null
        }
        return store.legacyOffer(this, composerSlot, profile, accessRevision)
    }

    internal fun recoverLegacyDraft(offer: LegacyDraftOffer): Boolean {
        if (offer != legacyDraftOffer() || queue.steering != null || holdingQueue || running) return false
        flushEditorDraft()
        val store = inputDraftStore ?: return false
        val next = store.recoverLegacy(offer, queue) ?: return false
        setSavedComposer(next)
        confirmedComposer =
            if (inputText.isEmpty() && draftAttachments.isEmpty() && !uncommittedEditorApply) {
                inputSlot?.let { slot -> ConfirmedComposerSnapshot(store, slot, "", emptyList(), next) }
            } else {
                null
            }
        return true
    }

    internal var draftAttachments by mutableStateOf<List<ComposerAttachment>>(emptyList())
        private set
    internal val subagentEditors = SubagentEditors()
    internal var queue by mutableStateOf(ComposerQueue())
        private set
    internal var onQueuedEntriesRemoved: ((SessionState, List<String>) -> Unit)? = null
    internal val hasComposerDraft by derivedStateOf(structuralEqualityPolicy()) {
        composerEditor.text.isNotEmpty() || draftAttachments.isNotEmpty() || queue != ComposerQueue() || rewriteText != null
    }
    internal val hasConfirmedPersistedDraft: Boolean
        get() {
            if (draftCommitPending || awaitingDraftCommit || feedback.hasIssue(SessionIssue.DraftStore)) return false
            val store = inputDraftStore ?: return false
            val slot = inputSlot ?: return false
            val hasComposerContent =
                hasPreservedComposerDraft(
                    text = composerEditor.text,
                    hasAttachments = draftAttachments.isNotEmpty(),
                    hasQueuedPrompts = queue.entries.isNotEmpty() || queue.steering != null,
                    hasRewriteText = false,
                )
            val composerConfirmed =
                hasComposerContent &&
                    !uncommittedEditorApply &&
                    confirmedComposer?.let { saved ->
                        saved.store === store &&
                            saved.slot == slot &&
                            saved.text == inputText &&
                            saved.attachments == draftAttachments &&
                            saved.queue == queue
                    } == true
            val currentRewrite = rewriteText?.takeIf(String::isNotEmpty)
            val hasRewrite = currentRewrite != null
            val rewriteConfirmed =
                hasRewrite &&
                    !uncommittedRewriteApply &&
                    confirmedRewrite?.let { saved ->
                        saved.first === store &&
                            saved.second == slot &&
                            saved.third == currentRewrite
                    } == true
            return isDraftPersistenceConfirmed(
                hasComposerContent = hasComposerContent,
                composerConfirmed = composerConfirmed,
                hasRewrite = hasRewrite,
                rewriteConfirmed = rewriteConfirmed,
            )
        }
    internal var holdingQueue by mutableStateOf(false)
        private set
    private var unsavedQueueOrder = false
    internal var queueIdleConfirmed by mutableStateOf(false)
    internal var desktopUnconfirmed by mutableStateOf(false)
    internal var accessRevision by mutableLongStateOf(0L)
        private set

    internal fun holdForAccessLoss(coordinator: TurnExecutionCoordinator? = null) {
        accessRevision++
        subagentEditors.clear()
        feedback.resolve(SessionIssue.Stop)
        sideImageDispatch = null
        sideImageOutcome = null
        workflow.reset()
        suggestion?.close()
        suggestion = null
        queueIdleConfirmed = false
        val held = queue.settleSteer(SteerDelivery.Unknown, input).queue.pauseWaiting()
        if (held != queue && !saveComposer(held)) queue = held
        rewrite?.let { saveRewrite(it) }
        rewrite = null
        if (coordinator != null) {
            coordinator.invalidateAndCancel(this)
        } else {
            runJob?.cancel()
            runJob = null
        }
        directoryOpening = false
        live = null
        approvalBusy = null
        observedNative = null
        // Keep pendingText, lastCreateKey and nativePending together. They are either the only copy
        // of pre-submit content or the identity required for a read-only receipt check on regrant.
    }

    internal fun pauseLocalDispatch() {
        val held = queue.pauseWaiting()
        if (held != queue && !saveComposer(held)) {
            queue = held
            unsavedQueueOrder = true
        }
    }

    internal val feedback =
        SessionFeedback { notices ->
            inputSlot?.let { inputDraftStore?.writeIssues(it, notices) }
        }
    internal val queueFeedback get() = feedback.current
    internal var sideImageDispatch by mutableStateOf<String?>(null)
    internal var sideImageOutcome by mutableStateOf<String?>(null)
    internal val workflow = WorkflowState()
    internal val replacement = ReplacementState()
    internal var suggestion by mutableStateOf<PromptSuggestion?>(null)
    internal var queueNotice: String?
        get() = queueFeedback?.text
        set(value) {
            feedback.transient(value)
        }

    internal fun dismissQueueNotice(shown: SessionNotice) = feedback.acknowledge(shown)

    private var activeSteerId: String? = null
    var input: String
        get() = inputText
        set(value) {
            inputText = value
            flushEditorDraft()
        }

    internal fun flushEditorDraft(): Boolean {
        val currentText = composerEditor.text
        val value = currentText.toString()
        if (value == stagedInput && stagedEditorText === currentText) return false
        // A partial text-only write cannot replace a pending return with attachments or references.
        if (!awaitingDraftCommit) {
            confirmedComposer = null
            if (inputSlot != null && inputDraftStore != null) uncommittedEditorApply = true
            inputSlot?.let { inputDraftStore?.write(it, value) }
        }
        stagedInput = value
        stagedEditorText = currentText
        draftEditVersion++
        return true
    }

    internal fun ensureDraftMarker(): String? {
        flushEditorDraft()
        val store = inputDraftStore ?: return null
        val slot = inputSlot ?: return null
        val hasContent =
            inputText.isNotEmpty() ||
                draftAttachments.isNotEmpty() ||
                queue != ComposerQueue()
        return if (hasContent) store.ensureMarker(slot) else store.readMarker(slot)
    }

    internal fun fitsComposerAttachments(attachments: List<ComposerAttachment>): Boolean {
        val error =
            when {
                hostedRoomKey != null -> groupAttachmentError(attachments)
                attachments.count { it.isImage } > MAX_COMPOSER_IMAGES -> PHOTO_LIMIT_NOTICE
                else -> null
            }
        if (error == null) return true
        queueNotice = error
        return false
    }

    internal fun addDraftAttachments(
        attachments: List<ComposerAttachment>,
        readable: (ComposerAttachment) -> Boolean = { true },
    ): Boolean {
        val merged = draftAttachments.mergeDraftImports(attachments, readable)
        if (!fitsComposerAttachments(merged)) return false
        return saveComposer(queue, inputText, merged, rollbackOnFailure = true)
    }

    internal val pendingDraftEdit: Boolean get() = draftCommitPending || awaitingDraftCommit || unsavedQueueOrder

    internal fun appendToDraft(
        text: String,
        reportQueueIssue: Boolean = true,
    ): Boolean =
        text.isNotBlank() &&
            queue.steering?.keptDraft != true &&
            saveComposer(
                queue,
                if (input.isEmpty()) text else "$input\n\n$text",
                rollbackOnFailure = true,
                reportQueueIssue = reportQueueIssue,
            )

    /** A cached cron report stays read-only while the inbox and the live workspace policy are checked. */
    internal fun canPrepareRoutineDraft(): Boolean {
        if (receiptEditorKey != null) return false
        return when (val policy = writePolicy) {
            SessionWritePolicy.Writable -> true
            SessionWritePolicy.PendingSourceVerification -> false
            is SessionWritePolicy.ReadOnly ->
                policy.reason == ReadOnlyReason.ExternalChannel && sourceChannel.equals("cron", ignoreCase = true)
        }
    }

    internal fun appendRoutineDraft(
        text: String,
        transferId: String,
        plan: WorkspaceOpenPlan,
    ): RoutineDraftWrite {
        val store = inputDraftStore ?: return RoutineDraftWrite.Refused
        val slot = inputSlot ?: return RoutineDraftWrite.Refused
        val profile = botProfile ?: return RoutineDraftWrite.Refused
        val sid = sessionId ?: return RoutineDraftWrite.Refused
        if (text.isBlank() ||
            slot != localSessionSlot(profile, sid, localArchive = false) ||
            hostedRoomKey != null ||
            plan.session !== this ||
            !plan.policy.canWrite ||
            !canPrepareRoutineDraft() ||
            (!writePolicy.canWrite && !routineContinuationUnlocked) ||
            placeholderSid ||
            pendingDraftEdit
        ) {
            return RoutineDraftWrite.Refused
        }
        val original = inputText
        val draft = if (original.isEmpty()) text else "$original\n\n$text"
        val otherFieldsConfirmed = hasConfirmedPersistedDraft || (draftAttachments.isEmpty() && queue == ComposerQueue())
        return store.publishRoutineDraft(slot, original, draft, transferId) {
            if (draft != inputText) draftEditVersion++
            inputText = draft
            stagedInput = draft
            stagedEditorText = composerEditor.text
            uncommittedEditorApply = false
            confirmedComposer =
                if (otherFieldsConfirmed) ConfirmedComposerSnapshot(store, slot, draft, draftAttachments, queue) else null
        }
    }

    internal fun removeDraftAttachment(id: String) {
        saveComposer(queue, inputText, draftAttachments.filterNot { it.id == id }, rollbackOnFailure = true)
    }

    internal fun bindDraft(
        store: ComposerDraftStore?,
        slot: String,
    ) {
        if (inputSlot == slot && inputDraftStore === store) return
        keyboardEdits.invalidate()
        val previous = inputSlot
        var moved = true
        if (previous != null) {
            flushEditorDraft()
            if (store != null && store === inputDraftStore) moved = store.move(previous, slot, botProfile)
        }
        val activeSlot =
            if (!moved && previous != null && store != null && store === inputDraftStore) {
                unmovedDraftSlot = previous
                unmovedDraftSource =
                    if (previous.startsWith("pending:")) {
                        previous.removePrefix("pending:").takeIf {
                            it.isNotBlank() && (it == lastCreateKey || it == unmovedDraftSource)
                        }
                    } else {
                        null
                    }
                previous
            } else {
                if (moved && previous != null && store != null && pendingReplacedDesktopRow?.first == previous) {
                    if (!store.hasStoredDraft(previous, botProfile)) {
                        replacedDesktopRow = pendingReplacedDesktopRow
                        pendingReplacedDesktopRow = null
                    }
                }
                unmovedDraftSlot = null
                unmovedDraftSource = null
                slot
            }
        inputDraftStore = store
        val activeOwner = store?.slotOwner(activeSlot)
        if (store != null && activeOwner != null && activeOwner != botProfile && (botProfile != null || sessionId != null)) {
            val safeSlot =
                slot.takeIf { it != activeSlot && store.slotOwner(it).let { owner -> owner == null || owner == botProfile } }
                    ?: sessionId?.let { localSessionSlot(botProfile, it, placeholderSid) }
                    ?: store.newSlot(botProfile)
            unmovedDraftSlot = null
            unmovedDraftSource = null
            inputSlot = safeSlot
            inputText = ""
            stagedInput = ""
            stagedEditorText = composerEditor.text
            draftAttachments = emptyList()
            queue = ComposerQueue()
            rewriteText = null
            rewriteReply = null
            confirmedComposer = null
            confirmedRewrite = null
            feedback.report(SessionIssue.DraftStore, "草稿归属与当前会话不符，已阻止读取", "owner")
            return
        }
        inputSlot = activeSlot
        if (store != null) {
            val absorbed = store.absorbExternalDrafts(activeSlot)
            feedback.bind(store.readIssues(activeSlot))
            rewriteText = store.readRewrite(activeSlot)
            rewriteReply = store.readRewriteReply(activeSlot)
            inputText = store.read(activeSlot)
            stagedInput = inputText
            stagedEditorText = composerEditor.text
            draftAttachments = store.readAttachments(activeSlot)
            queue = store.readQueue(activeSlot, ::unverifiedQueue)
            confirmedComposer =
                if (absorbed && !uncommittedEditorApply) {
                    ConfirmedComposerSnapshot(store, activeSlot, inputText, draftAttachments, queue)
                } else {
                    null
                }
            confirmedRewrite =
                if (absorbed && !uncommittedRewriteApply) {
                    rewriteText?.takeIf(String::isNotEmpty)?.let { Triple(store, activeSlot, it) }
                } else {
                    null
                }
            if (!absorbed) feedback.report(SessionIssue.DraftStore, "快捷回复草稿未能合并，请检查手机存储", "quick_reply")
            if (!moved) feedback.report(SessionIssue.DraftStore, "草稿转移未确认，请检查本机存储与原会话", "move")
            val transfer = queue.steering
            if (transfer != null && transfer.prompt.id != activeSteerId) {
                val recovered = queue.settleSteer(SteerDelivery.Unknown, inputText)
                if (saveComposer(recovered.queue, recovered.draft)) {
                    if (transfer.keptDraft) {
                        queueNotice = "图片未提交，原稿已保留"
                    } else {
                        feedback.report(SessionIssue.Interjection, "上次插话可能已送达，请核对原会话", transfer.prompt.id)
                    }
                }
            }
        } else {
            confirmedComposer = null
            confirmedRewrite = null
        }
    }

    /** 重新读取该会话的本地输入、附件和队列。 */
    internal fun reloadDraftFromStore(
        store: ComposerDraftStore? = inputDraftStore,
        slot: String? = inputSlot,
    ) {
        if (store == null || slot == null) return
        keyboardEdits.invalidate()
        inputDraftStore = store
        inputSlot = slot
        val absorbed = store.absorbExternalDrafts(slot)
        feedback.bind(store.readIssues(slot))
        rewriteText = store.readRewrite(slot)
        rewriteReply = store.readRewriteReply(slot)
        inputText = store.read(slot)
        stagedInput = inputText
        stagedEditorText = composerEditor.text
        draftAttachments = store.readAttachments(slot)
        queue = store.readQueue(slot, ::unverifiedQueue)
        confirmedComposer =
            if (absorbed && !uncommittedEditorApply) {
                ConfirmedComposerSnapshot(store, slot, inputText, draftAttachments, queue)
            } else {
                null
            }
        confirmedRewrite =
            if (absorbed && !uncommittedRewriteApply) {
                rewriteText?.takeIf(String::isNotEmpty)?.let { Triple(store, slot, it) }
            } else {
                null
            }
        if (!absorbed) feedback.report(SessionIssue.DraftStore, "快捷回复草稿未能合并，请检查手机存储", "quick_reply")
        unsavedQueueOrder = false
    }

    internal fun absorbPendingExternalDrafts(
        store: ComposerDraftStore? = inputDraftStore,
        expectedSlot: String? = inputSlot,
    ): Boolean {
        if (awaitingDraftCommit || previewUnavailable || placeholderSid || stale || hostedRoomKey != null) return false
        val resolvedStore = store ?: inputDraftStore ?: return false
        val slot = expectedSlot ?: inputSlot ?: return false
        val owner = resolvedStore.slotOwner(slot)
        if (owner != null && owner != botProfile) return false
        if (inputSlot == null && inputDraftStore == null) {
            if (hasComposerDraft) return false
            bindDraft(resolvedStore, slot)
            return inputSlot == slot
        }
        if (inputSlot != slot || inputDraftStore !== resolvedStore) return false
        val absorbed =
            resolvedStore.absorbExternalDraftsIntoLiveState(
                slot = slot,
                currentQueue = queue,
                currentDraft = inputText,
                currentAttachments = draftAttachments,
                hasRewrite = rewriteText != null,
            )
        if (absorbed == null) {
            feedback.report(SessionIssue.DraftStore, "快捷回复草稿未能合并，请检查手机存储", "quick_reply")
            return false
        }
        if (absorbed.absorbedCount > 0) {
            if (absorbed.draft != inputText) inputText = absorbed.draft
            stagedInput = absorbed.draft
            stagedEditorText = composerEditor.text
            draftAttachments = absorbed.attachments
            queue = absorbed.queue
            uncommittedEditorApply = false
            confirmedComposer = ConfirmedComposerSnapshot(resolvedStore, slot, absorbed.draft, absorbed.attachments, absorbed.queue)
            unsavedQueueOrder = false
            feedback.resolve(SessionIssue.DraftStore, "quick_reply")
            verifyAutomaticQueue()
        }
        return true
    }

    private fun unverifiedQueue() {
        feedback.report(SessionIssue.DraftStore, "未能核实上次待发授权，已暂停。请核对后手动继续。", "queue")
    }

    internal fun pausePendingQueue(reason: String) {
        if (queue.paused || queue.entries.isEmpty()) return
        val waiting = queue.pauseWaiting()
        if (!saveComposer(waiting)) queue = waiting
        queueNotice = reason
    }

    internal fun verifyAutomaticQueue(): Boolean {
        val slot = inputSlot ?: return true
        if (inputDraftStore?.dispatchPermitted(slot, queue) != false) return true
        queue = queue.pauseWaiting()
        unverifiedQueue()
        return false
    }

    /** 解除草稿槽绑定但不删磁盘数据，确保绝不会有两个会话对象同时写入同一槽位。 */
    internal fun detachDraft() {
        keyboardEdits.invalidate()
        rewrite?.let { saveRewrite(it) }
        rewrite = null
        rewriteText = null
        rewriteReply = null
        draftCommitPending = false
        confirmedComposer = null
        confirmedRewrite = null
        inputDraftStore = null
        inputSlot = null
        feedback.bind(emptyList())
        unsavedQueueOrder = false
    }

    internal fun saveComposer(
        next: ComposerQueue,
        draft: String = inputText,
        attachments: List<ComposerAttachment> = draftAttachments,
        rollbackOnFailure: Boolean = false,
        reportQueueIssue: Boolean = true,
    ): Boolean {
        val previousEntries = queue.entries
        val slot = inputSlot
        val store = inputDraftStore
        if (slot != null && store != null && !store.save(slot, next, draft, attachments, rollbackOnFailure)) {
            confirmedComposer = null
            // A rejected board quote has its own feedback. Preserve any existing queue issue.
            if (reportQueueIssue) feedback.report(SessionIssue.DraftStore, "待发消息未能保存，请检查手机存储", "queue")
            return false
        }
        if (reportQueueIssue) feedback.resolve(SessionIssue.DraftStore, "queue")
        setSavedComposer(next, draft, attachments)
        if (slot != null && store != null) {
            uncommittedEditorApply = false
            confirmedComposer = ConfirmedComposerSnapshot(store, slot, draft, attachments, next)
        }
        if (previousEntries.isNotEmpty()) {
            val retainedIds =
                buildSet(next.entries.size + 1) {
                    next.entries.forEach { add(it.id) }
                    next.steering
                        ?.prompt
                        ?.id
                        ?.let(::add)
                }
            val nextById = next.entries.associateBy { it.id }
            val detachedIds =
                previousEntries.mapNotNull { entry ->
                    val updated = nextById[entry.id]
                    val removed = entry.id !in retainedIds
                    val editedOrigin =
                        updated != null &&
                            (updated.text != entry.text || (entry.choiceOrigin != null && updated.choiceOrigin == null))
                    entry.id.takeIf { removed || editedOrigin }
                }
            if (detachedIds.isNotEmpty()) {
                onQueuedEntriesRemoved?.invoke(this, detachedIds)
            }
        }
        verifyAutomaticQueue()
        return true
    }

    internal fun writeComposerCheckpoint(
        editor: SharedPreferences.Editor,
        next: ComposerQueue,
        draft: String = inputText,
        attachments: List<ComposerAttachment> = draftAttachments,
    ): Boolean {
        val slot = inputSlot ?: return false
        val store = inputDraftStore ?: return false
        store.writeTo(editor, slot, next, draft, attachments)
        return true
    }

    internal fun setSavedComposer(
        next: ComposerQueue,
        draft: String = inputText,
        attachments: List<ComposerAttachment> = draftAttachments,
    ) {
        publishComposer(next, draft, attachments)
    }

    internal fun showReturnedDraft(draft: NewChatDraft) {
        awaitingDraftCommit = true
        draftCommitPending = true
        publishComposer(draft.queue.pauseWaiting(), draft.text, draft.files)
    }

    internal fun finishDraftReturn() {
        awaitingDraftCommit = false
        draftCommitPending = false
        stagedInput = inputText
        stagedEditorText = composerEditor.text
        feedback.resolve(SessionIssue.DraftStore, "returned")
        val store = inputDraftStore
        val slot = inputSlot
        confirmedComposer =
            if (store != null && slot != null) {
                uncommittedEditorApply = false
                ConfirmedComposerSnapshot(store, slot, inputText, draftAttachments, queue)
            } else {
                null
            }
    }

    private fun publishComposer(
        next: ComposerQueue,
        draft: String,
        attachments: List<ComposerAttachment>,
    ) {
        confirmedComposer = null
        if (draft != inputText || attachments != draftAttachments || next != queue) {
            draftEditVersion++
        }
        inputText = draft
        stagedInput = draft
        stagedEditorText = composerEditor.text
        draftAttachments = attachments
        queue = next
        for (id in feedback.pendingReviewIds()) {
            if (next.entries.none { it.uncertain && it.id == id }) feedback.resolve(SessionIssue.Interjection, id)
        }
        activeSteerId = next.steering?.prompt?.id
        unsavedQueueOrder = false
    }

    internal fun holdQueue(hold: Boolean) {
        if (hold == holdingQueue) return
        if (!hold && unsavedQueueOrder && !saveComposer(queue)) queue = queue.copy(paused = true)
        holdingQueue = hold
    }

    internal fun moveQueuedPrompt(
        id: String,
        target: String,
    ) {
        val next = queue.move(id, target)
        if (next == queue) return
        if (holdingQueue) {
            queue = next
            unsavedQueueOrder = true
        } else {
            saveComposer(next)
        }
    }

    /** A deferred resume can resolve an alias onto an already visible session. Its queue follows that owner. */
    internal fun transferQueuedComposerTo(target: SessionState): Boolean {
        if (awaitingDraftCommit || target.awaitingDraftCommit) return false
        if (this === target) return true
        if (!hasComposerDraft && rewriteText == null && inputDraftStore?.hasStoredDraft(inputSlot, botProfile) != true) return true
        if (botProfile != target.botProfile ||
            hostedRoomKey != target.hostedRoomKey ||
            inputDraftStore !== target.inputDraftStore ||
            previewUnavailable ||
            target.previewUnavailable ||
            rewrite != null ||
            target.rewrite != null ||
            queue.steering != null ||
            target.queue.steering != null ||
            holdingQueue ||
            target.holdingQueue
        ) {
            return false
        }
        val sourceSlot = inputSlot ?: return false
        val targetSlot = target.inputSlot ?: return false
        val store = inputDraftStore ?: return false
        flushEditorDraft()
        target.flushEditorDraft()
        val issue = "merge:$sourceSlot"
        if (sourceSlot != targetSlot) {
            val move = runCatching { store.move(sourceSlot, targetSlot, botProfile) }
            if (!move.getOrDefault(false)) {
                // Both editors need an independent refresh. A cleanup failure must never hide
                // the original storage failure or prevent the second recovery attempt.
                var original = move.exceptionOrNull()

                fun recover(action: () -> Unit) {
                    val failure = runCatching(action).exceptionOrNull() ?: return
                    val first = original
                    if (first == null) {
                        original = failure
                    } else if (failure !== first) {
                        first.addSuppressed(failure)
                    }
                }
                recover {
                    if (target.inputDraftStore === store && target.inputSlot == targetSlot) {
                        target.reloadDraftFromStore(store, targetSlot)
                    }
                }
                recover {
                    if (inputDraftStore === store && inputSlot == sourceSlot) {
                        reloadDraftFromStore(store, sourceSlot)
                        feedback.report(SessionIssue.DraftStore, "草稿合并未完成，已重新读取两边的草稿。请核对后重试。", issue)
                    }
                }
                original?.let { throw it }
                return false
            }
        }
        if (target.inputDraftStore === store && target.inputSlot == targetSlot) {
            target.reloadDraftFromStore(store, targetSlot)
            target.feedback.resolve(SessionIssue.DraftStore, issue)
        }
        if (inputDraftStore !== store || inputSlot != sourceSlot) return false
        if (sourceSlot != targetSlot && store.hasStoredDraft(sourceSlot, botProfile)) {
            // A listener may have written a fresh source draft after the committed move.
            // Returning false keeps that editor reachable instead of removing it as an empty shell.
            reloadDraftFromStore(store, sourceSlot)
            feedback.report(SessionIssue.DraftStore, "合并后又有新的草稿，已保留在当前会话。", issue)
            return false
        }
        feedback.bind(if (sourceSlot == targetSlot) emptyList() else store.readIssues(sourceSlot))
        setSavedComposer(ComposerQueue(), "", emptyList())
        rewriteText = null
        rewriteReply = null
        confirmedRewrite = null
        return true
    }

    var runJob by mutableStateOf<Job?>(null)
    internal var retainedSubagents by mutableStateOf<List<RetainedSubagentTurn>>(emptyList())
    internal var subagentCursor: NativeSubagentCursor? = null
    internal var subagentWatchStatus by mutableStateOf<NativeSubagentWatchStatus?>(null)
    internal var confirmedSubagentTargets by mutableStateOf<Set<NativeSubagentTarget>?>(null)
    internal var subagentWatchJob: Job? = null

    /** 当前等待服务端答复的审批请求 id（同一会话同一时刻只会有一个） */
    var approvalBusy by mutableStateOf<String?>(null)

    /** 最后一次活动时间：冷启动按它排序恢复出来的会话列表 */
    var updatedAt: Long = System.currentTimeMillis()

    /** 已验证的会话标识当前不可访问。 */
    var stale by mutableStateOf(false)

    /** 本机归档使用独立标识，服务端操作仅限已核实的原生会话。 */
    var placeholderSid by mutableStateOf(false)

    var lastCreateKey: String = ""

    var pendingText: String = ""
    internal var nativePending: NativeCheckpoint? = null
    internal var firstPhoneInput: FirstPhoneInput? = null

    /**
     * 冷启动/重试拉历史失败的可见错误（null = 没出错）。
     * 消息区为空时也会渲染错误块；下拉刷新或点“重试”会重新拉取，成功后清空。
     */
    var historyError by mutableStateOf<String?>(null)
    internal var readingPositionRevision by mutableIntStateOf(0)
        private set
    internal var readingPosition: ChatReadingPosition? = null
        set(value) {
            if (field == value) return
            field = value
            readingPositionRevision++
        }

    /** 历史重试进行中（下拉指示器 / 重试按钮的忙碌态） */
    var historyRetrying by mutableStateOf(false)
    internal var historyRequest: TranscriptFingerprint? = null
    internal var appliedHistory by mutableStateOf<TranscriptFingerprint?>(null)

    /** 冷启动恢复时已经补过“未确认 + 重发”气泡（restoreOnce 可能重试，防重复补） */
    var pendingShown: Boolean = false

    // ---- 历史分页（滚到顶加载更早的 50 条）----
    override var loadingMore by mutableStateOf(false)
    override var noMore by mutableStateOf(false)

    /** 已从服务器加载的条数，作为下一次 offset（offset 语义：从最新往回数） */
    override var serverLoaded by mutableStateOf(0)
    override var reachedBeginning: Boolean = false
    override var knownRawServerIds: Set<Long> = emptySet()
    override var earlierRawNonIdCount: Int = 0
    internal var loadMoreToken: Long = 0L
    internal var historyEpoch: Long = 0L
    internal val webScopeId by lazy {
        java.util.UUID
            .randomUUID()
            .toString()
    }
    internal var historyRequestToken: Long = 0L
    internal var replaceHistoryOnNextFetch by mutableStateOf(false)

    val localTitle: String
        get() = nativeOpeningTitle(messages.firstOrNull { it.role == "user" }?.plainText.orEmpty())

    val displayTitle: String
        get() = title?.takeIf { it.isNotBlank() } ?: localTitle

    /** 有实时响应时仍允许排队，具体动作由输入栏根据状态选择。 */
    val running: Boolean
        get() = live != null
}

/** 跨配置变更存活的关键状态（§5.5b：提到 Activity 级） */
class ChatState internal constructor(
    internal val drafts: ComposerDraftStore? = null,
) {
    internal val photoPositions = PhotoPositions()
    internal val returnedDrafts = ReturnedDrafts()
    var logged by mutableStateOf(false)
    internal var directory by mutableStateOf(SessionDirectory())

    /** 所有活着的会话：并行 run 各自独立，切走不取消 */
    val sessions = mutableStateMapOf<String, SessionState>()
    val order = mutableStateListOf<String>()
    var currentKey by mutableStateOf("")

    /** 输入区一次性提示（插话 409 等），2.5s 自动消失 */
    var hint by mutableStateOf<String?>(null)

    /** 冷启动恢复只做一次（失败时不置位，下次进页面还能再试） */
    var restored by mutableStateOf(false)
    internal var queueRestoreReady by mutableStateOf(false)

    /** 冷启动恢复进行中：防止并发重复进入 */
    var restoring: Boolean = false

    /**
     * 登录代际（P0-1）：handle401 递增。restoreOnce 在收尾时比对它 ——
     * 401 之后旧 restore 的所有结果（包括 allOk）都已作废，
     * 不能把 handle401 设的 restored=false 再盖回 true。
     */
    @Volatile
    var authGeneration: Int = 0

    /** Activity 级作用域：加载更多这类需要善后的动作不能随组合销毁被取消
     * （切会话会把 ChatScreen 整棵子树销毁）。由 MainActivity.onDestroy 统一取消。
     */
    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    internal val turnExecution = TurnExecutionCoordinator()

    fun dispose() {
        SessionBubbleHost.detach(this)
        appScope.cancel()
    }

    internal fun lockAccount() {
        if (!logged) return
        holdUnauthorizedQueues(emptySet())
        logged = false
        authGeneration++
        for (session in sessions.values.toList() + composer) {
            session.flushEditorDraft()
            session.detachDraft()
            turnExecution.invalidateAndCancel(session)
            session.subagentWatchJob?.cancel()
        }
        dispose()
        sessions.clear()
        order.clear()
        directory = SessionDirectory()
        returnedDrafts.detach()
        composer = createSessionState("signed-out")
        currentKey = composer.key
        nextBot = null
        queueRestoreReady = false
        restored = false
        restoring = false
        hint = null
    }

    internal var onQueuedEntriesRemoved: ((SessionState, List<String>) -> Unit)? = null
    internal var onQueuedEntrySteerSettled: ((SessionState, String, QueuedChoiceCardOrigin?, SteerDelivery) -> Unit)? = null

    private fun createSessionState(key: String): SessionState =
        SessionState(key).also { created ->
            created.onQueuedEntriesRemoved = { s, ids -> onQueuedEntriesRemoved?.invoke(s, ids) }
        }

    internal var knownForkLinks by mutableStateOf<List<SessionForkLink>>(emptyList())
    private var seq = 0
    internal var composer by mutableStateOf(createSessionState("editor-0"))
        private set
    internal var nextBot: String? = null

    init {
        composer.botProfile = drafts?.initialProfile
        composer.bindDraft(drafts, "new")
        currentKey = composer.key
    }

    internal fun privateDraftSlot(profile: String): String =
        if (composer.botProfile == profile) composer.composerSlot else drafts?.newSlot(profile) ?: newComposerSlot(profile)

    internal fun bubbleDraftFor(session: SessionState): BubbleDraftStore? = session.botProfile?.let { drafts?.bubbleFor(session, it) }

    /** Only called with an authoritative roster or an explicit account logout, never a refresh timeout. */
    internal fun holdUnauthorizedQueues(allowed: Set<String>) {
        for (session in sessions.values.toList() + composer) {
            if (allowed.isEmpty() || session.botProfile?.let { it !in allowed } == true) {
                session.holdForAccessLoss(turnExecution)
                session.historyEpoch++
                session.subagentWatchJob?.cancel()
                session.subagentWatchJob = null
                session.cachedPreview = emptyList()
                session.readingPosition = null
                session.messages = emptyList()
                session.pruneInProcessCardScopes()
                session.forkPreview = emptyList()
                session.appliedHistory = null
                session.awaitingEarlierReply = false
                session.resetHistoryPaginationState()
            }
        }
        if (drafts?.pauseUnauthorizedQueues(allowed) == false) {
            hint = "待发已在本机暂停，但未能完整保存。请检查手机存储，重开后核对队列。"
        }
    }

    fun openComposer(): SessionState {
        currentKey = composer.key
        return composer
    }

    internal fun newChatFor(
        profile: String?,
        bindInitial: Boolean = true,
    ): SessionState {
        nextBot = profile
        selectNewComposer(profile, bindInitial)
        return openComposer()
    }

    private fun selectNewComposer(
        profile: String?,
        bindInitial: Boolean,
    ) {
        if (bindInitial && profile != null && composer.botProfile == null) {
            if (composer.hasComposerDraft) {
                // Keep the active editor, picker and draft together. A previous draft for this Bot keeps its own slot.
                composer.flushEditorDraft()
                if (drafts?.assignInitialProfile(profile) == false) {
                    hint = "草稿未能绑定到当前 Bot，请重试"
                    return
                }
            } else {
                composer.bindDraft(drafts, newComposerSlot(profile))
            }
            composer.botProfile = profile
        } else {
            composerFor(profile)
        }
    }

    internal fun restoreDefaultComposer(
        profile: String?,
        hasSavedEditor: Boolean,
        groupDraft: Boolean,
    ) {
        nextBot = profile
        if (profile == null || groupDraft || composer.botProfile == profile) return
        val showingComposer = current === composer
        if (composer.botProfile == null || (showingComposer && !hasSavedEditor && !composer.hasComposerDraft)) {
            selectNewComposer(profile, bindInitial = true)
            if (showingComposer) currentKey = composer.key
        }
    }

    internal fun composerFor(profile: String?): SessionState {
        if (composer.botProfile != null && composer.composerSlot == "new" && !composer.hasComposerDraft) {
            composer.bindDraft(drafts, newComposerSlot(composer.botProfile))
        }
        val target = profile ?: drafts?.initialProfile
        if (composer.botProfile != target) {
            composer.flushEditorDraft()
            composer = freshComposer(target)
        }
        return composer
    }

    /** No change of selection, default Bot or draft owner until the target has committed.
     * Only synchronous local writes belong here. Delayed intake must revalidate first. */
    private var savingPrivate: SessionState? = null

    internal fun savingPrivateDraft(target: SessionState): Boolean = logged && savingPrivate === target

    internal fun privateCandidate(
        profile: String,
        slot: String,
    ): SessionState? {
        if (!logged || profile.isBlank() || privateDraftSlot(profile) != slot) return null
        return (if (composer.botProfile == profile) composer else freshComposer(profile)).takeIf {
            it.botProfile == profile &&
                it.composerSlot == slot &&
                it.hostedRoomKey == null &&
                it.sessionId == null &&
                !it.stale &&
                !it.previewUnavailable &&
                !it.directoryViewOnly
        }
    }

    internal fun preparePrivateDraft(
        profile: String,
        slot: String,
        candidate: SessionState? = null,
        save: (SessionState) -> Boolean,
    ): SessionState? {
        if (!logged || profile.isBlank() || privateDraftSlot(profile) != slot) return null
        val previous = composer
        val target = candidate ?: privateCandidate(profile, slot) ?: return null
        if (savingPrivate != null ||
            previous.botProfile == profile &&
            previous !== target ||
            target.key in sessions
        ) {
            return null
        }
        if (target.botProfile != profile ||
            target.composerSlot != slot ||
            target.hostedRoomKey != null ||
            target.sessionId != null ||
            target.stale ||
            target.previewUnavailable ||
            target.directoryViewOnly
        ) {
            return null
        }
        if (previous !== target) previous.flushEditorDraft()
        savingPrivate = target
        try {
            if (!save(target)) return null
        } finally {
            savingPrivate = null
        }
        composer = target
        return target
    }

    private fun freshComposer(profile: String?): SessionState {
        val target = profile ?: drafts?.initialProfile
        val slot = drafts?.newSlot(target) ?: newComposerSlot(target)
        return returnedDrafts.retainedEditor(target, slot) ?: createSessionState("editor-${++seq}").also {
            it.botProfile = target
            it.bindDraft(drafts, slot)
        }
    }

    internal fun openProjectDraft(start: ProjectOpening): SessionState {
        current.flushEditorDraft()
        val editor =
            sessions.values.singleOrNull { it.projectStart?.slot == start.slot }
                ?: createSessionState("editor-${++seq}").also {
                    it.botProfile = start.project.profile
                    it.bindDraft(drafts, start.slot)
                    sessions[it.key] = it
                }
        editor.projectStart = start
        editor.projectIssue = null
        currentKey = editor.key
        return editor
    }

    internal fun groupSession(
        roomKey: String,
        profile: String?,
        promoted: SessionState? = null,
    ): SessionState {
        sessions.values.firstOrNull { it.hostedRoomKey == roomKey }?.let { return it }
        val target = promoted ?: createSessionState("group:$roomKey")
        target.botProfile = profile
        target.hostedRoomKey = roomKey
        target.bindDraft(drafts, "group:$roomKey")
        sessions[target.key] = target
        if (target === composer) composer = freshComposer(nextBot)
        return target
    }

    /** A review starts two empty chat slots. Neither inherits a private draft or takes focus. */
    internal fun reserveReview(lane: ReviewLane): SessionState {
        check(lane.awaitingReceipt && lane.session == null && !lane.unavailable && !lane.submitted)
        check(sessions.values.none { it.lastCreateKey == lane.submission })
        return createSessionState("editor-${++seq}").also {
            it.botProfile = lane.profile
            it.bindDraft(drafts, "pending:${lane.submission}")
            check(it.input.isEmpty() && it.draftAttachments.isEmpty() && it.queue == ComposerQueue())
            sessions[it.key] = it
            order.add(it.key)
        }
    }

    internal fun releaseUnusedReview(target: SessionState) {
        if (sessions[target.key] !== target ||
            current === target ||
            target.sessionId != null ||
            target.live != null ||
            target.nativePending != null ||
            target.lastCreateKey.isNotBlank() ||
            target.input.isNotEmpty() ||
            target.draftAttachments.isNotEmpty()
        ) {
            return
        }
        sessions.remove(target.key)
        order.remove(target.key)
    }

    /** 输入框在本地显示，只有实际发送才加入跟踪中的会话。 */
    internal fun followSubmission(session: SessionState) {
        if (sessions.containsKey(session.key)) return
        if (session.lastCreateKey.isNotBlank()) session.bindDraft(drafts, "pending:${session.lastCreateKey}")
        sessions[session.key] = session
        order.add(session.key)
        if (session === composer) {
            composer = freshComposer(nextBot)
        }
    }

    internal fun restoreSubmission(
        requestId: String,
        profile: String? = null,
    ): SessionState {
        val pending = createSessionState("editor-${++seq}")
        pending.botProfile = profile
        pending.lastCreateKey = requestId
        followSubmission(pending)
        currentKey = pending.key
        return pending
    }

    internal fun useSessionDraft(session: SessionState) {
        // Attaching a second receipt never grants access to the editor or its dispatch queue.
        if (session.receiptEditorKey != null) return
        if (session.unmovedDraftSlot != null &&
            sessions.values.any { it.receiptEditorKey == session.key && it.hasLiveCheckpoint() }
        ) {
            return
        }
        session.sessionId?.let { session.bindDraft(drafts, localSessionSlot(session.botProfile, it, session.placeholderSid)) }
    }

    internal fun checkedReceiptEditor(
        session: SessionState,
        unavailable: (SessionState) -> Boolean,
    ): SessionState? {
        val ownerKey = session.receiptEditorKey ?: return session
        val sid = session.sessionId ?: return null
        val owner = sessions[ownerKey] ?: return null
        val profile = session.botProfile ?: return null
        val store = drafts ?: return null
        val slot = session.unmovedDraftSlot ?: localSessionSlot(profile, sid, session.placeholderSid)
        if (owner.sessionId != sid ||
            owner.placeholderSid != session.placeholderSid ||
            owner.boundDraftSlot(store, profile) != slot ||
            owner.hostedRoomKey != null ||
            owner.forkQuarantined ||
            session.forkQuarantined ||
            unavailable(owner) ||
            unavailable(session)
        ) {
            return null
        }
        return owner
    }

    internal fun returnUnsubmittedExisting(
        session: SessionState,
        unavailable: (SessionState) -> Boolean,
    ): Boolean {
        val pending = session.nativePending ?: return false
        if (session.sessionId == null || pending.hasSubmissionRisk || session.live != null || sessions[session.key] !== session) {
            return false
        }
        val editor = checkedReceiptEditor(session, unavailable) ?: return false
        val key = session.lastCreateKey
        val original = session.pendingText
        val keep = recoverUnsubmittedNativeTurn(pending, key, original, editor.queue, editor.input, editor.draftAttachments)
        returnedDrafts.stage(
            editor,
            key,
            NewChatDraft(keep.queue, keep.draft, keep.files),
            keep.notice,
            checkpoint = session.returnedCheckpoint(editor, key, original, pending),
        )
        session.pendingText = ""
        session.lastCreateKey = ""
        session.nativePending = null
        return true
    }

    /**
     * 新会话尚未拿到 sessionId 就在提交前被拦截（如 403/附件损坏）：
     * 把待发正文、附件与队列归并回对应 Bot 的常驻新建输入框槽位 [newComposerSlot]，
     * 再清理空的临时 pending 壳，避免 `clearDraft` 删掉索引后重启找不到草稿。
     */
    internal fun returnUnsubmittedNewSession(
        session: SessionState,
        submissionId: String,
        queue: ComposerQueue,
        draft: String,
        files: List<ComposerAttachment>,
        notice: String,
        prefs: SharedPreferences? = null,
        now: Long = System.currentTimeMillis(),
        unsentTurn: QueuedPrompt? = null,
        unsentFromQueue: Boolean = false,
        expected: PendingDraft? =
            if (prefs != null && unsentTurn != null) {
                readDraftTableWithout(prefs, "", now).singleOrNull {
                    it.matchesPayload(
                        session.botProfile,
                        submissionId,
                        unsentTurn.text,
                        unsentTurn.attachments,
                        unsentTurn.firstTurn ?: queue.firstTurn,
                    )
                }
            } else {
                null
            },
    ): Boolean {
        val editorSlot = drafts?.newSlot(session.botProfile) ?: newComposerSlot(session.botProfile)
        val store = drafts
        if (store != null) {
            if (prefs != null && store.preferences !== ChatPreferences.of(prefs)) return false
            val activeComposer =
                composer.takeIf { it.botProfile == session.botProfile }
                    ?: returnedDrafts.retainedEditor(session.botProfile, editorSlot)
            val existingQueue = activeComposer?.queue ?: store.readQueue(editorSlot)
            val existingDraft = activeComposer?.input ?: store.read(editorSlot)
            val existingFiles = activeComposer?.draftAttachments ?: store.readAttachments(editorSlot)

            val incoming = NewChatDraft(queue, draft, files)
            val message =
                FirstMessageReturn(
                    submissionId,
                    unsentTurn?.copy(firstTurn = unsentTurn.firstTurn ?: queue.firstTurn),
                    unsentFromQueue,
                    incoming.takeIf { unsentTurn == null },
                    expected,
                )
            val retry = activeComposer?.let { returnedDrafts.retainedFirstMessage(it, message) }
            // An older callback may retry after a second return to this slot also failed.
            // The write covers both edits. Only the exact staged row may release its pending slot.
            val staged = activeComposer?.let { returnedDrafts.stagedFirstRow(it, submissionId) }
            val original = if (retry != null) staged ?: expected else expected ?: staged
            val current = NewChatDraft(existingQueue, existingDraft, existingFiles)
            val recovered =
                if (retry != null) {
                    // The failed transfer is still open. Retry with its latest edits, without adding the first message twice.
                    current
                } else {
                    current.recover(incoming, submissionId, unsentTurn, unsentFromQueue)
                }
            val (mergedQueue, committed) =
                store.returnToNewChat(
                    session.botProfile,
                    editorSlot,
                    submissionId,
                    recovered,
                    expected = original,
                    now = now,
                )
            val effectiveNotice =
                if (mergedQueue.entries.any { it.draftOnly }) {
                    "已分别保留未发送的内容，请查看本机待发列表里的独立草稿"
                } else if (unsentTurn != null && mergedQueue.entries.any { it.id == submissionId }) {
                    "这条消息已放回本机待发列表，请核对后再发"
                } else {
                    notice
                }

            if (!committed && prefs == null) return false
            val editor =
                when {
                    activeComposer != null -> activeComposer.also { if (committed) it.reloadDraftFromStore(store, editorSlot) }
                    currentKey == session.key -> composerFor(session.botProfile)
                    !committed -> freshComposer(session.botProfile)
                    else -> null
                }
            if (committed && editor != null) returnedDrafts.finishFirstMessage(editor, submissionId)
            if (!committed) {
                returnedDrafts.stage(
                    checkNotNull(editor),
                    submissionId,
                    recovered.copy(queue = mergedQueue),
                    effectiveNotice,
                    firstMessage = retry ?: message,
                    expected = original,
                )
                returnedDrafts.warn()
            } else if (effectiveNotice.isNotBlank()) {
                if (editor != null) {
                    editor.feedback.report(SessionIssue.Sending, effectiveNotice, submissionId)
                } else {
                    store.recordRecovery(editorSlot, submissionId, effectiveNotice)
                }
            }
            session.detachDraft()
            if (currentKey == session.key) {
                currentKey = if (composer.botProfile == session.botProfile) composer.key else composerFor(session.botProfile).key
            }
            sessions.remove(session.key)
            order.remove(session.key)
            return committed
        }
        session.detachDraft()
        if (currentKey == session.key) {
            currentKey = if (composer.botProfile == session.botProfile) composer.key else composerFor(session.botProfile).key
        }
        sessions.remove(session.key)
        order.remove(session.key)
        return true
    }

    private fun SessionState.occupiesSlot(
        id: String,
        profile: String?,
        localArchive: Boolean,
    ): Boolean = sessionId == id && botProfile == profile && placeholderSid == localArchive && hostedRoomKey == null

    /** 后台观察已有云端会话时只取得本地状态，保留用户当前的页面。 */
    internal fun trackSession(
        sessionId: String,
        profile: String? = null,
        localArchive: Boolean = false,
        fromNativeCreate: Boolean = false,
        exactSlotOnly: Boolean = false,
        initialDraftSlot: String? = null,
        initialDraftSource: String? = null,
        archivedEntries: List<DirectorySession> = emptyList(),
    ): SessionState {
        val exact = sessions.values.firstOrNull { it.occupiesSlot(sessionId, profile, localArchive) }
        if (exact != null) return exact
        if (!exactSlotOnly && !localArchive) {
            SessionIdentityIndex
                .from(directory, archived = archivedEntries, forkLinks = knownForkLinks)
                .findLocalSession(profile, sessionId, localArchive = false, sessions.values)
                ?.let { return it }
        }
        return createTrackedSession(sessionId, profile, localArchive, fromNativeCreate, initialDraftSlot, initialDraftSource)
    }

    private fun createTrackedSession(
        sessionId: String,
        profile: String?,
        localArchive: Boolean,
        fromNativeCreate: Boolean,
        initialDraftSlot: String?,
        initialDraftSource: String?,
    ): SessionState {
        val s = createSessionState("s${++seq}")
        s.botProfile = profile
        s.sessionId = sessionId
        s.placeholderSid = localArchive
        // Only a new local slot backed by session.create may acquire the local source here.
        if (fromNativeCreate && !localArchive) s.sourceChannel = "local"
        if (initialDraftSlot != null) {
            s.bindDraft(drafts, initialDraftSlot)
            if (s.composerSlot == initialDraftSlot) {
                s.unmovedDraftSlot = initialDraftSlot
                s.unmovedDraftSource = initialDraftSource?.takeIf { initialDraftSlot == "pending:$it" }
            }
        } else {
            useSessionDraft(s)
        }
        sessions[s.key] = s
        order.add(s.key)
        return s
    }

    internal fun discardUnusedFreshSession(
        session: SessionState,
        originalSessionId: String?,
        originalProfile: String?,
        expectedStoredId: String? = null,
    ): Boolean {
        if (sessions[session.key] !== session || currentKey == session.key) return false
        if (session.botProfile != originalProfile ||
            session.sessionId != originalSessionId ||
            session.storedSessionId != expectedStoredId ||
            session.confirmedRealSid != null ||
            session.placeholderSid ||
            session.hostedRoomKey != null ||
            session.forkQuarantined
        ) {
            return false
        }
        if (session.hasComposerDraft ||
            session.pendingText.isNotEmpty() ||
            session.pendingInquiry != null ||
            session.messages.isNotEmpty() ||
            session.live != null ||
            session.nativePending != null ||
            session.observedNative != null ||
            session.runJob?.isActive == true ||
            session.rewrite != null ||
            session.rewriteText != null ||
            session.lastCreateKey.isNotBlank() ||
            session.firstPhoneInput != null ||
            session.desktopUnconfirmed
        ) {
            return false
        }
        session.detachDraft()
        sessions.remove(session.key)
        order.remove(session.key)
        return true
    }

    private fun isDistinctLiveReceipt(
        owner: SessionState,
        item: SavedSession,
    ): Boolean =
        item.hasLiveCheckpoint() &&
            owner.hasLiveCheckpoint() &&
            !owner.liveReceiptIdentity().sameReceiptAs(item.liveReceiptIdentity())

    private fun detachedReceiptShell(
        owner: SessionState,
        item: SavedSession,
    ): SessionState {
        if (owner.queue.entries.isNotEmpty() && !owner.queue.paused) {
            owner.saveComposer(owner.queue.copy(paused = true))
        }
        return createSessionState("s${++seq}").also { s ->
            s.botProfile = item.botProfile
            s.sessionId = item.sid
            s.placeholderSid = item.localArchive
            s.receiptEditorKey = owner.key
            s.bindDraft(null, "receipt:${s.key}")
            s.unmovedDraftSlot = owner.unmovedDraftSlot
            s.unmovedDraftSource = owner.unmovedDraftSource
            if (item.forkQuarantined || owner.forkQuarantined) s.forkQuarantined = true
            sessions[s.key] = s
            order.add(s.key)
        }
    }

    internal fun restoreSavedSession(
        item: SavedSession,
        deferUnmovedMerge: Boolean = false,
    ): SessionState {
        val store = drafts
        val validUnmoved =
            item.unmovedDraftSlot?.takeIf { slot ->
                val owner = store?.slotOwner(slot)
                val matchesOwner = owner == null || owner == item.botProfile
                val matchesNew = slot != "new" || store?.initialProfile == item.botProfile
                matchesOwner && matchesNew
            }
        val validUnmovedSource = item.unmovedDraftSource?.takeIf { validUnmoved == "pending:$it" }
        // Re-read the current slots on every row. A previous restore callback may have
        // moved or replaced one. A later matching receipt outranks the first exact slot.
        val receipt = if (item.hasLiveCheckpoint()) item.liveReceiptIdentity() else null
        var existing: SessionState? = null
        for (candidate in sessions.values) {
            if (!candidate.occupiesSlot(item.sid, item.botProfile, item.localArchive)) continue
            if (existing == null) existing = candidate
            if (receipt == null) break
            if (candidate.hasLiveCheckpoint() && candidate.liveReceiptIdentity().sameReceiptAs(receipt)) {
                if (item.forkQuarantined) candidate.forkQuarantined = true
                return candidate
            }
        }
        if (existing != null) {
            val targetSlot = localSessionSlot(item.botProfile, item.sid, item.localArchive)
            val itemSlot = validUnmoved ?: targetSlot
            val slotOwner =
                if (itemSlot == existing.composerSlot) {
                    existing
                } else {
                    sessions.values.firstOrNull { it.composerSlot == itemSlot }
                }
            if (slotOwner != null) {
                if (item.forkQuarantined) slotOwner.forkQuarantined = true
                if (isDistinctLiveReceipt(slotOwner, item)) return detachedReceiptShell(slotOwner, item)
                return slotOwner
            }
            val canMergeDraftOnly =
                !deferUnmovedMerge &&
                    !item.hasPendingTaskState &&
                    !existing.hasPendingTaskState &&
                    item.forkQuarantined == existing.forkQuarantined
            if (canMergeDraftOnly && !validUnmoved.isNullOrBlank() && store != null && existing.composerSlot == targetSlot) {
                existing.flushEditorDraft()
                if (store.move(validUnmoved, targetSlot, item.botProfile)) {
                    existing.reloadDraftFromStore(store, targetSlot)
                    if (item.forkQuarantined) existing.forkQuarantined = true
                    return existing
                }
            }
            return createSessionState("s${++seq}").also { s ->
                s.botProfile = item.botProfile
                s.sessionId = item.sid
                s.placeholderSid = item.localArchive
                if (item.forkQuarantined) s.forkQuarantined = true
                s.bindDraft(store, itemSlot)
                if (!canMergeDraftOnly && s.queue.entries.isNotEmpty() && !s.queue.paused) {
                    s.saveComposer(s.queue.copy(paused = true))
                }
                if (!validUnmoved.isNullOrBlank() && s.composerSlot == validUnmoved) {
                    s.unmovedDraftSlot = validUnmoved
                    s.unmovedDraftSource = validUnmovedSource
                }
                sessions[s.key] = s
                order.add(s.key)
            }
        }
        val unmovedOwner = validUnmoved?.let { slot -> sessions.values.firstOrNull { it.composerSlot == slot } }
        if (unmovedOwner != null) {
            if (item.forkQuarantined) unmovedOwner.forkQuarantined = true
            val crossSessionLive =
                item.hasLiveCheckpoint() && (unmovedOwner.sessionId != item.sid || unmovedOwner.botProfile != item.botProfile)
            if (crossSessionLive || isDistinctLiveReceipt(unmovedOwner, item)) {
                return detachedReceiptShell(unmovedOwner, item)
            }
            return unmovedOwner
        }
        val s =
            createTrackedSession(
                item.sid,
                item.botProfile,
                item.localArchive,
                fromNativeCreate = false,
                initialDraftSlot = validUnmoved,
                initialDraftSource = validUnmovedSource,
            )
        if (!validUnmoved.isNullOrBlank() && s.composerSlot == validUnmoved) {
            if (deferUnmovedMerge) {
                if (s.queue.entries.isNotEmpty() && !s.queue.paused) {
                    s.saveComposer(s.queue.copy(paused = true))
                }
            } else {
                useSessionDraft(s)
            }
        }
        if (item.forkQuarantined) s.forkQuarantined = true
        return s
    }

    fun adoptSession(sessionId: String): SessionState = trackSession(sessionId).also { currentKey = it.key }

    val current: SessionState
        get() = sessions[currentKey] ?: composer
}

// ============================================================================
// 当前流式回合
// ============================================================================

/**
 * 一个 run 的本地状态。网络回调只写这里（缓冲），UI 只读这里。
 * 打字机游标按 Part.Text 索引记录；Part.Tool.open / Part.Approval.resolved
 * 都存在数据对象里，搬进历史列表时展开状态不丢。
 */
internal object PromptArrivalClock {
    private val seq = AtomicLong(0L)

    fun current(): Long = seq.get()

    fun next(): Long = seq.incrementAndGet()
}

class LiveTurn(
    var createKey: String = "",
) {
    var parts by mutableStateOf<List<Part>>(emptyList())
    internal val livePromptArrivals = java.util.concurrent.ConcurrentHashMap<String, Long>()

    internal fun markLivePromptArrival(
        section: String,
        seq: Long = PromptArrivalClock.next(),
    ) {
        livePromptArrivals.putIfAbsent(section, seq)
    }

    // The inbox, dock and editor track request changes, including resolutions. Keep time-based
    // expiry checks at the point of use, so a cached prompt never grants extra time to respond.
    internal val promptParts by derivedStateOf(structuralEqualityPolicy()) {
        parts.filter { it is Part.Approval || it is Part.Clarify }
    }
    internal val hasOpenApproval get() = promptParts.any { it is Part.Approval && it.resolved == null }
    internal val hasOpenClarification get() = promptParts.any { it is Part.Clarify && it.resolved == null }
    internal val toolParts by derivedStateOf(structuralEqualityPolicy()) { parts.filterIsInstance<Part.Tool>() }
    internal val clarifyDrafts = mutableStateMapOf<String, Map<String, ClarifyDraft>>()
    internal val clarifyPositions = mutableMapOf<String, String>()
    internal val promptFeedback = mutableStateMapOf<String, String>()
    internal val shownDesktopApprovals = mutableSetOf<String>()
    internal var replyToken: Any? = null
    internal var artifactSource: ReplyArtifactSource? = null
    internal val awaitingClarify = mutableStateMapOf<String, NativeGatewayConnection>()
    internal var native by mutableStateOf<NativeTurnStream?>(null)

    var displayedPartIndex by mutableStateOf(-1)
    var displayedChars by mutableStateOf(0)

    var finished by mutableStateOf(false)
    var endedStatus: String? = null

    /** true = 服务端把 run 停在审批这一步（waiting_for_approval），不是终态（P0-4） */
    var waitingApproval by mutableStateOf(false)

    /**
     * 原生回执静默检查使用最近一次事件时间（epoch ms）。
     */
    @Volatile
    var lastEventAt: Long = 0L

    @Volatile
    var searchInvalidationStoredId: String? = null

    @Volatile
    var searchInvalidationEpoch: Long? = null

    @Volatile
    var searchLocalSupersedeEpoch: Long? = null

    /** 回合开始时刻：提交进历史时作为本地消息的 sentAt（P2-10 尾部对齐用） */
    val startedAt: Long = System.currentTimeMillis()

    /** run.failed 的错误文本（onRunEvent 里补的 error_text） */
    var failText: String = ""

    /** 已流式显示的正文（拼所有 Part.Text），用于与终态 output 对账（P1-5） */
    val streamedText: String
        get() = parts.filterIsInstance<Part.Text>().joinToString("\n\n") { it.text }

    private var reasoningSeq = 0
    private var activeReasoningIndex = -1

    val hasError: Boolean
        get() = parts.any { it is Part.Error }

    /** 当前游标 part 的完整字数，打字机目标 */
    val targetChars: Int
        get() = ((parts.getOrNull(displayedPartIndex)) as? Part.Text)?.text?.length ?: 0

    /** Several segments can arrive in the same frame during replay. Keep a single reading cursor. */
    val backlog: Int
        get() {
            if (displayedPartIndex < 0) return 0
            var count = (targetChars - displayedChars).coerceAtLeast(0)
            for (i in displayedPartIndex + 1..parts.lastIndex) count += (parts[i] as? Part.Text)?.text?.length ?: 0
            return count
        }

    internal fun visibleTextLength(
        index: Int,
        part: Part.Text,
    ): Int =
        when {
            displayedPartIndex < 0 || index < displayedPartIndex -> part.text.length
            index > displayedPartIndex -> 0
            else -> displayedChars.coerceIn(0, part.text.length)
        }

    /** 完成段落重分类或使用减少动态效果时同步游标。 */
    fun snapToEnd() {
        displayedPartIndex = parts.indexOfLast { it is Part.Text }
        displayedChars = (parts.getOrNull(displayedPartIndex) as? Part.Text)?.text?.length ?: 0
    }

    fun appendText(
        s: String,
        newSegment: Boolean = false,
    ) {
        if (s.isEmpty()) return
        val list = parts.toMutableList()
        val textIndex = if (native != null) list.indexOfLast { it !is Part.Subagent } else list.lastIndex
        val last = list.getOrNull(textIndex)
        if (last is Part.Text && !newSegment) {
            list[textIndex] = last.copy(text = last.text + s)
        } else {
            list.add(Part.Text(s))
            if (backlog == 0) {
                displayedPartIndex = list.lastIndex
                displayedChars = 0
            }
        }
        parts = list
    }

    private val documents = DocumentReveal()

    fun advance(n: Int) {
        var remaining = n
        while (remaining > 0 && displayedPartIndex >= 0) {
            val text = (parts.getOrNull(displayedPartIndex) as? Part.Text)?.text.orEmpty()
            if (displayedChars < text.length) {
                val end = documents.end(text, displayedChars + remaining.coerceAtMost(text.length - displayedChars))
                remaining -= end - displayedChars
                displayedChars = end
                if (end < text.length) break
            }
            val next = (displayedPartIndex + 1..parts.lastIndex).firstOrNull { parts[it] is Part.Text } ?: break
            displayedPartIndex = next
            displayedChars = 0
        }
    }

    /** 每段思考快照独立显示。 */
    fun appendReasoning(s: String) {
        if (s.isEmpty()) return
        parts = parts +
            Part.Reasoning(
                segmentId = reasoningSeq++,
                text = s,
                startedAtMs = System.currentTimeMillis(),
                done = true,
            )
    }

    fun appendReasoningDelta(
        text: String,
        now: Long,
    ) {
        if (text.isEmpty()) return
        if (activeReasoningIndex >= 0 && (activeReasoningIndex + 1..parts.lastIndex).any { parts[it] !is Part.Subagent }) {
            sealReasoning(now)
        }
        val index = activeReasoningIndex
        val last = parts.getOrNull(index) as? Part.Reasoning
        parts =
            if (last != null) {
                parts.toMutableList().apply { set(index, last.copy(text = last.text + text)) }
            } else {
                activeReasoningIndex = parts.size
                parts + Part.Reasoning(reasoningSeq++, text, now, done = false)
            }
    }

    fun sealReasoning(now: Long) {
        val index = activeReasoningIndex
        val last = parts.getOrNull(index) as? Part.Reasoning ?: return
        activeReasoningIndex = -1
        parts =
            parts.toMutableList().apply {
                set(index, last.copy(done = true, durationMs = (now - last.startedAtMs).coerceAtLeast(0L)))
            }
    }

    internal fun completeMissingReasoning(
        text: String,
        beforeLastBody: Boolean,
    ) {
        if (text.isBlank() || parts.any { it is Part.Reasoning }) return
        if (beforeLastBody && parts.lastOrNull() is Part.Text) {
            val index = parts.lastIndex
            val thought = Part.Reasoning(reasoningSeq++, text, startedAt, done = true)
            parts = parts.toMutableList().apply { add(index, thought) }
            if (displayedPartIndex >= index) displayedPartIndex++
        } else {
            appendReasoning(text)
        }
    }

    internal fun setNativeFinalText(
        text: String,
        newSegment: Boolean,
    ) {
        val index = parts.indexOfLast { it is Part.Text }
        if (index < 0 || newSegment) {
            appendText(text, newSegment = true)
            return
        }
        val list = parts.toMutableList()
        list[index] = Part.Text(text)
        if (displayedPartIndex == index) {
            displayedChars = text.reconciledReplyEnd((parts[index] as Part.Text).text, displayedChars)
        }
        parts = list
    }

    /** Hermes can identify a streamed segment as commentary only after deciding to call a tool. */
    fun addInterim(
        text: String,
        alreadyStreamed: Boolean,
    ) {
        if (text.isBlank()) return
        if (!alreadyStreamed) {
            parts = parts + Part.Interim(text)
            return
        }
        // Replace only the matching segment. Do not hide earlier content with similar wording.
        val index = parts.indexOfLast { it is Part.Text }
        val segment = parts.getOrNull(index) as? Part.Text ?: return
        if (segment.text.trim() != text.trim()) return
        parts = parts.toMutableList().apply { set(index, Part.Interim(segment.text)) }
        if (displayedPartIndex == index) snapToEnd()
    }

    private fun activeDeviceTurn(device: ToolDevice?): String? =
        if (device != ToolDevice.User) null else native?.let { phoneTurn(it.epoch, it.admissionId, it.generation) }

    fun toolStarted(
        callId: String,
        name: String,
        preview: String,
        device: ToolDevice? = null,
    ) {
        parts = parts +
            Part.Tool(
                callId = callId,
                name = name,
                status = "started",
                preview = preview,
                result = "",
                durationMs = 0L,
                failed = false,
                open = false,
                device = device,
                deviceTurn = activeDeviceTurn(device),
            )
    }

    /** 优先按 ID 配对，缺 ID 时匹配仍在运行的同名工具。 */
    fun toolCompleted(
        callId: String,
        name: String,
        durationSec: Double,
        failed: Boolean,
        result: String,
        device: ToolDevice? = null,
        status: String = if (failed) "failed" else "completed",
    ) {
        val list = parts.toMutableList()
        var idx =
            if (callId.isNotBlank()) {
                list
                    .indexOfLast { it is Part.Tool && it.callId == callId && (name.isBlank() || it.name == name) && it.status == "started" }
                    .takeIf { it >= 0 }
                    ?: list.indexOfLast { it is Part.Tool && it.callId == callId && (name.isBlank() || it.name == name) }
            } else {
                -1
            }
        if (idx < 0 && (native == null || callId.isBlank())) {
            idx = list.indexOfLast { it is Part.Tool && it.name == name && it.status == "started" }
        }
        val durMs = (durationSec * 1000.0).toLong().coerceAtLeast(0L)
        if (idx >= 0) {
            val old = list[idx] as Part.Tool
            list[idx] =
                old.copy(
                    status = status,
                    result = result,
                    durationMs = durMs,
                    failed = failed,
                    device = device ?: old.device,
                    deviceTurn = old.deviceTurn ?: activeDeviceTurn(device ?: old.device),
                )
        } else {
            list.add(
                Part.Tool(
                    callId,
                    name,
                    status,
                    "",
                    result,
                    durMs,
                    failed,
                    false,
                    device = device,
                    deviceTurn = activeDeviceTurn(device),
                ),
            )
        }
        parts = list
    }

    internal fun updateNativeToolProgress(
        callId: String,
        progress: String,
    ) {
        if (callId.isBlank() || progress.isBlank()) return
        val index = parts.indexOfLast { it is Part.Tool && it.callId == callId && it.status == "started" }
        val tool = parts.getOrNull(index) as? Part.Tool ?: return
        if (tool.progress == progress) return
        parts = parts.toMutableList().apply { set(index, tool.copy(progress = progress)) }
    }

    internal fun toggleDetail(
        index: Int,
        display: TranscriptDisplayChoice,
    ) {
        val part = parts.getOrNull(index) ?: return
        parts = parts.toMutableList().apply { set(index, togglePartDetail(part, display)) }
    }

    fun addSubagent(info: SubagentInfo) {
        parts = parts + info.toPart()
    }

    fun completeSubagent(info: SubagentInfo) {
        val list = parts.toMutableList()
        val idx = list.indexOfLast { it is Part.Subagent && it.subagentId == info.subagentId }
        if (idx >= 0) {
            list[idx] = info.toPart()
        } else {
            list.add(info.toPart())
        }
        parts = list
    }

    internal fun updateNativeSubagent(
        type: String,
        payload: JSONObject,
    ) {
        val index = parts.indexOfLast { it is Part.Subagent && it.matchesNativeSubagent(payload) }
        val old = parts.getOrNull(index) as? Part.Subagent
        val part = updateSubagentPart(type, payload, old) ?: return
        if (part == old) return
        val list = parts.toMutableList()
        if (index >= 0) list[index] = part else list.add(part)
        parts = list
    }

    fun addApproval(info: ApprovalInfo) {
        val previous = parts.filterIsInstance<Part.Approval>().firstOrNull { it.requestId == info.requestId }
        if (previous == null) {
            parts = parts + info.toPart()
        } else if (previous.resolved == null) {
            val updated = info.toPart()
            if (!previous.matchesUpstreamApproval(updated)) {
                resolveApproval(info.requestId, "invalid")
                return
            }
            val deadline = listOfNotNull(previous.expiresAt, updated.expiresAt).minOrNull()
            if (previous.expiresAt != deadline) {
                parts = parts.map { if (it === previous) previous.copy(expiresAt = deadline) else it }
            }
        }
    }

    fun resolveApproval(
        requestId: String,
        choice: String,
    ) {
        promptFeedback.remove(requestId)
        parts =
            parts.map {
                if (it is Part.Approval && it.requestId == requestId) it.copy(resolved = choice) else it
            }
        // 没有未决审批了：run 已恢复执行，等待审批标记复位（P2-9：waitingApproval 真正接线）
        if (parts.none { it is Part.Approval && it.resolved == null }) waitingApproval = false
    }

    fun addError(
        text: String,
        retryable: Boolean = false,
    ) {
        if (text.isBlank()) return
        val list = parts.toMutableList()
        if (list.lastOrNull() is Part.Error) {
            list[list.lastIndex] = Part.Error(text, retryable)
        } else {
            list.add(Part.Error(text, retryable))
        }
        parts = list
    }

    fun addNote(
        text: String,
        replayGap: Boolean = false,
    ) {
        if (text.isBlank()) return
        parts = parts + Part.Note(text, replayGap)
    }
}

private fun Part.Approval.matchesUpstreamApproval(other: Part.Approval): Boolean {
    val editApproval = edit != null || editUnavailable || other.edit != null || other.editUnavailable
    return requestId == other.requestId &&
        command == other.command &&
        (editApproval || description == other.description) &&
        choices == other.choices &&
        edit == other.edit &&
        editUnavailable == other.editUnavailable &&
        allowPermanent == other.allowPermanent &&
        kind == other.kind &&
        path == other.path &&
        access == other.access &&
        host == other.host &&
        risk == other.risk &&
        toolName == other.toolName &&
        device == other.device &&
        runsOn == other.runsOn &&
        boundary == other.boundary &&
        why == other.why &&
        ruleProposal == other.ruleProposal &&
        effect == other.effect &&
        jobs == other.jobs &&
        jobsUnavailable == other.jobsUnavailable
}

internal fun togglePartDetail(
    part: Part,
    display: TranscriptDisplayChoice,
): Part =
    when (part) {
        is Part.Reasoning -> part.copy(userExpanded = !display.expanded(part), displayRevision = display.revision)
        is Part.Tool -> part.copy(open = !display.expanded(part), displayRevision = display.revision)
        else -> part
    }

/** 原生终态回执已核实，可以结束本机回合并移除待发送标记。 */
internal fun applyRunEnded(
    s: SessionState,
    turn: LiveTurn,
    status: String,
    failText: String,
    now: Long,
) {
    turn.endedStatus = status
    when (status) {
        "cancelled" -> turn.addNote(STOPPED_LABEL)
        "failed" ->
            if (failText.isNotBlank() && (turn.native?.admissionId.isNullOrBlank() || !turn.parts.explainsFailure(failText))) {
                turn.addError(failText, retryable = false)
            }
        "interrupted" -> turn.addNote(INTERRUPTED_LABEL)
        else -> Unit
    }
    // 回合已进终态：会话与回合里的旧 key 一起作废，之后的重发属于新任务
    s.lastCreateKey = ""
    turn.createKey = ""
    s.pendingText = ""
    s.updatedAt = now
    turn.finished = true
}
