package app.hermes.android

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.Immutable
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID
import java.util.concurrent.TimeUnit

internal enum class ArmedRetryStatus {
    ARMED,
    EXECUTING,
    COMPLETED_ONCE,
    CANCELLED_BY_USER,
    INVALIDATED,
    FAILED_EXECUTION,
}

internal enum class RetryInvalidationReason(
    val labelZh: String,
) {
    SESSION_SWITCHED("已离开原会话，自动重试已取消"),
    NETWORK_CHANGED("连接已变化。预约已取消，请核对原消息。"),
    PROCESS_RESTARTED("应用重启后已取消未执行的自动重试"),
    EXPIRED_AFTER_RESTART("已超过恢复重试有效期，避免补发过期请求"),
    PERMISSION_OR_GRANT_REVOKED("权限或授权已撤销，已立即停止自动重试"),
    ACCOUNT_SWITCHED("已切换账号，原账号自动重试已失效"),
    SERVER_SWITCHED("已切换服务器，原服务器自动重试已失效"),
    AUTH_CHANGED("登录态或凭据已变更，原自动重试已失效"),
    SUPERSEDED_BY_NEW_USER_INPUT("检测到新的用户输入，已取消旧的自动重试"),
    ALREADY_APPLIED_SIDE_EFFECTS("检测到原请求已产生执行结果，已阻止重复发送"),
    DUPLICATE_IDEMPOTENCY_KEY("该请求已执行或已失效，禁止重复触发"),
    SESSION_DELETED_OR_ARCHIVED("原会话已删除或归档，自动重试已取消"),
    POLICY_DISALLOWED("当前策略不允许自动重试"),
}

internal enum class RetrySessionSwitchPolicy {
    /** Switching away from the armed session immediately cancels the retry. */
    INVALIDATE_ON_SWITCH,

    /** Keeps retry strictly scoped to its original session (never retargets new session). */
    SCOPED_BACKGROUND_SAFE,
}

internal enum class RetryRestartPolicy {
    /** Re-validates persisted armed retries on restart if still within freshness window. */
    RESUME_IF_FRESH_AND_VERIFIED,

    /** Cancels armed retries across process restart. */
    INVALIDATE_ON_RESTART,
}

@Immutable
internal data class RetryLifecyclePolicy(
    val sessionSwitchPolicy: RetrySessionSwitchPolicy = RetrySessionSwitchPolicy.SCOPED_BACKGROUND_SAFE,
    val restartPolicy: RetryRestartPolicy = RetryRestartPolicy.RESUME_IF_FRESH_AND_VERIFIED,
    val maxOverdueWindowMs: Long = DEFAULT_MAX_OVERDUE_WINDOW_MS,
) {
    companion object {
        const val DEFAULT_MAX_OVERDUE_WINDOW_MS = 30L * 60_000L
    }
}

@Immutable
internal data class RetryExecutionScope(
    val serverOrigin: String,
    val accountId: String,
    val botProfile: String,
    val sessionId: String,
    val authEpoch: Long = 0L,
    val grantRevision: Long = 0L,
    val sessionTurnEpoch: Long = 0L,
) {
    val normalizedServerOrigin: String
        get() = serverOrigin.trim().trimEnd('/')

    val accountScopeKey: String
        get() = taskKey(normalizedServerOrigin, accountId)

    val sessionScopeKey: String
        get() = taskKey(accountScopeKey, botProfile, sessionId)
}

@Immutable
internal data class ArmedRetryTask(
    val taskId: String,
    val idempotencyKey: String,
    val scope: RetryExecutionScope,
    val payloadDigest: String,
    val errorCategory: ErrorRecoveryCategory,
    val retryAtEpochMs: Long,
    val armedAtEpochMs: Long,
    val allowBackgroundExecution: Boolean = true,
    val status: ArmedRetryStatus = ArmedRetryStatus.ARMED,
    val invalidationReason: RetryInvalidationReason? = null,
    val executedAtEpochMs: Long? = null,
    val failureDetail: String? = null,
) {
    val isActive: Boolean
        get() = status == ArmedRetryStatus.ARMED || status == ArmedRetryStatus.EXECUTING
}

/**
 * Live runtime context used by preflight and restart guards to validate whether an armed retry is
 * still permitted to run.
 */
@Immutable
internal data class RetryContextSnapshot(
    val activeServerOrigin: String,
    val activeAccountId: String,
    val activeBotProfile: String? = null,
    val activeSessionId: String? = null,
    val currentAuthEpoch: Long = 0L,
    val currentGrantRevision: Long = 0L,
    val sessionTurnEpochs: Map<String, Long> = emptyMap(),
    val deletedOrArchivedSessionIds: Set<String> = emptySet(),
    val appliedIdempotencyKeys: Set<String> = emptySet(),
    val revoked: Boolean = false,
)

/**
 * WorkManager / JobScheduler agnostic specification carrying ONLY non-secret identifiers so no
 * credentials or raw user prompts are ever stored in system scheduler bundles.
 */
@Immutable
internal data class RetryAfterWorkSpec(
    val uniqueWorkName: String,
    val taskId: String,
    val idempotencyKey: String,
    val initialDelayMs: Long,
    val requiresNetwork: Boolean = true,
    val persistedAcrossReboot: Boolean = true,
) {
    fun toInputDataMap(): Map<String, String> =
        mapOf(
            KEY_TASK_ID to taskId,
            KEY_IDEMPOTENCY_KEY to idempotencyKey,
        )

    companion object {
        const val KEY_TASK_ID = "retry_after_task_id"
        const val KEY_IDEMPOTENCY_KEY = "retry_after_idempotency_key"
    }
}

internal interface RetryAfterBackgroundBackend {
    fun schedule(spec: RetryAfterWorkSpec): Boolean

    fun cancel(uniqueWorkName: String)

    fun cancelAll()
}

internal object NoOpRetryAfterBackgroundBackend : RetryAfterBackgroundBackend {
    override fun schedule(spec: RetryAfterWorkSpec): Boolean = true

    override fun cancel(uniqueWorkName: String) = Unit

    override fun cancelAll() = Unit
}

