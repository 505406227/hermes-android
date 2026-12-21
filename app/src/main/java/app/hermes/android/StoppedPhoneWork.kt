package app.hermes.android

import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

internal const val STOPPED_PHONE_WORK = "stopped_phone_executions"

/** A stop revokes only one authenticated execution, including on sockets that
 * have not attached yet. Never persist a command, server name, session or text. */
internal class StoppedPhoneWork(
    private val storage: (() -> SharedPreferences?)? = null,
) {
    private val stopped = ConcurrentHashMap.newKeySet<String>()
    private val durable = ConcurrentHashMap.newKeySet<String>()

    private fun key(
        identity: String?,
        target: RunningTarget,
    ): String {
        val run = target.admission
        return phoneTextDigest(
            JSONArray(listOf(identity.orEmpty(), target.profile, target.sessionId, target.epoch, run.id, run.generation)).toString(),
        )
    }

    fun block(
        identity: String?,
        target: RunningTarget,
    ): Boolean = store(key(identity, target))

    private fun submissionKey(
        identity: String?,
        record: StopRecord,
    ): String = phoneTextDigest(JSONArray(listOf("submission", identity.orEmpty(), record.key())).toString())

    fun block(
        identity: String?,
        record: StopRecord,
    ): Boolean {
        record.phoneTarget()?.let { return block(identity, it) }
        if (!record.canRevokePhone()) return false
        return store(submissionKey(identity, record))
    }

    private fun store(id: String): Boolean {
        stopped.add(id)
        if (id in durable) return true
        val write = storage ?: return true
        // Mark in memory before any disk work. A failed commit must never
        // roll back the running process's stop or count as a durable record.
        val saved = runCatching { write()?.edit()?.putBoolean(id, true)?.commit() == true }.getOrDefault(false)
        if (saved) durable.add(id)
        return saved
    }

    fun blocks(
        identity: String?,
        target: RunningTarget,
    ): Boolean = contains(key(identity, target))

    private fun contains(id: String): Boolean {
        if (id in stopped) return true
        val read = storage ?: return false
        // The check runs before accepting a device frame, not after the
        // asynchronous prompt receipt or UI reattachment. Fail closed if the
        // marker store cannot be read.
        val blocked = runCatching { read()?.getBoolean(id, false) }.getOrNull() ?: return true
        if (blocked) stopped.add(id)
        return blocked || id in stopped
    }

    /** Only an authenticated, unambiguous pending row can bind a lost submit
     * receipt. This never authorizes a server interrupt or mutates the notice. */
    fun bind(
        identity: String?,
        target: RunningTarget,
        submission: String?,
    ): Boolean {
        if (submission.isNullOrBlank()) return false
        val record = StopRecord(target.profile, target.sessionId, target.epoch, "", null, submission)
        val stoppedInput =
            listOf(
                record,
                record.copy(admission = target.admission.id),
                record.copy(generation = target.admission.generation),
            ).any { contains(submissionKey(identity, it)) }
        if (stoppedInput) block(identity, target)
        return stoppedInput
    }
}

internal fun JSONObject.activePhoneSubmission(target: RunningTarget): String? {
    if (!matchesActionOwner(target.profile, target.sessionId) ||
        has("replay_epoch") &&
        opt("replay_epoch") != target.epoch ||
        activeAdmission(target.sessionId) != target.admission
    ) {
        return null
    }
    val pending = optJSONArray("pending") ?: return null
    val rows = (0 until pending.length()).mapNotNull { pending.optJSONObject(it) }
    val row = rows.singleOrNull { it.nativeAdmission() == target.admission } ?: return null
    val input = (row.opt("input_id") as? String)?.takeIf(String::isNotBlank) ?: return null
    val ref = row.optJSONObject("ref") ?: return null
    // Authority profile_id may be an absolute server home. Compare that
    // opaque value only against the authenticated snapshot, never a Bot
    // label, and never copy the home into the checkpoint.
    val info = optJSONObject("info")
    val owner = ref.opt("profile_id") as? String
    if (info?.has("profile_name") == true && info.opt("profile_name") != target.profile) return null
    if (owner != null && info?.has("profile_id") == true && info.opt("profile_id") != owner) return null
    if (owner != null && nativeProfileName.matches(owner) && owner != target.profile) return null
    return input.takeIf {
        row.matchesActionOwner(target.profile, target.sessionId) &&
            ref.opt("session_id") == target.sessionId &&
            (!ref.has("profile_id") || !owner.isNullOrBlank()) &&
            (!row.has("replay_epoch") || row.opt("replay_epoch") == target.epoch) &&
            row.matchesExpectedSubmissionId("submission_id", input) &&
            ref.matchesExpectedSubmissionId("input_id", input) &&
            rows.count { it.opt("input_id") == input } == 1
    }
}
