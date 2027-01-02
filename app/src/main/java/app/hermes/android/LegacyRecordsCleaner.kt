package app.hermes.android

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.UUID

internal enum class LegacyRecordCategory(
    val label: String,
) {
    CompletedMigrationSources("已完成迁移的旧版原件"),
    OrphanedLastRunKey("孤立的旧运行标记"),
    DamagedDraftCopies("损坏的草稿副本"),
}

internal data class ReviewedLegacyFile(
    val file: File,
    val category: LegacyRecordCategory,
    val size: Long,
    val modified: Long,
    val fileKey: Any?,
    val prefName: String? = null,
    val prefKind: String? = null,
    val verifiedActiveAvatarFile: File? = null,
) {
    fun matches(attrs: BasicFileAttributes): Boolean =
        attrs.isRegularFile &&
            !attrs.isSymbolicLink &&
            attrs.size() == size &&
            attrs.lastModifiedTime().toMillis() == modified &&
            attrs.fileKey() == fileKey
}

internal data class OrphanedLastRunSnapshot(
    val chatFileName: String,
    val rawValue: String,
    val logicalBytes: Long,
)

internal data class LegacyRecordGroup(
    val category: LegacyRecordCategory,
    val itemCount: Int,
    val fileBytes: Long = 0L,
    val logicalBytes: Long = 0L,
)

internal class LegacyRecordsReview(
    val groups: List<LegacyRecordGroup>,
    val files: List<ReviewedLegacyFile>,
    val emptyDirs: List<File>,
    val orphanedLastRun: OrphanedLastRunSnapshot?,
    val incomplete: Boolean,
    val draftCopies: List<ReviewedDraftCopy> = emptyList(),
    val ownerKey: String = "",
) {
    val totalItems: Int = groups.sumOf { it.itemCount }
    val totalFileBytes: Long = groups.sumOf { it.fileBytes }
    val totalLogicalBytes: Long = groups.sumOf { it.logicalBytes }
    val hasItems: Boolean get() = totalItems > 0

    companion object {
        fun incompleteReview(): LegacyRecordsReview =
            LegacyRecordsReview(
                groups = emptyList(),
                files = emptyList(),
                emptyDirs = emptyList(),
                orphanedLastRun = null,
                incomplete = true,
            )
    }
}

internal data class LegacyRecordsRemoval(
    val removedItems: Int,
    val protectedOrChangedItems: Int,
    val failedItems: Int,
    val removedFileBytes: Long,
    val removedLogicalBytes: Long,
)

/** The preview retains the content-addressed key and size only, never the original draft text. */
internal class ReviewedDraftCopy(
    val chatFile: String,
    val key: String,
    val bytes: Long,
)

internal fun inspectDraftCopies(
    chatFile: String,
    values: Map<String, *>,
): List<ReviewedDraftCopy> =
    values.mapNotNull { (key, value) ->
        if (!key.startsWith(KEY_DRAFT_CORRUPT_BACKUP_PREFIX) || value !is String || key != draftBackupKey(value)) {
            return@mapNotNull null
        }
        ReviewedDraftCopy(chatFile, key, key.encodeToByteArray().size.toLong() + value.encodeToByteArray().size)
    }

internal fun ChatPreferences.cleanDraftCopies(
    chatFile: String,
    reviewed: List<ReviewedDraftCopy>,
    current: () -> Boolean,
): LegacyRecordsRemoval =
    writing {
        val retained = LegacyRecordsRemoval(0, reviewed.size, 0, 0L, 0L)
        if (reviewed.isEmpty() || !current()) return@writing retained
        val present = inspectDraftCopies(chatFile, all).associateBy { it.key }
        val allowed =
            reviewed
                .filter { it.chatFile == chatFile && present[it.key]?.bytes == it.bytes }
                .distinctBy { it.key }
        if (allowed.isEmpty() || !current()) return@writing retained
        val protected = reviewed.size - allowed.size
        if (!commitOrRestore(allowed.associate { it.key to null })) {
            return@writing LegacyRecordsRemoval(0, protected, allowed.size, 0L, 0L)
        }
        LegacyRecordsRemoval(allowed.size, protected, 0, 0L, allowed.sumOf { it.bytes })
    }

