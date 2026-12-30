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
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLDecoder
import java.util.Locale

internal const val MAX_PROMPT_HISTORY_ENTRIES = 1000
internal const val PROMPT_HISTORY_MAX_CHARS = 2_000

internal fun eligibleHistoryText(value: String): Boolean =
    value.isNotBlank() && value.codePointCount(0, value.length) <= PROMPT_HISTORY_MAX_CHARS && !hasCredentialShape(value)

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
    Regex(
        """\b(?:Bearer|Basic)\s+(?!(?:realm|scope|error|error_description|error_uri)=)(?!\[REDACTED\])[A-Za-z0-9._~+/=-]{8,}""",
        RegexOption.IGNORE_CASE,
    )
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

/**
 * A rollback in SharedPreferences cannot restore the independent permission to use a row.
 * History and preferences have separate receipts. Stopping sync must not erase local history.
 */
internal class InputHistoryPermissions(
    private val verify: (String, String) -> Boolean,
    private val issue: (String, String) -> Boolean,
    private val remove: (String) -> Boolean,
) {
    private val denied = mutableSetOf<String>()

    @Synchronized
    fun matches(
        key: String,
        value: String,
    ) = key !in denied && verify(key, value)

    @Synchronized
    fun grant(
        key: String,
        value: String,
    ): Boolean {
        if (!issue(key, value)) return false
        denied.remove(key)
        return true
    }

    @Synchronized
    fun revoke(key: String): Boolean {
        denied.add(key)
        val removed = remove(key)
        if (removed) denied.remove(key)
        return removed
    }

    companion object {
        // Keep even a failed unlink fenced across new history owners in this process.
        private val perFile = java.util.WeakHashMap<SharedPreferences, InputHistoryPermissions>()

        fun forAccount(
            prefs: SharedPreferences,
            receipts: DeliveryEvidence,
        ): InputHistoryPermissions =
            synchronized(perFile) {
                perFile.getOrPut(prefs) { InputHistoryPermissions(receipts::matches, receipts::grant, receipts::revoke) }
            }
    }
}

internal interface InputHistoryStorage {
    val permissions: InputHistoryPermissions

    fun getString(key: String): String?

    fun allKeys(): Set<String>

    fun commitFields(fields: Map<String, Any?>): Boolean
}

internal class SharedPrefsInputHistoryStorage(
    private val prefs: SharedPreferences,
    receipts: DeliveryEvidence,
) : InputHistoryStorage {
    override val permissions = InputHistoryPermissions.forAccount(prefs, receipts)

    override fun getString(key: String): String? = prefs.getString(key, null)

    override fun allKeys(): Set<String> = prefs.all.keys.toSet()

    override fun commitFields(fields: Map<String, Any?>): Boolean = prefs.commitOrRestore(fields)
}

