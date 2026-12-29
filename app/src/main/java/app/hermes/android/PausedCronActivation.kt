package app.hermes.android

import android.content.SharedPreferences
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.util.UUID

internal interface PausedCronConnection {
    suspend fun profiles(): JSONObject

    suspend fun jobs(): JSONObject

    suspend fun resume(beforeSend: () -> Unit): JSONObject
}

internal fun interface PausedCronGateway {
    suspend fun use(
        profile: String,
        resumeId: String?,
        block: suspend (PausedCronConnection) -> Unit,
    )
}

internal class CronActivationProblem(
    message: String,
    maybeAccepted: Boolean = false,
    val retryCheck: Boolean = false,
) : ApiException(message, maybeAccepted = maybeAccepted)

private fun changed(): Nothing = throw CronActivationProblem("原计划、执行 Bot 或服务器已变化，请刷新后核对。")

private fun unavailable(): Nothing = throw CronActivationProblem("服务未提供按 Bot 核对并启用的能力，请在管理端核对。")

private fun uncertain(): Nothing = throw CronActivationProblem("已尝试启用，暂时无法核实结果。请先刷新或在管理端核对，手机不会再提交。", maybeAccepted = true)

/** Opaque proof of the original, user-authored plan. Do not store the task
 * text, account, server address or its delivery destination a second time. */
internal class CronActivationTicket(
    val profile: String,
    val jobId: String,
    val install: String,
    val draft: UUID,
    val fingerprint: String,
    private val revision: UUID? = null,
) {
    val key = "paused:" + phoneTextDigest("$profile\u0000$jobId")
    private val proof = "$install:$draft:$fingerprint"
    val value = if (revision == null) proof else "$proof:$revision"

    fun freshReview() = "$proof:${UUID.randomUUID()}"

    fun matches(task: ScheduledTask): Boolean {
        val receipt = task.pausedDraft ?: return false
        return task.profile == profile &&
            task.id == jobId &&
            receipt.id == draft &&
            (receipt.install == null || receipt.install == install) &&
            task.activationFingerprint() == fingerprint
    }

    override fun toString() = "CronActivationTicket(redacted)"
}

private fun normalizedFailureDeliver(raw: String?): String? =
    normalizeCronDeliverSelection(raw)?.let { if (isExplicitLocalCronDeliver(it)) CRON_DELIVER_LOCAL else it }

private fun ScheduledTask.activationFingerprint(): String? {
    val receipt = pausedDraft ?: return null
    val normalizedFailure = normalizedFailureDeliver(failureDeliver)
    if (!receipt.plain ||
        taskInstant(receipt.created) == null ||
        schedule.preserveOriginal ||
        reasoningEffort != null ||
        (normalizedFailure != null && normalizedFailure != CRON_DELIVER_LOCAL)
    ) {
        return null
    }
    val fields =
        listOf(
            profile,
            id,
            receipt.id.toString(),
            receipt.digest,
            receipt.created,
            name,
            prompt,
            schedule.kind,
            schedule.value,
            schedule.display,
            timezone,
            model,
            provider,
            repeat,
            catchUp,
            graceMinutes,
            deliver,
            normalizedFailure,
        )
    return phoneTextDigest(JSONArray(fields).toString())
}

internal class CronActivationReview(
    val client: ScheduledTaskClient,
    val ticket: CronActivationTicket,
    val task: ScheduledTask,
    val schedulerRunning: Boolean? = null,
) {
    fun forDisplay(
        source: ScheduledTaskClient,
        displayed: ScheduledTask,
    ): Boolean =
        source === client &&
            displayed.profile == task.profile &&
            displayed.id == task.id &&
            displayed.name == task.name &&
            displayed.prompt == task.prompt &&
            displayed.schedule == task.schedule &&
            displayed.timezone == task.timezone &&
            displayed.model == task.model &&
            displayed.provider == task.provider &&
            displayed.repeat == task.repeat &&
            displayed.catchUp == task.catchUp &&
            displayed.graceMinutes == task.graceMinutes &&
            displayed.deliver == task.deliver &&
            normalizedFailureDeliver(displayed.failureDeliver) == normalizedFailureDeliver(task.failureDeliver) &&
            displayed.paused &&
            !displayed.enabled &&
            !displayed.isRunning
}

/** Account-scoped. The only installer is a verified paused creation or its
 * explicit draft recovery. Reading another device's list cannot mint a ticket. */
