package app.hermes.android

import android.content.Context
import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.graphics.drawable.AnimatedImageDrawable
import android.graphics.drawable.Drawable
import android.net.Uri
import android.os.Build
import android.util.LruCache
import androidx.annotation.RequiresApi
import androidx.core.graphics.drawable.toDrawable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.InputStream
import java.util.UUID

private const val MAX_CLIP_BYTES = 24 * 1024 * 1024
internal const val AVATAR_SIZE = 384
internal const val MAX_CLIP_SIDE = 2048
private const val CHOOSE_MOTION = "请选择一张 GIF、动态 WebP，或多张图片轮播"

/** Only thumbnails are shared, never an animation clock or a drawable callback. */
internal class AvatarThumbnails(
    private val directory: File,
) {
    private val images =
        object : LruCache<String, Bitmap>(6 * 1024 * 1024) {
            override fun sizeOf(
                key: String,
                value: Bitmap,
            ) = value.allocationByteCount
        }

    fun forget(name: String) {
        images.remove(name)
    }

    fun cached(name: String): Bitmap? = images.get(name)

    suspend fun read(name: String): Bitmap? =
        cached(name) ?: withContext(Dispatchers.IO) {
            val file = File(directory, name)
            if (!file.isFile || file.length() !in 1L..BOT_AVATAR_MAX_BYTES.toLong()) return@withContext null
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, bounds)
            if (maxOf(bounds.outWidth, bounds.outHeight) !in 1..AVATAR_SIZE) return@withContext null
            BitmapFactory.decodeFile(file.absolutePath)?.also { images.put(name, it) }
        }
}

internal suspend fun AvatarImport.select(
    context: Context,
    current: AvatarSettings,
    uris: List<Uri>,
    dynamic: Boolean,
): AvatarSettings =
    withContext(Dispatchers.IO) {
        if (uris.size !in 1..MAX_AVATAR_SLIDES || !dynamic && uris.size != 1) throw BotProfileProblem("最多选择 $MAX_AVATAR_SLIDES 张图片")
        if (uris.any { it.scheme != "content" }) throw BotProfileProblem("请使用系统图库选择图片")
        if (dynamic && uris.size == 1) {
            val clip = copyAnimation(context, uris.single())
            current.copy(motion = listOf(clip))
        } else {
            val names =
                uris.map { uri ->
                    currentCoroutineContext().ensureActive()
                    val data = pickedBotAvatar(context, uri)
                    create("png").apply { writeBytes(data) }.name
                }
            if (dynamic) current.copy(motion = names) else current.copy(still = names.single())
        }
    }

private suspend fun AvatarImport.copyAnimation(
    context: Context,
    uri: Uri,
): String {
    val id = UUID.randomUUID()
    val content = context.contentResolver.openInputStream(uri) ?: throw BotProfileProblem("无法打开所选图片")
    val clip =
        content.buffered().use { source ->
            source.mark(12)
            val type = clipExtension(source)
            source.reset()
            val file = create(type, id)
            file.outputStream().buffered().use { output ->
                val buffer = ByteArray(32 * 1024)
                var size = 0
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val count = source.read(buffer)
                    if (count < 0) break
                    size += count
                    if (size > MAX_CLIP_BYTES) throw BotProfileProblem("动图不能超过 24 MB")
                    output.write(buffer, 0, count)
                }
            }
            file
        }
    val preview =
        if (Build.VERSION.SDK_INT >= 28) {
            if (openClip(clip) == null) throw BotProfileProblem(CHOOSE_MOTION)
            pickedBotAvatar(context, Uri.fromFile(clip))
        } else {
            legacyClipCover(clip)
        }
    create("png", id).writeBytes(preview)
    return clip.name
}

private fun clipExtension(input: InputStream): String {
    val magic = ByteArray(12)
    for (i in magic.indices) {
        val byte = input.read()
        if (byte < 0) throw BotProfileProblem(CHOOSE_MOTION)
        magic[i] = byte.toByte()
    }
    return when {
        magic.decodeToString(0, 6) in setOf("GIF87a", "GIF89a") -> "gif"
        magic.decodeToString(0, 4) == "RIFF" && magic.decodeToString(8, 12) == "WEBP" -> "webp"
        else -> throw BotProfileProblem(CHOOSE_MOTION)
    }
}

@RequiresApi(28)
private fun openClip(file: File): AnimatedImageDrawable? {
    val drawable =
        ImageDecoder.decodeDrawable(ImageDecoder.createSource(file)) { decoder, info, _ ->
            if (!info.isAnimated || info.mimeType !in setOf("image/gif", "image/webp")) throw BotProfileProblem(CHOOSE_MOTION)
            val width = info.size.width
            val height = info.size.height
            val side = maxOf(width, height)
            if (side !in 1..MAX_CLIP_SIDE) throw BotProfileProblem("动图长边不能超过 $MAX_CLIP_SIDE 像素")
            if (side > AVATAR_SIZE) {
                decoder.setTargetSize(maxOf(1, width * AVATAR_SIZE / side), maxOf(1, height * AVATAR_SIZE / side))
            }
        }
    return (drawable as? AnimatedImageDrawable)?.apply { repeatCount = AnimatedImageDrawable.REPEAT_INFINITE }
}

internal suspend fun playAvatarClip(
    file: File,
    resources: Resources,
    display: (Drawable) -> Unit,
) {
    if (Build.VERSION.SDK_INT >= 28) {
        val image = withContext(Dispatchers.IO) { openClip(file) } ?: return
        display(image)
        awaitCancellation()
    } else {
        playLegacyClip(file) { display(it.toDrawable(resources)) }
    }
}
