package app.hermes.android

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okio.ByteString.Companion.toByteString
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

// An unguessable read reference is issued only on explicit local file submission.
internal fun localOfficeUploadName(name: String): String {
    val ext = name.substringAfterLast('.', "").lowercase()
    if (OfficeFormat.entries.none { it.ext == ext }) return name
    val stem = name.substringBeforeLast('.').take(52).map {
        if (it.isLetterOrDigit() || it in "._-") it else '_'
    }.joinToString("").ifEmpty { "document" }
    val token = UUID.randomUUID().toString().replace("-", "")
    return "mobile_${token}_$stem.$ext"
}

private val mobileDocumentName = Regex("""^(?:@file:)?(?:/home/phone/)?(?:\.hermes/)?(?:attachments/)?mobile_[0-9a-f]{32}_(.{1,52}\.(?:docx|xlsx|pptx))$""")

internal fun officeAttachmentLabel(name: String): String =
    if ("mobile_" in name) mobileDocumentName.matchEntire(name)?.groupValues?.get(1) ?: name else name

private fun isOfficeReference(token: String): Boolean =
    token.startsWith("@file:") && officeAttachmentLabel(token) != token

// Hermes builds its initial title and list preview from the start of the submitted text.
// Keep the user's question first. Non-phone references retain their original wire format.
internal fun withUploadReferences(prompt: String, refs: String): String =
    when {
        prompt.isBlank() -> refs
        refs.lineSequence().all(::isOfficeReference) -> "$prompt\n\n$refs"
        else -> "$refs\n\n$prompt"
    }

internal data class OfficeSubmission(val caption: String, val refs: List<String>)

internal fun officeSubmission(text: String): OfficeSubmission? {
    if ("mobile_" !in text || "@file:" !in text) return null
    // A footer can quote the reference again. Split it off before identifying the receipt block.
    val body = text.substringBeforeLast("\n\n--- Attached Context ---\n")
        .substringBeforeLast("\n\n--- Context Warnings ---\n")
    val start = body.lastIndexOf("\n\n@file:")
    if (start > 0) {
        val refs = body.substring(start + 2).lines()
        if (refs.all(::isOfficeReference)) return OfficeSubmission(body.substring(0, start), refs)
    }
    if (!body.startsWith("@file:")) return null
    val prefix = body.lineSequence().takeWhile { it.startsWith("@file:") }.toList()
    if (!prefix.all(::isOfficeReference)) return null
    val caption = body.drop(prefix.sumOf { it.length + 1 }).removePrefix("\n")
    return OfficeSubmission(caption, prefix)
}

internal fun officeUploadCaption(text: String): String = officeSubmission(text)?.caption ?: text

// A first-line token may have been truncated (48 code points for titles, 60 for previews).
private val truncatedUpload = Regex("""^@file:(?:/home/phone/)?\.hermes/attachments/mobile_[0-9a-f]{8,32}(?:_\S*)?(?:…|\.{3})$""")

internal fun String.withoutUploadTitle(): String =
    if (startsWith("@file:") && (truncatedUpload.matches(this) || isOfficeReference(this))) "" else this

private const val OfficeMime = "application/vnd.openxmlformats-officedocument."

internal enum class OfficeFormat(val label: String, val ext: String, val mime: String) {
    Word("Word 文档", "docx", OfficeMime + "wordprocessingml.document"),
    Excel("Excel 表格", "xlsx", OfficeMime + "spreadsheetml.sheet"),
    Slides("PowerPoint 演示文稿", "pptx", OfficeMime + "presentationml.presentation"),
}

internal fun AssistantTable.officeRows(): JSONArray {
    val grid = JSONArray()
    for ((y, row) in (listOf(header) + rows).withIndex()) {
        val cells = JSONArray()
        for (column in 0 until columns) {
            val value = row.getOrNull(column).orEmpty().joinToString("") { it.text }
            // Preserve codes, long integers and text beginning with an equals sign verbatim.
            val number = if (y > 0 && value.length <= 15 && decimal.matches(value)) value.toBigDecimalOrNull() else null
            cells.put(number ?: value)
        }
        grid.put(cells)
    }
    return grid
}

