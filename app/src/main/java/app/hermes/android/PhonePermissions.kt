package app.hermes.android

import android.os.SystemClock
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

internal const val DEFAULT_PHONE_PROMPT_TIMEOUT_MILLIS = 120_000L
internal const val DEFAULT_MAX_PENDING_PHONE_PROMPTS = 32

internal enum class PhonePromptDecision {
    DENY,
    ALLOW_ONCE,
    ALLOW_SESSION,
    ALLOW_PERSISTENT,
}

internal class PhoneFilePolicyContext(
    val subject: MobileGrantSubject,
    val policyEngine: MobileGrantPolicyEngine,
    val coordinator: MobileExecutionCoordinator,
    val inForeground: () -> Boolean = { true },
    val screenUnlocked: () -> Boolean = { true },
    val taskId: () -> String? = { null },
    val sessionId: () -> String? = { null },
    val nowWallMs: () -> Long = System::currentTimeMillis,
    val rootOverride: String? = null,
    val onCancelActive: ((String) -> Unit)? = null,
    val store: MobileGrantStore? = null,
    val allowPersistentPrompt: Boolean = true,
    val allFilesOsPermissionGranted: () -> Boolean = { false },
)

/** Live execution lease tying PhonePermissions approval to the actual file/shell execution lifecycle. */
internal class PhoneFileExecutionLease(
    val allowed: Boolean,
    val autonomous: Boolean,
    val requestId: String,
    val handle: MobileExecutionHandle?,
    private val coordinator: MobileExecutionCoordinator?,
    internal val childLeases: List<PhoneFileExecutionLease> = emptyList(),
    private val nowWallMs: () -> Long = System::currentTimeMillis,
    private val onFinish: () -> Unit = {},
    val denialCode: String? = null,
    val denialReason: String? = null,
    internal val folder: PhoneFolder? = null,
    internal val subject: MobileGrantSubject? = null,
    internal val requestedRoots: Set<String> = emptySet(),
    internal val operation: MobileOperationType? = null,
    internal val taskId: String? = null,
    internal val sessionId: String? = null,
    internal val onCancelActive: ((String) -> Unit)? = null,
    internal val requiresPermittingGrant: Boolean = autonomous && handle?.grantId != null,
    internal val allFilesOsPermissionGranted: () -> Boolean = { false },
    internal val revocationStore: MobileGrantStore? = null,
) {
    private val revokedCancelFired = AtomicBoolean(false)

    fun withDenial(
        code: String?,
        reason: String?,
    ): PhoneFileExecutionLease =
        PhoneFileExecutionLease(
            allowed = allowed,
            autonomous = autonomous,
            requestId = requestId,
            handle = handle,
            coordinator = coordinator,
            childLeases = childLeases,
            nowWallMs = nowWallMs,
            onFinish = onFinish,
            denialCode = code ?: denialCode,
            denialReason = reason ?: denialReason,
            folder = folder,
            subject = subject,
            requestedRoots = requestedRoots,
            operation = operation,
            taskId = taskId,
            sessionId = sessionId,
            onCancelActive = onCancelActive,
            requiresPermittingGrant = requiresPermittingGrant,
            allFilesOsPermissionGranted = allFilesOsPermissionGranted,
            revocationStore = revocationStore,
        )

    internal fun resolveSubject(subjectForFolder: (PhoneFolder) -> MobileGrantSubject?): MobileGrantSubject? =
        subject ?: handle?.subject ?: folder?.let(subjectForFolder)

    internal fun effectiveRoots(): Set<String> {
        if (requestedRoots.isNotEmpty()) return requestedRoots
        val handleRoot =
            handle
                ?.originalRequest
                ?.requestedFileRoot
                ?.trim()
                ?.takeIf(String::isNotEmpty)
        if (handleRoot != null) return setOf(handleRoot)
        return setOfNotNull(folder?.let(::safeFolderRootUri))
    }

    internal fun isHandleInvalidAt(nowWall: Long): Boolean {
        val activeHandle = handle ?: return false
        val coord = coordinator ?: return activeHandle.isCancelled
        return !coord.isHandleValid(activeHandle, nowWall)
    }

    internal fun cancelFromRevocation(
        nowWall: Long,
        fallbackCancel: ((String) -> Unit)? = null,
    ) {
        val callbacks = mutableListOf<() -> Unit>()
        collectAndFenceRevocation(nowWall, fallbackCancel, callbacks)
        callbacks.forEach { callback -> runCatching { callback() } }
    }

    internal fun collectAndFenceRevocation(
        nowWall: Long,
        fallbackCancel: ((String) -> Unit)?,
        callbacks: MutableList<() -> Unit>,
    ) {
        if (!revokedCancelFired.compareAndSet(false, true)) return
        if (childLeases.isNotEmpty()) {
            childLeases.forEach { it.collectAndFenceRevocation(nowWall, fallbackCancel, callbacks) }
        }
        onFinish()
        val activeHandle = handle
        val coord = coordinator
        if (activeHandle != null) {
            val shouldInvokeHandleCancel = activeHandle.cancelled.compareAndSet(false, true)
            if (coord != null) {
                coord.completeFailed(
                    activeHandle,
                    "文件授权已撤销，操作已停止",
                    MobileExecutionStatus.CANCELLED_BY_REVOCATION,
                    nowWall,
                )
                runCatching {
                    coord.recordRevokedFence(activeHandle.subject, listOf(activeHandle.requestId), nowWall)
                }
            }
            if (shouldInvokeHandleCancel) {
                callbacks.add { activeHandle.onCancel() }
            }
        } else if (childLeases.isEmpty()) {
            val cancelHandler = onCancelActive ?: fallbackCancel
            if (cancelHandler != null) {
                callbacks.add { cancelHandler(requestId) }
            }
        }
    }

    fun isStillValid(): Boolean {
        if (!allowed) return false
        if (childLeases.isNotEmpty()) {
            return childLeases.all { it.isStillValid() }
        }
        val activeHandle = handle
        val boundStore = revocationStore
        val boundSubject = subject ?: activeHandle?.subject
        if (activeHandle == null) {
            if (requiresPermittingGrant && boundStore != null && boundSubject != null) {
                return filesGrantStateAllowsScope(
                    store = boundStore,
                    subject = boundSubject,
                    roots = effectiveRoots(),
                    operation = operation,
                    taskId = taskId,
                    sessionId = sessionId,
                    nowWallMs = nowWallMs(),
                    hasAllFilesOsPermission = allFilesOsPermissionGranted(),
                )
            }
            return true
        }
        val grantId = activeHandle.grantId
        if (grantId != null && boundStore != null && boundSubject != null) {
            val boundGrant = boundStore.grantById(boundSubject, grantId)
            if (requiresPermittingGrant && boundGrant == null) {
                return false
            }
            if ((requiresPermittingGrant || activeHandle.consumedBySelf.get()) &&
                boundGrant?.dataScope?.fileAccessTier == FileAccessTier.ALL_FILES &&
                !allFilesOsPermissionGranted()
            ) {
                return false
            }
        }
        val coord = coordinator ?: return !activeHandle.isCancelled
        return coord.isHandleValid(activeHandle, nowWallMs())
    }

    fun finish(
        succeeded: Boolean,
        summary: String = "",
        error: String? = null,
    ) {
        onFinish()
        if (childLeases.isNotEmpty()) {
            childLeases.forEach { it.finish(succeeded, summary, error) }
            return
        }
        val activeHandle = handle ?: return
        val coord = coordinator ?: return
        if (succeeded) {
            coord.completeSucceeded(activeHandle, summary, nowWallMs())
        } else {
            coord.completeFailed(
                activeHandle,
                error ?: "文件操作失败",
                MobileExecutionStatus.FAILED,
                nowWallMs(),
            )
        }
    }
}

internal fun safeFolderRootUri(folder: PhoneFolder): String? =
    runCatching {
        val uri: Any? = folder.uri
        uri?.toString()?.takeIf(String::isNotBlank)
    }.getOrNull()

private fun hasExplicitFilesDeny(
    store: MobileGrantStore,
    subject: MobileGrantSubject,
    operation: MobileOperationType?,
    nowWallMs: Long,
): Boolean =
    store
        .activeGrantsFor(subject, nowWallMs)
        .filter { it.capability == MobileCapability.FILES && it.subject.matches(subject) }
        .any { grant ->
            grant.duration == MobileGrantDuration.DENY &&
                (
                    grant.allowedOperations.isEmpty() ||
                        operation == null ||
                        operation in grant.allowedOperations
                )
        }

private fun selfGrantCoversScope(
    grant: MobileCapabilityGrant,
    roots: Set<String>,
    operation: MobileOperationType?,
    hasAllFilesOsPermission: Boolean = false,
): Boolean {
    if (operation != null && operation !in grant.effectiveSupportedOperations()) return false
    return when (grant.dataScope.fileAccessTier) {
        FileAccessTier.DENIED -> false
        FileAccessTier.ALL_FILES -> hasAllFilesOsPermission
        FileAccessTier.SPECIFIC_FOLDERS ->
            roots.isNotEmpty() &&
                roots.all { root -> root.trim().let { it.isNotEmpty() && it in grant.dataScope.fileRoots } }
    }
}

internal fun filesGrantStateAllowsScope(
    store: MobileGrantStore,
    subject: MobileGrantSubject,
    roots: Set<String>,
    operation: MobileOperationType?,
    taskId: String?,
    sessionId: String?,
    nowWallMs: Long,
    hasAllFilesOsPermission: Boolean = false,
): Boolean {
    if (store.isRetired(subject)) return false
    val activeFiles =
        store
            .activeGrantsFor(subject, nowWallMs)
            .filter { it.capability == MobileCapability.FILES && it.subject.matches(subject) }
    val explicitlyDenied =
        activeFiles.any { grant ->
            grant.duration == MobileGrantDuration.DENY &&
                (
                    grant.allowedOperations.isEmpty() ||
                        operation == null ||
                        operation in grant.allowedOperations
                )
        }
    if (explicitlyDenied) return false
    val permitting =
        activeFiles.filter { grant ->
            grant.isPermittingAt(nowWallMs) &&
                grant.matchesTask(taskId, sessionId) &&
                (operation == null || operation in grant.effectiveSupportedOperations())
        }
    if (permitting.isEmpty()) return false
    if (roots.isEmpty()) {
        return hasAllFilesOsPermission &&
            permitting.any { grant -> grant.dataScope.fileAccessTier == FileAccessTier.ALL_FILES }
    }
    return roots.all { requestedRoot ->
        val trimmed = requestedRoot.trim()
        trimmed.isNotEmpty() &&
            permitting.any { grant ->
                when (grant.dataScope.fileAccessTier) {
                    FileAccessTier.DENIED -> false
                    FileAccessTier.ALL_FILES -> hasAllFilesOsPermission
                    FileAccessTier.SPECIFIC_FOLDERS -> trimmed in grant.dataScope.fileRoots
                }
            }
    }
}

internal sealed interface PhoneFileAccessDecision {
    data class AllowAutonomous(
        val grant: MobileCapabilityGrant,
        val handle: MobileExecutionHandle,
    ) : PhoneFileAccessDecision

    data class PromptUser(
        val reason: ConfirmationReason,
        val detail: String,
        val allowScreenLocked: Boolean,
        val grant: MobileCapabilityGrant?,
        val request: MobileActionAccessRequest,
        val scopeSummary: String,
    ) : PhoneFileAccessDecision

    data class Deny(
        val reason: DenialReason,
        val detail: String,
    ) : PhoneFileAccessDecision
}

internal fun phoneToolOperation(
    tool: String,
    targetExists: Boolean? = null,
): MobileOperationType? =
    when (tool) {
        "read_file", "search_files" -> MobileOperationType.READ
        "patch" -> MobileOperationType.UPDATE
        "write_file" ->
            when (targetExists) {
                false -> MobileOperationType.CREATE
                true -> MobileOperationType.UPDATE
                null -> MobileOperationType.UPDATE
            }
        "terminal" -> MobileOperationType.EXECUTE
        else -> null
    }

