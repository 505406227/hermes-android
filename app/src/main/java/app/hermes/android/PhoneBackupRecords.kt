package app.hermes.android

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.mutableIntStateOf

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

    fun unresolved(owner: String): String? = synchronized(active) {
        val hash = phoneTextDigest(owner)
        prefs.all.entries.firstOrNull { (id, value) -> value == hash && id !in active }?.key
    }

    // Attach the reason to the existing recovery prompt if a backup or scratch
    // file remains. No document name, path or URI is persisted.
    fun noteNameIssue(
        owner: String,
        key: String,
        issue: PhoneNameIssue,
    ) {
        synchronized(active) {
            val hash = phoneTextDigest(owner)
            val id = listOf(key, "stage:$key").firstOrNull { prefs.getString(it, null) == hash } ?: "rename:$key"
            prefs.edit().putString(id, hash).putString("reason:$id", issue.name).apply()
            changes.intValue++
        }
    }

    fun nameIssue(id: String): PhoneNameIssue? {
        val reason = prefs.getString("reason:$id", null)
        return PhoneNameIssue.entries.firstOrNull { it.name == reason }
    }

    fun dismiss(id: String) = synchronized(active) {
        if (id !in active) {
            prefs.edit().remove(id).remove("reason:$id").apply()
            changes.intValue++
        }
    }

    private companion object {
        val active = mutableSetOf<String>()
        val changes = mutableIntStateOf(0)
    }
}
