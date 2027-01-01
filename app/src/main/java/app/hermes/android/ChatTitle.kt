package app.hermes.android

import android.content.res.Resources
import androidx.annotation.StringRes

/** A new login or a new grant for the same Bot cannot inherit an earlier title request. */
internal fun Api.captureTitleAccess(
    profile: String?,
    profiles: BotProfileStore,
): () -> Boolean {
    val auth = nativeGateway.authenticationGeneration
    val grant = profile?.let(profiles::avatarGrant)
    return {
        profile != null &&
            grant != null &&
            nativeGateway.authenticationGeneration == auth &&
            profiles.avatarGrant(profile) == grant
    }
}

/** Revalidate the route for this tap before the snapshot GET and the actual PATCH. */
internal fun ServiceAvailability.captureTitleRoute(): () -> Boolean {
    val route = routeEpoch
    return {
        val current = network
        instancePath == ServicePath.LOOPBACK || (current.epoch == route && !current.disconnected)
    }
}

internal fun SessionState.visiblePrivateTitle(
    verified: Boolean,
    resources: Resources,
): String =
    if (verified && !previewUnavailable && !forkQuarantined) {
        displayTitle
    } else {
        resources.getString(R.string.parity_tools_unavailable)
    }

internal class ChatTitleProblem(
    @param:StringRes val messageRes: Int,
) : IllegalStateException()

@StringRes
internal fun ControlIssue?.renamePauseRes(): Int? =
    when (this) {
        ControlIssue.Offline -> R.string.parity_menu_pause_offline
        ControlIssue.Restricted -> R.string.parity_menu_pause_network
        ControlIssue.Unknown -> R.string.parity_menu_pause_unknown
        else -> null
    }

internal fun ControlIssue?.renamePause(): ControlIssue? = this?.takeIf { it.renamePauseRes() != null }

/** A shared root or compression alias cannot authorize writing to a different stored session. */
internal fun SessionSidebarItem.targetsHistory(session: SessionState): Boolean {
    val (profile, id) = resolveSidebarPhysicalSessionId(this) ?: return false
    return profile == session.botProfile && id == session.historySessionId
}

/** Publish only an acknowledged rename. The directory can still be showing its previous page. */
internal fun ChatState.confirmChatTitle(
    profile: String,
    physicalId: String,
    title: String,
    archives: MutableMap<String, List<DirectorySession>>,
) {
    if (title.isBlank()) return
    val qualified = profileSessionKey(profile, physicalId)

    fun update(entry: DirectorySession): DirectorySession =
        if (entry.sessionId.sessionProfile() == profile && entry.storedSessionId.ifBlank { entry.sessionId } == qualified) {
            entry.copy(title = title)
        } else {
            entry
        }

    sessions.values.forEach { session ->
        if (session.botProfile == profile && session.historySessionId == physicalId) {
            session.confirmedTitleRevision++
            session.title = title
        }
    }
    directory.stored?.let { rows -> directory = directory.copy(stored = rows.map(::update)) }
    archives[profile]?.let { rows -> archives[profile] = rows.map(::update) }
}

/**
 * /title opens a local editor only after the original command passes its complete checks.
 * Retain the same draft, turn and grant while offline. The explicit Save checks current
 * write access and the route shown for that tap. No command is replayed on reconnection.
 */
internal class ChatTitleRequest private constructor(
    val argument: String,
    val target: ChatMenuTarget,
    private val draft: ComposerCommandDraft,
) {
    fun current(row: SessionSidebarItem?): SessionSidebarItem? =
        row?.takeIf { target.accepts(it) && it.targetsHistory(draft.session) && draft.current() }

    fun clearCommand() {
        draft.place("")
    }

    companion object {
        fun open(
            command: ComposerCommand,
            row: SessionSidebarItem?,
            callbacks: SidebarMutationCallbacks,
            sameEditor: () -> Boolean,
        ): ChatTitleRequest? {
            if (command.id != SlashCommandId.Title || command.issue() != null || row == null) return null
            val target = ChatMenuTarget(row, callbacks.retainEdit)
            val session = command.draft.session
            if (!row.targetsHistory(session)) return null
            val draft = ComposerCommandDraft(session, sameEditor)
            if (!target.accepts(row) || !draft.current()) return null
            return ChatTitleRequest(command.argument, target, draft)
        }
    }
}

internal suspend fun saveChatTitle(
    shown: SessionSidebarItem,
    current: SessionSidebarItem?,
    mutations: SidebarMutationCallbacks,
    newTitle: String,
): Result<Unit> {
    val rename = mutations.onRename
    val target = resolveSidebarPhysicalSessionId(shown)
    if (target == null ||
        current == null ||
        !current.selected ||
        resolveSidebarPhysicalSessionId(current) != target ||
        rename == null ||
        !resolveSidebarRowActionPolicy(current, false, mutations, null).canRename
    ) {
        return Result.failure(ChatTitleProblem(R.string.parity_top_changed))
    }
    if (current.title != shown.title) return Result.failure(ChatTitleProblem(R.string.parity_top_review))
    return rename(current, newTitle)
}
