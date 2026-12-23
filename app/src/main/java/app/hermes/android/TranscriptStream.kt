package app.hermes.android

import android.media.MediaDataSource
import okhttp3.Call
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.Closeable
import java.io.IOException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

private val mediaSalt = ByteArray(32).also(SecureRandom()::nextBytes)

/** Ephemeral UI identity. Query strings and signed URLs must never become playback or service keys. */
internal fun mediaReference(value: String): String {
    val digest = MessageDigest.getInstance("SHA-256")
    digest.update(mediaSalt)
    return Base64.getUrlEncoder().withoutPadding().encodeToString(digest.digest(value.encodeToByteArray()))
}

/** Parse candidates only. No DNS, preview, playback, cookie or server call until the user presses play. */
internal fun transcriptMedia(markdown: String): List<TranscriptMediaItem> =
    RichEmbedUrlClassifier
        .extractFromMarkdown(markdown, maxItems = 8, knownProvidersOnly = false)
        .mapNotNull { descriptor ->
            if (descriptor.provider != RichEmbedProvider.GENERIC_WEB) return@mapNotNull null
            val url = RichEmbedUrlClassifier.isSafePublicHttpsUrl(descriptor.canonicalUrl) ?: return@mapNotNull null
            val mime =
                when (
                    url.pathSegments
                        .lastOrNull()
                        ?.substringAfterLast('.')
                        ?.lowercase()
                ) {
                    "mp3" -> "audio/mpeg"
                    "m4a" -> "audio/mp4"
                    "wav" -> "audio/wav"
                    "mp4" -> "video/mp4"
                    "webm" -> "video/webm"
                    else -> return@mapNotNull null
                }
            TranscriptMediaItem(
                id = mediaReference(descriptor.canonicalUrl),
                kind = if (mime.startsWith("audio/")) TranscriptMediaKind.AUDIO else TranscriptMediaKind.VIDEO,
                title = url.host,
                sourceUri = descriptor.canonicalUrl,
                mimeType = mime,
                isRemote = true,
            )
        }

/**
 * Reads the exact authorized media resource through the same public-address DNS gate as previews.
 * Never hands its URL to a platform HTTP stack, follows redirects, caches bytes or repeats a failed
 * attempt. Non-contiguous decoder reads use explicit HTTP ranges and check the returned offset.
 */
internal class TranscriptStream(
    private val url: HttpUrl,
    private val http: OkHttpClient,
    private val owner: ServiceAvailability,
    private val target: ServiceTarget,
    private val allowed: () -> Boolean,
) : Closeable {
    private val closed = AtomicBoolean()
    private val call = AtomicReference<Call?>()
    private val epoch = owner.epochFor(target)
    private val response = AtomicReference<Response?>()
    private var endExclusive = -1L
    private var cursor = 0L
    private var validator: String? = null

    @Volatile var length = -1L
        private set

    @Volatile var issue: ServiceIssue? = null
        private set

    fun routeChanged(): Boolean = owner.epochFor(target) != epoch

    private fun current() = !closed.get() && owner.isCurrent(target) && owner.epochFor(target) == epoch && allowed()

    private fun requireCurrent() {
        if (!current()) throw IOException("播放已停止")
    }

    private fun open(position: Long) {
        requireCurrent()
        response.getAndSet(null)?.close()
        endExclusive = -1L
        val request =
            Request
                .Builder()
                .url(url)
                .header("Accept-Encoding", "identity")
                .header("Range", "bytes=$position-")
                .apply { validator?.let { header("If-Range", it) } }
                .build()
        val next = http.newCall(request)
        call.set(next)
        if (!current()) {
            next.cancel()
            throw IOException("播放已停止")
        }
        val reply = next.execute()
        response.set(reply)
        requireCurrent()
        val size =
            when (reply.code) {
                200 -> {
                    if (position != 0L) throw IOException("服务器不支持跳转播放")
                    reply.body.contentLength()
                }
                206 -> {
                    val fields = range.matchEntire(reply.header("Content-Range").orEmpty())?.groupValues
                    val start = fields?.get(1)?.toLongOrNull()
                    val end = fields?.get(2)?.toLongOrNull()
                    val total = fields?.get(3)?.toLongOrNull()
                    if (start != position ||
                        end == null ||
                        total == null ||
                        end < position ||
                        end >= total ||
                        reply.body.contentLength().let { it >= 0L && it != end - position + 1L }
                    ) {
                        throw IOException("媒体范围无效")
                    }
                    endExclusive = end + 1
                    total
                }
                else -> {
                    issue = httpIssue(reply.code)
                    throw IOException("服务器未提供媒体")
                }
            }
        val content = reply.body.contentType()
        if (content != null &&
            content.type !in setOf("audio", "video") &&
            !(content.type == "application" && content.subtype == "octet-stream")
        ) {
            throw IOException("无法识别媒体格式")
        }
        val tag = reply.header("ETag")?.takeIf { it.startsWith("\"") && it.length <= 256 }
        if ((length >= 0L && length != size) || (validator != null && validator != tag)) {
            throw IOException("媒体内容已变化")
        }
        length = size
        validator = tag
        cursor = position
    }

    @Synchronized
    fun prepare() {
        try {
            open(0)
        } catch (error: Exception) {
            fail(error)
        }
    }

    private fun fail(error: Exception): Nothing {
        if (issue == null && current()) issue = transportIssue(error, response.get() != null) ?: ServiceIssue.INVALID_RESPONSE
        close()
        runCatching { response.getAndSet(null)?.close() }
        throw IOException("无法读取媒体")
    }

    @Synchronized
    fun readAt(
        position: Long,
        data: ByteArray,
        offset: Int,
        size: Int,
    ): Int {
        require(position >= 0L && size >= 0 && offset >= 0 && offset <= data.size - size)
        requireCurrent()
        if (size == 0) return 0
        if (length >= 0L && position >= length) return -1
        try {
            if (response.get() == null || position != cursor || position == endExclusive) open(position)
            val count = checkNotNull(response.get()).body.source().read(data, offset, size)
            requireCurrent()
            if (count < 0 && length >= 0L && cursor < length) throw java.io.EOFException()
            if (count > 0) cursor += count
            return count
        } catch (error: Exception) {
            fail(error)
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        call.getAndSet(null)?.cancel()
        runCatching { response.getAndSet(null)?.close() }
    }

    companion object {
        private val range = Regex("bytes ([0-9]+)-([0-9]+)/([0-9]+)")
    }
}

internal class TranscriptDataSource(
    private val stream: TranscriptStream,
) : MediaDataSource() {
    override fun getSize(): Long = stream.length

    override fun readAt(
        position: Long,
        buffer: ByteArray,
        offset: Int,
        size: Int,
    ) = stream.readAt(position, buffer, offset, size)

    override fun close() = stream.close()
}
