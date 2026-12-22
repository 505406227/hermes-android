package app.hermes.android

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLDecoder
import java.util.Locale

internal const val MAX_PROMPT_HISTORY_ENTRIES = 1000
internal const val PROMPT_HISTORY_REFRESH_MS = 60_000L

private val sensitiveUrlParamNames =
    setOf(
        "accesstoken",
        "apikey",
        "auth",
        "authtoken",
        "clientsecret",
        "code",
        "hermessession",
        "idtoken",
        "jwt",
        "key",
        "passwd",
        "password",
        "privatekey",
        "refreshtoken",
        "secret",
        "secretkey",
        "securitytoken",
        "session",
        "sessiontoken",
        "sig",
        "signature",
        "ticket",
        "token",
        "usertoken",
        "wsticket",
        "xamzsecuritytoken",
        "xamzsignature",
        "xgoogsignature",
    )

private val urlUserinfoRegex = Regex("""(?:https?|wss?|ftp)://[^/\s:@"'<>]+:[^/\s@"'<>]+@""", RegexOption.IGNORE_CASE)
private val sshPasswordTargetRegex = Regex("""(?:^|\s)[^\s@]+@[^\s:@]+:(?!\d+\b|\[REDACTED\])[^\s:]+""")
private val rawUrlParamRegex = Regex("""[?#&;]([A-Za-z0-9_.~+%-]+)=([^?#&;\s"'<>]+)""")
private val bearerOrBasicRegex =
    Regex("""\b(?:Bearer|Basic)\s+(?!(?:realm|scope|error|error_description|error_uri)=)(?!\[REDACTED\])[A-Za-z0-9._~+/=-]{8,}""", RegexOption.IGNORE_CASE)
private val sensitiveHeaderRegex =
    Regex(
        """\b(?:authorization|proxy-authorization|set-cookie|cookie|x-hermes-session-token|x-api-key|x-auth-token|x-access-token|x-goog-api-key|api-key|apikey)\b\s*[:=]\s*["']?(?!\[REDACTED\])[^\s"',}\]]{4,}""",
        RegexOption.IGNORE_CASE,
    )
private val sensitiveAssignmentRegex =
    Regex(
        """["']?\b(?:hermes_dashboard_session_token|hermes-session|api_?key|access_?token|refresh_?token|id_?token|auth_?token|session_?token|ws_?ticket|client_?secret|private_?key|secret_?key|passphrase|password|passwd|token|ticket|secret)\b["']?\s*[:=]\s*["']?(?!\[REDACTED\]|(?:undefined|null|true|false)(?:$|\s|[,}\]"']))[^\s"',}\]]{3,}""",
        RegexOption.IGNORE_CASE,
    )
private val vendorTokenRegex =
    Regex(
        """(?<![A-Za-z0-9_])(?:sk-[A-Za-z0-9_-](?:\.?[A-Za-z0-9_-]){9,}|ctx7sk-[A-Za-z0-9_-]{10,}|sk_(?:live|test)_[A-Za-z0-9]{10,}|sk_[A-Za-z0-9_]{10,}|rk_live_[A-Za-z0-9]{10,}|gh[pousr]_[A-Za-z0-9]{10,}|github_pat_[A-Za-z0-9_]{10,}|xox[abprs]-[A-Za-z0-9-]{8,}|xapp-\d+-[A-Za-z0-9-]{10,}|AIza[A-Za-z0-9_-]{30,}|GOCSPX-[A-Za-z0-9_-]{8,}|ya29\.(?:[a-z]\.)?[A-Za-z0-9_-]{20,}|AKIA[A-Z0-9]{16}|hf_[A-Za-z0-9]{10,}|npm_[A-Za-z0-9]{10,}|pypi-[A-Za-z0-9_-]{10,}|pplx-[A-Za-z0-9]{10,}|xai-[A-Za-z0-9]{30,}|gsk_[A-Za-z0-9]{10,}|ntn_[A-Za-z0-9]{10,}|fw[-_][A-Za-z0-9]{30,}|r8_[A-Za-z0-9]{10,}|eyJ[A-Za-z0-9_-]{10,}(?:\.[A-Za-z0-9_=-]{4,}){1,2})""",
    )
