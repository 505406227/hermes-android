package app.hermes.android

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import android.system.ErrnoException
import android.system.OsConstants
import okio.ByteString.Companion.toByteString
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.DigestOutputStream
import java.security.MessageDigest
import kotlin.math.sqrt

internal class AttachmentTooLarge : IOException("文件太大，请选择较小的文件")

internal data class StagedAttachment(
    val mime: String,
    val processedCopy: Boolean = false,
    val contentDigest: String? = null,
)

private class UnreadablePhoto : IOException()

private class AnimatedPhoto : IOException()

internal fun attachmentFailure(
    context: Context,
    error: Exception,
    locale: HermesLocale = HermesLocale.ZH_CN,
    sharing: Boolean = false,
): String {
    val cause = sharedAttachmentFailure(error)
    if (!sharing) {
        if (cause == ShareText.FILE_PERMISSION) return "无法访问所选附件，请重新授权或重选"
        if (cause == ShareText.FILE_READ) return "附件读取或保存失败，请检查手机存储后重选"
    }
    return cause.localized(context, locale)
}

internal fun sharedAttachmentFailure(error: Exception): ShareText =
    when {
        error is AttachmentTooLarge -> ShareText.FILE_SIZE
        error is UnreadablePhoto -> ShareText.IMAGE_READ
        error is AnimatedPhoto -> ShareText.ANIMATION
        error is SecurityException -> ShareText.FILE_PERMISSION
        generateSequence<Throwable>(error) { it.cause }.take(8).any {
            it is ErrnoException && it.errno == OsConstants.ENOSPC || it.message?.contains("ENOSPC") == true
        } -> ShareText.SPACE
        else -> ShareText.FILE_READ
    }

private const val MAX_PHOTO_INPUT_BYTES = 48 * 1024 * 1024
private val convertiblePhotoMimes = setOf("image/heic", "image/heif", "image/avif", "image/bmp", "image/x-ms-bmp")

internal fun copyAttachmentBytes(
    input: InputStream,
    output: OutputStream,
    limit: Int = MAX_COMPOSER_ATTACHMENT_BYTES,
) {
    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
    var total = 0L
    while (true) {
        val count = input.read(buffer)
        if (count < 0) break
        total += count
        if (total > limit) throw AttachmentTooLarge()
        output.write(buffer, 0, count)
    }
}

private fun BufferedInputStream.photoHeader(): ByteArray {
    val header = ByteArray(32)
    mark(header.size)
    var n = 0
    while (n < header.size) {
        val read = read(header, n, header.size - n)
        if (read <= 0) break
        n += read
    }
    reset()
    return header.copyOf(n)
}

internal fun imageMime(bytes: ByteArray): String? {
    fun matches(
        offset: Int,
        signature: ByteArray,
    ): Boolean = bytes.size >= offset + signature.size && signature.indices.all { bytes[offset + it] == signature[it] }
    return when {
        matches(0, byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10)) -> "image/png"
        matches(0, byteArrayOf(-1, -40, -1)) -> "image/jpeg"
        matches(0, "GIF87a".toByteArray()) || matches(0, "GIF89a".toByteArray()) -> "image/gif"
        matches(0, "RIFF".toByteArray()) && matches(8, "WEBP".toByteArray()) -> "image/webp"
        else -> null
    }
}

internal fun photoTargetDimensions(
    width: Int,
    height: Int,
    pixels: Long,
    edge: Int,
): Pair<Int, Int> {
    require(width > 0 && height > 0 && pixels > 0 && edge > 0)
    val ratio = minOf(1.0, edge.toDouble() / maxOf(width, height), sqrt(pixels.toDouble() / width / height))
    return maxOf(1, (width * ratio).toInt()) to maxOf(1, (height * ratio).toInt())
}

// Android decodes a static PNG fallback when APNG animation is unsupported.
// Check pre-IDAT chunks only before attempting to transcode a large PNG.
internal fun hasPngAnimation(input: InputStream): Boolean {
    DataInputStream(input).use { stream ->
        if (stream.skipBytes(8) != 8) throw UnreadablePhoto()
        while (true) {
            val bytes = stream.readInt()
            if (bytes !in 0..MAX_PHOTO_INPUT_BYTES) throw UnreadablePhoto()
            when (stream.readInt()) {
                0x6163544c -> return true // acTL
                0x49444154 -> return false // IDAT
            }
            if (stream.skipBytes(bytes + 4) != bytes + 4) throw UnreadablePhoto()
        }
    }
}

