package app.hermes.android

import android.content.SharedPreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Collections
import java.util.IdentityHashMap

/** restore 收尾能否把 restored 置 true：401/失败会让 allOk=false，未登录也不能置位（P0-1） */
internal fun restoreSucceeded(
    allOk: Boolean,
    logged: Boolean,
): Boolean = allOk && logged

/**
 * 登录后的 restore 尝试循环（P0-1）：每次都要**等这次恢复真正结束**再决定是否重试。
 * 旧实现 restoreOnce() 只 launch 一个协程就返回，4s 后再发下一次；一次恢复超过 4s 时
 * 后续尝试会被 restoring 闸门早退，三次机会实际只剩一次。
 *
 * @param attempt 发起一次恢复；返回 null 表示这次没有真正启动（已恢复/已有一次在跑）
 * @return 实际发起的次数
 */
internal suspend fun runRestoreAttempts(
    maxTries: Int,
    retryDelayMs: Long,
    waitRunningMs: Long = 200L,
    isRestored: () -> Boolean,
    isRestoring: () -> Boolean,
    attempt: () -> Job?,
): Int {
    var started = 0
    while (!isRestored() && started < maxTries) {
        val job = attempt()
        if (job == null) {
            // 已恢复 / 状态异常：不再发起
            if (!isRestoring()) break
            // 另一次恢复在跑（例如 doLogin 直接触发）：等它结束，不要并行再发一次
            delay(waitRunningMs)
            continue
        }
        started++
        job.join()
        if (isRestored()) break
        if (started < maxTries) delay(retryDelayMs)
    }
    return started
}

/** 冷启动恢复所需的认证代际、恢复标志与当前会话状态宿主。 */
internal interface ColdStartSessionHost {
    fun isLogged(): Boolean

    fun authGeneration(): Int

    fun isRestored(): Boolean

    fun setRestored(restored: Boolean)

    fun isRestoring(): Boolean

    fun setRestoring(restoring: Boolean)

    fun setQueueRestoreReady(ready: Boolean)

    fun currentSession(): SessionState

    fun composerSession(): SessionState

    fun setCurrentKey(key: String)

    fun setNextBot(profile: String?)

    fun sessions(): Map<String, SessionState>

    fun turnExecution(): TurnExecutionCoordinator? = null
}

/** 冷启动恢复所需的会话创建、记录重建与未提交草稿退回动作。 */
internal interface ColdStartRecoveryActions {
    fun newChatFor(
        profile: String?,
        bindInitial: Boolean,
    ): SessionState

    fun restoreSubmission(
        requestId: String,
        profile: String?,
    ): SessionState

    fun restoreSavedSession(
        item: SavedSession,
        deferUnmovedMerge: Boolean,
    ): SessionState

    fun checkedReceiptEditor(
        session: SessionState,
        unavailable: (SessionState) -> Boolean,
    ): SessionState?

    fun returnUnsubmittedExisting(
        session: SessionState,
        unavailable: (SessionState) -> Boolean,
    ): Boolean

    fun returnUnsubmittedNewSession(
        session: SessionState,
        submissionId: String,
        queue: ComposerQueue,
        draft: String,
        files: List<ComposerAttachment>,
        notice: String,
        unsentTurn: QueuedPrompt,
        unsentFromQueue: Boolean,
    ): Boolean

    fun stageInterruptedDraft(
        editor: SessionState,
        draft: PendingDraft?,
        row: SavedSession,
        edits: List<QueuedPrompt>,
        editorSlot: String = row.localSlot,
    ): Boolean

    fun warnReturnedDrafts()
}

/**
 * 生产与隔离测试共用的 [ChatState] 冷启动宿主/恢复适配器。
 * 保持方法 `open` 仅便于测试按需注入故障，避免在生产与测试间重复实现委派样板。
 */
