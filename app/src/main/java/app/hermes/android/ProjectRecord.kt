package app.hermes.android

import org.json.JSONObject

internal data class ProjectFields(
    val name: String,
    val description: String = "",
    val icon: String = "",
    val color: String = "",
) {
    fun normalized() = copy(name = name.trim(), icon = icon.trim(), color = color.trim())

    fun valid(): Boolean =
        name.isNotBlank() &&
            name == name.trim() &&
            name.none(Char::isISOControl) &&
            description.none { it.isISOControl() && it !in "\r\n\t" } &&
            icon.none(Char::isISOControl) &&
            color.none(Char::isISOControl)

    override fun toString() = "ProjectFields"
}

internal data class ProjectFolder(
    val path: String,
    val label: String,
    val primary: Boolean,
    val addedAt: Long?,
) {
    override fun toString() = "ProjectFolder(primary=$primary)"
}

/** A whole stored project from projects.list, never an automatic repository, label or tree node. */
internal data class ProjectRecord(
    val profile: String,
    val id: String,
    val slug: String,
    val createdAt: Long,
    val fields: ProjectFields,
    val archived: Boolean,
    val folders: List<ProjectFolder>,
    val agents: List<String>? = null,
) {
    val primary: ProjectFolder? get() = folders.singleOrNull { it.primary }

    fun mobileProject() =
        MobileProject(
            profile,
            id,
            fields.name,
            archived,
            fields.description,
            folders.map { it.label.ifBlank { it.path } },
            record = this,
        )

    fun sameIdentity(other: ProjectRecord): Boolean =
        profile == other.profile && id == other.id && slug == other.slug && createdAt == other.createdAt

    override fun toString() = "ProjectRecord(archived=$archived)"
}

/** Paths are interpreted by the selected Bot host. Android must not resolve them against its own filesystem. */
internal fun projectDirectoryPath(path: String): Boolean {
    if (path.isBlank() || path.trim() != path || path.length > 4096 || path.any(Char::isISOControl)) return false
    val windows = path.length >= 3 && path[0].lowercaseChar() in 'a'..'z' && path[1] == ':' && path[2] == '\\'
    if (!windows && !path.startsWith('/')) return false
    val rest = if (windows) path.drop(3) else path.drop(1)
    if (windows && rest.any { it in "/:*?\"<>|" }) return false
    return rest.isEmpty() || rest.split(if (windows) '\\' else '/').all { it.isNotBlank() && it != "." && it != ".." }
}

private fun JSONObject.optionalProjectText(key: String): String {
    val value = opt(key)
    if (value == null || value === JSONObject.NULL) return ""
    return value as? String ?: throw ApiException("项目字段格式已变化")
}

internal fun JSONObject.projectRecord(profile: String): ProjectRecord? {
    // Older servers can supply just enough for the session list. Keep that read-only path available.
    return try {
        val id = nativeText("id")
        val slug = nativeText("slug")
        val createdAt = nativeInteger("created_at") ?: return null
        if (createdAt < 0 ||
            !nativeProfileName.matches(profile) ||
            !ProjectMembership.validId(id) ||
            !ProjectMembership.validId(slug) ||
            id == "__no_project__"
        ) {
            return null
        }
        val fields =
            ProjectFields(
                nativeText("name"),
                optionalProjectText("description"),
                optionalProjectText("icon"),
                optionalProjectText("color"),
            )
        if (!fields.valid()) return null
        val folders =
            projectRows("folders").map {
                val path = it.nativeText("path")
                if (!projectDirectoryPath(path)) return null
                val label = it.optionalProjectText("label")
                if (label.any(Char::isISOControl)) return null
                ProjectFolder(
                    path,
                    label,
                    it.opt("is_primary") as? Boolean ?: return null,
                    if (it.isNull("added_at")) null else it.nativeInteger("added_at") ?: return null,
                )
            }
        if (folders.map { it.path }.distinct().size != folders.size) return null
        val primary = optionalProjectText("primary_path")
        if (folders.isEmpty()) {
            if (primary.isNotEmpty()) return null
        } else if (folders.singleOrNull { it.primary }?.path != primary) {
            return null
        }
        ProjectRecord(
            profile,
            id,
            slug,
            createdAt,
            fields,
            opt("archived") as? Boolean ?: return null,
            folders,
            completeProjectAgents(),
        )
    } catch (_: ApiException) {
        null
    }
}
