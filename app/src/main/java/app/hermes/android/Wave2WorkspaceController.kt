package app.hermes.android

import android.content.Context
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import org.json.JSONObject
import java.io.File

/**
 * Live availability projection for all Wave 2 & Sprint workspace surfaces so `KanbanBoardScreen`,
 * `RoutinesInboxScreen`, `AnalyticsScreen`, `ForeignSessionImportInlinePanel`, and
 * `TaskTemplateDialog` are gated strictly by real capability/server checks rather than hardcoded flags.
 */
internal data class WorkspaceFeatureAvailability(
    val kanbanAvailable: Boolean,
    val routinesInboxSupported: Boolean,
    val analyticsAvailable: Boolean,
    val foreignSessionImportAvailable: Boolean,
    val taskTemplateDialogAvailable: Boolean,
    val subagentAvailable: Boolean = true,
) {
    val splitPanes: Set<SplitSecondaryPane>
        get() =
            computeAvailableSplitPanes(
                kanbanAvailable = kanbanAvailable,
                routinesInboxSupported = routinesInboxSupported,
                analyticsAvailable = analyticsAvailable,
                subagentAvailable = subagentAvailable,
            )
}

internal fun resolveWorkspaceFeatureAvailability(
    loggedIn: Boolean,
    kanbanAvailable: Boolean,
    kanbanSupport: CapabilitySupport,
    routinesSnapshot: RoutinesInboxSnapshot?,
    routinesSupport: CapabilitySupport,
    isSessionAuthority: Boolean,
    analyticsAvailable: Boolean,
    foreignImportSupported: Boolean,
    subagentAvailable: Boolean = true,
): WorkspaceFeatureAvailability {
    if (!loggedIn) {
        return WorkspaceFeatureAvailability(
            kanbanAvailable = false,
            routinesInboxSupported = false,
            analyticsAvailable = false,
            foreignSessionImportAvailable = false,
            taskTemplateDialogAvailable = false,
            subagentAvailable = false,
        )
    }
    val kanbanEnabled = kanbanAvailable || kanbanSupport == CapabilitySupport.SUPPORTED
    val routinesEnabled =
        isSessionAuthority &&
            (
                routinesSnapshot?.supported == true ||
                    (routinesSupport != CapabilitySupport.UNSUPPORTED && routinesSnapshot?.error == null)
            )
    return WorkspaceFeatureAvailability(
        kanbanAvailable = kanbanEnabled,
        routinesInboxSupported = routinesEnabled,
        analyticsAvailable = analyticsAvailable,
        foreignSessionImportAvailable = foreignImportSupported,
        taskTemplateDialogAvailable = true,
        subagentAvailable = subagentAvailable,
    )
}

/**
 * Pure helper computing the set of visible split-screen secondary panes for the current server.
 * Always keeps CRON and LIBRARY available; gates SUBAGENT by session authority contract, and
 * gates KANBAN, ROUTINES_INBOX, and ANALYTICS by live server capability probes so unavailable
 * panes are skipped seamlessly.
 */
internal fun computeAvailableSplitPanes(
    kanbanAvailable: Boolean,
    routinesInboxSupported: Boolean,
    analyticsAvailable: Boolean,
    subagentAvailable: Boolean = true,
): Set<SplitSecondaryPane> =
    buildSet {
        if (kanbanAvailable) add(SplitSecondaryPane.KANBAN)
        if (subagentAvailable) add(SplitSecondaryPane.SUBAGENT)
        add(SplitSecondaryPane.CRON)
        if (routinesInboxSupported) add(SplitSecondaryPane.ROUTINES_INBOX)
        add(SplitSecondaryPane.LIBRARY)
        if (analyticsAvailable) add(SplitSecondaryPane.ANALYTICS)
    }

/**
 * Builds the validated Kanban task PATCH body, emitting `clear_model_override` /
 * `clear_reasoning_effort` whenever an existing override was explicitly cleared in the editor.
 */
internal fun buildKanbanTaskPatchFields(
    draft: KanbanTaskWriteDraft,
    existing: KanbanTaskCard? = null,
): JSONObject =
    JSONObject().apply {
        if (draft.title.isNotBlank()) put("title", draft.title.trim())
        put("body", draft.body)
        draft.status?.takeIf(String::isNotBlank)?.let { put("status", it) }
        if (draft.assignee != null) put("assignee", draft.assignee)
        put("priority", draft.priority)
        val cleanModel = draft.modelOverride?.trim()?.takeIf(String::isNotEmpty)
        val cleanProvider = draft.providerOverride?.trim()?.takeIf(String::isNotEmpty)
        if (cleanModel != null) {
            put("model_override", cleanModel)
            if (cleanProvider != null) put("provider_override", cleanProvider)
        } else if (!existing?.modelOverride.isNullOrBlank() || !existing?.providerOverride.isNullOrBlank()) {
            put("clear_model_override", true)
        }
        val cleanEffort = draft.reasoningEffort?.trim()?.takeIf(String::isNotEmpty)
        if (cleanEffort != null) {
            put("reasoning_effort", cleanEffort)
        } else if (!existing?.reasoningEffort.isNullOrBlank()) {
            put("clear_reasoning_effort", true)
        }
    }

/**
 * Pure helper computing the 44dp collapsed secondary-pane summary text while the Compact composer
 * is focused or IME is raised.
 */
internal fun formatSplitPaneCollapsedSummary(
    pane: SplitSecondaryPane,
    kanbanSnapshot: KanbanBoardSnapshot,
    subagentRoster: List<SubagentRosterItem>,
    routinesUnreadCount: Int,
    libraryCount: Int,
    analyticsPeriodDays: Int,
): String =
    when (pane) {
        SplitSecondaryPane.KANBAN -> {
            val running =
                kanbanSnapshot.tasksByColumn.values.sumOf { cards ->
                    cards.count { it.status.equals("in_progress", ignoreCase = true) || !it.activeRunId.isNullOrBlank() }
                }
            if (running > 0) "看板 · 进行中 $running" else "看板"
        }
        SplitSecondaryPane.SUBAGENT -> {
            val total = subagentRoster.size
            val running = subagentRoster.count { it.status.equals("running", ignoreCase = true) }
            when {
                running > 0 -> "${pane.label} · 子代理 $running/$total 运行中"
                total > 0 -> "${pane.label} · 子代理 $total 项"
                else -> pane.label
            }
        }
        SplitSecondaryPane.CRON -> "定时任务"
        SplitSecondaryPane.ROUTINES_INBOX ->
            if (routinesUnreadCount > 0) "收件箱 · $routinesUnreadCount 未读" else "收件箱"
        SplitSecondaryPane.LIBRARY ->
            if (libraryCount > 0) "产物 · $libraryCount 项" else "产物"
        SplitSecondaryPane.ANALYTICS -> "统计 · 近 $analyticsPeriodDays 天"
    }

/**
 * Thin Wave 2 workspace controller scoped strictly to `(api, accountKey, authGeneration)`.
 *
 * Isolation guarantee: [clearForAccountBoundary] immediately closes split mode, cancels and deletes
 * temporary voice audio files, unregisters server TTS synthesis, clears all cross-host/Kanban/
 * Analytics/PR preview/MoA/reaction/foreign-import caches, and bumps an internal epoch so stale
 * responses from an older account or server never overwrite new state.
 */