internal open class ChatStateColdStartAdapter(
    private val state: ChatState,
    private val prefs: SharedPreferences,
    private val warnReturnedDraft: () -> Unit = { state.returnedDrafts.warn() },
) : ColdStartSessionHost,
    ColdStartRecoveryActions {
    override fun isLogged(): Boolean = state.logged

    override fun authGeneration(): Int = state.authGeneration

    override fun isRestored(): Boolean = state.restored

    override fun setRestored(restored: Boolean) {
        state.restored = restored
    }

    override fun isRestoring(): Boolean = state.restoring

    override fun setRestoring(restoring: Boolean) {
        state.restoring = restoring
    }

    override fun setQueueRestoreReady(ready: Boolean) {
        state.queueRestoreReady = ready
    }

    override fun currentSession(): SessionState = state.current

    override fun composerSession(): SessionState = state.composer

    override fun setCurrentKey(key: String) {
        state.currentKey = key
    }

    override fun setNextBot(profile: String?) {
        state.nextBot = profile
    }

    override fun turnExecution(): TurnExecutionCoordinator = state.turnExecution

    override fun sessions(): Map<String, SessionState> = state.sessions

    override fun newChatFor(
        profile: String?,
        bindInitial: Boolean,
    ): SessionState = state.newChatFor(profile, bindInitial = bindInitial)

    override fun restoreSubmission(
        requestId: String,
        profile: String?,
    ): SessionState = state.restoreSubmission(requestId, profile)

    override fun restoreSavedSession(
        item: SavedSession,
        deferUnmovedMerge: Boolean,
    ): SessionState = state.restoreSavedSession(item, deferUnmovedMerge = deferUnmovedMerge)

    override fun checkedReceiptEditor(
        session: SessionState,
        unavailable: (SessionState) -> Boolean,
    ): SessionState? = state.checkedReceiptEditor(session, unavailable)

    override fun returnUnsubmittedExisting(
        session: SessionState,
        unavailable: (SessionState) -> Boolean,
    ): Boolean = state.returnUnsubmittedExisting(session, unavailable)

    override fun returnUnsubmittedNewSession(
        session: SessionState,
        submissionId: String,
        queue: ComposerQueue,
        draft: String,
        files: List<ComposerAttachment>,
        notice: String,
        unsentTurn: QueuedPrompt,
        unsentFromQueue: Boolean,
    ): Boolean =
        state.returnUnsubmittedNewSession(
            session,
            submissionId,
            queue,
            draft,
            files,
            notice,
            prefs,
            unsentTurn = unsentTurn,
            unsentFromQueue = unsentFromQueue,
        )

    override fun stageInterruptedDraft(
        editor: SessionState,
        draft: PendingDraft?,
        row: SavedSession,
        edits: List<QueuedPrompt>,
        editorSlot: String,
    ): Boolean {
        val profile = row.botProfile ?: return false
        val checkpoint = row.displacedCheckpoint() ?: return false
        val store = state.drafts ?: return false
        if (editor.sessionId != row.sid || editor.boundDraftSlot(store, profile) != editorSlot) return false
        if (checkpoint in state.returnedDrafts.returningCheckpoints()) return true
        state.returnedDrafts.stage(
            editor,
            checkpoint.key,
            NewChatDraft(edits.foldRight(editor.queue) { item, queue -> queue.holdForReview(item) }, editor.input, editor.draftAttachments),
            if (edits.size > 1) "两份内容不同，已分别放回待发列表" else "上次发送中断，原稿已保留，请核对后再发",
            expected = draft,
            checkpoint = checkpoint,
        )
        return true
    }

    override fun warnReturnedDrafts() {
        warnReturnedDraft()
    }
}

/** 冷启动恢复所需的权限、分叉边界、路由与群组房间草稿查询。 */
internal interface ColdStartAccessAndRooms {
    fun prepareSavedRoom(draftKey: String): (() -> String)?

    fun hasRoomForDraft(draftKey: String): Boolean

    fun isPhysicalSessionDenied(
        profile: String?,
        sessionId: String?,
    ): Boolean

    fun isSessionDenied(session: SessionState): Boolean

    fun awaitingVerification(session: SessionState): Boolean = false

    fun crossesForkBoundary(session: SessionState): Boolean

    fun canDisplayProfile(profile: String?): Boolean

    fun canChat(profile: String?): Boolean

    fun nextRoute(): String?
}

/** 冷启动恢复所需的阅读位置、子代理监听、桌面投递挂起与原生恢复副作用。 */
internal interface ColdStartSideEffects {
    fun hydrateReadingPosition(
        session: SessionState,
        touch: Boolean,
    )

    fun touchReadingPosition(session: SessionState)

    fun watchSubagents(session: SessionState)

    fun holdDesktopDelivery(session: SessionState)

    suspend fun startNativeRestoring(
        session: SessionState,
        text: String,
        key: String,
    ): Boolean
}

/**
 * 冷启动恢复协调器：拥有待恢复回合、冷启动单次恢复与历史重试。
 * 只持有显式不可变参数、最小状态宿主与按职责分组的协作者接口，
 * 不持有 Compose、`Activity`、`ChatState`、`HostedGroups` 或 `SprintWorkspaceController`。
 */
