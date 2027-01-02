package app.hermes.android.runtime.contract

import org.json.JSONObject

/** Operations allowed across the dual-UID standalone runtime Binder contract. */
enum class RuntimeOperation {
    GATEWAY_STATS,
    ISSUE_TICKET,
    PING,
    REVOKE_GRANT,
    START_GATEWAY,
    STOP,
}

/** Shared Binder constants and payload bounds for the standalone runtime contract. */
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
    const val TX_START_GATEWAY = 5
    const val TX_GATEWAY_STATS = 6

    const val MAX_PARCEL_BYTES = 32 * 1024
    const val MAX_GRANT_JSON_LENGTH = 4096
    const val MAX_START_CONFIG_JSON_LENGTH = 16 * 1024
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
            val serviceUid = json.getInt("serviceUid")
            val callingUid = json.getInt("callingUid")
            val minGeneration = json.getLong("minGeneration")
            val activeTicketCount = json.getInt("activeTicketCount")
            require(serviceUid > 0) { "serviceUid must be positive" }
            require(callingUid > 0) { "callingUid must be positive" }
            require(minGeneration >= 0L) { "minGeneration must not be negative" }
            require(activeTicketCount >= 0) { "activeTicketCount must not be negative" }
            return RuntimePingResponse(
                serviceUid = serviceUid,
                callingUid = callingUid,
                stopped = json.getBoolean("stopped"),
                minGeneration = minGeneration,
                activeTicketCount = activeTicketCount,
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
    val socket: Boolean = false,
) {
    fun toJsonString(): String =
        JSONObject()
            .put("callingUid", callingUid)
            .put("expiresAtEpochMs", expiresAtEpochMs)
            .put("generation", generation)
            .put("grantId", grantId)
            .put("serviceUid", serviceUid)
            .put("socket", socket)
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
            val generation = json.getLong("generation")
            val expiresAtEpochMs = json.getLong("expiresAtEpochMs")
            val serviceUid = json.getInt("serviceUid")
            val callingUid = json.getInt("callingUid")
            val socket =
                if (json.has("socket")) {
                    val rawSocket = json.get("socket")
                    require(rawSocket is Boolean) { "socket must be a boolean" }
                    rawSocket
                } else {
                    false
                }
            require(ticketId.isNotBlank() && grantId.isNotBlank()) { "Ticket identifiers must not be blank" }
            require(generation >= 0L) { "generation must not be negative" }
            require(expiresAtEpochMs > 0L) { "expiresAtEpochMs must be positive" }
            require(serviceUid > 0) { "serviceUid must be positive" }
            require(callingUid > 0) { "callingUid must be positive" }
            return RuntimeTicketResponse(
                ticketId = ticketId,
                grantId = grantId,
                generation = generation,
                expiresAtEpochMs = expiresAtEpochMs,
                serviceUid = serviceUid,
                callingUid = callingUid,
                socket = socket,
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
            val minGeneration = json.getLong("minGeneration")
            val droppedTickets = json.getInt("droppedTickets")
            require(minGeneration >= 0L) { "minGeneration must not be negative" }
            require(droppedTickets >= 0) { "droppedTickets must not be negative" }
            return RuntimeRevokeResponse(
                revokedGrantId = json.getString("revokedGrantId"),
                minGeneration = minGeneration,
                droppedTickets = droppedTickets,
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
            val droppedTickets = json.getInt("droppedTickets")
            val minGeneration = json.getLong("minGeneration")
            val serviceUid = json.getInt("serviceUid")
            val callingUid = json.getInt("callingUid")
            require(droppedTickets >= 0) { "droppedTickets must not be negative" }
            require(minGeneration >= 0L) { "minGeneration must not be negative" }
            require(serviceUid > 0) { "serviceUid must be positive" }
            require(callingUid > 0) { "callingUid must be positive" }
            return RuntimeStopResponse(
                stopped = json.getBoolean("stopped"),
                droppedTickets = droppedTickets,
                minGeneration = minGeneration,
                serviceUid = serviceUid,
                callingUid = callingUid,
            )
        }
    }
}

