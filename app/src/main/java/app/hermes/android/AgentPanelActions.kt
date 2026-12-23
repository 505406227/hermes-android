package app.hermes.android

import android.graphics.Bitmap

/** Actions report a refusal inline. The sheet is dismissed only after the destination accepts. */
internal typealias AgentPanelAction = (TaskOwner) -> String?

internal data class AgentQuickPanelNavigationActions(
    val ownerForBot: (String) -> TaskOwner? = { null },
    val modelFor: (TaskOwner) -> AgentQuickPanelModel? = { null },
    val avatarFor: (TaskOwner) -> Bitmap? = { null },
    val onNewChat: AgentPanelAction? = null,
    val onSwitchModel: AgentPanelAction? = null,
    val onSessionModel: AgentPanelAction? = null,
    val onModelPreferences: AgentPanelAction? = null,
    val onOpenTasks: AgentPanelAction? = null,
    val onOpenSchedule: AgentPanelAction? = null,
    val onOpenTask: ((TaskOwner, AgentQuickTaskSummary) -> String?)? = null,
    val onOpenMemory: AgentPanelAction? = null,
    val onOpenCapabilities: AgentPanelAction? = null,
    val onOpenStats: AgentPanelAction? = null,
    val onOpenSettings: AgentPanelAction? = null,
    val onOpenPersona: AgentPanelAction? = null,
    val onOpenDescription: AgentPanelAction? = null,
    val onManageBot: AgentPanelAction? = null,
    val onExport: AgentPanelAction? = null,
    val onImport: AgentPanelAction? = null,
) {
    fun retains(owner: TaskOwner): Boolean = ownerForBot(owner.profile) == owner

    fun open(
        owner: TaskOwner,
        action: AgentPanelAction,
    ): String? = if (retains(owner)) action(owner) else CHANGED_ROUTE_OWNER

    fun model(owner: TaskOwner): AgentQuickPanelModel? {
        if (!retains(owner)) return null
        return modelFor(owner)?.takeIf { it.profileId == owner.profile && retains(owner) }
    }
}

internal fun CommandCenterItem.belongsToAgent(owner: TaskOwner): Boolean =
    source.owner == owner && source.profile == owner.profile && source.serverId.trimEnd('/') == owner.server.trimEnd('/')

internal fun agentPanelModel(
    owner: TaskOwner,
    summary: BotProfileSummary?,
    details: BotProfileDetails?,
    items: List<CommandCenterItem>,
    offline: Boolean,
    defaultProfile: String?,
): AgentQuickPanelModel {
    val profile = owner.profile
    val identity = summary?.takeIf { it.name == profile }
    val info = details?.takeIf { it.summary.name == profile }
    val appearance = identity?.let(::parseBotUiPreferences) ?: BotProfileUiPreferences()
    val visible = items.filter { it.belongsToAgent(owner) && (it.isActive || it.needsAttention) }
    val pending = visible.count { it.needsAttention }
    val active = visible.count { it.isActive }
    val children = visible.count { it.isActive && it.category == CommandCenterCategory.SUBAGENT }
    return AgentQuickPanelModel(
        profileId = profile,
        displayName = identity?.label ?: profile,
        description = info?.description.orEmpty(),
        model = info?.model.orEmpty(),
        provider = info?.provider.orEmpty(),
        modelKnown = info != null,
        status =
            when {
                offline -> AgentQuickStatus.OFFLINE
                pending > 0 -> AgentQuickStatus.WAITING_ATTENTION
                active > 0 -> AgentQuickStatus.WORKING
                appearance.hidden -> AgentQuickStatus.HIDDEN
                else -> AgentQuickStatus.IDLE
            },
        accentColor = appearance.accentColor,
        activeTaskCount = active,
        pendingAttentionCount = pending,
        activeSubagentCount = children,
        activeTasks =
            visible.sortedByDescending { it.needsAttention }.take(3).map {
                AgentQuickTaskSummary(it.id, it.title, it.stage.label, it.needsAttention, it)
            },
        isDefault = profile == defaultProfile,
        isHidden = appearance.hidden,
    )
}

/** Profile pages never switch the active chat. The caller explicitly opens a draft only for New Chat. */
internal fun agentPanelActions(
    ownerForBot: (String) -> TaskOwner?,
    modelFor: (TaskOwner) -> AgentQuickPanelModel?,
    avatarFor: (TaskOwner) -> Bitmap?,
    openPage: (ParityRoute, TaskOwner, RouteFocus?) -> Boolean,
    openProfile: (TaskOwner, BotProfileField?) -> String?,
    openSchedule: AgentPanelAction,
    openDraft: AgentPanelAction,
    review: (TaskOwner, AgentQuickTaskSummary) -> String?,
): AgentQuickPanelNavigationActions {
    fun page(
        route: ParityRoute,
        focus: RouteFocus? = null,
    ): AgentPanelAction = { owner -> if (openPage(route, owner, focus)) null else CHANGED_ROUTE_OWNER }
    return AgentQuickPanelNavigationActions(
        ownerForBot = ownerForBot,
        modelFor = modelFor,
        avatarFor = avatarFor,
        onNewChat = openDraft,
        onSwitchModel = { openProfile(it, BotProfileField.Model) },
        onModelPreferences = page(ParityRoute.ModelAdvanced),
        onOpenTasks = { owner -> page(ParityRoute.CommandCenter, RouteFocus.BotTasks(owner))(owner) },
        onOpenSchedule = openSchedule,
        onOpenTask = review,
        onOpenMemory = page(ParityRoute.MemoryEditor),
        onOpenCapabilities = page(ParityRoute.Plugins, RouteFocus.Skills),
        onOpenStats = page(ParityRoute.Analytics),
        onOpenSettings = { openProfile(it, null) },
        onOpenPersona = { openProfile(it, BotProfileField.Soul) },
        onOpenDescription = { openProfile(it, BotProfileField.Description) },
        onExport = page(ParityRoute.BotDistribution(importing = false)),
        onImport = page(ParityRoute.BotDistribution(importing = true)),
    )
}

internal fun CommandCenterSnapshot.forAgent(owner: TaskOwner): CommandCenterSnapshot {
    val visible = items.filter { it.belongsToAgent(owner) }
    return copy(
        items = visible,
        counts = CommandCenterAggregator.countsFor(visible),
        servers = servers.filter { it.first == owner.server },
        agents = agents.filter { it.first == owner.profile },
        errorsByServer = errorsByServer.filterKeys { it == owner.server },
        localSlice = null,
    )
}
