package app.hermes.android

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf

/** Offscreen panes stay composed during a transition, but must not handle Back. */
internal val LocalPaneBackEnabled = staticCompositionLocalOf { true }

/** Owned by one authenticated account. Keep independent handlers for a pane and the workspace covering it. */
internal class ScheduleNavigation {
    internal class Destination(
        val canLeave: () -> Boolean,
        val back: () -> Boolean,
    )

    private var workspace by mutableStateOf<Destination?>(null)
    private var pane by mutableStateOf<Destination?>(null)
    var sidePanelOpen by mutableStateOf(false)

    fun canLeaveWorkspace(): Boolean = workspace?.canLeave?.invoke() != false
    fun canLeavePane(): Boolean = pane?.canLeave?.invoke() != false
    fun canOpenDrawer(): Boolean = !sidePanelOpen && canLeavePane()

    fun backInPane(): Boolean {
        val target = pane ?: return false
        return !target.canLeave() || target.back()
    }

    internal fun attach(inPane: Boolean, target: Destination): () -> Unit {
        if (inPane) pane = target else workspace = target
        return {
            // A departing animated page can be disposed after its replacement has already registered.
            if (inPane && pane === target) pane = null
            if (!inPane && workspace === target) workspace = null
        }
    }

    @Composable
    fun Bind(inPane: Boolean, canLeave: () -> Boolean, back: () -> Boolean) {
        val currentLeave by rememberUpdatedState(canLeave)
        val currentBack by rememberUpdatedState(back)
        DisposableEffect(this, inPane) {
            val detach = attach(inPane, Destination({ currentLeave() }, { currentBack() }))
            onDispose { detach() }
        }
    }

    // Existing-task edits are only kept in memory, scoped to the original Bot and editable fields.
    // A change to execution status alone must not invalidate a draft.
    private val edits = mutableMapOf<Pair<String, String>, Pair<ScheduledTask, ScheduledDraftStore>>()
    private val pending = mutableSetOf<Pair<String, String>>()

    fun markPending(owner: String, id: String) {
        pending.add(owner to id)
    }

    fun needsVerification(owner: String, id: String?): Boolean = id != null && (owner to id) in pending

    fun verified(owner: String, id: String) {
        pending.remove(owner to id)
    }

    fun editSlot(owner: String, task: ScheduledTask): ScheduledDraftStore.Slot {
        val key = owner to task.id
        val source = task.copy(
            enabled = false, state = "", next = "", last = "", lastStatus = "",
            lastError = "", deliveryError = "", liveRunning = null,
        )
        val storage = edits[key]?.takeIf { it.first == source }?.second
            ?: ScheduledDraftStore().also { edits[key] = source to it }
        return storage.open(owner, false, null)
    }

    fun clearEdit(owner: String, id: String) {
        edits.remove(owner to id)
    }

    fun retainOwners(owners: Set<String>) {
        edits.keys.removeAll { it.first !in owners }
        pending.removeAll { it.first !in owners }
    }
}
