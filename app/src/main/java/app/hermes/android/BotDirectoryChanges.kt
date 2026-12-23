package app.hermes.android

/** Each plan is a review of one concrete account, server and profile grant, never a queued write. */
internal enum class BotDirectoryChange {
    Rename,
    Describe,
    Delete,
}

internal data class ReviewedBotChange(
    val owner: TaskOwner,
    val original: AgentProfileEntry,
    val change: BotDirectoryChange,
    val newName: String,
) {
    val id: String get() = owner.profile
    val retiresIdentity: Boolean
        get() = change == BotDirectoryChange.Delete || (change == BotDirectoryChange.Rename && id != "default")

    override fun toString() = "ReviewedBotChange($change)"
}

internal data class BotChangeReceipt(
    val message: String,
    val pending: Boolean = false,
)

/** The user's reviewed choice to stop waiting on one unconfirmed identity change. It never
 * resubmits that change and never hands the held owner's saved rows to the same name. */
internal data class UnsettledIdentityReview(
    val owner: TaskOwner,
    val original: AgentProfileEntry,
    val held: String,
    val request: ArtifactReview? = null,
) {
    val id: String get() = owner.profile

    override fun toString() = "UnsettledIdentityReview"
}

internal fun reviewUnsettledIdentity(
    owner: TaskOwner,
    roster: AgentProfileListSnapshot,
    held: String?,
    request: ArtifactReview? = null,
): UnsettledIdentityReview {
    val id = owner.profile
    if (held == null) throw BotProfileProblem("没有待核的更改。请刷新后再看。")
    val original =
        roster.profiles.singleOrNull { it.name == id }
            ?: throw BotProfileProblem("名单中已没有 @$id。请刷新核对。")
    if (roster.unfinishedDeletes.any { it.name == id }) throw BotProfileProblem("身份清理尚未完成，请先在服务器核对")
    return UnsettledIdentityReview(owner, original, held, request)
}

/** A guard can fail both before sending and after a successful response. Keep the
 * actual write outcome separate from exceptions thrown by guards and later reads. */
internal enum class BotIdentityOutcome { NotSent, Awaiting, Rejected, Accepted }

internal class BotIdentitySubmission(
    private val plan: ReviewedBotChange,
) {
    @Volatile var outcome = BotIdentityOutcome.NotSent

    @Volatile var reachedNetwork = false

    // v1.0.8 hermes_cli/profiles.py: _refuse_rename_without_file_tooling and
    // _profile_exists_error can reject the move. Generic 4xx messages can also
    // come from later steps, including after the old home has already moved.
    fun refusedMove(detail: String): Boolean {
        if (plan.change != BotDirectoryChange.Rename) return false
        val target = plan.newName
        return detail == "A profile named '$target' already exists. Switch to it with `hermes profile use $target`, " +
            "see all profiles with `hermes profile list`, or choose a different name." ||
            detail == "Cannot rename profile '${plan.id}': its config lives in the 'remote' config backend " +
            "under that name, and renaming it there is not supported. Nothing was changed."
    }
}

internal fun reviewBotDirectoryChange(
    owner: TaskOwner,
    roster: AgentProfileListSnapshot,
    change: BotDirectoryChange,
    draft: String = "",
): ReviewedBotChange {
    val id = owner.profile
    val original =
        roster.profiles.singleOrNull { it.name == id }
            ?: throw BotProfileProblem("请重新选择 Bot")
    if (roster.unfinishedDeletes.any { it.name == id }) throw BotProfileProblem("身份清理尚未完成，请先在服务器核对")
    val target = if (change == BotDirectoryChange.Rename) draft.trim() else ""
    when (change) {
        BotDirectoryChange.Delete -> if (id == "default") throw BotProfileProblem("不能删除默认 Bot")
        BotDirectoryChange.Rename ->
            when {
                target.isBlank() || target.any(Char::isISOControl) -> throw BotProfileProblem("请输入新名称")
                id == "default" -> if (target == original.displayName) throw BotProfileProblem("显示名称未更改")
                target == id -> throw BotProfileProblem("Bot ID 未更改")
                !nativeProfileName.matches(target) || target in setOf("all", "current", "default") ->
                    throw BotProfileProblem("ID 用小写字母或数字开头，可含短横线和下划线，最长 64 位")
                roster.profiles.any { it.name == target } || roster.unfinishedDeletes.any { it.name == target } ->
                    throw BotProfileProblem("这个 ID 已被占用，请换一个")
            }
        BotDirectoryChange.Describe -> Unit
    }
    return ReviewedBotChange(owner, original, change, target)
}

/**
 * Dashboard writes have no transaction with the directory read. Narrow the race by comparing
 * the reviewed entry immediately before submission, then require the actual documented effect.
 * Never resubmit after a lost response, even when the second read is unavailable.
 */
