package app.hermes.android

import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate

internal data class GroupEventLocation(
    val roomKey: String,
    val eventId: String,
)

internal data class ProjectDecision(
    val eventId: String,
    val seq: Long,
    val text: String,
    val confirmedAt: Long,
    val files: List<String>,
    val action: ProjectAction? = null,
    val verification: ProjectVerification? = null,
) {
    fun saved(): JSONObject =
        JSONObject()
            .put("event", eventId)
            .put("seq", seq)
            .put("text", text)
            .put("confirmed_at", confirmedAt)
            .put("files", JSONArray(files))
            .put("action", action?.saved())
            .put("verification", verification?.saved())
}

internal const val PROJECT_SELF = "user:self"

internal data class ProjectAction(
    val owner: String,
    val due: String,
    val criteria: String,
) {
    fun ownerLabel(room: HostedGroupRoom) = if (owner == PROJECT_SELF) "我" else room.members.find { it.id == owner }?.label ?: owner

    fun saved(): JSONObject = JSONObject().put("owner", owner).put("due", due).put("criteria", criteria)

    fun assignment(
        room: HostedGroupRoom,
        seq: Long,
        summary: String,
    ): String {
        val recipient = if (owner == PROJECT_SELF) "我" else "@" + checkNotNull(room.members.find { it.id == owner }) { "负责人已离开本群" }.handle
        return "$recipient 跟进项目行动项\n决定 · ${summary.trim()}\n截止 · $due\n验收条件 · $criteria\n来源 · ${room.name} #$seq"
    }
}

internal data class ProjectVerification(
    val source: GroupEventLocation,
    val seq: Long,
    val passed: Boolean,
    val result: String,
    val files: List<String>,
) {
    val status: String get() = if (passed) "验证通过" else "验证未通过"

    fun saved(): JSONObject =
        JSONObject()
            .put("room", source.roomKey)
            .put("event", source.eventId)
            .put("seq", seq)
            .put("passed", passed)
            .put("result", result)
            .put("files", JSONArray(files))
}

internal fun readProjectDecisions(raw: String?): List<ProjectDecision> =
    if (raw == null) {
        emptyList()
    } else {
        groupObjects(JSONArray(raw)).map {
            ProjectDecision(
                it.getString("event"),
                it.getLong("seq"),
                it.getString("text"),
                it.getLong("confirmed_at"),
                it.getJSONArray("files").toStringList(),
                it.optJSONObject("action")?.let { a -> ProjectAction(a.getString("owner"), a.getString("due"), a.getString("criteria")) },
                it.optJSONObject("verification")?.let { v ->
                    ProjectVerification(
                        GroupEventLocation(v.getString("room"), v.getString("event")),
                        v.getLong("seq"),
                        v.getBoolean("passed"),
                        v.getString("result"),
                        v.getJSONArray("files").toStringList(),
                    )
                },
            )
        }
    }

internal fun updateProjectDecisions(
    current: List<ProjectDecision>,
    event: HostedGroupEvent,
    text: String?,
    now: Long,
    action: ProjectAction? = current.firstOrNull { it.eventId == event.id }?.action,
): List<ProjectDecision> {
    require(!event.notice && event.id.isNotBlank() && event.seq > 0)
    val previous = current.firstOrNull { it.eventId == event.id }
    val others = current.filterNot { it.eventId == event.id }
    if (text == null) return others
    val summary = text.trim()
    require(summary.isNotEmpty() && validWorkgroupText(summary, MAX_WORKGROUP_BRIEF, false)) { "请填写 1 至 4000 字的决定" }
    val files = event.files.map { it.name }.ifEmpty { previous?.files.orEmpty() }
    if (action != null) {
        require(action.owner.isNotBlank()) { "请选择负责人" }
        require(runCatching { LocalDate.parse(action.due) }.isSuccess) { "请选择期限" }
        require(action.criteria.isNotBlank() && validWorkgroupText(action.criteria, MAX_WORKGROUP_BRIEF, false)) { "请填写验收条件" }
    }
    val verification = previous?.verification?.takeIf { action != null && action.criteria == previous.action?.criteria }
    return others + ProjectDecision(event.id, event.seq, summary, previous?.confirmedAt ?: now, files, action, verification)
}

internal fun verifyProjectDecision(
    entry: ProjectTimelineEntry,
    origin: ProjectStageRoom,
    event: HostedGroupEvent,
    passed: Boolean,
    result: String,
): ProjectDecision {
    require(entry.source.project == origin.project && entry.source.room.profile == origin.room.profile && entry.decision.action != null) {
        "请选择本项目的行动项"
    }
    require(!event.notice && event.seq > 0 && event.id.isNotBlank()) { "请选择验证结果的来源消息" }
    val summary = result.trim()
    require(summary.isNotEmpty() && validWorkgroupText(summary, MAX_WORKGROUP_BRIEF, false)) { "请填写验证结果" }
    val evidence =
        ProjectVerification(GroupEventLocation(origin.room.key, event.id), event.seq, passed, summary, event.files.map { it.name })
    return entry.decision.copy(verification = evidence)
}

internal data class ProjectStageRoom(
    val project: String,
    val stage: WorkgroupStage,
    val room: HostedGroupRoom,
)

internal fun projectStageRoom(
    room: HostedGroupRoom,
    savedProject: String?,
    savedStage: WorkgroupStage?,
): ProjectStageRoom? {
    if (!room.created || room.members.isEmpty()) return null
    if (savedStage != null && !savedProject.isNullOrBlank()) return ProjectStageRoom(savedProject.trim(), savedStage, room)
    // Meetings opened from another device still carry the canonical project and stage in their room name.
    val stage = WorkgroupStage.entries.firstOrNull { room.name.endsWith(" · ${it.label}") } ?: return null
    val project = room.name.removeSuffix(" · ${stage.label}").trim()
    return ProjectStageRoom(project, stage, room).takeIf { workgroupProjectError(project) == null }
}

internal data class ProjectTimelineEntry(
    val source: ProjectStageRoom,
    val decision: ProjectDecision,
)

internal fun projectTimeline(
    current: ProjectStageRoom,
    available: List<ProjectStageRoom>,
    decisions: (HostedGroupRoom) -> List<ProjectDecision>,
): List<ProjectTimelineEntry> =
    available
        .filter { it.project == current.project && it.room.profile == current.room.profile }
        .flatMap { source -> decisions(source.room).map { ProjectTimelineEntry(source, it) } }
        .sortedWith(compareBy<ProjectTimelineEntry> { it.decision.confirmedAt }.thenBy { it.source.room.key }.thenBy { it.decision.seq })
