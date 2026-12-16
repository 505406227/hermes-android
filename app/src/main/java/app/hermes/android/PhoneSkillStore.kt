package app.hermes.android

import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.util.UUID

internal data class ImportedSkill(val name: String, val description: String, val instructions: String) {
    val directoryItem get() = SkillCapabilityItem(name, "已导入", description, enabled = true)

    // Only text instructions cross this boundary, no hooks, scripts, environment requests or paths.
    fun markdown(): String = "---\nname: $name\ndescription: "+JSONObject.quote(description)+"\n---\n\n$instructions\n"
}

private const val maxSkillBytes = 128 * 1024
private val skillSlug = Regex("[a-z0-9][a-z0-9_-]{0,63}")
private val unsupportedFields = Regex("""(?im)^\s*(hooks|scripts|command|run|requires|install|allowed-tools|dependencies)\s*:""")

internal fun readPhoneSkill(source: InputStream): ImportedSkill {
    val bytes = ByteArrayOutputStream()
    val buf = ByteArray(8192)
    while (true) {
        val count = source.read(buf)
        if (count < 0) break
        require(count > 0 && bytes.size() + count <= maxSkillBytes)
        bytes.write(buf, 0, count)
    }
    val data = bytes.toByteArray().decodeToString(throwOnInvalidSequence = true).removePrefix("\uFEFF").replace("\r\n", "\n")
    require(data.startsWith("---\n") && '\u0000' !in data)
    val end = data.indexOf("\n---\n", 4)
    require(end in 5..8192)
    val header = data.substring(4, end)
    require(!unsupportedFields.containsMatchIn(header))
    val fields = header.lines()
    fun field(name: String): String {
        val entry = fields.single { it.startsWith("$name:") }
        val value = entry.substringAfter(':').trim()
        return when {
            value in listOf(">", "|", ">-", "|-") ->
                fields.drop(fields.indexOf(entry) + 1).takeWhile { it.startsWith(" ") }.joinToString(" ") { it.trim() }
            value.startsWith('"') -> org.json.JSONArray("[$value]").getString(0)
            else -> value.removeSurrounding("'")
        }
    }
    val name = field("name")
    val description = field("description").trim()
    val body = data.substring(end + 5).trim()
    require(skillSlug.matches(name) && description.length in 1..1024 && description.none(Char::isISOControl) && body.isNotEmpty())
    return ImportedSkill(name, description, body)
}

/** Default phone profile only. Never touch upstream-bundled skills or another account's tree. */
internal class PhoneSkillStore(private val home: File) {
    private val root = File(home.canonicalFile, "hermes-home/.hermes/skills/mobile-imports")

    private fun path(name: String): File {
        require(skillSlug.matches(name))
        val file = File(root, "$name/SKILL.md")
        check(file.canonicalFile == file)
        return file
    }

    fun list(): List<ImportedSkill> {
        if (root.canonicalFile != root) return emptyList()
        return root.listFiles().orEmpty().mapNotNull { folder ->
            runCatching {
                path(folder.name).inputStream().use(::readPhoneSkill).takeIf { it.name == folder.name }
            }.getOrNull()
        }.sortedBy { it.name }
    }

    fun add(skill: ImportedSkill) {
        val file = path(skill.name)
        val raw = skill.markdown().encodeToByteArray()
        require(raw.size <= maxSkillBytes && raw.inputStream().use(::readPhoneSkill) == skill)
        require(!file.exists() && file.parentFile!!.mkdirs())
        val tmp = File(file.parentFile, ".skill-" + UUID.randomUUID())
        try {
            tmp.writeBytes(raw)
            Files.move(tmp.toPath(), file.toPath())
        } finally {
            tmp.delete()
            if (!file.exists()) file.parentFile?.delete()
        }
    }

    fun remove(skill: ImportedSkill) {
        val file = path(skill.name)
        require(file.inputStream().use(::readPhoneSkill) == skill && file.delete())
        file.parentFile?.delete()
    }
}
