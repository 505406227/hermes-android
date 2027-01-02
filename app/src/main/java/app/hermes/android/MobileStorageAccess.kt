package app.hermes.android

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.Settings
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.util.UUID

internal enum class StorageGrantMode {
    APP_PRIVATE,
    MEDIA_STORE,
    SAF_TREE_PERSISTED,
    ALL_FILES_ACCESS,
}

internal enum class StorageDistributionChannel {
    DIRECT_SIDELOAD_OR_ENTERPRISE,
    GOOGLE_PLAY_STORE,
    UNKNOWN_OR_RESTRICTED,
}

internal const val GOOGLE_PLAY_INSTALLER_PACKAGE = "com.android.vending"

internal fun classifyStorageDistributionChannel(
    lookupSucceeded: Boolean,
    installerPackages: List<String?>,
): StorageDistributionChannel {
    if (!lookupSucceeded) return StorageDistributionChannel.UNKNOWN_OR_RESTRICTED
    return if (installerPackages.any { it?.trim() == GOOGLE_PLAY_INSTALLER_PACKAGE }) {
        StorageDistributionChannel.GOOGLE_PLAY_STORE
    } else {
        StorageDistributionChannel.DIRECT_SIDELOAD_OR_ENTERPRISE
    }
}

internal fun detectStorageDistributionChannel(context: Context): StorageDistributionChannel {
    val installerPackages =
        try {
            val info =
                context.packageManager.getInstallSourceInfo(context.packageName)
                    ?: return StorageDistributionChannel.UNKNOWN_OR_RESTRICTED
            listOf(
                info.installingPackageName,
                info.initiatingPackageName,
                info.originatingPackageName,
                info.updateOwnerPackageName,
            )
        } catch (_: Exception) {
            return StorageDistributionChannel.UNKNOWN_OR_RESTRICTED
        }
    return classifyStorageDistributionChannel(
        lookupSucceeded = true,
        installerPackages = installerPackages,
    )
}

internal data class StorageChannelGuidance(
    val channel: StorageDistributionChannel,
    val allFilesAccessAllowed: Boolean,
    val recommendedPrimaryMode: StorageGrantMode,
    val explanation: String,
)

internal fun storageChannelGuidance(channel: StorageDistributionChannel): StorageChannelGuidance =
    when (channel) {
        StorageDistributionChannel.DIRECT_SIDELOAD_OR_ENTERPRISE ->
            StorageChannelGuidance(
                channel = channel,
                allFilesAccessAllowed = true,
                recommendedPrimaryMode = StorageGrantMode.SAF_TREE_PERSISTED,
                explanation =
                    "可按需授权一个或多个指定文件夹，仅当前 Bot 可访问；也可前往系统设置开启“所有文件访问权限”。",
            )
        StorageDistributionChannel.GOOGLE_PLAY_STORE ->
            StorageChannelGuidance(
                channel = channel,
                allFilesAccessAllowed = false,
                recommendedPrimaryMode = StorageGrantMode.SAF_TREE_PERSISTED,
                explanation =
                    "当前渠道默认使用指定文件夹与媒体库访问，不开放全局所有文件权限。",
            )
        StorageDistributionChannel.UNKNOWN_OR_RESTRICTED ->
            StorageChannelGuidance(
                channel = channel,
                allFilesAccessAllowed = false,
                recommendedPrimaryMode = StorageGrantMode.SAF_TREE_PERSISTED,
                explanation =
                    "无法确认安装来源，当前默认使用指定文件夹与媒体库访问，不开放全局所有文件权限。",
            )
    }

