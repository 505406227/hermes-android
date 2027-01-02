package app.hermes.android.runtime.contract

import org.json.JSONObject

/** Operations allowed across the dual-UID standalone runtime Binder contract. */
enum class RuntimeOperation {
    ISSUE_TICKET,
    PING,
    REVOKE_GRANT,
    STOP,
}

/** Shared Binder constants and payload bounds for slice 1 of the standalone runtime. */
object StandaloneRuntimeProtocol {
    const val DESCRIPTOR = "app.hermes.android.gateway.v2"
    const val BIND_PERMISSION = "app.hermes.android.permission.BIND_STANDALONE_RUNTIME"
    const val RUNTIME_PACKAGE = "app.hermes.android.runtime"
    const val DEBUG_RUNTIME_PACKAGE = "app.hermes.android.runtime.debug"
    const val SERVICE_CLASS = "app.hermes.android.runtime.StandaloneRuntimeService"

    const val TX_PING = 1
    const val TX_ISSUE_TICKET = 2
    const val TX_REVOKE_GRANT = 3
    const val TX_STOP = 4

    const val MAX_PARCEL_BYTES = 16 * 1024
    const val MAX_GRANT_JSON_LENGTH = 4096
    const val MAX_RESPONSE_JSON_LENGTH = 4096
    const val MAX_ID_LENGTH = 128

    private val identifierRegex = Regex("^[A-Za-z0-9._:@/-]{1,$MAX_ID_LENGTH}$")

    fun isValidIdentifier(value: String): Boolean = identifierRegex.matches(value)
}

/** Structured response returned by [StandaloneRuntimeProtocol.TX_PING]. */
data class RuntimePingResponse(
    val serviceUid: Int,
    val callingUid: Int,
    val stopped: Boolean,
    val minGeneration: Long,
    val activeTicketCount: Int,
) {
    fun toJsonString(): String =
        JSONObject()
            .put("activeTicketCount", activeTicketCount)
            .put("callingUid", callingUid)
            .put("minGeneration", minGeneration)
            .put("serviceUid", serviceUid)
            .put("stopped", stopped)
            .toString()

    companion object {
        fun fromJsonString(raw: String): RuntimePingResponse {
            require(raw.isNotBlank() && raw.length <= StandaloneRuntimeProtocol.MAX_RESPONSE_JSON_LENGTH) {
                "Invalid ping response length"
            }
            val json = JSONObject(raw)
            return RuntimePingResponse(
                serviceUid = json.getInt("serviceUid"),
                callingUid = json.getInt("callingUid"),
                stopped = json.getBoolean("stopped"),
                minGeneration = json.getLong("minGeneration"),
                activeTicketCount = json.getInt("activeTicketCount"),
            )
        }
    }
}

/** Structured lease token response returned by [StandaloneRuntimeProtocol.TX_ISSUE_TICKET]. */
data class RuntimeTicketResponse(
    val ticketId: String,
    val grantId: String,
    val generation: Long,
    val expiresAtEpochMs: Long,
    val serviceUid: Int,
    val callingUid: Int,
) {
    fun toJsonString(): String =
        JSONObject()
            .put("callingUid", callingUid)
            .put("expiresAtEpochMs", expiresAtEpochMs)
            .put("generation", generation)
            .put("grantId", grantId)
            .put("serviceUid", serviceUid)
            .put("ticketId", ticketId)
            .toString()

    companion object {
        fun fromJsonString(raw: String): RuntimeTicketResponse {
            require(raw.isNotBlank() && raw.length <= StandaloneRuntimeProtocol.MAX_RESPONSE_JSON_LENGTH) {
                "Invalid ticket response length"
            }
            val json = JSONObject(raw)
            val ticketId = json.getString("ticketId")
            val grantId = json.getString("grantId")
            require(ticketId.isNotBlank() && grantId.isNotBlank()) { "Ticket identifiers must not be blank" }
            return RuntimeTicketResponse(
                ticketId = ticketId,
                grantId = grantId,
                generation = json.getLong("generation"),
                expiresAtEpochMs = json.getLong("expiresAtEpochMs"),
                serviceUid = json.getInt("serviceUid"),
                callingUid = json.getInt("callingUid"),
            )
        }
    }
}

/** Structured response returned by [StandaloneRuntimeProtocol.TX_REVOKE_GRANT]. */
data class RuntimeRevokeResponse(
    val revokedGrantId: String,
    val minGeneration: Long,
    val droppedTickets: Int,
) {
    fun toJsonString(): String =
        JSONObject()
            .put("droppedTickets", droppedTickets)
            .put("minGeneration", minGeneration)
            .put("revokedGrantId", revokedGrantId)
            .toString()

    companion object {
        fun fromJsonString(raw: String): RuntimeRevokeResponse {
            require(raw.isNotBlank() && raw.length <= StandaloneRuntimeProtocol.MAX_RESPONSE_JSON_LENGTH) {
                "Invalid revoke response length"
            }
            val json = JSONObject(raw)
            return RuntimeRevokeResponse(
                revokedGrantId = json.getString("revokedGrantId"),
                minGeneration = json.getLong("minGeneration"),
                droppedTickets = json.getInt("droppedTickets"),
            )
        }
    }
}

/** Structured response returned by [StandaloneRuntimeProtocol.TX_STOP]. */
data class RuntimeStopResponse(
    val stopped: Boolean,
    val droppedTickets: Int,
    val minGeneration: Long,
    val serviceUid: Int,
    val callingUid: Int,
) {
    fun toJsonString(): String =
        JSONObject()
            .put("callingUid", callingUid)
            .put("droppedTickets", droppedTickets)
            .put("minGeneration", minGeneration)
            .put("serviceUid", serviceUid)
            .put("stopped", stopped)
            .toString()

    companion object {
        fun fromJsonString(raw: String): RuntimeStopResponse {
            require(raw.isNotBlank() && raw.length <= StandaloneRuntimeProtocol.MAX_RESPONSE_JSON_LENGTH) {
                "Invalid stop response length"
            }
            val json = JSONObject(raw)
            return RuntimeStopResponse(
                stopped = json.getBoolean("stopped"),
                droppedTickets = json.getInt("droppedTickets"),
                minGeneration = json.getLong("minGeneration"),
                serviceUid = json.getInt("serviceUid"),
                callingUid = json.getInt("callingUid"),
            )
        }
    }
}
