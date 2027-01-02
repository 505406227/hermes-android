package app.hermes.android

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.util.UUID

internal const val PHONE_HOME = "/home/phone"
internal const val PHONE_FILE_LIMIT = 6 * 1024 * 1024

internal fun isSafeSharedFolderTreeUri(
    context: Context,
    uri: Uri,
): Boolean {
    if (uri.scheme != ContentResolver.SCHEME_CONTENT) return false
    val authority = uri.authority?.takeIf { it.isNotBlank() } ?: return false
    if (!DocumentsContract.isTreeUri(uri)) return false
    val pkg = context.packageName
    if (authority == pkg || authority.startsWith("$pkg.")) return false
    return true
}

internal class FolderProblem(
    val notice: String,
    val reason: String,
    val nameIssue: PhoneNameIssue? = null,
) : IOException(reason)

internal fun phonePath(path: String): Boolean =
    path.isNotEmpty() &&
        path.length <= 2048 &&
        path.split('/').let { parts ->
            parts.size <= 32 &&
                parts.all {
                    it.isNotBlank() &&
                        it.length <= 255 &&
                        it != "." &&
                        it != ".." &&
                        it.none { c -> c.isISOControl() || c == '\\' || c in '\u202a'..'\u202e' || c in '\u2066'..'\u2069' }
                }
        }

internal data class PhoneFolder(
    val owner: String,
    val profile: String,
    val uri: Uri,
    val label: String,
    val deviceId: String,
    val edit: Boolean,
    val revision: String,
    val siteKey: String,
) {
    override fun toString() = "PhoneFolder(redacted)"
}

internal fun folderMatchesSiteOrigin(
    siteKey: String,
    serverOrigin: String?,
): Boolean {
    val normalized = serverOrigin?.trim()?.removeSuffix("/")?.takeIf { it.isNotBlank() } ?: return true
    return siteKey == phoneTextDigest(normalized) || siteKey == phoneTextDigest("$normalized/")
}

internal fun rawSiteMatchesOrigin(
    entrySiteKey: String,
    serverOrigin: String,
): Boolean {
    val normalized = serverOrigin.trim().removeSuffix("/")
    if (normalized.isEmpty()) return false
    return entrySiteKey.trim().removeSuffix("/") == normalized
}

internal fun selectEffectiveFilesGrantForSync(
    store: MobileGrantStore,
    subject: MobileGrantSubject,
    nowWallMs: Long,
): MobileCapabilityGrant? {
    val activeFiles =
        store
            .activeGrantsFor(subject, nowWallMs)
            .filter { it.capability == MobileCapability.FILES && it.subject.matches(subject) }
    if (activeFiles.any {
            it.duration == MobileGrantDuration.DENY ||
                (it.isPermittingAt(nowWallMs) && it.dataScope.fileAccessTier == FileAccessTier.DENIED)
        }
    ) {
        return null
    }
    return activeFiles
        .filter {
            it.isPermittingAt(nowWallMs) &&
                (
                    it.dataScope.fileAccessTier == FileAccessTier.ALL_FILES ||
                        (
                            it.dataScope.fileAccessTier == FileAccessTier.SPECIFIC_FOLDERS &&
                                it.dataScope.fileRoots.isNotEmpty()
                        )
                )
        }.maxByOrNull { it.createdAtWallMs }
}

internal fun resolveBridgeFolderSelection(
    storedUri: String?,
    authorizedRoots: Set<String>,
    requestedRootUri: String? = null,
): String? {
    if (requestedRootUri != null) {
        return requestedRootUri.takeIf { it in authorizedRoots }
    }
    if (storedUri != null) {
        // Automation explicitly points at storedUri; never silently fall back to another authorized root.
        return storedUri.takeIf { it in authorizedRoots }
    }
    return authorizedRoots.singleOrNull()
}

internal fun resolveRootForRequestPath(
    selectedRoots: List<PersistedFolderGrant>,
    storedRootUri: String?,
    requestPath: String?,
    serverOrigin: String,
    grant: MobileCapabilityGrant,
    nowWallMs: Long = System.currentTimeMillis(),
): PersistedFolderGrant? {
    if (!grant.isPermittingAt(nowWallMs)) return null
    if (grant.dataScope.fileAccessTier != FileAccessTier.SPECIFIC_FOLDERS) return null
    val authorized =
        selectedRoots.filter { entry ->
            rawSiteMatchesOrigin(entry.siteKey, serverOrigin) &&
                entry.treeUri in grant.dataScope.fileRoots
        }
    if (authorized.isEmpty()) return null
    val firstSegment =
        requestPath
            ?.trim()
            ?.trimStart('/')
            ?.substringBefore('/')
            ?.takeIf { it.isNotBlank() && it != "." && it != ".." }
    if (firstSegment != null) {
        val labelMatches =
            authorized.filter { entry ->
                entry.label.trim().equals(firstSegment, ignoreCase = true)
            }
        if (labelMatches.size == 1) {
            return resolveAuthorizedRoot(authorized, grant, labelMatches.single().treeUri, serverOrigin, nowWallMs)
        }
    }
    val chosenUri = resolveBridgeFolderSelection(storedRootUri, grant.dataScope.fileRoots, requestedRootUri = null) ?: return null
    return resolveAuthorizedRoot(authorized, grant, chosenUri, serverOrigin, nowWallMs)
}

internal fun downgradeAllMultiFoldersForOrigin(
    multi: MultiFolderStorageManager,
    owner: String,
    profile: String,
    serverOrigin: String,
) {
    val writableEntries =
        multi
            .listFolders(owner, profile)
            .filter { rawSiteMatchesOrigin(it.siteKey, serverOrigin) && it.writable }
    for (entry in writableEntries) {
        val downgraded =
            try {
                multi.downgradeFolderToReadOnly(entry.id)
            } catch (error: Exception) {
                throw IllegalStateException("无法将共享文件夹降为只读，已中止操作。", error)
            }
        if (downgraded == null || downgraded.writable) {
            throw IllegalStateException("无法将共享文件夹降为只读，已中止操作。")
        }
    }
}

internal fun stripWriteOperationsFromFilesGrants(
    store: MobileGrantStore,
    coordinator: MobileExecutionCoordinator,
    subject: MobileGrantSubject,
    nowWallMs: Long = System.currentTimeMillis(),
) {
    val fileGrants =
        store
            .activeGrantsFor(subject, nowWallMs)
            .filter { it.capability == MobileCapability.FILES && it.duration != MobileGrantDuration.DENY }
    for (grant in fileGrants) {
        val readOnlyOps = grant.allowedOperations.filterNot { it == MobileOperationType.CREATE || it == MobileOperationType.UPDATE }.toSet()
        if (readOnlyOps == grant.allowedOperations) continue
        if (readOnlyOps.isEmpty()) {
            coordinator.revokeGrant(subject, grant.grantId, nowWallMs)
        } else {
            coordinator.updateGrant(grant.copy(allowedOperations = readOnlyOps), nowWallMs)
        }
    }
}

internal fun stripWriteOperationsForOrigin(
    store: MobileGrantStore,
    coordinator: MobileExecutionCoordinator,
    owner: String,
    profile: String,
    serverOrigin: String,
    nowWallMs: Long = System.currentTimeMillis(),
) {
    val normalized = serverOrigin.trim().removeSuffix("/")
    val subjects =
        store
            .registeredSubjects()
            .filter {
                it.accountIdentity == owner &&
                    it.botProfile == profile &&
                    it.normalizedOrigin == normalized
            }
    for (subject in subjects) {
        stripWriteOperationsFromFilesGrants(store, coordinator, subject, nowWallMs)
    }
}

internal fun stagedFolderRootsToReleaseAfterSave(
    stagedRoots: Collection<String>,
    savedGrant: MobileCapabilityGrant?,
    store: MobileGrantStore,
    subject: MobileGrantSubject,
    nowWallMs: Long,
    saveAndSyncSucceeded: Boolean,
    persistedMultiRoots: Set<String> = emptySet(),
): List<String> {
    if (!saveAndSyncSucceeded) return emptyList()
    val referencedByLiveGrants =
        store
            .activeGrantsFor(subject, nowWallMs)
            .filter { it.capability == MobileCapability.FILES && it.duration != MobileGrantDuration.DENY }
            .flatMapTo(mutableSetOf()) { it.dataScope.fileRoots }
    val protectedRoots =
        buildSet {
            addAll(referencedByLiveGrants)
            if (savedGrant != null &&
                savedGrant.duration != MobileGrantDuration.DENY &&
                savedGrant.dataScope.fileAccessTier == FileAccessTier.SPECIFIC_FOLDERS
            ) {
                addAll(savedGrant.dataScope.fileRoots)
            }
            if (savedGrant != null &&
                savedGrant.duration != MobileGrantDuration.DENY &&
                savedGrant.dataScope.fileAccessTier == FileAccessTier.ALL_FILES
            ) {
                addAll(persistedMultiRoots)
            }
        }
    return stagedRoots.distinct().filterNot { it in protectedRoots }
}

internal data class GrantEditorCommitState(
    val committedGrantId: String? = null,
    val createdNewGrant: Boolean = false,
    val committedGrantSnapshot: MobileCapabilityGrant? = null,
    val expectedGeneration: Long? = null,
    val lastError: String? = null,
    val preExistingMultiIds: Set<String>? = null,
)

internal data class GrantEditorSaveOutcome(
    val state: GrantEditorCommitState,
    val succeeded: Boolean,
    val grantSaved: Boolean,
)

