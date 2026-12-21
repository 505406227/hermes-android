package app.hermes.android

import android.content.SharedPreferences
import java.util.UUID

internal const val SELECTED_SAVES = "delivery_selected_saves"

/** Remember one unresolved action per authorized source, never its URI,
 * filename, payload, credentials or raw account/session identifiers. */
internal class DocumentSaveJournal(
    private val prefs: SharedPreferences,
    owner: String,
) {
    val key = phoneTextDigest("selected-document\u0000$owner")

    fun pending(): String? =
        synchronized(active) {
            if (key in active) null else prefs.getString(key, null)
        }

    fun begin(): String =
        synchronized(active) {
            if (key in active) throw ApiException("文件正在保存，请稍候")
            if (prefs.contains(key)) throw ApiException("请先核对上次另存的文件")
            val ticket = UUID.randomUUID().toString()
            if (!prefs.commitOrRestore(mapOf(key to ticket))) throw ApiException("无法记录另存进度，请检查手机存储空间")
            active[key] = ticket
            ticket
        }

    fun finish(
        ticket: String,
        complete: Boolean,
    ): Boolean =
        synchronized(active) {
            if (active[key] != ticket) return false
            active.remove(key)
            !complete || acknowledge(ticket)
        }

    fun acknowledge(ticket: String): Boolean =
        synchronized(active) {
            key !in active &&
                prefs.getString(key, null) == ticket &&
                prefs.commitOrRestore(mapOf(key to null))
        }

    fun interruptedPicker() {
        synchronized(active) {
            if (key !in active && !prefs.contains(key)) finish(begin(), false)
        }
    }

    companion object {
        private val active = mutableMapOf<String, String>()
    }
}
