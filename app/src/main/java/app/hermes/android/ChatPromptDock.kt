package app.hermes.android

import androidx.compose.animation.core.snap
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.hermes.android.designsystem.HermesIcon
import app.hermes.android.designsystem.HermesIconGlyph
import app.hermes.android.designsystem.LocalHermesSemanticColors
import app.hermes.android.designsystem.tabular
import kotlinx.coroutines.delay

/**
 * State & callbacks handed to [ChatComposer] so an active Approval or Clarification smoothly morphs
 * the bottom composer surface in-place (single focal matte surface, zero stacked double boxes).
 */
internal data class ComposerPromptMorph(
    val live: LiveTurn,
    val readState: MessageReadState?,
    val allowSessionApproval: Boolean,
    val notices: List<MessageRequest>,
    val busy: String?,
    val selected: String?,
    val onSelect: (String?) -> Unit,
    val onApproval: (LiveTurn, Part.Approval, String) -> Unit,
    val onClarify: (LiveTurn, Part.Clarify, Boolean) -> Unit,
    val progressiveLongerApproval: Boolean = false,
    val stopPending: Boolean = false,
)

/** Keep the active card outside transcript selection, scrolling and reading-position accounting. */
@Composable
internal fun ChatWithPrompts(
    modifier: Modifier,
    p: Palette,
    live: LiveTurn?,
    readState: MessageReadState?,
    allowSessionApproval: Boolean,
    notices: List<MessageRequest>,
    busy: String?,
    selected: String?,
    onSelect: (String?) -> Unit,
    onApproval: (LiveTurn, Part.Approval, String) -> Unit,
    onClarify: (LiveTurn, Part.Clarify, Boolean) -> Unit,
    onJumpToBottom: (() -> Unit)?,
    promptHorizontalPadding: Dp = 0.dp,
    renderPromptsInline: Boolean = true,
    progressiveLongerApproval: Boolean = false,
    stopPending: Boolean = false,
    content: @Composable BoxScope.() -> Unit,
) {
    val reducedMotion = rememberReducedMotion()
    var lastJumpToBottom by remember { mutableStateOf(onJumpToBottom) }
    if (onJumpToBottom != null) lastJumpToBottom = onJumpToBottom
    Column(modifier) {
        BoxWithConstraints(Modifier.fillMaxWidth().weight(1f)) {
            val showJump = maxHeight >= 96.dp
            Box(Modifier.fillMaxSize()) {
                Box(Modifier.fillMaxSize().clipToBounds(), content = content)
                androidx.compose.animation.AnimatedVisibility(
                    visible = onJumpToBottom != null && showJump,
                    enter = if (reducedMotion) fadeIn(snap()) else fadeIn() + slideInVertically { it / 3 },
                    exit = if (reducedMotion) fadeOut(snap()) else fadeOut() + slideOutVertically { it / 3 },
                    modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 10.dp),
                ) {
                    JumpToLatest(
                        onClick = { lastJumpToBottom?.invoke() },
                        modifier = Modifier,
                    )
                }
            }
        }
        if (!renderPromptsInline || live == null || live.finished) return@Column
        val requests = live.promptParts.filter(Part::pendingQuestionOrApproval)
        if (requests.isEmpty()) return@Column
        val index = requests.indexOfFirst { it.promptSection() == selected }.coerceAtLeast(0)
        val part = requests[index]
        key(live, part.promptSection()) {
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                // maxHeight is the space left after the composer, insets, and IME are measured.
                val limit =
                    if (maxHeight >= 260.dp) {
                        minOf(maxHeight * 0.68f, (maxHeight - 96.dp).coerceAtLeast(164.dp))
                    } else {
                        maxHeight
                    }
                val header = if (requests.size > 1) 48.dp else 0.dp
                Column(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(max = limit)
                        .testTag("chat-prompt-controls")
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = promptHorizontalPadding, vertical = 4.dp),
                ) {
                    if (requests.size > 1) {
                        val zh = LocalHermesLocale.current == HermesLocale.ZH_CN
                        TextButton(
                            modifier =
                                Modifier
                                    .align(Alignment.End)
                                    .heightIn(min = HandTarget)
                                    .semantics {
                                        contentDescription =
                                            if (zh) {
                                                "切换待处理请求，当前第 ${index + 1} 项，共 ${requests.size} 项"
                                            } else {
                                                "Switch pending request, ${index + 1} of ${requests.size}"
                                            }
                                    },
                            enabled = busy == null,
                            onClick = { onSelect(requests[(index + 1) % requests.size].promptSection()) },
                        ) {
                            Text(
                                if (zh) {
                                    "请求 ${index + 1} / ${requests.size} · 切换"
                                } else {
                                    "Request ${index + 1} / ${requests.size} · Switch"
                                },
                            )
                        }
                    }
                    val notice = notices.singleOrNull { it.time == live.startedAt && it.section == part.promptSection() }
                    TargetPromptCard(
                        p = p,
                        live = live,
                        part = part,
                        readState = readState,
                        notice = notice,
                        allowSessionApproval = allowSessionApproval,
                        busy = busy,
                        limit = limit,
                        header = header,
                        onApproval = onApproval,
                        onClarify = onClarify,
                        progressiveLongerApproval = progressiveLongerApproval,
                        stopPending = stopPending,
                    )
                }
            }
        }
    }
}