internal data class PersistedFolderGrant(
    val id: String,
    val owner: String,
    val profile: String,
    val treeUri: String,
    val label: String,
    val writable: Boolean,
    val maxFileBytes: Long? = null,
    val allowBatchWrites: Boolean = true,
    val revision: String = UUID.randomUUID().toString(),
    val grantedAt: Instant = Instant.now(),
    val siteKey: String,
) {
    init {
        require(id.isNotBlank() && owner.isNotBlank() && profile.isNotBlank()) {
            "Folder grant identity is required"
        }
        require(treeUri.startsWith("content://")) { "SAF treeUri must use content:// scheme" }
        require(maxFileBytes == null || maxFileBytes > 0L) { "maxFileBytes must be positive when set" }
    }

    fun toJson(): JSONObject =
        JSONObject().apply {
            put("id", id)
            put("owner", owner)
            put("profile", profile)
            put("tree_uri", treeUri)
            put("label", label.take(120))
            put("writable", writable)
            if (maxFileBytes != null) put("max_file_bytes", maxFileBytes)
            put("allow_batch_writes", allowBatchWrites)
            put("revision", revision)
            put("granted_at", grantedAt.toString())
            put("site_key", siteKey)
        }

    companion object {
        fun fromJson(json: JSONObject): PersistedFolderGrant =
            PersistedFolderGrant(
                id = json.getString("id"),
                owner = json.getString("owner"),
                profile = json.getString("profile"),
                treeUri = json.getString("tree_uri"),
                label = json.getString("label"),
                writable = json.optBoolean("writable", false),
                maxFileBytes =
                    if (json.has("max_file_bytes") && !json.isNull("max_file_bytes")) {
                        json.getLong("max_file_bytes")
                    } else {
                        null
                    },
                allowBatchWrites = json.optBoolean("allow_batch_writes", true),
                revision = json.optString("revision", UUID.randomUUID().toString()),
                grantedAt = Instant.parse(json.getString("granted_at")),
                siteKey = json.getString("site_key"),
            )
    }
}

internal data class PersistedUriPermissionState(
    val uri: String,
    val read: Boolean,
    val write: Boolean,
)

internal interface StorageGrantBackend {
    fun loadRawJson(): String?

    fun saveRawJson(serialized: String): Boolean

    fun persistedUriPermissions(): List<PersistedUriPermissionState>

    fun takePersistablePermission(
        treeUri: String,
        writable: Boolean,
    )

    fun releasePersistablePermission(
        treeUri: String,
        releaseRead: Boolean,
        releaseWrite: Boolean,
    )

    fun isAllFilesAccessGranted(): Boolean

    fun isAllowedTreeUri(treeUri: String): Boolean = treeUri.startsWith("content://")
}

internal data class StorageReconciliationReport(
    val activeFolders: List<PersistedFolderGrant>,
    val revokedBySystem: List<PersistedFolderGrant>,
    val downgradedToReadOnly: List<PersistedFolderGrant>,
    val allFilesAccessGranted: Boolean,
)

internal data class StorageBatchWriteItem(
    val relativePath: String,
    val byteSize: Long,
    val delete: Boolean = false,
)

internal sealed class StorageBatchWriteDecision {
    data class Allowed(
        val folder: PersistedFolderGrant,
        val items: List<StorageBatchWriteItem>,
        val totalBytes: Long,
    ) : StorageBatchWriteDecision()

    data class Denied(
        val reason: String,
    ) : StorageBatchWriteDecision()
}

/**
 * Multi-folder SAF persistent URI manager + `MANAGE_EXTERNAL_STORAGE` manager (Section V.3).
 *
 * Lifts the artificial single-folder, 6 MiB, and 1-file-per-write walls when explicitly authorized
 * by the user, while maintaining strict per-(server/account, profile) isolation, path-traversal
 * rejection, reference-counted URI permission release, and system-revocation reconciliation.
 */
