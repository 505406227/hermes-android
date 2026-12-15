package app.hermes.android

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.UUID

internal data class HandoffFile(
    val room: HostedGroupRoom,
    val eventId: String,
    val seq: Long,
    val index: Int,
    val name: String,
) {
    val key: String get() = "${room.key.length}:${room.key}:${eventId.length}:$eventId:$index"
}

internal data class HandoffDecision(
    val entry: ProjectTimelineEntry,
    val evidenceRoom: HostedGroupRoom?,
) {
    val key: String get() = "${entry.source.room.key.length}:${entry.source.room.key}:${entry.decision.eventId}"

    fun files(): List<HandoffFile> {
        val decision = entry.decision
        val source = decision.files.mapIndexed { i, name -> HandoffFile(entry.source.room, decision.eventId, decision.seq, i, name) }
        val result = decision.verification
        if (evidenceRoom == null || result == null) return source
        return (
            source +
                result.files.mapIndexed {
                    i,
                    name,
                    ->
                    HandoffFile(evidenceRoom, result.source.eventId, result.seq, i, name)
                }
        ).distinctBy { it.key }
    }

    fun passage(names: Map<String, String>): String =
        buildString {
            val (source, decision) = entry
            appendLine("【${source.stage.label} · 决定 #${decision.seq}】${decision.text}")
            appendLine("决定来源 · ${source.room.name}（${source.room.id}）#${decision.seq}")
            decision.action?.let {
                appendLine("负责人 · ${it.ownerLabel(source.room)}　截止 ${it.due}")
                appendLine("验收条件 · ${it.criteria}")
            }
            val verification = decision.verification
            if (evidenceRoom != null && verification != null) {
                appendLine("${verification.status} · ${verification.result}")
                appendLine("验证来源 · ${evidenceRoom.name}（${evidenceRoom.id}）#${verification.seq}")
            }
            for (file in files()) {
                names[file.key]?.let { appendLine("附件 · $it（${file.room.name} #${file.seq}）") }
            }
        }.trimEnd()
}

internal fun projectHandoffChoices(
    project: String,
    host: String?,
    rooms: List<ProjectStageRoom>,
    read: (HostedGroupRoom) -> List<ProjectDecision>,
): List<HandoffDecision> {
    val scoped = rooms.filter { it.project == project.trim() && it.room.profile == host }
    val current = scoped.firstOrNull() ?: return emptyList()
    return projectTimeline(current, scoped, read).map { entry ->
        HandoffDecision(
            entry,
            scoped
                .find {
                    it.room.key ==
                        entry.decision.verification
                            ?.source
                            ?.roomKey
                }?.room,
        )
    }
}

internal fun projectAttachmentReference(
    room: String,
    event: String,
    file: String,
): String = "mo-group:" + UUID.nameUUIDFromBytes(listOf(room, event, file).joinToString("\u0000").toByteArray())

internal data class ImportedProjectHandoff(
    val sheet: String,
    val files: List<ComposerAttachment>,
)

private fun availableName(
    name: String,
    used: Collection<ComposerAttachment>,
): String {
    val names = used.mapTo(mutableSetOf()) { it.name }
    if (name !in names) return name
    val base = name.substringBeforeLast('.', name)
    val extension = name.removePrefix(base)
    return generateSequence(2) { it + 1 }.map { "$base-$it$extension" }.first { it !in names }
}

internal suspend fun loadProjectHandoff(
    choices: List<HandoffDecision>,
    selectedFiles: Set<String>,
    existing: List<ComposerAttachment>,
    groups: HostedGroups,
    blobs: ComposerAttachmentStore,
): ImportedProjectHandoff {
    val sourceEvents = mutableMapOf<GroupEventLocation, HostedGroupEvent>()
    val files = existing.toMutableList()
    val names = mutableMapOf<String, String>()
    for (file in choices.flatMap { it.files() }.distinctBy { it.key }.filter { it.key in selectedFiles }) {
        val location = GroupEventLocation(file.room.key, file.eventId)
        val event = sourceEvents[location] ?: groups.sourceEvent(file.room, location, file.seq).also { sourceEvents[location] = it }
        val original = checkNotNull(event.files.getOrNull(file.index)?.takeIf { it.name == file.name }) { "原始附件清单已变化，请重新核对来源" }
        val reference = projectAttachmentReference(file.room.key, file.eventId, original.id)
        val previous = files.firstOrNull { it.sourceUri == reference }
        if (previous != null && blobs.hasFile(previous)) {
            names[file.key] = previous.name
            continue
        }
        require(previous == null) { "已选的附件已不可读，请从交接材料中移除后重选" }
        require(files.size < 8 && files.sumOf { it.size } + original.size <= 25_000_000L) { "交接最多可带 8 个附件，合计 25 MB" }
        val contents = groups.download(file.room, event, original)
        val imported = withContext(Dispatchers.IO) { blobs.importGroupFile(original, contents, reference) }
        val named = imported.copy(name = availableName(imported.name, files))
        files.add(named)
        names[file.key] = named.name
    }
    return ImportedProjectHandoff("跨阶段交接单\n\n" + choices.joinToString("\n\n") { it.passage(names) }, files.drop(existing.size))
}
