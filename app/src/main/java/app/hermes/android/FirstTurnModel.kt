package app.hermes.android

import kotlinx.coroutines.CancellationException
import org.json.JSONObject

/** A new private chat has no session to mutate. Only use fields the selected authority advertises. */
internal data class FirstTurnCapabilities(
    val model: Boolean = false,
    val reasoning: Boolean = false,
)

internal fun JSONObject.firstTurnCapabilities(): FirstTurnCapabilities {
    val launch = optJSONObject("session_create") ?: return FirstTurnCapabilities()

    fun strings(key: String): Set<String> {
        val values = launch.optJSONArray(key) ?: return emptySet()
        return (0 until values.length()).mapNotNull { values.opt(it) as? String }.toSet()
    }
    val fields = strings("parameters")
    if ("cli" !in strings("sources") || !fields.containsAll(listOf("request_id", "model", "provider"))) {
        return FirstTurnCapabilities()
    }
    return FirstTurnCapabilities(true, "reasoning" in fields)
}

internal class FirstTurnMismatch(
    message: String = "新会话未确认所选模型或思考等级，原稿已保留",
) : ApiException(message)

private val providerId = Regex("[A-Za-z0-9][A-Za-z0-9._:+-]{0,99}")

/** No endpoint, credentials, profile config or confirmation data can be copied from a model row. */
internal data class FirstTurnModel(
    val profile: String,
    val provider: String,
    val model: String,
    val effort: String? = null,
) {
    val valid: Boolean get() = nativeProfileName.matches(profile) && validFields

    // The gateway binds the profile separately after checking the request fields.
    val validFields: Boolean get() =
        providerId.matches(provider) &&
            model.isNotBlank() &&
            model == model.trim() &&
            model.none(Char::isISOControl) &&
            model.codePointCount(0, model.length) <= 200 &&
            "://" !in model &&
            (effort == null || effort in sessionReasoningEfforts)

    fun allowed(
        owner: String,
        caps: FirstTurnCapabilities,
        catalog: ModelCatalogSnapshot?,
    ): Boolean =
        valid &&
            profile == owner &&
            caps.model &&
            catalog != null &&
            catalog.offers(provider, model) &&
            (effort == null || caps.reasoning && effort in catalog.effortsFor(provider, model, defaultWhenSilent = true))

    fun writeTo(params: JSONObject) {
        if (!valid) throw FirstTurnMismatch("请重新选择模型，原稿已保留")
        params.put("provider", provider).put("model", model)
        if (effort != null) params.put("reasoning", effort)
    }

    suspend fun checkForCreate(
        owner: String,
        contract: NativeChatContract,
        read: suspend (String, JSONObject) -> JSONObject,
    ) {
        if (!valid || profile != owner || contract != NativeChatContract.SessionAuthority) throw FirstTurnMismatch()
        try {
            val caps = read("runtime.describe", JSONObject()).firstTurnCapabilities()
            if (!caps.model || (effort != null && !caps.reasoning)) throw FirstTurnMismatch()
            val catalog =
                projectDesensitizedModelCatalog(
                    read("model.options", JSONObject().put("include_unconfigured", false)),
                    owner,
                )
            if (!allowed(owner, caps, catalog)) throw FirstTurnMismatch("所选模型或思考等级已不可用，请重新选择")
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: ApiException) {
            if (error is FirstTurnMismatch || error.httpCode == 401) throw error
            throw FirstTurnMismatch("无法加载模型目录，请刷新后重试")
        }
    }

    fun verify(attached: NativeAttachment) {
        val info = attached.snapshot.optJSONObject("info") ?: throw FirstTurnMismatch()
        if (info.has("profile_name") && !info.isNull("profile_name") && info.opt("profile_name") != profile) throw FirstTurnMismatch()
        if (!valid ||
            attached.contract != NativeChatContract.SessionAuthority ||
            info.opt("model") != model ||
            !provider.equals(info.opt("provider") as? String, ignoreCase=true)
        ) {
            throw FirstTurnMismatch()
        }
        if (effort == null) return
        val wire = if (effort == "none") "" else effort
        if (info.opt("reasoning_effort") != effort || info.has("reasoning_effort_wire") && info.opt("reasoning_effort_wire") != wire) {
            throw FirstTurnMismatch()
        }
    }

    override fun toString() = "FirstTurnModel"

    companion object {
        fun decode(row: JSONObject): FirstTurnModel {
            val effort = if (!row.has("reasoning")) null else row.opt("reasoning") as? String ?: ""
            return FirstTurnModel(
                row.opt("profile") as? String ?: "",
                row.opt("provider") as? String ?: "",
                row.opt("model") as? String ?: "",
                effort,
            )
        }
    }
}