/**
 * Renders the active Approval / Clarification directly on the morphed bottom composer matte surface,
 * with a subtle top-right "收起" minimize pill and optional multi-request switcher.
 */
@Composable
internal fun ComposerPromptMorphBody(
    p: Palette,
    morph: ComposerPromptMorph,
    requests: List<Part>,
    activeIndex: Int,
    maxHeight: Dp,
    onMinimize: () -> Unit,
) {
    val part = requests[activeIndex]
    val live = morph.live
    key(live, part.promptSection()) {
        val isClarify = part is Part.Clarify
        Column(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .heightIn(max = maxHeight)
                    .testTag("chat-prompt-controls")
                    .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (requests.size > 1) {
                val zh = LocalHermesLocale.current == HermesLocale.ZH_CN
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Box(
                        modifier = Modifier.weight(1f),
                        contentAlignment = Alignment.CenterStart,
                    ) {
                        TextButton(
                            modifier =
                                Modifier
                                    .heightIn(min = 38.dp)
                                    .semantics {
                                        contentDescription =
                                            if (zh) {
                                                "切换待处理请求，当前第 ${activeIndex + 1} 项，共 ${requests.size} 项"
                                            } else {
                                                "Switch pending request, ${activeIndex + 1} of ${requests.size}"
                                            }
                                    },
                            enabled = morph.busy == null,
                            onClick = { morph.onSelect(requests[(activeIndex + 1) % requests.size].promptSection()) },
                        ) {
                            Text(
                                if (zh) {
                                    "请求 ${activeIndex + 1} / ${requests.size} · 切换"
                                } else {
                                    "Request ${activeIndex + 1} / ${requests.size} · Switch"
                                },
                            )
                        }
                    }
                    ComposerPromptMinimizePill(onClick = onMinimize)
                }
            }
            val notice = morph.notices.singleOrNull { it.time == live.startedAt && it.section == part.promptSection() }
            BoxWithConstraints(Modifier.fillMaxWidth().weight(1f, fill = false)) {
                val bodyLimit = if (maxHeight != Dp.Infinity) this.maxHeight else maxHeight
                Box(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .then(if (isClarify) Modifier else Modifier.verticalScroll(rememberScrollState())),
                ) {
                    TargetPromptCard(
                        p = p,
                        live = live,
                        part = part,
                        readState = morph.readState,
                        notice = notice,
                        allowSessionApproval = morph.allowSessionApproval,
                        busy = morph.busy,
                        limit = bodyLimit,
                        header = 0.dp,
                        onApproval = morph.onApproval,
                        onClarify = morph.onClarify,
                        embedded = true,
                        headerTrailing =
                            if (requests.size <= 1) {
                                { ComposerPromptMinimizePill(onClick = onMinimize) }
                            } else {
                                null
                            },
                        progressiveLongerApproval = morph.progressiveLongerApproval,
                        stopPending = morph.stopPending,
                    )
                }
            }
        }
    }
}

