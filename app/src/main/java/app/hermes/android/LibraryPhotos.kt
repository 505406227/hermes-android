package app.hermes.android

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.hermes.android.designsystem.HermesShimmerBox
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

/** Small in-memory cache scoped to this account and this screen. No private file URLs or raw paths. */
internal class LibraryPhotos {
    private val reads = Semaphore(2)

    private class Preview(
        val source: SafeLibraryArtifact,
        val authorized: DeliveryPermission,
        val bitmap: Bitmap,
    )

    private val previews =
        object : LruCache<String, Preview>(12 * 1024 * 1024) {
            override fun sizeOf(
                key: String,
                value: Preview,
            ): Int = value.bitmap.allocationByteCount
        }

    fun retain(items: List<SafeLibraryArtifact>) {
        val visible = items.associateBy { it.id }
        for ((id, entry) in previews.snapshot()) {
            if (visible[id]?.copy(kept = false) != entry.source || !entry.authorized()) previews.remove(id)
        }
    }

    private suspend fun authorizedBytes(
        entry: SafeLibraryArtifact,
        actions: LibraryActions,
        granted: DeliveryPermission,
    ): ByteArray {
        require(granted() && actions.downloadable(entry))
        val bytes = actions.download(entry)
        val generated = entry.deliveryReference()
        val expected = entry.picture?.size ?: entry.group?.file?.size ?: generated?.size
        require(generated?.media == true || bytes.size.toLong() == expected)
        require(granted() && actions.downloadable(entry))
        return bytes
    }

    suspend fun open(
        entry: SafeLibraryArtifact,
        actions: LibraryActions,
    ): PhotoPixels {
        val granted = actions.captureItem(entry, transfer = true)
        return reads.withPermit {
            PhotoPixels.fromLibrary(authorizedBytes(entry, actions, granted)).also { check(granted()) }
        }
    }

    suspend fun thumbnail(
        entry: SafeLibraryArtifact,
        actions: LibraryActions,
        allowFetch: Boolean,
    ): Bitmap? {
        val visible = actions.captureItem(entry)
        val granted = actions.captureItem(entry, transfer = true)
        return reads.withPermit {
            if (!visible() || !actions.downloadable(entry)) return@withPermit null
            val edge = 360
            val source = entry.copy(kept = false)
            val generated = entry.deliveryReference()
            // Always re-open generated results using their authenticated original message.
            if (generated == null) {
                val cached = previews.get(entry.id)
                if (cached != null && cached.source == source && cached.authorized()) return@withPermit cached.bitmap
                previews.remove(entry.id)
            }
            if (!allowFetch) return@withPermit null
            val bytes = authorizedBytes(entry, actions, granted)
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
            if (picture == null || !granted()) return@withPermit null
            if (generated == null) previews.put(entry.id, Preview(source, visible, picture))
            picture
        }
    }
}

internal fun SafeLibraryArtifact.autoPreview(network: NetworkEnvironment?): Boolean {
    if (picture != null) return true
    val size = group?.file?.size ?: deliveryReference()?.size ?: return false
    // Generated images can have no known size. Do not download a whole album on a
    // metered connection or turn opening the library into a multi-megabyte fetch.
    return size in 1L..512L * 1024L &&
        (network == null || network.metered == false && network.accessIssue == null)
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
    network: NetworkEnvironment? = null,
) {
    if (entry.deliveryReference()?.large == true) {
        Box(modifier, contentAlignment = Alignment.Center) {
            Text("大图暂不预览", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp)
        }
        return
    }
    val granted = remember(entry, cache, actions.accessId) { actions.captureItem(entry) }
    val available = granted() && actions.downloadable(entry)
    if (full) {
        if (available) {
            androidx.compose.runtime.key(entry, cache) {
                PhotoReader(
                    phoneTextDigest(taskKey(actions.owner, entry.profile, entry.sessionId, entry.id, entry.messageId?.toString())),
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
    val autoPreview = entry.autoPreview(network)
    val picture by produceState<PictureResult?>(null, entry, cache, available, autoPreview) {
        value = null
        value =
            try {
                PictureResult(cache.thumbnail(entry, actions, autoPreview))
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
            picture == null -> HermesShimmerBox(modifier = Modifier.fillMaxSize(), shape = RoundedCornerShape(0.dp))
            else ->
                Text(
                    text = if (available && !autoPreview) "点按查看原图" else "暂无预览",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontSize = 12.sp,
                )
        }
    }
}
