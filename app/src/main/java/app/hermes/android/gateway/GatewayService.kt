package app.hermes.android.gateway

import android.app.Service
import android.content.Intent
import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import android.os.Process
import app.hermes.android.phoneTextDigest
import org.json.JSONArray
import org.json.JSONObject

/** No activity, receiver or implicit intent. Each transaction is also bound to the caller and home. */
class GatewayService : Service() {
    private lateinit var worker: RuntimeWorker
    private val catalogs = mutableMapOf<String, CatalogRead>()
    private val cancelled = linkedSetOf<String>()

    private fun cancelCatalogs() {
        val pending =
            synchronized(catalogs) {
                cancelled.clear()
                catalogs.values.toList().also { catalogs.clear() }
            }
        pending.forEach(CatalogRead::cancel)
    }

    private val vault by lazy { ProviderVault(applicationContext) }

    @Synchronized
    override fun onBind(intent: Intent): IBinder {
        val current = RuntimeWorker(applicationContext)
        worker = current
        return object : Binder() {
            override fun onTransact(
                code: Int,
                data: Parcel,
                reply: Parcel?,
                flags: Int,
            ): Boolean {
                if (code !in PhoneProtocol.SETTINGS..PhoneProtocol.RELAY_SAMPLE || reply == null) return false
                if (getCallingUid() != Process.myUid()) throw SecurityException()
                data.enforceInterface(PhoneProtocol.DESCRIPTOR)
                if (data.dataAvail() > 16384) throw SecurityException()
                val instance = data.readString().orEmpty()
                val input =
                    when (code) {
                        PhoneProtocol.CONFIGURE, PhoneProtocol.MODELS, PhoneProtocol.FORGET, PhoneProtocol.DOCUMENT,
                        PhoneProtocol.ACCOUNT_START, PhoneProtocol.ACCOUNT_POLL, PhoneProtocol.ACCOUNT_FINISH,
                        PhoneProtocol.CANCEL_MODELS, PhoneProtocol.RELAY_SAMPLE,
                        -> data.readString()
                        else -> null
                    }
                if (data.dataAvail() != 0) throw SecurityException()
                return try {
                    val result =
                        if (code == PhoneProtocol.DOCUMENT) {
                            check(current === worker && instance == vault.instance)
                            current.convertDocument(requireNotNull(input))
                            "ok"
                        } else if (code == PhoneProtocol.RELAY_SAMPLE) {
                            check(current === worker && instance == vault.instance)
                            current.relaySample(requireNotNull(input))
                        } else if (code == PhoneProtocol.CANCEL_MODELS) {
                            check(current === worker && instance == vault.instance)
                            val id = requireNotNull(input)
                            require(PhoneProtocol.instance.matches(id))
                            val read =
                                synchronized(catalogs) {
                                    catalogs[id] ?: run {
                                        // A cancellation transaction can overtake the original binder request.
                                        if (cancelled.size >= 32) cancelled.remove(cancelled.first())
                                        cancelled.add(id)
                                        null
                                    }
                                }
                            read?.cancel()
                            "ok"
                        } else if (code == PhoneProtocol.MODELS) {
                            check(current === worker && instance == vault.instance)
                            val arguments = JSONObject(requireNotNull(input))
                            val id = arguments.getString("request")
                            require(PhoneProtocol.instance.matches(id))
                            val read = CatalogRead()
                            synchronized(catalogs) {
                                check(!cancelled.remove(id) && id !in catalogs)
                                catalogs[id] = read
                            }
                            try {
                                val profile = vault.resolve(arguments)
                                val models =
                                    profile.account?.let {
                                        check(current.idle())
                                        current.accounts.models(it, read)
                                    } ?: ProviderModels.list(profile, read)
                                JSONObject().put("models", JSONArray(models)).toString()
                            } catch (failure: CatalogFailure) {
                                JSONObject()
                                    .put("issue", failure.issue.name)
                                    .put("retryAfterMs", failure.retryAfterMs)
                                    .toString()
                            } finally {
                                synchronized(catalogs) { catalogs.remove(id, read) }
                            }
                        } else {
                            handle(current, code, instance, input)
                        }
                    reply.writeNoException()
                    reply.writeString(result)
                    true
                } catch (failure: Exception) {
                    if (app.hermes.android.BuildConfig.DEBUG && code == PhoneProtocol.DOCUMENT) {
                        val frame = failure.stackTrace.firstOrNull { it.className.endsWith(".RuntimeWorker") }
                        android.util.Log.w("HermesDocument", "${failure.javaClass.simpleName} at ${frame?.lineNumber}")
                    }
                    reply.writeException(IllegalStateException("Gateway not available"))
                    true
                }
            }
        }
    }

    private val requests = Any()

    private fun handle(
        current: RuntimeWorker,
        opcode: Int,
        home: String,
        input: String?,
    ): String =
        synchronized(requests) {
            check(current === worker)
            if (opcode == PhoneProtocol.SETTINGS) return@synchronized vault.summary()
            require(home == vault.instance)
            when (opcode) {
                PhoneProtocol.ACCOUNT_START -> {
                    check(current.idle())
                    return@synchronized current.accounts.start(JSONObject(requireNotNull(input)), vault::rememberAccount)
                }
                PhoneProtocol.ACCOUNT_POLL -> return@synchronized current.accounts.poll(requireNotNull(input))
                PhoneProtocol.ACCOUNT_FINISH -> current.accounts.finish(requireNotNull(input))
                PhoneProtocol.CONFIGURE -> {
                    check(current.idle())
                    vault.save(JSONObject(requireNotNull(input)))
                }
                PhoneProtocol.START ->
                    if (current.idle()) {
                        current.start(
                            vault.read(),
                            phoneTextDigest(vault.instance),
                            vault::store,
                            applyModel = vault.pendingModelApply(),
                            onStarted = vault::clearPendingModelApply,
                        )
                    }
                PhoneProtocol.STATE -> Unit
                PhoneProtocol.HTTP, PhoneProtocol.SOCKET -> return@synchronized current.grant(opcode == PhoneProtocol.SOCKET)
                PhoneProtocol.STOP -> current.stop()
                PhoneProtocol.FORGET -> {
                    check(current.idle())
                    vault
                        .read()
                        .single { it.id == input }
                        .account
                        ?.let(current.accounts::forget)
                    vault.forget(requireNotNull(input))
                }
                else -> throw SecurityException()
            }
            current.status()
        }

    override fun onUnbind(intent: Intent?): Boolean {
        cancelCatalogs()
        if (::worker.isInitialized) worker.close()
        return false
    }

    override fun onDestroy() {
        cancelCatalogs()
        if (::worker.isInitialized) worker.close()
        super.onDestroy()
    }
}
