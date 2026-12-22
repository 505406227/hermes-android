package app.hermes.android

import android.os.SystemClock
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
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

internal const val DEFAULT_PHONE_PROMPT_TIMEOUT_MILLIS = 120_000L
internal const val DEFAULT_MAX_PENDING_PHONE_PROMPTS = 32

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
): PhoneFileAccessDecision {
    val operation = phoneToolOperation(access.tool)
        ?: return PhoneFileAccessDecision.Deny(DenialReason.EXPLICITLY_DENIED, "不支持的文件操作：${access.tool}")
    val nowWall = policyContext.nowWallMs()
    val request =
        MobileActionAccessRequest(
            subject = policyContext.subject,
            capability = MobileCapability.FILES,
            operation = operation,
            actionName = access.tool,
            requestId = requestId,
            nowWallMs = nowWall,
            taskId = policyContext.taskId(),
            sessionId = policyContext.sessionId(),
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
): PhoneFileAccessDecision {
    if (!folderEditable) {
        return PhoneFileAccessDecision.Deny(DenialReason.OS_PERMISSION_MISSING, "该文件夹未开启写入权限")
    }
    val operation = if (write.previous == null) MobileOperationType.CREATE else MobileOperationType.UPDATE
    val nowWall = policyContext.nowWallMs()
    val request =
        MobileActionAccessRequest(
            subject = policyContext.subject,
            capability = MobileCapability.FILES,
            operation = operation,
            actionName = if (write.previous == null) "create_file" else "save_file",
            requestId = requestId,
            nowWallMs = nowWall,
            taskId = policyContext.taskId(),
            sessionId = policyContext.sessionId(),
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

    private class Choice(
        val folder: PhoneFolder,
        val title: String,
        val detail: String,
        val action: String,
        val deadline: Long,
        val whole: Boolean = false,
        val writing: Boolean = false,
        val allowScreenLocked: Boolean = false,
        val reasonNote: String? = null,
    ) {
        val answerBy: Long =
            run {
                val now = SystemClock.elapsedRealtime()
                val timeout = promptTimeoutMillis.coerceAtLeast(1_000L)
                val byTimeout = if (Long.MAX_VALUE - now < timeout) Long.MAX_VALUE else now + timeout
                minOf(byTimeout, deadline)
            }
        val decision = CompletableDeferred<Boolean>()
    }

    private val pending = mutableStateListOf<Choice>()
    private val activeLeases = ConcurrentHashMap<String, PhoneFileExecutionLease>()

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

    fun completeExecution(
        requestId: String,
        succeeded: Boolean,
        summary: String = "",
        error: String? = null,
    ) {
        activeLeases.remove(requestId)?.finish(succeeded, summary, error)
    }

    suspend fun beginAccess(
        folder: PhoneFolder,
        access: PhoneFileRequest,
        deadline: Long,
        requestId: String = UUID.randomUUID().toString(),
        onRevoked: () -> Unit = {},
    ): PhoneFileExecutionLease {
        val policyContext = policyProvider?.invoke(folder)
        var allowLocked = false
        var reasonNote: String? = null
        var promptInfo: PhoneFileAccessDecision.PromptUser? = null
        if (policyContext != null) {
            when (
                val decision =
                    evaluatePhoneFileAccess(
                        folder.uri.toString(),
                        folder.edit,
                        access,
                        policyContext,
                        requestId,
                        onCancel = {
                            dismiss(folder)
                            onRevoked()
                        },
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
                    return PhoneFileExecutionLease(false, false, requestId, null, policyContext.coordinator, policyContext.nowWallMs)
                is PhoneFileAccessDecision.PromptUser -> {
                    allowLocked = decision.allowScreenLocked
                    reasonNote = decision.detail
                    promptInfo = decision
                }
            }
        }
        val title =
            when (access.tool) {
                "terminal" -> "在这台手机上运行命令？"
                "search_files" -> "搜索这台手机上的文件？"
                "read_file" -> "读取这台手机上的文件？"
                "write_file", "patch" -> "准备修改手机文件？"
                else -> return PhoneFileExecutionLease(false, false, requestId, null, policyContext?.coordinator)
            }
        val choice =
            Choice(
                folder = folder,
                title = title,
                detail = access.detail,
                action = "允许一次",
                deadline = deadline,
                whole = access.path == null,
                allowScreenLocked = allowLocked,
                reasonNote = reasonNote,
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
                        choice.decision.complete(false)
                        policyContext.onCancelActive?.invoke(requestId)
                        onRevoked()
                    },
                ) ?: return PhoneFileExecutionLease(false, false, requestId, null, policyContext.coordinator, policyContext.nowWallMs)
            } else {
                null
            }
        val approved = request(choice)
        if (!approved) {
            promptHandle?.let {
                policyContext?.coordinator?.completeFailed(
                    it,
                    "未获得本次文件访问确认",
                    MobileExecutionStatus.DENIED,
                    policyContext.nowWallMs(),
                )
            }
            return PhoneFileExecutionLease(false, false, requestId, promptHandle, policyContext?.coordinator)
        }
        if (promptHandle != null && policyContext?.coordinator?.markRunning(promptHandle) != true) {
            return PhoneFileExecutionLease(false, false, requestId, promptHandle, policyContext?.coordinator)
        }
        val lease =
            PhoneFileExecutionLease(
                allowed = true,
                autonomous = false,
                requestId = requestId,
                handle = promptHandle,
                coordinator = policyContext?.coordinator,
                nowWallMs = policyContext?.nowWallMs ?: System::currentTimeMillis,
                onFinish = { activeLeases.remove(requestId) },
            )
        activeLeases[requestId] = lease
        return lease
    }

    suspend fun beginSave(
        folder: PhoneFolder,
        write: PhoneWrite,
        deadline: Long,
        requestId: String = UUID.randomUUID().toString(),
        onRevoked: () -> Unit = {},
    ): PhoneFileExecutionLease {
        if (!folder.edit) return PhoneFileExecutionLease(false, false, requestId, null, null)
        val policyContext = policyProvider?.invoke(folder)
        var allowLocked = false
        var reasonNote: String? = null
        var promptInfo: PhoneFileAccessDecision.PromptUser? = null
        if (policyContext != null) {
            when (
                val decision =
                    evaluatePhoneFileSave(
                        folder.uri.toString(),
                        folder.edit,
                        write,
                        policyContext,
                        requestId,
                        onCancel = {
                            dismiss(folder)
                            onRevoked()
                        },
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
                    return PhoneFileExecutionLease(false, false, requestId, null, policyContext.coordinator, policyContext.nowWallMs)
                is PhoneFileAccessDecision.PromptUser -> {
                    allowLocked = decision.allowScreenLocked
                    reasonNote = decision.detail
                    promptInfo = decision
                }
            }
        }
        val title = if (write.previous == null) "在手机上创建文件？" else "覆盖手机上的文件？"
        val text = runCatching { write.contents.decodeToString(throwOnInvalidSequence = true) }.getOrNull()
        val body =
            text?.takeIf { '\u0000' !in it }?.let {
                if (it.length <= 8192) it else it.take(8192) + "\n…（仅显示开头）"
            } ?: "二进制文件"
        val choice =
            Choice(
                folder = folder,
                title = title,
                detail = "${write.path}  ·  ${write.contents.size} B\n\n$body",
                action = "保存",
                deadline = deadline,
                writing = true,
                allowScreenLocked = allowLocked,
                reasonNote = reasonNote,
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
                        choice.decision.complete(false)
                        policyContext.onCancelActive?.invoke(requestId)
                        onRevoked()
                    },
                ) ?: return PhoneFileExecutionLease(false, false, requestId, null, policyContext.coordinator, policyContext.nowWallMs)
            } else {
                null
            }
        val approved = request(choice)
        if (!approved) {
            promptHandle?.let {
                policyContext?.coordinator?.completeFailed(
                    it,
                    "未获得本次文件保存确认",
                    MobileExecutionStatus.DENIED,
                    policyContext.nowWallMs(),
                )
            }
            return PhoneFileExecutionLease(false, false, requestId, promptHandle, policyContext?.coordinator)
        }
        if (promptHandle != null && policyContext?.coordinator?.markRunning(promptHandle) != true) {
            return PhoneFileExecutionLease(false, false, requestId, promptHandle, policyContext?.coordinator)
        }
        val lease =
            PhoneFileExecutionLease(
                allowed = true,
                autonomous = false,
                requestId = requestId,
                handle = promptHandle,
                coordinator = policyContext?.coordinator,
                nowWallMs = policyContext?.nowWallMs ?: System::currentTimeMillis,
                onFinish = { activeLeases.remove(requestId) },
            )
        activeLeases[requestId] = lease
        return lease
    }

    suspend fun ask(
        folder: PhoneFolder,
        access: PhoneFileRequest,
        deadline: Long,
        requestId: String = UUID.randomUUID().toString(),
    ): Boolean = beginAccess(folder, access, deadline, requestId).allowed

    suspend fun save(
        folder: PhoneFolder,
        write: PhoneWrite,
        deadline: Long,
        requestId: String = UUID.randomUUID().toString(),
    ): Boolean = beginSave(folder, write, deadline, requestId).allowed

    private suspend fun request(choice: Choice) =
        withContext(Dispatchers.Main.immediate) {
            if (pending.size >= maxPendingPrompts.coerceAtLeast(1)) return@withContext false
            pending.add(choice)
            try {
                val waitMs = (choice.answerBy - SystemClock.elapsedRealtime()).coerceAtLeast(0L)
                if (waitMs == 0L) return@withContext false
                withTimeoutOrNull(waitMs) { choice.decision.await() } == true &&
                    SystemClock.elapsedRealtime() < choice.answerBy
            } finally {
                pending.remove(choice)
            }
        }

    fun dismiss(folder: PhoneFolder) {
        pending.filter { it.folder == folder }.forEach { it.decision.complete(false) }
    }

    fun dismissOwner(owner: String) {
        pending.filter { it.folder.owner == owner }.forEach { it.decision.complete(false) }
    }

    @Composable
    fun Present(
        owner: String,
        host: String,
    ) {
        val context = LocalContext.current
        val records = remember(context) { PhoneBackupRecords(context) }
        val review = remember(owner, records.revision) { records.pending(owner) }
        if (review != null) {
            val issue = review.issue
            val title =
                when {
                    issue != null -> "请核对手机上的保存位置"
                    review.scratch -> "请核对可能残留的临时副本"
                    else -> "请核对手机上的原文件"
                }
            AlertDialog(
                onDismissRequest = {},
                properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
                title = { Text(title) },
                text = {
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
                confirmButton = { TextButton(onClick = { records.dismiss(owner, review) }) { Text("知道了") } },
            )
            return
        }
        val choice = pending.firstOrNull { it.folder.owner == owner } ?: return
        key(choice) {
            val folder = choice.folder
            var now by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
            LaunchedEffect(choice) {
                while (now < choice.answerBy) {
                    delay(1000L)
                    now = SystemClock.elapsedRealtime()
                }
                choice.decision.complete(false)
            }
            AlertDialog(
                onDismissRequest = { choice.decision.complete(false) },
                properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
                title = { Text(choice.title) },
                text = {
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
                    }
                },
                confirmButton = {
                    TextButton(enabled = now < choice.answerBy, onClick = { choice.decision.complete(true) }) { Text(choice.action) }
                },
                dismissButton = { TextButton(onClick = { choice.decision.complete(false) }) { Text("拒绝") } },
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
