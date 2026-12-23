package app.hermes.android

import android.os.SystemClock
import android.view.ViewConfiguration
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class ForkDestination(
    val child: String,
    val title: String,
    val watermark: Long?,
    val sourceRowIds: List<Long>?,
)

/** A click owns navigation only while its source chat is still in view. The durable lane owns the remote mutation. */
internal class DirectForkAction(
    private val store: ParallelStore,
    private val backend: ParallelBackend,
    private val clicks: ForkClickWindow,
) {
    @Volatile private var visit = 0L
    var busyRow by mutableStateOf<Long?>(null)
        private set

    fun leave() {
        visit++
    }

    fun start(
        scope: CoroutineScope,
        source: ForkSource,
        canNavigate: () -> Boolean,
        onOpen: (ForkDestination) -> Boolean,
        onFailure: (Exception) -> Unit,
    ) {
        if (busyRow != null || !canNavigate() || clicks.trailing(source.session.sessionId)) return
        val anchor =
            try {
                source.anchor()
            } catch (error: ParallelFailure) {
                onFailure(error)
                return
            }
        val click = ++visit

        fun verifySelection() {
            if (click != visit || !canNavigate()) throw ParallelFailure("原会话或授权已变化。请重新核对。")
        }
        val branches = ParallelBranches(store, backend, ::verifySelection)
        busyRow = anchor.rowId
        scope.launch {
            try {
                val (group, pending) =
                    withContext(Dispatchers.IO) {
                        verifySelection()
                        store.directFork(anchor)
                    }
                val destination = branches.open(group, pending.id)
                if (click != visit || !canNavigate()) return@launch
                if (!onOpen(destination)) return@launch
                clicks.opened(destination.child)
                withContext(Dispatchers.IO) {
                    store.openedChild(destination.child)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (visit == click) onFailure(error)
            } finally {
                busyRow = null
            }
        }
    }
}

/** The second tap of a fast double tap can land on a newly opened child's cloned reply. */
internal class ForkClickWindow(
    private val now: () -> Long = SystemClock::uptimeMillis,
    private val duration: Long = ViewConfiguration.getDoubleTapTimeout().toLong(),
) {
    private var child: String? = null
    private var at = 0L

    fun opened(id: String) {
        child = id
        at = now()
    }

    fun trailing(id: String?) = id != null && id == child && now() - at < duration
}

internal fun ParallelPlan.forkTitle(lane: ParallelLane): String {
    val name = if (lanes.first().id == lane.id) "分支 A" else "分支 B"
    return anchor.title.takeIf(String::isNotBlank)?.let { "$it · $name" } ?: name
}
