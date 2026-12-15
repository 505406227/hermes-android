package app.hermes.android

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import java.io.BufferedInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

internal class AttachmentTooLarge : IOException("文件太大，请选择较小的文件")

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

private fun boundedPhoto(
    context: Context,
    uri: Uri,
    target: File,
): String {
    val image = loadComposerPreview(context, uri, 2400) ?: throw IOException("图片无法解码，请重新选择")
    try {
        val png = image.hasAlpha()
        val format = if (png) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG
        target.outputStream().use { stream ->
            if (!image.compress(format, 86, stream)) throw IOException("照片转换失败，请重新选择")
        }
        if (target.length() > MAX_COMPOSER_ATTACHMENT_BYTES) {
            val reduced = Bitmap.createScaledBitmap(image, maxOf(1, image.width / 2), maxOf(1, image.height / 2), true)
            try {
                target.outputStream().use { if (!reduced.compress(format, 80, it)) throw IOException("照片转换失败") }
            } finally {
                if (reduced !== image) reduced.recycle()
            }
            if (target.length() > MAX_COMPOSER_ATTACHMENT_BYTES) throw AttachmentTooLarge()
        }
        return if (png) "image/png" else "image/jpeg"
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
): String {
    val resolver = context.contentResolver
    val input = resolver.openInputStream(uri) ?: throw IOException("无法打开附件，请重新选择")
    input.buffered().use { stream ->
        val header = stream.photoHeader()
        if (pdfOnly) {
            if (!header.startsWithPdfSignature()) throw IOException("文件不是可识别的 PDF")
            target.outputStream().use { copyAttachmentBytes(stream, it) }
            return "application/pdf"
        }
        val actual = imageMime(header)
        if (actual == null && !photoOnly && declaredMime !in convertiblePhotoMimes) {
            target.outputStream().use { copyAttachmentBytes(stream, it) }
            // Some document providers report an image MIME for ordinary file contents.
            return if (declaredMime in composerImageMimes) "application/octet-stream" else declaredMime
        }
        val animatedWebp =
            actual == "image/webp" &&
                header.size > 20 &&
                (header[20].toInt() and 2) != 0 &&
                String(header, 12, 4, Charsets.US_ASCII) == "VP8X"
        val limit = if (actual == "image/gif" || animatedWebp) MAX_COMPOSER_ATTACHMENT_BYTES else MAX_PHOTO_INPUT_BYTES
        target.outputStream().use { copyAttachmentBytes(stream, it, limit) }
        if (actual != null && target.length() <= MAX_COMPOSER_ATTACHMENT_BYTES) return actual
    }
    // Decode from the bounded private copy. A cloud provider may grant a one-shot stream.
    return boundedPhoto(context, Uri.fromFile(target), target)
}

private fun ByteArray.startsWithPdfSignature(): Boolean = size >= 5 && String(this, 0, 5, Charsets.US_ASCII) == "%PDF-"
