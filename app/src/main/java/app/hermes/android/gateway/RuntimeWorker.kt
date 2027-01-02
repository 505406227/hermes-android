package app.hermes.android.gateway

import android.content.Context
import android.os.SystemClock
import android.util.Log
import app.hermes.android.BuildConfig
import app.hermes.android.runtime.engine.GatewayBootConfig
import app.hermes.android.runtime.engine.GatewayProfileSpec
import app.hermes.android.runtime.engine.ProotGatewayRunner
import app.hermes.android.runtime.engine.ProotGatewaySession
import app.hermes.android.runtime.engine.ProotPaths
import app.hermes.android.runtime.engine.RuntimeIntegrity as EngineRuntimeIntegrity
import org.json.JSONObject
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.TimeZone
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Forwarding wrapper preserving `:app`'s package-local `app.hermes.android.gateway.RuntimeIntegrity`
 * surface for existing callers and tests while delegating all verification and extraction logic to
 * pure-JVM `:runtime-engine`.
 */
internal object RuntimeIntegrity {
    internal class NoSpace : IOException()

    internal const val MANIFEST_NAME = EngineRuntimeIntegrity.MANIFEST_NAME
    internal const val READY_NAME = EngineRuntimeIntegrity.READY_NAME
    internal const val MIN_USABLE_BYTES = EngineRuntimeIntegrity.MIN_USABLE_BYTES
    internal const val MAX_MANIFEST_BYTES = EngineRuntimeIntegrity.MAX_MANIFEST_BYTES
    internal const val MAX_MANIFEST_ENTRIES = EngineRuntimeIntegrity.MAX_MANIFEST_ENTRIES
    internal const val MAX_MANIFEST_LINE_CHARS = EngineRuntimeIntegrity.MAX_MANIFEST_LINE_CHARS

    internal val guestName: Regex
        get() = EngineRuntimeIntegrity.guestName

    internal val REQUIRED_CORE_FILES: List<String>
        get() = EngineRuntimeIntegrity.REQUIRED_CORE_FILES

    internal fun ensureRuntime(
        parent: File,
        archiveId: String,
        expectedManifest: String,
        usableSpaceBytes: (File) -> Long = { it.usableSpace },
        extractArchive: (File) -> Unit,
        moveDirectory: (File, File) -> Unit = EngineRuntimeIntegrity::moveDirectoryDefault,
    ): File =
        try {
            EngineRuntimeIntegrity.ensureRuntime(
                parent = parent,
                archiveId = archiveId,
                expectedManifest = expectedManifest,
                usableSpaceBytes = usableSpaceBytes,
                extractArchive = extractArchive,
                moveDirectory = moveDirectory,
            )
        } catch (_: EngineRuntimeIntegrity.NoSpace) {
            throw NoSpace()
        }

    internal fun ensureRuntime(
        parent: File,
        archiveId: String,
        expectedManifest: EngineRuntimeIntegrity.RuntimeManifest,
        usableSpaceBytes: (File) -> Long = { it.usableSpace },
        extractArchive: (File) -> Unit,
        moveDirectory: (File, File) -> Unit = EngineRuntimeIntegrity::moveDirectoryDefault,
    ): File =
        try {
            EngineRuntimeIntegrity.ensureRuntime(
                parent = parent,
                archiveId = archiveId,
                expectedManifest = expectedManifest,
                usableSpaceBytes = usableSpaceBytes,
                extractArchive = extractArchive,
                moveDirectory = moveDirectory,
            )
        } catch (_: EngineRuntimeIntegrity.NoSpace) {
            throw NoSpace()
        }

    internal fun verifyInstalled(
        parent: File,
        root: File,
        archiveId: String,
        expectedManifest: String,
    ): Boolean = EngineRuntimeIntegrity.verifyInstalled(parent, root, archiveId, expectedManifest)

    internal fun verifyStagingTree(
        tmp: File,
        archiveId: String,
        expectedManifest: String,
    ): Boolean = EngineRuntimeIntegrity.verifyStagingTree(tmp, archiveId, expectedManifest)

