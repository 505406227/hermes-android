package app.hermes.android

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.hermes.android.designsystem.tabular
import kotlinx.coroutines.launch

@Composable
private fun QuestionInput(
    p: Palette,
    question: ClarifyQuestion,
    draft: ClarifyDraft,
    enabled: Boolean,
    onChange: (ClarifyDraft) -> Unit,
) {
    val typography = MaterialTheme.typography
    val keyboard = LocalFocusManager.current
    val optionShape = RoundedCornerShape(12.dp)
    for (option in question.choices) {
        val answer = option.clarifyChoiceValue()
        val checked = answer in draft.choices
        Row(
            Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .clip(optionShape)
                .background(if (checked) p.accentSoft else p.surface, optionShape)
                .toggleable(
                    value = checked,
                    enabled = enabled,
                    role = if (question.multiSelect) Role.Checkbox else Role.RadioButton,
                    onValueChange = {
                        keyboard.clearFocus()
                        onChange(draft.pick(answer, question.multiSelect))
                    },
                ).padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (question.multiSelect) {
                Checkbox(checked = checked, enabled = enabled, onCheckedChange = null)
            } else {
                RadioButton(selected = checked, enabled = enabled, onClick = null)
            }
            Text(
                if (option.endsWith(CLARIFY_RECOMMENDED_LABEL)) "$answer（推荐）" else answer,
                color = p.ink,
                style = typography.bodyMedium,
            )
        }
    }
    var showCustom by remember { mutableStateOf(false) }
    val focus = remember { FocusRequester() }
    if (question.choices.isNotEmpty() && draft.text.isEmpty() && !showCustom) {
        HermesButton(
            text = "其他回答",
            style = HermesButtonStyle.Text,
            enabled = enabled,
            onClick = { showCustom = true },
        )
    } else {
        OutlinedTextField(
            value = draft.text,
            onValueChange = { onChange(draft.type(it, question.multiSelect)) },
            label = { Text(if (question.choices.isEmpty()) "你的回答" else "其他回答") },
            shape = RoundedCornerShape(14.dp),
            modifier = Modifier.fillMaxWidth().focusRequester(focus),
            enabled = enabled,
            maxLines = 5,
        )
        if (showCustom) LaunchedEffect(Unit) { focus.requestFocus() }
    }
}

@Composable
private fun ClarificationConflict(
    p: Palette,
    page: ClarifyPage,
    enabled: Boolean,
    onChange: (ClarifyDraft) -> Unit,
) {
    val stored = requireNotNull(page.stored)
    Text("已存答案与本机草稿不同", style = MaterialTheme.typography.bodySmall, color = p.ink2)
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        for (local in listOf(false, true)) {
            val draft = if (local) page.draft.copy(reviewed = stored.reviewed) else stored
            Column(
                Modifier.weight(1f).background(p.surface, RoundedCornerShape(12.dp)).padding(top = 12.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(
                    draft.answer()?.joinToString("、") ?: if (draft.skipped) "已跳过" else "未填写",
                    color = p.ink,
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(horizontal = 10.dp),
                )
                HermesButton(
                    text = if (local) "保留草稿" else "使用已存",
                    style = HermesButtonStyle.Text,
                    enabled = enabled,
                    onClick = { onChange(draft) },
                )
            }
        }
    }
}

