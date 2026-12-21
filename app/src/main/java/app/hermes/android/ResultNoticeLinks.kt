package app.hermes.android

import android.content.Context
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
    private val evidence: DeliveryEvidence? = null,
) {
    constructor(context: Context, account: String, prefs: SharedPreferences) : this(
        prefs,
        DeliveryEvidence(context, account, "result-links"),
    )

    private val prefix = "result-link:"
    private var opening: ResultNoticeTap? = null

    private fun name(notice: ResultNotice) = prefix + notice.tag

    private fun value(link: ResultNoticeLink) = link.notice.key + "/" + link.token

    fun issue(notice: ResultNotice): ResultNoticeLink? {
        val link = ResultNoticeLink(notice)
        if (!prefs.commitOrRestore(mapOf(name(notice) to value(link)))) return null
        opening?.takeIf { it.notice.tag == notice.tag }?.revoke()
        if (evidence?.grant(name(notice), value(link)) == false) {
            invalidate(listOf(name(notice)))
            return null
        }
        return link
    }

    private fun saved(notice: ResultNotice): String? {
        val key = name(notice)
        val record = prefs.getString(key, null) ?: return null
        return record.takeIf { it.startsWith(notice.key + "/") && evidence?.matches(key, it) != false }
    }

    fun pending(notice: ResultNotice): Boolean = saved(notice) != null

    fun snapshot(notice: ResultNotice): ResultNoticeLink? {
        val token = saved(notice)?.removePrefix(notice.key + "/") ?: return null
        return ResultNoticeLink(notice, token)
    }

    fun matches(link: ResultNoticeLink): Boolean = saved(link.notice) == value(link)

    fun take(link: ResultNoticeLink): ResultNoticeTap? {
        if (saved(link.notice) != value(link) ||
            !prefs.commitOrRestore(mapOf(name(link.notice) to null))
        ) {
            return null
        }
        evidence?.revoke(name(link.notice))
        opening?.revoke()
        return ResultNoticeTap(link.notice).also { opening = it }
    }

    fun remove(items: Collection<ResultNotice>): Boolean {
        val expired = mutableSetOf<String>()
        for (notice in items) {
            if (opening?.notice == notice) opening?.revoke()
            val key = name(notice)
            if (prefs.getString(key, null)?.startsWith(notice.key + "/") == true) expired.add(key)
        }
        return invalidate(expired)
    }

    private fun keys() = prefs.all.keys.filter { it.startsWith(prefix) }

    fun retain(visible: Collection<ResultNotice>): Boolean {
        val allowed = visible.filter(::pending).mapTo(hashSetOf(), ::name)
        opening?.takeIf { it.notice !in visible }?.revoke()
        return invalidate(keys().filterNot { it in allowed })
    }

    private fun invalidate(keys: Collection<String>): Boolean {
        if (keys.isEmpty()) return true
        keys.forEach { evidence?.revoke(it) }
        return prefs.commitRevocation { keys.forEach(::remove) }
    }

    /** Change the opt-in and remove all outstanding links in the same durable edit. */
    fun saveSetting(
        key: String,
        enabled: Boolean,
    ): Boolean {
        val expired = keys()
        val changes = expired.associateWith { null } + (key to enabled)
        if (!prefs.commitOrRestore(changes)) return false
        expired.forEach { evidence?.revoke(it) }
        opening?.revoke()
        opening = null
        return true
    }

    fun clear(): Boolean {
        opening?.revoke()
        opening = null
        return invalidate(keys())
    }
}
