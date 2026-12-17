package app.hermes.android

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive

internal class MessageSearchActions(
    val conversation: (MessageFeedRow) -> Unit,
    val bot: (String) -> Unit,
    val attachment: (SafeLibraryArtifact) -> Unit,
    val scheduled: (String, String) -> Unit,
    val local: (LocalSessionSearchHit) -> Unit,
    val remote: (RemoteSessionSearchHit) -> Unit,
    val query: suspend (String, String) -> Result<List<RemoteSessionSearchHit>>,
    val canListSessions: (String?) -> Boolean,
    val denied: (String?, String?) -> Boolean,
)

private data class HomeSearchHit(
    val id: String,
    val title: String,
    val summary: String,
    val open: () -> Unit,
)

private fun highlighted(
    text: String,
    term: String,
    accent: Color,
) = buildAnnotatedString {
    var position = 0
    while (term.isNotEmpty()) {
        val start = text.indexOf(term, position, ignoreCase = true)
        if (start < 0) break
        append(text.substring(position, start))
        position = start + term.length
        withStyle(SpanStyle(color = accent, fontWeight = FontWeight.Bold)) { append(text.substring(start, position)) }
    }
    append(text.substring(position))
}

@Composable
internal fun MessageSearchScreen(
    profiles: BotProfileStore,
    rows: List<MessageFeedRow>,
    local: LocalSessionSearchSource,
    artifacts: List<SafeLibraryArtifact>,
    workspaces: WorkspaceReadStores,
    actions: MessageSearchActions,
    onBack: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    var text by rememberSaveable { mutableStateOf("") }
    val term = text.trim()
    var category by rememberSaveable { mutableStateOf<String?>(null) }
    var attempt by remember { mutableIntStateOf(0) }
    val roster =
        profiles.directory
            ?.profiles
            .orEmpty()
            .takeUnless { profiles.directoryDenied }
            .orEmpty()
    val accessible = roster.filter(actions.canListSessions)
    val verified = accessible.takeIf { profiles.directoryVerified }.orEmpty()
    val revision by local.revision.collectAsState()
    var cached by remember(local, roster, term) { mutableStateOf(emptyList<LocalSessionSearchHit>()) }
    var matches by remember(verified, term) { mutableStateOf(emptyList<RemoteSessionSearchHit>()) }
    var failed by remember(verified, term) { mutableIntStateOf(0) }
    var localError by remember(local, term) { mutableStateOf(false) }
    var loading by remember(verified, term) { mutableStateOf(term.isNotBlank() && verified.isNotEmpty()) }
    val indexPosition = rememberLazyListState()
    val expandedPosition = rememberLazyListState()

    LaunchedEffect(term, roster, revision, attempt) {
        if (term.isEmpty()) return@LaunchedEffect
        delay(150)
        try {
            val results = local.search(term)
            coroutineContext.ensureActive()
            cached = results
            localError = false
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            localError = true
        }
    }
    LaunchedEffect(term, verified, attempt) {
        if (term.isEmpty() || verified.isEmpty()) return@LaunchedEffect
        loading = true
        failed = 0
        delay(320)
        val all = mutableListOf<RemoteSessionSearchHit>()
        for (profile in verified) {
            val response = actions.query(term, profile)
            coroutineContext.ensureActive()
            if (response.isFailure) {
                failed++
            } else {
                all += response.getOrThrow().filter { it.profile == profile && isVerifiedDirectSource(it.source) }
                matches = all.toList()
            }
        }
        loading = false
    }

    fun back() {
        if (category != null) category = null else onBack()
    }
    BackHandler(enabled = LocalPaneBackEnabled.current) { back() }
    val jobs =
        roster.flatMap { profile ->
            key(profile) {
                val cache = workspaces.forProfile(profile)
                val update by cache.accessRevision.collectAsState()
                remember(cache, update) {
                    cache
                        .cachedJobs()
                        .orEmpty()
                        .filter { (it.profile == null || it.profile == profile) && !cache.cannotReadJob(it.id) }
                        .map { profile to it }
                }
            }
        }
    val sections = linkedMapOf<String, MutableList<HomeSearchHit>>()

    fun add(
        label: String,
        id: String,
        title: String,
        description: String,
        open: () -> Unit,
    ) {
        val hits = sections.getOrPut(label) { mutableListOf() }
        if (hits.none { it.id == id }) hits.add(HomeSearchHit(id, title, description, open))
    }
    if (term.isNotEmpty()) {
        val known = mutableSetOf<String>()
        for (row in rows) {
            if (row.profile !in roster || !row.item.title.contains(term, true)) continue
            val group = row.room != null
            val section = if (group) "群聊" else "会话"
            if (!group) known.addAll(row.item.sessionIds)
            add(section, row.key, row.item.title, row.profile.orEmpty()) { actions.conversation(row) }
        }
        for (hit in cached) {
            val entry = hit.entry
            val profile = entry.sessionId.sessionProfile() ?: continue
            if (profile !in accessible ||
                !isVerifiedDirectSource(entry.source) ||
                entry.allKnownKeys().any { actions.denied(profile, it.rawSessionId()) }
            ) {
                continue
            }
            if (hit.messageId != null) {
                add("消息", "${entry.storedSessionId}:${hit.messageId}", hit.snippet ?: entry.title, "$profile · ${entry.title}") {
                    actions.local(hit)
                }
            } else if (entry.sessionId !in known) {
                known.addAll(entry.allKnownKeys())
                add("会话", entry.lineageRootId, entry.title, profile) { actions.local(hit) }
            }
        }
        for (hit in matches) {
            if (hit.profile !in verified ||
                actions.denied(hit.profile, hit.sessionId) ||
                actions.denied(hit.profile, hit.lineageRootId)
            ) {
                continue
            }
            val id = profileSessionKey(hit.profile, hit.sessionId)
            val root = profileSessionKey(hit.profile, hit.lineageRootId)
            if (id !in known && root !in known) {
                add("会话", root, hit.title, listOf(hit.profile, hit.snippet).filter(String::isNotBlank).joinToString(" · ")) {
                    actions.remote(hit)
                }
            }
        }
        for (profile in roster) {
            val label = profiles.summaries[profile]?.label ?: profile
            if (profile.contains(term, true) || label.contains(term, true)) add("Bot", profile, label, profile) { actions.bot(profile) }
        }
        for (item in artifacts.mapNotNull(::sanitizeLibraryArtifactForDisplay)) {
            if (item.profile !in roster || actions.denied(item.profile, item.sessionId)) continue
            if (item.title.contains(term, true) || item.subtitle.contains(term, true)) {
                add("产物", item.id, item.title, "${item.profile} · ${item.sessionTitle}") { actions.attachment(item) }
            }
        }
        for ((profile, job) in jobs) {
            if (job.name.contains(term, true)) {
                add("定时任务", "$profile:${job.id}", job.name, profile) { actions.scheduled(profile, job.id) }
            }
        }
    }
    val incomplete = !profiles.directoryVerified || accessible.size != roster.size || failed > 0 || localError
    LaunchedEffect(term) {
        if (text.isNotEmpty() && term.isEmpty()) indexPosition.scrollToItem(0)
    }
    Column(Modifier.fillMaxSize()) {
        HermesPageTopBar(category ?: "搜索", ::back)
        OutlinedTextField(
            value = text,
            onValueChange = {
                text = it
                category = null
            },
            label = { Text("搜索会话、消息或 Bot") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
        )
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp),
            state = if (category == null) indexPosition else expandedPosition,
        ) {
            if (term.isNotEmpty() && sections.isEmpty()) {
                item {
                    Row(Modifier.padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        if (loading) {
                            ResponseWaitingDots(LocalPalette.current, "搜索消息")
                        } else {
                            val status = when {
                                profiles.directoryDenied -> "没有查看权限"
                                incomplete && verified.isNotEmpty() -> "暂时无法搜索"
                                verified.isEmpty() -> "本机没有匹配的记录"
                                else -> "没有匹配的记录"
                            }
                            Text(status, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                            if (incomplete && verified.isNotEmpty() && !profiles.directoryDenied) {
                                TextButton(onClick = { attempt++ }) { Text("重试") }
                            }
                        }
                    }
                }
            }
            for (label in listOf("会话", "消息", "Bot", "群聊", "产物", "定时任务")) {
                val hits = sections[label].orEmpty()
                if (hits.isEmpty() || category != null && label != category) continue
                if (category == null) {
                    item(key = "section-$label") {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            SettingsSectionHeader(label, Modifier.weight(1f))
                            if (hits.size > 3) TextButton(onClick = { category = label }) { Text("更多") }
                        }
                    }
                }
                items(if (category == null) hits.take(3) else hits, key = { "$label:${it.id}" }) { hit ->
                    Column(
                        Modifier.fillMaxWidth().clickable(onClick = hit.open).padding(horizontal = 8.dp, vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(highlighted(hit.title, term, colors.primary), maxLines = 2, overflow = TextOverflow.Ellipsis)
                        Text(
                            highlighted(hit.summary, term, colors.primary),
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}
