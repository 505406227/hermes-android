package app.hermes.android

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState

/** Unique to one visible, authorized conversation (including a not-yet-submitted draft).
 * Never persisted. Two first-turn drafts may share null session IDs. */
internal class SessionModelOwner

internal class SessionModelCommands(
    private val current: () -> SessionChoiceControls?,
) {
    val owner = SessionModelOwner()

    /** Keep the same write path and checks as the chat picker, including server warnings.
     * A null selection opens that picker. A missing/expired owner never targets a fallback Bot. */
    fun execute(
        scope: CommandPaletteScope,
        selection: CommandPaletteTarget.SelectModel?,
    ): String? {
        val stale = "对话或权限已变。请重新选择模型。"
        if (scope.modelOwner !== owner) return stale
        val controls = current() ?: return stale
        if (!controls.canShow(SessionMenu.Models)) {
            return controls.state.modelIssue?.reason ?: "当前对话不支持切换模型。"
        }
        if (selection == null) {
            if (controls.state.applying || controls.confirmation != null) return "请先完成当前切换。"
            controls.open(SessionMenu.Models)
            return null
        }
        val provider = selection.providerSlug ?: return stale
        if (selection.scope != CommandPaletteModelScope.CURRENT_SESSION ||
            controls.catalog?.offers(provider, selection.modelId) != true
        ) {
            return stale
        }
        if (!controls.accepts(SessionMenu.Models)) return "当前无法切换。请稍后重试。"
        if (controls.state.provider.equals(provider, true) &&
            controls.state.model == selection.modelId &&
            controls.pending?.menu != SessionMenu.Models
        ) {
            return "当前已在使用这个模型。"
        }
        controls.selectModel(provider, selection.modelId)
        return null
    }
}

@Composable
internal fun BindSessionModelCommands(
    parity: ParityRootState,
    state: ChatState,
    session: SessionState,
    profile: String?,
    profiles: BotProfileStore,
    controls: SessionChoiceControls?,
    auth: Int,
) {
    if (profile == null || controls == null) return
    val grant = profiles.avatarGrant(profile) ?: return
    val sid = session.sessionId
    val slot = session.composerSlot
    val project = session.projectStart
    val latest = rememberUpdatedState(controls)
    val commands =
        remember(parity, state, session, sid, slot, project, profile, profiles, auth, grant) {
            SessionModelCommands {
                latest.value.takeIf {
                    state.logged &&
                        state.authGeneration == auth &&
                        state.current === session &&
                        session.sessionId == sid &&
                        session.composerSlot == slot &&
                        session.projectStart === project &&
                        session.botProfile == profile &&
                        !session.previewUnavailable &&
                        !session.directoryViewOnly &&
                        session.hostedRoomKey == null &&
                        parity.navigation.page == HomePage.Chat &&
                        parity.navigation.workspace == null &&
                        profiles.canReceiveChat(profile, grant)
                }
            }
        }
    DisposableEffect(parity, commands) {
        parity.sessionModelCommands = commands
        onDispose { if (parity.sessionModelCommands === commands) parity.sessionModelCommands = null }
    }
}

internal fun ModelCatalogSnapshot.paletteModels(
    activeProvider: String,
    activeModel: String,
    favorites: Set<String>,
): List<CommandPaletteModelEntry> =
    uniqueRoutes().flatMap { provider ->
        provider.models.map { id ->
            CommandPaletteModelEntry(
                modelId = id,
                displayName = id,
                providerSlug = provider.slug,
                providerName = provider.name,
                isCurrent = id == activeModel && provider.slug.equals(activeProvider, true),
                isDefault = id == currentModel && provider.slug.equals(currentProvider, true),
                isFavorite = modelFavoriteKey(provider.slug, id) in favorites,
                authenticated = provider.authenticated,
            )
        }
    }
