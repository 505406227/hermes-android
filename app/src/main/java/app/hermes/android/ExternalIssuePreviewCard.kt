package app.hermes.android

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.net.URI

internal const val EXTERNAL_PREVIEW_MAX_PER_MESSAGE = 6

@Immutable
internal sealed interface ExternalPreviewRef {
    val cacheKey: String
    val canonicalUrl: String

    @Immutable
    data class GitHubPr(
        val owner: String,
        val repo: String,
        val number: Int,
        override val canonicalUrl: String,
    ) : ExternalPreviewRef {
        override val cacheKey: String
            get() = "github:${owner.lowercase()}/${repo.lowercase()}#$number"
    }

    @Immutable
    data class LinearIssue(
        val workspace: String,
        val identifier: String,
        override val canonicalUrl: String,
    ) : ExternalPreviewRef {
        override val cacheKey: String
            get() = "linear:${workspace.lowercase()}/${identifier.uppercase()}"
    }
}

@Immutable
internal sealed interface ExternalIssuePreviewData {
    val cacheKey: String
    val url: String

    @Immutable
    data class GitHub(
        val preview: GitHubPrPreview,
    ) : ExternalIssuePreviewData {
        override val cacheKey: String
            get() = "github:${preview.owner.lowercase()}/${preview.repo.lowercase()}#${preview.number}"
        override val url: String
            get() = preview.url
    }

    @Immutable
    data class Linear(
        val preview: LinearIssuePreview,
    ) : ExternalIssuePreviewData {
        override val cacheKey: String
            get() = "linear:${preview.workspace.lowercase()}/${preview.identifier.uppercase()}"
        override val url: String
            get() = preview.url
    }
}

private val GITHUB_PR_PATH_REGEX =
    Regex("""^/([A-Za-z0-9](?:[A-Za-z0-9-]{0,38}))/([A-Za-z0-9._-]{1,100})/pull/([1-9][0-9]{0,8})(?:/(?:files|commits|checks)?)?/?$""")

private val LINEAR_ISSUE_PATH_REGEX =
    Regex("""^/([A-Za-z0-9][A-Za-z0-9-]{0,63})/issue/([A-Za-z][A-Za-z0-9]{0,15}-[1-9][0-9]{0,7})(?:/[A-Za-z0-9._-]{1,120})?/?$""")

private val BARE_EXTERNAL_PREVIEW_URL_REGEX =
    Regex("""https://(?:github\.com|linear\.app)/[^\s<>()\[\]"']+""", RegexOption.IGNORE_CASE)

private val SAFE_HEX_COLOR_REGEX = Regex("""^#?([0-9A-Fa-f]{6})$""")

/**
 * Recognizes standard read-only GitHub PR or Linear Issue `https://` URLs with strict host & path validation.
 * Pure local parser — never performs any network request or direct third-party API call.
 */
internal fun parseExternalPreviewUrl(rawUrl: String): ExternalPreviewRef? {
    val trimmed = rawUrl.trim()
    if (trimmed.isEmpty() || trimmed.any { it.isWhitespace() || it.isISOControl() }) return null
    val uri = runCatching { URI(trimmed) }.getOrNull() ?: return null
    if (!uri.scheme.equals("https", ignoreCase = true)) return null
    if (uri.rawUserInfo != null) return null
    if (uri.port != -1 && uri.port != 443) return null
    val host = uri.host?.lowercase() ?: return null
    val path = uri.rawPath ?: return null
    if (".." in path || "%2e" in path.lowercase() || "%2f" in path.lowercase()) return null

    return when (host) {
        "github.com" -> {
            val match = GITHUB_PR_PATH_REGEX.matchEntire(path) ?: return null
            val owner = match.groupValues[1]
            val repo = match.groupValues[2]
            if (repo == "." || repo == ".." || ".." in repo) return null
            val number = match.groupValues[3].toIntOrNull()?.takeIf { it > 0 } ?: return null
            ExternalPreviewRef.GitHubPr(
                owner = owner,
                repo = repo,
                number = number,
                canonicalUrl = "https://github.com/$owner/$repo/pull/$number",
            )
        }
        "linear.app" -> {
            val match = LINEAR_ISSUE_PATH_REGEX.matchEntire(path) ?: return null
            val workspace = match.groupValues[1].lowercase()
            val identifier = match.groupValues[2].uppercase()
            ExternalPreviewRef.LinearIssue(
                workspace = workspace,
                identifier = identifier,
                canonicalUrl = "https://linear.app/$workspace/issue/$identifier",
            )
        }
        else -> null
    }
}

