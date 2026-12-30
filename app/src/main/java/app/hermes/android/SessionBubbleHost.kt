package app.hermes.android

import android.app.AppOpsManager
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Rect
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import app.hermes.android.designsystem.HermesBubbleState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.util.UUID

/** Full answer text with whitespace trimmed; never truncates long replies. */
internal fun normalizeBubbleReply(raw: String?): String? = raw?.trim()?.ifEmpty { null }

/** Shared single-flight dispatch gate for both inline bubble reply and SessionReplyActivity. */
internal fun canDispatchBubbleReply(
    authorized: Boolean,
    sending: Boolean,
    hasRecovery: Boolean,
    expected: ComposerAction?,
    current: ComposerAction?,
    expectedTurn: LiveTurn?,
    currentTurn: LiveTurn?,
    text: String,
): Boolean =
    authorized &&
        !sending &&
        !hasRecovery &&
        expected != null &&
        expected == current &&
        expectedTurn === currentTurn &&
        text.isNotBlank() &&
        blockedCommandNotice(text) == null

/** Verifies the dispatched approval/clarify matches the exact rendered turn and prompt instance. */
internal fun matchesShownBubblePrompt(
    expectedTurn: LiveTurn?,
    currentTurn: LiveTurn?,
    expectedPrompt: Part?,
    currentPrompt: Part?,
): Boolean = expectedTurn != null && expectedTurn === currentTurn && expectedPrompt != null && expectedPrompt === currentPrompt

private val bidiAndControlRegex =
    Regex(
        "[" +
            "\u034F\u061C\u00AD\u115F\u1160\u17B4\u17B5\u180E\u2800" +
            "\u200B\u200E\u200F\u2028\u2029\u202A-\u202E" +
            "\u2060-\u2064\u2066-\u206F\u3164\uFEFF\uFFA0" +
            "\u0000-\u0008\u000B-\u000D\u000E-\u001F\u007F-\u009F" +
            "]",
    )

private val singleLineBreakRegex = Regex("""[\r\n\t\u000B\u000C\u0085\u2028\u2029]+""")

private val multilineBreakRegex = Regex("""\r\n|[\r\u000B\u000C\u0085\u2028\u2029]""")

private val unicodeSpaceRegex = Regex("""[\u00A0\u1680\u2000-\u200A\u202F\u205F\u3000]""")

private val multiSpaceRegex = Regex("""\s+""")

private fun isCheckInvisibleCodePoint(cp: Int): Boolean =
    Character.getType(cp) == Character.FORMAT.toInt() ||
        cp == 0x2065 ||
        cp in 0xFE00..0xFE0F ||
        cp in 0xE0000..0xE007F ||
        cp in 0xE0100..0xE01EF

private fun stripCheckInvisibleCodePoints(raw: String): String {
    var i = 0
    var found = false
    while (i < raw.length) {
        val cp = raw.codePointAt(i)
        if (isCheckInvisibleCodePoint(cp)) {
            found = true
            break
        }
        i += Character.charCount(cp)
    }
    if (!found) return raw
    return buildString(raw.length) {
        var idx = 0
        while (idx < raw.length) {
            val cp = raw.codePointAt(idx)
            val step = Character.charCount(cp)
            if (!isCheckInvisibleCodePoint(cp)) append(raw, idx, idx + step)
            idx += step
        }
    }
}

private fun trimBubbleSpaces(raw: String): String = raw.trim { it.isWhitespace() || Character.isSpaceChar(it) }

internal fun sanitizeBubbleApprovalText(raw: String): String = raw.replace(multilineBreakRegex, "\n").replace(bidiAndControlRegex, "")

internal fun normalizeBubbleCheckText(raw: String): String =
    stripCheckInvisibleCodePoints(sanitizeBubbleApprovalText(raw)).replace(unicodeSpaceRegex, " ")

internal fun isBubbleVisuallyBlank(raw: String): Boolean = normalizeBubbleCheckText(raw).isBlank()

private val targetSchemePrefixRegex = Regex("""^[A-Za-z][A-Za-z0-9+.-]*://""")

private val redactedPunctuationChars = setOf('@', '/', ':', '?', '#', '=', '&', '\'', '"', '-', '_', '.', ',')

internal fun isConcreteApprovalTarget(value: String): Boolean {
    val normalized = trimBubbleSpaces(normalizeBubbleCheckText(value))
    if (normalized.isEmpty()) return false
    val withoutScheme = normalized.replaceFirst(targetSchemePrefixRegex, "")
    val stripped =
        stripRedactedTokensLinear(withoutScheme)
            .replace("[路径已隐藏]", "")
            .replace("[凭据已隐藏]", "")
            .replace(APPROVAL_OVERSIZED_PLACEHOLDER, "")
    return stripped.any { !isAnyApprovalSpaceChar(it) && it !in redactedPunctuationChars }
}

private fun sanitizeSingleLineMeta(raw: String): String = trimBubbleSpaces(normalizeBubbleCheckText(raw.replace(singleLineBreakRegex, " ")))

