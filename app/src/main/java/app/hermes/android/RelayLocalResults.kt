package app.hermes.android

import org.json.JSONObject

internal enum class LocalPhase { Pending, Publishing, Posted, Confirmed, Other, Read }

internal enum class LocalReceipt { Mine, Posted, Other, Read }

internal enum class LocalAction { Claim, Posted, Status, Read }

/** Queue identities are the existing opaque ResultSource keys. A local
 * failure has an authenticated admission id. A room result has the physical
 * hosted event id. Neither identifier nor the body crosses the relay. */
internal data class RelayLocalResult(
    val device: String,
    val key: String,
    val until: Long,
    val phase: LocalPhase = LocalPhase.Pending,
    val attempt: String = relayNonce(),
) {
    init {
        require(relayId.matches(device) && relayId.matches(attempt))
        require(key.isNotBlank() && key.length <= 128 && until > 0)
    }

    val slot get() = "group:$device:$key"
    val event get() = phoneTextDigest("local-result:$key")

    fun action(active: Boolean): LocalAction =
        when (phase) {
            LocalPhase.Pending -> LocalAction.Claim
            LocalPhase.Posted -> LocalAction.Posted
            LocalPhase.Publishing -> if (active) LocalAction.Posted else LocalAction.Status
            LocalPhase.Confirmed, LocalPhase.Other -> LocalAction.Status
            LocalPhase.Read -> LocalAction.Read
        }

    fun encode(): String =
        JSONObject()
            .put("until", until)
            .put("phase", phase.name)
            .put("attempt", attempt)
            .toString()

    override fun toString() = "RelayLocalResult(redacted)"

    companion object {
        fun decode(
            device: String,
            key: String,
            raw: String,
        ): RelayLocalResult {
            val row = StrictJsonReader(raw).read() as JSONObject
            return RelayLocalResult(
                device,
                key,
                requireNotNull(row.nativeInteger("until")),
                LocalPhase.valueOf(row.getString("phase")),
                row.getString("attempt"),
            )
        }
    }
}

internal val TaskResult.hasLocalRelaySource: Boolean
    get() =
        when (source.kind) {
            ResultKind.Group -> eventId.isNotBlank() && source.task == eventId && !scheduledGroupDelivery
            ResultKind.Native -> failed && source.task.isNotBlank()
            else -> false
        }
