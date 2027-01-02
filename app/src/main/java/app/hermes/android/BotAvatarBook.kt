package app.hermes.android

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.staticCompositionLocalOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

private const val AVATAR_PREFIX = "gallery."

/** The directory and the preferences share the same endpoint, login provider and account boundary. */
internal class BotAvatarBook internal constructor(
    prefsProvider: () -> SharedPreferences,
    directoryProvider: () -> File,
    preloadScope: CoroutineScope? = null,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    constructor(
        prefs: SharedPreferences,
        directory: File,
    ) : this(
        prefsProvider = { prefs },
        directoryProvider = { directory },
        preloadScope = null,
    )

    constructor(
        context: Context,
        scope: AccountStorageScope,
        preloadScope: CoroutineScope? = null,
    ) : this(
        prefsProvider = { scope.avatarPreferences(context.applicationContext) },
        directoryProvider = { File(context.applicationContext.noBackupFilesDir, "avatars/${scope.key}") },
        preloadScope = preloadScope,
    )

    private val stateLock = Any()
    private val resolvedPrefs = lazy(LazyThreadSafetyMode.SYNCHRONIZED, prefsProvider)
    private val resolvedDirectory = lazy(LazyThreadSafetyMode.SYNCHRONIZED, directoryProvider)
    private val prefs: SharedPreferences get() = resolvedPrefs.value
    val directory: File get() = resolvedDirectory.value
    private val selections = mutableStateMapOf<String, AvatarSettings>()
    private val mutatedProfiles = mutableSetOf<String>()
    private val requests = mutableMapOf<String, Any>()
    private val writes = Mutex()
    private val loadMutex = Mutex()
    private val previews = lazy { AvatarThumbnails(directory) }
    val thumbnails by previews

    @Volatile private var closed = false

    @Volatile private var loaded = false

    @Volatile private var loadFailed = false

    private val preloadJob: Job? =
        if (preloadScope == null) {
            publishEntries(readSnapshot(prefs), isActive = true)
            loaded = true
            null
        } else {
            preloadScope.launch {
                val entries =
                    try {
                        withContext(ioDispatcher) {
                            readSnapshot(prefs)
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        loadFailed = true
                        return@launch
                    }
                if (closed || !isActive) return@launch
                publishEntries(entries, isActive)
                if (!closed && isActive) loaded = true
            }
        }

    private fun readSnapshot(target: SharedPreferences): Map<String, AvatarSettings> {
        val snapshot = synchronized(target) { target.all.toMap() }
        val decoded = LinkedHashMap<String, AvatarSettings>()
        for ((key, raw) in snapshot) {
            if (key.startsWith(AVATAR_PREFIX) && raw is String) {
                AvatarSettings.decode(raw)?.let { decoded[key.removePrefix(AVATAR_PREFIX)] = it }
            }
        }
        return decoded
    }

    internal fun publishEntries(
        entries: Map<String, AvatarSettings>,
        isActive: Boolean,
    ) {
        if (entries.isEmpty()) return
        synchronized(stateLock) {
            if (closed || !isActive) return
            for ((profile, settings) in entries) {
                if (profile !in mutatedProfiles) selections[profile] = settings
            }
        }
    }

    private suspend fun awaitLoaded() {
        preloadJob?.join()
        if (closed || preloadJob?.isCancelled == true) error("Bot 已更换，请重新选择")
        if (loaded) return
        loadMutex.withLock {
            if (closed || preloadJob?.isCancelled == true) error("Bot 已更换，请重新选择")
            if (loaded || !loadFailed) return
            val entries = withContext(ioDispatcher) { readSnapshot(prefs) }
            currentCoroutineContext().ensureActive()
            if (closed || preloadJob?.isCancelled == true) error("Bot 已更换，请重新选择")
            publishEntries(entries, isActive = currentCoroutineContext().isActive)
            loadFailed = false
            loaded = true
        }
    }

    fun close() {
        closed = true
        preloadJob?.cancel()
        synchronized(stateLock) {
            if (selections.isNotEmpty()) selections.clear()
        }
        if (previews.isInitialized()) thumbnails.clear()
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
        var targetDir: File? = null
        var pending: AvatarImport? = null
        var discard = emptySet<String>()
        var keep = emptySet<String>()
        try {
            check(!closed) { "Bot 已更换，请重新选择" }
            check(permitted()) { "当前 Bot 不可用" }
            awaitLoaded()
            check(!closed && requests[profile] === request && permitted()) { "Bot 已更换，请重新选择" }
            val dir = withContext(ioDispatcher) { directory }
            targetDir = dir
            val importer = AvatarImport(dir)
            pending = importer
            val prior = choice(profile)
            val next = importer.change(prior)
            writes.withLock {
                currentCoroutineContext().ensureActive()
                check(!closed && requests[profile] === request && permitted() && prior == choice(profile)) {
                    "Bot 已更换，请重新选择"
                }
                check((next.files - prior.files).all(importer::owns))
                val key = AVATAR_PREFIX + profile
                withContext(NonCancellable) {
                    val saved = withContext(ioDispatcher) { replace(key, prior, next) }
                    check(saved) { "头像已变化或无法写入，请重新打开后重试" }
                    keep = next.files + prior.files
                    var permittedError: Throwable? = null
                    val allowed =
                        if (closed || !owner.isActive || requests[profile] !== request) {
                            false
                        } else {
                            try {
                                permitted()
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (err: Throwable) {
                                permittedError = err
                                false
                            }
                        }
                    val published =
                        if (!allowed) {
                            false
                        } else {
                            synchronized(stateLock) {
                                if (closed) {
                                    false
                                } else {
                                    mutatedProfiles += profile
                                    if (next == AvatarSettings()) selections.remove(profile) else selections[profile] = next
                                    true
                                }
                            }
                        }
                    if (!published) {
                        val (rolledBack, keptFiles) =
                            withContext(ioDispatcher) {
                                val restored =
                                    try {
                                        replace(key, next, prior)
                                    } catch (cancelled: CancellationException) {
                                        throw cancelled
                                    } catch (_: Exception) {
                                        false
                                    }
                                val currentFiles =
                                    try {
                                        stored(key).files
                                    } catch (cancelled: CancellationException) {
                                        throw cancelled
                                    } catch (_: Exception) {
                                        null
                                    }
                                val retained =
                                    if (restored) {
                                        currentFiles ?: (next.files + prior.files)
                                    } else {
                                        currentFiles.orEmpty() + next.files + prior.files
                                    }
                                restored to retained
                            }
                        keep = keptFiles
                        val failure = permittedError
                        if (failure != null) {
                            if (!rolledBack) {
                                failure.addSuppressed(IllegalStateException("头像已写入但未能撤销，请重新打开查看"))
                            }
                            throw failure
                        } else if (!rolledBack) {
                            throw IllegalStateException("头像已写入但未能撤销，请重新打开查看")
                        } else {
                            throw IllegalStateException("Bot 已更换，请重新选择")
                        }
                    }
                    discard = prior.files - next.files
                    keep = next.files
                }
            }
        } finally {
            requests.remove(profile, request)
            withContext(NonCancellable + ioDispatcher) {
                pending?.finish(keep)
                val dir = targetDir
                if (dir != null) {
                    for (name in discard) {
                        File(dir, name).delete()
                        if (previews.isInitialized()) thumbnails.forget(name)
                    }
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
