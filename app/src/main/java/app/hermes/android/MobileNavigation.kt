package app.hermes.android

import android.content.res.Resources
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.zIndex
import app.hermes.android.designsystem.HermesDesign
import app.hermes.android.designsystem.HermesIcon
import app.hermes.android.designsystem.HermesWallpaperArea

internal typealias UsageMode = app.hermes.android.designsystem.HermesUsageMode

internal enum class HomePage { Messages, Chat, Search, CreateBot, CreateGroup, Templates, Projects, History, Archived }

internal enum class HomeTab(
    @param:StringRes val titleRes: Int,
    val icon: HermesIcon,
) {
    Conversations(R.string.parity_nav_chats, HermesIcon.Chat),
    Activity(R.string.parity_menu_activity, HermesIcon.Inbox),
    Resources(R.string.parity_menu_resources, HermesIcon.Folder),
    Management(R.string.parity_menu_manage, HermesIcon.Settings),
}

internal enum class ConversationFilter(
    val label: String,
) {
    Recent("最近"),
    Pinned("置顶"),
    Drafts("草稿"),
    Groups("群聊"),
}

internal class StandardModeDestination(
    private val label: (Resources) -> String,
    private val source: SessionState,
    private val shortcutOrigin: NavigationOrigin?,
    private val ready: () -> Boolean = { true },
    private val open: () -> Unit,
) {
    private var consumed = false

    fun message(resources: Resources): String = resources.getString(R.string.parity_mode_review_item, label(resources))

    fun continueOnce(
        navigation: MobileNavigation,
        current: SessionState,
        switchMode: () -> Unit,
    ) {
        if (consumed) return
        consumed = true
        if (source !== current) return
        // Switching mode itself changes the return path and may save the reading position.
        if (shortcutOrigin != null && !navigation.isCurrentOrigin(shortcutOrigin, current)) return
        if (!ready()) return
        switchMode()
        open()
    }
}

internal sealed interface NavigationOverlay {
    /** A second opening, even of the same destination, owns different callbacks and editors. */
    class Page(
        val route: ParityRoute,
        val owner: TaskOwner? = null,
        val focus: RouteFocus? = null,
        val profile: String? = owner?.profile,
        val awaitingRoster: Boolean = false,
    ) : NavigationOverlay

    data class Conversation(
        val action: ParityChatOverlay,
    ) : NavigationOverlay

    data object Directory : NavigationOverlay

    data object Shortcuts : NavigationOverlay
}

/**
 * A temporary preview must not rebind the composer to the object being viewed.
 * Keep this handle only in memory. On dismiss, re-check authorization and
 * isCurrentOrigin before returning focus. Never replay input or restore over a
 * newer scroll, selection, rewritten draft or owner. The live editor stays mounted.
 */
internal class NavigationOrigin(
    internal val host: MobileNavigation,
    val tab: HomeTab,
    val page: HomePage,
    val workspace: HermesWorkspace?,
    val overlay: NavigationOverlay?,
    val focusKey: String?,
    val selection: TextRange,
    session: SessionState,
) {
    val managementPage = host.managementPage.value
    val returnPath = host.returnPath
    val filter = host.filter
    val projectFilter = host.projectFilter
    val owner = host.owner
    val generation = host.generation
    val sessionKey = session.key
    val profile = session.botProfile
    val sessionId = session.historySessionId
    val roomKey = session.hostedRoomKey
    val composerSlot = session.composerSlot
    val grantRevision = session.accessRevision
    val historyEpoch = session.historyEpoch
    val position = session.readingPosition
    private val scrollRevision = session.readingPositionRevision
    private val source = session
    private val editorSnapshot = session.composerEditor.text
    private val cursor = session.composerEditor.selection
    private val rewrite = session.rewrite
    private val rewriteEditor = rewrite?.editor?.text
    private val attachments = session.draftAttachments

    internal fun unchanged(current: SessionState): Boolean =
        source === current &&
            sessionKey == current.key &&
            profile == current.botProfile &&
            sessionId == current.historySessionId &&
            roomKey == current.hostedRoomKey &&
            composerSlot == current.composerSlot &&
            grantRevision == current.accessRevision &&
            historyEpoch == current.historyEpoch &&
            scrollRevision == current.readingPositionRevision &&
            editorSnapshot === current.composerEditor.text &&
            cursor == current.composerEditor.selection &&
            rewrite === current.rewrite &&
            rewriteEditor === current.rewrite?.editor?.text &&
            attachments == current.draftAttachments &&
            !current.stale &&
            !current.previewUnavailable
}