internal fun commitGrantSaveWithSync(
    store: MobileGrantStore,
    coordinator: MobileExecutionCoordinator,
    subject: MobileGrantSubject,
    capability: MobileCapability,
    updated: MobileCapabilityGrant,
    priorState: GrantEditorCommitState,
    hadExistingGrant: Boolean,
    nowWallMs: Long,
    snapshotMultiIds: (() -> Set<String>)? = null,
    syncFolder: (MobileCapabilityGrant?) -> Result<Unit>,
): GrantEditorSaveOutcome {
    val targetGrantId = priorState.committedGrantId ?: updated.grantId
    val normalizedUpdated = if (updated.grantId == targetGrantId) updated else updated.copy(grantId = targetGrantId)
    val savedGrant =
        try {
            coordinator.updateGrant(normalizedUpdated, nowWallMs, priorState.expectedGeneration).first
        } catch (_: Exception) {
            return GrantEditorSaveOutcome(
                state = priorState.copy(lastError = "未能保存，请核对配对和访问权限后重试。"),
                succeeded = false,
                grantSaved = priorState.committedGrantId != null,
            )
        }
    val nextGen = store.subjectGenerationFor(subject)
    val preIds = priorState.preExistingMultiIds ?: if (capability == MobileCapability.FILES) snapshotMultiIds?.invoke() else null
    val savedState =
        GrantEditorCommitState(
            committedGrantId = savedGrant.grantId,
            createdNewGrant = priorState.createdNewGrant || !hadExistingGrant,
            committedGrantSnapshot = savedGrant,
            expectedGeneration = nextGen,
            lastError = null,
            preExistingMultiIds = preIds,
        )
    if (capability == MobileCapability.FILES) {
        val effective = selectEffectiveFilesGrantForSync(store, subject, nowWallMs)
        val syncRes = syncFolder(effective)
        if (syncRes.isFailure) {
            val syncReason = syncRes.exceptionOrNull()?.message ?: "共享文件夹状态同步失败，请重新核对。"
            return GrantEditorSaveOutcome(
                state = savedState.copy(lastError = "授权规则已保存，但文件夹同步失败：$syncReason"),
                succeeded = false,
                grantSaved = true,
            )
        }
    }
    return GrantEditorSaveOutcome(
        state = savedState,
        succeeded = true,
        grantSaved = true,
    )
}

internal fun rollbackUnmodifiedFirstTimeGrant(
    store: MobileGrantStore,
    coordinator: MobileExecutionCoordinator,
    subject: MobileGrantSubject,
    state: GrantEditorCommitState,
    nowWallMs: Long,
): Boolean {
    if (!state.createdNewGrant) return false
    val committedId = state.committedGrantId ?: return false
    val snapshot = state.committedGrantSnapshot ?: return false
    val current = store.grantById(subject, committedId) ?: return false
    if (current != snapshot || current.isRevoked) return false
    coordinator.revokeGrant(subject, committedId, nowWallMs)
    return true
}

internal fun cleanupNewlyAddedMultiEntriesOnRollback(
    multi: MultiFolderStorageManager,
    store: MobileGrantStore,
    owner: String,
    profile: String,
    serverOrigin: String,
    preExistingIds: Set<String>,
    nowWallMs: Long,
    releaseUnusedUri: (String) -> Unit = {},
): List<String> {
    val normalizedOrigin = serverOrigin.trim().removeSuffix("/")
    val liveRoots =
        store
            .registeredSubjects()
            .filter {
                it.accountIdentity == owner &&
                    it.botProfile == profile &&
                    it.normalizedOrigin == normalizedOrigin
            }.flatMapTo(mutableSetOf()) { subject ->
                store
                    .activeGrantsFor(subject, nowWallMs)
                    .filter { it.capability == MobileCapability.FILES && it.duration != MobileGrantDuration.DENY }
                    .flatMap { it.dataScope.fileRoots }
            }
    val addedEntries =
        multi
            .listFolders(owner, profile)
            .filter { rawSiteMatchesOrigin(it.siteKey, normalizedOrigin) && it.id !in preExistingIds }
    val removedUris = mutableListOf<String>()
    for (entry in addedEntries) {
        if (entry.treeUri in liveRoots) continue
        val revoked = runCatching { multi.revokeFolder(entry.id) }.getOrDefault(false)
        if (revoked) {
            removedUris.add(entry.treeUri)
            val stillInMulti = multi.listFolders(owner, profile).any { it.treeUri == entry.treeUri }
            if (!stillInMulti) {
                runCatching { releaseUnusedUri(entry.treeUri) }
            }
        }
    }
    return removedUris
}

internal data class EffectiveFolderPanelState(
    val isEnabled: Boolean,
    val label: String,
    val canEdit: Boolean,
    val authorizedCount: Int,
    val singleFolder: PhoneFolder? = null,
)

internal fun summarizeEffectiveFolderPanelState(
    binding: PhoneBridgeFolderBinding?,
    storedFallback: PhoneFolder?,
): EffectiveFolderPanelState {
    if (binding != null) {
        if (binding.mountedRoots.isNotEmpty()) {
            val names = binding.mountedRoots.joinToString("、") { it.mountName }
            return EffectiveFolderPanelState(
                isEnabled = true,
                label = "${binding.mountedRoots.size} 个文件夹（$names）",
                canEdit = binding.mountedRoots.any { it.folder.edit },
                authorizedCount = binding.mountedRoots.size,
                singleFolder = null,
            )
        }
        return EffectiveFolderPanelState(
            isEnabled = true,
            label = binding.primary.label,
            canEdit = binding.primary.edit,
            authorizedCount = 1,
            singleFolder = binding.primary,
        )
    }
    if (storedFallback != null) {
        return EffectiveFolderPanelState(
            isEnabled = true,
            label = storedFallback.label,
            canEdit = storedFallback.edit,
            authorizedCount = 1,
            singleFolder = storedFallback,
        )
    }
    return EffectiveFolderPanelState(
        isEnabled = false,
        label = "",
        canEdit = false,
        authorizedCount = 0,
        singleFolder = null,
    )
}

internal fun bridgeMultiEntryAllowsOrigin(
    multiEntries: List<PersistedFolderGrant>,
    chosenUri: String,
    siteOrigin: String,
    resolvedRoot: PersistedFolderGrant?,
): Boolean {
    val entriesForUri = multiEntries.filter { it.treeUri == chosenUri }
    val hasMatchingOrigin = entriesForUri.any { rawSiteMatchesOrigin(it.siteKey, siteOrigin) }
    val hasOtherOrigin = entriesForUri.any { it.siteKey.isNotBlank() && !rawSiteMatchesOrigin(it.siteKey, siteOrigin) }
    if (hasOtherOrigin && (!hasMatchingOrigin || resolvedRoot == null)) return false
    if (entriesForUri.isNotEmpty() && resolvedRoot == null) return false
    if (multiEntries.any { rawSiteMatchesOrigin(it.siteKey, siteOrigin) } && resolvedRoot == null) return false
    return true
}

internal fun effectiveBridgeFolderEdit(
    storedEdit: Boolean,
    wantsWrite: Boolean,
    multiEntries: List<PersistedFolderGrant>,
    targetUri: String,
    siteOrigin: String,
): Boolean {
    if (!storedEdit || !wantsWrite) return false
    val entriesForUri = multiEntries.filter { it.treeUri == targetUri }
    val matchingOriginEntry = entriesForUri.firstOrNull { rawSiteMatchesOrigin(it.siteKey, siteOrigin) }
    if (matchingOriginEntry != null) return matchingOriginEntry.writable
    // Restrict implicit writable fallback strictly to legacy entries with blank siteKey and writable=true (or absent).
    return entriesForUri.all { it.siteKey.isBlank() && it.writable }
}

internal data class PhoneMountedRoot(
    val mountName: String,
    val folder: PhoneFolder,
) {
    override fun toString() = "PhoneMountedRoot(redacted)"
}

internal data class PhoneBridgeFolderBinding(
    val primary: PhoneFolder,
    val mountedRoots: List<PhoneMountedRoot> = emptyList(),
) {
    override fun toString() = "PhoneBridgeFolderBinding(redacted)"
}

internal fun assignUniqueMountNames(entries: List<PersistedFolderGrant>): List<Pair<String, PersistedFolderGrant>> {
    val sorted = entries.sortedBy { it.id }
    val counts = mutableMapOf<String, Int>()
    val used = mutableSetOf<String>()
    return sorted.map { entry ->
        val raw =
            entry.label
                .trim()
                .replace('/', '_')
                .replace('\\', '_')
        val base =
            raw
                .takeIf { it.isNotEmpty() && it != "." && it != ".." && phonePath(it) }
                ?: "folder"
        val total = (counts[base.lowercase()] ?: 0) + 1
        counts[base.lowercase()] = total
        var candidate = if (total == 1) base else "${base}_$total"
        var suffix = total
        while (!used.add(candidate.lowercase())) {
            suffix++
            candidate = "${base}_$suffix"
        }
        candidate to entry
    }
}

internal fun resolveMountPrefix(
    mountNames: Collection<String>,
    virtualPath: String?,
): Pair<String, String?>? {
    if (mountNames.isEmpty() || virtualPath == null) return null
    val trimmed = virtualPath.trimStart('/')
    if (trimmed.isEmpty()) return null
    val mountName = trimmed.substringBefore('/')
    val matched = mountNames.singleOrNull { it == mountName } ?: return null
    if (!trimmed.contains('/')) {
        return matched to null
    }
    val rest = trimmed.substringAfter('/').takeIf { it.isNotBlank() && phonePath(it) } ?: return null
    return matched to rest
}

internal fun resolveMountedTarget(
    binding: PhoneBridgeFolderBinding,
    virtualPath: String?,
): Pair<PhoneFolder, String?>? {
    if (binding.mountedRoots.isEmpty()) {
        return binding.primary to virtualPath
    }
    val (mountName, rest) =
        resolveMountPrefix(binding.mountedRoots.map { it.mountName }, virtualPath) ?: return null
    val matched = binding.mountedRoots.singleOrNull { it.mountName == mountName } ?: return null
    return matched.folder to rest
}

internal fun resolveMountedChildWrite(
    mountedRoots: List<PhoneMountedRoot>,
    virtualPath: String,
): Pair<PhoneMountedRoot, String>? {
    if (mountedRoots.isEmpty()) return null
    val (mountName, rest) =
        resolveMountPrefix(mountedRoots.map { it.mountName }, virtualPath) ?: return null
    if (rest == null) return null
    val mount = mountedRoots.singleOrNull { it.mountName == mountName } ?: return null
    return mount to rest
}

internal enum class MultiRootPolicyStrength(
    val rank: Int,
) {
    AUTO(0),
    PROMPT(1),
    DENY(2),
}

internal fun classifyPhoneFileDecision(decision: PhoneFileAccessDecision): MultiRootPolicyStrength =
    when (decision) {
        is PhoneFileAccessDecision.AllowAutonomous -> MultiRootPolicyStrength.AUTO
        is PhoneFileAccessDecision.PromptUser -> MultiRootPolicyStrength.PROMPT
        is PhoneFileAccessDecision.Deny -> MultiRootPolicyStrength.DENY
    }

internal fun strictestMultiRootDecision(decisions: List<PhoneFileAccessDecision>): PhoneFileAccessDecision {
    require(decisions.isNotEmpty()) { "At least one root decision is required" }
    return decisions.maxBy { classifyPhoneFileDecision(it).rank }
}

