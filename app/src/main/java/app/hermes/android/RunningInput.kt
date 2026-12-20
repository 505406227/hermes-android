package app.hermes.android

internal enum class RunningInput(
    val label: String,
) {
    Queue("排队等待"),
    Interject("立即插话"),
}

internal fun RunningInput.delivery(
    canSteer: Boolean,
    hasFiles: Boolean,
    queue: ComposerQueue,
): RunningInput =
    if (canSteer && !hasFiles && !queue.hasSources && !queue.paused && queue.steering == null) this else RunningInput.Queue

internal enum class ComposerAction(
    val label: String,
) {
    Send("发送"),
    Stop("停止"),
    Clear("清空待发消息"),
    Queue("排队"),
    Interject("立即插话"),
    AttachmentsQueue("排队"),
    ImageChoice("本轮补图或排队"),
    Mic("语音输入"),
}

internal val ComposerAction.needsSeparateStop: Boolean
    get() = this != ComposerAction.Stop

internal fun runningAction(
    queue: ComposerQueue,
    hasText: Boolean,
    hasFiles: Boolean,
    canSteer: Boolean,
    preference: RunningInput,
    imageChoice: Boolean = false,
): ComposerAction =
    when {
        hasFiles && imageChoice -> ComposerAction.ImageChoice
        hasFiles -> ComposerAction.AttachmentsQueue
        !hasText -> ComposerAction.Stop
        preference.delivery(canSteer, hasFiles, queue) == RunningInput.Interject -> ComposerAction.Interject
        else -> ComposerAction.Queue
    }

/** A stop is tied to the observed turn. It can never clear, resume, or replace anything the user typed. */
internal fun SessionState.holdWaitingForStop(turn: LiveTurn): Boolean {
    if (live !== turn || turn.finished) return false
    return queue.entries.isEmpty() || queue.paused || saveComposer(queue.copy(paused = true, resumedTurn = null))
}

internal fun SessionState.clearPausedQueue(expected: ComposerQueue): Boolean {
    if (live?.finished == false || !expected.paused || queue !== expected || expected.steering != null) return false
    return saveComposer(expected.discardWaiting())
}
