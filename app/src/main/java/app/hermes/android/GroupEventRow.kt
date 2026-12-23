package app.hermes.android

import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.unit.dp

private val ownGroupBubbleShape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp, bottomEnd = 6.dp, bottomStart = 20.dp)
private val noticeShape = RoundedCornerShape(16.dp)

@Composable
internal fun GroupActivityLine(text: String) {
    Box(Modifier.fillMaxWidth().padding(vertical = 4.dp), contentAlignment = Alignment.Center) {
        Text(text, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.labelMedium)
    }
}

@Composable
internal fun GroupEventRow(
    p: Palette,
    event: HostedGroupEvent,
    member: HostedGroupMember?,
    avatar: Bitmap?,
    onMention: (String) -> Unit,
    onMemberApproval: ((HostedGroupMember) -> Unit)?,
    download: ((HostedGroupEvent, HostedGroupFile) -> Unit)?,
    onWorkgroupProposal: ((HostedGroupEvent, WorkgroupProposal) -> Unit)?,
    decisionLabel: String? = null,
    onDecision: (() -> Unit)? = null,
    room: HostedGroupRoom? = null,
    onFollowUp: (() -> Unit)? = null,
    topic: HostedGroupEvent? = null,
    onOpenTopic: ((String) -> Unit)? = null,
    onKeep: ((HostedGroupEvent, HostedGroupFile?) -> Unit)? = null,
    onShare: ((ShareAnchor) -> Unit)? = null,
    onRevealed: (() -> Unit)? = null,
    latest: Boolean = false,
) {
    val scheme = MaterialTheme.colorScheme
    val typography = MaterialTheme.typography
    val author = event.author.ifBlank { member?.label.orEmpty() }
    val retain = onKeep?.takeIf { !event.excerptOnly && !event.scheduled && !event.notice && (event.mine || event.memberReply) }
    val share =
        onShare?.takeIf { event.canShareMessage() }?.let { open ->
            { open(ShareAnchor.Group(event.id)) }
        }
    if (event.silent) return
    if (event.kind == "room.assignment") {
        GroupActivityLine(event.text)
    } else if (event.notice || event.scheduled) {
        Column(
            Modifier
                .fillMaxWidth()
                .clip(noticeShape)
                .background(p.surface, noticeShape)
                .padding(horizontal = 12.dp, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            GroupMessageHeader(p, author, member, event.seq, onMention)
            Text(event.text, color = p.ink2, style = typography.bodySmall)
            GroupEventFiles(p, event, download)
        }
    } else if (event.mine) {
        Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.End) {
            Column(Modifier.fillMaxWidth(0.86f), horizontalAlignment = Alignment.End) {
                GroupMessageHeader(p, author, null, event.seq, onMention, decisionLabel, onDecision, onFollowUp, topic, onOpenTopic)
                Column(
                    Modifier
                        .clip(ownGroupBubbleShape)
                        .background(scheme.primaryContainer, ownGroupBubbleShape)
                        .padding(horizontal = 16.dp, vertical = 11.dp),
                ) {
                    if (event.text.isNotBlank()) {
                        ReadableMessage(event.text) {
                            Text(
                                event.text,
                                color = scheme.onPrimaryContainer,
                                style = typography.bodyLarge,
                            )
                        }
                    }
                    GroupEventFiles(p, event, download, retain, share)
                }
                val rewrite = LocalGroupRewrite.current.edit?.takeUnless { event.excerptOnly }
                OwnMessageActions(event.text, rewrite?.let { edit -> { edit(event) } })
            }
        }
    } else {
        GroupReplyBubble(
            p,
            member,
            author,
            avatar,
            event.seq,
            onMention,
            onMemberApproval,
            decisionLabel,
            onDecision,
            onFollowUp,
            topic,
            onOpenTopic,
        ) {
            val reply =
                remember(event.text, event.memberReply, onWorkgroupProposal != null) {
                    if (onWorkgroupProposal == null) null else event.workgroupReply()
                }
            val body = reply?.readableText ?: event.text
            val visible = if (onRevealed == null) body.length else groupReplyLength(event.id, body, onRevealed)
            val complete = visible == body.length
            val fresh = remember(event.id) { onRevealed != null }
            val preview =
                PreviewMessage(
                    "room:${room?.key}:${event.id}",
                    fresh = fresh && latest,
                    latest = latest,
                    typing = LocalGroupTyping.current,
                )
            CompositionLocalProvider(LocalPreviewMessage provides preview) {
                ReadableMessage(body) {
                    AssistantMessageBody(
                        p,
                        body,
                        visibleCharacters = visible,
                        animateReveal = !complete,
                        calendarActions = event.memberReply && !event.excerptOnly && !event.notice,
                    )
                }
            }
            GroupEventFiles(p, event, download, retain, share)
            if (complete && body.isNotBlank()) {
                DisableSelection {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                        CopyMessageButton(body, reply = true)
                        if (room != null && event.memberReply && !event.excerptOnly) {
                            ListeningAction(body, profile = room.profile, roomKey = room.key, messageKey = event.id)
                        }
                    }
                }
            }
            if (complete && reply != null && onWorkgroupProposal != null) {
                WorkgroupReplyAction(p, reply.proposal, fromGroup = true) {
                    onWorkgroupProposal(event, reply.proposal)
                }
            }
        }
    }
}

