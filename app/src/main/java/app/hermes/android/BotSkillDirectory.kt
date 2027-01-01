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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.hermes.android.designsystem.hermesChevron
import app.hermes.android.designsystem.tabular

@Composable
private fun SkillSearch(
    field: TextFieldState,
    edits: KeyboardEditWitness,
) {
    val scheme = MaterialTheme.colorScheme
    val typography = MaterialTheme.typography
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .clip(CircleShape)
                .background(scheme.surfaceContainerHighest)
                .padding(start = 14.dp, end = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            painter = painterResource(R.drawable.ic_session_search),
            contentDescription = null,
            modifier = Modifier.size(18.dp),
            tint = scheme.onSurfaceVariant,
        )
        Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
            if (field.text.isEmpty()) {
                Text(
                    "搜索技能名称、分类或说明",
                    color = scheme.onSurfaceVariant,
                    style = typography.bodyMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            BasicTextField(
                state = field,
                inputTransformation = edits,
                lineLimits = TextFieldLineLimits.SingleLine,
                textStyle = typography.bodyMedium.copy(color = scheme.onSurface),
                cursorBrush = SolidColor(scheme.primary),
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .keepKeyboardOrder(edits)
                        .testTag("skill-search")
                        .semantics { contentDescription = "搜索技能" },
            )
        }
        if (field.text.isNotEmpty()) {
            HermesIconButton(AppIconName.Close, "清空搜索", compact = true, onClick = {
                edits.invalidate()
                field.clearText()
            })
        }
    }
}

@Composable
private fun SkillCategories(
    groups: List<SkillGroup>,
    active: SkillGroup?,
    total: Int,
    onChoose: (String?) -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    val focus = LocalFocusManager.current
    Box {
        FilledTonalButton(
            modifier = Modifier.testTag("skill-categories"),
            onClick = {
                focus.clearFocus()
                open = true
            },
        ) {
            Text(active?.label ?: "全部分类", Modifier.weight(1f, fill = false), maxLines = 1, overflow = TextOverflow.Ellipsis)
            AppIcon(AppIconName.ChevronDown, size = 16.dp, modifier = Modifier.hermesChevron(open = open, openDegrees = 180f))
        }
        DropdownMenu(
            expanded = open,
            onDismissRequest = { open = false },
            modifier = Modifier.widthIn(min = 208.dp, max = 300.dp).heightIn(max = 332.dp),
        ) {
            @Composable
            fun option(
                key: String?,
                label: String,
                count: Int,
            ) {
                val selected = active?.key == key
                DropdownMenuItem(
                    text = {
                        Text(
                            label,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                        )
                    },
                    trailingIcon = {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text(count.toString(), style = MaterialTheme.typography.bodyMedium.tabular())
                            Box(Modifier.size(18.dp)) {
                                if (selected) AppIcon(AppIconName.Check, size = 18.dp, tint = MaterialTheme.colorScheme.primary)
                            }
                        }
                    },
                    onClick = {
                        onChoose(key)
                        open = false
                    },
                )
            }
            option(null, "全部分类", total)
            groups.forEach { option(it.key, it.label, it.count) }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun SkillRow(
    item: SkillCapabilityItem,
    index: Int,
    count: Int,
    category: String?,
    remove: (() -> Unit)?,
) {
    val scheme = MaterialTheme.colorScheme
    val typography = MaterialTheme.typography
    Column(
        Modifier
            .fillMaxWidth()
            .hermesSegmentedCard(index = index, count = count)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(item.name, Modifier.weight(1f), color = scheme.onSurface, style = typography.titleSmallEmphasized)
            if (remove != null) {
                HermesIconButton(AppIconName.Trash, "移除${item.name}", onClick = remove, compact = true)
            } else {
                HermesTonalBadge(
                    text = if (item.enabled) "已启用" else "已停用",
                    tone = if (item.enabled) HermesBadgeTone.Success else HermesBadgeTone.Neutral,
                    tabular = false,
                )
            }
        }
        if (item.description.isNotBlank()) {
            Text(
                item.description,
                color = scheme.onSurfaceVariant,
                style = typography.bodyMedium,
                maxLines = 4,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (category != null) {
            Text(category, color = scheme.onSurfaceVariant, style = typography.labelSmall)
        }
    }
}

/** A newly installed skill should not push the first visible row out of place. */
internal fun skillRowKeys(items: List<SkillCapabilityItem>): List<String> {
    val occurrences = mutableMapOf<String, Int>()
    return items.map { item ->
        val key = "${item.category.length}:${item.category}${item.name}"
        val occurrence = occurrences[key] ?: 0
        occurrences[key] = occurrence + 1
        "$occurrence:$key"
    }
}

@Composable
internal fun SkillDirectory(
    profile: String,
    skills: List<SkillCapabilityItem>,
    local: PhoneSkillActions? = null,
) {
    key(profile) {
        val search = rememberTextFieldState()
        val searchEdits = remember(search) { KeyboardEditWitness(search) }
        val query = search.text.toString()
        var selected by rememberSaveable { mutableStateOf<String?>(null) }
        val groups = remember(skills) { skillGroups(skills) }
        val byKey = remember(groups) { groups.associateBy { it.key } }
        val current = selected?.let(byKey::get)?.takeIf { groups.size > 1 }
        LaunchedEffect(current, selected) {
            if (current == null) selected = null
        }
        val filtered = remember(skills, query, current) { filterSkillsLocally(skills, query, current?.key) }
        val enabled = remember(skills) { skills.count { it.enabled } }
        val color = MaterialTheme.colorScheme.onSurfaceVariant

        SkillSearch(search, searchEdits)
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(Modifier.weight(1f)) {
                if (groups.size > 1) {
                    SkillCategories(groups, current, skills.size) { selected = it }
                }
            }
            Text("已启用 $enabled / ${skills.size}", color = color, style = MaterialTheme.typography.labelLarge.tabular())
        }

        @Composable
        fun item(
            index: Int,
            skill: SkillCapabilityItem,
        ) {
            val label = if (current == null) byKey[skill.category.trim()]?.label else null
            val owned = local?.ownerOf(skill)
            val remove: (() -> Unit)? = if (owned != null && local != null) ({ local.remove(owned) }) else null
            SkillRow(skill, index, filtered.size, label, remove)
        }

        if (filtered.isEmpty()) {
            LazyColumn(Modifier.fillMaxSize()) {
                item {
                    Text("没有匹配的技能", color = color)
                    HermesButton("清除筛选", onClick = {
                        searchEdits.invalidate()
                        search.clearText()
                        selected = null
                    }, style = HermesButtonStyle.Text)
                }
            }
        } else {
            key(current?.key, query) {
                val scroll = rememberLazyListState()
                val keys = remember(filtered) { skillRowKeys(filtered) }
                LazyColumn(
                    state = scroll,
                    modifier = Modifier.fillMaxSize().testTag("skill-results"),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    itemsIndexed(filtered, key = { index, _ -> keys[index] }) { index, skill -> item(index, skill) }
                }
            }
        }
    }
}
