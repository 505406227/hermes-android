package app.hermes.android.gateway

import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import android.os.Process

/** One private callback per request. The service checks consent again after DNS and TLS. */
internal interface GuidePermission {
    fun allowed(): Boolean
    fun answer(text: String?)

    companion object {
        private const val DESCRIPTOR = "app.hermes.android.gateway.guide.v1"
        private const val ALLOWED = IBinder.FIRST_CALL_TRANSACTION
        private const val ANSWER = ALLOWED + 1

        fun bind(target: GuidePermission): IBinder = object : Binder() {
            override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                if (getCallingUid() != Process.myUid()) throw SecurityException()
                data.enforceInterface(DESCRIPTOR)
                when (code) {
                    ALLOWED -> {
                        if (reply == null || data.dataAvail() != 0) return false
                        reply.writeInt(if (target.allowed()) 1 else 0)
                    }
                    ANSWER -> {
                        if (data.dataAvail() > 16384) return false
                        val text = data.readString()
                        if (data.dataAvail() != 0 || (text?.length ?: 0) > 6000) return false
                        target.answer(text)
                    }
                    else -> return false
                }
                return true
            }
        }

        fun remote(remote: IBinder): GuidePermission = object : GuidePermission {
            override fun allowed(): Boolean {
                val input = Parcel.obtain()
                val result = Parcel.obtain()
                return try {
                    input.writeInterfaceToken(DESCRIPTOR)
                    remote.transact(ALLOWED, input, result, 0) && result.readInt() == 1
                } catch (_: Exception) {
                    false
                } finally {
                    input.recycle()
                    result.recycle()
                }
            }

            override fun answer(text: String?) {
                val data = Parcel.obtain()
                try {
                    data.writeInterfaceToken(DESCRIPTOR)
                    data.writeString(text)
                    remote.transact(ANSWER, data, null, IBinder.FLAG_ONEWAY)
                } catch (_: Exception) {
                    // The UI or its request is gone. Never replay a screen.
                } finally {
                    data.recycle()
                }
            }
        }
    }
}
