package app.hermes.android

import java.io.InputStream
import java.util.zip.ZipInputStream

/** The side-agent envelope is separate from normal chat uploads and from interjections. */
internal enum class SideFileKind(
    val label: String,
) {
    Photo("图片"),
    Audio("音频"),
    Video("视频"),
    Text("文本"),
    Office("Office 文档"),
}

internal val ComposerAttachment.sideExtension get() = name.substringAfterLast('.', "").lowercase()

// gateway/session_images.py _MEDIA_MIMES. A mismatched container or stream is refused,
// including an audio-only upload renamed as a video. No MIME is guessed from a URL.
internal fun sideClipMime(
    ext: String,
    declared: String? = null,
): String? =
    when (ext) {
        "mp3" -> "audio/mpeg"
        "wav" -> "audio/wav"
        "m4a" -> "audio/mp4"
        "aac" -> "audio/aac"
        "ogg", "oga" -> "audio/ogg"
        "opus" -> "audio/opus"
        "flac" -> "audio/flac"
        "weba" -> "audio/webm"
        "aiff", "aif" -> "audio/aiff"
        "amr" -> "audio/amr"
        "mp4" -> if (declared == "audio/mp4") "audio/mp4" else "video/mp4"
        "m4v" -> "video/mp4"
        "mov" -> "video/quicktime"
        "mkv" -> "video/x-matroska"
        "avi" -> "video/x-msvideo"
        "mpeg", "mpg" -> "video/mpeg"
        "3gp" -> "video/3gpp"
        "wmv" -> "video/x-ms-wmv"
        "flv" -> "video/x-flv"
        "webm" -> if (declared == "audio/webm") "audio/webm" else "video/webm"
        else -> null
    }

private fun ComposerAttachment.acceptsClip(canonical: String) =
    mime == canonical ||
        when (sideExtension) {
            "wav" -> mime in setOf("audio/x-wav", "audio/vnd.wave")
            "mp3" -> mime == "audio/mp3"
            "m4a" -> mime in setOf("audio/m4a", "audio/x-m4a")
            "m4v" -> mime == "video/x-m4v"
            "ogg", "oga" -> mime == "application/ogg"
            "opus" -> mime == "audio/ogg"
            "flac" -> mime == "audio/x-flac"
            "aiff", "aif" -> mime == "audio/x-aiff"
            "avi" -> mime == "video/avi"
            else -> false
        }

internal fun ComposerAttachment.sideKind(): SideFileKind? {
    if (size !in 1L..MAX_COMPOSER_ATTACHMENT_BYTES.toLong() ||
        !composerBlobId.matches(id) ||
        name.isBlank() ||
        name.any { it.isISOControl() || it in "/\\:" }
    ) {
        return null
    }
    if (isImage) return SideFileKind.Photo
    val ext = sideExtension
    sideClipMime(ext, mime)?.let { canonical ->
        if (!acceptsClip(canonical)) return null
        return if (canonical.startsWith("audio/")) SideFileKind.Audio else SideFileKind.Video
    }
    if (OfficeFormat.entries.any {
            it.ext == ext &&
                (mime == it.mime || mime == "application/octet-stream")
        }
    ) {
        return SideFileKind.Office
    }
    return if (ext in setOf("txt", "md", "csv", "log", "json", "tsv") &&
        (mime.startsWith("text/") || mime in setOf("application/json", "application/octet-stream"))
    ) {
        SideFileKind.Text
    } else {
        null
    }
}

internal fun SideDestination.unavailableFor(file: ComposerAttachment): String? =
    when (file.sideKind()) {
        SideFileKind.Photo, SideFileKind.Text -> null
        SideFileKind.Audio, SideFileKind.Video ->
            if (this ==
                SideDestination.Review
            ) {
                "审阅只能收到音视频路径，此处不上传"
            } else {
                null
            }
        SideFileKind.Office ->
            if (this ==
                SideDestination.Background
            ) {
                null
            } else {
                "Office 需要后台任务的读取工具"
            }
        null -> "文件类型或大小不支持"
    }