private val pemBlockRegex = Regex("""-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----""")

private fun canonicalParamKey(raw: String): String {
    var current = raw
    repeat(2) {
        val decoded = runCatching { URLDecoder.decode(current.replace("+", " "), "UTF-8") }.getOrDefault(current)
        if (decoded == current) return@repeat
        current = decoded
    }
    return current.lowercase(Locale.ROOT).filter { it in 'a'..'z' || it in '0'..'9' }
}

/**
 * Fail-closed credential/secret detector mirroring Desktop `browser-client-log-redaction.ts::hasCredentialShape`.
 * Any prompt matching a secret shape is NEVER uploaded via `prompt.history.add` and NEVER cached.
 * Plain emails and ordinary prose stay allowed.
 */
internal fun hasCredentialShape(text: String): Boolean {
    if (text.isBlank()) return false
    return try {
        if (pemBlockRegex.containsMatchIn(text)) return true
        if (text.contains("://") && urlUserinfoRegex.containsMatchIn(text)) return true
        if (text.contains("@") && sshPasswordTargetRegex.containsMatchIn(text)) return true
        if (text.contains("=")) {
            val sensitiveParam =
                rawUrlParamRegex.findAll(text).any { match ->
                    canonicalParamKey(match.groupValues[1]) in sensitiveUrlParamNames &&
                        match.groupValues[2] != "[REDACTED]"
                }
            if (sensitiveParam) return true
        }
        if (bearerOrBasicRegex.containsMatchIn(text)) return true
        if (sensitiveHeaderRegex.containsMatchIn(text)) return true
        if (sensitiveAssignmentRegex.containsMatchIn(text)) return true
        vendorTokenRegex.containsMatchIn(text)
    } catch (_: Throwable) {
        // Fail closed: if pattern matching ever fails, treat as sensitive and never upload.
        true
    }
}

internal data class InputHistoryScope(
    val accountKey: String,
    val originKey: String,
    val profile: String,
) {
    init {
        require(accountKey.isNotBlank() && originKey.isNotBlank() && profile.isNotBlank()) { "输入历史作用域不能为空" }
    }

    private val normalizedOrigin: String get() = originKey.trim().trimEnd('/')

    val storageKey: String
        get() = "h:" + phoneTextDigest("${normalizedOrigin.length}:$normalizedOrigin\u0000${profile.length}:$profile")

    val profileTag: String
        get() = phoneTextDigest("profile:$profile")
}

internal interface InputHistoryStorage {
    fun getString(key: String): String?

    fun allKeys(): Set<String>

    fun commitFields(fields: Map<String, Any?>): Boolean
}

internal class SharedPrefsInputHistoryStorage(
    private val prefs: SharedPreferences,
) : InputHistoryStorage {
    override fun getString(key: String): String? = prefs.getString(key, null)

    override fun allKeys(): Set<String> = prefs.all.keys.toSet()

    override fun commitFields(fields: Map<String, Any?>): Boolean = prefs.commitOrRestore(fields)
}

internal class InMemoryInputHistoryStorage : InputHistoryStorage {
    private val map = linkedMapOf<String, String>()

    override fun getString(key: String): String? = map[key]

    override fun allKeys(): Set<String> = map.keys.toSet()

    override fun commitFields(fields: Map<String, Any?>): Boolean {
        for ((k, v) in fields) {
            if (v == null) map.remove(k) else map[k] = v.toString()
        }
        return true
    }
}

