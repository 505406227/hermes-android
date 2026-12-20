package app.hermes.android

import org.json.JSONArray
import org.json.JSONObject

internal val projectWriteMethods =
    setOf(
        "projects.create",
        "projects.update",
        "projects.archive",
        "projects.add_folder",
        "projects.set_primary",
        "projects.remove_folder",
        "projects.set_agents",
    )

/** A single UI choice, bound to one Bot and the complete record the person saw. No delete or set_active. */
internal class ProjectChange private constructor(
    val profile: String,
    val before: ProjectRecord?,
    val method: String,
    val fields: ProjectFields,
    val path: String = "",
    private val label: String = "",
    val sharing: ProjectSharing? = null,
) {
    init {
        require(nativeProfileName.matches(profile) && method in projectWriteMethods)
        require(fields.valid())
        require(path.isEmpty() || projectDirectoryPath(path))
        require(label.none(Char::isISOControl))
        require((before == null) == (method == "projects.create"))
        require((sharing != null) == (method == "projects.set_agents"))
        if (sharing != null) require(before?.agents == sharing.original)
        if (before != null) {
            require(before.profile == profile && (!before.archived || method == "projects.archive"))
            require(ProjectMembership.validId(before.id) && before.id != "__no_project__")
        }
    }

    fun params(): JSONObject =
        JSONObject().apply {
            if (before != null) put("id", before.id)
            when (method) {
                "projects.create", "projects.update" -> {
                    val previous = before?.fields
                    if (fields.name != previous?.name) put("name", fields.name)
                    if (fields.icon != previous?.icon.orEmpty()) put("icon", fields.icon)
                    if (fields.description != previous?.description.orEmpty()) put("description", fields.description)
                    if (fields.color != previous?.color.orEmpty()) put("color", fields.color)
                    if (path.isNotEmpty()) put("folders", JSONArray().put(path))
                }
                "projects.archive" -> put("restore", requireNotNull(before).archived)
                "projects.add_folder" -> {
                    put("path", path)
                    if (label.isNotBlank()) put("label", label)
                }
                "projects.remove_folder", "projects.set_primary" -> put("path", path)
                "projects.set_agents" -> put("agents", JSONArray(requireNotNull(sharing).members))
            }
        }

    fun accepts(
        sentMethod: String,
        body: JSONObject,
    ): Boolean {
        if (method != sentMethod) return false
        val expected = params()
        if (expected.length() != body.length()) return false
        return expected.keys().asSequence().all { key ->
            if (key == "agents") {
                sharing?.exact(body.optJSONArray(key)) == true
            } else if (key == "folders") {
                val folders = body.optJSONArray(key)
                folders?.length() == 1 && folders.opt(0) == path
            } else {
                expected.opt(key) == body.opt(key)
            }
        }
    }

    fun matches(after: ProjectRecord): Boolean {
        if (after.profile != profile || fields != after.fields) return false
        if (before == null) {
            return !after.archived && if (path.isEmpty()) after.folders.isEmpty() else after.folders.singleOrNull()?.path == path
        }
        if (!before.sameIdentity(after)) return false
        if (sharing != null) return before.copy(agents = sharing.members) == after
        if (before.agents != after.agents) return false
        val archive = method == "projects.archive"
        if ((before.archived != after.archived) != archive) return false
        if (method == "projects.update" || archive) return before.folders == after.folders
        val expectedPrimary =
            when (method) {
                "projects.set_primary" -> path
                "projects.add_folder" -> before.primary?.path ?: path
                "projects.remove_folder" -> before.primary?.path?.takeUnless { it == path }
                else -> return false
            }
        if (expectedPrimary != null && after.primary?.path != expectedPrimary) return false
        // A removed primary can be replaced by any existing folder selected by the host.
        val retained = if (method == "projects.remove_folder") before.folders.filterNot { it.path == path } else before.folders
        val additions = if (method == "projects.add_folder") 1 else 0
        if (retained.size + additions != after.folders.size) return false
        val byPath = after.folders.associateBy { it.path }
        if (additions == 1 && byPath[path]?.label != label) return false
        return retained.all { original ->
            byPath[original.path]?.copy(primary = original.primary) == original
        }
    }

    override fun toString(): String = "ProjectChange($method)"

    companion object {
        fun create(
            profile: String,
            fields: ProjectFields,
            path: String = "",
        ) = ProjectChange(profile, null, "projects.create", fields.normalized(), path)

        fun update(
            project: ProjectRecord,
            fields: ProjectFields,
        ): ProjectChange {
            val next = fields.normalized()
            require(next != project.fields)
            return ProjectChange(project.profile, project, "projects.update", next)
        }

        fun archive(project: ProjectRecord) = ProjectChange(project.profile, project, "projects.archive", project.fields)

        fun share(
            project: ProjectRecord,
            sharing: ProjectSharing,
        ) = ProjectChange(project.profile, project, "projects.set_agents", project.fields, sharing = sharing)

        fun add(
            project: ProjectRecord,
            path: String,
            label: String,
        ): ProjectChange {
            require(path.isNotEmpty() && project.folders.none { it.path == path })
            return ProjectChange(project.profile, project, "projects.add_folder", project.fields, path, label.trim())
        }

        fun makePrimary(
            project: ProjectRecord,
            path: String,
        ): ProjectChange {
            require(project.folders.any { it.path == path && !it.primary })
            return ProjectChange(project.profile, project, "projects.set_primary", project.fields, path)
        }

        fun remove(
            project: ProjectRecord,
            path: String,
        ): ProjectChange {
            require(project.folders.any { it.path == path })
            return ProjectChange(project.profile, project, "projects.remove_folder", project.fields, path)
        }
    }
}
