package app.hermes.android

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue

private const val GROUP_MEMBER_REFRESH_HINT = "请先刷新群成员和 Bot 列表"
private const val GROUP_MEMBER_CHANGED_HINT = "成员身份已变化，请重新选择"

@Stable
internal class GroupMemberApprovalState(
    initial: GroupSeatApproval? = null,
) {
    var current by mutableStateOf(initial)
        private set

    val memberId: String?
        get() = current?.member?.id

    fun open(
        member: HostedGroupMember,
        activeRoom: HostedGroupRoom?,
        slot: String?,
        groups: HostedGroups,
        taskAccess: TaskAccess,
        isCurrentSession: () -> Boolean,
        onHint: (String) -> Unit,
    ) {
        val room = activeRoom ?: return
        val draftSlot = slot ?: return
        val original = taskAccess.owner(member.profile)
        val host = taskAccess.owner(room.profile)
        if (!member.isLocal ||
            original == null ||
            host == null ||
            room.members.singleOrNull { it.id == member.id } != member
        ) {
            onHint(GROUP_MEMBER_REFRESH_HINT)
            return
        }
        val canRead = groups.captureRoomRead(room)
        current =
            GroupSeatApproval(member, original) {
                val latest = groups.roomForDraft(draftSlot)
                isCurrentSession() &&
                    taskAccess.retains(original) &&
                    taskAccess.retains(host) &&
                    canRead() &&
                    latest?.key == room.key &&
                    latest.members.singleOrNull { it.id == member.id } == member
            }
    }

    fun openForSession(
        member: HostedGroupMember,
        activeRoom: HostedGroupRoom?,
        slot: String?,
        groups: HostedGroups,
        taskAccess: TaskAccess,
        state: ChatState,
        session: SessionState,
    ) {
        open(
            member = member,
            activeRoom = activeRoom,
            slot = slot,
            groups = groups,
            taskAccess = taskAccess,
            isCurrentSession = { state.current === session },
            onHint = { state.hint = it },
        )
    }

    fun dismiss(expected: GroupSeatApproval? = null) {
        if (expected == null || current === expected) {
            current = null
        }
    }

    fun isActive(): Boolean = current?.allowed?.invoke() == true

    fun clearIfInvalidated(onHint: (String) -> Unit) {
        if (current?.allowed?.invoke() == false) {
            current = null
            onHint(GROUP_MEMBER_CHANGED_HINT)
        }
    }
}

@Composable
internal fun rememberGroupMemberApprovalState(
    profiles: BotProfileStore,
    roomKey: String?,
    onInvalidated: (String) -> Unit,
): GroupMemberApprovalState {
    val state = remember(profiles, roomKey) { GroupMemberApprovalState() }
    val currentOnInvalidated by rememberUpdatedState(onInvalidated)
    LaunchedEffect(state, state.isActive(), state.current) {
        state.clearIfInvalidated(currentOnInvalidated)
    }
    return state
}

@Stable
internal class QuestionForkState {
    var pending by mutableStateOf<QuestionFork?>(null)
        private set

    fun open(review: QuestionFork) {
        pending = review
    }

    fun dismiss(expected: QuestionFork) {
        if (pending === expected) {
            pending = null
        }
    }

    fun confirm(expected: QuestionFork): Boolean {
        if (pending !== expected) return false
        pending = null
        if (!expected.current()) return false
        expected.start()
        return true
    }
}

@Composable
internal fun rememberQuestionForkState(
    key1: Any?,
    key2: Any? = Unit,
    key3: Any? = Unit,
): QuestionForkState = remember(key1, key2, key3) { QuestionForkState() }

@Composable
internal fun QuestionForkHost(forkState: QuestionForkState) {
    forkState.pending?.let { review ->
        QuestionForkDialog(
            review = review,
            close = { forkState.dismiss(review) },
            onConfirm = { forkState.confirm(review) },
        )
    }
}
