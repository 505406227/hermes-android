package app.hermes.android.gateway

import android.content.Context
import org.json.JSONObject
import java.io.File

/**
 * PRoot has no Android DNS resolver. Publish only the names of explicitly added
 * HTTPS tool servers to this guest's private hosts file. Never change the OS network.
 */
internal class ToolHosts(private val app: Context) {
    private val names = File(app.noBackupFilesDir, "tool-hosts.json")
    private val root: File get() {
        val digest = app.assets.open("runtime.sha256").bufferedReader().use { it.readText().trim() }
        require(digest.matches(Regex("[0-9a-f]{64}")))
        return File(app.filesDir, "runtime/guest-$digest")
    }

    private fun stored() =
        if (names.isFile && names.length() < 262144) JSONObject(names.readText()) else JSONObject()

    fun update(name: String, host: String?) {
        require(name.matches(Regex("[a-z0-9][a-z0-9_-]{0,63}")))
        val current = stored()
        if (host == null) current.remove(name) else {
            require(host.matches(Regex("[a-z0-9.-]{1,253}")) && PublicLinks.url("https://$host/")?.host == host)
            current.put(name, host)
        }
        write(root, current, host)
        replace(names, current.toString())
    }

    fun refresh(guest: File) {
        if (names.exists()) runCatching { write(guest, stored(), null) }
    }

    private fun write(guest: File, hosts: JSONObject, required: String?) {
        val names = hosts.keys().asSequence().mapNotNull { hosts.optString(it).takeIf(String::isNotEmpty) }.toSet()
        val entries = buildString {
            append("127.0.0.1 localhost\n::1 localhost\n")
            for (host in names) {
                if (!host.matches(Regex("[a-z0-9.-]{1,253}"))) continue
                val ips = runCatching { PublicLinks.lookup(host) }.getOrDefault(emptyList())
                if (host == required) check(ips.isNotEmpty())
                for (address in ips.take(8)) append(address.hostAddress).append(' ').append(host).append('\n')
            }
        }
        val target = File(guest.canonicalFile, "etc/hosts")
        check(target.canonicalFile == target && target.isFile)
        replace(target, entries)
    }

    private fun replace(path: File, text: String) {
        val temp = File.createTempFile("hosts-", ".tmp", path.parentFile)
        try {
            temp.writeText(text)
            check(temp.renameTo(path))
        } finally {
            temp.delete()
        }
    }
}