internal fun evaluateUnscopedMultiRootDecisions(
    roots: List<Pair<String, Boolean>>,
    access: PhoneFileRequest,
    policyContext: PhoneFilePolicyContext,
    sessionIdOverride: String? = null,
): PhoneFileAccessDecision {
    require(roots.isNotEmpty()) { "At least one mounted root is required" }
    val decisions =
        roots.map { (rootUri, editable) ->
            val scopedAccess = if (editable) access else access.withWritable(false)
            evaluatePhoneFileAccess(
                folderRoot = rootUri,
                folderEditable = editable,
                access = scopedAccess,
                policyContext = policyContext,
                sessionIdOverride = sessionIdOverride,
            )
        }
    val winner = strictestMultiRootDecision(decisions)
    if (winner !is PhoneFileAccessDecision.AllowAutonomous) {
        for (decision in decisions) {
            if (decision is PhoneFileAccessDecision.AllowAutonomous) {
                policyContext.coordinator.stopExecution(decision.handle.entryId, policyContext.nowWallMs())
            }
        }
    }
    return winner
}

internal fun resolveAuthorizedRoot(
    selectedRoots: List<PersistedFolderGrant>,
    grant: MobileCapabilityGrant,
    requestedRootUri: String?,
    serverOrigin: String,
    nowWallMs: Long = System.currentTimeMillis(),
): PersistedFolderGrant? {
    if (!grant.isPermittingAt(nowWallMs)) return null
    if (grant.dataScope.fileAccessTier != FileAccessTier.SPECIFIC_FOLDERS) return null
    val authorized =
        selectedRoots.filter { entry ->
            rawSiteMatchesOrigin(entry.siteKey, serverOrigin) &&
                entry.treeUri in grant.dataScope.fileRoots
        }
    if (requestedRootUri != null) {
        return authorized.singleOrNull { it.treeUri == requestedRootUri }
    }
    return authorized.singleOrNull()
}

internal fun alignMultiFolderEntries(
    multi: MultiFolderStorageManager,
    owner: String,
    profile: String,
    selectedUri: String,
    selectedLabel: String,
    selectedEditable: Boolean,
    site: String,
) {
    if (site.isBlank()) {
        throw IllegalStateException("缺少服务器地址，无法同步共享文件夹状态。")
    }
    val existingEntries = multi.listFolders(owner, profile).filter { rawSiteMatchesOrigin(it.siteKey, site) }
    val match = existingEntries.firstOrNull { it.treeUri == selectedUri }
    if (match != null && match.writable && !selectedEditable) {
        val downgraded =
            try {
                multi.downgradeFolderToReadOnly(match.id)
            } catch (error: Exception) {
                throw IllegalStateException("无法将共享文件夹降为只读，已中止同步。", error)
            }
        if (downgraded == null || downgraded.writable) {
            throw IllegalStateException("无法将共享文件夹降为只读，已中止同步。")
        }
    } else if (match == null || match.writable != selectedEditable) {
        try {
            multi.grantFolder(
                owner = owner,
                profile = profile,
                treeUri = selectedUri,
                label = selectedLabel,
                writable = selectedEditable,
                siteKey = site,
                allowBatchWrites = false,
            )
        } catch (error: Exception) {
            throw IllegalStateException("无法同步共享文件夹授权。", error)
        }
    }
}

internal data class EffectiveFilesBridgeScope(
    val authorizedRoots: Set<String>,
    val writableRoots: Set<String>,
    val siteOrigin: String,
    val newestPermittingGrant: MobileCapabilityGrant,
    val allFilesGranted: Boolean = false,
    val allFilesWritable: Boolean = false,
)

internal fun resolveEffectiveFilesBridgeScope(
    activeFilesGrants: List<MobileCapabilityGrant>,
    nowWallMs: Long,
    normalizedOrigin: String?,
    hasAllFilesOsPermission: Boolean = false,
): EffectiveFilesBridgeScope? {
    if (activeFilesGrants.any {
            it.duration == MobileGrantDuration.DENY ||
                (it.isPermittingAt(nowWallMs) && it.dataScope.fileAccessTier == FileAccessTier.DENIED)
        }
    ) {
        return null
    }
    val specificPermittingGrants =
        activeFilesGrants.filter {
            it.isPermittingAt(nowWallMs) &&
                it.dataScope.fileAccessTier == FileAccessTier.SPECIFIC_FOLDERS &&
                it.dataScope.fileRoots.isNotEmpty()
        }
    val allFilesPermittingGrants =
        if (hasAllFilesOsPermission) {
            activeFilesGrants.filter {
                it.isPermittingAt(nowWallMs) &&
                    it.dataScope.fileAccessTier == FileAccessTier.ALL_FILES
            }
        } else {
            emptyList()
        }
    val permittingGrants = specificPermittingGrants + allFilesPermittingGrants
    if (permittingGrants.isEmpty()) return null
    val authorizedRoots = linkedSetOf<String>()
    val writableRoots = mutableSetOf<String>()
    for (grant in specificPermittingGrants) {
        val ops = grant.effectiveSupportedOperations()
        val allowsWrite = MobileOperationType.CREATE in ops || MobileOperationType.UPDATE in ops
        for (root in grant.dataScope.fileRoots) {
            authorizedRoots.add(root)
            if (allowsWrite) writableRoots.add(root)
        }
    }
    val allFilesGranted = allFilesPermittingGrants.isNotEmpty()
    val allFilesWritable =
        allFilesPermittingGrants.any { grant ->
            val ops = grant.effectiveSupportedOperations()
            MobileOperationType.CREATE in ops || MobileOperationType.UPDATE in ops
        }
    val newest = permittingGrants.maxBy { it.createdAtWallMs }
    val origin = normalizedOrigin ?: newest.subject.normalizedOrigin
    return EffectiveFilesBridgeScope(
        authorizedRoots = authorizedRoots,
        writableRoots = writableRoots,
        siteOrigin = origin,
        newestPermittingGrant = newest,
        allFilesGranted = allFilesGranted,
        allFilesWritable = allFilesWritable,
    )
}

internal fun syncMultiFolderRootsForGrant(
    multi: MultiFolderStorageManager,
    owner: String,
    profile: String,
    grant: MobileCapabilityGrant,
    site: String,
    hasOsWritePermission: (String) -> Boolean,
    writableRegrantRoots: Set<String> = emptySet(),
) {
    if (site.isBlank()) {
        throw IllegalStateException("缺少服务器地址，无法同步共享文件夹状态。")
    }
    val desiredRoots =
        if (grant.dataScope.fileAccessTier == FileAccessTier.SPECIFIC_FOLDERS) {
            grant.dataScope.fileRoots
        } else {
            emptySet()
        }
    val effectiveOps = grant.effectiveSupportedOperations()
    val grantAllowsWrite = MobileOperationType.CREATE in effectiveOps || MobileOperationType.UPDATE in effectiveOps
    val existingEntries = multi.listFolders(owner, profile).filter { rawSiteMatchesOrigin(it.siteKey, site) }
    val existingUris = existingEntries.mapTo(mutableSetOf()) { it.treeUri }
    val newlyAddedIds = mutableListOf<String>()

    // Phase 1: add new desired roots FIRST so existing folders remain intact if an addition fails.
    for (rootUri in desiredRoots) {
        if (rootUri in existingUris) continue
        val writable = grantAllowsWrite && hasOsWritePermission(rootUri)
        val created =
            try {
                multi.grantFolder(
                    owner = owner,
                    profile = profile,
                    treeUri = rootUri,
                    label = persistedSafFolderLabel(rootUri),
                    writable = writable,
                    siteKey = site,
                    allowBatchWrites = false,
                )
            } catch (error: Exception) {
                newlyAddedIds.forEach { id -> runCatching { multi.revokeFolder(id) } }
                throw IllegalStateException("无法同步共享文件夹授权。", error)
            }
        newlyAddedIds.add(created.id)
    }

    // Phase 2: apply permission updates on kept entries before removing obsolete entries.
    for (entry in existingEntries) {
        if (entry.treeUri !in desiredRoots) continue
        // Never widen an existing read-only root to writable on a mode-only edit or sibling addition.
        if (entry.writable && !grantAllowsWrite) {
            val downgraded =
                try {
                    multi.downgradeFolderToReadOnly(entry.id)
                } catch (error: Exception) {
                    newlyAddedIds.forEach { id -> runCatching { multi.revokeFolder(id) } }
                    throw IllegalStateException("无法将共享文件夹降为只读，已中止同步。", error)
                }
            if (downgraded == null || downgraded.writable) {
                newlyAddedIds.forEach { id -> runCatching { multi.revokeFolder(id) } }
                throw IllegalStateException("无法将共享文件夹降为只读，已中止同步。")
            }
        } else if (!entry.writable && grantAllowsWrite && entry.treeUri in writableRegrantRoots && hasOsWritePermission(entry.treeUri)) {
            // Explicit re-pick / re-grant of this root upgrades it without widening untouched siblings.
            try {
                multi.grantFolder(
                    owner = owner,
                    profile = profile,
                    treeUri = entry.treeUri,
                    label = entry.label,
                    writable = true,
                    siteKey = site,
                    allowBatchWrites = false,
                )
            } catch (error: Exception) {
                newlyAddedIds.forEach { id -> runCatching { multi.revokeFolder(id) } }
                throw IllegalStateException("无法更新共享文件夹写入权限。", error)
            }
        }
    }

    // Phase 3: remove obsolete entries only after all new additions and updates committed cleanly.
    for (entry in existingEntries) {
        if (entry.treeUri in desiredRoots) continue
        val revoked =
            try {
                multi.revokeFolder(entry.id)
            } catch (error: Exception) {
                throw IllegalStateException("无法收回旧的共享文件夹授权。", error)
            }
        if (!revoked) {
            throw IllegalStateException("无法收回旧的共享文件夹授权。")
        }
    }
}

internal class AllFilesMultiSyncRollback(
    val newlyAddedIds: List<String>,
    val upgradedEntries: List<PersistedFolderGrant>,
    val downgradedEntries: List<PersistedFolderGrant>,
) {
    fun rollback(
        multi: MultiFolderStorageManager,
        owner: String,
        profile: String,
        site: String,
    ) {
        for (entry in upgradedEntries) {
            runCatching { multi.downgradeFolderToReadOnly(entry.id) }
        }
        for (entry in downgradedEntries) {
            runCatching {
                multi.grantFolder(
                    owner = owner,
                    profile = profile,
                    treeUri = entry.treeUri,
                    label = entry.label,
                    writable = true,
                    siteKey = site,
                    maxFileBytes = entry.maxFileBytes,
                    allowBatchWrites = entry.allowBatchWrites,
                )
            }
        }
        for (id in newlyAddedIds) {
            runCatching { multi.revokeFolder(id) }
        }
    }
}

