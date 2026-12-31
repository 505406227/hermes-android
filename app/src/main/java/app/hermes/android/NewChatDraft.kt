package app.hermes.android

internal fun ComposerQueue.containsReturnId(id: String): Boolean =
    id.isNotBlank() && (steering?.prompt?.id == id || entries.any { it.id == id })

private val QueuedPrompt.damagedInput: Boolean
    get() =
        damagedComposerAttachment in attachments ||
            references?.valid == false ||
            reply == invalidDraftReply ||
            firstTurn?.valid == false

private fun QueuedPrompt.sameInput(other: QueuedPrompt): Boolean =
    !damagedInput &&
        text == other.text &&
        attachments == other.attachments &&
        references == other.references &&
        reply == other.reply &&
        firstTurn == other.firstTurn

/** Preserve stricter review flags on retries. A reused ID cannot replace a different edit. */
private fun QueuedPrompt.forReturn(
    reserved: String?,
    source: String,
    find: (String) -> QueuedPrompt?,
): QueuedPrompt {
    // Damaged selections can decode to the same placeholder. Keep the original row untouched
    // and give this return its own stable identity across a failed handoff or another restart.
    val localOnly = id.isBlank() || damagedInput
    val initial =
        if (localOnly) {
            val held = copy(id = id.ifBlank { "" }, fromBubble = false, draftOnly = true, separateDraft = true)
            held.copy(id = phoneTextDigest("returned-edit\u0000$source\u0000${held.encode()}").take(32))
        } else {
            this
        }
    var candidate = initial
    var index = 0
    while (true) {
        val old = find(candidate.id)
        if (candidate.id != reserved) {
            if (old == null) return candidate
            if (old.sameInput(candidate) || (localOnly && old == candidate)) {
                return old.copy(
                    uncertain = old.uncertain || candidate.uncertain,
                    draftOnly = old.draftOnly || candidate.draftOnly || candidate.firstTurn != null,
                    separateDraft = old.separateDraft || candidate.separateDraft,
                )
            }
        }
        // Derive a stable local ID so a failed handoff and another cold start reuse the same held edit.
        val local = phoneTextDigest("returned-draft\u0000${initial.id}\u0000${++index}").take(32)
        candidate = initial.copy(id = local, fromBubble = false, draftOnly = true, separateDraft = true)
    }
}

internal fun ComposerQueue.returnedPrompt(
    item: QueuedPrompt,
    source: String = "original",
): QueuedPrompt = item.forReturn(steering?.prompt?.id, source) { id -> entries.firstOrNull { it.id == id } }

private fun ComposerQueue.mergeReturned(incoming: ComposerQueue): ComposerQueue {
    val rows = entries.associateByTo(linkedMapOf()) { it.id }
    for ((index, row) in incoming.entries.withIndex()) {
        val held = row.forReturn(steering?.prompt?.id, "queued-$index", rows::get)
        rows[held.id] = held
    }
    val combined = merge(incoming.copy(entries = emptyList(), steering = null)).copy(entries = rows.values.toList())
    val transfer = incoming.steering ?: return combined
    if (steering == null &&
        transfer.prompt.id.isNotBlank() &&
        transfer.prompt.id !in rows &&
        (transfer.keptDraft || !transfer.prompt.damagedInput)
    ) {
        return combined.copy(steering = transfer)
    }
    if (transfer.keptDraft ||
        (steering != null && !steering.keptDraft && transfer.prompt == steering.prompt && !transfer.prompt.damagedInput)
    ) {
        return combined
    }
    val held = combined.returnedPrompt(transfer.prompt.copy(uncertain = true, separateDraft = true), "steering")
    return combined.holdForReview(held)
}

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
        var combined = copy(queue = queue.mergeReturned(moved))

        fun keep(
            item: QueuedPrompt,
            previouslyQueued: Boolean,
            source: String = "original",
        ) {
            if (previouslyQueued ||
                item.id.isBlank() ||
                combined.queue.containsReturnId(item.id) ||
                combined.occupied ||
                item.draftOnly ||
                item.separateDraft ||
                item.uncertain ||
                item.attachments.count { it.isImage } > MAX_COMPOSER_IMAGES
            ) {
                val held =
                    combined.queue.returnedPrompt(
                        item.copy(draftOnly = !previouslyQueued || item.draftOnly || item.firstTurn != null),
                        source,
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
            val pendingId =
                if (original == null || submissionId.isBlank()) {
                    submissionId
                } else {
                    phoneTextDigest("pending-edit\u0000$submissionId").take(32)
                }
            val later =
                QueuedPrompt(
                    pendingId,
                    pending.text,
                    pending.files,
                    pending.queue.draftReferences,
                    reply = pending.queue.draftReply,
                    draftOnly = combined.occupied,
                    firstTurn = choice.takeIf { original == null },
                )
            keep(later, false, "pending")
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