internal class PausedCronActivation(
    private val prefs: SharedPreferences,
    private val gateway: PausedCronGateway,
) {
    suspend fun remember(
        target: PausedCronTarget,
        task: ScheduledTask,
    ) {
        val receipt = task.pausedDraft ?: return
        val fingerprint = task.activationFingerprint() ?: return
        if (!receipt.pristine || !receipt.unchanged || target.draftId != receipt.id || task.profile != target.profile) return
        val ticket = CronActivationTicket(target.profile, task.id, target.installId, receipt.id, fingerprint)
        withContext(Dispatchers.IO) {
            synchronized(prefs) {
                val previous = prefs.getString(ticket.key, null)
                // Recovery or a second delivery of the creation response cannot
                // revive spent approval or replace a previous installation.
                if (previous == null && !prefs.commitOrRestore(mapOf(ticket.key to ticket.value))) {
                    throw CronActivationProblem("已保存暂停任务，但未能保留启用凭据，请先核对原计划。", maybeAccepted = true)
                }
            }
        }
    }

    /** Validates the local paused-draft ticket strictly before issuing a local-only failure_deliver edit. */
    fun requireMatchingTicket(
        client: ScheduledTaskClient,
        before: ScheduledTask,
    ): CronActivationTicket {
        if (before.profile != client.profile || !jobIdPattern.matches(before.id)) changed()
        val oldTicket = ticket(client.profile, before.id)
        if (!oldTicket.matches(before)) changed()
        return oldTicket
    }

    /** Re-seals a paused-draft ticket strictly after verified readback of a local-only failure_deliver edit. */
    suspend fun updateSafePausedEdit(
        client: ScheduledTaskClient,
        before: ScheduledTask,
        after: ScheduledTask,
        expectedTicket: CronActivationTicket? = null,
    ) {
        fun postWriteChanged(): Nothing = throw CronActivationProblem("编辑已提交，但未能核实暂停任务凭据，请刷新核对。", maybeAccepted = true)

        if (before.profile != client.profile || after.profile != client.profile || before.id != after.id) postWriteChanged()
        val oldTicket =
            try {
                expectedTicket ?: ticket(client.profile, before.id)
            } catch (_: CronActivationProblem) {
                postWriteChanged()
            }
        if (oldTicket.profile != before.profile || oldTicket.jobId != before.id || !oldTicket.matches(before)) postWriteChanged()
        val beforeReceipt = before.pausedDraft ?: postWriteChanged()
        val afterReceipt = after.pausedDraft ?: postWriteChanged()
        val afterFailure = normalizedFailureDeliver(after.failureDeliver)
        if (!afterReceipt.pristine ||
            !afterReceipt.unchanged ||
            !afterReceipt.plain ||
            (afterFailure != null && afterFailure != CRON_DELIVER_LOCAL) ||
            afterReceipt.id != beforeReceipt.id ||
            afterReceipt.digest != beforeReceipt.digest ||
            afterReceipt.created != beforeReceipt.created ||
            afterReceipt.install != beforeReceipt.install ||
            after.name != before.name ||
            after.prompt != before.prompt ||
            after.schedule != before.schedule ||
            after.timezone != before.timezone ||
            after.model != before.model ||
            after.provider != before.provider ||
            after.repeat != before.repeat ||
            after.catchUp != before.catchUp ||
            after.graceMinutes != before.graceMinutes ||
            after.deliver != before.deliver
        ) {
            postWriteChanged()
        }
        val newFingerprint = after.activationFingerprint() ?: postWriteChanged()
        val nextTicket =
            CronActivationTicket(
                oldTicket.profile,
                oldTicket.jobId,
                oldTicket.install,
                oldTicket.draft,
                newFingerprint,
                UUID.randomUUID(),
            )
        withContext(Dispatchers.IO) {
            synchronized(prefs) {
                if (prefs.getString(oldTicket.key, null) != oldTicket.value) postWriteChanged()
                if (!prefs.commitOrRestore(mapOf(nextTicket.key to nextTicket.value))) {
                    throw CronActivationProblem("未能更新暂停任务的启用凭据，请先核对原计划。", maybeAccepted = true)
                }
            }
        }
    }

    private fun ticket(
        profile: String,
        id: String,
    ): CronActivationTicket {
        val key = "paused:" + phoneTextDigest("$profile\u0000$id")
        val raw = prefs.getString(key, null) ?: throw CronActivationProblem("没有本机保存的暂停凭据，请在原管理端启用。")
        if (raw == "sent" || raw.startsWith("sent:")) uncertain()
        val parts = raw.split(':')
        if (parts.size !in 3..4 || !validCronInstall.matches(parts[0])) changed()
        val draft = runCatching { UUID.fromString(parts[1]) }.getOrNull() ?: changed()
        val revision = parts.getOrNull(3)?.let { runCatching { UUID.fromString(it) }.getOrNull() ?: changed() }
        val ticket = CronActivationTicket(profile, id, parts[0], draft, parts[2], revision)
        if (ticket.value != raw) changed()
        return ticket
    }

    private suspend fun resumeOnce(
        ticket: CronActivationTicket,
        connection: PausedCronConnection,
        beforeSend: () -> Unit,
    ): JSONObject {
        val marker = "sent:${UUID.randomUUID()}"
        var reserved = false
        var entered = false
        try {
            withContext(Dispatchers.IO) {
                synchronized(prefs) {
                    if (prefs.getString(ticket.key, null) != ticket.value) uncertain()
                    if (!prefs.commitOrRestore(mapOf(ticket.key to marker))) throw CronActivationProblem("未能保存启用记录，本次未提交。")
                    reserved = true
                }
            }
            val response =
                connection.resume {
                    if (entered) uncertain()
                    entered = true
                    beforeSend()
                }
            check(entered)
            return response
        } catch (failure: Exception) {
            if (!reserved || entered) throw failure
            // The socket never entered its send callback. Restore this
            // caller's proof only, invalidating all old review dialogs. A
            // process death or any error after entering remains non-replayable.
            val restored =
                withContext(NonCancellable + Dispatchers.IO) {
                    synchronized(prefs) {
                        prefs.getString(ticket.key, null) == marker &&
                            prefs.commitOrRestore(mapOf(ticket.key to ticket.freshReview()))
                    }
                }
            if (failure is CancellationException) throw failure
            if (!restored) throw CronActivationProblem("本次启用未发出，凭据已变化或无法恢复，请在管理端核对。")
            throw CronActivationProblem("连接中断，本次启用未发出。请重新核对后再确认。", retryCheck = true)
        }
    }

    suspend fun check(
        client: ScheduledTaskClient,
        displayed: ScheduledTask,
        confirmed: CronActivationReview?,
        read: suspend (CronActivationTicket) -> ScheduledTask,
        guard: () -> Unit,
        onReview: (CronActivationReview) -> Unit = {},
    ): ScheduledTask {
        guard()
        if (displayed.profile != client.profile || !jobIdPattern.matches(displayed.id) || !displayed.paused || displayed.enabled) changed()
        val ticket = ticket(client.profile, displayed.id)
        if (confirmed != null && (confirmed.ticket.value != ticket.value || !confirmed.forDisplay(client, displayed))) changed()

        fun checkPlan(task: ScheduledTask) {
            val receipt = task.pausedDraft ?: changed()
            if (!ticket.matches(task) ||
                !receipt.pristine ||
                !receipt.unchanged ||
                !CronActivationReview(client, ticket, task).forDisplay(client, displayed)
            ) {
                changed()
            }
            if (task.schedule.kind == "once" && taskInstant(task.schedule.value)?.isAfter(Instant.now()) != true) {
                throw CronActivationProblem("单次计划的时间已过，请重新安排。")
            }
        }
        var attempted = false
        try {
            val task = confirmed?.task ?: read(ticket)
            checkPlan(task)
            var result: ScheduledTask? = null
            gateway.use(client.profile, task.id.takeIf { confirmed != null }) { connection ->
                guard()
                ticket.verifyProfiles(connection.profiles())
                guard()
                val jobs = connection.jobs()
                ticket.verifyJobs(jobs, task, active = false)
                guard()
                if (confirmed == null) {
                    onReview(CronActivationReview(client, ticket, task, jobs.opt("gateway_running") as? Boolean))
                    result = task
                } else {
                    // cron.manage lists only 100 code points of the prompt.
                    // Keep the installation-bracketed full HTTP read as the
                    // last remote precondition, after opening this gateway.
                    checkPlan(read(ticket))
                    guard()
                    val response =
                        resumeOnce(ticket, connection) {
                            attempted = true
                            guard()
                        }
                    if (!attempted || !response.validSuccess()) uncertain()
                    ticket.verifyJob(response.optJSONObject("job") ?: uncertain(), task, active = true)
                    guard()
                    ticket.verifyJobs(connection.jobs(), task, active = true)
                    guard()
                    ticket.verifyProfiles(connection.profiles())
                    guard()
                    val enabled = read(ticket)
                    if (!ticket.matches(enabled) || !enabled.enabled || enabled.state != "scheduled" || taskInstant(enabled.next) == null) {
                        uncertain()
                    }
                    result = enabled
                }
            }
            guard()
            return result ?: changed()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            if (attempted) uncertain()
            when (error) {
                is ApiException -> throw error
                is NativeGatewayRpcException ->
                    when (error.code) {
                        -32601 -> unavailable()
                        4001, 4003, 4064 -> throw CronActivationProblem("原 Bot 或启用权限不可用。")
                        else -> throw CronActivationProblem("暂时无法核对网关，请重新检查。", retryCheck = true)
                    }
                else -> throw CronActivationProblem("暂时无法核对原计划，请刷新。", retryCheck = true)
            }
        }
    }

    suspend fun review(
        client: ScheduledTaskClient,
        displayed: ScheduledTask,
        read: suspend (CronActivationTicket) -> ScheduledTask,
        guard: () -> Unit,
    ): CronActivationReview {
        var reviewed: CronActivationReview? = null
        val task = check(client, displayed, null, read, guard) { reviewed = it }
        return reviewed?.takeIf { it.ticket.value == ticket(client.profile, task.id).value && it.ticket.matches(task) } ?: changed()
    }
}