internal class InMemoryInputHistoryStorage : InputHistoryStorage {
    private val map = linkedMapOf<String, String>()
    private val proofs = mutableMapOf<String, String>()
    override val permissions =
        InputHistoryPermissions(
            { key, value -> proofs[key] == value },
            { key, value ->
                proofs[key] = value
                true
            },
            { key ->
                proofs.remove(key)
                true
            },
        )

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
        SharedPrefsInputHistoryStorage(
            context.applicationContext.accountPreferences("cross_device_input_history", accountKey),
            DeliveryEvidence(context.applicationContext, accountKey, "input-history"),
        ),
    )

    private val permissions = storage.permissions

    @Volatile
    private var legacyImportChecked = false

    // Defer the one-time legacy-import DeliveryEvidence check and fsync off init/frame 0.
    private fun ensureLegacyImported() {
        if (legacyImportChecked) return
        // Official builds predating optional reuse had local entries only. Preserve each
        // original profile's rows once. Never create a sync permission from this import.
        synchronized(permissions) {
            if (legacyImportChecked) return
            if (permissions.matches("legacy-import", "1")) {
                legacyImportChecked = true
                return
            }
            val originals =
                storage.allKeys().filter { it.startsWith("h:") }.mapNotNull { key ->
                    val json =
                        runCatching { JSONObject(storage.getString(key) ?: return@mapNotNull null) }.getOrNull()
                            ?: return@mapNotNull null
                    if (json.has("bound") || json.optJSONArray("entries") == null) return@mapNotNull null
                    val tag = (json.opt("profile_tag") as? String)?.takeIf(String::isNotBlank) ?: return@mapNotNull null
                    key to tag
                }
            if (originals.all { (key, tag) -> permissions.grant(key, tag) } &&
                permissions.grant("legacy-import", "1")
            ) {
                legacyImportChecked = true
            }
        }
    }

    private fun optionKey(scope: InputHistoryScope) = "history-options:" + scope.storageKey

    fun locked(scope: InputHistoryScope): Boolean {
        ensureLegacyImported()
        return storage.getString(scope.storageKey) != null && !permissions.matches(scope.storageKey, scope.profileTag)
    }

    fun optionsUnverified(scope: InputHistoryScope): Boolean {
        ensureLegacyImported()
        val key = optionKey(scope)
        val raw = storage.getString(key) ?: return false
        return !permissions.matches(key, raw)
    }

    fun load(scope: InputHistoryScope): List<String> {
        ensureLegacyImported()
        val raw = storage.getString(scope.storageKey) ?: return emptyList()
        if (!permissions.matches(scope.storageKey, scope.profileTag)) return emptyList()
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
                    .put("bound", true)
                    .put("entries", JSONArray(safe))
                    .toString()
            }
        return synchronized(permissions) {
            ensureLegacyImported()
            if (locked(scope)) return false
            if (value == null) return clear(scope)
            if (!permissions.grant(scope.storageKey, scope.profileTag)) return false
            storage.commitFields(mapOf(scope.storageKey to value))
        }
    }

    fun clear(scope: InputHistoryScope): Boolean =
        synchronized(permissions) {
            ensureLegacyImported()
            if (!storage.commitFields(mapOf(scope.storageKey to null))) return false
            permissions.revoke(scope.storageKey)
            true
        }

    fun options(scope: InputHistoryScope): ComposerHistoryOptions {
        ensureLegacyImported()
        val key = optionKey(scope)
        val raw = storage.getString(key) ?: return ComposerHistoryOptions()
        if (locked(scope) || !permissions.matches(key, raw)) return ComposerHistoryOptions()
        return runCatching {
            val payload = JSONObject(raw)
            check(payload.opt("profile_tag") == scope.profileTag)
            val local = payload.opt("local") == true
            ComposerHistoryOptions(local, local && payload.opt("share") == true, payload.opt("suggest") == true)
        }.getOrDefault(ComposerHistoryOptions())
    }

    fun setOptions(
        scope: InputHistoryScope,
        value: ComposerHistoryOptions,
    ): Boolean {
        val payload =
            JSONObject()
                .put("profile_tag", scope.profileTag)
                .put("local", value.local)
                .put("share", value.local && value.share)
                .put("suggest", value.suggest)
        return synchronized(permissions) {
            ensureLegacyImported()
            if (locked(scope)) return false
            val key = optionKey(scope)
            val raw = payload.toString()
            // Losing access to a previous preference is intentional even if XML rolls back.
            permissions.revoke(key)
            if (!storage.commitFields(mapOf(key to raw))) return false
            permissions.grant(key, raw)
        }
    }

    fun resetLocked(scope: InputHistoryScope): Boolean =
        synchronized(permissions) {
            ensureLegacyImported()
            locked(scope) && discard(setOf(scope.storageKey))
        }

    private fun discard(keys: Set<String>): Boolean {
        if (keys.isEmpty()) return true
        val removals = linkedMapOf<String, Any?>()
        for (key in keys) {
            permissions.revoke("history-options:" + key)
            permissions.revoke(key)
            removals[key] = null
            removals["history-options:" + key] = null
        }
        return storage.commitFields(removals)
    }

    fun retainProfiles(allowedProfiles: Set<String>): Boolean =
        synchronized(permissions) {
            ensureLegacyImported()
            val allowedTags = allowedProfiles.mapTo(hashSetOf()) { phoneTextDigest("profile:$it") }
            val revoked = mutableSetOf<String>()
            for (key in storage.allKeys()) {
                if (!key.startsWith("h:") && !key.startsWith("history-options:h:")) continue
                val raw = storage.getString(key) ?: continue
                val tag = runCatching { JSONObject(raw).optString("profile_tag") }.getOrNull()
                if (tag == null || tag !in allowedTags) revoked.add(key.removePrefix("history-options:"))
            }
            discard(revoked)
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
    TOO_LONG,
    NOT_SAVED,
}

