package app.hermes.android

import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Process
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import androidx.core.content.FileProvider
import okio.ByteString.Companion.toByteString
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.TimeUnit

// Share the captured image or selected blob with the temporary grant on its individual URI.
class ComposerFileProvider : FileProvider() {
    override fun getType(uri: Uri): String? =
        uri.getQueryParameter("type")?.takeIf { uri.pathSegments.firstOrNull() == "selected" && composerMime.matches(it) }
            ?: super.getType(uri)
}

private val composerMime = Regex("[a-z0-9!#$&^_.+-]{1,96}/[a-z0-9!#$&^_.+-]{1,96}")

internal fun normalizedContentAuthority(authority: String?): String? =
    authority
        ?.substringAfterLast('@')
        ?.takeIf(String::isNotBlank)

internal fun isAllowedExternalContentAuthority(
    authority: String?,
    ownComposerAuthority: String,
): Boolean {
    val normalized = normalizedContentAuthority(authority) ?: return false
    return !normalized.equals(ownComposerAuthority, ignoreCase = true)
}

internal fun isSameProcessContentProvider(
    providerUid: Int?,
    myUid: Int,
): Boolean = providerUid != null && providerUid == myUid

internal fun isNonEmptyExistingFile(file: File): Boolean = file.isFile && file.length() > 0L

