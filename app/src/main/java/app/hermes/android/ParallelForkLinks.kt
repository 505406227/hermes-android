package app.hermes.android

import android.content.SharedPreferences
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal data class SessionForkLink(
    val parentSessionId: String,
    val childSessionId: String,
    val parentTitle: String,
    val childTitle: String,
    val parentAlias: String? = null,
    val needsForkSnapshot: Boolean = false,
)

internal fun SessionForkLink.forProfile(profile: String?): SessionForkLink =
    if (profile == null) {
        this
    } else {
        copy(
            parentSessionId = profileSessionKey(profile, parentSessionId),
            childSessionId = profileSessionKey(profile, childSessionId),
            parentAlias = parentAlias?.let { profileSessionKey(profile, it) },
        )
    }

internal fun List<ParallelPlan>.sessionForkLinks(): List<SessionForkLink> =
    buildList {
        val seen = mutableSetOf<String>()
        for (plan in this@sessionForkLinks) {
            for ((index, lane) in plan.lanes.withIndex()) {
                val child = lane.child ?: continue
                val owner = lane.fence?.sessionId ?: continue
                if (!seen.add(child)) continue
                add(
                    SessionForkLink(
                        parentSessionId = owner,
                        childSessionId = child,
                        parentTitle = plan.anchor.title,
                        childTitle =
                            if (lane.direct) {
                                plan.forkTitle(lane)
                            } else {
                                nativeOpeningTitle(lane.question).ifBlank {
                                    if (index ==
                                        0
                                    ) {
                                        "方案 A"
                                    } else {
                                        "方案 B"
                                    }
                                }
                            },
                        parentAlias = plan.anchor.sessionId.takeUnless { it == owner },
                        needsForkSnapshot = lane.direct && lane.watermark == null,
                    ),
                )
            }
        }
    }

@Composable
internal fun rememberSessionForkLinks(
    prefs: SharedPreferences,
    currentSession: String? = null,
): List<SessionForkLink> {
    var links by remember(prefs) { mutableStateOf(emptyList<SessionForkLink>()) }
    LaunchedEffect(prefs, currentSession) {
        val store = ParallelStore(prefs)
        ParallelStore.changes.collect {
            try {
                links =
                    withContext(Dispatchers.IO) {
                        val plans = store.list()
                        if (currentSession != null &&
                            plans.any { group ->
                                group.lanes.any { it.direct && it.child == currentSession && !it.opened }
                            }
                        ) {
                            store.openedChild(currentSession)
                        }
                        plans.sessionForkLinks()
                    }
            } catch (_: ParallelFailure) {
                // The Fork workspace reports a damaged ledger. Keep the last confirmed directory links.
            }
        }
    }
    return links
}
