package app.hermes.android

import androidx.compose.runtime.Immutable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean

private inline fun <T> cancellableRunCatching(block: () -> T): Result<T> =
    try {
        Result.success(block())
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (err: Throwable) {
        Result.failure(err)
    }

/**
 * Identity scope that owns a live voice handshake and any Nous-credits `release_id`.
 * Release requests MUST NEVER cross server origin, account, auth generation, or profile boundaries.
 */
@Immutable
internal data class LiveVoiceOwnerScope(
    val serverOrigin: String,
    val accountKey: String,
    val authGeneration: Long,
    val profile: String,
) {
    fun matches(other: LiveVoiceOwnerScope?): Boolean =
        other != null &&
            serverOrigin.trimEnd('/') == other.serverOrigin.trimEnd('/') &&
            accountKey.isNotBlank() &&
            accountKey == other.accountKey &&
            authGeneration == other.authGeneration &&
            profile == other.profile

    override fun toString(): String = "LiveVoiceOwnerScope(profile=$profile, authGen=$authGeneration)"
}

/** UI-presentable auth scope, destination, and billing disclosure derived strictly from non-secret status. */
@Immutable
internal data class LiveVoiceEngineDisclosure(
    val mode: LiveVoiceChatMode,
    val available: Boolean,
    val externalDestination: String,
    val authSource: String?,
    val authMode: LiveVoiceAuthMode?,
    val credentials: LiveVoiceCredentialSummary?,
    val nousLogin: LiveVoiceNousLoginState?,
    val billingTiming: LiveVoiceBillingTiming,
    val billingNotice: String,
    val requiresExplicitStartConfirmation: Boolean,
    val requiresWebRtc: Boolean,
    val model: String? = null,
    val voice: String? = null,
    val reason: String? = null,
)

@Immutable
internal data class LiveVoiceCapabilitySnapshot(
    val status: LiveVoiceStatus,
    val disclosures: Map<LiveVoiceChatMode, LiveVoiceEngineDisclosure>,
    val autoTarget: LiveVoiceChatMode,
)

/** Explicit start plan: either ready for the exact chosen/server-resolved target, or blocked with zero silent fallback. */
internal sealed interface LiveVoiceStartPlan {
    data class Ready(
        val targetEngine: LiveVoiceChatMode,
        val disclosure: LiveVoiceEngineDisclosure,
    ) : LiveVoiceStartPlan

    data class Blocked(
        val requestedMode: LiveVoiceChatMode,
        val targetEngine: LiveVoiceChatMode?,
        val reason: String,
    ) : LiveVoiceStartPlan
}

/** Result of an explicit session handshake: pairs the grant with its owner-pinned single-shot release handle. */
internal data class LiveVoiceHandshakeOutcome(
    val grant: LiveVoiceSessionGrant,
    val releaseHandle: LiveVoiceReleaseHandle,
    val owner: LiveVoiceOwnerScope,
    val releasedOnLateCancel: LiveVoiceReleaseReceipt? = null,
) {
    override fun toString(): String =
        "LiveVoiceHandshakeOutcome(engine=${grant.resolvedEngine.wireValue}, " +
            "protocol=${grant.wireProtocol.wireValue}, hasRelease=${releaseHandle.applicable}, " +
            "lateReleased=${releasedOnLateCancel?.outcome?.wireValue ?: "none"})"
}

/**
 * Single-shot best-effort release handle bound to the exact [LiveVoiceOwnerScope] that created the session.
 * Applicable ONLY when the server returned a `release_id` for `gpt-live` (Nous credits route).
 */
internal class LiveVoiceReleaseHandle(
    val owner: LiveVoiceOwnerScope,
    val engine: LiveVoiceChatMode,
    private val releaseId: String?,
    private val client: LiveVoiceClient,
) {
    private val released = AtomicBoolean(false)

    @Volatile
    var lastOutcome: LiveVoiceReleaseOutcome? = null
        private set

    @Volatile
    var retryableAfterAbort: Boolean = false
        private set

    val applicable: Boolean
        get() = engine == LiveVoiceChatMode.GPT_LIVE && !releaseId.isNullOrBlank()

    val alreadyAttempted: Boolean
        get() = released.get()

    val needsManualReleaseCheck: Boolean
        get() = applicable && lastOutcome == LiveVoiceReleaseOutcome.UNCONFIRMED

    /**
     * Releases the remote gateway session at most once and ONLY if [currentOwner] still matches [owner].
     * Never crosses accounts/profiles/servers; resets only when guaranteed unsent before transport.
     */
    suspend fun releaseOnce(
        currentOwner: () -> LiveVoiceOwnerScope?,
        beforeSend: () -> Unit = {},
    ): LiveVoiceReleaseReceipt {
        val id = releaseId?.takeIf { applicable } ?: return LiveVoiceReleaseReceipt(LiveVoiceReleaseOutcome.UNKNOWN)
        if (!owner.matches(currentOwner())) {
            return LiveVoiceReleaseReceipt(LiveVoiceReleaseOutcome.UNKNOWN)
        }
        if (!released.compareAndSet(false, true)) {
            return LiveVoiceReleaseReceipt(LiveVoiceReleaseOutcome.UNKNOWN)
        }
        val beforeSendCompleted = AtomicBoolean(false)
        val guardAborted = AtomicBoolean(false)
        retryableAfterAbort = false
        val result =
            try {
                cancellableRunCatching {
                    client.releaseLiveSessionReceipt(
                        liveSessionId = id,
                        profile = owner.profile,
                        engine = engine,
                        beforeSend = {
                            beforeSendCompleted.set(false)
                            try {
                                if (!owner.matches(currentOwner())) {
                                    throw ApiException("语音会话身份已变化，已中止释放请求", 403)
                                }
                                beforeSend()
                                beforeSendCompleted.set(true)
                            } catch (err: Throwable) {
                                if (err !is CancellationException) {
                                    guardAborted.set(true)
                                }
                                throw err
                            }
                        },
                    )
                }
            } catch (cancelled: CancellationException) {
                if (!beforeSendCompleted.get() || guardAborted.get()) {
                    retryableAfterAbort = true
                    released.set(false)
                }
                throw cancelled
            }
        return result.fold(
            onSuccess = { receipt ->
                lastOutcome = receipt.outcome
                receipt
            },
            onFailure = { err ->
                val guaranteedUnsent =
                    err is ServiceReadDeferred ||
                        err is NativeWriteGuardAbortedException ||
                        err is AuthRefreshBackoffException ||
                        err is AuthRefreshBackoffApiException ||
                        guardAborted.get()
                if (guaranteedUnsent) {
                    retryableAfterAbort = true
                    released.set(false)
                    LiveVoiceReleaseReceipt(LiveVoiceReleaseOutcome.UNKNOWN)
                } else {
                    lastOutcome = LiveVoiceReleaseOutcome.UNCONFIRMED
                    LiveVoiceReleaseReceipt(LiveVoiceReleaseOutcome.UNCONFIRMED)
                }
            },
        )
    }

    override fun toString(): String =
        "LiveVoiceReleaseHandle(engine=${engine.wireValue}, applicable=$applicable, attempted=${released.get()})"
}

internal sealed interface LiveSdpValidation {
    data object Valid : LiveSdpValidation

    data class Invalid(
        val reason: String,
    ) : LiveSdpValidation
}

/**
 * Authoritative Hermes v1.0.8 Live Voice handshake & capability coordinator:
 * - Reads ONLY non-secret `GET /api/audio/voice-live/status` (NEVER reads `/api/audio/voice-config`).
 * - Zero outbound vendor calls and zero billing before explicit start confirmation.
 * - Never silently switches external vendor or silently degrades to chained mode.
 * - Validates byte-exact CRLF SDP offer/answer for GPT-Live and pins `release_id` to originating owner.
 */
internal class LiveVoiceHandshake(
    private val client: LiveVoiceClient,
) {
    /** Non-secret capability probe; never touches `/api/audio/voice-config` or `/api/audio/voice-live/session`. */
    suspend fun inspectCapabilities(
        owner: LiveVoiceOwnerScope,
        currentOwner: () -> LiveVoiceOwnerScope?,
        beforeSend: () -> Unit = {},
    ): LiveVoiceCapabilitySnapshot {
        val status =
            client.getLiveStatus(
                profile = owner.profile,
                beforeSend = {
                    if (!owner.matches(currentOwner())) throw ApiException("授权范围已变化", 403)
                    beforeSend()
                },
            )
        val disclosures = buildDisclosures(status)
        return LiveVoiceCapabilitySnapshot(
            status = status,
            disclosures = disclosures,
            autoTarget = status.resolvedEngine,
        )
    }

    /**
     * Resolves an explicit start plan without ever substituting another external vendor or silently falling back.
     */
    fun resolveStartPlan(
        requestedMode: LiveVoiceChatMode,
        snapshot: LiveVoiceCapabilitySnapshot,
        webRtcSupported: Boolean,
    ): LiveVoiceStartPlan {
        val status = snapshot.status
        val target =
            when (requestedMode) {
                LiveVoiceChatMode.AUTO -> status.resolvedEngine
                else -> requestedMode
            }
        if (target == LiveVoiceChatMode.CHAINED) {
            val disclosure =
                snapshot.disclosures[LiveVoiceChatMode.CHAINED]
                    ?: disclosureFor(LiveVoiceChatMode.CHAINED, null, status)
            return LiveVoiceStartPlan.Ready(LiveVoiceChatMode.CHAINED, disclosure)
        }
        val readiness = status.engineStatuses[target]
        val available =
            when {
                readiness != null -> readiness.available
                target == status.resolvedEngine -> status.available
                else -> false
            }
        if (!available) {
            val detail = readiness?.reason ?: status.reason ?: "当前模式尚未配置可用凭据"
            return LiveVoiceStartPlan.Blocked(
                requestedMode = requestedMode,
                targetEngine = target,
                reason = detail,
            )
        }
        if (target == LiveVoiceChatMode.GPT_LIVE && !webRtcSupported) {
            return LiveVoiceStartPlan.Blocked(
                requestedMode = requestedMode,
                targetEngine = target,
                reason = "当前客户端尚未启用 GPT-Live WebRTC 传输，请手动切换其他语音模式",
            )
        }
        val disclosure = snapshot.disclosures[target] ?: disclosureFor(target, readiness, status)
        return LiveVoiceStartPlan.Ready(target, disclosure)
    }

    /**
     * Opens a live vendor session ONLY after explicit user intent (`userConfirmedStart == true`)
     * for a concrete engine. Preserves exact SDP CRLF and handles hang-up-during-create release.
     */
    suspend fun openSession(
        owner: LiveVoiceOwnerScope,
        currentOwner: () -> LiveVoiceOwnerScope?,
        plan: LiveVoiceStartPlan.Ready,
        userConfirmedStart: Boolean,
        sdpOffer: String = "",
        history: List<LiveHistoryMessage> = emptyList(),
        geminiModel: String? = null,
        geminiVoice: String? = null,
        geminiResumeHandle: String = "",
        geminiNoSearch: Boolean = false,
        isCancelledBeforeReturn: () -> Boolean = { false },
        beforeSend: () -> Unit = {},
    ): LiveVoiceHandshakeOutcome {
        require(userConfirmedStart) { "必须由用户明确确认后才可启动外发语音会话" }
        val engine = plan.targetEngine
        if (engine == LiveVoiceChatMode.CHAINED) {
            val grant = LiveVoiceSessionGrant.chained(bargeInEnabled = true)
            return LiveVoiceHandshakeOutcome(
                grant = grant,
                releaseHandle = LiveVoiceReleaseHandle(owner, engine, null, client),
                owner = owner,
            )
        }
        require(engine in concreteLiveEngines) { "必须指定具体实时语音引擎" }
        if (engine == LiveVoiceChatMode.GPT_LIVE) {
            when (val check = validateSdpOffer(sdpOffer)) {
                is LiveSdpValidation.Invalid -> throw ApiException(check.reason, 400)
                LiveSdpValidation.Valid -> Unit
            }
        }
        if (!owner.matches(currentOwner())) {
            throw ApiException("授权身份已变化，已取消语音建连", 403)
        }
        val request =
            LiveVoiceSessionRequest(
                mode = engine,
                engine = engine,
                sdpOffer = if (engine == LiveVoiceChatMode.GPT_LIVE) sdpOffer else "",
                model = if (engine == LiveVoiceChatMode.GEMINI_LIVE) geminiModel else null,
                voice = if (engine == LiveVoiceChatMode.GEMINI_LIVE) geminiVoice else null,
                resumeHandle = if (engine == LiveVoiceChatMode.GEMINI_LIVE) geminiResumeHandle else "",
                noSearch = if (engine == LiveVoiceChatMode.GEMINI_LIVE) geminiNoSearch else false,
                history = history,
            )
        val grant =
            client.createLiveSession(
                request = request,
                profile = owner.profile,
                beforeSend = {
                    if (!owner.matches(currentOwner())) {
                        throw ApiException("授权身份已变化，已取消语音建连", 403)
                    }
                    beforeSend()
                },
            )
        val handle =
            LiveVoiceReleaseHandle(
                owner = owner,
                engine = grant.resolvedEngine,
                releaseId = grant.releaseId,
                client = client,
            )
        if (isCancelledBeforeReturn() || !owner.matches(currentOwner())) {
            val receipt =
                if (handle.applicable && owner.matches(currentOwner())) {
                    withContext(NonCancellable + Dispatchers.IO) {
                        withTimeoutOrNull(5_000L) {
                            handle.releaseOnce(currentOwner = currentOwner)
                        }
                    }
                } else {
                    null
                }
            return LiveVoiceHandshakeOutcome(
                grant = grant,
                releaseHandle = handle,
                owner = owner,
                releasedOnLateCancel = receipt,
            )
        }
        if (grant.resolvedEngine != engine) {
            if (handle.applicable && owner.matches(currentOwner())) {
                withContext(NonCancellable + Dispatchers.IO) {
                    withTimeoutOrNull(5_000L) {
                        handle.releaseOnce(currentOwner = currentOwner)
                    }
                }
            }
            throw ApiException("服务端返回的语音引擎与确认目标不一致", 502)
        }
        if (grant.resolvedEngine == LiveVoiceChatMode.GPT_LIVE) {
            val answer = grant.sdpAnswer
            if (answer.isNullOrEmpty() || !answer.startsWith("v=0") || answer.toByteArray(Charsets.UTF_8).size > MAX_LIVE_SDP_BYTES) {
                if (handle.applicable && owner.matches(currentOwner())) {
                    withContext(NonCancellable + Dispatchers.IO) {
                        withTimeoutOrNull(5_000L) {
                            handle.releaseOnce(currentOwner = currentOwner)
                        }
                    }
                }
                throw ApiException("GPT-Live 未返回合法的 WebRTC SDP 应答", 502)
            }
        }
        return LiveVoiceHandshakeOutcome(
            grant = grant,
            releaseHandle = handle,
            owner = owner,
        )
    }

    companion object {
        /** Validates byte-exact CRLF SDP offer required by upstream `web_routers/audio.py` & `speech/voice/live.py`. */
        fun validateSdpOffer(sdpOffer: String): LiveSdpValidation {
            if (sdpOffer.isBlank()) return LiveSdpValidation.Invalid("GPT-Live 需要有效的 WebRTC SDP Offer")
            val bytes = sdpOffer.toByteArray(Charsets.UTF_8).size
            if (bytes > MAX_LIVE_SDP_BYTES) return LiveSdpValidation.Invalid("SDP Offer 超过大小上限")
            if (!sdpOffer.startsWith("v=0\r\n")) return LiveSdpValidation.Invalid("SDP Offer 须以 v=0 与 CRLF 开头")
            if (!sdpOffer.endsWith("\r\n")) return LiveSdpValidation.Invalid("SDP Offer 须保留末尾 CRLF，不可裁剪")
            return LiveSdpValidation.Valid
        }

        fun buildDisclosures(status: LiveVoiceStatus): Map<LiveVoiceChatMode, LiveVoiceEngineDisclosure> =
            buildMap {
                put(LiveVoiceChatMode.CHAINED, disclosureFor(LiveVoiceChatMode.CHAINED, null, status))
                for (engine in concreteLiveEngines) {
                    put(engine, disclosureFor(engine, status.engineStatuses[engine], status))
                }
            }

        private fun disclosureFor(
            mode: LiveVoiceChatMode,
            readiness: LiveVoiceEngineReadiness?,
            status: LiveVoiceStatus,
        ): LiveVoiceEngineDisclosure {
            val available =
                when {
                    mode == LiveVoiceChatMode.CHAINED -> true
                    readiness != null -> readiness.available
                    mode == status.resolvedEngine -> status.available
                    else -> false
                }
            val source = readiness?.source ?: if (mode == status.resolvedEngine) status.activeSource else null
            val authMode = readiness?.auth
            val billingTiming =
                when (mode) {
                    LiveVoiceChatMode.GPT_LIVE -> LiveVoiceBillingTiming.AT_SESSION_CREATE
                    LiveVoiceChatMode.GROK_LIVE,
                    LiveVoiceChatMode.GEMINI_LIVE,
                    LiveVoiceChatMode.ELEVENLABS_LIVE,
                    -> LiveVoiceBillingTiming.AT_MEDIA_CONNECT
                    LiveVoiceChatMode.CHAINED,
                    LiveVoiceChatMode.AUTO,
                    -> LiveVoiceBillingTiming.PER_TURN_PIPELINE
                }
            val destination =
                when (mode) {
                    LiveVoiceChatMode.GPT_LIVE -> "OpenAI / ChatGPT（WebRTC 音频直连，由所选 Hermes 协商）"
                    LiveVoiceChatMode.GROK_LIVE -> "xAI Grok Voice（WebSocket 音频直连，由所选 Hermes 签发短时令牌）"
                    LiveVoiceChatMode.GEMINI_LIVE -> "Google Gemini Live（WebSocket 音频直连，由所选 Hermes 锁定配置）"
                    LiveVoiceChatMode.ELEVENLABS_LIVE -> "ElevenLabs Realtime（WebSocket 音频直连，由所选 Hermes 签发短时令牌）"
                    LiveVoiceChatMode.CHAINED,
                    LiveVoiceChatMode.AUTO,
                    -> "当前 Hermes 实例中转（STT → 对话 → TTS）"
                }
            val billingNotice =
                when (mode) {
                    LiveVoiceChatMode.GPT_LIVE -> {
                        val base =
                            when {
                                authMode == LiveVoiceAuthMode.AUTO ->
                                    "提交会话协商即开始计费；自动凭据可能在订阅受限时顺延至已配置的付费密钥或 Nous 点数。"
                                authMode == LiveVoiceAuthMode.NOUS ->
                                    "提交会话协商即按秒消耗 Nous 付费点数，挂断时会向原身份请求释放。"
                                authMode == LiveVoiceAuthMode.SUBSCRIPTION ->
                                    "提交会话协商即消耗订阅语音额度。"
                                else ->
                                    "提交会话协商即按实时语音时长计费（与 Hermes 对话轮次分开计费）。"
                            }
                        if (readiness?.nousLogin == LiveVoiceNousLoginState.REFRESH) "$base（Nous 登录将在建连时刷新验证）" else base
                    }
                    LiveVoiceChatMode.GROK_LIVE ->
                        if (authMode == LiveVoiceAuthMode.AUTO) {
                            "连接实时语音通道后开始计费；自动凭据可能在订阅受限时顺延至已配置的 xAI API 密钥。"
                        } else {
                            "连接实时语音通道后按订阅额度或 xAI API 用量计费。"
                        }
                    LiveVoiceChatMode.GEMINI_LIVE ->
                        "仅使用已配置的 Gemini API 密钥，无订阅套餐覆盖；连接实时语音通道后按调用计费。"
                    LiveVoiceChatMode.ELEVENLABS_LIVE ->
                        "仅手动启用（自动模式不选）；连接后按分钟与模型用量扣除 ElevenLabs 额度，单通最长 10 分钟。"
                    LiveVoiceChatMode.CHAINED,
                    LiveVoiceChatMode.AUTO,
                    -> "不建立外部直连会话，按每轮实际使用的转写、模型与朗读配置计费。"
                }
            return LiveVoiceEngineDisclosure(
                mode = mode,
                available = available,
                externalDestination = destination,
                authSource = source,
                authMode = authMode,
                credentials = readiness?.credentials,
                nousLogin = readiness?.nousLogin,
                billingTiming = billingTiming,
                billingNotice = billingNotice,
                requiresExplicitStartConfirmation = mode in concreteLiveEngines,
                requiresWebRtc = mode == LiveVoiceChatMode.GPT_LIVE,
                model = readiness?.model ?: if (mode == status.resolvedEngine) status.activeModel else null,
                voice = readiness?.voice ?: if (mode == status.resolvedEngine) status.activeVoice else null,
                reason = readiness?.reason ?: if (mode == status.resolvedEngine && !available) status.reason else null,
            )
        }
    }
}
