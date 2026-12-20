package app.hermes.android

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

/** Small in-memory cache scoped to this account and this screen. No private file URLs or raw paths. */
internal class LibraryPhotos {
    private val reads = Semaphore(2)
    private val previews =
        object : LruCache<String, Bitmap>(12 * 1024 * 1024) {
            override fun sizeOf(
                key: String,
                value: Bitmap,
            ): Int = value.allocationByteCount
        }

    fun retain(ids: Set<String>) {
        previews
            .snapshot()
            .keys
            .filter { it.substringBefore(':') !in ids }
            .forEach(previews::remove)
    }

    private suspend fun authorizedBytes(
        entry: SafeLibraryArtifact,
        actions: LibraryActions,
    ): ByteArray {
        require(actions.canRead(entry) && actions.downloadable(entry))
        val bytes = actions.download(entry)
        val generated = entry.deliveryReference()
        val expected = entry.picture?.size ?: entry.group?.file?.size ?: generated?.size
        require(generated?.media == true || bytes.size.toLong() == expected)
        require(actions.canRead(entry) && actions.downloadable(entry))
        return bytes
    }

    suspend fun open(
        entry: SafeLibraryArtifact,
        actions: LibraryActions,
    ): PhotoPixels = reads.withPermit { PhotoPixels.fromLibrary(authorizedBytes(entry, actions)) }

    suspend fun thumbnail(
        entry: SafeLibraryArtifact,
        actions: LibraryActions,
    ): Bitmap? =
        reads.withPermit {
            if (!actions.canRead(entry) || !actions.downloadable(entry)) return@withPermit null
            val edge = 360
            val key = "${entry.id}:$edge"
            val generated = entry.deliveryReference()
            // Reopen server results through the original message, even if this item was seen before.
            if (generated == null) previews.get(key)?.let { return@withPermit it }
            val bytes = authorizedBytes(entry, actions)
            val picture =
                withContext(Dispatchers.Default) {
                    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
                    val side = maxOf(options.outWidth, options.outHeight)
                    require(options.outWidth > 0 && options.outHeight > 0 && side <= 65_536)
                    options.inJustDecodeBounds = false
                    options.inSampleSize = 1
                    while (side / options.inSampleSize > edge) options.inSampleSize *= 2
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
                }
            if (picture == null || !actions.canRead(entry)) return@withPermit null
            if (generated == null) previews.put(key, picture)
            picture
        }
}

private data class PictureResult(
    val bitmap: Bitmap?,
)

@Composable
internal fun LibraryPicture(
    entry: SafeLibraryArtifact,
    cache: LibraryPhotos,
    actions: LibraryActions,
    modifier: Modifier,
    full: Boolean = false,
) {
    if (entry.deliveryReference()?.large == true) {
        Box(modifier, contentAlignment = Alignment.Center) {
            Text("大图暂不预览", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp)
        }
        return
    }
    val available = actions.downloadable(entry) && actions.canRead(entry)
    if (full) {
        if (available) {
            androidx.compose.runtime.key(entry, cache) {
                PhotoReader(
                    "library:${entry.id}",
                    entry.title,
                    modifier.testTag("library-photo-preview"),
                    MaterialTheme.colorScheme.onSurface,
                ) { cache.open(entry, actions) }
            }
        } else {
            Text("暂时无法预览原图，可回到原消息查看", modifier = modifier)
        }
        return
    }
    val picture by produceState<PictureResult?>(null, entry, cache, available) {
        value = null
        value =
            try {
                PictureResult(cache.thumbnail(entry, actions))
            } catch (stop: CancellationException) {
                throw stop
            } catch (_: Exception) {
                PictureResult(null)
            }
    }
    Box(modifier.background(MaterialTheme.colorScheme.surfaceContainerLow), contentAlignment = Alignment.Center) {
        val image = picture?.bitmap
        when {
            image != null && available && actions.canRead(entry) ->
                Image(
                    bitmap = image.asImageBitmap(),
                    contentDescription = null,
                    modifier = Modifier.fillMaxSize(),
                    contentScale = ContentScale.Crop,
                )
            picture == null -> AppIcon(AppIconName.Photo, size = 22.dp, tint = MaterialTheme.colorScheme.onSurfaceVariant)
            else ->
                Text(
                    text = "暂无预览",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontSize = 12.sp,
                )
        }
    }
}
