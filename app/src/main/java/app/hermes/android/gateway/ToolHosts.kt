package app.hermes.android.gateway

import android.content.Context
import org.json.JSONObject
import java.io.File

/**
 * PRoot has no Android DNS resolver. Resolve only saved HTTPS tools and the selected
 * native model providers into this guest's private hosts file. Never change the OS network.
 */
internal class ToolHosts(
    private val app: Context,
) {
    private val names = File(app.noBackupFilesDir, "tool-hosts.json")
    private val root: File
        get() {
            val digest =
                app.assets
                    .open("runtime.sha256")
                    .bufferedReader()
                    .use { it.readText().trim() }
            require(digest.matches(Regex("[0-9a-f]{64}")))
            return File(app.filesDir, "runtime/guest-$digest")
        }

    private fun stored() = if (names.isFile && names.length() < 262144) JSONObject(names.readText()) else JSONObject()

    fun update(
        name: String,
        host: String?,
        beforeWrite: () -> Unit = {},
    ) {
        require(name.matches(Regex("[a-z0-9][a-z0-9_-]{0,63}")))
        val current = stored()
        if (host == null) {
            current.remove(name)
        } else {
            require(host.matches(Regex("[a-z0-9.-]{1,253}")) && PublicLinks.url("https://$host/")?.host == host)
            current.put(name, host)
        }
        val guest = root
        // Tool changes run in the UI process. Preserve active account hosts across those updates.
        val target = hostFile(guest)
        val providers =
            target.useLines { lines ->
                lines
                    .filter { it.startsWith("# account ") }
                    .mapNotNull { AccountProvider.forId(it.removePrefix("# account ")) }
                    .toSet()
            }
        val entries = buildEntries(current, host, providers)
        beforeWrite()
        replace(hostFile(guest), entries)
        replace(names, current.toString())
    }

    fun refresh(
        guest: File,
        providers: Collection<AccountProvider>,
    ) {
        val entries = buildEntries(runCatching { stored() }.getOrDefault(JSONObject()), null, providers.toSet())
        replace(hostFile(guest), entries)
    }

    private fun hostFile(guest: File) =
        File(guest.canonicalFile, "etc/hosts").also {
            check(it.canonicalFile == it && it.isFile && it.length() <= 2_000_000)
        }

    private fun buildEntries(
        hosts: JSONObject,
        required: String?,
        providers: Set<AccountProvider>,
    ): String {
        val names =
            hosts
                .keys()
                .asSequence()
                .mapNotNull { hosts.optString(it).takeIf(String::isNotEmpty) }
                .toMutableSet()
        providers.flatMapTo(names) { it.hosts }
        return buildString {
            append("127.0.0.1 localhost\n::1 localhost\n")
            for (provider in providers) append("# account ").append(provider.slug).append('\n')
            for (host in names) {
                if (!host.matches(Regex("[a-z0-9.-]{1,253}"))) continue
                val ips = runCatching { PublicLinks.lookup(host) }.getOrDefault(emptyList())
                if (host == required) check(ips.isNotEmpty())
                for (address in ips.take(8)) append(address.hostAddress).append(' ').append(host).append('\n')
            }
        }
    }

    private fun replace(
        path: File,
        text: String,
    ) {
        val temp = File.createTempFile("hosts-", ".tmp", path.parentFile)
        try {
            temp.writeText(text)
            check(temp.renameTo(path))
        } finally {
            temp.delete()
        }
    }
}
