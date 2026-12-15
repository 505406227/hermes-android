package app.hermes.android

import okhttp3.MediaType
import okhttp3.RequestBody
import okio.BufferedSink

/** Signals to OkHttp that repeating this request could consume a second code, ticket or operation. */
internal class OneShotRequestBody(
    private val bytes: ByteArray = byteArrayOf(),
    private val mediaType: MediaType? = null,
) : RequestBody() {
    override fun isOneShot() = true

    override fun contentType() = mediaType

    override fun contentLength() = bytes.size.toLong()

    override fun writeTo(sink: BufferedSink) {
        sink.write(bytes)
    }
}
