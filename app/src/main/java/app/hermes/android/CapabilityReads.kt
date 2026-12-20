package app.hermes.android

import androidx.compose.runtime.mutableStateMapOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

internal enum class CapabilityPart { Runtime, Skills, Mcp, Memory }

internal data class RuntimeRoute(
    val grant: Long,
    val network: Int,
    val chatConnection: Long,
)

/** One account, independent lifetime per Bot and capability. An empty list is fresh too. */
internal class CapabilityReads(
    private val scope: CoroutineScope,
    private val now: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    val values = mutableStateMapOf<String, ProfileCapabilitySnapshot>()
    private class Entry {
        var completed: Long? = null
    }
    private val entries = mutableMapOf<Pair<String, CapabilityPart>, Entry>()
    private val runtimeRoutes = mutableMapOf<String, RuntimeRoute>()

    fun changedRoute(
        profile: String,
        current: RuntimeRoute,
    ): Boolean {
        val previous = runtimeRoutes.put(profile, current)
        return previous != null && previous != current
    }

    fun retain(profiles: Set<String>) {
        values.keys.toList().filterNot { it in profiles }.forEach { values.remove(it) }
        entries.keys.removeAll { it.first !in profiles }
        runtimeRoutes.keys.retainAll(profiles)
    }

    fun <T> read(
        profile: String,
        part: CapabilityPart,
        force: Boolean,
        replaced: Boolean = false,
        allowed: () -> Boolean,
        start: (ProfileCapabilitySnapshot) -> ProfileCapabilitySnapshot,
        request: suspend (current: () -> Boolean) -> T,
        accept: (ProfileCapabilitySnapshot, T) -> ProfileCapabilitySnapshot,
        fail: (ProfileCapabilitySnapshot, Exception) -> ProfileCapabilitySnapshot,
    ) {
        val key = profile to part
        if (!allowed()) return
        val previous = entries[key]
        if (previous != null && !replaced) {
            val at = previous.completed ?: return
            if (!force && now() - at in 0L until 30_000L) return
        }
        val entry = Entry()
        entries[key] = entry
        fun current() = entries[key] === entry && allowed()
        fun snapshot() = values[profile] ?: ProfileCapabilitySnapshot()
        values[profile] = start(snapshot())
        scope.launch {
            try {
                if (!current()) return@launch
                val result = request(::current)
                if (!current()) return@launch
                values[profile] = accept(snapshot(), result)
                entry.completed = now()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (current()) {
                    val next = fail(snapshot(), error)
                    if (current()) values[profile] = next
                }
            } finally {
                if (entry.completed == null && entries[key] === entry) {
                    entries.remove(key)
                    values[profile]?.let {
                        values[profile] = when (part) {
                            CapabilityPart.Runtime -> it.copy(runtimeLoading = false)
                            CapabilityPart.Skills -> it.copy(skillsLoading = false)
                            CapabilityPart.Mcp -> it.copy(mcpLoading = false)
                            CapabilityPart.Memory -> it.copy(memoryLoading = false)
                        }
                    }
                }
            }
        }
    }
}
