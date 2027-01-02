package app.hermes.android.runtime.engine

import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.ExecutorService
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/** Host directories required to unpack and launch PRoot without `android.content.Context`. */
data class ProotPaths(
    val filesDir: File,
    val cacheDir: File,
    val noBackupFilesDir: File,
    val nativeLibraryDir: File,
)

/** Loopback-only model profile entry passed to `runtime/boot.py`. */
data class GatewayProfileSpec(
    val id: String,
    val label: String,
    val port: Int,
    val grant: String,
    val model: String,
    val apiMode: String = ProotGatewayRunner.API_MODE_CHAT_COMPLETIONS,
) {
    init {
        require(PROFILE_ID_PATTERN.matches(id)) { "Invalid profile id" }
        val trimmed = label.trim()
        require(trimmed.length in 1..80 && trimmed.none { it.code < 32 || it.code in 127..159 }) {
            "Invalid profile label"
        }
        require(port in 1024..65535) { "Profile port out of range: $port" }
        require(HEX64_PATTERN.matches(grant)) { "Invalid profile grant" }
        require(MODEL_ID_PATTERN.matches(model)) { "Invalid profile model id" }
        require(apiMode in ProotGatewayRunner.VALID_API_MODES) { "Invalid apiMode: $apiMode" }
    }

    fun toBootJson(): JSONObject =
        JSONObject()
            .put("id", id)
            .put("label", label.trim())
            .put("port", port)
            .put("grant", grant)
            .put("model", model)
            .put("api_mode", apiMode)

    override fun toString(): String = "GatewayProfileSpec(id=$id, port=$port, model=$model, apiMode=$apiMode)"

    companion object {
        internal val PROFILE_ID_PATTERN = Regex("[a-f0-9]{32}")
        internal val HEX64_PATTERN = Regex("[a-f0-9]{64}")
        internal val MODEL_ID_PATTERN = Regex("[a-zA-Z0-9][a-zA-Z0-9_./:+@~-]{0,191}")
    }
}

/** Validated boot payload serialized onto `runtime/boot.py` stdin. */
data class GatewayBootConfig(
    val port: Int,
    val grant: String,
    val exportOwner: String,
    val profiles: List<GatewayProfileSpec>,
    val zone: String,
    val login: String? = null,
    val model: String,
    val apiMode: String? = ProotGatewayRunner.API_MODE_CHAT_COMPLETIONS,
    val applyModel: Boolean = false,
) {
    init {
        require(port in 1024..65535) { "Boot port out of range: $port" }
        require(GatewayProfileSpec.HEX64_PATTERN.matches(grant)) { "Invalid boot grant" }
        require(exportOwner.isEmpty() || GatewayProfileSpec.HEX64_PATTERN.matches(exportOwner)) {
            "Invalid exportOwner"
        }
        require(profiles.size <= MAX_PROFILES) { "Too many profiles: ${profiles.size}" }
        require(ZONE_PATTERN.matches(zone) && !zone.startsWith('/')) { "Invalid timezone: $zone" }
        require(login == null || login in ProotGatewayRunner.VALID_ACCOUNT_LOGINS) { "Invalid login provider" }
        require(GatewayProfileSpec.MODEL_ID_PATTERN.matches(model)) { "Invalid model id" }
        require(apiMode == null || apiMode in ProotGatewayRunner.VALID_API_MODES) { "Invalid apiMode" }
        if (login == null) {
            require(apiMode != null) { "apiMode is required when login is null" }
        }
    }

    fun toBootJsonString(): String =
        JSONObject()
            .put("port", port)
            .put("grant", grant)
            .put("export_owner", exportOwner)
            .put("profiles", JSONArray(profiles.map { it.toBootJson() }))
            .put("zone", zone)
            .put("login", login)
            .put("model", model)
            .put("api_mode", apiMode.takeIf { login == null })
            .put("apply_model", applyModel)
            .toString()

    override fun toString(): String = "GatewayBootConfig(port=$port, model=$model, profiles=${profiles.size})"

    companion object {
        const val MAX_PROFILES = 32
        internal val ZONE_PATTERN = Regex("[a-zA-Z0-9+_/-]{1,64}")
    }
}

/**
 * Live PRoot + `runtime/boot.py` gateway session supporting single-use ticket exchange and
 * bounded shutdown (`EXIT\n` -> grace wait -> `destroy()` -> `destroyForcibly()`).
 */
