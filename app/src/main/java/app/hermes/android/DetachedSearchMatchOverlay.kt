package app.hermes.android

import androidx.compose.runtime.Composable

internal fun isDetachedSearchMatchVisible(
    match: DetachedSearchMatch,
    canDisplayProfile: (String?) -> Boolean,
    currentEpoch: (String) -> Long,
    canListSessions: (String?) -> Boolean = { true },
): Boolean =
    canDisplayProfile(match.botProfile) &&
        canListSessions(match.botProfile) &&
        match.canStillList() &&
        (
            match.qualifiedSessionKey.isBlank() ||
                match.invalidationEpoch == currentEpoch(match.qualifiedSessionKey)
        )

internal fun isDetachedSearchMatchAllowed(
    currentMatch: () -> DetachedSearchMatch?,
    match: DetachedSearchMatch,
    currentEpoch: (String) -> Long,
    canListSessions: (String?) -> Boolean = { true },
): Boolean {
    val source = match.qualifiedSessionKey.takeIf { it.sessionProfile() == match.botProfile }
    return currentMatch() === match &&
        source != null &&
        canListSessions(match.botProfile) &&
        match.canStillList() &&
        match.invalidationEpoch == currentEpoch(source)
}

internal fun dismissDetachedSearchMatchIfCurrent(
    current: DetachedSearchMatch?,
    target: DetachedSearchMatch,
    clear: () -> Unit,
): Boolean {
    if (current !== target) return false
    clear()
    return true
}

@Composable
internal fun DetachedSearchMatchOverlay(
    match: DetachedSearchMatch?,
    currentMatch: () -> DetachedSearchMatch?,
    canDisplayProfile: (String?) -> Boolean,
    currentSearchInvalidationEpoch: (String) -> Long,
    onDismissIfCurrent: (DetachedSearchMatch) -> Unit,
    canListSessions: (String?) -> Boolean = { true },
) {
    match
        ?.takeIf { candidate ->
            isDetachedSearchMatchVisible(
                match = candidate,
                canDisplayProfile = canDisplayProfile,
                currentEpoch = currentSearchInvalidationEpoch,
                canListSessions = canListSessions,
            )
        }?.let { active ->
            val source = active.qualifiedSessionKey.takeIf { it.sessionProfile() == active.botProfile }
            DeliveryDocumentHost(
                profile = active.botProfile,
                session = source?.rawSessionId(),
                allowed = {
                    isDetachedSearchMatchAllowed(
                        currentMatch = currentMatch,
                        match = active,
                        currentEpoch = currentSearchInvalidationEpoch,
                        canListSessions = canListSessions,
                    )
                },
            ) {
                CachedMatchDialog(active.message) {
                    onDismissIfCurrent(active)
                }
            }
        }
}
