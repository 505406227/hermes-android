package app.hermes.android

/** The open new-chat editor, the text typed while waiting for a SID, and the rejected
 * first turn are three separate messages. No two of them may borrow each other's inputs. */
internal data class NewChatDraft(
    val queue: ComposerQueue,
    val text: String,
    val files: List<ComposerAttachment>,
) {
    private val occupied get() =
        text.isNotEmpty() ||
            files.isNotEmpty() ||
            queue.hasSources ||
            queue.firstTurn != null

    fun recover(
        pending: NewChatDraft,
        submissionId: String,
        original: QueuedPrompt?,
        fromQueue: Boolean,
    ): NewChatDraft {
        val choice = pending.queue.firstTurn
        val moved = pending.queue.clearSources().copy(firstTurn = null)
        var combined = copy(queue = queue.merge(moved))

        fun availableId(preferred: String): String =
            preferred.takeIf {
                it.isNotBlank() &&
                    combined.queue.entries.none { row -> row.id == preferred }
            }
                ?: Api.newIdempotencyKey()

        fun keep(
            item: QueuedPrompt,
            previouslyQueued: Boolean,
        ) {
            if (previouslyQueued ||
                combined.occupied ||
                item.draftOnly ||
                item.separateDraft ||
                item.uncertain ||
                item.attachments.count { it.isImage } > MAX_COMPOSER_IMAGES
            ) {
                val held =
                    item.copy(
                        id = availableId(item.id),
                        draftOnly = !previouslyQueued || item.draftOnly || item.firstTurn != null,
                    )
                combined = combined.copy(queue = combined.queue.holdForReview(held))
            } else {
                val editor =
                    combined.queue.copy(
                        draftReferences = item.references,
                        draftReply = item.reply,
                        firstTurn = item.firstTurn,
                    )
                combined = NewChatDraft(editor, item.text, item.attachments)
            }
        }

        if (pending.text.isNotEmpty() ||
            pending.files.isNotEmpty() ||
            pending.queue.hasSources ||
            original == null &&
            choice != null
        ) {
            val later =
                QueuedPrompt(
                    if (original == null) submissionId else "",
                    pending.text,
                    pending.files,
                    pending.queue.draftReferences,
                    reply = pending.queue.draftReply,
                    draftOnly = combined.occupied,
                    firstTurn = choice.takeIf { original == null },
                )
            keep(later, false)
        }
        if (original != null) {
            keep(
                original.copy(
                    id = original.id.ifBlank { submissionId },
                    firstTurn = choice ?: original.firstTurn,
                ),
                fromQueue,
            )
        }
        return combined.copy(queue = combined.queue.pauseWaiting())
    }
}
