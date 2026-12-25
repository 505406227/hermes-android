package app.hermes.android

import android.graphics.Bitmap
import android.icu.text.BreakIterator
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.hermes.android.designsystem.tabular

private val lightMemberTints =
    listOf(
        Color(0xFF3E7A70),
        Color(0xFFB36B37),
        Color(0xFF4A71A3),
        Color(0xFF945D7A),
        Color(0xFF6B659A),
        Color(0xFF6B7E39),
    )

private val darkMemberTints =
    listOf(
        Color(0xFF6DB8AC),
        Color(0xFFE0A06D),
        Color(0xFF83AEE0),
        Color(0xFFD094B4),
        Color(0xFFA7A1DC),
        Color(0xFFABC071),
    )
private val replyShape = RoundedCornerShape(topStart = 6.dp, topEnd = 20.dp, bottomEnd = 20.dp, bottomStart = 20.dp)

private fun groupTint(
    member: HostedGroupMember?,
    author: String,
    isDark: Boolean,
): Color {
    val palette = if (isDark) darkMemberTints else lightMemberTints
    return palette[Math.floorMod((member?.profile ?: author).hashCode(), palette.size)]
}

@Composable
internal fun GroupReplyBubble(
    p: Palette,
    member: HostedGroupMember?,
    author: String,
    avatar: Bitmap?,
    seq: Long,
    onMention: (String) -> Unit,
    onMemberApproval: ((HostedGroupMember) -> Unit)?,
    decisionLabel: String? = null,
    onDecision: (() -> Unit)? = null,
    onFollowUp: (() -> Unit)? = null,
    topic: HostedGroupEvent? = null,
    onOpenTopic: ((String) -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val isDark = MaterialTheme.colorScheme.surface.luminance() < 0.5f
    val tint = groupTint(member, author, isDark)
    val openMember: (() -> Unit)? =
        if (member != null && onMemberApproval != null) {
            { onMemberApproval(member) }
        } else {
            null
        }
    val bubbleColor = lerp(p.surface, tint, if (isDark) 0.14f else 0.09f)
    Column(
        Modifier
            .fillMaxWidth()
            .testTag("group-member-bubble")
            .clip(replyShape)
            .background(bubbleColor)
            .padding(start = 14.dp, end = 14.dp, top = 5.dp, bottom = 8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        GroupMessageHeader(p, author, member, seq, onMention, decisionLabel, onDecision, onFollowUp, topic, onOpenTopic) {
            GroupMemberAvatar(member, avatar, author, openMember)
        }
        content()
    }
}

@Composable
internal fun GroupMemberAvatar(
    member: HostedGroupMember?,
    image: Bitmap?,
    label: String = member?.label.orEmpty(),
    onClick: (() -> Unit)?,
) {
    val p = LocalPalette.current
    val action = if (onClick != null) "${label}的审批设置" else "${label}的头像"
    val tap = if (onClick == null) Modifier else Modifier.clickable(role = Role.Button, onClick = onClick)
    Box(
        Modifier.size(48.dp).clip(CircleShape).then(tap).semantics {
            contentDescription = action
        },
        contentAlignment = Alignment.Center,
    ) {
        if (member != null || label.isBlank()) {
            BotAvatar(
                botKey = if (member?.isLocal == true) member.profile else member?.id,
                size = 36.dp,
                bitmap = image,
                isRemote = member?.isLocal != true,
            )
        } else {
            val initial =
                remember(label) {
                    val name = label.trim()
                    val glyphs = BreakIterator.getCharacterInstance()
                    glyphs.setText(name)
                    name.substring(0, glyphs.next())
                }
            val isDark = MaterialTheme.colorScheme.surface.luminance() < 0.5f
            val tint = groupTint(member, label, isDark)
            Box(
                Modifier.size(36.dp).background(lerp(p.surface, tint, if (isDark) 0.28f else 0.24f), CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Text(initial, color = p.ink, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
            }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun GroupMessageHeader(
    p: Palette,
    author: String,
    member: HostedGroupMember?,
    seq: Long,
    onMention: (String) -> Unit,
    decisionLabel: String? = null,
    onDecision: (() -> Unit)? = null,
    onFollowUp: (() -> Unit)? = null,
    topic: HostedGroupEvent? = null,
    onOpenTopic: ((String) -> Unit)? = null,
    leading: (@Composable () -> Unit)? = null,
) {
    val typography = MaterialTheme.typography
    Row(
        Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        leading?.invoke()
        val tap =
            if (member == null) {
                Modifier
            } else {
                Modifier
                    .clip(RoundedCornerShape(10.dp))
                    .clickable(role = Role.Button, onClickLabel = "提及 ${member.label}") {
                        onMention(member.handle)
                    }
            }
        Box(
            Modifier.weight(1f).heightIn(min = 48.dp).then(tap),
            contentAlignment = Alignment.CenterStart,
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    author,
                    modifier = Modifier.weight(1f, fill = false),
                    color = p.ink,
                    style = typography.titleSmallEmphasized,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                if (topic != null && onOpenTopic != null) {
                    Text(
                        "话题 #${topic.seq}",
                        Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .clickable(role = Role.Button, onClickLabel = "查看话题开头") {
                                onOpenTopic(topic.id)
                            }.padding(horizontal = 10.dp, vertical = 12.dp),
                        style = typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
        if (decisionLabel != null && onDecision != null) {
            Box(
                Modifier
                    .heightIn(min = 48.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .testTag("project-decision-$seq")
                    .clickable(role = Role.Button, onClick = onDecision)
                    .padding(horizontal = 6.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    decisionLabel,
                    color = p.accent,
                    style = typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                )
            }
        }
        if (onFollowUp == null) {
            Text("#$seq", color = p.ink2, style = typography.labelSmall.tabular())
        } else {
            Row(
                modifier =
                    Modifier
                        .widthIn(min = 48.dp)
                        .heightIn(min = 48.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .clickable(role = Role.Button, onClick = onFollowUp)
                        .semantics { contentDescription = "跟进第 $seq 条消息" },
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.End),
            ) {
                Text("#$seq", color = p.ink2, style = typography.labelSmall.tabular())
            }
        }
    }
}
