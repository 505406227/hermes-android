package app.hermes.android

import android.content.Context

/** Only the device id and acknowledgement state survive process death. No alias, calendar, position or token is persisted. */
internal class MobileRegistration(
    context: Context,
    scope: AccountStorageScope,
    profile: String,
    private val previous: Boolean,
) {
    private val prefs = context.applicationContext.accountPreferences("calendar_registration", scope.identity)
    private val key = if (previous) "previous:$profile" else "current:$profile"
    val deviceId: String? get() = prefs.getString(key, null)
    val withdrawn: Boolean get() = prefs.getString("$key:state", null) == "withdrawn"
    val withdrawalPending: Boolean get() = prefs.getString("$key:state", null) == "withdrawal"

    val status: String?
        get() =
            when (prefs.getString("$key:state", null)) {
                "withdrawal" -> if (previous) "未能确认旧版共享是否已撤销，请重试" else "已停止接收，尚未确认撤销共享"
                "registration" -> "已停止接收，尚未确认共享权限"
                "registered" -> "已停止接收，服务器可能仍保留授权"
                else -> null
            }

    fun prepare(
        id: String,
        withdrawing: Boolean,
    ) {
        require(!previous || withdrawing)
        if (deviceId?.let { it != id } == true || (withdrawing && !previous && deviceId == null)) throw MissingMobileBinding()
        check(withdrawing || !withdrawalPending)
        persist(id, if (withdrawing) "withdrawal" else "registration")
    }

    fun acknowledge(
        id: String,
        withdrawn: Boolean,
    ) {
        check(deviceId == id)
        check(prefs.getString("$key:state", null) == if (withdrawn) "withdrawal" else "registration")
        persist(id, if (withdrawn) "withdrawn" else "registered")
    }

    private fun persist(
        id: String,
        state: String,
    ) {
        val updates = mutableMapOf<String, Any?>(key to id, "$key:state" to state)
        if (state == "withdrawn" && !previous) {
            updates["$key:pending"] = null
            updates["$key:recent"] = null
        }
        check(prefs.commitOrRestore(updates))
    }
}
