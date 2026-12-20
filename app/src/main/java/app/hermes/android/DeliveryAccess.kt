package app.hermes.android

import java.io.OutputStream
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal typealias DeliveryPermission = () -> Boolean

/** Physical sessions can be denied and restored between two chunks or while the picker is open. */
internal class DeliveryRevocations {
    private var generation = 0L
    private val profileVersions = mutableMapOf<String, Long>()
    private val sessionVersions = mutableMapOf<Pair<String, String>, Long>()

    @Synchronized
    fun revoke(profile: String, session: String? = null) {
        if (session == null) {
            profileVersions[profile] = (profileVersions[profile] ?: 0L) + 1
            sessionVersions.keys.removeAll { it.first == profile }
        } else {
            val key = profile to session
            sessionVersions[key] = (sessionVersions[key] ?: 0L) + 1
        }
    }

    @Synchronized
    fun reset() {
        generation++
        profileVersions.clear()
        sessionVersions.clear()
    }

    @Synchronized
    fun capture(profile: String, aliases: Set<String>): DeliveryPermission {
        val auth = generation
        val profileVersion = profileVersions[profile]
        val versions = aliases.associate { (profile to it) to sessionVersions[profile to it] }
        return {
            synchronized(this) {
                generation == auth &&
                    profileVersions[profile] == profileVersion &&
                    versions.all { (key, version) -> sessionVersions[key] == version }
            }
        }
    }
}

/** This is never serialized. A newly created screen must not adopt a prior picker's bytes. */
internal class PendingDelivery(
    private val owner: String,
    private val bytes: ByteArray,
    private val permitted: DeliveryPermission,
    private val recheck: (suspend () -> Unit)?
) {
    fun allowed(currentOwner: String) = owner == currentOwner && permitted()

    suspend fun revalidate(currentOwner: String) {
        verify(currentOwner)
        recheck?.invoke()
        verify(currentOwner)
    }

    private suspend fun verify(currentOwner: String) {
        currentCoroutineContext().ensureActive()
        if (!allowed(currentOwner)) throw ApiException("文件来源已不可访问", 403)
    }

    suspend fun write(currentOwner: () -> String, open: () -> OutputStream) {
        verify(currentOwner())
        open().use { output ->
            var offset = 0
            while (offset < bytes.size) {
                verify(currentOwner())
                val size = minOf(32 * 1024, bytes.size - offset)
                output.write(bytes, offset, size)
                offset += size
            }
            verify(currentOwner())
        }
        verify(currentOwner())
    }
}