internal fun evaluatePhoneFileAccess(
    folderRoot: String,
    folderEditable: Boolean,
    access: PhoneFileRequest,
    policyContext: PhoneFilePolicyContext,
    requestId: String = UUID.randomUUID().toString(),
    onCancel: () -> Unit = {},
    sessionIdOverride: String? = null,
    targetExists: Boolean? = null,
): PhoneFileAccessDecision {
    val operation =
        phoneToolOperation(access.tool, targetExists)
            ?: return PhoneFileAccessDecision.Deny(DenialReason.EXPLICITLY_DENIED, "不支持的文件操作：${access.tool}")
    val nowWall = policyContext.nowWallMs()
    val effectiveSessionId = sessionIdOverride ?: policyContext.sessionId()
    val effectiveTaskId = policyContext.taskId() ?: effectiveSessionId?.let { "$SESSION_BOUND_TASK_PREFIX$it" }
    val request =
        MobileActionAccessRequest(
            subject = policyContext.subject,
            capability = MobileCapability.FILES,
            operation = operation,
            actionName = access.tool,
            requestId = requestId,
            nowWallMs = nowWall,
            taskId = effectiveTaskId,
            sessionId = effectiveSessionId,
            requestedFileRoot = policyContext.rootOverride ?: folderRoot,
            inForeground = policyContext.inForeground(),
            screenUnlocked = policyContext.screenUnlocked(),
            osPermissionGranted = !operation.isMutating || access.tool == "terminal" || folderEditable,
            allFilesOsPermissionGranted = policyContext.allFilesOsPermissionGranted(),
        )
    val scopeSummary = "${access.tool} · ${access.detail.ifBlank { folderRoot }}"
    return when (val decision = policyContext.policyEngine.evaluate(request)) {
        is MobileGrantDecision.AllowAutonomous -> {
            val handle =
                policyContext.coordinator.begin(
                    request = request,
                    grant = decision.grant,
                    autonomous = true,
                    scopeSummary = scopeSummary,
                    initialStatus = MobileExecutionStatus.RUNNING,
                    onCancel = {
                        policyContext.onCancelActive?.invoke(requestId)
                        onCancel()
                    },
                )
            if (handle == null) {
                PhoneFileAccessDecision.Deny(DenialReason.REVOKED, "文件授权已撤销，操作已停止")
            } else if (!policyContext.coordinator.consumeOnceGrantIfNeeded(handle, nowWall)) {
                policyContext.coordinator.completeFailed(handle, "单次授权已使用或已撤销", MobileExecutionStatus.CANCELLED_BY_REVOCATION, nowWall)
                PhoneFileAccessDecision.Deny(DenialReason.REVOKED, "单次授权已使用或已撤销")
            } else {
                PhoneFileAccessDecision.AllowAutonomous(decision.grant, handle)
            }
        }
        is MobileGrantDecision.RequireConfirmation ->
            PhoneFileAccessDecision.PromptUser(
                reason = decision.reason,
                detail = decision.detail,
                allowScreenLocked = decision.grant?.allowScreenLocked == true,
                grant = decision.grant,
                request = request,
                scopeSummary = scopeSummary,
            )
        is MobileGrantDecision.Deny -> {
            policyContext.coordinator.recordStandalone(
                request = request,
                grantId = null,
                autonomous = false,
                scopeSummary = scopeSummary,
                status =
                    if (decision.reason == DenialReason.REVOKED) {
                        MobileExecutionStatus.CANCELLED_BY_REVOCATION
                    } else {
                        MobileExecutionStatus.DENIED
                    },
                error = decision.detail,
            )
            PhoneFileAccessDecision.Deny(decision.reason, decision.detail)
        }
    }
}

internal fun evaluatePhoneFileSave(
    folderRoot: String,
    folderEditable: Boolean,
    write: PhoneWrite,
    policyContext: PhoneFilePolicyContext,
    requestId: String = UUID.randomUUID().toString(),
    fileCount: Int = 1,
    onCancel: () -> Unit = {},
    sessionIdOverride: String? = null,
): PhoneFileAccessDecision {
    if (!folderEditable) {
        return PhoneFileAccessDecision.Deny(DenialReason.OS_PERMISSION_MISSING, "该文件夹未开启写入权限")
    }
    val operation = if (write.previous == null) MobileOperationType.CREATE else MobileOperationType.UPDATE
    val nowWall = policyContext.nowWallMs()
    val effectiveSessionId = sessionIdOverride ?: policyContext.sessionId()
    val effectiveTaskId = policyContext.taskId() ?: effectiveSessionId?.let { "$SESSION_BOUND_TASK_PREFIX$it" }
    val request =
        MobileActionAccessRequest(
            subject = policyContext.subject,
            capability = MobileCapability.FILES,
            operation = operation,
            actionName = if (write.previous == null) "create_file" else "save_file",
            requestId = requestId,
            nowWallMs = nowWall,
            taskId = effectiveTaskId,
            sessionId = effectiveSessionId,
            requestedFileRoot = policyContext.rootOverride ?: folderRoot,
            requestedFileBytes = write.contents.size.toLong(),
            requestedFileCount = fileCount,
            inForeground = policyContext.inForeground(),
            screenUnlocked = policyContext.screenUnlocked(),
            osPermissionGranted = folderEditable,
            allFilesOsPermissionGranted = policyContext.allFilesOsPermissionGranted(),
        )
    val scopeSummary = "保存 ${write.path} (${write.contents.size} B)"
    return when (val decision = policyContext.policyEngine.evaluate(request)) {
        is MobileGrantDecision.AllowAutonomous -> {
            val handle =
                policyContext.coordinator.begin(
                    request = request,
                    grant = decision.grant,
                    autonomous = true,
                    scopeSummary = scopeSummary,
                    initialStatus = MobileExecutionStatus.RUNNING,
                    onCancel = {
                        policyContext.onCancelActive?.invoke(requestId)
                        onCancel()
                    },
                )
            if (handle == null) {
                PhoneFileAccessDecision.Deny(DenialReason.REVOKED, "文件授权已撤销，已停止保存")
            } else if (!policyContext.coordinator.consumeOnceGrantIfNeeded(handle, nowWall)) {
                policyContext.coordinator.completeFailed(handle, "单次授权已使用或已撤销", MobileExecutionStatus.CANCELLED_BY_REVOCATION, nowWall)
                PhoneFileAccessDecision.Deny(DenialReason.REVOKED, "单次授权已使用或已撤销")
            } else {
                PhoneFileAccessDecision.AllowAutonomous(decision.grant, handle)
            }
        }
        is MobileGrantDecision.RequireConfirmation ->
            PhoneFileAccessDecision.PromptUser(
                reason = decision.reason,
                detail = decision.detail,
                allowScreenLocked = decision.grant?.allowScreenLocked == true,
                grant = decision.grant,
                request = request,
                scopeSummary = scopeSummary,
            )
        is MobileGrantDecision.Deny -> {
            policyContext.coordinator.recordStandalone(
                request = request,
                grantId = null,
                autonomous = false,
                scopeSummary = scopeSummary,
                status =
                    if (decision.reason == DenialReason.REVOKED) {
                        MobileExecutionStatus.CANCELLED_BY_REVOCATION
                    } else {
                        MobileExecutionStatus.DENIED
                    },
                error = decision.detail,
            )
            PhoneFileAccessDecision.Deny(decision.reason, decision.detail)
        }
    }
}

internal fun approvedOperationsForAccess(
    tool: String,
    folderEditable: Boolean,
    targetExists: Boolean? = null,
): Set<MobileOperationType> =
    when (tool) {
        "read_file", "search_files" -> setOf(MobileOperationType.READ)
        "patch" -> if (folderEditable) setOf(MobileOperationType.UPDATE) else emptySet()
        "write_file" ->
            when {
                !folderEditable -> emptySet()
                targetExists == false -> setOf(MobileOperationType.CREATE)
                targetExists == true -> setOf(MobileOperationType.UPDATE)
                else -> emptySet()
            }
        "terminal" -> setOf(MobileOperationType.EXECUTE)
        else -> emptySet()
    }

internal fun approvedOperationsForSave(
    write: PhoneWrite,
    folderEditable: Boolean,
): Set<MobileOperationType> =
    when {
        !folderEditable -> emptySet()
        write.previous == null -> setOf(MobileOperationType.CREATE)
        else -> setOf(MobileOperationType.UPDATE)
    }

/**
 * Persists a scoped autonomous [MobileCapability.FILES] grant containing ONLY the operation class
 * actually approved ([approvedOperations]) into [MobileGrantStore] via
 * [PhoneFilePolicyContext.coordinator] when the user chooses `本会话允许`
 * ([PhonePromptDecision.ALLOW_SESSION]) or `持续允许` ([PhonePromptDecision.ALLOW_PERSISTENT]).
 * Preserves existing per-operation confirmation overrides for untouched operations and never
 * silently enables `allowMultiFileWrite` or unrelated operations (such as `EXECUTE`/`DELETE`).
 */
internal fun resolveMultiRootPersistOps(
    roots: List<Pair<String, Boolean>>,
    access: PhoneFileRequest,
): Set<MobileOperationType> {
    if (roots.isEmpty()) return emptySet()
    val perRoot =
        roots.map { (_, editable) ->
            val scoped = if (editable) access else access.withWritable(false)
            approvedOperationsForAccess(scoped.tool, editable, targetExists = null)
        }
    return perRoot.reduce { acc, set -> acc.intersect(set) }
}

internal fun persistFilesGrantForRoots(
    policyContext: PhoneFilePolicyContext,
    targetRoots: Set<String>,
    allEditable: Boolean,
    decision: PhonePromptDecision,
    sessionId: String?,
    approvedOperations: Set<MobileOperationType>,
): MobileCapabilityGrant? {
    if (targetRoots.isEmpty()) return null
    if (decision != PhonePromptDecision.ALLOW_SESSION && decision != PhonePromptDecision.ALLOW_PERSISTENT) {
        return null
    }
    if (decision == PhonePromptDecision.ALLOW_PERSISTENT && !policyContext.allowPersistentPrompt) {
        return null
    }
    val effectiveOps =
        if (allEditable) {
            approvedOperations
        } else {
            approvedOperations.filterNot { it.isMutating && it != MobileOperationType.EXECUTE }.toSet()
        }
    if (effectiveOps.isEmpty()) return null

    val normalizedTargetRoots = targetRoots.mapTo(linkedSetOf()) { it.trim() }.also { it.removeAll(String::isEmpty) }
    if (normalizedTargetRoots.isEmpty()) return null
    val nowWall = policyContext.nowWallMs()
    val existingActive =
        policyContext.store
            ?.activeGrantsFor(policyContext.subject, nowWall)
            ?.filter { it.capability == MobileCapability.FILES && it.duration != MobileGrantDuration.DENY }
            .orEmpty()

    fun MobileCapabilityGrant.hasExactRoots(expected: Set<String>): Boolean =
        dataScope.fileAccessTier == FileAccessTier.SPECIFIC_FOLDERS &&
            dataScope.fileRoots.mapTo(mutableSetOf()) { it.trim() }.apply { removeAll(String::isEmpty) } == expected

    val grant =
        when (decision) {
            PhonePromptDecision.ALLOW_PERSISTENT -> {
                // Only merge into an existing AUTO_IN_SCOPE grant with the exact same root set.
                // Never mutate an explicit ALWAYS_ASK grant in-place, never widen a subset (A -> A+B),
                // and never drop confirmation on unshown roots (A+B -> A).
                val prior =
                    existingActive
                        .filter {
                            it.duration == MobileGrantDuration.PERSISTENT_UNTIL_REVOKED &&
                                it.confirmationMode == MobileConfirmationMode.AUTO_IN_SCOPE &&
                                it.hasExactRoots(normalizedTargetRoots)
                        }.maxByOrNull { it.createdAtWallMs }
                val preservedOverrides =
                    buildMap {
                        putAll(prior?.operationConfirmationOverrides.orEmpty())
                        for (op in effectiveOps) {
                            remove(op)
                        }
                    }
                MobileCapabilityGrant(
                    grantId = prior?.grantId ?: UUID.randomUUID().toString(),
                    subject = policyContext.subject,
                    capability = MobileCapability.FILES,
                    allowedOperations = prior?.allowedOperations.orEmpty() + effectiveOps,
                    dataScope =
                        (prior?.dataScope ?: MobileDataScope()).copy(
                            fileAccessTier = FileAccessTier.SPECIFIC_FOLDERS,
                            fileRoots = normalizedTargetRoots,
                            allowMultiFileWrite = prior?.dataScope?.allowMultiFileWrite == true,
                        ),
                    confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                    operationConfirmationOverrides = preservedOverrides,
                    duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                    allowBackground = prior?.allowBackground ?: false,
                    allowScreenLocked = prior?.allowScreenLocked ?: false,
                    createdAtWallMs = nowWall,
                )
            }
            PhonePromptDecision.ALLOW_SESSION -> {
                val effectiveSession =
                    sessionId?.takeIf(String::isNotBlank)
                        ?: policyContext.sessionId()?.takeIf(String::isNotBlank)
                        ?: return null
                val sessionTaskId = "$SESSION_BOUND_TASK_PREFIX$effectiveSession"
                // Exact root-set AUTO_IN_SCOPE match only: never mutate ALWAYS_ASK in-place or widen across roots.
                val prior =
                    existingActive
                        .filter {
                            it.duration == MobileGrantDuration.DURING_TASK &&
                                it.confirmationMode == MobileConfirmationMode.AUTO_IN_SCOPE &&
                                it.boundTaskId == sessionTaskId &&
                                it.boundSessionId == effectiveSession &&
                                it.hasExactRoots(normalizedTargetRoots)
                        }.maxByOrNull { it.createdAtWallMs }
                val preservedOverrides =
                    buildMap {
                        putAll(prior?.operationConfirmationOverrides.orEmpty())
                        for (op in effectiveOps) {
                            remove(op)
                        }
                    }
                MobileCapabilityGrant(
                    grantId = prior?.grantId ?: UUID.randomUUID().toString(),
                    subject = policyContext.subject,
                    capability = MobileCapability.FILES,
                    allowedOperations = prior?.allowedOperations.orEmpty() + effectiveOps,
                    dataScope =
                        (prior?.dataScope ?: MobileDataScope()).copy(
                            fileAccessTier = FileAccessTier.SPECIFIC_FOLDERS,
                            fileRoots = normalizedTargetRoots,
                            allowMultiFileWrite = prior?.dataScope?.allowMultiFileWrite == true,
                        ),
                    confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                    operationConfirmationOverrides = preservedOverrides,
                    duration = MobileGrantDuration.DURING_TASK,
                    allowBackground = prior?.allowBackground ?: false,
                    allowScreenLocked = prior?.allowScreenLocked ?: false,
                    createdAtWallMs = nowWall,
                    boundTaskId = sessionTaskId,
                    boundSessionId = effectiveSession,
                )
            }
            else -> return null
        }
    return policyContext.coordinator.updateGrant(grant, nowWall).first
}

