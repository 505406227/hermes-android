package app.hermes.android

import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue

/** Destinations are read-only until their own screen receives a separate user action. */
internal sealed interface RouteFocus {
    class MobileReceipt(
        val subject: MobileGrantSubject,
        val sessionEpoch: Long,
    ) : RouteFocus

    data class BotTasks(
        val owner: TaskOwner,
    ) : RouteFocus

    data class ModelTab(
        val tab: ModelAdvancedTab,
    ) : RouteFocus

    data class Provider(
        val slug: String,
    ) : RouteFocus

    data class File(
        val artifact: TrackedArtifact,
        val history: Boolean,
        val library: LibraryEditProof? = null,
    ) : RouteFocus

    data class Skill(
        val id: String,
    ) : RouteFocus

    data class Plugin(
        val id: String,
    ) : RouteFocus

    data class Tool(
        val name: String,
        val server: String?,
    ) : RouteFocus

    data class InstallPlugin(
        val value: HermesDeepLink.PluginInstall,
    ) : RouteFocus

    data class InstallSkill(
        val value: HermesDeepLink.SkillInstall,
    ) : RouteFocus

    data class Diagnostics(
        val section: DiagnosticSection,
    ) : RouteFocus

    data class ThemeTransfer(
        val export: Boolean,
    ) : RouteFocus

    data object Skills : RouteFocus

    data object Mcp : RouteFocus

    data object Plugins : RouteFocus
}

internal fun CommandPaletteSettingRoute.focus(): RouteFocus? =
    when (this) {
        CommandPaletteSettingRoute.SUBAGENT_MODELS -> RouteFocus.ModelTab(ModelAdvancedTab.DELEGATION)
        CommandPaletteSettingRoute.AUXILIARY_MODELS -> RouteFocus.ModelTab(ModelAdvancedTab.AUXILIARY)
        CommandPaletteSettingRoute.SYSTEM_DOCTOR, CommandPaletteSettingRoute.SYSTEM_SECURITY_AUDIT ->
            RouteFocus.Diagnostics(DiagnosticSection.Checks)
        CommandPaletteSettingRoute.SYSTEM_BACKUP_AND_EXPORT -> RouteFocus.Diagnostics(DiagnosticSection.Backups)
        CommandPaletteSettingRoute.SYSTEM_DEBUG_SHARE -> RouteFocus.Diagnostics(DiagnosticSection.Share)
        else -> null
    }

internal fun CommandPaletteSystemAction.focus(): RouteFocus? =
    when (this) {
        CommandPaletteSystemAction.EXPORT_THEME -> RouteFocus.ThemeTransfer(export = true)
        CommandPaletteSystemAction.IMPORT_THEME -> RouteFocus.ThemeTransfer(export = false)
        CommandPaletteSystemAction.CREATE_BACKUP, CommandPaletteSystemAction.RESTORE_BACKUP ->
            RouteFocus.Diagnostics(DiagnosticSection.Backups)
        CommandPaletteSystemAction.RUN_DOCTOR, CommandPaletteSystemAction.RUN_SECURITY_AUDIT ->
            RouteFocus.Diagnostics(DiagnosticSection.Checks)
        CommandPaletteSystemAction.RESTART_HERMES -> RouteFocus.Diagnostics(DiagnosticSection.Gateway)
        CommandPaletteSystemAction.OPEN_DEBUG_SHARE -> RouteFocus.Diagnostics(DiagnosticSection.Share)
        else -> null
    }

internal fun ParityRoute.boundPage(
    profile: String,
    awaitingRoster: Boolean,
    owner: (String) -> TaskOwner?,
): NavigationOverlay.Page =
    when (this) {
        ParityRoute.CommandCenter, ParityRoute.RoutinesInbox, ParityRoute.GatewayConnections,
        ParityRoute.ThemeGallery, ParityRoute.LanguageSettings, ParityRoute.OnboardingReplay,
        ParityRoute.MobileGrants, ParityRoute.Kanban,
        -> NavigationOverlay.Page(this)
        else ->
            NavigationOverlay.Page(
                this,
                owner(profile),
                profile = profile,
                awaitingRoster =
                    awaitingRoster &&
                        (this == ParityRoute.Providers || this == ParityRoute.ModelAdvanced || this == ParityRoute.LocalModels),
            )
    }

internal const val CHANGED_ROUTE_OWNER = "登录或访问权限已变化。请重新打开。"

/** Stable through ordinary recompositions and outages. Losing an existing grant retires the
 * entire subtree, including effect scopes, pending confirmations and model request clients. */
@Composable
internal fun BoundRoutePage(
    page: NavigationOverlay.Page,
    activeProfile: String,
    owner: (String) -> TaskOwner?,
    pendingRoster: Boolean,
    onDismiss: () -> Unit,
    visitKey: Any = page,
    content: @Composable (String) -> Unit,
) = key(visitKey) {
    val profile = page.profile
    if (profile == null) {
        content(activeProfile)
    } else {
        var original by remember(page) { mutableStateOf(page.owner) }
        val current = owner(profile)
        val initialCheck = original == null && page.awaitingRoster && (pendingRoster || current != null)
        if (initialCheck && current != null) SideEffect { original = current }
        if (initialCheck || original != null && original == current) {
            content(profile)
        } else {
            WorkspaceDialog(onClose = onDismiss) {
                ProfileSettingsLayout("无法继续", onDismiss) {
                    SettingsNoticeCard(text = CHANGED_ROUTE_OWNER, tone = HermesBadgeTone.Neutral)
                }
            }
        }
    }
}
