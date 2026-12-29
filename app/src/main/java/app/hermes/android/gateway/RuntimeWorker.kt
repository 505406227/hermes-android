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
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** One worker per bound Android service. Its home survives replacing the immutable runtime. */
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
        val value = ledger.sample(query.getString("subject"), if (query.has("cursor")) query.getLong("cursor") else null)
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
                            err is NoSpace -> "storage"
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

    private class NoSpace : IOException()

    private companion object {
        // Android can rebind the service before the previous worker has finished stopping.
        // Keep home access and port reservation behind the previous close, even across workers.
        val io =
            ThreadPoolExecutor(1, 1, 30, TimeUnit.SECONDS, LinkedBlockingQueue()).apply {
                allowCoreThreadTimeOut(true)
            }
        val unpackLock = Any()
        val guestName = Regex("guest-[0-9a-f]{64}")
    }

    private fun retireOldRuntimes() {
        val old =
            File(context.filesDir, "runtime").listFiles().orEmpty().filter {
                it.name != archiveId && guestName.matches(it.name) && File(it, "ready").isFile
            }
        if (old.isNotEmpty()) {
            thread(isDaemon = true, name = "GatewayCleanup") {
                synchronized(unpackLock) {
                    old.forEach { runCatching { removeTree(it) } }
                }
            }
        }
    }

    private fun unpack(): File {
        val parent = File(context.filesDir, "runtime").also { check(it.isDirectory || it.mkdir()) }
        val root = File(parent, archiveId)
        check(root.canonicalFile.parentFile == parent.canonicalFile)
        if (File(root, "ready").isFile) return root
        // Only clean staging directories generated by this app. Never traverse a guest symlink.
        val prefix = "unpack-"
        parent.listFiles()?.filter { it.name.matches(Regex("unpack-[0-9a-f-]{36}")) }?.forEach(::removeTree)
        if (parent.usableSpace < 480L * 1024 * 1024) throw NoSpace()
        val tmp = File(parent, prefix + UUID.randomUUID())
        check(tmp.mkdir())
        try {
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
            check(File(tmp, "runtime/boot.py").isFile && File(tmp, "app/hermes_cli/main.py").isFile)
            check(File(tmp, "ready").createNewFile() && tmp.renameTo(root))
        } finally {
            if (tmp.exists()) removeTree(tmp)
        }
        return root
    }

    private fun removeTree(dir: File) {
        if (!java.nio.file.Files
                .isSymbolicLink(dir.toPath()) &&
            dir.isDirectory
        ) {
            dir.listFiles()?.forEach(::removeTree)
        }
        dir.delete()
    }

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
