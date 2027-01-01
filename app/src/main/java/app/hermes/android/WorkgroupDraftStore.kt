package app.hermes.android

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

internal class WorkgroupDraftStore(
    context: Context,
    accountKey: String,
) {
    private val prefs =
        context.getSharedPreferences(
            "mo.workrooms.${UUID.nameUUIDFromBytes(accountKey.toByteArray())}",
            Context.MODE_PRIVATE,
        )
    var decisionRevision by mutableIntStateOf(0)
        private set
    var reviewRevision by mutableIntStateOf(0)
        private set
    private var reviewsClosed by mutableStateOf(false)

    fun canReviewSource(source: String): Boolean = !reviewsClosed && !prefs.contains("reviewDenied:$source")

    fun clearReviews() {
        synchronized(prefs) {
            reviewsClosed = true
            val editor = prefs.edit()
            prefs.all.keys
                .filter {
                    it.startsWith("reviews:") || it.startsWith("reviewInput:") || it.startsWith("reviewDenied:")
                }.forEach(editor::remove)
            editor.apply()
            reviewRevision++
        }
    }

    fun forgetReviewSession(
        qualifiedId: String,
        caches: WorkspaceReadStores,
    ) {
        if (reviewsClosed) return
        val id = qualifiedId.rawSessionId()
        val profile = qualifiedId.sessionProfile()
        val cache = caches.forProfile(profile)
        if (cache.canUseLocalComparison(id)) cache.blockComparison(id)
        val source = "private:$qualifiedId"
        synchronized(prefs) {
            for (review in reviews(source)) {
                for (lane in review.lanes) {
                    lane.session?.let { caches.forProfile(lane.profile).removeReviewAnswer(it, review, lane) }
                }
            }
            val editor =
                prefs
                    .edit()
                    .putBoolean("reviewDenied:$source", true)
                    .remove("reviews:$source")
                    .remove("reviewInput:$source")
            for (key in prefs.all.keys.filter { it.startsWith("reviews:") && it != "reviews:$source" }) {
                val saved = reviews(key.removePrefix("reviews:"))
                val updated =
                    saved.map { review ->
                        review.copy(
                            lanes =
                                review.lanes.map { lane ->
                                    if (lane.session == id &&
                                        lane.profile == profile
                                    ) {
                                        lane.copy(session = null, submitted = false, unavailable = true, awaitingReceipt = false)
                                    } else {
                                        lane
                                    }
                                },
                        )
                    }
                if (updated != saved) editor.putString(key, JSONArray(updated.map { it.saved() }).toString())
            }
            editor.apply()
            reviewRevision++
        }
    }

    fun confirmReviewSession(qualifiedId: String) {
        val key = "reviewDenied:private:$qualifiedId"
        if (!reviewsClosed && prefs.contains(key)) {
            prefs.edit().remove(key).apply()
            reviewRevision++
        }
    }

    fun reviewDraft(source: String): ReviewDraft? =
        prefs.getString("reviewInput:$source", null)?.let {
            val row = JSONObject(it)
            ReviewDraft(
                row.getString("material"),
                row.getString("first"),
                row.getString("second"),
                decodeComposerAttachments(row.optJSONArray("files")),
            )
        }

    fun saveReviewDraft(
        source: String,
        draft: ReviewDraft,
    ) {
        check(canReviewSource(source)) { "原讨论已不可访问" }
        prefs.edit().putString("reviewInput:$source", draft.saved().toString()).apply()
    }

    fun reviews(source: String): List<IndependentReview> = readIndependentReviews(prefs.getString("reviews:$source", null))

    fun addReview(
        source: String,
        review: IndependentReview,
    ) {
        synchronized(prefs) {
            check(canReviewSource(source)) { "原讨论已不可访问" }
            writeReviews(source, listOf(review) + reviews(source))
        }
    }

    fun saveReviewLane(
        source: String,
        id: String,
        lane: ReviewLane,
        expected: ReviewLane? = null,
    ) {
        synchronized(prefs) {
            check(canReviewSource(source)) { "原讨论已不可访问" }
            val all = reviews(source)
            val current = all.single { it.id == id }
            val saved = current.lanes.single { it.request == lane.request && it.profile == lane.profile }
            check(!saved.unavailable && (expected == null || saved == expected)) { "评审记录已更新，请核对。" }
            check(saved.session == null || saved.session == lane.session) { "评审会话身份已变化" }
            val updated =
                current.copy(
                    lanes =
                        current.lanes.map {
                            if (it == saved) lane.copy(submitted = saved.submitted || lane.submitted) else it
                        },
                )
            writeReviews(source, all.map { if (it.id == current.id) updated else it })
        }
    }

    private fun writeReviews(
        source: String,
        values: List<IndependentReview>,
    ) {
        val encoded = JSONArray(values.map { it.saved() }).toString()
        check(prefs.commitOrRestore(mapOf("reviews:$source" to encoded))) { "评审记录未能保存" }
        reviewRevision++
    }

    fun plan(source: String): WorkgroupProposal? = prefs.getString("plan:$source", null)?.let { readWorkgroupDraft(JSONObject(it)) }

    fun save(
        source: String,
        value: WorkgroupProposal?,
    ) {
        prefs.edit().putString("plan:$source", value?.toJson()?.toString()).apply()
    }

    fun destination(source: String): String? = prefs.getString("room:$source", null)

    fun sourceFor(
        session: SessionState,
        message: ChatMsg,
    ): String {
        val sid = session.sessionId ?: session.historySessionId ?: session.lastCreateKey.ifBlank { session.key }
        val prefix = "private:${session.botProfile ?: "default"}:$sid:"
        val admission = message.nativeAdmissionId?.takeIf { it.isNotBlank() }?.let { prefix + "a:" + it }
        val row = message.serverId?.let { prefix + "r:" + it }
        if (row != null && admission != null && prefs.getString("alias:$row", null) == null) {
            val source = if (prefs.contains("plan:$row") || prefs.contains("room:$row")) row else admission
            prefs.edit().putString("alias:$row", source).apply()
        }
        return row?.let { prefs.getString("alias:$it", null) ?: it } ?: admission
            ?: "$prefix${message.sentAt}-${UUID.nameUUIDFromBytes(message.plainText.toByteArray())}"
    }

    fun rememberOriginals(
        source: String,
        files: List<ComposerAttachment>,
    ) {
        prefs.edit().putString("originals:$source", files.toAttachmentJson().toString()).apply()
    }

    fun originals(source: String): List<ComposerAttachment> =
        prefs.getString("originals:$source", null)?.let { decodeComposerAttachments(JSONArray(it)) }.orEmpty()

    fun draftId(
        source: String,
        proposed: String,
    ): String =
        synchronized(prefs) {
            val key = "reserved:$source"
            prefs.getString(key, null)?.let { return@synchronized it }
            check(prefs.commitOrRestore(mapOf(key to proposed))) { "工作群草稿未能保存" }
            proposed
        }

    fun link(
        source: String,
        room: HostedGroupRoom,
        proposal: WorkgroupProposal,
    ) {
        val fields =
            buildMap<String, String?> {
                put("stage:${room.key}", proposal.stage.wire)
                put("plan:${room.key}", proposal.toJson().toString())
                put("project:${room.key}", proposal.project)
                if (source.startsWith("manual:")) {
                    put("plan:$source", null)
                    put("room:$source", null)
                    put("reserved:$source", null)
                } else {
                    put("room:$source", room.key)
                }
            }
        check(prefs.commitOrRestore(fields)) { "工作群草稿未能保存" }
    }

    fun stage(room: HostedGroupRoom): WorkgroupStage? =
        WorkgroupStage.entries.find { it.wire == prefs.getString("stage:${room.key}", null) }

    fun project(room: HostedGroupRoom): String = prefs.getString("project:${room.key}", null) ?: room.name

    fun proposalSource(
        room: HostedGroupRoom,
        eventId: String,
        plan: WorkgroupProposal,
    ): String =
        if (stage(room)?.next == plan.stage && project(room) == plan.project) {
            "next:${room.key}:${plan.stage.wire}"
        } else {
            "group:${room.key}:$eventId"
        }

    fun projectStage(room: HostedGroupRoom): ProjectStageRoom? =
        projectStageRoom(room, prefs.getString("project:${room.key}", null), stage(room))

    fun decisions(room: HostedGroupRoom): List<ProjectDecision> = readProjectDecisions(prefs.getString("decisions:${room.key}", null))

    fun saveDecision(
        room: HostedGroupRoom,
        event: HostedGroupEvent,
        text: String?,
        action: ProjectAction? = decisions(room).firstOrNull { it.eventId == event.id }?.action,
    ) {
        synchronized(prefs) {
            val saved = decisions(room)
            if (action != null) {
                require(
                    action.owner == PROJECT_SELF ||
                        room.members.any { it.id == action.owner } ||
                        saved.any { it.eventId == event.id && it.action?.owner == action.owner },
                ) { "请选择群内负责人" }
            }
            writeDecisions(room, updateProjectDecisions(saved, event, text, System.currentTimeMillis(), action))
        }
    }

    fun verify(
        target: ProjectTimelineEntry,
        origin: ProjectStageRoom,
        event: HostedGroupEvent,
        passed: Boolean,
        result: String,
    ) {
        synchronized(prefs) {
            val saved = decisions(target.source.room)
            val current = saved.singleOrNull { it.eventId == target.decision.eventId }
            check(current != null && current.action == target.decision.action) { "行动项已变更，请重新选择" }
            val updated = verifyProjectDecision(target.copy(decision = current), origin, event, passed, result)
            writeDecisions(target.source.room, saved.map { if (it.eventId == current.eventId) updated else it })
        }
    }

    private fun writeDecisions(
        room: HostedGroupRoom,
        result: List<ProjectDecision>,
    ) {
        val key = "decisions:${room.key}"
        val encoded = if (result.isEmpty()) null else JSONArray(result.map(ProjectDecision::saved)).toString()
        check(prefs.commitOrRestore(mapOf(key to encoded))) { "决定未能保存，请检查手机存储" }
        decisionRevision++
    }

    fun materials(source: String): List<ComposerAttachment> =
        prefs.getString("files:$source", null)?.let { decodeComposerAttachments(JSONArray(it)) }.orEmpty()

    fun hasMaterials(source: String): Boolean = prefs.contains("files:$source")

    fun saveMaterials(
        source: String,
        files: List<ComposerAttachment>,
    ) {
        check(prefs.commitOrRestore(mapOf("files:$source" to files.toAttachmentJson().toString()))) { "未能保存交接材料" }
    }

    fun appendHandoff(
        source: String,
        expected: WorkgroupProposal,
        sheet: String,
        files: List<ComposerAttachment>,
    ): WorkgroupProposal =
        synchronized(prefs) {
            val current = checkNotNull(plan(source)) { "会议草稿已变化" }
            check(current.project == expected.project && current.stage == expected.stage) { "项目或会议阶段已变更，请重新选择材料" }
            val handoff =
                if (current.handoff.contains(
                        sheet,
                    )
                ) {
                    current.handoff
                } else {
                    listOf(current.handoff.trim(), sheet).filter(String::isNotBlank).joinToString("\n\n")
                }
            require(validWorkgroupText(handoff, MAX_HANDOFF_SHEET, false)) { "交接单最多 16000 字，请减少材料或精简正文" }
            val next = current.copy(brief = current.brief.ifBlank { "本阶段交接事项" }, handoff = handoff)
            require(next.openingText().toByteArray().size <= 65536) { "首条群消息过长，请减少材料或精简议题" }
            check(
                prefs.commitOrRestore(
                    mapOf(
                        "plan:$source" to next.toJson().toString(),
                        "files:$source" to files.toAttachmentJson().toString(),
                    ),
                ),
            ) {
                "交接单未能保存"
            }
            next
        }

    fun releaseMaterials(source: String) {
        prefs.edit().remove("files:$source").apply()
    }

    fun attachmentIds(): Set<String> = workroomAttachmentIds(prefs.all)
}
