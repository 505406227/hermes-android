package app.hermes.android

import android.content.SharedPreferences
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.edit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

internal fun groupDraftOwner(
    checked: List<String>,
    capabilities: Map<String, GroupCapabilitiesSnapshot>,
): String? {
    if (checked.size !in 2..6 || checked.distinctBy { it.lowercase() }.size != checked.size || checked.any(String::isBlank)) return null
    return checked.firstOrNull { name ->
        val host = capabilities[name]
        host != null && host.canCreateGroup && host.seats.containsAll(checked)
    }
}

internal data class GroupPreset(
    val title: String,
    val members: List<String>,
) {
    fun toJson(): JSONObject = JSONObject().put("title", title).put("members", JSONArray(members))

    companion object {
        fun read(data: JSONObject): GroupPreset? {
            val title = (data.opt("title") as? String)?.trim()?.takeIf { it.length in 1..80 } ?: return null
            val records = data.optJSONArray("members") ?: return null
            if (records.length() !in 2..6) return null
            val members = List(records.length()) { records.opt(it) as? String ?: return null }
            if (members.any { !nativeProfileName.matches(it) } || members.distinctBy { it.lowercase() }.size != members.size) return null
            return GroupPreset(title, members)
        }
    }
}

internal class GroupPresets(
    private val prefs: SharedPreferences,
    owner: String,
) {
    private val key = botPreferencePrefix(owner) + "groupPresets"
    private val original = prefs.getString(key, null)
    private val parsed = original?.let { runCatching { JSONArray(it) }.getOrNull() }
    private var rows by mutableStateOf(
        parsed
            ?.let { records ->
                List(records.length()) { i -> records.optJSONObject(i)?.let(GroupPreset::read) }.filterNotNull()
            }.orEmpty(),
    )
    val templates: List<GroupPreset> get() = rows
    val available = original == null || parsed != null && rows.size == parsed.length()

    fun replace(
        old: GroupPreset?,
        preset: GroupPreset?,
    ): Boolean {
        if (!available || old != null && old !in rows || preset != null && GroupPreset.read(preset.toJson()) != preset) return false
        val next = listOfNotNull(preset) + rows.filter { it != old }
        if (next.distinctBy { it.title }.size != next.size) return false
        val data = JSONArray(next.map(GroupPreset::toJson))
        prefs.edit { putString(key, data.toString()) }
        rows = next
        return true
    }
}

