package app.hermes.android.gateway

import org.json.JSONObject
import java.io.Closeable
import java.util.concurrent.ExecutorService
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

internal fun accountCatalog(json: JSONObject): List<String> {
    val list = json.optJSONArray("models") ?: return emptyList()
    return (0 until minOf(600, list.length()))
        .mapNotNull {
            (list.opt(it) as? String)?.takeIf(PhoneProtocol.modelId::matches)
        }.distinct()
}

/** A sign-in belongs to a single bound service and to the screen that started it. */
internal class AccountSignIn(
    private val io: ExecutorService,
    private val watchdog: ScheduledExecutorService,
    private val launch: (AccountProvider) -> Process,
) : Closeable {
    private class Attempt(
        val id: String,
        val provider: AccountProvider,
    ) {
        var response = """{"status":"starting"}"""
        var active = true
        var child: Process? = null
    }

    private var current: Attempt? = null
    private var disposed = false
    private val catalogs = mutableMapOf<AccountProvider, List<String>>()

    @Synchronized fun busy() = current?.active == true

    @Synchronized
    fun start(
        request: JSONObject,
        save: (AccountProvider, String) -> String,
    ): String {
        check(!disposed && !busy())
        val id = request.getString("id")
        require(PhoneProtocol.instance.matches(id))
        val attempt = Attempt(id, requireNotNull(AccountProvider.forId(request.getString("provider"))))
        current = attempt
        io.execute {
            try {
                val result = run(attempt.provider, "login", attempt)
                synchronized(this) {
                    if (attempt !== current || !attempt.active) return@execute
                    val state = result.optString("status")
                    if (state == "approved") {
                        val models = accountCatalog(result)
                        val model = result.getString("model").takeIf { it in models }.orEmpty()
                        val service = save(attempt.provider, model)
                        catalogs[attempt.provider] = models
                        attempt.response = JSONObject().put("status", "approved").put("id", service).toString()
                    } else {
                        val status = state.takeIf { it == "expired" || it == "denied" } ?: "error"
                        attempt.response = JSONObject().put("status", status).toString()
                    }
                    attempt.active = false
                }
            } catch (_: Exception) {
                synchronized(this) {
                    if (attempt === current) {
                        attempt.response = """{"status":"error"}"""
                        attempt.active = false
                    }
                }
            }
        }
        return attempt.response
    }

    @Synchronized
    fun poll(id: String): String = current?.takeIf { it.id == id }?.response ?: """{"status":"cancelled"}"""

    @Synchronized
    fun finish(id: String) {
        val attempt = current?.takeIf { it.id == id } ?: return
        current = null
        attempt.active = false
        attempt.child?.let {
            runCatching { it.outputStream.close() }
            watchdog.schedule({ if (it.isAlive) it.destroy() }, 1, TimeUnit.SECONDS)
        }
    }

    private fun request(
        provider: AccountProvider,
        action: String,
        read: CatalogRead? = null,
    ): JSONObject {
        val task =
            synchronized(this) {
                check(!disposed && !busy())
                io.submit<JSONObject> { run(provider, action, read = read) }
            }
        return task.get()
    }

    fun models(
        provider: AccountProvider,
        read: CatalogRead? = null,
    ): List<String> {
        synchronized(this) { catalogs.remove(provider)?.let { return it } }
        val reply = request(provider, "models", read)
        check(reply.optString("status") == "models")
        return accountCatalog(reply)
    }

    fun forget(provider: AccountProvider) {
        check(request(provider, "forget").optString("status") == "removed")
        synchronized(this) { catalogs.remove(provider) }
    }

    private fun run(
        provider: AccountProvider,
        action: String,
        attempt: Attempt? = null,
        read: CatalogRead? = null,
    ): JSONObject {
        synchronized(this) { check(!disposed && (attempt == null || current === attempt)) }
        val child = launch(provider)
        try {
            read?.attach { if (child.isAlive) child.destroy() }
            synchronized(this) {
                check(!disposed && (attempt == null || current === attempt))
                attempt?.child = child
            }
            val deadline = watchdog.schedule({ if (child.isAlive) child.destroy() }, if (attempt == null) 70L else 1950L, TimeUnit.SECONDS)
            try {
                val request = JSONObject().put("provider", provider.slug).put("action", action)
                child.outputStream.write((request.toString() + "\n").toByteArray())
                child.outputStream.flush()
                val reader = child.inputStream.bufferedReader()

                fun receive() = JSONObject(requireNotNull(reader.readLine()?.takeIf { it.length < 150000 }))
                val first = receive()
                if (attempt == null || first.optString("status") != "code") return first
                val challenge = AccountChallenge.read(provider, first)
                synchronized(this) {
                    check(current === attempt && attempt.active)
                    attempt.response =
                        JSONObject()
                            .put("status", "code")
                            .put("code", challenge.code)
                            .put("link", challenge.link)
                            .toString()
                }
                return receive()
            } finally {
                deadline.cancel(false)
            }
        } finally {
            synchronized(this) { attempt?.child = null }
            runCatching { child.outputStream.close() }
            if (!child.waitFor(2, TimeUnit.SECONDS)) child.destroyForcibly()
            runCatching { child.inputStream.close() }
        }
    }

    @Synchronized
    override fun close() {
        disposed = true
        current?.let { finish(it.id) }
        catalogs.clear()
    }
}
