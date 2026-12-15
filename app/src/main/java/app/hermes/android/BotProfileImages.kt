package app.hermes.android

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.Base64

internal const val BOT_AVATAR_MAX_BYTES = 2_000_000

internal fun decodeBotAvatar(result: JSONObject): ByteArray {
    val mime = result.opt("mime")
    val size = result.optInt("size", -1)
    val data = result.opt("data") as? String
    if (mime !in setOf("image/png", "image/jpeg", "image/webp") || size !in 1..BOT_AVATAR_MAX_BYTES || data == null) {
        throw BotProfileProblem("头像格式或大小无效")
    }
    val prefix = "data:$mime;base64,"
    if (!data.startsWith(prefix) || data.length - prefix.length != (size + 2) / 3 * 4) throw BotProfileProblem("头像数据不完整")
    val image =
        try {
            Base64.getDecoder().decode(data.substring(prefix.length))
        } catch (_: IllegalArgumentException) {
            throw BotProfileProblem("头像数据无效")
        }
    if (image.size != size) throw BotProfileProblem("头像数据不完整")
    return image
}

internal suspend fun pickedBotAvatar(
    context: Context,
    uri: Uri,
): ByteArray =
    withContext(Dispatchers.IO) {
        val preview = loadComposerPreview(context, uri, AVATAR_SIZE) ?: throw BotProfileProblem("无法打开所选图片")
        try {
            avatarPng(preview)
        } finally {
            preview.recycle()
        }
    }

internal fun avatarPng(bitmap: Bitmap): ByteArray =
    ByteArrayOutputStream().use { output ->
        if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)) throw BotProfileProblem("无法转换头像")
        if (output.size() > BOT_AVATAR_MAX_BYTES) throw BotProfileProblem("静态头像最大为 2 MB")
        output.toByteArray()
    }

internal fun botAvatarPreview(data: ByteArray): Bitmap {
    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(data, 0, data.size, options)
    if (options.outWidth < 1 || options.outHeight < 1) throw BotProfileProblem("头像无法显示")
    options.inJustDecodeBounds = false
    options.inSampleSize = 1
    while (maxOf(options.outWidth, options.outHeight) / options.inSampleSize > 192) options.inSampleSize *= 2
    return BitmapFactory.decodeByteArray(data, 0, data.size, options) ?: throw BotProfileProblem("头像无法显示")
}
