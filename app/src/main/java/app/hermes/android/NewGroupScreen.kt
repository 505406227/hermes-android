package app.hermes.android

import android.content.SharedPreferences
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.toggleable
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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

internal fun groupDraftOwner(
    checked: List<String>,
    capabilities: Map<String, GroupCapabilitiesSnapshot>,
    peers: List<GroupPeerChoice> = emptyList(),
): String? {
    if (checked.isEmpty() ||
        checked.size + peers.size !in 2..6 ||
        checked.distinctBy { it.lowercase() }.size != checked.size ||
        checked.any(String::isBlank)
    ) {
        return null
    }
    return checked.firstOrNull { name ->
        val host = capabilities[name]
        host != null &&
            host.seats.containsAll(checked) &&
            if (peers.isEmpty()) {
                host.canCreateGroup
            } else {
                host.supportsCreation &&
                    host.allows("groups.state") &&
                    host.allows("groups.peer.register") &&
                    host.authorityGateway != null &&
                    peers.none { it.pin.installation == host.authorityGateway }
            }
    }
}

internal data class GroupPreset(
    val title: String,
    val members: List<String>,
    val detached: Set<String> = emptySet(),
) {
    fun toJson(): JSONObject =
        JSONObject().put("title", title).put("members", JSONArray(members)).apply {
            if (detached.isNotEmpty()) put("detached", JSONArray(detached.toList()))
        }

    companion object {
        fun read(data: JSONObject): GroupPreset? {
            val title = (data.opt("title") as? String)?.trim()?.takeIf { it.length in 1..80 } ?: return null
            val records = data.optJSONArray("members") ?: return null
            if (records.length() !in 2..6) return null
            val members = List(records.length()) { records.opt(it) as? String ?: return null }
            if (members.any { !nativeProfileName.matches(it) } || members.distinctBy { it.lowercase() }.size != members.size) return null
            val unbound = data.optJSONArray("detached")
            if (data.has("detached") && unbound == null) return null
            val detached = List(unbound?.length() ?: 0) { unbound?.opt(it) as? String ?: return null }.toSet()
            if (!members.containsAll(detached)) return null
            return GroupPreset(title, members, detached)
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
    var available by mutableStateOf(original == null || parsed != null && rows.size == parsed.length())
        private set

    /** Keep the user's template text and order. A reintroduced id must be selected again. */
    fun retainProfiles(allowed: Set<String>) {
        val next = rows.map { it.copy(detached = it.detached + (it.members - allowed)) }
        if (next == rows) return
        rows = next
        if (available && !persist(next)) available = false
    }

    private fun persist(next: List<GroupPreset>) =
        runCatching {
            prefs.commitOrRestore(mapOf(key to JSONArray(next.map(GroupPreset::toJson)).toString()))
        }.getOrDefault(false)

    fun replace(
        old: GroupPreset?,
        preset: GroupPreset?,
    ): Boolean {
        if (!available || old != null && old !in rows || preset != null && GroupPreset.read(preset.toJson()) != preset) return false
        val next = listOfNotNull(preset) + rows.filter { it != old }
        if (next.distinctBy { it.title }.size != next.size) return false
        if (!persist(next)) return false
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
    peerCoordinator: GroupPeerCoordinator? = null,
) {
    var selecting by rememberSaveable { mutableStateOf(templates) }
    var category by rememberSaveable { mutableStateOf("") }
    var current by rememberSaveable { mutableStateOf<String?>(null) }
    var name by rememberSaveable { mutableStateOf("") }
    var checked by rememberSaveable { mutableStateOf(emptyList<String>()) }
    var reviewed by remember(profiles) { mutableStateOf(emptyMap<String, Long>()) }
    var removeTemplate by remember(store) { mutableStateOf<GroupPreset?>(null) }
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
    var peers by remember(peerCoordinator) { mutableStateOf(emptyList<GroupPeerChoice>()) }
    var pending by remember(peerCoordinator) { mutableStateOf<HostedGroupRoom?>(null) }
    var created by remember(peerCoordinator) { mutableStateOf<HostedGroupRoom?>(null) }
    var results by remember(peerCoordinator) { mutableStateOf(emptyMap<GroupPeerChoice, String>()) }
    val count = checked.size + peers.size
    val owner = groupDraftOwner(checked, capabilities, peers)
    val locked = busy || pending != null || created != null
    val editing = store.templates.singleOrNull { it.title == current }
    val old = checked.filter { it !in roster || reviewed[it] == null || profiles.avatarGrant(it) != reviewed[it] }
    val title = name.trim()
    val selectedStage = chosenStage

    fun choose(
        stage: WorkgroupStage?,
        preset: GroupPreset?,
    ) {
        current = preset?.title
        peers = emptyList()
        pending = null
        created = null
        results = emptyMap()
        chosenStage = stage
        checked = preset?.members.orEmpty()
        reviewed =
            checked
                .mapNotNull { id ->
                    if (id !in roster || id in preset?.detached.orEmpty()) null else profiles.avatarGrant(id)?.let { id to it }
                }.toMap()
        removeTemplate = null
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
                    val subtitle = if (item.detached.isEmpty()) "${item.members.size} 位成员" else "${item.detached.size} 位需重选"
                    ProfileSettingsRow(item.title, subtitle) { choose(null, item) }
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
    val ready = created
    if (ready != null) {
        if (ready.profile !in roster || profiles.avatarGrant(ready.profile) != reviewed[ready.profile]) {
            ProfileSettingsLayout("核对群聊", onBack) { SettingsNoticeCard("群主权限已变化。请返回对话列表后刷新。") }
            return
        }
        ProfileSettingsLayout(ready.name, onBack, backEnabled = !busy) {
            SettingsSectionHeader("群聊已创建")
            for (choice in peers) {
                val feedback = results[choice] ?: if (busy && error == null) "正在核对" else "连接待核对"
                SettingsSectionHeader(choice.label)
                Text(feedback)
                val seat = ready.members.singleOrNull { it.isRemote && it.profile == choice.profile && it.pin?.matches(choice.pin) == true }
                if (seat != null) peerCoordinator?.expires(ready, seat, choice)?.let { PeerDeadlineNotice(it) }
            }
            error?.let { SettingsNoticeCard(it, tone = HermesBadgeTone.Danger) }
            if (!busy) {
                Text("尚未发送消息。到群管理核对连接，或用本次登录的原授权撤销。重开应用或更换登录后，可能需要等待到期。")
                HermesButton(
                    text = "进入群聊",
                    onClick = {
                        if (groups.canReadRoom(ready) &&
                            profiles.directoryVerified &&
                            reviewed[ready.profile] != null &&
                            profiles.avatarGrant(ready.profile) == reviewed[ready.profile]
                        ) {
                            onStart(ready)
                        } else {
                            error = "群聊权限已变化。请返回对话列表刷新。"
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
        return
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
                enabled = !locked,
                label = { Text("群聊名称") },
                singleLine = true,
            )
        }
        SettingsSectionHeader("成员  $count / 6")
        if (!profiles.directoryVerified) Text("正在核对可用成员")
        if (profiles.directoryVerified && roster.isEmpty()) Text("请先创建一个能托管群聊的 Bot。")
        if (roster.size == 1 && count < 2) Text("还需要一位 Bot。可以从另一台服务器选择。")
        for (id in (old + roster).distinct()) {
            val selected = id in checked
            Row(
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = 56.dp)
                    .toggleable(
                        value = selected,
                        role = Role.Checkbox,
                        enabled = !locked && (selected || count < 6),
                    ) {
                        if (selected) {
                            checked = checked - id
                            reviewed = reviewed - id
                        } else {
                            val grant = profiles.avatarGrant(id)
                            if (grant == null || !profiles.directoryVerified) {
                                error = "请先刷新成员名单。"
                                return@toggleable
                            }
                            checked = checked + id
                            reviewed = reviewed + (id to grant)
                        }
                        error = null
                    }.padding(horizontal = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Checkbox(checked = selected, onCheckedChange = null)
                if (id in roster) MessageIdentity(id, profiles.avatars[id], false, 36.dp)
                Text(
                    if (id in old && id in roster) {
                        "$id 需核对身份。取消后重新选择。"
                    } else if (id in roster) {
                        profiles.summaries[id]
                            ?.label
                            ?.takeIf { it != id }
                            ?.let { "$it · $id" } ?: id
                    } else {
                        "$id 已不可用。取消选择后可替换。"
                    },
                    Modifier.weight(1f),
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = FontWeight.Medium,
                )
                if (id == owner && old.isEmpty()) {
                    Text("群主", color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.labelMedium)
                }
            }
        }
        if (selectedStage == null && peerCoordinator != null) {
            NewPeerChoices(
                peerCoordinator,
                checked.firstNotNullOfOrNull { capabilities[it]?.authorityGateway },
                peers,
                count,
                locked,
                onChange = {
                    peers = it
                    error = null
                },
                onBusy = { busy = it },
            )
        }
        if (count > 1 && old.isEmpty() && owner == null && pending == null) {
            Text(
                when {
                    checked.isEmpty() -> "请从本服务器选择一位群主。"
                    peers.isNotEmpty() -> "请检查群主能否托管所选成员，且与对端属于不同服务器。"
                    else -> "尚未找到能托管全部成员的群主。"
                },
            )
        }
        error?.let { SettingsNoticeCard(it, tone = HermesBadgeTone.Danger) }
        if (pending != null && !busy) {
            Text("建群结果待确认。只会查询本次群聊，不会重新建群或授权。也可返回对话列表刷新。")
        }
        HermesButton(
            text =
                when {
                    busy -> "正在核对成员"
                    pending != null -> "核对建群结果"
                    selectedStage != null -> "编辑工作组"
                    peers.isNotEmpty() -> "确认建群并授权"
                    else -> "进入群聊草稿"
                },
            enabled =
                !busy &&
                    (
                        pending != null ||
                            count in 2..6 &&
                            checked.isNotEmpty() &&
                            old.isEmpty() &&
                            (peers.isEmpty() || owner != null)
                    ),
            modifier = Modifier.fillMaxWidth(),
            maxLines = 2,
            onClick = {
                if (busy) return@HermesButton
                busy = true
                error = null
                val local = checked
                val grants = reviewed
                val selected = peers
                val attempt = pending
                scope.launch {
                    try {
                        if (attempt == null) {
                            for (id in local) groups.seats(id, verifyNow = true)
                        }
                        val allowed = profiles.directory?.profiles.orEmpty()
                        val fresh = local.mapNotNull { id -> groups.cachedCapabilities(id)?.let { id to it } }.toMap()
                        val host = attempt?.profile ?: groupDraftOwner(local, fresh, selected)
                        if (host == null ||
                            !profiles.directoryVerified ||
                            !allowed.containsAll(local) ||
                            local.any { id -> grants[id] == null || profiles.avatarGrant(id) != grants[id] }
                        ) {
                            error = "未能确认群主和全部成员。请核对选择。"
                        } else if (selectedStage != null) {
                            onStage(host, WorkgroupProposal("", selectedStage, "", local))
                        } else {
                            val room =
                                attempt
                                    ?: groupDraft(host, local, null, local.associateWith { profiles.summaries[it]?.label ?: it }, selected)
                            val draft =
                                attempt ?: room.copy(
                                    name = title.ifEmpty { room.name },
                                    updatedAt = System.currentTimeMillis(),
                                    authorityGateway = fresh[host]?.authorityGateway.takeIf { selected.isNotEmpty() },
                                )
                            if (selected.isEmpty()) {
                                onStart(draft)
                            } else if (attempt == null &&
                                (host != owner || fresh[host]?.authorityGateway != capabilities[host]?.authorityGateway)
                            ) {
                                error = "群主已变化。请核对后重新确认。"
                            } else {
                                checkNotNull(peerCoordinator).create(
                                    draft,
                                    selected,
                                    verifyOnly = attempt != null,
                                    onSubmitting = { pending = draft },
                                    onCreated = {
                                        created = it
                                        pending = null
                                    },
                                    onResult = { choice, result -> results = results + (choice to result) },
                                )
                            }
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        error = groupPeerNotice(failure, if (pending != null || selected.isEmpty()) "群主" else "对端")
                    } finally {
                        busy = false
                    }
                }
            },
        )
        if (selectedStage == null && peers.isEmpty() && store.available) {
            if (editing != null) {
                if (removeTemplate == editing) {
                    Text("从本机删除模板「${editing.title}」？已有群聊和消息会保留。")
                    HermesButton(
                        "确认删除模板",
                        enabled = !locked,
                        style = HermesButtonStyle.Danger,
                        onClick = {
                            removeTemplate = null
                            if (store.replace(editing, null)) {
                                current = null
                                error = null
                                selecting = true
                            } else {
                                error = "未能删除模板。请核对本机存储。"
                            }
                        },
                    )
                    HermesButton("取消", { removeTemplate = null }, enabled = !locked, style = HermesButtonStyle.Text)
                    return@ProfileSettingsLayout
                }
                HermesButton(
                    "删除模板",
                    { removeTemplate = editing },
                    enabled = !locked,
                    style = HermesButtonStyle.Text,
                    destructive = true,
                )
            }
            TextButton(
                enabled = !busy && owner != null && old.isEmpty() && title.isNotEmpty(),
                onClick = {
                    if (checked.any { reviewed[it] == null || profiles.avatarGrant(it) != reviewed[it] }) {
                        error = "成员权限已变化。请重新选择。"
                        return@TextButton
                    }
                    val saved = store.replace(editing, GroupPreset(title, checked))
                    if (saved) {
                        current = title
                        error = null
                    } else {
                        error = "模板未保存。请检查重名和本机存储。"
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
