package app.hermes.android

import androidx.compose.runtime.Immutable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

/** Upstream RPC parameters. They never select a local page or change Android preferences. */
internal enum class OnboardingStep(
    val id: String,
) {
    Model("model"),
    Preferences("preferences"),
}

internal enum class OnboardingFactsSource(
    val wire: String,
) {
    Local("local"),
    Remote("remote"),
}

/** Bound once on opening help. A later change of Bot, login, draft or permission invalidates the action. */
internal class ExampleDestination(
    private val session: SessionState,
    private val auth: Int,
    val profile: String,
    private val grant: Long?,
) {
    private val access = session.accessRevision
    private val slot = session.composerSlot
    private val sessionId = session.historySessionId
    private val originalProfile = session.botProfile

    fun rejection(
        current: SessionState,
        generation: Int,
        activeProfile: String,
        currentGrant: Long?,
        editable: Boolean,
    ): AppStringKey? =
        when {
            current !== session ||
                generation != auth ||
                access != current.accessRevision ||
                current.composerSlot != slot ||
                current.historySessionId != sessionId ||
                profile != activeProfile ||
                current.botProfile != originalProfile ||
                grant != currentGrant ->
                AppStringKey.GUIDE_DEST_CHANGED
            grant == null ||
                !editable ||
                current.directoryViewOnly ||
                current.forkQuarantined ||
                current.stale ||
                current.previewUnavailable ||
                current.placeholderSid -> AppStringKey.GUIDE_DEST_READ_ONLY
            current.hostedRoomKey != null -> AppStringKey.GUIDE_DEST_GROUP
            current.running ||
                current.preparingPhonePrompt ||
                current.directoryOpening ||
                current.pendingText.isNotEmpty() ||
                current.nativePending != null ||
                current.observedNative != null ||
                current.holdingQueue -> AppStringKey.GUIDE_DEST_BUSY
            current.hasComposerDraft || current.rewrite != null || current.pendingInquiry != null ->
                AppStringKey.GUIDE_DEST_DRAFT
            else -> null
        }
}

@Immutable
internal data class OnboardingStarterIdea(
    val id: String,
    val title: String,
    val prompt: String,
)

internal object OnboardingDefaults {
    val starterIdeas: List<OnboardingStarterIdea> = starterIdeas(HermesLocale.ZH_CN)

    fun starterIdeas(locale: HermesLocale): List<OnboardingStarterIdea> =
        listOf(
            OnboardingStarterIdea(
                id = "plan_day",
                title = AppStrings.resolve(locale, AppStringKey.START_PLAN),
                prompt = AppStrings.resolve(locale, AppStringKey.START_PLAN_TEXT),
            ),
            OnboardingStarterIdea(
                id = "explain_code",
                title = AppStrings.resolve(locale, AppStringKey.START_EXPLAIN),
                prompt = AppStrings.resolve(locale, AppStringKey.START_EXPLAIN_TEXT),
            ),
            OnboardingStarterIdea(
                id = "summarize_doc",
                title = AppStrings.resolve(locale, AppStringKey.START_SUMMARIZE),
                prompt = AppStrings.resolve(locale, AppStringKey.START_SUMMARIZE_TEXT),
            ),
            OnboardingStarterIdea(
                id = "automate_routine",
                title = AppStrings.resolve(locale, AppStringKey.START_ROUTINE),
                prompt = AppStrings.resolve(locale, AppStringKey.START_ROUTINE_TEXT),
            ),
        )
}

/**
 * Upstream `onboarding.*` RPC & server-request contract (`tui_gateway/methods_onboarding.py`,
 * `tui_gateway/contracts/profiles_vault_complete_foreign_subagents.py`).
 */
@Immutable
internal data class RemoteOnboardingState(
    val completed: Boolean,
    val skipped: Boolean,
    val activeRunId: String?,
    val currentBeat: String?,
    val selectedThemeId: String?,
    val selectedAccent: String?,
    val updatedAtEpochSeconds: Long,
    val runDue: Boolean = !completed && !skipped,
    val eligible: Boolean = true,
    val sessionId: String? = null,
    val started: Boolean = false,
    val resumed: Boolean = false,
)

private fun JSONObject.optNonBlankString(key: String): String? = (opt(key) as? String)?.trim()?.takeIf { it.isNotEmpty() }

private const val ONBOARDING_HTTP_MAX_BYTES = 1024 * 1024

/**
 * Transport abstraction for upstream Gateway WS JSON-RPC `onboarding.{state,start,set_run,skip}`
 * (`tui_gateway/methods_onboarding.py`), matching `NativeGatewayConnection.call(method, params)`.
 */
internal fun interface OnboardingGatewayTransport {
    suspend fun call(
        method: String,
        params: JSONObject,
    ): JSONObject
}

internal fun NativeGatewayConnection.asOnboardingTransport(): OnboardingGatewayTransport =
    OnboardingGatewayTransport { method, params -> call(method, params) }

/**
 * Gateway WS JSON-RPC client for upstream `onboarding.{state,start,set_run,skip}` methods,
 * with an optional hardened HTTP JSON-RPC fallback factory for test/proxy harnesses.
 */