@Composable
private fun GroupEventFiles(
    p: Palette,
    event: HostedGroupEvent,
    download: ((HostedGroupEvent, HostedGroupFile) -> Unit)?,
    onKeep: ((HostedGroupEvent, HostedGroupFile?) -> Unit)? = null,
    onShare: (() -> Unit)? = null,
) {
    val typography = MaterialTheme.typography
    for (file in event.files) {
        val fits = file.size in 1L..MAX_COMPOSER_ATTACHMENT_BYTES.toLong()
        val original =
            !event.excerptOnly &&
                event.id.isNotBlank() &&
                file.id.isNotBlank() &&
                event.files.singleOrNull { it.id == file.id } == file
        val keep: (() -> Unit)? = if (onKeep != null && fits && original) ({ onKeep(event, file) }) else null
        val hasActions = keep != null || onShare != null
        val canDownload = download != null && fits && original
        var open by remember(event, file) { mutableStateOf(false) }
        val title =
            when {
                canDownload -> "保存 ${file.name}"
                event.excerptOnly -> "${file.name} · 打开原消息后保存"
                !original || file.size <= 0L -> "${file.name} · 请刷新核对附件"
                !fits -> "${file.name} · 超出手机下载上限"
                else -> "${file.name} · 当前无法下载"
            }
        DisableSelection {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    title,
                    modifier =
                        Modifier
                            .weight(1f, fill = false)
                            .clip(RoundedCornerShape(14.dp))
                            .combinedClickable(
                                enabled = canDownload || hasActions,
                                role = Role.Button,
                                onClick = { if (canDownload) download?.invoke(event, file) else open = true },
                                onLongClickLabel = if (hasActions) "附件操作" else null,
                                onLongClick = if (hasActions) ({ open = true }) else null,
                            ).heightIn(min = 48.dp)
                            .padding(horizontal = 12.dp, vertical = 14.dp),
                    color = if (canDownload) p.accent else p.ink2,
                    style = typography.labelLarge,
                )
                if (hasActions) {
                    Box {
                        HermesIconButton(AppIconName.More, "${file.name} 的附件操作", onClick = { open = true })
                        TranscriptItemMenu(open, keep, onShare) { open = false }
                    }
                }
            }
        }
    }
}

@Composable
private fun groupReplyLength(
    id: String,
    body: String,
    onRevealed: () -> Unit,
): Int {
    var source by remember(id) { mutableStateOf(body) }
    var shown by remember(id) { mutableIntStateOf(0) }
    val visible = body.reconciledReplyEnd(source, shown)
    LaunchedEffect(id, body) {
        source = body
        shown = visible
        val pace = ReplyPace()
        val documents = DocumentReveal()
        while (shown < body.length) {
            withFrameNanos { time ->
                shown = documents.end(body, shown + pace.step(time, body.length - shown))
            }
        }
        onRevealed()
    }
    return visible
}
