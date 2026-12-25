package app.hermes.android

import org.json.JSONObject

internal data class MobileProject(
    val profile: String,
    val id: String,
    val name: String,
    val archived: Boolean,
    val description: String,
    val directories: List<String>,
    val kind: ProjectKind = ProjectKind.Saved,
    val record: ProjectRecord? = null,
) {
    val key: String get() = "${profile.length}:$profile:$id"

    override fun toString(): String = "MobileProject(archived=$archived)"
}

internal data class ProjectSessionPage(
    val ids: Set<String>,
    val cursor: String?,
)

private fun invalidProject(): Nothing = throw ApiException("项目资料不完整或来源已变化")

private val projectLists = listOf("projects", "repos", "groups", "sessions", "previewSessions", "shelfSessions", "folders")

internal fun sameProjectProfile(
    value: JSONObject,
    profile: String,
    depth: Int = 0,
): Boolean {
    if (depth > 8 || value.has("profile") && value.opt("profile") != profile) return false
    val project = value.optJSONObject("project")
    if (project != null && !sameProjectProfile(project, profile, depth + 1)) return false
    for (key in projectLists) {
        val list = value.optJSONArray(key) ?: continue
        for (i in 0 until list.length()) {
            val row = list.optJSONObject(i) ?: return false
            if (!sameProjectProfile(row, profile, depth + 1)) return false
        }
    }
    return true
}

internal fun JSONObject.projectRows(
    key: String,
    optional: Boolean = false,
): List<JSONObject> {
    val items = optJSONArray(key) ?: if (optional && !has(key)) return emptyList() else invalidProject()
    return List(items.length()) { items.optJSONObject(it) ?: invalidProject() }
}

internal fun mobileProjects(
    profile: String,
    result: JSONObject,
): List<MobileProject> {
    if (!sameProjectProfile(result, profile)) invalidProject()
    val whole = result.hasWholeProjectList()
    val seen = hashSetOf<String>()
    return result.projectRows("projects").map { row ->
        val id = row.nativeText("id").takeIf(ProjectMembership::validId) ?: invalidProject()
        val name = row.nativeText("name").takeIf(String::isNotBlank) ?: invalidProject()
        if (id == "__no_project__" || !seen.add(id)) invalidProject()
        val dirs =
            row.projectRows("folders", optional = true).mapNotNull { folder ->
                val label = folder.nativeText("label")
                val path = folder.nativeText("path")
                label
                    .ifBlank { sanitizeWorktreeShortName(path).orEmpty() }
                    .takeIf { it.isNotBlank() && it.length <= 4096 && it.none(Char::isISOControl) }
            }
        val archived = row.opt("archived") as? Boolean ?: invalidProject()
        val record = row.projectRecord(profile)?.let { if (whole) it else it.copy(agents = null) }
        MobileProject(profile, id, name, archived, row.nativeText("description"), dirs, record = record)
    }
}

internal fun mobileProjectSessions(
    profile: String,
    id: String,
    result: JSONObject,
    previous: String? = null,
): ProjectSessionPage {
    if (!sameProjectProfile(result, profile)) invalidProject()
    val node = result.optJSONObject("project") ?: invalidProject()
    if (node.nativeText("id") != id) invalidProject()
    val ids =
        buildSet {
            fun include(row: JSONObject) {
                val rawId = row.nativeText("id").takeIf(String::isNotBlank) ?: invalidProject()
                add(profileSessionKey(profile, rawId))
            }
            for (repo in node.projectRows("repos")) {
                for (group in repo.projectRows("groups")) {
                    group.projectRows("sessions").forEach(::include)
                }
            }
            node.projectRows("shelfSessions", optional = true).forEach(::include)
        }
    val cursor =
        when (node.opt("hasMore")) {
            true -> node.nativeText("nextCursor").takeIf { it.isNotBlank() && it.length <= 4096 && it != previous } ?: invalidProject()
            false, null -> null
            else -> invalidProject()
        }
    return ProjectSessionPage(ids, cursor)
}

internal suspend fun NativeGateway.readProjectSessions(
    project: MobileProject,
    cursor: String?,
): ProjectSessionPage {
    val params = JSONObject().put("project_id", project.id).put("limit", DIRECTORY_LIMIT).put("cursor", cursor)
    val data = callProfile(project.profile, "projects.project_sessions", params)
    return mobileProjectSessions(project.profile, project.id, data, cursor)
}
