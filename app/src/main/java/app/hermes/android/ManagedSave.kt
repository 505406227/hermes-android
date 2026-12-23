package app.hermes.android

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withContext
import okhttp3.Response
import okio.ByteString.Companion.toByteString
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.OpenOption
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

internal const val MANAGED_SPACE_RESERVE = 32L * 1024 * 1024
private const val CHUNK = 32 * 1024
private const val CHANGED = "文件大小或内容已变化，请回到原消息核对"
private const val NO_SPACE = "手机临时空间不足，请清理存储后重试或让 Bot 拆分文件"
private val staging = Semaphore(1)

internal fun Response.matchesManagedFormat(mime: String): Boolean {
    val type = body.contentType() ?: return false
    val actual = "${type.type}/${type.subtype}"
    return actual == mime ||
        actual == "application/octet-stream" ||
        mime == "text/markdown" &&
        actual == "text/x-markdown" ||
        mime.startsWith("text/") &&
        actual == "text/plain"
}

internal fun hasManagedSpace(
    available: Long,
    size: Long,
): Boolean = available > MANAGED_SPACE_RESERVE && size in 1L..(available - MANAGED_SPACE_RESERVE)

internal fun File.checkManagedSpace(size: Long) {
    if (!hasManagedSpace(usableSpace, size)) throw ApiException(NO_SPACE)
}

/** No named scratch contents on Android, even if the process dies mid-copy.
 * PdfRenderer needs its own read-only descriptor before the name is removed. */
internal suspend fun <T> File.withDeliveryStage(
    pdfReader: ((File) -> StagedPdfReader)? = null,
    useStage: suspend (FileChannel, StagedPdfReader?) -> T,
): T {
    val path = toPath().resolve("delivery-${UUID.randomUUID()}.part")
    val options =
        mutableSetOf<OpenOption>(
            StandardOpenOption.CREATE_NEW,
            StandardOpenOption.READ,
            StandardOpenOption.WRITE,
            LinkOption.NOFOLLOW_LINKS,
        )
    if (pdfReader == null) options.add(StandardOpenOption.DELETE_ON_CLOSE)
    var named = false
    try {
        return FileChannel.open(path, options).use { file ->
            named = pdfReader != null
            pdfReader?.invoke(path.toFile()).use { reader ->
                if (File.separatorChar == '/') {
                    if (named) {
                        Files.delete(path)
                        named = false
                    }
                    if (!Files.notExists(path, LinkOption.NOFOLLOW_LINKS)) throw UnsupportedOperationException()
                }
                useStage(file, reader)
            }
        }
    } finally {
        if (named) Files.deleteIfExists(path)
    }
}

/** One picker result, one transfer. Never resume from a partial file or expose a scratch path. */
internal class ManagedSave(
    private val cache: File,
    val size: Long,
    private val name: String,
    private val mime: String,
    private val lease: DeliveryLease,
    private val recheck: suspend () -> Unit,
    private val fetch: suspend ((InputStream) -> Unit) -> Unit,
    private val pin: (String) -> Unit,
    private val pdfReader: ((File) -> StagedPdfReader)? = null,
    // Explicit raw copies selected by the user can have any file extension. Generated
    // deliveries keep their format-specific admission checks, including PDF rendering.
    private val rawWorkspaceCopy: Boolean = false,
) {
    private val used = AtomicBoolean()

    fun current() = lease.current()

    suspend fun write(
        permitted: () -> Unit,
        open: () -> OutputStream,
        progress: (String, Long) -> Unit = { _, _ -> },
    ) = withContext(Dispatchers.IO) {
        val task = currentCoroutineContext()

        fun verify() {
            task.ensureActive()
            permitted()
            lease.verify()
        }
        verify()
        if (!used.compareAndSet(false, true)) throw ApiException("请重新选择保存位置")
        if (!staging.tryAcquire()) throw ApiException("另一份大文件正在保存，请稍后重试")
        try {
            val generatedImage = size == 0L && mime.startsWith("image/")
            val maximum = if (generatedImage) MAX_NATIVE_IMAGE_BYTES else size
            cache.checkManagedSpace(if (generatedImage) 1L else size)
            progress("核对来源", 0L)
            recheck()
            verify()
            cache.withDeliveryStage(pdfReader) { file, pdf ->
                val digest = MessageDigest.getInstance("SHA-256")
                val chunk = ByteArray(CHUNK)
                var count = 0L
                var capacityCheckedAt = 0L
                var headroom = cache.usableSpace - MANAGED_SPACE_RESERVE
                progress("下载", 0L)
                fetch { input ->
                    while (count < maximum) {
                        verify()
                        if (count - capacityCheckedAt >= 4L * 1024 * 1024) {
                            if (generatedImage) {
                                headroom = cache.usableSpace - MANAGED_SPACE_RESERVE
                            } else {
                                cache.checkManagedSpace(size - count)
                            }
                            capacityCheckedAt = count
                        }
                        val read = input.read(chunk, 0, minOf(chunk.size.toLong(), maximum - count).toInt())
                        if (read == -1 && generatedImage) break
                        if (read <= 0) throw ApiException(CHANGED)
                        if (generatedImage && count - capacityCheckedAt + read > headroom) throw ApiException(NO_SPACE)
                        verify()
                        val data = ByteBuffer.wrap(chunk, 0, read)
                        try {
                            while (data.hasRemaining()) {
                                if (file.write(data) <= 0) throw ApiException(NO_SPACE)
                            }
                        } catch (_: IOException) {
                            throw ApiException(NO_SPACE)
                        }
                        digest.update(chunk, 0, read)
                        count += read
                        progress("下载", count)
                    }
                    verify()
                    if (input.read() != -1) throw ApiException(CHANGED)
                }
                verify()
                if (count == 0L || (!generatedImage && count != size) || file.size() != count) throw ApiException(CHANGED)
                file.force(false)
                progress("核对文件", count)
                if (!rawWorkspaceCopy) file.verifyManagedFormat(name, mime, ::verify)
                verify()
                if (pdf != null && !pdf.readable()) throw ApiException("无法打开导出的 PDF，请回到原工作区核对")
                verify()
                recheck()
                verify()
                val fingerprint = digest.digest().toByteString().hex()
                pin(fingerprint)
                verify()
                file.position(0)
                progress("写入", 0L)
                verify()
                open().use { output ->
                    var copied = 0L
                    val buffer = ByteBuffer.wrap(chunk)
                    while (copied < count) {
                        verify()
                        buffer.clear()
                        val read = file.read(buffer)
                        if (read <= 0 || read > count - copied) throw ApiException(CHANGED)
                        verify()
                        output.write(chunk, 0, read)
                        digest.update(chunk, 0, read)
                        copied += read
                        progress("写入", copied)
                    }
                    verify()
                    if (digest.digest().toByteString().hex() != fingerprint) throw ApiException(CHANGED)
                }
                verify()
            }
        } catch (_: UnsupportedOperationException) {
            throw ApiException("本机不支持安全暂存大文件，请在原会话让 Bot 拆分文件")
        } catch (_: IOException) {
            throw ApiException("临时保存或写入失败，请检查手机存储空间后重试")
        } finally {
            staging.release()
        }
    }
}
