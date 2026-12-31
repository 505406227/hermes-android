package app.hermes.android

import org.json.JSONObject

private val generatedTypes =
    mapOf(
        "png" to "image/png",
        "jpg" to "image/jpeg",
        "jpeg" to "image/jpeg",
        "gif" to "image/gif",
        "webp" to "image/webp",
        "md" to "text/markdown",
        "markdown" to "text/markdown",
        "txt" to "text/plain",
        "csv" to "text/csv",
        "tsv" to "text/tab-separated-values",
        "pdf" to "application/pdf",
        "docx" to "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
        "xlsx" to "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
        "pptx" to "application/vnd.openxmlformats-officedocument.presentationml.presentation",
    )

internal fun generatedMime(name: String): String? = generatedTypes[name.substringAfterLast('.', "").lowercase()]

private val drivePath = Regex("[A-Za-z]:\\\\.*")
private val hiddenDirection = Regex("[\u061c\u200e\u200f\u202a-\u202e\u2066-\u2069]")
private val forbiddenSegments =
    setOf("etc", "proc", "sys", "private", "windows", "credentials", "secrets")

/** Only native tool receipts may supply a path. Do not resolve, expand or URL-decode model text. */
internal fun deliverySegments(path: String): List<String>? {
    if (path.length !in 2..2048 || hiddenDirection.containsMatchIn(path)) return null
    val parts =
        when {
            path.startsWith('/') && '\\' !in path -> path.drop(1).split('/')
            drivePath.matches(path) && '/' !in path -> path.split('\\').drop(1)
            else -> return null
        }
    // A Windows development workspace such as C:\Dev is unrelated to the Unix device tree.
    if (path.startsWith('/') && parts.firstOrNull().equals("dev", ignoreCase = true)) return null
    if (parts.any { part ->
            part.isBlank() ||
                part != part.trim() ||
                part.endsWith('.') ||
                part.length > 255 ||
                (part.startsWith('.') && part != ".hermes") ||
                part.lowercase() in forbiddenSegments ||
                part.any { it.isISOControl() || it in "%?:#*|\"<>" }
        }
    ) {
        return null
    }
    return parts
}

// Keep the receipt even if there is insufficient space on this phone. Actual
// capacity is checked at transfer time. This is not the composer/preview cap.
private val serverRef = Regex("delivery:(media|file):(0|[1-9][0-9]{0,18}):([0-9a-f]{64})")

internal class DeliveryReference(
    val media: Boolean,
    val size: Long,
    val mime: String,
    val pathKey: String,
) {
    val large: Boolean get() = !media && size > MAX_COMPOSER_ATTACHMENT_BYTES
    val canStage: Boolean get() = media || large && hasManagedSpace(Long.MAX_VALUE, size)
}

internal fun deliverySubtitle(
    media: Boolean,
    size: Long,
): String =
    when {
        media -> "取回当前路径的图片"
        size > MAX_COMPOSER_ATTACHMENT_BYTES -> "原会话文件 · ${formatArtifactSize(size)} · 另存前需核对来源"
        else -> "取回当前路径的文件 · ${formatArtifactSize(size)}"
    }

/** A persisted reference contains no server path, URL, credential or tool output. */
internal fun SafeLibraryArtifact.deliveryReference(): DeliveryReference? {
    if (kind != LibraryArtifactKind.ATTACHMENT ||
        group != null ||
        picture != null ||
        safeHttpsUrl != null ||
        manual ||
        previewOnly ||
        messageId == null ||
        messageId <= 0 ||
        !nativeProfileName.matches(profile) ||
        profile in setOf("all", "current") ||
        sessionId.startsWith("group:") ||
        validatePhysicalSessionIdForMutation(sessionId) != null ||
        safeAttachmentBasename(title) != title ||
        hiddenDirection.containsMatchIn(title)
    ) {
        return null
    }
    val match = serverRef.matchEntire(payloadText) ?: return null
    val media = match.groupValues[1] == "media"
    if (writeDigest != null && (media || writeDigest.writeFingerprints() == null)) return null
    val size = match.groupValues[2].toLongOrNull() ?: return null
    val mime = generatedMime(title) ?: return null
    if (media && (size != 0L || !mime.startsWith("image/"))) return null
    if (!media && size <= 0L) return null
    val pathKey = deliveryId(profile, sessionId, match.groupValues[3])
    // Prior builds used the path key alone. Keep those records readable and retain their dismissals.
    if (id != pathKey && id != receiptId(pathKey, messageId)) return null
    return DeliveryReference(media, size, mime, pathKey)
}