internal fun persistFilesGrantFromPrompt(
    policyContext: PhoneFilePolicyContext,
    folder: PhoneFolder,
    decision: PhonePromptDecision,
    sessionId: String?,
    approvedOperations: Set<MobileOperationType>,
): MobileCapabilityGrant? =
    persistFilesGrantForRoots(
        policyContext = policyContext,
        targetRoots = setOf(policyContext.rootOverride ?: folder.uri.toString()),
        allEditable = folder.edit,
        decision = decision,
        sessionId = sessionId,
        approvedOperations = approvedOperations,
    )

internal suspend fun executeMultiRootAcquisition(
    roots: List<Pair<String, Boolean>>,
    requestId: String,
    activeLeases: ConcurrentHashMap<String, PhoneFileExecutionLease>,
    onRevoked: () -> Unit,
    acquireOne: suspend (
        idx: Int,
        rootUri: String,
        editable: Boolean,
        childId: String,
        onChildRevoked: () -> Unit,
    ) -> PhoneFileExecutionLease,
    deniedFallback: () -> PhoneFileExecutionLease,
): PhoneFileExecutionLease {
    val childLock = Any()
    val revoked = AtomicBoolean(false)
    val granted = mutableListOf<PhoneFileExecutionLease>()
    val childIds = mutableListOf<String>()

    fun cleanupChildren(error: String) {
        val (idsSnapshot, leasesSnapshot) =
            synchronized(childLock) {
                val ids = childIds.toList()
                val leases = granted.toList()
                childIds.clear()
                granted.clear()
                ids to leases
            }
        val leasesById = leasesSnapshot.associateBy { it.requestId }
        val handledIds = mutableSetOf<String>()
        idsSnapshot.forEach { childId ->
            handledIds.add(childId)
            val target = activeLeases.remove(childId) ?: leasesById[childId]
            target?.finish(succeeded = false, error = error)
        }
        leasesSnapshot.forEach { child ->
            if (child.requestId !in handledIds) {
                activeLeases.remove(child.requestId)
                child.finish(succeeded = false, error = error)
            }
        }
    }
    try {
        for ((idx, rootPair) in roots.withIndex()) {
            if (revoked.get()) {
                cleanupChildren("文件授权已撤销，操作已停止")
                return deniedFallback()
            }
            val (rootUri, editable) = rootPair
            val childId = "$requestId:$idx"
            val lease =
                acquireOne(idx, rootUri, editable, childId) {
                    revoked.set(true)
                    activeLeases.remove(requestId)
                    cleanupChildren("文件授权已撤销，操作已停止")
                    onRevoked()
                }
            if (!lease.allowed) {
                cleanupChildren("未通过全部目录授权")
                val fallback = deniedFallback()
                return if (lease.denialCode != null || lease.denialReason != null) {
                    fallback.withDenial(lease.denialCode, lease.denialReason)
                } else {
                    fallback
                }
            }
            val invalidMidLoop =
                synchronized(childLock) {
                    childIds.add(childId)
                    granted.add(lease)
                    revoked.get() || !lease.isStillValid() || granted.any { !it.isStillValid() }
                }
            if (invalidMidLoop) {
                cleanupChildren("文件授权已撤销，操作已停止")
                return deniedFallback()
            }
        }
    } catch (t: Throwable) {
        cleanupChildren("文件授权已取消")
        throw t
    }
    val (finalIds, finalGranted) =
        synchronized(childLock) {
            if (revoked.get() || granted.any { !it.isStillValid() }) {
                null
            } else {
                childIds.toList() to granted.toList()
            }
        } ?: run {
            cleanupChildren("文件授权已撤销，操作已停止")
            return deniedFallback()
        }
    val composite =
        PhoneFileExecutionLease(
            allowed = true,
            autonomous = finalGranted.all { it.autonomous },
            requestId = requestId,
            handle = null,
            coordinator = null,
            childLeases = finalGranted,
            onFinish = {
                activeLeases.remove(requestId)
                finalIds.forEach { activeLeases.remove(it) }
            },
        )
    activeLeases[requestId] = composite
    if (revoked.get() || !composite.isStillValid()) {
        activeLeases.remove(requestId)
        cleanupChildren("文件授权已撤销，操作已停止")
        return deniedFallback()
    }
    return composite
}

internal object PhonePermissions {
    @Volatile
    private var policyProvider: ((PhoneFolder) -> PhoneFilePolicyContext?)? = null

    @Volatile
    private var activePolicyRecheck: ((MobileGrantSubject?) -> Unit)? = null

    @Volatile
    var promptTimeoutMillis: Long = DEFAULT_PHONE_PROMPT_TIMEOUT_MILLIS

    @Volatile
    var maxPendingPrompts: Int = DEFAULT_MAX_PENDING_PHONE_PROMPTS

    fun bindPolicyProvider(provider: ((PhoneFolder) -> PhoneFilePolicyContext?)?) {
        policyProvider = provider
    }

    /** Re-evaluates active prompts and leases (e.g. on ON_RESUME after returning from Android Settings). */
    fun recheckFilesPolicy(changed: MobileGrantSubject? = null) {
        activePolicyRecheck?.invoke(changed)
    }

    /**
     * Binds [PhonePermissions] to [store] and [coordinator] for the active account/bot/folder.
     * Returns an [AutoCloseable] handle that unbinds cleanly when disposed (only if still current).
     */
    fun bindSubjectPolicy(
        store: MobileGrantStore,
        coordinator: MobileExecutionCoordinator,
        subjectForFolder: (PhoneFolder) -> MobileGrantSubject?,
        inForeground: () -> Boolean = { true },
        screenUnlocked: () -> Boolean = { true },
        taskId: () -> String? = { null },
        sessionId: () -> String? = { null },
        nowWallMs: () -> Long = System::currentTimeMillis,
        onCancelActive: ((String) -> Unit)? = null,
        allowPersistentPrompt: (PhoneFolder) -> Boolean = { true },
        allFilesOsPermissionGranted: () -> Boolean = { false },
    ): AutoCloseable {
        val engine = MobileGrantPolicyEngine(store, coordinator)
        val provider: (PhoneFolder) -> PhoneFilePolicyContext? = { folder ->
            subjectForFolder(folder)?.let { subject ->
                PhoneFilePolicyContext(
                    subject = subject,
                    policyEngine = engine,
                    coordinator = coordinator,
                    inForeground = inForeground,
                    screenUnlocked = screenUnlocked,
                    taskId = taskId,
                    sessionId = sessionId,
                    nowWallMs = nowWallMs,
                    onCancelActive = onCancelActive,
                    store = store,
                    allowPersistentPrompt = allowPersistentPrompt(folder),
                    allFilesOsPermissionGranted = allFilesOsPermissionGranted,
                )
            }
        }
        policyProvider = provider
        val recheck: (MobileGrantSubject?) -> Unit = { changed ->
            revokeInvalidFilesState(
                store = store,
                changed = changed,
                subjectForFolder = subjectForFolder,
                nowWallMs = nowWallMs,
                onCancelActive = onCancelActive,
                clearFallbackSessionAllowances = false,
            )
        }
        activePolicyRecheck = recheck
        val listener =
            store.addListener { changed ->
                revokeInvalidFilesState(
                    store = store,
                    changed = changed,
                    subjectForFolder = subjectForFolder,
                    nowWallMs = nowWallMs,
                    onCancelActive = onCancelActive,
                )
            }
        val closed = AtomicBoolean(false)
        return AutoCloseable {
            if (closed.compareAndSet(false, true)) {
                listener.close()
                if (activePolicyRecheck === recheck) {
                    activePolicyRecheck = null
                }
                if (policyProvider === provider) {
                    policyProvider = null
                }
            }
        }
    }

    private fun isChoiceRevoked(
        choice: Choice,
        store: MobileGrantStore,
        subject: MobileGrantSubject,
        nowWall: Long,
        requirePermittingGrant: Boolean = false,
    ): Boolean {
        if (store.isRetired(subject)) return true
        if (hasExplicitFilesDeny(store, subject, choice.operation, nowWall)) return true
        if (choice.capturedSubjectGen != null && store.subjectGenerationFor(subject) != choice.capturedSubjectGen) {
            return true
        }
        if (choice.capturedFilesCapGen != null &&
            store.capabilityGenerationFor(subject, MobileCapability.FILES) != choice.capturedFilesCapGen
        ) {
            return true
        }
        if (choice.hadPermittingFilesGrant || requirePermittingGrant) {
            val roots = choice.requestedRoots.ifEmpty { setOfNotNull(safeFolderRootUri(choice.folder)) }
            if (!filesGrantStateAllowsScope(
                    store = store,
                    subject = subject,
                    roots = roots,
                    operation = choice.operation,
                    taskId = choice.taskId,
                    sessionId = choice.sessionId,
                    nowWallMs = nowWall,
                    hasAllFilesOsPermission = choice.allFilesOsPermissionGranted(),
                )
            ) {
                return true
            }
        }
        return false
    }

    private fun isLeaseRevoked(
        lease: PhoneFileExecutionLease,
        store: MobileGrantStore,
        changed: MobileGrantSubject?,
        subjectForFolder: (PhoneFolder) -> MobileGrantSubject?,
        nowWall: Long,
        requirePermittingGrant: Boolean = false,
    ): Boolean {
        if (lease.childLeases.isNotEmpty()) {
            return lease.childLeases.any {
                isLeaseRevoked(it, store, changed, subjectForFolder, nowWall, requirePermittingGrant)
            }
        }
        val subject = lease.resolveSubject(subjectForFolder) ?: return false
        if (changed != null && !changed.matches(subject)) return false
        if (store.isRetired(subject)) return true
        val roots = lease.effectiveRoots()
        if (hasExplicitFilesDeny(store, subject, lease.operation, nowWall)) return true
        if (lease.isHandleInvalidAt(nowWall)) return true
        val activeHandle = lease.handle
        if (activeHandle?.consumedBySelf?.get() == true) {
            val grantId = activeHandle.grantId ?: return true
            val selfGrant = store.grantById(subject, grantId) ?: return true
            if (selfGrant.isRevoked || selfGrant.duration == MobileGrantDuration.DENY || selfGrant.isExpired(nowWall)) {
                return true
            }
            return !selfGrantCoversScope(
                selfGrant,
                roots,
                lease.operation,
                hasAllFilesOsPermission = lease.allFilesOsPermissionGranted(),
            )
        }
        if ((lease.requiresPermittingGrant || requirePermittingGrant) &&
            !filesGrantStateAllowsScope(
                store = store,
                subject = subject,
                roots = roots,
                operation = lease.operation,
                taskId = lease.taskId ?: activeHandle?.taskId,
                sessionId = lease.sessionId ?: activeHandle?.originalRequest?.sessionId,
                nowWallMs = nowWall,
                hasAllFilesOsPermission = lease.allFilesOsPermissionGranted(),
            )
        ) {
            return true
        }
        return false
    }

    private fun revokeInvalidFilesState(
        store: MobileGrantStore,
        changed: MobileGrantSubject?,
        subjectForFolder: (PhoneFolder) -> MobileGrantSubject?,
        nowWallMs: () -> Long,
        onCancelActive: ((String) -> Unit)? = null,
        requirePermittingGrant: Boolean = false,
        clearFallbackSessionAllowances: Boolean = true,
    ) {
        if (clearFallbackSessionAllowances) {
            if (changed == null) {
                fallbackSessionAllowances.clear()
            } else {
                val ownerProfilePrefix = "${changed.accountIdentity}\u0000${changed.botProfile}\u0000"
                fallbackSessionAllowances.keys.removeIf { it.startsWith(ownerProfilePrefix) }
            }
        }
        val nowWall = nowWallMs()
        val choicesToDismiss =
            pending
                .toList()
                .filter { choice ->
                    val subject = choice.policySubject ?: subjectForFolder(choice.folder)
                    subject != null &&
                        (changed == null || changed.matches(subject)) &&
                        isChoiceRevoked(choice, store, subject, nowWall, requirePermittingGrant)
                }
        val leasesToCancel =
            activeLeases.entries
                .toList()
                .filter { (_, lease) ->
                    isLeaseRevoked(lease, store, changed, subjectForFolder, nowWall, requirePermittingGrant)
                }
        choicesToDismiss.forEach { it.decision.complete(PhonePromptResult.Unavailable) }
        val callbacks = mutableListOf<() -> Unit>()
        leasesToCancel.forEach { (requestId, lease) ->
            activeLeases.remove(requestId, lease)
            lease.collectAndFenceRevocation(nowWall, onCancelActive, callbacks)
        }
        callbacks.forEach { callback -> runCatching { callback() } }
    }