internal class MultiFolderStorageManager(
    private val backend: StorageGrantBackend,
    private val clock: () -> Instant = Instant::now,
) {
    private val lock = if (backend is AndroidStorageGrantBackend) PhoneFolders.lock else backend

    fun listFolders(
        owner: String,
        profile: String,
    ): List<PersistedFolderGrant> =
        synchronized(lock) {
            loadAll().filter { it.owner == owner && it.profile == profile }
        }

    /**
     * Adds or updates a persisted SAF folder grant for `(owner, profile)`.
     * Multiple distinct folders can remain authorized simultaneously for the same Bot.
     */
    fun grantFolder(
        owner: String,
        profile: String,
        treeUri: String,
        label: String,
        writable: Boolean,
        siteKey: String,
        maxFileBytes: Long? = null,
        allowBatchWrites: Boolean = true,
        valid: DeliveryPermission = { true },
    ): PersistedFolderGrant {
        require(owner.isNotBlank() && profile.isNotBlank() && siteKey.isNotBlank()) {
            "owner, profile, and siteKey are required"
        }
        require(treeUri.startsWith("content://") && backend.isAllowedTreeUri(treeUri)) {
            "SAF treeUri must be an external content:// tree URI"
        }
        return synchronized(lock) {
            check(valid())
            val all = loadAllStrict().toMutableList()
            backend.takePersistablePermission(treeUri, writable)
            if (!valid()) {
                releaseUnusedPermission(all, treeUri)
                throw IllegalStateException("文件夹授权已变化")
            }
            val existingIdx = all.indexOfFirst { it.owner == owner && it.profile == profile && it.treeUri == treeUri }
            val wasWritable = existingIdx >= 0 && all[existingIdx].writable
            val next =
                PersistedFolderGrant(
                    id = if (existingIdx >= 0) all[existingIdx].id else UUID.randomUUID().toString(),
                    owner = owner,
                    profile = profile,
                    treeUri = treeUri,
                    label = label.trim().ifBlank { "我的文件" }.take(120),
                    writable = writable,
                    maxFileBytes = maxFileBytes,
                    allowBatchWrites = allowBatchWrites,
                    revision = UUID.randomUUID().toString(),
                    grantedAt = clock(),
                    siteKey = siteKey,
                )
            if (existingIdx >= 0) {
                all[existingIdx] = next
            } else {
                all.add(next)
            }
            if (!saveAll(all)) {
                releaseUnusedPermission(loadAllStrict(), treeUri)
                throw IllegalStateException("Failed to persist folder grant")
            }
            if (wasWritable && !writable) {
                releaseUnusedPermission(all, treeUri)
            }
            next
        }
    }

    fun downgradeFolderToReadOnly(folderId: String): PersistedFolderGrant? =
        synchronized(lock) {
            val (parsed, unparsed) = loadLedgerStrict()
            val all = parsed.toMutableList()
            val idx = all.indexOfFirst { it.id == folderId }
            if (idx < 0) return@synchronized null
            val target = all[idx]
            val updated = target.copy(writable = false, revision = UUID.randomUUID().toString())
            all[idx] = updated
            check(saveAll(all, unparsed)) { "Failed to persist downgraded grant" }
            if (canSafelyRelease(unparsed, target.treeUri)) {
                releaseUnusedPermission(all, target.treeUri)
            }
            updated
        }

    fun revokeFolder(folderId: String): Boolean =
        synchronized(lock) {
            val (parsed, unparsed) = loadLedgerStrict()
            val all = parsed.toMutableList()
            val removed = all.firstOrNull { it.id == folderId } ?: return@synchronized false
            all.removeAll { it.id == folderId }
            check(saveAll(all, unparsed)) { "Failed to persist folder revocation" }
            if (canSafelyRelease(unparsed, removed.treeUri)) {
                releaseUnusedPermission(all, removed.treeUri)
            }
            true
        }

    fun revokeAllForProfile(
        owner: String,
        profile: String,
    ): Int = removeMatching { it.owner == owner && it.profile == profile }

    fun revokeMatchingProfiles(
        owner: String,
        removes: (String) -> Boolean,
    ): Set<String> =
        synchronized(lock) {
            val all = loadAllStrict().toMutableList()
            val removed = all.filter { it.owner == owner && removes(it.profile) }
            if (removed.isEmpty()) return@synchronized emptySet()
            all.removeAll { it.owner == owner && removes(it.profile) }
            check(saveAll(all)) { "Failed to persist folder revocation" }
            removed.map { it.treeUri }.distinct().forEach { uri -> releaseUnusedPermission(all, uri) }
            removed.mapTo(linkedSetOf()) { it.profile }
        }

    fun retainProfiles(
        owner: String,
        roster: Set<String>,
    ): Int = removeMatching { it.owner == owner && it.profile !in roster }

    fun revokeAllForSite(siteKey: String): Int = removeMatching { it.siteKey.trimEnd('/') == siteKey.trimEnd('/') }

    private fun removeMatching(matches: (PersistedFolderGrant) -> Boolean): Int =
        synchronized(lock) {
            val all = loadAllStrict().toMutableList()
            val removed = all.filter(matches)
            if (removed.isEmpty()) return@synchronized 0
            all.removeAll(matches)
            check(saveAll(all)) { "Failed to persist folder revocation" }
            removed.map { it.treeUri }.distinct().forEach { uri -> releaseUnusedPermission(all, uri) }
            removed.size
        }

    internal fun referencesForTree(uri: String): List<Boolean>? =
        synchronized(lock) {
            runCatching { loadAllStrict().filter { it.treeUri == uri }.map { it.writable } }.getOrNull()
        }

    /** Reconciles stored grants against live OS persisted URI permissions and All-Files state. */
    fun reconcile(
        owner: String,
        profile: String,
    ): StorageReconciliationReport =
        synchronized(lock) {
            val liveByUri = backend.persistedUriPermissions().associateBy { it.uri }
            val (parsed, unparsed) = loadLedgerStrict()
            val all = parsed.toMutableList()
            val active = mutableListOf<PersistedFolderGrant>()
            val revoked = mutableListOf<PersistedFolderGrant>()
            val downgraded = mutableListOf<PersistedFolderGrant>()
            var changed = false

            val iter = all.listIterator()
            while (iter.hasNext()) {
                val grant = iter.next()
                if (grant.owner != owner || grant.profile != profile) continue
                val osPerm = liveByUri[grant.treeUri]
                when {
                    osPerm == null || !osPerm.read -> {
                        revoked.add(grant)
                        iter.remove()
                        changed = true
                    }
                    grant.writable && !osPerm.write -> {
                        val updated = grant.copy(writable = false, revision = UUID.randomUUID().toString())
                        downgraded.add(updated)
                        active.add(updated)
                        iter.set(updated)
                        changed = true
                    }
                    else -> active.add(grant)
                }
            }
            if (changed) {
                saveAll(all, unparsed)
            }
            StorageReconciliationReport(
                activeFolders = active,
                revokedBySystem = revoked,
                downgradedToReadOnly = downgraded,
                allFilesAccessGranted = backend.isAllFilesAccessGranted(),
            )
        }

    /**
     * Validates a multi-file batch write against a granted folder.
     * Supports arbitrary batch sizes and large files (> 6 MiB) unless the user configured an explicit
     * `maxFileBytes` ceiling or disabled `allowBatchWrites` on that folder grant.
     */
    fun authorizeBatchWrite(
        owner: String,
        profile: String,
        folderId: String,
        items: List<StorageBatchWriteItem>,
    ): StorageBatchWriteDecision {
        if (items.isEmpty()) return StorageBatchWriteDecision.Denied("没有待写入的文件")
        val folder =
            listFolders(owner, profile).firstOrNull { it.id == folderId }
                ?: return StorageBatchWriteDecision.Denied("目标文件夹未授权或已撤销")
        if (!folder.writable) {
            return StorageBatchWriteDecision.Denied("该文件夹当前仅授权只读")
        }
        if (items.size > 1 && !folder.allowBatchWrites) {
            return StorageBatchWriteDecision.Denied("该文件夹未开启批量写入")
        }
        val livePerm = backend.persistedUriPermissions().firstOrNull { it.uri == folder.treeUri }
        if (livePerm == null || !livePerm.read || !livePerm.write) {
            return StorageBatchWriteDecision.Denied("系统已收回该文件夹的持久化读写权限")
        }
        var totalBytes = 0L
        for (item in items) {
            if (!phonePath(item.relativePath)) {
                return StorageBatchWriteDecision.Denied("包含非法路径：${item.relativePath}")
            }
            if (item.byteSize < 0L) {
                return StorageBatchWriteDecision.Denied("文件大小无效：${item.relativePath}")
            }
            val limit = folder.maxFileBytes
            if (limit != null && item.byteSize > limit) {
                return StorageBatchWriteDecision.Denied(
                    "文件 ${item.relativePath} 超过用户设定的单文件上限 ($limit bytes)",
                )
            }
            totalBytes += item.byteSize
        }
        return StorageBatchWriteDecision.Allowed(folder = folder, items = items, totalBytes = totalBytes)
    }

    fun isAllFilesAccessGranted(): Boolean = backend.isAllFilesAccessGranted()

    private fun releaseUnusedPermission(
        remaining: List<PersistedFolderGrant>,
        treeUri: String,
    ) {
        if (backend is AndroidStorageGrantBackend) {
            backend.releaseUnused(treeUri)
            return
        }
        val stillUsing = remaining.filter { it.treeUri == treeUri }.map { it.writable }
        val held = backend.persistedUriPermissions().firstOrNull { it.uri == treeUri } ?: return
        val (releaseRead, releaseWrite) = unusedFolderPermissions(emptyList(), stillUsing, held.read, held.write)
        if (releaseRead || releaseWrite) {
            runCatching { backend.releasePersistablePermission(treeUri, releaseRead, releaseWrite) }
        }
    }

    private fun canSafelyRelease(
        unparsed: List<Any>,
        treeUri: String,
    ): Boolean =
        unparsed.all { element ->
            val obj = element as? JSONObject ?: return@all false
            val candidateUri = obj.opt("tree_uri") as? String ?: return@all false
            candidateUri.isNotBlank() && candidateUri != treeUri
        }

    private fun loadAll(): List<PersistedFolderGrant> = runCatching { loadLedgerStrict().first }.getOrDefault(emptyList())

    private fun loadAllStrict(): List<PersistedFolderGrant> {
        val (parsed, unparsed) = loadLedgerStrict()
        check(unparsed.isEmpty()) { "文件夹授权记录包含无法识别的条目，原记录已保留。" }
        return parsed
    }

    private fun loadLedgerStrict(): Pair<List<PersistedFolderGrant>, List<Any>> {
        val raw = backend.loadRawJson()?.takeIf { it.isNotBlank() } ?: return emptyList<PersistedFolderGrant>() to emptyList()
        val array = JSONArray(raw)
        val parsed = mutableListOf<PersistedFolderGrant>()
        val unparsed = mutableListOf<Any>()
        for (idx in 0 until array.length()) {
            val element = array.opt(idx) ?: JSONObject.NULL
            val obj = element as? JSONObject
            val grant = obj?.let { runCatching { PersistedFolderGrant.fromJson(it) }.getOrNull() }
            if (grant != null) {
                parsed += grant
            } else {
                unparsed += element
            }
        }
        return parsed to unparsed
    }

    private fun saveAll(
        items: List<PersistedFolderGrant>,
        unparsed: List<Any> = emptyList(),
    ): Boolean {
        val array = JSONArray()
        items.forEach { array.put(it.toJson()) }
        unparsed.forEach { array.put(it) }
        return backend.saveRawJson(array.toString())
    }
}

