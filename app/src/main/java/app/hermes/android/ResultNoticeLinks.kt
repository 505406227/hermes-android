package app.hermes.android

import android.content.SharedPreferences
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.util.UUID

/** Stable conversation tags group notifications. A fresh random handle authorizes just one tap. */
internal data class ResultNoticeLink(
    val notice: ResultNotice,
    val token: String = UUID.randomUUID().toString(),
) {
    override fun toString() = "ResultNoticeLink(redacted)"
}

internal class ResultNoticeTap(
    val notice: ResultNotice,
) {
    val key get() = notice.key
    var current by mutableStateOf(true)
        private set

    fun revoke() {
        current = false
    }
}

/** Called under the inbox store's lock. A pending link can survive a process restart.
 * A consumed tap exists only in memory and is revoked if access changes while navigation waits. */
internal class ResultNoticeLinks(
    private val prefs: SharedPreferences,
) {
    private val prefix = "result-link:"
    private var opening: ResultNoticeTap? = null

    private fun name(notice: ResultNotice) = prefix + notice.tag

    private fun value(link: ResultNoticeLink) = link.notice.key + "/" + link.token

    fun issue(notice: ResultNotice): ResultNoticeLink? {
        val link = ResultNoticeLink(notice)
        if (!prefs.commitOrRestore(mapOf(name(notice) to value(link)))) return null
        opening?.takeIf { it.notice.tag == notice.tag }?.revoke()
        return link
    }

    fun pending(notice: ResultNotice): Boolean = prefs.getString(name(notice), null)?.startsWith(notice.key + "/") == true

    fun take(link: ResultNoticeLink): ResultNoticeTap? {
        if (prefs.getString(name(link.notice), null) != value(link) ||
            !prefs.commitOrRestore(mapOf(name(link.notice) to null))
        ) {
            return null
        }
        opening?.revoke()
        return ResultNoticeTap(link.notice).also { opening = it }
    }

    fun remove(items: Collection<ResultNotice>) {
        val edit = prefs.edit()
        for (notice in items) {
            if (opening?.notice == notice) opening?.revoke()
            val key = name(notice)
            if (pending(notice)) edit.remove(key)
        }
        edit.apply()
    }

    private fun keys() = prefs.all.keys.filter { it.startsWith(prefix) }

    fun retain(visible: Collection<ResultNotice>) {
        val allowed = visible.filter(::pending).mapTo(hashSetOf(), ::name)
        val expired = keys().filterNot { it in allowed }
        if (expired.isEmpty()) return
        val edit = prefs.edit()
        expired.forEach(edit::remove)
        edit.commit()
    }

    /** Change the opt-in and remove all outstanding links in the same durable edit. */
    fun saveSetting(
        key: String,
        enabled: Boolean,
    ): Boolean {
        val changes = keys().associateWith { null } + (key to enabled)
        if (!prefs.commitOrRestore(changes)) return false
        opening?.revoke()
        opening = null
        return true
    }

    fun clear() {
        opening?.revoke()
        opening = null
        val keys = keys()
        if (keys.isEmpty()) return
        val edit = prefs.edit()
        keys.forEach(edit::remove)
        edit.commit()
    }
}
