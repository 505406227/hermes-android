package app.hermes.android

import androidx.compose.runtime.Composable

internal const val MIXED_GROUP_ATTACHMENT_NOTICE = "附件只供本服务器的成员使用。跨服务器成员无法处理带附件的消息。"

internal fun HostedGroupHistory.containsOriginalFile(
    event: HostedGroupEvent,
    file: HostedGroupFile,
): Boolean =
    !event.excerptOnly &&
        event.id.isNotBlank() &&
        file.id.isNotBlank() &&
        events.singleOrNull { it.id == event.id } == event &&
        events.singleOrNull { it.seq == event.seq } == event &&
        event.files.singleOrNull { it.id == file.id } == file

@Composable
internal fun rememberGroupDownload(
    groups: HostedGroups,
    room: HostedGroupRoom,
    report: (String?) -> Unit,
): (HostedGroupEvent, HostedGroupFile) -> Unit {
    val source = groups.deliveryOwner(room.profile)
    val roomKey = groups.accountKey + "\u0000" + room.key
    val ownerKey = if (source.isNullOrEmpty()) roomKey else "$roomKey\u0000$source"
    val save =
        rememberDeliveryTarget(
            ownerKey,
            { source != null && groups.deliveryOwner(room.profile) == source && groups.canReadRoom(room) },
            capture = { groups.captureDownload(room) },
            onMessage = report,
        )
    return saveAttachment@{ event, file ->
        if (!groups.ownsDelivery(room, event) || !groups.history(room).containsOriginalFile(event, file)) {
            report("原消息已变化。请刷新群聊。")
            return@saveAttachment
        }
        save(file.name, file.mime, false) { owner, permitted ->
            val original = groups.captureDownload(room)
            val authorized = {
                permitted() &&
                    original() &&
                    groups.ownsDelivery(room, event) &&
                    groups.history(room).containsOriginalFile(event, file)
            }
            check(authorized()) { "原消息已变化，请重新选择附件" }
            val bytes = groups.download(room, event, file, authorized)
            PendingDelivery(owner, bytes, authorized, null)
        }
    }
}