    internal fun parseManifest(
        raw: String,
        archiveId: String,
    ): EngineRuntimeIntegrity.RuntimeManifest? = EngineRuntimeIntegrity.parseManifest(raw, archiveId)

    internal fun cleanStagingDirs(parent: File) = EngineRuntimeIntegrity.cleanStagingDirs(parent)

    internal fun removeTree(dir: File) = EngineRuntimeIntegrity.removeTree(dir)

    internal fun sha256Hex(file: File): String = EngineRuntimeIntegrity.sha256Hex(file)

    internal fun readBoundedUtf8(
        input: InputStream,
        maxBytes: Long,
    ): String? = EngineRuntimeIntegrity.readBoundedUtf8(input, maxBytes)
}

/**
 * One worker per bound Android service. Its home survives replacing the immutable runtime.
 *
 * Security boundary: embedded PRoot executes inside the **same Android UID** as the host app
 * purely for out-of-the-box convenience; it does **not** provide Android permission or sandbox
 * isolation from the host app. Model provider API keys remain Keystore-protected via
 * [ProviderVault] and sensitive API credentials are host-proxied through [ModelRelay], never
 * written into the guest environment. When optional OAuth accounts are enabled, their tokens
 * reside in `noBackupFilesDir/hermes-home` within this same UID. Because the host app and PRoot
 * share the same UID, same-UID TOCTOU modification of extracted runtime files remains possible
 * after manifest verification.
 *
 * `cacheDir/gt` (owner-only `0700`) is bind-mounted onto `/tmp` inside PRoot so guest `AF_UNIX`
 * control sockets stay below Linux's 108-byte `sun_path` limit; stale contents are cleared only
 * when no gateway, account sign-in, or `convertDocument` PRoot process is active (on the shared
 * `io` worker before starting a gateway, or via `guestTempDir(cleanStale = true)` when [idle]).
 */
