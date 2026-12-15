package app.hermes.android

import org.json.JSONObject

/** Hermes stores automatic placement as null, detached as the empty string, and an explicit assignment as the project ID. */
internal sealed interface ProjectMembership {
    data object Auto : ProjectMembership

    data object Detached : ProjectMembership

    data class Assigned(
        val projectId: String,
    ) : ProjectMembership {
        init {
            require(validId(projectId))
        }

        override fun toString(): String = "Assigned"
    }

    fun wire(): JSONObject =
        when (this) {
            Auto -> JSONObject().put("state", "auto")
            Detached -> JSONObject().put("state", "detached")
            is Assigned -> JSONObject().put("state", "assigned").put("project_id", projectId)
        }

    companion object {
        fun validId(id: String): Boolean = id.length in 1..256 && id == id.trim() && id.none(Char::isISOControl)

        fun stored(row: JSONObject): ProjectMembership? =
            when (val id = row.opt("project_id")) {
                null -> null
                JSONObject.NULL -> Auto
                "" -> Detached
                is String -> id.takeIf(::validId)?.let(::Assigned)
                else -> null
            }

        fun parse(wire: JSONObject?): ProjectMembership? {
            if (wire == null) return null
            return when (wire.opt("state")) {
                "assigned" -> if (wire.length() == 2) stored(wire) as? Assigned else null
                "auto" -> Auto.takeIf { wire.length() == 1 }
                "detached" -> Detached.takeIf { wire.length() == 1 }
                else -> null
            }
        }
    }
}
