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

    class Binary(
        val path: String,
        val name: String,
        val byteSize: Long,
        val mimeType: String,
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

/**
 * Project folder path anchor supporting directory browsing, text preview/edit,
 * rename/mkdir payloads, and provenance handoff into the full workspace file browser.
 */
internal class ProjectPath private constructor(
    val project: ProjectRecord,
    val folder: ProjectFolder,
    val parent: ProjectPath?,
    val name: String,
    val path: String,
    val directory: Boolean,
    val sizeBytes: Long? = null,
    val modifiedAtMs: Long? = null,
    val mimeType: String? = null,
) {
    val instructions: Boolean get() =
        !directory &&
            (
                name in knownRuleFiles ||
                    name.endsWith(".mdc") &&
                    parent?.name == "rules" &&
                    parent.parent?.name == ".cursor"
            )

    val separator: Char get() = if (folder.path.startsWith('/')) '/' else '\\'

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
        val sep = separator
        val prefix = path.trimEnd(sep) + sep
        return List(items.length()) { index ->
            val row = items.optJSONObject(index) ?: invalid()
            verify(sameProjectProfile(row, project.profile))
            val leaf = row.nativeText("name")
            val resolved = row.nativeText("path")
            verify(leaf.isNotBlank() && leaf.none { it == '/' || it == '\\' } && names.add(leaf))
            verify(resolved == prefix + leaf && projectDirectoryPath(resolved))
            val isDir = row.opt("isDirectory") as? Boolean ?: invalid()
            val size = row.nativeInteger("size") ?: row.nativeInteger("byteSize")
            val modified = row.nativeInteger("mtimeMs") ?: row.nativeInteger("modifiedAt")
            val mime =
                (row.opt("mimeType") as? String)?.trim()?.takeIf { it.isNotEmpty() }
                    ?: (row.opt("mime") as? String)?.trim()?.takeIf { it.isNotEmpty() }
            ProjectPath(
                project = project,
                folder = folder,
                parent = this,
                name = leaf,
                path = resolved,
                directory = isDir,
                sizeBytes = size?.takeIf { it >= 0L },
                modifiedAtMs = modified?.takeIf { it >= 0L },
                mimeType = mime,
            )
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

    fun child(
        leafName: String,
        isDirectory: Boolean,
    ): ProjectPath {
        verify(directory)
        val clean = leafName.trim()
        verify(isSafeWorkspaceLeafName(clean))
        val sep = separator
        val resolved = path.trimEnd(sep) + sep + clean
        verify(projectDirectoryPath(resolved))
        return ProjectPath(project, folder, this, clean, resolved, isDirectory)
    }

    fun writeTextPayload(text: String): JSONObject {
        verify(!directory)
        require('\u0000' !in text) { "文本内容不能包含空字节" }
        return JSONObject()
            .put("path", path)
            .put("text", text)
            .put("content", text)
    }

    fun renamePayload(newLeafName: String): JSONObject {
        val parentPath = parent ?: throw ApiException("不能重命名项目根目录")
        val clean = newLeafName.trim()
        require(isSafeWorkspaceLeafName(clean)) { "新名称包含非法字符" }
        val sep = separator
        val targetPath = parentPath.path.trimEnd(sep) + sep + clean
        verify(projectDirectoryPath(targetPath))
        return JSONObject()
            .put("path", path)
            .put("from", path)
            .put("to", targetPath)
            .put("newPath", targetPath)
            .put("new_name", clean)
    }

    fun toWorkspaceProvenance(
        serverOrigin: String,
        serverLabel: String = "",
        sessionId: String? = null,
    ): WorkspaceFileProvenance =
        WorkspaceFileProvenance(
            serverOrigin = serverOrigin,
            serverLabel = serverLabel,
            profile = project.profile,
            sessionId = sessionId,
            path = path,
        )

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