private data class ProjectOrigin(
    val page: HomePage,
    val backTo: HomePage?,
    val directory: HomeTab?,
)

internal data class SettingsOrigin(
    val page: HomePage,
    val backTo: HomePage?,
    val profile: String?,
    val selecting: Boolean,
)

internal class MobileNavigation(
    initial: HomePage,
    val owner: String = "",
    val generation: Int = 0,
) {
    var page by mutableStateOf(initial)
    private var activeWorkspace by mutableStateOf<HermesWorkspace?>(null)
    private var guideSettings by mutableStateOf<GuideSettings?>(null)
    private var guideLink by mutableStateOf<GuideVisit?>(null)
    val guideOpening get() = (overlay as? NavigationOverlay.Page)?.guideOpening(guideLink)
    val guideAnchor get() = guideOpening ?: guideSettings?.opening
    var workspace: HermesWorkspace?
        get() = activeWorkspace
        set(value) {
            guideSettings = null
            activeWorkspace = value
            directoryOrigin = null
            detailParent = null
            managementPage.value = (value as? HermesWorkspace.Settings)?.startPage().orEmpty()
        }
    private var activeOverlay by mutableStateOf<NavigationOverlay?>(null)
    var overlay: NavigationOverlay?
        get() = activeOverlay
        set(value) {
            if (value === activeOverlay) return
            guideLink = null
            // A fresh guide, including one opened from the palette over Bot Management, replaces the old visit.
            if (value is NavigationOverlay.Page && value.route == ParityRoute.OnboardingReplay) guideSettings = null
            activeOverlay = value
        }
    var filter by mutableStateOf(ConversationFilter.Recent)
    var groups: Boolean
        get() = filter == ConversationFilter.Groups
        set(value) {
            if (value != groups) filter = if (value) ConversationFilter.Groups else ConversationFilter.Recent
        }
    private var projectOrigin: ProjectOrigin? by mutableStateOf(null)
    private var detailParent: HomeTab? by mutableStateOf(null)
    private var directoryOrigin: ProjectOrigin? by mutableStateOf(null)
    private var searchOriginClearer: (() -> Unit)? = null
    var requestedProject by mutableStateOf<DirectedProject?>(null)
        private set
    var pendingStandard by mutableStateOf<StandardModeDestination?>(null)
        private set
    var adjacentRequest by mutableStateOf<Pair<NavigationOrigin, Int>?>(null)
        private set
    internal val returnPath: List<Any?>
        get() = listOf(backTo, viaHistory, directoryOrigin, projectOrigin, detailParent, libraryReturn, scheduleReturn, botReturn)
    val managementPage = mutableStateOf("")
    val tab: HomeTab
        get() =
            when (val destination = workspace) {
                is HermesWorkspace.Directory -> destination.tab
                is HermesWorkspace.Library -> HomeTab.Resources
                is HermesWorkspace.Schedule -> HomeTab.Activity
                is HermesWorkspace.Settings -> HomeTab.Management
                else -> HomeTab.Conversations
            }

    val atRoot: Boolean
        get() =
            when (workspace) {
                null -> page == HomePage.Messages
                is HermesWorkspace.Directory -> true
                is HermesWorkspace.Settings -> managementPage.value.isEmpty()
                else -> false
            }

    fun captureOrigin(
        session: SessionState,
        focusKey: String? = null,
        selection: TextRange = session.composerEditor.selection,
    ) = NavigationOrigin(this, tab, page, workspace, overlay, focusKey, selection, session)

    fun isCurrentOrigin(
        origin: NavigationOrigin,
        session: SessionState,
    ): Boolean =
        origin.host === this &&
            origin.owner == owner &&
            origin.generation == generation &&
            origin.tab == tab &&
            origin.page == page &&
            origin.returnPath == returnPath &&
            origin.workspace == workspace &&
            origin.overlay == overlay &&
            origin.managementPage == managementPage.value &&
            origin.filter == filter &&
            origin.projectFilter == projectFilter &&
            origin.unchanged(session)

    fun bindSearchOriginClearer(clearer: () -> Unit): () -> Unit {
        searchOriginClearer = clearer
        return {
            if (searchOriginClearer === clearer) searchOriginClearer = null
        }
    }

    fun requestProject(project: DirectedProject) {
        requestedProject = project
    }

    fun consumeRequestedProject(expected: DirectedProject): Boolean {
        if (requestedProject !== expected) return false
        requestedProject = null
        return true
    }

    fun requestStandardMode(
        label: (Resources) -> String,
        source: SessionState,
        shortcutOrigin: NavigationOrigin? = null,
        ready: () -> Boolean = { true },
        open: () -> Unit,
    ) {
        pendingStandard = StandardModeDestination(label, source, shortcutOrigin, ready, open)
    }

    fun cancelPendingStandard(expected: StandardModeDestination): Boolean {
        if (pendingStandard !== expected) return false
        pendingStandard = null
        return true
    }

    fun takePendingStandard(expected: StandardModeDestination): StandardModeDestination? {
        if (pendingStandard !== expected) return null
        pendingStandard = null
        return expected
    }

    fun clearPendingStandard() {
        pendingStandard = null
    }

    fun requestAdjacent(
        session: SessionState,
        direction: Int,
    ) {
        adjacentRequest = captureOrigin(session) to direction
    }

    fun consumeAdjacent(): Pair<NavigationOrigin, Int>? {
        val pending = adjacentRequest
        adjacentRequest = null
        return pending
    }

    fun clearAdjacent() {
        adjacentRequest = null
    }

    fun selectTab(
        destination: HomeTab,
        profile: String?,
    ) {
        clearAdjacent()
        detailParent = null
        overlay = null
        workspace =
            when (destination) {
                HomeTab.Conversations -> {
                    projectOrigin = null
                    backTo = null
                    page = HomePage.Messages
                    null
                }
                HomeTab.Activity, HomeTab.Resources -> HermesWorkspace.Directory(destination)
                HomeTab.Management -> HermesWorkspace.Settings(profile)
            }
    }

    fun closeOverlays() {
        guideSettings = null
        overlay = null
    }

    internal fun closeMatchingOverlay(expected: NavigationOverlay.Page): Boolean {
        if (overlay !== expected) return false
        guideSettings = null
        overlay = null
        return true
    }

    /** Only direct guide-to-child navigation and the matching Back may share a visit. */
    fun navigateGuide(
        from: NavigationOverlay.Page,
        navigate: () -> Unit,
    ) {
        if (overlay !== from) return
        val opening = guideOpening
        navigate()
        val next = overlay as? NavigationOverlay.Page ?: return
        if (opening == null || next === from) return
        val leavingGuide = from.route == ParityRoute.OnboardingReplay
        val returning = next.route == ParityRoute.OnboardingReplay
        if (leavingGuide != returning) guideLink = GuideVisit(next, opening)
    }

    /** A temporary child of help. No page, grant or callback is serialized with the workspace. */
    private class GuideSettings(
        val previous: HermesWorkspace?,
        val section: String,
        val opening: NavigationOverlay.Page,
    )

    fun showGuideSettings(
        from: NavigationOverlay.Page,
        owner: TaskOwner?,
    ): String? {
        if (overlay !== from || from.route != ParityRoute.OnboardingReplay || owner == null) return CHANGED_ROUTE_OWNER
        val opening = guideOpening ?: return CHANGED_ROUTE_OWNER
        val child =
            HermesWorkspace.Settings(
                profile = owner.profile,
                initialSection = ConsolidatedSettingsSection.MANAGED_PROFILE,
                openBot = true,
                requestedOwner = owner,
            )
        guideSettings = GuideSettings(activeWorkspace, managementPage.value, opening)
        overlay = null
        activeWorkspace = child
        managementPage.value = child.startPage()
        return null
    }

    fun showDetail(detail: HermesWorkspace.SidebarPage) {
        guideSettings = null
        detailParent = (workspace as? HermesWorkspace.Directory)?.tab
        activeWorkspace = detail
    }

    fun closeWorkspace() {
        val guide = guideSettings
        if (guide != null) {
            if (overlay != null) return
            guideSettings = null
            activeWorkspace = guide.previous
            managementPage.value = guide.section
            val back = NavigationOverlay.Page(ParityRoute.OnboardingReplay)
            overlay = back
            guideLink = GuideVisit(back, guide.opening)
            return
        }
        val prior = detailParent
        detailParent = null
        workspace = prior?.let { HermesWorkspace.Directory(it) }
    }

    fun openProjects() {
        val leavingSearch = page == HomePage.Search
        if (page != HomePage.Projects) {
            projectOrigin = ProjectOrigin(page, backTo, (workspace as? HermesWorkspace.Directory)?.tab)
        }
        clearAdjacent()
        workspace = null
        page = HomePage.Projects
        if (leavingSearch) searchOriginClearer?.invoke()
    }

    fun closeProjects() {
        val origin = projectOrigin
        projectOrigin = null
        page = origin?.page ?: HomePage.Messages
        backTo = origin?.backTo
        workspace = origin?.directory?.let { HermesWorkspace.Directory(it) }
    }

    /** Temporarily leave a detail for its linked chat. Keep that detail's real
     * parent, so Back twice returns to the same directory, including on restore. */
    fun leaveDetailForChat() {
        val parent = if (workspace is HermesWorkspace.Library || workspace is HermesWorkspace.Schedule) detailParent else null
        val origin = (workspace as? HermesWorkspace.Directory)?.let { ProjectOrigin(page, backTo, it.tab) }
        chat()
        workspace = null
        detailParent = parent
        directoryOrigin = origin
    }

    fun resumeDetail(detail: HermesWorkspace.SidebarPage) {
        guideSettings = null
        activeWorkspace = detail
    }

    var projectFilter by mutableStateOf<String?>(null)
    var backTo by mutableStateOf<HomePage?>(null)
    var standardPage by mutableStateOf<HomePage?>(null)
    var standardSession by mutableStateOf<String?>(null)
    var scheduleReturn by mutableStateOf<String?>(null)
    var libraryReturn by mutableStateOf<HermesWorkspace.Library?>(null)
    var botReturn by mutableStateOf<HermesWorkspace.Settings?>(null)
    var viaHistory by mutableStateOf(false)

    fun canReturnFromChat(minimal: Boolean): Boolean =
        viaHistory ||
            !minimal &&
            (directoryOrigin != null || backTo != null || libraryReturn != null || scheduleReturn != null || botReturn != null)

    var settingsOrigin by mutableStateOf<SettingsOrigin?>(null)
        private set

    fun fromSettings(
        profile: String?,
        selecting: Boolean,
    ) {
        settingsOrigin = SettingsOrigin(page, backTo, profile, selecting)
        if (selecting) {
            page = HomePage.Chat
            backTo = null
        } else {
            page = HomePage.Archived
        }
    }

    fun returnToSettings(): HermesWorkspace.Settings? {
        val origin = settingsOrigin ?: return null
        settingsOrigin = null
        page = origin.page
        backTo = origin.backTo
        return HermesWorkspace.Settings(
            profile = origin.profile,
            initialSection = ConsolidatedSettingsSection.SESSION_MAINTENANCE.takeIf { origin.selecting },
        )
    }

    fun chat() {
        directoryOrigin = null
        scheduleReturn = null
        libraryReturn = null
        botReturn = null
        viaHistory = page == HomePage.History
        if (page != HomePage.Chat && !viaHistory) {
            backTo =
                when (page) {
                    HomePage.Search, HomePage.Projects, HomePage.Archived -> page
                    else -> HomePage.Messages
                }
        }
        page = HomePage.Chat
    }

    fun backFromChat() {
        clearAdjacent()
        scheduleReturn = null
        libraryReturn = null
        botReturn = null
        val origin = directoryOrigin
        if (origin?.directory != null) {
            viaHistory = false
            page = origin.page
            backTo = origin.backTo
            workspace = HermesWorkspace.Directory(origin.directory)
            return
        }
        if (viaHistory) {
            viaHistory = false
            page = HomePage.History
            return
        }
        page = backTo ?: HomePage.Messages
        backTo = null
    }

    companion object {
        fun saver(
            owner: String,
            generation: Int = 0,
        ) = listSaver<MobileNavigation, String>(
            save = {
                listOf(
                    it.page.name,
                    it.groups.toString(),
                    it.filter.name,
                    it.backTo?.name.orEmpty(),
                    it.standardPage?.name.orEmpty(),
                    it.standardSession.orEmpty(),
                    owner,
                    it.scheduleReturn.orEmpty(),
                    it.projectFilter.orEmpty(),
                    it.settingsOrigin
                        ?.page
                        ?.name
                        .orEmpty(),
                    it.settingsOrigin
                        ?.backTo
                        ?.name
                        .orEmpty(),
                    it.settingsOrigin?.profile.orEmpty(),
                    (it.settingsOrigin?.selecting == true).toString(),
                    (it.libraryReturn != null && it.libraryReturn?.requestedOwner == null).toString(),
                    it.libraryReturn
                        ?.takeIf { row -> row.requestedOwner == null }
                        ?.profile
                        .orEmpty(),
                    it.libraryReturn
                        ?.takeIf { row -> row.requestedOwner == null }
                        ?.artifactId
                        .orEmpty(),
                    it.viaHistory.toString(),
                    it.botReturn
                        ?.takeIf { row -> row.requestedOwner == null }
                        ?.profile
                        .orEmpty(),
                    it.botReturn
                        ?.initialSection
                        ?.name
                        .orEmpty(),
                    it.botReturn?.openBot.toString(),
                    generation.toString(),
                    it.detailParent?.name.orEmpty(),
                    it.managementPage.value,
                    it.projectOrigin
                        ?.page
                        ?.name
                        .orEmpty(),
                    it.projectOrigin
                        ?.backTo
                        ?.name
                        .orEmpty(),
                    it.projectOrigin
                        ?.directory
                        ?.name
                        .orEmpty(),
                    it.directoryOrigin
                        ?.page
                        ?.name
                        .orEmpty(),
                    it.directoryOrigin
                        ?.backTo
                        ?.name
                        .orEmpty(),
                    it.directoryOrigin
                        ?.directory
                        ?.name
                        .orEmpty(),
                ) + workspaceFields(owner, it.workspace)
            },
            restore = { fields ->
                if (fields.getOrNull(6) != owner) return@listSaver null

                fun page(index: Int) = HomePage.entries.firstOrNull { it.name == fields.getOrNull(index) }
                if ((fields.getOrNull(20)?.toIntOrNull() ?: 0) != generation) return@listSaver null
                MobileNavigation(page(0) ?: HomePage.Chat, owner, generation).apply {
                    groups = fields.getOrNull(1).toBoolean()
                    filter = ConversationFilter.entries.firstOrNull { it.name == fields.getOrNull(2) } ?: filter
                    workspace = restoreWorkspace(owner, fields.drop(29))
                    if (workspace == null && this.page == HomePage.Chat) {
                        directoryOrigin = page(26)?.let { ProjectOrigin(it, page(27), directoryTab(fields.getOrNull(28))) }
                    }
                    projectOrigin = page(23)?.let { ProjectOrigin(it, page(24), directoryTab(fields.getOrNull(25))) }
                    if (workspace is HermesWorkspace.Settings) managementPage.value = fields.getOrNull(22).orEmpty()
                    if (workspace is HermesWorkspace.Library ||
                        workspace is HermesWorkspace.Schedule ||
                        fields.getOrNull(13).toBoolean() ||
                        !fields.getOrNull(7).isNullOrBlank()
                    ) {
                        detailParent = directoryTab(fields.getOrNull(21))
                    }
                    backTo = page(3)
                    standardPage = page(4)
                    standardSession = fields.getOrNull(5)?.takeIf(String::isNotBlank)
                    scheduleReturn = fields.getOrNull(7)?.takeIf(String::isNotBlank)
                    projectFilter = fields.getOrNull(8)?.takeIf(String::isNotBlank)
                    settingsOrigin =
                        page(9)?.let {
                            SettingsOrigin(it, page(10), fields.getOrNull(11)?.ifBlank { null }, fields.getOrNull(12).toBoolean())
                        }
                    viaHistory = fields.getOrNull(16).toBoolean()
                    botReturn =
                        fields.getOrNull(17)?.takeIf(String::isNotBlank)?.let { profile ->
                            HermesWorkspace.Settings(
                                profile,
                                ConsolidatedSettingsSection.entries.firstOrNull { it.name == fields.getOrNull(18) },
                                fields.getOrNull(19).toBoolean(),
                            )
                        }
                    if (fields.getOrNull(13).toBoolean()) {
                        libraryReturn =
                            HermesWorkspace.Library(fields.getOrNull(14)?.ifBlank { null }, fields.getOrNull(15)?.ifBlank { null })
                    }
                }
            },
        )
    }
}