/**
 * Extracts unique GitHub PR & Linear Issue references from parsed prose runs (ignoring inline code spans),
 * bounded by [limit] (default 6 per message).
 */
internal fun extractExternalPreviewRefs(
    runs: List<AssistantRun>,
    limit: Int = EXTERNAL_PREVIEW_MAX_PER_MESSAGE,
): List<ExternalPreviewRef> {
    if (limit <= 0 || runs.isEmpty()) return emptyList()
    val seen = LinkedHashSet<String>()
    val result = mutableListOf<ExternalPreviewRef>()

    fun record(raw: String) {
        if (result.size >= limit) return
        val ref = parseExternalPreviewUrl(raw) ?: return
        if (seen.add(ref.cacheKey)) {
            result += ref
        }
    }

    for (run in runs) {
        if (result.size >= limit) break
        if (run.style.code) continue
        run.style.url?.let(::record)
        if ("https://" in run.text.lowercase()) {
            for (match in BARE_EXTERNAL_PREVIEW_URL_REGEX.findAll(run.text)) {
                val cleaned = match.value.trimEnd('.', ',', ';', ':', '!', '?', ')', ']', '}')
                record(cleaned)
                if (result.size >= limit) break
            }
        }
    }
    return result
}

internal fun lookupExternalPreview(
    ref: ExternalPreviewRef,
    previews: Map<String, ExternalIssuePreviewData>,
): ExternalIssuePreviewData? = previews[ref.cacheKey] ?: previews[ref.canonicalUrl]

internal fun formatGitHubPrStatusLabel(
    state: String,
    draft: Boolean,
): String =
    when {
        state.equals("merged", ignoreCase = true) -> "已合并"
        draft -> "草稿"
        state.equals("open", ignoreCase = true) -> "开放中"
        state.equals("closed", ignoreCase = true) -> "已关闭"
        else -> state.ifBlank { "未知" }
    }

internal fun formatGitHubDiffSummary(
    additions: Int?,
    deletions: Int?,
): Pair<String?, String?> {
    val add = additions?.takeIf { it >= 0 }?.let { "+$it" }
    val del = deletions?.takeIf { it >= 0 }?.let { "-$it" }
    return add to del
}

internal fun parseSafeHexColor(raw: String?): Color? {
    val match = raw?.trim()?.let { SAFE_HEX_COLOR_REGEX.matchEntire(it) } ?: return null
    val rgb = match.groupValues[1].toIntOrNull(16) ?: return null
    return Color(0xFF000000.toInt() or rgb)
}

internal fun safeExternalPreviewOpenUrl(rawUrl: String): String? {
    val ref = parseExternalPreviewUrl(rawUrl) ?: return null
    return ref.canonicalUrl
}

private val GitHubMergedLight = Color(0xFF7B52AB)
private val GitHubMergedDark = Color(0xFFC29FF2)

@Composable
private fun resolvePreviewDotColor(data: ExternalIssuePreviewData): Color {
    val scheme = MaterialTheme.colorScheme
    val semantic = LocalHermesSemanticColors.current
    val isDark = scheme.surface.luminance() < 0.5f
    return when (data) {
        is ExternalIssuePreviewData.GitHub -> {
            val pr = data.preview
            when {
                pr.state.equals("merged", ignoreCase = true) -> if (isDark) GitHubMergedDark else GitHubMergedLight
                pr.draft -> scheme.outline
                pr.state.equals("open", ignoreCase = true) -> semantic.success
                else -> semantic.danger
            }
        }
        is ExternalIssuePreviewData.Linear -> {
            val issue = data.preview
            parseSafeHexColor(issue.stateColor) ?: when (issue.stateType.lowercase()) {
                "completed" -> semantic.success
                "canceled", "cancelled" -> semantic.danger
                "started" -> semantic.waiting
                "triage", "unstarted" -> semantic.warning
                else -> scheme.outline
            }
        }
    }
}

/**
 * Compact single-line inline status capsule for a lazily resolved GitHub PR or Linear Issue.
 * Tapping opens a minimalist read-only detail bottom sheet (handle only, no title bar or close icon).
 */
