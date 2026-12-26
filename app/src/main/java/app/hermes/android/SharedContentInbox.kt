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
    var notice by mutableStateOf<String?>(null)
        private set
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
        if (source.batches.isEmpty()) return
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
        for (shown in source.batches) {
            // Another Activity may have changed or removed the question before login completed.
            val before = source.read() ?: return
            val batch = before.batches.singleOrNull { it.id == shown.id } ?: continue
            val recipient = "recipient:" + batch.id
            val bound = source.prefs.getString(recipient, null)
            if (bound != null && bound != owner) continue
            val assigned =
                source.prefs
                    .edit()
                    .putString(recipient, owner)
                    .commit()
            if (!assigned) return
            val target = read() ?: return
            val delivered = "received:" + batch.id
            if (!prefs.contains(delivered)) {
                val next = if (target.handled(batch.id)) target else target.record(batch.id).copy(batches = target.batches + batch)
                if (!write(next, prefs.edit().putBoolean(delivered, true))) return
            }
            if (!source.write(before.copy(batches = before.batches - batch), source.prefs.edit().remove(recipient))) return
            prefs.edit().remove(delivered).apply()
        }
    }

    fun dismissNotice() {
        notice = null
    }

    private fun read(): SharedContentLedger? =
        try {
            SharedContentLedger.read(prefs)
        } catch (_: Exception) {
            notice = "待处理的分享记录无法读取"
            null
        }

    @SuppressLint("ApplySharedPref")
    private fun write(
        ledger: SharedContentLedger,
        editor: SharedPreferences.Editor = prefs.edit(),
    ): Boolean {
        val saved =
            try {
                ledger.write(editor)
                editor.commit()
            } catch (_: RuntimeException) {
                false
            }
        if (saved) batches = ledger.batches else notice = "分享内容未能确认保存，请重试"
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
                val latest = read() ?: return@writing null
                if (latest.handled(deliveryId)) return@writing null
                if (input is SharedContentInput.Invalid) {
                    if (write(latest.record(deliveryId))) notice = input.reason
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
                        val initial = read() ?: return@withLock
                        if (initial.generation != current.generation || initial.handled(deliveryId)) return@withLock
                        val failure =
                            withContext(Dispatchers.IO) {
                                val errors = linkedSetOf<String>()
                                for (uri in input.uris) {
                                    try {
                                        ensureActive()
                                        if (!canReceiveSharedFile(app, uri)) throw SecurityException()
                                        owned += store.importUri(uri, photoOnly = !input.pdf, pdfOnly = input.pdf)
                                    } catch (cancelled: CancellationException) {
                                        throw cancelled
                                    } catch (error: Exception) {
                                        errors += attachmentFailure(error, sharing = true)
                                    }
                                }
                                errors.takeIf { it.isNotEmpty() }?.let {
                                    "${input.uris.size - owned.size} 个附件未加入。" + it.joinToString("。")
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
                            val latest = read() ?: return@writing
                            if (latest.generation != current.generation || latest.handled(deliveryId)) return@writing
                            val seen = latest.record(deliveryId)
                            if (repeated) {
                                write(seen)
                            } else if (failure != null && owned.isEmpty() && input.text.isBlank()) {
                                if (write(seen)) notice = failure
                            } else {
                                val batch = SharedContentBatch(deliveryId, owned.toList(), input.text, failure)
                                write(seen.copy(batches = latest.batches + batch))
                                // On a disk error the in-memory preferences can still refer to this batch.
                                // Reconcile those files with the durable owner table on the next prune.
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
                notice = "请先登录并选择可以编辑的会话"
                return@writing false
            }
            val current = read() ?: return@writing false
            val batch = current.batches.singleOrNull { it.id == expected.id }
            if (batch == null || batch != expected) {
                batches = current.batches
                notice = "内容已变化，请重新选择。"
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
                notice = if (group) GROUP_ATTACHMENT_NOTICE else "目标草稿最多可附 $MAX_COMPOSER_IMAGES 张图片，请选择其他会话或减少草稿中的图片"
                return@writing false
            }
            if (!target.fitsComposerAttachments(merged)) {
                notice = target.queueNotice
                return@writing false
            }
            val editor = prefs.edit()
            val draft = appendQueuedText(target.input, batch.text)
            if (!target.writeComposerCheckpoint(editor, target.queue, draft, merged)) {
                notice = "无法保存到该会话，请重新选择"
                return@writing false
            }
            if (!write(current.copy(batches = current.batches - batch), editor)) {
                // A failed commit can already have changed the in-memory preferences.
                // Restore both halves before another window retries this delivery.
                prefs.commitRevocation {
                    target.writeComposerCheckpoint(this, target.queue, target.input, before)
                    current.write(this)
                }
                batches = current.batches
                return@writing false
            }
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
