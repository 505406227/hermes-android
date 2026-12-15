package app.hermes.android

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.util.Base64
import java.util.UUID
import java.util.concurrent.TimeUnit

internal const val MAX_VOICE_TRANSCRIBE_BYTES: Long = 8L * 1024L * 1024L
internal const val MAX_VOICE_TRANSCRIPT_CHARS: Int = 16_000
internal const val MAX_VOICE_SPEAK_TEXT_CHARS: Int = 2_000
internal const val MAX_VOICE_SPEAK_DECODED_BYTES: Int = 10 * 1024 * 1024
internal const val VOICE_TRANSCRIBE_MIME: String = "audio/mp4"

private const val MAX_TRANSCRIBE_RESPONSE_BYTES: Long = 1024L * 1024L
private const val MAX_SPEAK_RESPONSE_BYTES: Long = 16L * 1024L * 1024L
private const val VOICE_TEMP_PREFIX_STT = "stt-"
private const val VOICE_TEMP_PREFIX_TTS = "tts-"

private val allowedSpeakSubtypes = setOf("mpeg", "mp3", "wav", "ogg", "mp4", "aac", "webm")
private val speakDataAudioRegex =
    Regex("""^data:audio/(mpeg|mp3|wav|ogg|mp4|aac|webm);base64,([A-Za-z0-9+/=\r\n]+)$""", RegexOption.IGNORE_CASE)
private val voiceSkippedResponseKeys = setOf("file_path", "path", "stored_path", "voice_config", "config", "api_key", "lease")

internal sealed interface VoiceSpeakResult {
    data class AudioReady(
        val file: File,
        val mimeType: String,
        val sizeBytes: Int,
    ) : VoiceSpeakResult

    data class Unavailable(
        val reason: String,
    ) : VoiceSpeakResult

    data class Failed(
        val reason: String,
    ) : VoiceSpeakResult
}

/**
 * Usage-only server voice client:
 * - Allowed endpoints ONLY: `POST /api/audio/transcribe?profile=P` and `POST /api/audio/speak?profile=P`.
 * - NEVER calls `voice-config`, `elevenlabs/voices`, `tts-lease`, `stt-lease`, or `voice-live`.
 * - Never echoes or relies on server `file_path`; cleans up local temporary audio files deterministically.
 */