private fun sanitizeAndRedactMeta(raw: String): String = sanitizeSingleLineMeta(redactApprovalCredentialsAndAddresses(raw))

private fun sanitizeAndRedactMultiline(raw: String): String =
    trimBubbleSpaces(sanitizeBubbleApprovalText(redactApprovalCredentialsAndAddresses(raw)))

private fun sanitizeAndRedactHost(raw: String): String =
    sanitizeSingleLineMeta(sanitizeApprovalHost(raw))
        .takeIf { !isBubbleVisuallyBlank(it) }
        .orEmpty()

private fun approvalHasOversizedField(prompt: Part.Approval): Boolean =
    listOf(prompt.path, prompt.host, prompt.access, prompt.risk, prompt.toolName, prompt.runsOn, prompt.why)
        .any { it == APPROVAL_OVERSIZED_PLACEHOLDER } ||
        prompt.boundary
            ?.mounts
            ?.paths
            ?.any { it == APPROVAL_OVERSIZED_PLACEHOLDER } == true ||
        prompt.effect?.account == APPROVAL_OVERSIZED_PLACEHOLDER ||
        prompt.effect?.recipients?.any { it == APPROVAL_OVERSIZED_PLACEHOLDER } == true ||
        prompt.effect?.unreadable?.any { it == APPROVAL_OVERSIZED_PLACEHOLDER } == true ||
        prompt.jobs.any { it.name == APPROVAL_OVERSIZED_PLACEHOLDER || it.summary == APPROVAL_OVERSIZED_PLACEHOLDER }

private fun sanitizeBubbleMountPaths(paths: List<String>): List<String> =
    paths.mapNotNull {
        sanitizeSingleLineMeta(sanitizeApprovalFreeText(it)).takeIf { s -> !isBubbleVisuallyBlank(s) }
    }

internal fun approvalRequiresFullReview(prompt: Part.Approval): Boolean =
    prompt.edit != null ||
        prompt.editUnavailable ||
        prompt.jobs.isNotEmpty() ||
        prompt.jobsUnavailable ||
        prompt.boundary?.mounts?.hostAccess == true ||
        prompt.boundary?.mounts?.scope == "host" ||
        prompt.boundary?.mounts?.scope == "device" ||
        prompt.boundary?.mounts?.scope == "unknown" ||
        prompt.boundary?.mounts?.let { mounts ->
            mounts.scope == "listed" &&
                (
                    mounts.pathsTruncated ||
                        sanitizeBubbleMountPaths(mounts.paths).let { safe -> safe.size > 2 || safe.any { it.length > 60 } }
                )
        } == true ||
        prompt.boundary?.availability == "unavailable" ||
        prompt.boundary?.availability == "unknown" ||
        prompt.boundary?.network?.policy == "unrestricted" ||
        prompt.boundary?.network?.policy == "unknown" ||
        prompt.effect != null ||
        approvalHasOversizedField(prompt)

internal fun approvalHasIdentifyingTarget(prompt: Part.Approval): Boolean {
    if (approvalRequiresFullReview(prompt)) return false
    val cleanCommand = sanitizeAndRedactMultiline(prompt.command)
    val cleanPath = prompt.path?.let(::sanitizeAndRedactMeta).orEmpty()
    val cleanHost = prompt.host?.let(::sanitizeAndRedactHost).orEmpty()
    return isConcreteApprovalTarget(cleanCommand) ||
        isConcreteApprovalTarget(cleanPath) ||
        isConcreteApprovalTarget(cleanHost)
}

