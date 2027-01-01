package app.hermes.android

import android.content.res.Resources

import android.Manifest
import android.content.SharedPreferences
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

internal fun buildVoiceConfigPatch(
    mode: LiveVoiceChatMode,
    sttProvider: String,
    ttsProvider: String,
    geminiModel: String,
    elevenLabsVoiceId: String,
): JSONObject =
    JSONObject().apply {
        val voice =
            JSONObject().apply {
                put("voice_chat_mode", mode.wireValue)
                if (geminiModel.isNotBlank()) {
                    put("gemini_live", JSONObject().put("model", geminiModel.trim()))
                }
            }
        put("voice", voice)
        if (sttProvider.isNotBlank()) {
            put("stt", JSONObject().put("provider", sttProvider.trim()))
        }
        val tts =
            JSONObject().apply {
                if (ttsProvider.isNotBlank()) put("provider", ttsProvider.trim())
                if (elevenLabsVoiceId.isNotBlank()) {
                    put("elevenlabs", JSONObject().put("voice_id", elevenLabsVoiceId.trim()))
                }
            }
        if (tts.length() > 0) put("tts", tts)
    }

internal data class PersistedLiveVoicePrefs(
    val mode: LiveVoiceChatMode? = null,
    val sttProvider: String? = null,
    val ttsProvider: String? = null,
    val geminiModel: String? = null,
    val geminiVoice: String? = null,
    val elevenLabsVoiceId: String? = null,
)

internal class LiveVoicePrefsStore(
    private val prefs: SharedPreferences,
    private val profile: String,
) {
    private val keyPrefix = "live_voice.${profile.trim()}."

    fun load(): PersistedLiveVoicePrefs =
        PersistedLiveVoicePrefs(
            mode = prefs.getString("${keyPrefix}mode", null)?.let(LiveVoiceChatMode::fromWire),
            sttProvider = prefs.getString("${keyPrefix}stt", null)?.takeIf(String::isNotBlank),
            ttsProvider = prefs.getString("${keyPrefix}tts", null)?.takeIf(String::isNotBlank),
            geminiModel = prefs.getString("${keyPrefix}gemini_model", null)?.takeIf(String::isNotBlank),
            geminiVoice = prefs.getString("${keyPrefix}gemini_voice", null)?.takeIf(String::isNotBlank),
            elevenLabsVoiceId = prefs.getString("${keyPrefix}elevenlabs_voice", null)?.takeIf(String::isNotBlank),
        )

    fun save(
        mode: LiveVoiceChatMode,
        sttProvider: String,
        ttsProvider: String,
        geminiModel: String,
        elevenLabsVoiceId: String,
        geminiVoice: String = "",
    ) {
        prefs
            .edit()
            .putString("${keyPrefix}mode", mode.wireValue)
            .putString("${keyPrefix}stt", sttProvider.trim())
            .putString("${keyPrefix}tts", ttsProvider.trim())
            .putString("${keyPrefix}gemini_model", geminiModel.trim())
            .putString("${keyPrefix}gemini_voice", geminiVoice.trim())
            .putString("${keyPrefix}elevenlabs_voice", elevenLabsVoiceId.trim())
            .apply()
    }
}

internal suspend fun collectChainedVoiceReplyFromEvents(
    events: ReceiveChannel<JSONObject>,
    targetSessionId: String,
    targetAdmissionId: String? = null,
    timeoutMs: Long = 90_000L,
): String? =
    withTimeoutOrNull(timeoutMs) {
        val deltas = StringBuilder()
        for (raw in events) {
            val ev = NativeEvent.read(raw)
            if (ev.sessionId.isNotBlank() && ev.sessionId != targetSessionId) continue
            if (!targetAdmissionId.isNullOrBlank() && ev.admissionId.isNotBlank() && ev.admissionId != targetAdmissionId) {
                continue
            }
            when (ev.type) {
                "message.delta" -> {
                    val chunk = if (ev.payload.isNull("text")) "" else ev.payload.optString("text", "")
                    if (chunk.isNotEmpty()) deltas.append(chunk)
                }
                "message.complete" -> {
                    val wireText = ev.payload.nativeText("text").ifEmpty { ev.payload.nativeText("content") }
                    val finalReply = wireText.ifBlank { deltas.toString() }.trim()
                    return@withTimeoutOrNull finalReply.ifEmpty { null }
                }
                "error" -> {
                    val partial = deltas.toString().trim()
                    return@withTimeoutOrNull partial.ifEmpty { null }
                }
            }
        }
        deltas.toString().trim().ifEmpty { null }
    }