internal class RecordingRetryAfterBackgroundBackend : RetryAfterBackgroundBackend {
    val scheduled = mutableListOf<RetryAfterWorkSpec>()
    val cancelled = mutableListOf<String>()
    var cancelAllCount: Int = 0
        private set

    override fun schedule(spec: RetryAfterWorkSpec): Boolean {
        scheduled.removeAll { it.uniqueWorkName == spec.uniqueWorkName }
        scheduled += spec
        return true
    }

    override fun cancel(uniqueWorkName: String) {
        cancelled += uniqueWorkName
        scheduled.removeAll { it.uniqueWorkName == uniqueWorkName }
    }

    override fun cancelAll() {
        cancelAllCount++
        scheduled.clear()
    }
}

/**
 * Android 14+ WorkManager-backed scheduler for persisted Section H retry-after tasks.
 * Survives process death and device reboot while carrying only non-secret task identifiers.
 */
internal class WorkManagerRetryAfterBackend(
    context: Context,
) : RetryAfterBackgroundBackend {
    private val appContext = context.applicationContext

    override fun schedule(spec: RetryAfterWorkSpec): Boolean {
        val constraints =
            Constraints
                .Builder()
                .setRequiredNetworkType(
                    if (spec.requiresNetwork) NetworkType.CONNECTED else NetworkType.NOT_REQUIRED,
                ).build()
        val request =
            OneTimeWorkRequestBuilder<RetryAfterCoroutineWorker>()
                .setInitialDelay(spec.initialDelayMs.coerceAtLeast(0L), TimeUnit.MILLISECONDS)
                .setConstraints(constraints)
                .setInputData(
                    workDataOf(
                        RetryAfterWorkSpec.KEY_TASK_ID to spec.taskId,
                        RetryAfterWorkSpec.KEY_IDEMPOTENCY_KEY to spec.idempotencyKey,
                    ),
                ).addTag(WORK_TAG)
                .build()
        return runCatching {
            WorkManager
                .getInstance(appContext)
                .enqueueUniqueWork(spec.uniqueWorkName, ExistingWorkPolicy.REPLACE, request)
            true
        }.getOrDefault(false)
    }

    override fun cancel(uniqueWorkName: String) {
        runCatching {
            WorkManager.getInstance(appContext).cancelUniqueWork(uniqueWorkName)
        }
    }

    override fun cancelAll() {
        runCatching {
            WorkManager.getInstance(appContext).cancelAllWorkByTag(WORK_TAG)
        }
    }

    companion object {
        internal const val WORK_TAG = "hermes-retry-after"
    }
}

internal data class RetryAfterPersistedState(
    val tasks: List<ArmedRetryTask> = emptyList(),
    val terminalIdempotencyKeys: Map<String, RetryInvalidationReason?> = emptyMap(),
)

internal interface RetryAfterTaskStore {
    fun load(): RetryAfterPersistedState

    fun save(state: RetryAfterPersistedState)

    fun clear()
}

internal class InMemoryRetryAfterTaskStore : RetryAfterTaskStore {
    private var state = RetryAfterPersistedState()

    override fun load(): RetryAfterPersistedState = state

    override fun save(state: RetryAfterPersistedState) {
        this.state = state
    }

    override fun clear() {
        state = RetryAfterPersistedState()
    }
}