internal data class FolderRelease(
    val read: Boolean,
    val write: Boolean,
)

internal fun unusedFolderPermissions(
    single: List<Boolean>,
    multiple: List<Boolean>,
    read: Boolean,
    write: Boolean,
): FolderRelease =
    FolderRelease(
        read = read && single.isEmpty() && multiple.isEmpty(),
        write = write && single.none { it } && multiple.none { it },
    )

internal enum class PendingStorageSettingsAction {
    ALL_FILES_ACCESS,
    SAF_FOLDER_PICKER,
}

internal sealed class StorageSettingsReturnOutcome {
    data object Granted : StorageSettingsReturnOutcome()

    data object CancelledOrDenied : StorageSettingsReturnOutcome()

    data object Revoked : StorageSettingsReturnOutcome()

    data object Unchanged : StorageSettingsReturnOutcome()
}

/**
 * Tracks a direct jump to Android's system All-Files Access settings screen (or SAF picker) and
 * automatically re-evaluates actual OS state when the app returns to foreground (`ON_RESUME`).
 */
internal class StoragePermissionReturnTracker(
    private val checkAllFilesAccess: () -> Boolean,
) {
    private var pendingAction: PendingStorageSettingsAction? = null
    private var stateBeforeLaunch: Boolean = false

    val hasPendingCheck: Boolean get() = pendingAction != null

    fun markLaunched(action: PendingStorageSettingsAction) {
        pendingAction = action
        stateBeforeLaunch =
            if (action == PendingStorageSettingsAction.ALL_FILES_ACCESS) {
                checkAllFilesAccess()
            } else {
                false
            }
    }

    /** Call automatically on Activity/Composable `ON_RESUME` to detect system-settings outcome. */
    fun onReturnToForeground(): StorageSettingsReturnOutcome {
        val action = pendingAction ?: return StorageSettingsReturnOutcome.Unchanged
        pendingAction = null
        return when (action) {
            PendingStorageSettingsAction.ALL_FILES_ACCESS -> {
                val nowGranted = checkAllFilesAccess()
                when {
                    !stateBeforeLaunch && nowGranted -> StorageSettingsReturnOutcome.Granted
                    stateBeforeLaunch && !nowGranted -> StorageSettingsReturnOutcome.Revoked
                    !nowGranted -> StorageSettingsReturnOutcome.CancelledOrDenied
                    else -> StorageSettingsReturnOutcome.Unchanged
                }
            }
            PendingStorageSettingsAction.SAF_FOLDER_PICKER -> StorageSettingsReturnOutcome.Unchanged
        }
    }

    fun cancelPending() {
        pendingAction = null
    }
}

