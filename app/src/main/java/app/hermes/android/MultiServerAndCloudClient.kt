package app.hermes.android

import android.content.res.Resources
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import okhttp3.Authenticator
import okhttp3.CookieJar
import okhttp3.EventListener
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.util.concurrent.TimeUnit

/**
 * One account's transient server list. State is updated on the controller scope's main dispatcher.
 * Forgetting an origin cancels its jobs and retires their authority before removing visible values.
 */
internal class ServerDiscoveryReads(
    private val scope: CoroutineScope,
    private val home: String,
    private val authorized: (Int) -> Boolean,
    private val nativeGeneration: () -> Long,
    private val readHealth: suspend (DashboardServer) -> ServerHealthSnapshot,
    private val readCloud: suspend (Boolean, () -> Unit) -> CloudMachinesSnapshot,
    private val now: () -> Long = { System.nanoTime() / 1_000_000L },
    private val services: (() -> ServiceAvailability)? = null,
    private val resources: (() -> Resources)? = null,
) {
    private enum class Source { Health, Login, Cloud, Agents }

    private data class Key(
        val origin: String,
        val source: Source,
    )

    private data class Owner(
        val auth: Int,
        val generation: Long,
        val authority: ServiceAvailability?,
    )

    private fun capture(auth: Int) = Owner(auth, nativeGeneration(), services?.invoke())

    private data class Directory(
        val owner: Owner? = null,
        val machines: CloudMachinesSnapshot = CloudMachinesSnapshot(),
        val checked: Boolean = false,
        val recheckMachines: Boolean = false,
        val agents: CloudAgentsSnapshot? = null,
        val agentError: String? = null,
        val missingAgentsRetryAtMs: Long? = null,
        val loadingAgents: Boolean = false,
        val access: Any = Any(),
    ) {
        fun contains(
            id: String,
            account: String?,
        ): Boolean = agents != null && hostedCloudItems(machines, agents).any { it.id == id && it.accountId == account }
    }

    // OkHttp's last pre-send check sees one immutable publication. Compose renders that same snapshot.
    @Volatile private var published = Directory()
    private var rendered by mutableStateOf(published)
    private var directoryRevision = 0L
    private var directory: Directory
        get() = rendered
        set(value) {
            directoryRevision++
            published = value
            rendered = value
        }
    private val owner get() = directory.owner
    private val cloudKey = Key(home, Source.Cloud)
    private val agentsKey = Key(home, Source.Agents)
    private var healthEpoch: Long? = null
    private val healthTargets = mutableMapOf<String, ServiceTarget>()
    private val inFlight = mutableMapOf<Key, Job>()
    private val finished = mutableMapOf<Key, Long>()
    val health = mutableStateMapOf<String, ServerHealthSnapshot>()
    val healthChecks = mutableStateMapOf<String, ServerCheck>()
    val loginChecks = mutableStateMapOf<String, ServerCheck>()
    val providers = mutableStateMapOf<String, List<DashboardAuthProviderOption>>()
    val loginErrors = mutableStateMapOf<String, String>()
    val cloud get() = directory.machines
    val cloudChecked get() = directory.checked

    private fun bind(captured: Owner) {
        if (owner != captured) {
            clear()
            directory = Directory(owner = captured)
        }
    }

    private fun <T> read(
        key: Key,
        auth: Int,
        force: Boolean,
        valid: () -> Boolean = { true },
        service: ServiceTarget? = null,
        manual: Boolean = false,
        start: () -> Unit,
        fetch: suspend (() -> Unit) -> T,
        publish: (Result<T>) -> Unit,
    ): Job? {
        if (!authorized(auth)) return null
        val captured = capture(auth)
        bind(captured)
        if (!valid() || key in inFlight) return null
        if (!force && finished[key]?.let { now() - it in 0L until 60_000L } == true) return null
        val observer = if (key.source == Source.Health) services?.invoke() else null
        val epoch = observer?.routeEpoch
        val task =
            scope.launch(start = CoroutineStart.LAZY) {
                val job = currentCoroutineContext().job

                fun current() =
                    job.isActive &&
                        authorized(auth) &&
                        captured == capture(auth) &&
                        (service == null || captured.authority?.isCurrent(service) != false)

                fun guard() {
                    if (!current() || published.owner != captured) {
                        throw CancellationException("登录状态已变化")
                    }
                    if (service != null) captured.authority?.requireRead(service, manual)
                }
                try {
                    if (!current() || !valid()) {
                        if (inFlight[key] === job) {
                            if (!current()) clear() else forget(key.origin)
                        }
                        return@launch
                    }
                    val result: Result<T> =
                        try {
                            guard()
                            Result.success(fetch(::guard))
                        } catch (cancelled: CancellationException) {
                            currentCoroutineContext().ensureActive()
                            if (!current() && inFlight[key] === job) clear()
                            if (cancelled !is TimeoutCancellationException) throw cancelled
                            Result.failure(cancelled)
                        } catch (error: Exception) {
                            Result.failure(error)
                        }
                    if (inFlight[key] !== job) return@launch
                    if (!current()) {
                        clear()
                    } else if (observer != null && (observer !== services?.invoke() || epoch != observer.routeEpoch)) {
                        if (health[key.origin]?.state == ServerHealthState.CHECKING) health.remove(key.origin)
                        healthChecks.remove(key.origin)
                    } else if (!valid()) {
                        forget(key.origin)
                    } else {
                        if (result.isFailure && (key == cloudKey || key == agentsKey)) {
                            finished.remove(key)
                            if (service != null) captured.authority?.recordCloudWait(service, result.exceptionOrNull())
                        } else {
                            finished[key] = now()
                        }
                        publish(result)
                    }
                } finally {
                    if (inFlight[key] === job) {
                        inFlight.remove(key)
                        when (key.source) {
                            Source.Health ->
                                if (healthChecks[key.origin]?.checking == true) {
                                    healthChecks.remove(key.origin)
                                    if (health[key.origin]?.state == ServerHealthState.CHECKING) health.remove(key.origin)
                                }
                            Source.Login -> if (loginChecks[key.origin]?.checking == true) loginChecks.remove(key.origin)
                            Source.Cloud -> if (cloud.loading) directory = directory.copy(machines = cloud.copy(loading = false))
                            Source.Agents -> directory = directory.copy(loadingAgents = false)
                        }
                    }
                }
            }
        if (task.isCancelled) return null
        inFlight[key] = task
        start()
        task.start()
        return task
    }

    /** A fresh authenticated chat may be running a different service version at the same origin. */
    fun reconnect(
        server: DashboardServer,
        auth: Int,
    ) {
        if (!authorized(auth)) return
        val id = server.originKey
        val key = Key(id, Source.Health)
        inFlight.remove(key)?.cancel()
        finished.remove(key)
        val observer = services?.invoke()
        val target = ServiceTarget.health(server)
        // The old version cannot authorize features on a new connection, even during backoff.
        health.remove(id)
        healthChecks.remove(id)
        if (observer != null && observer.shouldCheck(target, manual = true)) observer.forget(target)
        health(listOf(server), auth, force = true)
    }

    fun health(
        servers: List<DashboardServer>,
        auth: Int,
        force: Boolean,
    ) {
        if (!authorized(auth)) return
        val captured = capture(auth)
        bind(captured)
        val observer = services?.invoke()
        if (observer != null && healthEpoch != observer.routeEpoch) {
            healthEpoch = observer.routeEpoch
            healthChecks.clear()
            inFlight.keys.filter { it.source == Source.Health }.forEach { inFlight.remove(it)?.cancel() }
            finished.keys.removeAll { it.source == Source.Health }
            health.keys.filter { health[it]?.state == ServerHealthState.CHECKING }.forEach { health.remove(it) }
        }
        for (server in servers.distinctBy { it.originKey }) {
            val id = server.originKey
            if (Key(id, Source.Health) in inFlight) continue
            val target = ServiceTarget.health(server)
            if (observer != null) {
                val previous = observer.state(target)
                val missing = id !in health && previous.status == ServiceStatus.AVAILABLE
                healthTargets[id] = target
                if (!observer.shouldCheck(target, manual = force || missing)) {
                    if (health[id]?.state == ServerHealthState.CHECKING) health.remove(id)
                    healthChecks[id] = ServerCheck(issue = previous.issue, retryAtMs = previous.retryAtMs)
                    continue
                }
            }
            read(
                Key(id, Source.Health),
                auth,
                force,
                start = {
                    healthChecks[id] = ServerCheck(checking = true)
                    if (id !in health) health[id] = ServerHealthSnapshot(id, ServerHealthState.CHECKING)
                },
                fetch = { readHealth(server) },
            ) { result ->
                val sample = result.getOrNull()?.takeIf { it.originKey == id }
                val state = observer?.state(target)
                healthChecks[id] =
                    if (sample != null) {
                        ServerCheck()
                    } else {
                        ServerCheck(
                            issue = state?.issue ?: result.exceptionOrNull()?.let { transportIssue(it) } ?: ServiceIssue.INVALID_RESPONSE,
                            retryAtMs = state?.retryAtMs,
                        )
                    }
                if (sample != null) {
                    health[id] = sample.copy(checkedAt = System.currentTimeMillis())
                } else if (result.httpCode() in revokedCodes) {
                    health.remove(id)
                } else if (health[id]?.state == ServerHealthState.CHECKING) {
                    health[id] = ServerHealthSnapshot(id, ServerHealthState.UNREACHABLE)
                }
            }
        }
    }

    fun login(
        server: DashboardServer,
        auth: Int,
        force: Boolean,
        valid: () -> Boolean,
        fetch: suspend () -> List<DashboardAuthProviderOption>,
    ) {
        val id = server.originKey
        read(
            Key(id, Source.Login),
            auth,
            force,
            valid,
            start = {
                loginChecks[id] = ServerCheck(checking = true)
                if (loginErrors.remove(id) != null && providers[id].isNullOrEmpty()) providers.remove(id)
            },
            fetch = { fetch() },
        ) { result ->
            val rows = result.getOrNull()
            if (rows != null) {
                loginChecks[id] = ServerCheck()
                providers[id] = rows
            } else {
                val code = result.httpCode()
                val failure = result.exceptionOrNull()
                val issue =
                    when {
                        failure is NativeSignInException && failure.issue != null -> failure.issue
                        code in 400..599 -> httpIssue(code)
                        else -> failure?.let { transportIssue(it) } ?: ServiceIssue.INVALID_RESPONSE
                    }
                loginChecks[id] = ServerCheck(issue = issue, retryAtMs = (failure as? NativeSignInException)?.retryAtMs)
                if (code in revokedCodes || providers[id].isNullOrEmpty()) {
                    providers[id] = emptyList()
                    loginErrors[id] =
                        when (code) {
                            401, 403 -> "当前服务器不允许登录"
                            404, 405, 501 -> "此服务器不支持手机登录"
                            else -> resources?.invoke()?.let { connectionProblem(it, issue) } ?: issue.name
                        }
                }
            }
        }
    }

    fun cloud(
        refresh: Boolean,
        auth: Int,
        force: Boolean,
        unauthorized: (Int) -> Unit,
    ): Job? =
        read(
            cloudKey,
            auth,
            force || refresh,
            service =
                services?.invoke()?.run {
                    if (refresh) rest("/api/cloud/machines/refresh", "POST") else rest("/api/cloud/machines")
                },
            manual = refresh,
            start = { directory = directory.copy(machines = cloud.copy(loading = true, error = null)) },
            fetch = { check -> readCloud(refresh, check) },
        ) { result ->
            val code = result.httpCode()
            if (code == 401 || code == 403) {
                denyCloud(cloudKey, code, auth, unauthorized)
                return@read
            }
            // An older service may support the list but not the separate refresh command.
            val missing = result.missingCloudEndpoint()
            val knownAbsent = cloudChecked && !cloud.supported
            val wait = if (missing) result.exceptionOrNull().cloudRetryHint(now(), resources?.invoke()) else null
            val machines =
                result.getOrNull() ?: when {
                    missing && (!refresh || knownAbsent) ->
                        CloudMachinesSnapshot(error = wait)
                    missing ->
                        cloud.copy(
                            loading = false,
                            error = "服务器不支持主动刷新。${wait ?: "重新打开列表可读取云主机"}",
                        )
                    else -> {
                        val problem = result.cloudProblem(if (refresh) "暂时无法刷新云主机" else "暂时无法读取云主机")
                        cloud.copy(
                            supported = !knownAbsent,
                            loading = false,
                            error = problem,
                        )
                    }
                }
            directory =
                directory.copy(
                    machines = machines,
                    checked = result.isSuccess || (missing && !refresh) || knownAbsent,
                    recheckMachines = knownAbsent && result.isFailure && (refresh || !missing),
                )
        }

    // The authenticated transport normally publishes this wait. A delegated read may only return the typed failure.
    private fun ServiceAvailability.recordCloudWait(
        target: ServiceTarget,
        error: Throwable?,
    ) {
        // Login renewal owns a different cooldown, even when it failed during a Cloud request.
        if (error !is ApiException || error is AuthRefreshBackoffApiException) return
        val code = error.httpCode
        if (!cloudWaitStatus(code)) return
        val delay = retryAfterMillis(error.retryAfterHeader, null)?.takeIf { it > 0L }
        if (code != 429 && delay == null) return
        if (isServerDelayed(target) || state(target).issue == ServiceIssue.RATE_LIMITED && remainingRetryAfterMs(target) != null) return
        // Preserve the exact missing-route classification when a delegated read carries its own wait.
        begin(target).failure(httpIssue(code), delay)
    }

    private fun Result<*>.cloudProblem(message: String): String {
        val failure = exceptionOrNull()
        val res = resources?.invoke()
        val hint = failure.cloudRetryHint(now(), res)
        return when {
            failure is AuthRefreshBackoffException || failure is AuthRefreshBackoffApiException ->
                "暂时无法续期登录，${hint ?: "请稍后重试"}"
            failure is UnknownCloudAccount -> cloudNotice(failure.message, hint)
            hint != null -> "$message，$hint"
            failure is ServiceReadDeferred -> res?.let { connectionProblem(it, failure.issue) } ?: failure.issue.name
            else -> "$message，请稍后刷新"
        }
    }

    private fun denyCloud(
        source: Key?,
        code: Int,
        auth: Int,
        unauthorized: (Int) -> Unit,
    ) {
        val notice = if (code == 401) "请重新登录后查看云主机" else "当前账号无权查看云主机"
        directory = Directory(owner, CloudMachinesSnapshot(supported = true, error = notice), checked = true)
        // Both endpoints can supply the same rows. A stale sibling must not restore a denied list.
        if (source != cloudKey) inFlight.remove(cloudKey)?.cancel()
        if (source != agentsKey) inFlight.remove(agentsKey)?.cancel()
        if (code == 401) unauthorized(auth)
    }

    /** A page borrows existing reads but can stop only the jobs it started. */
    inner class CloudPage(
        private val auth: Int,
        private val valid: () -> Boolean,
        private val unauthorized: (Int) -> Unit,
        private val fetch: suspend (() -> Unit) -> CloudAgentsSnapshot,
    ) {
        private val captured = capture(auth)
        private var machinesJob: Job? = null
        private var agentsJob: Job? = null
        private val agentsTarget = captured.authority?.rest("/api/cloud/agents")
        private var waiting by mutableStateOf<Job?>(null)

        @Volatile private var closed = false
        private var requested by mutableStateOf(false)
        private var stoppedAt by mutableStateOf<Long?>(null)

        // A later update from a different page, especially a denial, supersedes our local stop notice.
        val stopped get() = visible && stoppedAt == directoryRevision

        private fun current() =
            !closed &&
                valid() &&
                authorized(auth) &&
                captured == capture(auth) &&
                (agentsTarget == null || captured.authority?.isCurrent(agentsTarget) != false)

        private val visible get() = current() && captured == owner

        // The page shows one notice. Derive it from both current results, in either completion order.
        private fun notice(agentError: String? = null): String? {
            if (agentError == null && cloud.error == null) return null
            val agents = directory.agents
            val status =
                when {
                    agents?.supported == true && agents.agents.isEmpty() && directory.agentError == null -> "暂无已关联的 Hermes Cloud 实例"
                    cloudChecked && !cloud.supported && agents?.supported == false -> "上次检查时未启用云主机发现"
                    else -> null
                }
            return cloudNotice(status, agentError, cloud.error)
        }

        val machines get() =
            when {
                !visible -> CloudMachinesSnapshot()
                directory.agents == null && cloud.machines.isNotEmpty() ->
                    cloud.copy(machines = emptyList(), error = notice(directory.agentError))
                cloud.error != null -> cloud.copy(error = notice(directory.agentError))
                else -> cloud
            }
        val instances get() =
            if (visible) {
                (directory.agents ?: CloudAgentsSnapshot()).copy(error = directory.agentError?.let(::notice))
            } else {
                CloudAgentsSnapshot()
            }
        val loading get() = current() && (!requested || (visible && (waiting != null || cloud.loading || directory.loadingAgents)))
        val sharedLoading get() = requested && loading && !canStop
        val canStop get() =
            visible &&
                (
                    waiting != null ||
                        (cloud.loading && inFlight[cloudKey] === machinesJob) ||
                        (directory.loadingAgents && inFlight[agentsKey] === agentsJob)
                )

        fun stillListed(
            agentId: String,
            accountId: String?,
        ) = visible && directory.contains(agentId, accountId)

        suspend fun <T> perform(
            operation: CloudOperation,
            agentId: String,
            accountId: String?,
            accepted: (T) -> Boolean,
            selected: () -> Boolean = { true },
            send: suspend (() -> Unit) -> T,
        ): Result<T> =
            try {
                if (!visible) throw CancellationException("登录状态已变化")
                if (!cloudAgentIdPattern.matches(agentId) || agentId == "." || agentId == "..") {
                    throw ApiException("云端代理标识无效")
                }
                val access = directory.access
                val job = currentCoroutineContext().job
                val action = if (operation == CloudOperation.Wake) "start" else "connect"
                val target = captured.authority?.rest("/api/cloud/agents/$agentId/$action", "POST", subject = cloudAccountScope(accountId))

                fun guard() {
                    val snapshot = published
                    if (!job.isActive ||
                        closed ||
                        !valid() ||
                        !authorized(auth) ||
                        snapshot.access !== access ||
                        captured != capture(auth) ||
                        !selected() ||
                        !snapshot.contains(agentId, accountId)
                    ) {
                        throw CancellationException("云端实例或连接已变化")
                    }
                    if (target != null) captured.authority.requireRead(target, manual = true)
                }

                guard()
                val result =
                    try {
                        send(::guard)
                    } catch (failure: Exception) {
                        currentCoroutineContext().ensureActive()
                        if (failure is CancellationException && failure !is TimeoutCancellationException) throw failure
                        if (!visible || directory.access !== access) throw CancellationException("登录状态已变化")
                        val code = (failure as? ApiException)?.httpCode ?: 0
                        if (code == 401 || code == 403) {
                            denyCloud(null, code, auth, unauthorized)
                            throw failure
                        }
                        if (target != null) captured.authority.recordCloudWait(target, failure)
                        if (!selected()) throw CancellationException("已改选连接")
                        throw cloudActionFailure(operation, failure)
                    }
                // A newer list can remove a row while an already submitted operation is in flight.
                // Check ownership again, but keep the server's receipt separate from permission to navigate.
                currentCoroutineContext().ensureActive()
                if (!visible || directory.access !== access || !selected()) throw CancellationException("连接已变化")
                if (!accepted(result)) throw ApiException("云端未接受${operation.title}请求，请刷新云主机核对状态")
                Result.success(result)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                Result.failure(failure)
            }

        fun refresh(
            includeMachines: Boolean,
            afterAction: Boolean = false,
        ) {
            if (!current()) return
            bind(captured)
            if (afterAction) release() else cancelWaiting()
            val access = directory.access
            requested = true
            stoppedAt = null
            val manual = includeMachines && !afterAction
            if (manual) cloud(true, auth, true, unauthorized)?.let { machinesJob = it }
            if (!current() || directory.access !== access) return
            val previous =
                if (afterAction) {
                    listOfNotNull(inFlight[agentsKey], inFlight[cloudKey]?.takeIf { directory.agents == CloudAgentsSnapshot() })
                } else {
                    emptyList()
                }
            if (previous.isEmpty()) {
                readAgents(manual, afterAction)
            } else {
                val pending =
                    scope.launch(start = CoroutineStart.LAZY) {
                        try {
                            previous.forEach { it.join() }
                            if (current() && directory.access === access) readAgents(manual = false, afterAction = true)
                        } finally {
                            if (waiting === currentCoroutineContext().job) waiting = null
                        }
                    }
                if (!pending.isCancelled) {
                    waiting = pending
                    pending.start()
                }
            }
        }

        private fun readAgents(
            manual: Boolean,
            afterAction: Boolean,
        ) {
            // A successful list on reopen supersedes an earlier refresh warning, never a concurrent one.
            val previousWarning = cloud.takeIf { !manual && !it.loading && it.error != null }
            agentsJob =
                read(
                    agentsKey,
                    auth,
                    force = true,
                    service = agentsTarget,
                    manual = manual,
                    start = { directory = directory.copy(loadingAgents = true) },
                    fetch = { guard ->
                        val result = cancellableRunCatching { fetch(guard) }
                        if (afterAction && result.missingAgents()) inFlight[cloudKey]?.join()
                        result.getOrThrow()
                    },
                ) { result ->
                    val code = result.httpCode()
                    if (code == 401 || code == 403) {
                        denyCloud(agentsKey, code, auth, unauthorized)
                        return@read
                    }
                    val unsupported = result.missingAgents()
                    // Only reuse a rejected response during the exact cooldown of a confirmed 404.
                    val missingUntil =
                        if (unsupported && code == 404 && agentsTarget != null) {
                            captured.authority?.state(agentsTarget)?.retryAtMs
                        } else if (unsupported && result.exceptionOrNull() is ServiceReadDeferred) {
                            directory.missingAgentsRetryAtMs
                        } else {
                            null
                        }
                    val updated = directory.copy(missingAgentsRetryAtMs = missingUntil)
                    directory =
                        when {
                            unsupported -> updated.copy(agents = CloudAgentsSnapshot(), agentError = null)
                            result.isSuccess ->
                                updated.copy(
                                    agents = result.getOrThrow(),
                                    agentError = null,
                                    machines = if (previousWarning === cloud) cloud.copy(error = null) else cloud,
                                )
                            else -> updated.copy(agentError = result.cloudProblem("暂时无法读取云端实例"))
                        }
                    // A manual refresh already requested the machines endpoint. Never race it with a second request.
                    // Reopening can discover a newly available GET even when POST is still unsupported.
                    if (unsupported && !manual && (!cloudChecked || directory.recheckMachines || afterAction)) {
                        cloud(false, auth, afterAction, unauthorized)?.let { machinesJob = it }
                    }
                } ?: agentsJob
        }

        private fun Result<*>.missingAgents(): Boolean {
            if (missingCloudEndpoint()) return true
            val deferred = exceptionOrNull() as? ServiceReadDeferred ?: return false
            if (directory.agents != CloudAgentsSnapshot()) return false
            if (deferred.issue == ServiceIssue.UNSUPPORTED) return true
            return deferred.issue == ServiceIssue.REJECTED &&
                deferred.retryAtMs != null &&
                deferred.retryAtMs == directory.missingAgentsRetryAtMs
        }

        suspend fun awaitRefresh() {
            // A second instance can replace our read before the first instance's status is known.
            while (!closed && !stopped) {
                val active = listOfNotNull(waiting, agentsJob, machinesJob).firstOrNull { it.isActive } ?: return
                active.join()
                if (active.isCancelled) kotlinx.coroutines.yield()
            }
        }

        fun stop() {
            if (!canStop) return
            release()
            stoppedAt = directoryRevision.takeUnless { loading }
        }

        private fun cancelWaiting() {
            waiting?.cancel()
            waiting = null
        }

        private fun release() {
            cancelWaiting()
            if (machinesJob != null && inFlight[cloudKey] === machinesJob) {
                inFlight.remove(cloudKey)?.cancel()
                directory = directory.copy(machines = cloud.copy(loading = false))
            }
            if (agentsJob != null && inFlight[agentsKey] === agentsJob) {
                inFlight.remove(agentsKey)?.cancel()
                directory = directory.copy(loadingAgents = false)
            }
        }

        fun close() {
            closed = true
            release()
        }
    }

    fun forget(origin: String) {
        healthTargets.remove(origin)?.let { services?.invoke()?.forget(it) }
        for (source in Source.entries) {
            val key = Key(origin, source)
            finished.remove(key)
            inFlight.remove(key)?.cancel()
        }
        health.remove(origin)
        healthChecks.remove(origin)
        loginChecks.remove(origin)
        providers.remove(origin)
        loginErrors.remove(origin)
        if (origin == home) directory = Directory(owner)
    }

    fun clear() {
        val old = inFlight.values.toList()
        inFlight.clear()
        old.forEach { it.cancel() }
        finished.clear()
        healthTargets.clear()
        directory = Directory()
        health.clear()
        healthChecks.clear()
        loginChecks.clear()
        providers.clear()
        loginErrors.clear()
    }

    private fun Result<*>.missingCloudEndpoint() = exceptionOrNull() !is UnknownCloudAccount && httpCode() in unsupportedCodes

    private fun Result<*>.httpCode() =
        when (val error = exceptionOrNull()) {
            is ApiException -> error.httpCode
            is NativeSignInException -> error.httpCode
            else -> 0
        }

    private companion object {
        val unsupportedCodes = setOf(404, 405, 501)
        val revokedCodes = unsupportedCodes + setOf(401, 403)
    }
}