internal class ColdStartRestoreCoordinator(
    private val prefs: SharedPreferences,
    private val accountKey: String,
    private val scope: CoroutineScope,
    private val persistence: WorkspacePersistenceCoordinator,
    private val historyLoader: SessionHistoryLoader,
    private val observationCoordinator: SessionObservationCoordinator,
    private val sessionHost: ColdStartSessionHost,
    private val recovery: ColdStartRecoveryActions,
    private val access: ColdStartAccessAndRooms,
    private val effects: ColdStartSideEffects,
) {
    private val deferredDraftSlots = mutableSetOf<Triple<String?, String?, String>>()

    private fun SessionState.draftOwner() = Triple(botProfile, sessionId, composerSlot)

    private fun SessionState.blocksHeldEdit() = placeholderSid || forkQuarantined || archivedKnown || desktopUnconfirmed

    private fun SessionState.waitsForChat() = previewUnavailable || !access.canChat(botProfile)

    fun hasDeferredDraft(s: SessionState): Boolean =
        s.draftOwner() in deferredDraftSlots && !s.blocksHeldEdit() && !s.waitsForChat() && !access.crossesForkBoundary(s)

    fun restorePending(s: SessionState) {
        if (access.awaitingVerification(s)) return
        if (s.holdPendingIfDenied(access.isSessionDenied(s), sessionHost.turnExecution())) return
        if (hasDeferredDraft(s) && checkedDraftEditor(s) === s) {
            // Re-read only after access returns. The user may have changed the account or removed the conversation.
            val index = readSavedSessionIndex(prefs)
            val owner =
                index.entries.firstOrNull {
                    it.localSlot == s.composerSlot && it.sid == s.sessionId && it.botProfile == s.botProfile && !it.localArchive
                }
            deferredDraftSlots.remove(s.draftOwner())
            if (owner != null) {
                restoreDisplacedDrafts(index, listOf(owner to s), persistence.loadDrafts().filter { it.hasSubmissionSlot })
            }
        }
        if (restoreInterruptedDraft(s)) return
        val pending = s.nativePending
        if (pending != null &&
            !pending.hasSubmissionRisk &&
            s.live == null &&
            (s.pendingText.isNotBlank() || pending.attachments.isNotEmpty() || pending.uploads.damaged)
        ) {
            // The submit checkpoint is committed before the wire call. Anything earlier, including
            // partial uploads, belongs to the editor. Re-opening the app never authorizes a new send.
            val original = s.pendingText
            val key = s.lastCreateKey
            if (s.sessionId == null) {
                recovery.returnUnsubmittedNewSession(
                    s,
                    key,
                    s.queue.copy(firstTurn = pending.firstTurn),
                    s.input,
                    s.draftAttachments,
                    "上次发送中断，原稿已保留，请核对后再发",
                    QueuedPrompt(
                        key,
                        original,
                        pending.returnedAttachments(),
                        pending.references,
                        reply = pending.reply,
                        firstTurn = pending.firstTurn,
                        separateDraft = pending.separateDraft,
                    ),
                    pending.fromQueue,
                )
            } else {
                val returned = recovery.returnUnsubmittedExisting(s) { access.isSessionDenied(it) || access.crossesForkBoundary(it) }
                if (returned && !persistence.persist(sync = true)) recovery.warnReturnedDrafts()
            }
            return
        }
        if (s.forkQuarantined || access.crossesForkBoundary(s)) return
        if (pending?.plainDesktop == true && pending.maybeAccepted && s.live == null) {
            effects.holdDesktopDelivery(s)
            return
        }
        if (s.observedNative != null && pending == null && s.botProfile != null && !s.placeholderSid) {
            // Read-only receipt check clears stale checkpoints without calling session.resume.
            historyLoader.requestSessionHistory(s)
            val bot = s.botProfile!!
            val auth = sessionHost.authGeneration()
            scope.launch {
                observationCoordinator.reconcileObservedCheckpoint(s, bot, auth) {
                    sessionHost.isLogged() &&
                        sessionHost.authGeneration() == auth &&
                        sessionHost.sessions()[s.key] === s &&
                        !access.isSessionDenied(s)
                }
            }
        } else if (pending == null || s.botProfile == null || s.placeholderSid) {
            if (s.live != null || (s.pendingText.isBlank() && pending?.attachments.isNullOrEmpty())) return
            val original = s.pendingText
            val key = s.lastCreateKey
            val notice = "旧发送结果待核对，原稿已保留"
            if (s.sessionId == null) {
                recovery.returnUnsubmittedNewSession(
                    s,
                    key,
                    s.queue,
                    s.input,
                    s.draftAttachments,
                    notice,
                    QueuedPrompt(
                        key,
                        original,
                        pending?.attachments.orEmpty(),
                        pending?.references,
                        reply = pending?.reply,
                        firstTurn = pending?.firstTurn,
                        separateDraft = pending?.separateDraft == true,
                    ),
                    pending?.fromQueue == true,
                )
                return
            }
            val editor = recovery.checkedReceiptEditor(s) { access.isSessionDenied(it) || access.crossesForkBoundary(it) } ?: return
            val keep =
                recoverDesktopDraft(
                    pending ?: NativeCheckpoint(),
                    key,
                    original,
                    editor.queue,
                    editor.input,
                    editor.draftAttachments,
                )
            s.pendingText = ""
            s.lastCreateKey = ""
            s.nativePending = null
            if (persistence.persist(sync = true) { editor.writeComposerCheckpoint(it, keep.queue, keep.draft, keep.files) }) {
                editor.setSavedComposer(keep.queue, keep.draft, keep.files)
                editor.feedback.report(SessionIssue.Sending, notice, key)
            } else {
                s.pendingText = original
                s.lastCreateKey = key
                s.nativePending = pending
            }
        } else {
            scope.launch(start = CoroutineStart.UNDISPATCHED) { effects.startNativeRestoring(s, s.pendingText, s.lastCreateKey) }
        }
    }

    // Recheck the disk owner after reauthorization as well as at launch. A request ID alone
    // is insufficient to consume another editor's copy, even for the same conversation.
    private fun restoreInterruptedDraft(session: SessionState): Boolean {
        val key = session.lastCreateKey
        val sid = session.sessionId
        if (key.isBlank() ||
            sid.isNullOrBlank() ||
            session.placeholderSid ||
            session.live != null ||
            !prefs.contains(KEY_DRAFT)
        ) {
            return false
        }
        val draft =
            persistence.loadDrafts().singleOrNull {
                it.hasSubmissionSlot && it.createKey == key && it.botProfile == session.botProfile
            } ?: return false
        val index = readSavedSessionIndex(prefs)
        if (index.unplacedEdits.any { it.ownsRetainedDraft(draft) }) {
            return session.nativePending?.hasSubmissionRisk != true && session.observedNative == null
        }
        val owners = index.entries.filter { it.ownsSubmission(draft) } + index.displacedDrafts.filter { it.ownsRetainedDraft(draft) }
        if (owners.isEmpty() || draftAlreadySaved(draft, owners)) return false
        val checkingReceipt = session.nativePending?.hasSubmissionRisk == true || session.observedNative != null
        if (owners.none {
                it.sid == sid &&
                    it.pendingText.orEmpty() == session.pendingText &&
                    it.nativePending == session.nativePending &&
                    it.observedNative == session.observedNative
            }
        ) {
            return !checkingReceipt
        }
        val editor = checkedDraftEditor(session) ?: return !checkingReceipt
        if (checkingReceipt) {
            // A receipt may still arrive. Never rewrite it with the text from a local edit.
            editor.reportUnmergedDraft()
            return false
        }
        val row = owners.singleOrNull()
        if (row == null) {
            editor.feedback.report(SessionIssue.DraftStore, "多条发送记录对应同一份原稿，已保留在本机", "interrupted")
            return true
        }
        val edits = row.editsForReview(draft)
        if (edits.isEmpty()) {
            editor.feedback.report(SessionIssue.DraftStore, "原稿暂时无法合并，已保留在本机", "interrupted")
            return true
        }
        if (!recovery.stageInterruptedDraft(editor, draft, row, edits)) {
            editor.feedback.report(SessionIssue.DraftStore, "原稿暂时无法放回待发列表，已保留在本机", "interrupted")
            return true
        }
        session.pendingText = ""
        session.lastCreateKey = ""
        session.nativePending = null
        if (!persistence.persist(sync = true)) recovery.warnReturnedDrafts()
        return true
    }

    private fun checkedDraftEditor(session: SessionState): SessionState? {
        fun unavailable(item: SessionState) =
            sessionHost.sessions()[item.key] !== item ||
                item.placeholderSid ||
                item.waitsForChat() ||
                item.forkQuarantined ||
                item.archivedKnown ||
                item.desktopUnconfirmed ||
                item.botProfile.isNullOrBlank() ||
                access.awaitingVerification(item) ||
                !access.canDisplayProfile(item.botProfile) ||
                access.isSessionDenied(item) ||
                access.crossesForkBoundary(item)

        if (unavailable(session)) return null
        return recovery.checkedReceiptEditor(session, ::unavailable)
    }

    private fun SessionState.reportUnmergedDraft() {
        feedback.report(SessionIssue.DraftStore, "还有一份原稿未合并，已保存在本机", "unmerged")
    }

    /** Restore only to the original editor. The other request keeps its own receipt and its own text. */
    private fun restoreDisplacedDrafts(
        index: SavedSessionIndexSnapshot,
        targets: List<Pair<SavedSession, SessionState>>,
        drafts: List<PendingDraft>,
    ) {
        val editsToRestore = index.retainedEdits
        if (editsToRestore.isEmpty()) return
        val bySlot = targets.groupBy { it.first.localSlot }
        val moved = index.unplacedEdits.toSet()
        var staged = false
        for (row in editsToRestore) {
            if (row.forkQuarantined || row.archived || row.desktopUnconfirmed) continue
            // A saved marker can still point at the pending slot after its editor moved.
            // Keep the old checkpoint for retirement, but follow only one exact physical owner.
            val slot =
                if (row in moved) {
                    val owners = index.entries.filter { !it.localArchive && it.botProfile == row.botProfile && it.sid == row.sid }
                    val current = owners.map { it.localSlot }.distinct().singleOrNull()
                    if (current == null) {
                        targets
                            .filter { (item, _) -> item in owners }
                            .mapNotNull { (_, session) -> checkedDraftEditor(session) }
                            .distinct()
                            .forEach { it.reportUnmergedDraft() }
                        continue
                    }
                    current
                } else {
                    row.localSlot
                }
            val matching =
                bySlot[slot]
                    .orEmpty()
                    .map { it.second }
                    .filter { it.sessionId == row.sid && it.botProfile == row.botProfile && !it.blocksHeldEdit() }
            val editor =
                matching
                    .filterNot { it.waitsForChat() }
                    .mapNotNull { checkedDraftEditor(it)?.takeIf { owner -> owner.composerSlot == slot } }
                    .distinct()
                    .singleOrNull()
            if (editor == null) {
                // Keep the target while preview or chat access is unavailable, but do not retry until it returns.
                for (candidate in matching) {
                    if (candidate.composerSlot == slot &&
                        sessionHost.sessions()[candidate.key] === candidate &&
                        (
                            candidate.waitsForChat() ||
                                access.awaitingVerification(candidate) ||
                                access.isSessionDenied(candidate) ||
                                !access.canDisplayProfile(row.botProfile)
                        )
                    ) {
                        deferredDraftSlots.add(candidate.draftOwner())
                    }
                }
                continue
            }
            val matches = drafts.filter { row.ownsRetainedDraft(it) }
            val draft = matches.singleOrNull()
            if (matches.size > 1 ||
                (draft != null && index.entries.any { it.ownsSubmission(draft) }) ||
                (draft != null && editsToRestore.count { it.ownsRetainedDraft(draft) } != 1)
            ) {
                editor.reportUnmergedDraft()
                continue
            }
            val edits =
                if (draft != null) {
                    row.editsForReview(draft)
                } else {
                    val text = row.pendingText?.takeIf(String::isNotEmpty) ?: continue
                    listOf(QueuedPrompt(Api.newIdempotencyKey(), text, emptyList(), draftOnly = true, separateDraft = true))
                }
            if (edits.isEmpty() || !recovery.stageInterruptedDraft(editor, draft, row, edits, slot)) {
                editor.reportUnmergedDraft()
            } else {
                staged = true
            }
        }
        if (staged && !persistence.persist(sync = true)) recovery.warnReturnedDrafts()
    }

    /** 恢复本账号的本地记录。只有绑定了 Bot 的原生提交可以重新查询。 */
    fun restoreOnce(): Job? {
        if (sessionHost.isRestored() || sessionHost.isRestoring()) return null
        sessionHost.setRestoring(true)
        val startGen = sessionHost.authGeneration()
        var launchedJob: Job? = null
        try {
            val index = readSavedSessionIndex(prefs)
            val saved = index.entries
            val curSid = prefs.readStringOrQuarantine(KEY_CURRENT, null)?.takeIf { it.isNotBlank() }
            val savedRoom = prefs.readStringOrQuarantine("mo_current_room:$accountKey", null)?.let(access::prepareSavedRoom)
            val savedEditor = prefs.readStringOrQuarantine("mo_current_editor:$accountKey", null)

            fun restoreDestination() {
                if (savedRoom != null) {
                    sessionHost.setCurrentKey(savedRoom())
                } else if (savedEditor != null) {
                    recovery.newChatFor(
                        savedEditor.sessionProfile() ?: sessionHost.composerSession().botProfile,
                        !access.hasRoomForDraft(sessionHost.composerSession().composerSlot),
                    )
                    sessionHost.setNextBot(access.nextRoute())
                }
            }
            if (saved.isEmpty()) {
                sessionHost.setRestoring(false)
                sessionHost.setRestored(true)
                // 建会话期间退出时，分别恢复每条提交的草稿和协议检查点。
                // 没有提交编号的历史编辑由原账号新建页单独取回，不能绑定到当前会话。
                val drafts = persistence.loadDrafts()
                val sendDrafts = drafts.filter { it.hasSubmissionSlot }
                sendDrafts.forEach { draft ->
                    val s = recovery.restoreSubmission(draft.createKey, draft.botProfile)
                    s.pendingText = draft.text
                    s.lastCreateKey = draft.createKey
                    s.updatedAt = draft.updatedAt.takeIf { it > 0L } ?: System.currentTimeMillis()
                    if (draft.native) s.nativePending = draft.recoveryCheckpoint()
                    restorePending(s)
                }
                restoreDestination()
                sessionHost.setQueueRestoreReady(true)
                return null
            }
            // 先按最近活动排序把所有会话建出来（避免拉历史期间列表还缺项），再并行补内容
            val targets = ArrayList<Pair<SavedSession, SessionState>>(saved.size)
            val seen = Collections.newSetFromMap(IdentityHashMap<SessionState, Boolean>(saved.size))
            val restoredBySlot = LinkedHashMap<String, SessionState>(saved.size)
            val pendingTaskGroups = pendingTaskRestoreGroups(saved)
            var collisionQuarantined = false
            val quarantinedByKey = HashMap<String, Boolean>(sessionHost.sessions().size + saved.size)
            sessionHost.sessions().forEach { (k, v) -> quarantinedByKey[k] = v.forkQuarantined }
            saved.sortedByDescending { it.updatedAt }.forEach { item ->
                val s =
                    recovery.restoreSavedSession(
                        item,
                        Triple(item.botProfile, item.sid, item.localArchive) in pendingTaskGroups,
                    )
                restoredBySlot.putIfAbsent(item.localSlot, s)
                val prevQuarantined = quarantinedByKey[s.key] == true
                if (quarantinedByKey[s.key] == false && s.forkQuarantined) collisionQuarantined = true
                if (!seen.add(s)) {
                    val mergedChanged = mergeColdStartCollisionPolicy(s, item, accountKey, prevQuarantined = prevQuarantined)
                    val deniedCollision =
                        access.isPhysicalSessionDenied(item.botProfile, item.sid) ||
                            access.isPhysicalSessionDenied(item.botProfile, item.historySid) ||
                            access.isPhysicalSessionDenied(item.botProfile, item.confirmedSid)
                    val heldDenied = s.holdPendingIfDenied(deniedCollision, sessionHost.turnExecution())
                    quarantinedByKey[s.key] = s.forkQuarantined
                    if (mergedChanged || (!prevQuarantined && s.forkQuarantined) || heldDenied) {
                        collisionQuarantined = true
                    }
                    return@forEach
                }
                if (!item.title.isNullOrBlank()) s.title = item.title
                if (item.updatedAt > 0L) s.updatedAt = item.updatedAt
                if (s.confirmedRealSid == null) s.confirmedRealSid = item.confirmedSid
                if (s.storedSessionId == null) s.storedSessionId = item.historySid
                val promoteLocalArchive =
                    item.localArchive &&
                        item.nativePending == null &&
                        item.observedNative == null &&
                        item.firstPhoneInput == null &&
                        s.live == null &&
                        s.nativePending == null &&
                        s.observedNative == null &&
                        s.firstPhoneInput == null
                if (promoteLocalArchive) {
                    s.placeholderSid = true
                    s.writePolicy = SessionWritePolicy.ReadOnly(ReadOnlyReason.LocalArchiveOnly)
                    s.historyError = "此旧任务已保存在本机，无法核对发送结果"
                } else {
                    if (!item.forkQuarantined && !s.forkQuarantined) effects.hydrateReadingPosition(s, false)
                }
                if (item.desktopUnconfirmed) {
                    if (s.queue.entries.isNotEmpty() && !s.queue.paused) s.saveComposer(s.queue.copy(paused = true))
                    s.desktopUnconfirmed = true
                    s.feedback.report(SessionIssue.Receipt, DESKTOP_DELIVERY_NOTICE, "desktop")
                }
                if (item.directoryLegacy) s.directoryLegacy = true
                if (item.forkQuarantined) s.forkQuarantined = true
                if (item.archived) s.archivedKnown = true
                val prevPendingUnverified = s.writePolicy == SessionWritePolicy.PendingSourceVerification
                val itemUnknownSource =
                    !isVerifiedDirectSource(item.sourceChannel) && !isExternalChannelSource(item.sourceChannel)
                val deterministicExternal = pickDeterministicExternalSource(s.sourceChannel, item.sourceChannel)
                if (deterministicExternal != null) {
                    s.sourceChannel = deterministicExternal
                } else if (item.sourceUnverified || itemUnknownSource) {
                    s.sourceChannel = null
                } else if (s.sourceChannel.isNullOrBlank()) {
                    s.sourceChannel = item.sourceChannel?.trim()
                }
                if (item.legacyUnattachable) s.attachmentState = AttachmentState.Unattachable
                val localArchiveBlocks =
                    s.placeholderSid ||
                        (
                            s.writePolicy == SessionWritePolicy.ReadOnly(ReadOnlyReason.LocalArchiveOnly) &&
                                !(item.localArchive && !promoteLocalArchive)
                        )
                s.writePolicy =
                    when {
                        localArchiveBlocks -> SessionWritePolicy.ReadOnly(ReadOnlyReason.LocalArchiveOnly)
                        (s.botProfile.isNullOrBlank() && s.sessionId != null) ||
                            s.writePolicy == SessionWritePolicy.ReadOnly(ReadOnlyReason.ProfileMissing) ->
                            SessionWritePolicy.ReadOnly(ReadOnlyReason.ProfileMissing)
                        s.attachmentState == AttachmentState.Unattachable ||
                            item.legacyUnattachable ||
                            s.writePolicy == SessionWritePolicy.ReadOnly(ReadOnlyReason.LegacyUnattachable) ->
                            SessionWritePolicy.ReadOnly(ReadOnlyReason.LegacyUnattachable)
                        s.forkQuarantined -> SessionWritePolicy.PendingSourceVerification
                        s.archivedKnown || s.writePolicy == SessionWritePolicy.ReadOnly(ReadOnlyReason.Archived) ->
                            SessionWritePolicy.ReadOnly(ReadOnlyReason.Archived)
                        isExternalChannelSource(s.sourceChannel) ->
                            SessionWritePolicy.ReadOnly(ReadOnlyReason.ExternalChannel, externalChannelDisplayLabel(s.sourceChannel))
                        item.localArchive || item.sourceUnverified || prevPendingUnverified ->
                            SessionWritePolicy.PendingSourceVerification
                        isVerifiedDirectSource(s.sourceChannel) -> SessionWritePolicy.Writable
                        else -> SessionWritePolicy.PendingSourceVerification
                    }
                val deniedOnColdStart =
                    access.isPhysicalSessionDenied(item.botProfile, item.sid) ||
                        access.isPhysicalSessionDenied(item.botProfile, item.historySid) ||
                        access.isPhysicalSessionDenied(item.botProfile, item.confirmedSid)
                if (s.live == null && s.nativePending == null) {
                    s.lastCreateKey = item.createKey.orEmpty()
                    s.pendingText = item.pendingText.orEmpty()
                    s.nativePending = item.nativePending
                    s.firstPhoneInput =
                        item.firstPhoneInput?.takeIf {
                            it.belongsTo(accountKey, item.botProfile, item.sid) && item.nativePending?.admissionId.isNullOrBlank()
                        }
                }
                if (!s.holdPendingIfDenied(deniedOnColdStart, sessionHost.turnExecution())) {
                    if (s.live == null && s.nativePending == null) s.observedNative = item.observedNative
                    if (s.retainedSubagents.isEmpty()) {
                        item.subagents?.let {
                            s.retainedSubagents = it.turns
                            s.subagentCursor = it.cursor
                        }
                    }
                    if (!item.forkQuarantined && !s.forkQuarantined) effects.watchSubagents(s)
                }
                // Pause before queueRestoreReady, regardless of how early a history read finishes.
                if (access.awaitingVerification(s)) s.pauseLocalDispatch()
                quarantinedByKey[s.key] = s.forkQuarantined
                targets.add(item to s)
            }
            if (collisionQuarantined) persistence.persist(sync = true)
            // 建会话窗口留下的草稿（还没有 sid，不在会话列表里）：每条在飞的发送单独建一个会话壳，
            val drafts = persistence.loadDrafts()
            val sendDrafts = drafts.filter { it.hasSubmissionSlot }
            val draftSessions = ArrayList<SessionState>()
            restoreDisplacedDrafts(index, targets, sendDrafts)
            val retained = index.retainedEdits
            sendDrafts.forEach { draft ->
                if (retained.any { it.ownsRetainedDraft(draft) }) return@forEach
                val owners = saved.filter { it.ownsSubmission(draft) }
                val shadowed = owners.firstNotNullOfOrNull { it.shadowedDraftEditor(targets) }
                if (shadowed != null) {
                    checkedDraftEditor(shadowed)?.reportUnmergedDraft()
                    return@forEach
                }
                if (draftAlreadySaved(draft, owners)) {
                    persistence.clearDraft(draft.slot, expected = draft)
                } else if (owners.isEmpty() && !draftAlreadyShown(draft, sessionHost.sessions().values)) {
                    val s = recovery.restoreSubmission(draft.createKey, draft.botProfile)
                    s.pendingText = draft.text
                    s.lastCreateKey = draft.createKey
                    s.updatedAt = draft.updatedAt.takeIf { it > 0L } ?: System.currentTimeMillis()
                    if (draft.native) s.nativePending = draft.recoveryCheckpoint()
                    draftSessions.add(s)
                }
            }
            // 当前会话指针：上次显示的那个，找不到就取最近活动的；草稿更新则显示草稿
            val curSession = resolveRestoredCurrentSession(targets, restoredBySlot, curSid)
            val latestDraft = draftSessions.maxByOrNull { it.updatedAt }
            val activeComposer = sessionHost.composerSession()
            val hasComposerDraft = activeComposer.hasComposerDraft
            sessionHost.setCurrentKey(
                if (latestDraft != null && latestDraft.updatedAt > curSession.updatedAt) {
                    latestDraft.key
                } else if (curSid == null && hasComposerDraft) {
                    activeComposer.key
                } else {
                    curSession.key
                },
            )
            effects.touchReadingPosition(sessionHost.currentSession())

            restoreDestination()
            val gen = sessionHost.authGeneration()
            // A slow history page must not hold up prompts or replay of an already admitted turn.
            targets.forEach { (_, session) ->
                if (!access.isSessionDenied(session)) restorePending(session)
            }
            draftSessions.forEach(::restorePending)
            sessionHost.setQueueRestoreReady(true)
            val job =
                scope.launch {
                    var completedNormally = false
                    try {
                        var allOk = true
                        coroutineScope {
                            // 长期未打开的会话只恢复标识和草稿，正文交给前台预取；已拒权的物理会话在入队前过滤。
                            targets.forEach { (item, s) ->
                                if (access.isSessionDenied(s) ||
                                    s.forkQuarantined ||
                                    s.permanentReadOnlyPolicy() != null ||
                                    historyLoader.crossesForkBoundary(s)
                                ) {
                                    return@forEach
                                }
                                if (s !== sessionHost.currentSession() &&
                                    !item.running &&
                                    item.createKey.isNullOrBlank() &&
                                    item.nativePending == null &&
                                    item.observedNative == null
                                ) {
                                    return@forEach
                                }
                                launch history@{
                                    if (s.botProfile == null ||
                                        s.placeholderSid ||
                                        s.permanentReadOnlyPolicy() != null ||
                                        s.forkQuarantined ||
                                        historyLoader.crossesForkBoundary(s) ||
                                        access.isSessionDenied(s) ||
                                        !historyLoader.isProfileAllowed(s.botProfile)
                                    ) {
                                        return@history
                                    }
                                    val historySid = s.historySessionId ?: return@history
                                    val epoch = s.historyEpoch
                                    val request = s.historyRequestToken
                                    val version = historyLoader.fingerprint(profileSessionKey(s.botProfile, historySid))
                                    val res = historyLoader.transcripts.load(version)
                                    if (gen != sessionHost.authGeneration() ||
                                        sessionHost.sessions()[s.key] !== s ||
                                        s.historyEpoch != epoch ||
                                        s.historyRequestToken != request ||
                                        access.isSessionDenied(s) ||
                                        s.historySessionId != historySid
                                    ) {
                                        return@history
                                    }
                                    if (historyLoader.fingerprint(profileSessionKey(s.botProfile, historySid)) != version) {
                                        historyLoader.requestSessionHistory(s)
                                        return@history
                                    }
                                    val page = res as? SessionMessagesOutcome.Success
                                    val history = page?.messages
                                    if (history == null) {
                                        // 401 已经由 fetchHistory 统一送回登录页，不再叠一条历史错误。
                                        // 但必须把 allOk 置 false：否则尾部会把 handle401 设的
                                        // restored=false 又盖回 true，重登后 restoreOnce 直接早退（P0-1）。
                                        if (res is SessionMessagesOutcome.Unauthorized) {
                                            allOk = false
                                            return@history
                                        }
                                        val failure = res as? SessionMessagesOutcome.Failure
                                        val code = failure?.httpCode ?: 0
                                        allOk = false
                                        if (sessionHost.sessions()[s.key] === s &&
                                            gen == sessionHost.authGeneration() &&
                                            s.historySessionId == historySid
                                        ) {
                                            s.historyError = historyErrorMessage(code, failure?.message)
                                        }
                                        return@history
                                    }
                                    withContext(Dispatchers.Main) {
                                        if (sessionHost.sessions()[s.key] !== s || access.isSessionDenied(s)) return@withContext
                                        // 不再按“已有内容”整段跳过：恢复期间用户可能已经发了新消息，
                                        // 历史要合并进来，否则这条会话本次进程内永远看不到旧消息（P2-4）
                                        if (s.historySessionId != historySid ||
                                            gen != sessionHost.authGeneration() ||
                                            s.historyEpoch != epoch ||
                                            s.historyRequestToken != request
                                        ) {
                                            return@withContext
                                        }
                                        val newlyConfirmed = s.confirmedRealSid == null
                                        historyLoader.applyHistory(s, version, HistoryPage(history, page.hasMore))
                                        if (newlyConfirmed && s.confirmedRealSid != null) persistence.persist()
                                    }
                                }
                            }
                        }
                        withContext(Dispatchers.Main) {
                            // 登录代际变了（期间发生过 401）：这次 restore 的所有结果作废，
                            // 绝不能把 handle401 设的 restored=false 再盖回 true（P0-1）。
                            if (gen != sessionHost.authGeneration()) return@withContext
                            sessionHost.setRestoring(false)
                            if (restoreSucceeded(allOk, sessionHost.isLogged())) sessionHost.setRestored(true)
                            persistence.persist()
                            completedNormally = true
                        }
                    } finally {
                        if (!completedNormally && gen == sessionHost.authGeneration()) {
                            sessionHost.setRestoring(false)
                        }
                    }
                }
            launchedJob = job
            return job
        } finally {
            if (launchedJob == null && startGen == sessionHost.authGeneration()) {
                sessionHost.setRestoring(false)
            }
        }
    }

    /**
     * 重拉历史（下拉刷新 / 错误块的重试入口，P1-2）。
     * 成功后清错误；失败刷新错误文案。没有 sid 的纯草稿不走这里（交给重发入口建会话）。
     */
    fun retryHistory(s: SessionState) {
        if (access.awaitingVerification(s)) return
        if (!access.canDisplayProfile(s.botProfile)) {
            clearRevokedProfileHistory(
                listOf(s),
                coordinator = sessionHost.turnExecution(),
                canDisplayProfile = access::canDisplayProfile,
            )
            return
        }
        historyLoader.requestSessionHistory(s, force = true, manual = true)
    }
}
