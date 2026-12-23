package app.hermes.android

import android.content.Context

/** Only the device id and acknowledgement state survive process death. No alias, calendar, position or token is persisted. */
internal class MobileRegistration(
    context: Context,
    scope: AccountStorageScope,
    profile: String,
    private val previous: Boolean,
    private val original: PhoneProfileAccess? = null,
) {
    private val prefs = context.applicationContext.accountPreferences("calendar_registration", scope.identity)
    private val key = if (previous) "previous:$profile" else "current:$profile"
    val retired: Boolean get() = prefs.getString("$key:state", null) in setOf("retired", "repairing")
    val registered: Boolean get() = prefs.getString("$key:state", null) == "registered"
    val deviceId: String? get() = prefs.getString(key, null)?.takeUnless { retired }
    val withdrawn: Boolean get() = prefs.getString("$key:state", null) == "withdrawn"
    val withdrawalPending: Boolean get() = prefs.getString("$key:state", null) in setOf("withdrawal", "temporary")

    val status: String?
        get() =
            when (prefs.getString("$key:state", null)) {
                "retired", "repairing" ->
                    if (prefs.getBoolean("$key:retired_unverified", false)) "原 Bot 的本机授权已停用。旧任务结果和服务器登记未确认。"
                    else "原 Bot 的本机授权已停用。服务器登记未确认。请重新配对并授权。"
                "withdrawal" -> if (previous) "未能确认旧版共享是否已撤销，请重试" else "已停止接收，尚未确认撤销共享"
                "temporary" -> "上次临时登记尚未确认撤销，请先撤销。手机不会继续执行请求。"
                "registration" -> "已停止接收，尚未确认共享权限"
                "registered" -> "已停止接收，服务器可能仍保留授权"
                else -> null
            }

    fun prepare(
        id: String,
        withdrawing: Boolean,
        resetting: Boolean = false,
    ) = synchronized(prefs) {
        check(original?.current != false)
        require(!previous || withdrawing)
        check(!resetting || !previous && !withdrawing)
        if (retired && !resetting) throw MobileSetupProblem("原 Bot 的本机授权已停用，请先重新配对。", SharingAvailability.Denied)
        if (deviceId?.let { it != id } == true || (withdrawing && !previous && deviceId == null)) throw MissingMobileBinding()
        check(withdrawing || !withdrawalPending)
        persist(id, if (withdrawing) "withdrawal" else if (resetting) "repairing" else "registration")
    }

    fun acknowledge(
        id: String,
        withdrawn: Boolean,
        beforeActivate: () -> Unit = {},
    ) = synchronized(prefs) {
        check(original?.current != false)
        check(prefs.getString(key, null) == id)
        val state = prefs.getString("$key:state", null)
        check(if (withdrawn) state == "withdrawal" else state in setOf("registration", "repairing"))
        if (!withdrawn) beforeActivate()
        check(original?.current != false)
        persist(id, if (withdrawn) "withdrawn" else "registered")
    }

    /** Mark before publishing a write scope. Process death can never silently restore it. */
    fun temporary(id: String) = synchronized(prefs) {
        check(original?.current != false)
        check(!previous && deviceId == id && prefs.getString("$key:state", null) == "registration")
        persist(id, "temporary")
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
