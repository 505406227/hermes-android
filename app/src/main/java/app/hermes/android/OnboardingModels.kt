package app.hermes.android

import androidx.compose.runtime.Immutable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Progressive first-run onboarding steps.
 *
 * Designed to avoid dumping every setting on first launch: each step is focused, skippable,
 * and contextual permissions only appear for capabilities the user actually opted into.
 */
internal enum class OnboardingStep(
    val id: String,
    val title: String,
    val subtitle: String,
) {
    WELCOME_CONNECTION(
        id = "welcome_connection",
        title = "选择 Hermes 运行方式",
        subtitle = "随时可在设置中自由切换或同时连接多个站点",
    ),
    PROVIDER_SETUP(
        id = "provider_setup",
        title = "配置模型提供商",
        subtitle = "连接你的 AI 服务或本地模型，已有站点凭据时可跳过",
    ),
    FIRST_AGENT(
        id = "first_agent",
        title = "准备首个助手",
        subtitle = "使用默认助手开始，或自定义称呼与风格",
    ),
    CONTEXTUAL_PERMISSIONS(
        id = "contextual_permissions",
        title = "按需了解手机能力",
        subtitle = "仅在你明确启用相关功能时才会向系统申请权限",
    ),
    BASIC_PREFERENCES(
        id = "basic_preferences",
        title = "打造专属外观",
        subtitle = "挑选主题与强调色，所有细节之后都能随时调整",
    ),
    FIRST_CHAT_STARTERS(
        id = "first_chat_starters",
        title = "开启第一段对话",
        subtitle = "点选示例填入输入框，或直接输入你的想法",
    ),
    ;

    fun next(): OnboardingStep? = entries.getOrNull(ordinal + 1)

    fun previous(): OnboardingStep? = entries.getOrNull(ordinal - 1)

    companion object {
        fun fromId(id: String?): OnboardingStep = entries.firstOrNull { it.id == id } ?: WELCOME_CONNECTION
    }
}

internal enum class OnboardingConnectionChoice(
    val id: String,
    val label: String,
    val description: String,
) {
    LOCAL_DEVICE(
        id = "local",
        label = "在本机运行 Hermes",
        description = "无需独立服务器，直接在 Android 14+ 设备内启动原生运行时",
    ),
    HOSTED_CLOUD(
        id = "hosted",
        label = "官方托管云实例",
        description = "登录 Nous 账号连接或唤醒云端 Hermes 实例",
    ),
    SELF_HOSTED(
        id = "self_hosted",
        label = "连接自托管服务器",
        description = "连接你自己的 HTTPS Dashboard、局域网主机或 SSH 网关",
    ),
    ;

    companion object {
        fun fromId(id: String?): OnboardingConnectionChoice? = entries.firstOrNull { it.id == id }
    }
}

internal enum class OnboardingPermissionPreview(
    val id: String,
    val title: String,
    val rationale: String,
    val icon: AppIconName,
) {
    NOTIFICATIONS(
        id = "notifications",
        title = "任务完成与审批通知",
        rationale = "后台长任务结束或需要审批时及时提醒，不显示聊天正文",
        icon = AppIconName.Inbox,
    ),
    MICROPHONE(
        id = "microphone",
        title = "语音听写与实时语音",
        rationale = "按住说话或实时语音对话时使用麦克风",
        icon = AppIconName.Mic,
    ),
    FILES_AND_PHOTOS(
        id = "files_photos",
        title = "照片与工作目录共享",
        rationale = "仅共享你显式选择的照片或文件夹给指定助手",
        icon = AppIconName.Attachment,
    ),
}

@Immutable
internal data class OnboardingStarterIdea(
    val id: String,
    val title: String,
    val prompt: String,
    val category: String,
)

internal object OnboardingDefaults {
    val starterIdeas: List<OnboardingStarterIdea> =
        listOf(
            OnboardingStarterIdea(
                id = "plan_day",
                title = "梳理今日重点",
                prompt = "帮我梳理今天最重要的三件事，并安排合理的时间块。",
                category = "效率",
            ),
            OnboardingStarterIdea(
                id = "explain_code",
                title = "拆解技术概念",
                prompt = "用通俗图示和简短示例解释 OKLCH 色彩空间为什么适合暗黑模式。",
                category = "学习",
            ),
            OnboardingStarterIdea(
                id = "summarize_doc",
                title = "整理文档与表格",
                prompt = "我稍后会发送一份资料，请帮我提炼关键结论、风险和待办事项。",
                category = "办公",
            ),
            OnboardingStarterIdea(
                id = "automate_routine",
                title = "创建自动化任务",
                prompt = "帮我设计一个每周一早上总结待办并提醒我的自动化计划。",
                category = "自动化",
            ),
        )
}

