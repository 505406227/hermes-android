package app.hermes.android

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/** 会话导航所需的路由、权限与分叉边界判定接口。 */
internal interface SessionNavigationAccess {
    fun nextRoute(): String?

    fun canStartChat(profile: String?): Boolean

    fun canDisplayProfile(profile: String?): Boolean

    fun canListSessions(profile: String?): Boolean

    fun isSessionDenied(session: SessionState): Boolean

    fun isPhysicalDenied(
        profile: String?,
        sessionId: String?,
    ): Boolean

    fun crossesForkBoundary(session: SessionState): Boolean
}

/** 会话导航所需的最小持久化与草稿隔离接口。 */
internal interface SessionNavigationPersistence {
    fun persist(): Boolean

    fun quarantineForkSession(session: SessionState)
}

/** 会话导航所需的群组草稿绑定与查询接口。 */
internal interface SessionNavigationGroups {
    fun bind(
        draftKey: String,
        room: HostedGroupRoom,
    )

    fun roomForDraft(draftKey: String): HostedGroupRoom?
}

/** 会话导航所需的阅读位置与已读入口回调。 */
internal interface SessionNavigationReading {
    fun hydrate(
        session: SessionState,
        touch: Boolean = true,
    )

    fun touch(session: SessionState)

    fun saveNow(session: SessionState)

    fun enteringRead(entry: ConversationReads.Entry)
}

/** 会话导航所需的历史拉取、子代理监听与观察态对账接口。 */
internal interface SessionNavigationSync {
    fun requestHistory(session: SessionState)

    fun watchSubagents(session: SessionState)

    fun observeDirectorySession(session: SessionState)

    suspend fun reconcileObservedCheckpoint(
        session: SessionState,
        profile: String,
        authGen: Int,
        current: () -> Boolean,
    ): ObservationReconcileOutcome
}

/** 会话导航所需的目的地状态与页面切换副作用接口。 */
internal interface SessionNavigationDestination {
    fun selectBotProfile(profile: String)

    fun setNextProfile(profile: String?)

    fun setRequestedLocation(location: TimelineLocation?)

    fun setBotReturn(returnTo: HermesWorkspace.Settings?)

    fun revealDestinationChat()
}

/** 供跨模块宿主使用的窄会话打开契约，不暴露例行续写或内部揭示开关。 */
internal interface WorkspaceSessionOpener {
    fun openSession(
        id: String,
        profile: String?,
        rowId: Long? = null,
        draft: String? = null,
        sourceHint: String? = null,
        archived: Boolean = false,
        beforeOpen: ((SessionState, DirectorySession?) -> Boolean)? = null,
    ): Boolean
}

/**
 * 会话导航协调器：拥有新建会话、Bot/群组草稿切换、目录/工作区会话打开、
 * 本机未读入口跳转与最近私聊选择逻辑。
 * 只持有 [ChatState]、[CoroutineScope]、[DirectorySessionRouter] 与按职责分组的协作者接口，
 * 不持有 Compose、`Activity`、`SharedPreferences`、`HostedGroups` 或 `SprintWorkspaceController`。
 */
