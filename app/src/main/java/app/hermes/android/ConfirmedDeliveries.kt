package app.hermes.android

import androidx.compose.runtime.mutableStateMapOf
import kotlinx.coroutines.CancellationException

/** A streamed tool has a call id, but the final answer's message id is not the tool's id. */
internal data class DeliveryLookup(
    val profile: String,
    val session: String,
    val answer: Long,
    val tool: String,
    val call: String,
    val expand: Boolean,
)

internal fun Part.Tool.deliveryLookup(
    profile: String,
    session: String,
    message: ChatMsg,
): DeliveryLookup? {
    val answer = message.serverId ?: return null
    if (answer <= 0L ||
        message.role != "assistant" ||
        !message.completedReply ||
        message.nativeFailure != null ||
        failed ||
        status != "completed" ||
        device != null ||
        (awaitsDevice && name == "write_file") ||
        (name != "write_file" && name != "image_generate") ||
        callId.isBlank() ||
        callId.length > 256
    ) {
        return null
    }
    if (serverMessageId != null) {
        if (!truncated || serverMessageId != answer) return null
    } else if (message.nativeAdmissionId.isNullOrBlank()) {
        return null
    }
    return DeliveryLookup(profile, session, answer, name, callId, serverMessageId != null)
}

/** Only one actual flat tool result in the same completed turn can supply a file. */
internal fun DeliveryLookup.confirmedResult(rows: List<ChatMsg>): ServerDelivery? {
    if (expand) return null
    val end =
        rows.indices.singleOrNull { rows[it].serverId == answer && rows[it].role == "assistant" }
            ?: return null
    val start =
        (end - 1 downTo 0).firstOrNull {
            rows[it].role == "user" &&
                rows[it].interjectionLabel == null
        }
            ?: return null
    val candidate =
        rows.subList(start + 1, end).singleOrNull {
            (it.parts.singleOrNull() as? Part.Tool)?.callId == call
        } ?: return null
    val part = candidate.parts.single() as Part.Tool
    if (part.name != tool ||
        candidate.serverId != part.serverMessageId ||
        (candidate.serverId ?: 0L) >= answer
    ) {
        return null
    }
    return ServerDelivery.from(part)
}

/** Only safe, bounded, account-local references are kept between the stream and the next history refresh. */
internal class ConfirmedDeliveries {
    private val resolved = mutableStateMapOf<DeliveryLookup, SafeLibraryArtifact>()
    private val active = mutableSetOf<DeliveryLookup>()

    fun get(key: DeliveryLookup) = resolved[key]

    fun clear() {
        active.clear()
        resolved.clear()
    }

    suspend fun resolve(
        messages: List<ChatMsg>,
        profile: String,
        session: String,
        title: String,
        verify: () -> Unit,
        latest: suspend () -> List<ChatMsg>,
        expand: suspend (Long) -> ExpandedMessageResult,
        add: (List<SafeLibraryArtifact>) -> Unit,
    ) {
        val pending = linkedMapOf<DeliveryLookup, Long>()
        for (message in messages.asReversed()) {
            for (part in message.parts) {
                if (part !is Part.Tool) continue
                val key = part.deliveryLookup(profile, session, message) ?: continue
                if (key !in resolved && key !in active) pending[key] = message.sentAt
            }
            if (pending.size >= 16) break
        }
        if (pending.isEmpty()) return
        active.addAll(pending.keys)
        try {
            verify()
            val rows = if (pending.keys.any { !it.expand }) latest() else emptyList()
            val found = linkedMapOf<DeliveryLookup, SafeLibraryArtifact>()
            for ((key, time) in pending) {
                verify()
                val file =
                    if (key.expand) {
                        val actual =
                            (expand(key.answer) as? ExpandedMessageResult.Loaded)?.message ?: continue
                        if (actual.serverId != key.answer ||
                            actual.toolName != key.tool ||
                            (actual.toolCallId ?: "msg:${actual.serverId}") != key.call
                        ) {
                            continue
                        }
                        val part =
                            messages
                                .singleOrNull { it.serverId == key.answer }
                                ?.parts
                                ?.singleOrNull() as? Part.Tool
                        val proof =
                            part
                                ?.takeIf {
                                    it.serverMessageId == key.answer && it.name == key.tool && it.callId == key.call
                                }?.writeProof
                        ServerDelivery.from(actual.copy(writeProof = proof))
                    } else {
                        key.confirmedResult(rows)
                    }
                val timestamp = time.takeIf { it > 0L } ?: System.currentTimeMillis()
                file?.artifact(profile, session, title, timestamp)?.let { found[key] = it }
            }
            verify()
            if (found.isEmpty()) return
            resolved.putAll(found)
            if (resolved.size > 256) {
                resolved.entries
                    .sortedBy {
                        it.value.timestampMs
                    }.take(resolved.size - 256)
                    .forEach { resolved.remove(it.key) }
            }
            add(found.values.toList())
        } catch (stop: CancellationException) {
            throw stop
        } catch (_: ApiException) {
            // A normal history refresh can recover lookup failures. Never promote an unconfirmed live result.
        } finally {
            active.removeAll(pending.keys)
        }
    }
}