/**
 * Contextual Feature Discovery scenes — cues appear ONLY when the user first arrives at a scene.
 */
internal enum class FeatureScene(
    val id: String,
    val label: String,
) {
    CHAT_FIRST_OPEN("chat_first_open", "对话界面"),
    TIMELINE_FIRST_LONG_CHAT("timeline_long_chat", "问题时间轴"),
    WEB_PREVIEW_COMMENT_MODE("web_preview_comment", "网页预览批注"),
    CAPABILITIES_CENTER("capabilities_center", "能力中心"),
    MEMORY_STAR_MAP("memory_star_map", "记忆星图"),
    COMMAND_PALETTE("command_palette", "全局命令面板"),
    WORKGROUPS("workgroups", "多 Agent 工作组"),
    MOBILE_ACTIONS_GRANTS("mobile_actions_grants", "手机动作授权"),
    GIT_REVIEW_TERMINAL("git_review_terminal", "Git 与终端"),
    THEME_GALLERY("theme_gallery", "主题画廊"),
    VERSION_WHATS_NEW("version_whats_new", "新版本介绍"),
}

internal enum class DiscoveryCueStyle {
    COACH_MARK,
    SPOTLIGHT,
    TOOLTIP,
    GUIDED_TOUR,
    WHATS_NEW,
}

@Immutable
internal data class DiscoveryTourStep(
    val title: String,
    val body: String,
)

@Immutable
internal data class DiscoveryCue(
    val id: String,
    val scene: FeatureScene,
    val style: DiscoveryCueStyle,
    val title: String,
    val body: String,
    val actionLabel: String = "知道了",
    val tourSteps: List<DiscoveryTourStep> = emptyList(),
)

@Immutable
internal data class WhatsNewHighlight(
    val title: String,
    val description: String,
    val icon: AppIconName,
)

@Immutable
internal data class WhatsNewRelease(
    val versionCode: Int,
    val versionName: String,
    val headline: String,
    val highlights: List<WhatsNewHighlight>,
)

@Immutable
internal data class EmptyStateGuide(
    val icon: AppIconName,
    val title: String,
    val subtitle: String,
    val primaryActionLabel: String,
    val secondaryActionLabel: String? = null,
)

/**
 * Curated contextual discovery cues — progressive disclosure per scene, never dumped at launch.
 */
internal object FeatureDiscoveryCatalog {
    val cues: List<DiscoveryCue> =
        listOf(
            DiscoveryCue(
                id = "cue_chat_first_open",
                scene = FeatureScene.CHAT_FIRST_OPEN,
                style = DiscoveryCueStyle.TOOLTIP,
                title = "随时切换模型或输入 / 调出命令",
                body = "点按输入框上方参数条即可切换模型与推理档位；输入 / 可快速调用技能与斜杠命令。",
            ),
            DiscoveryCue(
                id = "cue_timeline_long_chat",
                scene = FeatureScene.TIMELINE_FIRST_LONG_CHAT,
                style = DiscoveryCueStyle.COACH_MARK,
                title = "长对话一键定位",
                body = "使用右侧问题时间轴快速跳回任意提问、收藏关键节点或从历史消息创建分支。",
            ),
            DiscoveryCue(
                id = "cue_web_comment_mode",
                scene = FeatureScene.WEB_PREVIEW_COMMENT_MODE,
                style = DiscoveryCueStyle.SPOTLIGHT,
                title = "网页元素批注模式",
                body = "点击或框选页面元素添加编号批注，一次性附带结构化样式与截图回到输入框，不会自动发送。",
            ),
            DiscoveryCue(
                id = "cue_capabilities_center",
                scene = FeatureScene.CAPABILITIES_CENTER,
                style = DiscoveryCueStyle.GUIDED_TOUR,
                title = "能力中心导览",
                body = "在一个视图里分别管理技能、MCP 服务、工具集与官方插件。",
                tourSteps =
                    listOf(
                        DiscoveryTourStep("技能与策展器", "可查看、编辑、启用或锁定技能，并随时暂停或运行自动策展。"),
                        DiscoveryTourStep("MCP 与插件", "支持远程 MCP 增删改查、连通测试与 OAuth 授权，按工具粒度控制开关。"),
                    ),
            ),
            DiscoveryCue(
                id = "cue_memory_star_map",
                scene = FeatureScene.MEMORY_STAR_MAP,
                style = DiscoveryCueStyle.SPOTLIGHT,
                title = "探索记忆星图",
                body = "双指缩放与拖动查看助手沉淀的知识节点，分享星图默认仅导出布局结构，不含个人隐私正文。",
            ),
            DiscoveryCue(
                id = "cue_command_palette",
                scene = FeatureScene.COMMAND_PALETTE,
                style = DiscoveryCueStyle.TOOLTIP,
                title = "全局搜索与命令面板",
                body = "支持中英文与别名检索会话、模型、技能、设置项与系统动作，直达目标页面。",
            ),
            DiscoveryCue(
                id = "cue_workgroups",
                scene = FeatureScene.WORKGROUPS,
                style = DiscoveryCueStyle.COACH_MARK,
                title = "多 Agent 协作工作组",
                body = "用 @ 指定不同角色的助手分工协作，共享材料并保留独立上下文。",
            ),
            DiscoveryCue(
                id = "cue_mobile_grants",
                scene = FeatureScene.MOBILE_ACTIONS_GRANTS,
                style = DiscoveryCueStyle.SPOTLIGHT,
                title = "按范围精细授权",
                body = "可针对单类能力选择每次确认或授权范围内自主执行，随时一键撤销并立即停止。",
            ),
            DiscoveryCue(
                id = "cue_git_terminal",
                scene = FeatureScene.GIT_REVIEW_TERMINAL,
                style = DiscoveryCueStyle.TOOLTIP,
                title = "移动端代码审查与终端",
                body = "查看本轮变更 Diff、提交或创建 PR；在内置终端选中任意输出可直接发送给助手分析。",
            ),
            DiscoveryCue(
                id = "cue_theme_gallery",
                scene = FeatureScene.THEME_GALLERY,
                style = DiscoveryCueStyle.TOOLTIP,
                title = "OKLCH 润色与 VS Code 主题",
                body = "挑选 14 套内置预设、8 种强调色，或从 VS Code Marketplace 纯 ZIP 安全导入社区主题。",
            ),
        )

