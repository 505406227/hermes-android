package app.hermes.android

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember

/**
 * Only a child opened by this guide, and the matching Back, share a visit.
 * Pages are distinct even when their routes and labels are identical.
 */
internal class GuideVisit(
    private val page: NavigationOverlay.Page,
    val opening: NavigationOverlay.Page,
) {
    fun forPage(current: NavigationOverlay.Page): NavigationOverlay.Page? = opening.takeIf { current === page }
}

internal fun NavigationOverlay.Page.guideOpening(link: GuideVisit?): NavigationOverlay.Page? =
    link?.forPage(this) ?: takeIf { route == ParityRoute.OnboardingReplay }

/** Keep the captured draft in the composing host, never in the saved navigation state. */
@Composable
internal fun rememberGuideDestination(
    opening: NavigationOverlay.Page?,
    session: SessionState,
    auth: Int,
    profile: String,
    grant: Long?,
): ExampleDestination? = remember(opening) { opening?.let { ExampleDestination(session, auth, profile, grant) } }

internal fun guideAssistantName(
    profile: String,
    label: String,
    bots: List<Pair<String, String>>,
): String =
    if (bots.any { (id, name) -> id != profile && name.trim() == label.trim() }) {
        "$label（$profile）"
    } else {
        label
    }