internal class SharedPreferencesRetryAfterTaskStore(
    private val prefs: SharedPreferences,
    private val key: String = "hermes_retry_after_state_v1",
) : RetryAfterTaskStore {
    override fun load(): RetryAfterPersistedState {
        val raw = prefs.getString(key, null) ?: return RetryAfterPersistedState()
        val root = runCatching { JSONObject(raw) }.getOrNull() ?: return RetryAfterPersistedState()
        val tasksArray = root.optJSONArray("tasks") ?: JSONArray()
        val tasks =
            buildList {
                for (i in 0 until tasksArray.length()) {
                    val obj = tasksArray.optJSONObject(i) ?: continue
                    decodeTask(obj)?.let(::add)
                }
            }
        val tombstonesList = root.optJSONArray("tombstones_v2")
        val tombstones =
            if (tombstonesList != null) {
                linkedMapOf<String, RetryInvalidationReason?>().apply {
                    for (i in 0 until tombstonesList.length()) {
                        val row = tombstonesList.optJSONObject(i) ?: continue
                        val idemKey = row.optString("key").trim()
                        if (idemKey.isEmpty()) continue
                        val reasonName = row.optString("reason", "")
                        val reason =
                            RetryInvalidationReason.entries.firstOrNull { it.name == reasonName }
                        put(idemKey, reason)
                    }
                }
            } else {
                val tombstonesObj = root.optJSONObject("tombstones") ?: JSONObject()
                linkedMapOf<String, RetryInvalidationReason?>().apply {
                    val keys = tombstonesObj.keys()
                    while (keys.hasNext()) {
                        val idemKey = keys.next()
                        val reasonName = tombstonesObj.optString(idemKey, "")
                        val reason =
                            RetryInvalidationReason.entries.firstOrNull { it.name == reasonName }
                        put(idemKey, reason)
                    }
                }
            }
        return RetryAfterPersistedState(tasks = tasks, terminalIdempotencyKeys = tombstones)
    }

    override fun save(state: RetryAfterPersistedState) {
        val tasksArray = JSONArray()
        state.tasks
            .sortedByDescending { it.armedAtEpochMs }
            .take(MAX_STORED_TASKS)
            .forEach { task -> tasksArray.put(encodeTask(task)) }

        // Retain the NEWEST MAX_STORED_TOMBSTONES entries in deterministic insertion order.
        val tombstonesArray = JSONArray()
        state.terminalIdempotencyKeys.entries
            .toList()
            .takeLast(MAX_STORED_TOMBSTONES)
            .forEach { (idemKey, reason) ->
                tombstonesArray.put(
                    JSONObject()
                        .put("key", idemKey)
                        .put("reason", reason?.name.orEmpty()),
                )
            }

        val root =
            JSONObject()
                .put("version", 2)
                .put("tasks", tasksArray)
                .put("tombstones_v2", tombstonesArray)
        // Synchronous commit guarantees crash-durable idempotency tombstones before dispatch.
        check(prefs.edit().putString(key, root.toString()).commit()) { "重试状态未写入手机" }
    }

    override fun clear() {
        prefs.edit().remove(key).commit()
    }

    private fun encodeTask(task: ArmedRetryTask): JSONObject =
        JSONObject()
            .put("taskId", task.taskId)
            .put("idempotencyKey", task.idempotencyKey)
            .put("serverOrigin", task.scope.serverOrigin)
            .put("accountId", task.scope.accountId)
            .put("botProfile", task.scope.botProfile)
            .put("sessionId", task.scope.sessionId)
            .put("authEpoch", task.scope.authEpoch)
            .put("grantRevision", task.scope.grantRevision)
            .put("sessionTurnEpoch", task.scope.sessionTurnEpoch)
            .put("payloadDigest", task.payloadDigest)
            .put("errorCategory", task.errorCategory.name)
            .put("retryAtEpochMs", task.retryAtEpochMs)
            .put("armedAtEpochMs", task.armedAtEpochMs)
            .put("allowBackgroundExecution", task.allowBackgroundExecution)
            .put("status", task.status.name)
            .put("invalidationReason", task.invalidationReason?.name ?: JSONObject.NULL)
            .put("executedAtEpochMs", task.executedAtEpochMs ?: JSONObject.NULL)
            .put("failureDetail", task.failureDetail ?: JSONObject.NULL)

    private fun decodeTask(obj: JSONObject): ArmedRetryTask? {
        val taskId = obj.optString("taskId").trim()
        val idemKey = obj.optString("idempotencyKey").trim()
        val category =
            ErrorRecoveryCategory.entries.firstOrNull { it.name == obj.optString("errorCategory") }
                ?: return null
        val status =
            ArmedRetryStatus.entries.firstOrNull { it.name == obj.optString("status") }
                ?: return null
        if (taskId.isEmpty() || idemKey.isEmpty()) return null
        val reason =
            obj.optString("invalidationReason", "").takeIf(String::isNotBlank)?.let { name ->
                RetryInvalidationReason.entries.firstOrNull { it.name == name }
            }
        val executedAt = if (obj.isNull("executedAtEpochMs")) null else obj.optLong("executedAtEpochMs")
        val failureDetail = if (obj.isNull("failureDetail")) null else obj.optString("failureDetail")
        return ArmedRetryTask(
            taskId = taskId,
            idempotencyKey = idemKey,
            scope =
                RetryExecutionScope(
                    serverOrigin = obj.optString("serverOrigin"),
                    accountId = obj.optString("accountId"),
                    botProfile = obj.optString("botProfile"),
                    sessionId = obj.optString("sessionId"),
                    authEpoch = obj.optLong("authEpoch", 0L),
                    grantRevision = obj.optLong("grantRevision", 0L),
                    sessionTurnEpoch = obj.optLong("sessionTurnEpoch", 0L),
                ),
            payloadDigest = obj.optString("payloadDigest"),
            errorCategory = category,
            retryAtEpochMs = obj.optLong("retryAtEpochMs", 0L),
            armedAtEpochMs = obj.optLong("armedAtEpochMs", 0L),
            allowBackgroundExecution = obj.optBoolean("allowBackgroundExecution", true),
            status = status,
            invalidationReason = reason,
            executedAtEpochMs = executedAt,
            failureDetail = failureDetail,
        )
    }

    companion object {
        private const val MAX_STORED_TASKS = 40
        private const val MAX_STORED_TOMBSTONES = 200
    }
}

internal sealed interface ArmRetryOutcome {
    data class Armed(
        val task: ArmedRetryTask,
        val backgroundScheduled: Boolean,
    ) : ArmRetryOutcome

    data class Rejected(
        val reason: RetryInvalidationReason,
        val detail: String,
    ) : ArmRetryOutcome
}

internal sealed interface RetryExecutionOutcome {
    data class ExecutedOnce(
        val task: ArmedRetryTask,
    ) : RetryExecutionOutcome

    data class NotDueYet(
        val task: ArmedRetryTask,
        val remainingMs: Long,
    ) : RetryExecutionOutcome

    data class Invalidated(
        val task: ArmedRetryTask,
        val reason: RetryInvalidationReason,
    ) : RetryExecutionOutcome

    data class Failed(
        val task: ArmedRetryTask,
        val detail: String,
    ) : RetryExecutionOutcome

    data class SkippedAlreadyHandled(
        val taskId: String,
    ) : RetryExecutionOutcome
}

internal fun interface RetryAfterPreflightGuard {
    suspend fun inspectSideEffectsApplied(task: ArmedRetryTask): Boolean
}

internal fun interface RetryAfterExecutor {
    suspend fun executeOnce(task: ArmedRetryTask): Result<Unit>
}

/**
 * Coordinates Section H "Retry once after recovery" armed tasks with:
 * - background-safe persistence & job scheduling
 * - strict invalidation across session switch, process restart, revocation, account/server switch,
 *   new user input, and already-applied side effects
 * - strict at-most-once idempotency guarantees (no duplicate sends, no infinite loops, never
 *   auto-resends merely on returning to a screen).
 */
