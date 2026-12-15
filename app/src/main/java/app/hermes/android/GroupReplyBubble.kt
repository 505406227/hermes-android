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
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

private val memberTints =
    listOf(
        Color(0xFF438278),
        Color(0xFFC07743),
        Color(0xFF557CAE),
        Color(0xFFA06986),
        Color(0xFF7872A6),
        Color(0xFF788B43),
    )
private val replyShape = RoundedCornerShape(topStart = 6.dp, topEnd = 20.dp, bottomEnd = 20.dp, bottomStart = 20.dp)

private fun groupTint(
    member: HostedGroupMember?,
    author: String,
): Color = memberTints[Math.floorMod((member?.profile ?: author).hashCode(), memberTints.size)]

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
    content: @Composable ColumnScope.() -> Unit,
) {
    val tint = groupTint(member, author)
    val openMember: (() -> Unit)? =
        if (member != null && onMemberApproval != null) {
            { onMemberApproval(member) }
        } else {
            null
        }
    val bubbleColor = lerp(p.surface, tint, 0.09f)
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        GroupMemberAvatar(member, avatar, author, openMember)
        Column(Modifier.weight(1f)) {
            GroupMessageHeader(p, author, member, seq, onMention, decisionLabel, onDecision, onFollowUp)
            Column(
                Modifier
                    .fillMaxWidth()
                    .testTag("group-member-bubble")
                    .clip(replyShape)
                    .background(bubbleColor, replyShape)
                    .padding(horizontal = 14.dp, vertical = 11.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
                content = content,
            )
        }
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
            val tint = groupTint(member, label)
            Box(
                Modifier.size(36.dp).background(lerp(p.surface, tint, 0.24f), CircleShape),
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
) {
    val typography = MaterialTheme.typography
    Row(
        Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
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
                Icon(painterResource(R.drawable.ic_group_follow), null, Modifier.size(16.dp), tint = p.ink2)
                Text("#$seq", color = p.ink2, style = typography.labelSmall.tabular())
            }
        }
    }
}
