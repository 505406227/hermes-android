package app.hermes.android

import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.hermes.android.designsystem.HermesIcon
import app.hermes.android.designsystem.HermesIconGlyph
import app.hermes.android.designsystem.HermesIconTouchButton
import app.hermes.android.designsystem.HermesSegmentedControl
import app.hermes.android.designsystem.HermesShimmerList

@Composable
internal fun MessageIdentity(
    bot: String?,
    avatar: Bitmap?,
    group: Boolean,
    size: Dp,
    working: Boolean = false,
) {
    when {
        group ->
            Box(
                Modifier.size(size).background(MaterialTheme.colorScheme.secondaryContainer, CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    painterResource(R.drawable.ic_group),
                    null,
                    Modifier.size(size * 0.59f),
                    tint = MaterialTheme.colorScheme.onSecondaryContainer,
                )
            }
        else -> BotAvatar(bot, size, bitmap = avatar, working = working)
    }
}

@Composable
internal fun MessagesHeader(
    selected: ConversationFilter,
    width: Dp,
    height: Dp,
    bots: List<SidebarBotFilterOption>,
    canCreateBot: Boolean,
    verifying: Boolean,
    position: () -> Float,
    onSelectTab: (ConversationFilter) -> Unit,
    onSearch: () -> Unit,
    onChat: (String) -> Unit,
    onCreateBot: () -> Unit,
    onCreateGroup: () -> Unit,
    onTemplates: () -> Unit,
    sites: ServerSwitcher,
    catalog: InboxProjects,
    filter: ProjectListing?,
    selectProject: (String?) -> Unit,
    manageProjects: () -> Unit,
    onHistory: () -> Unit,
    onArchived: () -> Unit,
    onPartners: () -> Unit,
    onDirectory: () -> Unit,
    onBackToChat: (() -> Unit)? = null,
) {
    val groupTab = selected == ConversationFilter.Groups
    var expanded by remember(selected) { mutableStateOf(false) }
    var more by remember(selected) { mutableStateOf(false) }
    var menu by remember(catalog) { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    val typography = MaterialTheme.typography
    val density = LocalDensity.current
    val button = 48.dp
    val line = (54.dp * density.fontScale.coerceIn(1f, 1.6f))
    val maxPanelHeight = (height - 70.dp).coerceAtLeast(100.dp)
    val menuWidth = (width * 0.74f).coerceIn(188.dp, 324.dp).coerceAtMost((width - 24.dp).coerceAtLeast(124.dp))
    val listHeight = botMenuListHeight(maxPanelHeight - (if (canCreateBot) line + 1.dp else 0.dp), line, bots.size)

    fun pick(action: () -> Unit) {
        expanded = false
        action()
    }

    Row(
        Modifier.fillMaxWidth().heightIn(min = 60.dp).padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (onBackToChat != null) {
            HermesIconTouchButton(HermesIcon.Back, "回到会话", onBackToChat)
        }
        Box(Modifier.weight(1f)) { MessageHeading(sites, compact = width < 370.dp || density.fontScale > 1.45f) }
        HermesIconButton(AppIconName.Search, "搜索", onSearch, glyphSize = 25.dp)
        // Parent is exactly the + button. A tab remeasure cannot change the popup's anchor.
        Box(Modifier.size(button)) {
            HermesIconButton(
                AppIconName.Add,
                "新增",
                onClick = { expanded = !expanded },
                selected = expanded,
                glyphSize = 26.dp,
            )
            DropdownMenu(
                expanded = expanded,
                onDismissRequest = { expanded = false },
                modifier = Modifier.width(menuWidth).heightIn(max = maxPanelHeight).testTag("messages-plus-menu"),
                containerColor = colors.surfaceContainer,
                shape = RoundedCornerShape(16.dp),
            ) {
                if (groupTab) {
                    NewAction("创建群聊", R.drawable.ic_group, line) { pick(onCreateGroup) }
                    MenuDivider()
                    NewAction("从模板创建", R.drawable.ic_template, line) { pick(onTemplates) }
                } else {
                    if (bots.isNotEmpty()) {
                        Column(Modifier.height(listHeight).verticalScroll(rememberScrollState())) {
                            bots.forEachIndexed { index, option ->
                                Box(Modifier.height(line)) {
                                    Row(
                                        Modifier
                                            .fillMaxWidth()
                                            .height(line)
                                            .testTag("new-private-${option.profile}")
                                            .clickable(role = Role.Button) { pick { onChat(option.profile) } }
                                            .padding(horizontal = 14.dp),
                                        horizontalArrangement = Arrangement.spacedBy(11.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        MessageIdentity(option.profile, option.avatar, false, 40.dp)
                                        Text(
                                            option.label,
                                            style = typography.titleMedium,
                                            fontWeight = FontWeight.SemiBold,
                                            color = colors.onSurface,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                    if (index != bots.lastIndex) {
                                        Box(Modifier.align(Alignment.BottomCenter)) { MenuDivider(65.dp) }
                                    }
                                }
                            }
                        }
                    } else if (verifying && !canCreateBot) {
                        HermesShimmerList(
                            count = 2,
                            lines = 1,
                            showLeadingCircle = true,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                        )
                    } else if (!canCreateBot) {
                        Text(
                            "暂无可用的 Bot",
                            Modifier.padding(16.dp),
                            style = typography.bodyMedium,
                        )
                    }
                    if (canCreateBot) {
                        if (bots.isNotEmpty()) MenuDivider()
                        NewAction("创建 Bot", R.drawable.ic_add, line, true) { pick(onCreateBot) }
                    }
                }
            }
        }
        Box(Modifier.size(button)) {
            HermesIconTouchButton(HermesIcon.More, "更多对话选项", { more = true })
            DropdownMenu(
                expanded = more,
                onDismissRequest = { more = false },
                modifier = Modifier.width(menuWidth).heightIn(max = maxPanelHeight),
                containerColor = colors.surfaceContainer,
                shape = RoundedCornerShape(16.dp),
            ) {
                @Composable
                fun action(
                    label: String,
                    icon: HermesIcon,
                    open: () -> Unit,
                ) {
                    DropdownMenuItem(
                        text = { Text(label) },
                        leadingIcon = { HermesIconGlyph(icon, null) },
                        onClick = {
                            more = false
                            open()
                        },
                    )
                }
                action("历史对话", HermesIcon.Clock, onHistory)
                action("已归档", HermesIcon.Archive, onArchived)
                action("项目", HermesIcon.Workgroup, manageProjects)
                action("按项目筛选", HermesIcon.Folder) {
                    menu = true
                    if (!catalog.loading) catalog.refresh()
                }
                action("伙伴", HermesIcon.Bot, onPartners)
                MenuDivider()
                action("功能目录", HermesIcon.Menu, onDirectory)
            }
            InboxProjectMenu(
                menu,
                width,
                height,
                catalog,
                filter?.project?.key,
                dismiss = { menu = false },
                select = {
                    menu = false
                    selectProject(it)
                },
                manage = {
                    menu = false
                    manageProjects()
                },
            )
        }
    }
    val options = ConversationFilter.entries
    HermesSegmentedControl(
        options = options.map { it.label },
        selectedIndex = selected.ordinal,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 4.dp).testTag("conversation-filter"),
        onSelect = { onSelectTab(options[it]) },
        position = position,
    )
    if (selected == ConversationFilter.Recent && filter != null) {
        Row(
            Modifier.fillMaxWidth().padding(start = 18.dp, end = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                filter.project.name,
                Modifier
                    .weight(1f)
                    .clickable(role = Role.Button) { menu = true }
                    .heightIn(min = 48.dp)
                    .padding(vertical = 10.dp),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = typography.labelLarge,
            )
            HermesIconTouchButton(HermesIcon.Close, "清除项目筛选", { selectProject(null) })
        }
    }
}

@Composable
private fun MenuDivider(start: Dp = 12.dp) {
    HorizontalDivider(Modifier.padding(start = start, end = 12.dp), color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f))
}

@Composable
private fun NewAction(
    label: String,
    icon: Int,
    height: Dp,
    primary: Boolean = false,
    onClick: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = height)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(painterResource(icon), null, Modifier.size(25.dp), tint = scheme.primary)
        Text(
            label,
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
            color = if (primary) scheme.primary else scheme.onSurface,
        )
    }
}