internal enum class CloudOperation(
    val title: String,
) {
    Wake("唤醒"),
    Connect("连接"),
}

private fun Throwable?.cloudRetryHint(
    now: Long,
    resources: Resources?,
): String? {
    if (resources == null) return null
    return when (this) {
        is ServiceReadDeferred -> serverRetryHint(resources, retryAtMs, now)
        is AuthRefreshBackoffApiException -> serverRetryHint(resources, retryAfterMs, 0L)
        is AuthRefreshBackoffException -> serverRetryHint(resources, retryAfterMs, 0L)
        is ApiException -> serverRetryHint(resources, retryAfterMillis(retryAfterHeader, null), 0L)
        else -> null
    }
}

private fun cloudNotice(vararg parts: String?): String =
    parts
        .mapNotNull { it?.trimEnd('。')?.takeIf(String::isNotBlank) }
        .distinct()
        .joinToString("。")

internal fun Throwable.cloudActionProblem(
    resources: Resources,
    operation: CloudOperation,
    now: Long = System.nanoTime() / 1_000_000L,
): String {
    val hint = cloudRetryHint(now, resources)
    return when {
        this is AuthRefreshBackoffApiException || this is AuthRefreshBackoffException ->
            "暂时无法续期登录，未发送${operation.title}请求。${hint ?: "请稍后重试"}"
        this is ServiceReadDeferred ->
            "未发送${operation.title}请求。${hint ?: connectionProblem(resources, issue)}"
        this is ApiException && httpCode == 429 -> "云端请求过于频繁，${operation.title}请求未获接受。${hint ?: "请稍后重试"}"
        else -> cloudNotice(message ?: "${operation.title}云端实例失败", hint)
    }
}