class ProotGatewaySession internal constructor(
    private val process: Process,
    val port: Int,
    private val writer: BufferedWriter,
    private val reader: BufferedReader,
    private val io: ExecutorService,
    private val watchdog: ScheduledExecutorService,
    private val shutdownGraceSeconds: Long,
    private val forceDestroyWaitSeconds: Long,
    private val onExitLog: (Int) -> Unit = {},
) : Closeable {
    private val writeLock = Any()
    private val stopLock = Any()
    private val closed = AtomicBoolean(false)

    val isAlive: Boolean
        get() = !closed.get() && process.isAlive

    fun requestTicket(
        socket: Boolean,
        timeoutMillis: Long = 12_000L,
        pipeWatchdogSeconds: Long = 45L,
    ): String {
        check(isAlive) { "gateway stopped" }
        return awaitTicket(io, timeoutMillis = timeoutMillis) {
            check(isAlive) { "gateway stopped" }
            val deadline =
                watchdog.schedule(
                    { if (process.isAlive) process.destroy() },
                    pipeWatchdogSeconds,
                    TimeUnit.SECONDS,
                )
            try {
                sendLine(if (socket) "interactive" else "native-http")
                val response = reader.readLine() ?: throw IOException("gateway stopped")
                if (response == "UNAVAILABLE") {
                    null
                } else {
                    check(response.startsWith("GRANT ") && response.length <= MAX_LINE_CHARS)
                    response.substring(6).also { check(TICKET_PATTERN.matches(it)) }
                }
            } finally {
                deadline.cancel(false)
            }
        }
    }

    fun stop() {
        synchronized(stopLock) {
            if (closed.getAndSet(true) && !process.isAlive) return
            if (process.isAlive) {
                runCatching { sendLine("EXIT") }
            }
            runCatching { process.outputStream.close() }
            if (process.isAlive && !process.waitFor(shutdownGraceSeconds, TimeUnit.SECONDS)) {
                process.destroy()
                if (!process.waitFor(forceDestroyWaitSeconds, TimeUnit.SECONDS)) {
                    process.destroyForcibly()
                    runCatching { process.waitFor(2L, TimeUnit.SECONDS) }
                }
            }
            runCatching { process.inputStream.close() }
            runCatching { process.errorStream.close() }
            if (!process.isAlive) {
                runCatching { onExitLog(process.exitValue()) }
            }
        }
    }

    override fun close() {
        stop()
    }

    private fun sendLine(value: String) {
        synchronized(writeLock) {
            writer.write(value)
            writer.newLine()
            writer.flush()
        }
    }

    companion object {
        const val MAX_LINE_CHARS = 4200
        val TICKET_PATTERN = Regex("[a-zA-Z0-9_-]{1,4096}")
    }
}

/**
 * Pure-JVM PRoot unpack, manifest verification, `cacheDir/gt` (`0700`) mount setup, hosts mount
 * validation, and `runtime/boot.py` process runner shared by `:app` and `:runtime`.
 */