private fun JSONObject.validSuccess(): Boolean = opt("success") == true && !has("error") && opt("ok") != false

private fun CronActivationTicket.verifyProfiles(response: JSONObject) {
    if (!response.has("install_id")) unavailable()
    if (response.opt("install_id") != install || response.has("error") || response.opt("success") == false) changed()
    val rows = response.optJSONArray("profiles") ?: changed()
    if ((0 until rows.length()).count { rows.optJSONObject(it)?.opt("name") == profile } != 1) changed()
}

private fun CronActivationTicket.verifyJobs(
    response: JSONObject,
    task: ScheduledTask,
    active: Boolean,
) {
    if (!response.has("scoped")) unavailable()
    if (!response.validSuccess() || response.opt("scoped") != profile) changed()
    val rows = response.optJSONArray("jobs") ?: changed()
    if (response.nativeInteger("count") != rows.length().toLong()) changed()
    var found = false
    for (i in 0 until rows.length()) {
        val row = rows.optJSONObject(i) ?: changed()
        if (row.opt("job_id") == jobId) {
            if (found) changed()
            verifyJob(row, task, active)
            found = true
        } else if (row.nativeText("name").equals(jobId, ignoreCase = true)) {
            // The native tool falls back to a case-insensitive name if an id
            // disappears. Never arm a second candidate by that fallback.
            changed()
        }
    }
    if (!found) changed()
}

