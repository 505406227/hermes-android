package app.hermes.android

import org.json.JSONArray
import org.json.JSONObject

/** v1.0.8 _load_project returns the entire canonical project_agents set. Never infer it
 * from the visible project cards: those are filtered separately for each profile. */
internal fun JSONObject.completeProjectAgents(): List<String>? {
    val names = optJSONArray("agents") ?: return null
    if (names.length() == 0 || !hasWholeProjectList()) return null
    val members = List(names.length()) { names.opt(it) as? String ?: return null }
    if (members.any { !nativeProfileName.matches(it) } ||
        members.distinct().size != members.size
    ) {
        return null
    }
    return members.sorted()
}

internal fun JSONObject.hasWholeProjectList(): Boolean =
    listOf("truncated", "partial", "agents_truncated", "has_more").none {
        has(it) &&
            opt(it) != false
    } &&
        (!has("agents_complete") || opt("agents_complete") == true) &&
        (isNull("next_cursor") || opt("next_cursor") == "")

/** Confirmed grants cover both sides of the diff, including a Bot whose access is to be removed. */
internal class ProjectSharing private constructor(
    val original: List<String>,
    val members: List<String>,
    val grants: Map<String, Long>,
) {
    val added = members - original.toSet()
    val removed = original - members.toSet()

    fun visibleFrom(owner: String) = owner.takeIf { it in members } ?: members.first()

    fun permits(current: Map<String, Long>): Boolean =
        grants.all { (name, grant) ->
            current[name] ==
                grant
        }

    fun exact(value: JSONArray?): Boolean =
        value != null &&
            value.length() == members.size &&
            members.indices.all { value.opt(it) == members[it] }

    override fun toString() = "ProjectSharing(added=${added.size}, removed=${removed.size})"

    companion object {
        fun review(
            record: ProjectRecord,
            selected: List<String>,
            grants: Map<String, Long>,
        ): ProjectSharing? {
            val original = record.agents ?: return null
            if (record.archived ||
                record.profile !in original ||
                selected.isEmpty() ||
                selected.distinct().size != selected.size ||
                original.distinct().size != original.size ||
                selected.sorted() == original.sorted()
            ) {
                return null
            }
            val affected = (original + selected).toSet()
            if (affected.any { !nativeProfileName.matches(it) || grants[it] == null }) return null
            return ProjectSharing(
                original.sorted(),
                selected.sorted(),
                affected.associateWith(grants::getValue),
            )
        }
    }
}