internal fun buildBubbleDirectApproval(
    prompt: Part.Approval,
    contract: NativeChatContract?,
    canAnswer: Boolean = true,
): BubbleDirectApproval {
    val isEdit = prompt.edit != null || prompt.editUnavailable
    val requiresFullReview = approvalRequiresFullReview(prompt)
    val cleanToolName = prompt.toolName?.let(::sanitizeAndRedactMeta).orEmpty()
    val cleanCommand = sanitizeAndRedactMultiline(prompt.command)
    val cleanPath = prompt.path?.let(::sanitizeAndRedactMeta).orEmpty()
    val cleanAccess = prompt.access?.let(::sanitizeAndRedactMeta).orEmpty()
    val cleanHost = prompt.host?.let(::sanitizeAndRedactHost).orEmpty()
    val cleanRisk = prompt.risk?.let(::sanitizeAndRedactMeta).orEmpty()
    val cleanDevice =
        prompt.device
            ?.zh
            ?.let(::sanitizeAndRedactMeta)
            ?.takeIf { !isBubbleVisuallyBlank(it) }
    val cleanDescription = sanitizeAndRedactMultiline(prompt.description)
    val cleanRunsOn =
        formatApprovalRunsOn(prompt.runsOn)
            ?.let(::sanitizeSingleLineMeta)
            .orEmpty()
    val cleanWhy =
        prompt.why
            ?.let(::sanitizeApprovalFreeText)
            ?.let(::sanitizeSingleLineMeta)
            .orEmpty()
    val boundaryLine =
        prompt.boundary?.let { b ->
            val hostLabel =
                when (b.host) {
                    "tool_host" -> "工具宿主"
                    "device" -> "用户设备"
                    else -> sanitizeSingleLineMeta(sanitizeApprovalFreeText(b.host))
                }
            val availLabel =
                when (b.availability) {
                    "verified" -> "已核实"
                    "configured" -> "已配置"
                    "unavailable" -> "不可用"
                    else -> "未知"
                }
            val mountSrc =
                when (b.mounts.source) {
                    "verified" -> "已核实"
                    "configured" -> "已配置"
                    else -> "未知"
                }
            val mountLabel =
                buildString {
                    append(
                        when (b.mounts.scope) {
                            "host" -> "可见宿主目录"
                            "device" -> "可见设备目录"
                            "listed" -> {
                                val safePaths = sanitizeBubbleMountPaths(b.mounts.paths).map { it.take(60) }
                                if (safePaths.isNotEmpty()) {
                                    val head = safePaths.take(2).joinToString("、")
                                    val more = b.mounts.pathsTruncated
                                    val tail =
                                        if (safePaths.size > 2 || more) {
                                            " 等 ${safePaths.size}${if (more) "+" else ""} 项"
                                        } else {
                                            ""
                                        }
                                    "仅列出路径：$head$tail"
                                } else if (b.mounts.pathsTruncated) {
                                    "仅列出路径（含更多未显示项）"
                                } else {
                                    "仅列出路径（0）"
                                }
                            }
                            else -> "挂载未知"
                        },
                    )
                    if (b.mounts.hostAccess == true) append("（含宿主访问权限）")
                    append("[$mountSrc]")
                }
            val netSrc =
                when (b.network.source) {
                    "verified" -> "已核实"
                    "configured" -> "已配置"
                    else -> "未知"
                }
            val netLabel =
                when (b.network.policy) {
                    "unrestricted" -> "网络不受限"
                    "on" -> "允许联网"
                    "off" -> "离线"
                    else -> "网络未知"
                } + "[$netSrc]"
            "$hostLabel · $availLabel · $mountLabel · $netLabel"
        }
    val effectLine =
        prompt.effect?.let { ef ->
            val act =
                when (ef.action) {
                    "send" -> "发送"
                    "draft" -> "起草"
                    "delete" -> "删除"
                    else -> sanitizeSingleLineMeta(sanitizeApprovalFreeText(ef.action))
                }
            val detail =
                buildList {
                    add(act)
                    val safeRecips =
                        ef.recipients.mapNotNull {
                            sanitizeAndRedactHost(it).takeIf { s -> !isBubbleVisuallyBlank(s) }
                        }
                    if (safeRecips.isNotEmpty()) {
                        val head = safeRecips.take(2).joinToString("、") { it.take(60) }
                        val more = ef.recipientsTruncated
                        val tail =
                            if (safeRecips.size > 2 || more) {
                                " 等 ${safeRecips.size}${if (more) "+" else ""} 项"
                            } else {
                                ""
                            }
                        add("对象：$head$tail")
                    } else if (ef.recipientsTruncated) {
                        add("对象：未知（含更多未显示项）")
                    } else {
                        add("对象：未知")
                    }
                    val accountText =
                        ef.account
                            ?.let(::sanitizeAndRedactHost)
                            ?.takeIf { it.isNotEmpty() }
                            ?.take(60)
                            ?: "未知"
                    add("账号：$accountText")
                    add(
                        when (ef.reversible) {
                            true -> "可撤销"
                            false -> "不可撤销"
                            null -> "是否可撤销：未知"
                        },
                    )
                    val safeUnreadable =
                        ef.unreadable.mapNotNull {
                            sanitizeSingleLineMeta(sanitizeApprovalFreeText(it)).takeIf { s -> !isBubbleVisuallyBlank(s) }
                        }
                    if (safeUnreadable.isNotEmpty()) {
                        val head = safeUnreadable.take(2).joinToString("、") { it.take(60) }
                        val more = ef.unreadableTruncated
                        val tail =
                            if (safeUnreadable.size > 2 || more) {
                                " 等 ${safeUnreadable.size}${if (more) "+" else ""} 项"
                            } else {
                                ""
                            }
                        add("未读取：$head$tail")
                    } else if (ef.unreadableTruncated) {
                        add("未读取：含更多未显示项")
                    }
                }.joinToString(" · ")
            detail
        }
    val jobsLine =
        when {
            prompt.jobsUnavailable -> "不可用（请打开原会话核对）"
            prompt.jobs.isNotEmpty() -> {
                val head =
                    prompt.jobs
                        .take(2)
                        .joinToString("、") { job ->
                            val label =
                                listOf(
                                    sanitizeSingleLineMeta(sanitizeApprovalFreeText(job.name)).take(32),
                                    sanitizeSingleLineMeta(sanitizeApprovalFreeText(job.summary)).take(48),
                                ).filter(String::isNotBlank)
                                    .joinToString("：")
                                    .ifBlank { "任务" }
                            "#${job.index} $label"
                        }
                val tail = if (prompt.jobs.size > 2) " 等共 ${prompt.jobs.size} 项" else ""
                "$head$tail"
            }
            else -> null
        }
    val ruleProposalLine = prompt.ruleProposal?.let { "可在桌面端保存 ${it.patternKeys.size} 条当前 Bot 匹配规则" }
    val lines =
        buildList {
            if (isEdit) {
                add(sanitizeAndRedactMeta(buildEditApprovalSafeSummary(prompt.edit, prompt.editUnavailable)))
                cleanDevice?.let { add("设备：$it") }
                if (cleanRisk.isNotEmpty()) add("风险：$cleanRisk")
            } else {
                if (cleanToolName.isNotEmpty() && cleanToolName != cleanCommand.trim()) {
                    add("工具：$cleanToolName")
                }
                if (!isBubbleVisuallyBlank(cleanCommand)) {
                    add("命令：${cleanCommand.replace("\n", "\n  ")}")
                }
                if (cleanPath.isNotEmpty()) add("路径：$cleanPath")
                if (cleanAccess.isNotEmpty()) add("权限：$cleanAccess")
                if (cleanHost.isNotEmpty()) add("主机：$cleanHost")
                cleanDevice?.let { add("设备：$it") }
                if (cleanRisk.isNotEmpty()) add("风险：$cleanRisk")
                if (!isBubbleVisuallyBlank(cleanDescription) && cleanDescription.trim() != cleanCommand.trim()) {
                    add("说明：${cleanDescription.replace("\n", "\n  ")}")
                }
            }
            if (cleanRunsOn.isNotEmpty()) add("运行位置：$cleanRunsOn")
            boundaryLine?.let { add("执行边界：$it") }
            if (cleanWhy.isNotEmpty()) {
                val formatted = formatApprovalWhyReason(cleanWhy)
                if (formatted != null) {
                    val line =
                        if (formatted.rawDetail != null) {
                            "触发原因：${formatted.shortSummary}（原文：${formatted.rawDetail}）"
                        } else {
                            "触发原因：${formatted.shortSummary}"
                        }
                    add(line)
                }
            }
            effectLine?.let { add("操作影响：$it") }
            jobsLine?.let { add("关联任务：$it") }
            ruleProposalLine?.let { add("规则建议：$it") }
        }
    val hasTargetContext =
        !isEdit &&
            (
                isConcreteApprovalTarget(cleanCommand) ||
                    isConcreteApprovalTarget(cleanPath) ||
                    isConcreteApprovalTarget(cleanHost)
            )
    val sanitizedSummary = lines.joinToString("\n").trim()
    val finalSummary = sanitizedSummary.ifEmpty { "确认执行此操作？" }
    val canRespondNow = canAnswer && contract != null
    val canInline =
        canRespondNow &&
            !requiresFullReview &&
            hasTargetContext &&
            !isBubbleVisuallyBlank(sanitizedSummary) &&
            "once" in prompt.choices &&
            prompt.canRespond("once", contract)
    val canDeny = canRespondNow && "deny" in prompt.choices && prompt.canRespond("deny", contract)
    return BubbleDirectApproval(
        requestId = prompt.requestId,
        summary = finalSummary,
        canApproveInline = canInline,
        allowChoice = "once",
        canDenyInline = canDeny,
        isEditPreview = isEdit,
    )
}

