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

/**
 * 冷启动恢复协调器：拥有待恢复回合、冷启动单次恢复与历史重试。
 * 只持有显式不可变参数、最小状态读写与动作回调，不持有 Compose、`Activity`、`ChatState`、`HostedGroups` 或 `SprintWorkspaceController`。
 */
internal class ColdStartRestoreCoordinator(
    private val prefs: SharedPreferences,
    private val accountKey: String,
    private val scope: CoroutineScope,
    private val persistence: WorkspacePersistenceCoordinator,
    private val historyLoader: SessionHistoryLoader,
    private val observationCoordinator: SessionObservationCoordinator,
    private val isLogged: () -> Boolean,
    private val authGeneration: () -> Int,
    private val isRestored: () -> Boolean,
    private val setRestored: (Boolean) -> Unit,
    private val isRestoring: () -> Boolean,
    private val setRestoring: (Boolean) -> Unit,
    private val setQueueRestoreReady: (Boolean) -> Unit,
    private val currentSession: () -> SessionState,
    private val composerSession: () -> SessionState,
    private val setCurrentKey: (String) -> Unit,
    private val setNextBot: (String?) -> Unit,
    private val sessions: () -> Map<String, SessionState>,
    private val newChatFor: (profile: String?, bindInitial: Boolean) -> SessionState,
    private val restoreSubmission: (requestId: String, profile: String?) -> SessionState,
    private val restoreSavedSession: (item: SavedSession, deferUnmovedMerge: Boolean) -> SessionState,
    private val checkedReceiptEditor: (session: SessionState, unavailable: (SessionState) -> Boolean) -> SessionState?,
    private val returnUnsubmittedExisting: (session: SessionState, unavailable: (SessionState) -> Boolean) -> Boolean,
    private val returnUnsubmittedNewSession: (
        session: SessionState,
        submissionId: String,
        queue: ComposerQueue,
        draft: String,
        files: List<ComposerAttachment>,
        notice: String,
        unsentTurn: QueuedPrompt,
        unsentFromQueue: Boolean,
    ) -> Boolean,
    private val warnReturnedDrafts: () -> Unit,
    private val prepareSavedRoom: (draftKey: String) -> (() -> String)?,
    private val hasRoomForDraft: (draftKey: String) -> Boolean,
    private val isPhysicalSessionDenied: (profile: String?, sessionId: String?) -> Boolean,
    private val isSessionDenied: (SessionState) -> Boolean,
    private val crossesForkBoundary: (SessionState) -> Boolean,
    private val canDisplayProfile: (String?) -> Boolean,
    private val nextRoute: () -> String?,
    private val hydrateReadingPosition: (SessionState, Boolean) -> Unit,
    private val touchReadingPosition: (SessionState) -> Unit,
    private val watchSubagents: (SessionState) -> Unit,
    private val holdDesktopDelivery: (SessionState) -> Unit,
    private val startNativeRestoring: suspend (SessionState, String, String) -> Boolean,
) {
    fun restorePending(s: SessionState) {
        if (s.holdPendingIfDenied(isSessionDenied(s))) return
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
                returnUnsubmittedNewSession(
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
                        separateDraft = pending.separateDraft,
                    ),
                    pending.fromQueue,
                )
            } else {
                val returned = returnUnsubmittedExisting(s) { isSessionDenied(it) || crossesForkBoundary(it) }
                if (returned && !persistence.persist(sync = true)) warnReturnedDrafts()
            }
            return
        }
        if (s.forkQuarantined || crossesForkBoundary(s)) return
        if (pending?.plainDesktop == true && pending.maybeAccepted && s.live == null) {
            holdDesktopDelivery(s)
            return
        }
        if (s.observedNative != null && pending == null && s.botProfile != null && !s.placeholderSid) {
            // Read-only receipt check clears stale checkpoints without calling session.resume.
            historyLoader.requestSessionHistory(s)
            val bot = s.botProfile!!
            val auth = authGeneration()
            scope.launch {
                observationCoordinator.reconcileObservedCheckpoint(s, bot, auth) {
                    isLogged() && authGeneration() == auth && sessions()[s.key] === s && !isSessionDenied(s)
                }
            }
        } else if (pending == null || s.botProfile == null || s.placeholderSid) {
            if (s.live != null || (s.pendingText.isBlank() && pending?.attachments.isNullOrEmpty())) return
            val original = s.pendingText
            val key = s.lastCreateKey
            val notice = "旧发送结果待核对，原稿已保留"
            if (s.sessionId == null) {
                returnUnsubmittedNewSession(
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
                        separateDraft = pending?.separateDraft == true,
                    ),
                    pending?.fromQueue == true,
                )
                return
            }
            val editor = checkedReceiptEditor(s) { isSessionDenied(it) || crossesForkBoundary(it) } ?: return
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
            scope.launch(start = CoroutineStart.UNDISPATCHED) { startNativeRestoring(s, s.pendingText, s.lastCreateKey) }
        }
    }

    /** 恢复本账号的本地记录。只有绑定了 Bot 的原生提交可以重新查询。 */
    fun restoreOnce(): Job? {
        if (isRestored() || isRestoring()) return null
        setRestoring(true)
        val startGen = authGeneration()
        var launchedJob: Job? = null
        try {
            val saved = readSavedSessionIndex(prefs).entries
            val curSid = prefs.readStringOrQuarantine(KEY_CURRENT, null)?.takeIf { it.isNotBlank() }
            val savedRoom = prefs.readStringOrQuarantine("mo_current_room:$accountKey", null)?.let(prepareSavedRoom)
            val savedEditor = prefs.readStringOrQuarantine("mo_current_editor:$accountKey", null)

            fun restoreDestination() {
                if (savedRoom != null) {
                    setCurrentKey(savedRoom())
                } else if (savedEditor != null) {
                    newChatFor(
                        savedEditor.sessionProfile() ?: composerSession().botProfile,
                        !hasRoomForDraft(composerSession().composerSlot),
                    )
                    setNextBot(nextRoute())
                }
            }
            if (saved.isEmpty()) {
                setRestoring(false)
                setRestored(true)
                // 建会话期间退出时，分别恢复每条提交的草稿和协议检查点。
                // 没有提交编号的历史编辑由原账号新建页单独取回，不能绑定到当前会话。
                val drafts = persistence.loadDrafts()
                val sendDrafts = drafts.filter { it.createKey.isNotBlank() }
                sendDrafts.forEach { draft ->
                    val s = restoreSubmission(draft.createKey, draft.botProfile)
                    s.pendingText = draft.text
                    s.lastCreateKey = draft.createKey
                    s.updatedAt = draft.updatedAt.takeIf { it > 0L } ?: System.currentTimeMillis()
                    if (draft.native) {
                        s.nativePending =
                            NativeCheckpoint(
                                fromQueue = draft.fromQueue,
                                separateDraft = draft.separateDraft,
                                attachments = draft.attachments,
                                phonePrompt = draft.phonePrompt,
                                phonePromptFingerprint = draft.phonePromptFingerprint,
                                phonePromptFirst = draft.phonePromptFirst,
                                locationUse = draft.locationUse,
                                firstTurn = draft.firstTurn,
                            )
                    }
                    restorePending(s)
                }
                restoreDestination()
                setQueueRestoreReady(true)
                return null
            }
            // 先按最近活动排序把所有会话建出来（避免拉历史期间列表还缺项），再并行补内容
            val targets = ArrayList<Pair<SavedSession, SessionState>>(saved.size)
            val restoredBySlot = LinkedHashMap<String, SessionState>(saved.size)
            val pendingTaskGroups = pendingTaskRestoreGroups(saved)
            var collisionQuarantined = false
            val quarantinedByKey = HashMap<String, Boolean>(sessions().size + saved.size)
            sessions().forEach { (k, v) -> quarantinedByKey[k] = v.forkQuarantined }
            saved.sortedByDescending { it.updatedAt }.forEach { item ->
                val s =
                    restoreSavedSession(
                        item,
                        Triple(item.botProfile, item.sid, item.localArchive) in pendingTaskGroups,
                    )
                restoredBySlot.putIfAbsent(item.localSlot, s)
                val prevQuarantined = quarantinedByKey[s.key] == true
                if (quarantinedByKey[s.key] == false && s.forkQuarantined) collisionQuarantined = true
                if (targets.any { it.second === s }) {
                    val mergedChanged = mergeColdStartCollisionPolicy(s, item, accountKey, prevQuarantined = prevQuarantined)
                    val deniedCollision =
                        isPhysicalSessionDenied(item.botProfile, item.sid) ||
                            isPhysicalSessionDenied(item.botProfile, item.historySid) ||
                            isPhysicalSessionDenied(item.botProfile, item.confirmedSid)
                    val heldDenied = s.holdPendingIfDenied(deniedCollision)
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
                    if (!item.forkQuarantined && !s.forkQuarantined) hydrateReadingPosition(s, false)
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
                    isPhysicalSessionDenied(item.botProfile, item.sid) ||
                        isPhysicalSessionDenied(item.botProfile, item.historySid) ||
                        isPhysicalSessionDenied(item.botProfile, item.confirmedSid)
                if (s.live == null && s.nativePending == null) {
                    s.lastCreateKey = item.createKey.orEmpty()
                    s.pendingText = item.pendingText.orEmpty()
                    s.nativePending = item.nativePending
                    s.firstPhoneInput =
                        item.firstPhoneInput?.takeIf {
                            it.belongsTo(accountKey, item.botProfile, item.sid) && item.nativePending?.admissionId.isNullOrBlank()
                        }
                }
                if (!s.holdPendingIfDenied(deniedOnColdStart)) {
                    if (s.live == null && s.nativePending == null) s.observedNative = item.observedNative
                    if (s.retainedSubagents.isEmpty()) {
                        item.subagents?.let {
                            s.retainedSubagents = it.turns
                            s.subagentCursor = it.cursor
                        }
                    }
                    if (!item.forkQuarantined && !s.forkQuarantined) watchSubagents(s)
                }
                quarantinedByKey[s.key] = s.forkQuarantined
                targets.add(item to s)
            }
            if (collisionQuarantined) persistence.persist(sync = true)
            val restoredSaved = targets.map { it.first }
            // 建会话窗口留下的草稿（还没有 sid，不在会话列表里）：每条在飞的发送单独建一个会话壳，
            val drafts = persistence.loadDrafts()
            val sendDrafts = drafts.filter { it.createKey.isNotBlank() }
            val draftSessions = ArrayList<SessionState>()
            sendDrafts.forEach { draft ->
                if (!draftAlreadySaved(draft, restoredSaved) && !draftAlreadyShown(draft, sessions().values)) {
                    val s = restoreSubmission(draft.createKey, draft.botProfile)
                    s.pendingText = draft.text
                    s.lastCreateKey = draft.createKey
                    s.updatedAt = draft.updatedAt.takeIf { it > 0L } ?: System.currentTimeMillis()
                    if (draft.native) {
                        s.nativePending =
                            NativeCheckpoint(
                                fromQueue = draft.fromQueue,
                                separateDraft = draft.separateDraft,
                                attachments = draft.attachments,
                                phonePrompt = draft.phonePrompt,
                                phonePromptFingerprint = draft.phonePromptFingerprint,
                                phonePromptFirst = draft.phonePromptFirst,
                                locationUse = draft.locationUse,
                                firstTurn = draft.firstTurn,
                            )
                    }
                    draftSessions.add(s)
                }
            }
            // 已经恢复进某个会话条目（ck/pt 都在盘上）的槽位可以清了；
            // 仅存在于内存草稿会话时不能清 —— 那是它唯一的持久化副本。只清自己的槽位（P1-8）。
            sendDrafts.filter { draftAlreadySaved(it, restoredSaved) }.forEach { persistence.clearDraft(it.slot) }
            // 当前会话指针：上次显示的那个，找不到就取最近活动的；草稿更新则显示草稿
            val curSession = resolveRestoredCurrentSession(targets, restoredBySlot, curSid)
            val latestDraft = draftSessions.maxByOrNull { it.updatedAt }
            val activeComposer = composerSession()
            val hasComposerDraft = activeComposer.hasComposerDraft
            setCurrentKey(
                if (latestDraft != null && latestDraft.updatedAt > curSession.updatedAt) {
                    latestDraft.key
                } else if (curSid == null && hasComposerDraft) {
                    activeComposer.key
                } else {
                    curSession.key
                },
            )
            touchReadingPosition(currentSession())

            restoreDestination()
            val gen = authGeneration()
            // A slow history page must not hold up prompts or replay of an already admitted turn.
            targets.forEach { (_, session) ->
                if (!isSessionDenied(session)) restorePending(session)
            }
            draftSessions.forEach(::restorePending)
            setQueueRestoreReady(true)
            val job =
                scope.launch {
                    var completedNormally = false
                    try {
                        var allOk = true
                        coroutineScope {
                            // 长期未打开的会话只恢复标识和草稿，正文交给前台预取；已拒权的物理会话在入队前过滤。
                            targets.forEach { (item, s) ->
                                if (isSessionDenied(s) ||
                                    s.forkQuarantined ||
                                    s.permanentReadOnlyPolicy() != null ||
                                    historyLoader.crossesForkBoundary(s)
                                ) {
                                    return@forEach
                                }
                                if (s !== currentSession() &&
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
                                        isSessionDenied(s) ||
                                        !historyLoader.isProfileAllowed(s.botProfile)
                                    ) {
                                        return@history
                                    }
                                    val historySid = s.historySessionId ?: return@history
                                    val epoch = s.historyEpoch
                                    val request = s.historyRequestToken
                                    val version = historyLoader.fingerprint(profileSessionKey(s.botProfile, historySid))
                                    val res = historyLoader.transcripts.load(version)
                                    if (gen != authGeneration() ||
                                        sessions()[s.key] !== s ||
                                        s.historyEpoch != epoch ||
                                        s.historyRequestToken != request ||
                                        isSessionDenied(s) ||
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
                                        if (sessions()[s.key] === s && gen == authGeneration() && s.historySessionId == historySid) {
                                            s.historyError = historyErrorMessage(code, failure?.message)
                                        }
                                        return@history
                                    }
                                    withContext(Dispatchers.Main) {
                                        if (sessions()[s.key] !== s || isSessionDenied(s)) return@withContext
                                        // 不再按“已有内容”整段跳过：恢复期间用户可能已经发了新消息，
                                        // 历史要合并进来，否则这条会话本次进程内永远看不到旧消息（P2-4）
                                        if (s.historySessionId != historySid ||
                                            gen != authGeneration() ||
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
                            if (gen != authGeneration()) return@withContext
                            setRestoring(false)
                            if (restoreSucceeded(allOk, isLogged())) setRestored(true)
                            persistence.persist()
                            completedNormally = true
                        }
                    } finally {
                        if (!completedNormally && gen == authGeneration()) {
                            setRestoring(false)
                        }
                    }
                }
            launchedJob = job
            return job
        } finally {
            if (launchedJob == null && startGen == authGeneration()) {
                setRestoring(false)
            }
        }
    }

    /**
     * 重拉历史（下拉刷新 / 错误块的重试入口，P1-2）。
     * 成功后清错误；失败刷新错误文案。没有 sid 的纯草稿不走这里（交给重发入口建会话）。
     */
    fun retryHistory(s: SessionState) {
        if (!canDisplayProfile(s.botProfile)) {
            clearRevokedProfileHistory(listOf(s), canDisplayProfile)
            return
        }
        historyLoader.requestSessionHistory(s, force = true, manual = true)
    }
}
