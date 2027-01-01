package app.hermes.android

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.WindowCompat
import app.hermes.android.designsystem.prefersDarkInk

internal sealed interface HermesWorkspace {
    sealed interface SidebarPage : HermesWorkspace

    data class Directory(
        val tab: HomeTab,
    ) : SidebarPage {
        init {
            require(tab == HomeTab.Activity || tab == HomeTab.Resources)
        }
    }

    data class Schedule(
        val prompt: String? = null,
        val sourceProfile: String? = null,
        val taskId: String? = null,
        val blueprint: String? = null,
        val requestedOwner: TaskOwner? = null,
    ) : SidebarPage

    data class Settings(
        val profile: String?,
        val initialSection: ConsolidatedSettingsSection? = null,
        val openBot: Boolean = false,
        val serverToLogin: String? = null,
        val requestedOwner: TaskOwner? = null,
        val requestedField: BotProfileField? = null,
    ) : SidebarPage

    data class Library(
        val profile: String? = null,
        val artifactId: String? = null,
        val requestedOwner: TaskOwner? = null,
        val requestedArtifact: SafeLibraryArtifact? = null,
    ) : SidebarPage

    data class Plans(
        val route: ParallelRoute,
        val profile: String? = null,
    ) : HermesWorkspace
}

// Save destinations only. Never put a scheduled prompt, account credentials or pending
// confirmation in Android's saved instance state.
internal fun directoryTab(name: String?): HomeTab? =
    HomeTab.entries.firstOrNull { it.name == name && (it == HomeTab.Activity || it == HomeTab.Resources) }

internal fun workspaceFields(
    owner: String,
    page: HermesWorkspace?,
): List<String> =
    when (page) {
        is HermesWorkspace.Directory -> listOf(owner, "directory", page.tab.name)
        // A live grant cannot be reconstructed from a saved profile name alone.
        is HermesWorkspace.Settings ->
            if (page.requestedOwner != null) {
                emptyList()
            } else {
                listOf(owner, "settings", page.profile.orEmpty(), page.initialSection?.name.orEmpty(), page.openBot.toString())
            }
        is HermesWorkspace.Library ->
            if (page.requestedOwner != null || page.requestedArtifact != null) {
                emptyList()
            } else {
                listOf(owner, "library", page.profile.orEmpty(), page.artifactId.orEmpty())
            }
        is HermesWorkspace.Schedule ->
            if (page.prompt == null && page.blueprint == null && page.requestedOwner == null) {
                listOf(owner, "schedule", page.sourceProfile.orEmpty(), page.taskId.orEmpty())
            } else {
                emptyList()
            }
        else -> emptyList()
    }

internal fun restoreWorkspace(
    owner: String,
    data: List<String>,
): HermesWorkspace? {
    if (data.firstOrNull() != owner) return null
    val profile = data.getOrNull(2)?.ifBlank { null }
    val source = data.getOrNull(3)?.ifBlank { null }
    return when (data.getOrNull(1)) {
        "directory" -> directoryTab(profile)?.let { HermesWorkspace.Directory(it) }
        "settings" ->
            HermesWorkspace.Settings(
                profile,
                ConsolidatedSettingsSection.entries.firstOrNull { it.name == source },
                data.getOrNull(4).toBoolean(),
            )
        "library" -> HermesWorkspace.Library(profile, source)
        "schedule" -> HermesWorkspace.Schedule(sourceProfile = profile, taskId = source)
        else -> null
    }
}