internal fun buildBubbleDirectClarify(prompt: Part.Clarify): BubbleDirectClarify? {
    if (prompt.batch || prompt.questions.size != 1) return null
    val q = prompt.questions.single()
    if (q.multiSelect || q.choices.isEmpty()) return null
    // Fail closed if any choice is blank/invisible-only so we never silently alter the option set.
    if (q.choices.any(::isBubbleVisuallyBlank)) return null
    val displayOptions = mutableListOf<String>()
    val collisionKeys = mutableSetOf<String>()
    val displayKeys = mutableSetOf<String>()
    for (raw in q.choices) {
        val normalized = sanitizeSingleLineMeta(raw)
        val rawRecommended = raw.trim { it <= ' ' }.endsWith(CLARIFY_RECOMMENDED_LABEL)
        val normalizedRecommended = normalized.endsWith(CLARIFY_RECOMMENDED_LABEL)
        if (normalizedRecommended != rawRecommended) return null
        val value = trimBubbleSpaces(normalized.clarifyChoiceValue())
        val collisionKey = value.replace(unicodeSpaceRegex, " ").replace(multiSpaceRegex, " ").trim()
        val displayLabel = if (normalizedRecommended) "$value（推荐）" else value
        val displayKey = displayLabel.replace(unicodeSpaceRegex, " ").replace(multiSpaceRegex, " ").trim()
        if (isBubbleVisuallyBlank(value) ||
            collisionKey.isEmpty() ||
            !collisionKeys.add(collisionKey) ||
            !displayKeys.add(displayKey)
        ) {
            return null
        }
        displayOptions += displayLabel
    }
    return BubbleDirectClarify(
        requestId = prompt.requestId,
        questionId = q.qid,
        question = sanitizeSingleLineMeta(q.question).takeIf { !isBubbleVisuallyBlank(it) } ?: "请选择一项",
        options = displayOptions,
        rawOptions = q.choices,
    )
}

