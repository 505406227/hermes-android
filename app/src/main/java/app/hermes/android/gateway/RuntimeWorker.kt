package app.hermes.android.gateway

import android.content.Context
import android.util.Log
import app.hermes.android.BuildConfig
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Integrity manifest generation, verification, staging cleanup, and quarantine recovery for
 * the immutable extracted PRoot runtime directory (`filesDir/runtime/guest-<sha256>`).
 */
internal object RuntimeIntegrity {
    internal class NoSpace : IOException()

    internal const val MANIFEST_NAME = "integrity.sha256"
    internal const val READY_NAME = "ready"
    internal const val MIN_USABLE_BYTES = 480L * 1024 * 1024
    internal const val MAX_MANIFEST_BYTES = 64L * 1024
    private const val ARCHIVE_ID_PREFIX = "archive-id "
    private const val UNPACK_PREFIX = "unpack-"
    private const val CORRUPT_PREFIX = "corrupt-"
    private const val PYTHON3_PATH = "usr/local/bin/python3"
    private const val PYTHON314_PATH = "usr/local/bin/python3.14"

    internal val guestName = Regex("guest-[0-9a-f]{64}")
    private val unpackDirName = Regex("unpack-[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
    private val corruptDirName = Regex("corrupt-[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
    private val manifestEntryRegex = Regex("([0-9a-f]{64})  (.+)")

    // Core regular non-symlink files verified required by gateway/runtime/runtime_payload.py and verify_abi.py.
    // `usr/local/bin/python3` is typically a symlink to `python3.14` in the OCI Python image, so it is validated
    // separately as either an in-root symlink to `usr/local/bin/python3.14` or a hashed regular file.
    internal val REQUIRED_CORE_FILES: List<String> =
        listOf(
            "app/hermes_cli/main.py",
            "app/install-stamp.json",
            "app/plugins/phone_documents/office.py",
            "runtime/boot.py",
            "runtime/cli.py",
            "runtime/phone_accounts.py",
            PYTHON314_PATH,
        )

    internal fun ensureRuntime(
        parent: File,
        archiveId: String,
        usableSpaceBytes: (File) -> Long = { it.usableSpace },
        extractArchive: (File) -> Unit,
    ): File {
        require(guestName.matches(archiveId))
        check(!Files.isSymbolicLink(parent.toPath()))
        check(parent.isDirectory || parent.mkdirs())
        check(!Files.isSymbolicLink(parent.toPath()) && parent.isDirectory)
        cleanStagingDirs(parent)
        val root = File(parent, archiveId)
        val parentCanonical = parent.canonicalFile
        if (Files.isSymbolicLink(root.toPath())) {
            Files.deleteIfExists(root.toPath())
        } else if (root.exists()) {
            check(root.canonicalFile.parentFile == parentCanonical)
            if (verifyInstalled(parent, root, archiveId)) return root
            quarantineAndRemove(parent, root)
        }
        if (usableSpaceBytes(parent) < MIN_USABLE_BYTES) throw NoSpace()
        val tmp = File(parent, UNPACK_PREFIX + UUID.randomUUID())
        check(tmp.mkdir())
        try {
            extractArchive(tmp)
            writeManifest(tmp, archiveId)
            val readyFile = File(tmp, READY_NAME)
            check(!Files.isSymbolicLink(readyFile.toPath()) && readyFile.createNewFile())
            check(tmp.renameTo(root))
        } finally {
            if (tmp.exists() || Files.isSymbolicLink(tmp.toPath())) removeTree(tmp)
        }
        return root
    }

    internal fun verifyInstalled(
        parent: File,
        root: File,
        archiveId: String,
    ): Boolean {
        if (!guestName.matches(archiveId)) return false
        return runCatching {
            if (Files.isSymbolicLink(parent.toPath()) || !parent.isDirectory) return@runCatching false
            if (Files.isSymbolicLink(root.toPath()) || !root.isDirectory) return@runCatching false
            val parentCanonical = parent.canonicalFile
            val rootCanonical = root.canonicalFile
            if (rootCanonical.parentFile != parentCanonical || rootCanonical.name != archiveId) return@runCatching false
            val readyFile = File(root, READY_NAME)
            if (Files.isSymbolicLink(readyFile.toPath()) || !readyFile.isFile) return@runCatching false
            if (readyFile.canonicalFile != File(rootCanonical, READY_NAME)) return@runCatching false
            val manifestFile = File(root, MANIFEST_NAME)
            if (Files.isSymbolicLink(manifestFile.toPath()) || !manifestFile.isFile) return@runCatching false
            if (manifestFile.canonicalFile != File(rootCanonical, MANIFEST_NAME)) return@runCatching false
            val raw = readBoundedUtf8(manifestFile, MAX_MANIFEST_BYTES) ?: return@runCatching false
            if ('\r' in raw || '\u0000' in raw) return@runCatching false
            val lines = raw.split('\n').let { parts -> if (parts.lastOrNull() == "") parts.dropLast(1) else parts }
            if (lines.size < 1 + REQUIRED_CORE_FILES.size) return@runCatching false
            if (lines.first() != "$ARCHIVE_ID_PREFIX$archiveId") return@runCatching false
            val entries = linkedMapOf<String, String>()
            for (line in lines.drop(1)) {
                val match = manifestEntryRegex.matchEntire(line) ?: return@runCatching false
                val digest = match.groupValues[1]
                val relPath = match.groupValues[2]
                if (!isSafeRelativePath(relPath)) return@runCatching false
                if (entries.put(relPath, digest) != null) return@runCatching false
            }
            if (!entries.keys.containsAll(REQUIRED_CORE_FILES)) return@runCatching false
            val python3 = resolvePython3Entry(root, rootCanonical) ?: return@runCatching false
            if (!Files.isSymbolicLink(python3.toPath()) && PYTHON3_PATH !in entries) return@runCatching false
            for ((relPath, expectedDigest) in entries) {
                val file = resolveSafeRegularFile(root, rootCanonical, relPath) ?: return@runCatching false
                if (sha256Hex(file) != expectedDigest) return@runCatching false
            }
            true
        }.getOrDefault(false)
    }

    internal fun cleanStagingDirs(parent: File) {
        parent
            .listFiles()
            ?.filter { unpackDirName.matches(it.name) || corruptDirName.matches(it.name) }
            ?.forEach(::removeTree)
    }

    internal fun removeTree(dir: File) {
        val path = dir.toPath()
        if (!Files.isSymbolicLink(path) && Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
            dir.listFiles()?.forEach(::removeTree)
        }
        runCatching { Files.deleteIfExists(path) }
    }

    internal fun sha256Hex(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buf)
                if (read < 0) break
                digest.update(buf, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun quarantineAndRemove(
        parent: File,
        root: File,
    ) {
        val path = root.toPath()
        if (!root.exists() && !Files.isSymbolicLink(path)) return
        if (Files.isSymbolicLink(path)) {
            Files.deleteIfExists(path)
            return
        }
        val quarantine = File(parent, CORRUPT_PREFIX + UUID.randomUUID())
        if (root.renameTo(quarantine)) {
            removeTree(quarantine)
        } else {
            removeTree(root)
        }
        check(!root.exists() && !Files.isSymbolicLink(path))
    }

    private fun writeManifest(
        tmp: File,
        archiveId: String,
    ) {
        require(guestName.matches(archiveId))
        check(!Files.isSymbolicLink(tmp.toPath()) && tmp.isDirectory)
        val tmpCanonical = tmp.canonicalFile
        val manifestFile = File(tmp, MANIFEST_NAME)
        val readyFile = File(tmp, READY_NAME)
        check(!manifestFile.exists() && !Files.isSymbolicLink(manifestFile.toPath()))
        check(!readyFile.exists() && !Files.isSymbolicLink(readyFile.toPath()))
        val hashes = sortedMapOf<String, String>()
        for (relPath in REQUIRED_CORE_FILES) {
            val file =
                requireNotNull(resolveSafeRegularFile(tmp, tmpCanonical, relPath)) {
                    "Missing or unsafe runtime file: $relPath"
                }
            hashes[relPath] = sha256Hex(file)
        }
        val python3 = requireNotNull(resolvePython3Entry(tmp, tmpCanonical)) { "Missing or unsafe python3 entry" }
        if (!Files.isSymbolicLink(python3.toPath())) {
            hashes[PYTHON3_PATH] = sha256Hex(python3)
        }
        val content =
            buildString {
                append(ARCHIVE_ID_PREFIX).append(archiveId).append('\n')
                for ((path, digest) in hashes) {
                    append(digest).append("  ").append(path).append('\n')
                }
            }
        val tempManifest = File.createTempFile("integrity-", ".tmp", tmp)
        try {
            tempManifest.outputStream().use { out ->
                out.write(content.toByteArray(Charsets.UTF_8))
                out.fd.sync()
            }
            moveAtomic(tempManifest, manifestFile)
        } finally {
            runCatching { if (tempManifest.exists()) tempManifest.delete() }
        }
    }

    private fun isSafeRelativePath(relPath: String): Boolean {
        if (relPath.isEmpty() || relPath.startsWith('/') || relPath.endsWith('/')) return false
        if ('\\' in relPath || '\u0000' in relPath) return false
        if (relPath == MANIFEST_NAME || relPath == READY_NAME) return false
        val segments = relPath.split('/')
        return segments.none { it.isEmpty() || it == "." || it == ".." }
    }

    private fun resolveSafeDirectory(
        root: File,
        rootCanonical: File,
        relDir: String,
    ): File? {
        val segments = relDir.split('/')
        var current = root
        var expected = rootCanonical.toPath()
        for (segment in segments) {
            current = File(current, segment)
            expected = expected.resolve(segment)
            if (Files.isSymbolicLink(current.toPath()) || !current.isDirectory) return null
        }
        val currentCanonical = current.canonicalFile.toPath()
        return if (currentCanonical.startsWith(rootCanonical.toPath()) && currentCanonical == expected) {
            current
        } else {
            null
        }
    }

    private fun resolveSafeRegularFile(
        root: File,
        rootCanonical: File,
        relPath: String,
    ): File? {
        if (!isSafeRelativePath(relPath)) return null
        val segments = relPath.split('/')
        var current = root
        var expected = rootCanonical.toPath()
        for (segment in segments.dropLast(1)) {
            current = File(current, segment)
            expected = expected.resolve(segment)
            if (Files.isSymbolicLink(current.toPath()) || !current.isDirectory) return null
        }
        val leafName = segments.last()
        val leaf = File(current, leafName)
        expected = expected.resolve(leafName)
        if (Files.isSymbolicLink(leaf.toPath()) || !leaf.isFile) return null
        val leafCanonical = leaf.canonicalFile.toPath()
        return if (leafCanonical.startsWith(rootCanonical.toPath()) && leafCanonical == expected) {
            leaf
        } else {
            null
        }
    }

    private fun resolvePython3Entry(
        root: File,
        rootCanonical: File,
    ): File? {
        val binDir = resolveSafeDirectory(root, rootCanonical, "usr/local/bin") ?: return null
        val entry = File(binDir, "python3")
        if (Files.isSymbolicLink(entry.toPath())) {
            val expectedTarget = File(rootCanonical, PYTHON314_PATH)
            return if (entry.canonicalFile == expectedTarget) entry else null
        }
        return if (entry.isFile && entry.canonicalFile == File(rootCanonical, PYTHON3_PATH)) entry else null
    }

    private fun readBoundedUtf8(
        file: File,
        maxBytes: Long,
    ): String? {
        val size = file.length()
        if (size <= 0L || size > maxBytes) return null
        val bytes =
            file.inputStream().use { input ->
                val buffer = ByteArray(maxBytes.toInt() + 1)
                var total = 0
                while (total < buffer.size) {
                    val read = input.read(buffer, total, buffer.size - total)
                    if (read < 0) break
                    total += read
                }
                if (total == 0 || total > maxBytes) return null
                buffer.copyOf(total)
            }
        val decoder =
            Charsets.UTF_8
                .newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
        return runCatching { decoder.decode(ByteBuffer.wrap(bytes)).toString() }.getOrNull()
    }

    private fun moveAtomic(
        temp: File,
        target: File,
    ) {
        try {
            Files.move(
                temp.toPath(),
                target.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE,
            )
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }
}

/**
 * One worker per bound Android service. Its home survives replacing the immutable runtime.
 *
 * Security boundary: embedded PRoot executes inside the **same Android UID** as the host app
 * purely for out-of-the-box convenience; it does **not** provide Android permission or sandbox
 * isolation from the host app. Model provider API keys remain Keystore-protected via
 * [ProviderVault] and sensitive API credentials are host-proxied through [ModelRelay], never
 * written into the guest environment.
 */
internal class RuntimeWorker(
    private val context: Context,
    private val createRelay: (Provider) -> ModelRelay = { ModelRelay(it) },
) : Closeable {
    private val archiveId by lazy {
        val digest =
            context.assets
                .open("runtime.sha256")
                .bufferedReader()
                .use { it.readText().trim() }
        require(digest.matches(Regex("[0-9a-f]{64}")))
        "guest-$digest"
    }
    private val watchdog = Executors.newSingleThreadScheduledExecutor()

    @Volatile private var state = PhoneProtocol.STOPPED

    @Volatile private var child: Process? = null

    @Volatile private var port = 0

    @Volatile private var disposed = false
    private val relays = mutableListOf<ModelRelay>()

    @Volatile private var modelEvidence: RelayEvidence? = null

    fun relaySample(input: String): String {
        val ledger = checkNotNull(modelEvidence)
        val query = JSONObject(input)
        check(query.opt("generation") == ledger.generation)
        check(!disposed && state == PhoneProtocol.RUNNING && child?.isAlive == true)
        val cursor = if (query.has("cursor")) query.getLong("cursor") else null
        val value = ledger.sample(query.getString("subject"), cursor)
        check(ledger === modelEvidence && state == PhoneProtocol.RUNNING)
        return value.toString()
    }

    val accounts =
        AccountSignIn(io, watchdog) { provider ->
            val root = synchronized(unpackLock) { unpack() }
            ToolHosts(context).refresh(root, setOf(provider))
            launch(root, account = true).also { discard(it.errorStream) }
        }
    private lateinit var reader: BufferedReader
    private lateinit var writer: BufferedWriter

    private fun transition(value: String) {
        state = value
        if (BuildConfig.DEBUG) Log.i("HermesEngine", value)
    }

    fun status(): String {
        val current = state
        val ready = current == PhoneProtocol.RUNNING && child?.isAlive == true
        return JSONObject()
            .put("state", if (current == PhoneProtocol.RUNNING && !ready) "exited" else current)
            .put("port", if (ready) port else 0)
            .put("relayGeneration", modelEvidence?.generation?.takeIf { ready })
            .toString()
    }

    fun idle(): Boolean =
        state !in setOf(PhoneProtocol.UNPACKING, PhoneProtocol.STARTING, PhoneProtocol.STOPPING) &&
            child?.isAlive != true &&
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
                val guest = synchronized(unpackLock) { unpack() }
                if (cancelled()) return@execute
                transition(PhoneProtocol.STARTING)
                ToolHosts(context).refresh(guest, profiles.mapNotNull { it.account })
                val apiProfiles = profiles.filter { it.account == null }
                val ledger =
                    RelayEvidence(provider.id.takeIf { provider.account == null }) {
                        android.os.SystemClock.elapsedRealtime()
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
                val choices =
                    apiProfiles.map { entry ->
                        val listener = routes.getValue(entry.id)
                        JSONObject()
                            .put("id", entry.id)
                            .put("label", entry.label)
                            .put("port", listener.port)
                            .put("grant", listener.grant)
                            .put("model", entry.model)
                            .put("api_mode", entry.apiMode)
                    }
                val process = launch(guest)
                child = process
                val deadline = watchdog.schedule({ if (process.isAlive) process.destroy() }, 230, TimeUnit.SECONDS)
                try {
                    writer = process.outputStream.bufferedWriter()
                    reader = process.inputStream.bufferedReader()
                    discard(process.errorStream)
                    send(
                        JSONObject()
                            .put("port", proxy.port)
                            .put("grant", proxy.grant)
                            .put("export_owner", exportOwner)
                            .put("profiles", JSONArray(choices))
                            .put("zone", TimeZone.getDefault().id)
                            .put("login", provider.account?.slug)
                            .put("model", provider.model)
                            .put("api_mode", provider.apiMode.takeIf { provider.account == null })
                            .put("apply_model", applyModel)
                            .toString(),
                    )
                    port = receive("READY ").toInt().also { require(it in 1..65535) }
                    synchronized(this@RuntimeWorker) {
                        if (cancelled()) return@execute
                        onStarted()
                        transition(PhoneProtocol.RUNNING)
                        // The new gateway now owns the home lock. Only retire previous
                        // installations after a replacement has actually started.
                        retireOldRuntimes()
                    }
                } finally {
                    deadline.cancel(false)
                }
            } catch (err: Exception) {
                val stage = state
                if (BuildConfig.DEBUG) Log.w("HermesEngine", "$stage " + err.javaClass.simpleName)
                closeProcesses()
                if (!cancelled()) {
                    transition(
                        when {
                            err is RuntimeIntegrity.NoSpace -> "storage"
                            stage == PhoneProtocol.UNPACKING -> "archive"
                            err is IOException && !::reader.isInitialized -> "launch"
                            else -> "startup"
                        },
                    )
                }
            }
        }
    }

    fun grant(socket: Boolean): String {
        check(!disposed && state == PhoneProtocol.RUNNING)
        return awaitTicket(io) {
            val active = checkNotNull(child)
            check(!cancelled() && active.isAlive)
            // A timed-out caller leaves the exchange running on the serial worker, so
            // its late ticket can never be handed to the next caller. A wedged pipe
            // must still release the worker for stop/restart.
            val deadline = watchdog.schedule({ if (active.isAlive) active.destroy() }, 45, TimeUnit.SECONDS)
            try {
                send(if (socket) "interactive" else "native-http")
                val response = reader.readLine() ?: throw IOException("gateway stopped")
                if (response == "UNAVAILABLE") {
                    null
                } else {
                    check(response.startsWith("GRANT ") && response.length <= 4200)
                    response.substring(6).also { check(PhoneProtocol.ticket.matches(it)) }
                }
            } finally {
                deadline.cancel(false)
            }
        }
    }

    @Synchronized
    fun stop() {
        if (disposed || state == PhoneProtocol.STOPPING || state == PhoneProtocol.STOPPED) return
        val starting = state == PhoneProtocol.STARTING
        transition(PhoneProtocol.STOPPING)
        if (starting) runCatching { child?.outputStream?.close() }
        io.execute {
            closeProcesses()
            transition(PhoneProtocol.STOPPED)
        }
    }

    private fun cancelled() = disposed || state == PhoneProtocol.STOPPING

    private fun closeProcesses() {
        modelEvidence?.retire()
        modelEvidence = null
        val active = child
        if (active != null) {
            if (active.isAlive) runCatching { send("EXIT") }
            runCatching { active.outputStream.close() }
            if (active.isAlive && !active.waitFor(28, TimeUnit.SECONDS)) {
                active.destroy()
                if (!active.waitFor(4, TimeUnit.SECONDS)) active.destroyForcibly()
            }
            runCatching { active.inputStream.close() }
            if (BuildConfig.DEBUG && !active.isAlive) Log.i("HermesEngine", "process exit = " + active.exitValue())
        }
        relays.forEach { it.close() }
        relays.clear()
        port = 0
        child = null
    }

    @Synchronized
    override fun close() {
        if (disposed) return
        stop()
        accounts.close()
        disposed = true
        watchdog.shutdown()
    }

    private fun send(value: String) {
        writer.write(value)
        writer.newLine()
        writer.flush()
    }

    private fun receive(prefix: String): String {
        val line = reader.readLine() ?: throw IOException("gateway stopped")
        check(line.startsWith(prefix) && line.length <= 4200)
        return line.substring(prefix.length)
    }

    private companion object {
        // Android can rebind the service before the previous worker has finished stopping.
        // Keep home access and port reservation behind the previous close, even across workers.
        val io =
            ThreadPoolExecutor(1, 1, 30, TimeUnit.SECONDS, LinkedBlockingQueue()).apply {
                allowCoreThreadTimeOut(true)
            }
        val unpackLock = Any()
    }

    private fun retireOldRuntimes() {
        val old =
            File(context.filesDir, "runtime").listFiles().orEmpty().filter {
                it.name != archiveId &&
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

    private fun unpack(): File =
        RuntimeIntegrity.ensureRuntime(
            parent = File(context.filesDir, "runtime"),
            archiveId = archiveId,
            extractArchive = { tmp ->
                val cmd =
                    ProcessBuilder("/system/bin/tar", "-C", tmp.absolutePath, "-xzf", "-")
                        .redirectErrorStream(true)
                        .start()
                try {
                    discard(cmd.inputStream)
                    context.assets.open("runtime.tgz").use { input ->
                        cmd.outputStream.use { output -> input.copyTo(output, 128 * 1024) }
                    }
                    check(cmd.waitFor(150, TimeUnit.SECONDS) && cmd.exitValue() == 0)
                } finally {
                    if (cmd.isAlive) cmd.destroyForcibly()
                }
            },
        )

    private fun discard(stream: java.io.InputStream) {
        thread(isDaemon = true, name = "GatewayOutput") {
            runCatching {
                stream.use {
                    val buf = ByteArray(8192)
                    while (it.read(buf) >= 0) { /* Never forward data, credentials or chat logs. */ }
                }
            }
        }
    }

    /** One-shot conversion also works for remote conversations, without starting an agent. */
    fun convertDocument(id: String) {
        check(!disposed && PhoneProtocol.instance.matches(id))
        val cache = context.cacheDir.canonicalFile
        val input = File(cache, "office-$id.json")
        val output = File(cache, "office-$id.bin")
        require(input.canonicalFile == input && input.length() in 1..1_000_000 && output.createNewFile())
        val root = synchronized(unpackLock) { unpack() }
        val task = launch(root, input, output)
        try {
            if (BuildConfig.DEBUG) {
                thread(isDaemon = true, name = "OfficeFailure") {
                    runCatching {
                        task.errorStream.bufferedReader().useLines { lines ->
                            lines.filter { it.contains("Error:") }.forEach { line ->
                                val kind = line.substringBefore(':').takeIf { it.matches(Regex("[a-zA-Z]+Error")) }
                                Log.w("HermesDocument", "Converter stopped: ${kind ?: "format"}")
                            }
                        }
                    }
                }
            } else {
                discard(task.errorStream)
            }
            check(task.waitFor(90, TimeUnit.SECONDS) && task.exitValue() == 0)
            check(output.length() in 1..12_000_000)
        } finally {
            if (task.isAlive) task.destroyForcibly()
        }
    }

    private fun launch(
        root: File,
        input: File? = null,
        output: File? = null,
        account: Boolean = false,
    ): Process {
        val lib = context.applicationInfo.nativeLibraryDir
        val storage = File(context.noBackupFilesDir, "hermes-home")
        check(storage.isDirectory || storage.mkdir())
        val hostsFile = ToolHosts(context).dynamicHostsFile()
        val command =
            ProcessBuilder(
                "$lib/libproot.so",
                "-r",
                root.absolutePath,
                "-b",
                "/dev",
                "-b",
                "/proc",
                "-b",
                storage.absolutePath + ":/home/phone",
                "-b",
                hostsFile.absolutePath + ":/etc/hosts",
                "-w",
                "/runtime",
                "/usr/local/bin/python3",
                "-I",
                "-B",
                "-S",
                "-u",
                "-X",
                "utf8",
                when {
                    account -> "/runtime/phone_accounts.py"
                    input == null -> "/runtime/boot.py"
                    else -> "/app/plugins/phone_documents/office.py"
                },
            )
        if (input != null) command.redirectInput(input).redirectOutput(requireNotNull(output))
        command.directory(root)
        command.environment().apply {
            clear()
            put("PROOT_LOADER", "$lib/libloader.so")
            put("PROOT_TMP_DIR", context.cacheDir.absolutePath)
            put("TMPDIR", context.cacheDir.absolutePath)
            put("LD_LIBRARY_PATH", lib)
            put("LD_PRELOAD", "$lib/libtalloc.so")
            put("PATH", "/usr/local/bin:/usr/bin:/bin")
            put("HOME", "/home/phone")
            put("LANG", "C.UTF-8")
        }
        return command.start()
    }
}
