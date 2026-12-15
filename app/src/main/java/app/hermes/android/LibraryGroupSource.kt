package app.hermes.android

import org.json.JSONObject

internal data class LibraryGroupSource(
    val eventId: String,
    val sequence: Long,
    val memberId: String,
    val file: HostedGroupFile? = null,
    val fromUser: Boolean = false,
) {
    val valid: Boolean
        get() =
            eventId.isLibraryKey() &&
                (memberId.isLibraryKey() || fromUser && memberId.isEmpty()) &&
                (!fromUser || scheduledGroupLabel(memberId) == null) &&
                sequence > 0 &&
                (file == null || (file.id.isLibraryKey() && file.size >= 0 && file.mime.matches(libraryMime)))

    fun encode(): JSONObject =
        JSONObject()
            .put("event", eventId)
            .put("sequence", sequence)
            .put("member", memberId)
            .apply { file?.let { put("file", it.wire()) } }
            .apply { if (fromUser) put("from_user", true) }

    fun matches(event: HostedGroupEvent): Boolean =
        valid &&
            event.mine == fromUser &&
            event.memberReply != fromUser &&
            !event.notice &&
            !event.scheduled &&
            !event.excerptOnly &&
            sequence == event.seq &&
            eventId == event.id &&
            memberId == event.memberId &&
            (file == null || event.files.singleOrNull { it.id == file.id } == file)

    companion object {
        fun decode(data: JSONObject): LibraryGroupSource? =
            runCatching {
                LibraryGroupSource(
                    data.getString("event"),
                    data.getLong("sequence"),
                    data.getString("member"),
                    if (data.has("file")) groupFile(data.getJSONObject("file")) else null,
                    fromUser = data.opt("from_user") == true,
                ).takeIf { it.valid }
            }.getOrNull()
    }
}

private val libraryMime = Regex("[a-zA-Z0-9_+.~-]+/[a-zA-Z0-9_+.~-]+")

private fun String.isLibraryKey() = isNotBlank() && length <= 256 && ".." !in this && none { it.isISOControl() || it == '/' || it == '\\' }

internal fun HostedGroupRoom.deliverySource(
    event: HostedGroupEvent,
    authorizedProfiles: Set<String>,
): LibraryGroupSource? {
    if (!created ||
        profile !in authorizedProfiles ||
        !event.memberReply ||
        event.notice ||
        event.mine ||
        event.scheduled ||
        event.excerptOnly
    ) {
        return null
    }
    val actor = members.singleOrNull { it.id == event.memberId } ?: return null
    if (!actor.isLocal && !actor.isRemote) return null
    return LibraryGroupSource(event.id, event.seq, event.memberId).takeIf { it.valid }
}
