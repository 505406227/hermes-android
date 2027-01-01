package app.hermes.android

import androidx.annotation.StringRes

/** Keep a dismissed notice dismissed when the display language changes. */
internal sealed interface ComposerNotice {
    data class Feedback(
        val text: String,
    ) : ComposerNotice
}

internal enum class ComposerBlock(
    @param:StringRes val messageRes: Int,
) : ComposerNotice {
    TextUpdating(R.string.composer_block_text_updating),
    StandardModeRequired(R.string.composer_block_standard_mode),
    DraftNeedsReview(R.string.composer_block_draft_review),
    QueueFailed(R.string.composer_block_queue_failed),
    CheckCurrentTask(R.string.composer_block_check_task),
    ImagesOnly(R.string.composer_block_images_only),
    AnswerFirst(R.string.composer_block_answer_first),
    CommandAttachmentsUnavailable(R.string.composer_block_cmd_attachments),
    AttachmentRequired(R.string.composer_block_attachment_required),
    CommandUnavailable(R.string.composer_block_cmd_unavailable),
    TasksPending(R.string.composer_block_tasks_pending),
    CheckPreviousCommand(R.string.composer_block_check_prev_cmd),
    TaskOrDraftChanged(R.string.composer_block_task_or_draft_changed),
}

@StringRes
internal fun ComposerAction.labelRes(
    sendVoice: Boolean = false,
    sendSuggestion: Boolean = false,
): Int =
    when (this) {
        ComposerAction.Mic ->
            if (sendVoice) R.string.composer_action_mic_auto_send else R.string.composer_action_mic
        ComposerAction.Stop -> R.string.parity_action_stop
        ComposerAction.Clear -> R.string.composer_action_clear
        ComposerAction.Queue, ComposerAction.AttachmentsQueue -> R.string.composer_action_queue
        ComposerAction.Interject -> R.string.composer_action_interject
        ComposerAction.ImageChoice -> R.string.composer_action_image_choice
        ComposerAction.Send ->
            if (sendSuggestion) R.string.composer_action_send_suggestion else R.string.parity_chat_send
    }

@StringRes
internal fun composerReviewDescriptionRes(approval: Boolean): Int =
    if (approval) R.string.composer_review_approval else R.string.composer_review_question

@StringRes
internal fun composerAttachmentDescriptionRes(open: Boolean): Int =
    if (open) R.string.composer_attachment_close else R.string.composer_attachment_add

@StringRes
internal fun composerReadOnlyChannelRes(channel: String?): Int =
    if (channel.isNullOrBlank()) R.string.composer_read_only_plain else R.string.composer_read_only_channel

@StringRes
internal fun composerRetainedDraftRes(awaitingReview: Boolean): Int =
    if (awaitingReview) R.string.composer_retained_draft_and_unconfirmed else R.string.composer_retained_draft
