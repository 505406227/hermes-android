package app.hermes.android

import android.content.SharedPreferences
import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** No fallback to the next available Bot when the editor's chosen Bot disappears. */
internal fun scheduledCreateTarget(
    default: String,
    selected: String?,
    authorized: Set<String>,
    failed: Set<String>,
    overview: Boolean = false,
): String? {
    val target = selected ?: (if (overview) authorized.singleOrNull() else default) ?: return null
    return target.takeIf {
        it in authorized && it !in failed && nativeProfileName.matches(it) && it != "all" && it != "current"
    }
}

internal data class ScheduledInquiry(
    val profile: String,
    val jobId: String,
    val session: String,
    val execution: String?,
    val started: Instant,
    val ended: Instant,
    val message: String,
) {
    fun marker(account: String): String {
        val parts = listOf(account, profile, jobId, execution ?: session, started.toString())
        val data = parts.joinToString("") { "${it.length}:$it" }.encodeToByteArray()
        val key = MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(Locale.ROOT, it) }
        return "mo_inquiry_$key"
    }

    override fun toString(): String = "ScheduledInquiry"
}

internal fun ScheduledRun.inquiry(
    owner: String,
    taskId: String,
    name: String,
    zone: ZoneId = ZoneId.systemDefault(),
): ScheduledInquiry? {
    if (verifiedScheduledRunSessionKey(owner, this) == null ||
        active ||
        !confirmedSession ||
        job != taskId ||
        job.isBlank() ||
        !nativeProfileName.matches(owner) ||
        owner in setOf("all", "current") ||
        id.isBlank()
    ) {
        return null
    }
    val begin = taskInstant(started) ?: return null
    val end = taskInstant(ended) ?: return null
    if (begin <= Instant.EPOCH || end < begin) return null
    val date = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss", Locale.ROOT).withZone(zone).format(begin)
    val label = name.trim().replace(Regex("[\\r\\n\\p{Cc}]+"), " ").ifBlank { "定时任务" }
    // The current /runs route has no per-attempt success/delivery fields.
    val message =
        "$label · $date（${zone.id}）· 已结束\n" +
            "请核实这次是否完成，并说明有记录可查的结果。若无法定位这次记录，请说明缺少什么信息。"
    return ScheduledInquiry(owner, taskId, id, execution, begin, end, message)
}

internal enum class InquiryDestination { Inserted, Offer, AlreadyHandled, Unavailable }

/** Queue, attachments and the deduplication key share the editor's account-scoped preferences. */
internal fun SessionState.prepareInquiry(
    inquiry: ScheduledInquiry,
    account: String,
    prefs: SharedPreferences,
    confirmed: Boolean = false,
): InquiryDestination {
    if (botProfile != inquiry.profile ||
        hostedRoomKey != null ||
        sessionId != null ||
        storedSessionId != null ||
        preparingPhonePrompt ||
        directoryViewOnly ||
        stale ||
        placeholderSid ||
        live != null ||
        (confirmed && pendingInquiry != inquiry)
    ) {
        return InquiryDestination.Unavailable
    }
    val marker = inquiry.marker(account)
    if (prefs.contains(marker)) {
        if (pendingInquiry == inquiry) pendingInquiry = null
        return InquiryDestination.AlreadyHandled
    }
    if (!confirmed && (hasComposerDraft || pendingInquiry != null)) {
        pendingInquiry = inquiry
        return InquiryDestination.Offer
    }
    val text = appendQueuedText(input, inquiry.message)
    val edit = prefs.edit().putBoolean(marker, true)
    if (!writeComposerCheckpoint(edit, queue, text)) return InquiryDestination.Unavailable
    if (!edit.commit()) {
        val rollback = prefs.edit().remove(marker)
        if (writeComposerCheckpoint(rollback, queue, input)) rollback.apply()
        return InquiryDestination.Unavailable
    }
    setSavedComposer(queue, text)
    pendingInquiry = null
    return InquiryDestination.Inserted
}
