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
)

/** Live execution lease tying PhonePermissions approval to the actual file/shell execution lifecycle. */
internal class PhoneFileExecutionLease(
    val allowed: Boolean,
    val autonomous: Boolean,
    val requestId: String,
    val handle: MobileExecutionHandle?,
    private val coordinator: MobileExecutionCoordinator?,
    private val nowWallMs: () -> Long = System::currentTimeMillis,
    private val onFinish: () -> Unit = {},
) {
    fun isStillValid(): Boolean {
        if (!allowed) return false
        val activeHandle = handle ?: return true
        val coord = coordinator ?: return !activeHandle.isCancelled
        return coord.isHandleValid(activeHandle, nowWallMs())
    }

    fun finish(
        succeeded: Boolean,
        summary: String = "",
        error: String? = null,
    ) {
        onFinish()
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

internal fun phoneToolOperation(tool: String): MobileOperationType? =
    when (tool) {
        "read_file", "search_files" -> MobileOperationType.READ
        "write_file", "patch" -> MobileOperationType.UPDATE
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
): PhoneFileAccessDecision {
    val operation =
        phoneToolOperation(access.tool)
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
): Set<MobileOperationType> =
    when (tool) {
        "read_file", "search_files" -> setOf(MobileOperationType.READ)
        "write_file", "patch" ->
            if (folderEditable) {
                setOf(MobileOperationType.CREATE, MobileOperationType.UPDATE)
            } else {
                emptySet()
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
internal fun persistFilesGrantFromPrompt(
    policyContext: PhoneFilePolicyContext,
    folder: PhoneFolder,
    decision: PhonePromptDecision,
    sessionId: String?,
    approvedOperations: Set<MobileOperationType>,
): MobileCapabilityGrant? {
    if (decision != PhonePromptDecision.ALLOW_SESSION && decision != PhonePromptDecision.ALLOW_PERSISTENT) {
        return null
    }
    if (decision == PhonePromptDecision.ALLOW_PERSISTENT && !policyContext.allowPersistentPrompt) {
        return null
    }
    val effectiveOps =
        if (folder.edit) {
            approvedOperations
        } else {
            approvedOperations.filterNot { it.isMutating && it != MobileOperationType.EXECUTE }.toSet()
        }
    if (effectiveOps.isEmpty()) return null

    val nowWall = policyContext.nowWallMs()
    val folderRoot = policyContext.rootOverride ?: folder.uri.toString()
    val existingActive =
        policyContext.store
            ?.activeGrantsFor(policyContext.subject, nowWall)
            ?.filter { it.capability == MobileCapability.FILES && it.duration != MobileGrantDuration.DENY }
            .orEmpty()

    val grant =
        when (decision) {
            PhonePromptDecision.ALLOW_PERSISTENT -> {
                val prior = existingActive.firstOrNull { it.duration == MobileGrantDuration.PERSISTENT_UNTIL_REVOKED }
                val mergedTier =
                    if (prior?.dataScope?.fileAccessTier == FileAccessTier.ALL_FILES) {
                        FileAccessTier.ALL_FILES
                    } else {
                        FileAccessTier.SPECIFIC_FOLDERS
                    }
                val mergedRoots =
                    if (mergedTier == FileAccessTier.ALL_FILES) {
                        emptySet()
                    } else {
                        prior?.dataScope?.fileRoots.orEmpty() + folderRoot
                    }
                val preservedOverrides =
                    buildMap {
                        if (prior != null && prior.confirmationMode == MobileConfirmationMode.ALWAYS_ASK) {
                            for (op in prior.allowedOperations) {
                                put(op, MobileConfirmationMode.ALWAYS_ASK)
                            }
                        }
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
                            fileAccessTier = mergedTier,
                            fileRoots = mergedRoots,
                            allowMultiFileWrite = prior?.dataScope?.allowMultiFileWrite == true,
                        ),
                    confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                    operationConfirmationOverrides = preservedOverrides,
                    duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                    allowBackground = false,
                    allowScreenLocked = false,
                    createdAtWallMs = nowWall,
                )
            }
            PhonePromptDecision.ALLOW_SESSION -> {
                val effectiveSession =
                    sessionId?.takeIf(String::isNotBlank)
                        ?: policyContext.sessionId()?.takeIf(String::isNotBlank)
                        ?: return null
                val sessionTaskId = "$SESSION_BOUND_TASK_PREFIX$effectiveSession"
                val prior =
                    existingActive.firstOrNull {
                        it.duration == MobileGrantDuration.DURING_TASK &&
                            it.boundTaskId == sessionTaskId &&
                            it.boundSessionId == effectiveSession
                    }
                val preservedOverrides =
                    buildMap {
                        if (prior != null && prior.confirmationMode == MobileConfirmationMode.ALWAYS_ASK) {
                            for (op in prior.allowedOperations) {
                                put(op, MobileConfirmationMode.ALWAYS_ASK)
                            }
                        }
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
                            fileRoots = prior?.dataScope?.fileRoots.orEmpty() + folderRoot,
                            allowMultiFileWrite = prior?.dataScope?.allowMultiFileWrite == true,
                        ),
                    confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                    operationConfirmationOverrides = preservedOverrides,
                    duration = MobileGrantDuration.DURING_TASK,
                    allowBackground = false,
                    allowScreenLocked = false,
                    createdAtWallMs = nowWall,
                    boundTaskId = sessionTaskId,
                    boundSessionId = effectiveSession,
                )
            }
            else -> return null
        }
    return policyContext.coordinator.updateGrant(grant, nowWall).first
}

internal object PhonePermissions {
    @Volatile
    private var policyProvider: ((PhoneFolder) -> PhoneFilePolicyContext?)? = null

    @Volatile
    var promptTimeoutMillis: Long = DEFAULT_PHONE_PROMPT_TIMEOUT_MILLIS

    @Volatile
    var maxPendingPrompts: Int = DEFAULT_MAX_PENDING_PHONE_PROMPTS

    fun bindPolicyProvider(provider: ((PhoneFolder) -> PhoneFilePolicyContext?)?) {
        policyProvider = provider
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
                )
            }
        }
        policyProvider = provider
        val listener =
            store.addListener { changed ->
                fallbackSessionAllowances.clear()
                pending
                    .filter { choice ->
                        val subject = subjectForFolder(choice.folder)
                        subject != null &&
                            (changed == null || changed.matches(subject)) &&
                            store.isRetired(subject)
                    }.forEach { it.decision.complete(PhonePromptDecision.DENY) }
            }
        val closed = AtomicBoolean(false)
        return AutoCloseable {
            if (closed.compareAndSet(false, true)) {
                listener.close()
                if (policyProvider === provider) {
                    policyProvider = null
                }
            }
        }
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
    ) {
        val answerBy: Long =
            run {
                val now = SystemClock.elapsedRealtime()
                val timeout = promptTimeoutMillis.coerceAtLeast(1_000L)
                val byTimeout = if (Long.MAX_VALUE - now < timeout) Long.MAX_VALUE else now + timeout
                minOf(byTimeout, deadline)
            }
        val decision = CompletableDeferred<PhonePromptDecision>()
    }

    private val pending = mutableStateListOf<Choice>()
    private val activeLeases = ConcurrentHashMap<String, PhoneFileExecutionLease>()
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
    ): AutoCloseable =
        store.addListener { changed ->
            if (changed == null || changed.matches(subject)) {
                val activeFiles =
                    store.activeGrantsFor(subject).any {
                        it.capability == MobileCapability.FILES && it.duration != MobileGrantDuration.DENY
                    }
                if (!activeFiles) {
                    dismiss(folder)
                }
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
    ): PhoneFileExecutionLease =
        PhoneFileExecutionLease(
            allowed = false,
            autonomous = false,
            requestId = requestId,
            handle = handle,
            coordinator = policyContext?.coordinator,
            nowWallMs = policyContext?.nowWallMs ?: System::currentTimeMillis,
        )

    private fun finalizeApprovedPrompt(
        policyContext: PhoneFilePolicyContext?,
        promptInfo: PhoneFileAccessDecision.PromptUser?,
        promptHandle: MobileExecutionHandle?,
        folder: PhoneFolder,
        requestId: String,
        sessionId: String?,
        approvedOperations: Set<MobileOperationType>,
        choiceResult: PhonePromptDecision,
        onRevoked: () -> Unit,
    ): PhoneFileExecutionLease {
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
            return deniedLease(requestId, promptHandle, policyContext)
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
                        ) ?: return deniedLease(requestId, null, policyContext)
                } else {
                    return deniedLease(requestId, activeHandle, policyContext)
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
    ): PhoneFileExecutionLease {
        val policyContext = policyProvider?.invoke(folder)
        val operation =
            phoneToolOperation(access.tool)
                ?: return deniedLease(requestId, null, policyContext)
        val effectiveSessionId = sessionId?.takeIf(String::isNotBlank) ?: policyContext?.sessionId()?.takeIf(String::isNotBlank)
        val approvedOps = approvedOperationsForAccess(access.tool, folder.edit)
        var allowLocked = false
        var reasonNote: String? = null
        var promptInfo: PhoneFileAccessDecision.PromptUser? = null
        if (policyContext != null) {
            when (
                val decision =
                    evaluatePhoneFileAccess(
                        folderRoot = folder.uri.toString(),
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
                            ) ?: return deniedLease(requestId, null, policyContext)
                        val lease =
                            PhoneFileExecutionLease(
                                allowed = true,
                                autonomous = true,
                                requestId = requestId,
                                handle = handle,
                                coordinator = policyContext.coordinator,
                                nowWallMs = policyContext.nowWallMs,
                                onFinish = { activeLeases.remove(requestId) },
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
                "write_file", "patch" -> "准备修改手机文件？"
                else -> return deniedLease(requestId, null, policyContext)
            }
        val canPersistSession =
            approvedOps.isNotEmpty() && !effectiveSessionId.isNullOrBlank()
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
                        choice.decision.complete(PhonePromptDecision.DENY)
                        policyContext.onCancelActive?.invoke(requestId)
                        onRevoked()
                    },
                ) ?: return deniedLease(requestId, null, policyContext)
            } else {
                null
            }
        val choiceResult =
            try {
                request(choice)
            } catch (cancelled: CancellationException) {
                activeLeases.remove(requestId)
                promptHandle?.let {
                    policyContext?.coordinator?.completeFailed(
                        it,
                        "文件访问确认已取消或超时",
                        MobileExecutionStatus.TIMED_OUT,
                        policyContext.nowWallMs(),
                    )
                }
                throw cancelled
            }
        return finalizeApprovedPrompt(
            policyContext = policyContext,
            promptInfo = promptInfo,
            promptHandle = promptHandle,
            folder = folder,
            requestId = requestId,
            sessionId = effectiveSessionId,
            approvedOperations = approvedOps,
            choiceResult = choiceResult,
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
                        folderRoot = folder.uri.toString(),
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
                            ) ?: return deniedLease(requestId, null, policyContext)
                        val lease =
                            PhoneFileExecutionLease(
                                allowed = true,
                                autonomous = true,
                                requestId = requestId,
                                handle = handle,
                                coordinator = policyContext.coordinator,
                                nowWallMs = policyContext.nowWallMs,
                                onFinish = { activeLeases.remove(requestId) },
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
                        choice.decision.complete(PhonePromptDecision.DENY)
                        policyContext.onCancelActive?.invoke(requestId)
                        onRevoked()
                    },
                ) ?: return deniedLease(requestId, null, policyContext)
            } else {
                null
            }
        val choiceResult =
            try {
                request(choice)
            } catch (cancelled: CancellationException) {
                activeLeases.remove(requestId)
                promptHandle?.let {
                    policyContext?.coordinator?.completeFailed(
                        it,
                        "文件保存确认已取消或超时",
                        MobileExecutionStatus.TIMED_OUT,
                        policyContext.nowWallMs(),
                    )
                }
                throw cancelled
            }
        return finalizeApprovedPrompt(
            policyContext = policyContext,
            promptInfo = promptInfo,
            promptHandle = promptHandle,
            folder = folder,
            requestId = requestId,
            sessionId = effectiveSessionId,
            approvedOperations = approvedOps,
            choiceResult = choiceResult,
            onRevoked = onRevoked,
        )
    }

    suspend fun ask(
        folder: PhoneFolder,
        access: PhoneFileRequest,
        deadline: Long,
        requestId: String = UUID.randomUUID().toString(),
        sessionId: String? = null,
    ): Boolean = beginAccess(folder, access, deadline, requestId, sessionId = sessionId).allowed

    suspend fun save(
        folder: PhoneFolder,
        write: PhoneWrite,
        deadline: Long,
        requestId: String = UUID.randomUUID().toString(),
        sessionId: String? = null,
    ): Boolean = beginSave(folder, write, deadline, requestId, sessionId = sessionId).allowed

    private suspend fun request(choice: Choice): PhonePromptDecision =
        withContext(Dispatchers.Main.immediate) {
            if (pending.size >= maxPendingPrompts.coerceAtLeast(1)) return@withContext PhonePromptDecision.DENY
            pending.add(choice)
            try {
                val waitMs = (choice.answerBy - SystemClock.elapsedRealtime()).coerceAtLeast(0L)
                if (waitMs == 0L) return@withContext PhonePromptDecision.DENY
                val picked = withTimeoutOrNull(waitMs) { choice.decision.await() } ?: PhonePromptDecision.DENY
                if (SystemClock.elapsedRealtime() < choice.answerBy) picked else PhonePromptDecision.DENY
            } finally {
                pending.remove(choice)
            }
        }

    fun dismiss(folder: PhoneFolder) {
        val prefix = "${folder.owner}\u0000${folder.profile}\u0000${folder.revision}\u0000"
        fallbackSessionAllowances.keys.removeIf { it.startsWith(prefix) }
        pending.filter { it.folder == folder }.forEach { it.decision.complete(PhonePromptDecision.DENY) }
    }

    fun dismissOwner(owner: String) {
        val prefix = "$owner\u0000"
        fallbackSessionAllowances.keys.removeIf { it.startsWith(prefix) }
        pending.filter { it.folder.owner == owner }.forEach { it.decision.complete(PhonePromptDecision.DENY) }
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
                choice.decision.complete(PhonePromptDecision.DENY)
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
                        Text("文件夹「${folder.label}」", color = MaterialTheme.colorScheme.primary)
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
                                        onClick = { choice.decision.complete(PhonePromptDecision.ALLOW_SESSION) },
                                    ) { Text("本会话允许") }
                                }
                                if (choice.canPersistPersistent) {
                                    TextButton(
                                        enabled = now < choice.answerBy,
                                        onClick = { choice.decision.complete(PhonePromptDecision.ALLOW_PERSISTENT) },
                                    ) { Text("持续允许") }
                                }
                            }
                        }
                    }
                },
                onConfirm = { choice.decision.complete(PhonePromptDecision.ALLOW_ONCE) },
                onDismiss = { choice.decision.complete(PhonePromptDecision.DENY) },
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
    val store = remember(context) { PhoneFolders(context) }
    val gateway = account.api.nativeGateway
    val scope = rememberCoroutineScope()
    var folder by remember(account, profile) { mutableStateOf(store.folder(owner, profile)) }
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
                if (remote) syncRevision++
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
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
                    store.choose(owner, profile, uri, edit, account.api.origin.toString()) { unchanged(old) && source.authorized() }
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
    LaunchedEffect(account, profile, resume, busy) {
        if (busy || !current()) return@LaunchedEffect
        val old = store.folder(owner, profile)
        folder = old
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
        val shared = folder
        val canGrant = !busy && route == GuideRouteStatus.Ready
        ProfileSettingSwitch(
            "共享文件夹",
            shared != null,
            { enabled -> if (enabled) choose(false) else update { it?.let(store::remove) } },
            enabled = !busy && (shared != null || canGrant),
            supporting =
                issue ?: when {
                    route == GuideRouteStatus.Denied -> "当前账号没有共享权限"
                    route == GuideRouteStatus.Reselect -> "请重新选择 Bot"
                    route == GuideRouteStatus.Ambiguous -> "当前服务无法核实由哪个 Bot 访问文件"
                    route == GuideRouteStatus.Unsupported -> "当前服务器不支持文件夹共享"
                    route == GuideRouteStatus.UpgradeRequired -> SERVER_UPGRADE_REQUIRED_MESSAGE
                    route == GuideRouteStatus.Offline -> "暂时连不上 Bot，已有共享可随时关闭"
                    route == GuideRouteStatus.Checking -> "正在确认共享能力"
                    missingPermission -> "请重新选择文件夹"
                    shared == null -> "由你选择目录范围与确认策略，可设为每次确认或范围内自动执行。"
                    else -> ""
                },
        )
        if (route == GuideRouteStatus.Offline) {
            ProfileSettingsRow("重新连接", enabled = !busy, showChevron = false) { syncRevision++ }
        }
        if (shared != null) {
            ProfileSettingsRow("文件夹", shared.label, enabled = canGrant, iconRes = R.drawable.ic_attach_file) { choose(false) }
            ProfileSettingSwitch(
                "允许修改文件",
                shared.edit,
                { enabled -> if (enabled) choose(true) else update { it?.let(store::revokeWrites) } },
                enabled = !busy && (shared.edit || canGrant),
                supporting = if (shared.edit) "按授权策略执行写入（可在能力授权中切换自动执行或每次确认）" else "",
            )
        }
    }
}