private fun CronActivationTicket.verifyJob(
    row: JSONObject,
    task: ScheduledTask,
    active: Boolean,
) {
    val prompt = task.prompt
    val preview =
        if (prompt.codePointCount(0, prompt.length) <=
            100
        ) {
            prompt
        } else {
            prompt.substring(0, prompt.offsetByCodePoints(0, 100)) + "..."
        }
    val repeat =
        when (task.repeat) {
            null -> "forever"
            1 -> "once"
            else -> "${task.repeat} times"
        }
    if (row.opt("job_id") != jobId ||
        row.opt("name") != task.name ||
        row.opt("prompt_preview") != preview ||
        row.opt("schedule") != task.schedule.display ||
        row.opt("deliver") != task.deliver ||
        row.opt("repeat") != repeat ||
        row.nativeText("timezone") != task.timezone.orEmpty() ||
        row.nativeText("model") != task.model.orEmpty() ||
        row.nativeText("provider") != task.provider.orEmpty() ||
        row.has("profile") &&
        row.opt("profile") != profile ||
        row.has("install_id") &&
        row.opt("install_id") != install ||
        row.has("error") ||
        row.opt("enabled") != active ||
        !row.has("next_run_at") ||
        !row.isNull("last_run_at") ||
        !row.isPlainCronPlan()
    ) {
        changed()
    }
    val expectedFailure = normalizedFailureDeliver(task.failureDeliver)
    val actualFailure =
        if (!row.has("failure_deliver") || row.isNull("failure_deliver")) {
            null
        } else {
            val rawFailure = row.opt("failure_deliver") as? String ?: changed()
            normalizedFailureDeliver(rawFailure)
        }
    if (actualFailure != expectedFailure) changed()
    if (active) {
        if (row.opt("state") != "scheduled" || taskInstant(row.nativeText("next_run_at")) == null) changed()
    } else if (row.opt("state") != "paused" || !row.isNull("next_run_at") || row.opt("paused_at") != task.pausedDraft?.created) {
        changed()
    }
}