internal class ComposerAttachmentStore(
    context: Context,
) {
    private val app = context.applicationContext
    private val root = File(app.filesDir, "composer-attachments")
    private val blobs = File(root, "blobs")
    private val camera = File(app.cacheDir, "composer-camera")
    private val authority = "${app.packageName}.composer"

    fun hasFile(item: ComposerAttachment): Boolean = blob(item).let { it.isFile && it.length() == item.size }

    /** Called only for verified history rows on the IO dispatcher. A replaced blob is not a preview. */
    fun matchesPhoto(
        item: ComposerAttachment,
        expected: String,
    ): Boolean {
        if (!item.isImage || !hasFile(item) || item.size !in 1L..MAX_COMPOSER_ATTACHMENT_BYTES.toLong()) return false
        val digest = MessageDigest.getInstance("SHA-256")
        blob(item).inputStream().use { input ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            var remaining = item.size
            while (remaining > 0) {
                val count = input.read(buffer, 0, minOf(remaining, buffer.size.toLong()).toInt())
                if (count <= 0) return false
                digest.update(buffer, 0, count)
                remaining -= count
            }
            if (input.read() != -1) return false
        }
        return digest.digest().joinToString("") { "%02x".format(it) } == expected
    }

    fun read(item: ComposerAttachment): ByteArray {
        val file = blob(item)
        if (!file.isFile || file.length() != item.size || item.size !in 0L..MAX_COMPOSER_ATTACHMENT_BYTES.toLong()) {
            throw IOException("附件「${item.name}」已不可读，请重新选择")
        }
        return file.readBytes().also { if (it.size.toLong() != item.size) throw IOException("读取附件不完整，请重新选择") }
    }

    fun previewUri(item: ComposerAttachment): Uri =
        FileProvider
            .getUriForFile(app, authority, blob(item), item.name)
            .buildUpon()
            .appendQueryParameter("type", item.mime)
            .build()

    private fun blob(item: ComposerAttachment): File {
        require(composerBlobId.matches(item.id)) { "附件记录损坏" }
        return File(blobs, item.id)
    }

    fun newCapture(): Uri =
        synchronized(guard) {
            camera.mkdirs()
            val output = File(camera, "${UUID.randomUUID()}.jpg")
            val uri = FileProvider.getUriForFile(app, authority, output)
            if (!output.createNewFile()) throw IOException("相机文件创建失败")
            uri
        }

    fun discardCapture(uri: Uri?) {
        if (uri == null || !isCapture(uri)) return
        synchronized(guard) {
            val file = File(camera, uri.lastPathSegment!!)
            file.delete()
        }
    }

    fun hasNonEmptyCaptureFile(uri: Uri?): Boolean {
        if (uri == null || !isCapture(uri)) return false
        return synchronized(guard) {
            isNonEmptyExistingFile(File(camera, uri.lastPathSegment!!))
        }
    }

    private fun isCapture(uri: Uri): Boolean =
        uri.authority == authority &&
            uri.pathSegments.size == 2 &&
            uri.pathSegments.first() == "camera" &&
            captureName.matches(uri.lastPathSegment.orEmpty())

    fun importUri(
        uri: Uri,
        photoOnly: Boolean,
        captured: Boolean = false,
        pdfOnly: Boolean = false,
    ): ComposerAttachment {
        require(uri.scheme == "content" && !uri.authority.isNullOrBlank()) { "附件来源不可用" }
        if (captured) {
            require(isCapture(uri)) { "附件来源不可用" }
        } else {
            val resolvedAuthority = normalizedContentAuthority(uri.authority)
            require(resolvedAuthority != null && isAllowedExternalContentAuthority(uri.authority, authority)) { "附件来源不可用" }
            val provider = app.packageManager.resolveContentProvider(resolvedAuthority, PackageManager.ComponentInfoFlags.of(0))
            require(!isSameProcessContentProvider(provider?.applicationInfo?.uid, Process.myUid())) { "附件来源不可用" }
        }
        return writeAttachment(if (captured) null else uri.toString()) { target ->
            val name = displayName(uri)
            val declared = resolverMime(uri, name)
            val staged = stageComposerContent(app, uri, declared, photoOnly, target, pdfOnly)
            val filename = if (pdfOnly && !name.endsWith(".pdf", true)) "$name.pdf" else nameForMime(name, staged.mime)
            filename to staged
        }
    }

    fun markedCopy(
        original: ComposerAttachment,
        marks: List<ScreenshotMark>,
    ): ComposerAttachment {
        require(original.isImage && marks.isNotEmpty()) { "请选择图片并添加标注" }
        return writeAttachment(null) { target ->
            val mime = renderScreenshotCopy(app, previewUri(original), marks, target)
            val stem = original.name.substringBeforeLast('.', original.name).removeSuffix("-标注")
            "$stem-标注.${if (mime == "image/png") "png" else "jpg"}" to StagedAttachment(mime, processedCopy = true)
        }
    }

    private fun writeAttachment(
        sourceUri: String?,
        write: (File) -> Pair<String, StagedAttachment>,
    ): ComposerAttachment {
        val (target, epoch) =
            synchronized(guard) {
                root.mkdirs()
                val part = File.createTempFile("import-", ".part", root)
                TemporaryUse.reserve(part)
                part to revision
            }
        try {
            val (name, staged) = write(target)
            val item =
                ComposerAttachment(
                    UUID.randomUUID().toString(),
                    name,
                    staged.mime,
                    target.length(),
                    sourceUri,
                    staged.processedCopy,
                    staged.contentDigest,
                )
            synchronized(guard) {
                if (epoch != revision) throw IOException("登录状态已变化，请重新选择附件")
                blobs.mkdirs()
                if (!target.renameTo(blob(item))) throw IOException("无法保存附件，请检查手机存储")
            }
            return item
        } finally {
            synchronized(guard) {
                TemporaryUse.discard(target)
            }
        }
    }

    private fun displayName(uri: Uri): String {
        if (isCapture(uri)) return "拍摄照片.jpg"
        val name =
            try {
                app.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                    if (it.moveToFirst() && it.columnCount > 0) it.getString(0) else null
                }
            } catch (_: IllegalArgumentException) {
                null
            }
        return name
            .orEmpty()
            .substringAfterLast('/')
            .substringAfterLast('\\')
            .filterNot(Char::isISOControl)
            .take(160)
            .trim()
            .ifBlank { "附件" }
    }

    fun importGroupFile(
        file: HostedGroupFile,
        bytes: ByteArray,
        source: String,
    ): ComposerAttachment = importFile(file.name, file.mime, file.size, bytes, source)

    fun importFile(
        originalName: String,
        mime: String,
        size: Long,
        bytes: ByteArray,
        source: String,
    ): ComposerAttachment {
        require(bytes.size.toLong() == size && size in 1L..MAX_COMPOSER_ATTACHMENT_BYTES.toLong()) { "附件大小不符" }
        val name =
            originalName
                .substringAfterLast('/')
                .substringAfterLast('\\')
                .filterNot(Char::isISOControl)
                .take(160)
                .ifBlank { "附件" }
        val type = mime.lowercase().takeIf(composerMime::matches) ?: "application/octet-stream"
        val digest =
            MessageDigest
                .getInstance("SHA-256")
                .digest(bytes)
                .toByteString()
                .hex()
        val item = ComposerAttachment(UUID.randomUUID().toString(), name, type, size, source, contentDigest = digest)
        synchronized(guard) {
            blobs.mkdirs()
            val target = blob(item)
            try {
                target.writeBytes(bytes)
            } catch (e: IOException) {
                target.delete()
                throw e
            }
        }
        return item
    }

    private fun resolverMime(
        uri: Uri,
        name: String,
    ): String {
        val raw =
            app.contentResolver
                .getType(uri)
                ?.substringBefore(';')
                ?.trim()
                ?.lowercase()
        if (raw != null && composerMime.matches(raw)) return raw
        val extension = name.substringAfterLast('.', "").lowercase()
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension) ?: "application/octet-stream"
    }

    fun discard(item: ComposerAttachment) {
        synchronized(guard) { blob(item).delete() }
    }

    /** Age protects an import just published by another task before the draft transaction. */
    fun prune(
        retainIds: Set<String>,
        now: Long = System.currentTimeMillis(),
    ) {
        synchronized(guard) {
            val oldest = now - TimeUnit.DAYS.toMillis(1)
            blobs.listFiles()?.forEach { if (it.name !in retainIds && it.lastModified() < oldest) it.delete() }
        }
    }

    fun clear() {
        synchronized(guard) {
            revision++
            blobs.listFiles()?.forEach { it.delete() }
            root.listFiles()?.forEach { if (it.extension == "part" && TemporaryUse.idle(it)) it.delete() }
            camera.listFiles()?.forEach { if (captureName.matches(it.name)) it.delete() }
        }
    }

    private companion object {
        val guard = Any()
        var revision = 0L
        val captureName = Regex("[a-fA-F0-9-]{36}\\.jpg")
    }
}

private fun nameForMime(
    name: String,
    mime: String,
): String {
    val extension = if (mime == "image/jpeg") "jpg" else mime.substringAfter('/')
    if (mime !in composerImageMimes ||
        name.endsWith(".$extension", true) ||
        (mime == "image/jpeg" && name.endsWith(".jpeg", true))
    ) {
        return name
    }
    return name.substringBeforeLast('.', name).ifBlank { "照片" } + ".$extension"
}