    private class Choice(
        val folder: PhoneFolder,
        val title: String,
        val detail: String,
        val deadline: Long,
        val whole: Boolean = false,
        val writing: Boolean = false,
        val allowScreenLocked: Boolean = false,
        val reasonNote: String? = null,
        val canPersistSession: Boolean = true,
        val canPersistPersistent: Boolean = false,
        val rootSummary: String? = null,
        val policySubject: MobileGrantSubject? = null,
        val requestedRoots: Set<String> = emptySet(),
        val operation: MobileOperationType? = null,
        val taskId: String? = null,
        val sessionId: String? = null,
        val hadPermittingFilesGrant: Boolean = false,
        val capturedSubjectGen: Long? = null,
        val capturedFilesCapGen: Long? = null,
        val store: MobileGrantStore? = null,
        val nowWallMs: () -> Long = System::currentTimeMillis,
        val allFilesOsPermissionGranted: () -> Boolean = { false },
    ) {
        val answerBy: Long =
            run {
                val now = SystemClock.elapsedRealtime()
                val timeout = promptTimeoutMillis.coerceAtLeast(1_000L)
                val byTimeout = if (Long.MAX_VALUE - now < timeout) Long.MAX_VALUE else now + timeout
                minOf(byTimeout, deadline)
            }
        val decision = CompletableDeferred<PhonePromptResult>()
    }

    private sealed interface PhonePromptResult {
        data class Decided(
            val decision: PhonePromptDecision,
        ) : PhonePromptResult

        data object TimedOut : PhonePromptResult

        data object Unavailable : PhonePromptResult
    }

    private val pending = mutableStateListOf<Choice>()
    private val activeLeases = ConcurrentHashMap<String, PhoneFileExecutionLease>()

    @Volatile
    internal var existsResolver: ((PhoneFolder, String) -> Boolean?)? = null
    private val fallbackSessionAllowances = ConcurrentHashMap<String, Boolean>()

    private fun fallbackSessionKey(
        folder: PhoneFolder,
        sessionId: String?,
        operation: MobileOperationType,
    ): String = "${folder.owner}\u0000${folder.profile}\u0000${folder.revision}\u0000${sessionId.orEmpty()}\u0000${operation.wireKey}"

    fun attachRevocationObserver(
        store: MobileGrantStore,
        subject: MobileGrantSubject,
        folder: PhoneFolder,
        nowWallMs: () -> Long = System::currentTimeMillis,
        onCancelActive: ((String) -> Unit)? = null,
    ): AutoCloseable =
        store.addListener { changed ->
            if (changed == null || changed.matches(subject)) {
                revokeInvalidFilesState(
                    store = store,
                    changed = changed,
                    subjectForFolder = { target -> if (target == folder) subject else null },
                    nowWallMs = nowWallMs,
                    onCancelActive = onCancelActive,
                    requirePermittingGrant = true,
                )
            }
        }

    fun activeLeaseCount(): Int = activeLeases.size

    fun hasActiveLease(requestId: String): Boolean = activeLeases.containsKey(requestId)

    fun completeExecution(
        requestId: String,
        succeeded: Boolean,
        summary: String = "",
        error: String? = null,
    ) {
        activeLeases.remove(requestId)?.finish(succeeded, summary, error)
    }

    private fun deniedLease(
        requestId: String,
        handle: MobileExecutionHandle?,
        policyContext: PhoneFilePolicyContext?,
        denialCode: String = PHONE_OUTCOME_EXPLICIT_DENIED_CODE,
        denialReason: String = PHONE_OUTCOME_EXPLICIT_DENIED_REASON,
    ): PhoneFileExecutionLease =
        PhoneFileExecutionLease(
            allowed = false,
            autonomous = false,
            requestId = requestId,
            handle = handle,
            coordinator = policyContext?.coordinator,
            nowWallMs = policyContext?.nowWallMs ?: System::currentTimeMillis,
            denialCode = denialCode,
            denialReason = denialReason,
        )

    private fun finalizeApprovedPrompt(
        policyContext: PhoneFilePolicyContext?,
        promptInfo: PhoneFileAccessDecision.PromptUser?,
        promptHandle: MobileExecutionHandle?,
        folder: PhoneFolder,
        requestId: String,
        sessionId: String?,
        approvedOperations: Set<MobileOperationType>,
        promptResult: PhonePromptResult,
        onRevoked: () -> Unit,
    ): PhoneFileExecutionLease {
        val choiceResult =
            when (promptResult) {
                PhonePromptResult.TimedOut -> {
                    promptHandle?.let {
                        policyContext?.coordinator?.completeFailed(
                            it,
                            "文件访问确认已超时",
                            MobileExecutionStatus.TIMED_OUT,
                            policyContext.nowWallMs(),
                        )
                    }
                    return deniedLease(
                        requestId,
                        promptHandle,
                        policyContext,
                        PHONE_OUTCOME_EXPIRED_CODE,
                        PHONE_OUTCOME_APPROVAL_TIMEOUT_REASON,
                    )
                }
                PhonePromptResult.Unavailable -> {
                    promptHandle?.let {
                        policyContext?.coordinator?.completeFailed(
                            it,
                            "文件访问确认已取消或失效",
                            MobileExecutionStatus.CANCELLED_BY_REVOCATION,
                            policyContext.nowWallMs(),
                        )
                    }
                    return deniedLease(
                        requestId,
                        promptHandle,
                        policyContext,
                        PHONE_OUTCOME_INVALID_CODE,
                        PHONE_OUTCOME_INVALID_REASON,
                    )
                }
                is PhonePromptResult.Decided -> promptResult.decision
            }
        if (choiceResult == PhonePromptDecision.DENY) {
            promptHandle?.let {
                policyContext?.coordinator?.completeFailed(
                    it,
                    "未获得本次文件操作确认",
                    MobileExecutionStatus.DENIED,
                    policyContext.nowWallMs(),
                )
            }
            return deniedLease(requestId, promptHandle, policyContext)
        }
        val effectiveSessionId = sessionId?.takeIf(String::isNotBlank) ?: policyContext?.sessionId()?.takeIf(String::isNotBlank)
        if (policyContext == null) {
            if (choiceResult == PhonePromptDecision.ALLOW_SESSION && !effectiveSessionId.isNullOrBlank()) {
                for (op in approvedOperations) {
                    fallbackSessionAllowances[fallbackSessionKey(folder, effectiveSessionId, op)] = true
                }
            }
            val lease =
                PhoneFileExecutionLease(
                    allowed = true,
                    autonomous = false,
                    requestId = requestId,
                    handle = null,
                    coordinator = null,
                    onFinish = { activeLeases.remove(requestId) },
                )
            activeLeases[requestId] = lease
            return lease
        }

        if (promptHandle != null && !policyContext.coordinator.isHandleValid(promptHandle, policyContext.nowWallMs())) {
            return deniedLease(requestId, promptHandle, policyContext, PHONE_OUTCOME_INVALID_CODE, PHONE_OUTCOME_INVALID_REASON)
        }

        var persistedGrant: MobileCapabilityGrant? = null
        if (choiceResult == PhonePromptDecision.ALLOW_SESSION || choiceResult == PhonePromptDecision.ALLOW_PERSISTENT) {
            persistedGrant =
                runCatching {
                    persistFilesGrantFromPrompt(
                        policyContext = policyContext,
                        folder = folder,
                        decision = choiceResult,
                        sessionId = effectiveSessionId,
                        approvedOperations = approvedOperations,
                    )
                }.getOrNull()
            if (persistedGrant == null &&
                choiceResult == PhonePromptDecision.ALLOW_SESSION &&
                promptInfo?.reason == ConfirmationReason.NO_GRANT &&
                !effectiveSessionId.isNullOrBlank()
            ) {
                for (op in approvedOperations) {
                    fallbackSessionAllowances[fallbackSessionKey(folder, effectiveSessionId, op)] = true
                }
            }
        }

        var activeHandle = promptHandle
        if (activeHandle != null) {
            if (!policyContext.coordinator.markRunning(activeHandle)) {
                if (persistedGrant != null && promptInfo != null) {
                    val modeLabel = if (choiceResult == PhonePromptDecision.ALLOW_PERSISTENT) "持续允许" else "本会话允许"
                    policyContext.coordinator.completeSucceeded(
                        activeHandle,
                        "已升级为$modeLabel",
                        policyContext.nowWallMs(),
                    )
                    activeHandle =
                        policyContext.coordinator.begin(
                            request = promptInfo.request.copy(requestId = "$requestId:exec", nowWallMs = policyContext.nowWallMs()),
                            grant = persistedGrant,
                            autonomous = true,
                            scopeSummary = promptInfo.scopeSummary,
                            initialStatus = MobileExecutionStatus.RUNNING,
                            onCancel = {
                                activeLeases.remove(requestId)
                                dismiss(folder)
                                policyContext.onCancelActive?.invoke(requestId)
                                onRevoked()
                            },
                        ) ?: return deniedLease(requestId, null, policyContext, PHONE_OUTCOME_INVALID_CODE, PHONE_OUTCOME_INVALID_REASON)
                } else {
                    return deniedLease(requestId, activeHandle, policyContext, PHONE_OUTCOME_INVALID_CODE, PHONE_OUTCOME_INVALID_REASON)
                }
            }
        }
        val lease =
            PhoneFileExecutionLease(
                allowed = true,
                autonomous = persistedGrant != null,
                requestId = requestId,
                handle = activeHandle,
                coordinator = policyContext.coordinator,
                nowWallMs = policyContext.nowWallMs,
                onFinish = { activeLeases.remove(requestId) },
                folder = folder,
                subject = policyContext.subject,
                requestedRoots = setOfNotNull(policyContext.rootOverride ?: safeFolderRootUri(folder)),
                operation = activeHandle?.operation ?: promptInfo?.request?.operation,
                taskId = activeHandle?.taskId ?: promptInfo?.request?.taskId,
                sessionId = effectiveSessionId,
                onCancelActive = policyContext.onCancelActive,
                requiresPermittingGrant = persistedGrant != null,
                allFilesOsPermissionGranted = policyContext.allFilesOsPermissionGranted,
                revocationStore = policyContext.store,
            )
        activeLeases[requestId] = lease
        return lease
    }

