package app.hermes.android

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.hermes.android.designsystem.HermesMotionTokens
import app.hermes.android.designsystem.hermesChevron
import app.hermes.android.designsystem.hermesEnter
import app.hermes.android.designsystem.rememberHermesMotionArmed
import app.hermes.android.designsystem.tabular
import kotlinx.coroutines.delay

private val technicalPreview =
    Regex(
        """(?i)[{}\[\]$\\]|(?:^|\s)(?:https?://|/[\w.-]+/|traceback|at \S+\(|(?:\w+\.)+\w*(?:error|exception)|(?:sh|bash|curl|cd|ssh|git|sudo|python\d*)\s)""",
    )

/** Reads backwards so a streaming preview never has to split the entire transcript into lines. */
internal fun transcriptPreviewLine(
    text: String,
    tail: Boolean = false,
): String {
    var end = text.length
    while (end > 0 && text[end - 1].isWhitespace()) end--
    if (end == 0) return ""
    var start = text.lastIndexOfAny(charArrayOf('\n', '\r'), end - 1) + 1
    while (start < end && text[start].isWhitespace()) start++
    val visible = text.substring(start, end.coerceAtMost(start + 260))
    if (visible.length != end - start || !visible.any(Char::isLetter) || technicalPreview.containsMatchIn(visible)) return ""
    if (end - start <= 240) return visible
    return if (tail) {
        var at = end - 240
        if (text[at].isLowSurrogate()) at++
        "…" + text.substring(at, end)
    } else {
        var at = start + 240
        if (text[at - 1].isHighSurrogate()) at--
        text.substring(start, at) + "…"
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun ReasoningBlock(
    p: Palette,
    segments: List<Part.Reasoning>,
    live: Boolean = false,
    defaultOpen: Boolean = false,
    onToggle: (Int) -> Unit = {},
    onTypedProgress: ((Int, Int) -> Unit)? = null,
) {
    val last = segments.lastOrNull() ?: return
    val typography = MaterialTheme.typography
    val localizedResources = rememberActiveLocalizedResources()
    val holdReading = LocalHoldReadingPosition.current
    val armed = rememberHermesMotionArmed()
    val reducedMotion = rememberReducedMotion()
    val choice = LocalTranscriptDisplay.current
    val anyOpen = segments.any { choice.expanded(it, defaultOpen) }
    val showPreview = !anyOpen && choice.mode == TranscriptDisplayMode.Partial
    val preview =
        if (showPreview) {
            segments
                .asReversed()
                .firstNotNullOfOrNull {
                    transcriptPreviewLine(it.text, tail = live).takeIf(String::isNotEmpty)
                }.orEmpty()
        } else {
            ""
        }
    val currentProgress = rememberUpdatedState(onTypedProgress)
    if (live && onTypedProgress != null) {
        LaunchedEffect(last.segmentId, last.text.length) {
            currentProgress.value?.invoke(last.text.length, last.text.length)
        }
    }
    val nowMs by produceState(
        initialValue = System.currentTimeMillis(),
        live,
        last.segmentId,
        last.done,
        last.startedAtMs,
    ) {
        value = System.currentTimeMillis()
        if (!live || last.done) return@produceState
        while (true) {
            delay(1_000L)
            value = System.currentTimeMillis()
        }
    }
    val elapsed =
        segments.sumOf { if (it.done) it.durationMs else 0L } +
            if (live && !last.done) (nowMs - last.startedAtMs).coerceAtLeast(0L) else 0L
    val label =
        buildString {
            append(
                localizedResources.getString(
                    if (live) R.string.chat_misc_process_thinking else R.string.chat_misc_reasoning_title,
                ),
            )
            if (segments.size > 1) {
                append(" · ")
                append(
                    localizedResources.getQuantityString(
                        R.plurals.chat_misc_reasoning_segments,
                        segments.size,
                        segments.size,
                    ),
                )
            }
            if (elapsed >= 1000 && (!live || !showPreview)) {
                val seconds = (elapsed / 1000L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                append(" · ")
                append(
                    localizedResources.getQuantityString(
                        R.plurals.chat_misc_reasoning_elapsed_seconds,
                        seconds,
                        seconds,
                    ),
                )
            }
        }
    val action =
        localizedResources.getString(
            if (anyOpen) R.string.chat_misc_reasoning_collapse else R.string.chat_misc_reasoning_expand,
        )
    val containerShape = RoundedCornerShape(16.dp)
    Column(
        Modifier
            .fillMaxWidth()
            .clip(containerShape)
            .background(p.surface, containerShape),
    ) {
        TranscriptToggleRow(
            Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .semantics { contentDescription = action }
                .clickable(role = Role.Button, onClickLabel = action) {
                    holdReading()
                    segments.forEach { if (!anyOpen || choice.expanded(it, defaultOpen)) onToggle(it.segmentId) }
                }.padding(horizontal = 12.dp),
        ) {
            if (live && !reducedMotion) {
                LoadingIndicator(
                    modifier = Modifier.size(16.dp),
                    color = p.accent,
                )
            } else {
                Icon(
                    painterResource(R.drawable.ic_brain),
                    null,
                    tint = if (live) p.accent else p.ink2,
                    modifier = Modifier.size(16.dp),
                )
            }
            Spacer(Modifier.width(8.dp))
            Text(
                text = label,
                color = if (live) p.ink else p.ink2,
                style = typography.labelMedium.tabular(),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (preview.isNotEmpty()) {
                Text(
                    preview,
                    Modifier.weight(1f).padding(start = 6.dp),
                    color = p.ink2,
                    style = typography.labelMedium,
                    maxLines = 1,
                    overflow = if (live) TextOverflow.StartEllipsis else TextOverflow.Ellipsis,
                )
            } else {
                Spacer(Modifier.weight(1f))
            }
            ReasoningChevron(p, anyOpen)
        }
        if (anyOpen) {
            Column(
                Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, bottom = 10.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                segments.forEachIndexed { index, part ->
                    key(part.segmentId) {
                        val open = choice.expanded(part, defaultOpen)
                        if (segments.size > 1) {
                            val description =
                                localizedResources.getString(
                                    R.string.chat_misc_reasoning_segment_toggle_description,
                                    index + 1,
                                )
                            TranscriptToggleRow(
                                Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp)
                                    .semantics { contentDescription = description }
                                    .clickable(role = Role.Button) {
                                        holdReading()
                                        onToggle(part.segmentId)
                                    },
                            ) {
                                val duration =
                                    if (part.done && part.durationMs >= 1000L) {
                                        val seconds =
                                            (part.durationMs / 1000L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                                        " · " +
                                            localizedResources.getQuantityString(
                                                R.plurals.chat_misc_reasoning_elapsed_seconds,
                                                seconds,
                                                seconds,
                                            )
                                    } else {
                                        ""
                                    }
                                val segmentLabel =
                                    localizedResources.getString(
                                        R.string.chat_misc_reasoning_segment_label,
                                        index + 1,
                                    )
                                Text(
                                    "$segmentLabel$duration",
                                    Modifier.weight(1f),
                                    color = p.ink2,
                                    style = typography.labelMedium.tabular(),
                                )
                                ReasoningChevron(p, open)
                            }
                        }
                        if (open && part.text.isNotBlank()) {
                            val bodyShape = RoundedCornerShape(12.dp)
                            Box(
                                Modifier
                                    .fillMaxWidth()
                                    .hermesEnter(armed, HermesMotionTokens.Durations.RevealMs, HermesMotionTokens.Displacements.RevealRise)
                                    .clip(bodyShape)
                                    .background(p.chip, bodyShape)
                                    .heightIn(max = 260.dp)
                                    .verticalScroll(rememberScrollState())
                                    .padding(10.dp),
                            ) {
                                Text(part.text, color = p.ink2, style = typography.bodySmall)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ReasoningChevron(
    p: Palette,
    open: Boolean,
) {
    Icon(painterResource(R.drawable.ic_chevron_right), null, tint = p.ink2, modifier = Modifier.size(16.dp).hermesChevron(open))
}