private fun cloudActionFailure(
    operation: CloudOperation,
    failure: Exception,
): Exception {
    when (failure) {
        is ServiceReadDeferred, is AuthRefreshBackoffApiException -> return failure
        is AuthRefreshBackoffException -> return AuthRefreshBackoffApiException(failure)
        is AuthRefreshBackoffIOException -> return failure.toApiException()
        is DeferredServiceReadIOException -> return failure.deferred
        is IllegalArgumentException -> return ApiException("云端代理标识无效")
    }
    val api = failure as? ApiException
    val code = api?.httpCode ?: 0
    if (code == 501 || (code in 400..499 && code != 408)) return failure
    return ApiException(
        "未收到云端${operation.title}结果，请先刷新云主机核对状态",
        httpCode = code,
        maybeAccepted = true,
        retryAfterHeader = api?.retryAfterHeader,
    )
}

internal fun hostedCloudItems(
    machines: CloudMachinesSnapshot,
    agents: CloudAgentsSnapshot,
): List<CloudAgentItem> =
    if (agents.supported || agents.agents.isNotEmpty()) {
        agents.agents
    } else {
        machines.machines.map { m ->
            CloudAgentItem(
                id = m.id,
                name = m.name,
                status = m.status,
                dashboardUrl = m.dashboardUrl,
                accountId = m.account?.id,
                asleep = m.asleep,
                isSelf = m.isSelf,
                isCloudManaged = true,
            )
        }
    }