internal fun JSONObject.writeFirstTurn(choice: FirstTurnModel?) {
    if (choice == null) return
    val record = JSONObject()
    if (choice.valid) {
        record.put("profile", choice.profile)
        choice.writeTo(record)
    }
    put("firstTurn", record)
}

internal fun JSONObject.readFirstTurn(): FirstTurnModel? {
    if (!has("firstTurn")) return null
    val row = optJSONObject("firstTurn") ?: JSONObject()
    val result = FirstTurnModel.decode(row)
    // Never downgrade a damaged explicit choice to a default-provider submission.
    return if (result.valid) result else FirstTurnModel("", "", "")
}

internal fun firstTurnParameters(
    profile: String,
    caps: FirstTurnCapabilities,
    catalog: ModelCatalogSnapshot?,
    chosen: FirstTurnModel?,
    optimisticSnapshot: LastKnownModelSnapshot? = null,
    probing: Boolean = false,
): SessionParameterState {
    if (chosen == null && catalog == null && optimisticSnapshot != null) {
        val efforts = optimisticSnapshot.supportedEfforts
        return SessionParameterState(
            visible = true,
            model = optimisticSnapshot.model,
            provider = optimisticSnapshot.provider,
            reasoningEffort = optimisticSnapshot.reasoningEffort?.takeIf { it in efforts },
            supportedReasoningEfforts = efforts,
            canSwitchReasoning = efforts.isNotEmpty(),
            reasoningIssue = null,
            canSwitchModel = false,
            modelIssue = null,
        )
    }
    if (chosen == null && catalog == null && probing) {
        return SessionParameterState(
            visible = true,
            model = "",
            provider = "",
            reasoningEffort = null,
            supportedReasoningEfforts = emptyList(),
            canSwitchReasoning = false,
            reasoningIssue = null,
            canSwitchModel = false,
            modelIssue = null,
        )
    }
    val selected = chosen ?: catalog?.let { FirstTurnModel(profile, it.currentProvider, it.currentModel) }
    val allowed = selected?.allowed(profile, caps, catalog) == true
    val model = selected?.takeIf { it.valid && it.profile == profile }
    val levels =
        if (allowed && caps.reasoning && model != null) {
            catalog?.effortsFor(model.provider, model.model, defaultWhenSilent = true).orEmpty()
        } else {
            emptyList()
        }
    // The profile default can include a model-specific override. It does not describe another route.
    val inherited =
        catalog
            ?.takeIf {
                model != null && model.provider.equals(it.currentProvider, ignoreCase = true) && model.model == it.currentModel
            }?.defaultReasoningEffort
    return SessionParameterState(
        visible = true,
        model = model?.model ?: if (chosen != null) "重选模型" else "跟随 Bot",
        provider = model?.provider.orEmpty(),
        reasoningEffort = (chosen?.effort ?: inherited)?.takeIf { it in levels },
        supportedReasoningEfforts = levels,
        canSwitchReasoning = levels.isNotEmpty(),
        reasoningIssue =
            when {
                !caps.reasoning -> ControlIssue.Unsupported
                catalog == null -> null
                levels.isEmpty() -> ControlIssue.Model
                else -> null
            },
        canSwitchModel = caps.model,
        modelIssue = if (caps.model) null else ControlIssue.Unsupported,
    )
}
