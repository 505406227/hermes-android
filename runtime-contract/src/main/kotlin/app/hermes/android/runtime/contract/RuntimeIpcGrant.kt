package app.hermes.android.runtime.contract

import java.util.Collections
import java.util.Locale
import java.util.Objects

/** Immutable scoped grant serialized canonically across the standalone runtime Binder boundary. */
class RuntimeIpcGrant private constructor(
    val grantId: String,
    val userId: String,
    val deviceId: String,
    val botScope: String,
    val allowedOps: Set<RuntimeOperation>,
    val expiresAtEpochMs: Long,
    val revocationGeneration: Long,
    val revoked: Boolean,
) {
    fun copy(
        grantId: String = this.grantId,
        userId: String = this.userId,
        deviceId: String = this.deviceId,
        botScope: String = this.botScope,
        allowedOps: Collection<RuntimeOperation> = this.allowedOps,
        expiresAtEpochMs: Long = this.expiresAtEpochMs,
        revocationGeneration: Long = this.revocationGeneration,
        revoked: Boolean = this.revoked,
    ): RuntimeIpcGrant =
        create(
            grantId = grantId,
            userId = userId,
            deviceId = deviceId,
            botScope = botScope,
            allowedOps = allowedOps,
            expiresAtEpochMs = expiresAtEpochMs,
            revocationGeneration = revocationGeneration,
            revoked = revoked,
        )

    /** Deterministic canonical JSON independent of JVM vs Android `org.json` map iteration order. */
    fun toJsonString(): String {
        val out = StringBuilder(256)
        out.append("{\"allowedOps\":[")
        val sortedOps = allowedOps.sortedBy { it.name }
        sortedOps.forEachIndexed { index, op ->
            if (index > 0) out.append(',')
            appendJsonString(out, op.name)
        }
        out.append("],\"botScope\":")
        appendJsonString(out, botScope)
        out.append(",\"deviceId\":")
        appendJsonString(out, deviceId)
        out.append(",\"expiresAtEpochMs\":")
        out.append(expiresAtEpochMs)
        out.append(",\"grantId\":")
        appendJsonString(out, grantId)
        out.append(",\"revocationGeneration\":")
        out.append(revocationGeneration)
        out.append(",\"revoked\":")
        out.append(revoked)
        out.append(",\"userId\":")
        appendJsonString(out, userId)
        out.append('}')
        return out.toString()
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is RuntimeIpcGrant) return false
        return grantId == other.grantId &&
            userId == other.userId &&
            deviceId == other.deviceId &&
            botScope == other.botScope &&
            allowedOps == other.allowedOps &&
            expiresAtEpochMs == other.expiresAtEpochMs &&
            revocationGeneration == other.revocationGeneration &&
            revoked == other.revoked
    }

    override fun hashCode(): Int =
        Objects.hash(
            grantId,
            userId,
            deviceId,
            botScope,
            allowedOps,
            expiresAtEpochMs,
            revocationGeneration,
            revoked,
        )

    override fun toString(): String =
        "RuntimeIpcGrant(grantId=$grantId, userId=$userId, deviceId=$deviceId, " +
            "botScope=$botScope, allowedOps=$allowedOps, expiresAtEpochMs=$expiresAtEpochMs, " +
            "revocationGeneration=$revocationGeneration, revoked=$revoked)"

    companion object {
        private val canonicalFieldOrder =
            listOf(
                "allowedOps",
                "botScope",
                "deviceId",
                "expiresAtEpochMs",
                "grantId",
                "revocationGeneration",
                "revoked",
                "userId",
            )
        private val operationsByName = RuntimeOperation.entries.associateBy { it.name }

        fun create(
            grantId: String,
            userId: String,
            deviceId: String,
            botScope: String,
            allowedOps: Collection<RuntimeOperation>,
            expiresAtEpochMs: Long,
            revocationGeneration: Long = 0L,
            revoked: Boolean = false,
        ): RuntimeIpcGrant {
            require(StandaloneRuntimeProtocol.isValidIdentifier(grantId)) { "Invalid grantId" }
            require(StandaloneRuntimeProtocol.isValidIdentifier(userId)) { "Invalid userId" }
            require(StandaloneRuntimeProtocol.isValidIdentifier(deviceId)) { "Invalid deviceId" }
            require(StandaloneRuntimeProtocol.isValidIdentifier(botScope)) { "Invalid botScope" }
            require(allowedOps.isNotEmpty()) { "allowedOps must not be empty" }
            require(expiresAtEpochMs > 0L) { "expiresAtEpochMs must be positive" }
            require(revocationGeneration >= 0L) { "revocationGeneration must not be negative" }
            val immutableOps =
                Collections.unmodifiableSet(
                    LinkedHashSet(allowedOps.sortedBy { it.name }),
                )
            return RuntimeIpcGrant(
                grantId = grantId,
                userId = userId,
                deviceId = deviceId,
                botScope = botScope,
                allowedOps = immutableOps,
                expiresAtEpochMs = expiresAtEpochMs,
                revocationGeneration = revocationGeneration,
                revoked = revoked,
            )
        }

        /**
         * Strictly parses canonical JSON emitted by [toJsonString].
         * Rejects blank input, oversized payloads, duplicate keys, unknown/missing keys,
         * wrong JSON value types, unsorted/duplicate ops, bad timestamps, negative generations,
         * and any non-canonical formatting.
         */
        fun fromJsonString(raw: String): RuntimeIpcGrant {
            require(raw.isNotEmpty() && raw.length <= StandaloneRuntimeProtocol.MAX_GRANT_JSON_LENGTH) {
                "Invalid grant JSON length"
            }
            val parser = StrictGrantJsonParser(raw)
            val fields = parser.parseObject()
            require(parser.isAtEnd()) { "Trailing content in grant JSON" }
            require(fields.keys.toList() == canonicalFieldOrder) { "Grant JSON fields must match canonical order" }

            val rawOps = fields["allowedOps"] as? List<*> ?: error("allowedOps must be an array")
            require(rawOps.isNotEmpty()) { "allowedOps must not be empty" }
            val parsedOps = ArrayList<RuntimeOperation>(rawOps.size)
            var previousName: String? = null
            for (entry in rawOps) {
                val name = entry as? String ?: error("allowedOps entries must be strings")
                val op = operationsByName[name] ?: error("Unknown RuntimeOperation: $name")
                if (previousName != null) {
                    require(name > previousName) { "allowedOps must be strictly sorted and unique" }
                }
                previousName = name
                parsedOps.add(op)
            }

            val grant =
                create(
                    grantId = fields["grantId"] as? String ?: error("grantId must be a string"),
                    userId = fields["userId"] as? String ?: error("userId must be a string"),
                    deviceId = fields["deviceId"] as? String ?: error("deviceId must be a string"),
                    botScope = fields["botScope"] as? String ?: error("botScope must be a string"),
                    allowedOps = parsedOps,
                    expiresAtEpochMs = fields["expiresAtEpochMs"] as? Long ?: error("expiresAtEpochMs must be integer"),
                    revocationGeneration =
                        fields["revocationGeneration"] as? Long ?: error("revocationGeneration must be integer"),
                    revoked = fields["revoked"] as? Boolean ?: error("revoked must be boolean"),
                )
            require(raw == grant.toJsonString()) { "Grant JSON is not canonical" }
            return grant
        }

        private fun appendJsonString(
            out: StringBuilder,
            value: String,
        ) {
            out.append('"')
            for (ch in value) {
                when (ch) {
                    '"' -> out.append("\\\"")
                    '\\' -> out.append("\\\\")
                    '\b' -> out.append("\\b")
                    '\u000c' -> out.append("\\f")
                    '\n' -> out.append("\\n")
                    '\r' -> out.append("\\r")
                    '\t' -> out.append("\\t")
                    else -> {
                        if (ch.code < 0x20) {
                            out.append("\\u%04x".format(Locale.ROOT, ch.code))
                        } else {
                            out.append(ch)
                        }
                    }
                }
            }
            out.append('"')
        }
    }
}