class ProotGatewayRunner(
    private val paths: ProotPaths,
    private val openAsset: (String) -> InputStream,
    private val tarExecutable: String = DEFAULT_TAR_EXECUTABLE,
    private val onExitLog: (Int) -> Unit = {},
    private val homeDirName: String = HOME_DIR_NAME,
) {
    init {
        require(homeDirName == HOME_DIR_NAME || SCOPED_HOME_DIR_PATTERN.matches(homeDirName)) {
            "Invalid homeDirName"
        }
    }

    /** Distinct exception raised when `ProcessBuilder.start()` fails before reading `READY`. */
    class LaunchException(
        cause: IOException,
    ) : IOException(cause.message, cause)

    private val archiveIdValue: String by lazy {
        val digest =
            openAsset(ASSET_RUNTIME_SHA256)
                .bufferedReader()
                .use { it.readText().trim() }
        require(GatewayProfileSpec.HEX64_PATTERN.matches(digest)) { "Invalid runtime.sha256 digest" }
        "guest-$digest"
    }

    private val expectedManifestValue: RuntimeIntegrity.RuntimeManifest by lazy {
        val raw =
            openAsset(ASSET_RUNTIME_MANIFEST).use { input ->
                RuntimeIntegrity.readBoundedUtf8(input, RuntimeIntegrity.MAX_MANIFEST_BYTES)
            } ?: throw IOException("Invalid or oversized runtime manifest")
        RuntimeIntegrity.parseManifest(raw, archiveIdValue)
            ?: throw IOException("Invalid runtime manifest for $archiveIdValue")
    }

    val archiveId: String
        get() = archiveIdValue

    fun unpack(): File =
        synchronized(unpackLock) {
            RuntimeIntegrity.ensureRuntime(
                parent = File(paths.filesDir, RUNTIME_DIR_NAME),
                archiveId = archiveIdValue,
                expectedManifest = expectedManifestValue,
                extractArchive = { tmp ->
                    val cmd =
                        ProcessBuilder(tarExecutable, "-C", tmp.absolutePath, "-xzf", "-")
                            .redirectErrorStream(true)
                            .start()
                    try {
                        discardStream(cmd.inputStream)
                        openAsset(ASSET_RUNTIME_ARCHIVE).use { input ->
                            cmd.outputStream.use { output -> input.copyTo(output, 128 * 1024) }
                        }
                        check(cmd.waitFor(150, TimeUnit.SECONDS) && cmd.exitValue() == 0) {
                            "Runtime archive extraction failed"
                        }
                    } finally {
                        if (cmd.isAlive) cmd.destroyForcibly()
                    }
                },
            )
        }

    fun retireOldRuntimes() {
        val runtimeParent = File(paths.filesDir, RUNTIME_DIR_NAME)
        val old =
            runtimeParent.listFiles().orEmpty().filter {
                it.name != archiveIdValue &&
                    RuntimeIntegrity.guestName.matches(it.name) &&
                    !Files.isSymbolicLink(it.toPath()) &&
                    File(it, RuntimeIntegrity.READY_NAME).isFile
            }
        if (old.isNotEmpty()) {
            thread(isDaemon = true, name = "GatewayCleanup") {
                synchronized(unpackLock) {
                    old.forEach { runCatching { RuntimeIntegrity.removeTree(it) } }
                }
            }
        }
    }

    fun guestTempDir(
        cleanStale: Boolean = false,
        canClean: () -> Boolean = { false },
    ): File =
        synchronized(guestTmpLock) {
            val dir = ensureGuestTempDirLocked()
            if (cleanStale && canClean() && activeGuestProcs == 0) {
                dir.listFiles()?.forEach(RuntimeIntegrity::removeTree)
            }
            dir
        }

    fun cleanGuestTempDirIfIdle(canClean: () -> Boolean) {
        synchronized(guestTmpLock) {
            val dir = ensureGuestTempDirLocked()
            if (canClean() && activeGuestProcs == 0) {
                dir.listFiles()?.forEach(RuntimeIntegrity::removeTree)
            }
        }
    }

    fun <T> withGuestProcess(block: () -> T): T {
        synchronized(guestTmpLock) {
            activeGuestProcs++
        }
        return try {
            block()
        } finally {
            synchronized(guestTmpLock) {
                activeGuestProcs--
            }
        }
    }

    fun buildProcessCommand(
        root: File,
        storage: File,
        hostsFile: File,
        guestTmp: File,
        scriptPath: String,
    ): List<String> {
        require(scriptPath in ALLOWED_SCRIPTS) { "Unsupported guest script: $scriptPath" }
        val lib = paths.nativeLibraryDir.absolutePath
        validateCommandPath(lib, allowColon = false, "nativeLibraryDir")
        val rootPath = validateCommandPath(root.absolutePath, allowColon = false, "root")
        val storagePath = validateCommandPath(storage.absolutePath, allowColon = false, "storage")
        val hostsPath = validateCommandPath(hostsFile.absolutePath, allowColon = false, "hostsFile")
        val tmpPath = validateCommandPath(guestTmp.absolutePath, allowColon = false, "guestTmp")
        return listOf(
            "$lib/libproot.so",
            "-r",
            rootPath,
            "-b",
            "/dev",
            "-b",
            "/proc",
            "-b",
            "$storagePath:/home/phone",
            "-b",
            "$hostsPath:/etc/hosts",
            "-b",
            "$tmpPath:/tmp",
            "-w",
            "/runtime",
            "/usr/local/bin/python3",
            "-I",
            "-B",
            "-S",
            "-u",
            "-X",
            "utf8",
            scriptPath,
        )
    }

    fun buildProcessEnvironment(): Map<String, String> {
        val lib = paths.nativeLibraryDir.absolutePath
        val cache = paths.cacheDir.absolutePath
        validateCommandPath(lib, allowColon = false, "nativeLibraryDir")
        validateCommandPath(cache, allowColon = false, "cacheDir")
        return linkedMapOf(
            "PROOT_LOADER" to "$lib/libloader.so",
            "PROOT_TMP_DIR" to cache,
            "TMPDIR" to cache,
            "LD_LIBRARY_PATH" to lib,
            "LD_PRELOAD" to "$lib/libtalloc.so",
            "PATH" to "/usr/local/bin:/usr/bin:/bin",
            "HOME" to "/home/phone",
            "LANG" to "C.UTF-8",
        )
    }

    fun ensureStorageDir(): File {
        val base = paths.noBackupFilesDir.canonicalFile
        check(!Files.isSymbolicLink(base.toPath()))
        check(base.isDirectory || base.mkdirs())
        val storage = File(base, homeDirName)
        check(!Files.isSymbolicLink(storage.toPath()))
        check(storage.isDirectory || storage.mkdir())
        check(!Files.isSymbolicLink(storage.toPath()) && storage.isDirectory)
        return storage
    }

    fun launchProcess(
        root: File,
        hostsFile: File,
        scriptPath: String,
        input: File? = null,
        output: File? = null,
    ): Process {
        val storage = ensureStorageDir()
        val guestTmp = guestTempDir()
        check(!Files.isSymbolicLink(hostsFile.toPath()) && hostsFile.isFile) { "Invalid hosts file" }
        val command =
            ProcessBuilder(
                buildProcessCommand(
                    root = root,
                    storage = storage,
                    hostsFile = hostsFile,
                    guestTmp = guestTmp,
                    scriptPath = scriptPath,
                ),
            )
        if (input != null) {
            command.redirectInput(input).redirectOutput(requireNotNull(output))
        }
        command.directory(root)
        val env = command.environment()
        env.clear()
        env.putAll(buildProcessEnvironment())
        return command.start()
    }

    /**
     * Spawns `runtime/boot.py` under PRoot, sends [bootConfig], awaits `READY <port>`, and returns
     * a live [ProotGatewaySession]. Any failure or cancellation cleanly terminates the child.
     */
    fun startSession(
        root: File,
        hostsFile: File,
        bootConfig: GatewayBootConfig,
        io: ExecutorService,
        watchdog: ScheduledExecutorService,
        startupTimeoutSeconds: Long = DEFAULT_STARTUP_TIMEOUT_SECONDS,
        shutdownGraceSeconds: Long = DEFAULT_SHUTDOWN_GRACE_SECONDS,
        forceDestroyWaitSeconds: Long = DEFAULT_FORCE_DESTROY_WAIT_SECONDS,
        isCancelled: () -> Boolean = { false },
        onProcessStarted: (Process) -> Unit = {},
    ): ProotGatewaySession {
        val process =
            try {
                launchProcess(root = root, hostsFile = hostsFile, scriptPath = SCRIPT_BOOT)
            } catch (failure: IOException) {
                throw LaunchException(failure)
            }
        onProcessStarted(process)
        val deadline =
            watchdog.schedule(
                { if (process.isAlive) process.destroy() },
                startupTimeoutSeconds,
                TimeUnit.SECONDS,
            )
        var handedOff = false
        return try {
            val writer = process.outputStream.bufferedWriter()
            val reader = process.inputStream.bufferedReader()
            discardStream(process.errorStream)
            writer.write(bootConfig.toBootJsonString())
            writer.newLine()
            writer.flush()
            val line = reader.readLine() ?: throw IOException("gateway stopped")
            check(line.startsWith(READY_PREFIX) && line.length <= ProotGatewaySession.MAX_LINE_CHARS) {
                "Unexpected gateway startup reply"
            }
            val port =
                line
                    .substring(READY_PREFIX.length)
                    .toInt()
                    .also { require(it in 1..65535) { "Gateway port out of range: $it" } }
            if (isCancelled()) {
                throw IOException("gateway cancelled")
            }
            handedOff = true
            ProotGatewaySession(
                process = process,
                port = port,
                writer = writer,
                reader = reader,
                io = io,
                watchdog = watchdog,
                shutdownGraceSeconds = shutdownGraceSeconds,
                forceDestroyWaitSeconds = forceDestroyWaitSeconds,
                onExitLog = onExitLog,
            )
        } finally {
            deadline.cancel(false)
            if (!handedOff) {
                terminateUnstarted(process, shutdownGraceSeconds, forceDestroyWaitSeconds)
            }
        }
    }

    fun discardStream(stream: InputStream) {
        thread(isDaemon = true, name = "GatewayOutput") {
            runCatching {
                stream.use {
                    val buf = ByteArray(8192)
                    while (it.read(buf) >= 0) {
                        // Never forward guest data, credentials, or chat logs.
                    }
                }
            }
        }
    }

    private fun ensureGuestTempDirLocked(): File {
        val cache = paths.cacheDir.canonicalFile
        check(cache.isDirectory || cache.mkdirs())
        val dir = File(cache, GUEST_TMP_DIR_NAME)
        val dirPath = dir.toPath()
        check(!Files.isSymbolicLink(dirPath))
        if (!dir.exists()) {
            val ownerOnly = PosixFilePermissions.fromString("rwx------")
            runCatching {
                Files.createDirectory(dirPath, PosixFilePermissions.asFileAttribute(ownerOnly))
            }.getOrElse { error ->
                val alreadyDir =
                    error is FileAlreadyExistsException &&
                        !Files.isSymbolicLink(dirPath) &&
                        dir.isDirectory
                if (!alreadyDir && !dir.mkdir() && (Files.isSymbolicLink(dirPath) || !dir.isDirectory)) {
                    throw error
                }
            }
        }
        check(!Files.isSymbolicLink(dirPath) && dir.isDirectory)
        check(dir.canonicalFile == File(cache, GUEST_TMP_DIR_NAME))
        runCatching {
            Files.setPosixFilePermissions(dirPath, PosixFilePermissions.fromString("rwx------"))
        }.onFailure {
            dir.setReadable(false, false)
            dir.setWritable(false, false)
            dir.setExecutable(false, false)
            dir.setReadable(true, true)
            dir.setWritable(true, true)
            dir.setExecutable(true, true)
        }
        return dir
    }

    private fun validateCommandPath(
        path: String,
        allowColon: Boolean,
        fieldName: String,
    ): String {
        require(path.isNotEmpty()) { "$fieldName must not be empty" }
        require(path.none { it == '\u0000' || it == '\r' || it == '\n' }) {
            "$fieldName contains illegal control character"
        }
        val body =
            if (File.separatorChar == '\\' &&
                path.length >= 3 &&
                path[0].isLetter() &&
                path[1] == ':' &&
                path[2] == '\\'
            ) {
                path.substring(2)
            } else {
                path
            }
        require(allowColon || ':' !in body) { "$fieldName must not contain ':'" }
        return path
    }

    private fun terminateUnstarted(
        process: Process,
        shutdownGraceSeconds: Long,
        forceDestroyWaitSeconds: Long,
    ) {
        runCatching { process.outputStream.close() }
        if (process.isAlive && !process.waitFor(shutdownGraceSeconds, TimeUnit.SECONDS)) {
            process.destroy()
            if (!process.waitFor(forceDestroyWaitSeconds, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                runCatching { process.waitFor(2L, TimeUnit.SECONDS) }
            }
        }
        runCatching { process.inputStream.close() }
        runCatching { process.errorStream.close() }
    }

    companion object {
        const val API_MODE_CHAT_COMPLETIONS = "chat_completions"
        const val API_MODE_ANTHROPIC_MESSAGES = "anthropic_messages"
        const val API_MODE_CODEX_RESPONSES = "codex_responses"
        const val SCRIPT_BOOT = "/runtime/boot.py"
        const val SCRIPT_ACCOUNTS = "/runtime/phone_accounts.py"
        const val SCRIPT_OFFICE = "/app/plugins/phone_documents/office.py"
        const val DEFAULT_TAR_EXECUTABLE = "/system/bin/tar"
        const val DEFAULT_STARTUP_TIMEOUT_SECONDS = 230L
        const val DEFAULT_SHUTDOWN_GRACE_SECONDS = 8L
        const val DEFAULT_FORCE_DESTROY_WAIT_SECONDS = 4L

        private const val ASSET_RUNTIME_ARCHIVE = "runtime.tgz"
        private const val ASSET_RUNTIME_SHA256 = "runtime.sha256"
        private const val ASSET_RUNTIME_MANIFEST = "runtime-manifest.sha256"
        private const val RUNTIME_DIR_NAME = "runtime"
        private const val HOME_DIR_NAME = "hermes-home"
        internal val SCOPED_HOME_DIR_PATTERN = Regex("hermes-home-[a-f0-9]{32}")
        private const val GUEST_TMP_DIR_NAME = "gt"
        private const val READY_PREFIX = "READY "

        val VALID_API_MODES: Set<String> =
            setOf(
                API_MODE_CHAT_COMPLETIONS,
                API_MODE_ANTHROPIC_MESSAGES,
                API_MODE_CODEX_RESPONSES,
            )

        val VALID_ACCOUNT_LOGINS: Set<String> =
            setOf(
                "openai-codex",
                "nous",
                "minimax-oauth",
                "xai-oauth",
            )

        private val ALLOWED_SCRIPTS: Set<String> =
            setOf(
                SCRIPT_BOOT,
                SCRIPT_ACCOUNTS,
                SCRIPT_OFFICE,
            )

        // Coordinate extraction and /tmp cleanup across all runners in this OS process.
        private val unpackLock = Any()
        private val guestTmpLock = Any()
        private var activeGuestProcs = 0
    }
}