/**
 * Pure check for a strictly orphaned legacy `last_run_id` key:
 * - `session_id` MUST be absent (any old single-slot session key protects `last_run_id`, even when V2 exists).
 * - `last_run_id` MUST be a `String` (unknown types fail closed).
 * - If `mo_sessions_v2` is present, it MUST be a valid JSONArray whose every row decodes cleanly (unknown newer formats fail closed).
 * - If `last_run_id` is non-blank, NO other key in [chatAll] may reference it.
 */
internal fun inspectOrphanedLastRunKey(
    chatFileName: String,
    chatAll: Map<String, *>,
): OrphanedLastRunSnapshot? {
    if ("last_run_id" !in chatAll || "session_id" in chatAll) return null
    val rawValue = chatAll["last_run_id"] as? String ?: return null
    if (KEY_SESSIONS in chatAll) {
        val rawV2 = chatAll[KEY_SESSIONS] as? String ?: return null
        val arr = runCatching { JSONArray(rawV2) }.getOrNull() ?: return null
        for (i in 0 until arr.length()) {
            val row = arr.optJSONObject(i) ?: return null
            if (decodeSavedSession(row) == null) return null
        }
    }
    if (rawValue.isNotBlank()) {
        for ((key, value) in chatAll) {
            if (key == "last_run_id" || value == null) continue
            val text =
                when (value) {
                    is Set<*> -> value.joinToString("\u0000")
                    else -> value.toString()
                }
            if (rawValue in text) return null
        }
    }
    val bytes = "last_run_id".encodeToByteArray().size.toLong() + rawValue.encodeToByteArray().size.toLong()
    return OrphanedLastRunSnapshot(chatFileName, rawValue, bytes)
}

private sealed interface MetadataResult {
    data class Ok(
        val reviewed: ReviewedLegacyFile,
    ) : MetadataResult

    data object NotRegular : MetadataResult

    data object Error : MetadataResult
}

/**
 * Strictly conservative manual cleaner for #915/#916/#918/#919/#920/#922:
 * Excludes whole chat prefs, search pointer prefs, all SQLite DBs, bot-profiles login pointers,
 * groups/workrooms/rewind_recovery/readingPositions/library_artifacts, and `-imported` quarantines.
 * Only surfaces reviewed records owned by [activeScope]:
 * 1) Key-for-key value-identical migrated simple prefs inside `LocalDataMigration.migratedSourceScopes()`.
 * 2) Bit-for-bit identical migrated `*.png` avatars inside `activeBotAvatarDir(source)` matching `activeScope`.
 * 3) An orphaned `last_run_id` key with NO `session_id`, valid V2 index (or absent V2), and zero references.
 * 4) Isolated damaged draft copies explicitly listed in the confirmation, never the active table.
 * Re-verifies ownership, exact sibling sets (incl. dangling symlinks), values/bytes, and disk snapshots under
 * `migration.withMigrationLock` / `ChatPreferences.writing`, reporting removed, protected/changed, and failed separately.
 */