@Stable
internal class Wave2WorkspaceController(
    context: Context,
    private val api: Api,
    private val sprint: SprintWorkspaceController,
    val accountKey: String,
    private val scope: CoroutineScope,
    private val currentAuthGeneration: () -> Int,
    private val isLogged: () -> Boolean,
    private val isProfileAllowed: (String) -> Boolean,
    private val directoryGrant: (String) -> Long?,
    private val onToast: (String) -> Unit = {},
    recorder: VoiceAudioRecorderBackend? = null,
) {
    private val appContext = context.applicationContext
    private val probeTransport = OkHttpClient.Builder().build()

    val voiceAudio: VoiceAudioClient = api.voiceAudio()
    val kanban: KanbanClient = api.kanban(accountKey, sprint.capabilityCache)
    val analytics: AnalyticsAndPreviewClient = api.analyticsAndPreview(accountKey, sprint.capabilityCache)
    val cloudDiscovery: MultiServerAndCloudClient = api.cloudDiscovery()
    val libraryIndex: LibraryArtifactIndex = LibraryArtifactIndex(appContext, accountKey)
    val confirmedDeliveries = ConfirmedDeliveries()
    val serverDeliveries =
        ServerDeliveryClient(
            api.origin,
            api.authenticatedHttpClient,
            expand = { profile, session, row, guard ->
                sprint.sessionControl.expandMessage(profile, session, row, inlineImages = false, beforeSend = guard)
            },
            permission = ::captureDelivery,
            versions = DeliveryVersions(appContext.accountPreferences("delivery_versions", accountKey)),
            currentReceipt = libraryIndex::currentReceipt,
        )

    fun captureDelivery(
        profile: String,
        session: String,
    ): DeliveryPermission {
        val generation = currentAuthGeneration()
        val epoch = boundaryEpoch
        val grant = directoryGrant(profile)
        val access = api.nativeGateway.phoneProfileAccess(profile)
        val physical = if (session.startsWith("group:")) null else sprint.captureDeliveryAccess(profile, session)
        return {
            access.current &&
                grant != null &&
                isCurrent(generation, epoch) &&
                isProfileAllowed(profile) &&
                directoryGrant(profile) == grant &&
                physical?.invoke() != false
        }
    }

    val backgroundCorrelator: BackgroundTaskCorrelator = BackgroundTaskCorrelator()
    val reportExports =
        ReportExports(serverDeliveries, ReportLedger(appContext.accountPreferences("library_reports", accountKey)), appContext.cacheDir)

    private var boundaryEpoch: Long = 0L
    private var lastProbedCapabilitiesScope: String? = null
    private val inFlightExternalPreviews = mutableSetOf<String>()
    private val failedExternalPreviews = mutableSetOf<String>()
    private val voiceRecorder = recorder ?: AndroidMediaVoiceRecorder(appContext)
    private var liveDictation: LiveVoiceDictation? = null
    private var activeVoice: VoiceDraftTarget? = null
    private var voiceTickerJob: Job? = null
    private var voiceActiveUnauthorized: ((Int) -> Unit)? = null

    val voiceDictation: VoiceDictationController =
        VoiceDictationController(
            backend = voiceRecorder,
            onStateChanged = ::showVoiceState,
            onAppendTranscriptToDraft = { text -> activeVoice?.deliver(text) },
        )

    var splitState by mutableStateOf(SplitWorkspaceState(accountKey = accountKey))
        private set
    var kanbanAvailable by mutableStateOf(false)
        private set
    var kanbanSnapshot by mutableStateOf(KanbanBoardSnapshot())
        private set
    val usage = AnalyticsReads(
        scope, WorkspaceReadStores(appContext, accountKey)::forProfile,
        { owner -> analyticsOwner(owner.profile, owner.auth) == owner }, analytics::fetchAnalytics,
    )
    private val serverReads = ServerDiscoveryReads(
        scope = scope,
        home = api.origin.toString(),
        authorized = ::isCurrentAuth,
        nativeGeneration = { api.nativeGateway.authenticationGeneration },
        readHealth = { probeServerHealth(it, probeTransport) },
        readCloud = cloudDiscovery::fetchCloudMachines,
    )
    val cloudSnapshot get() = serverReads.cloud
    val cloudDiscoveryChecked get() = serverReads.cloudChecked
    var foreignSessions by mutableStateOf<List<ForeignSessionItem>>(emptyList())
        private set
    var foreignImportSupported by mutableStateOf(true)
        private set
    var foreignSessionsLoading by mutableStateOf(false)
        private set
    var foreignSessionsError by mutableStateOf<String?>(null)
        private set
    var libraryArtifacts by mutableStateOf<List<SafeLibraryArtifact>>(libraryIndex.all())
        private set
    var voiceState by mutableStateOf<VoiceDictationState>(VoiceDictationState.Idle)
        private set
    private val voiceUnavailable = mutableStateMapOf<String, Boolean>()
    val serverHealthByOrigin get() = serverReads.health
    val authProvidersByOrigin get() = serverReads.providers
    val authDiscoveryErrors get() = serverReads.loginErrors
    val moaProgressBySession = mutableStateMapOf<String, MoaTurnProgress>()
    val moaReferencesBySession = mutableStateMapOf<String, Map<Long, List<MoaReferenceOutput>>>()
    val moaAggregatorBySession = mutableStateMapOf<String, Map<Long, String>>()
    val backgroundTasksBySession = mutableStateMapOf<String, List<BackgroundTaskItem>>()
    val reactionsBySession = mutableStateMapOf<String, Map<Long, List<MessageReactionItem>>>()
    val pendingReactionBySession = mutableStateMapOf<String, Map<Long, String>>()
    val handoffPlatformsByProfile = mutableStateMapOf<String, List<String>>()
    val handoffBusyBySession = mutableStateMapOf<String, Boolean>()
    val handoffErrorBySession = mutableStateMapOf<String, String>()
    val externalPreviews = mutableStateMapOf<String, ExternalIssuePreviewData>()

    private val sessionProfileByKey = mutableMapOf<String, String>()
    private val sessionCanonicalIdByKey = mutableMapOf<String, String>()

    private fun isCurrentAuth(authGen: Int): Boolean = isLogged() && currentAuthGeneration() == authGen

    private fun isCurrent(
        authGen: Int,
        epoch: Long,
    ): Boolean = isCurrentAuth(authGen) && boundaryEpoch == epoch

    fun trackSessionIdentity(
        sessionKey: String,
        profile: String?,
        canonicalSessionId: String?,
    ) {
        if (!profile.isNullOrBlank()) sessionProfileByKey[sessionKey] = profile
        if (!canonicalSessionId.isNullOrBlank()) sessionCanonicalIdByKey[sessionKey] = canonicalSessionId
    }

    // ------------------------------------------------------------------------
    // Split Workspace State & Live Feature Capability Unwiring
    // ------------------------------------------------------------------------

    fun workspaceFeatureAvailability(
        subagentAvailable: Boolean = true,
        profile: String? = api.nativeGateway.currentProfile,
        authGen: Int = currentAuthGeneration(),
        isSessionAuthority: Boolean = true,
    ): WorkspaceFeatureAvailability {
        val cleanProfile = profile?.trim()?.takeIf(String::isNotEmpty)
        val allowedProfile = cleanProfile?.takeIf(isProfileAllowed)
        val gatewayAuthGen = api.nativeGateway.authenticationGeneration
        val connGen = allowedProfile?.let { api.nativeGateway.withProfile(it).currentConnectionGeneration } ?: 0L
        val kanbanSupport =
            sprint.capabilityCache.support(
                GatewayCapabilityKey(
                    dashboardOrigin = api.origin.toString(),
                    accountKey = accountKey,
                    authGeneration = gatewayAuthGen,
                    canonicalProfile = "kanban",
                    connectionGeneration = 0L,
                    methodOrEndpoint = "GET /api/plugins/kanban/boards",
                ),
            )
        val routinesSnapshot = allowedProfile?.let { sprint.routinesSnapshots[it] ?: sprint.routinesInbox.cachedSnapshot(it) }
        val routinesSupport =
            if (allowedProfile != null) {
                sprint.capabilityCache.support(
                    GatewayCapabilityKey(
                        dashboardOrigin = api.origin.toString(),
                        accountKey = accountKey,
                        authGeneration = gatewayAuthGen,
                        canonicalProfile = allowedProfile,
                        connectionGeneration = connGen,
                        methodOrEndpoint = "inbox.list",
                    ),
                )
            } else {
                CapabilitySupport.UNSUPPORTED
            }
        val analyticsOk =
            if (allowedProfile != null) {
                analyticsOwner(allowedProfile, authGen)?.let { usage.available(it) } ?: true
            } else {
                isCurrentAuth(authGen)
            }
        return resolveWorkspaceFeatureAvailability(
            loggedIn = isCurrentAuth(authGen),
            kanbanAvailable = kanbanAvailable,
            kanbanSupport = kanbanSupport,
            routinesSnapshot = routinesSnapshot,
            routinesSupport = routinesSupport,
            isSessionAuthority = isSessionAuthority && allowedProfile != null,
            analyticsAvailable = analyticsOk,
            foreignImportSupported = foreignImportSupported,
            subagentAvailable = subagentAvailable,
        )
    }

    fun probeWorkspaceCapabilities(
        profile: String?,
        authGen: Int,
        isSessionAuthority: Boolean = true,
        onUnauthorized: (Int) -> Unit = {},
    ) {
        val capturedEpoch = boundaryEpoch
        if (!isCurrent(authGen, capturedEpoch)) return
        val allowedProfile = profile?.trim()?.takeIf { it.isNotEmpty() && isProfileAllowed(it) }
        val scopeKey = "$capturedEpoch:$authGen:${allowedProfile.orEmpty()}:$isSessionAuthority"
        if (lastProbedCapabilitiesScope == scopeKey) return
        lastProbedCapabilitiesScope = scopeKey
        probeAndLoadKanban(authGen = authGen, onUnauthorized = onUnauthorized)
        if (allowedProfile != null) {
            if (isSessionAuthority) {
                sprint.refreshRoutinesInbox(listOf(allowedProfile), authGen, onUnauthorized)
            }
            analyticsOwner(allowedProfile, authGen)?.let { owner ->
                usage.prepare(owner, online = true, onUnauthorized = onUnauthorized)
            }
        }
    }

    fun availableSplitPanes(
        subagentAvailable: Boolean = true,
        profile: String? = api.nativeGateway.currentProfile,
        authGen: Int = currentAuthGeneration(),
        isSessionAuthority: Boolean = true,
    ): Set<SplitSecondaryPane> =
        workspaceFeatureAvailability(
            subagentAvailable = subagentAvailable,
            profile = profile,
            authGen = authGen,
            isSessionAuthority = isSessionAuthority,
        ).splitPanes

    fun toggleSplit(
        availablePanes: Set<SplitSecondaryPane>,
        preferredPane: SplitSecondaryPane? = null,
    ) {
        splitState = splitState.toggle(availablePanes, preferredPane)
    }

    fun selectSplitPane(
        pane: SplitSecondaryPane,
        availablePanes: Set<SplitSecondaryPane>,
    ) {
        splitState = splitState.selectPane(pane, availablePanes)
    }

    fun closeSplit() {
        splitState = splitState.close()
    }

    fun updateSplitRatio(ratio: Float) {
        splitState = splitState.copy(secondaryRatio = ratio.coerceIn(SPLIT_MIN_RATIO, SPLIT_MAX_RATIO))
    }

    fun resetSplitRatio() {
        splitState = splitState.resetRatio()
    }

    fun onComposerFocusChanged(focused: Boolean) {
        splitState = splitState.withComposerFocus(focused)
    }

    // ------------------------------------------------------------------------
    // Server TTS Bridge (3rd-tier opt-in, defaults to LOCAL_OFFLINE)
    // ------------------------------------------------------------------------

    fun configureListeningServerTts(
        authGen: Int,
        onUnauthorized: (Int) -> Unit,
    ) {
        val capturedEpoch = boundaryEpoch
        ListeningServerTtsBridge.configure(
            supported = true,
            streamer = { request, onAudio ->
                val profile = request.profileIfCurrent(accountKey) ?: throw nativeAuthenticationChanged()
                val task = currentCoroutineContext()

                fun current() =
                    task.isActive &&
                        isCurrent(authGen, capturedEpoch) &&
                        isProfileAllowed(profile) &&
                        request.profileIfCurrent(accountKey) == profile
                if (!current() || !request.options.liveOutput) throw nativeAuthenticationChanged()
                try {
                    api.nativeGateway.withProfile(profile).speakLive(request.text, ::current, onAudio)
                } catch (error: ApiException) {
                    if (error.httpCode == 401 && isCurrent(authGen, capturedEpoch)) onUnauthorized(authGen)
                    throw error
                }
            },
            synthesizer = synthesize@{ request ->
                val profile =
                    request.profileIfCurrent(accountKey)
                        ?: return@synthesize ServerTtsAudioResult.Failed("无法核对朗读来源")
                val task = currentCoroutineContext()

                fun current() =
                    task.isActive &&
                        isCurrent(authGen, capturedEpoch) &&
                        isProfileAllowed(profile) &&
                        request.profileIfCurrent(accountKey) == profile

                if (!current()) return@synthesize ServerTtsAudioResult.Failed("朗读来源已变化")
                try {
                    val result =
                        voiceAudio.synthesizeSpeech(
                            profile = profile,
                            text = request.text,
                            tempDir = File(appContext.cacheDir, "voice_tts_tmp"),
                            beforeSend = {
                                if (!current()) throw CancellationException("朗读来源已变化")
                            },
                        )
                    when (result) {
                        is VoiceSpeakResult.AudioReady -> {
                            val bytes =
                                try {
                                    withContext(Dispatchers.IO) { result.file.readBytes() }
                                } finally {
                                    VoiceAudioClient.deleteTempAudioFile(result.file)
                                }
                            if (current()) {
                                ServerTtsAudioResult.AudioBytes(bytes = bytes, extension = result.file.extension.ifBlank { "mp3" })
                            } else {
                                ServerTtsAudioResult.Failed("朗读来源已变化")
                            }
                        }
                        is VoiceSpeakResult.Unavailable -> ServerTtsAudioResult.Failed(result.reason)
                        is VoiceSpeakResult.Failed -> ServerTtsAudioResult.Failed(result.reason)
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: ApiException) {
                    if (error.httpCode == 401 && isCurrent(authGen, capturedEpoch)) onUnauthorized(authGen)
                    ServerTtsAudioResult.Failed("服务端语音合成失败")
                } catch (_: Exception) {
                    ServerTtsAudioResult.Failed("服务端语音合成失败")
                }
            },
        )
    }

    // ------------------------------------------------------------------------
    // Voice Dictation (STT -> saved draft before any optional send, zero toast on success/cancel)
    // ------------------------------------------------------------------------

    private fun showVoiceState(next: VoiceDictationState) {
        if (next !is VoiceDictationState.Recording) activeVoice?.endCapture()
        voiceState = next
    }

    fun supportsVoiceInput(profile: String): Boolean = voiceUnavailable[profile] != true

    fun startVoiceRecording(
        target: VoiceDraftTarget,
        onUnauthorized: (Int) -> Unit,
    ): Boolean {
        if (!target.current() || !isCurrentAuth(target.auth) || !isProfileAllowed(target.profile)) return false
        if (voiceState is VoiceDictationState.Recording || voiceState is VoiceDictationState.Transcribing) return false
        if (!supportsVoiceInput(target.profile) || !target.beginCapture()) return false
        resetVoiceForSessionSwitch()
        activeVoice = target
        voiceActiveUnauthorized = onUnauthorized
        val capturedEpoch = boundaryEpoch
        val options = target.options.copy(sendFinal = target.sendFinal)
        if (options.liveInput) {
            val live =
                LiveVoiceDictation(
                    scope = scope,
                    open = voiceRecorder::openLive,
                    options = options,
                    current = { currentVoice(target, capturedEpoch) },
                    transfer = { samples, allowed, preview ->
                        api.nativeGateway.withProfile(target.profile).transcribeLive(samples, allowed, preview)
                    },
                    onState = { next -> if (activeVoice === target) showVoiceState(next) },
                    keepAsDraft = target::keepAsDraft,
                    onFinal = { text -> if (currentVoice(target, capturedEpoch)) target.deliver(text) },
                    onUnauthorized = { if (currentVoice(target, capturedEpoch)) onUnauthorized(target.auth) },
                )
            liveDictation = live
            return live.start().also { if (!it) target.cancel() }
        }
        if (!voiceDictation.startRecording(options)) {
            target.cancel()
            return false
        }
        voiceTickerJob =
            scope.launch {
                val startMs = android.os.SystemClock.elapsedRealtime()
                while (isActive && voiceState is VoiceDictationState.Recording) {
                    delay(120L)
                    if (!currentVoice(target, capturedEpoch)) {
                        if (activeVoice === target) resetVoiceForSessionSwitch()
                        break
                    }
                    val elapsed = android.os.SystemClock.elapsedRealtime() - startMs
                    if (voiceDictation.tick(elapsedSec = (elapsed / 1000L).toInt(), elapsedMs = elapsed)) {
                        if (elapsed >= VOICE_DICTATION_MAX_DURATION_SEC * 1000L) target.keepAsDraft()
                        finishVoiceRecording()
                        break
                    }
                }
            }
        return true
    }

    private fun currentVoice(
        target: VoiceDraftTarget,
        epoch: Long,
    ) = activeVoice === target && target.current() && isCurrent(target.auth, epoch) && isProfileAllowed(target.profile)

    fun cancelVoiceRecording() = resetVoiceForSessionSwitch()

    fun finishVoiceRecording() {
        liveDictation?.let {
            it.finish()
            return
        }
        voiceTickerJob?.cancel()
        voiceTickerJob = null
        transcribe(retry = false)
    }

    fun retryVoiceTranscribe() = transcribe(retry = true)

    private fun transcribe(retry: Boolean) {
        val target = activeVoice ?: return
        if (retry) target.keepAsDraft()
        val onUnauthorized = voiceActiveUnauthorized ?: return
        val capturedEpoch = boundaryEpoch
        scope.launch {
            if (!currentVoice(target, capturedEpoch)) {
                if (activeVoice === target) resetVoiceForSessionSwitch()
                return@launch
            }
            val run: suspend (File) -> VoiceTranscribeResult = { file ->
                transcribeVoiceFile(target, file, capturedEpoch, onUnauthorized)
            }
            if (retry) voiceDictation.retryFailed(run) else voiceDictation.stopAndTranscribe(run)
        }
    }

    fun discardVoiceFailed() = resetVoiceForSessionSwitch()

    fun resetVoiceForSessionSwitch() {
        voiceTickerJob?.cancel()
        voiceTickerJob = null
        activeVoice?.cancel()
        liveDictation?.cancel()
        liveDictation = null
        activeVoice = null
        voiceActiveUnauthorized = null
        voiceDictation.onBackgroundOrReset()
    }

    private suspend fun transcribeVoiceFile(
        target: VoiceDraftTarget,
        file: File,
        capturedEpoch: Long,
        onUnauthorized: (Int) -> Unit,
    ): VoiceTranscribeResult {
        fun checkSource() {
            if (!currentVoice(target, capturedEpoch)) throw CancellationException("录音目标已变化")
        }
        checkSource()
        return try {
            val result =
                voiceAudio.transcribeAudioFile(
                    profile = target.profile,
                    audioFile = file,
                    keepTempOnFailure = true,
                    beforeSend = ::checkSource,
                )
            checkSource()
            if (result is VoiceTranscribeResult.Failed && result.unsupported) {
                // This is the one case in which the composer removes the recorder and its inline retry.
                voiceUnavailable[target.profile] = true
                onToast("请在语音设置中改用系统听写")
            }
            result
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: ApiException) {
            checkSource()
            if (error.httpCode == 401) onUnauthorized(target.auth)
            VoiceTranscribeResult.Failed(
                reason = if (error.httpCode == 403) "当前 Bot 无权转写" else "转写失败",
                keepTempForRetry = error.httpCode !in setOf(401, 403),
            )
        } catch (_: Exception) {
            checkSource()
            VoiceTranscribeResult.Failed("转写失败", keepTempForRetry = true)
        }
    }

    // ------------------------------------------------------------------------
    // Kanban Plugin (404 silent hide + closed write allowlists)
    // ------------------------------------------------------------------------

    fun probeAndLoadKanban(
        authGen: Int,
        preferredSlug: String? = null,
        onUnauthorized: (Int) -> Unit = {},
    ) {
        val capturedEpoch = boundaryEpoch
        if (!isCurrent(authGen, capturedEpoch)) return
        scope.launch {
            kanbanSnapshot = kanbanSnapshot.copy(loading = true, error = null)
            try {
                when (val probed = kanban.probeBoards()) {
                    is CachedProbeResult.Available -> {
                        if (!isCurrent(authGen, capturedEpoch)) return@launch
                        val boards = probed.value
                        if (boards.isEmpty()) {
                            kanbanAvailable = true
                            kanbanSnapshot = KanbanBoardSnapshot(available = true, boards = emptyList(), loading = false)
                            return@launch
                        }
                        kanbanAvailable = true
                        val slug =
                            preferredSlug?.takeIf { s -> boards.any { it.slug == s } }
                                ?: kanbanSnapshot.activeBoardSlug.takeIf { s -> boards.any { it.slug == s } }
                                ?: boards.firstOrNull { it.isCurrent }?.slug
                                ?: boards.first().slug
                        loadKanbanBoardInternal(slug, boards, authGen, capturedEpoch, onUnauthorized)
                    }
                    is CachedProbeResult.Unsupported -> {
                        if (!isCurrent(authGen, capturedEpoch)) return@launch
                        kanbanAvailable = false
                        kanbanSnapshot = KanbanBoardSnapshot(available = false, loading = false)
                        if (splitState.activePane == SplitSecondaryPane.KANBAN) {
                            splitState = splitState.close()
                        }
                    }
                    is CachedProbeResult.ResourceUnavailable,
                    is CachedProbeResult.Denied,
                    -> {
                        if (!isCurrent(authGen, capturedEpoch)) return@launch
                        kanbanAvailable = false
                        kanbanSnapshot = KanbanBoardSnapshot(available = false, loading = false)
                    }
                    is CachedProbeResult.TransientFailure -> {
                        if (!isCurrent(authGen, capturedEpoch)) return@launch
                        val err = probed.error
                        if (err is ApiException && err.httpCode == 401) {
                            onUnauthorized(authGen)
                        } else {
                            kanbanSnapshot = kanbanSnapshot.copy(loading = false, error = "暂时无法打开看板")
                        }
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: ApiException) {
                if (error.httpCode == 401) onUnauthorized(authGen)
                if (isCurrent(authGen, capturedEpoch)) {
                    kanbanSnapshot = kanbanSnapshot.copy(loading = false, error = "暂时无法打开看板")
                }
            } catch (_: Exception) {
                if (isCurrent(authGen, capturedEpoch)) {
                    kanbanSnapshot = kanbanSnapshot.copy(loading = false, error = "无法读取看板")
                }
            }
        }
    }

    private suspend fun loadKanbanBoardInternal(
        slug: String,
        boards: List<KanbanBoardSummary>,
        authGen: Int,
        capturedEpoch: Long,
        onUnauthorized: (Int) -> Unit,
    ) {
        when (val loaded = kanban.loadBoard(slug)) {
            is CachedProbeResult.Available -> {
                if (!isCurrent(authGen, capturedEpoch)) return
                val mergedBoards = if (loaded.value.boards.isNotEmpty()) loaded.value.boards else boards
                kanbanSnapshot =
                    loaded.value.copy(
                        available = true,
                        boards = mergedBoards,
                        activeBoardSlug = slug,
                        loading = false,
                        error = null,
                    )
            }
            is CachedProbeResult.TransientFailure -> {
                val err = loaded.error
                if (err is ApiException && err.httpCode == 401) {
                    onUnauthorized(authGen)
                } else if (isCurrent(authGen, capturedEpoch)) {
                    kanbanSnapshot = kanbanSnapshot.copy(loading = false, error = "暂时无法打开看板")
                }
            }
            is CachedProbeResult.Unsupported -> {
                if (isCurrent(authGen, capturedEpoch)) {
                    kanbanAvailable = false
                    kanbanSnapshot = KanbanBoardSnapshot(available = false, loading = false)
                }
            }
            is CachedProbeResult.ResourceUnavailable -> {
                if (isCurrent(authGen, capturedEpoch)) {
                    kanbanSnapshot = kanbanSnapshot.copy(loading = false, error = "无法查看此看板")
                }
            }
            is CachedProbeResult.Denied -> {
                if (isCurrent(authGen, capturedEpoch)) {
                    kanbanSnapshot = kanbanSnapshot.copy(loading = false, error = "无法查看此看板")
                }
            }
        }
    }

    fun selectKanbanBoard(
        slug: String,
        authGen: Int,
        onUnauthorized: (Int) -> Unit,
    ) {
        probeAndLoadKanban(authGen = authGen, preferredSlug = slug, onUnauthorized = onUnauthorized)
    }

    suspend fun loadKanbanTaskDetail(
        taskId: String,
        authGen: Int,
        onUnauthorized: (Int) -> Unit,
    ): Result<KanbanTaskDetail> {
        val slug = kanbanSnapshot.activeBoardSlug.ifBlank { return Result.failure(ApiException("未选择看板")) }
        val capturedEpoch = boundaryEpoch
        if (!isCurrent(authGen, capturedEpoch)) return Result.failure(ApiException("登录状态已变化", 401))
        return when (val res = kanban.loadTaskDetail(slug, taskId)) {
            is CachedProbeResult.Available -> Result.success(res.value)
            is CachedProbeResult.TransientFailure -> {
                if (res.error is ApiException && res.error.httpCode == 401) onUnauthorized(authGen)
                Result.failure(res.error)
            }
            is CachedProbeResult.Denied -> Result.failure(ApiException(res.reason, 403))
            is CachedProbeResult.ResourceUnavailable -> Result.failure(ApiException(res.reason, 404))
            is CachedProbeResult.Unsupported -> Result.failure(ApiException("看板暂不可用", 404))
        }
    }

    suspend fun createKanbanTask(
        draft: KanbanTaskWriteDraft,
        authorizedProfiles: Set<String>,
        authGen: Int,
        onUnauthorized: (Int) -> Unit,
    ): Result<KanbanTaskCard> {
        val slug = kanbanSnapshot.activeBoardSlug.ifBlank { return Result.failure(ApiException("未选择看板")) }
        val capturedEpoch = boundaryEpoch
        return runKanbanWrite(authGen, capturedEpoch, onUnauthorized) {
            kanban.createTask(
                boardSlug = slug,
                draft = draft,
                authorizedProfiles = authorizedProfiles,
                beforeSend = { if (!isCurrent(authGen, capturedEpoch)) throw CancellationException("登录状态已变化") },
            )
        }.also { if (it.isSuccess) probeAndLoadKanban(authGen, slug, onUnauthorized) }
    }

    suspend fun updateKanbanTask(
        taskId: String,
        draft: KanbanTaskWriteDraft,
        authorizedProfiles: Set<String>,
        authGen: Int,
        onUnauthorized: (Int) -> Unit,
    ): Result<KanbanTaskCard> {
        val slug = kanbanSnapshot.activeBoardSlug.ifBlank { return Result.failure(ApiException("未选择看板")) }
        val capturedEpoch = boundaryEpoch
        val existingCard =
            kanbanSnapshot.tasksByColumn.values
                .asSequence()
                .flatten()
                .firstOrNull { it.id == taskId }
        val fields = buildKanbanTaskPatchFields(draft, existingCard)
        return runKanbanWrite(authGen, capturedEpoch, onUnauthorized) {
            kanban.patchTaskRaw(
                boardSlug = slug,
                taskId = taskId,
                fields = fields,
                authorizedProfiles = authorizedProfiles,
                beforeSend = { if (!isCurrent(authGen, capturedEpoch)) throw CancellationException("登录状态已变化") },
            )
        }.also { if (it.isSuccess) probeAndLoadKanban(authGen, slug, onUnauthorized) }
    }

    suspend fun moveKanbanTask(
        taskId: String,
        targetStatus: String,
        authGen: Int,
        onUnauthorized: (Int) -> Unit,
    ): Result<KanbanTaskCard> {
        val slug = kanbanSnapshot.activeBoardSlug.ifBlank { return Result.failure(ApiException("未选择看板")) }
        val capturedEpoch = boundaryEpoch
        return runKanbanWrite(authGen, capturedEpoch, onUnauthorized) {
            kanban.patchTaskRaw(
                boardSlug = slug,
                taskId = taskId,
                fields = JSONObject().put("status", targetStatus),
                beforeSend = { if (!isCurrent(authGen, capturedEpoch)) throw CancellationException("登录状态已变化") },
            )
        }.also { if (it.isSuccess) probeAndLoadKanban(authGen, slug, onUnauthorized) }
    }

    suspend fun reassignKanbanTask(
        taskId: String,
        targetProfile: String,
        authorizedProfiles: Set<String>,
        authGen: Int,
        onUnauthorized: (Int) -> Unit,
    ): Result<KanbanTaskCard> {
        val slug = kanbanSnapshot.activeBoardSlug.ifBlank { return Result.failure(ApiException("未选择看板")) }
        val capturedEpoch = boundaryEpoch
        return runKanbanWrite(authGen, capturedEpoch, onUnauthorized) {
            kanban.reassignTask(
                boardSlug = slug,
                taskId = taskId,
                targetProfile = targetProfile,
                authorizedProfiles = authorizedProfiles,
                beforeSend = { if (!isCurrent(authGen, capturedEpoch)) throw CancellationException("登录状态已变化") },
            )
        }.also { if (it.isSuccess) probeAndLoadKanban(authGen, slug, onUnauthorized) }
    }

    suspend fun addKanbanComment(
        taskId: String,
        body: String,
        authGen: Int,
        onUnauthorized: (Int) -> Unit,
    ): Result<KanbanCommentItem> {
        val slug = kanbanSnapshot.activeBoardSlug.ifBlank { return Result.failure(ApiException("未选择看板")) }
        val capturedEpoch = boundaryEpoch
        return runKanbanWrite(authGen, capturedEpoch, onUnauthorized) {
            kanban.addComment(
                boardSlug = slug,
                taskId = taskId,
                body = body,
                beforeSend = { if (!isCurrent(authGen, capturedEpoch)) throw CancellationException("登录状态已变化") },
            )
        }
    }

    suspend fun terminateKanbanRun(
        runId: String,
        authGen: Int,
        onUnauthorized: (Int) -> Unit,
    ): Result<Unit> {
        val capturedEpoch = boundaryEpoch
        return runKanbanWrite(authGen, capturedEpoch, onUnauthorized) {
            kanban.terminateRun(
                runId = runId,
                confirmed = true,
                beforeSend = { if (!isCurrent(authGen, capturedEpoch)) throw CancellationException("登录状态已变化") },
            )
        }.map { Unit }
            .also {
                if (it.isSuccess) {
                    probeAndLoadKanban(authGen, kanbanSnapshot.activeBoardSlug, onUnauthorized)
                }
            }
    }

    private suspend fun <T> runKanbanWrite(
        authGen: Int,
        capturedEpoch: Long,
        onUnauthorized: (Int) -> Unit,
        block: suspend () -> KanbanWriteOutcome<T>,
    ): Result<T> {
        if (!isCurrent(authGen, capturedEpoch)) return Result.failure(ApiException("登录状态已变化", 401))
        return try {
            when (val outcome = block()) {
                is KanbanWriteOutcome.Applied -> Result.success(outcome.value)
                is KanbanWriteOutcome.Blocked -> Result.failure(ApiException(outcome.reason, 409))
                is KanbanWriteOutcome.Rejected -> Result.failure(ApiException(outcome.reason, 400))
                is KanbanWriteOutcome.Unavailable -> Result.failure(ApiException("看板服务暂不可用", 404))
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: ApiException) {
            if (error.httpCode == 401) onUnauthorized(authGen)
            Result.failure(error)
        } catch (error: Exception) {
            Result.failure(error)
        }
    }

    // ------------------------------------------------------------------------
    // Read-Only Analytics & GitHub PR / Linear Proxy Previews
    // ------------------------------------------------------------------------

    fun analyticsOwner(profile: String?, authGen: Int): AnalyticsOwner? =
        profile?.takeIf { isCurrentAuth(authGen) && isProfileAllowed(it) }
            ?.let { name -> directoryGrant(name)?.let { AnalyticsOwner(name, authGen, it) } }

    fun requestExternalPreview(
        ref: ExternalPreviewRef,
        profile: String?,
        authGen: Int,
        onUnauthorized: (Int) -> Unit = {},
    ) {
        val resolvedProfile = profile?.takeIf(isProfileAllowed) ?: return
        val cacheKey = ref.cacheKey
        if (cacheKey in externalPreviews || cacheKey in inFlightExternalPreviews || cacheKey in failedExternalPreviews) {
            return
        }
        val capturedEpoch = boundaryEpoch
        if (!isCurrent(authGen, capturedEpoch)) return
        inFlightExternalPreviews.add(cacheKey)
        scope.launch {
            try {
                val data: ExternalIssuePreviewData? =
                    when (ref) {
                        is ExternalPreviewRef.GitHubPr ->
                            analytics
                                .fetchGitHubPrPreview(
                                    profile = resolvedProfile,
                                    owner = ref.owner,
                                    repo = ref.repo,
                                    number = ref.number,
                                )?.let { ExternalIssuePreviewData.GitHub(it) }
                        is ExternalPreviewRef.LinearIssue ->
                            analytics
                                .fetchLinearIssuePreview(
                                    profile = resolvedProfile,
                                    workspace = ref.workspace,
                                    identifier = ref.identifier,
                                )?.let { ExternalIssuePreviewData.Linear(it) }
                    }
                if (!isCurrent(authGen, capturedEpoch)) return@launch
                if (data != null) {
                    externalPreviews[cacheKey] = data
                } else {
                    failedExternalPreviews.add(cacheKey)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: ApiException) {
                if (error.httpCode == 401) onUnauthorized(authGen)
                failedExternalPreviews.add(cacheKey)
            } catch (_: Exception) {
                failedExternalPreviews.add(cacheKey)
            } finally {
                inFlightExternalPreviews.remove(cacheKey)
            }
        }
    }

    // ------------------------------------------------------------------------
    // Multi-Server Health, Auth Providers & Hermes Cloud Read-Only Discovery
    // ------------------------------------------------------------------------

    fun refreshStaleHealth(
        servers: List<DashboardServer>,
        authGen: Int,
    ) = refreshServerHealth(servers, authGen)

    fun refreshServerHealth(
        servers: List<DashboardServer>,
        authGen: Int,
        force: Boolean = false,
    ) = serverReads.health(servers, authGen, force)

    fun reconnectServer(
        server: DashboardServer,
        authGen: Int,
    ) = serverReads.reconnect(server, authGen)

    fun probeAuthProviders(
        server: DashboardServer,
        dashboard: DashboardSessions,
        authGen: Int,
        force: Boolean = false,
    ) {
        val credentials = dashboard.credentialRevision
        fun valid() = server in dashboard.servers && dashboard.account?.api === api &&
            server.origin != api.origin && credentials == dashboard.credentialRevision
        serverReads.login(server, authGen, force, ::valid) {
            val signedIn = withContext(Dispatchers.IO) { dashboard.savedServerCredentialUserId(server) != null }
            if (signedIn || !valid()) emptyList() else dashboard.fetchAuthProviders(server)
        }
    }

    fun refreshCloudMachines(
        refresh: Boolean = false,
        authGen: Int,
        onUnauthorized: (Int) -> Unit = {},
        force: Boolean = false,
    ) = serverReads.cloud(refresh, authGen, force, onUnauthorized)

    fun forgetServer(origin: String) = serverReads.forget(origin)

    // ------------------------------------------------------------------------
    // MoA, Background Prompt (/bg), Safe Workflows, Handoff, Redirect, Reactions
    // ------------------------------------------------------------------------

    fun onMoaEvent(signal: MoaEventSignal) {
        if (!isProfileAllowed(signal.profile)) return
        val targets = matchingSessionKeys(signal.profile, signal.sessionId)
        for (sessionKey in targets) {
            val prev = moaProgressBySession[sessionKey] ?: MoaTurnProgress()
            val next = reduceMoaTurnProgress(prev, signal.type, signal.payload)
            moaProgressBySession[sessionKey] = next
        }
    }

    fun commitMoaProgressForRow(
        sessionKey: String,
        assistantRowId: Long?,
    ) {
        val progress = moaProgressBySession.remove(sessionKey) ?: return
        if (assistantRowId != null && assistantRowId > 0L && progress.references.isNotEmpty()) {
            val existingRefs = moaReferencesBySession[sessionKey].orEmpty()
            moaReferencesBySession[sessionKey] = existingRefs + (assistantRowId to progress.references)
            if (progress.aggregator.isNotBlank()) {
                val existingAgg = moaAggregatorBySession[sessionKey].orEmpty()
                moaAggregatorBySession[sessionKey] = existingAgg + (assistantRowId to progress.aggregator)
            }
        }
    }

    fun onBackgroundEvent(signal: BackgroundCompleteSignal) {
        if (!isProfileAllowed(signal.profile)) return
        val item = backgroundCorrelator.onNotification(api.nativeGateway.authenticationGeneration, signal) ?: return
        val targets = matchingSessionKeys(signal.profile, signal.sessionId)
        for (sessionKey in targets) {
            val existing = backgroundTasksBySession[sessionKey].orEmpty()
            if (existing.any { it.taskId == item.taskId }) {
                backgroundTasksBySession[sessionKey] =
                    existing.map { row ->
                        if (row.taskId == item.taskId) {
                            item.copy(prompt = row.prompt.ifBlank { item.prompt })
                        } else {
                            row
                        }
                    }
            } else {
                backgroundTasksBySession[sessionKey] = existing + item
            }
        }
    }

    fun dismissBackgroundTask(
        sessionKey: String,
        taskId: String,
    ) {
        val updated = backgroundTasksBySession[sessionKey].orEmpty().filterNot { it.taskId == taskId }
        if (updated.isEmpty()) {
            backgroundTasksBySession.remove(sessionKey)
        } else {
            backgroundTasksBySession[sessionKey] = updated
        }
    }

    fun sendBackgroundPrompt(
        session: SessionState,
        profile: String,
        text: String,
        authGen: Int,
        onUnauthorized: (Int) -> Unit,
        transfer: SideAttachmentDelivery? = null,
    ) {
        val clean = text.trim()
        if (clean.isEmpty()) return transfer?.finish() ?: Unit
        val capturedEpoch = boundaryEpoch
        val profileEpoch = sprint.captureProfileEpoch(profile)
        val sessionEpoch = sprint.captureSessionEpoch(session.key)
        val tempId = "bg_pending_${System.nanoTime()}"
        val pendingPlaceholder = BackgroundTaskItem(taskId = tempId, prompt = clean, pending = true)
        backgroundTasksBySession[session.key] = backgroundTasksBySession[session.key].orEmpty() + pendingPlaceholder
        scope.launch {
            try {
                val completed =
                    sprint.withAttachedAuthoritySession(
                        session = session,
                        profile = profile,
                        allowSessionControl = true,
                        authGen = authGen,
                        epoch = profileEpoch,
                        sessionEpoch = sessionEpoch,
                    ) { handle ->
                        trackSessionIdentity(session.key, profile, handle.attached.sessionId)
                        transfer?.bind(handle.attached)
                        sprint.sessionControl.submitBackgroundPrompt(
                            connection = handle.connection,
                            profile = profile,
                            sessionId = handle.attached.sessionId,
                            connectionGeneration = handle.connectionGeneration,
                            text = clean,
                            correlator = backgroundCorrelator,
                            transfer = transfer,
                            beforeSend = {
                                if (!isCurrent(authGen, capturedEpoch)) throw CancellationException("账号已切换")
                            },
                        )
                    }
                if (!isCurrent(authGen, capturedEpoch)) return@launch
                val current = backgroundTasksBySession[session.key].orEmpty().filterNot { it.taskId == tempId }
                if (completed != null) {
                    val merged =
                        if (current.any { it.taskId == completed.taskId }) {
                            current.map { if (it.taskId == completed.taskId) completed else it }
                        } else {
                            current + completed
                        }
                    backgroundTasksBySession[session.key] = merged
                } else {
                    backgroundTasksBySession[session.key] = current
                    onToast("后台任务不可用")
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: ApiException) {
                if (error.httpCode == 401) onUnauthorized(authGen)
                if (isCurrent(authGen, capturedEpoch)) {
                    backgroundTasksBySession[session.key] =
                        backgroundTasksBySession[session.key].orEmpty().filterNot { it.taskId == tempId }
                    onToast(transfer?.preflightError ?: "无法确认后台任务是否已开始")
                }
            } catch (_: Exception) {
                if (isCurrent(authGen, capturedEpoch)) {
                    backgroundTasksBySession[session.key] =
                        backgroundTasksBySession[session.key].orEmpty().filterNot { it.taskId == tempId }
                    onToast(transfer?.preflightError ?: "无法确认后台任务是否已开始")
                }
            } finally {
                transfer?.finish()
            }
        }
    }

    fun loadHandoffPlatforms(
        profile: String,
        authGen: Int,
        onUnauthorized: (Int) -> Unit = {},
    ) {
        val capturedEpoch = boundaryEpoch
        if (!isCurrent(authGen, capturedEpoch) || !isProfileAllowed(profile)) return
        if (profile in handoffPlatformsByProfile) return
        val grant = sprint.captureProfileEpoch(profile)
        scope.launch {
            try {
                val client = api.scheduledTasks(profile)
                val targets = client.deliveryTargets()
                if (!isCurrent(authGen, capturedEpoch) ||
                    !isProfileAllowed(profile) ||
                    sprint.captureProfileEpoch(profile) != grant
                ) {
                    return@launch
                }
                val platforms =
                    targets
                        .filter { it.homeTargetSet }
                        .map {
                            it.id
                                .substringBefore(':')
                                .trim()
                                .lowercase()
                        }.filter { it.isNotEmpty() && it != "local" && it != "room" }
                        .distinct()
                handoffPlatformsByProfile[profile] = platforms
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: ApiException) {
                if (error.httpCode == 401) onUnauthorized(authGen)
            } catch (_: Exception) {
                // Handoff platforms are optional.
            }
        }
    }

    fun confirmHandoff(
        session: SessionState,
        profile: String,
        platform: String,
        authGen: Int,
        onUnauthorized: (Int) -> Unit,
        onSuccess: () -> Unit = {},
    ) {
        val capturedEpoch = boundaryEpoch
        val configured = handoffPlatformsByProfile[profile].orEmpty().toSet()
        val isIdle = session.live?.finished != false && session.runJob?.isActive != true
        if (!isCurrent(authGen, capturedEpoch) || handoffBusyBySession[session.key] == true) return
        handoffBusyBySession[session.key] = true
        handoffErrorBySession.remove(session.key)
        val profileEpoch = sprint.captureProfileEpoch(profile)
        val sessionEpoch = sprint.captureSessionEpoch(session.key)
        scope.launch {
            try {
                val outcome =
                    sprint.withAttachedAuthoritySession(
                        session = session,
                        profile = profile,
                        allowSessionControl = true,
                        authGen = authGen,
                        epoch = profileEpoch,
                        sessionEpoch = sessionEpoch,
                    ) { handle ->
                        sprint.sessionControl.requestSessionHandoff(
                            connection = handle.connection,
                            profile = profile,
                            sessionId = handle.attached.sessionId,
                            platform = platform,
                            configuredPlatforms = configured,
                            isSessionIdle = isIdle,
                            connectionGeneration = handle.connectionGeneration,
                            beforeSend = {
                                if (!isCurrent(authGen, capturedEpoch)) throw CancellationException("账号已切换")
                            },
                        )
                    }
                if (!isCurrent(authGen, capturedEpoch)) return@launch
                when (outcome) {
                    is SessionMutationOutcome.Applied -> {
                        if (outcome.value.state == "failed") {
                            handoffErrorBySession[session.key] = "未能转交，请检查接收平台"
                        } else {
                            onSuccess()
                        }
                    }
                    is SessionMutationOutcome.Rejected -> handoffErrorBySession[session.key] = outcome.reason
                    is SessionMutationOutcome.Conflict -> handoffErrorBySession[session.key] = outcome.reason
                    is SessionMutationOutcome.UnknownOutcome -> handoffErrorBySession[session.key] = "转交结果未知，请先查看接收平台"
                    else -> handoffErrorBySession[session.key] = "当前会话暂不支持渠道转交"
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: ApiException) {
                if (error.httpCode == 401) onUnauthorized(authGen)
                if (isCurrent(authGen, capturedEpoch)) {
                    handoffErrorBySession[session.key] = "未能转交，请检查接收平台"
                }
            } catch (_: Exception) {
                if (isCurrent(authGen, capturedEpoch)) {
                    handoffErrorBySession[session.key] = "转交失败"
                }
            } finally {
                if (isCurrent(authGen, capturedEpoch)) {
                    handoffBusyBySession[session.key] = false
                }
            }
        }
    }

    fun seedReactionsFromHistory(
        sessionKey: String,
        messages: List<ChatMsg>,
    ) {
        val current = reactionsBySession[sessionKey].orEmpty().toMutableMap()
        var changed = false
        for (msg in messages) {
            val rowId = msg.serverId ?: continue
            if (rowId > 0L && msg.reactions.isNotEmpty() && rowId !in current) {
                current[rowId] = msg.reactions.map { it.toReactionItem() }
                changed = true
            }
        }
        if (changed) {
            reactionsBySession[sessionKey] = current
        }
    }

    fun onReactionEvent(signal: MessageReactionSignal) {
        if (!isProfileAllowed(signal.profile) || signal.rowId <= 0L) return
        val targets = matchingSessionKeys(signal.profile, signal.sessionId)
        for (sessionKey in targets) {
            val map = reactionsBySession[sessionKey].orEmpty()
            reactionsBySession[sessionKey] = map + (signal.rowId to signal.reactions)
        }
    }

    fun toggleMessageReaction(
        session: SessionState,
        profile: String,
        rowId: Long,
        emoji: String?,
        authGen: Int,
        onUnauthorized: (Int) -> Unit,
    ) {
        if (rowId <= 0L) return
        val capturedEpoch = boundaryEpoch
        val currentMap = reactionsBySession[session.key].orEmpty()
        val previous = currentMap[rowId].orEmpty()
        val pendingMap = pendingReactionBySession[session.key].orEmpty()
        if (rowId in pendingMap) return
        val targetEmoji = emoji?.trim()?.takeIf(String::isNotEmpty)
        val optimistic =
            if (targetEmoji != null) {
                toggleOptimisticUserReaction(previous, targetEmoji) ?: return
            } else {
                OptimisticReactionToggle(
                    updatedItems = previous.filterNot { it.author.equals("user", ignoreCase = true) },
                    wireEmoji = null,
                )
            }
        reactionsBySession[session.key] = currentMap + (rowId to optimistic.updatedItems)
        pendingReactionBySession[session.key] = pendingMap + (rowId to (optimistic.wireEmoji ?: ""))
        val profileEpoch = sprint.captureProfileEpoch(profile)
        val sessionEpoch = sprint.captureSessionEpoch(session.key)
        scope.launch {
            try {
                val outcome =
                    sprint.withAttachedAuthoritySession(
                        session = session,
                        profile = profile,
                        allowSessionControl = true,
                        authGen = authGen,
                        epoch = profileEpoch,
                        sessionEpoch = sessionEpoch,
                    ) { handle ->
                        trackSessionIdentity(session.key, profile, handle.attached.sessionId)
                        sprint.sessionControl.reactToMessage(
                            connection = handle.connection,
                            profile = profile,
                            sessionId = handle.attached.sessionId,
                            rowId = rowId,
                            emoji = optimistic.wireEmoji,
                            connectionGeneration = handle.connectionGeneration,
                            beforeSend = {
                                if (!isCurrent(authGen, capturedEpoch)) throw CancellationException("账号已切换")
                            },
                        )
                    }
                if (!isCurrent(authGen, capturedEpoch)) return@launch
                when (outcome) {
                    is SessionMutationOutcome.Applied -> {
                        reactionsBySession[session.key] =
                            reactionsBySession[session.key].orEmpty() + (rowId to outcome.value)
                    }
                    else -> {
                        reactionsBySession[session.key] =
                            reactionsBySession[session.key].orEmpty() + (rowId to previous)
                        onToast("回应失败")
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: ApiException) {
                if (error.httpCode == 401) onUnauthorized(authGen)
                if (isCurrent(authGen, capturedEpoch)) {
                    reactionsBySession[session.key] =
                        reactionsBySession[session.key].orEmpty() + (rowId to previous)
                    onToast("回应失败")
                }
            } catch (_: Exception) {
                if (isCurrent(authGen, capturedEpoch)) {
                    reactionsBySession[session.key] =
                        reactionsBySession[session.key].orEmpty() + (rowId to previous)
                    onToast("回应失败")
                }
            } finally {
                if (isCurrent(authGen, capturedEpoch)) {
                    pendingReactionBySession[session.key] = pendingReactionBySession[session.key].orEmpty() - rowId
                }
            }
        }
    }

    // ------------------------------------------------------------------------
    // Session Maintenance: Bulk Delete, Empty Sessions, Foreign Import, Auto-Archive
    // ------------------------------------------------------------------------

    suspend fun bulkDeleteSidebarItems(
        items: List<SessionSidebarItem>,
        runningQualifiedIds: Set<String>,
        authGen: Int,
        onDeleted: (profile: String, deletedRawIds: Set<String>) -> Unit,
        onReview: (profile: String, reportedCount: Int?) -> Unit,
        onUnauthorized: (Int) -> Unit,
    ): Result<Int> {
        val capturedEpoch = boundaryEpoch
        if (!isCurrent(authGen, capturedEpoch)) return Result.failure(ApiException("登录状态已变化", 401))
        val byProfile = LinkedHashMap<String, MutableList<Pair<String, Boolean>>>()
        for (item in items) {
            if (!assessBulkDeleteEligibility(item, null).selectable) return Result.failure(ApiException("所选会话已变化，请重新选择"))
            val (profile, rawId) =
                resolveSidebarPhysicalSessionId(item) ?: return Result.failure(ApiException("无法确认所选会话"))
            if (!isProfileAllowed(profile) || sprint.isPhysicalSessionDenied(profile, rawId)) {
                return Result.failure(ApiException("所选会话暂不可用"))
            }
            byProfile.getOrPut(profile) { mutableListOf() }.add(rawId to item.cloudPinned)
        }
        if (byProfile.isEmpty()) return Result.failure(ApiException("未找到可删除的会话"))
        var totalDeleted = 0
        val epochs = byProfile.keys.associateWith(sprint::captureProfileEpoch)
        for ((profile, pairs) in byProfile) {
            fun current() =
                isCurrent(authGen, capturedEpoch) && isProfileAllowed(profile) && epochs[profile] == sprint.captureProfileEpoch(profile)
            if (!current()) return Result.failure(ApiException("账号或 Bot 已变化，已停止后续删除"))
            val ids = pairs.map { it.first }.distinct()
            val pinnedIds = pairs.filter { it.second }.mapTo(mutableSetOf()) { it.first }
            val runningIds =
                runningQualifiedIds
                    .filter { it.sessionProfile() == profile }
                    .mapTo(mutableSetOf()) { it.rawSessionId() }
            try {
                when (
                    val outcome =
                        sprint.sessionControl.bulkDeleteSessions(
                            profile = profile,
                            sessionIds = ids,
                            pinnedSessionIds = pinnedIds,
                            runningSessionIds = runningIds,
                            beforeSend = {
                                if (!current()) throw CancellationException("账号或 Bot 已切换")
                            },
                        )
                ) {
                    is SessionMutationOutcome.Applied -> {
                        if (!current()) return Result.failure(ApiException("账号或 Bot 已变化，请重新核对"))
                        totalDeleted += outcome.value.deletedCount
                        if (outcome.value.deletedIds.size != outcome.value.deletedCount || outcome.value.skippedRunningIds.isNotEmpty()) {
                            onReview(profile, outcome.value.deletedCount)
                        }
                        if (outcome.value.deletedIds.isNotEmpty()) {
                            libraryIndex.removeSessions(profile, outcome.value.deletedIds)
                            refreshLibraryArtifacts()
                            onDeleted(profile, outcome.value.deletedIds)
                        }
                    }
                    is SessionMutationOutcome.UnknownOutcome -> {
                        if (current()) onReview(profile, null)
                        return Result.failure(ApiException("删除结果待核实，请先刷新列表", maybeAccepted = true))
                    }
                    is SessionMutationOutcome.Rejected -> return Result.failure(ApiException(outcome.reason))
                    else -> return Result.failure(ApiException("批量删除暂不可用"))
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: ApiException) {
                if (error.httpCode == 401 && current()) onUnauthorized(authGen)
                return Result.failure(error)
            } catch (error: Exception) {
                return Result.failure(error)
            }
        }
        return Result.success(totalDeleted)
    }

    fun cleanupTarget(profile: String?, authGen: Int): EmptySessionTarget? {
        if (profile == null || !isCurrentAuth(authGen) || !isProfileAllowed(profile)) return null
        val grant = directoryGrant(profile) ?: return null
        return EmptySessionTarget(profile, accountKey, authGen, grant, boundaryEpoch)
    }

    private suspend fun cleanUpRequest(
        target: EmptySessionTarget,
        onUnauthorized: (Int) -> Unit,
        request: suspend (() -> Unit) -> Int,
    ): Result<Int> {
        val captured = boundaryEpoch
        fun current() = isCurrent(target.authGen, captured) && target == cleanupTarget(target.profile, target.authGen)
        fun checkAccess() {
            if (!current()) throw ApiException("当前 Bot 不可用", 403)
        }
        return try {
            checkAccess()
            val count = request(::checkAccess)
            checkAccess()
            Result.success(count)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            if (error is ApiException && error.httpCode == 401 && current()) onUnauthorized(target.authGen)
            Result.failure(error)
        }
    }

    suspend fun countEmptySessions(
        target: EmptySessionTarget,
        onUnauthorized: (Int) -> Unit,
    ) = cleanUpRequest(target, onUnauthorized) { check ->
        when (val res = sprint.sessionControl.emptySessionCount(target.profile, beforeSend = check)) {
            is CachedProbeResult.Available -> res.value
            is CachedProbeResult.TransientFailure -> throw res.error
            is CachedProbeResult.Unsupported -> throw ApiException("当前服务器不支持清理空会话", 501)
            is CachedProbeResult.Denied -> throw ApiException(res.reason, 403)
            is CachedProbeResult.ResourceUnavailable -> throw ApiException(res.reason)
        }
    }

    suspend fun deleteEmptySessions(
        target: EmptySessionTarget,
        knownCount: Int,
        onUnauthorized: (Int) -> Unit,
    ) = cleanUpRequest(target, onUnauthorized) { check ->
        when (val result = sprint.sessionControl.deleteEmptySessions(target.profile, knownCount, beforeSend = check)) {
            is SessionMutationOutcome.Applied -> result.value
            is SessionMutationOutcome.Rejected -> throw ApiException(result.reason)
            is SessionMutationOutcome.UnknownOutcome -> throw ApiException(result.reason, maybeAccepted = true)
            else -> throw ApiException("当前服务器不支持清理空会话", 501)
        }
    }

    fun loadForeignSessions(
        profile: String,
        source: String?,
        authGen: Int,
        onUnauthorized: (Int) -> Unit,
    ) {
        val capturedEpoch = boundaryEpoch
        if (!isCurrent(authGen, capturedEpoch) || !isProfileAllowed(profile)) return
        scope.launch {
            foreignSessionsLoading = true
            foreignSessionsError = null
            try {
                when (val result = sprint.sessionControl.listForeignSessions(profile = profile, source = source)) {
                    is CachedProbeResult.Available -> {
                        if (!isCurrent(authGen, capturedEpoch)) return@launch
                        foreignImportSupported = true
                        foreignSessions = result.value.items
                    }
                    is CachedProbeResult.Unsupported -> {
                        if (!isCurrent(authGen, capturedEpoch)) return@launch
                        foreignImportSupported = false
                        foreignSessions = emptyList()
                        foreignSessionsError = "当前服务器暂不支持外部会话导入"
                    }
                    is CachedProbeResult.Denied -> {
                        if (!isCurrent(authGen, capturedEpoch)) return@launch
                        foreignSessionsError = result.reason
                    }
                    is CachedProbeResult.ResourceUnavailable -> {
                        if (!isCurrent(authGen, capturedEpoch)) return@launch
                        foreignSessionsError = result.reason
                    }
                    is CachedProbeResult.TransientFailure -> {
                        if (result.error is ApiException && result.error.httpCode == 401) {
                            onUnauthorized(authGen)
                        } else if (isCurrent(authGen, capturedEpoch)) {
                            foreignSessionsError = "无法读取外部会话列表"
                        }
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: ApiException) {
                if (error.httpCode == 401) onUnauthorized(authGen)
                if (isCurrent(authGen, capturedEpoch)) {
                    foreignSessionsError = "无法读取外部会话列表"
                }
            } catch (_: Exception) {
                if (isCurrent(authGen, capturedEpoch)) {
                    foreignSessionsError = "无法读取外部会话列表"
                }
            } finally {
                if (isCurrent(authGen, capturedEpoch)) {
                    foreignSessionsLoading = false
                }
            }
        }
    }

    suspend fun previewForeignSession(
        profile: String,
        foreignId: String,
        authGen: Int,
        onUnauthorized: (Int) -> Unit,
    ): Result<ForeignSessionPreviewData> {
        val capturedEpoch = boundaryEpoch
        if (!isCurrent(authGen, capturedEpoch) || !isProfileAllowed(profile)) {
            return Result.failure(ApiException("登录状态已变化", 401))
        }
        return when (val result = sprint.sessionControl.previewForeignSession(profile = profile, foreignId = foreignId)) {
            is CachedProbeResult.Available -> Result.success(result.value)
            is CachedProbeResult.TransientFailure -> {
                if (result.error is ApiException && result.error.httpCode == 401) onUnauthorized(authGen)
                Result.failure(result.error)
            }
            is CachedProbeResult.Denied -> Result.failure(ApiException(result.reason))
            is CachedProbeResult.ResourceUnavailable -> Result.failure(ApiException(result.reason))
            is CachedProbeResult.Unsupported -> Result.failure(ApiException("当前服务器暂不支持预览外部会话"))
        }
    }

    suspend fun importForeignSession(
        profile: String,
        foreignId: String,
        authGen: Int,
        onUnauthorized: (Int) -> Unit,
    ): Result<String> {
        val capturedEpoch = boundaryEpoch
        if (!isCurrent(authGen, capturedEpoch) || !isProfileAllowed(profile)) {
            return Result.failure(ApiException("登录状态已变化", 401))
        }
        return try {
            when (
                val outcome =
                    sprint.sessionControl.importForeignSession(
                        profile = profile,
                        foreignId = foreignId,
                        beforeSend = {
                            if (!isCurrent(authGen, capturedEpoch)) throw CancellationException("账号已切换")
                        },
                    )
            ) {
                is SessionMutationOutcome.Applied -> {
                    if (isCurrent(authGen, capturedEpoch)) {
                        foreignSessions =
                            foreignSessions.map { row ->
                                if (row.id == foreignId) row.copy(alreadyImported = true) else row
                            }
                    }
                    Result.success(outcome.value.sessionId)
                }
                is SessionMutationOutcome.Rejected -> Result.failure(ApiException(outcome.reason))
                else -> Result.failure(ApiException("导入失败"))
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: ApiException) {
            if (error.httpCode == 401) onUnauthorized(authGen)
            Result.failure(error)
        } catch (error: Exception) {
            Result.failure(error)
        }
    }

    // ------------------------------------------------------------------------
    // Library Artifact Indexing (Account-isolated, zero host-path scraping)
    // ------------------------------------------------------------------------

    fun indexSessionMessages(
        profile: String,
        sessionId: String,
        sessionTitle: String,
        messages: List<ChatMsg>,
    ) {
        if (!isProfileAllowed(profile) || sessionId.isBlank() || messages.isEmpty()) return
        val committed = messages.filter { it.role == "assistant" && it.completedReply && it.serverId != null && it.nativeFailure == null }
        if (committed.isEmpty()) return
        val mapped =
            committed.map { msg ->
                SessionMessage(
                    role = msg.role,
                    content = msg.plainText,
                    timestamp = null,
                    serverId = msg.serverId,
                    orderedParts = msg.parts,
                    reactions = msg.reactions,
                )
            }
        val generation = currentAuthGeneration()
        val epoch = boundaryEpoch
        val rawId = sessionId.rawSessionId()
        if (sprint.isPhysicalSessionDenied(profile, rawId)) return
        scope.launch {
            val deliveries =
                withContext(Dispatchers.Default) {
                    libraryIndex.sessionDeliveries(
                        profile = profile,
                        sessionId = rawId,
                        sessionTitle = sessionTitle,
                        messages = mapped,
                        deliveryTimes = committed.filter { it.sentAt > 0 }.associate { requireNotNull(it.serverId) to it.sentAt },
                    )
                }
            if (!isCurrent(generation, epoch) || !isProfileAllowed(profile) || sprint.isPhysicalSessionDenied(profile, rawId)) {
                return@launch
            }
            if (libraryIndex.recordDeliveries(deliveries)) refreshLibraryArtifacts()
            val grant = directoryGrant(profile) ?: return@launch

            fun verify() {
                if (!isCurrent(generation, epoch) ||
                    !isProfileAllowed(profile) ||
                    directoryGrant(profile) != grant ||
                    sprint.isPhysicalSessionDenied(profile, rawId)
                ) {
                    throw ApiException("文件来源已不可访问", 403)
                }
            }
            confirmedDeliveries.resolve(
                committed,
                profile,
                rawId,
                sessionTitle,
                ::verify,
                latest = {
                    val page = api.getSessionMessagesOutcome(rawId, profile, limit = 100, toolPreviewChars = 10_000)
                    if (page is SessionMessagesOutcome.Success) mapHistory(page.messages) else emptyList()
                },
                expand = { row -> sprint.sessionControl.expandMessage(profile, rawId, row, beforeSend = ::verify) },
                add = { files -> if (libraryIndex.recordDeliveries(files)) refreshLibraryArtifacts() },
            )
        }
    }

    fun refreshLibraryArtifacts() {
        libraryArtifacts = libraryIndex.all()
    }

    // ------------------------------------------------------------------------
    // Strict Boundary & Revoked-Profile Isolation
    // ------------------------------------------------------------------------

    fun retainAuthorizedProfiles(authorizedProfiles: Set<String>) {
        usage.retain(authorizedProfiles)
        libraryIndex.retainProfiles(authorizedProfiles)
        refreshLibraryArtifacts()
        handoffPlatformsByProfile.keys.toList().forEach { profile ->
            if (profile !in authorizedProfiles) handoffPlatformsByProfile.remove(profile)
        }
        val revokedSessionKeys =
            sessionProfileByKey.entries
                .filter { it.value !in authorizedProfiles }
                .map { it.key }
        revokedSessionKeys.forEach { key ->
            sessionProfileByKey.remove(key)
            sessionCanonicalIdByKey.remove(key)
            moaProgressBySession.remove(key)
            moaReferencesBySession.remove(key)
            moaAggregatorBySession.remove(key)
            backgroundTasksBySession.remove(key)
            reactionsBySession.remove(key)
            pendingReactionBySession.remove(key)
            handoffBusyBySession.remove(key)
            handoffErrorBySession.remove(key)
        }
    }

    fun clearForAccountBoundary(cacheDir: File = appContext.cacheDir) {
        boundaryEpoch++
        lastProbedCapabilitiesScope = null
        confirmedDeliveries.clear()
        resetVoiceForSessionSwitch()
        voiceUnavailable.clear()
        cleanupVoiceDictationCache(cacheDir)
        ListeningServerTtsBridge.clearForAccountSwitch(cacheDir)
        splitState = splitState.resetForAccountChange("")
        kanbanAvailable = false
        kanbanSnapshot = KanbanBoardSnapshot()
        usage.clear()
        serverReads.clear()
        foreignSessions = emptyList()
        foreignImportSupported = true
        foreignSessionsLoading = false
        foreignSessionsError = null
        analytics.clearPreviewCache()
        backgroundCorrelator.clear()
        sprint.sessionControl.clearForeignSessionAllowlist()
        inFlightExternalPreviews.clear()
        failedExternalPreviews.clear()
        externalPreviews.clear()
        moaProgressBySession.clear()
        moaReferencesBySession.clear()
        moaAggregatorBySession.clear()
        backgroundTasksBySession.clear()
        reactionsBySession.clear()
        pendingReactionBySession.clear()
        handoffPlatformsByProfile.clear()
        handoffBusyBySession.clear()
        handoffErrorBySession.clear()
        sessionProfileByKey.clear()
        sessionCanonicalIdByKey.clear()
    }

    private fun matchingSessionKeys(
        profile: String,
        canonicalSessionId: String,
    ): List<String> =
        sessionCanonicalIdByKey.entries
            .filter { (key, sid) ->
                sessionProfileByKey[key] == profile &&
                    (sid == canonicalSessionId || sid.rawSessionId() == canonicalSessionId.rawSessionId())
            }.map { it.key }
}