@Composable
internal fun NewGroupScreen(
    templates: Boolean,
    store: GroupPresets,
    groups: HostedGroups,
    profiles: BotProfileStore,
    onStart: (HostedGroupRoom) -> Unit,
    onStage: (String, WorkgroupProposal) -> Unit,
    onBack: () -> Unit,
) {
    var selecting by rememberSaveable { mutableStateOf(templates) }
    var category by rememberSaveable { mutableStateOf("") }
    var current by rememberSaveable { mutableStateOf<String?>(null) }
    var name by rememberSaveable { mutableStateOf("") }
    var checked by rememberSaveable { mutableStateOf(emptyList<String>()) }
    var chosenStage by rememberSaveable { mutableStateOf<WorkgroupStage?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val roster =
        profiles.directory
            ?.profiles
            .orEmpty()
            .takeIf { profiles.directoryVerified }
            .orEmpty()
    val capabilities = roster.mapNotNull { id -> groups.cachedCapabilities(id)?.let { id to it } }.toMap()
    val owner = groupDraftOwner(checked, capabilities)
    val editing = store.templates.singleOrNull { it.title == current }
    val old = checked.filterNot { it in roster }
    val title = name.trim()
    val selectedStage = chosenStage

    fun choose(
        stage: WorkgroupStage?,
        preset: GroupPreset?,
    ) {
        current = preset?.title
        chosenStage = stage
        checked = preset?.members.orEmpty()
        name = current.orEmpty()
        error = null
        selecting = false
    }
    if (selecting) {
        ProfileSettingsLayout("从模板创建", onBack) {
            if (!store.available) Text("本机模板未能完整读取，原记录已保留。")
            if (store.templates.isNotEmpty()) {
                SettingsSectionHeader("我的模板")
                store.templates.forEach { item ->
                    ProfileSettingsRow(item.title, "${item.members.size} 位成员") { choose(null, item) }
                }
            }
            val categories =
                listOf(
                    "产品研发" to WorkgroupStage.entries.dropWhile { it != WorkgroupStage.REQUIREMENTS },
                    "投资研究" to WorkgroupStage.entries.takeWhile { it != WorkgroupStage.REQUIREMENTS },
                )
            for ((label, stages) in categories) {
                ProfileSettingsRow(label, "${stages.size} 个阶段") { category = if (label == category) "" else label }
                if (category == label) {
                    for (stage in stages) {
                        ProfileSettingsRow(stage.label) { choose(stage, null) }
                    }
                }
            }
        }
        return
    }
    LaunchedEffect(checked, roster) {
        for (id in checked) {
            if (id !in roster || groups.cachedCapabilities(id) != null) continue
            try {
                groups.seats(id)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                error = "有成员的托管能力尚未核实"
            }
        }
    }
    ProfileSettingsLayout(
        selectedStage?.label ?: "创建群聊",
        onBack = { if (templates) selecting = true else onBack() },
        backEnabled = !busy,
    ) {
        if (selectedStage == null) {
            OutlinedTextField(
                value = name,
                onValueChange = { if (it.length <= 80) name = it },
                modifier = Modifier.fillMaxWidth(),
                enabled = !busy,
                label = { Text("群聊名称") },
                singleLine = true,
            )
        }
        SettingsSectionHeader("成员  ${checked.size} / 6")
        if (roster.size < 2) Text(if (profiles.directoryVerified) "至少需要两个可用的 Bot" else "正在核对可用成员")
        for (id in old + roster) {
            val selected = id in checked
            Row(
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = 56.dp)
                    .toggleable(
                        value = selected,
                        role = Role.Checkbox,
                        enabled = !busy && (selected || checked.size < 6),
                    ) {
                        checked = if (selected) checked - id else checked + id
                        error = null
                    }.padding(horizontal = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Checkbox(checked = selected, onCheckedChange = null)
                if (id in roster) MessageIdentity(id, profiles.avatars[id], false, 36.dp)
                Text(
                    if (id in roster) profiles.summaries[id]?.label ?: id else "原成员不可用，取消勾选后可替换",
                    Modifier.weight(1f),
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = FontWeight.Medium,
                )
                if (id == owner && old.isEmpty()) {
                    Text("群主", color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.labelMedium)
                }
            }
        }
        if (checked.size > 1 && old.isEmpty() && owner == null) Text("尚未找到能托管全部已选成员的群主")
        error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        Button(
            enabled = checked.size in 2..6 && old.isEmpty() && !busy,
            modifier = Modifier.fillMaxWidth(),
            onClick = {
                busy = true
                error = null
                scope.launch {
                    try {
                        for (id in checked) groups.seats(id, verifyNow = true)
                        val allowed = profiles.directory?.profiles.orEmpty()
                        val fresh = checked.mapNotNull { id -> groups.cachedCapabilities(id)?.let { id to it } }.toMap()
                        val host = groupDraftOwner(checked, fresh)
                        if (host == null || !profiles.directoryVerified || !allowed.containsAll(checked)) {
                            error = "未能确认有效群主和全部成员，请核对选择"
                        } else if (selectedStage != null) {
                            onStage(host, WorkgroupProposal("", selectedStage, "", checked, workgroupStageRoles(selectedStage)))
                        } else {
                            val room = groupDraft(host, checked, null, checked.associateWith { profiles.summaries[it]?.label ?: it })
                            onStart(room.copy(name = title.ifEmpty { room.name }, updatedAt = System.currentTimeMillis()))
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        error = "无法核实所有成员，选择仍保留，请重试"
                    } finally {
                        busy = false
                    }
                }
            },
        ) {
            Text(
                if (busy) {
                    "正在核对成员"
                } else if (selectedStage != null) {
                    "编辑工作组"
                } else {
                    "进入群聊草稿"
                },
            )
        }
        if (selectedStage == null && store.available) {
            TextButton(
                enabled = !busy && owner != null && old.isEmpty() && title.isNotEmpty(),
                onClick = {
                    val saved = store.replace(editing, GroupPreset(title, checked))
                    if (saved) {
                        current = title
                        error = null
                    } else {
                        error = "模板未保存，请检查名称是否已被使用"
                    }
                },
            ) {
                Text(
                    when {
                        editing == GroupPreset(title, checked) -> "模板已保存"
                        editing == null -> "保存为模板"
                        else -> "更新模板"
                    },
                )
            }
        }
    }
}
