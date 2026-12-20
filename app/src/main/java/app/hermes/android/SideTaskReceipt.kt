package app.hermes.android

import org.json.JSONArray
import org.json.JSONObject

/** Never persist task text, result text, media handles or uploaded references in the receipt. */
internal data class SideTaskReceipt(
    val scope: String,
    val token: String,
    val destination: SideDestination,
    val taskId: String,
    val epoch: String,
    val after: Long,
    val count: Int,
    val completedAt: Long? = null,
) {
    private val completionType get() =
        if (destination ==
            SideDestination.Question
        ) {
            "btw.complete"
        } else {
            "background.complete"
        }

    fun belongsTo(
        owner: NativeUploadOwner,
        sessionId: String,
    ): Boolean = scope == scopeOf(owner, sessionId)

    fun withResult(result: SideTaskResult): SideTaskReceipt {
        val sequence = result.sequence ?: return this
        return if (completedAt == null &&
            epoch == result.epoch &&
            sequence > after
        ) {
            copy(completedAt = sequence)
        } else {
            this
        }
    }

    private fun valid() =
        scope.isNotBlank() &&
            epoch.isNotBlank() &&
            after >= 0L &&
            (completedAt == null || completedAt > after) &&
            count in 0..MAX_COMPOSER_IMAGES &&
            token.matches(Regex("[a-f0-9]{32}")) &&
            !destination.slash &&
            destination.validTaskId(taskId)

    fun replay(
        owner: NativeUploadOwner,
        sessionId: String,
        reply: JSONObject,
    ): SideTaskResult? {
        if (!valid() ||
            !belongsTo(owner, sessionId) ||
            reply.opt("replay_epoch") != epoch ||
            reply.optBoolean("truncated") ||
            reply.optBoolean("snapshot_required")
        ) {
            return null
        }
        val rows = reply.optJSONArray("events") ?: return null
        var resolved: SideTaskResult? = null
        for (i in 0 until rows.length()) {
            val event = rows.optJSONObject(i) ?: return null
            if (event.opt("type") != completionType) continue
            val payload = event.optJSONObject("payload") ?: continue
            if (payload.opt("task_id") != taskId) continue
            val sequence = event.nativeInteger("seq") ?: return null
            if (event.opt("profile") != owner.profile ||
                event.opt("session_id") != sessionId ||
                event.opt("replay_epoch") != epoch ||
                sequence <= after ||
                completedAt != null &&
                sequence != completedAt ||
                resolved != null
            ) {
                return null
            }
            val safe =
                sanitizeBtwResponse(payload.opt("text") as? String, payload.opt("error") as? String)
            resolved = SideTaskResult(safe.first, safe.second, epoch, sequence)
        }
        return resolved
    }

    suspend fun refresh(
        connection: NativeGatewayConnection,
        attached: NativeAttachment,
        owner: NativeUploadOwner,
        checkOwner: () -> Unit,
    ): SideTaskResult? {
        val sessionId = attached.sessionId
        if (attached.contract != NativeChatContract.SessionAuthority ||
            !belongsTo(owner, sessionId) ||
            attached.snapshot.opt("replay_epoch") != epoch
        ) {
            return null
        }

        fun guard() {
            checkOwner()
            connection.verifyUploadOwner(owner)
            if (connection.subscription != NativeGatewaySubscription(sessionId, epoch)) {
                throw ApiException("会话已变化，请重新核对", 403)
            }
        }
        guard()
        val page =
            connection.call(
                "session.events.since",
                JSONObject()
                    .put("session_id", sessionId)
                    .put("replay_epoch", epoch)
                    .put("last_sequence", completedAt?.minus(1) ?: after),
                ::guard,
            )
        guard()
        return replay(owner, sessionId, page)
    }

    private fun json() =
        JSONObject()
            .put("scope", scope)
            .put("token", token)
            .put("command", destination.prefix)
            .put(
                "task",
                taskId,
            ).put("epoch", epoch)
            .put("after", after)
            .put("count", count)
            .put("done", completedAt)

    companion object {
        private fun scopeOf(
            owner: NativeUploadOwner,
            sessionId: String,
        ): String =
            phoneTextDigest(
                "${owner.accountKey.length}:${owner.accountKey}:${profileSessionKey(
                    owner.profile,
                    sessionId,
                )}",
            )

        fun accepted(
            owner: NativeUploadOwner,
            attached: NativeAttachment,
            token: String,
            selection: SelectedSideFiles,
            reply: JSONObject,
        ): SideTaskReceipt? {
            if (attached.contract != NativeChatContract.SessionAuthority ||
                attached.sessionId.isBlank() ||
                selection.destination.slash ||
                selection.acknowledged(reply) != true ||
                runCatching { reply.requireSideOwner(attached.sessionId, owner) }.isFailure
            ) {
                return null
            }
            return SideTaskReceipt(
                scopeOf(owner, attached.sessionId),
                token,
                selection.destination,
                reply.opt("task_id") as? String ?: return null,
                attached.snapshot.nativeText("replay_epoch"),
                attached.snapshot.nativeInteger("last_sequence") ?: return null,
                selection.chosen.size,
            ).takeIf {
                it.valid()
            }
        }

        fun encode(rows: List<SideTaskReceipt>) = JSONArray(rows.map { it.json() }).toString()

        fun decode(
            raw: String?,
            owner: NativeUploadOwner,
            sessionId: String,
        ): List<SideTaskReceipt>? =
            runCatching {
                val rows = JSONArray(raw ?: return emptyList())
                val restored =
                    List(rows.length()) { index ->
                        val row = rows.getJSONObject(index)
                        val destination =
                            SideDestination.entries.single {
                                it.prefix ==
                                    row.getString("command")
                            }
                        val item =
                            SideTaskReceipt(
                                row.getString("scope"),
                                row.getString("token"),
                                destination,
                                row.getString("task"),
                                row.getString("epoch"),
                                row.getLong("after"),
                                row.getInt("count"),
                                if (row.has("done")) row.getLong("done") else null,
                            )
                        if (!item.valid() || !item.belongsTo(owner, sessionId)) return null
                        item
                    }
                if (restored.distinctBy { it.token }.size != restored.size ||
                    restored.distinctBy { it.epoch to it.taskId }.size != restored.size
                ) {
                    return null
                }
                restored
            }.getOrNull()
    }
}

internal data class SideTaskResult(
    val text: String?,
    val error: String?,
    val epoch: String?,
    val sequence: Long?,
)

internal val SessionActionOwner.sideHistoryKey get() = key("side-tasks")

internal fun NativeComposerActions.sideRecords(): List<SideTaskReceipt>? =
    SideTaskReceipt.decode(owner.prefs.getString(owner.sideHistoryKey, null), uploadOwner, owner.id)

internal fun NativeComposerActions.recordSideResult(
    token: String,
    taskId: String,
    result: SideTaskResult,
) {
    if (!owner.retainsAccess()) return
    val records = sideRecords() ?: return
    val updated =
        records.map {
            if (it.token == token &&
                it.taskId == taskId
            ) {
                it.withResult(result)
            } else {
                it
            }
        }
    if (updated !=
        records
    ) {
        owner.prefs
            .edit()
            .putString(
                owner.sideHistoryKey,
                SideTaskReceipt.encode(updated),
            ).apply()
    }
}