    suspend fun beginAccess(
        folder: PhoneFolder,
        access: PhoneFileRequest,
        deadline: Long,
        requestId: String = UUID.randomUUID().toString(),
        onRevoked: () -> Unit = {},
        sessionId: String? = null,
        targetExists: Boolean? = null,
    ): PhoneFileExecutionLease {
        val policyContext = policyProvider?.invoke(folder)
        val resolvedExists =
            targetExists ?: if (access.tool == "write_file" && access.path != null) {
                existsResolver?.invoke(folder, access.path)
            } else {
                null
            }
        val operation =
            phoneToolOperation(access.tool, resolvedExists)
                ?: return deniedLease(requestId, null, policyContext, PHONE_OUTCOME_INVALID_CODE, PHONE_OUTCOME_INVALID_REASON)
        val effectiveSessionId = sessionId?.takeIf(String::isNotBlank) ?: policyContext?.sessionId()?.takeIf(String::isNotBlank)
        val approvedOps = approvedOperationsForAccess(access.tool, folder.edit, resolvedExists)
        var allowLocked = false
        var reasonNote: String? = null
        var promptInfo: PhoneFileAccessDecision.PromptUser? = null
        if (policyContext != null) {
            when (
                val decision =
                    evaluatePhoneFileAccess(
                        folderRoot = policyContext.rootOverride ?: safeFolderRootUri(folder).orEmpty(),
                        folderEditable = folder.edit,
                        access = access,
                        policyContext = policyContext,
                        requestId = requestId,
                        onCancel = {
                            activeLeases.remove(requestId)
                            dismiss(folder)
                            onRevoked()
                        },
                        sessionIdOverride = effectiveSessionId,
                        targetExists = resolvedExists,
                    )
            ) {
                is PhoneFileAccessDecision.AllowAutonomous -> {
                    val lease =
                        PhoneFileExecutionLease(
                            allowed = true,
                            autonomous = true,
                            requestId = requestId,
                            handle = decision.handle,
                            coordinator = policyContext.coordinator,
                            nowWallMs = policyContext.nowWallMs,
                            onFinish = { activeLeases.remove(requestId) },
                            folder = folder,
                            subject = policyContext.subject,
                            requestedRoots = setOfNotNull(policyContext.rootOverride ?: safeFolderRootUri(folder)),
                            operation = operation,
                            taskId = decision.handle.taskId,
                            sessionId = effectiveSessionId,
                            onCancelActive = policyContext.onCancelActive,
                            requiresPermittingGrant = true,
                            allFilesOsPermissionGranted = policyContext.allFilesOsPermissionGranted,
                            revocationStore = policyContext.store,
                        )
                    activeLeases[requestId] = lease
                    return lease
                }
                is PhoneFileAccessDecision.Deny ->
                    return deniedLease(requestId, null, policyContext)
                is PhoneFileAccessDecision.PromptUser -> {
                    if (decision.reason == ConfirmationReason.NO_GRANT &&
                        fallbackSessionAllowances[fallbackSessionKey(folder, effectiveSessionId, operation)] == true
                    ) {
                        val handle =
                            policyContext.coordinator.begin(
                                request = decision.request,
                                grant = decision.grant,
                                autonomous = true,
                                scopeSummary = decision.scopeSummary,
                                initialStatus = MobileExecutionStatus.RUNNING,
                                onCancel = {
                                    activeLeases.remove(requestId)
                                    dismiss(folder)
                                    policyContext.onCancelActive?.invoke(requestId)
                                    onRevoked()
                                },
                            ) ?: return deniedLease(
                                requestId,
                                null,
                                policyContext,
                                PHONE_OUTCOME_INVALID_CODE,
                                PHONE_OUTCOME_INVALID_REASON,
                            )
                        val lease =
                            PhoneFileExecutionLease(
                                allowed = true,
                                autonomous = true,
                                requestId = requestId,
                                handle = handle,
                                coordinator = policyContext.coordinator,
                                nowWallMs = policyContext.nowWallMs,
                                onFinish = { activeLeases.remove(requestId) },
                                folder = folder,
                                subject = policyContext.subject,
                                requestedRoots = setOfNotNull(policyContext.rootOverride ?: safeFolderRootUri(folder)),
                                operation = operation,
                                taskId = handle.taskId,
                                sessionId = effectiveSessionId,
                                onCancelActive = policyContext.onCancelActive,
                                requiresPermittingGrant = false,
                                allFilesOsPermissionGranted = policyContext.allFilesOsPermissionGranted,
                                revocationStore = policyContext.store,
                            )
                        activeLeases[requestId] = lease
                        return lease
                    }
                    allowLocked = decision.allowScreenLocked
                    reasonNote = decision.detail
                    promptInfo = decision
                }
            }
        } else if (!effectiveSessionId.isNullOrBlank() &&
            fallbackSessionAllowances[fallbackSessionKey(folder, effectiveSessionId, operation)] == true
        ) {
            val lease =
                PhoneFileExecutionLease(
                    allowed = true,
                    autonomous = true,
                    requestId = requestId,
                    handle = null,
                    coordinator = null,
                    onFinish = { activeLeases.remove(requestId) },
                )
            activeLeases[requestId] = lease
            return lease
        }
        val title =
            when (access.tool) {
                "terminal" -> "在这台手机上运行命令？"
                "search_files" -> "搜索这台手机上的文件？"
                "read_file" -> "读取这台手机上的文件？"
                "write_file" -> if (resolvedExists == false) "准备在手机上新建文件？" else "准备修改手机上的文件？"
                "patch" -> "准备修改手机上的文件？"
                else -> return deniedLease(requestId, null, policyContext, PHONE_OUTCOME_INVALID_CODE, PHONE_OUTCOME_INVALID_REASON)
            }
        val canPersistSession =
            approvedOps.isNotEmpty() && !effectiveSessionId.isNullOrBlank()
        val accessRoots = setOfNotNull(policyContext?.rootOverride ?: safeFolderRootUri(folder))
        val accessStore = policyContext?.store
        val accessSubject = policyContext?.subject
        val accessNowWall = policyContext?.nowWallMs?.invoke() ?: System.currentTimeMillis()
        val choice =
            Choice(
                folder = folder,
                title = title,
                detail = access.detail,
                deadline = deadline,
                whole = access.path == null,
                allowScreenLocked = allowLocked,
                reasonNote = reasonNote,
                canPersistSession = canPersistSession,
                canPersistPersistent = policyContext != null && policyContext.allowPersistentPrompt && approvedOps.isNotEmpty(),
                policySubject = accessSubject,
                requestedRoots = accessRoots,
                operation = operation,
                taskId = promptInfo?.request?.taskId,
                sessionId = effectiveSessionId,
                hadPermittingFilesGrant =
                    accessStore != null &&
                        accessSubject != null &&
                        filesGrantStateAllowsScope(
                            store = accessStore,
                            subject = accessSubject,
                            roots = accessRoots,
                            operation = operation,
                            taskId = promptInfo?.request?.taskId,
                            sessionId = effectiveSessionId,
                            nowWallMs = accessNowWall,
                            hasAllFilesOsPermission = policyContext.allFilesOsPermissionGranted(),
                        ),
                capturedSubjectGen =
                    if (accessStore != null && accessSubject != null) accessStore.subjectGenerationFor(accessSubject) else null,
                capturedFilesCapGen =
                    if (accessStore != null && accessSubject != null) {
                        accessStore.capabilityGenerationFor(accessSubject, MobileCapability.FILES)
                    } else {
                        null
                    },
                store = accessStore,
                nowWallMs = policyContext?.nowWallMs ?: System::currentTimeMillis,
                allFilesOsPermissionGranted = policyContext?.allFilesOsPermissionGranted ?: { false },
            )
        val promptHandle =
            if (policyContext != null && promptInfo != null) {
                policyContext.coordinator.begin(
                    request = promptInfo.request,
                    grant = promptInfo.grant,
                    autonomous = false,
                    scopeSummary = promptInfo.scopeSummary,
                    initialStatus = MobileExecutionStatus.AWAITING_CONFIRMATION,
                    onCancel = {
                        activeLeases.remove(requestId)
                        choice.decision.complete(PhonePromptResult.Unavailable)
                        policyContext.onCancelActive?.invoke(requestId)
                        onRevoked()
                    },
                ) ?: return deniedLease(requestId, null, policyContext, PHONE_OUTCOME_INVALID_CODE, PHONE_OUTCOME_INVALID_REASON)
            } else {
                null
            }
        val choiceResult =
            try {
                request(choice)
            } catch (error: Throwable) {
                activeLeases.remove(requestId)
                promptHandle?.let {
                    policyContext?.coordinator?.completeFailed(
                        it,
                        if (error is CancellationException) {
                            "文件访问确认已取消"
                        } else {
                            error.message?.takeIf(String::isNotBlank) ?: "文件访问确认异常中断"
                        },
                        if (error is CancellationException) {
                            MobileExecutionStatus.CANCELLED_BY_USER
                        } else {
                            MobileExecutionStatus.FAILED
                        },
                        policyContext.nowWallMs(),
                    )
                }
                throw error
            }
        return finalizeApprovedPrompt(
            policyContext = policyContext,
            promptInfo = promptInfo,
            promptHandle = promptHandle,
            folder = folder,
            requestId = requestId,
            sessionId = effectiveSessionId,
            approvedOperations = approvedOps,
            promptResult = choiceResult,
            onRevoked = onRevoked,
        )
    }

    suspend fun beginSave(
        folder: PhoneFolder,
        write: PhoneWrite,
        deadline: Long,
        requestId: String = UUID.randomUUID().toString(),
        onRevoked: () -> Unit = {},
        sessionId: String? = null,
    ): PhoneFileExecutionLease {
        if (!folder.edit) return deniedLease(requestId, null, null)
        val policyContext = policyProvider?.invoke(folder)
        val operation = if (write.previous == null) MobileOperationType.CREATE else MobileOperationType.UPDATE
        val effectiveSessionId = sessionId?.takeIf(String::isNotBlank) ?: policyContext?.sessionId()?.takeIf(String::isNotBlank)
        val approvedOps = approvedOperationsForSave(write, folder.edit)
        var allowLocked = false
        var reasonNote: String? = null
        var promptInfo: PhoneFileAccessDecision.PromptUser? = null
        if (policyContext != null) {
            when (
                val decision =
                    evaluatePhoneFileSave(
                        folderRoot = policyContext.rootOverride ?: folder.uri.toString(),
                        folderEditable = folder.edit,
                        write = write,
                        policyContext = policyContext,
                        requestId = requestId,
                        onCancel = {
                            activeLeases.remove(requestId)
                            dismiss(folder)
                            onRevoked()
                        },
                        sessionIdOverride = effectiveSessionId,
                    )
            ) {
                is PhoneFileAccessDecision.AllowAutonomous -> {
                    val lease =
                        PhoneFileExecutionLease(
                            allowed = true,
                            autonomous = true,
                            requestId = requestId,
                            handle = decision.handle,
                            coordinator = policyContext.coordinator,
                            nowWallMs = policyContext.nowWallMs,
                            onFinish = { activeLeases.remove(requestId) },
                            folder = folder,
                            subject = policyContext.subject,
                            requestedRoots = setOfNotNull(policyContext.rootOverride ?: safeFolderRootUri(folder)),
                            operation = operation,
                            taskId = decision.handle.taskId,
                            sessionId = effectiveSessionId,
                            onCancelActive = policyContext.onCancelActive,
                            requiresPermittingGrant = true,
                            allFilesOsPermissionGranted = policyContext.allFilesOsPermissionGranted,
                            revocationStore = policyContext.store,
                        )
                    activeLeases[requestId] = lease
                    return lease
                }
                is PhoneFileAccessDecision.Deny ->
                    return deniedLease(requestId, null, policyContext)
                is PhoneFileAccessDecision.PromptUser -> {
                    if (decision.reason == ConfirmationReason.NO_GRANT &&
                        fallbackSessionAllowances[fallbackSessionKey(folder, effectiveSessionId, operation)] == true
                    ) {
                        val handle =
                            policyContext.coordinator.begin(
                                request = decision.request,
                                grant = decision.grant,
                                autonomous = true,
                                scopeSummary = decision.scopeSummary,
                                initialStatus = MobileExecutionStatus.RUNNING,
                                onCancel = {
                                    activeLeases.remove(requestId)
                                    dismiss(folder)
                                    policyContext.onCancelActive?.invoke(requestId)
                                    onRevoked()
                                },
                            ) ?: return deniedLease(
                                requestId,
                                null,
                                policyContext,
                                PHONE_OUTCOME_INVALID_CODE,
                                PHONE_OUTCOME_INVALID_REASON,
                            )
                        val lease =
                            PhoneFileExecutionLease(
                                allowed = true,
                                autonomous = true,
                                requestId = requestId,
                                handle = handle,
                                coordinator = policyContext.coordinator,
                                nowWallMs = policyContext.nowWallMs,
                                onFinish = { activeLeases.remove(requestId) },
                                folder = folder,
                                subject = policyContext.subject,
                                requestedRoots = setOfNotNull(policyContext.rootOverride ?: safeFolderRootUri(folder)),
                                operation = operation,
                                taskId = handle.taskId,
                                sessionId = effectiveSessionId,
                                onCancelActive = policyContext.onCancelActive,
                                requiresPermittingGrant = false,
                                allFilesOsPermissionGranted = policyContext.allFilesOsPermissionGranted,
                                revocationStore = policyContext.store,
                            )
                        activeLeases[requestId] = lease
                        return lease
                    }
                    allowLocked = decision.allowScreenLocked
                    reasonNote = decision.detail
                    promptInfo = decision
                }
            }
        } else if (!effectiveSessionId.isNullOrBlank() &&
            fallbackSessionAllowances[fallbackSessionKey(folder, effectiveSessionId, operation)] == true
        ) {
            val lease =
                PhoneFileExecutionLease(
                    allowed = true,
                    autonomous = true,
                    requestId = requestId,
                    handle = null,
                    coordinator = null,
                    onFinish = { activeLeases.remove(requestId) },
                )
            activeLeases[requestId] = lease
            return lease
        }
        val title = if (write.previous == null) "在手机上创建文件？" else "覆盖手机上的文件？"
        val text = runCatching { write.contents.decodeToString(throwOnInvalidSequence = true) }.getOrNull()
        val body =
            text?.takeIf { '\u0000' !in it }?.let {
                if (it.length <= 8192) it else it.take(8192) + "\n…（仅显示开头）"
            } ?: "二进制文件"
        val canPersistSession =
            approvedOps.isNotEmpty() && !effectiveSessionId.isNullOrBlank()
        val saveRoots = setOfNotNull(policyContext?.rootOverride ?: safeFolderRootUri(folder))
        val saveStore = policyContext?.store
        val saveSubject = policyContext?.subject
        val saveNowWall = policyContext?.nowWallMs?.invoke() ?: System.currentTimeMillis()
        val choice =
            Choice(
                folder = folder,
                title = title,
                detail = "${write.path}  ·  ${write.contents.size} B\n\n$body",
                deadline = deadline,
                writing = true,
                allowScreenLocked = allowLocked,
                reasonNote = reasonNote,
                canPersistSession = canPersistSession,
                canPersistPersistent = policyContext != null && policyContext.allowPersistentPrompt && approvedOps.isNotEmpty(),
                policySubject = saveSubject,
                requestedRoots = saveRoots,
                operation = operation,
                taskId = promptInfo?.request?.taskId,
                sessionId = effectiveSessionId,
                hadPermittingFilesGrant =
                    saveStore != null &&
                        saveSubject != null &&
                        filesGrantStateAllowsScope(
                            store = saveStore,
                            subject = saveSubject,
                            roots = saveRoots,
                            operation = operation,
                            taskId = promptInfo?.request?.taskId,
                            sessionId = effectiveSessionId,
                            nowWallMs = saveNowWall,
                            hasAllFilesOsPermission = policyContext.allFilesOsPermissionGranted(),
                        ),
                capturedSubjectGen = if (saveStore != null && saveSubject != null) saveStore.subjectGenerationFor(saveSubject) else null,
                capturedFilesCapGen =
                    if (saveStore != null && saveSubject != null) {
                        saveStore.capabilityGenerationFor(saveSubject, MobileCapability.FILES)
                    } else {
                        null
                    },
                store = saveStore,
                nowWallMs = policyContext?.nowWallMs ?: System::currentTimeMillis,
                allFilesOsPermissionGranted = policyContext?.allFilesOsPermissionGranted ?: { false },
            )
        val promptHandle =
            if (policyContext != null && promptInfo != null) {
                policyContext.coordinator.begin(
                    request = promptInfo.request,
                    grant = promptInfo.grant,
                    autonomous = false,
                    scopeSummary = promptInfo.scopeSummary,
                    initialStatus = MobileExecutionStatus.AWAITING_CONFIRMATION,
                    onCancel = {
                        activeLeases.remove(requestId)
                        choice.decision.complete(PhonePromptResult.Unavailable)
                        policyContext.onCancelActive?.invoke(requestId)
                        onRevoked()
                    },
                ) ?: return deniedLease(requestId, null, policyContext, PHONE_OUTCOME_INVALID_CODE, PHONE_OUTCOME_INVALID_REASON)
            } else {
                null
            }
        val choiceResult =
            try {
                request(choice)
            } catch (error: Throwable) {
                activeLeases.remove(requestId)
                promptHandle?.let {
                    policyContext?.coordinator?.completeFailed(
                        it,
                        if (error is CancellationException) {
                            "文件保存确认已取消"
                        } else {
                            error.message?.takeIf(String::isNotBlank) ?: "文件保存确认异常中断"
                        },
                        if (error is CancellationException) {
                            MobileExecutionStatus.CANCELLED_BY_USER
                        } else {
                            MobileExecutionStatus.FAILED
                        },
                        policyContext.nowWallMs(),
                    )
                }
                throw error
            }
        return finalizeApprovedPrompt(
            policyContext = policyContext,
            promptInfo = promptInfo,
            promptHandle = promptHandle,
            folder = folder,
            requestId = requestId,
            sessionId = effectiveSessionId,
            approvedOperations = approvedOps,
            promptResult = choiceResult,
            onRevoked = onRevoked,
        )
    }

