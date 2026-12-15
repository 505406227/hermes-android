package app.hermes.android

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

internal enum class ProjectKind { Saved, Repository, Unassigned }

internal data class ProjectListing(
    val project: MobileProject,
    val lastActivity: Long = 0L,
    val previewIds: Set<String> = emptySet(),
    val count: Int? = null,
) {
    override fun toString(): String = "ProjectListing(kind=${project.kind})"
}

internal class ProjectCatalog(
    val entries: List<ProjectListing>,
    val incomplete: Boolean,
)

private const val UNASSIGNED = "__no_project__"

private fun checkTree(condition: Boolean) {
    if (!condition) throw ApiException("项目目录不完整，请刷新核对")
}

/** Only projects.list can establish a writable project. Tree rows also include synthetic, read-only buckets. */
internal fun projectListings(
    owner: String,
    saved: List<MobileProject>,
    tree: JSONObject,
): List<ProjectListing> {
    checkTree(sameProjectProfile(tree, owner) && saved.all { it.profile == owner && it.kind == ProjectKind.Saved })
    val byId = saved.associateBy(MobileProject::id)
    val seen = hashSetOf<String>()
    val entries =
        tree.projectRows("projects").map { node ->
            val id = node.nativeText("id")
            val auto = node.opt("isAuto") == true
            val unassigned = node.opt("isNoProject") == true
            checkTree(id.isNotBlank() && id.length <= 4096 && id.none(Char::isISOControl) && seen.add(id))
            checkTree(!auto || !unassigned)
            checkTree(unassigned == (id == UNASSIGNED))
            val savedProject = byId[id]
            val project =
                when {
                    savedProject != null -> {
                        checkTree(!auto && !unassigned && !savedProject.archived)
                        savedProject
                    }
                    unassigned -> MobileProject(owner, id, "未归属", false, "", emptyList(), ProjectKind.Unassigned)
                    auto -> {
                        val label = node.nativeText("label")
                        checkTree(label.isNotBlank())
                        MobileProject(owner, id, label, false, "", emptyList(), ProjectKind.Repository)
                    }
                    else -> throw ApiException("项目列表已有变化，请刷新")
                }
            val ids =
                (node.projectRows("previewSessions", optional = true) + node.projectRows("shelfSessions", optional = true))
                    .mapTo(linkedSetOf()) { row ->
                        val sid = row.nativeText("id")
                        checkTree(sid.isNotBlank())
                        profileSessionKey(owner, sid)
                    }
            val count = node.nativeInteger("sessionCount")?.takeIf { it == ids.size.toLong() && node.opt("hasMore") == false }
            ProjectListing(project, node.directoryTime("lastActive") ?: 0L, ids, count?.toInt())
        }
    return (entries + saved.filterNot { it.id in seen }.map { ProjectListing(it) }).orderedProjects()
}

internal fun List<ProjectListing>.orderedProjects(): List<ProjectListing> =
    sortedWith(
        compareBy<ProjectListing> { it.project.kind == ProjectKind.Unassigned }
            .thenByDescending { it.lastActivity }
            .thenBy { it.project.name }
            .thenBy { it.project.profile },
    )

internal suspend fun NativeGateway.readProjectCatalog(
    profile: String,
    showSaved: (List<ProjectListing>) -> Unit,
    canReadTree: () -> Boolean,
): ProjectCatalog {
    val saved = mobileProjects(profile, callProfile(profile, "projects.list"))
    val fallback = saved.map { ProjectListing(it) }
    currentCoroutineContext().ensureActive()
    showSaved(fallback)
    if (!canReadTree()) return ProjectCatalog(fallback, false)
    return try {
        val params = JSONObject().put("per_project_limit", 3).put("session_limit", 2000)
        val tree =
            withTimeoutOrNull(8_000L) { callProfile(profile, "projects.tree", params) }
                ?: return ProjectCatalog(fallback, true)
        if (canReadTree()) ProjectCatalog(projectListings(profile, saved, tree), false) else ProjectCatalog(fallback, false)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (e: Exception) {
        if (e is ApiException && e.httpCode == 401) throw e
        ProjectCatalog(fallback, !(e is NativeGatewayRpcException && e.code == -32601))
    }
}
