package app.hermes.android

import kotlinx.coroutines.CompletableDeferred

/** One unbroken period of access to a Bot. Never switch a live operation to a newer grant. */
internal class PhoneProfileAccess {
    private val ended = CompletableDeferred<Unit>()
    val current: Boolean get() = !ended.isCompleted

    fun revoke() {
        ended.complete(Unit)
    }

    suspend fun awaitRevocation() = ended.await()

    fun onRevoked(action: () -> Unit) = ended.invokeOnCompletion { action() }
}

/** Owned by a single gateway family. A failed transport read cannot change the roster. */
internal class PhoneProfileGrants {
    private var roster: Set<String>? = null
    private val grants = mutableMapOf<String, PhoneProfileAccess>()
    private val blocked = PhoneProfileAccess().apply { revoke() }

    @Synchronized
    fun capture(profile: String): PhoneProfileAccess {
        if (roster?.contains(profile) == false) return blocked
        return grants.getOrPut(profile) { PhoneProfileAccess() }
    }

    @Synchronized
    fun restrict(profiles: Collection<String>) {
        retain(roster?.intersect(profiles.toSet()) ?: profiles)
    }

    @Synchronized
    fun retain(profiles: Collection<String>) {
        val allowed = profiles.toSet()
        roster = allowed
        (grants.keys - allowed).forEach { grants.remove(it)?.revoke() }
    }

    @Synchronized
    fun reset() {
        val expired = grants.values.toList()
        grants.clear()
        roster = null
        expired.forEach { it.revoke() }
    }
}
