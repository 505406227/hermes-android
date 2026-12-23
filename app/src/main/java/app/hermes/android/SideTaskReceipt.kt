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
            !reply.matchesCommandSource(owner.profile, sessionId, epoch) ||
            !reply.actionSignalsAgree() ||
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
            if (!event.matchesActionOwner(owner.profile, sessionId) ||
                !event.actionSignalsAgree() ||
                event.opt("profile") != owner.profile ||
                event.opt("session_id") != sessionId ||
                event.opt("replay_epoch") != epoch ||
                sequence <= after ||
                completedAt != null &&
                sequence != completedAt ||
                resolved != null
            ) {
                return null
            }
            val safe = event.checkedSidePayload(owner.profile, sessionId, epoch) ?: return null
            resolved = SideTaskResult(safe.opt("text") as? String, safe.opt("error") as? String, epoch, sequence)
        }
        return resolved
    }

    /** Looking up an old answer must not resume a conversation or move its live cursor. */
    suspend fun refresh(
        owner: NativeUploadOwner,
        sessionId: String,
        current: () -> Boolean,
        read: suspend (JSONObject) -> JSONObject,
    ): SideTaskResult? {
        if (!valid() || !belongsTo(owner, sessionId) || !epoch.matches(Regex("[a-f0-9]{32}"))) return null
        if (!current()) throw NativeTurnUnconfirmed()
        val page =
            read(
                JSONObject()
                    .put("session_id", sessionId)
                    .put("replay_epoch", epoch)
                    .put("last_sequence", completedAt?.minus(1) ?: after),
            )
        if (!current()) throw NativeTurnUnconfirmed()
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
                runCatching { reply.requireSideOwner(attached.sessionId, owner, attached.snapshot.nativeText("replay_epoch")) }.isFailure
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

/**
 * Check the original frame before privacy filtering drops optional echoes. Older gateways may
 * omit the event cursor during live delivery, or use answer / result / output instead of text.
 * A string error is a failed task result. Other error shapes cannot establish a result.
 */
internal fun JSONObject.checkedSidePayload(
    profile: String,
    sessionId: String,
    epoch: String?,
): JSONObject? {
    val type = opt("type")
    val destination =
        when (type) {
            "btw.complete" -> SideDestination.Question
            "background.complete" -> SideDestination.Background
            else -> return null
        }
    val body = optJSONObject("payload") ?: return null
    val task = body.opt("task_id") as? String ?: return null
    if (!destination.validTaskId(task) ||
        opt("session_id") != sessionId ||
        !actionSignalsAgree() ||
        !matchesCommandSource(profile, sessionId, epoch) ||
        has("seq") &&
        nativeInteger("seq")?.let { it >= 0L } != true
    ) {
        return null
    }
    val metadata =
        if (body.has("error")) {
            if (body.opt("error") !is String) return null
            JSONObject(body.toString()).also { it.remove("error") }
        } else {
            body
        }
    val cursor = epoch ?: opt("replay_epoch") as? String
    if (!metadata.actionSignalsAgree() || !metadata.matchesCommandSource(profile, sessionId, cursor)) return null
    val aliases = if (destination == SideDestination.Question) listOf("text", "answer") else listOf("text", "result", "output")
    val text = aliases.firstNotNullOfOrNull { body.opt(it) as? String }
    if (text == null && (body.opt("error") as? String).isNullOrBlank()) return null
    val rows = listOfNotNull(this, optJSONObject("ref"), metadata, metadata.optJSONObject("ref"))
    for (row in rows) {
        // Only a payload error string is part of a task result. It was isolated above.
        if (row.has("error") ||
            row.has("status") ||
            row.has("outcome") ||
            row.has("attachments_used") ||
            row.has("type") &&
            row.opt("type") != type ||
            row.has("task_id") &&
            row.opt("task_id") != task ||
            row.has("seq") &&
            (nativeInteger("seq") == null || row.nativeInteger("seq") != nativeInteger("seq")) ||
            aliases.any { row.has(it) && row.opt(it) != text }
        ) {
            return null
        }
    }
    return if (destination == SideDestination.Question) sanitizeBtwPayload(body) else sanitizeBackgroundPayload(body)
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

internal suspend fun NativeComposerActions.readSideResult(entry: SideTaskReceipt): SideTaskResult? {
    val location = access.locate(session) ?: return null
    val route = access.routeEpoch

    fun allowed() =
        owner.allowed() &&
            state.current === session &&
            access.routeEpoch == route &&
            access.resolve(location) === session &&
            uploadOwner.profile == owner.profile &&
            controller.ownsUpload(uploadOwner) &&
            sideRecords()?.any { it == entry } == true

    return entry.refresh(uploadOwner, owner.id, ::allowed) { params ->
        controller.readStoredEvents(owner.profile, owner.id, params, manual = true, current = ::allowed)
    }
}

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
