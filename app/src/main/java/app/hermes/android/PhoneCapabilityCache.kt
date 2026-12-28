package app.hermes.android

import android.content.Context

/** Bound to one phone connection and its default Bot grant. Never persisted or shared across logins. */
internal class PhoneCapabilityCache(
    context: Context,
    val api: Api,
    private val elapsedMillis: () -> Long,
) {
    private val owner = requireNotNull(api.phone?.identity)

    @Volatile private var active = true
    private var skillsAt: Long? = null
    var skills: List<ImportedSkill>? = null
        private set
    val store = PhoneSkillStore(context.noBackupFilesDir)
    val manager = PhoneMcp(context.applicationContext, api, ::permitted)
    val servers = PhoneMcpDirectory(::permitted, elapsedMillis, manager::list)

    fun permitted(): Boolean = active && api.phone?.identity == owner

    fun freshSkills() = permitted() && skillsAt?.let { elapsedMillis() - it in 0L until 30_000L } == true

    fun publish(items: List<ImportedSkill>) {
        if (!permitted()) return
        skills = items
        skillsAt = elapsedMillis()
    }

    fun expireSkills() {
        skillsAt = null
    }

    fun clear() {
        active = false
        skillsAt = null
        skills = null
        manager.cancelAll()
        servers.clear()
    }
}