internal class RuntimeWorker(
    private val context: Context,
    private val createRelay: (Provider) -> ModelRelay = { ModelRelay(it) },
) : Closeable {
    private val runner =
        ProotGatewayRunner(
            paths =
                ProotPaths(
                    filesDir = context.filesDir,
                    cacheDir = context.cacheDir,
                    noBackupFilesDir = context.noBackupFilesDir,
                    nativeLibraryDir = File(context.applicationInfo.nativeLibraryDir),
                ),
            openAsset = { name -> context.assets.open(name) },
            onExitLog = { code -> if (BuildConfig.DEBUG) Log.i("HermesEngine", "process exit = $code") },
        )
    private val watchdog = Executors.newSingleThreadScheduledExecutor()

    @Volatile private var state = PhoneProtocol.STOPPED

    @Volatile private var session: ProotGatewaySession? = null

    @Volatile private var startingProcess: Process? = null

    @Volatile private var port = 0

    @Volatile private var disposed = false
    private val relays = mutableListOf<ModelRelay>()

    @Volatile private var modelEvidence: RelayEvidence? = null

    fun relaySample(input: String): String {
        val ledger = checkNotNull(modelEvidence)
        val query = JSONObject(input)
        check(query.opt("generation") == ledger.generation)
        check(!disposed && state == PhoneProtocol.RUNNING && session?.isAlive == true)
        val cursor = if (query.has("cursor")) query.getLong("cursor") else null
        val value = ledger.sample(query.getString("subject"), cursor)
        check(ledger === modelEvidence && state == PhoneProtocol.RUNNING)
        return value.toString()
    }

    val accounts =
        AccountSignIn(io, watchdog) { provider ->
            val root = runner.unpack()
            val toolHosts = ToolHosts(context)
            toolHosts.refresh(root, setOf(provider))
            runner
                .launchProcess(
                    root = root,
                    hostsFile = toolHosts.dynamicHostsFile(),
                    scriptPath = ProotGatewayRunner.SCRIPT_ACCOUNTS,
                ).also { runner.discardStream(it.errorStream) }
        }

    private fun transition(value: String) {
        state = value
        if (BuildConfig.DEBUG) Log.i("HermesEngine", value)
    }

    fun status(): String {
        val current = state
        val ready = current == PhoneProtocol.RUNNING && session?.isAlive == true
        return JSONObject()
            .put("state", if (current == PhoneProtocol.RUNNING && !ready) "exited" else current)
            .put("port", if (ready) port else 0)
            .put("relayGeneration", modelEvidence?.generation?.takeIf { ready })
            .toString()
    }

    fun idle(): Boolean =
        state !in setOf(PhoneProtocol.UNPACKING, PhoneProtocol.STARTING, PhoneProtocol.STOPPING) &&
            session?.isAlive != true &&
            !accounts.busy()

    @Synchronized
    fun start(
        profiles: List<Provider>,
        exportOwner: String,
        persist: (List<Provider>) -> Unit,
        applyModel: Boolean = false,
        onStarted: () -> Unit = {},
    ) {
        require(exportOwner.matches(Regex("[a-f0-9]{64}")))
        val provider = profiles.first()
        check(!disposed)
        if (!idle()) return
        transition(PhoneProtocol.UNPACKING)
        io.execute {
            try {
                closeProcesses()
                if (cancelled()) return@execute
                val guest = runner.unpack()
                if (cancelled()) return@execute
                transition(PhoneProtocol.STARTING)
                runner.cleanGuestTempDirIfIdle {
                    state == PhoneProtocol.STARTING && session?.isAlive != true && !accounts.busy()
                }
                val toolHosts = ToolHosts(context)
                toolHosts.refresh(guest, profiles.mapNotNull { it.account })
                val hostsFile = toolHosts.dynamicHostsFile()
                val apiProfiles = profiles.filter { it.account == null }
                val ledger =
                    RelayEvidence(provider.id.takeIf { provider.account == null }) {
                        SystemClock.elapsedRealtime()
                    }
                modelEvidence = ledger
                // Reserve every existing listener before allocating ports for new accounts.
                val routes =
                    apiProfiles.sortedBy { it.route == null }.associate { entry ->
                        entry.id to
                            createRelay(entry).also { relay ->
                                relay.evidence = ledger
                                relays.add(relay)
                            }
                    }
                if (apiProfiles.any { it.route != routes[it.id]?.route }) {
                    persist(profiles.map { it.copy(route = routes[it.id]?.route) })
                }
                // The document feed still needs an app-side endpoint for an OAuth-only home.
                val proxy = routes[provider.id] ?: createRelay(provider).also(relays::add)
                val profileSpecs =
                    apiProfiles.map { entry ->
                        val listener = routes.getValue(entry.id)
                        GatewayProfileSpec(
                            id = entry.id,
                            label = entry.label,
                            port = listener.port,
                            grant = listener.grant,
                            model = entry.model,
                            apiMode = entry.apiMode,
                        )
                    }
                val zone =
                    TimeZone
                        .getDefault()
                        .id
                        .takeIf { SAFE_ZONE_PATTERN.matches(it) && !it.startsWith('/') }
                        ?: "UTC"
                val bootConfig =
                    GatewayBootConfig(
                        port = proxy.port,
                        grant = proxy.grant,
                        exportOwner = exportOwner,
                        profiles = profileSpecs,
                        zone = zone,
                        login = provider.account?.slug,
                        model = provider.model,
                        apiMode = provider.apiMode.takeIf { provider.account == null },
                        applyModel = applyModel,
                    )
                val started =
                    runner.startSession(
                        root = guest,
                        hostsFile = hostsFile,
                        bootConfig = bootConfig,
                        io = io,
                        watchdog = watchdog,
                        startupTimeoutSeconds = STARTUP_TIMEOUT_SECONDS,
                        shutdownGraceSeconds = SHUTDOWN_GRACE_SECONDS,
                        forceDestroyWaitSeconds = FORCE_DESTROY_WAIT_SECONDS,
                        isCancelled = ::cancelled,
                        onProcessStarted = { startingProcess = it },
                    )
                synchronized(this@RuntimeWorker) {
                    startingProcess = null
                    session = started
                    port = started.port
                    if (cancelled()) return@execute
                    onStarted()
                    transition(PhoneProtocol.RUNNING)
                    // The new gateway now owns the home lock. Only retire previous
                    // installations after a replacement has actually started.
                    runner.retireOldRuntimes()
                }
            } catch (err: Exception) {
                val stage = state
                if (BuildConfig.DEBUG) Log.w("HermesEngine", "$stage " + err.javaClass.simpleName)
                closeProcesses()
                if (!cancelled()) {
                    transition(
                        when {
                            err is EngineRuntimeIntegrity.NoSpace -> "storage"
                            stage == PhoneProtocol.UNPACKING -> "archive"
                            err is ProotGatewayRunner.LaunchException -> "launch"
                            else -> "startup"
                        },
                    )
                }
            }
        }
    }

    fun grant(socket: Boolean): String {
        check(!disposed && state == PhoneProtocol.RUNNING)
        val active = checkNotNull(session)
        return active.requestTicket(socket = socket)
    }

    @Synchronized
    fun stop() {
        if (disposed || state == PhoneProtocol.STOPPING || state == PhoneProtocol.STOPPED) return
        val starting = state == PhoneProtocol.STARTING
        transition(PhoneProtocol.STOPPING)
        if (starting) runCatching { startingProcess?.outputStream?.close() }
        io.execute {
            closeProcesses()
            transition(PhoneProtocol.STOPPED)
        }
    }

    private fun cancelled() = disposed || state == PhoneProtocol.STOPPING

    private fun closeProcesses() {
        modelEvidence?.retire()
        modelEvidence = null
        val active = session
        session = null
        startingProcess = null
        active?.stop()
        relays.forEach { it.close() }
        relays.clear()
        port = 0
    }

    @Synchronized
    override fun close() {
        if (disposed) return
        stop()
        accounts.close()
        disposed = true
        watchdog.shutdown()
    }

    internal fun guestTempDir(cleanStale: Boolean = false): File =
        runner.guestTempDir(cleanStale = cleanStale, canClean = ::idle)

    /** One-shot conversion also works for remote conversations, without starting an agent. */
    fun convertDocument(id: String) {
        check(!disposed && PhoneProtocol.instance.matches(id))
        val cache = context.cacheDir.canonicalFile
        val input = File(cache, "office-$id.json")
        val output = File(cache, "office-$id.bin")
        require(input.canonicalFile == input && input.length() in 1..1_000_000 && output.createNewFile())
        val root = runner.unpack()
        val hostsFile = ToolHosts(context).dynamicHostsFile()
        runner.withGuestProcess {
            val task =
                runner.launchProcess(
                    root = root,
                    hostsFile = hostsFile,
                    scriptPath = ProotGatewayRunner.SCRIPT_OFFICE,
                    input = input,
                    output = output,
                )
            try {
                if (BuildConfig.DEBUG) {
                    thread(isDaemon = true, name = "OfficeFailure") {
                        runCatching {
                            task.errorStream.bufferedReader().useLines { lines ->
                                lines.filter { it.contains("Error:") }.forEach { line ->
                                    val kind =
                                        line
                                            .substringBefore(':')
                                            .takeIf { it.matches(Regex("[a-zA-Z]+Error")) }
                                    Log.w("HermesDocument", "Converter stopped: ${kind ?: "format"}")
                                }
                            }
                        }
                    }
                } else {
                    runner.discardStream(task.errorStream)
                }
                check(task.waitFor(90, TimeUnit.SECONDS) && task.exitValue() == 0)
                check(output.length() in 1..12_000_000)
            } finally {
                if (task.isAlive) {
                    task.destroyForcibly()
                    runCatching { task.waitFor(2, TimeUnit.SECONDS) }
                }
            }
        }
    }

    private companion object {
        const val STARTUP_TIMEOUT_SECONDS = 230L
        const val SHUTDOWN_GRACE_SECONDS = 28L
        const val FORCE_DESTROY_WAIT_SECONDS = 4L
        val SAFE_ZONE_PATTERN = Regex("[a-zA-Z0-9+_/-]{1,64}")

        // Android can rebind the service before the previous worker has finished stopping.
        // Keep home access and port reservation behind the previous close, even across workers.
        val io =
            ThreadPoolExecutor(1, 1, 30, TimeUnit.SECONDS, LinkedBlockingQueue()).apply {
                allowCoreThreadTimeOut(true)
            }
    }
}