internal suspend fun executeChainedVoiceTurn(
    gateway: NativeGateway,
    profile: String,
    sessionId: String?,
    transcript: String,
    timeoutMs: Long = 90_000L,
    onSessionResolved: (String) -> Unit = {},
): String? {
    val cleanTranscript = transcript.trim()
    if (cleanTranscript.isEmpty()) return null
    val handle = gateway.withProfile(profile).open(receivePrompts = false)
    return try {
        val attachment =
            attachNative(
                connection = handle,
                sessionId = sessionId,
                requestId = Api.newIdempotencyKey(),
            )
        onSessionResolved(attachment.sessionId)
        val submitParams =
            if (handle.contract == NativeChatContract.SessionAuthority) {
                JSONObject()
                    .put("session_id", attachment.sessionId)
                    .put("submission_id", Api.newIdempotencyKey())
                    .put("text", cleanTranscript)
            } else {
                desktopSubmitParams(attachment.sessionId, cleanTranscript)
            }
        val submitReply = handle.call("prompt.submit", submitParams)
        val admissionId = submitReply.clean("admission_id").takeIf(String::isNotBlank)
        collectChainedVoiceReplyFromEvents(
            events = handle.events,
            targetSessionId = attachment.sessionId,
            targetAdmissionId = admissionId,
            timeoutMs = timeoutMs,
        )
    } finally {
        handle.close()
    }
}

internal fun checkLiveVoicePreSendNetwork(
    services: ServiceAvailability,
    profile: String,
    targetEngine: LiveVoiceChatMode,
    resources: Resources? = null,
): String? {
    val isLoopback = services.instancePath == ServicePath.LOOPBACK
    val route = services.network
    val externalVendor = targetEngine != LiveVoiceChatMode.CHAINED
    if (route.blocked && (!isLoopback || externalVendor)) {
        return "系统限制了应用网络访问，无法发起实时语音"
    }
    if (!isLoopback && route.disconnected) {
        return "当前网络已断开，无法发起实时语音；联网后不会自动重拨"
    }
    if (externalVendor && route.disconnected) {
        return "当前设备离线，无法直连外部实时语音服务；联网后不会自动重拨"
    }
    val target = services.rest("/api/audio/voice-live/session", "POST", profile)
    val state = services.state(target)
    if (state.issue == ServiceIssue.RATE_LIMITED && state.retryAtMs != null) {
        return resources
            ?.let { serverRetryHint(it, state.retryAtMs) }
            ?.let { "语音服务限流中。$it。" }
            ?: "语音服务请求过于频繁，请稍后再试"
    }
    return null
}

internal fun shouldTearDownLiveVoiceOnStop(
    creatingSession: Boolean,
    phase: LiveVoiceCallPhase,
): Boolean = creatingSession || phase !in setOf(LiveVoiceCallPhase.IDLE, LiveVoiceCallPhase.ENDED, LiveVoiceCallPhase.ERROR)

internal class LiveVoiceMicRequest<T>(
    private val owner: LiveVoiceOwnerScope,
    private val sessionId: String?,
    plan: T,
) {
    private var pending: T? = plan

    fun take(
        current: LiveVoiceOwnerScope?,
        currentSessionId: String?,
        result: Boolean?,
        actual: RuntimePermissionState,
    ): T? {
        val plan = pending
        pending = null
        return plan?.takeIf {
            owner.matches(current) && sessionId == currentSessionId && result == true && actual == RuntimePermissionState.GRANTED
        }
    }
}

