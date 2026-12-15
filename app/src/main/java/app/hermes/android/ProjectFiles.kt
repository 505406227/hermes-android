package app.hermes.android

import org.json.JSONObject

internal sealed interface ProjectContent {
    class Listing(
        val items: List<ProjectPath>,
    ) : ProjectContent

    class Text(
        val body: String,
        val truncated: Boolean,
        val byteSize: Long,
    ) : ProjectContent
}

private val knownRuleFiles =
    setOf(
        ".hermes.md",
        "HERMES.md",
        "AGENTS.override.md",
        "AGENTS.md",
        "agents.md",
        "CLAUDE.md",
        "claude.md",
        ".cursorrules",
    )

/** Paths come only from the selected project's registered folder and verified one-level listings.
 * No free-form host path, file URL, relative resolver, upload or mutation is exposed to a chat. */
internal class ProjectPath private constructor(
    val project: ProjectRecord,
    val folder: ProjectFolder,
    val parent: ProjectPath?,
    val name: String,
    val path: String,
    val directory: Boolean,
) {
    val instructions: Boolean get() =
        !directory &&
            (
                name in knownRuleFiles ||
                    name.endsWith(".mdc") &&
                    parent?.name == "rules" &&
                    parent.parent?.name == ".cursor"
            )

    fun list(result: JSONObject): List<ProjectPath> {
        verify(directory && sameProjectProfile(result, project.profile))
        if (result.has("path")) verify(result.opt("path") == path)
        if (!result.isNull("error")) {
            val message =
                when (result.nativeText("error")) {
                    "ENOENT" -> "此目录已不可用"
                    "EACCES" -> "没有权限读取这个目录"
                    else -> "无法读取这个目录"
                }
            throw ApiException(message)
        }
        val items = result.optJSONArray("entries") ?: invalid()
        val names = mutableSetOf<String>()
        val sep = if (folder.path.startsWith('/')) '/' else '\\'
        val prefix = path.trimEnd(sep) + sep
        return List(items.length()) { index ->
            val row = items.optJSONObject(index) ?: invalid()
            verify(sameProjectProfile(row, project.profile))
            val leaf = row.nativeText("name")
            val resolved = row.nativeText("path")
            verify(leaf.isNotBlank() && leaf.none { it == '/' || it == '\\' } && names.add(leaf))
            verify(resolved == prefix + leaf && projectDirectoryPath(resolved))
            ProjectPath(project, folder, this, leaf, resolved, row.opt("isDirectory") as? Boolean ?: invalid())
        }
    }

    fun preview(result: JSONObject): ProjectContent.Text {
        verify(!directory && sameProjectProfile(result, project.profile))
        verify(result.opt("path") == path && result.isNull("error"))
        if (result.opt("binary") == true) throw ApiException("此文件不是纯文本，无法直接预览")
        verify(result.opt("binary") == false)
        val body = result.opt("text") as? String ?: invalid()
        val length = result.nativeInteger("byteSize") ?: invalid()
        val truncated = result.opt("truncated") as? Boolean ?: invalid()
        verify(length >= 0 && body.length <= 512 * 1024 && '\u0000' !in body)
        return ProjectContent.Text(body, truncated, length)
    }

    private fun verify(valid: Boolean) {
        if (!valid) invalid()
    }

    private fun invalid(): Nothing = throw ApiException("文件位置或返回内容无法核实")

    override fun toString(): String = "ProjectPath(directory=$directory)"

    companion object {
        fun root(
            project: ProjectRecord,
            folder: ProjectFolder,
        ): ProjectPath {
            require(!project.archived && folder in project.folders && projectDirectoryPath(folder.path))
            return ProjectPath(project, folder, null, folder.label.ifBlank { folder.path }, folder.path, true)
        }
    }
}