internal class LegacyRecordsCleaner(
    context: Context,
    private val activeScope: AccountStorageScope,
    private val migration: LocalDataMigration,
) {
    private val app = context.applicationContext
    private val sharedPrefsDir = File(app.dataDir, "shared_prefs")
    private val botAvatarsRoot = File(app.filesDir, "bot-avatars")

    suspend fun inspect(): LegacyRecordsReview =
        withContext(Dispatchers.IO) {
            var incomplete = false
            val files = mutableListOf<ReviewedLegacyFile>()
            val emptyDirs = mutableListOf<File>()

            migration.withMigrationLock {
                val sources = migration.migratedSourceScopes(activeScope)
                if (sources.isNotEmpty()) {
                    val existingPrefNames =
                        listSharedPrefNames() ?: run {
                            incomplete = true
                            null
                        }
                    val activeAvatarDir = migration.activeBotAvatarDir(activeScope)
                    if (existingPrefNames != null) {
                        val activePrefMap = migration.namespacePrefMap(activeScope, existingPrefNames)
                        for (source in sources) {
                            val sourceIncomplete =
                                collectCompletedSourceFiles(
                                    scope = source,
                                    existingPrefNames = existingPrefNames,
                                    activePrefMap = activePrefMap,
                                    activeAvatarDir = activeAvatarDir,
                                    outFiles = files,
                                    outEmptyDirs = emptyDirs,
                                )
                            if (sourceIncomplete) incomplete = true
                        }
                    }
                }
            }

            var draftCopies = emptyList<ReviewedDraftCopy>()
            val orphanedLastRun =
                try {
                    val chatPrefs = ChatPreferences.of(app.getSharedPreferences(activeScope.chatFile, Context.MODE_PRIVATE))
                    val values = chatPrefs.all
                    draftCopies = inspectDraftCopies(activeScope.chatFile, values)
                    inspectOrphanedLastRunKey(activeScope.chatFile, values)
                } catch (stop: CancellationException) {
                    throw stop
                } catch (_: Exception) {
                    incomplete = true
                    null
                }

            val dedupedFiles = files.distinctBy { it.file.absolutePath }
            val groups =
                buildList {
                    if (dedupedFiles.isNotEmpty()) {
                        add(
                            LegacyRecordGroup(
                                category = LegacyRecordCategory.CompletedMigrationSources,
                                itemCount = dedupedFiles.size,
                                fileBytes = dedupedFiles.sumOf { it.size },
                            ),
                        )
                    }
                    if (orphanedLastRun != null) {
                        add(
                            LegacyRecordGroup(
                                category = LegacyRecordCategory.OrphanedLastRunKey,
                                itemCount = 1,
                                logicalBytes = orphanedLastRun.logicalBytes,
                            ),
                        )
                    }
                    if (draftCopies.isNotEmpty()) {
                        add(
                            LegacyRecordGroup(
                                category = LegacyRecordCategory.DamagedDraftCopies,
                                itemCount = draftCopies.size,
                                logicalBytes = draftCopies.sumOf { it.bytes },
                            ),
                        )
                    }
                }

            LegacyRecordsReview(
                groups = groups,
                files = dedupedFiles,
                emptyDirs = emptyDirs.distinctBy { it.absolutePath }.sortedByDescending { it.path.length },
                orphanedLastRun = orphanedLastRun,
                incomplete = incomplete,
                draftCopies = draftCopies,
                ownerKey = activeScope.key,
            )
        }

    suspend fun clean(
        reviewed: LegacyRecordsReview,
        current: () -> Boolean,
    ): LegacyRecordsRemoval =
        withContext(Dispatchers.IO) {
            if (!current() || (reviewed.ownerKey.isNotEmpty() && reviewed.ownerKey != activeScope.key)) {
                return@withContext LegacyRecordsRemoval(0, reviewed.totalItems, 0, 0L, 0L)
            }
            var removedItems = 0
            var protectedOrChangedItems = 0
            var failedItems = 0
            var removedFileBytes = 0L
            var removedLogicalBytes = 0L

            if (reviewed.files.isNotEmpty()) {
                migration.withMigrationLock {
                    val sourcesNow = migration.migratedSourceScopes(activeScope)
                    val existingNow = if (sourcesNow.isNotEmpty()) listSharedPrefNames() else null
                    if (sourcesNow.isEmpty() || existingNow == null) {
                        protectedOrChangedItems += reviewed.files.size
                    } else {
                        val activePrefMapNow = migration.namespacePrefMap(activeScope, existingNow)
                        val allowedPrefByName =
                            buildMap {
                                for (source in sourcesNow) {
                                    for ((kind, name) in migration.namespacePrefMap(source, existingNow)) {
                                        if (isVerifiableSimplePrefKind(kind)) put(name, kind)
                                    }
                                }
                            }
                        val activeAvatarDirNow = migration.activeBotAvatarDir(activeScope)
                        val allowedAvatarDirs = sourcesNow.mapNotNull(migration::activeBotAvatarDir).toSet()

                        // 1. Re-verify key-for-key identical simple prefs (exact sibling set inkl. dangling symlinks + snapshot).
                        val prefGroups = reviewed.files.filter { it.prefName != null }.groupBy { requireNotNull(it.prefName) }
                        for ((prefName, items) in prefGroups) {
                            val kind = items.first().prefKind
                            val destPrefName = kind?.let(activePrefMapNow::get)
                            if (!current() ||
                                kind == null ||
                                allowedPrefByName[prefName] != kind ||
                                destPrefName == null ||
                                !prefEntriesFullyMigrated(prefName, destPrefName)
                            ) {
                                protectedOrChangedItems += items.size
                                continue
                            }
                            val exactSiblings = prefSiblingFiles(prefName).filter(::existsNoFollow)
                            val previewNames = items.map { it.file.name }.toSet()
                            if (exactSiblings.map { it.name }.toSet() != previewNames || !items.all(::matchesDiskSnapshot)) {
                                protectedOrChangedItems += items.size
                                continue
                            }
                            if (!current()) {
                                protectedOrChangedItems += items.size
                                continue
                            }
                            try {
                                app.deleteSharedPreferences(prefName)
                            } catch (_: Exception) {
                                // Verified below by checking whether the files still exist on disk.
                            }
                            for (item in items) {
                                if (existsNoFollow(item.file) && matchesDiskSnapshot(item)) {
                                    if (!current()) {
                                        protectedOrChangedItems++
                                        continue
                                    }
                                    try {
                                        item.file.delete()
                                    } catch (_: Exception) {
                                        // Counted below as failed if still present.
                                    }
                                }
                                if (!existsNoFollow(item.file)) {
                                    removedItems++
                                    removedFileBytes += item.size
                                } else {
                                    failedItems++
                                }
                            }
                        }

                        // 2. Re-verify migrated PNG avatar files (exact parent dir + snapshot + streamed byte equality).
                        val plainFiles = reviewed.files.filter { it.prefName == null }
                        for (item in plainFiles) {
                            val target = item.verifiedActiveAvatarFile
                            val parent = item.file.parentFile
                            val verifiedSame =
                                if (target != null && activeAvatarDirNow != null && parent != null && parent in allowedAvatarDirs) {
                                    target.parentFile == activeAvatarDirNow &&
                                        matchesDiskSnapshot(item) &&
                                        try {
                                            regularFilesHaveSameBytes(item.file, target)
                                        } catch (_: IOException) {
                                            false
                                        }
                                } else {
                                    false
                                }
                            if (!current() || !verifiedSame) {
                                protectedOrChangedItems++
                                continue
                            }
                            val deleted =
                                try {
                                    item.file.delete()
                                } catch (_: Exception) {
                                    false
                                }
                            if (deleted && !existsNoFollow(item.file)) {
                                removedItems++
                                removedFileBytes += item.size
                            } else {
                                failedItems++
                            }
                        }

                        // 3. Prune strictly empty, non-symlink source avatar dirs & empty parent hash dirs.
                        val activeRoot =
                            runCatching { File(botAvatarsRoot, scopeHash(activeScope.key)).canonicalPath }.getOrNull()
                        val rootCanonical = runCatching { botAvatarsRoot.canonicalPath }.getOrNull()
                        if (rootCanonical != null && current()) {
                            val allowedEmptyDirs =
                                buildSet {
                                    for (avatarDir in allowedAvatarDirs) {
                                        runCatching { avatarDir.canonicalPath }.getOrNull()?.let(::add)
                                        avatarDir.parentFile?.let { parent ->
                                            runCatching { parent.canonicalPath }.getOrNull()?.let(::add)
                                        }
                                    }
                                }.filterNotTo(mutableSetOf()) { path ->
                                    path == rootCanonical ||
                                        !path.startsWith(rootCanonical + File.separator) ||
                                        (activeRoot != null && (path == activeRoot || path.startsWith(activeRoot + File.separator)))
                                }
                            for (dir in reviewed.emptyDirs) {
                                if (!current()) break
                                if (!existsNoFollow(dir) || Files.isSymbolicLink(dir.toPath()) || !dir.isDirectory) continue
                                val canonical = runCatching { dir.canonicalPath }.getOrNull() ?: continue
                                if (canonical !in allowedEmptyDirs) continue
                                if (dir.listFiles()?.isEmpty() == true) {
                                    if (!current()) break
                                    try {
                                        dir.delete()
                                    } catch (_: Exception) {
                                        // Best-effort empty dir cleanup only.
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // Re-verify and remove orphaned `last_run_id` inside ChatPreferences.writing lock.
            val orphan = reviewed.orphanedLastRun
            if (orphan != null) {
                if (!current() || orphan.chatFileName != activeScope.chatFile) {
                    protectedOrChangedItems++
                } else {
                    val chatPrefs = ChatPreferences.of(app.getSharedPreferences(activeScope.chatFile, Context.MODE_PRIVATE))
                    var eligible = false
                    var committed = false
                    chatPrefs.writing {
                        if (!current()) return@writing
                        val nowSnap = inspectOrphanedLastRunKey(activeScope.chatFile, chatPrefs.all)
                        if (nowSnap == null || nowSnap.rawValue != orphan.rawValue) return@writing
                        eligible = true
                        committed = chatPrefs.edit().remove("last_run_id").commit()
                    }
                    when {
                        !eligible -> protectedOrChangedItems++
                        committed -> {
                            removedItems++
                            removedLogicalBytes += orphan.logicalBytes
                        }
                        else -> failedItems++
                    }
                }
            }

            if (reviewed.draftCopies.isNotEmpty()) {
                val chat = ChatPreferences.of(app.getSharedPreferences(activeScope.chatFile, Context.MODE_PRIVATE))
                val result = chat.cleanDraftCopies(activeScope.chatFile, reviewed.draftCopies, current)
                removedItems += result.removedItems
                removedLogicalBytes += result.removedLogicalBytes
                protectedOrChangedItems += result.protectedOrChangedItems
                failedItems += result.failedItems
            }
            LegacyRecordsRemoval(
                removedItems = removedItems,
                protectedOrChangedItems = protectedOrChangedItems,
                failedItems = failedItems,
                removedFileBytes = removedFileBytes,
                removedLogicalBytes = removedLogicalBytes,
            )
        }

    private fun collectCompletedSourceFiles(
        scope: AccountStorageScope,
        existingPrefNames: Set<String>,
        activePrefMap: Map<String, String>,
        activeAvatarDir: File?,
        outFiles: MutableList<ReviewedLegacyFile>,
        outEmptyDirs: MutableList<File>,
    ): Boolean {
        var incomplete = false
        val prefEntries = migration.namespacePrefMap(scope, existingPrefNames)
        if (sharedPrefsDir.exists()) {
            if (!isRegularDir(sharedPrefsDir)) {
                incomplete = true
            } else {
                for ((kind, prefName) in prefEntries) {
                    if (!isVerifiableSimplePrefKind(kind)) continue
                    val candidates = prefSiblingFiles(prefName).filter(::existsNoFollow)
                    if (candidates.isEmpty()) continue
                    val destPrefName = activePrefMap[kind] ?: continue
                    if (!prefEntriesFullyMigrated(prefName, destPrefName)) continue
                    val prefReviewed = mutableListOf<ReviewedLegacyFile>()
                    var prefError = false
                    for (candidate in candidates) {
                        when (val meta = readFileMetadata(candidate, prefName = prefName, prefKind = kind)) {
                            is MetadataResult.Ok -> prefReviewed += meta.reviewed
                            MetadataResult.NotRegular -> Unit
                            MetadataResult.Error -> {
                                incomplete = true
                                prefError = true
                            }
                        }
                    }
                    if (!prefError) outFiles += prefReviewed
                }
            }
        }

        // Exact migrated PNG avatars inside source's active login dir matching bytes in activeScope.
        val sourceAvatarDir = migration.activeBotAvatarDir(scope)
        if (sourceAvatarDir != null && activeAvatarDir != null && existsNoFollow(sourceAvatarDir)) {
            if (!isRegularDir(sourceAvatarDir) || !isRegularDir(activeAvatarDir)) {
                incomplete = true
            } else {
                val children = sourceAvatarDir.listFiles()
                if (children == null) {
                    incomplete = true
                } else {
                    for (child in children) {
                        if (Files.isSymbolicLink(child.toPath())) {
                            incomplete = true
                            continue
                        }
                        if (!child.isFile || child.extension != "png" || !nativeProfileName.matches(child.nameWithoutExtension)) {
                            continue
                        }
                        val target = File(activeAvatarDir, child.name)
                        val sameBytes =
                            try {
                                regularFilesHaveSameBytes(child, target)
                            } catch (_: IOException) {
                                incomplete = true
                                false
                            }
                        if (!sameBytes) continue
                        when (val meta = readFileMetadata(child, verifiedActiveAvatarFile = target)) {
                            is MetadataResult.Ok -> outFiles += meta.reviewed
                            MetadataResult.NotRegular -> Unit
                            MetadataResult.Error -> incomplete = true
                        }
                    }
                    outEmptyDirs += sourceAvatarDir
                    sourceAvatarDir.parentFile?.let { outEmptyDirs += it }
                }
            }
        }
        return incomplete
    }

    private fun prefEntriesFullyMigrated(
        sourcePrefName: String,
        destPrefName: String,
    ): Boolean {
        val sourceAll = migration.readPrefSnapshot(sourcePrefName) ?: return false
        if (sourceAll.isEmpty()) return false
        val activeAll = migration.readPrefSnapshot(destPrefName) ?: return false
        return sourceAll.all { (key, value) -> activeAll.containsKey(key) && activeAll[key] == value }
    }

    private fun prefSiblingFiles(prefName: String): List<File> =
        listOf(File(sharedPrefsDir, "$prefName.xml"), File(sharedPrefsDir, "$prefName.xml.bak"))

    private fun existsNoFollow(file: File): Boolean = Files.exists(file.toPath(), LinkOption.NOFOLLOW_LINKS)

    private fun regularFilesHaveSameBytes(
        left: File,
        right: File,
    ): Boolean {
        if (!existsNoFollow(left) || !existsNoFollow(right)) return false
        val leftAttrs = Files.readAttributes(left.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        val rightAttrs = Files.readAttributes(right.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        if (!leftAttrs.isRegularFile || leftAttrs.isSymbolicLink || !rightAttrs.isRegularFile || rightAttrs.isSymbolicLink) {
            return false
        }
        if (leftAttrs.size() != rightAttrs.size()) return false
        left.inputStream().use { leftIn ->
            right.inputStream().use { rightIn ->
                val leftBuf = ByteArray(STREAM_BUFFER_BYTES)
                val rightBuf = ByteArray(STREAM_BUFFER_BYTES)
                while (true) {
                    val leftRead = readChunk(leftIn, leftBuf)
                    val rightRead = readChunk(rightIn, rightBuf)
                    if (leftRead != rightRead) return false
                    if (leftRead == 0) return true
                    for (i in 0 until leftRead) {
                        if (leftBuf[i] != rightBuf[i]) return false
                    }
                }
            }
        }
    }

    private fun readChunk(
        input: java.io.InputStream,
        buffer: ByteArray,
    ): Int {
        var total = 0
        while (total < buffer.size) {
            val count = input.read(buffer, total, buffer.size - total)
            if (count <= 0) break
            total += count
        }
        return total
    }

    private fun listSharedPrefNames(): Set<String>? {
        if (!sharedPrefsDir.exists()) return emptySet()
        if (!isRegularDir(sharedPrefsDir)) return null
        val names = sharedPrefsDir.list() ?: return null
        return names.mapNotNullTo(mutableSetOf()) { name ->
            val xml = name.removeSuffix(".bak")
            if (xml.endsWith(".xml")) xml.removeSuffix(".xml") else null
        }
    }

    private fun readFileMetadata(
        file: File,
        prefName: String? = null,
        prefKind: String? = null,
        verifiedActiveAvatarFile: File? = null,
    ): MetadataResult =
        try {
            val attrs = Files.readAttributes(file.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
            if (attrs.isSymbolicLink) {
                MetadataResult.Error
            } else if (!attrs.isRegularFile) {
                MetadataResult.NotRegular
            } else {
                MetadataResult.Ok(
                    ReviewedLegacyFile(
                        file = file,
                        category = LegacyRecordCategory.CompletedMigrationSources,
                        size = attrs.size(),
                        modified = attrs.lastModifiedTime().toMillis(),
                        fileKey = attrs.fileKey(),
                        prefName = prefName,
                        prefKind = prefKind,
                        verifiedActiveAvatarFile = verifiedActiveAvatarFile,
                    ),
                )
            }
        } catch (_: IOException) {
            MetadataResult.Error
        }

    private fun matchesDiskSnapshot(item: ReviewedLegacyFile): Boolean =
        try {
            val attrs = Files.readAttributes(item.file.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
            item.matches(attrs)
        } catch (_: IOException) {
            false
        }

    private fun isRegularDir(dir: File): Boolean = dir.isDirectory && !Files.isSymbolicLink(dir.toPath())

    companion object {
        private const val STREAM_BUFFER_BYTES = 8 * 1024
        private val VERIFIABLE_SIMPLE_PREF_KINDS =
            setOf(
                "avatars",
                "listening",
                "shelves",
                "templates",
                "personalAccess",
                "routineReplyDrafts",
                "subagentScrollAnchors",
                "deniedPhysicalSessions",
                "sessionDirectoryAccess",
                "sessionChoiceReviews",
                "scheduledDrafts",
                "results",
                "workspaces",
                "groups.index",
                "groups.history",
            )

        private fun isVerifiableSimplePrefKind(kind: String): Boolean =
            kind in VERIFIABLE_SIMPLE_PREF_KINDS ||
                kind.startsWith("branch:") ||
                kind.startsWith("log:") ||
                kind.startsWith("workspace:")

        internal fun scopeHash(key: String): String = UUID.nameUUIDFromBytes(key.trimEnd('/').toByteArray(Charsets.UTF_8)).toString()
    }
}
