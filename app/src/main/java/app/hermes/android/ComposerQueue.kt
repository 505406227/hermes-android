package app.hermes.android

import org.json.JSONArray
import org.json.JSONObject

internal fun isPersistableChoiceCardKey(cardKey: String): Boolean =
    cardKey.startsWith("srv:") || cardKey.startsWith("loc:") || cardKey.startsWith("adm:")

internal data class QueuedChoiceCardOrigin(
    val profile: String,
    val sessionId: String,
    val cardKey: String,
    val optionIndex: Int,
) {
    fun matches(
        currentProfile: String?,
        currentSessionId: String?,
        targetCardKey: String,
    ): Boolean =
        profile.isNotBlank() &&
            sessionId.isNotBlank() &&
            isPersistableChoiceCardKey(cardKey) &&
            optionIndex >= 0 &&
            profile == currentProfile &&
            sessionId == currentSessionId &&
            cardKey == targetCardKey

    fun withConfirmedServerId(
        admissionId: String,
        serverId: Long,
        localSubmissionIds: Set<String> = emptySet(),
    ): QueuedChoiceCardOrigin {
        val admPrefix = "adm:$admissionId:"
        if (admissionId.isNotBlank() && cardKey.startsWith(admPrefix)) {
            return copy(cardKey = "srv:$serverId:" + cardKey.removePrefix(admPrefix))
        }
        for (locId in localSubmissionIds) {
            val locPrefix = "loc:$locId:"
            if (locId.isNotBlank() && cardKey.startsWith(locPrefix)) {
                return copy(cardKey = "srv:$serverId:" + cardKey.removePrefix(locPrefix))
            }
        }
        return this
    }

    fun encode(): JSONObject =
        JSONObject()
            .put("profile", profile)
            .put("sessionId", sessionId)
            .put("cardKey", cardKey)
            .put("optionIndex", optionIndex)

    companion object {
        fun decode(json: JSONObject?): QueuedChoiceCardOrigin? {
            if (json == null) return null
            val profile = (json.opt("profile") as? String).orEmpty()
            val sessionId = (json.opt("sessionId") as? String).orEmpty()
            val cardKey = (json.opt("cardKey") as? String).orEmpty()
            val optionIndex = (json.opt("optionIndex") as? Number)?.toInt() ?: -1
            if (profile.isBlank() || sessionId.isBlank() || !isPersistableChoiceCardKey(cardKey) || optionIndex < 0) return null
            return QueuedChoiceCardOrigin(profile, sessionId, cardKey, optionIndex)
        }
    }
}

internal data class QueuedPrompt(
    val id: String,
    val text: String,
    val attachments: List<ComposerAttachment> = emptyList(),
    val references: ReferenceSelection? = null,
    // Only the running app can follow up outside the chat. Restored drafts use the usual foreground checks.
    val fromBubble: Boolean = false,
    val reply: DraftReply? = null,
    val uncertain: Boolean = false,
    // A separate unsent edit may only return to an editor. Resume and steering are never consent.
    val draftOnly: Boolean = false,
    val firstTurn: FirstTurnModel? = null,
    // Keep separation across process death without restoring background dispatch authority.
    val separateDraft: Boolean = fromBubble,
    // Verified source identity for mo-choices cards so queued entries survive restart without text matching.
    val choiceOrigin: QueuedChoiceCardOrigin? = null,
) {
    val canClearWithQueue: Boolean get() = !uncertain && !draftOnly

    fun encode(): JSONObject =
        JSONObject().put("id", id).put("text", text).apply {
            if (attachments.isNotEmpty()) put("attachments", attachments.toAttachmentJson())
            writeReferences(references)
            writeReply(reply)
            if (uncertain) put("uncertain", true)
            if (draftOnly) put("draftOnly", true)
            if (separateDraft) put("separateDraft", true)
            choiceOrigin?.let { put("choiceOrigin", it.encode()) }
            writeFirstTurn(firstTurn)
        }
}

/** A steer may have reached its original turn even when the reply was lost. It must never auto-drain. */
internal data class SteeringPrompt(
    val prompt: QueuedPrompt,
    val originalIndex: Int?,
    val keptDraft: Boolean = false,
)

internal enum class SteerDelivery { Accepted, Rejected, Unknown }

internal data class QueueEdit(
    val queue: ComposerQueue,
    val draft: String,
)

internal fun ComposerQueue.afterCompletion(
    result: NativeCompletion,
    turnId: String?,
): ComposerQueue {
    val next = afterTurn(result.status, turnId)
    return if (result.storageIssue != null && next.entries.isNotEmpty()) next.copy(paused = true) else next
}