internal class RetryAfterScheduler(
    private val store: RetryAfterTaskStore,
    private val backend: RetryAfterBackgroundBackend = NoOpRetryAfterBackgroundBackend,
    private val policy: RetryLifecyclePolicy = RetryLifecyclePolicy(),
    private val nowProvider: () -> Long = System::currentTimeMillis,
    private val idGenerator: () -> String = { UUID.randomUUID().toString() },
) {
    private val lock = Any()
    private val tasksById = linkedMapOf<String, ArmedRetryTask>()
    private val terminalKeys = linkedMapOf<String, RetryInvalidationReason?>()
    private val _tasks = MutableStateFlow<List<ArmedRetryTask>>(emptyList())
    val tasks: StateFlow<List<ArmedRetryTask>> = _tasks.asStateFlow()

    init {
        val persisted = store.load()
        persisted.tasks.forEach { tasksById[it.taskId] = it }
        terminalKeys.putAll(persisted.terminalIdempotencyKeys)
        publishLocked()
    }

    fun taskForSession(
        serverOrigin: String,
        accountId: String,
        botProfile: String,
        sessionId: String,
    ): ArmedRetryTask? {
        val normOrigin = normalizeOrigin(serverOrigin)
        return synchronized(lock) {
            tasksById.values
                .filter {
                    it.scope.normalizedServerOrigin == normOrigin &&
                        it.scope.accountId == accountId &&
                        it.scope.botProfile == botProfile &&
                        it.scope.sessionId == sessionId
                }.maxByOrNull { it.armedAtEpochMs }
        }
    }

    fun activeTaskForSession(
        serverOrigin: String,
        accountId: String,
        botProfile: String,
        sessionId: String,
    ): ArmedRetryTask? {
        val normOrigin = normalizeOrigin(serverOrigin)
        return synchronized(lock) {
            tasksById.values
                .firstOrNull {
                    it.isActive &&
                        it.scope.normalizedServerOrigin == normOrigin &&
                        it.scope.accountId == accountId &&
                        it.scope.botProfile == botProfile &&
                        it.scope.sessionId == sessionId
                }
        }
    }

    fun armRetryOnce(
        report: StructuredErrorReport,
        scope: RetryExecutionScope,
        turnOrRequestId: String,
        payloadText: String,
        allowBackgroundExecution: Boolean = true,
        nowMs: Long = nowProvider(),
    ): ArmRetryOutcome {
        val retryAfter =
            report.retryAfter
                ?: return ArmRetryOutcome.Rejected(
                    RetryInvalidationReason.POLICY_DISALLOWED,
                    "缺少可信的恢复时间，不能开启自动重试",
                )
        if (!report.retryPolicy.canArmAutoRetry || !retryAfter.autoRetryEligible) {
            return ArmRetryOutcome.Rejected(
                RetryInvalidationReason.POLICY_DISALLOWED,
                report.retryPolicy.suppressionReason ?: "当前错误类型不支持恢复后自动重试",
            )
        }
        if (report.partialState.hasPossibleSideEffects) {
            return ArmRetryOutcome.Rejected(
                RetryInvalidationReason.ALREADY_APPLIED_SIDE_EFFECTS,
                "该请求可能已产生部分执行效果，禁止自动重试",
            )
        }
        if (retryAfter.retryAtEpochMs <= nowMs) {
            return ArmRetryOutcome.Rejected(
                RetryInvalidationReason.POLICY_DISALLOWED,
                "恢复时间已过，请由用户手动确认重试",
            )
        }

        val payloadDigest = sha256Base64Url(payloadText)
        val idempotencyKey = computeIdempotencyKey(scope, turnOrRequestId, payloadDigest)

        val task: ArmedRetryTask
        val workSpec: RetryAfterWorkSpec
        val supersededIds = mutableListOf<String>()
        synchronized(lock) {
            if (idempotencyKey in terminalKeys) {
                val priorReason = terminalKeys[idempotencyKey]
                val rejectionReason =
                    when (priorReason) {
                        RetryInvalidationReason.PERMISSION_OR_GRANT_REVOKED ->
                            RetryInvalidationReason.PERMISSION_OR_GRANT_REVOKED
                        RetryInvalidationReason.ALREADY_APPLIED_SIDE_EFFECTS ->
                            RetryInvalidationReason.ALREADY_APPLIED_SIDE_EFFECTS
                        else -> RetryInvalidationReason.DUPLICATE_IDEMPOTENCY_KEY
                    }
                return ArmRetryOutcome.Rejected(rejectionReason, rejectionReason.labelZh)
            }
            val alreadyArmed =
                tasksById.values.firstOrNull {
                    it.idempotencyKey == idempotencyKey && it.isActive
                }
            if (alreadyArmed != null) {
                return ArmRetryOutcome.Armed(alreadyArmed, backgroundScheduled = true)
            }

            // Supersede any older armed retry in the exact same session and cancel its job.
            tasksById.values
                .filter {
                    it.status == ArmedRetryStatus.ARMED &&
                        it.scope.sessionScopeKey == scope.sessionScopeKey
                }.forEach { older ->
                    invalidateLocked(
                        older.taskId,
                        RetryInvalidationReason.SUPERSEDED_BY_NEW_USER_INPUT,
                        tombstone = false,
                    )
                    supersededIds += older.taskId
                }

            task =
                ArmedRetryTask(
                    taskId = idGenerator(),
                    idempotencyKey = idempotencyKey,
                    scope = scope,
                    payloadDigest = payloadDigest,
                    errorCategory = report.category,
                    retryAtEpochMs = retryAfter.retryAtEpochMs,
                    armedAtEpochMs = nowMs,
                    allowBackgroundExecution = allowBackgroundExecution,
                    status = ArmedRetryStatus.ARMED,
                )
            if (tasksById[task.taskId]?.isActive == true) {
                return ArmRetryOutcome.Rejected(RetryInvalidationReason.DUPLICATE_IDEMPOTENCY_KEY, "已有预约，请核对原消息。")
            }
            tasksById[task.taskId] = task
            if (!persistAndPublishLocked()) {
                tasksById.remove(task.taskId)
                publishLocked()
                return ArmRetryOutcome.Rejected(RetryInvalidationReason.POLICY_DISALLOWED, "预约未保存。请检查手机存储空间。")
            }
            workSpec =
                RetryAfterWorkSpec(
                    uniqueWorkName = workName(task.taskId),
                    taskId = task.taskId,
                    idempotencyKey = task.idempotencyKey,
                    initialDelayMs = (task.retryAtEpochMs - nowMs).coerceAtLeast(0L),
                    requiresNetwork = false,
                    persistedAcrossReboot =
                        policy.restartPolicy == RetryRestartPolicy.RESUME_IF_FRESH_AND_VERIFIED &&
                            allowBackgroundExecution,
                )
        }

        supersededIds.forEach { backend.cancel(workName(it)) }
        val scheduled = if (allowBackgroundExecution) backend.schedule(workSpec) else true
        return ArmRetryOutcome.Armed(task, backgroundScheduled = scheduled)
    }

    fun executing(task: ArmedRetryTask): Boolean =
        synchronized(lock) {
            tasksById[task.taskId]?.let {
                it.status == ArmedRetryStatus.EXECUTING && it.idempotencyKey == task.idempotencyKey && it.scope == task.scope
            } == true
        }

    fun invalidate(
        task: ArmedRetryTask,
        reason: RetryInvalidationReason,
    ): Boolean {
        synchronized(lock) {
            val current = tasksById[task.taskId] ?: return false
            if (!current.isActive || current.idempotencyKey != task.idempotencyKey || current.scope != task.scope) return false
            invalidateLocked(task.taskId, reason, tombstone = true)
            persistAndPublishLocked()
        }
        backend.cancel(workName(task.taskId))
        return true
    }

    fun cancelByUser(taskId: String): Boolean {
        val cancelled =
            synchronized(lock) {
                val existing = tasksById[taskId] ?: return false
                if (!existing.isActive) return false
                tasksById[taskId] = existing.copy(status = ArmedRetryStatus.CANCELLED_BY_USER)
                persistAndPublishLocked()
                true
            }
        if (cancelled) backend.cancel(workName(taskId))
        return cancelled
    }

    /**
     * Explicit screen return / Activity resume handler.
     * NEVER auto-sends a request simply because the user navigated back to the screen.
     */
    fun onScreenReturned(
        context: RetryContextSnapshot,
        nowMs: Long = nowProvider(),
    ): List<ArmedRetryTask> {
        val cancelledIds = mutableListOf<String>()
        val result =
            synchronized(lock) {
                cancelledIds +=
                    validateArmedTasksAgainstContextLocked(
                        context = context,
                        nowMs = nowMs,
                        isProcessRestart = false,
                    )
                tasksById.values.toList()
            }
        cancelledIds.forEach { backend.cancel(workName(it)) }
        return result
    }

    /**
     * Called on cold start / process restart after reloading persisted tasks.
     * Enforces restart policy, overdue staleness cutoff, and account/auth/grant checks without
     * firing prematurely.
     */
    fun restoreAfterProcessRestart(
        context: RetryContextSnapshot,
        nowMs: Long = nowProvider(),
    ): List<ArmedRetryTask> {
        val cancelledIds = mutableListOf<String>()
        val toReschedule = mutableListOf<RetryAfterWorkSpec>()
        val result =
            synchronized(lock) {
                // Any task stranded in EXECUTING across process death may already have been sent;
                // fail closed with a tombstone so it never spins forever or replays.
                tasksById.values
                    .filter { it.status == ArmedRetryStatus.EXECUTING }
                    .forEach { stranded ->
                        invalidateLocked(
                            stranded.taskId,
                            RetryInvalidationReason.ALREADY_APPLIED_SIDE_EFFECTS,
                            tombstone = true,
                        )
                        cancelledIds += stranded.taskId
                    }
                cancelledIds +=
                    validateArmedTasksAgainstContextLocked(
                        context = context,
                        nowMs = nowMs,
                        isProcessRestart = true,
                    )
                if (cancelledIds.isNotEmpty()) persistAndPublishLocked()
                tasksById.values
                    .filter { it.status == ArmedRetryStatus.ARMED && it.allowBackgroundExecution }
                    .forEach { task ->
                        toReschedule +=
                            RetryAfterWorkSpec(
                                uniqueWorkName = workName(task.taskId),
                                taskId = task.taskId,
                                idempotencyKey = task.idempotencyKey,
                                initialDelayMs = (task.retryAtEpochMs - nowMs).coerceAtLeast(0L),
                                requiresNetwork = false,
                                persistedAcrossReboot = true,
                            )
                    }
                tasksById.values.toList()
            }
        cancelledIds.forEach { backend.cancel(workName(it)) }
        toReschedule.forEach { backend.schedule(it) }
        return result
    }

    fun onSessionSwitched(
        fromSessionId: String,
        toSessionId: String,
        serverOrigin: String? = null,
        accountId: String? = null,
        botProfile: String? = null,
    ): Int {
        if (fromSessionId == toSessionId) return 0
        if (policy.sessionSwitchPolicy != RetrySessionSwitchPolicy.INVALIDATE_ON_SWITCH) return 0
        val normOrigin = serverOrigin?.let(::normalizeOrigin)
        val cancelledIds = mutableListOf<String>()
        synchronized(lock) {
            tasksById.values
                .filter { task ->
                    task.isActive &&
                        task.scope.sessionId == fromSessionId &&
                        (normOrigin == null || task.scope.normalizedServerOrigin == normOrigin) &&
                        (accountId == null || task.scope.accountId == accountId) &&
                        (botProfile == null || task.scope.botProfile == botProfile)
                }.forEach { task ->
                    invalidateLocked(task.taskId, RetryInvalidationReason.SESSION_SWITCHED, tombstone = false)
                    cancelledIds += task.taskId
                }
            if (cancelledIds.isNotEmpty()) persistAndPublishLocked()
        }
        cancelledIds.forEach { backend.cancel(workName(it)) }
        return cancelledIds.size
    }

    fun onAccountOrServerSwitched(
        activeServerOrigin: String,
        activeAccountId: String,
    ): Int {
        val normActiveOrigin = normalizeOrigin(activeServerOrigin)
        val cancelledIds = mutableListOf<String>()
        synchronized(lock) {
            tasksById.values
                .filter { it.isActive }
                .forEach { task ->
                    val reason =
                        when {
                            task.scope.normalizedServerOrigin != normActiveOrigin ->
                                RetryInvalidationReason.SERVER_SWITCHED
                            task.scope.accountId != activeAccountId ->
                                RetryInvalidationReason.ACCOUNT_SWITCHED
                            else -> null
                        }
                    if (reason != null) {
                        invalidateLocked(task.taskId, reason, tombstone = true)
                        cancelledIds += task.taskId
                    }
                }
            if (cancelledIds.isNotEmpty()) persistAndPublishLocked()
        }
        cancelledIds.forEach { backend.cancel(workName(it)) }
        return cancelledIds.size
    }

    /**
     * Revocation immediately stops and invalidates matching active retries (both ARMED and
     * EXECUTING) AND tombstones their idempotency keys so restoring permissions NEVER revives or
     * replays them.
     */
    fun onRevoked(
        serverOrigin: String? = null,
        accountId: String? = null,
        botProfile: String? = null,
    ): Int {
        val normOrigin = serverOrigin?.let(::normalizeOrigin)
        val cancelledIds = mutableListOf<String>()
        synchronized(lock) {
            tasksById.values
                .filter { task ->
                    task.isActive &&
                        (normOrigin == null || task.scope.normalizedServerOrigin == normOrigin) &&
                        (accountId == null || task.scope.accountId == accountId) &&
                        (botProfile == null || task.scope.botProfile == botProfile)
                }.forEach { task ->
                    invalidateLocked(
                        task.taskId,
                        RetryInvalidationReason.PERMISSION_OR_GRANT_REVOKED,
                        tombstone = true,
                    )
                    cancelledIds += task.taskId
                }
            if (cancelledIds.isNotEmpty()) persistAndPublishLocked()
        }
        cancelledIds.forEach { backend.cancel(workName(it)) }
        return cancelledIds.size
    }

    fun onNewUserInput(
        serverOrigin: String,
        accountId: String,
        botProfile: String,
        sessionId: String,
    ): Int {
        val normOrigin = normalizeOrigin(serverOrigin)
        val cancelledIds = mutableListOf<String>()
        synchronized(lock) {
            tasksById.values
                .filter { task ->
                    task.isActive &&
                        task.scope.normalizedServerOrigin == normOrigin &&
                        task.scope.accountId == accountId &&
                        task.scope.botProfile == botProfile &&
                        task.scope.sessionId == sessionId
                }.forEach { task ->
                    invalidateLocked(
                        task.taskId,
                        RetryInvalidationReason.SUPERSEDED_BY_NEW_USER_INPUT,
                        tombstone = true,
                    )
                    cancelledIds += task.taskId
                }
            if (cancelledIds.isNotEmpty()) persistAndPublishLocked()
        }
        cancelledIds.forEach { backend.cancel(workName(it)) }
        return cancelledIds.size
    }

    fun markSideEffectsApplied(idempotencyKey: String): Int {
        val cancelledIds = mutableListOf<String>()
        synchronized(lock) {
            recordTombstoneLocked(idempotencyKey, RetryInvalidationReason.ALREADY_APPLIED_SIDE_EFFECTS)
            tasksById.values
                .filter { it.idempotencyKey == idempotencyKey && it.isActive }
                .forEach { task ->
                    invalidateLocked(
                        task.taskId,
                        RetryInvalidationReason.ALREADY_APPLIED_SIDE_EFFECTS,
                        tombstone = true,
                    )
                    cancelledIds += task.taskId
                }
            persistAndPublishLocked()
        }
        cancelledIds.forEach { backend.cancel(workName(it)) }
        return cancelledIds.size
    }

    /**
     * Attempts to execute a single armed retry once `nowMs >= retryAtEpochMs` after enforcing all
     * context, invalidation, side-effect, and at-most-once idempotency guards.
     */
    suspend fun triggerDueTask(
        taskId: String,
        context: RetryContextSnapshot,
        preflightGuard: RetryAfterPreflightGuard = RetryAfterPreflightGuard { false },
        executor: RetryAfterExecutor,
        nowMs: Long = nowProvider(),
    ): RetryExecutionOutcome {
        var cancelledWorkName: String? = null
        var earlyOutcome: RetryExecutionOutcome? = null
        val candidate: ArmedRetryTask? =
            synchronized(lock) {
                val existing = tasksById[taskId]
                if (existing == null || existing.status != ArmedRetryStatus.ARMED) {
                    earlyOutcome = RetryExecutionOutcome.SkippedAlreadyHandled(taskId)
                    null
                } else if (existing.idempotencyKey in terminalKeys) {
                    val reason =
                        terminalKeys[existing.idempotencyKey]
                            ?: RetryInvalidationReason.DUPLICATE_IDEMPOTENCY_KEY
                    val updated = invalidateLocked(taskId, reason, tombstone = true)
                    persistAndPublishLocked()
                    cancelledWorkName = workName(taskId)
                    earlyOutcome = RetryExecutionOutcome.Invalidated(updated, reason)
                    null
                } else {
                    val contextFailure =
                        checkContextViolation(existing, context, nowMs, isProcessRestart = false)
                    if (contextFailure != null) {
                        val tombstone = contextFailure != RetryInvalidationReason.SESSION_SWITCHED
                        val updated = invalidateLocked(taskId, contextFailure, tombstone = tombstone)
                        persistAndPublishLocked()
                        cancelledWorkName = workName(taskId)
                        earlyOutcome = RetryExecutionOutcome.Invalidated(updated, contextFailure)
                        null
                    } else if (nowMs < existing.retryAtEpochMs) {
                        earlyOutcome = RetryExecutionOutcome.NotDueYet(existing, existing.retryAtEpochMs - nowMs)
                        null
                    } else {
                        // Atomically transition ARMED -> EXECUTING to guarantee at-most-once dispatch.
                        val locked = existing.copy(status = ArmedRetryStatus.EXECUTING)
                        tasksById[taskId] = locked
                        persistAndPublishLocked()
                        locked
                    }
                }
            }
        cancelledWorkName?.let { backend.cancel(it) }
        earlyOutcome?.let { return it }
        requireNotNull(candidate)

        val alreadyApplied =
            try {
                preflightGuard.inspectSideEffectsApplied(candidate)
            } catch (cancelled: CancellationException) {
                synchronized(lock) {
                    if (tasksById[taskId]?.status == ArmedRetryStatus.EXECUTING) {
                        invalidateLocked(taskId, RetryInvalidationReason.POLICY_DISALLOWED, tombstone = true)
                        persistAndPublishLocked()
                    }
                }
                throw cancelled
            } catch (_: Exception) {
                // Fail closed when side-effect state cannot be verified!
                true
            }

        if (alreadyApplied) {
            val invalidated =
                synchronized(lock) {
                    val live = tasksById[taskId]
                    val updated =
                        if (live != null && live.isActive) {
                            invalidateLocked(
                                taskId,
                                RetryInvalidationReason.ALREADY_APPLIED_SIDE_EFFECTS,
                                tombstone = true,
                            )
                        } else {
                            recordTombstoneLocked(
                                candidate.idempotencyKey,
                                RetryInvalidationReason.ALREADY_APPLIED_SIDE_EFFECTS,
                            )
                            live ?: candidate.copy(
                                status = ArmedRetryStatus.INVALIDATED,
                                invalidationReason = RetryInvalidationReason.ALREADY_APPLIED_SIDE_EFFECTS,
                            )
                        }
                    persistAndPublishLocked()
                    updated
                }
            backend.cancel(workName(taskId))
            return RetryExecutionOutcome.Invalidated(
                invalidated,
                invalidated.invalidationReason ?: RetryInvalidationReason.ALREADY_APPLIED_SIDE_EFFECTS,
            )
        }

        // Re-verify right before dispatch: if revocation, cancel, account switch, or new user input
        // happened while preflightGuard was suspended, abort immediately and NEVER call executor!
        var preDispatchAbort: RetryExecutionOutcome? = null
        synchronized(lock) {
            val live = tasksById[taskId]
            when {
                live == null || live.status == ArmedRetryStatus.CANCELLED_BY_USER -> {
                    preDispatchAbort = RetryExecutionOutcome.SkippedAlreadyHandled(taskId)
                }
                live.status == ArmedRetryStatus.INVALIDATED -> {
                    preDispatchAbort =
                        RetryExecutionOutcome.Invalidated(
                            live,
                            live.invalidationReason ?: RetryInvalidationReason.POLICY_DISALLOWED,
                        )
                }
                live.status != ArmedRetryStatus.EXECUTING -> {
                    preDispatchAbort = RetryExecutionOutcome.SkippedAlreadyHandled(taskId)
                }
                live.idempotencyKey in terminalKeys -> {
                    val reason =
                        terminalKeys[live.idempotencyKey]
                            ?: RetryInvalidationReason.DUPLICATE_IDEMPOTENCY_KEY
                    val updated = invalidateLocked(taskId, reason, tombstone = true)
                    persistAndPublishLocked()
                    preDispatchAbort = RetryExecutionOutcome.Invalidated(updated, reason)
                }
                else -> {
                    // Claim idempotency key durably BEFORE executing the network write so crash/race
                    // can never replay the same submission twice.
                    recordTombstoneLocked(candidate.idempotencyKey, null)
                    if (!persistAndPublishLocked()) {
                        val reason = RetryInvalidationReason.POLICY_DISALLOWED
                        val invalid = invalidateLocked(taskId, reason, tombstone = true)
                        publishLocked()
                        preDispatchAbort = RetryExecutionOutcome.Invalidated(invalid, reason)
                    }
                }
            }
        }
        preDispatchAbort?.let { abort ->
            backend.cancel(workName(taskId))
            return abort
        }

        val result =
            try {
                executor.executeOnce(candidate)
            } catch (cancelled: CancellationException) {
                synchronized(lock) {
                    if (tasksById[taskId]?.status == ArmedRetryStatus.EXECUTING) {
                        tasksById[taskId] =
                            candidate.copy(
                                status = ArmedRetryStatus.FAILED_EXECUTION,
                                executedAtEpochMs = nowProvider(),
                                failureDetail = "重试过程已中断，请核对原任务状态",
                            )
                        persistAndPublishLocked()
                    }
                }
                backend.cancel(workName(taskId))
                throw cancelled
            } catch (error: Exception) {
                Result.failure(error)
            }

        backend.cancel(workName(taskId))

        return synchronized(lock) {
            val live = tasksById[taskId]
            if (live != null && live.status != ArmedRetryStatus.EXECUTING) {
                // Task was invalidated or cancelled concurrently while in-flight; keep that terminal state.
                return@synchronized when (live.status) {
                    ArmedRetryStatus.INVALIDATED ->
                        RetryExecutionOutcome.Invalidated(
                            live,
                            live.invalidationReason ?: RetryInvalidationReason.POLICY_DISALLOWED,
                        )
                    else -> RetryExecutionOutcome.SkippedAlreadyHandled(taskId)
                }
            }
            if (result.isSuccess) {
                val done =
                    candidate.copy(
                        status = ArmedRetryStatus.COMPLETED_ONCE,
                        executedAtEpochMs = nowProvider(),
                    )
                tasksById[taskId] = done
                persistAndPublishLocked()
                RetryExecutionOutcome.ExecutedOnce(done)
            } else {
                val detail =
                    ErrorRecoveryClassifier.sanitizeErrorDetail(result.exceptionOrNull()?.message)
                        ?: "自动重试未能完成"
                val failed =
                    candidate.copy(
                        status = ArmedRetryStatus.FAILED_EXECUTION,
                        executedAtEpochMs = nowProvider(),
                        failureDetail = detail,
                    )
                tasksById[taskId] = failed
                persistAndPublishLocked()
                RetryExecutionOutcome.Failed(failed, detail)
            }
        }
    }

    suspend fun triggerAllDue(
        context: RetryContextSnapshot,
        preflightGuard: RetryAfterPreflightGuard = RetryAfterPreflightGuard { false },
        executor: RetryAfterExecutor,
        nowMs: Long = nowProvider(),
    ): List<RetryExecutionOutcome> {
        val candidateIds =
            synchronized(lock) {
                tasksById.values
                    .filter { it.status == ArmedRetryStatus.ARMED && nowMs >= it.retryAtEpochMs }
                    .map { it.taskId }
            }
        return candidateIds.map { id ->
            triggerDueTask(id, context, preflightGuard, executor, nowMs)
        }
    }

    private fun validateArmedTasksAgainstContextLocked(
        context: RetryContextSnapshot,
        nowMs: Long,
        isProcessRestart: Boolean,
    ): List<String> {
        val cancelledIds = mutableListOf<String>()
        tasksById.values
            .filter { it.isActive }
            .forEach { task ->
                val reason = checkContextViolation(task, context, nowMs, isProcessRestart)
                if (reason != null) {
                    val tombstone =
                        reason != RetryInvalidationReason.SESSION_SWITCHED &&
                            reason != RetryInvalidationReason.PROCESS_RESTARTED
                    invalidateLocked(task.taskId, reason, tombstone = tombstone)
                    cancelledIds += task.taskId
                }
            }
        if (cancelledIds.isNotEmpty()) {
            persistAndPublishLocked()
        }
        return cancelledIds
    }

    private fun checkContextViolation(
        task: ArmedRetryTask,
        context: RetryContextSnapshot,
        nowMs: Long,
        isProcessRestart: Boolean,
    ): RetryInvalidationReason? {
        if (isProcessRestart && policy.restartPolicy == RetryRestartPolicy.INVALIDATE_ON_RESTART) {
            return RetryInvalidationReason.PROCESS_RESTARTED
        }
        if (context.revoked || context.currentGrantRevision != task.scope.grantRevision) {
            return RetryInvalidationReason.PERMISSION_OR_GRANT_REVOKED
        }
        if (normalizeOrigin(context.activeServerOrigin) != task.scope.normalizedServerOrigin) {
            return RetryInvalidationReason.SERVER_SWITCHED
        }
        if (context.activeAccountId != task.scope.accountId) {
            return RetryInvalidationReason.ACCOUNT_SWITCHED
        }
        if (context.currentAuthEpoch != task.scope.authEpoch) {
            return RetryInvalidationReason.AUTH_CHANGED
        }
        if (task.scope.sessionId in context.deletedOrArchivedSessionIds) {
            return RetryInvalidationReason.SESSION_DELETED_OR_ARCHIVED
        }
        if (task.idempotencyKey in context.appliedIdempotencyKeys) {
            return RetryInvalidationReason.ALREADY_APPLIED_SIDE_EFFECTS
        }
        // A background worker resolves the original task first. The visible account or chat
        // must never stand in for a missing target or a different execution generation.
        if (context.activeBotProfile != task.scope.botProfile || context.activeSessionId != task.scope.sessionId) {
            return RetryInvalidationReason.SESSION_SWITCHED
        }
        if ((context.sessionTurnEpochs[task.scope.sessionId] ?: 0L) != task.scope.sessionTurnEpoch) {
            return RetryInvalidationReason.SUPERSEDED_BY_NEW_USER_INPUT
        }
        if (nowMs > task.retryAtEpochMs + policy.maxOverdueWindowMs) {
            return RetryInvalidationReason.EXPIRED_AFTER_RESTART
        }
        return null
    }

    private fun invalidateLocked(
        taskId: String,
        reason: RetryInvalidationReason,
        tombstone: Boolean,
    ): ArmedRetryTask {
        val current = requireNotNull(tasksById[taskId])
        val updated =
            current.copy(
                status = ArmedRetryStatus.INVALIDATED,
                invalidationReason = reason,
            )
        tasksById[taskId] = updated
        if (tombstone) {
            recordTombstoneLocked(current.idempotencyKey, reason)
        }
        return updated
    }

    private fun recordTombstoneLocked(
        idempotencyKey: String,
        reason: RetryInvalidationReason?,
    ) {
        terminalKeys.remove(idempotencyKey)
        terminalKeys[idempotencyKey] = reason
        while (terminalKeys.size > MAX_IN_MEMORY_TOMBSTONES) {
            val oldest = terminalKeys.entries.firstOrNull()?.key ?: break
            terminalKeys.remove(oldest)
        }
    }

    private fun persistAndPublishLocked(): Boolean {
        val saved =
            try {
                store.save(
                    RetryAfterPersistedState(
                        tasks = tasksById.values.toList(),
                        terminalIdempotencyKeys = terminalKeys.toMap(),
                    ),
                )
                true
            } catch (_: Exception) {
                false
            }
        publishLocked()
        return saved
    }

    private fun publishLocked() {
        _tasks.value = tasksById.values.toList()
    }

    companion object {
        private const val MAX_IN_MEMORY_TOMBSTONES = 200

        internal fun normalizeOrigin(origin: String): String = origin.trim().trimEnd('/')

        internal fun workName(taskId: String): String = "hermes-retry-after:$taskId"

        internal fun sha256Base64Url(text: String): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(text.encodeToByteArray())
            return Base64.getUrlEncoder().withoutPadding().encodeToString(digest)
        }

        internal fun computeIdempotencyKey(
            scope: RetryExecutionScope,
            turnOrRequestId: String,
            payloadDigest: String,
        ): String {
            val raw =
                listOf(
                    "v1",
                    scope.normalizedServerOrigin,
                    scope.accountId.trim(),
                    scope.botProfile.trim(),
                    scope.sessionId.trim(),
                    scope.sessionTurnEpoch.toString(),
                    turnOrRequestId.trim(),
                    payloadDigest,
                ).joinToString("\u0000")
            return "retry-${sha256Base64Url(raw)}"
        }
    }
}

