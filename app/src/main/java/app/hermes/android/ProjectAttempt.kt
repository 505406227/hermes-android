package app.hermes.android

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean

internal sealed interface ProjectOutcome {
    class Saved(
        val record: ProjectRecord,
    ) : ProjectOutcome

    class Existing(
        val record: ProjectRecord,
    ) : ProjectOutcome

    data object Changed : ProjectOutcome

    data object Unconfirmed : ProjectOutcome

    data object Rejected : ProjectOutcome

    data object Unavailable : ProjectOutcome
}

/**
 * No native compare-and-swap or creation idempotency key. Recheck the whole selected record
 * and aliases before writing, verify the exact reply and then independently read the roster.
 * Once the write starts, the same attempt can only re-read. A matching name is never a receipt.
 */
internal class ProjectAttempt(
    val change: ProjectChange,
) {
    private val inFlight = AtomicBoolean()
    private var receipt: ProjectRecord? = null
    var dispatched = false
        private set

    suspend fun applyOnce(
        read: suspend () -> JSONObject,
        checkAccess: () -> Unit = {},
        readFrom: (suspend (String) -> JSONObject)? = null,
        write: suspend () -> JSONObject,
    ): ProjectOutcome {
        if (!inFlight.compareAndSet(false, true)) return ProjectOutcome.Unconfirmed

        suspend fun guard() {
            currentCoroutineContext().ensureActive()
            checkAccess()
        }

        suspend fun roster(profile: String = change.profile): List<MobileProject> {
            guard()
            val raw = if (profile == change.profile) read() else requireNotNull(readFrom)(profile)
            guard()
            return mobileProjects(profile, raw)
        }
        try {
            if (!dispatched) {
                val entries = roster()
                val before = change.before
                if (before != null) {
                    // get_project(id_or_slug) falls back to a slug when the original ID disappears.
                    if (entries.singleOrNull { it.id == before.id }?.record != before ||
                        entries.any { it.id != before.id && (it.record == null || it.record.slug.equals(before.id, true)) }
                    ) {
                        return ProjectOutcome.Changed
                    }
                } else if (change.path.isNotEmpty()) {
                    entries
                        .mapNotNull { it.record }
                        .firstOrNull { !it.archived && it.primary?.path == change.path }
                        ?.let { return ProjectOutcome.Existing(it) }
                }
                guard()
                dispatched = true
                try {
                    val raw = write()
                    guard()
                    val acknowledged = acknowledge(raw)
                    if (acknowledged != null &&
                        change.matches(acknowledged) &&
                        (before != null || entries.none { it.id == acknowledged.id })
                    ) {
                        receipt = acknowledged
                    }
                } catch (e: NativeGatewayRpcException) {
                    when (e.code) {
                        -32601 -> return ProjectOutcome.Unavailable
                        4003, 5062, 5063, -32602 -> return ProjectOutcome.Rejected
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (e is ApiException && e.httpCode in setOf(401, 403)) throw e
                }
            }
            // Removing the current Bot removes its view of the project. Verify on a remaining, authorized route.
            val visible = change.sharing?.visibleFrom(change.profile) ?: change.profile
            val latest = roster(visible)
            val record = receipt?.copy(profile = visible) ?: return ProjectOutcome.Unconfirmed
            return if (latest.singleOrNull { it.id == record.id }?.record == record) {
                ProjectOutcome.Saved(record)
            } else {
                ProjectOutcome.Unconfirmed
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (!dispatched || e is ApiException && e.httpCode in setOf(401, 403)) throw e
            guard()
            return ProjectOutcome.Unconfirmed
        } finally {
            inFlight.set(false)
        }
    }

    private fun acknowledge(value: JSONObject): ProjectRecord? {
        if (!sameProjectProfile(value, change.profile)) return null
        if (change.sharing != null && !value.hasWholeProjectList()) return null
        return if (change.method == "projects.archive") {
            mobileProjects(change.profile, value).singleOrNull { it.id == change.before?.id }?.record
        } else {
            value.optJSONObject("project")?.projectRecord(change.profile)
        }
    }
}