/** Immutable snapshot of durable revocation state for persistence across restarts. */
data class RevocationStateSnapshot(
    val minActiveGeneration: Long,
    val revokedGrantIds: Set<String>,
) {
    /** Encodes deterministically as `<minGeneration>` followed by sorted `\n`-delimited grant IDs. */
    fun encode(maxRevokedGrantIds: Int = StandaloneRuntimeGrantAuthorizer.DEFAULT_MAX_REVOKED_GRANT_IDS): String {
        require(minActiveGeneration >= 0L) { "minActiveGeneration must not be negative" }
        require(maxRevokedGrantIds > 0) { "maxRevokedGrantIds must be positive" }
        require(revokedGrantIds.size <= maxRevokedGrantIds) { "revokedGrantIds exceeds maximum bound" }
        val out = StringBuilder()
        out.append(minActiveGeneration)
        for (grantId in revokedGrantIds.sorted()) {
            require(StandaloneRuntimeProtocol.isValidIdentifier(grantId)) { "Invalid grantId in snapshot" }
            out.append('\n')
            out.append(grantId)
        }
        return out.toString()
    }

    companion object {
        /** Strictly decodes the format emitted by [encode], failing closed on any anomaly. */
        fun decode(
            raw: String,
            maxRevokedGrantIds: Int = StandaloneRuntimeGrantAuthorizer.DEFAULT_MAX_REVOKED_GRANT_IDS,
        ): RevocationStateSnapshot {
            require(raw.isNotEmpty()) { "Revocation snapshot must not be empty" }
            require(maxRevokedGrantIds > 0) { "maxRevokedGrantIds must be positive" }
            val lines = raw.split('\n')
            val genToken = lines[0]
            val minGeneration = genToken.toLongOrNull() ?: error("Invalid minActiveGeneration in snapshot")
            require(minGeneration >= 0L && minGeneration.toString() == genToken) {
                "Non-canonical minActiveGeneration in snapshot"
            }
            val revokedCount = lines.size - 1
            require(revokedCount <= maxRevokedGrantIds) { "Revoked grant count exceeds maximum bound" }
            val revoked = linkedSetOf<String>()
            for (index in 1 until lines.size) {
                val id = lines[index]
                require(StandaloneRuntimeProtocol.isValidIdentifier(id)) { "Invalid grantId in snapshot" }
                require(revoked.add(id)) { "Duplicate grantId in snapshot" }
            }
            return RevocationStateSnapshot(
                minActiveGeneration = minGeneration,
                revokedGrantIds = Collections.unmodifiableSet(revoked),
            )
        }
    }
}

