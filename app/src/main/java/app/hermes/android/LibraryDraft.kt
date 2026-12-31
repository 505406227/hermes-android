package app.hermes.android

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.UUID

/** A local choice is not an incoming share. Only the explicit destination gets a durable copy. */
internal class LibraryDraft(
    val source: SafeLibraryArtifact,
    val content: LibraryTransferContent,
    actions: LibraryActions,
) {
    private val owner = actions.accessId
    private val authorized = actions.captureItem(source, transfer = true)

    fun available(actions: LibraryActions) = owner == actions.accessId && authorized() && actions.canRead(source)

    val batch = SharedContentBatch(UUID.randomUUID().toString(), emptyList(), content.draftText ?: content.name)
    var notice by mutableStateOf<String?>(null)
        private set
    var busy by mutableStateOf(false)
        private set
    private var placed = false

    private fun reject(message: String): Boolean {
        notice = message
        return false
    }

    suspend fun place(
        actions: LibraryActions,
        target: SessionState,
        store: ComposerAttachmentStore,
        remaining: () -> Int,
        allowed: () -> Boolean,
    ): Boolean {
        if (busy || placed) return false
        val slot = target.composerSlot
        val profile = target.botProfile
        val room = target.hostedRoomKey
        val revision = target.accessRevision

        fun current(): Boolean =
            allowed() &&
                available(actions) &&
                target.composerSlot == slot &&
                target.botProfile == profile &&
                target.hostedRoomKey == room &&
                target.accessRevision == revision &&
                !target.directoryViewOnly
        val stale = "来源或目标已变化，请重新选择"
        if (!current() || source.transferContent() != content) return reject(stale)
        busy = true
        notice = null
        var temporary: ComposerAttachment? = null
        try {
            val text = content.draftText
            if (text != null) {
                if (!target.appendToDraft(text)) return reject("草稿未保存，请重试")
            } else {
                if (!actions.downloadable(source)) return reject("暂时无法读取原件")
                val reference = "library:" + phoneTextDigest(actions.owner + "\u0000" + source.inIndexScope(source.id))

                fun selected() = target.draftAttachments.filter { it.sourceUri == reference }
                val before = selected()
                val previous = before.singleOrNull()

                fun stillSelected() = current() && selected() == before && actions.downloadable(source)

                fun full() = previous == null && (room != null || content.mime in composerImageMimes) && remaining() <= 0
                val limit = if (room != null) GROUP_ATTACHMENT_NOTICE else PHOTO_LIMIT_NOTICE
                if (before.isNotEmpty()) {
                    if (previous == null || withContext(Dispatchers.IO) { store.hasFile(previous) }) {
                        return reject("这份附件已经在草稿中")
                    }
                    if (!stillSelected()) return reject(stale)
                    if (previous.contentDigest == null) return reject("无法核对原附件版本。请移除旧附件后重选。")
                }
                if (full()) return reject(limit)
                val bytes = actions.download(source)
                if (!stillSelected()) return reject(stale)
                withContext(Dispatchers.IO) {
                    temporary = store.importFile(content.name, content.mime, content.verifiedSize(bytes), bytes, reference)
                }
                if (!stillSelected()) return reject(stale)
                val file = requireNotNull(temporary)
                if (previous != null && !previous.sameImport(file)) {
                    return reject("资料库文件已变化。草稿保留原选择，如需更换请先移除旧附件。")
                }
                if (full()) return reject(limit)
                if (!target.addDraftAttachments(listOf(file), store::hasFile) || file !in target.draftAttachments) {
                    return reject(target.queueNotice ?: "附件未加入草稿")
                }
                temporary = null
            }
            placed = true
            return true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return reject("未能加入草稿，请重新检查来源和目标")
        } finally {
            temporary?.let(store::discard)
            busy = false
        }
    }
}