internal class CrossDeviceInputHistoryStore(
    private val storage: InputHistoryStorage,
) {
    constructor(context: Context, accountKey: String) : this(
        SharedPrefsInputHistoryStorage(context.applicationContext.accountPreferences("cross_device_input_history", accountKey)),
    )

    fun load(scope: InputHistoryScope): List<String> {
        val raw = storage.getString(scope.storageKey) ?: return emptyList()
        return runCatching {
            val payload = JSONObject(raw)
            if (payload.optString("profile_tag") != scope.profileTag) return emptyList()
            val array = payload.optJSONArray("entries") ?: return emptyList()
            buildList(array.length()) {
                for (index in 0 until array.length()) {
                    val text = (array.opt(index) as? String)?.trim()
                    if (!text.isNullOrEmpty() && !hasCredentialShape(text)) add(text)
                }
            }.distinct().take(MAX_PROMPT_HISTORY_ENTRIES)
        }.getOrDefault(emptyList())
    }

    fun save(
        scope: InputHistoryScope,
        entries: List<String>,
    ): Boolean {
        val safe =
            entries
                .asSequence()
                .map(String::trim)
                .filter { it.isNotEmpty() && !hasCredentialShape(it) }
                .distinct()
                .take(MAX_PROMPT_HISTORY_ENTRIES)
                .toList()
        val value =
            if (safe.isEmpty()) {
                null
            } else {
                JSONObject()
                    .put("profile_tag", scope.profileTag)
                    .put("entries", JSONArray(safe))
                    .toString()
            }
        return storage.commitFields(mapOf(scope.storageKey to value))
    }

    fun clear(scope: InputHistoryScope): Boolean = storage.commitFields(mapOf(scope.storageKey to null))

    fun retainProfiles(allowedProfiles: Set<String>): Boolean {
        val allowedTags = allowedProfiles.mapTo(hashSetOf()) { phoneTextDigest("profile:$it") }
        val removals = linkedMapOf<String, Any?>()
        for (key in storage.allKeys()) {
            if (!key.startsWith("h:")) continue
            val raw = storage.getString(key) ?: continue
            val tag = runCatching { JSONObject(raw).optString("profile_tag") }.getOrNull()
            if (tag == null || tag !in allowedTags) removals[key] = null
        }
        return if (removals.isEmpty()) true else storage.commitFields(removals)
    }
}

internal fun interface PromptHistoryRpcCaller {
    suspend fun call(
        method: String,
        params: JSONObject,
    ): JSONObject
}

internal enum class RememberPromptStatus {
    SYNCED_REMOTE,
    SAVED_LOCAL_ONLY,
    BLOCKED_CREDENTIAL,
    REFUSED_BY_SERVER,
    BLANK_IGNORED,
}

@Immutable
internal data class RememberPromptOutcome(
    val status: RememberPromptStatus,
    val cachedLocally: Boolean,
)

/**
 * Gateway RPC adapter for `prompt.history.list` and `prompt.history.add`
 * (aligned with Desktop `apps/desktop/src/app/chat/composer/prompt-history.ts`).
 */
internal class CrossDeviceInputHistoryClient(
    private val rpc: PromptHistoryRpcCaller,
) {
    suspend fun list(profile: String?): List<String> {
        val params =
            JSONObject().apply {
                val clean = profile?.trim()?.takeIf(String::isNotEmpty)
                if (clean != null) put("profile", clean)
            }
        val reply = rpc.call("prompt.history.list", params)
        val array = reply.optJSONArray("entries") ?: return emptyList()
        return buildList(array.length()) {
            for (index in 0 until array.length()) {
                val text = (array.opt(index) as? String)?.trim()
                if (!text.isNullOrEmpty() && !hasCredentialShape(text)) add(text)
            }
        }.distinct().take(MAX_PROMPT_HISTORY_ENTRIES)
    }

    /**
     * Uploads a non-secret prompt via `prompt.history.add`.
     * Refuses credential-shaped text BEFORE touching the network.
     * Returns `true` if the server remembered it, `false` if refused (`remembered == false`).
     */
    suspend fun add(
        profile: String?,
        text: String,
    ): Boolean {
        val trimmed = text.trim()
        if (trimmed.isEmpty() || hasCredentialShape(trimmed)) return false
        val params =
            JSONObject().put("text", trimmed).apply {
                val clean = profile?.trim()?.takeIf(String::isNotEmpty)
                if (clean != null) put("profile", clean)
            }
        val reply = rpc.call("prompt.history.add", params)
        return reply.opt("remembered") != false
    }
}