/** Result of atomically applying a revocation and/or generation bump. */
data class RevocationOutcome(
    val newlyRevoked: Boolean,
    val compacted: Boolean,
    val minActiveGeneration: Long,
)

/** Thread-safe revocation ledger and grant evaluator for scoped runtime IPC grants. */
class StandaloneRuntimeGrantAuthorizer(
    initialMinGeneration: Long = 0L,
    initialRevokedGrantIds: Set<String> = emptySet(),
    val maxRevokedGrantIds: Int = DEFAULT_MAX_REVOKED_GRANT_IDS,
) {
    private val lock = Any()
    private val revokedGrantIds = mutableSetOf<String>()
    private var minActiveGeneration: Long = initialMinGeneration

    init {
        require(initialMinGeneration >= 0L) { "initialMinGeneration must not be negative" }
        require(maxRevokedGrantIds > 0) { "maxRevokedGrantIds must be positive" }
        require(initialRevokedGrantIds.size <= maxRevokedGrantIds) {
            "initialRevokedGrantIds exceeds maxRevokedGrantIds"
        }
        for (grantId in initialRevokedGrantIds) {
            require(StandaloneRuntimeProtocol.isValidIdentifier(grantId)) { "Invalid grantId" }
        }
        revokedGrantIds.addAll(initialRevokedGrantIds)
    }

    fun minActiveGeneration(): Long = synchronized(lock) { minActiveGeneration }

    fun isRevoked(grantId: String): Boolean = synchronized(lock) { grantId in revokedGrantIds }

    fun revokedSnapshot(): Set<String> = synchronized(lock) { revokedGrantIds.toSet() }

    /** Returns an immutable snapshot suitable for durable persistence. */
    fun snapshot(): RevocationStateSnapshot =
        synchronized(lock) {
            RevocationStateSnapshot(
                minActiveGeneration = minActiveGeneration,
                revokedGrantIds = Collections.unmodifiableSet(LinkedHashSet(revokedGrantIds)),
            )
        }

    /** Atomically replaces state from a validated [snapshot] (for initialization or unit-test restore). */
    fun restore(snapshot: RevocationStateSnapshot) {
        require(snapshot.minActiveGeneration >= 0L) { "minActiveGeneration must not be negative" }
        require(snapshot.revokedGrantIds.size <= maxRevokedGrantIds) {
            "revokedGrantIds exceeds maxRevokedGrantIds"
        }
        val validatedIds = LinkedHashSet<String>(snapshot.revokedGrantIds.size)
        for (grantId in snapshot.revokedGrantIds) {
            require(StandaloneRuntimeProtocol.isValidIdentifier(grantId)) { "Invalid grantId" }
            validatedIds.add(grantId)
        }
        synchronized(lock) {
            minActiveGeneration = snapshot.minActiveGeneration
            revokedGrantIds.clear()
            revokedGrantIds.addAll(validatedIds)
        }
    }

    /** Immediately revokes [grantId]. Returns true if this ID was newly revoked. */
    fun revoke(grantId: String): Boolean = applyRevocation(targetGrantId = grantId, bumpGeneration = false).newlyRevoked

    /** Monotonically advances the active revocation generation. */
    fun bumpGeneration(): Long = applyRevocation(targetGrantId = null, bumpGeneration = true).minActiveGeneration

    /**
     * Monotonically advances [minActiveGeneration] strictly past `max(minActiveGeneration, floorGeneration)`.
     *
     * Used on terminal stop (`TX_STOP`) so no pre-stop grant already accepted by the service
     * (including grants minted ahead of the prior minimum generation) can survive stop or rebind.
     */
    fun advanceMinGenerationAbove(floorGeneration: Long): Long {
        require(floorGeneration >= 0L) { "floorGeneration must not be negative" }
        return synchronized(lock) {
            val base = maxOf(minActiveGeneration, floorGeneration)
            check(base < Long.MAX_VALUE) { "Revocation generation exhausted" }
            minActiveGeneration = base + 1L
            minActiveGeneration
        }
    }

    /**
     * Atomically applies an optional grant revocation and/or generation bump.
     *
     * When inserting a new grant ID would exceed [maxRevokedGrantIds], [minActiveGeneration] is
     * atomically bumped by 1, older IDs are cleared (all pre-bump grants are invalidated by the
     * higher generation), and [targetGrantId] is retained in the revoked set so even a grant minted
     * at or above the new generation remains denied.
     */
    fun applyRevocation(
        targetGrantId: String? = null,
        bumpGeneration: Boolean = false,
    ): RevocationOutcome {
        if (targetGrantId != null) {
            require(StandaloneRuntimeProtocol.isValidIdentifier(targetGrantId)) { "Invalid grantId" }
        }
        return synchronized(lock) {
            var newlyRevoked = false
            var compacted = false
            if (targetGrantId != null && targetGrantId !in revokedGrantIds) {
                if (revokedGrantIds.size >= maxRevokedGrantIds) {
                    check(minActiveGeneration < Long.MAX_VALUE) { "Revocation generation exhausted" }
                    minActiveGeneration += 1L
                    revokedGrantIds.clear()
                    compacted = true
                }
                revokedGrantIds.add(targetGrantId)
                newlyRevoked = true
            }
            if (bumpGeneration && !compacted) {
                check(minActiveGeneration < Long.MAX_VALUE) { "Revocation generation exhausted" }
                minActiveGeneration += 1L
            }
            RevocationOutcome(
                newlyRevoked = newlyRevoked,
                compacted = compacted,
                minActiveGeneration = minActiveGeneration,
            )
        }
    }

    /** Returns null when allowed, or a concise denial reason when rejected. */
    fun evaluate(
        grant: RuntimeIpcGrant,
        op: RuntimeOperation,
        expectedUserId: String,
        expectedDeviceId: String,
        expectedBotScope: String,
        nowEpochMs: Long,
    ): String? {
        val (currentMinGeneration, snapshotRevoked) =
            synchronized(lock) { minActiveGeneration to revokedGrantIds.toSet() }
        return evaluateGrantScope(
            grant = grant,
            op = op,
            expectedUserId = expectedUserId,
            expectedDeviceId = expectedDeviceId,
            expectedBotScope = expectedBotScope,
            nowEpochMs = nowEpochMs,
            activeMinGeneration = currentMinGeneration,
            revokedGrantIds = snapshotRevoked,
        )
    }

    companion object {
        const val DEFAULT_MAX_REVOKED_GRANT_IDS = 1024

        internal fun evaluateGrantScope(
            grant: RuntimeIpcGrant,
            op: RuntimeOperation,
            expectedUserId: String,
            expectedDeviceId: String,
            expectedBotScope: String,
            nowEpochMs: Long,
            activeMinGeneration: Long,
            revokedGrantIds: Set<String>,
        ): String? =
            when {
                activeMinGeneration < 0L -> "invalid_min_generation"
                grant.revoked || grant.grantId in revokedGrantIds -> "grant_revoked"
                grant.revocationGeneration < activeMinGeneration -> "generation_revoked"
                nowEpochMs < 0L || nowEpochMs >= grant.expiresAtEpochMs -> "grant_expired"
                !StandaloneRuntimeProtocol.isValidIdentifier(expectedUserId) ||
                    !StandaloneRuntimeProtocol.isValidIdentifier(expectedDeviceId) ||
                    !StandaloneRuntimeProtocol.isValidIdentifier(expectedBotScope) -> "invalid_scope"
                grant.userId != expectedUserId -> "user_scope_mismatch"
                grant.deviceId != expectedDeviceId -> "device_scope_mismatch"
                grant.botScope != expectedBotScope -> "bot_scope_mismatch"
                op !in grant.allowedOps -> "operation_not_allowed"
                else -> null
            }
    }
}