internal class OnboardingRpcClient(
    private val transport: OnboardingGatewayTransport,
) {
    suspend fun fetchState(
        sessionless: Boolean = false,
        assumeFresh: Boolean = false,
    ): RemoteOnboardingState {
        val params = JSONObject()
        if (sessionless) params.put("sessionless", true)
        if (assumeFresh) params.put("assume_fresh", true)
        val result = transport.call("onboarding.state", params)
        return parseRemoteState(result)
    }

    suspend fun start(
        source: OnboardingFactsSource? = null,
        rerun: Boolean = false,
        freshLaunch: Boolean = false,
        locale: String? = null,
    ): RemoteOnboardingState {
        val params = JSONObject()
        source?.let { params.put("facts_source", it.wire) }
        if (rerun) params.put("rerun", true)
        if (freshLaunch) params.put("fresh_launch", true)
        locale?.trim()?.takeIf { it.isNotEmpty() }?.let { params.put("locale", it) }
        val result = transport.call("onboarding.start", params)
        return parseRemoteState(result)
    }

    suspend fun setRun(
        run: Boolean,
        step: OnboardingStep? = null,
        sessionless: Boolean = true,
        restart: Boolean = false,
        markProfileOffered: Boolean = false,
    ): RemoteOnboardingState {
        val params = JSONObject().put("run", run)
        if (sessionless) params.put("sessionless", true)
        if (step != null) params.put("step", step.id)
        if (restart) params.put("restart", true)
        if (markProfileOffered) params.put("mark_profile_offered", true)
        val result = transport.call("onboarding.set_run", params)
        return parseRemoteState(result)
    }

    suspend fun skip(sessionId: String? = null): RemoteOnboardingState {
        val cleanSessionId = sessionId?.trim()?.takeIf { it.isNotEmpty() }
        if (cleanSessionId == null) {
            return markSkippedSessionless()
        }
        val params = JSONObject().put("session_id", cleanSessionId)
        val result = transport.call("onboarding.skip", params)
        return parseRemoteState(result)
    }

    suspend fun markSkippedSessionless(): RemoteOnboardingState = setRun(run = false, sessionless = true)

    companion object {
        private val sharedHttpClient: OkHttpClient by lazy {
            OkHttpClient
                .Builder()
                .followRedirects(false)
                .followSslRedirects(false)
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(30, TimeUnit.SECONDS)
                .writeTimeout(15, TimeUnit.SECONDS)
                .build()
        }

        /** Optional hardened HTTP JSON-RPC transport (no redirects, bounded read, sanitized error). */
        fun forHttp(
            endpoint: HttpUrl,
            http: OkHttpClient = sharedHttpClient,
            authHeader: (() -> String?)? = null,
        ): OnboardingRpcClient {
            val safeHttp =
                http
                    .newBuilder()
                    .followRedirects(false)
                    .followSslRedirects(false)
                    .connectTimeout(15, TimeUnit.SECONDS)
                    .readTimeout(30, TimeUnit.SECONDS)
                    .writeTimeout(15, TimeUnit.SECONDS)
                    .build()
            return OnboardingRpcClient(
                transport =
                    OnboardingGatewayTransport { method, params ->
                        withContext(Dispatchers.IO) {
                            val envelope =
                                JSONObject()
                                    .put("jsonrpc", "2.0")
                                    .put("id", method)
                                    .put("method", method)
                                    .put("params", params)
                            val builder =
                                Request
                                    .Builder()
                                    .url(endpoint)
                                    .post(envelope.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
                            authHeader?.invoke()?.takeIf { it.isNotBlank() }?.let { builder.header("Authorization", it) }
                            safeHttp.newCall(builder.build()).execute().use { response ->
                                if (response.isRedirect) throw IOException("Onboarding RPC $method 拒绝重定向（HTTP ${response.code}）")
                                if (!response.isSuccessful) throw IOException("Onboarding RPC $method 失败（HTTP ${response.code}）")
                                val raw =
                                    response.body
                                        .byteStream()
                                        .boundedBytes(ONBOARDING_HTTP_MAX_BYTES)
                                        .decodeToString()
                                val root = JSONObject(raw)
                                root.optJSONObject("error")?.let { err ->
                                    val code = err.optInt("code", -1)
                                    throw IOException("Onboarding RPC $method 拒绝（code=$code）")
                                }
                                root.optJSONObject("result") ?: JSONObject()
                            }
                        }
                    },
            )
        }

        internal fun parseRemoteState(result: JSONObject): RemoteOnboardingState {
            val sessionId =
                result.optNonBlankString("session_id")
                    ?: result.optNonBlankString("stored_session_id")
            val activeRunId = result.optNonBlankString("run_id")
            val hasRun = result.has("run") && !result.isNull("run")
            val hasEligible = result.has("eligible") && !result.isNull("eligible")
            val hasCompleted = result.has("completed") && !result.isNull("completed")
            val skipped = result.optBoolean("skipped", false)
            val started = result.optBoolean("started", false)
            val resumed = result.optBoolean("resumed", false)
            val runDue =
                if (hasRun) {
                    result.optBoolean("run", false)
                } else {
                    !result.optBoolean("completed", false) && !skipped
                }
            val eligible = if (hasEligible) result.optBoolean("eligible", false) else true
            val completed =
                when {
                    hasCompleted -> result.optBoolean("completed", false)
                    hasRun -> !runDue && !skipped && activeRunId == null && sessionId == null
                    else -> false
                }
            val currentBeat =
                result.optNonBlankString("current_beat")
                    ?: result.optNonBlankString("step")?.takeIf { started }
            return RemoteOnboardingState(
                completed = completed,
                skipped = skipped,
                activeRunId = activeRunId,
                currentBeat = currentBeat,
                selectedThemeId = result.optNonBlankString("theme_id"),
                selectedAccent = result.optNonBlankString("accent"),
                updatedAtEpochSeconds = result.optLong("updated_at", 0L),
                runDue = runDue,
                eligible = eligible,
                sessionId = sessionId,
                started = started,
                resumed = resumed,
            )
        }
    }
}