    suspend fun beginMultiRootAccess(
        roots: List<PhoneMountedRoot>,
        access: PhoneFileRequest,
        deadline: Long,
        requestId: String = UUID.randomUUID().toString(),
        onRevoked: () -> Unit = {},
        sessionId: String? = null,
    ): PhoneFileExecutionLease {
        if (roots.isEmpty()) return deniedLease(requestId, null, null, PHONE_OUTCOME_INVALID_CODE, PHONE_OUTCOME_INVALID_REASON)
        // Pure preflight across all mounted roots: fail closed on DENY and batch prompts into a single decision.
        val needsPrompt = mutableListOf<Triple<PhoneMountedRoot, PhoneFilePolicyContext, MobileGrantDecision.RequireConfirmation>>()
        val policyContexts = mutableListOf<PhoneFilePolicyContext>()
        val resolvedRootUris = ArrayList<String>(roots.size)
        var firstPromptRequest: MobileActionAccessRequest? = null
        var fallbackWithoutPolicy = false
        for ((idx, mount) in roots.withIndex()) {
            val policyContext = policyProvider?.invoke(mount.folder)
            if (policyContext == null) {
                resolvedRootUris.add(mount.folder.uri.toString())
                fallbackWithoutPolicy = true
                continue
            }
            policyContexts.add(policyContext)
            val rootUri = policyContext.rootOverride ?: mount.folder.uri.toString()
            resolvedRootUris.add(rootUri)
            val mountAccess = if (mount.folder.edit) access else access.withWritable(false)
            val operation =
                phoneToolOperation(mountAccess.tool, targetExists = null)
                    ?: return deniedLease(requestId, null, policyContext, PHONE_OUTCOME_INVALID_CODE, PHONE_OUTCOME_INVALID_REASON)
            val effectiveSessionId = sessionId?.takeIf(String::isNotBlank) ?: policyContext.sessionId()?.takeIf(String::isNotBlank)
            val effectiveTaskId = policyContext.taskId() ?: effectiveSessionId?.let { "$SESSION_BOUND_TASK_PREFIX$it" }
            val preflightReq =
                MobileActionAccessRequest(
                    subject = policyContext.subject,
                    capability = MobileCapability.FILES,
                    operation = operation,
                    actionName = mountAccess.tool,
                    requestId = "$requestId:$idx",
                    nowWallMs = policyContext.nowWallMs(),
                    taskId = effectiveTaskId,
                    sessionId = effectiveSessionId,
                    requestedFileRoot = rootUri,
                    requestedFileCount = 1,
                    inForeground = policyContext.inForeground(),
                    screenUnlocked = policyContext.screenUnlocked(),
                    osPermissionGranted = !operation.isMutating || mountAccess.tool == "terminal" || mount.folder.edit,
                    allFilesOsPermissionGranted = policyContext.allFilesOsPermissionGranted(),
                )
            when (val preDecision = policyContext.policyEngine.evaluate(preflightReq)) {
                is MobileGrantDecision.Deny -> return deniedLease(requestId, null, policyContext)
                is MobileGrantDecision.RequireConfirmation -> {
                    if (firstPromptRequest == null) {
                        firstPromptRequest = preflightReq.copy(requestId = requestId)
                    }
                    needsPrompt.add(Triple(mount, policyContext, preDecision))
                }
                is MobileGrantDecision.AllowAutonomous -> Unit
            }
        }
        val rootPairs = roots.mapIndexed { idx, mount -> resolvedRootUris[idx] to mount.folder.edit }
        var approvedOnce = false
        if (needsPrompt.isNotEmpty() || fallbackWithoutPolicy) {
            val allTargetRoots = rootPairs.mapTo(linkedSetOf()) { it.first }
            val safePersistOps = resolveMultiRootPersistOps(rootPairs, access)
            val firstPromptCtx = needsPrompt.firstOrNull()?.second
            val firstPromptInfo = needsPrompt.firstOrNull()?.third
            val resolvedSession =
                sessionId?.takeIf(String::isNotBlank)
                    ?: firstPromptCtx?.sessionId()?.takeIf(String::isNotBlank)
            val canPersistSession =
                resolvedSession != null &&
                    safePersistOps.isNotEmpty() &&
                    roots.all { mount ->
                        val ctx = policyProvider?.invoke(mount.folder)
                        ctx == null || (ctx.sessionId() ?: resolvedSession).isNotBlank()
                    }
            val canPersistPersistent =
                safePersistOps.isNotEmpty() &&
                    needsPrompt.isNotEmpty() &&
                    roots.all { mount ->
                        val ctx = policyProvider?.invoke(mount.folder)
                        ctx == null || ctx.allowPersistentPrompt
                    }
            val rootSummaryText =
                "文件夹范围（共 ${roots.size} 个）：" +
                    roots.joinToString("、") { "${it.mountName}（${if (it.folder.edit) "可写" else "只读"}）" }
            val title =
                when (access.tool) {
                    "search_files" -> "允许搜索这些文件夹吗？"
                    "terminal" -> "允许在这些文件夹中运行命令吗？"
                    else -> "允许操作这些文件夹吗？"
                }
            val multiOp = phoneToolOperation(access.tool, targetExists = null)
            val multiStore = firstPromptCtx?.store
            val multiSubject = firstPromptCtx?.subject
            val multiNowWall = firstPromptCtx?.nowWallMs?.invoke() ?: System.currentTimeMillis()
            val choice =
                Choice(
                    folder = roots.first().folder,
                    title = title,
                    detail = access.detail,
                    deadline = deadline,
                    whole = access.tool == "search_files",
                    writing = false,
                    allowScreenLocked = firstPromptInfo?.grant?.allowScreenLocked == true,
                    reasonNote = firstPromptInfo?.detail,
                    canPersistSession = canPersistSession,
                    canPersistPersistent = canPersistPersistent,
                    rootSummary = rootSummaryText,
                    policySubject = multiSubject,
                    requestedRoots = allTargetRoots,
                    operation = multiOp,
                    taskId = firstPromptRequest?.taskId,
                    sessionId = resolvedSession,
                    hadPermittingFilesGrant =
                        firstPromptInfo?.grant?.isPermittingAt(multiNowWall) == true ||
                            (
                                multiStore != null &&
                                    multiSubject != null &&
                                    allTargetRoots.any { root ->
                                        filesGrantStateAllowsScope(
                                            store = multiStore,
                                            subject = multiSubject,
                                            roots = setOf(root),
                                            operation = multiOp,
                                            taskId = firstPromptRequest?.taskId,
                                            sessionId = resolvedSession,
                                            nowWallMs = multiNowWall,
                                            hasAllFilesOsPermission = firstPromptCtx.allFilesOsPermissionGranted(),
                                        )
                                    }
                            ),
                    capturedSubjectGen =
                        if (multiStore != null && multiSubject != null) multiStore.subjectGenerationFor(multiSubject) else null,
                    capturedFilesCapGen =
                        if (multiStore != null && multiSubject != null) {
                            multiStore.capabilityGenerationFor(multiSubject, MobileCapability.FILES)
                        } else {
                            null
                        },
                    store = multiStore,
                    nowWallMs = firstPromptCtx?.nowWallMs ?: System::currentTimeMillis,
                    allFilesOsPermissionGranted = firstPromptCtx?.allFilesOsPermissionGranted ?: { false },
                )
            val promptHandle =
                if (firstPromptCtx != null && firstPromptInfo != null && firstPromptRequest != null) {
                    firstPromptCtx.coordinator.begin(
                        request = firstPromptRequest,
                        grant = firstPromptInfo.grant,
                        autonomous = false,
                        scopeSummary = rootSummaryText,
                        initialStatus = MobileExecutionStatus.AWAITING_CONFIRMATION,
                        onCancel = {
                            activeLeases.remove(requestId)
                            choice.decision.complete(PhonePromptResult.Unavailable)
                            firstPromptCtx.onCancelActive?.invoke(requestId)
                            onRevoked()
                        },
                    ) ?: return deniedLease(
                        requestId,
                        null,
                        firstPromptCtx,
                        PHONE_OUTCOME_INVALID_CODE,
                        PHONE_OUTCOME_INVALID_REASON,
                    )
                } else {
                    null
                }
            val promptResult =
                try {
                    request(choice)
                } catch (error: Throwable) {
                    activeLeases.remove(requestId)
                    promptHandle?.let {
                        firstPromptCtx?.coordinator?.completeFailed(
                            it,
                            if (error is CancellationException) {
                                "文件访问确认已取消"
                            } else {
                                error.message?.takeIf(String::isNotBlank) ?: "文件访问确认异常中断"
                            },
                            if (error is CancellationException) {
                                MobileExecutionStatus.CANCELLED_BY_USER
                            } else {
                                MobileExecutionStatus.FAILED
                            },
                            firstPromptCtx.nowWallMs(),
                        )
                    }
                    throw error
                }
            val choiceResult =
                when (promptResult) {
                    PhonePromptResult.TimedOut -> {
                        promptHandle?.let {
                            firstPromptCtx?.coordinator?.completeFailed(
                                it,
                                "文件访问确认已超时",
                                MobileExecutionStatus.TIMED_OUT,
                                firstPromptCtx.nowWallMs(),
                            )
                        }
                        return deniedLease(
                            requestId,
                            promptHandle,
                            firstPromptCtx,
                            PHONE_OUTCOME_EXPIRED_CODE,
                            PHONE_OUTCOME_APPROVAL_TIMEOUT_REASON,
                        )
                    }
                    PhonePromptResult.Unavailable -> {
                        promptHandle?.let {
                            firstPromptCtx?.coordinator?.completeFailed(
                                it,
                                "文件访问确认已取消或失效",
                                MobileExecutionStatus.CANCELLED_BY_REVOCATION,
                                firstPromptCtx.nowWallMs(),
                            )
                        }
                        return deniedLease(
                            requestId,
                            promptHandle,
                            firstPromptCtx,
                            PHONE_OUTCOME_INVALID_CODE,
                            PHONE_OUTCOME_INVALID_REASON,
                        )
                    }
                    is PhonePromptResult.Decided -> promptResult.decision
                }
            if (choiceResult == PhonePromptDecision.DENY) {
                promptHandle?.let {
                    firstPromptCtx?.coordinator?.completeFailed(
                        it,
                        "未获得本次文件操作确认",
                        MobileExecutionStatus.DENIED,
                        firstPromptCtx.nowWallMs(),
                    )
                }
                return deniedLease(requestId, promptHandle, firstPromptCtx)
            }
            if (firstPromptCtx != null) {
                val nowWall = firstPromptCtx.nowWallMs()
                val handleInvalid =
                    promptHandle != null &&
                        !firstPromptCtx.coordinator.isHandleValid(promptHandle, nowWall)
                val explicitlyDenied =
                    policyContexts.any { ctx ->
                        isCapabilityExplicitlyDenied(ctx.store, ctx.subject, MobileCapability.FILES, ctx.nowWallMs())
                    }
                if (handleInvalid || explicitlyDenied) {
                    promptHandle?.let {
                        firstPromptCtx.coordinator.completeFailed(
                            it,
                            "文件访问授权已变更或已撤销",
                            MobileExecutionStatus.CANCELLED_BY_REVOCATION,
                            nowWall,
                        )
                    }
                    return deniedLease(
                        requestId,
                        promptHandle,
                        firstPromptCtx,
                        PHONE_OUTCOME_INVALID_CODE,
                        PHONE_OUTCOME_INVALID_REASON,
                    )
                }
            }
            if (choiceResult == PhonePromptDecision.ALLOW_ONCE) {
                approvedOnce = true
                promptHandle?.let {
                    firstPromptCtx?.coordinator?.completeSucceeded(
                        it,
                        "已获本次确认",
                        firstPromptCtx.nowWallMs(),
                    )
                }
            } else {
                if (firstPromptCtx != null) {
                    val saved =
                        try {
                            persistFilesGrantForRoots(
                                policyContext = firstPromptCtx,
                                targetRoots = allTargetRoots,
                                allEditable = roots.all { it.folder.edit },
                                decision = choiceResult,
                                sessionId = resolvedSession,
                                approvedOperations = safePersistOps,
                            )
                        } catch (error: Throwable) {
                            promptHandle?.let {
                                firstPromptCtx.coordinator.completeFailed(
                                    it,
                                    "未能保存文件访问授权",
                                    if (error is CancellationException) {
                                        MobileExecutionStatus.CANCELLED_BY_USER
                                    } else {
                                        MobileExecutionStatus.FAILED
                                    },
                                    firstPromptCtx.nowWallMs(),
                                )
                            }
                            throw error
                        }
                    if (saved == null) {
                        promptHandle?.let {
                            firstPromptCtx.coordinator.completeFailed(
                                it,
                                "未能保存文件访问授权",
                                MobileExecutionStatus.FAILED,
                                firstPromptCtx.nowWallMs(),
                            )
                        }
                        return deniedLease(
                            requestId,
                            promptHandle,
                            firstPromptCtx,
                            PHONE_OUTCOME_INVALID_CODE,
                            PHONE_OUTCOME_INVALID_REASON,
                        )
                    }
                    val modeLabel = if (choiceResult == PhonePromptDecision.ALLOW_PERSISTENT) "持续允许" else "本会话允许"
                    promptHandle?.let {
                        firstPromptCtx.coordinator.completeSucceeded(
                            it,
                            "已升级为$modeLabel",
                            firstPromptCtx.nowWallMs(),
                        )
                    }
                } else if (choiceResult == PhonePromptDecision.ALLOW_SESSION && resolvedSession != null) {
                    val op = phoneToolOperation(access.tool, targetExists = null)
                    if (op != null) {
                        roots.forEach { mount ->
                            fallbackSessionAllowances[fallbackSessionKey(mount.folder, resolvedSession, op)] = true
                        }
                    }
                }
            }
        }
        return executeMultiRootAcquisition(
            roots = rootPairs,
            requestId = requestId,
            activeLeases = activeLeases,
            onRevoked = onRevoked,
            acquireOne = { idx, _, _, childId, onChildRevoked ->
                val mount = roots[idx]
                val mountAccess = if (mount.folder.edit) access else access.withWritable(false)
                if (approvedOnce) {
                    val ctx = policyProvider?.invoke(mount.folder)
                    val op = phoneToolOperation(mountAccess.tool, targetExists = null)
                    if (ctx == null || op == null) {
                        PhoneFileExecutionLease(
                            allowed = true,
                            autonomous = false,
                            requestId = childId,
                            handle = null,
                            coordinator = null,
                            onFinish = { activeLeases.remove(childId) },
                        ).also { activeLeases[childId] = it }
                    } else {
                        val effectiveSessionId = sessionId?.takeIf(String::isNotBlank) ?: ctx.sessionId()?.takeIf(String::isNotBlank)
                        val effectiveTaskId = ctx.taskId() ?: effectiveSessionId?.let { "$SESSION_BOUND_TASK_PREFIX$it" }
                        val req =
                            MobileActionAccessRequest(
                                subject = ctx.subject,
                                capability = MobileCapability.FILES,
                                operation = op,
                                actionName = mountAccess.tool,
                                requestId = childId,
                                nowWallMs = ctx.nowWallMs(),
                                taskId = effectiveTaskId,
                                sessionId = effectiveSessionId,
                                requestedFileRoot = ctx.rootOverride ?: mount.folder.uri.toString(),
                                requestedFileCount = 1,
                                inForeground = ctx.inForeground(),
                                screenUnlocked = ctx.screenUnlocked(),
                                osPermissionGranted = !op.isMutating || mountAccess.tool == "terminal" || mount.folder.edit,
                                allFilesOsPermissionGranted = ctx.allFilesOsPermissionGranted(),
                            )
                        val decision = ctx.policyEngine.evaluate(req)
                        if (decision is MobileGrantDecision.Deny) {
                            deniedLease(childId, null, ctx)
                        } else {
                            val grant =
                                when (decision) {
                                    is MobileGrantDecision.AllowAutonomous -> decision.grant
                                    is MobileGrantDecision.RequireConfirmation -> decision.grant
                                    is MobileGrantDecision.Deny -> null
                                }
                            val handle =
                                ctx.coordinator.begin(
                                    request = req,
                                    grant = grant,
                                    autonomous = decision is MobileGrantDecision.AllowAutonomous,
                                    scopeSummary = "${mountAccess.tool} · ${mount.mountName}",
                                    initialStatus = MobileExecutionStatus.RUNNING,
                                    onCancel = {
                                        activeLeases.remove(childId)
                                        dismiss(mount.folder)
                                        ctx.onCancelActive?.invoke(childId)
                                        onChildRevoked()
                                    },
                                )
                            if (handle == null) {
                                deniedLease(childId, null, ctx, PHONE_OUTCOME_INVALID_CODE, PHONE_OUTCOME_INVALID_REASON)
                            } else if (
                                decision is MobileGrantDecision.AllowAutonomous &&
                                !ctx.coordinator.consumeOnceGrantIfNeeded(handle, req.nowWallMs)
                            ) {
                                ctx.coordinator.completeFailed(
                                    handle,
                                    "单次授权已使用或已撤销",
                                    MobileExecutionStatus.CANCELLED_BY_REVOCATION,
                                    req.nowWallMs,
                                )
                                dismiss(mount.folder)
                                deniedLease(childId, null, ctx, PHONE_OUTCOME_INVALID_CODE, PHONE_OUTCOME_INVALID_REASON)
                            } else {
                                PhoneFileExecutionLease(
                                    allowed = true,
                                    autonomous = decision is MobileGrantDecision.AllowAutonomous,
                                    requestId = childId,
                                    handle = handle,
                                    coordinator = ctx.coordinator,
                                    nowWallMs = ctx.nowWallMs,
                                    onFinish = { activeLeases.remove(childId) },
                                    folder = mount.folder,
                                    subject = ctx.subject,
                                    requestedRoots = setOfNotNull(ctx.rootOverride ?: safeFolderRootUri(mount.folder)),
                                    operation = op,
                                    taskId = handle.taskId,
                                    sessionId = effectiveSessionId,
                                    onCancelActive = ctx.onCancelActive,
                                    requiresPermittingGrant = decision is MobileGrantDecision.AllowAutonomous,
                                    allFilesOsPermissionGranted = ctx.allFilesOsPermissionGranted,
                                    revocationStore = ctx.store,
                                ).also { activeLeases[childId] = it }
                            }
                        }
                    }
                } else {
                    beginAccess(
                        folder = mount.folder,
                        access = mountAccess,
                        deadline = deadline,
                        requestId = childId,
                        onRevoked = onChildRevoked,
                        sessionId = sessionId,
                        targetExists = null,
                    )
                }
            },
            deniedFallback = { deniedLease(requestId, null, null, PHONE_OUTCOME_INVALID_CODE, PHONE_OUTCOME_INVALID_REASON) },
        )
    }

