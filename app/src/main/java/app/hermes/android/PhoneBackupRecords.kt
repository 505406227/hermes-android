package app.hermes.android

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.mutableIntStateOf

internal data class PhoneSaveReview(
    val key: String,
    val ids: Set<String>,
    val issue: PhoneNameIssue?,
) {
    val scratch get() = "stage:$key" in ids
    val backup get() = key in ids
}

/** Reconstruct one interruption from the durable records, including records
 * written by earlier versions. A backup and its scratch file need one review. */
internal fun phoneSaveReview(
    records: Map<String, *>,
    owner: String,
    active: Set<String> = emptySet(),
): PhoneSaveReview? {
    val hash = phoneTextDigest(owner)
    val pending = records.filter { (id, value) -> !id.startsWith("reason:") && value == hash }.keys
    for (id in pending) {
        val key = id.removePrefix("stage:").removePrefix("rename:")
        val ids = setOf(key, "stage:$key", "rename:$key").intersect(pending)
        if (ids.isEmpty() || ids.any(active::contains)) continue
        val issue =
            when {
                "rename:$key" in ids || ids.any { records["reason:$it"] == PhoneNameIssue.Unconfirmed.name } -> PhoneNameIssue.Unconfirmed
                ids.any { records["reason:$it"] == PhoneNameIssue.Occupied.name } -> PhoneNameIssue.Occupied
                else -> null
            }
        return PhoneSaveReview(key, ids, issue)
    }
    return null
}

/** The provider owns both documents. If Android kills us between renames,
 * remember only the random suffix, never a URI, file name, command or file bytes.
 */
internal class PhoneBackupRecords(
    private val prefs: SharedPreferences,
) {
    constructor(context: Context) : this(context.getSharedPreferences("phone_file_backups", Context.MODE_PRIVATE))

    val revision: Int get() = changes.intValue

    fun begin(owner: String, id: String) = synchronized(active) {
        check(prefs.edit().putString(id, phoneTextDigest(owner)).commit())
        active.add(id)
    }

    fun finish(id: String, removed: Boolean) = synchronized(active) {
        if (removed) prefs.edit().remove(id).apply()
        active.remove(id)
        if (!removed) changes.intValue++
    }

    fun unresolved(owner: String): String? = pending(owner)?.ids?.firstOrNull()

    fun pending(owner: String): PhoneSaveReview? =
        synchronized(active) {
            phoneSaveReview(prefs.all, owner, active)
        }

    // The provider can rename successfully without returning. Record that
    // possibility BEFORE the final identity, directory and grant checks. The
    // checks are repeated after the disk write, including on a quick unlock.
    fun prepareInstallation(
        owner: String,
        key: String,
    ) = synchronized(active) {
        val stage = "stage:$key"
        check(stage in active && prefs.getString(stage, null) == phoneTextDigest(owner))
        check(prefs.edit().putString("reason:$stage", PhoneNameIssue.Unconfirmed.name).commit())
    }

    // If this edit is lost the earlier review still covers the target, a
    // numbered copy and both random names. No recovery ever reissues a write.
    fun finishStage(
        owner: String,
        key: String,
        removed: Boolean,
        installation: PhoneRenameAttempt,
        issue: PhoneNameIssue?,
    ) {
        synchronized(active) {
            val stage = "stage:$key"
            val hash = phoneTextDigest(owner)
            val reason = if (installation.unconfirmed) PhoneNameIssue.Unconfirmed else issue
            val id =
                when {
                    reason == null -> null
                    prefs.getString(key, null) == hash -> key
                    !removed -> stage
                    installation.unconfirmed -> "rename:$key"
                    else -> null
                }
            val edit = prefs.edit().remove("reason:$stage")
            if (removed) edit.remove(stage)
            if (id != null && reason != null) edit.putString(id, hash).putString("reason:$id", reason.name)
            // Never replace the provider's failure with a journal error.
            val persisted = runCatching { edit.commit() }.getOrDefault(false)
            active.remove(stage)
            if (!persisted || !removed || id != null) changes.intValue++
        }
    }

    fun dismiss(
        owner: String,
        review: PhoneSaveReview,
    ) = synchronized(active) {
        if (pending(owner) == review) {
            val edit = prefs.edit()
            review.ids.forEach { edit.remove(it).remove("reason:$it") }
            edit.apply()
            changes.intValue++
        }
    }

    private companion object {
        val active = mutableSetOf<String>()
        val changes = mutableIntStateOf(0)
    }
}