@Composable
internal fun ExternalIssuePreviewPill(
    data: ExternalIssuePreviewData,
    onOpenBrowser: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    val semantic = LocalHermesSemanticColors.current
    val dotColor = resolvePreviewDotColor(data)
    var sheetOpen by remember(data.cacheKey) { mutableStateOf(false) }

    val badgeId =
        when (data) {
            is ExternalIssuePreviewData.GitHub -> "PR #${data.preview.number}"
            is ExternalIssuePreviewData.Linear -> data.preview.identifier
        }
    val title =
        when (data) {
            is ExternalIssuePreviewData.GitHub -> data.preview.title
            is ExternalIssuePreviewData.Linear -> data.preview.title
        }
    val statusDesc =
        when (data) {
            is ExternalIssuePreviewData.GitHub -> formatGitHubPrStatusLabel(data.preview.state, data.preview.draft)
            is ExternalIssuePreviewData.Linear -> data.preview.stateName
        }

    Row(
        modifier =
            modifier
                .fillMaxWidth()
                .heightIn(min = 36.dp)
                .clip(CircleShape)
                .background(scheme.surfaceContainerLow, CircleShape)
                .border(0.5.dp, scheme.outlineVariant, CircleShape)
                .semantics {
                    role = Role.Button
                    contentDescription = "$badgeId，$statusDesc，$title，点击查看详情"
                }.clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    role = Role.Button,
                ) {
                    sheetOpen = true
                }.padding(horizontal = 12.dp, vertical = 7.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier =
                Modifier
                    .size(8.dp)
                    .clip(CircleShape)
                    .background(dotColor, CircleShape),
        )
        Text(
            text = badgeId,
            color = scheme.onSurface,
            style = MaterialTheme.typography.labelSmall.tabular(),
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
        )
        Text(
            text = title,
            modifier = Modifier.weight(1f),
            color = scheme.onSurfaceVariant,
            fontSize = 12.sp,
            lineHeight = 16.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        when (data) {
            is ExternalIssuePreviewData.GitHub -> {
                val (addText, delText) = formatGitHubDiffSummary(data.preview.additions, data.preview.deletions)
                if (addText != null || delText != null) {
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                        if (addText != null) {
                            Text(
                                text = addText,
                                color = semantic.success,
                                style = MaterialTheme.typography.labelSmall.tabular(),
                                fontWeight = FontWeight.Medium,
                                maxLines = 1,
                            )
                        }
                        if (delText != null) {
                            Text(
                                text = delText,
                                color = semantic.danger,
                                style = MaterialTheme.typography.labelSmall.tabular(),
                                fontWeight = FontWeight.Medium,
                                maxLines = 1,
                            )
                        }
                    }
                } else {
                    Text(
                        text = statusDesc,
                        color = scheme.onSurfaceVariant,
                        style = MaterialTheme.typography.labelSmall,
                        maxLines = 1,
                    )
                }
            }
            is ExternalIssuePreviewData.Linear -> {
                if (data.preview.stateName.isNotBlank()) {
                    Text(
                        text = data.preview.stateName,
                        color = scheme.onSurfaceVariant,
                        style = MaterialTheme.typography.labelSmall,
                        maxLines = 1,
                    )
                }
            }
        }
    }

    if (sheetOpen) {
        ExternalIssueDetailSheet(
            data = data,
            onOpenBrowser = { url ->
                sheetOpen = false
                onOpenBrowser(url)
            },
            onDismiss = { sheetOpen = false },
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
internal fun ExternalIssueDetailSheet(
    data: ExternalIssuePreviewData,
    onOpenBrowser: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val semantic = LocalHermesSemanticColors.current
    val dotColor = resolvePreviewDotColor(data)
    val safeOpenUrl = remember(data.url) { safeExternalPreviewOpenUrl(data.url) }
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
        containerColor = scheme.surfaceContainer,
        dragHandle = { HermesBottomSheetHandle() },
    ) {
        Column(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .verticalScroll(rememberScrollState())
                    .padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            when (data) {
                is ExternalIssuePreviewData.GitHub -> {
                    val pr = data.preview
                    val statusLabel = formatGitHubPrStatusLabel(pr.state, pr.draft)
                    val (addText, delText) = formatGitHubDiffSummary(pr.additions, pr.deletions)
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(Modifier.size(9.dp).clip(CircleShape).background(dotColor, CircleShape))
                        Text(
                            text = "${pr.owner}/${pr.repo} · PR #${pr.number}",
                            color = scheme.onSurfaceVariant,
                            style = MaterialTheme.typography.labelMedium.tabular(),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        HermesTonalBadge(
                            text = statusLabel,
                            tone =
                                when {
                                    pr.state.equals("merged", ignoreCase = true) -> HermesBadgeTone.Tertiary
                                    pr.draft -> HermesBadgeTone.Neutral
                                    pr.state.equals("open", ignoreCase = true) -> HermesBadgeTone.Success
                                    else -> HermesBadgeTone.Danger
                                },
                            tabular = false,
                        )
                    }
                    Text(
                        text = pr.title,
                        color = scheme.onSurface,
                        fontSize = 15.sp,
                        lineHeight = 21.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        if (pr.author.isNotBlank()) {
                            HermesTonalBadge(text = "@${pr.author}", tone = HermesBadgeTone.Neutral, tabular = false)
                        }
                        if (pr.headRef.isNotBlank() && pr.baseRef.isNotBlank()) {
                            HermesTonalBadge(text = "${pr.headRef} → ${pr.baseRef}", tone = HermesBadgeTone.Secondary, tabular = false)
                        }
                        if (addText != null) {
                            HermesTonalBadge(text = addText, tone = HermesBadgeTone.Success, tabular = true)
                        }
                        if (delText != null) {
                            HermesTonalBadge(text = delText, tone = HermesBadgeTone.Danger, tabular = true)
                        }
                        pr.changedFiles?.takeIf { it >= 0 }?.let { files ->
                            HermesTonalBadge(text = "$files 个文件", tone = HermesBadgeTone.Neutral, tabular = true)
                        }
                    }
                    if (pr.bodyExcerpt.isNotBlank()) {
                        Box(
                            modifier =
                                Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(16.dp))
                                    .background(scheme.surfaceContainerLow, RoundedCornerShape(16.dp))
                                    .padding(12.dp),
                        ) {
                            Text(
                                text = pr.bodyExcerpt,
                                color = scheme.onSurfaceVariant,
                                fontSize = 13.5.sp,
                                lineHeight = 20.sp,
                                maxLines = 10,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
                is ExternalIssuePreviewData.Linear -> {
                    val issue = data.preview
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(Modifier.size(9.dp).clip(CircleShape).background(dotColor, CircleShape))
                        Text(
                            text =
                                if (issue.teamName.isNotBlank()) {
                                    "${issue.teamName} · ${issue.identifier}"
                                } else {
                                    issue.identifier
                                },
                            color = scheme.onSurfaceVariant,
                            style = MaterialTheme.typography.labelMedium.tabular(),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        if (issue.stateName.isNotBlank()) {
                            HermesTonalBadge(text = issue.stateName, tone = HermesBadgeTone.Secondary, tabular = false)
                        }
                    }
                    Text(
                        text = issue.title,
                        color = scheme.onSurface,
                        fontSize = 15.sp,
                        lineHeight = 21.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        if (issue.priorityLabel.isNotBlank()) {
                            HermesTonalBadge(text = issue.priorityLabel, tone = HermesBadgeTone.Warning, tabular = false)
                        }
                        if (!issue.assignee.isNullOrBlank()) {
                            HermesTonalBadge(text = issue.assignee, tone = HermesBadgeTone.Neutral, tabular = false)
                        }
                        issue.labels.filter { it.isNotBlank() }.take(6).forEach { label ->
                            HermesTonalBadge(text = label, tone = HermesBadgeTone.Neutral, tabular = false)
                        }
                    }
                    if (issue.bodyExcerpt.isNotBlank()) {
                        Box(
                            modifier =
                                Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(16.dp))
                                    .background(scheme.surfaceContainerLow, RoundedCornerShape(16.dp))
                                    .padding(12.dp),
                        ) {
                            Text(
                                text = issue.bodyExcerpt,
                                color = scheme.onSurfaceVariant,
                                fontSize = 13.5.sp,
                                lineHeight = 20.sp,
                                maxLines = 10,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }

            if (safeOpenUrl != null) {
                HermesButton(
                    text = "在浏览器中打开",
                    onClick = { onOpenBrowser(safeOpenUrl) },
                    modifier = Modifier.fillMaxWidth(),
                    style = HermesButtonStyle.Primary,
                )
            } else {
                Text(
                    text = "链接不可用",
                    color = semantic.warning,
                    fontSize = 12.sp,
                )
            }
        }
    }
}