private val decimal = Regex("""-?(0|[1-9]\d*)(\.\d+)?""")
private val identifier = Regex("[a-f0-9]{32}")

internal fun documentTitle(text: String): String =
    text.lineSequence().map { it.trim().trimStart('#', '*', ' ') }.firstOrNull { it.isNotBlank() }
        ?.filter { it !in "/\\:?*\"<>|" && !it.isISOControl() }?.take(48)?.trim(' ', '.')
        ?.trimEnd { it.isHighSurrogate() }?.takeIf(String::isNotBlank) ?: "对话"

internal fun officeRequest(format: OfficeFormat, title: String, text: String, tables: List<AssistantTable>) =
    JSONObject().put("format", format.ext).put("title", title).apply {
        when (format) {
            OfficeFormat.Word -> {
                val lines = text.lines().toMutableList()
                if (lines.size > 1 && lines.first().trimStart('#', ' ') == title) lines.removeAt(0)
                put("paragraphs", JSONArray(lines))
            }
            OfficeFormat.Excel -> {
                require(tables.size in 1..16)
                val sheets = JSONArray()
                tables.forEachIndexed { index, table ->
                    sheets.put(JSONObject().put("name", "表 ${index + 1}").put("rows", table.officeRows()))
                }
                put("sheets", sheets)
            }
            OfficeFormat.Slides -> put("slides", messageSlides(text, title))
        }
    }

private fun messageSlides(text: String, title: String): JSONArray {
    val slides = JSONArray()
    var heading = title
    var points = mutableListOf<String>()
    var count = 0
    fun finish() {
        if (points.isNotEmpty()) {
            slides.put(JSONObject().put("title", heading).put("points", JSONArray(points)))
            points = mutableListOf()
            count = 0
        }
    }
    for (line in text.lineSequence().map(String::trim).filter(String::isNotBlank)) {
        if (line.startsWith('#') && line.trimStart('#', ' ').isNotBlank() && line.length <= 64) {
            finish()
            heading = line.trimStart('#', ' ')
        } else {
            var start = 0
            while (start < line.length) {
                var end = (start + 72).coerceAtMost(line.length)
                if (line[end - 1].isHighSurrogate() && end - start > 1) end--
                val point = line.substring(start, end)
                if (count + point.length > 190 || points.size >= 5) finish()
                points.add(point)
                count += point.length
                start = end
            }
        }
    }
    if (points.isEmpty() && (slides.length() == 0 || optLastHeading(slides) != heading)) points.add(heading)
    finish()
    return slides
}

private fun optLastHeading(slides: JSONArray) = slides.optJSONObject(slides.length() - 1)?.optString("title")

/** The converter has no model or network dependency. Binder transports only an opaque file id. */
internal suspend fun convertOffice(context: Context, request: JSONObject): ByteArray = withContext(Dispatchers.IO) {
    val id = UUID.randomUUID().toString().replace("-", "")
    val input = File(context.cacheDir, "office-$id.json")
    val output = File(context.cacheDir, "office-$id.bin")
    try {
        val json = request.toString().toByteArray()
        if (json.size > 1_000_000) throw IllegalArgumentException()
        check(input.createNewFile())
        input.writeBytes(json)
        PhoneBinding(context).use {
            it.bind()
            it.convertDocument(id)
        }
        check(output.length() in 1..12_000_000)
        output.readBytes().also { check(it.size > 4 && it[0] == 80.toByte() && it[1] == 75.toByte()) }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        if (BuildConfig.DEBUG) {
            val frame = error.stackTrace.firstOrNull { it.className.startsWith("app.hermes.android.") }
            android.util.Log.w("HermesDocument", "${error.javaClass.simpleName} at ${frame?.fileName}:${frame?.lineNumber}")
        }
        throw IllegalStateException("这次没能生成文件")
    } finally {
        input.delete()
        output.delete()
    }
}

