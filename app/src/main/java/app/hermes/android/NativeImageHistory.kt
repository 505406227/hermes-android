package app.hermes.android

/**
 * The native gateway stores a user caption followed by retained inputs, in either
 * of two text formats. Never open or offer these host paths as links. Use only
 * the ordered, content-addressed upload identities to recognise our own receipt.
 */
internal data class RetainedImage(
    val sha256: String,
    val upload: String,
)

internal class NativeImageHistory(
    val text: String,
    val images: List<RetainedImage>,
    val native: Boolean,
    val steerFilesDigest: String? = null,
) {
    val caption: String
        get() = if (native) imageCaption(text) else text

    val labels: List<String>
        get() = images.mapIndexed { index, image -> "图片 ${index + 1}.${image.upload.substringAfterLast('.')}" }
}

internal val uploadImageName = Regex("""upload_[a-zA-Z0-9_-]{6,96}\.(?:png|jpe?g|webp|gif)""")
private val retainedDigest = Regex("[a-f0-9]{64}")
private val driveRoot = Regex("""^[a-zA-Z]:/""")

internal const val STEER_IMAGE_PREFIX = "[The user attached an image with this message. It is saved at: "
private const val STEER_IMAGE_HINT =
    ". Its content is not inlined here: look at it yourself with vision_analyze using image_url: "
private const val STEER_IMAGE_END = " instead of asking the user to describe it.]"

/** Match the exact placement of each upload group, even when several have the same caption. */
internal class SteerBatch {
    private data class Upload(
        val at: Int,
        val digest: String,
        val captioned: Boolean,
    )

    private val uploads = mutableListOf<Upload>()
    val text = StringBuilder()

    fun addImages(
        digest: String,
        captioned: Boolean,
    ) {
        uploads.add(Upload(text.length, digest, captioned))
    }

    fun addText(value: String) {
        if (value.isEmpty()) return
        if (text.isNotEmpty()) text.append('\n')
        text.append(value)
    }

    fun digest(): String? {
        if (uploads.isEmpty()) return null
        // Keep the original single-send identity for existing previews and local upload receipts.
        val single = uploads.singleOrNull()
        if (single != null && single.at == 0 && (single.captioned || text.isEmpty())) return single.digest
        return phoneTextDigest(
            buildString {
                append("steer-batch\n")
                for (upload in uploads) {
                    append(upload.at).append(if (upload.captioned) '+' else '-').append(upload.digest).append('\n')
                }
            },
        )
    }
}

private data class ImageNote(
    val image: RetainedImage?,
)

private fun String.steerNote(truncated: Boolean): ImageNote? {
    if (!startsWith(STEER_IMAGE_PREFIX)) return null
    val note = removePrefix(STEER_IMAGE_PREFIX).removeSuffix("\r")
    val hint = note.indexOf(STEER_IMAGE_HINT)
    val path = if (hint < 0) note else note.substring(0, hint)
    // Quoted, inline and ordinary hand-written lookalikes are not native attachment records.
    if ("/native-inputs/" !in path.replace('\\', '/') && !truncated) return null
    if (hint < 0 && !truncated) return null
    val image = retainedImage(path)?.takeIf { note == path + STEER_IMAGE_HINT + path + STEER_IMAGE_END }
    return ImageNote(image)
}

/**
 * Only explicitly typed user steers enter here. session_busy_controls separates notes and
 * an optional caption with two LFs. interrupt_control joins consecutive steers with one LF.
 * The whole batch becomes one physical history row. Never persist its paths or tool instructions.
 */
internal fun steerImageHistory(
    text: String,
    truncated: Boolean = false,
): NativeImageHistory? {
    if (!text.contains(STEER_IMAGE_PREFIX)) return null
    val lines = text.split('\n')

    fun note(index: Int) = lines.getOrNull(index)?.steerNote(truncated && index == lines.lastIndex)
    val images = mutableListOf<RetainedImage>()
    val batch = SteerBatch()
    var verified = !truncated
    var from = 0
    var line = 0
    while (line < lines.size) {
        var current = note(line)
        if (current == null) {
            line++
            continue
        }
        batch.addText(lines.subList(from, line).joinToString("\n"))
        val group = mutableListOf<RetainedImage>()
        var captioned = false
        while (current != null) {
            val retained = current.image
            if (retained == null || group.size >= MAX_COMPOSER_IMAGES) verified = false else group.add(retained)
            line++
            if (lines.getOrNull(line) != "") break
            line++
            current = note(line)
            captioned = current == null && line < lines.size && lines[line].isNotEmpty()
        }
        if (verified) {
            images.addAll(group)
            batch.addImages(checkNotNull(inputFilesDigest(emptyList(), group)), captioned)
        }
        from = line
    }
    if (from == 0) return null
    batch.addText(lines.subList(from, lines.size).joinToString("\n"))
    return NativeImageHistory(
        batch.text.toString(),
        if (verified) images else emptyList(),
        native = false,
        steerFilesDigest = if (verified) batch.digest() else null,
    )
}

internal fun String?.verifiedSteerDigest() = this?.takeIf(retainedDigest::matches)

private fun retainedImage(path: String): RetainedImage? {
    if (path.length !in 80..4096 || path.any(Char::isISOControl)) return null
    val value = path.replace('\\', '/')
    if ((!value.startsWith('/') && !driveRoot.containsMatchIn(value)) || "//" in value || "/../" in value || "/./" in value) return null
    val name = value.substringAfterLast('/')
    val directory = value.substringBeforeLast('/')
    val digest = directory.substringAfterLast('/')
    if (!directory.substringBeforeLast('/').endsWith("/native-inputs") ||
        !uploadImageName.matches(name) ||
        !retainedDigest.matches(digest)
    ) {
        return null
    }
    return RetainedImage(digest, name)
}

internal fun nativeImageHistory(content: String): NativeImageHistory? {
    val native = content.endsWith("\n[screenshot]")
    if (!native && !content.contains("@image:")) return null
    var end = content.length
    val images = ArrayList<RetainedImage>()
    if (native) {
        val mark = "\n[screenshot]"
        var count = 0
        while (content.startsWith(mark, end - mark.length)) {
            end -= mark.length
            if (++count > MAX_COMPOSER_IMAGES) return null
        }
        val prefix = "[Image attached at: "
        repeat(count) {
            val start = content.lastIndexOf('\n', end - 1) + 1
            if (end - start !in (prefix.length + 2)..(prefix.length + 4097) ||
                !content.startsWith(prefix, start) ||
                content[end - 1] != ']'
            ) {
                return null
            }
            images += retainedImage(content.substring(start + prefix.length, end - 1)) ?: return null
            end = start - 1
        }
        if (end < 1 || content[end - 1] != '\n') return null
        end--
    } else {
        while (end > 0) {
            val start = content.lastIndexOf('\n', end - 1) + 1
            if (!content.startsWith("@image:", start) || end - start > 4105) break
            val ref = content.substring(start + 7, end)
            val path =
                if (ref.length > 1 && ref.first() in listOf('`', '"', '\'') && ref.first() == ref.last()) {
                    ref.substring(1, ref.lastIndex)
                } else {
                    ref
                }
            images += retainedImage(path) ?: break
            if (images.size > MAX_COMPOSER_IMAGES) return null
            end = (start - 1).coerceAtLeast(0)
        }
    }
    if (images.isEmpty()) return null
    return NativeImageHistory(content.substring(0, end), images.reversed(), native)
}
