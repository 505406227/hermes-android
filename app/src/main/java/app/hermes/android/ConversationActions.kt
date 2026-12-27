package app.hermes.android

import androidx.annotation.DrawableRes
import androidx.compose.runtime.Immutable

/** Strongly-typed IDs for actions surfaced in the Session Hub bottom sheet and conversation menus. */
internal enum class ConversationActionId(
    val labelKey: AppStringKey,
    val subtitleKey: AppStringKey? = null,
) {
    Search(AppStringKey.MENU_SEARCH),
    Share(AppStringKey.ACTION_SHARE),
    Reference(AppStringKey.MENU_REFERENCE),
    Branches(AppStringKey.MENU_BRANCHES),
    InviteGroup(AppStringKey.TOOLS_INVITE),
    IndependentReview(AppStringKey.TOOLS_REVIEW, AppStringKey.TOOLS_REVIEW_HINT),
    Delegate(AppStringKey.TOOLS_DELEGATE, AppStringKey.TOOLS_DELEGATE_HINT),
    ViewGroup(AppStringKey.TOOLS_MEMBERS),
    RenameGroup(AppStringKey.TOOLS_RENAME_ROOM),
    StopGroup(AppStringKey.TOOLS_STOP_GROUP),
    DisbandGroup(AppStringKey.TOOLS_DISBAND),
    ContextUsage(AppStringKey.TOOLS_CONTEXT),
}

/** Grouping sections inside the Session Hub bottom sheet. */
internal enum class ConversationActionSection(
    val titleKey: AppStringKey,
) {
    Tools(AppStringKey.MENU_TOOLS),
    Collaboration(AppStringKey.TOOLS_TOGETHER),
    GroupManage(AppStringKey.TOOLS_GROUP_MANAGE),
}

/** Single action entry rendered in the Session Hub bottom sheet. */
@Immutable
internal data class ConversationAction(
    val id: ConversationActionId,
    val subtitle: String? = null,
    @param:DrawableRes val iconRes: Int = defaultConversationActionIcon(id),
    val section: ConversationActionSection = defaultConversationActionSection(id),
    val destructive: Boolean = id == ConversationActionId.DisbandGroup,
    val badgeCount: Int = 0,
    val onClick: () -> Unit,
)

/** Aggregated live counters displayed as badges in the navigation drawer. */
@Immutable
internal data class DrawerCounts(
    val inboxCount: Int = 0,
    val unreadResultCount: Int = 0,
    val activeScheduleCount: Int = 0,
    val branchCount: Int = 0,
    val archivedCount: Int = 0,
    val inboxUrgent: Boolean = false,
) {
    val totalActionableCount: Int
        get() = inboxCount.coerceAtLeast(0) + unreadResultCount.coerceAtLeast(0)
}

/** Metadata projected from the Dashboard skill directory. */
@Immutable
internal data class SkillCapabilityItem(
    val name: String,
    val category: String = "",
    val description: String = "",
    val enabled: Boolean = false,
)

/** Configuration summary from profiles.describe(name). */
@Immutable
internal data class McpServerCapabilityItem(
    val name: String,
    val enabled: Boolean = false,
)

/** Provider names and sizes of the two built-in memory files. */
@Immutable
internal data class MemoryCapabilitySummary(
    val provider: String = "",
    val availableProviders: List<String> = emptyList(),
    val builtinSizes: Map<String, Long> = emptyMap(),
)

/** Compact read-only runtime summary parsed from `runtime.describe` / active profile context. */
@Immutable
internal data class RuntimeSummary(
    val instanceId: String? = null,
    val authorityEpoch: String? = null,
    val profileId: String? = null,
    val model: String? = null,
    val provider: String? = null,
    val capabilities: List<String> = emptyList(),
    val firstTurn: FirstTurnCapabilities = FirstTurnCapabilities(),
) {
    // The native identity may be the server's absolute profile directory. Never derive a display name from that path.
    val profileName: String? get() = profileId?.takeIf(nativeProfileName::matches)

    val hasContent: Boolean
        get() =
            instanceId != null ||
                authorityEpoch != null ||
                profileName != null ||
                !model.isNullOrBlank() ||
                !provider.isNullOrBlank() ||
                capabilities.isNotEmpty() ||
                firstTurn.model
}

/** Read-only signed-in Nous account identity from `GET /api/auth/me`. */
@Immutable
internal data class AuthAccountInfo(
    val authenticated: Boolean = false,
    val displayName: String? = null,
    val email: String? = null,
    val subject: String? = null,
    val serverHost: String? = null,
) {
    val primaryLabel: String?
        get() =
            displayName?.takeIf { it.isNotBlank() }
                ?: email?.takeIf { it.isNotBlank() }
                ?: subject?.takeIf { it.isNotBlank() }
}

@DrawableRes
internal fun defaultConversationActionIcon(id: ConversationActionId): Int =
    when (id) {
        ConversationActionId.ContextUsage -> R.drawable.ic_info
        ConversationActionId.Search -> R.drawable.ic_session_search
        ConversationActionId.Share -> R.drawable.ic_share
        ConversationActionId.Reference -> R.drawable.ic_attach_document
        ConversationActionId.Branches -> R.drawable.ic_branch
        ConversationActionId.IndependentReview -> R.drawable.ic_review
        ConversationActionId.Delegate -> R.drawable.ic_group
        ConversationActionId.InviteGroup -> R.drawable.ic_group
        ConversationActionId.ViewGroup -> R.drawable.ic_group
        ConversationActionId.RenameGroup -> R.drawable.ic_edit
        ConversationActionId.StopGroup -> R.drawable.ic_stop
        ConversationActionId.DisbandGroup -> R.drawable.ic_delete
    }

internal fun defaultConversationActionSection(id: ConversationActionId): ConversationActionSection =
    when (id) {
        ConversationActionId.Search,
        ConversationActionId.Share,
        ConversationActionId.Reference,
        ConversationActionId.Branches,
        ConversationActionId.ContextUsage,
        -> ConversationActionSection.Tools
        ConversationActionId.IndependentReview,
        ConversationActionId.Delegate,
        ConversationActionId.InviteGroup,
        ConversationActionId.ViewGroup,
        -> ConversationActionSection.Collaboration
        ConversationActionId.RenameGroup,
        ConversationActionId.StopGroup,
        ConversationActionId.DisbandGroup,
        -> ConversationActionSection.GroupManage
    }
