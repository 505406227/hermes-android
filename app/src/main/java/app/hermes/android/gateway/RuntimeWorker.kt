package app.hermes.android.gateway

import android.content.Context
import android.util.Log
import app.hermes.android.BuildConfig
import org.json.JSONObject
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** One worker per bound Android service. Its home survives replacing the immutable runtime. */
internal class RuntimeWorker(
    private val context: Context,
) : Closeable {
    private val archiveId by lazy {
        val digest = context.assets.open("runtime.sha256").bufferedReader().use { it.readText().trim() }
        require(digest.matches(Regex("[0-9a-f]{64}")))
        "guest-$digest"
    }
    private val io = Executors.newSingleThreadExecutor()
    private val watchdog = Executors.newSingleThreadScheduledExecutor()

    @Volatile private var state = PhoneProtocol.STOPPED

    @Volatile private var child: Process? = null

    @Volatile private var port = 0

    @Volatile private var disposed = false
    private var relay: ModelRelay? = null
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
            .toString()
    }

    fun idle(): Boolean =
        state !in setOf(PhoneProtocol.UNPACKING, PhoneProtocol.STARTING, PhoneProtocol.STOPPING) &&
            child?.isAlive != true

    @Synchronized
    fun start(provider: Provider) {
        check(!disposed)
        if (!idle()) return
        transition(PhoneProtocol.UNPACKING)
        io.execute {
            try {
                closeProcesses()
                val guest = synchronized(unpackLock) { unpack() }
                if (cancelled()) return@execute
                transition(PhoneProtocol.STARTING)
                val proxy = ModelRelay(provider)
                relay = proxy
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
                            .put("zone", TimeZone.getDefault().id)
                            .put("model", provider.model)
                            .toString(),
                    )
                    port = receive("READY ").toInt().also { require(it in 1..65535) }
                    if (!cancelled()) {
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
        val job =
            io.submit<String> {
                check(!cancelled() && child?.isAlive == true)
                send(if (socket) "interactive" else "native-http")
                receive("GRANT ").also { check(PhoneProtocol.ticket.matches(it)) }
            }
        return try {
            job.get(12, TimeUnit.SECONDS)
        } catch (e: Exception) {
            job.cancel(true)
            child?.destroy()
            throw IOException("grant unavailable")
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
        relay?.close()
        relay = null
        port = 0
        child = null
    }

    @Synchronized
    override fun close() {
        if (disposed) return
        stop()
        disposed = true
        io.shutdown()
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

    private fun launch(root: File): Process {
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
                "/runtime/boot.py",
            )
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
