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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.HorizontalDivider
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
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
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
    val icon: Int,
) {
    Messages("消息", R.drawable.ic_inbox),
    Workbench("工作台", R.drawable.ic_workgroup),
    Settings("设置", R.drawable.ic_settings),
}

internal class MobileNavigation(
    initial: HomePage,
) {
    var page by mutableStateOf(initial)
    var groups by mutableStateOf(false)
    var library by mutableStateOf(false)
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
                        it.library.toString(),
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
                        library = fields.getOrNull(2).toBoolean()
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
    library: Boolean,
): MobileNavigation =
    rememberSaveable(owner, saver = MobileNavigation.saver(owner)) {
        MobileNavigation(if (mode == UsageMode.Minimal) HomePage.Chat else initial).also {
            it.groups = groups
            it.library = library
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
        Modifier.fillMaxWidth().heightIn(min = 60.dp).padding(start = 21.dp, end = 10.dp),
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
internal fun HomeNavigationBar(
    tab: HomeTab,
    select: (HomeTab) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    HorizontalDivider(color = colors.outlineVariant.copy(alpha = 0.55f))
    Row(Modifier.fillMaxWidth().background(colors.surface).selectableGroup()) {
        for (entry in HomeTab.entries) {
            val active = entry == tab
            val tint = if (active) colors.primary else colors.onSurfaceVariant
            Column(
                Modifier
                    .weight(1f)
                    .selectable(active, role = Role.Tab, onClick = { select(entry) })
                    .heightIn(min = 64.dp)
                    .padding(vertical = 6.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(3.dp, Alignment.CenterVertically),
            ) {
                Icon(painterResource(entry.icon), null, Modifier.size(24.dp), tint = tint)
                Text(
                    text = entry.label,
                    style = MaterialTheme.typography.labelLarge,
                    color = tint,
                    fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
                )
            }
        }
    }
}

@Composable
internal fun HomePageTabs(
    first: String,
    second: String,
    secondSelected: Boolean,
    firstMenu: (@Composable () -> Unit)? = null,
    menuExpanded: Boolean = false,
    onSwitch: (Boolean) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().selectableGroup()) {
        for ((index, label) in listOf(first, second).withIndex()) {
            val active = secondSelected == (index == 1)
            Box(
                Modifier
                    .weight(1f)
                    .selectable(active, role = Role.Tab, onClick = { onSwitch(index == 1) })
                    .heightIn(min = 48.dp),
                contentAlignment = Alignment.Center,
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text(
                        label,
                        Modifier.weight(1f, fill = false).padding(vertical = 11.dp),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
                        color = if (active) colors.primary else colors.onSurfaceVariant,
                    )
                    if (firstMenu != null && index == 0) {
                        Icon(
                            painterResource(R.drawable.ic_chevron_down),
                        "筛选私聊",
                        Modifier.size(19.dp).rotate(if (menuExpanded) 180f else 0f),
                        tint = if (active) colors.primary else colors.onSurfaceVariant,
                        )
                    }
                }
            if (index == 0 && menuExpanded) firstMenu?.invoke()
            if (active) {
                Box(
                        Modifier
                            .align(Alignment.BottomCenter)
                            .width(56.dp)
                            .heightIn(min = 3.dp)
                            .background(colors.primary, CircleShape),
                    )
                }
            }
        }
    }
    HorizontalDivider(color = colors.outlineVariant.copy(alpha = 0.55f))
}

@Composable
internal fun HomeFrame(
    tab: HomeTab,
    select: (HomeTab) -> Unit,
    header: @Composable () -> Unit = {},
    content: @Composable () -> Unit,
) {
    Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface)) {
        header()
        val wallpaper = if (tab == HomeTab.Messages) Modifier.readingWallpaper(WallArea.Messages) else Modifier
        Box(Modifier.fillMaxWidth().weight(1f).then(wallpaper)) { content() }
        HomeNavigationBar(tab, select)
    }
}