private const val HEALTH_PROBE_TIMEOUT_SECONDS = 3L
private const val MAX_STATUS_HTTP_BYTES: Long = 256L * 1024L
private const val MAX_CLOUD_HTTP_BYTES: Long = 1024L * 1024L

private val cloudSkippedResponseKeys: Set<String> =
    setOf(
        "token",
        "access_token",
        "refresh_token",
        "api_key",
        "ssh_key",
        "private_key",
        "secret",
        "password",
        "credentials",
        "connect_token",
    )

private val statusSkippedResponseKeys: Set<String> =
    setOf(
        "token",
        "secret",
        "password",
        "api_key",
        "cookie",
    )

/**
 * Anonymous, credential-free 3-second health probe (`GET /api/status`, `CookieJar.NO_COOKIES`).
 * Projects ONLY `{ok, version, gateway_running, gateway_state, overall}` plus observed latency.
 * When [probeTransportFor] is supplied, it resolves an isolated transport per target origin.
 */
internal suspend fun probeServerHealth(
    server: DashboardServer,
    transport: OkHttpClient,
    observation: ServiceObservation? = null,
    probeTransportFor: ((HttpUrl) -> OkHttpClient)? = null,
): ServerHealthSnapshot {
    val resolvedTransport = probeTransportFor?.invoke(server.origin) ?: transport
    val probeClient =
        resolvedTransport
            .newBuilder()
            .apply {
                interceptors().clear()
                networkInterceptors().clear()
            }.cookieJar(CookieJar.NO_COOKIES)
            .authenticator(Authenticator.NONE)
            .proxyAuthenticator(Authenticator.NONE)
            .eventListener(EventListener.NONE)
            .cache(null)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .connectTimeout(HEALTH_PROBE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .readTimeout(HEALTH_PROBE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .callTimeout(HEALTH_PROBE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .build()
    val url = requireNotNull(server.origin.resolve("/api/status"))
    val request =
        Request
            .Builder()
            .url(url)
            .header("Accept", "application/json")
            .header("Cache-Control", "no-store")
            .get()
            .build()
    val startedNs = System.nanoTime()
    val callerContext = currentCoroutineContext()
    val statusJson =
        try {
            probeClient.newCall(request).awaitResponse(
                onFailure = { e ->
                    if (!callerContext.isActive) {
                        observation?.abandon()
                    } else {
                        observation?.failure(transportIssue(e) ?: ServiceIssue.CONNECTION)
                    }
                    e
                },
            ) { response ->
                try {
                    if (response.code != 200) throw ApiException("暂时无法检查连接", response.code)
                    val source = response.body.source()
                    if (response.body.contentLength() > MAX_STATUS_HTTP_BYTES || source.request(MAX_STATUS_HTTP_BYTES + 1)) {
                        throw ApiException("暂时无法检查连接", 502)
                    }
                    val raw =
                        Charsets.UTF_8
                            .newDecoder()
                            .decode(ByteBuffer.wrap(source.readByteArray()))
                            .toString()
                    StrictJsonReader(raw, skipKeys = statusSkippedResponseKeys).read() as? JSONObject
                        ?: throw ApiException("暂时无法检查连接", 502)
                } catch (cancelled: CancellationException) {
                    observation?.abandon()
                    throw cancelled
                } catch (error: Exception) {
                    if (!callerContext.isActive) {
                        observation?.abandon()
                    } else if (response.code != 200) {
                        observation?.httpFailure(response)
                    } else {
                        val issue = if (error is IOException) transportIssue(error, opened = true) else null
                        observation?.failure(issue ?: ServiceIssue.INVALID_RESPONSE)
                    }
                    throw error
                }
            }
        } catch (cancelled: CancellationException) {
            observation?.abandon()
            throw cancelled
        }
    val latencyMs = ((System.nanoTime() - startedNs) / 1_000_000L).coerceAtLeast(0L)
    val sample = projectServerHealth(server.originKey, statusJson, latencyMs)
    when (sample.state) {
        ServerHealthState.HEALTHY -> observation?.success()
        ServerHealthState.GATEWAY_STOPPED -> observation?.partial(ServiceIssue.GATEWAY_STOPPED)
        ServerHealthState.DEGRADED -> observation?.partial(ServiceIssue.SERVER)
        ServerHealthState.UNREACHABLE -> observation?.failure(ServiceIssue.SERVER)
        else -> observation?.unknown()
    }
    return sample
}

internal fun projectServerHealth(
    originKey: String,
    json: JSONObject,
    latencyMs: Long,
): ServerHealthSnapshot {
    val version = (json.opt("version") as? String)?.trim()?.takeIf { it.isNotEmpty() }?.take(64)
    val ok = json.opt("ok") as? Boolean
    val gatewayRunning = json.opt("gateway_running") as? Boolean
    val gatewayState = (json.opt("gateway_state") as? String)?.trim()?.lowercase().orEmpty()
    val overall = (json.opt("overall") as? String)?.trim()?.lowercase().orEmpty()
    val stopped = gatewayState in setOf("stopped", "offline", "down", "inactive") || overall == "gateway_stopped"
    val state =
        when {
            gatewayRunning == false -> ServerHealthState.GATEWAY_STOPPED
            stopped && gatewayRunning == true -> ServerHealthState.DEGRADED
            stopped -> ServerHealthState.GATEWAY_STOPPED
            overall == "degraded" || gatewayState in setOf("degraded", "error") -> ServerHealthState.DEGRADED
            ok == false -> ServerHealthState.UNREACHABLE
            ok == true || gatewayRunning == true || overall in setOf("ok", "healthy") -> ServerHealthState.HEALTHY
            else -> ServerHealthState.UNKNOWN
        }
    val degraded = overall == "degraded" || gatewayState in setOf("degraded", "error")
    val webappConnected = ok == true && gatewayRunning == false && !stopped && !degraded
    return ServerHealthSnapshot(
        originKey = originKey,
        state = state,
        version = version,
        latencyMs = latencyMs,
        webappConnected = webappConnected,
    )
}

internal const val HERMES_CLOUD_MANAGED_REASON = "cloud-managed"

private val hermesCloudHostSuffixes =
    listOf(
        ".agents.nousresearch.com",
        ".agents.staging-nousresearch.com",
    )

/**
 * Mirrors upstream `apps/shared/src/hermes-cloud.ts::isHermesCloudUrl`.
 * Cloud-managed hosts update via container image replacement, never via `hermes update`.
 */
internal fun isHermesCloudUrl(url: String?): Boolean {
    if (url.isNullOrBlank()) return false
    val parsed = (parseDashboardServer(url.trim()) as? DashboardServerInput.Valid)?.server ?: return false
    val host = parsed.origin.host.lowercase()
    return hermesCloudHostSuffixes.any { suffix -> host.endsWith(suffix) }
}

private class UnknownCloudAccount(
    wait: String?,
) : ApiException("当前云账号已变化，请刷新云主机", 404, retryAfterHeader = wait)

private fun Response.unknownCloudAccount(): Boolean {
    if (code != 404) return false
    return try {
        val bytes = peekBody(4097L).bytes()
        if (bytes.size > 4096) return false
        val detail = (StrictJsonReader(bytes.decodeToString(throwOnInvalidSequence = true)).read() as? JSONObject)?.optJSONObject("detail")
        detail?.opt("code") == "unknown_account"
    } catch (_: IOException) {
        false
    } catch (_: JSONException) {
        false
    } catch (_: IllegalArgumentException) {
        false
    }
}

internal val cloudAgentIdPattern = Regex("^[A-Za-z0-9._-]{1,128}$")

internal fun validateCloudAgentId(agentId: String): String {
    val trimmed = agentId.trim()
    require(cloudAgentIdPattern.matches(trimmed) && trimmed != "." && trimmed != "..") {
        "云端代理标识无效"
    }
    return trimmed
}

/**
 * Hermes Cloud & Saved Gateways client (upstream `v1.0.8` `hermes_cli/web_routers/cloud.py`
 * and `gateway_connections*.py`):
 * - Cloud discovery: `GET /api/cloud/machines`, `POST /api/cloud/machines/refresh`, `GET /api/cloud/agents`
 * - Explicit user-initiated Cloud lifecycle: `POST /api/cloud/agents/{id}/start`, `/connect`, `/token`
 * - Saved Gateways CRUD bridge: [savedGateways] -> `/api/gateway-connections/{path}`
 *
 * Secret redaction: discovery payloads strip all credential keys via [StrictJsonReader].
 * Only explicit [mintCloudAgentToken] reads the scoped short-lived pass into a redacted-`toString()` wrapper.
 */
internal class MultiServerAndCloudClient(
    private val origin: HttpUrl,
    private val authenticatedClient: OkHttpClient,
) {
    init {
        require(origin.isHttps && origin.encodedPath == "/" && origin.query == null && origin.fragment == null)
        require(origin.username.isEmpty() && origin.password.isEmpty())
    }

    private val machinesEndpoint = requireNotNull(origin.resolve("/api/cloud/machines"))
    private val refreshEndpoint = requireNotNull(origin.resolve("/api/cloud/machines/refresh"))
    private val agentsEndpoint = requireNotNull(origin.resolve("/api/cloud/agents"))
    private val http =
        authenticatedClient
            .newBuilder()
            .cache(null)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .callTimeout(15, TimeUnit.SECONDS)
            .build()

    fun savedGateways(probeTransport: OkHttpClient = authenticatedClient): GatewayConnectionClient =
        GatewayConnectionClient(origin, authenticatedClient, probeTransport)

    suspend fun fetchCloudMachines(
        refresh: Boolean = false,
        beforeSend: () -> Unit = {},
    ): CloudMachinesSnapshot = fetchCloudMachines(refresh = refresh, accountId = null, beforeSend = beforeSend)

    suspend fun fetchCloudMachines(
        refresh: Boolean,
        accountId: String?,
        beforeSend: () -> Unit = {},
    ): CloudMachinesSnapshot {
        val url = if (refresh) refreshEndpoint else machinesEndpoint
        val method = if (refresh) "POST" else "GET"
        val payload =
            if (refresh && !accountId.isNullOrBlank()) {
                JSONObject().put("accountId", accountId.trim()).toString()
            } else if (refresh) {
                "{}"
            } else {
                null
            }
        return projectCloudMachines(executeStrictJson(url, method, payload, cloudSkippedResponseKeys, beforeSend))
    }

    suspend fun fetchCloudAgents(
        org: String? = null,
        account: String? = null,
        beforeSend: () -> Unit = {},
    ): CloudAgentsSnapshot {
        val url =
            agentsEndpoint
                .newBuilder()
                .apply {
                    org?.trim()?.takeIf { it.isNotEmpty() }?.let { addQueryParameter("org", it) }
                    account?.trim()?.takeIf { it.isNotEmpty() }?.let { addQueryParameter("account", it) }
                }.build()
        return projectCloudAgents(executeStrictJson(url, "GET", null, cloudSkippedResponseKeys, beforeSend))
    }

    suspend fun startCloudAgent(
        agentId: String,
        account: String? = null,
        beforeSend: () -> Unit = {},
    ): CloudAgentActionResult {
        val safeId = validateCloudAgentId(agentId)
        val url = cloudAgentEndpoint(safeId, "start", account)
        val parsed = executeStrictJson(url, "POST", "{}", cloudSkippedResponseKeys, beforeSend)
        return projectCloudAgentAction(safeId, parsed)
    }

    suspend fun connectCloudAgent(
        agentId: String,
        account: String? = null,
        beforeSend: () -> Unit = {},
    ): CloudAgentConnectResult {
        val safeId = validateCloudAgentId(agentId)
        val url = cloudAgentEndpoint(safeId, "connect", account)
        val parsed = executeStrictJson(url, "POST", "{}", cloudSkippedResponseKeys, beforeSend)
        return projectCloudAgentConnect(safeId, parsed, accountId = account?.trim()?.takeIf { it.isNotEmpty() })
    }

    /**
     * Explicit user-initiated short-lived machine access pass (`POST /api/cloud/agents/{id}/token`).
     * The returned [CloudAgentTokenResult] never includes raw token material in [CloudAgentTokenResult.toString].
     */
    suspend fun mintCloudAgentToken(
        agentId: String,
        account: String? = null,
        actorType: String? = null,
        beforeSend: () -> Unit = {},
    ): CloudAgentTokenResult {
        val safeId = validateCloudAgentId(agentId)
        val url = cloudAgentEndpoint(safeId, "token", account)
        val payload =
            JSONObject()
                .apply {
                    actorType?.trim()?.takeIf { it.isNotEmpty() }?.let { put("actorType", it) }
                }.toString()
        val parsed = executeStrictJson(url, "POST", payload, tokenResponseSkippedKeys, beforeSend)
        return projectCloudAgentToken(safeId, parsed)
    }

    private fun cloudAgentEndpoint(
        safeId: String,
        action: String,
        account: String?,
    ): HttpUrl =
        origin
            .newBuilder()
            .addPathSegments("api/cloud/agents")
            .addPathSegment(safeId)
            .addPathSegment(action)
            .apply {
                account?.trim()?.takeIf { it.isNotEmpty() }?.let { addQueryParameter("account", it) }
            }.build()

    private suspend fun executeStrictJson(
        url: HttpUrl,
        method: String,
        jsonBody: String?,
        skipKeys: Set<String>,
        beforeSend: () -> Unit,
    ): Any {
        val write = method != "GET"
        val body =
            if (write) {
                OneShotRequestBody((jsonBody ?: "{}").encodeToByteArray(), "application/json".toMediaType())
            } else {
                null
            }
        val request =
            Request
                .Builder()
                .url(url)
                .header("Accept", "application/json")
                .header("Cache-Control", "no-store")
                .method(method, body)
                .tag(NativeWriteGuard::class.java, NativeWriteGuard(beforeSend))
                .build()
        beforeSend()
        return http.newCall(request).awaitResponse(
            onFailure = { failure ->
                if (failure is AuthRefreshBackoffException) {
                    AuthRefreshBackoffApiException(failure)
                } else {
                    ApiException("无法连接云端发现服务", retryable = true)
                }
            },
        ) { response ->
            try {
                if (!response.isSuccessful) {
                    val wait = dateAdjustedRetryAfterHeader(response.header("Retry-After"), response.header("Date"))
                    if (response.unknownCloudAccount()) throw UnknownCloudAccount(wait)
                    throw ApiException(
                        httpMessage(response.code),
                        httpCode = response.code,
                        retryable = response.code == 429 || (response.code in 500..599 && response.code != 501),
                        retryAfterHeader = wait,
                    )
                }
                val source = response.body.source()
                if (response.body.contentLength() > MAX_CLOUD_HTTP_BYTES || source.request(MAX_CLOUD_HTTP_BYTES + 1)) {
                    throw ApiException("云端机器列表超过 1 MiB 上限", 503, retryable = true)
                }
                val raw =
                    Charsets.UTF_8
                        .newDecoder()
                        .decode(ByteBuffer.wrap(source.readByteArray()))
                        .toString()
                StrictJsonReader(raw, skipKeys = skipKeys).read()
            } catch (error: ApiException) {
                throw error
            } catch (error: Exception) {
                when (error) {
                    is JSONException,
                    is IllegalArgumentException,
                    is CharacterCodingException,
                    -> throw ApiException("云端机器数据格式无效", 502)
                    is IOException -> throw ApiException("读取云端机器响应失败", 503, retryable = true)
                    else -> throw error
                }
            }
        }
    }

    private companion object {
        val tokenResponseSkippedKeys: Set<String> =
            setOf(
                "refresh_token",
                "api_key",
                "ssh_key",
                "private_key",
                "secret",
                "password",
                "credentials",
            )
    }
}

private fun invalidCloudData(): Nothing = throw ApiException("无法识别云端机器目录", 502)

private fun JSONObject.cloudId(field: String): String? =
    (opt(field) as? String)?.takeIf { it.isNotBlank() && it.length <= 256 && it == it.trim() && it.none(Char::isISOControl) }

internal fun projectCloudMachines(parsed: Any): CloudMachinesSnapshot {
    if (parsed is JSONObject && ((parsed.has("ok") && parsed.opt("ok") != true) || !parsed.isNull("error"))) invalidCloudData()
    if (parsed !is JSONObject || !parsed.has("accounts")) {
        val legacy =
            when (parsed) {
                is JSONArray -> parsed
                is JSONObject -> parsed.optJSONArray("machines") ?: parsed.optJSONArray("items") ?: invalidCloudData()
                else -> invalidCloudData()
            }
        return CloudMachinesSnapshot(supported = true, machines = readCloudMachines(legacy, null))
    }
    val rows = parsed.optJSONArray("accounts") ?: invalidCloudData()
    val groups = mutableListOf<CloudAccountSummary>()
    val machines = mutableListOf<CloudMachineItem>()
    val seen = mutableSetOf<String>()
    var incomplete = false
    for (i in 0 until rows.length()) {
        try {
            val group = rows.optJSONObject(i) ?: invalidCloudData()
            val account = group.optJSONObject("account") ?: invalidCloudData()
            val id = account.cloudId("id") ?: invalidCloudData()
            if (!seen.add(id)) invalidCloudData()
            val label =
                sanitizeFreeTextHostPaths((account.opt("label") as? String).orEmpty())
                    .take(80)
                    .ifBlank { "云账号 ${i + 1}" }
            val notice =
                when {
                    group.opt("state") == "loading" -> "正在读取机器目录"
                    group.opt("state") == "error" -> "机器目录读取失败"
                    group.opt("state") != "ready" -> "目录状态待确认"
                    account.opt("canConnect") != true -> "当前账号无连接权限"
                    !group.isNull("errorCode") -> "登录或权限需要重新核对"
                    else -> null
                }
            val summary = CloudAccountSummary(id, label, notice == null, notice)
            val children = group.optJSONArray("machines") ?: invalidCloudData()
            machines.addAll(readCloudMachines(children, summary))
            groups.add(summary)
        } catch (_: ApiException) {
            incomplete = true
        }
    }
    return CloudMachinesSnapshot(
        supported = true,
        machines = machines,
        accounts = groups,
        error = if (incomplete) "部分云账号的目录格式无法识别" else null,
    )
}

private fun readCloudMachines(
    rows: JSONArray,
    account: CloudAccountSummary?,
): List<CloudMachineItem> =
    buildList {
        val seen = mutableSetOf<String>()
        for (index in 0 until rows.length()) {
            val row = rows.optJSONObject(index) ?: invalidCloudData()
            val id = row.cloudId("id") ?: invalidCloudData()
            if (!cloudAgentIdPattern.matches(id) || id == "." || id == "..") invalidCloudData()
            if (!seen.add(id)) invalidCloudData()
            if (account != null &&
                (
                    (row.has("accountId") && row.opt("accountId") != account.id) ||
                        (row.has("account_id") && row.opt("account_id") != account.id)
                )
            ) {
                invalidCloudData()
            }
            val name = sanitizeFreeTextHostPaths((row.opt("name") as? String).orEmpty()).ifBlank { id }.take(120)
            val status = (row.opt("status") as? String)?.trim()?.ifBlank { "unknown" }?.take(40) ?: "unknown"
            val rawUrl = (row.opt("dashboardUrl") as? String) ?: (row.opt("dashboard_url") as? String)
            val server = rawUrl?.let { (parseDashboardServer(it) as? DashboardServerInput.Valid)?.server }
            add(
                CloudMachineItem(
                    id = id,
                    name = name,
                    status = status,
                    asleep = row.opt("asleep") == true || row.opt("isSleeping") == true,
                    dashboardUrl = server?.originKey,
                    isSelf = row.opt("self") == true || row.opt("is_self") == true,
                    account = account,
                    missing = row.opt("missing") == true,
                    disconnected = row.opt("disconnected") == true,
                ),
            )
        }
    }
