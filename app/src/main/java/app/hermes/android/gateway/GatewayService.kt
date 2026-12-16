package app.hermes.android.gateway

import android.app.Service
import android.content.Intent
import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import android.os.Process
import org.json.JSONArray
import org.json.JSONObject

/** No activity, receiver or implicit intent. Each transaction is also bound to the caller and home. */
class GatewayService : Service() {
    private lateinit var worker: RuntimeWorker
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
                if (code !in PhoneProtocol.SETTINGS..PhoneProtocol.DOCUMENT || reply == null) return false
                if (getCallingUid() != Process.myUid()) throw SecurityException()
                data.enforceInterface(PhoneProtocol.DESCRIPTOR)
                if (data.dataAvail() > 16384) throw SecurityException()
                val instance = data.readString().orEmpty()
                val input =
                    when (code) {
                        PhoneProtocol.CONFIGURE, PhoneProtocol.MODELS, PhoneProtocol.FORGET, PhoneProtocol.DOCUMENT -> data.readString()
                        else -> null
                    }
                if (data.dataAvail() != 0) throw SecurityException()
                return try {
                    val result =
                        if (code == PhoneProtocol.DOCUMENT) {
                            check(current === worker && instance == vault.instance)
                            current.convertDocument(requireNotNull(input))
                            "ok"
                        } else if (code == PhoneProtocol.MODELS) {
                            check(current === worker && instance == vault.instance)
                            val profile = vault.resolve(JSONObject(requireNotNull(input)))
                            JSONArray(ProviderModels.list(profile)).toString()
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
                PhoneProtocol.CONFIGURE -> {
                    check(current.idle())
                    vault.save(JSONObject(requireNotNull(input)))
                }
                PhoneProtocol.START -> if (current.idle()) current.start(vault.read(), vault::store)
                PhoneProtocol.STATE -> Unit
                PhoneProtocol.HTTP, PhoneProtocol.SOCKET -> return@synchronized current.grant(opcode == PhoneProtocol.SOCKET)
                PhoneProtocol.STOP -> current.stop()
                PhoneProtocol.FORGET -> {
                    check(current.idle())
                    vault.forget(requireNotNull(input))
                }
                else -> throw SecurityException()
            }
            current.status()
        }

    override fun onUnbind(intent: Intent?): Boolean {
        if (::worker.isInitialized) worker.close()
        return false
    }

    override fun onDestroy() {
        if (::worker.isInitialized) worker.close()
        super.onDestroy()
    }
}