internal fun ComposerAttachment.requireSideContent(bytes: ByteArray) {
    val valid =
        bytes.size.toLong() == size &&
            when (sideKind()) {
                SideFileKind.Audio, SideFileKind.Video -> bytes.matchesClipHeader(sideExtension)
                SideFileKind.Text ->
                    runCatching {
                        val text = bytes.decodeToString(throwOnInvalidSequence = true)
                        text.isNotBlank() && text.none { it.isISOControl() && it !in "\r\n\t" }
                    }.getOrDefault(false)
                SideFileKind.Office -> bytes.matchesOffice(sideExtension)
                SideFileKind.Photo -> imageMime(bytes) == mime
                null -> false
            }
    if (!valid) throw NativeAttachmentInvalid("「$name」的内容与类型不符、为空或无法核验，附件保留在输入框")
}

private fun ByteArray.matchesClipHeader(ext: String): Boolean {
    fun at(
        offset: Int,
        value: String,
    ) = size >= offset + value.length &&
        value.indices.all { this[it + offset].toInt() and 255 == value[it].code }
    if (size < 12) return false
    return when (ext) {
        "wav" -> at(0, "RIFF") && at(8, "WAVE")
        "avi" -> at(0, "RIFF") && at(8, "AVI ")
        "mp3" -> at(0, "ID3") || this[0] == (-1).toByte() && this[1].toInt() and 0xe6 == 0xe2
        "aac" -> at(0, "ADIF") || this[0] == (-1).toByte() && this[1].toInt() and 0xf6 == 0xf0
        "mp4", "mov", "3gp", "m4v", "m4a" -> at(4, "ftyp")
        "flac" -> at(0, "fLaC")
        "ogg", "oga", "opus" -> at(0, "OggS")
        "amr" -> at(0, "#!AMR\n") || at(0, "#!AMR-WB\n")
        "aiff", "aif" -> at(0, "FORM") && (at(8, "AIFF") || at(8, "AIFC"))
        "mkv", "webm", "weba" -> at(0, "\u001a\u0045\u00df\u00a3")
        "mpg", "mpeg" -> at(0, "\u0000\u0000\u0001\u00ba") || at(0, "\u0000\u0000\u0001\u00b3")
        "wmv" -> at(0, "\u0030\u0026\u00b2\u0075\u008e\u0066\u00cf\u0011")
        "flv" -> at(0, "FLV")
        else -> false
    }
}

// Inspect container membership only. Limit both entry count and decompression work,
// never extract a server-supplied archive path to the phone filesystem.
internal fun ByteArray.matchesOffice(ext: String): Boolean = inputStream().matchesOffice(ext, 24 * 1024 * 1024) {}

internal fun InputStream.matchesOffice(
    ext: String,
    limit: Int,
    verify: () -> Unit,
): Boolean {
    val required =
        when (ext) {
            "docx" -> "word/document.xml"
            "xlsx" -> "xl/workbook.xml"
            "pptx" -> "ppt/presentation.xml"
            else -> return false
        }
    return try {
        ZipInputStream(this).use { archive ->
            var remaining = limit
            val chunk = ByteArray(8192)
            var manifest = false
            var document = false
            val seen = mutableSetOf<String>()
            repeat(2049) {
                verify()
                val name = archive.nextEntry?.name ?: return manifest && document
                if (it == 2048 ||
                    name.length > 1024 ||
                    !seen.add(name) ||
                    name.endsWith("vbaProject.bin", ignoreCase = true)
                ) {
                    return false
                }
                var content = 0
                while (true) {
                    verify()
                    val count = archive.read(chunk)
                    if (count <= 0) break
                    remaining -= count
                    content += count
                    if (remaining < 0) return false
                }
                if (content > 0 && name == "[Content_Types].xml") manifest = true
                if (content > 0 && name == required) document = true
            }
            false
        }
    } catch (_: Exception) {
        verify()
        false
    }
}
