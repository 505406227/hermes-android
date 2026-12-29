package app.hermes.android

internal data class SharedIntentDeliveryState(
    val deliveryId: String? = null,
    val recipient: String? = null,
)

internal data class SharedIntentDecision(
    val nextState: SharedIntentDeliveryState,
    val ingestDeliveryId: String? = null,
)

/**
 * Pure state machine isolating restored share intents across repeated Activity recreations
 * and account switches (e.g. A receives ACTION_SEND, switches to B, recreates 1..N times).
 * Always preserves `(restoredId, restoredRecipient)` on restore without fabricating a new share.
 */
internal fun resolveSharedIntentDelivery(
    isSendAction: Boolean,
    launchedFromHistory: Boolean,
    restoring: Boolean,
    restoredId: String?,
    restoredRecipient: String?,
    currentRecipient: String,
    newDeliveryId: () -> String = Api::newIdempotencyKey,
): SharedIntentDecision {
    if (!isSendAction) return SharedIntentDecision(SharedIntentDeliveryState(null, null), null)
    if (restoring) {
        val preserved = SharedIntentDeliveryState(restoredId, restoredRecipient)
        if (restoredId == null || restoredRecipient != currentRecipient) {
            return SharedIntentDecision(preserved, null)
        }
        return SharedIntentDecision(preserved, restoredId)
    }
    if (launchedFromHistory) return SharedIntentDecision(SharedIntentDeliveryState(null, null), null)
    val id = newDeliveryId()
    return SharedIntentDecision(SharedIntentDeliveryState(id, currentRecipient), id)
}
