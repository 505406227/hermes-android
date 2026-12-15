package app.hermes.android

import android.Manifest
import android.content.ContentResolver
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import androidx.core.content.ContextCompat

internal data class RecentComposerPhoto(
    val uri: Uri,
    val name: String,
    val attachmentId: String? = null,
    val album: String? = null,
)

private const val RECENT_PHOTO_LIMIT = 240

internal fun composerPhotoPermissions(): Array<String> =
    when {
        Build.VERSION.SDK_INT >= 34 -> arrayOf(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
        Build.VERSION.SDK_INT >= 33 -> arrayOf(Manifest.permission.READ_MEDIA_IMAGES)
        else -> arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
    }

internal fun canReadRecentPhotos(context: Context): Boolean =
    composerPhotoPermissions().any { ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED }

internal fun recentComposerPhotos(context: Context): List<RecentComposerPhoto> {
    if (!canReadRecentPhotos(context)) return emptyList()
    val collection = MediaStore.Images.Media.EXTERNAL_CONTENT_URI
    val columns = arrayOf(MediaStore.Images.Media._ID, MediaStore.Images.Media.DISPLAY_NAME, MediaStore.Images.Media.BUCKET_DISPLAY_NAME)
    val query =
        Bundle().apply {
            putString(ContentResolver.QUERY_ARG_SQL_SORT_ORDER, "${MediaStore.Images.Media.DATE_ADDED} DESC, _id DESC")
            putInt(ContentResolver.QUERY_ARG_LIMIT, RECENT_PHOTO_LIMIT)
        }
    return try {
        context.contentResolver
            .query(collection, columns, query, null)
            ?.use { cursor ->
                buildList {
                    while (size < RECENT_PHOTO_LIMIT && cursor.moveToNext()) {
                        add(
                            RecentComposerPhoto(
                                ContentUris.withAppendedId(collection, cursor.getLong(0)),
                                cursor.getString(1) ?: "照片",
                                album = cursor.getString(2)?.trim()?.takeIf { it.isNotBlank() },
                            ),
                        )
                    }
                }
            }.orEmpty()
    } catch (_: Exception) {
        emptyList()
    }
}

/** Decode only the pixels needed by the tile, viewer, or bounded upload. */
internal fun loadComposerPreview(
    context: Context,
    uri: Uri,
    maximumDimension: Int,
    editable: Boolean = false,
): Bitmap? {
    if (maximumDimension <= 0) return null
    return try {
        if (Build.VERSION.SDK_INT >= 28) {
            ImageDecoder.decodeBitmap(ImageDecoder.createSource(context.contentResolver, uri)) { decoder, info, _ ->
                val ratio = minOf(1.0, maximumDimension.toDouble() / maxOf(info.size.width, info.size.height))
                decoder.setTargetSize(maxOf(1, (info.size.width * ratio).toInt()), maxOf(1, (info.size.height * ratio).toInt()))
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                decoder.isMutableRequired = editable
            }
        } else {
            decodeLegacyPhoto(context, uri, maximumDimension, editable)
        }
    } catch (_: Exception) {
        null
    }
}

private fun decodeLegacyPhoto(
    context: Context,
    uri: Uri,
    maximum: Int,
    editable: Boolean,
): Bitmap? {
    val resolver = context.contentResolver
    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) }
    if (options.outWidth < 1 || options.outHeight < 1) return null
    options.inJustDecodeBounds = false
    options.inMutable = editable
    options.inSampleSize = 1
    while (maxOf(options.outWidth, options.outHeight) / options.inSampleSize > maximum) options.inSampleSize *= 2
    val bitmap = resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) } ?: return null
    val transform = Matrix()
    try {
        resolver.openInputStream(uri)?.use { input ->
            val exif = ExifInterface(input)
            val orientation = exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
            val degrees =
                when (orientation) {
                    ExifInterface.ORIENTATION_ROTATE_180, ExifInterface.ORIENTATION_FLIP_VERTICAL -> 180
                    ExifInterface.ORIENTATION_ROTATE_90, ExifInterface.ORIENTATION_TRANSPOSE -> 90
                    ExifInterface.ORIENTATION_ROTATE_270, ExifInterface.ORIENTATION_TRANSVERSE -> 270
                    else -> 0
                }
            transform.setRotate(degrees.toFloat())
            if (orientation in
                setOf(
                    ExifInterface.ORIENTATION_FLIP_HORIZONTAL,
                    ExifInterface.ORIENTATION_FLIP_VERTICAL,
                    ExifInterface.ORIENTATION_TRANSPOSE,
                    ExifInterface.ORIENTATION_TRANSVERSE,
                )
            ) {
                transform.postScale(-1f, 1f)
            }
        }
    } catch (_: java.io.IOException) {
        transform.reset()
    }
    // Older JPEG decoders can round subsampled odd dimensions up by one pixel.
    // Enforce the actual bound in the same pass as orientation correction.
    val edge = maxOf(bitmap.width, bitmap.height)
    if (edge > maximum) {
        val scale = maximum.toFloat() / edge
        transform.postScale(scale, scale)
    }
    if (transform.isIdentity) return bitmap
    val upright = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, transform, true)
    if (upright !== bitmap) bitmap.recycle()
    return upright
}
