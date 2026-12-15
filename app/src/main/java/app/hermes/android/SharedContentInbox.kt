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
    private val prefs: SharedPreferences,
    private val scope: CoroutineScope,
) {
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
        get() = batches.filterNot { prefs.contains("recipient:" + it.id) }.sumOf { it.itemCount }

    /** Bind each login-page share before copying. A crash can only resume delivery to the same account. */
    fun acceptUnassigned(
        source: SharedContentInbox,
        owner: String,
    ) {
        if (source.batches.isEmpty()) return
        synchronized(transferLock) {
            for (batch in source.batches) {
                val recipient = "recipient:" + batch.id
                val bound = source.prefs.getString(recipient, null)
                if (bound != null && bound != owner) continue
                val assigned =
                    source.prefs
                        .edit()
                        .putString(recipient, owner)
                        .commit()
                if (!assigned) return
                val before = source.read() ?: return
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
        if (batch.text != text || batch.attachments.size != files.size) return false
        return batch.attachments.zip(files).all { (first, second) ->
            if (first.sourceUri != second.sourceUri ||
                first.name != second.name ||
                first.mime != second.mime ||
                first.size != second.size
            ) {
                return@all false
            }
            // Some providers update content in place. The URI alone does not identify a delivery.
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
        val current = read() ?: return true
        if (current.handled(deliveryId) || deliveryId in jobs) return true
        if (input is SharedContentInput.Invalid) {
            if (write(current.record(deliveryId))) notice = input.reason
            return true
        }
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
                                try {
                                    for (uri in input.uris) {
                                        ensureActive()
                                        if (!canReceiveSharedFile(app, uri)) throw SecurityException()
                                        val file = store.importUri(uri, photoOnly = !input.pdf, pdfOnly = input.pdf)
                                        owned += file
                                        if (file.isImage) {
                                            val preview = loadComposerPreview(app, store.previewUri(file), 32) ?: throw IOException()
                                            preview.recycle()
                                        }
                                    }
                                    null
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (_: SecurityException) {
                                    "没有读取附件的授权，请从原应用重新分享"
                                } catch (_: AttachmentTooLarge) {
                                    "分享的附件过大，请选择较小的文件"
                                } catch (_: Exception) {
                                    "分享附件读取失败，请从原应用重新分享"
                                }
                            }
                        val repeated =
                            failure == null &&
                                withContext(Dispatchers.IO) {
                                    (current.batches + initial.batches)
                                        .distinctBy { it.id }
                                        .any { samePendingContent(it, input.text, owned) }
                                }
                        synchronized(prefs) {
                            val latest = read() ?: return@synchronized
                            if (latest.generation != current.generation || latest.handled(deliveryId)) return@synchronized
                            val seen = latest.record(deliveryId)
                            if (repeated) {
                                write(seen)
                            } else if (failure != null) {
                                if (write(seen)) notice = failure
                            } else {
                                val batch = SharedContentBatch(deliveryId, owned.toList(), input.text)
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
        id: String,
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
        synchronized(prefs) {
            if (!AttachmentOwner(target, state.authGeneration).valid(state) || !canEdit(target)) {
                notice = "请先登录并选择可以编辑的会话"
                return false
            }
            val current = read() ?: return false
            val batch = current.batches.firstOrNull { it.id == id } ?: return false
            val before = target.draftAttachments
            val merged = (before + batch.attachments).distinctBy { it.sourceUri ?: it.id }
            val group = target.hostedRoomKey != null
            val slots =
                if (group) {
                    merged.size - before.size
                } else {
                    merged.count { it.isImage } - before.count { it.isImage }
                }
            if (slots > availablePhotoSlots.coerceAtLeast(0)) {
                notice = if (group) GROUP_ATTACHMENT_NOTICE else "目标草稿最多可附 $MAX_COMPOSER_IMAGES 张图片，请选择其他会话或减少草稿中的图片"
                return false
            }
            if (!target.fitsComposerAttachments(merged)) {
                notice = target.queueNotice
                return false
            }
            val editor = prefs.edit()
            val draft = appendQueuedText(target.input, batch.text)
            if (!target.writeComposerCheckpoint(editor, target.queue, draft, merged)) {
                notice = "无法保存到该会话，请重新选择"
                return false
            }
            if (!write(current.copy(batches = current.batches - batch), editor)) return false
            target.setSavedComposer(target.queue, draft, merged)
            notice = null
            true
        }

    fun discard(id: String): Boolean =
        synchronized(prefs) {
            val current = read() ?: return false
            val batch = current.batches.firstOrNull { it.id == id } ?: return false
            if (!write(current.copy(batches = current.batches - batch))) return false
            notice = null
            true
        }

    companion object {
        val transferLock = Any()
    }
}
