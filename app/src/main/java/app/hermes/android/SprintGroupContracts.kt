package app.hermes.android

import androidx.compose.runtime.Immutable

@Immutable
internal data class HostedGroupManageCapabilities(
    val canRename: Boolean = false,
    val canStop: Boolean = false,
    val canDisband: Boolean = false,
    val canUpdateMembers: Boolean = false,
    val canEditContext: Boolean = false,
    val canContinue: Boolean = false,
) {
    val hasAny: Boolean
        get() =
            canRename ||
                canStop ||
                canDisband ||
                canUpdateMembers ||
                canEditContext ||
                canContinue
}

@Immutable
internal data class HostedGroupRoomContext(
    val purpose: String = "",
    val notes: String = "",
    val routing: String? = null,
    val leadMemberId: String? = null,
    val routingModes: List<String> = emptyList(),
)

@Immutable
internal data class HostedGroupBoundedState(
    val discussionEventId: String,
    val canContinue: Boolean,
)

@Immutable
internal data class HostedGroupContextDraft(
    val purpose: String,
    val notes: String,
    val routing: String? = null,
    val leadMemberId: String? = null,
)

@Immutable
internal data class HostedGroupMemberEditState(
    val currentMembers: List<HostedGroupMember>,
    val seatableProfiles: List<String>,
    val leadMemberId: String? = null,
    val hasPeerOrUnknownMembers: Boolean = false,
    val roomRevision: Long? = null,
    val idle: Boolean = true,
)