internal data class OfficeOrigin(
    val account: String,
    val profile: String,
    val session: String,
) {
    fun matches(
        owner: String,
        bot: String,
        sessions: Set<String>,
    ) = owner == account && bot == profile && session in sessions
}

internal data class OfficeFile(
    val name: String,
    val format: OfficeFormat,
    val size: Long,
    val file: File,
    val origin: OfficeOrigin?,
    private val digest: String?,
) {
    val saveIdentity =
        phoneTextDigest(
            listOf(file.name, name, size, origin?.account, origin?.profile, origin?.session, digest)
                .joinToString("\u0000"),
        )

    suspend fun recheck() =
        withContext(Dispatchers.IO) {
            check(readOfficeEntry(checkNotNull(file.parentFile), file.nameWithoutExtension) == this@OfficeFile) {
                "文件已移除或来源已变化"
            }
        }

    suspend fun load(): ByteArray =
        withContext(Dispatchers.IO) {
            fun unchanged() = readOfficeEntry(checkNotNull(file.parentFile), file.nameWithoutExtension) == this@OfficeFile
            check(unchanged()) { "文件已移除或来源已变化" }
            val bytes = file.inputStream().use { it.readNBytes(size.toInt() + 1) }
            check(
                bytes.size.toLong() == size &&
                    bytes.size >= 4 &&
                    bytes[0] == 80.toByte() &&
                    bytes[1] == 75.toByte() &&
                    (digest == null || bytes.toByteString().sha256().hex() == digest) &&
                    unchanged(),
            ) { "文件已变化，请重新查看" }
            bytes
        }
}

private val officeDigest = Regex("[a-f0-9]{64}")

/** Metadata discovery only. Legacy entries are for the human owner's personal library, never chat. */
internal fun officeFile(
    home: File,
    id: String,
): OfficeFile? = readOfficeEntry(File(home.canonicalFile, "hermes-home/.hermes/android-exports"), id)

private fun readOfficeEntry(
    dir: File,
    id: String,
): OfficeFile? {
    if (!identifier.matches(id)) return null
    return runCatching {
        val info = File(dir, "$id.json")
        require(info.canonicalFile == info && info.isFile && info.length() in 1..4096)
        val meta = StrictJsonReader(info.readText(), maxDepth = 3, maxKeys = 12).read() as JSONObject
        val scope = meta.optJSONObject("scope")
        val origin =
            if (scope == null) {
                // A broken new record must never fall back to the legacy personal area.
                require(meta.keys().asSequence().toSet() == setOf("title", "format", "bytes"))
                null
            } else {
                val account = scope.get("account") as String
                val profile = scope.get("profile") as String
                val session = scope.get("session") as String
                require(officeDigest.matches(account) && nativeProfileName.matches(profile) && profile !in setOf("all", "current"))
                require(
                    session.isNotBlank() &&
                        session.length <= 256 &&
                        session.none(Char::isISOControl) &&
                        !session.startsWith("group:") &&
                        session.sessionProfile() == null,
                )
                OfficeOrigin(account, profile, session)
            }
        val digest = if (origin == null) null else (meta.get("sha256") as String).also { require(officeDigest.matches(it)) }
        val format = OfficeFormat.entries.single { it.ext == meta.getString("format") }
        val name = documentTitle(meta.getString("title")) + "." + format.ext
        val source = File(dir, "$id.${format.ext}")
        val size = meta.getLong("bytes")
        require(source.canonicalFile == source && source.isFile && source.length() == size && size in 1..12_000_000)
        OfficeFile(name, format, size, source, origin, digest)
    }.getOrNull()
}