@Immutable
internal data class RememberPromptOutcome(
    val status: RememberPromptStatus,
    val cachedLocally: Boolean,
)

internal class UnconfirmedHistoryReceipt(
    val contextChanged: Boolean = false,
) : Exception()

/** v1.0.8 lists only entries and returns ok/remembered for writes. Optional
 * identity and result echoes, when present, must agree at both envelope levels. */
private fun JSONObject.matchesHistoryScope(
    profile: String?,
    writing: Boolean,
): Boolean {
    if (!actionSignalsAgree()) return false
    val target = profile?.trim()?.takeIf { it.isNotBlank() }
    return listOfNotNull(this, optJSONObject("ref")).all { row ->
        !row.has("error") &&
            !row.has("status") &&
            !row.has("outcome") &&
            (row === this || !row.has("ref") && !row.has("entries")) &&
            listOf("profile", "profile_name", "profile_id", "bot_profile").all { key ->
                !row.has(key) || target != null && row.opt(key) == target
            } &&
            if (writing) {
                !row.has("entries") && (!row.has("remembered") || row.opt("remembered") == opt("remembered"))
            } else {
                !row.has("remembered")
            }
    }
}

/**
 * Gateway RPC adapter for `prompt.history.list` and `prompt.history.add`
 * (aligned with Desktop `apps/desktop/src/app/chat/composer/prompt-history.ts`).
 */