internal data class TimelineLocation(
    val sessionKey: String,
    val rowId: Long?,
    val reply: DraftReply? = null,
    val historyId: String? = null,
    val historyEpoch: Long = 0,
    val grantRevision: Long = 0,
    private val owner: SessionState? = null,
    private val profile: String? = null,
    private val liveId: String? = null,
    val original: ChatMsg? = null,
    val returnTo: ChatReadingPosition? = null,
    val followLatest: Boolean = false,
    val expectQuestion: Boolean = false,
    val prefetchEarlier: Boolean = false,
    val readAllowed: (() -> Boolean)? = null,
) {
    fun boundTo(session: SessionState): TimelineLocation =
        copy(
            owner = session,
            profile = session.botProfile,
            liveId = session.sessionId,
            historyId = session.historySessionId,
            historyEpoch = session.historyEpoch,
            grantRevision = session.accessRevision,
        )

    fun belongsTo(session: SessionState): Boolean =
        session.key == sessionKey &&
            !session.previewUnavailable &&
            !session.stale &&
            readAllowed?.invoke() != false &&
            (
                owner == null ||
                    owner === session &&
                    profile == session.botProfile &&
                    (liveId == session.sessionId || (historyId != null && historyId == session.historySessionId)) &&
                    historyId == session.historySessionId &&
                    historyEpoch == session.historyEpoch &&
                    grantRevision == session.accessRevision
            ) &&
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
        if (original != null) return session.displayedOriginal(original) != null
        if (expectQuestion && rowId != null) {
            return session.messages.singleOrNull { it.serverId == rowId }?.isTimelineQuestion() == true
        }
        if (returnTo != null || followLatest) return true
        if (rowId != null) return session.messages.count { it.serverId == rowId } == 1
        val uid = reply?.message?.messageId ?: return false
        return session.messages.any { it.messageUid == uid }
    }

    fun resolvedRow(session: SessionState): Long? {
        if (!belongsTo(session)) return null
        if (original != null && session.displayedOriginal(original) == null) return null
        if (reply == null) return rowId
        if (session.showingPreview) return null
        val loaded = reply.message.resolveRow(session, requireLoaded = true) ?: return null
        return loaded.takeIf { rowId == null || it == rowId }
    }

    fun canReveal(session: SessionState): Boolean = resolvedRow(session) != null || original != null && hasCandidate(session)

    override fun toString() = "TimelineLocation"
}

/** Exact reference first. If the list was refreshed, only a unique full match can replace it. */
internal fun SessionState.displayedOriginal(message: ChatMsg): ChatMsg? {
    val rows = displayHistory
    val same = rows.filter { it === message }
    if (same.isNotEmpty()) return same.singleOrNull()
    return rows.singleOrNull { it == message }
}

internal fun SessionState.locateHistoryMessage(message: ChatMsg): TimelineLocation? {
    if (previewUnavailable || hostedRoomKey != null) return null
    val actual = displayedOriginal(message) ?: return null
    if (actual.serverId != null && displayHistory.count { it.serverId == actual.serverId } != 1) return null
    return TimelineLocation(key, actual.serverId, original = actual).boundTo(this)
}

internal fun SessionState.locateHistoryRow(id: Long): TimelineLocation? =
    if (id <= 0L || previewUnavailable || hostedRoomKey != null) null else TimelineLocation(key, id).boundTo(this)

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
                    is HermesWorkspace.Settings -> HomeTab.Management.localizedTitle()
                    is HermesWorkspace.Directory -> page.tab.localizedTitle()
                    is HermesWorkspace.Schedule -> stringResource(R.string.parity_nav_routines)
                    is HermesWorkspace.Library -> stringResource(R.string.parity_nav_files)
                }
            // Root tabs switch in place. Keep pointer input out of the covered chat or drawer.
            WorkspaceSurface(Modifier.clipToBounds().pointerInput(Unit) {}.semantics { paneTitle = title }) {
                frame(page) { content(page) }
            }
        }
    }
}

/** A full-screen dialog owns its system bars. Never change the activity's window. */
@Composable
internal fun DialogSystemBars(background: Color) {
    val root = LocalView.current
    val darkIcons = prefersDarkInk(background)
    SideEffect {
        val window = (root.parent as? DialogWindowProvider)?.window ?: return@SideEffect
        val controller = WindowCompat.getInsetsController(window, root)
        controller.isAppearanceLightStatusBars = darkIcons
        controller.isAppearanceLightNavigationBars = darkIcons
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
        DialogSystemBars(LocalPalette.current.bg)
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