internal fun syncMultiFolderRootsForAllFilesGrant(
    multi: MultiFolderStorageManager,
    owner: String,
    profile: String,
    grant: MobileCapabilityGrant,
    site: String,
    hasOsWritePermission: (String) -> Boolean,
    regrantedWritableRoots: Set<String> = emptySet(),
): AllFilesMultiSyncRollback {
    if (site.isBlank()) {
        throw IllegalStateException("缺少服务器地址，无法同步共享文件夹状态。")
    }
    val effectiveOps = grant.effectiveSupportedOperations()
    val wantsWrite = MobileOperationType.CREATE in effectiveOps || MobileOperationType.UPDATE in effectiveOps
    val newlyAddedIds = mutableListOf<String>()
    val upgradedEntries = mutableListOf<PersistedFolderGrant>()
    val downgradedEntries = mutableListOf<PersistedFolderGrant>()
    try {
        if (regrantedWritableRoots.isNotEmpty()) {
            val existingEntries =
                multi
                    .listFolders(owner, profile)
                    .filter { rawSiteMatchesOrigin(it.siteKey, site) }
            for (rootUri in regrantedWritableRoots) {
                val existing = existingEntries.firstOrNull { it.treeUri == rootUri }
                val writable = wantsWrite && hasOsWritePermission(rootUri)
                if (existing == null) {
                    val created =
                        multi.grantFolder(
                            owner = owner,
                            profile = profile,
                            treeUri = rootUri,
                            label = persistedSafFolderLabel(rootUri),
                            writable = writable,
                            siteKey = site,
                            allowBatchWrites = false,
                        )
                    newlyAddedIds.add(created.id)
                } else if (!existing.writable && writable) {
                    multi.grantFolder(
                        owner = owner,
                        profile = profile,
                        treeUri = rootUri,
                        label = existing.label,
                        writable = true,
                        siteKey = site,
                        maxFileBytes = existing.maxFileBytes,
                        allowBatchWrites = existing.allowBatchWrites,
                    )
                    upgradedEntries.add(existing)
                }
            }
        }
        if (!wantsWrite) {
            val writableEntries =
                multi
                    .listFolders(owner, profile)
                    .filter { rawSiteMatchesOrigin(it.siteKey, site) && it.writable }
            for (entry in writableEntries) {
                val downgraded =
                    try {
                        multi.downgradeFolderToReadOnly(entry.id)
                    } catch (error: Exception) {
                        throw IllegalStateException("无法将共享文件夹降为只读，已中止操作。", error)
                    }
                if (downgraded == null || downgraded.writable) {
                    throw IllegalStateException("无法将共享文件夹降为只读，已中止操作。")
                }
                downgradedEntries.add(entry)
            }
        }
    } catch (error: Throwable) {
        AllFilesMultiSyncRollback(newlyAddedIds, upgradedEntries, downgradedEntries)
            .rollback(multi, owner, profile, site)
        if (error is Exception) {
            throw IllegalStateException("无法同步共享文件夹授权。", error)
        }
        throw error
    }
    return AllFilesMultiSyncRollback(newlyAddedIds, upgradedEntries, downgradedEntries)
}

internal fun canUseStoredFolderForOrigin(
    stored: PhoneFolder?,
    serverOrigin: String?,
): Boolean {
    if (stored == null) return false
    return folderMatchesSiteOrigin(stored.siteKey, serverOrigin)
}

