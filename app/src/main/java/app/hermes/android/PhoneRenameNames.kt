package app.hermes.android

/** Each provider rename has its own outcome. A cancelled or failed call may
 * already have taken effect, even before the provider returns a URI. */
internal class PhoneRenameAttempt {
    var dispatched = false
        private set
    var verified = false
        private set
    val unconfirmed: Boolean get() = dispatched && !verified

    fun <T : Any> dispatch(change: () -> T): T {
        check(!dispatched)
        dispatched = true
        return change()
    }

    fun <T : Any> verify(checkResult: () -> T): T {
        check(unconfirmed)
        val result = checkResult()
        verified = true
        return result
    }

    fun backupResolved(
        restoration: PhoneRenameAttempt,
        namesMatch: () -> Boolean,
    ): Boolean = !dispatched || restoration.verified && namesMatch()
}

/** A single, narrow listing of the already verified parent. The provider must
 * return exactly one matching source and no candidate for the requested name. */
internal class PhoneRenameNames(
    private val sourceId: String,
    private val sourceName: String,
    private val destination: String,
) {
    private var found = false
    private var ambiguous = false
    var occupied = false
        private set

    val canRename: Boolean get() = found && !occupied && !ambiguous

    fun observe(
        id: String?,
        name: String?,
    ) {
        if (id.isNullOrBlank() || name.isNullOrEmpty() || '/' in name || !phonePath(name)) {
            ambiguous = true
            return
        }
        if (name.equals(destination, ignoreCase = true)) occupied = true
        if (id == sourceId || name.equals(sourceName, ignoreCase = true)) {
            if (found || id != sourceId || name != sourceName) ambiguous = true
            found = true
        }
    }
}

internal enum class PhoneNameIssue(
    val message: String,
    private val reason: String,
) {
    Occupied(
        "原文件夹中已有同名文件，本次改名已停止。请用系统文件管理器核对，保留新文件。",
        "The destination name is occupied. The rename was stopped. Check the folder before trying again.",
    ),
    Unconfirmed(
        "未能确认系统按指定名称保存。请在原文件夹核对目标文件和可能带编号的副本，确认前请保留。",
        "The requested name could not be verified. The provider may have saved a separate copy. Check before retrying.",
    ),
    ;

    fun problem(): FolderProblem = FolderProblem(message, reason, this)
}
