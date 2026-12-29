package app.hermes.android

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest

private const val VERIFY_CHUNK = 32 * 1024

/** A newly selected SAF document or our own still-hidden MediaStore row.
 * The destination is created only after staging and source verification. */
internal interface DeliveryDestination {
    fun open(verify: () -> Unit)

    fun write(
        block: ByteArray,
        from: Int,
        length: Int,
    ): Int

    fun closeForRead()

    fun read(): InputStream

    fun publish(verify: () -> Unit): String

    fun abort(
        length: Long,
        digest: ByteArray,
    )
}

internal fun InputStream.matchesDelivery(
    size: Long,
    digest: ByteArray,
    verify: () -> Unit,
): Boolean {
    val block = ByteArray(VERIFY_CHUNK)
    val check = MessageDigest.getInstance("SHA-256")
    var count = 0L
    while (count < size) {
        verify()
        val requested = minOf(block.size.toLong(), size - count).toInt()
        val read = read(block, 0, requested)
        if (read !in 1..requested) return false
        check.update(block, 0, read)
        count += read
    }
    verify()
    return read() == -1 && MessageDigest.isEqual(check.digest(), digest)
}

internal class DeliveryPublishedCancellationException(
    val publishedMessage: String,
    cause: CancellationException,
) : CancellationException("文件已保存，结果待核对") {
    init {
        initCause(cause)
    }
}

internal class DeliveryPublishedUnverifiedException(
    val publishedMessage: String,
    cause: Throwable? = null,
) : ApiException(publishedMessage, retryable = false) {
    init {
        if (cause != null) initCause(cause)
    }
}

/** Do not equate closing a provider's stream with receipt of all the bytes.
 * Preserve the acknowledged prefix, including short low-level writes. */
internal suspend fun PendingDelivery.saveVerified(
    currentOwner: () -> String,
    destination: DeliveryDestination,
    onPublished: (String) -> Unit = {},
    checking: suspend () -> Unit = {},
): String {
    val task = currentCoroutineContext()

    fun verify() {
        task.ensureActive()
        if (!allowed(currentOwner())) throw ApiException("文件来源已不可访问", 403)
    }

    val contents = MessageDigest.getInstance("SHA-256")
    var length = 0L
    var digest: ByteArray? = null
    var opened = false
    var published = false
    try {
        revalidate(currentOwner())
        write(currentOwner) {
            verify()
            check(!opened)
            opened = true
            destination.open(::verify)
            object : OutputStream() {
                override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)

                override fun write(
                    b: ByteArray,
                    off: Int,
                    len: Int,
                ) {
                    var done = 0
                    while (done < len) {
                        verify()
                        val requested = minOf(VERIFY_CHUNK, len - done)
                        val count = destination.write(b, off + done, requested)
                        if (count !in 1..requested) throw ApiException("保存位置未完整接收文件")
                        contents.update(b, off + done, count)
                        done += count
                        length += count
                    }
                }
            }
        }
        verify()
        check(opened)
        val expected = contents.digest()
        digest = expected
        destination.closeForRead()
        verify()
        checking()
        val matches = destination.read().use { it.matchesDelivery(length, expected, ::verify) }
        if (!matches) throw ApiException("保存位置回读的文件与原件不一致")
        verify()
        val result = destination.publish(::verify)
        published = true
        onPublished(result)
        try {
            verify()
        } catch (cancelled: CancellationException) {
            throw DeliveryPublishedCancellationException(result, cancelled)
        } catch (failure: Exception) {
            throw DeliveryPublishedUnverifiedException(result, failure)
        }
        return result
    } finally {
        if (opened && !published) {
            // Cleanup may use only the originally held descriptor or the exact
            // pending row created for this attempt, never another source read.
            runCatching { destination.abort(length, digest ?: contents.digest()) }
        }
    }
}
