package app.hermes.android

import androidx.compose.runtime.Composable

@Composable
internal fun rememberGroupDownload(
    groups: HostedGroups,
    room: HostedGroupRoom,
    report: (String?) -> Unit,
): (HostedGroupEvent, HostedGroupFile) -> Unit {
    val save =
        rememberDeliverySaver(
            groups.accountKey + "\u0000" + room.key,
            { groups.canReadRoom(room) },
            capture = { groups.captureDownload(room) },
            onMessage = report,
        )
    return { event, file ->
        save(file.name, file.mime) {
            groups.download(room, event, file)
        }
    }
}