internal class SessionNavigationCoordinator(
    private val state: ChatState,
    private val scope: CoroutineScope,
    private val directoryRouter: DirectorySessionRouter,
    private val access: SessionNavigationAccess,
    private val persistence: SessionNavigationPersistence,
    private val groups: SessionNavigationGroups,
    private val reading: SessionNavigationReading,
    private val sync: SessionNavigationSync,
    private val destination: SessionNavigationDestination,
    private val nowMs: () -> Long = System::currentTimeMillis,
) : WorkspaceSessionOpener {
    override fun openSession(
        id: String,
        profile: String?,
        rowId: Long?,
        draft: String?,
        sourceHint: String?,
        archived: Boolean,
        beforeOpen: ((SessionState, DirectorySession?) -> Boolean)?,
    ): Boolean =
        openWorkspaceSession(
            id = id,
            rowId = rowId,
            profile = profile,
            draft = draft,
            sourceHint = sourceHint,
            archived = archived,
            beforeOpen = beforeOpen,
        )

    /**
     * ＋：开一个新会话并切过去（§用户需求 1）。
     * 旧会话的 run / 订阅 / 内容全部保持不动，绝不取消。
     */
    fun newChat() {
        state.newChatFor(
            access.nextRoute(),
            bindInitial = groups.roomForDraft(state.composer.composerSlot) == null,
        )
        persistence.persist()
    }

    /** @return true if the draft for [target] was opened and revealed, false if refused. */
    fun openBotDraft(
        target: String,
        expectedAuth: Int,
        returnTo: HermesWorkspace.Settings? = null,
    ): Boolean {
        if (state.authGeneration != expectedAuth || !state.logged) return false
        if (target.isBlank() || !access.canStartChat(target)) {
            state.hint = "此 Bot 暂时不可对话，请刷新名单"
            return false
        }
        val draft =
            state.newChatFor(
                target,
                bindInitial = groups.roomForDraft(state.composer.composerSlot) == null,
            )
        if (draft.botProfile != target) return false
        destination.selectBotProfile(target)
        destination.setNextProfile(target)
        persistence.persist()
        destination.revealDestinationChat()
        destination.setBotReturn(returnTo)
        return true
    }

    fun draftForGroup(room: HostedGroupRoom): SessionState {
        groups.bind(room.key, room)
        val pending = state.composer.takeIf { groups.roomForDraft(it.composerSlot)?.key == room.key }
        return state.groupSession(room.key, room.profile, pending)
    }

    /** @return true if [target] is now active, false if its key is blank. */
    fun selectGroup(target: SessionState): Boolean {
        if (target.key.isBlank()) return false
        state.currentKey = target.key
        persistence.persist()
        return true
    }

    fun openGroup(room: HostedGroupRoom): Boolean = selectGroup(draftForGroup(room))

    /**
     * 只改“当前显示哪个会话”，不碰任何事件流。
     * @return true if [key] is now the active session, false if the key is blank or missing.
     */
    fun switchTo(key: String): Boolean {
        if (key.isBlank()) return false
        if (key == state.currentKey) return true
        val target = state.sessions[key] ?: state.composer.takeIf { it.key == key } ?: return false
        val leaving = state.sessions[state.currentKey]
        leaving?.let(reading::saveNow)
        // 已入库的历史直接可读，尚在运行的回合从上次阅读的字位继续。
        target.updatedAt = nowMs()
        state.currentKey = key
        reading.touch(target)
        sync.watchSubagents(target)
        persistence.persist()
        return true
    }

    fun directorySession(entry: DirectorySession): SessionState {
        val index = directoryRouter.identityIndex()
        val s = directoryRouter.resolveOrTrack(entry, index)
        val crossesFork = index.crossesForkBoundary(s)
        if (!crossesFork) {
            if (entry.title.isNotBlank()) s.title = entry.title
            s.applyMergedDirectorySource(index.findDirectoryEntry(s) ?: entry)
            s.writePolicy = directoryRouter.resolveWritePolicy(s, index)
        } else {
            persistence.quarantineForkSession(s)
        }
        if (!crossesFork && s.runJob?.isActive != true && s.live?.finished != false && s.nativePending == null) {
            val targetStored = entry.storedSessionId.rawSessionId()
            if (directoryRouter.identityIndex().wouldCrossForkBoundary(s, targetStored)) {
                persistence.quarantineForkSession(s)
            } else {
                s.useDirectoryTranscript(targetStored)
                val postIndex = directoryRouter.identityIndex()
                if (postIndex.crossesForkBoundary(s)) {
                    persistence.quarantineForkSession(s)
                } else {
                    s.writePolicy = directoryRouter.resolveWritePolicy(s, postIndex)
                }
            }
        }
        if (s.messages.isEmpty()) reading.hydrate(s, touch = false)
        return s
    }

    /** @return true if the directory session became active, false if switching failed. */
    fun selectDirectorySession(
        entry: DirectorySession,
        skipObserve: Boolean = false,
        passive: Boolean = false,
        archived: Boolean = false,
    ): Boolean {
        val plan = directoryRouter.planDirectoryOpen(entry, skipObserve = skipObserve || archived, passive = passive)
        val s = plan.session
        val isArchivedSelection = archived || entry.archived
        val preIndex = directoryRouter.identityIndex()
        val crossesFork = preIndex.crossesForkBoundary(s)
        var effectiveCrossesFork = crossesFork
        if (!crossesFork) {
            if (entry.title.isNotBlank()) s.title = entry.title
            s.applyMergedDirectorySource(preIndex.findDirectoryEntry(s) ?: entry)
            applySelectionPolicy(s, preIndex, isArchivedSelection, plan.policy)
        } else {
            persistence.quarantineForkSession(s)
        }
        if (!crossesFork && s.runJob?.isActive != true && s.live?.finished != false && s.nativePending == null) {
            val targetStored = entry.storedSessionId.rawSessionId()
            if (directoryRouter.identityIndex().wouldCrossForkBoundary(s, targetStored)) {
                effectiveCrossesFork = true
                persistence.quarantineForkSession(s)
            } else {
                s.useDirectoryTranscript(targetStored)
                val postIndex = directoryRouter.identityIndex()
                if (postIndex.crossesForkBoundary(s)) {
                    effectiveCrossesFork = true
                    persistence.quarantineForkSession(s)
                } else {
                    applySelectionPolicy(
                        s,
                        postIndex,
                        isArchivedSelection,
                        directoryRouter.resolveWritePolicy(s, postIndex),
                    )
                }
            }
        }
        if (s.messages.isEmpty()) reading.hydrate(s, touch = false)
        if (!effectiveCrossesFork && plan.needsForkSnapshot) s.pendingForkSnapshot = s.sessionId
        reading.touch(s)
        if (!switchTo(s.key)) return false
        sync.requestHistory(s)
        val effectiveAction = if (effectiveCrossesFork) SessionOpenAction.ReadOnlyHistoryOnly else plan.action
        dispatchOpenAction(s, effectiveAction, checkForkBoundary = true)
        return true
    }

    private fun canEditRoutineDraft(
        target: SessionState,
        profile: String,
        sessionId: String,
        entry: DirectorySession?,
        fresh: Boolean,
    ): Boolean {
        fun supported(source: String?) = isVerifiedDirectSource(source) || source.equals("cron", ignoreCase = true)
        if (!target.canPrepareRoutineDraft() ||
            !directoryRouter.hasFinishedRoutine(profile, sessionId) ||
            target.hostedRoomKey != null ||
            groups.roomForDraft(target.composerSlot) != null ||
            target.botProfile != profile ||
            target.sessionId != sessionId &&
            target.storedSessionId != sessionId ||
            target.stale ||
            target.placeholderSid ||
            target.archivedKnown ||
            target.forkQuarantined ||
            target.directoryLegacy ||
            target.previewUnavailable ||
            target.awaitingDraftCommit ||
            target.rewrite != null ||
            target.rewriteText != null ||
            target.feedback.hasIssue(SessionIssue.DraftStore) ||
            !access.canStartChat(profile) ||
            !access.canListSessions(profile) ||
            access.isSessionDenied(target) ||
            access.isPhysicalDenied(profile, sessionId) ||
            access.crossesForkBoundary(target)
        ) {
            return false
        }
        if (entry == null) {
            return supported(target.sourceChannel) ||
                (fresh && target.sessionId == sessionId && target.sourceChannel.isNullOrBlank())
        }
        return !entry.archived &&
            !entry.running &&
            supported(entry.source) &&
            (target.sourceChannel.isNullOrBlank() || supported(target.sourceChannel)) &&
            entry.allowsWorkspaceTarget(profile) { access.isPhysicalDenied(profile, it) }
    }

    /** Commit the verified private draft and settle the inbox source before changing either pane. Never send. */
    fun continueRoutineInChat(
        profile: String,
        sessionId: String,
        reply: String,
        transferId: String = sessionSearchDigest(reply),
        onWritten: (alreadyStored: Boolean) -> Boolean = { true },
        isCurrentSource: () -> Boolean,
    ): Boolean {
        if (reply.isBlank() || !isCurrentSource()) return false
        val drafts = state.drafts ?: return false
        val auth = state.authGeneration
        val originalChat = state.current
        val existing = state.sessions.keys.toSet()
        val untracked =
            state.sessions.values.none { it.botProfile == profile && (it.sessionId == sessionId || it.storedSessionId == sessionId) }
        var wasUnlocked = false
        var sessionCurrent: () -> Boolean = { false }
        var editorCurrent: () -> Boolean = { false }
        val plan =
            directoryRouter.planWorkspaceOpen(
                id = sessionId,
                profile = profile,
                allowRoutineContinuation = true,
                sourceHint = if (untracked) "cron" else null,
            ) { target, entry ->
                val fresh = untracked && target.key !in existing
                if (!canEditRoutineDraft(target, profile, sessionId, entry, fresh)) return@planWorkspaceOpen false
                val original = target.input
                val queue = target.queue
                val attachments = target.draftAttachments
                val slot = target.boundDraftSlot(drafts, profile) ?: return@planWorkspaceOpen false
                val revision = target.accessRevision
                val physical = target.sessionId
                val stored = target.storedSessionId
                wasUnlocked = target.routineContinuationUnlocked
                sessionCurrent = {
                    state.logged &&
                        state.authGeneration == auth &&
                        state.current === originalChat &&
                        state.sessions[target.key] === target &&
                        state.drafts === drafts &&
                        target.sessionId == physical &&
                        target.storedSessionId == stored &&
                        target.boundDraftSlot(drafts, profile) == slot &&
                        target.accessRevision == revision &&
                        directoryRouter.identityIndex().findDirectoryEntry(target) == entry &&
                        canEditRoutineDraft(target, profile, sessionId, entry, fresh)
                }
                editorCurrent = {
                    isCurrentSource() &&
                        sessionCurrent() &&
                        target.input == original &&
                        target.queue == queue &&
                        target.draftAttachments == attachments
                }
                reading.touch(target)
                editorCurrent()
            } ?: return false
        val target = plan.session
        val slot = target.composerSlot
        var written = false
        try {
            if (!plan.policy.canWrite || !editorCurrent() || !directoryRouter.resolveWritePolicy(target).canWrite) return false
            when (target.appendRoutineDraft(reply, transferId, plan)) {
                RoutineDraftWrite.Saved -> written = true
                RoutineDraftWrite.Refused -> return false
                RoutineDraftWrite.PreviouslySaved -> {
                    onWritten(true)
                    return false
                }
            }
        } finally {
            if (!written) {
                if (!wasUnlocked) target.routineContinuationUnlocked = false
                if (target.key !in existing) state.discardUnusedFreshSession(target, target.sessionId, profile)
            }
        }
        if (onWritten(false)) drafts.forgetRoutineTransfer(slot, transferId)
        if (!sessionCurrent() || !directoryRouter.resolveWritePolicy(target).canWrite) {
            if (!wasUnlocked) target.routineContinuationUnlocked = false
            return true
        }
        target.writePolicy = plan.policy
        val entry = plan.entry
        if (entry != null) {
            if (!selectDirectorySession(entry, skipObserve = true)) return true
        } else {
            if (target.messages.isEmpty()) reading.hydrate(target)
            if (!switchTo(target.key)) return true
            sync.requestHistory(target)
            dispatchOpenAction(target, plan.action, checkForkBoundary = true)
        }
        if (state.current === target && state.authGeneration == auth) {
            destination.setRequestedLocation(null)
            destination.revealDestinationChat()
        }
        return true
    }

    fun openWorkspaceSession(
        id: String,
        rowId: Long? = null,
        profile: String? = state.current.botProfile,
        draft: String? = null,
        allowRoutineContinuation: Boolean = false,
        sourceHint: String? = null,
        archived: Boolean = false,
        revealChat: Boolean = true,
        beforeOpen: ((SessionState, DirectorySession?) -> Boolean)? = null,
    ): Boolean {
        val plan =
            directoryRouter.planWorkspaceOpen(
                id = id,
                profile = profile,
                allowRoutineContinuation = allowRoutineContinuation,
                sourceHint = sourceHint,
                archived = archived,
                beforeOpen = beforeOpen,
            ) ?: return false
        val target = plan.session
        val entry = plan.entry
        target.writePolicy = plan.policy
        if (draft != null &&
            (!target.writePolicy.canWrite || target.placeholderSid || target.stale || !target.appendToDraft(draft))
        ) {
            return false
        }
        if (entry != null) {
            val selected =
                selectDirectorySession(
                    entry,
                    skipObserve = allowRoutineContinuation || archived || !target.writePolicy.canWrite,
                    archived = archived || entry.archived,
                )
            if (!selected) return false
        } else {
            if (rowId == null && target.messages.isEmpty()) reading.hydrate(target)
            if (!switchTo(target.key)) return false
            sync.requestHistory(target)
            dispatchOpenAction(target, plan.action, checkForkBoundary = false)
        }
        destination.setRequestedLocation(rowId?.let { state.current.locateHistoryRow(it) })
        if (revealChat) destination.revealDestinationChat()
        return true
    }

    fun openLocalEntryAt(
        entry: ConversationReads.Entry,
        location: TimelineLocation?,
    ): Boolean {
        val key = entry.target.key
        val target = state.sessions[key] ?: state.composer.takeIf { it.key == key } ?: return false
        if (!entry.matches(target) || access.isSessionDenied(target) || !access.canListSessions(target.botProfile)) {
            return false
        }
        if (location != null && !location.belongsTo(target)) return false
        if (!switchTo(key) || state.current !== target) return false
        if (target.hostedRoomKey == null) {
            target.writePolicy = directoryRouter.resolveWritePolicy(target)
        }
        if (location != null) {
            destination.setRequestedLocation(location)
        } else {
            if (target.hostedRoomKey == null) sync.requestHistory(target)
            val action = directoryRouter.planLocalOpen(target, hasExplicitLocation = false)
            dispatchOpenAction(target, action, checkForkBoundary = false)
        }
        destination.revealDestinationChat()
        reading.enteringRead(entry)
        return true
    }

    fun openLocalEntry(entry: ConversationReads.Entry): Boolean = openLocalEntryAt(entry, null)

    fun chooseRecentPrivate() {
        fun allowed(target: SessionState): Boolean =
            target.hostedRoomKey == null &&
                groups.roomForDraft(target.composerSlot) == null &&
                !isExternalChannelSource(target.sourceChannel) &&
                !target.directoryViewOnly &&
                !target.stale &&
                !target.placeholderSid &&
                !access.isSessionDenied(target) &&
                target.botProfile != null &&
                access.canListSessions(target.botProfile)

        val latest =
            state.sessions.values
                .filter(::allowed)
                .maxByOrNull { it.updatedAt }
        if (allowed(state.current) && (state.current !== state.composer || state.composer.hasComposerDraft)) return
        val recent =
            state.directory
                .sessions()
                .asSequence()
                .filterNot { it.archived || it.isExternalChannel || it.isUnknownSource }
                .filter { entry ->
                    val owner = entry.sessionId.sessionProfile()
                    access.canStartChat(owner) &&
                        access.canListSessions(owner) &&
                        entry.allKnownKeys().none { access.isPhysicalDenied(owner, it) } &&
                        directoryRouter
                            .identityIndex()
                            .findLocalSession(entry, state.sessions.values)
                            ?.let(::allowed) != false
                }.maxByOrNull { it.lastActiveAt }
        if (recent != null && (latest == null || recent.lastActiveAt > latest.updatedAt)) {
            // Opening the app in minimal mode does not imply consent to resume the most recent server job.
            selectDirectorySession(recent, passive = true)
        } else if (latest != null) {
            if (switchTo(latest.key)) sync.requestHistory(latest)
        } else if (!allowed(state.current)) {
            state.newChatFor(
                access.nextRoute()?.takeIf(access::canDisplayProfile),
                bindInitial = groups.roomForDraft(state.composer.composerSlot) == null,
            )
            persistence.persist()
        }
    }

    private fun applySelectionPolicy(
        session: SessionState,
        index: SessionIdentityIndex,
        isArchivedSelection: Boolean,
        fallbackPolicy: SessionWritePolicy,
    ) {
        if (isArchivedSelection) {
            session.archivedKnown = true
        } else if (!session.forkQuarantined &&
            !index.crossesForkBoundary(session) &&
            !index.isArchived(session) &&
            index.findDirectoryEntry(session)?.archived == false
        ) {
            session.archivedKnown = false
        }
        session.writePolicy =
            session.permanentReadOnlyPolicy()
                ?: if (isArchivedSelection) {
                    SessionWritePolicy.ReadOnly(ReadOnlyReason.Archived)
                } else {
                    fallbackPolicy
                }
    }

    private fun dispatchOpenAction(
        session: SessionState,
        action: SessionOpenAction,
        checkForkBoundary: Boolean,
    ) {
        when (action) {
            SessionOpenAction.ReadOnlyHistoryOnly -> Unit
            SessionOpenAction.ReconcileObservedReceipt -> {
                val bot = session.botProfile ?: return
                val auth = state.authGeneration
                scope.launch {
                    sync.reconcileObservedCheckpoint(session, bot, auth) {
                        state.logged &&
                            state.authGeneration == auth &&
                            state.sessions[session.key] === session &&
                            !access.isSessionDenied(session) &&
                            (!checkForkBoundary || (!session.forkQuarantined && !access.crossesForkBoundary(session)))
                    }
                }
            }
            SessionOpenAction.AttachLiveStream -> sync.observeDirectorySession(session)
        }
    }
}