    suspend fun askMultiRoot(
        roots: List<PhoneMountedRoot>,
        access: PhoneFileRequest,
        deadline: Long,
        requestId: String = UUID.randomUUID().toString(),
        sessionId: String? = null,
    ): Boolean {
        val lease =
            beginMultiRootAccess(
                roots = roots,
                access = access,
                deadline = deadline,
                requestId = requestId,
                sessionId = sessionId,
            )
        return lease.allowed
    }

    suspend fun ask(
        folder: PhoneFolder,
        access: PhoneFileRequest,
        deadline: Long,
        requestId: String = UUID.randomUUID().toString(),
        sessionId: String? = null,
        targetExists: Boolean? = null,
    ): Boolean =
        beginAccess(
            folder = folder,
            access = access,
            deadline = deadline,
            requestId = requestId,
            sessionId = sessionId,
            targetExists = targetExists,
        ).allowed

    suspend fun save(
        folder: PhoneFolder,
        write: PhoneWrite,
        deadline: Long,
        requestId: String = UUID.randomUUID().toString(),
        sessionId: String? = null,
    ): Boolean = beginSave(folder, write, deadline, requestId, sessionId = sessionId).allowed

    private suspend fun request(choice: Choice): PhonePromptResult =
        withContext(Dispatchers.Main.immediate) {
            if (pending.size >= maxPendingPrompts.coerceAtLeast(1)) return@withContext PhonePromptResult.Unavailable
            pending.add(choice)
            try {
                val activeStore = choice.store
                val activeSubject = choice.policySubject
                if (activeStore != null &&
                    activeSubject != null &&
                    isChoiceRevoked(choice, activeStore, activeSubject, choice.nowWallMs())
                ) {
                    choice.decision.complete(PhonePromptResult.Unavailable)
                    return@withContext PhonePromptResult.Unavailable
                }
                val waitMs = (choice.answerBy - SystemClock.elapsedRealtime()).coerceAtLeast(0L)
                if (waitMs == 0L) return@withContext PhonePromptResult.TimedOut
                val picked = withTimeoutOrNull(waitMs) { choice.decision.await() } ?: PhonePromptResult.TimedOut
                if (picked is PhonePromptResult.Decided && SystemClock.elapsedRealtime() >= choice.answerBy) {
                    PhonePromptResult.TimedOut
                } else {
                    picked
                }
            } finally {
                pending.remove(choice)
            }
        }

    fun dismiss(folder: PhoneFolder) {
        val prefix = "${folder.owner}\u0000${folder.profile}\u0000${folder.revision}\u0000"
        fallbackSessionAllowances.keys.removeIf { it.startsWith(prefix) }
        pending.filter { it.folder == folder }.forEach { it.decision.complete(PhonePromptResult.Unavailable) }
    }

    fun dismissOwner(owner: String) {
        val prefix = "$owner\u0000"
        fallbackSessionAllowances.keys.removeIf { it.startsWith(prefix) }
        pending.filter { it.folder.owner == owner }.forEach { it.decision.complete(PhonePromptResult.Unavailable) }
    }

