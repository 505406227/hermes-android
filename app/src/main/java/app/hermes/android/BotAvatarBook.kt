package app.hermes.android

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.staticCompositionLocalOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

private const val AVATAR_PREFIX = "gallery."

/** The directory and the preferences share the same endpoint, login provider and account boundary. */
internal class BotAvatarBook(
    private val prefs: SharedPreferences,
    val directory: File,
) {
    constructor(context: Context, scope: AccountStorageScope) : this(
        scope.avatarPreferences(context),
        File(context.applicationContext.noBackupFilesDir, "avatars/${scope.key}"),
    )

    private val selections = mutableStateMapOf<String, AvatarSettings>()
    private val requests = mutableMapOf<String, Any>()
    private val writes = Mutex()
    private val previews = lazy { AvatarThumbnails(directory) }
    val thumbnails by previews

    init {
        for ((key, raw) in prefs.all) {
            if (key.startsWith(AVATAR_PREFIX) && raw is String) {
                AvatarSettings.decode(raw)?.let { selections[key.removePrefix(AVATAR_PREFIX)] = it }
            }
        }
    }

    fun choice(profile: String): AvatarSettings = selections[profile] ?: AvatarSettings()

    private fun stored(key: String): AvatarSettings {
        val raw =
            try {
                prefs.getString(key, null)
            } catch (_: ClassCastException) {
                null
            }
        return raw?.let(AvatarSettings::decode) ?: AvatarSettings()
    }

    // A previous account surface can finish decoding after another instance has already saved a selection.
    private fun replace(
        key: String,
        expected: AvatarSettings,
        next: AvatarSettings,
    ): Boolean =
        synchronized(prefs) {
            if (stored(key) != expected) return@synchronized false
            val encoded = next.takeUnless { it == AvatarSettings() }?.encode()
            prefs.commitOrRestore(mapOf(key to encoded))
        }

    /** Start on the UI dispatcher. Decode into fresh files before publishing one small preference record. */
    suspend fun update(
        profile: String,
        permitted: () -> Boolean = { true },
        change: suspend AvatarImport.(AvatarSettings) -> AvatarSettings,
    ) {
        require(profile.isNotBlank())
        val owner = currentCoroutineContext()
        val request = Any()
        requests[profile] = request
        val pending = AvatarImport(directory)
        var discard = emptySet<String>()
        var keep = emptySet<String>()
        try {
            check(permitted()) { "当前 Bot 不可用" }
            val prior = choice(profile)
            val next = pending.change(prior)
            writes.withLock {
                currentCoroutineContext().ensureActive()
                check(requests[profile] === request && permitted() && prior == choice(profile)) { "Bot 已更换，请重新选择" }
                check((next.files - prior.files).all(pending::owns))
                val key = AVATAR_PREFIX + profile
                withContext(NonCancellable) {
                    val saved = withContext(Dispatchers.IO) { replace(key, prior, next) }
                    check(saved) { "头像已变化或无法写入，请重新打开后重试" }
                    if (!owner.isActive || requests[profile] !== request || !permitted()) {
                        keep =
                            withContext(Dispatchers.IO) {
                                replace(key, next, prior)
                                stored(key).files
                            }
                        error("Bot 已更换，请重新选择")
                    }
                    if (next == AvatarSettings()) selections.remove(profile) else selections[profile] = next
                    discard = prior.files - next.files
                    keep = next.files
                }
            }
        } finally {
            requests.remove(profile, request)
            withContext(NonCancellable + Dispatchers.IO) {
                pending.finish(keep)
                for (name in discard) {
                    File(directory, name).delete()
                    if (previews.isInitialized()) thumbnails.forget(name)
                }
            }
        }
    }
}

/** A cancelled or incomplete gallery selection owns only the files it created. */
internal class AvatarImport(
    private val directory: File,
) {
    private val newFiles = mutableListOf<File>()

    fun create(
        extension: String,
        id: UUID = UUID.randomUUID(),
    ): File {
        require(extension in setOf("png", "gif", "webp"))
        check(directory.isDirectory || directory.mkdirs() || directory.isDirectory)
        val file = File(directory, "$id.$extension")
        check(file.createNewFile())
        newFiles += file
        return file
    }

    fun owns(name: String): Boolean = newFiles.any { it.name == name }

    fun finish(keep: Set<String>) {
        for (file in newFiles) if (file.name !in keep) file.delete()
    }
}

internal val LocalAvatarBook = staticCompositionLocalOf<BotAvatarBook?> { null }
