package app.hermes.android

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.core.graphics.scale
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

internal const val WALL_PIXELS = 1920

internal fun Context.wallpaperImages() = WallpaperImages(File(applicationContext.noBackupFilesDir, "compose-theme-wallpapers"))

internal class PendingWallpaper internal constructor(
    internal val bytes: ByteArray,
) {
    val id = imageDigest(bytes)
}

/** Decode, normalize and preview in memory. Only an explicit apply writes a new private copy. */
internal class WallpaperImages(
    private val root: File,
) {
    fun prepare(bitmap: Bitmap): PendingWallpaper {
        require(!bitmap.isRecycled && bitmap.width > 0 && bitmap.height > 0)
        val ratio = minOf(1.0, WALL_PIXELS.toDouble() / maxOf(bitmap.width, bitmap.height))
        val bounded =
            if (ratio == 1.0) {
                bitmap
            } else {
                bitmap.scale(maxOf(1, (bitmap.width * ratio).toInt()), maxOf(1, (bitmap.height * ratio).toInt()))
            }
        val bytes =
            try {
                ByteArrayOutputStream().use {
                    check(bounded.compress(Bitmap.CompressFormat.JPEG, 89, it))
                    it.toByteArray()
                }
            } finally {
                if (bounded !== bitmap) bounded.recycle()
            }
        require(bytes.size in 1..MAX_WALL_IMAGE)
        return PendingWallpaper(bytes)
    }

    fun save(image: PendingWallpaper): String {
        val bytes = image.bytes
        val id = image.id
        require(id == imageDigest(bytes) && bytes.size in 1..MAX_WALL_IMAGE)
        check(root.isDirectory || root.mkdirs() || root.isDirectory)
        val temporary = File.createTempFile("wall-", ".partial", root)
        try {
            temporary.outputStream().use {
                it.write(bytes)
                it.fd.sync()
            }
            Files.move(
                temporary.toPath(),
                File(root, "$id.jpg").toPath(),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING,
            )
        } finally {
            temporary.delete()
        }
        return id
    }

    fun fromPicker(
        context: Context,
        uri: Uri,
    ): PendingWallpaper {
        require(uri.scheme == "content")
        val pixels = requireNotNull(loadComposerPreview(context, uri, WALL_PIXELS))
        return try {
            prepare(pixels)
        } finally {
            pixels.recycle()
        }
    }

    fun importPhoto(bytes: ByteArray): PendingWallpaper {
        val pixels = requireNotNull(decode(bytes))
        return try {
            // A valid package digest does not imply a safe-to-share EXIF block.
            prepare(pixels)
        } finally {
            pixels.recycle()
        }
    }

    fun contains(id: String): Boolean = wallKey.matches(id) && File(root, "$id.jpg").length() in 1L..MAX_WALL_IMAGE.toLong()

    fun verified(id: String): ByteArray? {
        if (!wallKey.matches(id)) return null
        val verifiedBytes =
            runCatching {
                val file = File(root, "$id.jpg")
                if (file.length() !in 1L..MAX_WALL_IMAGE.toLong()) {
                    null
                } else {
                    file.inputStream().use { it.boundedBytes(MAX_WALL_IMAGE) }.takeIf { imageDigest(it) == id }
                }
            }.getOrNull()
        if (verifiedBytes == null) evictDecodedWallpaperPhoto(id)
        return verifiedBytes
    }

    fun isReadable(
        id: String,
        pending: PendingWallpaper? = null,
    ): Boolean {
        if (!wallKey.matches(id)) return false
        if (pending != null && id == pending.id) return hasValidJpegBounds(pending.bytes)
        val bytes = verified(id) ?: return false
        return hasValidJpegBounds(bytes).also { valid ->
            if (!valid) evictDecodedWallpaperPhoto(id)
        }
    }

    fun bitmap(
        id: String,
        pending: PendingWallpaper? = null,
    ): Bitmap? {
        if (pending != null && id == pending.id) return decode(pending.bytes)
        return verified(id)?.let(::decode).also { decoded ->
            if (decoded == null && wallKey.matches(id)) evictDecodedWallpaperPhoto(id)
        }
    }

    private fun hasValidJpegBounds(bytes: ByteArray): Boolean {
        if (bytes.size !in 4..MAX_WALL_IMAGE || bytes[bytes.size - 2] != 0xff.toByte() || bytes.last() != 0xd9.toByte()) return false
        val info = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, info)
        return info.outMimeType == "image/jpeg" && info.outWidth in 1..WALL_PIXELS && info.outHeight in 1..WALL_PIXELS
    }

    private fun decode(bytes: ByteArray): Bitmap? {
        if (!hasValidJpegBounds(bytes)) return null
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
    }

    /** Keep the active selection, the saved theme and any open editor/undo snapshot. */
    fun prune(
        keep: Set<String>,
        olderThan: Long = Long.MAX_VALUE,
    ) {
        root.listFiles()?.forEach { item ->
            if (!item.isFile || item.lastModified() >= olderThan) return@forEach
            if (item.extension == "jpg" &&
                wallKey.matches(item.nameWithoutExtension) &&
                item.nameWithoutExtension !in keep
            ) {
                val id = item.nameWithoutExtension
                if (item.delete() || !item.exists()) {
                    evictDecodedWallpaperPhoto(id)
                }
            } else if (item.name.startsWith("wall-") && item.extension == "partial") {
                item.delete()
            }
        }
    }
}
