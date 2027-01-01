package app.hermes.android

import android.content.SharedPreferences
import android.content.res.Resources
import okio.ByteString.Companion.encodeUtf8
import org.json.JSONArray
import org.json.JSONObject

internal class ProjectOpeningError(
    message: String,
) : ApiException(message, maybeAccepted = false)

/** Attached to the first turn only. A damaged checkpoint must never become an ordinary chat. */
internal data class ProjectPlacement(
    val profile: String,
    val id: String,
    val path: String?,
) {
    val valid: Boolean get() =
        nativeProfileName.matches(profile) &&
            ProjectMembership.validId(id) &&
            id != "__no_project__" &&
            (path == null || projectDirectoryPath(path))

    fun encode(): JSONObject = JSONObject().put("profile", profile).put("id", id).put("cwd", path ?: JSONObject.NULL)

    fun matches(
        owner: String,
        attached: NativeAttachment,
    ): Boolean {
        if (!valid || profile != owner) return false
        val result = attached.snapshot
        val info = result.optJSONObject("info") ?: return false
        if (info.has("profile_name") && !info.isNull("profile_name") && info.opt("profile_name") != owner) return false
        if (path != null && info.opt("cwd") != path) return false
        if (attached.contract == NativeChatContract.PlainDesktop &&
            (path == null || info.optJSONObject("project")?.opt("id") != id)
        ) {
            return false
        }
        // Never append the first draft to a previously used or currently occupied conversation.
        if (result.has("running") && result.opt("running") != false) return false
        if (result.has("message_count") && result.nativeInteger("message_count") != 0L) return false
        return listOf("messages", "pending", "prompts").all { !result.has(it) || result.optJSONArray(it)?.length() == 0 }
    }

    override fun toString() = "ProjectPlacement"

    companion object {
        fun decode(parent: JSONObject): ProjectPlacement? {
            if (!parent.has("placement")) return null
            val row = parent.optJSONObject("placement")
            if (row == null || !row.has("cwd")) return ProjectPlacement("", "", null)
            return ProjectPlacement(row.nativeText("profile"), row.nativeText("id"), if (row.isNull("cwd")) null else row.nativeText("cwd"))
        }
    }
}

internal data class ProjectCreation(
    val contract: NativeChatContract,
    val request: String,
    val session: String? = null,
    val firstTurn: FirstTurnModel? = null,
    val modelDeclined: Boolean = false,
) {
    fun encode(): String =
        JSONObject()
            .put("contract", contract.name)
            .put("request", request)
            .put("session", session)
            .apply { writeFirstTurn(firstTurn) }
            .apply { if (modelDeclined) put("modelDeclined", true) }
            .toString()

    override fun toString() = "ProjectCreation"
}