/** Subtle top-right minimize pill ("收起" / "Minimize") on the morphed Approval / Clarification surface. */
@Composable
internal fun ComposerPromptMinimizePill(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    val zh = LocalHermesLocale.current == HermesLocale.ZH_CN
    val a11y = if (zh) "收起待处理请求" else "Minimize pending request"
    val pillShape = RoundedCornerShape(12.dp)
    Box(
        modifier =
            modifier
                .heightIn(min = 36.dp)
                .clip(pillShape)
                .clickable(role = Role.Button, onClickLabel = a11y, onClick = onClick)
                .semantics { contentDescription = a11y }
                .testTag("composer-prompt-minimize"),
        contentAlignment = Alignment.Center,
    ) {
        Row(
            modifier =
                Modifier
                    .clip(pillShape)
                    .background(scheme.surfaceContainerLow, pillShape)
                    .border(0.5.dp, scheme.outlineVariant.copy(alpha = 0.55f), pillShape)
                    .padding(horizontal = 9.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            AppIcon(name = AppIconName.ChevronDown, size = 12.dp, tint = scheme.onSurfaceVariant)
            Text(
                text = if (zh) "收起" else "Minimize",
                style = MaterialTheme.typography.labelMedium,
                color = scheme.onSurfaceVariant,
                maxLines = 1,
            )
        }
    }
}

/** Compact 1-line bar shown above the normal composer when the user minimizes a morphed Approval / Clarification. */
@Composable
internal fun ComposerPromptMinimizedBar(
    live: LiveTurn,
    part: Part,
    requestCount: Int,
    onExpand: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    val semantic = LocalHermesSemanticColors.current
    val locale = LocalHermesLocale.current
    val zh = locale == HermesLocale.ZH_CN
    val timing = rememberPromptTiming(live, part)
    val isApproval = part is Part.Approval
    val accent = if (isApproval) semantic.warning else scheme.primary
    val summary =
        when (part) {
            is Part.Approval -> {
                val localizedResources =
                    (LocalLocalizedContext.current ?: LocalContext.current.forHermesLocale(locale)).resources
                val model = buildApprovalReviewModel(part, resolvedDevice = null, resources = localizedResources)
                if (zh) "待审批 · ${model.title}" else "Pending approval · ${model.title}"
            }
            is Part.Clarify -> {
                val q =
                    part.questions
                        .firstOrNull()
                        ?.question
                        ?.trim()
                        .orEmpty()
                if (q.isNotBlank()) {
                    if (zh) "待澄清 · $q" else "Needs clarification · $q"
                } else {
                    if (zh) "需要澄清" else "Needs clarification"
                }
            }
            else -> if (zh) "待处理请求" else "Pending request"
        }
    val shape = RoundedCornerShape(14.dp)
    Row(
        modifier =
            modifier
                .fillMaxWidth()
                .padding(bottom = 6.dp)
                .heightIn(min = 42.dp)
                .clip(shape)
                .background(scheme.surfaceContainerLow, shape)
                .border(0.75.dp, accent.copy(alpha = 0.45f), shape)
                .clickable(
                    role = Role.Button,
                    onClickLabel = if (zh) "展开待处理请求" else "Expand pending request",
                    onClick = onExpand,
                ).padding(start = 12.dp, end = 8.dp, top = 4.dp, bottom = 4.dp)
                .testTag("composer-prompt-minimized-bar"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        HermesIconGlyph(
            icon = if (isApproval) HermesIcon.Shield else HermesIcon.Help,
            contentDescription = null,
            size = 16.dp,
            tint = accent,
        )
        Text(
            text = summary,
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.Medium,
            color = scheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        if (requestCount > 1) {
            Text(
                text = if (zh) "$requestCount 项" else "$requestCount items",
                style = MaterialTheme.typography.labelSmall.tabular(),
                color = scheme.onSurfaceVariant,
                maxLines = 1,
            )
        }
        if (timing.label.isNotBlank()) {
            Text(
                text = timing.label,
                style = MaterialTheme.typography.labelSmall.tabular(),
                color = scheme.onSurfaceVariant,
                maxLines = 1,
            )
        }
        val expandShape = RoundedCornerShape(10.dp)
        Text(
            text = if (zh) "展开" else "Expand",
            modifier =
                Modifier
                    .clip(expandShape)
                    .background(scheme.primaryContainer, expandShape)
                    .padding(horizontal = 10.dp, vertical = 4.dp)
                    .testTag("composer-prompt-expand"),
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.SemiBold,
            color = scheme.onPrimaryContainer,
            maxLines = 1,
        )
    }
}

internal fun resolveApprovalTurnId(
    live: LiveTurn,
    native: NativeTurnStream?,
    admission: String?,
    generation: Long?,
): String? =
    when {
        !admission.isNullOrBlank() -> "adm:$admission"
        generation != null && generation >= 0L -> "gen:$generation"
        native != null && native.admissionId.isNotBlank() -> "adm:${native.admissionId}"
        live.createKey.isNotBlank() -> "create:${live.createKey}"
        live.startedAt > 0L -> "turn:${live.startedAt}"
        else -> null
    }

@Composable
internal fun TargetPromptCard(
    p: Palette,
    live: LiveTurn,
    part: Part,
    readState: MessageReadState?,
    notice: MessageRequest?,
    allowSessionApproval: Boolean,
    busy: String?,
    limit: Dp,
    header: Dp,
    onApproval: (LiveTurn, Part.Approval, String) -> Unit,
    onClarify: (LiveTurn, Part.Clarify, Boolean) -> Unit,
    embedded: Boolean = false,
    headerTrailing: (@Composable () -> Unit)? = null,
    progressiveLongerApproval: Boolean = false,
    stopPending: Boolean = false,
) {
    val native = live.native
    val connected = native?.canAnswer(part) == true
    val stopBlocked = stopPending || native?.stopping == true
    val latestStopBlocked by rememberUpdatedState(stopBlocked)
    val timing = rememberPromptTiming(live, part)
    val guard = LocalPromptGuard.current
    val connection = native?.connection
    val generation = native?.generation
    val admission = native?.admissionId
    val epoch = native?.epoch
    val authorized = guard()

    fun sameQuestion(): Boolean =
        guard() &&
            !live.finished &&
            !part.promptExpired() &&
            live.native === native &&
            native?.connection === connection &&
            native?.generation == generation &&
            native?.admissionId == admission &&
            native?.epoch == epoch &&
            live.parts.singleOrNull { it.promptSection() == part.promptSection() } === part

    val seen: (suspend (() -> Boolean) -> Unit)? =
        if (part is Part.Approval &&
            connected &&
            !stopBlocked &&
            !timing.expired &&
            native.connection?.contract == NativeChatContract.PlainDesktop
        ) {
            { visible ->
                live.acknowledgeVisibleApproval(part) { visible() && !latestStopBlocked && sameQuestion() }
            }
        } else {
            null
        }
    VisibleRequestCard(readState, notice, seen, ::sameQuestion) {
        when (part) {
            is Part.Approval ->
                key(connection, generation, admission, epoch, part) {
                    val approvalWithReason = LocalNativeApprovalWithReason.current
                    val approvalWithInclude = LocalNativeApprovalWithInclude.current
                    val inherited = LocalApprovalReviewContext.current
                    val activeProfile = if (connected && authorized) connection?.profile?.takeIf(String::isNotBlank) else null
                    val activeSessionId =
                        if (connected && authorized) connection?.subscription?.sessionId?.takeIf(String::isNotBlank) else null
                    val reviewContext =
                        ApprovalReviewContext(
                            botName =
                                inherited
                                    ?.botName
                                    ?.takeIf { activeProfile != null && inherited.botProfile == activeProfile && it.isNotBlank() }
                                    ?: activeProfile,
                            botProfile = activeProfile,
                            sessionLabel =
                                inherited
                                    ?.sessionLabel
                                    ?.takeIf { activeSessionId != null && inherited.sessionId == activeSessionId && it.isNotBlank() }
                                    ?: activeSessionId,
                            sessionId = activeSessionId,
                            contract = connection?.contract,
                            countdownText = timing.label.takeIf(String::isNotEmpty),
                            accountKey = inherited?.accountKey?.takeIf(String::isNotBlank),
                            turnId = resolveApprovalTurnId(live, native, admission, generation),
                        )
                    val available = connected && authorized && !timing.expired
                    val submitWithReason: ((String, String?) -> Unit)? =
                        if (approvalWithReason == null || !part.offersDenialReason(connection?.contract)) {
                            null
                        } else {
                            { choice, reason ->
                                if (!latestStopBlocked && sameQuestion()) {
                                    approvalWithReason(live, part, choice, reason)
                                }
                            }
                        }
                    val submitWithInclude: ((String, String?, List<Int>?) -> Unit)? =
                        if (approvalWithInclude == null) {
                            null
                        } else {
                            { choice, reason, include ->
                                if (!latestStopBlocked && sameQuestion()) {
                                    val cleanReason =
                                        if (choice == "deny" && part.offersDenialReason(connection?.contract)) {
                                            reason
                                        } else {
                                            null
                                        }
                                    val cleanInclude =
                                        if (choice != "deny" && part.jobs.isNotEmpty()) {
                                            include
                                        } else {
                                            null
                                        }
                                    approvalWithInclude(live, part, choice, cleanReason, cleanInclude)
                                }
                            }
                        }
                    CompositionLocalProvider(LocalApprovalReviewContext provides reviewContext) {
                        if (embedded) {
                            ApprovalMorphContent(
                                p = p,
                                part = part,
                                compact = limit < 320.dp,
                                busy = busy == part.requestId,
                                available = available,
                                blocked = busy != null || stopBlocked,
                                feedback = live.promptFeedback[part.requestId],
                                allowSession = allowSessionApproval && part.canRespond("session", connection?.contract),
                                allowPermanent = part.canRespond("always", connection?.contract),
                                showSessionContext = false,
                                onSubmitWithReason = submitWithReason,
                                onSubmitWithInclude = submitWithInclude,
                                headerTrailing = headerTrailing,
                                progressiveLongerApproval = progressiveLongerApproval,
                                maxPanelHeight =
                                    if (limit != Dp.Infinity) {
                                        (limit - header).coerceAtLeast(0.dp)
                                    } else {
                                        Dp.Unspecified
                                    },
                                onSubmit = { choice ->
                                    if (!latestStopBlocked && sameQuestion()) {
                                        onApproval(live, part, choice)
                                    }
                                },
                            )
                        } else {
                            ApprovalCard(
                                p = p,
                                part = part,
                                compact = limit < 320.dp,
                                busy = busy == part.requestId,
                                available = available,
                                blocked = busy != null || stopBlocked,
                                feedback = live.promptFeedback[part.requestId],
                                allowSession = allowSessionApproval && part.canRespond("session", connection?.contract),
                                allowPermanent = part.canRespond("always", connection?.contract),
                                showSessionContext = false,
                                onSubmitWithReason = submitWithReason,
                                onSubmitWithInclude = submitWithInclude,
                                progressiveLongerApproval = progressiveLongerApproval,
                                onSubmit = { choice ->
                                    if (!latestStopBlocked && sameQuestion()) {
                                        onApproval(live, part, choice)
                                    }
                                },
                            )
                        }
                    }
                }
            is Part.Clarify -> {
                val id = part.requestId
                val waitingEntry = live.awaitingClarify[id]
                val waiting = waitingEntry?.let { it === native?.connection } == true
                val waitingUnverified = waitingEntry != null && !waiting
                val enabled = connected && native.generation != null && !stopBlocked && busy == null && !waiting
                ClarificationCard(
                    p = p,
                    part = part,
                    drafts = live.clarifyDrafts[id].orEmpty(),
                    enabled = enabled,
                    feedback =
                        when {
                            busy == id -> "提交中…"
                            waitingUnverified && (!connected || generation == null) -> "提交结果待核实"
                            !connected || generation == null -> "暂时无法提交。请核对原会话和连接。"
                            stopBlocked -> "正在核对停止状态，已暂停提交。"
                            busy != null -> "请先核对上一项操作。"
                            else -> live.promptFeedback[id]
                        },
                    bodyLimit = (limit - header - 148.dp).coerceAtLeast(118.dp),
                    countdownText = timing.label.takeIf(String::isNotEmpty),
                    initialQuestion = live.clarifyPositions[id],
                    onPage = { qid -> if (sameQuestion()) live.clarifyPositions[id] = qid },
                    onDraft = { qid, draft ->
                        if (!latestStopBlocked && enabled && sameQuestion()) {
                            live.clarifyDrafts[id] = live.clarifyDrafts[id].orEmpty() + (qid to draft)
                            if (live.promptFeedback[id] == CLARIFY_REVIEW_FEEDBACK) live.promptFeedback.remove(id)
                        }
                    },
                    embedded = embedded,
                    headerTrailing = headerTrailing,
                    onSubmit = { skip -> if (!latestStopBlocked && enabled && sameQuestion()) onClarify(live, part, skip) },
                )
            }
            else -> Unit
        }
    }
}

private data class PromptTimingState(
    val label: String,
    val expired: Boolean,
)

internal fun formatPromptCountdownLabel(
    seconds: Long,
    locale: HermesLocale = HermesLocale.ZH_CN,
): String {
    val zh = locale == HermesLocale.ZH_CN
    return if (seconds > 60) {
        val mins = (seconds + 59) / 60
        if (zh) "剩余约 $mins 分钟" else "About $mins min left"
    } else {
        if (zh) "还剩 $seconds 秒" else "${seconds}s left"
    }
}

@Composable
private fun rememberPromptTiming(
    live: LiveTurn,
    part: Part,
): PromptTimingState {
    val locale = LocalHermesLocale.current
    val zh = locale == HermesLocale.ZH_CN
    val deadline = part.promptExpiry()
    val restored = part is Part.Clarify && part.restored
    val state by produceState(
        initialValue = PromptTimingState(label = "", expired = part.promptExpired()),
        live,
        part,
        deadline,
        locale,
    ) {
        if (deadline == null) {
            value = PromptTimingState(label = "", expired = false)
            return@produceState
        }
        while (true) {
            val ms = deadline - System.currentTimeMillis()
            if (ms <= 0L) {
                value = PromptTimingState(label = "", expired = true)
                live.expirePrompts()
                break
            }
            val seconds = (ms - 1L) / 1000L + 1L
            val left = formatPromptCountdownLabel(seconds, locale)
            value = PromptTimingState(label = left, expired = false)
            delay(if (seconds > 60) (ms - 1L) % 60_000L + 1L else (ms - 1L) % 1_000L + 1L)
        }
    }
    val text =
        listOfNotNull(
            (if (zh) "服务已恢复，回答将作为下一条消息排队" else "Service restored; answer will queue as the next message")
                .takeIf { restored },
            state.label.takeIf { it.isNotEmpty() },
        ).joinToString(" · ")
    return PromptTimingState(label = text, expired = state.expired)
}

@Composable
private fun JumpToLatest(
    onClick: () -> Unit,
    modifier: Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    Box(
        modifier
            .size(HandTarget)
            .semantics { contentDescription = "回到底部" }
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = ripple(bounded = false, radius = 24.dp),
                role = Role.Button,
                onClick = onClick,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier.size(38.dp).matteTonalSurface(
                shape = CircleShape,
                containerColor = scheme.surfaceContainerHigh,
                elevation = 3.dp,
            ),
            contentAlignment = Alignment.Center,
        ) {
            HermesIconGlyph(HermesIcon.ArrowDown, null, size = 21.dp, tint = scheme.primary)
        }
    }
}