    fun cuesFor(scene: FeatureScene): List<DiscoveryCue> = cues.filter { it.scene == scene }

    val latestWhatsNew =
        WhatsNewRelease(
            versionCode = 47,
            versionName = "1.0.8",
            headline = "Hermes Android 1.0.8 新能力",
            highlights =
                listOf(
                    WhatsNewHighlight(
                        title = "Theme Engine v2 与 VS Code 主题",
                        description = "新增 14 套预设、OKLCH 强调色背景润色与纯 ZIP 安全导入 VS Code Marketplace 主题。",
                        icon = AppIconName.Sparkle,
                    ),
                    WhatsNewHighlight(
                        title = "原生 Android 14+ 架构精简",
                        description = "移除旧系统兼容分支，接入 WorkManager 2.12、Health Connect 1.1 与 Compose 1.13.1。",
                        icon = AppIconName.Bolt,
                    ),
                    WhatsNewHighlight(
                        title = "渐进式功能引导",
                        description = "首次进入对应场景时按需展示提示，随时可跳过或从设置重看。",
                        icon = AppIconName.Help,
                    ),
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

@Immutable
internal sealed interface OnboardingServerRequest {
    data class SetupBeat(
        val beatId: String,
        val title: String,
        val prompt: String,
    ) : OnboardingServerRequest

    data class Tour(
        val sceneId: String,
        val steps: List<DiscoveryTourStep>,
    ) : OnboardingServerRequest

    data class ThemePick(
        val suggestedPresetIds: List<String>,
        val allowCustomAccent: Boolean,
    ) : OnboardingServerRequest

    data class ThemeApply(
        val presetId: String,
        val accent: String?,
        val skinEtag: String?,
    ) : OnboardingServerRequest
}

private fun JSONObject.optNonBlankString(key: String): String? =
    if (isNull(key)) null else optString(key, "").trim().takeIf { it.isNotEmpty() }

private fun JSONArray.optNonBlankString(index: Int): String? =
    if (isNull(index)) null else optString(index, "").trim().takeIf { it.isNotEmpty() }

internal fun parseOnboardingServerRequest(
    method: String,
    params: JSONObject,
): OnboardingServerRequest? =
    when (method) {
        "setup_beat" ->
            OnboardingServerRequest.SetupBeat(
                beatId =
                    params.optNonBlankString("beat_id")
                        ?: params.optNonBlankString("id")
                        ?: "default",
                title = params.optNonBlankString("title") ?: "",
                prompt = params.optNonBlankString("prompt") ?: "",
            )
        "tour" -> {
            val stepsArr = params.optJSONArray("steps") ?: JSONArray()
            val steps =
                buildList {
                    for (i in 0 until stepsArr.length()) {
                        val step = stepsArr.optJSONObject(i) ?: continue
                        add(
                            DiscoveryTourStep(
                                title = step.optNonBlankString("title") ?: "",
                                body = step.optNonBlankString("body") ?: "",
                            ),
                        )
                    }
                }
            OnboardingServerRequest.Tour(
                sceneId = params.optNonBlankString("scene") ?: "",
                steps = steps,
            )
        }
        "theme.pick" -> {
            val arr = params.optJSONArray("presets") ?: JSONArray()
            val presets =
                buildList {
                    for (i in 0 until arr.length()) {
                        arr.optNonBlankString(i)?.let(::add)
                    }
                }
            OnboardingServerRequest.ThemePick(
                suggestedPresetIds = presets,
                allowCustomAccent = params.optBoolean("allow_custom_accent", true),
            )
        }
        "theme.apply" ->
            OnboardingServerRequest.ThemeApply(
                presetId =
                    params.optNonBlankString("preset_id")
                        ?: params.optNonBlankString("theme")
                        ?: ThemePresetCatalog.windowLight.id,
                accent = params.optNonBlankString("accent"),
                skinEtag = params.optNonBlankString("skin_etag"),
            )
        else -> null
    }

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
        connectionMode: OnboardingConnectionChoice? = null,
        rerun: Boolean = false,
        freshLaunch: Boolean = false,
        locale: String? = null,
    ): RemoteOnboardingState {
        val params = JSONObject()
        if (connectionMode != null) {
            val factsSource =
                if (connectionMode == OnboardingConnectionChoice.LOCAL_DEVICE) {
                    "local"
                } else {
                    "remote"
                }
            params.put("facts_source", factsSource)
        }
        if (rerun) params.put("rerun", true)
        if (freshLaunch) params.put("fresh_launch", true)
        locale?.trim()?.takeIf { it.isNotEmpty() }?.let { params.put("locale", it) }
        val result = transport.call("onboarding.start", params)
        return parseRemoteState(result)
    }

    suspend fun setRun(
        runId: String,
        step: OnboardingStep,
    ): RemoteOnboardingState {
        val wireStep =
            if (step == OnboardingStep.PROVIDER_SETUP) {
                "model"
            } else {
                "preferences"
            }
        return setRun(run = true, step = wireStep, sessionless = true)
    }

    suspend fun setRun(
        run: Boolean,
        step: String? = null,
        sessionless: Boolean = true,
        restart: Boolean = false,
        markProfileOffered: Boolean = false,
    ): RemoteOnboardingState {
        val params = JSONObject().put("run", run)
        if (sessionless) params.put("sessionless", true)
        if (step == "preferences" || step == "model") params.put("step", step)
        if (restart) params.put("restart", true)
        if (markProfileOffered) params.put("mark_profile_offered", true)
        val result = transport.call("onboarding.set_run", params)
        return parseRemoteState(result)
    }

    suspend fun skip(
        reason: String = "user_skipped",
        sessionId: String? = null,
    ): RemoteOnboardingState {
        val cleanSessionId = sessionId?.trim()?.takeIf { it.isNotEmpty() }
        if (cleanSessionId == null) {
            return markSkippedSessionless()
        }
        val params = JSONObject().put("session_id", cleanSessionId)
        val result = transport.call("onboarding.skip", params)
        return parseRemoteState(result)
    }

    suspend fun markSkippedSessionless(): RemoteOnboardingState =
        setRun(run = false, sessionless = true)

    companion object {
        private val sharedHttpClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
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
                http.newBuilder()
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
                                Request.Builder()
                                    .url(endpoint)
                                    .post(envelope.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
                            authHeader?.invoke()?.takeIf { it.isNotBlank() }?.let { builder.header("Authorization", it) }
                            safeHttp.newCall(builder.build()).execute().use { response ->
                                if (response.isRedirect) throw IOException("Onboarding RPC $method 拒绝重定向（HTTP ${response.code}）")
                                if (!response.isSuccessful) throw IOException("Onboarding RPC $method 失败（HTTP ${response.code}）")
                                val raw = response.body.byteStream().boundedBytes(ONBOARDING_HTTP_MAX_BYTES).decodeToString()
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
                    ?: result.optNonBlankString("step")?.takeIf { started }?.let { step ->
                        when (step) {
                            "model" -> OnboardingStep.PROVIDER_SETUP.id
                            "preferences" -> OnboardingStep.BASIC_PREFERENCES.id
                            else -> step
                        }
                    }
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