internal class CrossDeviceInputHistoryClient(
    private val rpc: PromptHistoryRpcCaller,
) {
    // A conflicting identity can be rejected by the socket before the result decoder.
    // Never reinterpret it as a transient connection failure and save the input locally.
    private suspend fun request(
        method: String,
        params: JSONObject,
    ): JSONObject =
        try {
            rpc.call(method, params)
        } catch (_: NativeReceiptScopeMismatch) {
            throw UnconfirmedHistoryReceipt()
        } catch (rejected: NativeGatewayRpcException) {
            if (rejected.reason == "profile_mismatch") throw UnconfirmedHistoryReceipt()
            throw rejected
        }

    suspend fun list(profile: String?): List<String> {
        val params =
            JSONObject().apply {
                val clean = profile?.trim()?.takeIf(String::isNotEmpty)
                if (clean != null) put("profile", clean)
            }
        val reply = request("prompt.history.list", params)
        if (!reply.matchesHistoryScope(profile, writing = false)) throw UnconfirmedHistoryReceipt()
        val array = requireNotNull(reply.optJSONArray("entries"))
        return buildList(array.length()) {
            for (index in 0 until array.length()) {
                val text = requireNotNull(array.opt(index) as? String).trim()
                if (eligibleHistoryText(text)) add(text)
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
        if (!eligibleHistoryText(trimmed)) return false
        val params =
            JSONObject().put("text", trimmed).apply {
                val clean = profile?.trim()?.takeIf(String::isNotEmpty)
                if (clean != null) put("profile", clean)
            }
        val reply = request("prompt.history.add", params)
        if (!reply.matchesHistoryScope(profile, writing = true)) throw UnconfirmedHistoryReceipt()
        return reply.opt("remembered") as? Boolean ?: throw UnconfirmedHistoryReceipt()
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
    private val active: () -> Boolean = { true },
    loadInitially: Boolean = true,
    private val cacheFetched: () -> Boolean = { true },
    private val clockMs: () -> Long = System::currentTimeMillis,
) {
    var entries by mutableStateOf(if (loadInitially) store.load(scope) else emptyList())
        private set

    var syncedRemote by mutableStateOf(false)
        private set

    var remoteSupported by mutableStateOf(client != null)
        private set

    var loading by mutableStateOf(false)
        private set

    // A one-time remote read may appear on screen without permission to store it.
    // Never use the visible list as the input to a later disk transaction.
    private var persistedEntries: List<String> = entries
    private var initialized = loadInitially
    private val initialRead = Mutex()
    var notice by mutableStateOf<String?>(null)
        private set

    suspend fun readLocal() {
        initialRead.withLock {
            if (initialized || !active()) return
            val generation = clearGeneration
            val saved = withContext(Dispatchers.IO) { store.load(scope) }
            if (generation == clearGeneration && active()) {
                entries = saved
                persistedEntries = saved
                initialized = true
            }
        }
    }

    private var lastLoadedAtMs: Long = 0L
    private var inFlightRead: Boolean = false
    private var clearGeneration: Long = 0L
    private val sentDuringRead = mutableListOf<String>()
    private val browseCursors = linkedMapOf<String, SessionHistoryBrowseCursor>()

    suspend fun refresh(force: Boolean = false): List<String> {
        readLocal()
        if (!active()) return emptyList()
        val remote = client ?: return entries
        if (inFlightRead) return entries
        if (!remoteSupported && !force) return entries
        val now = clockMs()
        if (!force && lastLoadedAtMs > 0L && now - lastLoadedAtMs < PROMPT_HISTORY_REFRESH_MS) {
            return entries
        }
        val startedClearGen = clearGeneration
        val saveThisRead = cacheFetched()
        inFlightRead = true
        sentDuringRead.clear()
        loading = true
        syncedRemote = false
        notice = null
        return try {
            val fetched = remote.list(scope.profile)
            if (clearGeneration != startedClearGen || !active()) {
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
            if (saveThisRead && cacheFetched()) {
                val storable = (sentDuringRead + fetched + persistedEntries).distinct().take(MAX_PROMPT_HISTORY_ENTRIES)
                if (store.save(scope, storable)) {
                    persistedEntries = storable
                } else {
                    notice = "本机缓存写入失败。请检查可用空间。"
                }
            }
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
            if (active() && clearGeneration == startedClearGen) {
                notice =
                    when {
                        !remoteSupported -> "此服务不支持跨端历史。可用本机记录。"
                        error.reason == "permission_denied" -> "只有 Hermes 所有者能读取跨端历史。"
                        else -> "跨端历史暂不可用。请稍后刷新。"
                    }
            }
            entries
        } catch (error: UnconfirmedHistoryReceipt) {
            if (active() && clearGeneration == startedClearGen) {
                notice =
                    if (error.contextChanged) {
                        "连接或权限已变化。已保留原列表，请重新读取。"
                    } else {
                        "记录与当前 Bot 无法核对。已保留原列表。"
                    }
            }
            entries
        } catch (_: Exception) {
            if (active() && clearGeneration == startedClearGen) notice = "无法读取跨端历史。检查连接后刷新。"
            entries
        } finally {
            inFlightRead = false
            sentDuringRead.clear()
            loading = false
        }
    }

    suspend fun rememberSubmittedPrompt(
        text: String,
        share: Boolean = true,
        canStartShare: () -> Boolean = { true },
        stillAllowed: () -> Boolean = { true },
    ): RememberPromptOutcome {
        val trimmed = text.trim()

        fun ignored(status: RememberPromptStatus) = RememberPromptOutcome(status, cachedLocally = false)
        if (trimmed.isBlank()) return ignored(RememberPromptStatus.BLANK_IGNORED)
        if (trimmed.codePointCount(0, trimmed.length) > PROMPT_HISTORY_MAX_CHARS) return ignored(RememberPromptStatus.TOO_LONG)
        if (hasCredentialShape(trimmed)) return ignored(RememberPromptStatus.BLOCKED_CREDENTIAL)
        val generation = clearGeneration

        fun allowed() = active() && stillAllowed() && generation == clearGeneration
        if (!allowed()) return ignored(RememberPromptStatus.NOT_SAVED)
        readLocal()
        if (!allowed()) return ignored(RememberPromptStatus.NOT_SAVED)

        // A service-side refusal must not briefly publish the prompt to another editor.
        val remote = client?.takeIf { share && remoteSupported && canStartShare() }
        val kept =
            if (remote == null) {
                null
            } else {
                try {
                    remote.add(scope.profile, trimmed)
                } catch (error: UnconfirmedHistoryReceipt) {
                    if (allowed()) {
                        notice =
                            if (error.contextChanged) {
                                "连接或权限已变化。请核对输入历史，不会自动重试。"
                            } else {
                                "跨端记录未确认。请核对 Bot 和输入历史。"
                            }
                    }
                    return ignored(RememberPromptStatus.NOT_SAVED)
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (error: NativeGatewayRpcException) {
                    if (error.code == -32601 || error.reason in setOf("method_not_found", "unknown_method")) remoteSupported = false
                    if (error.reason == "permission_denied") false else null
                } catch (_: Exception) {
                    null
                }
            }
        if (!allowed()) return ignored(RememberPromptStatus.NOT_SAVED)
        if (kept == false) {
            // Nothing from this attempt has been inserted. An identical older entry
            // may be an independent local record, including a send during a list read.
            notice = "Hermes 未收录本次提问。已有记录不变。"
            return ignored(RememberPromptStatus.REFUSED_BY_SERVER)
        }
        if (share && kept == null) notice = "跨端记录未确认。不会自动重试。"
        val updated = (listOf(trimmed) + entries).distinct().take(MAX_PROMPT_HISTORY_ENTRIES)
        val storable = (listOf(trimmed) + persistedEntries).distinct().take(MAX_PROMPT_HISTORY_ENTRIES)
        val ok = store.save(scope, storable)
        if (ok) {
            persistedEntries = storable
            entries = updated
            if (inFlightRead) sentDuringRead.add(0, trimmed)
        } else {
            notice = "本机记录保存失败。请检查可用空间。"
        }
        val status =
            when {
                kept == true -> RememberPromptStatus.SYNCED_REMOTE
                ok -> RememberPromptStatus.SAVED_LOCAL_ONLY
                else -> RememberPromptStatus.NOT_SAVED
            }
        return RememberPromptOutcome(status, cachedLocally = ok)
    }

    fun dropMemory() {
        clearGeneration++
        sentDuringRead.clear()
        browseCursors.clear()
        entries = emptyList()
        persistedEntries = emptyList()
        initialized = false
        syncedRemote = false
        lastLoadedAtMs = 0L
        notice = null
    }

    fun clearLocalHistory(): Boolean {
        if (!active()) return false
        clearGeneration++
        sentDuringRead.clear()
        browseCursors.clear()
        if (!store.clear(scope)) {
            notice = "本机历史未能清除。检查存储后重试。"
            return false
        }
        entries = emptyList()
        persistedEntries = emptyList()
        initialized = true
        syncedRemote = false
        lastLoadedAtMs = clockMs()
        notice = "已清除本机输入历史。不会删除聊天或服务器记录。"
        return true
    }

    /** Combines session-local user turns (newest first) with synced cross-device history. */
    fun mergedRing(sessionUserPromptsNewestFirst: List<String> = emptyList()): List<String> =
        if (sessionUserPromptsNewestFirst.isEmpty()) {
            entries
        } else {
            (sessionUserPromptsNewestFirst + entries)
                .asSequence()
                .map(String::trim)
                .filter { it.isNotEmpty() && !hasCredentialShape(it) }
                .distinct()
                .take(MAX_PROMPT_HISTORY_ENTRIES)
                .toList()
        }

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
        // The stored list is already filtered. Never run all 1,000 credential scans on every key.
        val ring = if (sessionUserPromptsNewestFirst.isEmpty()) entries else mergedRing(sessionUserPromptsNewestFirst)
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
    history: ComposerHistory?,
    onSelectEntry: (String) -> Boolean,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scheme = MaterialTheme.colorScheme
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = scheme.surfaceContainer,
        contentColor = scheme.onSurface,
        dragHandle = { HermesBottomSheetHandle() },
    ) {
        if (history != null && history.ownsProfile() && history.locked) {
            var confirmReset by remember(history) { mutableStateOf(false) }
            Column(Modifier.navigationBarsPadding().verticalScroll(rememberScrollState()).padding(16.dp)) {
                Text("旧输入历史已隔离", style = MaterialTheme.typography.titleMedium)
                Text("无法核实此 Bot 的旧记录。已暂停记录和同步。请检查本机存储后重启应用。")
                history.issue?.let { Text(it, color = scheme.error) }
                TextButton(onClick = { confirmReset = true }) { Text("删除此 Bot 的旧输入历史") }
                TextButton(onClick = onDismiss) { Text("关闭") }
            }
            if (confirmReset) {
                AlertDialog(
                    onDismissRequest = { confirmReset = false },
                    title = { Text("删除旧输入历史？") },
                    text = {
                        Text(
                            "将删除此 Bot 在本机的输入历史和记录设置。无法撤销。聊天、草稿和服务器记录不变。",
                            Modifier.verticalScroll(rememberScrollState()),
                        )
                    },
                    confirmButton = {
                        TextButton(onClick = {
                            confirmReset = false
                            history.discardLocked()
                        }) { Text("删除") }
                    },
                    dismissButton = { TextButton(onClick = { confirmReset = false }) { Text("取消") } },
                )
            }
            return@ModalBottomSheet
        }
        if (history == null || !history.active()) {
            Text("请先选择可编辑的私聊。", Modifier.padding(16.dp))
            TextButton(onClick = onDismiss) { Text("关闭") }
            return@ModalBottomSheet
        }
        val controller = history.controller
        val readIssue = history.transport?.notice(read = true)
        val shareIssue = history.transport?.notice(read = false)
        val online = readIssue == null && history.online()
        var query by remember(history) { mutableStateOf("") }
        var settings by remember(history) { mutableStateOf(false) }
        var confirm by remember(history) { mutableStateOf(false) }
        var failed by remember(history) { mutableStateOf(false) }
        val requests = rememberCoroutineScope()
        var confirmRead by remember(history, history.revision, online) { mutableStateOf(false) }
        val remoteAllowed = history.options.share
        // Only a standing sync preference may refresh on connection changes. A manual
        // read is consumed in its own click callback, never kept in a recomposition key.
        LaunchedEffect(history, online, remoteAllowed) {
            if (remoteAllowed && online) history.refresh() else controller.readLocal()
        }

        fun readOnce() {
            if (!history.canRead() || controller.loading) return
            val revision = history.revision
            val route = history.transport?.epoch
            requests.launch {
                if (history.revision == revision && history.transport?.epoch == route && history.canRead()) {
                    history.refresh(force = true)
                }
            }
        }
        val entries = controller.entries
        val filtered = remember(entries, query) { controller.search(query) }
        LazyColumn(
            Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .imePadding()
                .testTag("input-history"),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 18.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            item {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("输入历史", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                    TextButton(onClick = { settings = !settings }) { Text(if (settings) "返回列表" else "记录设置") }
                    if (!settings && remoteAllowed) {
                        HermesIconButton(
                            icon = AppIconName.Refresh,
                            contentDescription = "刷新输入历史",
                            enabled = online && !controller.loading,
                            onClick = ::readOnce,
                        )
                    }
                }
                Text(
                    history.profile + " · " +
                        when {
                            readIssue != null -> "本机记录 · " + readIssue
                            !online -> "连接后可刷新跨端记录"
                            controller.loading -> "正在读取跨端记录"
                            controller.syncedRemote && remoteAllowed -> "已读取跨端记录"
                            controller.syncedRemote -> "已载入的记录"
                            else -> "本机记录"
                        },
                    style = MaterialTheme.typography.bodySmall,
                    color = scheme.onSurfaceVariant,
                )
            }
            if (!settings && !remoteAllowed && online) {
                item {
                    TextButton(enabled = !controller.loading, onClick = { confirmRead = true }) { Text("读取跨端记录") }
                }
            }
            if (failed) item { SettingsNoticeCard("原稿未改变。请检查会话和本机存储。", tone = HermesBadgeTone.Danger) }
            (history.issue ?: controller.notice)?.let { note ->
                item { SettingsNoticeCard(text = note, tone = HermesBadgeTone.Neutral) }
            }
            if (settings) {
                val options = history.options
                item {
                    ProfileSettingSwitch(
                        title = "记录本机提问",
                        checked = options.local,
                        onCheckedChange = { history.set(options.copy(local = it)) },
                        supporting = "保存在本机，供搜索与补全（关闭后保留已有记录）",
                    )
                }
                item {
                    ProfileSettingSwitch(
                        title = "同步新提问到 Hermes",
                        checked = options.share,
                        enabled = options.local && (options.share || history.online() && shareIssue == null),
                        onCheckedChange = { history.set(options.copy(share = it)) },
                        supporting =
                            "新提问明文写入此 Bot 的 .hermes_history（桌面端/命令行可读；打开列表时自动读取，不补传旧记录）" +
                                (shareIssue?.let { " · 暂停上传：$it" } ?: ""),
                    )
                }
                item {
                    ProfileSettingSwitch(
                        title = "使用历史补全",
                        checked = options.suggest,
                        onCheckedChange = { history.set(options.copy(suggest = it)) },
                        supporting = "Ctrl + ↑/↓ 预览，Ctrl + → 追加",
                    )
                }
                item {
                    Text(
                        "上限 1,000 条，超 2,000 字或疑似含密钥会跳过；请勿输入敏感信息",
                        style = MaterialTheme.typography.bodySmall,
                        color = scheme.onSurfaceVariant,
                    )
                }
                item {
                    TextButton(enabled = entries.isNotEmpty(), onClick = { confirm = true }) { Text("清除本机输入历史") }
                }
            } else {
                item {
                    OutlinedTextField(
                        value = query,
                        onValueChange = { query = it },
                        placeholder = { Text("搜索提问") },
                        singleLine = true,
                        leadingIcon = { AppIcon(AppIconName.Search, size = 18.dp, tint = scheme.onSurfaceVariant) },
                        trailingIcon =
                            if (query.isEmpty()) {
                                null
                            } else {
                                {
                                    HermesIconButton(
                                        icon = AppIconName.Close,
                                        contentDescription = "清空搜索",
                                        onClick = { query = "" },
                                    )
                                }
                            },
                        shape = MaterialTheme.shapes.large,
                        modifier = Modifier.fillMaxWidth().testTag("input-history-search"),
                    )
                }
                if (filtered.isEmpty() && !controller.loading) {
                    item {
                        SettingsNoticeCard(
                            text =
                                when {
                                    entries.isNotEmpty() -> "没有匹配的提问。请换个关键词。"
                                    !history.options.local -> "暂无记录。可在记录设置中开启。"
                                    else -> "暂无可用的提问。"
                                },
                            tone = HermesBadgeTone.Neutral,
                        )
                    }
                }
                items(filtered) { entry ->
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .clip(MaterialTheme.shapes.medium)
                            .clickable(role = Role.Button, onClickLabel = "追加到草稿") {
                                failed = !history.active() || entry !in controller.entries || !onSelectEntry(entry)
                                if (!failed) onDismiss()
                            }.heightIn(min = 48.dp)
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalArrangement = Arrangement.Center,
                    ) {
                        Text(entry, style = MaterialTheme.typography.bodyMedium, maxLines = 3, overflow = TextOverflow.Ellipsis)
                    }
                    HorizontalDivider(color = scheme.outlineVariant)
                }
            }
        }
        if (confirmRead && !remoteAllowed && online) {
            ModelDecision(
                title = "读取一次跨端输入历史？",
                message =
                    history.profile + " · Hermes 会返回此 Bot 在其他会话中的提问。不会上传当前草稿。" +
                        if (history.options.local) "已开启本机记录，读取结果会保存在本机。" else "本机记录已关闭，读取结果只在内存中保留。",
                confirm = "读取记录",
                onDismiss = { confirmRead = false },
            ) {
                confirmRead = false
                readOnce()
            }
        }
        if (confirm) {
            AlertDialog(
                onDismissRequest = { confirm = false },
                title = { Text("清除此 Bot 的本机输入历史？") },
                text = { Text("聊天和草稿会保留。不会删除 Hermes 上的记录。下次刷新可重新读取跨端记录。") },
                dismissButton = { TextButton(onClick = { confirm = false }) { Text("取消") } },
                confirmButton = {
                    TextButton(onClick = {
                        history.clear()
                        confirm = false
                    }) { Text("清除") }
                },
            )
        }
    }
}