internal class VoiceAudioClient(
    origin: HttpUrl,
    client: OkHttpClient,
    private val currentProfile: () -> String? = { null },
) {
    init {
        require(origin.isHttps && origin.encodedPath == "/" && origin.query == null && origin.fragment == null)
        require(origin.username.isEmpty() && origin.password.isEmpty())
    }

    private val transcribeEndpoint = requireNotNull(origin.resolve("/api/audio/transcribe"))
    private val speakEndpoint = requireNotNull(origin.resolve("/api/audio/speak"))
    private val http =
        client
            .newBuilder()
            .cache(null)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .callTimeout(60, TimeUnit.SECONDS)
            .build()

    private fun validateProfile(profile: String): String? =
        when {
            !nativeProfileName.matches(profile) -> "无效的 Bot 名称"
            profile == "all" -> "不支持对全部 Bot 调用语音接口"
            profile == "current" && currentProfile() != profile -> "Dashboard 将 current 解释为当前 Bot，无法单独定位同名 Bot"
            else -> null
        }

    suspend fun transcribeAudioFile(
        profile: String,
        audioFile: File,
        mimeType: String = VOICE_TRANSCRIBE_MIME,
        keepTempOnFailure: Boolean = false,
        beforeSend: () -> Unit = {},
    ): VoiceTranscribeResult {
        var succeeded = false
        var allowKeepOnFailure = keepTempOnFailure
        try {
            validateProfile(profile)?.let { reason ->
                allowKeepOnFailure = false
                return VoiceTranscribeResult.Failed(reason, keepTempForRetry = false)
            }
            if (mimeType != VOICE_TRANSCRIBE_MIME) {
                allowKeepOnFailure = false
                return VoiceTranscribeResult.Failed("仅支持 audio/mp4 录音格式", keepTempForRetry = false)
            }
            val fileLength = withContext(Dispatchers.IO) { if (audioFile.exists() && audioFile.isFile) audioFile.length() else -1L }
            if (fileLength <= 0L) {
                allowKeepOnFailure = false
                return VoiceTranscribeResult.Failed("录音文件为空，请重新录音", keepTempForRetry = false)
            }
            if (fileLength > MAX_VOICE_TRANSCRIBE_BYTES) {
                allowKeepOnFailure = false
                return VoiceTranscribeResult.Failed("录音超过 8 MiB 上限，请缩短录音时长", keepTempForRetry = false)
            }
            val dataUrl =
                withContext(Dispatchers.IO) {
                    val bytes = audioFile.readBytes()
                    if (bytes.isEmpty() || bytes.size.toLong() > MAX_VOICE_TRANSCRIBE_BYTES) {
                        null
                    } else {
                        "data:$VOICE_TRANSCRIBE_MIME;base64," + Base64.getEncoder().encodeToString(bytes)
                    }
                }
            if (dataUrl == null) {
                allowKeepOnFailure = false
                return VoiceTranscribeResult.Failed("录音文件大小无效，请重新录音", keepTempForRetry = false)
            }
            val url = transcribeEndpoint.newBuilder().addQueryParameter("profile", profile).build()
            val body =
                JSONObject()
                    .put("data_url", dataUrl)
                    .put("mime_type", VOICE_TRANSCRIBE_MIME)
            val reply = executePostJson(url, body, MAX_TRANSCRIBE_RESPONSE_BYTES, beforeSend)
            val rawTranscript = reply.opt("transcript") as? String
            if (rawTranscript == null) {
                return VoiceTranscribeResult.Failed("服务端返回了无效的转写格式", keepTempForRetry = allowKeepOnFailure)
            }
            val bounded = boundedTranscript(rawTranscript)
            succeeded = true
            return VoiceTranscribeResult.Transcript(bounded)
        } catch (cancelled: CancellationException) {
            allowKeepOnFailure = false
            throw cancelled
        } catch (error: ApiException) {
            if (error.httpCode == 401 || error.httpCode == 403) {
                allowKeepOnFailure = false
                throw error
            }
            val unsupported = error.httpCode in setOf(404, 405, 501)
            if (unsupported || error.httpCode in setOf(400, 413)) allowKeepOnFailure = false
            val friendly =
                when {
                    unsupported -> "服务端暂不支持语音转写，可使用系统听写"
                    error.httpCode == 413 -> "录音超过服务端允许大小"
                    error.httpCode == 400 -> "录音无法转写"
                    else -> "转写暂时不可用"
                }
            return VoiceTranscribeResult.Failed(friendly, keepTempForRetry = allowKeepOnFailure, unsupported = unsupported)
        } catch (_: Exception) {
            return VoiceTranscribeResult.Failed("语音转写失败，请稍后重试", keepTempForRetry = allowKeepOnFailure)
        } finally {
            if (succeeded || !allowKeepOnFailure) {
                deleteTempAudioFile(audioFile)
            }
        }
    }

    suspend fun synthesizeSpeech(
        profile: String,
        text: String,
        tempDir: File,
        beforeSend: () -> Unit = {},
    ): VoiceSpeakResult {
        validateProfile(profile)?.let { return VoiceSpeakResult.Failed(it) }
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return VoiceSpeakResult.Failed("朗读文本不能为空")
        if (trimmed.codePointCount(0, trimmed.length) > MAX_VOICE_SPEAK_TEXT_CHARS) {
            return VoiceSpeakResult.Failed("单段朗读文本不能超过 $MAX_VOICE_SPEAK_TEXT_CHARS 字")
        }
        val url = speakEndpoint.newBuilder().addQueryParameter("profile", profile).build()
        val body = JSONObject().put("text", trimmed)
        val reply =
            try {
                executePostJson(url, body, MAX_SPEAK_RESPONSE_BYTES, beforeSend)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: ApiException) {
                if (error.httpCode == 401 || error.httpCode == 403) throw error
                return when (error.httpCode) {
                    404, 405, 501 -> VoiceSpeakResult.Unavailable("服务端暂不支持语音合成，可切回本机离线朗读")
                    else -> VoiceSpeakResult.Failed("服务端朗读暂时不可用")
                }
            } catch (_: Exception) {
                return VoiceSpeakResult.Failed("服务端朗读失败，可切回本机离线朗读")
            }
        val rawDataUrl =
            (reply.opt("data_url") as? String)?.trim()?.takeIf { it.isNotEmpty() }
                ?: (reply.opt("audio_url") as? String)?.trim()?.takeIf { it.isNotEmpty() }
                ?: (reply.opt("audio") as? String)?.trim()?.takeIf { it.isNotEmpty() }
                ?: return VoiceSpeakResult.Failed("服务端未返回合法音频数据")
        val match = speakDataAudioRegex.matchEntire(rawDataUrl) ?: return VoiceSpeakResult.Failed("服务端返回了不支持的音频格式")
        val subtype = match.groupValues[1].lowercase()
        if (subtype !in allowedSpeakSubtypes) return VoiceSpeakResult.Failed("服务端返回了不支持的音频格式")
        val compactBase64 = match.groupValues[2].filterNot { it == '\r' || it == '\n' }
        val maxBase64Chars = ((MAX_VOICE_SPEAK_DECODED_BYTES + 2) / 3) * 4
        if (compactBase64.isEmpty() || compactBase64.length > maxBase64Chars) {
            return VoiceSpeakResult.Failed("合成音频超过 10 MiB 上限")
        }
        val decoded =
            try {
                Base64.getDecoder().decode(compactBase64)
            } catch (_: IllegalArgumentException) {
                return VoiceSpeakResult.Failed("合成音频解码失败")
            }
        if (decoded.isEmpty() || decoded.size > MAX_VOICE_SPEAK_DECODED_BYTES) {
            return VoiceSpeakResult.Failed("合成音频大小超出限制")
        }
        val extension =
            when (subtype) {
                "mpeg", "mp3" -> "mp3"
                "mp4" -> "m4a"
                else -> subtype
            }
        var targetFile: File? = null
        return try {
            val written =
                withContext(Dispatchers.IO) {
                    if (!tempDir.exists()) tempDir.mkdirs()
                    val file = File(tempDir, "$VOICE_TEMP_PREFIX_TTS${UUID.randomUUID()}.$extension")
                    targetFile = file
                    TemporaryUse.reserve(file)
                    file.writeBytes(decoded)
                    file
                }
            VoiceSpeakResult.AudioReady(
                file = written,
                mimeType = "audio/$subtype",
                sizeBytes = decoded.size,
            )
        } catch (cancelled: CancellationException) {
            deleteTempAudioFile(targetFile)
            throw cancelled
        } catch (_: Exception) {
            deleteTempAudioFile(targetFile)
            VoiceSpeakResult.Failed("无法保存临时语音文件")
        }
    }

    private suspend fun executePostJson(
        url: HttpUrl,
        body: JSONObject,
        maxResponseBytes: Long,
        beforeSend: () -> Unit,
    ): JSONObject {
        val requestBody = OneShotRequestBody(body.toString().encodeToByteArray(), "application/json".toMediaType())
        val request =
            Request
                .Builder()
                .url(url)
                .header("Accept", "application/json")
                .header("Cache-Control", "no-store")
                .post(requestBody)
                .tag(NativeWriteGuard::class.java, NativeWriteGuard(beforeSend))
                .build()
        beforeSend()
        return suspendCancellableCoroutine { continuation ->
            val call = http.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(
                object : Callback {
                    override fun onFailure(
                        call: Call,
                        e: IOException,
                    ) {
                        if (e is NativeWriteGuardAbortedException) {
                            continuation.resumeWith(Result.failure(e.originalCause))
                            return
                        }
                        continuation.resumeWith(Result.failure(ApiException("网络或语音服务暂不可用", retryable = true)))
                    }

                    override fun onResponse(
                        call: Call,
                        response: Response,
                    ) {
                        val result =
                            runCatching {
                                response.use {
                                    if (!it.isSuccessful) {
                                        throw ApiException(
                                            httpMessage(it.code),
                                            httpCode = it.code,
                                            retryable = it.code == 429 || (it.code in 500..599 && it.code != 501),
                                        )
                                    }
                                    val source = it.body.source()
                                    if (it.body.contentLength() > maxResponseBytes || source.request(maxResponseBytes + 1)) {
                                        throw ApiException("语音服务返回数据超出上限", 503, retryable = true)
                                    }
                                    val raw =
                                        Charsets.UTF_8
                                            .newDecoder()
                                            .decode(ByteBuffer.wrap(source.readByteArray()))
                                            .toString()
                                    StrictJsonReader(raw, skipKeys = voiceSkippedResponseKeys).read() as? JSONObject
                                        ?: throw ApiException("语音服务返回格式无效", 502)
                                }
                            }.recoverCatching { error ->
                                when (error) {
                                    is ApiException -> throw error
                                    is JSONException,
                                    is IllegalArgumentException,
                                    is CharacterCodingException,
                                    -> throw ApiException("语音服务返回格式无效", 502)
                                    is IOException -> throw ApiException("读取语音响应失败", 503, retryable = true)
                                    else -> throw error
                                }
                            }
                        continuation.resumeWith(result)
                    }
                },
            )
        }
    }

    companion object {
        fun deleteTempAudioFile(file: File?) {
            if (file != null && !file.isDirectory) TemporaryUse.discard(file)
        }

        fun purgeVoiceTempDirectory(dir: File?) {
            if (dir == null || !dir.exists() || !dir.isDirectory) return
            runCatching {
                dir.listFiles()?.forEach { entry ->
                    if (entry.isFile && (entry.name.startsWith(VOICE_TEMP_PREFIX_STT) || entry.name.startsWith(VOICE_TEMP_PREFIX_TTS))) {
                        TemporaryUse.discard(entry)
                    }
                }
            }
        }
    }
}

internal fun boundedTranscript(text: String): String {
    val value = text.trim()
    if (value.length <= MAX_VOICE_TRANSCRIPT_CHARS ||
        value.codePointCount(0, value.length) <= MAX_VOICE_TRANSCRIPT_CHARS
    ) {
        return value
    }
    return value.substring(0, value.offsetByCodePoints(0, MAX_VOICE_TRANSCRIPT_CHARS))
}