/** Each transcode replaces the staged file. Only its final bytes identify the imported version. */
private fun File.attachmentOutput(digest: MessageDigest?): OutputStream {
    if (digest == null) return outputStream()
    digest.reset()
    return DigestOutputStream(outputStream(), digest)
}

/** Decode the bounded copy once. Never reopen a possibly one-shot provider URI. */
internal fun preparePhoto(
    target: File,
    actual: String?,
    digest: MessageDigest? = null,
): StagedAttachment {
    val keepBytes = actual != null && target.length() <= MAX_COMPOSER_ATTACHMENT_BYTES
    if (!keepBytes && actual == "image/png" && hasPngAnimation(target.inputStream().buffered())) throw AnimatedPhoto()
    val image =
        try {
            ImageDecoder.decodeBitmap(ImageDecoder.createSource(target)) { decoder, info, _ ->
                if (!keepBytes && info.isAnimated) throw AnimatedPhoto()
                val (width, height) =
                    if (keepBytes) {
                        photoTargetDimensions(info.size.width, info.size.height, 16_384L, 128)
                    } else {
                        photoTargetDimensions(info.size.width, info.size.height, 7_000_000L, 16_384)
                    }
                decoder.setTargetSize(width, height)
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                decoder.setOnPartialImageListener { false }
            }
        } catch (error: AnimatedPhoto) {
            throw error
        } catch (_: IOException) {
            throw UnreadablePhoto()
        } catch (_: IllegalArgumentException) {
            throw UnreadablePhoto()
        }
    try {
        if (keepBytes) return StagedAttachment(checkNotNull(actual))
        val png = image.hasAlpha()
        val format = if (png) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG
        target.attachmentOutput(digest).use { stream ->
            if (!image.compress(format, 86, stream)) throw IOException("照片转换失败，请重新选择")
        }
        if (target.length() > MAX_COMPOSER_ATTACHMENT_BYTES) {
            val reduced = Bitmap.createScaledBitmap(image, maxOf(1, image.width / 2), maxOf(1, image.height / 2), true)
            try {
                target.attachmentOutput(digest).use { if (!reduced.compress(format, 80, it)) throw IOException("照片转换失败") }
            } finally {
                if (reduced !== image) reduced.recycle()
            }
            if (target.length() > MAX_COMPOSER_ATTACHMENT_BYTES) throw AttachmentTooLarge()
        }
        return StagedAttachment(if (png) "image/png" else "image/jpeg", processedCopy = true)
    } finally {
        image.recycle()
    }
}

internal fun stageComposerContent(
    context: Context,
    uri: Uri,
    declaredMime: String,
    photoOnly: Boolean,
    target: File,
    pdfOnly: Boolean = false,
): StagedAttachment {
    val resolver = context.contentResolver
    val digest = MessageDigest.getInstance("SHA-256")
    val input = resolver.openInputStream(uri) ?: throw IOException("无法打开附件，请重新选择")
    val staged =
        input.buffered().use { stream ->
            val header = stream.photoHeader()
            if (pdfOnly) {
                if (!header.startsWithPdfSignature()) throw IOException("文件不是可识别的 PDF")
                target.attachmentOutput(digest).use { copyAttachmentBytes(stream, it) }
                return@use StagedAttachment("application/pdf")
            }
            val actual = imageMime(header)
            if (actual == null && !photoOnly && declaredMime !in convertiblePhotoMimes) {
                if (declaredMime in composerImageMimes) throw UnreadablePhoto()
                target.attachmentOutput(digest).use { copyAttachmentBytes(stream, it) }
                return@use StagedAttachment(declaredMime)
            }
            val animatedWebp =
                actual == "image/webp" &&
                    header.size > 20 &&
                    (header[20].toInt() and 2) != 0 &&
                    String(header, 12, 4, Charsets.US_ASCII) == "VP8X"
            val limit = if (actual == "image/gif" || animatedWebp) MAX_COMPOSER_ATTACHMENT_BYTES else MAX_PHOTO_INPUT_BYTES
            target.attachmentOutput(digest).use { copyAttachmentBytes(stream, it, limit) }
            preparePhoto(target, actual, digest)
        }
    return staged.copy(contentDigest = digest.digest().toByteString().hex())
}

private fun ByteArray.startsWithPdfSignature(): Boolean = size >= 5 && String(this, 0, 5, Charsets.US_ASCII) == "%PDF-"
