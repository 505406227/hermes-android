package app.hermes.android

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.IconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.runtime.State
import androidx.compose.ui.res.painterResource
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

internal class MobileNavigation(
    initial: HomePage,
) {
    var page by mutableStateOf(initial)
    var groups by mutableStateOf(false)
    var projectFilter by mutableStateOf<String?>(null)
    var backTo by mutableStateOf<HomePage?>(null)
    var standardPage by mutableStateOf<HomePage?>(null)
    var standardSession by mutableStateOf<String?>(null)
    var scheduleRefresh by mutableIntStateOf(0)
    var scheduleReturn by mutableStateOf<String?>(null)

    fun chat() {
        scheduleReturn = null
        if (page != HomePage.Chat) {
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
    refresh: (() -> Unit)? = null,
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
        if (refresh != null) TextButton(onClick = refresh) { Text("刷新") }
    }
}

@Composable
internal fun WorkbenchHeader(
    artifacts: Boolean,
    position: () -> Float,
    choose: (Boolean) -> Unit,
    refresh: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 68.dp).padding(start = 16.dp, end = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        SlidingChoices(
            options = listOf("产物", "定时任务"),
            selectedIndex = if (artifacts) 0 else 1,
            onSelect = { choose(it == 0) },
            modifier = Modifier.weight(1f),
            large = true,
            position = position,
        )
        IconButton(onClick = refresh) {
            Icon(painterResource(R.drawable.ic_refresh), "刷新", Modifier.size(22.dp), tint = MaterialTheme.colorScheme.primary)
        }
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
    navigationPosition: State<Float>? = null,
    position: () -> Float = { 0f },
    visible: Boolean = true,
    header: @Composable () -> Unit = {},
    content: @Composable () -> Unit,
) {
    Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface)) {
        Column(Modifier.fillMaxWidth().foldedHeader(position, visible)) { header() }
        val wallpaper = if (tab == HomeTab.Messages) Modifier.readingWallpaper(WallArea.Messages) else Modifier
        Box(Modifier.fillMaxWidth().weight(1f).then(wallpaper)) { content() }
        HomeNavigationBar(tab, select, reads, navigationPosition)
    }
}
