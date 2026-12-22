package app.hermes.android

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.zIndex
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

internal enum class UsageMode(
    val label: String,
) {
    Standard("标准"),
    Minimal("极简"),
}

internal enum class HomePage { Messages, Chat, Search, CreateBot, CreateGroup, Templates, Projects, History, Archived }

internal enum class HomeTab(
    val label: String,
) {
    Messages("消息"),
    Workbench("工作台"),
    Settings("设置"),
}

internal data class SettingsOrigin(
    val page: HomePage,
    val backTo: HomePage?,
    val profile: String?,
    val selecting: Boolean,
)

internal class MobileNavigation(
    initial: HomePage,
) {
    var page by mutableStateOf(initial)
    var groups by mutableStateOf(false)
    var projectFilter by mutableStateOf<String?>(null)
    var backTo by mutableStateOf<HomePage?>(null)
    var standardPage by mutableStateOf<HomePage?>(null)
    var standardSession by mutableStateOf<String?>(null)
    var scheduleReturn by mutableStateOf<String?>(null)
    var libraryReturn by mutableStateOf<HermesWorkspace.Library?>(null)
    var botReturn by mutableStateOf<HermesWorkspace.Settings?>(null)
    var viaHistory by mutableStateOf(false)
    fun canReturnFromChat(minimal: Boolean): Boolean =
        if (minimal) viaHistory else backTo != null || libraryReturn != null || scheduleReturn != null || botReturn != null
    var settingsOrigin by mutableStateOf<SettingsOrigin?>(null)
        private set

    fun fromSettings(profile: String?, selecting: Boolean) {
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
        scheduleReturn = null
        libraryReturn = null
        botReturn = null
        if (viaHistory) {
            viaHistory = false
            page = HomePage.History
            return
        }
        page = backTo ?: HomePage.Messages
        backTo = null
    }

    companion object {
        fun saver(owner: String) =
            listSaver<MobileNavigation, String>(
                save = {
                    listOf(
                        it.page.name,
                        it.groups.toString(),
                        "", // Previously the selected workbench tab.
                        it.backTo?.name.orEmpty(),
                        it.standardPage?.name.orEmpty(),
                        it.standardSession.orEmpty(),
                        owner,
                        it.scheduleReturn.orEmpty(),
                        it.projectFilter.orEmpty(),
                    it.settingsOrigin?.page?.name.orEmpty(),
                    it.settingsOrigin?.backTo?.name.orEmpty(),
                    it.settingsOrigin?.profile.orEmpty(),
                    (it.settingsOrigin?.selecting == true).toString(),
                    (it.libraryReturn != null).toString(),
                    it.libraryReturn?.profile.orEmpty(),
                    it.libraryReturn?.artifactId.orEmpty(),
                    it.viaHistory.toString(),
                    it.botReturn?.profile.orEmpty(),
                    it.botReturn?.initialSection?.name.orEmpty(),
                    it.botReturn?.openBot.toString(),
                    )
                },
                restore = { fields ->
                    if (fields.getOrNull(6) != owner) return@listSaver null

                    fun page(index: Int) = HomePage.entries.firstOrNull { it.name == fields.getOrNull(index) }
                    MobileNavigation(page(0) ?: HomePage.Messages).apply {
                        groups = fields.getOrNull(1).toBoolean()
                        backTo = page(3)
                        standardPage = page(4)
                        standardSession = fields.getOrNull(5)?.takeIf(String::isNotBlank)
                        scheduleReturn = fields.getOrNull(7)?.takeIf(String::isNotBlank)
                    projectFilter = fields.getOrNull(8)?.takeIf(String::isNotBlank)
                    settingsOrigin = page(9)?.let {
                        SettingsOrigin(it, page(10), fields.getOrNull(11)?.ifBlank { null }, fields.getOrNull(12).toBoolean())
                    }
                    viaHistory = fields.getOrNull(16).toBoolean()
                    botReturn = fields.getOrNull(17)?.takeIf(String::isNotBlank)?.let { profile ->
                        HermesWorkspace.Settings(
                            profile,
                            ConsolidatedSettingsSection.entries.firstOrNull { it.name == fields.getOrNull(18) },
                            fields.getOrNull(19).toBoolean(),
                        )
                    }
                    if (fields.getOrNull(13).toBoolean()) {
                        libraryReturn = HermesWorkspace.Library(fields.getOrNull(14)?.ifBlank { null }, fields.getOrNull(15)?.ifBlank { null })
                    }
                    }
                },
            )
    }
}

@Composable
internal fun rememberMobileNavigation(
    owner: String,
    initial: HomePage,
    mode: UsageMode,
    groups: Boolean,
): MobileNavigation =
    rememberSaveable(owner, saver = MobileNavigation.saver(owner)) {
        MobileNavigation(if (mode == UsageMode.Minimal) HomePage.Chat else initial).also {
            it.groups = groups
        }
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
internal fun HomeTitle(
    title: String,
    trailing: (@Composable () -> Unit)? = null,
) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 60.dp).padding(start = 20.dp, end = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            title,
            Modifier.weight(1f),
            color = MaterialTheme.colorScheme.onSurface,
            style = MaterialTheme.typography.headlineMedium,
            fontWeight = FontWeight.Bold,
        )
        trailing?.invoke()
    }
}

@Composable
internal fun HomePageTabs(
    first: String,
    second: String,
    secondSelected: Boolean,
    firstMenu: (@Composable (Boolean) -> Unit)? = null,
    menuExpanded: Boolean = false,
    position: (() -> Float)? = null,
    onSwitch: (Boolean) -> Unit,
) {
    SlidingChoices(
        options = listOf(first, second),
        selectedIndex = if (secondSelected) 1 else 0,
        onSelect = { onSwitch(it == 1) },
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 5.dp).fillMaxWidth(),
        large = true,
        position = position,
        firstMenu = firstMenu,
        menuExpanded = menuExpanded,
    )
}

@Composable
internal fun HomeFrame(
    tab: HomeTab,
    select: (HomeTab) -> Unit,
    reads: ConversationReads? = null,
    navigationPosition: SlidingMotion,
    position: () -> Float = { 0f },
    visible: Boolean = true,
    header: @Composable () -> Unit = {},
    content: @Composable () -> Unit,
) {
    val reading = if (tab == HomeTab.Messages && visible) rememberReadingLayer() else null
    CompositionLocalProvider(LocalReadingLayer provides reading) {
        Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface)) {
            Column(Modifier.zIndex(1f).fillMaxWidth().foldedHeader(position, visible, behindStatusBar = true)) { header() }
            val wallpaper = if (tab == HomeTab.Messages) Modifier.readingWallpaper(WallArea.Messages) else Modifier
            Box(Modifier.fillMaxWidth().weight(1f).then(wallpaper)) { content() }
            HomeNavigationBar(tab, select, reads, navigationPosition)
        }
    }
}
