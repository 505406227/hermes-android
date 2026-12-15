package app.hermes.android

import android.content.Context
import android.graphics.Bitmap
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

/** One observable owner for a signed-in Dashboard account. A disk snapshot can populate the UI while the native directory loads. */
internal class BotProfileStore(
    private val client: BotProfileClient,
    private val loadDirectory: suspend () -> NativeProfileDirectory,
    private val cache: BotProfileCache? = null,
    private val dispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
    private val elapsedMillis: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    constructor(
        context: Context,
        accountKey: String,
        gateway: NativeGateway,
        preferences: BotProfilePreferences? = null,
    ) : this(
        BotProfileClient(gateway::callProfile),
        gateway::profileDirectory,
        BotProfileCache(context.applicationContext, accountKey),
    ) {
        accountPreferences = preferences
    }

    private var accountPreferences: BotProfilePreferences? = null

    var directory by mutableStateOf(cache?.directory())
        private set
    var directoryVerified by mutableStateOf(false)
        private set
    var directoryError by mutableStateOf("")
        private set
    var loginExpired by mutableStateOf(false)
        private set
    var directoryDenied by mutableStateOf(cache?.directoryDenied == true)
        private set
    private val summariesByName = mutableStateMapOf<String, BotProfileSummary>()
    val summaries: Map<String, BotProfileSummary> get() = summariesByName
    private val detailsByName = mutableStateMapOf<String, BotProfileDetails>()
    val details: Map<String, BotProfileDetails> get() = detailsByName
    private val avatarByName = mutableStateMapOf<String, Bitmap>()
    val avatars: Map<String, Bitmap> get() = avatarByName
    private val errorsByName = mutableStateMapOf<String, String>()
    val errors: Map<String, String> get() = errorsByName
    private val avatarErrorsByName = mutableStateMapOf<String, String>()
    val avatarErrors: Map<String, String> get() = avatarErrorsByName
    private val unavailableRoutes = mutableStateMapOf<String, Boolean>()
    val chatUnavailable: Set<String> get() = unavailableRoutes.keys
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)

    private class Read<T>(
        val result: Deferred<T>,
        var observers: Int = 0,
    )

    private val directoryReads = mutableMapOf<String, Read<NativeProfileDirectory>>()
    private val refreshes = mutableMapOf<String, Read<Unit>>()
    private val profileReads = mutableMapOf<String, Read<Unit>>()
    private val locks = mutableMapOf<String, Mutex>()
    private val grants = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val avatarVersions = mutableMapOf<String, Long>()
    private val readers = Semaphore(4)
    private var lastRefresh: Long? = null

    @Volatile private var closed = false

    init {
        for (name in directory?.profiles.orEmpty()) {
            val (summary, detail) = cache?.read(name) ?: continue
            summariesByName[name] = summary
            if (detail != null) detailsByName[name] = detail
            if (summary.hasAvatar) {
                scope.launch {
                    val bitmap = readers.withPermit { withContext(Dispatchers.IO) { cache.avatar(name) } }
                    if (bitmap != null && !closed && avatarVersions[name] == null && summariesByName[name]?.hasAvatar == true) {
                        avatarByName[name] = bitmap
                    }
                }
            }
        }
    }

    private suspend fun <T> shared(
        reads: MutableMap<String, Read<T>>,
        key: String,
        block: suspend () -> T,
    ): T =
        withContext(dispatcher) {
            checkOpen()
            val active =
                reads[key]?.takeIf { it.result.isActive } ?: Read(scope.async(start = CoroutineStart.LAZY) { block() }).also {
                    reads[key] = it
                }
            active.observers++
            try {
                active.result.start()
                active.result.await()
            } finally {
                active.observers--
                if (active.observers == 0) {
                    if (reads[key] === active) reads.remove(key)
                    if (!active.result.isCompleted) active.result.cancel()
                }
            }
        }

    private suspend fun checkOpen() {
        currentCoroutineContext().ensureActive()
        if (closed) throw CancellationException("Bot login ended")
    }

    private suspend fun checkAccess(
        name: String,
        grant: Long?,
    ) {
        checkOpen()
        if (name !in directory?.profiles.orEmpty() || grants[name] != grant) throw BotProfileProblem("此 Bot 已不在可用名单中")
    }

    private fun forget(name: String) {
        accountPreferences?.setApprovalFollow(name, false)
        grants[name] = (grants[name] ?: 0) + 1
        avatarVersions[name] = (avatarVersions[name] ?: 0) + 1
        summariesByName.remove(name)
        detailsByName.remove(name)
        avatarByName.remove(name)
        errorsByName.remove(name)
        avatarErrorsByName.remove(name)
        unavailableRoutes.remove(name)
        cache?.forget(name)
    }

    private fun forgetDirectory() {
        directory?.profiles.orEmpty().forEach(::forget)
        directory = null
        directoryVerified = false
        cache?.forgetDirectory(directoryDenied)
    }

    suspend fun refreshDirectory(): NativeProfileDirectory =
        shared(directoryReads, "directory") {
            try {
                val next = loadDirectory()
                checkOpen()
                (directory?.profiles.orEmpty() - next.profiles.toSet()).forEach(::forget)
                directory = next
                next.summaries.forEach { (name, summary) -> if (name !in summariesByName) publish(summary) }
                directoryVerified = true
                directoryDenied = false
                directoryError = ""
                cache?.saveDirectory(next)
                next
            } catch (e: Exception) {
                checkOpen()
                directoryError = botProfileFeedback(e)
                directoryVerified = false
                if (e is ApiException && e.httpCode == 401) {
                    loginExpired = true
                } else if (e.isBotPermissionDenied()) {
                    directoryDenied = true
                    forgetDirectory()
                }
                throw e
            }
        }

    // Join any read which began before the change, then observe a fresh registry snapshot.
    suspend fun freshDirectory(): NativeProfileDirectory =
        withContext(dispatcher) {
            checkOpen()
            directoryReads["directory"]?.result?.join()
            checkOpen()
            refreshDirectory()
        }

    /** A local choice only needs the permitted directory, including its offline copy. */
    fun avatarGrant(profile: String): Long? =
        if (closed || loginExpired || directoryDenied || profile !in directory?.profiles.orEmpty()) null else grants[profile] ?: 0L

    fun profileGrant(profile: String): Long {
        if (closed || !directoryVerified || profile !in directory?.profiles.orEmpty()) {
            throw BotProfileProblem("目标 Bot 当前不可用。")
        }
        return grants[profile] ?: 0L
    }

    private fun chatAvailable(profile: String): Boolean =
        !closed &&
            !loginExpired &&
            !directoryDenied &&
            profile in directory?.profiles.orEmpty() &&
            profile !in chatUnavailable

    fun canStartChat(profile: String?): Boolean = profile != null && directoryVerified && chatAvailable(profile)

    // An already admitted prompt can finish while the next directory fetch is offline.
    // Removal and re-adding the same name increments its grant and rejects old receipts.
    fun canReceiveChat(
        profile: String,
        grant: Long,
    ): Boolean = chatAvailable(profile) && (grants[profile] ?: 0L) == grant

    suspend fun requireAuthorized(profile: String): NativeProfileDirectory =
        withContext(dispatcher) {
            checkOpen()
            val roster = directory?.takeIf { directoryVerified } ?: refreshDirectory()
            if (profile !in roster.profiles) throw BotProfileProblem("当前 Bot 已不在此服务器的可用名单中")
            roster
        }

    fun reportChatRouteFailure(
        profile: String,
        error: Exception,
        creating: Boolean = false,
    ) {
        if (closed || profile !in directory?.profiles.orEmpty()) return
        val unavailable =
            when (error) {
                is NativeGatewayRpcException ->
                    error.code == 4064 ||
                        error.reason in
                        setOf(
                            "profile_mismatch",
                            "profile_not_found",
                            "profile_unavailable",
                            "runtime_coordination_required",
                        ) ||
                        creating &&
                        (error.code in setOf(-32601, -32602, 4003) || error.reason == "not_found")
                is ApiException -> error.httpCode == 404 || error.httpCode == 405
                else -> false
            }
        if (unavailable) unavailableRoutes[profile] = true
    }

    fun retryChat(profile: String) {
        unavailableRoutes.remove(profile)
    }

    suspend fun refresh(preferred: String? = null) {
        shared(refreshes, "profiles") {
            val roster = refreshDirectory()
            val names = (listOfNotNull(preferred, roster.defaultProfile) + roster.profiles).distinct().filter { it in roster.profiles }
            coroutineScope { names.map { name -> async { readers.withPermit { readProfile(name) } } }.awaitAll() }
            checkOpen()
            lastRefresh = elapsedMillis()
        }
    }

    suspend fun refreshIfStale(preferred: String? = null) =
        withContext(dispatcher) {
            checkOpen()
            val recent = lastRefresh?.let { elapsedMillis() - it < 30_000L } == true
            if (recent && directoryVerified && refreshes["profiles"]?.result?.isActive != true) return@withContext
            refresh(preferred)
        }

    private fun publish(
        summary: BotProfileSummary,
        detail: BotProfileDetails? = detailsByName[summary.name],
    ) {
        val name = summary.name
        val latest = detail?.copy(summary = summary)
        if (summary == summariesByName[name] && latest == detailsByName[name]) return
        summariesByName[name] = summary
        if (latest != null) detailsByName[name] = latest
        cache?.save(summary, latest)
    }

    private suspend fun updateAvatar(
        name: String,
        data: ByteArray?,
        grant: Long?,
    ) {
        val preview = data?.let { withContext(Dispatchers.Default) { botAvatarPreview(it) } }
        checkAccess(name, grant)
        avatarVersions[name] = (avatarVersions[name] ?: 0) + 1
        val previous = avatarByName[name]
        if (previous != null && preview != null && previous.sameAs(preview)) return
        if (cache != null) {
            if (preview == null) {
                cache.publishAvatar(name, null)
            } else {
                val staging = cache.avatarStagingFile()
                try {
                    withContext(Dispatchers.IO) { cache.stageAvatar(staging, preview) }
                    checkAccess(name, grant)
                    cache.publishAvatar(name, staging)
                } finally {
                    cache.discardAvatarStaging(staging)
                }
            }
        }
        if (preview == null) avatarByName.remove(name) else avatarByName[name] = preview
    }

    private suspend fun failure(
        name: String,
        e: Exception,
        grant: Long?,
        avatar: Boolean = false,
    ) {
        if (e is CancellationException) throw e
        checkOpen()
        if (name !in directory?.profiles.orEmpty() || grants[name] != grant) return
        if (e is ApiException && e.httpCode == 401) {
            loginExpired = true
            directoryError = botProfileFeedback(e)
            throw e
        }
        if (e.isBotPermissionDenied()) forget(name)
        val errors = if (avatar) avatarErrorsByName else errorsByName
        errors[name] = botProfileFeedback(e)
    }

    private suspend fun readProfile(name: String) {
        shared(profileReads, name) {
            locks.getOrPut(name) { Mutex() }.withLock {
                val grant = grants[name]
                try {
                    checkAccess(name, grant)
                    val summary =
                        try {
                            client.summary(name)
                        } catch (error: NativeGatewayRpcException) {
                            if (error.code != -32601 && error.reason != "profile_mismatch") throw error
                            summariesByName[name] ?: directory?.summaries?.get(name) ?: BotProfileSummary(name, "", "", false, null, null)
                        }
                    checkAccess(name, grant)
                    publish(summary)
                    errorsByName.remove(name)
                    coroutineScope {
                        launch {
                            try {
                                val bytes = if (summary.hasAvatar) client.avatar(name) else null
                                updateAvatar(name, bytes, grant)
                                avatarErrorsByName.remove(name)
                            } catch (e: Exception) {
                                failure(name, e, grant, avatar = true)
                            }
                        }
                        try {
                            val detail = client.describe(summary)
                            checkAccess(name, grant)
                            publish(summary, detail)
                        } catch (e: Exception) {
                            failure(name, e, grant)
                        }
                    }
                } catch (e: Exception) {
                    failure(name, e, grant)
                }
            }
        }
    }

    private suspend fun target(requested: String?): String {
        val roster = refreshDirectory()
        val name = requested ?: roster.defaultProfile
        if (name !in roster.profiles) throw BotProfileProblem("当前 Bot 已不在此服务器的可用名单中")
        return name
    }

    suspend fun reload(requested: String?): BotProfileDetails =
        withContext(dispatcher) {
            val name = target(requested)
            readProfile(name)
            errorsByName[name]?.let { throw BotProfileProblem(it) }
            detailsByName[name] ?: throw BotProfileProblem("暂时无法读取 Bot 资料")
        }

    private suspend fun <T> editProfile(
        requested: String?,
        operation: suspend (String, Long?) -> T,
    ): T =
        withContext(dispatcher) {
            val name = target(requested)
            locks.getOrPut(name) { Mutex() }.withLock {
                val grant = grants[name]
                checkAccess(name, grant)
                try {
                    operation(name, grant)
                } catch (e: Exception) {
                    if (e.isBotPermissionDenied()) failure(name, e, grant)
                    throw e
                }
            }
        }

    suspend fun approvalMode(
        profile: String,
        desired: BotApprovalMode? = null,
        follow: Boolean = false,
        expectedGrant: Long? = null,
    ): BotApprovalMode =
        withContext(dispatcher) {
            if (desired == null) requireAuthorized(profile) else target(profile)
            if (expectedGrant != null && profileGrant(profile) != expectedGrant) throw BotProfileProblem("目标已变更。")
            val grant = grants[profile]
            locks.getOrPut(profile) { Mutex() }.withLock {
                checkAccess(profile, grant)
                client.approvalMode(profile, desired).also {
                    checkAccess(profile, grant)
                    if (desired != null) accountPreferences?.setApprovalFollow(profile, follow, it)
                }
            }
        }

    suspend fun save(
        requested: String?,
        baseline: BotProfileDetails?,
        field: BotProfileField,
        value: String,
        provider: String,
        confirmed: Boolean,
    ): String? =
        editProfile(requested) { name, grant ->
            if (baseline != null && baseline.summary.name != name) throw BotProfileProblem("Bot 已变更，请重新核对资料")
            val current = client.details(name)
            checkAccess(name, grant)
            publish(current.summary, current)
            val expected = if (field == BotProfileField.Model || field == BotProfileField.Title) value.trim() else value

            fun matches(row: BotProfileDetails) =
                row.fieldText(field) == expected && (field != BotProfileField.Model || row.provider == provider.trim())
            if (matches(current)) return@editProfile null
            if (current.fieldText(field) != baseline?.fieldText(field).orEmpty() ||
                (field == BotProfileField.Model && current.provider != baseline?.provider.orEmpty())
            ) {
                throw BotProfileProblem("服务器资料已有变化，请刷新核对后保存")
            }
            val prompt = client.save(current, field, value, provider, confirmed)
            checkAccess(name, grant)
            if (prompt != null) return@editProfile prompt
            val actual = client.details(name)
            checkAccess(name, grant)
            publish(actual.summary, actual)
            if (!matches(actual)) throw BotProfileProblem("服务器回读与编辑内容不同，请刷新核对")
            errorsByName.remove(name)
            null
        }

    fun close() {
        closed = true
        scope.cancel()
    }

    fun clear() {
        close()
        cache?.clear()
        directory = null
        directoryVerified = false
        directoryError = ""
        directoryDenied = false
        loginExpired = false
        summariesByName.clear()
        detailsByName.clear()
        avatarByName.clear()
        errorsByName.clear()
        avatarErrorsByName.clear()
        unavailableRoutes.clear()
    }
}

internal fun Exception.isBotPermissionDenied(): Boolean =
    (this is ApiException && httpCode in setOf(401, 403)) ||
        (
            this is NativeGatewayRpcException &&
                code == 4003 &&
                reason !in setOf("profile_mismatch", "profile_not_found", "profile_unavailable")
        )