private class BubbleEmission(
    val presentation: BubblePresentation,
    val action: ComposerAction?,
    val turn: LiveTurn?,
    val approval: Part.Approval?,
    val clarify: Part.Clarify?,
)

/** The original ChatState owns sending, receipt reconciliation, recovery and the reply stream. */
internal class SessionBubbleHost(
    private val activity: MainActivity,
    private val state: ChatState,
    val target: BubbleTarget,
    private val allowed: (SessionState) -> Boolean,
    private val deliver: suspend (SessionState, String) -> Boolean,
    private val visit: (SessionState) -> Unit,
    private val preference: () -> RunningInput = { RunningInput.Queue },
) {
    val draft = BubbleDraft()
    val session get() = target.session
    val action get() = session.bubbleAction(preference())
    val appearance get() = activity.visibleAppearance()
    val pendingConfirmation get() = session.live?.parts?.any { it.pendingQuestionOrApproval() } == true
    val canUseInlineReply: Boolean
        get() = overlay?.canInlineReply == true && overlay?.isAccessibilityOverlay == false
    private val auth = state.authGeneration
    private val app = activity.applicationContext
    private val screenLock = app.getSystemService(KeyguardManager::class.java)
    private val appOps by lazy { app.getSystemService(AppOpsManager::class.java) }
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
    private var opListener: AppOpsManager.OnOpChangedListener? = null
    private var overlay: GuideBubble? = null
    private var watcher: Job? = null
    private var registered = false
    private var editor by mutableStateOf<String?>(null)
    private var shownInlineAction: ComposerAction? = null
    private var shownInlineTurn: LiveTurn? = null
    private var shownPromptTurn: LiveTurn? = null
    private var shownApproval: Part.Approval? = null
    private var shownClarify: Part.Clarify? = null
    private val lockReceiver =
        object : BroadcastReceiver() {
            override fun onReceive(
                context: Context?,
                intent: Intent?,
            ) = close()
        }

    fun isAvailable(): Boolean = available()

    private fun available(): Boolean {
        if (!state.logged ||
            state.authGeneration != auth ||
            activity.isDestroyed ||
            activity.isFinishing ||
            screenLock.isDeviceLocked ||
            screenLock.isKeyguardLocked
        ) {
            return false
        }
        val activeOverlay = overlay
        if (activeOverlay != null) {
            if (!activeOverlay.isAccessibilityOverlay && !Settings.canDrawOverlays(app)) return false
            if (activeOverlay.isAccessibilityOverlay && PhoneAssistService.active == null) return false
        }
        val candidate = state.sessions[session.key] ?: state.composer.takeIf { it === session }
        return target.matches(candidate) && allowed(session)
    }

    fun attach() {
        if (!available()) return
        current?.close()
        state.bubbleDraftFor(session)?.let(draft::bind)
        current = this
        val context = PhoneAssistService.active ?: app
        val inlineAllowed = context !is android.accessibilityservice.AccessibilityService
        val view =
            GuideBubble(
                context = context,
                close = ::close,
                write = { edit(autoVoice = false) },
                appearance = appearance,
                inlineReplySupported = inlineAllowed,
                openSession = ::openFromBubble,
                onInlineSend = { text, onResult ->
                    submitInlineReply(text, shownInlineAction, shownInlineTurn, onResult)
                },
                draftText = { draft.text },
                onDraftChange = { next ->
                    if (current === this@SessionBubbleHost && available() && draft.recovery == null && !draft.sending) {
                        draft.text = next
                    }
                },
                hasRecoveryDraft = { draft.recovery != null },
                onRequestVoiceSheet = { edit(autoVoice = true) },
                onApproveChoice = ::answerApprovalFromBubble,
                onClarifyOption = ::answerClarifyFromBubble,
                canOpenInlineReply = { editor == null },
            )
        overlay = view
        if (runCatching {
                app.registerReceiver(
                    lockReceiver,
                    IntentFilter(Intent.ACTION_SCREEN_OFF),
                    Context.RECEIVER_NOT_EXPORTED,
                )
                registered = true
                view.show()
            }.getOrDefault(false).not()
        ) {
            close()
            PhoneAssist.notice(activity, "请允许 Hermes 显示悬浮窗")
            return
        }
        if (!view.isAccessibilityOverlay) {
            val listener =
                AppOpsManager.OnOpChangedListener { op, packageName ->
                    if (op == AppOpsManager.OPSTR_SYSTEM_ALERT_WINDOW && packageName == app.packageName) {
                        mainHandler.post {
                            if (current === this@SessionBubbleHost && !available()) close()
                        }
                    }
                }
            runCatching {
                appOps?.startWatchingMode(AppOpsManager.OPSTR_SYSTEM_ALERT_WINDOW, app.packageName, listener)
                opListener = listener
            }
            if (!available()) {
                close()
                return
            }
        }
        watcher =
            state.appScope.launch {
                try {
                    snapshotFlow {
                        if (current !== this@SessionBubbleHost || !available()) {
                            null
                        } else {
                            val busy =
                                session.live?.finished == false ||
                                    draft.sending ||
                                    !session.queue.paused &&
                                    session.queue.entries.any { it.fromBubble }
                            val prompt = session.live?.parts?.lastOrNull { it.pendingQuestionOrApproval() }
                            val answer = normalizeBubbleReply(session.bubbleAnswer())
                            val currentAction = action
                            val currentTurn = session.live
                            val sendText =
                                currentAction?.let {
                                    if (draft.text.isLongBubbleText()) "${it.label}全文" else it.label
                                }
                            val sendEnabled = currentAction != null && !draft.sending && draft.recovery == null
                            val promptRequestId =
                                when (prompt) {
                                    is Part.Approval -> prompt.requestId
                                    is Part.Clarify -> prompt.requestId
                                    else -> null
                                }
                            val promptFeedback =
                                promptRequestId
                                    ?.let { currentTurn?.promptFeedback?.get(it) }
                                    ?.takeIf(String::isNotBlank)
                            val conn = currentTurn?.native?.connection
                            val awaiting =
                                promptRequestId != null &&
                                    prompt is Part.Clarify &&
                                    conn != null &&
                                    currentTurn.awaitingClarify[promptRequestId] === conn
                            val promptBusy = promptRequestId != null && (session.approvalBusy != null || awaiting)
                            val emission =
                                when {
                                    prompt is Part.Approval -> {
                                        val nativeStream = currentTurn?.native
                                        val contract = nativeStream?.connection?.contract
                                        val canAnswer = nativeStream?.connection != null && nativeStream.canAnswer(prompt)
                                        val direct = buildBubbleDirectApproval(prompt, contract, canAnswer = canAnswer)
                                        BubbleEmission(
                                            presentation =
                                                BubblePresentation(
                                                    text = direct.summary,
                                                    state = HermesBubbleState.Approval,
                                                    appearance = appearance,
                                                    actionLabel = sendText,
                                                    actionEnabled = sendEnabled,
                                                    statusNotice = promptFeedback ?: draft.failure,
                                                    hasRecoveryDraft = draft.recovery != null,
                                                    directApproval = direct,
                                                    promptBusy = promptBusy,
                                                ),
                                            action = currentAction,
                                            turn = currentTurn,
                                            approval = prompt,
                                            clarify = null,
                                        )
                                    }
                                    prompt is Part.Clarify -> {
                                        val nativeStream = currentTurn?.native
                                        val canAnswer = nativeStream?.connection != null && nativeStream.canAnswer(prompt)
                                        val direct = if (canAnswer) buildBubbleDirectClarify(prompt) else null
                                        val text =
                                            direct?.question
                                                ?: prompt.questions
                                                    .firstOrNull()
                                                    ?.question
                                                    ?.let(::sanitizeSingleLineMeta)
                                                    ?.takeIf { !isBubbleVisuallyBlank(it) }
                                                ?: "请选择"
                                        BubbleEmission(
                                            presentation =
                                                BubblePresentation(
                                                    text = text,
                                                    state = HermesBubbleState.Clarify,
                                                    appearance = appearance,
                                                    actionLabel = sendText,
                                                    actionEnabled = sendEnabled,
                                                    statusNotice = promptFeedback ?: draft.failure,
                                                    hasRecoveryDraft = draft.recovery != null,
                                                    directClarify = direct,
                                                    promptBusy = promptBusy,
                                                ),
                                            action = currentAction,
                                            turn = currentTurn,
                                            approval = null,
                                            clarify = if (direct != null) prompt else null,
                                        )
                                    }
                                    busy && answer == null ->
                                        BubbleEmission(
                                            presentation =
                                                BubblePresentation(
                                                    text = "",
                                                    state = HermesBubbleState.Thinking,
                                                    appearance = appearance,
                                                    actionLabel = sendText,
                                                    actionEnabled = sendEnabled,
                                                    statusNotice = draft.failure,
                                                    hasRecoveryDraft = draft.recovery != null,
                                                ),
                                            action = currentAction,
                                            turn = currentTurn,
                                            approval = null,
                                            clarify = null,
                                        )
                                    else ->
                                        BubbleEmission(
                                            presentation =
                                                BubblePresentation(
                                                    text = answer.orEmpty(),
                                                    state = if (busy) HermesBubbleState.Streaming else HermesBubbleState.Reading,
                                                    appearance = appearance,
                                                    actionLabel = sendText,
                                                    actionEnabled = sendEnabled,
                                                    statusNotice = draft.failure,
                                                    hasRecoveryDraft = draft.recovery != null,
                                                ),
                                            action = currentAction,
                                            turn = currentTurn,
                                            approval = null,
                                            clarify = null,
                                        )
                                }
                            emission
                        }
                    }.collect { emitted ->
                        if (emitted == null) {
                            close()
                        } else {
                            // Clear prior prompt refs before update() so a thrown update never leaves stale targets.
                            shownInlineAction = null
                            shownInlineTurn = null
                            shownPromptTurn = null
                            shownApproval = null
                            shownClarify = null
                            view.update(emitted.presentation)
                            shownInlineAction = emitted.action
                            shownInlineTurn = emitted.turn
                            shownPromptTurn = emitted.turn
                            shownApproval = emitted.approval
                            shownClarify = emitted.clarify
                        }
                    }
                } finally {
                    close()
                }
            }
    }

    private fun edit(autoVoice: Boolean = false) {
        if (!available()) return close()
        if (current !== this) return
        if (editor != null) {
            openFromBubble()
            return
        }
        overlay?.releaseFocus()
        val ticket = UUID.randomUUID().toString()
        editor = ticket
        runCatching {
            app.startActivity(
                Intent(app, SessionReplyActivity::class.java)
                    .putExtra(PHONE_ASSIST_TOKEN, ticket)
                    .putExtra(EXTRA_BUBBLE_AUTO_VOICE, autoVoice)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK),
            )
        }.onFailure { editor = null }
    }

    private fun answerApprovalFromBubble(
        requestId: String,
        choice: String,
    ) {
        if (current !== this || !available()) return close()
        if (editor != null) {
            openFromBubble()
            return
        }
        if (choice != "once" && choice != "deny") return
        val turn = session.live ?: return
        val native = turn.native
        val prompt =
            turn.parts
                .filterIsInstance<Part.Approval>()
                .lastOrNull { it.requestId == requestId && it.pendingQuestionOrApproval() } ?: return
        if (native == null || native.connection == null || !native.canAnswer(prompt)) {
            openFromBubble()
            return
        }
        if (!matchesShownBubblePrompt(shownPromptTurn, turn, shownApproval, prompt)) {
            openFromBubble()
            return
        }
        if (choice != "deny" && (approvalRequiresFullReview(prompt) || !approvalHasIdentifyingTarget(prompt))) {
            openFromBubble()
            return
        }
        answerNativeApproval(
            scope = state.appScope,
            session = session,
            turn = turn,
            prompt = prompt,
            choice = choice,
            allowed = { current === this && editor == null && available() },
        )
    }

    private fun answerClarifyFromBubble(
        requestId: String,
        questionId: String,
        option: String,
    ) {
        if (current !== this || !available()) return close()
        if (editor != null) {
            openFromBubble()
            return
        }
        val turn = session.live ?: return
        val native = turn.native ?: return
        val prompt =
            turn.parts
                .filterIsInstance<Part.Clarify>()
                .lastOrNull { it.requestId == requestId && it.pendingQuestionOrApproval() } ?: return
        if (native.connection == null || !native.canAnswer(prompt)) {
            openFromBubble()
            return
        }
        if (prompt.batch || prompt.questions.size != 1) return
        if (!matchesShownBubblePrompt(shownPromptTurn, turn, shownClarify, prompt)) {
            openFromBubble()
            return
        }
        val question = prompt.questions.single()
        if (question.qid != questionId || question.multiSelect || option !in question.choices) return
        val conn = native.connection
        if (session.approvalBusy != null || !native.canAnswer(prompt) || (conn != null && turn.awaitingClarify[requestId] === conn)) return
        answerNativeClarificationWithDrafts(
            scope = state.appScope,
            session = session,
            turn = turn,
            prompt = prompt,
            skipAll = false,
            overrideDrafts = mapOf(questionId to ClarifyDraft(choices = listOf(option))),
            allowed = { current === this && editor == null && available() },
        )
    }

    fun dismiss(id: String?) {
        if (editor == id) editor = null
    }

    fun openConversation(id: String?) {
        if (editing(id) !== this || !available()) return
        dismiss(id)
        visit(session)
        activity.startActivity(
            Intent(activity, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_SINGLE_TOP),
        )
    }

    private fun openFromBubble() {
        if (current !== this || !available()) return close()
        val prevEditor = editor
        shownApproval = null
        shownClarify = null
        overlay?.releaseFocus()
        visit(session)
        runCatching {
            activity.startActivity(
                Intent(activity, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            )
        }.onSuccess { dismiss(prevEditor) }
    }

    fun send(
        id: String?,
        expected: ComposerAction?,
        turn: LiveTurn?,
    ) {
        submitDraft(
            expected = expected,
            turn = turn,
            stillAuthorized = { editing(id) === this },
            onFinished = { accepted, _ ->
                if (accepted) dismiss(id)
            },
        )
    }

    /** Sends an inline bubble reply through the same single-flight, draft-preserving path as SessionReplyActivity. */
    fun submitInlineReply(
        text: String,
        expected: ComposerAction? = shownInlineAction ?: action,
        turn: LiveTurn? = shownInlineTurn ?: session.live,
        onResult: (accepted: Boolean, error: String?) -> Unit = { _, _ -> },
    ) {
        if (!canDispatchBubbleReply(
                authorized = current === this && editor == null && available(),
                sending = draft.sending,
                hasRecovery = draft.recovery != null,
                expected = expected,
                current = action,
                expectedTurn = turn,
                currentTurn = session.live,
                text = text,
            )
        ) {
            onResult(false, blockedCommandNotice(text) ?: draft.failure ?: "当前无法发送，请打开回复面板核对")
            return
        }
        if (draft.text != text) {
            draft.text = text
        }
        submitDraft(
            expected = expected,
            turn = turn,
            stillAuthorized = { current === this && editor == null },
            onFinished = onResult,
        )
    }

    private fun submitDraft(
        expected: ComposerAction?,
        turn: LiveTurn?,
        stillAuthorized: () -> Boolean,
        onFinished: (accepted: Boolean, error: String?) -> Unit,
    ) {
        val valid =
            canDispatchBubbleReply(
                authorized = stillAuthorized() && available(),
                sending = draft.sending,
                hasRecovery = draft.recovery != null,
                expected = expected,
                current = action,
                expectedTurn = turn,
                currentTurn = session.live,
                text = draft.text,
            )
        if (!valid) {
            onFinished(false, draft.failure ?: blockedCommandNotice(draft.text) ?: "当前状态已变化，请核对后再发送")
            return
        }
        state.appScope.launch {
            val accepted =
                draft.send { text ->
                    try {
                        stillAuthorized() &&
                            available() &&
                            expected == action &&
                            session.live === turn &&
                            deliver(session, text)
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (_: Exception) {
                        false
                    }
                }
            if (accepted && available()) {
                val problem = draft.failure
                if (problem == null) {
                    session.feedback.resolve(SessionIssue.DraftStore, "bubble")
                } else {
                    session.feedback.report(SessionIssue.DraftStore, problem, "bubble")
                }
            }
            onFinished(accepted, draft.failure)
        }
    }

    fun close() {
        if (current === this) current = null
        editor = null
        shownInlineAction = null
        shownInlineTurn = null
        shownPromptTurn = null
        shownApproval = null
        shownClarify = null
        opListener?.let { listener ->
            opListener = null
            runCatching { appOps?.stopWatchingMode(listener) }
        }
        if (registered) {
            registered = false
            runCatching { app.unregisterReceiver(lockReceiver) }
        }
        overlay?.let {
            overlay = null
            it.close()
        }
        watcher?.cancel()
        watcher = null
    }

    companion object {
        var current by mutableStateOf<SessionBubbleHost?>(null)
            private set

        fun editing(id: String?) = current?.takeIf { id != null && it.editor == id && it.isAvailable() }

        fun dismissEditor(id: String?) {
            current?.dismiss(id)
        }

        fun closeIfAccessibilityOverlay() {
            current?.takeIf { it.overlay?.isAccessibilityOverlay == true }?.close()
        }

        fun covers(bounds: Rect) = current?.overlay?.covers(bounds) == true

        fun detach(state: ChatState) = current?.takeIf { it.state === state }?.close()
    }
}

@Composable
internal fun rememberBubbleAction(
    activity: MainActivity,
    state: ChatState,
    session: SessionState,
    allowed: (SessionState) -> Boolean,
    send: suspend (SessionState, String) -> Boolean,
    visit: (SessionState) -> Unit,
    preference: () -> RunningInput = { RunningInput.Queue },
): (() -> Unit)? {
    val authorized by rememberUpdatedState(allowed)
    val deliver by rememberUpdatedState(send)
    val navigate by rememberUpdatedState(visit)
    val policy by rememberUpdatedState(preference)
    val captured = remember(session, state.authGeneration) { BubbleTarget(session) }

    fun show() {
        if (!captured.matches(session) || !authorized(session)) return
        SessionBubbleHost(
            activity,
            state,
            captured,
            { authorized(it) },
            { s, text -> deliver(s, text) },
            { navigate(it) },
            { policy() },
        ).attach()
    }
    val request =
        rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            if (Settings.canDrawOverlays(activity)) show()
        }
    if (!captured.matches(session) || !allowed(session)) return null
    return {
        val open = SessionBubbleHost.current
        when {
            open?.session === session -> open.close()
            PhoneAssistService.active != null || Settings.canDrawOverlays(activity) -> show()
            else ->
                runCatching {
                    request.launch(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + activity.packageName)))
                }.onFailure { PhoneAssist.notice(activity, "请在系统设置中允许悬浮窗") }
        }
    }
}
