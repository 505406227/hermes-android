package app.hermes.android

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun rememberModelWorkspaceAccess(
    sprint: SprintWorkspaceController,
    profiles: BotProfileStore,
    profile: String,
    auth: Int,
    onUnauthorized: (Int) -> Unit,
): ModelWorkspaceAccess {
    val grant = profiles.avatarGrant(profile)
    val access =
        remember(sprint, profiles, profile, auth, grant) {
            sprint.modelAccess(profile, auth, profiles, grant, onUnauthorized)
        }
    DisposableEffect(access) {
        onDispose { access.retire() }
    }
    return access
}

internal data class ModelPageState(
    val permission: ModelPermission,
    val route: ServiceIssue?,
) {
    val remote get() = permission == ModelPermission.Current && route == null
}

@Composable
internal fun modelPageState(access: ModelWorkspaceAccess?): ModelPageState {
    access ?: return ModelPageState(ModelPermission.Current, null)
    val context = LocalContext.current
    val source = remember(access, context) { access.services.watchNetwork(context) }
    val network by source.collectAsStateWithLifecycle(initialValue = access.services.network)
    return ModelPageState(access.permission, access.routeIssue(network))
}

/** Removing the subtree disposes editors and pending confirmations on revocation.
 * An outage leaves that subtree, its drafts and the selected tab in place. */
@Composable
internal fun modelPageGate(
    access: ModelWorkspaceAccess?,
    title: String,
    onBack: () -> Unit,
): ModelPageState? {
    val state = modelPageState(access)
    if (state.permission.local) return state
    ProfileSettingsLayout(title, onBack) { ModelAccessNotice(access, state) }
    return null
}