/** Direct Android 14+ intent builders for All-Files Access and SAF multi-folder picking. */
internal object AndroidStorageIntents {
    fun allFilesAccessSettingsIntent(context: Context): Intent {
        val packageSpecific =
            Intent(
                Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                Uri.parse("package:${context.packageName}"),
            )
        return if (packageSpecific.resolveActivity(context.packageManager) != null) {
            packageSpecific
        } else {
            Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)
        }
    }

    fun safFolderPickerIntent(initialUri: Uri? = null): Intent =
        Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
            addFlags(
                Intent.FLAG_GRANT_READ_URI_PERMISSION or
                    Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                    Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or
                    Intent.FLAG_GRANT_PREFIX_URI_PERMISSION,
            )
            if (initialUri != null) {
                putExtra(DocumentsContract.EXTRA_INITIAL_URI, initialUri)
            }
        }
}

internal class AndroidStorageGrantBackend(
    context: Context,
) : StorageGrantBackend {
    private val app = context.applicationContext
    private val prefs = app.getSharedPreferences("mobile_multi_folder_grants", Context.MODE_PRIVATE)
    private val resolver = app.contentResolver

    override fun loadRawJson(): String? =
        try {
            prefs.getString(KEY_GRANTS, null)
        } catch (_: ClassCastException) {
            throw IllegalStateException("文件夹授权记录格式异常，原记录已保留。")
        }

    override fun saveRawJson(serialized: String): Boolean = prefs.commitOrRestore(mapOf(KEY_GRANTS to serialized))

    internal fun releaseUnused(uri: String) {
        PhoneFolders(app).releaseUnused(Uri.parse(uri))
    }

    override fun persistedUriPermissions(): List<PersistedUriPermissionState> =
        resolver.persistedUriPermissions.map { perm ->
            PersistedUriPermissionState(
                uri = perm.uri.toString(),
                read = perm.isReadPermission,
                write = perm.isWritePermission,
            )
        }

    override fun isAllowedTreeUri(treeUri: String): Boolean =
        runCatching { isSafeSharedFolderTreeUri(app, Uri.parse(treeUri)) }.getOrDefault(false)

    override fun takePersistablePermission(
        treeUri: String,
        writable: Boolean,
    ) {
        val uri = Uri.parse(treeUri)
        require(isSafeSharedFolderTreeUri(app, uri)) { "不允许选择应用私有目录，请选择外部共享文件夹。" }
        val flags =
            Intent.FLAG_GRANT_READ_URI_PERMISSION or
                if (writable) Intent.FLAG_GRANT_WRITE_URI_PERMISSION else 0
        resolver.takePersistableUriPermission(uri, flags)
    }

    override fun releasePersistablePermission(
        treeUri: String,
        releaseRead: Boolean,
        releaseWrite: Boolean,
    ) {
        val uri = Uri.parse(treeUri)
        var flags = 0
        if (releaseRead) flags = flags or Intent.FLAG_GRANT_READ_URI_PERMISSION
        if (releaseWrite) flags = flags or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        if (flags != 0) {
            resolver.releasePersistableUriPermission(uri, flags)
        }
    }

    override fun isAllFilesAccessGranted(): Boolean = Environment.isExternalStorageManager()

    companion object {
        private const val KEY_GRANTS = "folders_v1"
    }
}