/**
 * Runtime bridge registered by app startup/wiring so [RetryAfterCoroutineWorker] can execute
 * persisted due retries safely in the background with live context/auth/side-effect checks.
 */
internal object RetryAfterBackgroundRuntime {
    private val delegates = java.util.concurrent.ConcurrentHashMap<String, suspend () -> Boolean>()

    fun register(
        task: ArmedRetryTask,
        wake: suspend () -> Boolean,
    ): () -> Unit {
        val key = taskKey(task.taskId, task.idempotencyKey)
        delegates[key] = wake
        return { delegates.remove(key, wake) }
    }

    suspend fun wake(
        taskId: String,
        idempotencyKey: String,
    ): Boolean {
        if (taskId.isBlank() || idempotencyKey.isBlank()) return false
        return delegates[taskKey(taskId, idempotencyKey)]?.invoke() == true
    }
}

/**
 * WorkManager worker wakeup endpoint for persisted Section H "Retry once after recovery" tasks.
 * Never returns [Result.retry] so WorkManager cannot turn a single user-armed retry into an
 * uncontrolled loop; always delegates through [RetryAfterScheduler] preflight & idempotency guards.
 */
class RetryAfterCoroutineWorker(
    appContext: Context,
    workerParams: WorkerParameters,
) : CoroutineWorker(appContext, workerParams) {
    override suspend fun doWork(): Result {
        val taskId = inputData.getString(RetryAfterWorkSpec.KEY_TASK_ID)?.trim().orEmpty()
        val key = inputData.getString(RetryAfterWorkSpec.KEY_IDEMPOTENCY_KEY).orEmpty()
        return try {
            if (RetryAfterBackgroundRuntime.wake(taskId, key)) Result.success() else Result.failure()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Fail closed; single-shot armed retry must never auto-loop.
            Result.failure()
        }
    }
}
