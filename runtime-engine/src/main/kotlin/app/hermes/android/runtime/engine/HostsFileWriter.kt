package app.hermes.android.runtime.engine

import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * Pure-JVM atomic writer for `noBackupFilesDir/runtime-state/hosts`, strictly separated from the
 * immutable extracted PRoot rootfs (`filesDir/runtime/guest-<sha256>`).
 */
object HostsFileWriter {
    const val DEFAULT_HOSTS = "127.0.0.1 localhost\n::1 localhost\n"
    const val STATE_DIR_NAME = "runtime-state"
    const val HOSTS_FILE_NAME = "hosts"
    const val MAX_HOSTS_BYTES = 2_000_000L
    const val MAX_ENTRIES = 128

    private val HOST_PATTERN = Regex("[a-z0-9]([a-z0-9.-]{0,251}[a-z0-9])?")
    private val COMMENT_PATTERN = Regex("[a-zA-Z0-9._:/ -]{1,128}")

    /**
     * Ensures `noBackupDir/runtime-state/hosts` exists as a regular non-symlink file initialized
     * with at least [DEFAULT_HOSTS], suitable for bind-mounting onto `/etc/hosts`.
     */
    fun ensureDynamicHostsFile(noBackupDir: File): File {
        val dir = ensureStateDir(noBackupDir)
        val file = File(dir, HOSTS_FILE_NAME)
        check(!Files.isSymbolicLink(file.toPath()))
        if (!file.exists()) {
            writeAtomic(file, DEFAULT_HOSTS)
        } else {
            check(file.isFile && file.length() <= MAX_HOSTS_BYTES)
            check(file.canonicalFile == file)
            if (file.length() == 0L) writeAtomic(file, DEFAULT_HOSTS)
        }
        return file
    }

    /**
     * Validates and atomically writes [entries] (`ip to host`) plus [DEFAULT_HOSTS] and optional
     * safe comment headers to `noBackupDir/runtime-state/hosts`.
     */
    fun writeEntries(
        noBackupDir: File,
        entries: List<Pair<String, String>>,
        commentLines: List<String> = emptyList(),
    ): File {
        require(entries.size <= MAX_ENTRIES) { "Too many hosts entries: ${entries.size}" }
        val text =
            buildString {
                append(DEFAULT_HOSTS)
                for (comment in commentLines) {
                    require(COMMENT_PATTERN.matches(comment)) { "Invalid hosts comment line" }
                    append("# ").append(comment).append('\n')
                }
                for ((ip, host) in entries) {
                    require(isValidIpLiteral(ip)) { "Invalid IP literal in hosts entry" }
                    require(isValidHostname(host)) { "Invalid hostname in hosts entry" }
                    append(ip).append(' ').append(host).append('\n')
                }
            }
        require(text.toByteArray(Charsets.UTF_8).size <= MAX_HOSTS_BYTES) {
            "Hosts file exceeds maximum size"
        }
        val target = ensureDynamicHostsFile(noBackupDir)
        writeAtomic(target, text)
        return target
    }

    /** Atomically replaces [path] with UTF-8 [text], refusing symlinks. */
    fun writeAtomic(
        path: File,
        text: String,
    ) {
        check(!Files.isSymbolicLink(path.toPath()))
        val parent = requireNotNull(path.parentFile) { "Target path has no parent directory: $path" }
        check(!Files.isSymbolicLink(parent.toPath()) && parent.isDirectory)
        val temp = File.createTempFile("hosts-", ".tmp", parent)
        try {
            temp.outputStream().use { out ->
                out.write(text.toByteArray(Charsets.UTF_8))
                out.fd.sync()
            }
            try {
                Files.move(
                    temp.toPath(),
                    path.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE,
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(temp.toPath(), path.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            runCatching { if (temp.exists()) temp.delete() }
        }
    }

    fun isValidHostname(host: String): Boolean =
        host.length in 1..253 &&
            HOST_PATTERN.matches(host) &&
            !host.contains("..") &&
            host.split('.').all { label ->
                label.isNotEmpty() && label.length <= 63 && !label.startsWith('-') && !label.endsWith('-')
            }

    /** Pure-JVM strict parser for IPv4 and IPv6 literals without performing any DNS lookup. */
    fun isValidIpLiteral(raw: String): Boolean {
        if (raw.isEmpty() || raw.length > 45) return false
        if (raw.any { it.isWhitespace() || it.isISOControl() || it == '%' }) return false
        return if (':' in raw) isValidIpv6(raw) else isValidIpv4(raw)
    }

    private fun isValidIpv4(raw: String): Boolean {
        val parts = raw.split('.')
        if (parts.size != 4) return false
        for (part in parts) {
            if (part.isEmpty() || part.length > 3) return false
            if (part.length > 1 && part.startsWith('0')) return false
            if (part.any { it !in '0'..'9' }) return false
            val value = part.toIntOrNull() ?: return false
            if (value !in 0..255) return false
        }
        return true
    }

    private fun isValidIpv6(raw: String): Boolean {
        if (raw.contains(":::")) return false
        val doubleColonIndex = raw.indexOf("::")
        if (doubleColonIndex >= 0 && raw.indexOf("::", doubleColonIndex + 2) >= 0) return false
        val halves = raw.split("::")
        val left = if (halves[0].isEmpty()) emptyList() else halves[0].split(':')
        val right =
            if (halves.size == 1 || halves[1].isEmpty()) emptyList() else halves[1].split(':')
        val allGroups = left + right
        var totalWords = 0
        for ((index, group) in allGroups.withIndex()) {
            val isLast = index == allGroups.lastIndex
            if ('.' in group) {
                if (!isLast || !isValidIpv4(group)) return false
                totalWords += 2
            } else {
                if (group.isEmpty() || group.length > 4) return false
                if (group.any { ch -> ch !in '0'..'9' && ch !in 'a'..'f' && ch !in 'A'..'F' }) {
                    return false
                }
                totalWords += 1
            }
        }
        return if (doubleColonIndex >= 0) totalWords < 8 else totalWords == 8
    }

    private fun ensureStateDir(noBackupDir: File): File {
        val base = noBackupDir.canonicalFile
        check(!Files.isSymbolicLink(base.toPath()))
        if (!base.exists()) check(base.mkdirs() || base.isDirectory)
        check(!Files.isSymbolicLink(base.toPath()) && base.isDirectory)
        val dir = File(base, STATE_DIR_NAME)
        check(!Files.isSymbolicLink(dir.toPath()))
        if (!dir.exists()) check(dir.mkdirs() || dir.isDirectory)
        check(!Files.isSymbolicLink(dir.toPath()) && dir.isDirectory)
        check(dir.canonicalFile == File(base, STATE_DIR_NAME))
        return dir
    }
}
