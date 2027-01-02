package app.hermes.android.gateway

import android.content.Context
import app.hermes.android.runtime.engine.HostsFileWriter
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
import java.net.InetAddress
import java.nio.file.Files

/**
 * PRoot has no Android DNS resolver. Resolve only saved HTTPS tools and the selected
 * native model providers into a dynamic hosts file isolated under
 * `noBackupFilesDir/runtime-state/hosts`, strictly separated from the immutable
 * extracted rootfs (`filesDir/runtime/guest-<sha256>`) so the guest image remains
 * read-only and verifiable. Never change the OS network.
 */
internal class ToolHosts internal constructor(
    private val noBackupDir: File,
    private val lookup: (String) -> List<InetAddress> = { host -> PublicLinks.lookup(host) },
    private val validateHost: (String) -> Boolean = { host ->
        host.matches(HOST_PATTERN) && PublicLinks.url("https://$host/")?.host == host
    },
) {
    constructor(app: Context) : this(noBackupDir = app.noBackupFilesDir)

    private val names: File
        get() = File(baseDir(), HOSTS_INDEX_FILE)

    private fun baseDir(): File {
        val base = noBackupDir.canonicalFile
        if (!base.exists()) check(base.mkdirs() || base.isDirectory)
        return base
    }

    private fun stored(): JSONObject {
        val file = names
        check(!Files.isSymbolicLink(file.toPath()))
        return if (file.isFile && file.length() < MAX_INDEX_BYTES) JSONObject(file.readText()) else JSONObject()
    }

    private fun storedForRefresh(): JSONObject {
        check(!Files.isSymbolicLink(names.toPath()))
        return runCatching { stored() }.getOrDefault(JSONObject())
    }

    private fun <T> withFileLock(block: () -> T): T =
        synchronized(lock) {
            val lockFile = File(baseDir(), LOCK_FILE_NAME)
            check(!Files.isSymbolicLink(lockFile.toPath()))
            RandomAccessFile(lockFile, "rw").use { raf ->
                val fileLock = raf.channel.lock()
                try {
                    block()
                } finally {
                    runCatching { fileLock.release() }
                }
            }
        }

    /**
     * Ensures `noBackupFilesDir/runtime-state/hosts` exists as a regular non-symlink file
     * initialized with at least [DEFAULT_HOSTS], suitable for bind-mounting onto `/etc/hosts`.
     */
    fun dynamicHostsFile(): File = withFileLock { HostsFileWriter.ensureDynamicHostsFile(baseDir()) }

    fun update(
        name: String,
        host: String?,
        beforeWrite: () -> Unit = {},
    ) {
        require(name.matches(ENTRY_NAME_PATTERN))
        withFileLock {
            val current = stored()
            if (host == null) {
                current.remove(name)
            } else {
                require(validateHost(host))
                current.put(name, host)
            }
            // Tool changes run in the UI process. Preserve active account hosts across those updates.
            val target = HostsFileWriter.ensureDynamicHostsFile(baseDir())
            val previousHosts = target.readText()
            val providers =
                previousHosts
                    .lineSequence()
                    .filter { it.startsWith("# account ") }
                    .mapNotNull { AccountProvider.forId(it.removePrefix("# account ")) }
                    .toSet()
            val entries = buildEntries(current, host, providers)
            beforeWrite()
            val currentTarget = HostsFileWriter.ensureDynamicHostsFile(baseDir())
            HostsFileWriter.writeAtomic(currentTarget, entries)
            try {
                beforeWrite()
                HostsFileWriter.writeAtomic(names, current.toString())
            } catch (failure: Throwable) {
                runCatching { HostsFileWriter.writeAtomic(currentTarget, previousHosts) }
                throw failure
            }
        }
    }

    /**
     * Refreshes `noBackupFilesDir/runtime-state/hosts` from persisted `tool-hosts.json`
     * plus active [providers]. The immutable [guest] rootfs is never mutated so runtime
     * upgrades preserve `tool-hosts.json` and leave `guest/etc/hosts` untouched.
     */
    fun refresh(
        @Suppress("UNUSED_PARAMETER") guest: File,
        providers: Collection<AccountProvider>,
    ) {
        withFileLock {
            val entries = buildEntries(storedForRefresh(), null, providers.toSet())
            HostsFileWriter.writeAtomic(HostsFileWriter.ensureDynamicHostsFile(baseDir()), entries)
        }
    }

    private fun buildEntries(
        hosts: JSONObject,
        required: String?,
        providers: Set<AccountProvider>,
    ): String {
        val hostNames =
            hosts
                .keys()
                .asSequence()
                .mapNotNull { hosts.optString(it).takeIf(String::isNotEmpty) }
                .toMutableSet()
        providers.flatMapTo(hostNames) { it.hosts }
        return buildString {
            append(DEFAULT_HOSTS)
            for (provider in providers) append("# account ").append(provider.slug).append('\n')
            for (host in hostNames) {
                if (!host.matches(HOST_PATTERN)) continue
                val ips = runCatching { lookup(host) }.getOrDefault(emptyList())
                if (host == required) check(ips.isNotEmpty())
                for (address in ips.take(8)) {
                    val literal = address.hostAddress ?: continue
                    append(literal).append(' ').append(host).append('\n')
                }
            }
        }
    }

    companion object {
        const val DEFAULT_HOSTS = HostsFileWriter.DEFAULT_HOSTS
        internal const val STATE_DIR_NAME = HostsFileWriter.STATE_DIR_NAME
        internal const val HOSTS_FILE_NAME = HostsFileWriter.HOSTS_FILE_NAME
        internal const val HOSTS_INDEX_FILE = "tool-hosts.json"
        private const val LOCK_FILE_NAME = "tool-hosts.lock"
        private const val MAX_INDEX_BYTES = 262_144L
        private val ENTRY_NAME_PATTERN = Regex("[a-z0-9][a-z0-9_-]{0,63}")
        private val HOST_PATTERN = Regex("[a-z0-9.-]{1,253}")
        private val lock = Any()
    }
}