internal suspend fun AgentDistributionClient.applyReviewedBotChange(
    plan: ReviewedBotChange,
    submission: BotIdentitySubmission? = null,
    beforeExit: suspend () -> Unit = { error("需要先停用原 ID 的手机授权") },
): BotChangeReceipt {
    val id = plan.id
    val fresh = reviewBotDirectoryChange(plan.owner, listProfiles(), plan.change, plan.newName)
    if (fresh != plan) throw BotProfileProblem("Bot 资料已变化，请重新核对")
    if (plan.retiresIdentity) beforeExit()
    return when (plan.change) {
        BotDirectoryChange.Rename -> {
            val result = renameProfile(id, plan.newName, submission)
            submission?.outcome = BotIdentityOutcome.Accepted
            val after = listProfiles()
            val row = after.profiles.singleOrNull { it.name == result.name }
            if (row == null ||
                (id == "default" && row.displayName != plan.newName) ||
                (id != "default" && (result.name != plan.newName || after.profiles.any { it.name == id }))
            ) {
                throw BotProfileProblem("名称更改未确认。刷新列表，核对新旧名称。")
            }
            BotChangeReceipt(
                if (id == "default") {
                    "已更改 @default 的显示名称"
                } else {
                    "已将 @$id 改为 @${row.name}。请核对网关、任务和群聊。"
                },
            )
        }
        BotDirectoryChange.Describe -> {
            val response = describeAuto(id, overwrite = plan.original.description.isNotBlank() && !plan.original.descriptionAuto)
            if (!response.ok || !response.descriptionAuto || response.description.isBlank()) {
                throw BotProfileProblem("未生成简介。请检查辅助模型配置，或手动填写简介。")
            }
            val row = listProfiles().profiles.singleOrNull { it.name == id }
            if (row == null || row.description != response.description || !row.descriptionAuto) {
                throw BotProfileProblem("简介未确认。请先刷新核对，避免重复收费。")
            }
            BotChangeReceipt("已生成并保存 @$id 的简介")
        }
        BotDirectoryChange.Delete -> {
            val response = deleteProfile(id, submission)
            submission?.outcome = BotIdentityOutcome.Accepted
            val after = listProfiles()
            if (after.profiles.any { it.name == id }) throw BotProfileProblem("列表中仍有 @$id。请在服务器核对，勿重复删除。")
            val pending = response.settlementPending || !response.identitySettled || after.unfinishedDeletes.any { it.name == id }
            if (pending) {
                val command = "hermes profile purge-identity $id"
                val guidance =
                    if (command == response.retryCommand && nativeProfileName.matches(id)) {
                        "请管理员先核对服务器和 ID，再执行 $command"
                    } else {
                        "请管理员在服务器检查身份清理进度"
                    }
                BotChangeReceipt("已删除 @$id 的目录。身份清理尚未完成。$guidance。", pending = true)
            } else {
                BotChangeReceipt("已删除 @$id")
            }
        }
    }
}

internal data class BotSortItem(
    val owner: TaskOwner,
    val summary: BotProfileSummary,
)

internal fun startBotSort(
    ids: List<String>,
    summaries: Map<String, BotProfileSummary>,
    ownerFor: (String) -> TaskOwner?,
): List<BotSortItem>? {
    if (ids.size < 2 || ids.distinct().size != ids.size) return null
    return ids.map { id ->
        val owner = ownerFor(id)?.takeIf { it.profile == id } ?: return null
        val summary = summaries[id]?.takeIf { it.name == id && it.revision != null } ?: return null
        BotSortItem(owner, summary)
    }
}

internal fun List<BotSortItem>.moveBot(
    id: String,
    delta: Int,
): List<BotSortItem> {
    val index = indexOfFirst { it.owner.profile == id }
    if (index !in indices || index + delta !in indices || delta !in setOf(-1, 1)) return this
    return toMutableList().apply { add(index + delta, removeAt(index)) }
}

internal suspend fun BotProfileStore.saveBotSort(
    staged: List<BotSortItem>,
    retains: (TaskOwner) -> Boolean,
    progress: (Int) -> Unit,
) {
    val ids = staged.map { it.owner.profile }.toSet()

    fun authorized() = directory?.profiles?.toSet() == ids && staged.all { retains(it.owner) }
    if (staged.size != ids.size || staged.isEmpty() || !authorized()) throw BotProfileProblem(CHANGED_ROUTE_OWNER)
    refresh()
    if (!authorized() || staged.any { summaries[it.owner.profile] != it.summary }) {
        throw BotProfileProblem("列表已变化，请重新排序")
    }
    var changed = 0
    staged.forEachIndexed { index, item ->
        val before = parseBotUiPreferences(item.summary)
        if (before.sortOrder != index) {
            saveAppearance(item.summary, item.owner.grant, before.copy(sortOrder = index), ::authorized)
            progress(++changed)
        }
    }
}