@Composable
internal fun ParityLiveVoiceRoute(
    api: Api,
    accountKey: String,
    serverLabel: String,
    profile: String,
    sessionId: String?,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    val client =
        remember(api) {
            runCatching { LiveVoiceClient(api.origin, api.authenticatedHttpClient, services = { api.services }) }.getOrNull()
        }
    if (client == null) {
        ParityOriginNoticeScreen("实时全双工语音通话", onBack)
        return
    }
    val handshake = remember(client) { LiveVoiceHandshake(client) }
    val prefsStore =
        remember(accountKey, profile) {
            LiveVoicePrefsStore(context.accountPreferences("live_voice_prefs", accountKey), profile)
        }
    val capturedAuthGen = remember(api, accountKey, profile) { api.nativeGateway.authenticationGeneration }
    val expectedOwner =
        remember(api, accountKey, profile, capturedAuthGen) {
            LiveVoiceOwnerScope(
                serverOrigin = api.origin.toString(),
                accountKey = accountKey,
                authGeneration = capturedAuthGen,
                profile = profile,
            )
        }

    fun currentOwnerScope(): LiveVoiceOwnerScope? {
        if (api.identity == null) return null
        val known = api.nativeGateway.knownDirectory
        if (known != null && profile !in known.profiles) return null
        return LiveVoiceOwnerScope(
            serverOrigin = api.origin.toString(),
            accountKey = accountKey,
            authGeneration = api.nativeGateway.authenticationGeneration,
            profile = profile,
        )
    }

    val chainedSession = remember(client, expectedOwner, sessionId) { AtomicReference(sessionId) }
    val callSession = remember(client, expectedOwner) { AtomicReference(chainedSession) }
    val mediaSession =
        remember(api, api.services, context, expectedOwner) {
            LiveVoiceMediaSession(
                services = api.services,
                context = context.applicationContext,
                origin = api.origin,
                authenticatedClient = api.authenticatedHttpClient,
                nativeGateway = api.nativeGateway,
                onChainedUserTurn = { turnProfile, sid, transcript ->
                    val target = callSession.get()
                    executeChainedVoiceTurn(
                        gateway = api.nativeGateway,
                        profile = turnProfile,
                        sessionId = target.get() ?: sid,
                        transcript = transcript,
                        onSessionResolved = { resolved -> target.set(resolved) },
                    )
                },
            )
        }
    val mediaSnapshot by mediaSession.state.collectAsState()
    var capabilitySnapshot by remember(client, profile) { mutableStateOf<LiveVoiceCapabilitySnapshot?>(null) }
    var uiState by remember(client, profile) {
        val persisted = prefsStore.load()
        mutableStateOf(
            LiveVoiceCallUiState(
                serverLabel = serverLabel,
                profile = profile,
                selectedMode = persisted.mode ?: LiveVoiceChatMode.AUTO,
                selectedSttProvider = persisted.sttProvider ?: VoiceSttProvider.LOCAL.wireValue,
                selectedTtsProvider = persisted.ttsProvider ?: VoiceTtsProvider.EDGE.wireValue,
                selectedGeminiModel = persisted.geminiModel.orEmpty(),
                selectedGeminiVoice = persisted.geminiVoice.orEmpty(),
                selectedElevenLabsVoiceId = persisted.elevenLabsVoiceId.orEmpty(),
                loading = true,
            ),
        )
    }
    val activeReleaseRef = remember(client, profile) { LiveVoiceActiveReleaseRef() }
    val dialGeneration = remember(client, profile) { AtomicLong(0L) }
    val startJobRef = remember(client, profile) { AtomicReference<Job?>(null) }
    val cancelledDuringStart = remember(client, profile) { AtomicBoolean(false) }
    val refreshGeneration = remember(client, profile) { AtomicLong(0L) }
    var creatingSession by remember(client, profile) { mutableStateOf(false) }
    // A changed owner or chat discards the intent, including A -> B -> A. Only the launcher reservation survives recreation.
    val micOwner = remember(client, expectedOwner, sessionId) { Any() }
    var pendingStart by remember(micOwner) { mutableStateOf<LiveVoiceStartPlan.Ready?>(null) }
    var pendingConfirmedPlan by remember(micOwner) { mutableStateOf<LiveVoiceMicRequest<LiveVoiceStartPlan.Ready>?>(null) }
    var awaitingMicResult by rememberSaveable { mutableStateOf(false) }
    var micPermission by remember(context) { mutableStateOf(context.microphonePermission()) }
    val micGranted = micPermission == RuntimePermissionState.GRANTED
    val micPermanentlyDenied =
        micPermission == RuntimePermissionState.PERMANENTLY_DENIED || micPermission == RuntimePermissionState.UNAVAILABLE

    fun releaseHandleAsync(handle: LiveVoiceReleaseHandle?) {
        if (handle == null || !handle.applicable) return
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            cancellableRunCatching { handle.releaseOnce(currentOwner = ::currentOwnerScope) }
        }
    }

    fun releaseActiveHandleAsync(
        expected: LiveVoiceReleaseHandle? = null,
        generation: Long? = null,
    ) {
        val handle =
            when {
                expected != null -> activeReleaseRef.takeIfSame(expected)
                generation != null -> activeReleaseRef.takeForGeneration(generation)
                else -> activeReleaseRef.current()?.let { activeReleaseRef.takeForGeneration(it.generation) }
            }
        releaseHandleAsync(handle)
    }

    fun endOrCancelActiveCall(reason: String) {
        pendingStart = null
        pendingConfirmedPlan = null
        dialGeneration.incrementAndGet()
        cancelledDuringStart.set(true)
        startJobRef.getAndSet(null)?.cancel()
        creatingSession = false
        mediaSession.stop(reason)
        releaseActiveHandleAsync()
    }

    fun checkPreSendNetworkAllowed(targetEngine: LiveVoiceChatMode): String? =
        checkLiveVoicePreSendNetwork(
            services = api.services,
            profile = profile,
            targetEngine = targetEngine,
            resources = resources,
        )

    fun persistVoiceSelection(next: LiveVoiceCallUiState) {
        prefsStore.save(
            mode = next.selectedMode,
            sttProvider = next.selectedSttProvider,
            ttsProvider = next.selectedTtsProvider,
            geminiModel = next.selectedGeminiModel,
            elevenLabsVoiceId = next.selectedElevenLabsVoiceId,
            geminiVoice = next.selectedGeminiVoice,
        )
        val isLoopback = api.services.instancePath == ServicePath.LOOPBACK
        val route = api.services.network
        if (!expectedOwner.matches(currentOwnerScope()) || (!isLoopback && (route.blocked || route.disconnected))) {
            return
        }
        scope.launch {
            if (!expectedOwner.matches(currentOwnerScope())) return@launch
            cancellableRunCatching {
                client.updateVoiceConfig(
                    mode = next.selectedMode,
                    sttProvider = next.selectedSttProvider,
                    ttsProvider = next.selectedTtsProvider,
                    geminiModel = next.selectedGeminiModel.ifBlank { null },
                    elevenLabsVoiceId = next.selectedElevenLabsVoiceId.ifBlank { null },
                    profile = profile,
                )
            }
        }
    }

    fun launchConfirmedPlan(plan: LiveVoiceStartPlan.Ready) {
        if (creatingSession) return
        if (!expectedOwner.matches(currentOwnerScope())) {
            uiState = uiState.copy(error = "当前账号或连接已切换，请重新发起通话")
            return
        }
        val netProblem = checkPreSendNetworkAllowed(plan.targetEngine)
        if (netProblem != null) {
            uiState = uiState.copy(error = netProblem)
            return
        }
        val myDialGen = dialGeneration.incrementAndGet()
        cancelledDuringStart.set(false)
        creatingSession = true
        pendingStart = null
        uiState = uiState.copy(error = null)
        val job =
            scope.launch {
                var callReleaseHandle: LiveVoiceReleaseHandle? = null
                try {
                    when (plan.targetEngine) {
                        LiveVoiceChatMode.GPT_LIVE -> {
                            mediaSession.openAndStartGptLive(
                                owner = expectedOwner,
                                currentOwner = ::currentOwnerScope,
                                handshake = handshake,
                                plan = plan,
                                userConfirmedStart = true,
                                scope = scope,
                                isCancelledBeforeReturn = { cancelledDuringStart.get() || dialGeneration.get() != myDialGen },
                                onReleaseHandleReady = { handle ->
                                    callReleaseHandle = handle
                                    val installed = activeReleaseRef.install(myDialGen, handle) { dialGeneration.get() }
                                    if (!installed) {
                                        releaseHandleAsync(handle)
                                    }
                                },
                                onEnded = {
                                    val target = callReleaseHandle
                                    if (target != null) {
                                        releaseActiveHandleAsync(expected = target)
                                    } else {
                                        releaseActiveHandleAsync(generation = myDialGen)
                                    }
                                },
                            )
                        }
                        else -> {
                            val outcome =
                                handshake.openSession(
                                    owner = expectedOwner,
                                    currentOwner = ::currentOwnerScope,
                                    plan = plan,
                                    userConfirmedStart = true,
                                    geminiModel = uiState.selectedGeminiModel.ifBlank { null },
                                    geminiVoice = uiState.selectedGeminiVoice.ifBlank { null },
                                    isCancelledBeforeReturn = { cancelledDuringStart.get() || dialGeneration.get() != myDialGen },
                                )
                            callReleaseHandle = outcome.releaseHandle
                            val installed = activeReleaseRef.install(myDialGen, outcome.releaseHandle) { dialGeneration.get() }
                            if (!installed ||
                                outcome.releasedOnLateCancel != null ||
                                cancelledDuringStart.get() ||
                                dialGeneration.get() != myDialGen ||
                                !expectedOwner.matches(currentOwnerScope())
                            ) {
                                if (installed) {
                                    releaseActiveHandleAsync(expected = outcome.releaseHandle)
                                } else {
                                    releaseHandleAsync(outcome.releaseHandle)
                                }
                                return@launch
                            }
                            callSession.set(chainedSession)
                            mediaSession.start(
                                grant = outcome.grant,
                                profile = profile,
                                chatSessionId = sessionId,
                                scope = scope,
                                onEnded = { releaseActiveHandleAsync(expected = outcome.releaseHandle) },
                            )
                        }
                    }
                } catch (cancelled: CancellationException) {
                    val target = callReleaseHandle
                    if (target != null) {
                        releaseActiveHandleAsync(expected = target)
                    } else {
                        releaseActiveHandleAsync(generation = myDialGen)
                    }
                    throw cancelled
                } catch (err: Exception) {
                    val target = callReleaseHandle
                    if (target != null) {
                        releaseActiveHandleAsync(expected = target)
                    } else {
                        releaseActiveHandleAsync(generation = myDialGen)
                    }
                    val msg = err.message?.let(::sanitizeLiveVoiceErrorMessage)?.takeIf { it.isNotBlank() } ?: "无法发起实时语音"
                    uiState = uiState.copy(error = msg)
                } finally {
                    if (dialGeneration.get() == myDialGen) {
                        creatingSession = false
                    }
                }
            }
        startJobRef.set(job)
    }

    val hasActivityResultRegistry = LocalActivityResultRegistryOwner.current != null
    val micPermissionLauncher =
        if (hasActivityResultRegistry) {
            rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { results ->
                context.recordMicrophoneResult(results)
                val actual = context.microphonePermission()
                micPermission = actual
                if (!awaitingMicResult) return@rememberLauncherForActivityResult
                awaitingMicResult = false
                val request = pendingConfirmedPlan ?: return@rememberLauncherForActivityResult
                pendingConfirmedPlan = null
                val owner = currentOwnerScope()
                if (!expectedOwner.matches(owner)) return@rememberLauncherForActivityResult
                val queued = request.take(owner, sessionId, results[Manifest.permission.RECORD_AUDIO], actual)
                if (queued != null) {
                    uiState = uiState.copy(error = null)
                    launchConfirmedPlan(queued)
                } else if (actual == RuntimePermissionState.GRANTED) {
                    uiState = uiState.copy(error = "授权请求已中断，请重新发起通话")
                } else {
                    uiState =
                        uiState.copy(
                            error =
                                if (actual == RuntimePermissionState.PERMANENTLY_DENIED) {
                                    "麦克风权限已被拒绝且不再弹窗，请前往系统设置开启后返回"
                                } else {
                                    "需要麦克风权限才能发起实时语音通话"
                                },
                        )
                }
            }
        } else {
            null
        }

    fun requestMicAndLaunch(plan: LiveVoiceStartPlan.Ready) {
        if (awaitingMicResult || creatingSession) return
        if (!expectedOwner.matches(currentOwnerScope())) {
            uiState = uiState.copy(error = "当前账号或连接已切换，请重新发起通话")
            return
        }
        val actual = context.microphonePermission()
        micPermission = actual
        if (actual == RuntimePermissionState.GRANTED) {
            launchConfirmedPlan(plan)
            return
        }
        if (actual == RuntimePermissionState.PERMANENTLY_DENIED) {
            uiState = uiState.copy(error = "麦克风权限已被拒绝且不再弹窗，请前往系统设置开启后返回")
            return
        }
        val launcher = micPermissionLauncher
        if (launcher == null) {
            pendingConfirmedPlan = null
            micPermission = RuntimePermissionState.UNAVAILABLE
            uiState = uiState.copy(error = "无法拉起麦克风权限授权界面，请前往系统设置开启权限")
            return
        }
        pendingConfirmedPlan = LiveVoiceMicRequest(expectedOwner, sessionId, plan)
        awaitingMicResult = true
        try {
            launcher.launch(arrayOf(Manifest.permission.RECORD_AUDIO))
        } catch (_: RuntimeException) {
            awaitingMicResult = false
            pendingConfirmedPlan = null
            micPermission = RuntimePermissionState.UNAVAILABLE
            uiState = uiState.copy(error = "无法拉起麦克风权限授权界面，请前往系统设置开启权限")
        }
    }

    fun refresh() {
        if (!expectedOwner.matches(currentOwnerScope())) return
        val isLoopback = api.services.instancePath == ServicePath.LOOPBACK
        val route = api.services.network
        if (!isLoopback && (route.blocked || route.disconnected)) {
            refreshGeneration.incrementAndGet()
            uiState =
                uiState.copy(
                    loading = false,
                    error = if (route.blocked) "系统已限制应用联网，无法读取语音服务状态" else "网络未连接，无法读取语音服务状态",
                )
            return
        }
        val seq = refreshGeneration.incrementAndGet()
        scope.launch {
            uiState = uiState.copy(loading = true, error = null)
            cancellableRunCatching {
                val snap = handshake.inspectCapabilities(expectedOwner, ::currentOwnerScope)
                val gemini = cancellableRunCatching { client.listGeminiLiveModels(profile) }.getOrDefault(emptyList())
                val eleven = cancellableRunCatching { client.listElevenLabsVoices(profile) }.getOrDefault(emptyList())
                val persisted = prefsStore.load()
                if (seq != refreshGeneration.get() || !expectedOwner.matches(currentOwnerScope())) return@launch
                capabilitySnapshot = snap
                uiState =
                    uiState.copy(
                        config =
                            uiState.config.copy(
                                voiceChatMode = snap.status.configuredMode,
                                bargeInSupported = snap.status.bargeInSupported,
                            ),
                        status = snap.status,
                        selectedMode = persisted.mode ?: snap.status.configuredMode,
                        selectedSttProvider = persisted.sttProvider ?: uiState.selectedSttProvider,
                        selectedTtsProvider = persisted.ttsProvider ?: uiState.selectedTtsProvider,
                        selectedGeminiModel = persisted.geminiModel ?: snap.status.activeModel.orEmpty(),
                        selectedGeminiVoice =
                            persisted.geminiVoice
                                ?: snap.status.activeVoice
                                    .takeIf { snap.status.resolvedEngine == LiveVoiceChatMode.GEMINI_LIVE }
                                    .orEmpty(),
                        selectedElevenLabsVoiceId =
                            persisted.elevenLabsVoiceId
                                ?: snap.status.activeVoice
                                    .takeIf { snap.status.resolvedEngine == LiveVoiceChatMode.ELEVENLABS_LIVE }
                                    .orEmpty(),
                        geminiModels = gemini,
                        elevenLabsVoices = eleven,
                        loading = false,
                    )
            }.onFailure { err ->
                if (seq != refreshGeneration.get() || !expectedOwner.matches(currentOwnerScope())) return@onFailure
                uiState = uiState.copy(loading = false, error = err.message ?: "无法读取语音服务状态")
            }
        }
    }
    LaunchedEffect(client, profile) { refresh() }
    DisposableEffect(lifecycleOwner, context, micOwner) {
        val observer =
            LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_RESUME) {
                    val actual = context.microphonePermission()
                    micPermission = actual
                    if (actual == RuntimePermissionState.GRANTED) {
                        if (uiState.error?.contains("麦克风") == true) {
                            uiState = uiState.copy(error = null)
                        }
                    }
                } else if (event == Lifecycle.Event.ON_STOP &&
                    shouldTearDownLiveVoiceOnStop(creatingSession, mediaSession.state.value.phase)
                ) {
                    endOrCancelActiveCall("应用已切到后台，已结束实时语音")
                }
            }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    DisposableEffect(mediaSession, client, profile) {
        onDispose {
            cancelledDuringStart.set(true)
            startJobRef.getAndSet(null)?.cancel()
            mediaSession.close()
            releaseActiveHandleAsync()
        }
    }

    val currentStartPlan =
        remember(capabilitySnapshot, uiState.selectedMode) {
            capabilitySnapshot?.let { snap ->
                handshake.resolveStartPlan(
                    requestedMode = uiState.selectedMode,
                    snapshot = snap,
                    webRtcSupported = true,
                )
            }
        }
    val resolvedDisclosure =
        when (val plan = currentStartPlan) {
            is LiveVoiceStartPlan.Ready -> plan.disclosure
            is LiveVoiceStartPlan.Blocked -> plan.targetEngine?.let { capabilitySnapshot?.disclosures?.get(it) }
            null -> null
        }
    val resolvedBlockedReason = (currentStartPlan as? LiveVoiceStartPlan.Blocked)?.reason

    val resolvedPhase =
        if (creatingSession && mediaSnapshot.phase in setOf(LiveVoiceCallPhase.IDLE, LiveVoiceCallPhase.ENDED)) {
            LiveVoiceCallPhase.CONNECTING
        } else {
            mediaSnapshot.phase
        }
    val liveUiState =
        uiState.copy(
            phase = resolvedPhase,
            pendingStartConfirmation = pendingStart,
            captions = mediaSnapshot.captions,
            muted = mediaSnapshot.muted,
            speakerphone = mediaSnapshot.speakerphone,
            error = uiState.error ?: mediaSnapshot.lastError,
            activeDisclosure = resolvedDisclosure,
            blockedReason = resolvedBlockedReason,
            micPermissionPermanentlyDenied = !micGranted && micPermanentlyDenied,
        )
    LiveVoiceCallScreen(
        state = liveUiState,
        onStartCall = {
            if (awaitingMicResult) return@LiveVoiceCallScreen
            when (val plan = currentStartPlan) {
                null -> {
                    uiState = uiState.copy(error = "正在获取实时语音服务状态，请稍候重试")
                }
                is LiveVoiceStartPlan.Blocked -> {
                    uiState = uiState.copy(error = plan.reason)
                }
                is LiveVoiceStartPlan.Ready -> {
                    if (plan.disclosure.requiresExplicitStartConfirmation) {
                        pendingStart = plan
                        uiState = uiState.copy(error = null)
                    } else {
                        requestMicAndLaunch(plan)
                    }
                }
            }
        },
        onConfirmStartCall = {
            val plan = pendingStart ?: return@LiveVoiceCallScreen
            pendingStart = null
            requestMicAndLaunch(plan)
        },
        onDismissStartConfirmation = { pendingStart = null },
        onOpenMicSettings = {
            if (awaitingMicResult) return@LiveVoiceCallScreen
            pendingStart = null
            val plan =
                SystemPermissionRouter.planIntents(
                    context.packageName,
                    SystemPermissionRequest(SystemPermissionDestination.APP_DETAILS),
                )
            val result = AndroidSystemPermissionLauncher(context).launch(plan)
            if (result !is SystemPermissionLaunchResult.Launched) {
                uiState = uiState.copy(error = "无法直接打开应用设置，请手动前往 系统设置 → 应用 → Hermes → 权限 开启麦克风")
            }
        },
        onEndCall = {
            endOrCancelActiveCall("通话已结束")
            uiState = uiState.copy(error = null)
        },
        onTriggerBargeIn = { mediaSession.triggerBargeIn() },
        onResumeListening = { mediaSession.resumeListeningAfterBargeIn() },
        onToggleMute = { mediaSession.toggleMute() },
        onToggleSpeakerphone = { mediaSession.toggleSpeakerphone() },
        onSelectMode = { mode ->
            pendingStart = null
            pendingConfirmedPlan = null
            val next = uiState.copy(selectedMode = mode, error = null)
            uiState = next
            persistVoiceSelection(next)
        },
        onSelectSttProvider = { p ->
            val next = uiState.copy(selectedSttProvider = p)
            uiState = next
            persistVoiceSelection(next)
        },
        onSelectTtsProvider = { p ->
            val next = uiState.copy(selectedTtsProvider = p)
            uiState = next
            persistVoiceSelection(next)
        },
        onSelectGeminiModel = { m ->
            val next = uiState.copy(selectedGeminiModel = m)
            uiState = next
            persistVoiceSelection(next)
        },
        onSelectGeminiVoice = { v ->
            val next = uiState.copy(selectedGeminiVoice = v)
            uiState = next
            persistVoiceSelection(next)
        },
        onSelectElevenLabsVoice = { v ->
            val next = uiState.copy(selectedElevenLabsVoiceId = v)
            uiState = next
            persistVoiceSelection(next)
        },
        onRefreshConfig = ::refresh,
        onOpenSystemTtsSettings = { openSystemTtsSettings(context) },
        onBack = {
            endOrCancelActiveCall("通话已结束")
            onBack()
        },
    )
}