internal fun initialHomePage(initial: HomePage?): HomePage = initial ?: HomePage.Chat

@Composable
internal fun compactChatWindow(): Boolean {
    val width = HermesDesign.windowProfile.metrics.viewportWidthDp
    return width > 0 && resolveWindowWidthTier(width.toFloat()) == WindowWidthTier.COMPACT
}

@Composable
internal fun rememberMobileNavigation(
    owner: String,
    initial: HomePage?,
    generation: Int,
    groups: Boolean,
): MobileNavigation =
    rememberSaveable(owner, generation, saver = MobileNavigation.saver(owner, generation)) {
        MobileNavigation(initialHomePage(initial), owner, generation).also { it.groups = groups }
    }

@Composable
internal fun HiddenDestination(
    back: () -> Unit,
    standard: () -> Unit,
) {
    ProfileSettingsLayout("此操作需要标准模式", back) {
        ProfileSettingsRow("切回标准并继续", onClick = standard)
        ProfileSettingsRow("回到历史会话", onClick = back)
    }
}

@Composable
internal fun ConversationListFrame(
    position: () -> Float = { 0f },
    visible: Boolean = true,
    header: @Composable () -> Unit = {},
    content: @Composable () -> Unit,
) {
    Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface)) {
        Column(Modifier.zIndex(1f).fillMaxWidth()) { header() }
        val wallpaper = Modifier.readingWallpaper(HermesWallpaperArea.Messages)
        Box(Modifier.fillMaxWidth().weight(1f).then(wallpaper)) { content() }
    }
}