private fun receiptId(
    pathKey: String,
    row: Long,
) = phoneTextDigest("delivery-row\u0000$pathKey\u0000$row").take(24)

private fun deliveryId(
    profile: String,
    session: String,
    digest: String,
) = phoneTextDigest("delivery\u0000$profile\u0000$session\u0000$digest").take(24)

/** Lives only while parsing or revalidating a committed, display-visible tool result. */
internal class ServerDelivery private constructor(
    val path: String,
    val row: Long,
    val media: Boolean,
    val size: Long,
    val name: String,
    private val writeDigest: String?,
    val completedAt: Long?,
) {
    private val digest = phoneTextDigest(path)
    private val marker = "delivery:${if (media) "media" else "file"}:$size:$digest"

    fun artifact(
        profile: String,
        session: String,
        title: String,
        time: Long,
    ): SafeLibraryArtifact? {
        val record =
            SafeLibraryArtifact(
                id = receiptId(deliveryId(profile, session, digest), row),
                kind = LibraryArtifactKind.ATTACHMENT,
                title = name,
                subtitle = deliverySubtitle(media, size),
                payloadText = marker,
                profile = profile,
                sessionId = session,
                sessionTitle = sanitizeLibraryTextPayload(title).take(120),
                messageId = row,
                timestampMs = time,
                writeDigest = writeDigest,
            )
        return record.takeIf { it.deliveryReference() != null }
    }

    fun matches(item: SafeLibraryArtifact): Boolean =
        item.messageId == row &&
            item.title == name &&
            item.payloadText == marker &&
            item.deliveryReference() != null

    companion object {
        fun from(part: Part.Tool): ServerDelivery? {
            if (part.failed ||
                part.status != "completed" ||
                part.truncated ||
                part.device != null ||
                part.awaitsDevice &&
                part.name == "write_file"
            ) {
                return null
            }
            return parse(part.name, part.result, part.serverMessageId, part.writeProof, null)
        }

        fun from(message: SessionMessage): ServerDelivery? {
            if (message.role != "tool" ||
                message.isInternalNotification ||
                message.truncated ||
                message.toolFailed == true ||
                (message.toolStatus != null && message.toolStatus != "completed") ||
                message.toolDevice != null ||
                message.delegationNotice != null
            ) {
                return null
            }
            val time = parseSentAt(message.timestamp).takeIf { it in 946_684_800_000L..253_402_300_799_000L }
            return parse(message.toolName, message.content, message.serverId, message.writeProof, time)
        }

        private fun parse(
            tool: String?,
            content: String,
            row: Long?,
            proof: HistoryWriteProof?,
            completedAt: Long?,
        ): ServerDelivery? {
            if (row == null ||
                row <= 0L ||
                tool !in setOf("image_generate", "write_file") ||
                content.length !in 2..65_536
            ) {
                return null
            }
            val data =
                runCatching {
                    StrictJsonReader(content, maxDepth = 16, maxKeys = 128).read() as? JSONObject
                }.getOrNull()
                    ?: return null
            if (data.has("error") ||
                data.opt("success") == false ||
                data.opt("verified") == false ||
                data.opt("declined") == true ||
                data.opt("guardrail_refusal") == true ||
                data.opt("device") != null ||
                data.opt("is_error") == true
            ) {
                return null
            }
            val media = tool == "image_generate"
            val path = data.nativeText(if (media) "image" else "resolved_path")
            val parts = deliverySegments(path) ?: return null
            if (parts.size < 2) return null
            val name = parts.last().takeIf { safeAttachmentBasename(it) == it } ?: return null
            val mime = generatedMime(name) ?: return null
            val size =
                if (media) {
                    if (data.opt("success") != true ||
                        !mime.startsWith("image/") ||
                        parts.dropLast(1).none { it in setOf("images", "screenshots", "cache") }
                    ) {
                        return null
                    }
                    0L
                } else {
                    val changed = data.optJSONArray("files_modified") ?: return null
                    if (changed.length() != 1 || changed.opt(0) != path) return null
                    data.nativeInteger("bytes_written")?.takeIf { it > 0L } ?: return null
                }
            val digest = if (media || proof == null) null else proof.forSize(size) ?: return null
            return ServerDelivery(path, row, media, size, name, digest, completedAt)
        }
    }
}