/** An editor is scoped to an account (its preference file), Bot, project incarnation and chosen path. */
internal data class ProjectOpening(
    val project: ProjectRecord,
    val folder: ProjectFolder?,
    val grant: Long,
    val authentication: Long,
) {
    val placement = ProjectPlacement(project.profile, project.id, folder?.path)
    val slot: String =
        "project:" +
            JSONArray(listOf(project.profile, project.id, project.slug, project.createdAt, folder?.path))
                .toString()
                .encodeUtf8()
                .sha256()
                .hex()
    val reservation get() = "mo_project_create:$slot"

    init {
        require(placement.valid && accepts(project))
    }

    fun accepts(current: ProjectRecord?): Boolean =
        current != null &&
            !current.archived &&
            project.sameIdentity(current) &&
            (if (folder == null) current.folders.isEmpty() else folder in current.folders)

    fun canCreate(contract: NativeChatContract): Boolean = contract == NativeChatContract.SessionAuthority || folder != null

    fun createParams(
        contract: NativeChatContract,
        request: String,
    ): JSONObject {
        require(canCreate(contract))
        return ordinaryCreateParams(contract, request).apply {
            if (contract == NativeChatContract.SessionAuthority) put("project_id", project.id)
            folder?.let { put("cwd", it.path).put("cwd_explicit", true) }
        }
    }

    private fun load(prefs: SharedPreferences): ProjectCreation? {
        if (!prefs.contains(reservation)) return null
        return runCatching {
            val obj = JSONObject(prefs.getString(reservation, null) ?: error("missing"))
            val sid = if (obj.has("session")) obj.nativeText("session") else null
            require(sid == null || validatePhysicalSessionIdForMutation(sid) == null)
            val request = obj.nativeText("request")
            require(Regex("[0-9a-f]{32}").matches(request))
            val pick = obj.readFirstTurn()
            val declined = obj.opt("modelDeclined") == true
            require(!declined || (pick?.valid == true && sid != null))
            ProjectCreation(NativeChatContract.valueOf(obj.nativeText("contract")), request, sid, pick, declined)
        }.getOrNull() ?: throw ProjectOpeningError("本地建聊记录不完整，请先核对项目会话")
    }

    private fun save(
        prefs: SharedPreferences,
        next: ProjectCreation?,
    ) {
        if (!prefs.commitOrRestore(mapOf(reservation to next?.encode()))) {
            throw ProjectOpeningError("无法保存建聊记录，原稿已保留")
        }
    }

    /** Only the authority contract promises a durable request ID. A legacy lost reply is ambiguous. */
    fun reserve(
        prefs: SharedPreferences,
        contract: NativeChatContract,
        firstTurn: FirstTurnModel? = null,
        resources: Resources,
        locale: HermesLocale,
    ): ProjectCreation =
        synchronized(prefs) {
            if (!canCreate(contract)) throw ProjectOpeningError("此连接需先为项目关联工作目录")
            if (firstTurn != null &&
                (!firstTurn.valid || firstTurn.profile != project.profile || contract != NativeChatContract.SessionAuthority)
            ) {
                throw ProjectOpeningError("请重新选择项目会话模型，原稿已保留")
            }
            val prior = load(prefs)
            if (prior == null || prior.modelDeclined && prior.firstTurn != firstTurn && prior.contract == contract) {
                ProjectCreation(contract, Api.newIdempotencyKey(), firstTurn = firstTurn).also { save(prefs, it) }
            } else {
                if (prior.contract != contract) throw ProjectOpeningError("聊天接口已变化，请先核对项目会话")
                if (prior.firstTurn != firstTurn) {
                    val previous =
                        prior.firstTurn?.let {
                            val effort = it.effort?.let { e -> " · " + reasoningEffortLabel(e, resources, locale) }
                            it.model + effort.orEmpty()
                        } ?: "跟随 Bot"
                    throw ProjectOpeningError("上次建聊尚未核对，请先恢复「$previous」再重试")
                }
                if (prior.session == null && contract == NativeChatContract.PlainDesktop) {
                    throw ProjectOpeningError("上次建聊结果未知，请先核对项目会话")
                }
                prior
            }
        }

    fun remember(
        prefs: SharedPreferences,
        attempt: ProjectCreation,
        reply: NativeAttachment,
    ) = synchronized(prefs) {
        if (reply.contract != attempt.contract ||
            load(prefs) != attempt ||
            validatePhysicalSessionIdForMutation(reply.resumeSessionId) != null ||
            validatePhysicalSessionIdForMutation(reply.storedSessionId) != null ||
            (attempt.session != null && attempt.session != reply.resumeSessionId)
        ) {
            throw ProjectOpeningError("会话标识不一致，原稿已保留")
        }
        if (attempt.session == null) save(prefs, attempt.copy(session = reply.resumeSessionId))
    }

    /** Called only after the project, path and empty session have all been confirmed.
     * Retrying the same selection resumes its receipt. Changing an explicitly refused
     * selection may start afresh. An unknown creation outcome must still be resolved first.
     */
    fun verifyReservedModel(
        prefs: SharedPreferences,
        attempt: ProjectCreation,
        reply: NativeAttachment,
    ) {
        val pick = attempt.firstTurn ?: return
        val bound = attempt.copy(session = reply.resumeSessionId)
        try {
            pick.verify(reply)
        } catch (mismatch: FirstTurnMismatch) {
            synchronized(prefs) {
                if (load(prefs) == bound && !bound.modelDeclined) save(prefs, bound.copy(modelDeclined = true))
            }
            throw mismatch
        }
        synchronized(prefs) {
            if (load(prefs) != bound) throw ProjectOpeningError("建聊记录已变化，原稿已保留")
            if (bound.modelDeclined) save(prefs, bound.copy(modelDeclined = false))
        }
    }

    fun refused(
        prefs: SharedPreferences,
        attempt: ProjectCreation,
    ) = synchronized(prefs) {
        if (attempt.session == null && load(prefs) == attempt) save(prefs, null)
    }

    override fun toString() = "ProjectOpening"
}
