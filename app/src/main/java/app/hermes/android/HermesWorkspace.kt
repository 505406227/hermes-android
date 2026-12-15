package app.hermes.android

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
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
internal fun WorkspaceLayer(
    page: HermesWorkspace?,
    onClose: () -> Unit,
    frame: @Composable (HermesWorkspace, @Composable () -> Unit) -> Unit = { _, body -> body() },
    content: @Composable (HermesWorkspace) -> Unit,
) {
    when (page) {
        null -> Unit
        is HermesWorkspace.Plans -> WorkspaceDialog(onClose) { content(page) }
        is HermesWorkspace.SidebarPage -> {
            val title =
                when (page) {
                    is HermesWorkspace.Settings -> "����"
                    is HermesWorkspace.Schedule -> "��ʱ����"
                    is HermesWorkspace.Library -> "������"
                    is HermesWorkspace.Analytics -> "����ͳ��"
                }
            // Root tabs switch in place. Keep pointer input out of the covered chat or drawer.
            WorkspaceSurface(Modifier.clipToBounds().pointerInput(Unit) {}.semantics { paneTitle = title }) {
                frame(page) { content(page) }
            }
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