    @OptIn(ExperimentalLayoutApi::class)
    @Composable
    fun Present(
        owner: String,
        host: String,
    ) {
        val context = LocalContext.current
        val records = remember(context) { PhoneBackupRecords(context) }
        var deferredReviewKey by remember(owner) { mutableStateOf<String?>(null) }
        val review = remember(owner, records.revision) { records.pending(owner) }
        if (review != null && deferredReviewKey != review.key) {
            SelfAppControlGuard.ProtectScreen()
            val issue = review.issue
            val title =
                when {
                    issue != null -> "请核对手机上的保存位置"
                    review.scratch -> "请核对可能残留的临时副本"
                    else -> "请核对手机上的原文件"
                }
            SettingsConfirmDialog(
                title = title,
                confirmLabel = "知道了",
                cancelLabel = "稍后查看",
                properties =
                    DialogProperties(
                        dismissOnBackPress = false,
                        dismissOnClickOutside = false,
                        securePolicy = SecureFlagPolicy.SecureOn,
                    ),
                body = {
                    Column(Modifier.heightIn(max = 340.dp).verticalScroll(rememberScrollState())) {
                        if (issue != null) Text(issue.message)
                        if (review.backup) {
                            Text("请在原文件夹查找以「Hermes-original-${review.key.take(8)}」开头的备份。请同时核对目标文件和备份，避免覆盖新内容。")
                        }
                        if (review.scratch) {
                            Text("请在原文件夹查找 Hermes-${review.key}.tmp。文件可能只写了一部分，或已被其他文件替换。请先核对原件和副本，无法确认时请保留。")
                        }
                    }
                },
                onConfirm = { records.dismiss(owner, review) },
                onDismiss = { deferredReviewKey = review.key },
            )
            return
        }
        val choice = pending.firstOrNull { it.folder.owner == owner } ?: return
        key(choice) {
            SelfAppControlGuard.ProtectScreen()
            val folder = choice.folder
            var now by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
            LaunchedEffect(choice) {
                while (now < choice.answerBy) {
                    delay(1000L)
                    now = SystemClock.elapsedRealtime()
                }
                choice.decision.complete(PhonePromptResult.TimedOut)
            }
            SettingsConfirmDialog(
                title = choice.title,
                confirmLabel = "允许一次",
                cancelLabel = "拒绝",
                confirmEnabled = now < choice.answerBy,
                properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
                body = {
                    Column(Modifier.heightIn(max = 340.dp).verticalScroll(rememberScrollState())) {
                        Text("${folder.profile} · $host", style = MaterialTheme.typography.labelLarge)
                        Text(
                            choice.rootSummary ?: "文件夹「${folder.label}」",
                            color = MaterialTheme.colorScheme.primary,
                        )
                        val answerSeconds = ((choice.answerBy - now) / 1000L).coerceAtLeast(0)
                        val remainingText =
                            if (choice.deadline == Long.MAX_VALUE) {
                                "持续有效直至撤销"
                            } else {
                                val seconds = ((choice.deadline - now) / 1000L).coerceAtLeast(0)
                                "本次权限还剩 $seconds 秒"
                            }
                        val lockText = if (choice.allowScreenLocked) "已允许锁屏继续" else "锁屏即停止"
                        val scope =
                            when {
                                choice.writing -> "只保存下方这份文件"
                                choice.rootSummary != null -> "本次工具调用作用于上方全部已挂载目录，各目录按各自只读/可写授权执行"
                                folder.edit -> "本次工具调用可含多个步骤，按当前写入授权执行"
                                else -> "本次工具调用可含多个步骤，只能读取"
                            }
                        Text("$scope。请在 $answerSeconds 秒内确认，$remainingText，$lockText。", style = MaterialTheme.typography.bodyMedium)
                        choice.reasonNote?.takeIf { it.isNotBlank() }?.let { note ->
                            Text(note, Modifier.padding(top = 6.dp), style = MaterialTheme.typography.bodySmall)
                        }
                        if (choice.whole) Text("本次可读取整个文件夹及子文件夹。", style = MaterialTheme.typography.bodyMedium)
                        if (choice.detail.isNotBlank()) {
                            Text(choice.detail, Modifier.padding(top = 10.dp), style = MaterialTheme.typography.bodyMedium)
                        }
                        if (choice.canPersistSession || choice.canPersistPersistent) {
                            FlowRow(
                                modifier = Modifier.padding(top = 10.dp),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                if (choice.canPersistSession) {
                                    TextButton(
                                        enabled = now < choice.answerBy,
                                        onClick = {
                                            choice.decision.complete(PhonePromptResult.Decided(PhonePromptDecision.ALLOW_SESSION))
                                        },
                                    ) { Text("本会话允许") }
                                }
                                if (choice.canPersistPersistent) {
                                    TextButton(
                                        enabled = now < choice.answerBy,
                                        onClick = {
                                            choice.decision.complete(PhonePromptResult.Decided(PhonePromptDecision.ALLOW_PERSISTENT))
                                        },
                                    ) { Text("持续允许") }
                                }
                            }
                        }
                    }
                },
                onConfirm = { choice.decision.complete(PhonePromptResult.Decided(PhonePromptDecision.ALLOW_ONCE)) },
                onDismiss = { choice.decision.complete(PhonePromptResult.Decided(PhonePromptDecision.DENY)) },
            )
        }
    }
}

/** Only the result of a picker opened for this unchanged grant may alter it. */
internal fun folderSelectionKey(
    owner: String,
    profile: String,
    revision: String?,
    edit: Boolean,
) = phoneTextDigest("$owner\u0000$profile\u0000${revision.orEmpty()}\u0000$edit")

@Composable
internal fun PhoneFolderPanel(
    account: DashboardAccount,
    profile: String,
) {
    SelfAppControlGuard.ProtectScreen()
    val context = LocalContext.current.applicationContext
    val sessions = DashboardSessions.get(context)
    val owner = account.storage.identity
    val siteOrigin =
        remember(account) {
            account.api.origin
                .toString()
                .trim()
                .removeSuffix("/")
        }
    val store = remember(context) { PhoneFolders(context) }
    val grantStore = remember(context) { MobileGrantStore.forContext(context) }
    val gateway = account.api.nativeGateway
    val scope = rememberCoroutineScope()
    var folder by remember(account, profile) { mutableStateOf(store.folder(owner, profile)) }
    var effectiveBinding by remember(account, profile) {
        mutableStateOf(store.resolveBridgeBinding(owner, profile, siteOrigin, grantStore))
    }
    var grantRevision by remember(account, profile) { mutableIntStateOf(0) }
    var busy by remember(account, profile) { mutableStateOf(false) }
    var issue by remember(account, profile) { mutableStateOf<String?>(null) }
    var missingPermission by remember(account, profile) { mutableStateOf(false) }
    // Do not relink an outstanding picker to a fresh grant after recreation or re-authorization.
    var pending by remember(account, profile) { mutableStateOf<Pair<String, GuideSource>?>(null) }
    var syncRevision by remember(account, profile) { mutableIntStateOf(0) }
    val resume = rememberProfileResumeRevision()
    val remote = account.api.phone == null
    val network = if (remote) rememberNetworkRevision(context, LocalLifecycleOwner.current.lifecycle) else 0
    val source = remember(account, profile, gateway.phoneProfileAccess(profile)) { GuideSource(account, profile) }
    var route by remember(source, resume, network, syncRevision) {
        mutableStateOf(if (remote) GuideRouteStatus.Checking else GuideRouteStatus.Ready)
    }

    fun current() = account === sessions.account && account.api.photoAccount == owner

    fun unchanged(expected: PhoneFolder?) = current() && store.folder(owner, profile) == expected

    fun update(
        granting: Boolean = false,
        next: (PhoneFolder?) -> Unit,
    ) {
        val old = folder
        if (busy || !unchanged(old)) return
        busy = true
        issue = null
        scope.launch {
            try {
                // A picker may remain open across a reconnect. Revocation never awaits the service.
                if (granting && remote) {
                    val ready = source.checkGuideRoute()
                    if (!unchanged(old)) return@launch
                    route = ready
                    if (ready != GuideRouteStatus.Ready) return@launch
                }
                if (old != null) {
                    PhonePermissions.dismiss(old)
                    gateway.forgetPhoneAccess(profile)
                }
                withContext(NonCancellable + Dispatchers.IO) {
                    if (!unchanged(old) || granting && !source.authorized()) return@withContext
                    next(old)
                    gateway.forgetPhoneAccess(profile)
                }
                if (!current()) return@launch
                folder = store.folder(owner, profile)
                effectiveBinding = store.resolveBridgeBinding(owner, profile, siteOrigin, grantStore)
                if (remote) syncRevision++
            } catch (e: CancellationException) {
                throw e
            } catch (e: IllegalStateException) {
                if (current()) {
                    folder = store.folder(owner, profile)
                    effectiveBinding = store.resolveBridgeBinding(owner, profile, siteOrigin, grantStore)
                }
                issue = e.message?.takeIf(String::isNotBlank) ?: "请重新选择文件夹"
            } catch (_: Exception) {
                if (current()) {
                    folder = store.folder(owner, profile)
                    effectiveBinding = store.resolveBridgeBinding(owner, profile, siteOrigin, grantStore)
                }
                issue = "请重新选择文件夹"
            } finally {
                busy = false
            }
        }
    }

    val picker =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
            val ticket = pending
            pending = null
            if (uri != null && (ticket == null || ticket.second !== source || !source.authorized())) {
                issue = "授权已变更，请重新选择文件夹"
                return@rememberLauncherForActivityResult
            }
            if (uri != null && ticket != null && unchanged(folder)) {
                val edit =
                    when (ticket.first) {
                        folderSelectionKey(owner, profile, folder?.revision, false) -> false
                        folderSelectionKey(owner, profile, folder?.revision, true) -> true
                        else -> return@rememberLauncherForActivityResult
                    }
                update(granting = true) { old ->
                    store.syncSelection(
                        owner = owner,
                        profile = profile,
                        tree = uri,
                        edit = edit,
                        site = account.api.origin.toString(),
                    ) { unchanged(old) && source.authorized() }
                }
            }
        }

    fun choose(editable: Boolean) {
        if (busy || route != GuideRouteStatus.Ready || !unchanged(folder) || !source.authorized()) return
        pending = folderSelectionKey(owner, profile, folder?.revision, editable) to source
        runCatching { picker.launch(folder?.uri) }.onFailure {
            pending = null
            issue = "无法打开文件选择器"
        }
    }
    androidx.compose.runtime.DisposableEffect(grantStore, owner, profile, siteOrigin) {
        val handle =
            grantStore.addListener { changed ->
                if (changed == null ||
                    (changed.accountIdentity == owner && changed.botProfile == profile && changed.normalizedOrigin == siteOrigin)
                ) {
                    grantRevision++
                }
            }
        onDispose { handle.close() }
    }
    LaunchedEffect(account, profile, resume, busy, grantRevision, syncRevision) {
        if (busy || !current()) return@LaunchedEffect
        val old = store.folder(owner, profile)
        val binding =
            withContext(Dispatchers.IO) {
                runCatching { store.resolveBridgeBinding(owner, profile, siteOrigin, grantStore) }.getOrNull()
            }
        folder = old
        effectiveBinding = binding
        val missing =
            old != null &&
                !withContext(Dispatchers.IO) {
                    runCatching { store.current(old) }.getOrDefault(false)
                }
        if (!busy && folder == old && unchanged(old)) missingPermission = missing
    }
    LaunchedEffect(source, resume, network, syncRevision, busy) {
        if (busy || !remote || !current()) return@LaunchedEffect
        val expected = folder
        val status = source.checkGuideRoute()
        if (unchanged(expected)) route = status
    }

    SettingsControlSection("这台手机的文件 · $profile") {
        val panelState = summarizeEffectiveFolderPanelState(effectiveBinding, folder)
        val isMultiRoot = panelState.authorizedCount >= 2
        val canGrant = !busy && route == GuideRouteStatus.Ready
        ProfileSettingSwitch(
            "共享文件夹",
            panelState.isEnabled,
            { enabled ->
                if (enabled) {
                    choose(false)
                } else {
                    update { currentFolder ->
                        currentFolder?.let(store::remove)
                        runCatching { store.revokeMultiForOrigin(owner, profile, siteOrigin) }
                        runCatching {
                            val grantCoordinator = MobileExecutionCoordinator(grantStore)
                            grantStore
                                .registeredSubjects()
                                .filter {
                                    it.accountIdentity == owner &&
                                        it.botProfile == profile &&
                                        it.normalizedOrigin == siteOrigin
                                }.forEach { subject ->
                                    grantCoordinator.revokeCapability(subject, MobileCapability.FILES)
                                }
                        }
                    }
                }
            },
            enabled = !busy && (panelState.isEnabled || canGrant),
            supporting =
                issue ?: when {
                    route == GuideRouteStatus.Denied -> "当前账号没有共享权限"
                    route == GuideRouteStatus.Reselect -> "请重新选择 Bot"
                    route == GuideRouteStatus.Ambiguous -> "当前服务无法核实由哪个 Bot 访问文件"
                    route == GuideRouteStatus.Unsupported -> "当前服务器不支持文件夹共享"
                    route == GuideRouteStatus.UpgradeRequired -> SERVER_UPGRADE_REQUIRED_MESSAGE
                    route == GuideRouteStatus.Offline -> "暂时连不上 Bot，已有共享可随时关闭"
                    route == GuideRouteStatus.Checking -> "正在确认共享能力"
                    missingPermission && !isMultiRoot -> "请重新选择文件夹"
                    !panelState.isEnabled -> "由你选择目录范围与确认策略，可设为每次确认或范围内自动执行。"
                    isMultiRoot -> "已按能力授权挂载多个目录；增删或切换请前往能力授权，此处开关同步作用于全部目录。"
                    else -> ""
                },
        )
        if (route == GuideRouteStatus.Offline) {
            ProfileSettingsRow("重新连接", enabled = !busy, showChevron = false) { syncRevision++ }
        }
        if (panelState.isEnabled) {
            ProfileSettingsRow(
                "文件夹",
                panelState.label,
                enabled = canGrant && !isMultiRoot,
                iconRes = R.drawable.ic_attach_file,
                showChevron = !isMultiRoot,
            ) {
                if (!isMultiRoot) choose(false)
            }
            ProfileSettingSwitch(
                "允许修改文件",
                panelState.canEdit,
                { enabled ->
                    if (enabled) {
                        choose(true)
                    } else {
                        update { currentFolder ->
                            currentFolder?.let(store::revokeWrites)
                            val multi = MultiFolderStorageManager(AndroidStorageGrantBackend(context))
                            downgradeAllMultiFoldersForOrigin(multi, owner, profile, siteOrigin)
                            try {
                                val grantCoordinator = MobileExecutionCoordinator(grantStore)
                                stripWriteOperationsForOrigin(grantStore, grantCoordinator, owner, profile, siteOrigin)
                            } catch (error: Exception) {
                                throw IllegalStateException("已将文件夹降为只读，但未能收回全部写入授权，请前往能力授权核对。", error)
                            }
                        }
                    }
                },
                enabled = !busy && (panelState.canEdit || (canGrant && !isMultiRoot)),
                supporting =
                    when {
                        panelState.canEdit && isMultiRoot -> "按授权策略执行写入（关闭将同步收回全部已授权目录的写权限）"
                        panelState.canEdit -> "按授权策略执行写入（可在能力授权中切换自动执行或每次确认）"
                        isMultiRoot -> "如需为某个目录重新开启写入，请前往能力授权重新选择对应文件夹。"
                        else -> ""
                    },
            )
        }
    }
}