@Composable
private fun ClarificationPage(
    p: Palette,
    page: ClarifyPage,
    enabled: Boolean,
    bodyLimit: Dp,
    onChange: (ClarifyDraft) -> Unit,
) {
    val q = page.question
    Column(
        Modifier.fillMaxWidth().heightIn(max = bodyLimit).verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(q.question, color = p.ink, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
            if (!page.conflict && !page.draft.skipped && q.choices.isNotEmpty() && q.multiSelect) {
                HermesTonalBadge(
                    text = "可多选",
                    tone = HermesBadgeTone.Neutral,
                    tabular = false,
                )
            }
        }
        when {
            page.conflict -> ClarificationConflict(p, page, enabled, onChange)
            page.draft.skipped -> Text("已跳过本题", color = p.ink2, style = MaterialTheme.typography.bodyMedium)
            else -> QuestionInput(p, q, page.draft, enabled, onChange)
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun ClarificationCard(
    p: Palette,
    part: Part.Clarify,
    drafts: Map<String, ClarifyDraft>,
    enabled: Boolean,
    feedback: String?,
    onDraft: (String, ClarifyDraft) -> Unit,
    bodyLimit: Dp = 420.dp,
    initialQuestion: String? = null,
    onPage: (String) -> Unit = {},
    countdownText: String? = null,
    embedded: Boolean = false,
    headerTrailing: (@Composable () -> Unit)? = null,
    onSubmit: (skipAll: Boolean) -> Unit,
) {
    if (part.questions.isEmpty()) return
    val scheme = MaterialTheme.colorScheme
    if (part.resolved != null) {
        val result =
            when (part.resolved) {
                "resolved" ->
                    if (part.lockedAnswers.size == part.questions.size &&
                        part.lockedAnswers.values.any { it != null }
                    ) {
                        "已回答"
                    } else {
                        "已处理"
                    }
                "timeout" -> "问题已超时"
                "expired" -> "问题已过期"
                "interrupted" -> "回合已中断"
                else -> part.resolved
            }
        Row(
            modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp).semantics(mergeDescendants = true) {},
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            HorizontalDivider(
                modifier = Modifier.weight(1f),
                color = scheme.outlineVariant.copy(alpha = 0.65f),
            )
            Text(
                text = result,
                color = scheme.onSurfaceVariant,
                fontSize = 11.sp,
                lineHeight = 14.sp,
            )
            HorizontalDivider(
                modifier = Modifier.weight(1f),
                color = scheme.outlineVariant.copy(alpha = 0.65f),
            )
        }
        return
    }
    key(part.requestId, part.questions) {
        val typography = MaterialTheme.typography
        val pages = part.pages(drafts)
        val firstConflict = pages.indexOfFirst { it.conflict }
        val firstMissing = pages.indexOfFirst { it.incomplete }
        val review = if (firstConflict >= 0) firstConflict else firstMissing
        val lastRead = part.questions.indexOfFirst { it.qid == initialQuestion }
        val pager = rememberPagerState(initialPage = if (lastRead >= 0) lastRead else review.coerceAtLeast(0)) { pages.size }
        val index = pager.currentPage
        val page = pages[index]
        val multiple = pages.size > 1
        val scope = rememberCoroutineScope()
        val reducedMotion = rememberReducedMotion()
        val focus = LocalFocusManager.current
        val editable = enabled && !pager.isScrollInProgress
        val next =
            when {
                index < pages.lastIndex -> index + 1
                review in 0 until index -> review
                else -> null
            }
        if (multiple) {
            LaunchedEffect(pager) {
                snapshotFlow { pager.settledPage }.collect { onPage(part.questions[it].qid) }
            }
        }
        LaunchedEffect(pager) {
            snapshotFlow { pager.isScrollInProgress }.collect { if (it) focus.clearFocus() }
        }

        fun goTo(position: Int) {
            scope.launch {
                if (reducedMotion) pager.scrollToPage(position) else pager.animateScrollToPage(position)
            }
        }

        val cardShape = RoundedCornerShape(16.dp)
        val containerModifier =
            if (embedded) {
                Modifier.fillMaxWidth().testTag("clarification-card")
            } else {
                Modifier
                    .fillMaxWidth()
                    .clip(cardShape)
                    .background(scheme.surfaceContainerLow, cardShape)
                    .border(1.5.dp, scheme.primary.copy(alpha = 0.55f), cardShape)
                    .padding(horizontal = 16.dp, vertical = 12.dp)
                    .testTag("clarification-card")
            }
        Column(
            modifier = containerModifier,
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text("需要澄清", color = p.ink, style = typography.titleSmallEmphasized)
                if (multiple) {
                    Text(
                        "${index + 1} / ${pages.size}",
                        color = p.ink2,
                        style = typography.labelLarge.tabular(),
                    )
                }
                if (!countdownText.isNullOrBlank()) {
                    Box(
                        modifier =
                            Modifier
                                .clip(CircleShape)
                                .background(if (embedded) scheme.surfaceContainerLow else scheme.surfaceContainerHigh, CircleShape)
                                .padding(horizontal = 8.dp, vertical = 2.dp),
                    ) {
                        Text(
                            text = countdownText,
                            color = scheme.onSurfaceVariant,
                            style = typography.labelSmall.tabular(),
                        )
                    }
                }
                Spacer(Modifier.weight(1f))
                if (multiple && !page.conflict) {
                    HermesButton(
                        text = if (page.draft.skipped) "撤销跳过" else "跳过",
                        style = HermesButtonStyle.Text,
                        enabled = editable,
                        onClick = {
                            focus.clearFocus()
                            onDraft(page.question.qid, page.draft.copy(skipped = !page.draft.skipped))
                        },
                    )
                }
                headerTrailing?.invoke()
            }
            val stored = pages.count { !it.changed }
            val hint =
                when {
                    page.conflict && feedback == CLARIFY_REVIEW_FEEDBACK -> null
                    feedback != null -> feedback
                    stored in 1 until pages.size -> "已保存 $stored 题，待提交 ${pages.size - stored} 题"
                    else -> null
                }
            if (hint != null) Text(hint, style = typography.bodySmall, color = p.ink2)
            HorizontalPager(
                state = pager,
                modifier = Modifier.fillMaxWidth().testTag("clarification-pages"),
                key = { pages[it].question.qid },
                pageSpacing = 14.dp,
                verticalAlignment = Alignment.Top,
                userScrollEnabled = multiple,
            ) { position ->
                val current = pages[position]
                ClarificationPage(p, current, enabled, bodyLimit) { draft -> onDraft(current.question.qid, draft) }
            }
            val primaryLabel =
                when {
                    next == null -> "确认并继续"
                    next > index -> "下一题"
                    else -> "核对第 ${next + 1} 题"
                }
            val primaryEnabled = !pager.isScrollInProgress && (next != null || enabled && review < 0 && pages.any { it.changed })
            val showPrevious = index > 0
            val showSingleSkip = !showPrevious && !multiple && !page.conflict
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (showPrevious) {
                    HermesButton(
                        text = "上一题",
                        style = HermesButtonStyle.Tonal,
                        enabled = !pager.isScrollInProgress,
                        onClick = { goTo(index - 1) },
                        modifier = Modifier.weight(1f),
                    )
                } else if (showSingleSkip) {
                    HermesButton(
                        text = "跳过",
                        style = HermesButtonStyle.Tonal,
                        enabled = editable,
                        onClick = { onSubmit(true) },
                        modifier = Modifier.weight(1f),
                    )
                }
                HermesButton(
                    text = primaryLabel,
                    style = HermesButtonStyle.Primary,
                    enabled = primaryEnabled,
                    onClick = {
                        if (!pager.isScrollInProgress) {
                            if (next != null) goTo(next) else onSubmit(false)
                        }
                    },
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}
