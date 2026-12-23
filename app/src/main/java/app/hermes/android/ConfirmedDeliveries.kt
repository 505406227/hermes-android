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
    val sourceOwner: String,
)

internal fun Part.Tool.deliveryLookup(
    profile: String,
    session: String,
    message: ChatMsg,
): DeliveryLookup? {
    if (session.sessionProfile()?.let { it != profile } == true) return null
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
    val original = message.sourceOwner.orEmpty()
    val history = profileSessionKey(profile, session.rawSessionId())
    if (!message.matchesArtifactSource(history, original) || !matchesArtifactSource(history, original)) return null
    return DeliveryLookup(profile, session, answer, name, callId, serverMessageId != null, original)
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
    val history = profileSessionKey(profile, session.rawSessionId())
    if ((start..end).any { !rows[it].matchesArtifactSource(history, sourceOwner) }) return null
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
internal class ConfirmedDeliveries(
    private val owner: ((String) -> String?)? = null,
) {
    private val resolved = mutableStateMapOf<DeliveryLookup, SafeLibraryArtifact>()
    private val active = mutableMapOf<DeliveryLookup, String>()

    fun get(key: DeliveryLookup): SafeLibraryArtifact? =
        resolved[key]?.takeIf { key.sourceOwner == it.indexOwner && (owner == null || owner.invoke(key.profile) == it.indexOwner) }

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
        onVerifiedTools: (List<Part.Tool>) -> Unit = {},
    ) {
        val source = if (owner == null) "" else owner.invoke(profile) ?: return
        val history = profileSessionKey(profile, session.rawSessionId())
        val pending = linkedMapOf<DeliveryLookup, Long>()
        for (message in messages.asReversed()) {
            if (!message.matchesArtifactSource(history, source)) continue
            for (part in message.parts) {
                if (part !is Part.Tool) continue
                val key = part.deliveryLookup(profile, session, message) ?: continue
                if (get(key) == null && active[key] != source) pending[key] = message.sentAt
            }
            if (pending.size >= 16) break
        }
        if (pending.isEmpty()) return
        pending.keys.forEach { active[it] = source }
        try {
            verify()
            val rows = if (pending.keys.any { !it.expand }) latest() else emptyList()
            val found = linkedMapOf<DeliveryLookup, SafeLibraryArtifact>()
            // Keep raw results only during this read. Take the original tool row, never
            // the final assistant row id, as evidence for the workspace editor.
            val origins = mutableListOf<Part.Tool>()
            for ((key, time) in pending) {
                verify()
                var origin: Part.Tool? = null
                val file =
                    if (key.expand) {
                        val actual =
                            (expand(key.answer) as? ExpandedMessageResult.Loaded)?.message ?: continue
                        verify()
                        if (actual.sourceOwner != null &&
                            actual.sourceOwner != source ||
                            actual.sourceHistory != null &&
                            actual.sourceHistory != history ||
                            actual.serverId != key.answer ||
                            actual.toolName != key.tool ||
                            (actual.toolCallId ?: "msg:${actual.serverId}") != key.call
                        ) {
                            continue
                        }
                        val part =
                            messages
                                .singleOrNull { it.serverId == key.answer && it.matchesArtifactSource(history, source) }
                                ?.parts
                                ?.filterIsInstance<Part.Tool>()
                                ?.singleOrNull { it.callId == key.call } ?: continue
                        if (part.serverMessageId != key.answer || part.name != key.tool) continue
                        origin = part.copy(result = actual.content, truncated = false)
                        ServerDelivery.from(actual.copy(writeProof = part.writeProof))
                    } else {
                        key.confirmedResult(rows)?.also { result ->
                            origin =
                                rows
                                    .singleOrNull { it.serverId == result.row }
                                    ?.parts
                                    ?.filterIsInstance<Part.Tool>()
                                    ?.singleOrNull { it.callId == key.call }
                        }
                    }
                val timestamp = time.takeIf { it > 0L } ?: System.currentTimeMillis()
                file?.artifact(profile, session, title, timestamp)?.let { delivery ->
                    found[key] = delivery.copy(indexOwner = source)
                    origin
                        ?.takeIf {
                            it.serverMessageId == delivery.messageId && it.name == key.tool && it.callId == key.call
                        }?.let(origins::add)
                }
            }
            verify()
            if (found.isEmpty() || (owner != null && owner.invoke(profile) != source)) return
            resolved.putAll(found)
            if (resolved.size > 256) {
                resolved.entries
                    .sortedBy {
                        it.value.timestampMs
                    }.take(resolved.size - 256)
                    .forEach { resolved.remove(it.key) }
            }
            add(found.values.toList())
            verify()
            if (origins.isNotEmpty() && (owner == null || owner.invoke(profile) == source)) onVerifiedTools(origins)
        } catch (stop: CancellationException) {
            throw stop
        } catch (_: ApiException) {
            // A normal history refresh can recover lookup failures. Never promote an unconfirmed live result.
        } finally {
            pending.keys.forEach { key -> if (active[key] == source) active.remove(key) }
        }
    }
}
