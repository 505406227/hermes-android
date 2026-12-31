package app.hermes.android

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.UUID

/** The Activity owns this inbox. Destination selection and publishing its draft both run on Main. */
internal class SharedContentInbox(
    context: Context,
    prefs: SharedPreferences,
    private val scope: CoroutineScope,
) {
    private val prefs = ChatPreferences.of(prefs)
    private val app = context.applicationContext
    private val store = ComposerAttachmentStore(app)
    private val jobs = mutableStateMapOf<String, Job>()
    private val order = Mutex()

    internal class Notice(
        val message: ShareMessage,
        val deliveryId: String? = null,
    )

    private var issue by mutableStateOf<Notice?>(null)
    var notice: ShareMessage?
        get() = issue?.message
        private set(value) {
            issue = value?.let { Notice(it) }
        }

    // Login shows only import problems. Edits already report inline and delivery
    // to a signed-in account has its own destination UI.
    var incomingNotice by mutableStateOf<Notice?>(null)
        private set

    private fun reportIncoming(
        deliveryId: String,
        message: ShareMessage,
    ) {
        val problem = Notice(message, deliveryId)
        incomingNotice = problem
        issue = problem
    }

    fun loginNotice(current: SharedContentInbox?): Notice? {
        // Let the signed-in inbox display its own issue first. Never consume a waiting import here.
        if (current?.notice != null) return null
        return incomingNotice ?: issue?.takeIf { current == null && it.message == ShareText.READ }
    }

    fun dismissIncomingNotice(expected: Notice) {
        if (incomingNotice !== expected) {
            if (issue === expected && expected.message == ShareText.READ) dismissNotice()
            return
        }
        incomingNotice = null
        if (issue === expected) dismissNotice()
    }

    var batches by mutableStateOf(read()?.batches.orEmpty())
        private set
    val importing: Boolean get() = jobs.isNotEmpty()

    val unassignedCount: Int
        get() = batches.filterNot { it.isFirstQuestion || prefs.contains("recipient:" + it.id) }.sumOf { it.itemCount }

    val firstQuestion: SharedContentBatch?
        get() = batches.firstOrNull { it.isFirstQuestion && !prefs.contains("recipient:" + it.id) }

    fun saveFirstQuestion(
        before: SharedContentBatch?,
        text: String,
    ): Boolean =
        prefs.writing {
            val current = read() ?: return@writing false
            val saved = current.batches.firstOrNull { it.isFirstQuestion && !prefs.contains("recipient:" + it.id) }
            if (saved != before) return@writing false
            val next = current.reviseQuestion(before, text) ?: return@writing false
            write(next)
        }

    fun removeFirstQuestion(before: SharedContentBatch): Boolean =
        prefs.writing {
            if (!before.isFirstQuestion || prefs.contains("recipient:" + before.id)) return@writing false
            val current = read() ?: return@writing false
            if (before !in current.batches) return@writing false
            write(current.copy(batches = current.batches - before))
        }

    /** Bind each login-page share before copying. A crash can only resume delivery to the same account. */
    fun acceptUnassigned(
        source: SharedContentInbox,
        owner: String,
    ) {
        if (source.batches.isEmpty() && source.notice != ShareText.READ) return
        // The transfer lock orders inbox pairs and also excludes the attachment pruner.
        synchronized(transferLock) {
            source.prefs.writing {
                prefs.writing { acceptLocked(source, owner) }
            }
        }
    }

    private fun acceptLocked(
        source: SharedContentInbox,
        owner: String,
    ) {
        // Reserve all items from this login before copying any. A failed commit may
        // still restrict ownership in RAM. Reconfirm even existing reservations with
        // a fresh revision before delivery, including the first attempt after a failure.
        fun readSource(): SharedContentLedger? {
            val ledger = source.read()
            if (ledger == null) {
                // Move this read error to the visible inbox. An unrelated failed import stays pending.
                source.incomingNotice?.takeIf { it.message == ShareText.READ }?.let(source::dismissIncomingNotice)
                source.dismissNotice()
                notice = ShareText.READ
            }
            return ledger
        }

        val shownIds = source.batches.mapTo(hashSetOf()) { it.id }
        val recipients =
            (readSource() ?: return)
                .batches
                .filter { it.id in shownIds }
                .map { "recipient:" + it.id }
                .filter { (source.prefs.getString(it, null) ?: owner) == owner }
        if (recipients.isEmpty()) return
        val confirmed =
            source.prefs.commitRevocation {
                putString("delivery-revision", UUID.randomUUID().toString())
                for (key in recipients) putString(key, owner)
            }
        if (!confirmed) {
            notice = ShareText.BIND
            return
        }
        for (shown in source.batches) {
            // Another Activity may have changed or removed the question before login completed.
            val before = readSource() ?: return
            val batch = before.batches.singleOrNull { it.id == shown.id } ?: continue
            val recipient = "recipient:" + batch.id
            if (source.prefs.getString(recipient, null) != owner) continue
            val target = read() ?: return
            val delivered = "received:" + batch.id
            if (!prefs.contains(delivered)) {
                val next = if (target.handled(batch.id)) target else target.record(batch.id).copy(batches = target.batches + batch)
                if (!write(next, mapOf(delivered to true))) return
            }
            if (!source.write(before.copy(batches = before.batches - batch), mapOf(recipient to null))) {
                notice = ShareText.CLEANUP
                return
            }
            prefs.edit().remove(delivered).apply()
        }
    }

    fun dismissNotice() {
        if (issue === incomingNotice) incomingNotice = null
        notice = null
    }

    private fun read(deliveryId: String? = null): SharedContentLedger? =
        try {
            SharedContentLedger.read(prefs)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            if (deliveryId == null) notice = ShareText.READ else reportIncoming(deliveryId, ShareText.READ)
            null
        }

    private fun write(
        ledger: SharedContentLedger,
        fields: Map<String, Any?> = emptyMap(),
    ): Boolean = publish(ledger) { prefs.commitOrRestore(fields + (SHARED_INBOX to ledger.encode())) }

    private inline fun publish(
        ledger: SharedContentLedger,
        save: () -> Boolean,
    ): Boolean {
        val saved =
            try {
                save()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: RuntimeException) {
                false
            }
        if (saved) batches = ledger.batches else notice = ShareText.SAVE
        return saved
    }

    private fun samePendingContent(
        batch: SharedContentBatch,
        text: String,
        files: List<ComposerAttachment>,
    ): Boolean {
        // A saved setup question and an Android share can intentionally contain the same text.
        if (batch.isFirstQuestion || batch.text != text || batch.attachments.size != files.size) return false
        return batch.attachments.zip(files).all { (first, second) ->
            if (first.sourceUri != second.sourceUri ||
                first.name != second.name ||
                first.mime != second.mime ||
                first.size != second.size
            ) {
                return@all false
            }
            // Both imports are immutable private files. Old records have no digest.
            if (first.contentDigest != null && second.contentDigest != null) {
                return@all first.sameImport(second) && store.hasFile(first)
            }
            try {
                store.read(first).contentEquals(store.read(second))
            } catch (_: IOException) {
                false
            }
        }
    }

    private fun recordIncoming(
        ledger: SharedContentLedger,
        deliveryId: String,
        problem: ShareMessage? = null,
    ) {
        val failure = if (write(ledger)) problem else ShareText.IMPORT_SAVE
        if (failure != null) {
            reportIncoming(deliveryId, failure)
        } else {
            incomingNotice?.takeIf { it.deliveryId == deliveryId }?.let(::dismissIncomingNotice)
        }
    }

    /** A restored Activity supplies the same delivery id. A new system Intent receives a fresh one. */
    fun receive(
        intent: Intent?,
        deliveryId: String = UUID.randomUUID().toString(),
    ): Boolean {
        val input = parseSharedContentIntent(intent) ?: return false
        if (!scope.isActive) return false
        if (deliveryId in jobs) return true
        val current =
            prefs.writing {
                val latest = read(deliveryId) ?: return@writing null
                if (latest.handled(deliveryId)) return@writing null
                if (input is SharedContentInput.Invalid) {
                    recordIncoming(latest.record(deliveryId), deliveryId, input.reason)
                    return@writing null
                }
                latest
            } ?: return true
        input as SharedContentInput.Payload
        val job =
            scope.launch(start = CoroutineStart.LAZY) {
                val owned = mutableListOf<ComposerAttachment>()
                try {
                    order.withLock {
                        val initial = read(deliveryId) ?: return@withLock
                        if (initial.generation != current.generation || initial.handled(deliveryId)) return@withLock
                        val failure =
                            withContext(Dispatchers.IO) {
                                val errors = linkedSetOf<ShareText>()
                                for (uri in input.uris) {
                                    try {
                                        ensureActive()
                                        if (!canReceiveSharedFile(app, uri)) throw SecurityException()
                                        owned += store.importUri(uri, photoOnly = !input.pdf, pdfOnly = input.pdf)
                                    } catch (cancelled: CancellationException) {
                                        throw cancelled
                                    } catch (error: Exception) {
                                        errors += sharedAttachmentFailure(error)
                                    }
                                }
                                errors.takeIf { it.isNotEmpty() }?.let {
                                    SkippedAttachments(input.uris.size - owned.size, it)
                                }
                            }
                        val repeated =
                            failure == null &&
                                withContext(Dispatchers.IO) {
                                    (current.batches + initial.batches)
                                        .distinctBy { it.id }
                                        .any { samePendingContent(it, input.text, owned) }
                                }
                        prefs.writing {
                            val latest = read(deliveryId) ?: return@writing
                            if (latest.generation != current.generation || latest.handled(deliveryId)) return@writing
                            val seen = latest.record(deliveryId)
                            if (repeated) {
                                recordIncoming(seen, deliveryId)
                            } else if (failure != null && owned.isEmpty() && input.text.isBlank()) {
                                recordIncoming(seen, deliveryId, failure)
                            } else {
                                val batch = SharedContentBatch(deliveryId, owned.toList(), input.text, skipped = failure)
                                recordIncoming(seen.copy(batches = latest.batches + batch), deliveryId)
                                // Even a failed commit can have reached disk. Let the owner-aware
                                // pruner reclaim unreferenced files after its grace period.
                                owned.clear()
                            }
                        }
                    }
                } finally {
                    try {
                        if (owned.isNotEmpty()) withContext(NonCancellable + Dispatchers.IO) { owned.forEach(store::discard) }
                    } finally {
                        if (jobs[deliveryId] === coroutineContext[Job]) jobs.remove(deliveryId)
                    }
                }
            }
        jobs[deliveryId] = job
        job.start()
        return true
    }

    /** Removes the pending owner in the same disk transaction that places the content into the chosen draft. */
    @SuppressLint("ApplySharedPref")
    fun place(
        expected: SharedContentBatch,
        state: ChatState,
        target: SessionState,
        availablePhotoSlots: Int =
            if (target.hostedRoomKey != null) {
                GROUP_ATTACHMENT_LIMIT - target.draftAttachments.size
            } else {
                MAX_COMPOSER_IMAGES - target.draftAttachments.count { it.isImage }
            },
        canEdit: (SessionState) -> Boolean = { true },
    ): Boolean =
        prefs.writing {
            if ((!state.savingPrivateDraft(target) && !AttachmentOwner(target, state.authGeneration).valid(state)) ||
                !canEdit(target)
            ) {
                notice = ShareText.SIGN_IN
                return@writing false
            }
            val current = read() ?: return@writing false
            val batch = current.batches.singleOrNull { it.id == expected.id }
            if (batch == null || batch != expected) {
                batches = current.batches
                notice = ShareText.CHANGED
                return@writing false
            }
            val before = target.draftAttachments
            val merged = before.addingImports(batch.attachments, store::hasFile)
            val group = target.hostedRoomKey != null
            val slots =
                if (group) {
                    merged.size - before.size
                } else {
                    merged.count { it.isImage } - before.count { it.isImage }
                }
            if (slots > availablePhotoSlots.coerceAtLeast(0)) {
                notice = if (group) ShareText.GROUP else ShareText.PHOTOS
                return@writing false
            }
            if (!target.fitsComposerAttachments(merged)) {
                notice =
                    when {
                        !group -> ShareText.PHOTOS
                        merged.size > GROUP_ATTACHMENT_LIMIT || merged.sumOf { it.size } > GROUP_ATTACHMENT_BYTES -> ShareText.GROUP
                        else -> ShareText.INVALID_FILE
                    }
                return@writing false
            }
            val editor = prefs.edit()
            val draft = appendQueuedText(target.input, batch.text)
            if (!target.writeComposerCheckpoint(editor, target.queue, draft, merged)) {
                notice = ShareText.DESTINATION
                return@writing false
            }
            val remaining = current.copy(batches = current.batches - batch)
            var saved = false
            try {
                saved =
                    publish(remaining) {
                        remaining.write(editor)
                        editor.commit()
                    }
            } finally {
                if (!saved) {
                    // Even an interrupted commit can expose both changes in RAM before another window retries.
                    prefs.commitRevocation {
                        target.writeComposerCheckpoint(this, target.queue, target.input, before)
                        current.write(this)
                    }
                    batches = current.batches
                }
            }
            if (!saved) return@writing false
            target.setSavedComposer(target.queue, draft, merged)
            notice = null
            true
        }

    fun discard(id: String): Boolean =
        prefs.writing {
            val current = read() ?: return@writing false
            val batch = current.batches.firstOrNull { it.id == id } ?: return@writing false
            if (!write(current.copy(batches = current.batches - batch))) return@writing false
            notice = null
            true
        }

    companion object {
        val transferLock = Any()
    }
}
