package app.hermes.android

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.channels.Channels
import java.security.MessageDigest

private const val SOURCE_CHANGED = "所选文件已变化。请重新选择，核对后再上传。"
private const val LIMIT = "实例最多接收 100 MiB。请先拆分文件。"

internal data class WorkspaceUploadMetadata(
    val name: String,
    val size: Long?,
    val mime: String,
)

/** No persisted provider grant, path or URI. Stage one bounded snapshot, then compare the
 * original again before the POST. Providers can reuse a URI for different equal-sized files. */
internal class WorkspaceUploadSource(
    private val cache: File,
    private val metadata: () -> WorkspaceUploadMetadata,
    private val read: () -> InputStream,
) {
    suspend fun <T> withSelection(
        verify: () -> Unit,
        confirm: suspend (String, Long, String, suspend () -> InputStream) -> T,
    ): T =
        withContext(Dispatchers.IO) {
            val task = currentCoroutineContext()

            fun guard() {
                task.ensureActive()
                verify()
            }
            guard()
            val selected = metadata()
            if (selected.size != null && selected.size !in 0..MAX_WORKSPACE_UPLOAD_BYTES) throw ApiException(LIMIT)
            cache.checkManagedSpace(maxOf(1L, selected.size ?: 1L))
            cache.withDeliveryStage { stage, _ ->
                fun copy(save: Boolean): Pair<Long, ByteArray> {
                    val digest = MessageDigest.getInstance("SHA-256")
                    var offset = 0L
                    var checkpoint = 0L
                    val chunk = ByteArray(32 * 1024)
                    guard()
                    read().use { input ->
                        while (true) {
                            guard()
                            val n = input.read(chunk)
                            if (n < 0) break
                            if (n == 0) throw ApiException(SOURCE_CHANGED)
                            offset += n
                            if (offset > MAX_WORKSPACE_UPLOAD_BYTES) throw ApiException(LIMIT)
                            if (save) {
                                if (offset >= checkpoint) {
                                    cache.checkManagedSpace(n.toLong())
                                    checkpoint = offset + 1024 * 1024
                                }
                                val part = ByteBuffer.wrap(chunk, 0, n)
                                while (part.hasRemaining()) {
                                    guard()
                                    if (stage.write(part) <= 0) throw ApiException("手机空间不足。请清理空间后重试。")
                                }
                            }
                            digest.update(chunk, 0, n)
                        }
                    }
                    guard()
                    if (selected.size != null && selected.size != offset) throw ApiException(SOURCE_CHANGED)
                    return offset to digest.digest()
                }
                val (size, fingerprint) = copy(true)
                confirm(selected.name, size, selected.mime) {
                    guard()
                    if (metadata() != selected) throw ApiException(SOURCE_CHANGED)
                    val (now, hash) = copy(false)
                    if (now != size || !hash.contentEquals(fingerprint) || stage.size() != size) throw ApiException(SOURCE_CHANGED)
                    guard()
                    stage.position(0L)
                    Channels.newInputStream(stage)
                }
            }
        }
}

internal fun Context.workspaceUploadSource(uri: Uri): WorkspaceUploadSource? {
    if (uri.scheme != "content" || uri.authority.isNullOrBlank()) return null
    val resolver = contentResolver
    return WorkspaceUploadSource(
        cacheDir,
        metadata = {
            var name = "上传文件"
            var size: Long? = null
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val title = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val length = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (title >= 0 && !cursor.isNull(title)) {
                        name = cursor.getString(title).takeIf(::isSafeWorkspaceLeafName) ?: name
                    }
                    if (length >= 0 && !cursor.isNull(length)) size = cursor.getLong(length).takeIf { it >= 0 }
                }
            }
            val mime =
                resolver.getType(uri)?.takeIf { it.matches(Regex("[a-zA-Z0-9.+_-]+/[a-zA-Z0-9.+_-]+")) }
                    ?: "application/octet-stream"
            WorkspaceUploadMetadata(name, size, mime)
        },
        read = { resolver.openInputStream(uri) ?: throw ApiException("无法读取所选文件。请重新选择。") },
    )
}
