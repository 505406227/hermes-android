package app.hermes.android

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.Transition
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.updateTransition
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties

internal sealed interface HermesWorkspace {
    sealed interface SidebarPage : HermesWorkspace

    data class Schedule(
        val prompt: String? = null,
        val sourceProfile: String? = null,
        val taskId: String? = null,
    ) : SidebarPage

    data class Settings(
        val profile: String?,
        val initialSection: ConsolidatedSettingsSection? = null,
        val openBot: Boolean = false,
        val serverToLogin: String? = null,
    ) : SidebarPage

    data class Library(
        val profile: String? = null,
        val artifactId: String? = null,
    ) : SidebarPage

    data class Analytics(
        val profile: String? = null,
    ) : SidebarPage

    data class Plans(
        val route: ParallelRoute,
        val profile: String? = null,
    ) : HermesWorkspace
}

internal data class TimelineLocation(
    val sessionKey: String,
    val rowId: Long,
)

@Composable
internal fun rememberSidebarPageTransition(page: HermesWorkspace?): Transition<HermesWorkspace.SidebarPage?> =
    updateTransition(page as? HermesWorkspace.SidebarPage, label = "sidebar page")

internal val Transition<HermesWorkspace.SidebarPage?>.coversSidebar: Boolean
    get() = currentState != null || targetState != null || isRunning

@Composable
internal fun WorkspaceLayer(
    page: HermesWorkspace?,
    sidebar: Transition<HermesWorkspace.SidebarPage?>,
    onClose: () -> Unit,
    frame: @Composable (HermesWorkspace, @Composable () -> Unit) -> Unit = { _, body -> body() },
    content: @Composable (HermesWorkspace) -> Unit,
) {
    // Register the closed position before the first navigation. The drawer has no page width of its own.
    val reducedMotion = rememberReducedMotion()
    val offsetFraction =
        sidebar.animateFloat(
            transitionSpec = {
                if (reducedMotion) snap() else tween(if (targetState == null) 180 else 210)
            },
            label = "sidebar page position",
        ) { if (it == null) 1f else 0f }
    if (page is HermesWorkspace.Plans) WorkspaceDialog(onClose) { content(page) }
    if (!sidebar.coversSidebar) return
    val destination = sidebar.targetState
    var lastPage by remember(sidebar) { mutableStateOf(destination) }
    if (destination != null) SideEffect { lastPage = destination }
    val shown = destination ?: lastPage ?: return
    val exiting = destination == null
    val accessibility = if (exiting) Modifier.clearAndSetSemantics {} else Modifier
    val direction = if (LocalLayoutDirection.current == LayoutDirection.Ltr) 1 else -1
    val title =
        when (shown) {
            is HermesWorkspace.Settings -> "设置"
            is HermesWorkspace.Schedule -> "定时安排"
            is HermesWorkspace.Library -> "产出物"
            is HermesWorkspace.Analytics -> "用量统计"
        }
    // This stationary hit target shields the drawer even outside the moving surface.
    Box(
        Modifier
            .fillMaxSize()
            .clipToBounds()
            .pointerInput(Unit) {}
            .then(accessibility),
    ) {
        WorkspaceSurface(
            Modifier
                .graphicsLayer { translationX = size.width * direction * offsetFraction.value }
                .semantics { paneTitle = title },
        ) { frame(shown) { content(shown) } }
        if (exiting) {
            BackHandler {}
            Spacer(Modifier.matchParentSize().pointerInput(Unit) {})
        }
    }
}

@Composable
internal fun WorkspaceDialog(
    onClose: () -> Unit,
    content: @Composable () -> Unit,
) {
    Dialog(
        onDismissRequest = onClose,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        WorkspaceSurface(content = content)
    }
}

@Composable
private fun WorkspaceSurface(
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    Box(
        modifier
            .fillMaxSize()
            .background(LocalPalette.current.bg)
            .systemBarsPadding()
            .imePadding(),
    ) { content() }
}
