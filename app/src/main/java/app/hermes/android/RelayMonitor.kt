package app.hermes.android

import app.hermes.android.gateway.relaySubject
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean

/** An observation belongs to an admitted turn, not a new source of admission.
 * Losing an observation must never delay, fail, reconnect or retry that turn. */
internal class RelayWindow(
    private val release: (Boolean) -> Unit,
) {
    private val closed = AtomicBoolean()

    @Volatile private var admitted = false

    fun admitted() {
        admitted = true
    }

    fun finish() {
        if (closed.compareAndSet(false, true)) release(admitted)
    }
}

/** One observer for this authorized binding. Both reads use its existing private
 * Binder. Neither starts a worker or makes an external request. */
internal class RelayMonitor(
    private val owner: ServiceAvailability,
    private val generation: String,
    private val sample: (subject: String, after: Long?) -> JSONObject,
    private val elapsed: () -> Long = android.os.SystemClock::elapsedRealtime,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) {
    private val active = mutableSetOf<Window>()

    private class Window(
        val subject: String,
        val selector: String,
        val generic: Boolean,
    ) {
        @Volatile var ambiguous = false
    }

    fun target(
        profile: String,
        provider: String,
        model: String,
    ): ServiceTarget? {
        val subject = relaySubject(generation, provider, model) ?: return null
        return owner.downstream(
            ServiceId.MODEL_CHAT,
            ServiceAction.CHECK,
            ServiceScope.of(subject, generation),
            profile,
        )
    }

    fun begin(
        scope: CoroutineScope,
        profile: String,
        provider: String,
        model: String,
        access: PhoneProfileAccess,
        current: () -> Boolean,
    ): RelayWindow? {
        val subject = relaySubject(generation, provider, model) ?: return null
        val target = target(profile, provider, model) ?: return null
        val epoch = owner.epochFor(target)

        fun valid() = access.current && owner.isCurrent(target) && epoch == owner.epochFor(target) && current()
        if (!valid()) return null
        var remaining = 60_000L
        val observation = owner.beginRelayResult(target) { remaining }
        val window = Window(subject, phoneTextDigest("$generation\u0000$model"), provider.equals("custom", true))
        synchronized(active) {
            // "custom" can refer to the primary phone entry. Do not attribute
            // that alias to a particular session when two are simultaneously in use.
            for (other in active) {
                if (other.subject == subject ||
                    (other.selector == window.selector && (other.generic || window.generic))
                ) {
                    window.ambiguous = true
                    other.ambiguous = true
                }
            }
            active.add(window)
        }

        fun read(after: Long?): JSONObject? =
            try {
                if (!valid() || window.ambiguous) {
                    null
                } else {
                    sample(subject, after).takeIf {
                        it.opt("generation") == generation && it.opt("subject") == subject && it.opt("busy") != true
                    }
                }
            } catch (_: Exception) {
                null
            }

        val first = scope.async(io) { read(null)?.nativeInteger("cursor")?.takeIf { it >= 0 } }
        return RelayWindow { admitted ->
            scope
                .launch(io) {
                    try {
                        if (!admitted || !valid()) return@launch
                        val cursor = first.await()
                        val readAt = elapsed()
                        val report = cursor?.let { read(it) }
                        if (!valid()) return@launch
                        if (cursor == null || report == null || window.ambiguous || (report.nativeInteger("cursor") ?: -1L) <= cursor) {
                            observation.unknown()
                            return@launch
                        }
                        val cost = (elapsed() - readAt).coerceAtLeast(0)
                        val lifetime = (report.nativeInteger("validFor") ?: 0L).coerceIn(0L, 60_000L) - cost
                        if (lifetime <= 0L) {
                            observation.unknown()
                            return@launch
                        }
                        remaining = lifetime
                        val retry = report.nativeInteger("retryAfter")?.let { (it.coerceIn(0L, 86_400_000L) - cost).coerceAtLeast(0) }
                        when (val result = report.opt("outcome")) {
                            "success" -> observation.success()
                            else -> {
                                val issue = ServiceIssue.entries.singleOrNull { it.name == result }
                                if (issue == null || issue == ServiceIssue.INVALID_RESPONSE) {
                                    observation.unknown()
                                } else {
                                    observation.failure(issue, retry)
                                }
                            }
                        }
                    } catch (_: Exception) {
                        // Observation is an optional side channel. A retired binding
                        // carries no evidence into the next one.
                    }
                }.invokeOnCompletion { synchronized(active) { active.remove(window) } }
        }
    }
}

internal fun Api.observeRelay(
    scope: CoroutineScope,
    attached: NativeAttachment,
    profile: String,
): RelayWindow? {
    val access = phone ?: return null
    val info = attached.snapshot.optJSONObject("info") ?: return null
    if (info.has("profile_name") && !info.isNull("profile_name") && info.opt("profile_name") != profile) return null
    val provider = info.opt("provider") as? String ?: return null
    val model = info.opt("model") as? String ?: return null
    val grant = nativeGateway.phoneProfileAccess(profile)
    val owner = services
    return access.relay?.begin(scope, profile, provider, model, grant) {
        access.identity != null && access.binding.alive && services === owner
    }
}