/** Grants are per server, account and bot. Never put a tree URI into the model context or a backup. */
internal class PhoneFolders(
    context: Context,
) {
    private val app = context.applicationContext
    private val multi by lazy { MultiFolderStorageManager(AndroidStorageGrantBackend(app)) }
    private val prefs = context.getSharedPreferences("phone_bot_folders", Context.MODE_PRIVATE)
    private val resolver = context.contentResolver

    fun folder(
        owner: String,
        profile: String,
        serverOrigin: String? = null,
    ): PhoneFolder? =
        runCatching {
            val saved = JSONObject(prefs.getString(key(owner, profile), null) ?: return null)
            if (saved.optString("owner") != phoneTextDigest(owner)) return null
            val savedProfile = saved.optString("profile")
            if (savedProfile.isNotEmpty() && savedProfile != profile) return null
            val siteKey = saved.getString("site")
            if (!folderMatchesSiteOrigin(siteKey, serverOrigin)) return null
            val uri = Uri.parse(saved.getString("tree"))
            if (!isSafeSharedFolderTreeUri(app, uri)) return null
            PhoneFolder(
                owner,
                profile,
                uri,
                saved.getString("label"),
                saved.getString("id"),
                saved.getBoolean("edit"),
                saved.getString("revision"),
                siteKey,
            )
        }.getOrNull()

    fun current(value: PhoneFolder): Boolean =
        folder(value.owner, value.profile) == value &&
            resolver.persistedUriPermissions.any {
                it.uri == value.uri && it.isReadPermission && (!value.edit || it.isWritePermission)
            }

    fun choose(
        owner: String,
        profile: String,
        tree: Uri,
        edit: Boolean,
        site: String,
        valid: () -> Boolean,
    ): PhoneFolder {
        require(site.isNotBlank() && owner.isNotBlank() && profile.isNotBlank())
        require(isSafeSharedFolderTreeUri(app, tree)) { "不允许选择应用私有目录，请选择外部共享文件夹。" }
        val mask = Intent.FLAG_GRANT_READ_URI_PERMISSION or if (edit) Intent.FLAG_GRANT_WRITE_URI_PERMISSION else 0
        return synchronized(lock) {
            check(valid())
            val old = folder(owner, profile)
            resolver.takePersistableUriPermission(tree, mask)
            try {
                val root = tree.root()
                val name =
                    checkNotNull(resolver.query(root, arrayOf(Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE), null, null, null))
                        .use {
                            check(it.moveToFirst() && it.getString(1) == Document.MIME_TYPE_DIR)
                            it
                                .getString(0)
                                .orEmpty()
                                .take(100)
                                .ifBlank { "我的文件" }
                        }
                check(valid())
                val next =
                    PhoneFolder(
                        owner,
                        profile,
                        tree,
                        name,
                        old?.deviceId ?: UUID.randomUUID().toString(),
                        edit,
                        UUID.randomUUID().toString(),
                        phoneTextDigest(site),
                    )
                save(next)
                if (old != null) releaseUnused(old.uri)
                next
            } catch (e: Exception) {
                releaseUnused(tree)
                throw e
            }
        }
    }

    fun syncSelection(
        owner: String,
        profile: String,
        tree: Uri,
        edit: Boolean,
        site: String,
        valid: () -> Boolean = { true },
    ): PhoneFolder {
        require(isSafeSharedFolderTreeUri(app, tree)) { "不允许选择应用私有目录，请选择外部共享文件夹。" }
        return synchronized(lock) {
            check(valid())
            val existing = folder(owner, profile)
            val result =
                when {
                    existing != null && existing.uri == tree && current(existing) -> {
                        when {
                            existing.edit == edit -> existing
                            existing.edit && !edit -> revokeWrites(existing)
                            else -> choose(owner, profile, tree, edit = true, site = site, valid = valid)
                        }
                    }
                    else -> choose(owner, profile, tree, edit = edit, site = site, valid = valid)
                }
            alignMultiFolderEntries(
                multi = multi,
                owner = owner,
                profile = profile,
                selectedUri = result.uri.toString(),
                selectedLabel = result.label,
                selectedEditable = result.edit,
                site = site,
            )
            result
        }
    }

    internal fun revokeMultiForOrigin(
        owner: String,
        profile: String,
        serverOrigin: String,
    ) {
        val entries = multi.listFolders(owner, profile).filter { rawSiteMatchesOrigin(it.siteKey, serverOrigin) }
        for (entry in entries) {
            val revoked =
                try {
                    multi.revokeFolder(entry.id)
                } catch (error: Exception) {
                    throw IllegalStateException("无法收回共享文件夹授权。", error)
                }
            if (!revoked) {
                throw IllegalStateException("无法收回共享文件夹授权。")
            }
        }
    }

    fun resolveBridgeBinding(
        owner: String,
        profile: String,
        serverOrigin: String?,
        store: MobileGrantStore,
        nowWallMs: Long = System.currentTimeMillis(),
    ): PhoneBridgeFolderBinding? {
        val normalizedOrigin = serverOrigin?.trim()?.removeSuffix("/")?.takeIf { it.isNotBlank() }
        val matchingSubjects =
            store.registeredSubjects().filter { subject ->
                subject.accountIdentity == owner &&
                    subject.botProfile == profile &&
                    (normalizedOrigin == null || subject.normalizedOrigin == normalizedOrigin)
            }
        val activeFilesGrants =
            matchingSubjects.flatMap { subject ->
                store.activeGrantsFor(subject, nowWallMs).filter { it.capability == MobileCapability.FILES }
            }
        val storedAny = folder(owner, profile)
        if (storedAny != null && !canUseStoredFolderForOrigin(storedAny, normalizedOrigin)) {
            return null
        }
        if (activeFilesGrants.isEmpty()) {
            return storedAny?.takeIf(::current)?.let { PhoneBridgeFolderBinding(it) }
        }
        val hasAllFilesOsPermission = runCatching { multi.isAllFilesAccessGranted() }.getOrDefault(false)
        val effectiveScope =
            resolveEffectiveFilesBridgeScope(
                activeFilesGrants = activeFilesGrants,
                nowWallMs = nowWallMs,
                normalizedOrigin = normalizedOrigin,
                hasAllFilesOsPermission = hasAllFilesOsPermission,
            ) ?: return null
        val authorizedRoots = effectiveScope.authorizedRoots
        if (!effectiveScope.allFilesGranted && authorizedRoots.size == 1) {
            return resolveForBridge(owner, profile, serverOrigin, store, nowWallMs)?.let { PhoneBridgeFolderBinding(it) }
        }
        val siteOrigin = effectiveScope.siteOrigin
        val multiEntries = multi.listFolders(owner, profile)

        fun storedAllFilesFallback(): PhoneBridgeFolderBinding? {
            val stored = storedAny?.takeIf(::current) ?: return null
            if (!folderMatchesSiteOrigin(stored.siteKey, siteOrigin)) return null
            val storedUri = stored.uri.toString()
            val entriesForUri = multiEntries.filter { it.treeUri == storedUri }
            val hasMatchingOrigin = entriesForUri.any { rawSiteMatchesOrigin(it.siteKey, siteOrigin) }
            val hasOtherOrigin = entriesForUri.any { it.siteKey.isNotBlank() && !rawSiteMatchesOrigin(it.siteKey, siteOrigin) }
            if (hasOtherOrigin && !hasMatchingOrigin) return null
            val effectiveEdit =
                effectiveBridgeFolderEdit(
                    storedEdit = stored.edit,
                    wantsWrite = effectiveScope.allFilesWritable,
                    multiEntries = multiEntries,
                    targetUri = storedUri,
                    siteOrigin = siteOrigin,
                )
            return PhoneBridgeFolderBinding(if (effectiveEdit == stored.edit) stored else stored.copy(edit = effectiveEdit))
        }

        val authorizedEntries =
            multiEntries
                .filter {
                    rawSiteMatchesOrigin(it.siteKey, siteOrigin) &&
                        (effectiveScope.allFilesGranted || it.treeUri in authorizedRoots)
                }.sortedBy { it.writable }
                .distinctBy { it.treeUri }
        if (authorizedEntries.isEmpty()) {
            return if (effectiveScope.allFilesGranted) storedAllFilesFallback() else null
        }
        val baseDeviceId = storedAny?.deviceId ?: phoneTextDigest("$owner\u0000$profile\u0000$siteOrigin").take(32)
        val siteDigest = phoneTextDigest(siteOrigin)
        val heldPerms = resolver.persistedUriPermissions
        val mounted =
            assignUniqueMountNames(authorizedEntries).mapNotNull { (mountName, entry) ->
                val parsed = runCatching { Uri.parse(entry.treeUri) }.getOrNull() ?: return@mapNotNull null
                if (!isSafeSharedFolderTreeUri(app, parsed)) return@mapNotNull null
                val perm = heldPerms.firstOrNull { it.uri == parsed && it.isReadPermission } ?: return@mapNotNull null
                val wantsWrite =
                    (effectiveScope.allFilesGranted && effectiveScope.allFilesWritable) ||
                        entry.treeUri in effectiveScope.writableRoots
                val editable = wantsWrite && perm.isWritePermission && entry.writable
                val rootFolder =
                    PhoneFolder(
                        owner = owner,
                        profile = profile,
                        uri = parsed,
                        label = mountName,
                        deviceId = baseDeviceId,
                        edit = editable,
                        revision = entry.revision,
                        siteKey = siteDigest,
                    )
                PhoneMountedRoot(mountName, rootFolder)
            }
        if (mounted.isEmpty()) {
            return if (effectiveScope.allFilesGranted) storedAllFilesFallback() else null
        }
        if (mounted.size == 1) {
            return PhoneBridgeFolderBinding(mounted.single().folder)
        }
        val primaryRev =
            phoneTextDigest(
                mounted.joinToString("|") { "${it.mountName}:${it.folder.uri}:${it.folder.edit}:${it.folder.revision}" },
            )
        val primary =
            mounted.first().folder.copy(
                label = "共享文件夹",
                edit = mounted.any { it.folder.edit },
                revision = primaryRev,
            )
        return PhoneBridgeFolderBinding(primary = primary, mountedRoots = mounted)
    }

    fun resolveForBridge(
        owner: String,
        profile: String,
        serverOrigin: String?,
        store: MobileGrantStore,
        nowWallMs: Long = System.currentTimeMillis(),
    ): PhoneFolder? {
        val normalizedOrigin = serverOrigin?.trim()?.removeSuffix("/")?.takeIf { it.isNotBlank() }
        val matchingSubjects =
            store.registeredSubjects().filter { subject ->
                subject.accountIdentity == owner &&
                    subject.botProfile == profile &&
                    (normalizedOrigin == null || subject.normalizedOrigin == normalizedOrigin)
            }
        val activeFilesGrants =
            matchingSubjects.flatMap { subject ->
                store.activeGrantsFor(subject, nowWallMs).filter { it.capability == MobileCapability.FILES }
            }
        val storedAny = folder(owner, profile)
        if (storedAny != null && !canUseStoredFolderForOrigin(storedAny, normalizedOrigin)) {
            // Never expose or overwrite a folder owned by another server origin.
            return null
        }
        if (activeFilesGrants.isEmpty()) {
            return storedAny?.takeIf(::current)
        }
        val hasAllFilesOsPermission = runCatching { multi.isAllFilesAccessGranted() }.getOrDefault(false)
        val effectiveScope =
            resolveEffectiveFilesBridgeScope(
                activeFilesGrants = activeFilesGrants,
                nowWallMs = nowWallMs,
                normalizedOrigin = normalizedOrigin,
                hasAllFilesOsPermission = hasAllFilesOsPermission,
            ) ?: return null
        val storedUri = storedAny?.uri?.toString()
        val siteOrigin = effectiveScope.siteOrigin
        val multiEntries = multi.listFolders(owner, profile)
        val authorizedRoots =
            if (effectiveScope.allFilesGranted) {
                buildSet {
                    addAll(effectiveScope.authorizedRoots)
                    multiEntries
                        .filter { rawSiteMatchesOrigin(it.siteKey, siteOrigin) }
                        .forEach { add(it.treeUri) }
                    if (storedUri != null && storedAny != null && folderMatchesSiteOrigin(storedAny.siteKey, siteOrigin)) {
                        add(storedUri)
                    }
                }
            } else {
                effectiveScope.authorizedRoots
            }
        val chosenUri = resolveBridgeFolderSelection(storedUri, authorizedRoots) ?: return null
        val wantsWrite =
            (effectiveScope.allFilesGranted && effectiveScope.allFilesWritable) ||
                chosenUri in effectiveScope.writableRoots
        val unionGrant =
            effectiveScope.newestPermittingGrant.copy(
                dataScope =
                    effectiveScope.newestPermittingGrant.dataScope.copy(
                        fileAccessTier = FileAccessTier.SPECIFIC_FOLDERS,
                        fileRoots = authorizedRoots,
                    ),
            )
        if (storedAny != null && storedUri == chosenUri) {
            if (!current(storedAny)) return null
            val entriesForUri = multiEntries.filter { it.treeUri == storedUri }
            val hasMatchingOrigin = entriesForUri.any { rawSiteMatchesOrigin(it.siteKey, siteOrigin) }
            val hasOtherOrigin = entriesForUri.any { it.siteKey.isNotBlank() && !rawSiteMatchesOrigin(it.siteKey, siteOrigin) }
            if (hasOtherOrigin && !hasMatchingOrigin) return null
            val effectiveEdit =
                effectiveBridgeFolderEdit(
                    storedEdit = storedAny.edit,
                    wantsWrite = wantsWrite,
                    multiEntries = multiEntries,
                    targetUri = storedUri,
                    siteOrigin = siteOrigin,
                )
            return if (effectiveEdit == storedAny.edit) storedAny else storedAny.copy(edit = effectiveEdit)
        }
        val resolvedRoot =
            resolveRootForRequestPath(
                selectedRoots = multiEntries,
                storedRootUri = storedUri,
                requestPath = null,
                serverOrigin = siteOrigin,
                grant = unionGrant,
                nowWallMs = nowWallMs,
            )
        if (!bridgeMultiEntryAllowsOrigin(multiEntries, chosenUri, siteOrigin, resolvedRoot)) {
            return null
        }
        val parsed = runCatching { Uri.parse(chosenUri) }.getOrNull() ?: return null
        if (!isSafeSharedFolderTreeUri(app, parsed)) return null
        val perm = resolver.persistedUriPermissions.firstOrNull { it.uri == parsed && it.isReadPermission } ?: return null
        val effectiveEdit =
            effectiveBridgeFolderEdit(
                storedEdit = perm.isWritePermission,
                wantsWrite = wantsWrite,
                multiEntries = multiEntries,
                targetUri = chosenUri,
                siteOrigin = siteOrigin,
            )
        return runCatching {
            choose(owner, profile, parsed, edit = effectiveEdit, site = siteOrigin, valid = { true })
        }.getOrNull()
    }

    fun fileExists(
        folder: PhoneFolder,
        relativePath: String,
    ): Boolean? {
        if (!phonePath(relativePath)) return null
        return runCatching {
            var currentDocId = DocumentsContract.getTreeDocumentId(folder.uri)
            val parts = relativePath.split('/')
            for ((idx, part) in parts.withIndex()) {
                val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(folder.uri, currentDocId)
                var nextDocId: String? = null
                var nextMime: String? = null
                resolver
                    .query(
                        childrenUri,
                        arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE),
                        null,
                        null,
                        null,
                    )?.use { cursor ->
                        while (cursor.moveToNext()) {
                            if (cursor.getString(1) == part) {
                                nextDocId = cursor.getString(0)
                                nextMime = cursor.getString(2)
                                break
                            }
                        }
                    } ?: return null
                val foundId = nextDocId ?: return false
                if (idx == parts.lastIndex) {
                    return nextMime != Document.MIME_TYPE_DIR
                }
                if (nextMime != Document.MIME_TYPE_DIR) return false
                currentDocId = foundId
            }
            false
        }.getOrNull()
    }

    fun remove(value: PhoneFolder) =
        synchronized(lock) {
            if (folder(value.owner, value.profile) == value) {
                check(prefs.edit().remove(key(value.owner, value.profile)).commit())
                releaseUnused(value.uri)
                revokeLegacyFolderSubjectGrants(phoneTextDigest(value.owner), value.profile, value.deviceId)
            }
        }

    fun revokeWrites(value: PhoneFolder): PhoneFolder =
        synchronized(lock) {
            check(folder(value.owner, value.profile) == value)
            value.copy(edit = false, revision = UUID.randomUUID().toString()).also {
                save(it)
                releaseUnused(value.uri)
            }
        }

    private fun save(value: PhoneFolder) {
        val data =
            JSONObject()
                .put("tree", value.uri.toString())
                .put("label", value.label)
                .put("edit", value.edit)
                .put("revision", value.revision)
                .put("owner", phoneTextDigest(value.owner))
                .put("site", value.siteKey)
                .put("id", value.deviceId)
                .put("profile", value.profile)
        check(prefs.edit().putString(key(value.owner, value.profile), data.toString()).commit())
    }

    fun forgetSite(site: String) {
        val hash = phoneTextDigest(site)
        try {
            forget { _, value -> value.optString("site") == hash }
        } finally {
            multi.revokeAllForSite(site)
        }
    }

    fun retainProfiles(
        owner: String,
        roster: List<String>,
    ) {
        val hash = phoneTextDigest(owner)
        val active = roster.mapTo(hashSetOf()) { key(owner, it) }
        try {
            forget { id, value -> id !in active && value.optString("owner") == hash }
        } finally {
            multi.retainProfiles(owner, roster.toSet())
        }
    }

    fun revokeProfile(
        owner: String,
        profile: String,
    ) {
        try {
            forget { id, _ -> id == key(owner, profile) }
        } finally {
            multi.revokeAllForProfile(owner, profile)
        }
    }

    fun revokeMatchingProfiles(
        owner: String,
        removes: (String) -> Boolean,
    ) {
        try {
            forget { id, value -> phoneFolderMatchesOwnerProfile(id, value, owner, removes) }
        } finally {
            multi.revokeMatchingProfiles(owner, removes)
        }
    }

    private fun forget(matches: (String, JSONObject) -> Boolean) =
        synchronized(lock) {
            val removed =
                prefs.all.mapNotNull { (id, raw) ->
                    val value = runCatching { JSONObject(raw as String) }.getOrNull() ?: return@mapNotNull null
                    if (matches(id, value)) Triple(id, Uri.parse(value.getString("tree")), value) else null
                }
            if (removed.isNotEmpty()) {
                val editor = prefs.edit()
                removed.forEach { (id, _, _) -> editor.remove(id) }
                check(editor.commit())
                removed.map { it.second }.distinct().forEach(::releaseUnused)
                removed.forEach { (_, _, value) ->
                    val ownerHash = value.optString("owner")
                    val profile = value.optString("profile")
                    val deviceId = value.optString("id")
                    if (ownerHash.isNotBlank() && deviceId.isNotBlank()) {
                        revokeLegacyFolderSubjectGrants(ownerHash, profile, deviceId)
                    }
                }
            }
        }

    private fun revokeLegacyFolderSubjectGrants(
        ownerHash: String,
        profile: String,
        deviceId: String,
    ) {
        runCatching {
            val store = MobileGrantStore.forContext(app)
            val coordinator = MobileExecutionCoordinator(store)
            store
                .registeredSubjects()
                .filter { subject ->
                    subject.deviceId == deviceId &&
                        phoneTextDigest(subject.accountIdentity) == ownerHash &&
                        (profile.isBlank() || subject.botProfile == profile)
                }.forEach { subject -> coordinator.revokeSubject(subject) }
        }
    }

    /** One persisted Android grant can back both single-folder and multi-folder access for different Bots. */
    internal fun releaseUnused(uri: Uri) {
        // A save may be between two provider renames. Revoke the Bot immediately,
        // but keep the Android permission for returning the original to its name.
        val hold = leases[uri]
        if (hold != null) {
            hold.release = { releaseUnused(uri) }
            return
        }
        val flags = mutableListOf<Boolean>()
        for (raw in prefs.all.values) {
            val record = runCatching { JSONObject(raw as String) }.getOrNull() ?: return
            if (record.optString("tree") == uri.toString()) flags.add(record.opt("edit") as? Boolean ?: return)
        }
        val references = multi.referencesForTree(uri.toString()) ?: return
        val held = resolver.persistedUriPermissions.firstOrNull { it.uri == uri } ?: return
        val decision = unusedFolderPermissions(flags, references, held.isReadPermission, held.isWritePermission)
        var release = 0
        if (decision.read) release = Intent.FLAG_GRANT_READ_URI_PERMISSION
        if (decision.write) release = release or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        if (release != 0) runCatching { resolver.releasePersistableUriPermission(uri, release) }
    }

    companion object {
        internal val lock = Any()

        private class Hold(
            var count: Int = 0,
            var release: (() -> Unit)? = null,
        )

        private val leases = mutableMapOf<Uri, Hold>()

        fun <T> duringSave(
            uri: Uri,
            work: () -> T,
        ): T {
            val hold = synchronized(lock) { leases.getOrPut(uri) { Hold() }.also { it.count++ } }
            try {
                return work()
            } finally {
                synchronized(lock) {
                    if (--hold.count == 0) {
                        leases.remove(uri)
                        hold.release?.invoke()
                    }
                }
            }
        }

        internal fun key(
            owner: String,
            profile: String,
        ) = phoneTextDigest("$owner\u0000$profile")
    }
}