private class StrictGrantJsonParser(
    private val input: String,
) {
    private var pos = 0

    fun isAtEnd(): Boolean = pos == input.length

    fun parseObject(): LinkedHashMap<String, Any> {
        expect('{')
        val map = LinkedHashMap<String, Any>()
        if (peek() == '}') {
            pos++
            return map
        }
        while (true) {
            val key = parseString()
            require(!map.containsKey(key)) { "Duplicate key in grant JSON: $key" }
            expect(':')
            val value =
                when (key) {
                    "allowedOps" -> parseStringArray()
                    "expiresAtEpochMs", "revocationGeneration" -> parseLong()
                    "revoked" -> parseBoolean()
                    else -> parseString()
                }
            map[key] = value
            if (peek() == '}') {
                pos++
                return map
            }
            expect(',')
        }
    }

    private fun parseStringArray(): List<String> {
        expect('[')
        val list = mutableListOf<String>()
        if (peek() == ']') {
            pos++
            return list
        }
        while (true) {
            list.add(parseString())
            if (peek() == ']') {
                pos++
                return list
            }
            expect(',')
        }
    }

    private fun parseString(): String {
        expect('"')
        val out = StringBuilder()
        while (pos < input.length) {
            val ch = input[pos++]
            when (ch) {
                '"' -> return out.toString()
                '\\' -> {
                    require(pos < input.length) { "Truncated escape sequence" }
                    when (val esc = input[pos++]) {
                        '"', '\\', '/' -> out.append(esc)
                        'b' -> out.append('\b')
                        'f' -> out.append('\u000c')
                        'n' -> out.append('\n')
                        'r' -> out.append('\r')
                        't' -> out.append('\t')
                        'u' -> {
                            require(pos + 4 <= input.length) { "Truncated unicode escape" }
                            val hex = input.substring(pos, pos + 4)
                            pos += 4
                            require(hex.all(::isAsciiHexDigit)) { "Invalid unicode escape" }
                            val codeUnit = hex.toInt(16).toChar()
                            if (codeUnit.isHighSurrogate()) {
                                require(pos + 6 <= input.length && input[pos] == '\\' && input[pos + 1] == 'u') {
                                    "Unpaired high surrogate escape in grant JSON"
                                }
                                val lowHex = input.substring(pos + 2, pos + 6)
                                pos += 6
                                require(lowHex.all(::isAsciiHexDigit)) { "Invalid low surrogate unicode escape" }
                                val lowUnit = lowHex.toInt(16).toChar()
                                require(lowUnit.isLowSurrogate()) { "Expected low surrogate after high surrogate" }
                                out.append(codeUnit)
                                out.append(lowUnit)
                            } else {
                                require(!codeUnit.isLowSurrogate()) { "Unpaired low surrogate escape in grant JSON" }
                                out.append(codeUnit)
                            }
                        }
                        else -> error("Invalid escape sequence: \\$esc")
                    }
                }
                else -> {
                    require(ch.code >= 0x20) { "Unescaped control character in grant JSON" }
                    if (ch.isHighSurrogate()) {
                        require(pos < input.length && input[pos].isLowSurrogate()) {
                            "Unpaired high surrogate in grant JSON"
                        }
                        out.append(ch)
                        out.append(input[pos++])
                    } else {
                        require(!ch.isLowSurrogate()) { "Unpaired low surrogate in grant JSON" }
                        out.append(ch)
                    }
                }
            }
        }
        error("Unterminated string in grant JSON")
    }

    private fun isAsciiHexDigit(ch: Char): Boolean = ch in '0'..'9' || ch in 'a'..'f' || ch in 'A'..'F'

    private fun parseLong(): Long {
        val start = pos
        if (peek() == '-') {
            pos++
        }
        require(pos < input.length) { "Truncated integer in grant JSON" }
        val first = input[pos]
        require(first in '0'..'9') { "Expected digit in grant JSON" }
        if (first == '0') {
            pos++
            require(pos == input.length || input[pos] !in '0'..'9') { "Leading zeros are forbidden" }
        } else {
            while (pos < input.length && input[pos] in '0'..'9') {
                pos++
            }
        }
        val next = if (pos < input.length) input[pos] else null
        require(next != '.' && next != 'e' && next != 'E') { "Floating-point values are forbidden" }
        val token = input.substring(start, pos)
        require(token != "-0") { "Negative zero is forbidden" }
        return token.toLongOrNull() ?: error("Integer out of range: $token")
    }

    private fun parseBoolean(): Boolean =
        when {
            input.startsWith("true", pos) -> {
                pos += 4
                true
            }
            input.startsWith("false", pos) -> {
                pos += 5
                false
            }
            else -> error("Expected boolean in grant JSON")
        }

    private fun expect(expected: Char) {
        require(pos < input.length && input[pos] == expected) { "Expected '$expected' at position $pos" }
        pos++
    }

    private fun peek(): Char? = if (pos < input.length) input[pos] else null
}
