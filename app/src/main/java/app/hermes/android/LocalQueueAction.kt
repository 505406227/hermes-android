package app.hermes.android

/** The review includes queue order, attachments, quote, references, selected item and current authority. */
internal class QueueRouteGuard(
    private var previous: Long,
) {
    fun changed(
        route: Long,
        sessions: Collection<SessionState>,
    ) {
        if (previous == route) return
        previous = route
        sessions.distinct().forEach { it.pausePendingQueue("网络已变化。手机队列已暂停，请核对后继续。") }
    }
}

internal enum class LocalQueueOperation { Pause, Continue, SendOne, Remove }

internal data class LocalQueueAction(
    val target: TaskLocation,
    val queue: ComposerQueue,
    val operation: LocalQueueOperation,
    val entry: QueuedPrompt? = null,
    val route: Long,
    val server: ServerQueue?,
) {
    val sends get() = operation == LocalQueueOperation.SendOne || operation == LocalQueueOperation.Continue

    fun matches(session: SessionState): Boolean =
        target.sameTurn(session) &&
            session.queue === queue &&
            queue.entries.isNotEmpty() &&
            !session.directoryViewOnly &&
            !session.previewUnavailable &&
            !session.placeholderSid &&
            session.hostedRoomKey == null &&
            queue.steering == null &&
            when (operation) {
                LocalQueueOperation.Pause -> entry == null && !queue.paused
                LocalQueueOperation.Remove -> selected() != null && entry?.canClearWithQueue == true
                LocalQueueOperation.Continue ->
                    entry != null &&
                        session.resumableQueueHead() === selected() &&
                        selected() != null &&
                        !session.desktopUnconfirmed &&
                        !session.holdingQueue
                LocalQueueOperation.SendOne -> session.canSendOne(queue) && selected() != null && entry?.canClearWithQueue == true
            }

    private fun selected(): QueuedPrompt? {
        val original = entry ?: return null
        return queue.entries.singleOrNull { it.id == original.id && it.id.isNotBlank() }?.takeIf { it === original }
    }

    fun single(session: SessionState): QueuedPrompt? =
        if (operation == LocalQueueOperation.SendOne && matches(session)) selected() else null

    fun remainingAfterSingle(): ComposerQueue {
        check(operation == LocalQueueOperation.SendOne)
        val original = requireNotNull(selected())
        check(queue.paused && !queue.awaitingReview && original.canClearWithQueue && queue.steering == null)
        return queue.remove(original.id).copy(firstTurn = null, resumedTurn = null).pauseWaiting()
    }

    fun active(
        access: TaskAccess,
        current: SessionState,
        blocked: Boolean,
    ): Boolean =
        access.actionable(target) === current &&
            matches(current) &&
            (
                !sends ||
                    !blocked &&
                    route == access.routeEpoch &&
                    access.maySubmit(target) &&
                    access.canReachTarget(target) &&
                    (server == null || server.verified && server.sessionId == current.sessionId && !server.isPausedOrHeld)
            )

    /** The accepted message now owns a live turn. Never transfer the original consent to another submission. */
    fun stillSending(
        session: SessionState,
        turn: LiveTurn,
        access: TaskAccess,
        attached: NativeAttachment?,
    ): Boolean {
        val item = selected() ?: return false
        if (route != access.routeEpoch ||
            !access.retains(target.owner, target.sessionId) ||
            session.accessRevision != target.accessRevision ||
            session.key != target.sessionKey ||
            session.live !== turn ||
            session.lastCreateKey != item.id ||
            session.pendingText != item.text ||
            target.sessionId != null &&
            target.sessionId != session.sessionId ||
            session.feedback.pendingStop() != null
        ) {
            return false
        }
        if (attached == null) return true
        if (attached.contract == NativeChatContract.PlainDesktop) return server == null
        val fresh = attached.serverQueue() ?: return false
        return fresh.verified &&
            !fresh.isPausedOrHeld &&
            (server == null || server.sameAuthority(fresh) && server == fresh) &&
            fresh.running == null &&
            fresh.rows.isEmpty() &&
            fresh.hidden.isEmpty()
    }
}

internal fun SessionState.canSendOne(review: ComposerQueue): Boolean =
    queue === review &&
        review.paused &&
        !review.awaitingReview &&
        resumableQueueHead() != null &&
        live?.finished != false &&
        runJob?.isActive != true &&
        nativePending == null &&
        observedNative == null &&
        !desktopUnconfirmed &&
        !holdingQueue &&
        !directoryOpening &&
        projectStart == null

internal fun LocalQueueAction.admission(
    outcome: Result<Unit>,
    current: Boolean,
): TaskReceipt =
    when {
        !current -> TaskReceipt.Unconfirmed("会话已变化。请在原会话核对。")
        outcome.isSuccess -> TaskReceipt.Acknowledged("服务器已接收这条消息。")
        else -> TaskReceipt.Unconfirmed("尚未确认收件。请在原会话核对。")
    }