internal fun syncPhoneFolderWithFilesGrant(
    context: Context,
    subject: MobileGrantSubject,
    grant: MobileCapabilityGrant?,
    onChanged: (() -> Unit)? = null,
    regrantedWritableRoots: Set<String> = emptySet(),
): Result<Unit> {
    val folders = PhoneFolders(context)
    val old = folders.folder(subject.accountIdentity, subject.botProfile)
    val legacyOwnedByOtherOrigin = old != null && !folderMatchesSiteOrigin(old.siteKey, subject.normalizedOrigin)
    val ownLegacy = old?.takeIf { !legacyOwnedByOtherOrigin }
    val activeSpecificPermit =
        grant?.takeIf {
            it.capability == MobileCapability.FILES &&
                it.duration != MobileGrantDuration.DENY &&
                it.dataScope.fileAccessTier == FileAccessTier.SPECIFIC_FOLDERS &&
                it.dataScope.fileRoots.isNotEmpty()
        }
    val activeAllFilesPermit =
        grant?.takeIf {
            it.capability == MobileCapability.FILES &&
                it.duration != MobileGrantDuration.DENY &&
                it.dataScope.fileAccessTier == FileAccessTier.ALL_FILES
        }
    val syncResult =
        runCatching {
            when {
                activeSpecificPermit == null && activeAllFilesPermit == null -> {
                    if (ownLegacy != null) {
                        PhonePermissions.dismiss(ownLegacy)
                        folders.remove(ownLegacy)
                    }
                    folders.revokeMultiForOrigin(subject.accountIdentity, subject.botProfile, subject.normalizedOrigin)
                }
                activeSpecificPermit != null -> {
                    val roots = activeSpecificPermit.dataScope.fileRoots
                    for (root in roots) {
                        val parsed = Uri.parse(root)
                        if (!isSafeSharedFolderTreeUri(context, parsed)) {
                            throw IllegalArgumentException("不允许选择应用私有目录，请选择外部共享文件夹。")
                        }
                    }
                    val multi = MultiFolderStorageManager(AndroidStorageGrantBackend(context))
                    val writableUris =
                        context.contentResolver.persistedUriPermissions
                            .filter { it.isReadPermission && it.isWritePermission }
                            .mapTo(mutableSetOf()) { it.uri.toString() }
                    syncMultiFolderRootsForGrant(
                        multi = multi,
                        owner = subject.accountIdentity,
                        profile = subject.botProfile,
                        grant = activeSpecificPermit,
                        site = subject.normalizedOrigin,
                        hasOsWritePermission = { it in writableUris },
                        writableRegrantRoots = regrantedWritableRoots,
                    )
                    if (!legacyOwnedByOtherOrigin) {
                        val ops = activeSpecificPermit.effectiveSupportedOperations()
                        val wantsWrite = MobileOperationType.CREATE in ops || MobileOperationType.UPDATE in ops
                        if (ownLegacy != null && ownLegacy.uri.toString() !in roots) {
                            PhonePermissions.dismiss(ownLegacy)
                            folders.remove(ownLegacy)
                        } else if (ownLegacy != null && ownLegacy.edit && !wantsWrite) {
                            PhonePermissions.dismiss(ownLegacy)
                            folders.revokeWrites(ownLegacy)
                        }
                        val singleUri = roots.singleOrNull()
                        val shouldRechooseWritable =
                            ownLegacy != null &&
                                ownLegacy.uri.toString() == singleUri &&
                                !ownLegacy.edit &&
                                wantsWrite &&
                                singleUri in writableUris &&
                                singleUri in regrantedWritableRoots
                        if (singleUri != null && (ownLegacy == null || ownLegacy.uri.toString() != singleUri || shouldRechooseWritable)) {
                            val parsed = Uri.parse(singleUri)
                            val edit = wantsWrite && singleUri in writableUris
                            folders.choose(
                                owner = subject.accountIdentity,
                                profile = subject.botProfile,
                                tree = parsed,
                                edit = edit,
                                site = subject.normalizedOrigin,
                                valid = { true },
                            )
                        }
                    }
                }
                else -> {
                    val permit = checkNotNull(activeAllFilesPermit)
                    for (root in regrantedWritableRoots) {
                        val parsed = Uri.parse(root)
                        if (!isSafeSharedFolderTreeUri(context, parsed)) {
                            throw IllegalArgumentException("不允许选择应用私有目录，请选择外部共享文件夹。")
                        }
                    }
                    val multi = MultiFolderStorageManager(AndroidStorageGrantBackend(context))
                    val writableUris =
                        context.contentResolver.persistedUriPermissions
                            .filter { it.isReadPermission && it.isWritePermission }
                            .mapTo(mutableSetOf()) { it.uri.toString() }
                    val rollback =
                        syncMultiFolderRootsForAllFilesGrant(
                            multi = multi,
                            owner = subject.accountIdentity,
                            profile = subject.botProfile,
                            grant = permit,
                            site = subject.normalizedOrigin,
                            hasOsWritePermission = { it in writableUris },
                            regrantedWritableRoots = regrantedWritableRoots,
                        )
                    try {
                        if (!legacyOwnedByOtherOrigin) {
                            val ops = permit.effectiveSupportedOperations()
                            val wantsWrite = MobileOperationType.CREATE in ops || MobileOperationType.UPDATE in ops
                            if (!wantsWrite && ownLegacy != null && ownLegacy.edit) {
                                PhonePermissions.dismiss(ownLegacy)
                                folders.revokeWrites(ownLegacy)
                            } else if (regrantedWritableRoots.isNotEmpty()) {
                                val targetLegacyUri =
                                    when {
                                        ownLegacy == null -> regrantedWritableRoots.first()
                                        !ownLegacy.edit &&
                                            wantsWrite &&
                                            ownLegacy.uri.toString() in regrantedWritableRoots &&
                                            ownLegacy.uri.toString() in writableUris -> ownLegacy.uri.toString()
                                        else -> null
                                    }
                                if (targetLegacyUri != null) {
                                    folders.choose(
                                        owner = subject.accountIdentity,
                                        profile = subject.botProfile,
                                        tree = Uri.parse(targetLegacyUri),
                                        edit = wantsWrite && targetLegacyUri in writableUris,
                                        site = subject.normalizedOrigin,
                                        valid = { true },
                                    )
                                }
                            }
                        }
                    } catch (error: Throwable) {
                        rollback.rollback(
                            multi = multi,
                            owner = subject.accountIdentity,
                            profile = subject.botProfile,
                            site = subject.normalizedOrigin,
                        )
                        throw error
                    }
                }
            }
        }
    runCatching {
        DashboardSessions
            .get(context)
            .account
            ?.takeIf {
                it.storage.identity == subject.accountIdentity &&
                    folderMatchesSiteOrigin(phoneTextDigest(it.api.origin.toString()), subject.normalizedOrigin)
            }?.api
            ?.nativeGateway
            ?.forgetPhoneAccess(subject.botProfile)
    }
    onChanged?.invoke()
    return syncResult
}

