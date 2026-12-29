package app.hermes.android

import org.json.JSONObject

/** The text on the approval and the filesystem given to Bash must describe the same access. */
internal class PhoneFileRequest private constructor(
    val tool: String,
    val path: String?,
    val detail: String,
    val writable: Boolean,
) {
    fun visible(
        candidate: String,
        directory: Boolean,
    ): Boolean =
        when {
            scratch(candidate) -> false
            path == null -> true
            directory -> path.startsWith("$candidate/")
            else -> path == candidate
        }

    fun canSave(candidate: String) = writable && !scratch(candidate) && (path == null || path == candidate)

    fun scopedToRoot(relativePath: String): PhoneFileRequest? =
        relativePath.takeIf { phonePath(it) && !scratch(it) }?.let {
            PhoneFileRequest(tool, it, it, writable)
        }

    fun withWritable(flag: Boolean): PhoneFileRequest = if (writable == flag) this else PhoneFileRequest(tool, path, detail, flag)

    override fun toString() = "PhoneFileRequest($tool)"

    companion object {
        private const val UUID_PATTERN = "[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}"
        private val reserved = Regex("Hermes-(?:$UUID_PATTERN[.]tmp|original-$UUID_PATTERN-.*)", RegexOption.IGNORE_CASE)

        private fun scratch(path: String) = reserved.matches(path.substringAfterLast('/'))

        private fun relative(value: String): String? {
            val path =
                when {
                    value.startsWith("$PHONE_HOME/") -> value.removePrefix("$PHONE_HOME/")
                    value.startsWith("~/") -> value.removePrefix("~/")
                    else -> value
                }.removePrefix("./")
            return path.takeIf { phonePath(it) && !scratch(it) }
        }

        /** Hermes sends the path as the read detail or as part of a write summary. */
        fun parse(
            tool: String,
            summary: String,
            detail: String,
            edit: Boolean,
        ): PhoneFileRequest? {
            if (summary.length > 500 || detail.length > 1_000_000) return null
            return when (tool) {
                "read_file" -> {
                    val path = relative(detail.ifEmpty { summary.removePrefix("Read ") }) ?: return null
                    PhoneFileRequest(tool, path, path, false)
                }
                "write_file", "patch" -> {
                    if (!edit) return null
                    if (tool == "patch" && summary == "Apply a patch") {
                        PhoneFileRequest(tool, null, detail, true)
                    } else {
                        val path =
                            relative(if (tool == "patch") summary.removePrefix("Edit ") else summary.removePrefix("Write "))
                                ?: return null
                        PhoneFileRequest(tool, path, path, true)
                    }
                }
                "search_files" -> {
                    val args = runCatching { JSONObject(detail) }.getOrNull()
                    val term = args?.optString("pattern").orEmpty()
                    val at = args?.optString("path").orEmpty().ifBlank { summary.takeIf { detail.isEmpty() }.orEmpty() }
                    val text =
                        listOf(at.takeUnless { it in listOf(".", "./", PHONE_HOME) }, term)
                            .filterNotNull()
                            .filter(String::isNotBlank)
                            .joinToString(" · ")
                    PhoneFileRequest(tool, null, text, false)
                }
                "terminal" -> PhoneFileRequest(tool, null, detail.ifBlank { summary }, edit)
                else -> null
            }
        }
    }
}
