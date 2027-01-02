package app.hermes.android.runtime

import android.content.Context
import app.hermes.android.runtime.contract.RuntimeStartConfig
import app.hermes.android.runtime.engine.GatewayBootConfig
import app.hermes.android.runtime.engine.GatewayProfileSpec
import app.hermes.android.runtime.engine.HostsFileWriter
import app.hermes.android.runtime.engine.ProotGatewayRunner
import app.hermes.android.runtime.engine.ProotGatewaySession
import app.hermes.android.runtime.engine.ProotPaths
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Real PRoot + Hermes `v1.1.2` engine backend hosted inside `:runtime`.
 *
 * Unpacks and verifies the APK-pinned runtime tree, launches `runtime/boot.py` strictly against
 * `:app`'s loopback model relay endpoints (never receiving real provider API keys), and places
 * [LoopbackTicketGatekeeper] in front of Hermes's private loopback port so `:app` only ever sees
 * revocable single-use `clientTicket`s.
 */
internal class ProotRuntimeGatewayBackend(
    private val appContext: Context,
    override val home: String,
    private val startConfig: RuntimeStartConfig,
    private val ticketConsumer: (clientTicket: String, requireSocket: Boolean) -> ConsumedTicket?,
    private val authActiveCheck: (AuthenticatedTicket) -> Boolean,
) : RuntimeGatewayBackend {
    private val stateLock = Any()
    private val startLock = Any()
    private val permanentlyStopped = AtomicBoolean(false)
    private val stopStarted = AtomicBoolean(false)
    private val stopDoneLatch = CountDownLatch(1)
    private val running = AtomicBoolean(false)
    private val lastRevokedRejects = AtomicInteger(0)
    private val activeStartProcess = AtomicReference<Process?>(null)

    private val io =
        ThreadPoolExecutor(1, 1, 30L, TimeUnit.SECONDS, LinkedBlockingQueue()).apply {
            allowCoreThreadTimeOut(true)
        }
    private val watchdog = Executors.newSingleThreadScheduledExecutor()

    private val runner =
        ProotGatewayRunner(
            paths =
                ProotPaths(
                    filesDir = appContext.filesDir,
                    cacheDir = appContext.cacheDir,
                    noBackupFilesDir = appContext.noBackupFilesDir,
                    nativeLibraryDir = File(appContext.applicationInfo.nativeLibraryDir),
                ),
            openAsset = { name -> appContext.assets.open(name) },
            homeDirName = "hermes-home-$home",
        )

    init {
        require(HOME_HEX_PATTERN.matches(home)) { "Invalid standalone gateway home id" }
    }

    @Volatile private var session: ProotGatewaySession? = null

    @Volatile private var gatekeeper: LoopbackTicketGatekeeper? = null

    override val requiresUpstreamTicketMinting: Boolean
        get() = true

    override fun isRunning(): Boolean =
        running.get() &&
            !permanentlyStopped.get() &&
            session?.isAlive == true &&
            gatekeeper?.isRunning() == true

    override fun start(): Int =
        synchronized(startLock) {
            if (permanentlyStopped.get()) {
                throw IllegalStateException("gateway_stopped")
            }
            gatekeeper?.takeIf { isRunning() }?.let { return it.port }

            val hostsFile =
                HostsFileWriter.writeEntries(
                    noBackupDir = appContext.noBackupFilesDir,
                    entries = startConfig.hosts.map { it.ip to it.host },
                )
            val root = runner.unpack()
            if (permanentlyStopped.get()) {
                throw IllegalStateException("gateway_stopped")
            }
            runner.cleanGuestTempDirIfIdle { !isRunning() }

            val bootConfig =
                GatewayBootConfig(
                    port = startConfig.port,
                    grant = startConfig.grant,
                    exportOwner = startConfig.exportOwner,
                    profiles =
                        startConfig.profiles.map { profile ->
                            require(profile.host == RuntimeStartConfig.LOOPBACK_HOST) {
                                "Profile host must be 127.0.0.1"
                            }
                            GatewayProfileSpec(
                                id = profile.id,
                                label = profile.label,
                                port = profile.port,
                                grant = profile.grant,
                                model = profile.model,
                                apiMode = profile.apiMode,
                            )
                        },
                    zone = startConfig.zone,
                    login = startConfig.login,
                    model = startConfig.model,
                    apiMode = startConfig.apiMode,
                    applyModel = startConfig.applyModel,
                )

            if (permanentlyStopped.get()) {
                throw IllegalStateException("gateway_stopped")
            }
            val startedSession =
                try {
                    runner.startSession(
                        root = root,
                        hostsFile = hostsFile,
                        bootConfig = bootConfig,
                        io = io,
                        watchdog = watchdog,
                        startupTimeoutSeconds = ProotGatewayRunner.DEFAULT_STARTUP_TIMEOUT_SECONDS,
                        shutdownGraceSeconds = ProotGatewayRunner.DEFAULT_SHUTDOWN_GRACE_SECONDS,
                        forceDestroyWaitSeconds = ProotGatewayRunner.DEFAULT_FORCE_DESTROY_WAIT_SECONDS,
                        isCancelled = permanentlyStopped::get,
                        onProcessStarted = { proc ->
                            val cancelled =
                                synchronized(stateLock) {
                                    if (permanentlyStopped.get()) {
                                        true
                                    } else {
                                        activeStartProcess.set(proc)
                                        false
                                    }
                                }
                            if (cancelled) {
                                terminateProcess(proc)
                                throw IllegalStateException("gateway_stopped")
                            }
                        },
                    )
                } catch (failure: RejectedExecutionException) {
                    val orphan = synchronized(stateLock) { activeStartProcess.getAndSet(null) }
                    if (orphan != null) {
                        terminateProcess(orphan)
                    }
                    if (permanentlyStopped.get()) {
                        throw IllegalStateException("gateway_stopped", failure)
                    }
                    throw failure
                } catch (failure: Throwable) {
                    synchronized(stateLock) {
                        activeStartProcess.set(null)
                    }
                    throw failure
                }
            val startedGatekeeper =
                LoopbackTicketGatekeeper(
                    upstreamPort = startedSession.port,
                    ticketConsumer = ticketConsumer,
                    authActiveCheck = authActiveCheck,
                )
            val proxyPort =
                try {
                    startedGatekeeper.start()
                } catch (failure: Throwable) {
                    startedGatekeeper.stopAndAwait()
                    startedSession.stop()
                    throw failure
                }

            val rejectedAfterStart =
                synchronized(stateLock) {
                    activeStartProcess.set(null)
                    if (permanentlyStopped.get()) {
                        true
                    } else {
                        session = startedSession
                        gatekeeper = startedGatekeeper
                        running.set(true)
                        false
                    }
                }
            if (rejectedAfterStart) {
                lastRevokedRejects.set(startedGatekeeper.stopAndAwait())
                startedSession.stop()
                throw IllegalStateException("gateway_stopped")
            }
            runner.retireOldRuntimes()
            proxyPort
        }

    override fun mintUpstreamTicket(socket: Boolean): String {
        val activeSession =
            synchronized(stateLock) {
                check(!permanentlyStopped.get() && running.get()) { "gateway_stopped" }
                session ?: throw IllegalStateException("gateway_stopped")
            }
        return try {
            activeSession.requestTicket(socket = socket)
        } catch (failure: RejectedExecutionException) {
            if (permanentlyStopped.get()) {
                throw IllegalStateException("gateway_stopped", failure)
            }
            throw failure
        }
    }

    override fun stats(): GatewayRuntimeStats {
        val rejects = gatekeeper?.revokedRejectCount() ?: lastRevokedRejects.get()
        // Honest counters: unobserved turn counts inside real Hermes are reported as 0.
        return GatewayRuntimeStats(
            gatewayRunning = isRunning(),
            activeTurnCount = 0,
            cancelledTurnCount = 0,
            completedTurnCount = 0,
            revokedTicketRejects = rejects,
        )
    }

    override fun revokeConnections(
        targetGrantId: String,
        minGeneration: Long,
        enforceMinGeneration: Boolean,
    ) {
        gatekeeper?.revokeConnections(targetGrantId, minGeneration, enforceMinGeneration)
    }

    override fun stopAndAwait(): GatewayRuntimeStats {
        permanentlyStopped.set(true)
        if (!stopStarted.compareAndSet(false, true)) {
            try {
                stopDoneLatch.await()
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
            return stats()
        }
        try {
            val activeGatekeeper: LoopbackTicketGatekeeper?
            val activeSession: ProotGatewaySession?
            val startingProcess: Process?
            synchronized(stateLock) {
                running.set(false)
                activeGatekeeper = gatekeeper.also { gatekeeper = null }
                activeSession = session.also { session = null }
                startingProcess = activeStartProcess.getAndSet(null)
            }
            if (activeGatekeeper != null) {
                lastRevokedRejects.set(activeGatekeeper.stopAndAwait())
            }
            if (activeSession != null) {
                activeSession.stop()
            } else if (startingProcess != null) {
                terminateProcess(startingProcess)
            }
            return stats()
        } finally {
            io.shutdownNow()
            watchdog.shutdownNow()
            stopDoneLatch.countDown()
        }
    }

    private fun terminateProcess(process: Process) {
        runCatching { process.outputStream.close() }
        if (process.isAlive &&
            !process.waitFor(ProotGatewayRunner.DEFAULT_SHUTDOWN_GRACE_SECONDS, TimeUnit.SECONDS)
        ) {
            process.destroy()
            if (!process.waitFor(
                    ProotGatewayRunner.DEFAULT_FORCE_DESTROY_WAIT_SECONDS,
                    TimeUnit.SECONDS,
                )
            ) {
                process.destroyForcibly()
                runCatching { process.waitFor(2L, TimeUnit.SECONDS) }
            }
        }
        runCatching { process.inputStream.close() }
        runCatching { process.errorStream.close() }
    }

    companion object {
        private val HOME_HEX_PATTERN = Regex("[a-f0-9]{32}")
    }
}