/** Structured response returned by [StandaloneRuntimeProtocol.TX_START_GATEWAY]. */
data class RuntimeGatewayStartResponse(
    val port: Int,
    val home: String,
    val serviceUid: Int,
    val gatewayRunning: Boolean,
    val activeTurnCount: Int,
) {
    fun toJsonString(): String =
        JSONObject()
            .put("activeTurnCount", activeTurnCount)
            .put("gatewayRunning", gatewayRunning)
            .put("home", home)
            .put("port", port)
            .put("serviceUid", serviceUid)
            .toString()

    companion object {
        fun fromJsonString(raw: String): RuntimeGatewayStartResponse {
            require(raw.isNotBlank() && raw.length <= StandaloneRuntimeProtocol.MAX_RESPONSE_JSON_LENGTH) {
                "Invalid gateway start response length"
            }
            val json = JSONObject(raw)
            val port = json.getInt("port")
            val home = json.getString("home")
            val serviceUid = json.getInt("serviceUid")
            val activeTurnCount = json.getInt("activeTurnCount")
            require(port in 1..65535) { "Gateway port out of range" }
            require(home.isNotBlank() && StandaloneRuntimeProtocol.isValidIdentifier(home)) {
                "Invalid gateway home identifier"
            }
            require(serviceUid > 0) { "serviceUid must be positive" }
            require(activeTurnCount >= 0) { "activeTurnCount must not be negative" }
            return RuntimeGatewayStartResponse(
                port = port,
                home = home,
                serviceUid = serviceUid,
                gatewayRunning = json.getBoolean("gatewayRunning"),
                activeTurnCount = activeTurnCount,
            )
        }
    }
}

/** Structured response returned by [StandaloneRuntimeProtocol.TX_GATEWAY_STATS]. */
data class RuntimeGatewayStatsResponse(
    val gatewayRunning: Boolean,
    val activeTurnCount: Int,
    val cancelledTurnCount: Int,
    val completedTurnCount: Int,
    val revokedTicketRejects: Int,
    val stopped: Boolean,
    val minGeneration: Long,
) {
    fun toJsonString(): String =
        JSONObject()
            .put("activeTurnCount", activeTurnCount)
            .put("cancelledTurnCount", cancelledTurnCount)
            .put("completedTurnCount", completedTurnCount)
            .put("gatewayRunning", gatewayRunning)
            .put("minGeneration", minGeneration)
            .put("revokedTicketRejects", revokedTicketRejects)
            .put("stopped", stopped)
            .toString()

    companion object {
        fun fromJsonString(raw: String): RuntimeGatewayStatsResponse {
            require(raw.isNotBlank() && raw.length <= StandaloneRuntimeProtocol.MAX_RESPONSE_JSON_LENGTH) {
                "Invalid gateway stats response length"
            }
            val json = JSONObject(raw)
            val activeTurnCount = json.getInt("activeTurnCount")
            val cancelledTurnCount = json.getInt("cancelledTurnCount")
            val completedTurnCount = json.getInt("completedTurnCount")
            val revokedTicketRejects = json.getInt("revokedTicketRejects")
            val minGeneration = json.getLong("minGeneration")
            require(activeTurnCount >= 0) { "activeTurnCount must not be negative" }
            require(cancelledTurnCount >= 0) { "cancelledTurnCount must not be negative" }
            require(completedTurnCount >= 0) { "completedTurnCount must not be negative" }
            require(revokedTicketRejects >= 0) { "revokedTicketRejects must not be negative" }
            require(minGeneration >= 0L) { "minGeneration must not be negative" }
            return RuntimeGatewayStatsResponse(
                gatewayRunning = json.getBoolean("gatewayRunning"),
                activeTurnCount = activeTurnCount,
                cancelledTurnCount = cancelledTurnCount,
                completedTurnCount = completedTurnCount,
                revokedTicketRejects = revokedTicketRejects,
                stopped = json.getBoolean("stopped"),
                minGeneration = minGeneration,
            )
        }
    }
}
