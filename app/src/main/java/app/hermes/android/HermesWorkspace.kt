package app.hermes.android

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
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

    data class Plans(
        val route: ParallelRoute,
        val profile: String? = null,
    ) : HermesWorkspace
}

// Save destinations only. Never put a scheduled prompt, account credentials or pending
// confirmation in Android's saved instance state.
internal fun workspaceSaver(owner: String) = listSaver<MutableState<HermesWorkspace?>, String>(
    save = { state ->
        when (val page = state.value) {
            is HermesWorkspace.Settings -> listOf(
                owner, "settings", page.profile.orEmpty(), page.initialSection?.name.orEmpty(), page.openBot.toString(),
            )
            is HermesWorkspace.Library -> listOf(owner, "library", page.profile.orEmpty(), page.artifactId.orEmpty())
            is HermesWorkspace.Schedule -> if (page.prompt == null) {
                listOf(owner, "schedule", page.sourceProfile.orEmpty(), page.taskId.orEmpty())
            } else emptyList()
            else -> emptyList()
        }
    },
    restore = { data ->
        if (data.firstOrNull() != owner) return@listSaver null
        val profile = data.getOrNull(2)?.ifBlank { null }
        val source = data.getOrNull(3)?.ifBlank { null }
        mutableStateOf(
            when (data.getOrNull(1)) {
                "settings" -> HermesWorkspace.Settings(
                    profile, ConsolidatedSettingsSection.entries.firstOrNull { it.name == source }, data.getOrNull(4).toBoolean(),
                )
                "library" -> HermesWorkspace.Library(profile, source)
                "schedule" -> HermesWorkspace.Schedule(sourceProfile = profile, taskId = source)
                else -> null
            },
        )
    },
)

@Composable
internal fun rememberWorkspace(owner: String, auth: Int) =
    rememberSaveable(owner, auth, saver = workspaceSaver("$auth:$owner")) { mutableStateOf<HermesWorkspace?>(null) }

internal data class TimelineLocation(
    val sessionKey: String,
    val rowId: Long?,
    val reply: DraftReply? = null,
    val historyId: String? = null,
    val historyEpoch: Long = 0,
    val grantRevision: Long = 0,
) {
    fun belongsTo(session: SessionState): Boolean =
        session.key == sessionKey &&
            !session.previewUnavailable &&
            (
                reply == null ||
                    reply.matches(session.botProfile, session.sessionId) &&
                    historyId == session.historySessionId &&
                    historyEpoch == session.historyEpoch &&
                    grantRevision == session.accessRevision &&
                    session.hostedRoomKey == null
            )

    fun hasCandidate(session: SessionState): Boolean {
        if (!belongsTo(session)) return false
        if (rowId != null) return session.messages.any { it.serverId == rowId }
        val uid = reply?.message?.messageId ?: return false
        return session.messages.any { it.messageUid == uid }
    }

    fun resolvedRow(session: SessionState): Long? {
        if (!belongsTo(session)) return null
        if (reply == null) return rowId
        if (session.showingPreview) return null
        val loaded = reply.message.resolveRow(session, requireLoaded = true) ?: return null
        return loaded.takeIf { rowId == null || it == rowId }
    }

    fun canReveal(session: SessionState): Boolean = resolvedRow(session) != null
}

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
            // Register before descendants so a sheet or nested editor always gets first refusal.
            BackHandler(onBack = onClose)
            val title =
                when (page) {
                    is HermesWorkspace.Settings -> "设置"
                    is HermesWorkspace.Schedule -> "定时任务"
                    is HermesWorkspace.Library -> "产物"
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
