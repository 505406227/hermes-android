package app.hermes.android

/** Only the payload, never an event marker, server path or local receipt key. */
internal data class LibraryTransferContent(
    val name: String,
    val mime: String,
    val text: String? = null,
    val size: Long = 0L,
    private val generatedImage: Boolean = false,
) {
    /** Native image_generate receipts have no length. Only that exact source can
     * defer its length check until the authenticated, size-bounded media response. */
    fun verifiedSize(bytes: ByteArray): Long {
        val actual = bytes.size.toLong()
        require(text == null && actual in 1L..MAX_COMPOSER_ATTACHMENT_BYTES.toLong())
        if (generatedImage) {
            require(size == 0L && mime in composerImageMimes && imageMime(bytes) == mime)
        } else {
            require(actual == size)
        }
        return actual
    }

    val draftText: String?
        get() = text?.removePrefix("\uFEFF")
}

internal fun SafeLibraryArtifact.transferContent(): LibraryTransferContent? {
    if (previewOnly ||
        sanitizeLibraryArtifactForDisplay(this) == null ||
        hasPrivateLibraryUrl(payloadText) ||
        hasPrivateLibraryUrl(title)
    ) {
        return null
    }
    return when (kind) {
        LibraryArtifactKind.TEXT ->
            if (payloadText.isNotBlank()) LibraryTransferContent(title, "text/plain", payloadText) else null
        LibraryArtifactKind.LINK ->
            safeLibraryHttpsUrl(safeHttpsUrl)?.let { LibraryTransferContent(title, "text/plain", it) }
        LibraryArtifactKind.TABLE ->
            exportLibraryTableCsv(this)?.let {
                LibraryTransferContent(sanitizeExportFileName(title, "csv", "表格"), "text/csv", it)
            }
        LibraryArtifactKind.DIAGRAM ->
            when {
                isSvgLibraryArtifact(this) &&
                    sanitizeLibrarySvgPayload(payloadText) == payloadText &&
                    parseAssistantSvg(payloadText) != null ->
                    LibraryTransferContent(sanitizeExportFileName(title, "svg", "图表"), "image/svg+xml", payloadText)
                isMermaidLibraryArtifact(this) ->
                    LibraryTransferContent(sanitizeExportFileName(title, "mmd", "图表"), "text/plain", payloadText)
                else -> null
            }
        LibraryArtifactKind.ATTACHMENT -> {
            val delivery = deliveryReference()
            if (delivery != null) {
                if (delivery.media) {
                    return LibraryTransferContent(title, delivery.mime, generatedImage = true)
                }
                if (delivery.size <= 0L || delivery.large) return null
                return LibraryTransferContent(title, delivery.mime, size = delivery.size)
            }
            val file = group?.takeIf { it.valid }?.file
            val photo = picture?.takeIf { it.valid }
            if ((file == null) == (photo == null)) return null
            val name = safeAttachmentBasename(file?.name ?: title) ?: return null
            val mime = photo?.mime ?: file?.mime ?: return null
            val size = photo?.size ?: file?.size ?: return null
            if (size !in 1L..MAX_COMPOSER_ATTACHMENT_BYTES.toLong()) return null
            LibraryTransferContent(name, mime, size = size)
        }
        LibraryArtifactKind.CALENDAR_OR_PROPOSAL -> null
    }
}
