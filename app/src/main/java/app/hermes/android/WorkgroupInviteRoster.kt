package app.hermes.android

import kotlinx.coroutines.CancellationException

internal suspend fun refreshWorkgroupSeats(
    groups: HostedGroups,
    profiles: BotProfileStore,
    host: String?,
): List<String> {
    val directory =
        try {
            profiles.refreshDirectory()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            if (failure.groupAccessLost()) groups.retainProfiles(emptySet())
            throw failure
        }
    groups.retainProfiles(directory.profiles.toSet())
    val owner = host ?: directory.defaultProfile
    check(owner in directory.profiles) { "当前账号无权使用此 Bot 建群" }
    return groups.seats(owner, verifyNow = true)
}

internal data class WorkgroupRoleMatch(
    val id: String,
    val seat: Boolean?,
)

/** Match the real profile ID first. A display name can suggest reuse only when it is unambiguous. */
internal fun workgroupRoleMatch(
    role: WorkgroupRole,
    seats: List<String>?,
    directory: List<String>,
    label: (String) -> String,
): WorkgroupRoleMatch? {
    val all = (seats.orEmpty() + directory).distinct()
    val id =
        role.id.takeIf { it in all }
            ?: all.singleOrNull { role.title.isNotBlank() && label(it) == role.title.trim() }
            ?: return null
    return WorkgroupRoleMatch(id, seats?.contains(id))
}

internal fun chooseWorkgroupMember(
    selected: List<String>,
    id: String,
    checked: Boolean,
): List<String> {
    val current = selected.distinct()
    if (!checked) return current - id
    return if (id !in current && current.size < 6) current + id else current
}