@Composable
internal fun ModelAccessNotice(
    access: ModelWorkspaceAccess?,
    state: ModelPageState,
) {
    if (access == null || state.remote) return
    val scope = rememberCoroutineScope()
    val resources = LocalResources.current
    var reading by remember(access) { mutableStateOf(false) }
    var problem by remember(access, state) { mutableStateOf<String?>(null) }
    val waiting = state.permission == ModelPermission.Pending || state.permission == ModelPermission.Cached
    val message =
        when {
            state.permission == ModelPermission.Revoked -> "登录或访问权限已变化。请重新打开。"
            state.route == ServiceIssue.APP_RESTRICTED -> "系统限制了联网。请检查应用的网络权限。"
            state.route == ServiceIssue.OFFLINE -> "手机离线。联网后再操作实例。"
            state.permission == ModelPermission.Cached -> "暂时无法核对 Bot 权限。已暂停实例操作。"
            else -> "尚未核对 Bot 权限。核对后可查看设置。"
        }
    ModelFeedback(problem ?: message, error = !state.permission.local || problem != null)
    if (waiting && state.route == null) {
        TextButton(
            onClick = {
                if (!reading) {
                    reading = true
                    scope.launch {
                        try {
                            access.recheck()
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (error: Exception) {
                            problem = providerOperationProblem(error, "暂时无法核对 Bot 权限。请重试。", resources)
                        } finally {
                            reading = false
                        }
                    }
                }
            },
            enabled = !reading,
        ) { Text(if (reading) "正在核对…" else "核对 Bot 权限") }
    }
}

/** Stable, visible destinations even when text scaling rules out a segmented row.
 * The host/profile always describes the actual owner of the operations below. */
@Composable
internal fun ModelWorkspaceSections(
    access: ModelWorkspaceAccess?,
    labels: List<Pair<AppIconName, String>>,
    selected: Int,
    enabled: Boolean = true,
    onSelect: (Int) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val type = MaterialTheme.typography
    val shape = MaterialTheme.shapes.medium
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        access?.let {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                AppIcon(AppIconName.Server, size = 18.dp, tint = colors.primary)
                Text(
                    "${it.hostLabel} · Bot ${it.profile}",
                    style = type.labelLarge,
                    color = colors.onSurfaceVariant,
                )
            }
        }
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            // Android's font scaling is not linear. Measure the actual labels in the active
            // typeface, including icon, insets and the last (shorter) row of the grid.
            val measure = rememberTextMeasurer()
            val widths =
                labels.map { (_, title) ->
                    measure.measure(title, style = type.labelLarge, softWrap = false).size.width
                }
            val density = LocalDensity.current
            val gap = with(density) { 4.dp.roundToPx() }

            fun fits(
                columns: Int,
                inset: Int,
            ): Boolean {
                val decoration =
                    with(density) {
                        18.dp.roundToPx() + 6.dp.roundToPx() + 2 * inset.dp.roundToPx() + 2
                    }
                return widths.chunked(columns).all { line ->
                    (line.maxOrNull() ?: 0) + decoration <= (constraints.maxWidth - (line.size - 1) * gap) / line.size
                }
            }
            val columns = (labels.size downTo 2).firstOrNull { fits(it, 6) } ?: 1
            val side = if (fits(columns, 10)) 10.dp else 6.dp
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                labels.indices.chunked(columns).forEach { line ->
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        line.forEach { index ->
                            val (icon, title) = labels[index]
                            val active = selected == index
                            val ink = if (active) colors.onPrimaryContainer else colors.onSurfaceVariant
                            Row(
                                Modifier
                                    .weight(1f)
                                    .heightIn(min = HandTarget)
                                    .clip(shape)
                                    .background(if (active) colors.primaryContainer else colors.surfaceContainer)
                                    .selectable(selected = active, enabled = enabled, role = Role.Tab) { onSelect(index) }
                                    .padding(horizontal = side, vertical = 8.dp),
                                horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                AppIcon(icon, size = 18.dp, tint = ink)
                                // Give glyph layout and accessibility the same width. A loose
                                // maximum here includes spare space in the equally sized cell.
                                Text(
                                    title,
                                    modifier = Modifier.width(IntrinsicSize.Max),
                                    color = ink,
                                    style = type.labelLarge,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun ModelActions(content: @Composable () -> Unit) {
    FlowRow(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) { content() }
}

/** Routes and protocols often share their first words. Keep the distinguishing
 * region and plan visible even on a compact screen with enlarged text. */
@Composable
internal fun ModelRouteChoice(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    enabled: Boolean = true,
) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier
            .heightIn(min = HandTarget)
            .clip(MaterialTheme.shapes.medium)
            .background(if (selected) colors.primaryContainer else colors.surfaceContainer)
            .selectable(selected = selected, enabled = enabled, role = Role.RadioButton, onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        androidx.compose.material3.RadioButton(selected = selected, onClick = null, enabled = enabled)
        Text(
            label,
            style = MaterialTheme.typography.labelLarge,
            color = if (selected) colors.onPrimaryContainer else colors.onSurface,
        )
    }
}

@Composable
internal fun ModelToggle(
    label: String,
    checked: Boolean,
    enabled: Boolean = true,
    onChange: (Boolean) -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = HandTarget)
            .clip(MaterialTheme.shapes.medium)
            .toggleable(checked, enabled = enabled, role = Role.Checkbox, onValueChange = onChange),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Checkbox(checked = checked, onCheckedChange = null, enabled = enabled, modifier = Modifier.padding(12.dp))
        Text(label, style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
internal fun ModelFeedback(
    message: String,
    error: Boolean = false,
) {
    val colors = MaterialTheme.colorScheme
    Text(
        message,
        Modifier
            .fillMaxWidth()
            .semantics { liveRegion = LiveRegionMode.Polite }
            .clip(MaterialTheme.shapes.medium)
            .background(if (error) colors.errorContainer else colors.secondaryContainer)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        style = MaterialTheme.typography.bodyMedium,
        color = if (error) colors.onErrorContainer else colors.onSecondaryContainer,
    )
}

/** Title, body and actions share the same scroll surface. Tall risk text and
 * 200% font scale cannot push the confirmation controls outside the window. */
@Composable
internal fun ModelDecision(
    title: String,
    message: String,
    confirm: String,
    onDismiss: () -> Unit,
    destructive: Boolean = false,
    cancel: String = "取消",
    onConfirm: () -> Unit,
) {
    ModelEditorPane(title, onDismiss) {
        Text(message, style = MaterialTheme.typography.bodyLarge)
        ModelActions {
            HermesButton(
                text = confirm,
                onClick = onConfirm,
                style = if (destructive) HermesButtonStyle.Danger else HermesButtonStyle.Primary,
                maxLines = 3,
            )
            TextButton(onClick = onDismiss) { Text(cancel) }
        }
    }
}

@Composable
internal fun ModelEditorPane(
    title: String,
    onDismiss: () -> Unit,
    content: @Composable ColumnScope.() -> Unit,
) {
    androidx.compose.ui.window.Dialog(
        onDismissRequest = onDismiss,
        properties =
            androidx.compose.ui.window
                .DialogProperties(usePlatformDefaultWidth = false),
    ) {
        androidx.compose.material3.Surface(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 20.dp).widthIn(max = 560.dp).fillMaxWidth(),
            shape = MaterialTheme.shapes.extraLarge,
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
        ) {
            Column(
                Modifier.verticalScroll(rememberScrollState()).padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(title, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleLarge)
                content()
            }
        }
    }
}