internal data class ComposerQueue(
    val entries: List<QueuedPrompt> = emptyList(),
    val paused: Boolean = false,
    val steering: SteeringPrompt? = null,
    val resumedTurn: String? = null,
    val draftReferences: ReferenceSelection? = null,
    val firstTurn: FirstTurnModel? = null,
    val draftReply: DraftReply? = null,
) {
    val awaitingReview: Boolean get() = entries.any { it.uncertain || it.draftOnly }

    fun reviewed(id: String): ComposerQueue {
        if (entries.none { it.id == id && it.uncertain }) return this
        return copy(entries = entries.map { if (it.id == id) it.copy(uncertain = false) else it }, paused = true, resumedTurn = null)
    }

    fun afterTurn(
        status: String,
        turnId: String?,
    ): ComposerQueue {
        val alreadyResumed = resumedTurn != null && resumedTurn == turnId
        val needsReview = entries.isNotEmpty() && status != "completed" && !alreadyResumed
        return copy(paused = paused || needsReview, resumedTurn = null)
    }

    val clearableCount: Int get() = entries.count { it.canClearWithQueue }

    fun discardWaiting(): ComposerQueue {
        val protected = entries.filterNot { it.canClearWithQueue }
        return copy(entries = protected, paused = protected.isNotEmpty(), resumedTurn = null)
    }

    fun pauseWaiting(): ComposerQueue = if (entries.isEmpty()) this else copy(paused = true, resumedTurn = null)

    fun remove(id: String): ComposerQueue {
        val remaining = entries.filterNot { it.id == id }
        return copy(
            entries = remaining,
            paused = paused && remaining.isNotEmpty(),
            resumedTurn = resumedTurn.takeIf { remaining.isNotEmpty() },
        )
    }

    fun move(
        id: String,
        target: String,
    ): ComposerQueue {
        val from = entries.indexOfFirst { it.id == id }
        val to = entries.indexOfFirst { it.id == target }
        if (from < 0 || to < 0 || from == to || entries[from].uncertain || entries[to].uncertain) return this
        val updated = entries.toMutableList()
        updated.add(to, updated.removeAt(from))
        return copy(entries = updated)
    }

    fun edit(
        id: String,
        text: String,
    ): ComposerQueue =
        copy(
            entries =
                entries.map {
                    if (it.id == id &&
                        !it.uncertain &&
                        (text.isNotBlank() || it.attachments.isNotEmpty())
                    ) {
                        if (text == it.text) it else it.copy(text = text, choiceOrigin = null)
                    } else {
                        it
                    }
                },
        )

    fun upgradeChoiceOriginServerId(
        admissionId: String,
        serverId: Long,
        localSubmissionIds: Set<String> = emptySet(),
    ): ComposerQueue {
        if (admissionId.isBlank() && localSubmissionIds.isEmpty()) return this
        var changed = false
        val upgradedEntries =
            entries.map { entry ->
                val origin = entry.choiceOrigin ?: return@map entry
                val nextOrigin = origin.withConfirmedServerId(admissionId, serverId, localSubmissionIds)
                if (nextOrigin != origin) {
                    changed = true
                    entry.copy(choiceOrigin = nextOrigin)
                } else {
                    entry
                }
            }
        val upgradedSteering =
            steering?.let { staged ->
                val origin = staged.prompt.choiceOrigin ?: return@let staged
                val nextOrigin = origin.withConfirmedServerId(admissionId, serverId, localSubmissionIds)
                if (nextOrigin != origin) {
                    changed = true
                    staged.copy(prompt = staged.prompt.copy(choiceOrigin = nextOrigin))
                } else {
                    staged
                }
            }
        return if (changed) copy(entries = upgradedEntries, steering = upgradedSteering) else this
    }

    fun settleSteer(
        delivery: SteerDelivery,
        draft: String,
        hasDraftFiles: Boolean = false,
    ): QueueEdit {
        val staged = steering ?: return QueueEdit(this, draft)
        val cleared = copy(steering = null)
        if (staged.keptDraft || delivery == SteerDelivery.Accepted) return QueueEdit(cleared, draft)
        if (delivery == SteerDelivery.Unknown) {
            return QueueEdit(cleared.holdForReview(staged.prompt.copy(uncertain = true)), draft)
        }
        if (delivery == SteerDelivery.Rejected && staged.originalIndex != null) {
            val restored = entries.toMutableList()
            restored.add(staged.originalIndex.coerceIn(0, restored.size), staged.prompt)
            return QueueEdit(cleared.copy(entries = restored, paused = true, resumedTurn = null), draft)
        }
        if (cleared.hasSources || staged.originalIndex != null || draft.isNotEmpty() || hasDraftFiles || staged.prompt.separateDraft) {
            return QueueEdit(cleared.holdForReview(staged.prompt.copy(separateDraft = true)), draft)
        }
        return QueueEdit(cleared, appendQueuedText(draft, staged.prompt.text))
    }

    /** Automatic recovery cannot let a previous message borrow the current draft's sources, or vice versa. */
    fun separateSources(
        incoming: ReferenceSelection?,
        text: String,
        files: List<ComposerAttachment>,
        incomingReply: DraftReply? = null,
    ): Boolean = hasSources || ((incoming != null || incomingReply != null) && (text.isNotEmpty() || files.isNotEmpty()))

    fun holdForReview(item: QueuedPrompt): ComposerQueue =
        copy(
            entries = listOf(item) + entries.filterNot { it.id == item.id },
            paused = true,
            resumedTurn = null,
        )

    fun merge(source: ComposerQueue): ComposerQueue {
        val combined =
            copy(
                entries = (entries + source.entries).distinctBy { it.id },
                paused = paused || source.paused,
                steering = steering ?: source.steering,
                resumedTurn = resumedTurn ?: source.resumedTurn,
                draftReferences = draftReferences ?: source.draftReferences,
                draftReply = draftReply ?: source.draftReply,
                firstTurn = firstTurn ?: source.firstTurn,
            )
        val incoming = source.steering ?: return combined
        if (steering == null || incoming.keptDraft || incoming.prompt.id == steering.prompt.id) return combined
        // A merged editor only has one live socket. The other in-flight steer needs
        // its own delivery check, including when its text equals the first one.
        return combined.holdForReview(incoming.prompt.copy(uncertain = true, separateDraft = true))
    }

    fun encode(): String {
        val json = JSONObject().put("entries", JSONArray().also { array -> entries.forEach { array.put(it.encode()) } })
        if (paused) json.put("paused", true)
        steering?.let {
            val row = it.prompt.encode().put("index", it.originalIndex)
            if (it.keptDraft) row.put("keptDraft", true)
            json.put("steer", row)
        }
        resumedTurn?.let { json.put("resumedTurn", it) }
        json.writeReferences(draftReferences)
        json.writeReply(draftReply)
        json.writeFirstTurn(firstTurn)
        return json.toString()
    }

    companion object {
        fun decode(raw: String?): ComposerQueue {
            val json = raw?.let { runCatching { JSONObject(it) }.getOrNull() } ?: return ComposerQueue()
            val array = json.optJSONArray("entries") ?: JSONArray()
            val rows = (0 until array.length()).mapNotNull { promptFrom(array.optJSONObject(it)) }.distinctBy { it.id }
            val transfer =
                json.optJSONObject("steer")?.let { obj ->
                    promptFrom(obj)?.let {
                        SteeringPrompt(it, obj.optInt("index", -1).takeIf { index -> index >= 0 }, obj.opt("keptDraft") == true)
                    }
                }
            return ComposerQueue(
                rows,
                rows.any { it.uncertain || it.draftOnly } || (json.optBoolean("paused") && rows.isNotEmpty()),
                transfer,
                json.clean("resumedTurn").ifBlank { null },
                json.readReferences(),
                json.readFirstTurn(),
                json.readReply(),
            )
        }

        private fun promptFrom(json: JSONObject?): QueuedPrompt? {
            if (json == null) return null
            val id = json.optString("id")
            val text = json.optString("text")
            val attachments = json.editableAttachments()
            val reply = json.readReply()
            val references = json.readReferences()
            val firstTurn = json.readFirstTurn()
            return if (id.isBlank() ||
                (text.isEmpty() && attachments.isEmpty() && reply == null && references == null && firstTurn == null)
            ) {
                null
            } else {
                QueuedPrompt(
                    id,
                    text,
                    attachments,
                    references,
                    reply = reply,
                    uncertain = json.optBoolean("uncertain"),
                    draftOnly = json.optBoolean("draftOnly") || firstTurn != null,
                    firstTurn = firstTurn,
                    separateDraft = json.optBoolean("separateDraft"),
                    choiceOrigin = QueuedChoiceCardOrigin.decode(json.optJSONObject("choiceOrigin")),
                )
            }
        }
    }
}

internal class ComposerQueueActions(
    val enqueue: (String) -> Unit,
    val steerInput: (String, LiveTurn) -> Unit,
    val resume: (String) -> Unit,
    val move: (String, String) -> Unit,
    val edit: (String, String) -> Unit,
    val remove: (String) -> Unit,
    val toComposer: (String) -> Unit,
    val steerCard: (String, LiveTurn?) -> Unit,
    val dragging: (Boolean) -> Unit,
    val reviewed: (String) -> Unit = {},
)

internal fun draftWithoutQueuedText(
    draft: String,
    captured: String,
): String =
    when {
        draft == captured -> ""
        draft.startsWith(captured) -> draft.removePrefix(captured)
        else -> draft
    }

internal fun appendQueuedText(
    draft: String,
    text: String,
): String =
    when {
        text.isEmpty() -> draft
        draft.isEmpty() -> text
        else -> "$draft\n$text"
    }
