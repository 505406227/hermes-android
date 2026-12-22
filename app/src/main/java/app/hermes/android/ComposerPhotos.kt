package app.hermes.android

import android.Manifest
import android.content.ContentResolver
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore

internal data class RecentComposerPhoto(
    val uri: Uri,
    val name: String,
    val attachmentId: String? = null,
    val album: String? = null,
)

private const val RECENT_PHOTO_LIMIT = 240

internal fun composerPhotoPermissions(): Array<String> =
    arrayOf(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)

internal fun canReadRecentPhotos(context: Context): Boolean =
    composerPhotoPermissions().any { context.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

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
        ImageDecoder.decodeBitmap(ImageDecoder.createSource(context.contentResolver, uri)) { decoder, info, _ ->
            val ratio = minOf(1.0, maximumDimension.toDouble() / maxOf(info.size.width, info.size.height))
            decoder.setTargetSize(maxOf(1, (info.size.width * ratio).toInt()), maxOf(1, (info.size.height * ratio).toInt()))
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            decoder.isMutableRequired = editable
        }
    } catch (_: Exception) {
        null
    }
}