@Immutable
internal data class SessionHistoryBrowseCursor(
    val cursor: Int = -1,
    val draftSnapshot: String = "",
) {
    val isBrowsing: Boolean get() = cursor >= 0
}

@Immutable
internal data class HistoryStepResult(
    val text: String,
    val returnedToPresent: Boolean,
)

/**
 * Per-account/origin/bot controller for cross-device input history (`U19`):
 * - Syncs with `prompt.history.list` / `prompt.history.add` while buffering prompts sent during reads.
 * - Strictly excludes credential-shaped prompts from both local storage and remote RPCs.
 * - Supports Up/Down draft-preserving recall, multi-token search, and CLI-style ghost completion.
 */
internal class CrossDeviceInputHistoryController(
    private val scope: InputHistoryScope,
    private val store: CrossDeviceInputHistoryStore,
    private val client: CrossDeviceInputHistoryClient?,
    private val clockMs: () -> Long = System::currentTimeMillis,
) {
    var entries by mutableStateOf(store.load(scope))
        private set

    var syncedRemote by mutableStateOf(false)
        private set

    var remoteSupported by mutableStateOf(client != null)
        private set

    var loading by mutableStateOf(false)
        private set

    private var lastLoadedAtMs: Long = 0L
    private var inFlightRead: Boolean = false
    private var clearGeneration: Long = 0L
    private val sentDuringRead = mutableListOf<String>()
    private val browseCursors = linkedMapOf<String, SessionHistoryBrowseCursor>()

    suspend fun refresh(force: Boolean = false): List<String> {
        val remote = client ?: return entries
        if (inFlightRead) return entries
        if (!remoteSupported && !force) return entries
        val now = clockMs()
        if (!force && lastLoadedAtMs > 0L && now - lastLoadedAtMs < PROMPT_HISTORY_REFRESH_MS) {
            return entries
        }
        val startedClearGen = clearGeneration
        inFlightRead = true
        sentDuringRead.clear()
        loading = true
        return try {
            val fetched = remote.list(scope.profile)
            if (clearGeneration != startedClearGen) {
                return entries
            }
            val merged =
                (sentDuringRead + fetched + entries)
                    .asSequence()
                    .map(String::trim)
                    .filter { it.isNotEmpty() && !hasCredentialShape(it) }
                    .distinct()
                    .take(MAX_PROMPT_HISTORY_ENTRIES)
                    .toList()
            entries = merged
            store.save(scope, merged)
            syncedRemote = true
            remoteSupported = true
            lastLoadedAtMs = clockMs()
            merged
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: NativeGatewayRpcException) {
            if (error.code == -32601 || error.reason in setOf("method_not_found", "unknown_method")) {
                remoteSupported = false
            }
            entries
        } catch (_: Exception) {
            entries
        } finally {
            inFlightRead = false
            sentDuringRead.clear()
            loading = false
        }
    }

    suspend fun rememberSubmittedPrompt(text: String): RememberPromptOutcome {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) {
            return RememberPromptOutcome(RememberPromptStatus.BLANK_IGNORED, cachedLocally = false)
        }
        if (hasCredentialShape(trimmed)) {
            return RememberPromptOutcome(RememberPromptStatus.BLOCKED_CREDENTIAL, cachedLocally = false)
        }

        // Optimistically add locally so recall & ghost-suggest work immediately across chats.
        val updated = (listOf(trimmed) + entries).distinct().take(MAX_PROMPT_HISTORY_ENTRIES)
        entries = updated
        if (inFlightRead) {
            sentDuringRead.add(0, trimmed)
        }
        store.save(scope, updated)

        val remote = client
        if (remote == null || !remoteSupported) {
            return RememberPromptOutcome(RememberPromptStatus.SAVED_LOCAL_ONLY, cachedLocally = true)
        }
        return try {
            val kept = remote.add(scope.profile, trimmed)
            if (kept) {
                syncedRemote = true
                RememberPromptOutcome(RememberPromptStatus.SYNCED_REMOTE, cachedLocally = true)
            } else {
                // Server detector rejected it (e.g. server-side secret rule): evict locally too.
                forgetLocal(trimmed)
                RememberPromptOutcome(RememberPromptStatus.REFUSED_BY_SERVER, cachedLocally = false)
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: NativeGatewayRpcException) {
            if (error.code == -32601 || error.reason in setOf("method_not_found", "unknown_method")) {
                remoteSupported = false
                RememberPromptOutcome(RememberPromptStatus.SAVED_LOCAL_ONLY, cachedLocally = true)
            } else {
                RememberPromptOutcome(RememberPromptStatus.SAVED_LOCAL_ONLY, cachedLocally = true)
            }
        } catch (_: Exception) {
            RememberPromptOutcome(RememberPromptStatus.SAVED_LOCAL_ONLY, cachedLocally = true)
        }
    }

    fun forgetLocal(text: String) {
        val trimmed = text.trim()
        sentDuringRead.removeAll { it == trimmed }
        val next = entries.filterNot { it == trimmed }
        if (next.size != entries.size) {
            entries = next
            store.save(scope, next)
        }
    }

    fun clearLocalHistory() {
        clearGeneration++
        sentDuringRead.clear()
        browseCursors.clear()
        entries = emptyList()
        store.clear(scope)
    }

    /** Combines session-local user turns (newest first) with synced cross-device history. */
    fun mergedRing(sessionUserPromptsNewestFirst: List<String> = emptyList()): List<String> =
        (sessionUserPromptsNewestFirst + entries)
            .asSequence()
            .map(String::trim)
            .filter { it.isNotEmpty() && !hasCredentialShape(it) }
            .distinct()
            .take(MAX_PROMPT_HISTORY_ENTRIES)
            .toList()

    fun browseBackward(
        sessionKey: String,
        currentDraft: String,
        sessionUserPromptsNewestFirst: List<String> = emptyList(),
    ): String? {
        if (sessionKey.isBlank()) return null
        val ring = mergedRing(sessionUserPromptsNewestFirst)
        if (ring.isEmpty()) return null
        val state = browseCursors[sessionKey] ?: SessionHistoryBrowseCursor()
        val next =
            if (state.cursor == -1) {
                SessionHistoryBrowseCursor(cursor = 0, draftSnapshot = currentDraft)
            } else if (state.cursor < ring.lastIndex) {
                state.copy(cursor = state.cursor + 1)
            } else {
                return null
            }
        browseCursors[sessionKey] = next
        return ring[next.cursor]
    }

    fun browseForward(
        sessionKey: String,
        sessionUserPromptsNewestFirst: List<String> = emptyList(),
    ): HistoryStepResult? {
        if (sessionKey.isBlank()) return null
        val state = browseCursors[sessionKey] ?: return null
        if (state.cursor < 0) return null
        val ring = mergedRing(sessionUserPromptsNewestFirst)
        return if (state.cursor > 0 && state.cursor - 1 < ring.size) {
            val next = state.copy(cursor = state.cursor - 1)
            browseCursors[sessionKey] = next
            HistoryStepResult(ring[next.cursor], returnedToPresent = false)
        } else {
            val restored = state.draftSnapshot
            browseCursors[sessionKey] = SessionHistoryBrowseCursor()
            HistoryStepResult(restored, returnedToPresent = true)
        }
    }

    fun resetBrowse(sessionKey: String) {
        browseCursors.remove(sessionKey)
    }

    fun search(
        query: String,
        sessionUserPromptsNewestFirst: List<String> = emptyList(),
    ): List<String> {
        val ring = mergedRing(sessionUserPromptsNewestFirst)
        val tokens =
            query
                .trim()
                .lowercase(Locale.ROOT)
                .split(Regex("\\s+"))
                .filter(String::isNotEmpty)
        if (tokens.isEmpty()) return ring
        return ring.filter { candidate ->
            val lower = candidate.lowercase(Locale.ROOT)
            tokens.all { it in lower }
        }
    }

    /**
     * CLI-style ghost completion (`suggestFromHistory` in `prompt-history.ts`):
     * matches the draft's last line against every line of every entry, newest first.
     */
    fun suggestGhostCompletion(
        draft: String,
        sessionUserPromptsNewestFirst: List<String> = emptyList(),
    ): String? {
        val line = draft.substringAfterLast('\n')
        if (line.isBlank()) return null
        val ring = mergedRing(sessionUserPromptsNewestFirst)
        for (entry in ring) {
            val lines = entry.split('\n')
            for (index in lines.lastIndex downTo 0) {
                val candidate = lines[index]
                if (candidate.length > line.length && candidate.startsWith(line)) {
                    return candidate.substring(line.length)
                }
            }
        }
        return null
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun CrossDeviceInputHistorySheet(
    entries: List<String>,
    syncedRemote: Boolean,
    loading: Boolean,
    onSelectEntry: (String) -> Unit,
    onRefresh: (() -> Unit)? = null,
    onClearLocal: (() -> Unit)? = null,
    onDismiss: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var query by rememberSaveable { mutableStateOf("") }
    val filtered =
        remember(entries, query) {
            val tokens =
                query
                    .trim()
                    .lowercase(Locale.ROOT)
                    .split(Regex("\\s+"))
                    .filter(String::isNotEmpty)
            if (tokens.isEmpty()) {
                entries
            } else {
                entries.filter { item ->
                    val lower = item.lowercase(Locale.ROOT)
                    tokens.all { it in lower }
                }
            }
        }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
        containerColor = scheme.surfaceContainer,
        contentColor = scheme.onSurface,
        dragHandle = { HermesBottomSheetHandle() },
    ) {
        Column(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(horizontal = 16.dp)
                    .padding(bottom = 18.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = "跨端输入历史",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = scheme.onSurface,
                    modifier = Modifier.weight(1f),
                )
                HermesTonalBadge(
                    text = if (syncedRemote) "桌面端 / CLI 同步" else "仅本机历史",
                    tone = if (syncedRemote) HermesBadgeTone.Success else HermesBadgeTone.Neutral,
                    tabular = false,
                )
                if (onRefresh != null) {
                    HermesIconButton(
                        icon = AppIconName.Refresh,
                        contentDescription = "刷新输入历史",
                        compact = true,
                        enabled = !loading,
                        onClick = onRefresh,
                    )
                }
            }

            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                placeholder = { Text("搜索历史提问，点按回填输入框") },
                singleLine = true,
                leadingIcon = { AppIcon(AppIconName.Search, size = 18.dp, tint = scheme.onSurfaceVariant) },
                trailingIcon =
                    if (query.isNotEmpty()) {
                        {
                            HermesIconButton(
                                icon = AppIconName.Close,
                                contentDescription = "清空搜索",
                                compact = true,
                                onClick = { query = "" },
                            )
                        }
                    } else {
                        null
                    },
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier.fillMaxWidth().testTag("input-history-search"),
            )

            Text(
                text = "含密钥、口令或令牌形状的输入会自动排除，绝不上传或缓存。",
                style = MaterialTheme.typography.bodySmall,
                color = scheme.onSurfaceVariant,
            )

            if (filtered.isEmpty()) {
                SettingsNoticeCard(
                    text = if (entries.isEmpty()) "暂无可回填的输入历史" else "没有匹配「$query」的历史记录",
                    tone = HermesBadgeTone.Neutral,
                )
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxWidth().heightIn(max = 360.dp),
                    contentPadding = PaddingValues(vertical = 2.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    items(filtered, key = { item -> item }) { item ->
                        Column(
                            modifier =
                                Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(14.dp))
                                    .clickable(role = Role.Button) {
                                        onSelectEntry(item)
                                        onDismiss()
                                    }.padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Text(
                                text = item,
                                style = MaterialTheme.typography.bodyMedium,
                                color = scheme.onSurface,
                                maxLines = 3,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        HorizontalDivider(color = scheme.outlineVariant.copy(alpha = 0.35f))
                    }
                }
            }

            if (onClearLocal != null && entries.isNotEmpty()) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                ) {
                    TextButton(onClick = onClearLocal) {
                        Text("清除本机缓存")
                    }
                }
            }
        }
    }
}
