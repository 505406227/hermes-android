package app.hermes.android.gateway

import app.hermes.android.ServiceIssue
import app.hermes.android.phoneTextDigest
import org.json.JSONObject
import java.util.UUID

/** Process-local observations of *real* inference traffic. Neither a model name, a
 * user or session ID, a host nor a credential crosses the relay observation IPC. */
internal fun relaySubject(
    generation: String,
    provider: String,
    model: String,
): String? {
    if (!PhoneProtocol.instance.matches(generation) || !PhoneProtocol.modelId.matches(model)) return null
    val normalized = provider.lowercase().removePrefix("custom:")
    if (normalized != "custom" &&
        !(
            normalized.startsWith("phone-") &&
                PhoneProtocol.instance.matches(normalized.removePrefix("phone-"))
        )
    ) {
        return null
    }
    return phoneTextDigest("$generation\u0000$normalized\u0000$model")
}

/** Valid for one native worker only. Bounded storage and monotonic cursors mean
 * eviction, late responses and overlapping calls can lose evidence but never
 * move it to another request. All times in a response are remaining durations. */
internal class RelayEvidence(
    private val primary: String?,
    private val elapsed: () -> Long,
) {
    val generation: String = UUID.randomUUID().toString().replace("-", "")
    private var sequence = 0L
    private var evictedThrough = 0L
    private var retired = false
    private val observations = linkedMapOf<String, Entry>()

    private class Entry(
        val cursor: Long,
        val preceding: Long,
        var completeAt: Long? = null,
        var issue: ServiceIssue? = null,
        var retryMs: Long? = null,
        var cancelled: Boolean = false,
    )

    internal class Attempt(
        private val report: (ServiceIssue?, Long?, Boolean) -> Unit,
    ) {
        fun success() = report(null, null, false)

        fun failure(
            issue: ServiceIssue,
            waitMs: Long? = null,
        ) = report(issue, waitMs, false)

        fun cancel() = report(null, null, true)
    }

    // A request whose model cannot be identified may belong to any open
    // observation. Discard those windows without blocking later submissions.
    @Synchronized
    fun unattributed() {
        if (!retired) evictedThrough = ++sequence
    }

    @Synchronized
    fun begin(
        provider: String,
        model: String,
    ): Attempt? {
        if (retired || !PhoneProtocol.instance.matches(provider)) return null
        val subject = relaySubject(generation, "phone-$provider", model) ?: return null
        val alias = if (provider == primary) relaySubject(generation, "custom", model) else null
        val previous = observations.remove(subject)
        if (alias != null) observations.remove(alias)
        while (observations.size >= 127) {
            val removed = observations.remove(observations.keys.first()) ?: break
            evictedThrough = maxOf(evictedThrough, removed.cursor)
        }
        val entry = Entry(++sequence, previous?.cursor ?: 0L)
        observations[subject] = entry
        if (alias != null) observations[alias] = entry
        return Attempt { issue, wait, wasCancelled ->
            synchronized(this) {
                if (!retired && observations[subject] === entry && entry.completeAt == null) {
                    entry.issue = issue
                    entry.retryMs = wait?.coerceIn(0L, 86_400_000L)
                    entry.cancelled = wasCancelled
                    entry.completeAt = elapsed()
                }
            }
        }
    }

    @Synchronized
    fun sample(
        key: String,
        since: Long?,
    ): JSONObject {
        check(!retired)
        require(key.length == 64 && key.all { it in 'a'..'f' || it in '0'..'9' })
        val response = JSONObject().put("generation", generation).put("subject", key).put("cursor", sequence)
        val entry = observations[key] ?: return response
        if (since == null) {
            if (entry.completeAt == null) response.put("busy", true)
            return response
        }
        // Multiple uses of one route in the window (other sessions, tools or
        // provider retries) cannot be attributed to a single native submission.
        if (since < evictedThrough || entry.cursor <= since || entry.preceding > since) return response
        val completed = entry.completeAt ?: return response
        if (entry.cancelled) return response
        val age = elapsed() - completed
        if (age !in 0L until 60_000L) return response
        response.put("outcome", entry.issue?.name ?: "success")
        response.put("validFor", 60_000L - age)
        entry.retryMs?.let { response.put("retryAfter", (it - age).coerceAtLeast(0L)) }
        return response
    }

    @Synchronized
    fun retire() {
        retired = true
        observations.clear()
    }
}
