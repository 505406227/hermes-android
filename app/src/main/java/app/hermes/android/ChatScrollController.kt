package app.hermes.android

import androidx.compose.foundation.ScrollState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource

internal sealed interface ChatScrollMode {
    data object FollowLatest : ChatScrollMode

    data object OpeningReply : ChatScrollMode

    data object AnchoredReading : ChatScrollMode

    data class RevealingSource(
        val request: TimelineLocation,
    ) : ChatScrollMode

    data class RewriteTail(
        val savedBeforeRewrite: ChatScrollMode,
        val pinnedToTail: Boolean = true,
    ) : ChatScrollMode
}

internal enum class ChatScrollReason {
    FollowStick,
    StreamAdvance,
    OpeningReplyAnchor,
    ReadingRestore,
    SourceReveal,
    SourceRevealFallback,
    DirectReveal,
    JumpToBottom,
    RewriteTail,
}

internal data class ChatScrollEvent(
    val mode: ChatScrollMode,
    val reason: ChatScrollReason,
    val fromPx: Int,
    val toPx: Int,
    val maxPx: Int,
    val deltaPx: Int,
)

@Stable
internal class ChatScrollController(
    val session: SessionState,
    val scrollState: ScrollState,
    val reading: ChatReadingLayout,
    initialMode: ChatScrollMode,
) {
    var mode by mutableStateOf(initialMode)
        private set

    var previewTurn by mutableStateOf<Long?>(null)
    var userMovedScroll by mutableStateOf(false)
        private set
    var pendingJump by mutableStateOf(false)
        private set

    val isFollowing: Boolean
        get() = mode is ChatScrollMode.FollowLatest || mode is ChatScrollMode.OpeningReply

    val isOpeningReply: Boolean
        get() = mode is ChatScrollMode.OpeningReply

    // Live UI inputs updated via SideEffect — prevents stale closures in NestedScrollConnection / effects.
    private var nearBottomPx: Int = 0
    private var leavePx: Int = 0
    private var footerPaddingPx: Int = 0
    private var editingActive: Boolean = false
    private var currentEnd: ReopenedTranscriptEnd = ReopenedTranscriptEnd.Latest
    private var requestedSource: TimelineLocation? = null
    private var onClearSource: (TimelineLocation) -> Unit = {}
    private var debugObserver: ((ChatScrollEvent) -> Unit)? = null
    private var preEditScrollPx: Int? = null
    private var lastAnchoredPosition: ChatReadingPosition? =
        if (initialMode is ChatScrollMode.AnchoredReading) session.readingPosition else null
    var needsAnchoredCapture: Boolean = false
        private set

    fun syncInputs(
        nearBottomPx: Int,
        leavePx: Int,
        footerPaddingPx: Int,
        editingActive: Boolean,
        currentEnd: ReopenedTranscriptEnd,
        requestedSource: TimelineLocation?,
        onClearSource: (TimelineLocation) -> Unit,
        debugObserver: ((ChatScrollEvent) -> Unit)?,
    ) {
        this.nearBottomPx = nearBottomPx
        this.leavePx = leavePx
        this.footerPaddingPx = footerPaddingPx
        this.editingActive = editingActive
        this.currentEnd = currentEnd
        this.requestedSource = requestedSource
        this.onClearSource = onClearSource
        this.debugObserver = debugObserver
    }

    private fun clearPendingSource() {
        val pending = requestedSource ?: return
        requestedSource = null
        onClearSource(pending)
    }

    /** Single write choke point: ALL programmatic scroll writes in ChatScreen go exclusively through here. */
    fun dispatchScroll(
        targetPx: Int,
        reason: ChatScrollReason,
        allowWhileInProgress: Boolean = false,
    ): Boolean {
        if (!allowWhileInProgress && scrollState.isScrollInProgress) return false
        if (scrollState.viewportSize <= 0) return false
        val max = scrollState.maxValue
        if (max == Int.MAX_VALUE || max < 0) return false
        val clamped = targetPx.coerceIn(0, max)
        val from = scrollState.value
        val delta = clamped - from
        if (delta == 0) return false
        scrollState.dispatchRawDelta(delta.toFloat())
        debugObserver?.invoke(ChatScrollEvent(mode, reason, from, clamped, max, delta))
        return true
    }

    private fun captureAnchoredPosition(): ChatReadingPosition? {
        if (scrollState.viewportSize <= 0) return null
        val captured = reading.capture(scrollState.value, scrollState.viewportSize)
        if (captured != null) {
            session.readingPosition = captured
            lastAnchoredPosition = captured
            needsAnchoredCapture = false
        } else {
            needsAnchoredCapture = true
        }
        return captured
    }

    fun captureAnchoredPositionIfNeeded(): Boolean {
        if (mode !is ChatScrollMode.AnchoredReading) return false
        if (!needsAnchoredCapture && session.readingPosition != null) return false
        return captureAnchoredPosition() != null
    }

    fun onEditingChanged(editing: Boolean) {
        editingActive = editing
        if (editing && mode !is ChatScrollMode.RewriteTail) {
            if (mode is ChatScrollMode.AnchoredReading) {
                if (needsAnchoredCapture || session.readingPosition == null) {
                    captureAnchoredPosition()
                } else {
                    lastAnchoredPosition = session.readingPosition
                }
            }
            preEditScrollPx = scrollState.value
            mode = ChatScrollMode.RewriteTail(savedBeforeRewrite = mode)
            dispatchScroll(scrollState.maxValue, ChatScrollReason.RewriteTail)
        } else if (!editing) {
            val rewrite = mode as? ChatScrollMode.RewriteTail ?: return
            val savedPx = preEditScrollPx
            preEditScrollPx = null
            mode = rewrite.savedBeforeRewrite
            when (mode) {
                is ChatScrollMode.FollowLatest, is ChatScrollMode.OpeningReply -> stick(ChatScrollReason.FollowStick)
                is ChatScrollMode.AnchoredReading -> {
                    val pos = session.readingPosition ?: lastAnchoredPosition
                    val restoredPx = pos?.let(reading::restore) ?: savedPx
                    if (session.readingPosition == null && lastAnchoredPosition != null) {
                        session.readingPosition = lastAnchoredPosition
                    }
                    needsAnchoredCapture = session.readingPosition == null
                    restoredPx?.let { dispatchScroll(it, ChatScrollReason.ReadingRestore) }
                }
                is ChatScrollMode.RevealingSource -> {
                    savedPx?.let { dispatchScroll(it, ChatScrollReason.ReadingRestore) }
                }
                is ChatScrollMode.RewriteTail -> Unit
            }
        }
    }

    fun holdReadingPosition() {
        userMovedScroll = true
        reading.capture(scrollState.value, scrollState.viewportSize)?.let { pos ->
            session.readingPosition = pos
            lastAnchoredPosition = pos
            needsAnchoredCapture = false
            mode = ChatScrollMode.AnchoredReading
        }
    }

    fun onUserScroll(direction: Float) {
        if (direction == 0f || scrollState.viewportSize <= 0 || scrollState.maxValue == Int.MAX_VALUE) return
        val distanceFromBottom = scrollState.maxValue - scrollState.value
        if (editingActive) {
            val rewrite = mode as? ChatScrollMode.RewriteTail ?: return
            when {
                distanceFromBottom > leavePx || (direction > 0f && distanceFromBottom > nearBottomPx) ->
                    if (rewrite.pinnedToTail) mode = rewrite.copy(pinnedToTail = false)
                direction < 0f && distanceFromBottom <= nearBottomPx ->
                    if (!rewrite.pinnedToTail) mode = rewrite.copy(pinnedToTail = true)
            }
            return
        }
        userMovedScroll = true
        previewTurn = null
        clearPendingSource()
        when {
            distanceFromBottom > leavePx || (direction > 0f && distanceFromBottom > nearBottomPx) -> {
                if (mode !is ChatScrollMode.AnchoredReading) {
                    mode = ChatScrollMode.AnchoredReading
                }
                needsAnchoredCapture = true
            }
            direction < 0f && distanceFromBottom <= nearBottomPx -> {
                needsAnchoredCapture = false
                lastAnchoredPosition = null
                session.readingPosition = null
                mode = ChatScrollMode.FollowLatest
            }
            mode is ChatScrollMode.OpeningReply -> {
                mode = ChatScrollMode.AnchoredReading
                needsAnchoredCapture = true
            }
        }
    }

    fun stick(reason: ChatScrollReason = ChatScrollReason.FollowStick) {
        val rewrite = mode as? ChatScrollMode.RewriteTail
        if (rewrite != null) {
            if (rewrite.pinnedToTail) dispatchScroll(scrollState.maxValue, ChatScrollReason.RewriteTail)
            return
        }
        if (mode is ChatScrollMode.AnchoredReading) {
            if (reason == ChatScrollReason.StreamAdvance &&
                (needsAnchoredCapture || session.readingPosition == null) &&
                !scrollState.isScrollInProgress
            ) {
                captureAnchoredPosition()
            }
            return
        }
        if (!isFollowing || requestedSource != null) return
        val max = scrollState.maxValue
        if (max <= 0 || max == Int.MAX_VALUE || scrollState.viewportSize <= 0) return
        val pageTop = previewTurn?.let(reading::previewTop)
        val tail = currentEnd
        val (target, resolvedReason) =
            when {
                pageTop != null -> (pageTop - nearBottomPx).coerceIn(0, max) to reason
                mode is ChatScrollMode.OpeningReply && session.live == null && tail is ReopenedTranscriptEnd.Reply -> {
                    val bottom = reading.rowBottom(tail.rowId) ?: return
                    (bottom + footerPaddingPx - scrollState.viewportSize).coerceIn(0, max) to ChatScrollReason.OpeningReplyAnchor
                }
                else -> max to reason
            }
        dispatchScroll(target, resolvedReason)
    }

    fun jumpToBottom() {
        val rewrite = mode as? ChatScrollMode.RewriteTail
        if (rewrite != null) {
            clearPendingSource()
            mode = rewrite.copy(pinnedToTail = true)
            dispatchScroll(scrollState.maxValue, ChatScrollReason.RewriteTail, allowWhileInProgress = true)
            return
        }
        previewTurn = null
        userMovedScroll = true
        clearPendingSource()
        needsAnchoredCapture = false
        lastAnchoredPosition = null
        session.readingPosition = null
        mode = ChatScrollMode.FollowLatest
        if (scrollState.isScrollInProgress) {
            pendingJump = true
            return
        }
        stick(ChatScrollReason.JumpToBottom)
    }

    fun onScrollIdle() {
        if (pendingJump) {
            pendingJump = false
            needsAnchoredCapture = false
            lastAnchoredPosition = null
            session.readingPosition = null
            mode = ChatScrollMode.FollowLatest
            stick(ChatScrollReason.JumpToBottom)
        } else if (isFollowing || (mode as? ChatScrollMode.RewriteTail)?.pinnedToTail == true) {
            stick(ChatScrollReason.FollowStick)
        } else if (mode is ChatScrollMode.AnchoredReading && (needsAnchoredCapture || session.readingPosition == null)) {
            captureAnchoredPosition()
        }
    }

    fun finishOpeningReplyToFollow(scrollNow: Boolean = true) {
        if (mode is ChatScrollMode.OpeningReply) {
            needsAnchoredCapture = false
            lastAnchoredPosition = null
            mode = ChatScrollMode.FollowLatest
            if (scrollNow) stick(ChatScrollReason.FollowStick)
        }
    }

    fun beginSourceReveal(request: TimelineLocation): Pair<ChatScrollMode, ChatReadingPosition?> {
        val priorMode = mode
        val priorPos = reading.capture(scrollState.value, scrollState.viewportSize) ?: session.readingPosition
        pendingJump = false
        needsAnchoredCapture = false
        mode = ChatScrollMode.RevealingSource(request)
        return priorMode to priorPos
    }

    fun completeSourceRevealSuccess(topPx: Int) {
        previewTurn = null
        userMovedScroll = true
        dispatchScroll(topPx, ChatScrollReason.SourceReveal, allowWhileInProgress = true)
        val captured = reading.capture(scrollState.value, scrollState.viewportSize)
        session.readingPosition = captured
        lastAnchoredPosition = captured
        needsAnchoredCapture = captured == null
        mode = ChatScrollMode.AnchoredReading
    }

    fun completeSourceRevealFallback(
        priorMode: ChatScrollMode,
        priorPos: ChatReadingPosition?,
    ) {
        mode = priorMode
        val followingPrior = priorMode is ChatScrollMode.FollowLatest || priorMode is ChatScrollMode.OpeningReply
        needsAnchoredCapture = false
        lastAnchoredPosition = if (followingPrior) null else priorPos
        session.readingPosition = if (followingPrior) null else priorPos
        if (!followingPrior) {
            priorPos?.let(reading::restore)?.let { dispatchScroll(it, ChatScrollReason.SourceRevealFallback) }
        }
    }

    fun revealDirectTop(topPx: Int) {
        previewTurn = null
        pendingJump = false
        userMovedScroll = true
        dispatchScroll(topPx, ChatScrollReason.DirectReveal, allowWhileInProgress = true)
        val captured = reading.capture(scrollState.value, scrollState.viewportSize)
        session.readingPosition = captured
        lastAnchoredPosition = captured
        needsAnchoredCapture = captured == null
        mode = ChatScrollMode.AnchoredReading
    }

    fun syncAnchoredReading() {
        if (mode !is ChatScrollMode.AnchoredReading) return
        if (needsAnchoredCapture || session.readingPosition == null) {
            if (!scrollState.isScrollInProgress) captureAnchoredPosition()
            return
        }
        session.readingPosition?.let(reading::restore)?.let(::restoreAnchoredReading)
    }

    fun restoreAnchoredReading(wantedPx: Int) {
        if (mode !is ChatScrollMode.AnchoredReading) return
        dispatchScroll(wantedPx, ChatScrollReason.ReadingRestore)
    }

    fun abandonMissingReadingAnchor() {
        if (mode !is ChatScrollMode.AnchoredReading) return
        needsAnchoredCapture = false
        lastAnchoredPosition = null
        session.readingPosition = null
        mode = ChatScrollMode.FollowLatest
        stick(ChatScrollReason.FollowStick)
    }

    val nestedScrollConnection =
        object : NestedScrollConnection {
            override fun onPostScroll(
                consumed: Offset,
                available: Offset,
                source: NestedScrollSource,
            ): Offset {
                onUserScroll(consumed.y)
                return Offset.Zero
            }
        }
}
