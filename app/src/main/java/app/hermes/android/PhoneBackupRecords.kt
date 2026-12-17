package app.hermes.android

import android.content.Context
import androidx.compose.runtime.mutableIntStateOf

/** The provider owns both documents. If Android kills us between renames,
 * remember only the random suffix, never a URI, file name, command or file bytes.
 */
internal class PhoneBackupRecords(context: Context) {
    private val prefs = context.getSharedPreferences("phone_file_backups", Context.MODE_PRIVATE)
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

    fun dismiss(id: String) = synchronized(active) {
        if (id !in active) {
            prefs.edit().remove(id).apply()
            changes.intValue++
        }
    }

    private companion object {
        val active = mutableSetOf<String>()
        val changes = mutableIntStateOf(0)
    }
}
