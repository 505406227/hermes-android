package app.hermes.android

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import org.json.JSONObject

/** The owner clock wins on reattach. An old timeout_s alone does not say when the wait began. */
internal fun JSONObject.promptDeadline(now: Long = System.currentTimeMillis()): Long? {
    fun seconds(key: String): Double? = (opt(key) as? Number)?.toDouble()?.takeIf { it.isFinite() }
    val remaining = seconds("remaining_s")
    if (remaining != null) {
        val ms = (remaining.coerceAtLeast(0.0) * 1000).toLong()
        return now + ms.coerceAtMost(Long.MAX_VALUE - now)
    }
    return seconds("deadline_at")?.let { (it * 1000).toLong().coerceAtLeast(0L) }
}

internal fun Part.promptExpiry(): Long? =
    when (this) {
        is Part.Approval -> expiresAt.takeIf { resolved == null }
        is Part.Clarify -> expiresAt.takeIf { resolved == null }
        else -> null
    }

internal fun Part.promptExpired(now: Long = System.currentTimeMillis()) = promptExpiry()?.let { it <= now } == true

internal fun LiveTurn.expirePrompts(now: Long = System.currentTimeMillis()) {
    for (part in parts) {
        if (!part.promptExpired(now)) continue
        when (part) {
            is Part.Approval -> resolveApproval(part.requestId, "invalid")
            is Part.Clarify -> resolveClarification(part.requestId, "expired")
            else -> Unit
        }
    }
}

/** Expire unread requests in their own sessions even while a different conversation is visible. */
@Composable
internal fun ObservePromptDeadlines(state: ChatState) {
    LaunchedEffect(state, state.authGeneration) {
        snapshotFlow {
            state.sessions.values.mapNotNull { session ->
                val turn = session.live?.takeUnless { it.finished } ?: return@mapNotNull null
                val deadline =
                    turn.promptParts
                        .asSequence()
                        .mapNotNull(Part::promptExpiry)
                        .minOrNull()
                deadline?.let { turn to it }
            }
        }.collectLatest { deadlines ->
            val first = deadlines.minOfOrNull { it.second } ?: return@collectLatest
            while (true) {
                val left = first - System.currentTimeMillis()
                if (left <= 0L) break
                delay(minOf(left, 60_000L))
            }
            val now = System.currentTimeMillis()
            for ((turn, deadline) in deadlines) {
                if (deadline <= now && !turn.finished) turn.expirePrompts(now)
            }
        }
    }
}