internal fun phoneFolderMatchesOwnerProfile(
    recordId: String,
    record: JSONObject,
    owner: String,
    removes: (String) -> Boolean,
): Boolean {
    if (record.optString("owner") != phoneTextDigest(owner)) return false
    val profile = record.optString("profile").takeIf { it.isNotBlank() } ?: return false
    return recordId == PhoneFolders.key(owner, profile) && removes(profile)
}

private fun Uri.root() = DocumentsContract.buildDocumentUriUsingTree(this, DocumentsContract.getTreeDocumentId(this))

internal class PhoneTree(
    private val resolver: ContentResolver,
    private val folder: PhoneFolder,
    private val request: PhoneFileRequest,
    private val records: PhoneBackupRecords? = null,
    private val mountedRoots: List<PhoneMountedRoot> = emptyList(),
    private val valid: () -> Boolean,
) {
    private class Item(
        val path: String,
        val uri: Uri,
        val dir: Boolean,
        val size: Long,
        val modified: Long,
        val tree: Uri,
        val ownerFolder: PhoneFolder,
    ) {
        var digest: ByteArray? = null
        var version: StageVersion? = null
    }

    private val items = mutableListOf<Item>()
    private val index = linkedMapOf<String, Item>()
    private var readBytes = 0L
    private val tree = folder.uri

    private fun guard() {
        if (!valid()) throw FolderProblem("已停止共享", "Folder access ended")
    }

    private fun limit(): Nothing = throw FolderProblem("请改选小一点的文件夹", "Folder exceeds the mobile file limit")

    fun manifest(): JSONArray {
        guard()
        val remaining = ArrayDeque<Item>()
        val seen = mutableSetOf<Uri>()
        val rows = JSONArray()
        var chars = 0
        if (mountedRoots.isNotEmpty()) {
            for (mount in mountedRoots) {
                if (!request.visible(mount.mountName, true)) continue
                val mountItem =
                    Item(
                        path = mount.mountName,
                        uri = mount.folder.uri.root(),
                        dir = true,
                        size = 0L,
                        modified = 0L,
                        tree = mount.folder.uri,
                        ownerFolder = mount.folder,
                    )
                chars += mountItem.path.length
                if (chars > 750_000 || items.size >= 8192) limit()
                check(seen.add(mountItem.uri) && !index.containsKey(mountItem.path))
                items.add(mountItem)
                index[mountItem.path] = mountItem
                rows.put(
                    JSONObject()
                        .put("path", mountItem.path)
                        .put("dir", true)
                        .put("size", 0L)
                        .put("time", 0L),
                )
                remaining.addLast(mountItem)
            }
        } else {
            val root = Item("", tree.root(), true, 0L, 0L, tree, folder)
            seen.add(root.uri)
            index[""] = root
            remaining.addLast(root)
        }
        while (remaining.isNotEmpty()) {
            val parent = remaining.removeFirst()
            for (item in children(parent)) {
                if (!request.visible(item.path, item.dir)) continue
                chars += item.path.length
                if (chars > 750_000 || items.size >= 8192) limit()
                check(seen.add(item.uri) && !index.containsKey(item.path))
                items.add(item)
                index[item.path] = item
                if (item.dir) remaining.addLast(item)
                rows.put(
                    JSONObject()
                        .put("path", item.path)
                        .put("dir", item.dir)
                        .put("size", item.size)
                        .put("time", item.modified),
                )
            }
        }
        guard()
        return rows
    }

    private fun children(parent: Item): List<Item> {
        guard()
        val listing = DocumentsContract.buildChildDocumentsUriUsingTree(parent.tree, DocumentsContract.getDocumentId(parent.uri))
        val columns =
            arrayOf(
                Document.COLUMN_DOCUMENT_ID,
                Document.COLUMN_DISPLAY_NAME,
                Document.COLUMN_MIME_TYPE,
                Document.COLUMN_SIZE,
                Document.COLUMN_LAST_MODIFIED,
            )
        return checkNotNull(resolver.query(listing, columns, null, null, null)).use { cursor ->
            check(!cursor.extras.getBoolean(DocumentsContract.EXTRA_LOADING))
            buildList {
                while (cursor.moveToNext()) {
                    if (size % 128 == 0) guard()
                    if (size >= 8192) limit()
                    val basename = checkNotNull(cursor.getString(1))
                    val path = if (parent.path.isEmpty()) basename else "${parent.path}/$basename"
                    if ('/' in basename || !phonePath(path)) throw FolderProblem("文件名无法识别", "Invalid document name")
                    val uri = DocumentsContract.buildDocumentUriUsingTree(parent.tree, checkNotNull(cursor.getString(0)))
                    add(
                        Item(
                            path,
                            uri,
                            cursor.getString(2) == Document.MIME_TYPE_DIR,
                            if (cursor.isNull(3)) -1L else cursor.getLong(3),
                            cursor.getLong(4),
                            parent.tree,
                            parent.ownerFolder,
                        ),
                    )
                }
            }
        }
    }

    fun read(handle: Int): String {
        val item = items.getOrNull(handle)?.takeIf { !it.dir } ?: error("Bad handle")
        guard()
        val data = load(item)
        readBytes += data.size
        if (readBytes > 24 * 1024 * 1024) limit()
        item.digest = digest(data)
        guard()
        return Base64.encodeToString(data, Base64.NO_WRAP)
    }

    private fun load(item: Item): ByteArray {
        if (item.size > PHONE_FILE_LIMIT) limit()
        guard()
        return checkNotNull(resolver.openInputStream(item.uri)).use(::readContents)
    }

    private fun readContents(input: InputStream): ByteArray {
        val buffer = ByteArray(32768)
        val bytes = ByteArrayOutputStream()
        while (true) {
            if (Thread.currentThread().isInterrupted) throw IOException("Interrupted")
            guard()
            val count = input.read(buffer)
            if (count < 0) break
            if (bytes.size() + count > PHONE_FILE_LIMIT) limit()
            bytes.write(buffer, 0, count)
        }
        return bytes.toByteArray()
    }

    /** Writes never trust paths or provider IDs supplied by the worker. Only one file can change per confirmation. */
    fun prepare(changes: JSONArray): PhoneWrite {
        guard()
        if (changes.length() != 1) throw FolderProblem("请一次修改一个文件", "Only one file may change per approval")
        val change = changes.getJSONObject(0)
        val path = change.getString("path")
        val (targetFolder, targetRelativePath) =
            if (mountedRoots.isNotEmpty()) {
                val (mount, relPath) =
                    resolveMountedChildWrite(mountedRoots, path)
                        ?: throw FolderProblem("请先选择具体的共享文件夹", "Select an authorized folder mount before writing")
                mount.folder to relPath
            } else {
                folder to path
            }
        if (!targetFolder.edit) throw FolderProblem("文件夹为只读", "The user granted read-only access")
        check(request.canSave(path) && phonePath(path) && phonePath(targetRelativePath) && !change.getBoolean("dir"))
        val content = Base64.decode(change.getString("body"), Base64.NO_WRAP)
        if (content.size > PHONE_FILE_LIMIT) limit()
        val previous = index[path]
        val actual = fresh(path)
        check(actual?.uri == previous?.uri && actual?.dir != true)
        val original = actual?.let(::loadForChange)
        check(previous?.digest == null || digest(checkNotNull(original)).contentEquals(previous.digest))
        return PhoneWrite(
            path = path,
            contents = content,
            previous = original,
            previousVersion = actual?.version,
            targetFolder = if (mountedRoots.isNotEmpty()) targetFolder else null,
            targetRelativePath = targetRelativePath,
        )
    }

    private fun versionAt(uri: Uri): StageVersion =
        checkNotNull(resolver.openFileDescriptor(uri, "r")?.use { phoneFileVersion(it.fileDescriptor) })

    // Bind the user's approval to the document at that name, even if another
    // document later appears there with identical bytes and a reused URI.
    private fun loadForChange(item: Item): ByteArray {
        if (item.size > PHONE_FILE_LIMIT) limit()
        var first: StageVersion? = null
        repeat(2) {
            guard()
            val file = checkNotNull(resolver.openFileDescriptor(item.uri, "r"))
            ParcelFileDescriptor.AutoCloseInputStream(file).use { input ->
                val descriptor = file.fileDescriptor
                val before = checkNotNull(phoneFileVersion(descriptor))
                first?.let { check(it.metadataAdvanced(before)) }
                val data = readContents(input)
                check(before.size == data.size.toLong())
                val status = before.pathStatus({ versionAt(item.uri) }, { phoneFileVersion(descriptor) }, ::guard)
                if (status == StagePathStatus.Current) {
                    item.version = before
                    return data
                }
                check(status == StagePathStatus.Recheck && item.uri.isSystemDocument())
                first = before
            }
        }
        throw FolderProblem("文件正在变化，请重新核对", "The document version did not settle")
    }

    private fun fresh(path: String): Item? {
        var parent: Item
        val segments: List<String>
        if (mountedRoots.isNotEmpty()) {
            val (mount, relPath) = resolveMountedChildWrite(mountedRoots, path) ?: return null
            parent = index.getValue(mount.mountName)
            segments = relPath.split('/')
        } else {
            parent = index.getValue("")
            segments = path.split('/')
        }
        for ((i, segment) in segments.withIndex()) {
            val target = if (parent.path.isBlank()) segment else "${parent.path}/$segment"
            val matches = children(parent).filter { it.path == target }
            check(matches.size <= 1)
            if (i == segments.lastIndex) return matches.singleOrNull()
            parent = matches.single()
            check(parent.dir && parent.uri == index[target]?.uri)
        }
        error("Bad path")
    }

    // A document may be reachable through several trees (and several bots). Keep the
    // comparison, installation and verification together, on the IO dispatcher.
    fun save(write: PhoneWrite) =
        synchronized(saveLock) {
            val targetTree = (write.targetFolder ?: folder).uri
            PhoneFolders.duringSave(targetTree) { replace(write) }
        }

    private fun replace(write: PhoneWrite) {
        val targetFolder = write.targetFolder ?: folder
        guard()
        check(targetFolder.edit && request.canSave(write.path) && phonePath(write.path))
        val parent = index.getValue(write.path.substringBeforeLast('/', ""))
        check(parent.tree == targetFolder.uri)
        val name = write.path.substringAfterLast('/')
        val key = UUID.randomUUID().toString()
        val staging = parent.child("Hermes-$key.tmp")
        val original = parent.child("Hermes-original-$key-${name.takeLast(65)}")

        fun checkOriginal(): Item? {
            val now = fresh(write.path)
            check(now?.uri == index[write.path]?.uri && now?.dir != true)
            if (now != null) {
                check(loadForChange(now).contentEquals(checkNotNull(write.previous)))
                check(now.version == write.previousVersion)
            } else {
                check(write.previous == null && write.previousVersion == null)
            }
            return now
        }

        checkOriginal()
        check(fresh(staging) == null && fresh(original) == null)
        guard()
        val stageRecord = "stage:$key"
        records?.begin(targetFolder.owner, stageRecord)
        val backup = PhoneRenameAttempt()
        val installation = PhoneRenameAttempt()
        var backupRecorded = false
        var retained: Item? = null
        var stage: Item? = null
        var evidence: PhoneStagingFile? = null
        var stageGone = false
        var nameIssue: PhoneNameIssue? = null
        try {
            guard()
            val created =
                checkNotNull(
                    DocumentsContract.createDocument(
                        resolver,
                        parent.uri,
                        "application/octet-stream",
                        staging.substringAfterLast('/'),
                    ),
                )
            val temp = checkNotNull(fresh(staging))
            check(!temp.dir && temp.uri == created && index.values.none { it.uri == created })
            stage = temp
            val proof =
                PhoneStagingFile(created, resolver::openFileDescriptor) {
                    check(fresh(staging)?.uri == created)
                }
            evidence = proof
            proof.write(write.contents, ::guard)
            val ready = verified(staging, created, write.contents)
            // Never truncate a user's document. A provider without rename support
            // fails here with the original still intact.
            val existing = checkOriginal()
            if (existing != null) {
                // Set before the rename. The provider can move the document and then
                // throw, or the Bot can be disconnected during the response.
                retained =
                    move(existing, original, checkNotNull(write.previous), backup) {
                        proof.verify(::guard)
                        records?.begin(targetFolder.owner, key)
                        backupRecorded = true
                        guard()
                        checkNotNull(write.previousVersion)
                    }
            }
            val saved =
                move(ready, write.path, write.contents, installation) {
                    val version = proof.verify(::guard)
                    records?.prepareInstallation(targetFolder.owner, key)
                    guard()
                    version
                }
            stage = null
            stageGone = true
            saved.digest = digest(write.contents)
            index[write.path] = saved
        } catch (failure: Exception) {
            nameIssue = (failure as? FolderProblem)?.nameIssue
            // A revoked session cannot make more reads or install any new data.
            // Only allow local recovery of these two randomly named documents.
            val repair = PhoneTree(resolver, targetFolder, request, mountedRoots = mountedRoots) { true }
            repair.index.putAll(index)
            if (backupRecorded && write.previous != null) {
                val restoration = PhoneRenameAttempt()
                try {
                    if (backup.dispatched && repair.fresh(write.path) == null) {
                        val old = checkNotNull(repair.fresh(original))
                        val known = retained
                        if (known != null) check(old.uri == known.uri)
                        repair.move(old, write.path, write.previous, restoration) { version ->
                            check(checkNotNull(write.previousVersion).sameFile(version))
                            check(known == null || known.version == version)
                            version
                        }
                    }
                } catch (recovery: Exception) {
                    (recovery as? FolderProblem)?.nameIssue?.let { nameIssue = it }
                    failure.addSuppressed(recovery)
                } finally {
                    val clear =
                        backup.backupResolved(restoration) {
                            runCatching {
                                repair.fresh(original) == null && repair.fresh(write.path) != null
                            }.getOrDefault(false)
                        }
                    records?.finish(key, clear)
                }
            }
            stageGone =
                runCatching {
                    val item = repair.fresh(staging) ?: return@runCatching true
                    val proof = evidence ?: return@runCatching false
                    if (stage?.uri != item.uri || item.dir || !proof.matches(item.uri, item.size, write.contents)) {
                        return@runCatching false
                    }
                    val last = repair.fresh(staging) ?: return@runCatching true
                    if (last.uri != item.uri || last.dir || last.size != item.size || !proof.unchanged()) {
                        return@runCatching false
                    }
                    DocumentsContract.deleteDocument(resolver, item.uri)
                }.getOrDefault(false)
            throw failure
        } finally {
            evidence?.close()
            records?.finishStage(targetFolder.owner, key, stageGone, installation, nameIssue)
        }
        retained?.let {
            val removed = cleanup(it, checkNotNull(write.previous), index.getValue(write.path))
            records?.finish(key, removed)
        }
    }

    private fun Item.child(name: String) = if (path.isBlank()) name else "$path/$name"

    private fun verified(
        path: String,
        uri: Uri,
        bytes: ByteArray,
        renamed: StageVersion? = null,
    ): Item {
        val present = fresh(path)
        if (present == null || present.dir || present.uri != uri || !loadForChange(present).contentEquals(bytes)) {
            if (renamed != null) throw PhoneNameIssue.Unconfirmed.problem()
            error("The source document changed")
        }
        if (renamed != null && !renamed.sameFile(checkNotNull(present.version))) {
            throw PhoneNameIssue.Unconfirmed.problem()
        }
        return present
    }

    private fun move(
        source: Item,
        path: String,
        bytes: ByteArray,
        attempt: PhoneRenameAttempt,
        beforeRename: (StageVersion) -> StageVersion,
    ): Item {
        if (fresh(path) != null) throw PhoneNameIssue.Occupied.problem()
        val checked = verified(source.path, source.uri, bytes)
        guard()
        val expected = beforeRename(checkNotNull(checked.version))
        val moved =
            changeDocument(checked, expected, finalNames = { renameNamesMatch(source, path) }) {
                attempt.dispatch {
                    DocumentsContract.renameDocument(resolver, source.uri, path.substringAfterLast('/'))
                        ?: throw PhoneNameIssue.Unconfirmed.problem()
                }
            }
        return attempt.verify { verified(path, moved, bytes, expected) }
    }

    // Document IDs are opaque. Do not guess a destination URI, or treat an
    // unsupported direct lookup as proof that the destination is vacant.
    private fun renameNamesMatch(
        source: Item,
        destination: String,
    ): Boolean {
        val parentPath = source.path.substringBeforeLast('/', "")

        fun uncertain(): Nothing = throw FolderProblem("无法核对原文件夹中的名称，已停止保存", "Unable to verify the directory names")

        if (destination.substringBeforeLast('/', "") != parentPath) uncertain()
        val parent = index[parentPath] ?: uncertain()
        val parentId = DocumentsContract.getDocumentId(parent.uri)
        val listing = DocumentsContract.buildChildDocumentsUriUsingTree(parent.tree, parentId)
        val columns = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME)
        val names =
            PhoneRenameNames(
                DocumentsContract.getDocumentId(source.uri),
                source.path.substringAfterLast('/'),
                destination.substringAfterLast('/'),
            )
        val cursor = resolver.query(listing, columns, null, null, null) ?: uncertain()
        cursor.use {
            fun incomplete(): Boolean {
                val extras = cursor.extras
                return extras.getBoolean(DocumentsContract.EXTRA_LOADING) ||
                    extras.containsKey(DocumentsContract.EXTRA_ERROR) ||
                    extras.containsKey(DocumentsContract.EXTRA_INFO)
            }

            val id = it.getColumnIndex(Document.COLUMN_DOCUMENT_ID)
            val name = it.getColumnIndex(Document.COLUMN_DISPLAY_NAME)
            val count = it.count
            if (id < 0 || name < 0 || count !in 1..8192 || incomplete()) uncertain()
            var seen = 0
            while (it.moveToNext()) {
                if (seen > 0 && seen % 128 == 0) guard()
                if (++seen > count) uncertain()
                names.observe(it.getString(id), it.getString(name))
            }
            if (seen != count || incomplete()) uncertain()
        }
        if (names.occupied) throw PhoneNameIssue.Occupied.problem()
        if (!names.canRename) uncertain()
        return true
    }

    private fun <T> changeDocument(
        item: Item,
        expected: StageVersion,
        destinationMatches: () -> Boolean = { true },
        finalNames: (() -> Boolean)? = null,
        change: () -> T,
    ): T {
        check(expected.sameFile(checkNotNull(item.version)))
        guard()
        return checkNotNull(resolver.openFileDescriptor(item.uri, "r")).use { held ->
            val ready =
                expected.readyToMove(
                    directoryMatches = { fresh(item.path)?.uri == item.uri && destinationMatches() },
                    atPath = { versionAt(item.uri) },
                    held = { phoneFileVersion(held.fileDescriptor) },
                    finalNames = finalNames,
                    guard = ::guard,
                )
            if (!ready) throw FolderProblem("文件已变化，请核对后再保存", "The source or destination changed")
            change()
        }
    }

    private fun cleanup(
        item: Item,
        bytes: ByteArray,
        installed: Item,
    ): Boolean {
        // Only our own scratch document or an unchanged backup, never a newly
        // appearing document at the user's requested path. Leave it if unsure.
        return runCatching {
            val backup = verified(item.path, item.uri, bytes)
            val expected = checkNotNull(item.version)
            val stillInstalled = {
                fresh(installed.path)?.uri == installed.uri && versionAt(installed.uri) == installed.version
            }
            changeDocument(backup, expected, stillInstalled) {
                DocumentsContract.deleteDocument(resolver, item.uri)
            }
        }.getOrDefault(false)
    }

    private companion object {
        val saveLock = Any()
    }

    private fun digest(data: ByteArray) = MessageDigest.getInstance("SHA-256").digest(data)
}

internal class PhoneWrite(
    val path: String,
    val contents: ByteArray,
    val previous: ByteArray?,
    val previousVersion: StageVersion?,
    val targetFolder: PhoneFolder? = null,
    val targetRelativePath: String = path,
)
