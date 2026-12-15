package app.hermes.android

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.Response
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

private val unavailableIds = setOf("default", "current", "all")

internal fun suggestBotId(title: String): String =
    title
        .lowercase()
        .replace(Regex("[^a-z0-9_-]+"), "-")
        .trimStart('-', '_')
        .take(64)
        .trimEnd('-', '_')
        .takeUnless { it in unavailableIds }
        .orEmpty()

internal data class BotCreation(
    val source: String,
    val id: String,
    val title: String,
    val description: String = "",
    val soul: String = "",
    val model: String = "",
    val provider: String = "",
    val approval: BotApprovalMode? = null,
    val follow: Boolean = false,
) {
    fun problem(directory: NativeProfileDirectory): String? =
        when {
            directory.defaultProfile != source || source !in directory.profiles -> "创建来源已变更，请重新核对。"
            title.isBlank() -> "请填写显示名称。"
            !nativeProfileName.matches(id) -> "ID 使用 1 到 64 位小写字母、数字、连字符或下划线，以字母或数字开头。"
            id in unavailableIds -> "这是保留名称，请更换 ID。"
            id in directory.profiles -> "此 ID 已存在，请选择其他 ID。"
            model.isBlank() != provider.isBlank() -> "请同时填写模型和服务商，或同时留空。"
            follow && approval == null -> "请先确认默认审批模式。"
            else -> null
        }

    fun confirmation(): String =
        buildString {
            append("创建「$title」  @$id\n\n")
            append("服务器可能沿用启动配置的模型凭据、默认模型和语音设置，也可能共用根账号的登录。当前站点默认 Bot 为 @$source。")
            append("新 Bot 使用这些服务时，可能消耗同一账号的额度。\n\n")
            append("手机不会取回密钥。本次不克隆其他 Bot、渠道或聊天记录。\n")
            append("审批设置  ")
            append(if (follow) "跟随默认 · " else "")
            append(approval?.label ?: "保留服务器设置")
            if (model.isNotBlank()) append("\n默认模型  $provider / $model")
        }

    override fun toString(): String = "BotCreation(redacted)"
}

internal data class BotCreationReceipt(
    val warningCount: Int,
)

/** Android uses the authenticated Dashboard, never the private runner ticket channel. */
internal class DashboardBotCreator(
    private val api: Api,
) {
    private val owner = api.identity
    private val http =
        api.authenticatedHttpClient
            .newBuilder()
            .retryOnConnectionFailure(false)
            .callTimeout(60, TimeUnit.SECONDS)
            .build()
    private var verified = false
    var denied = false
        private set

    suspend fun verify(): Boolean {
        if (denied || owner == null || api.identity != owner) return false
        verified = false
        val account = api.capabilities.accountInfo()
        verified = account?.authenticated == true && account.subject == owner.userId && api.identity == owner
        return verified
    }

    suspend fun submit(spec: BotCreation): BotCreationReceipt {
        if (denied || !verified || owner == null || owner != api.identity) throw ApiException("请先核对当前账号", 403)
        require(spec.problem(NativeProfileDirectory(spec.source, listOf(spec.source))) == null)
        val json = JSONObject().put("name", spec.id)
        if (spec.description.isNotBlank()) json.put("description", spec.description)
        if (spec.soul.isNotBlank()) json.put("soul", spec.soul)
        // The creation endpoint can validate the selection against the launching
        // profile's catalog. Its named providers need not exist in a new profile.
        if (spec.model.isNotBlank()) {
            json.put("model", spec.model.trim())
            json.put("provider", spec.provider.trim())
        }
        val request =
            Request
                .Builder()
                .url(requireNotNull(api.origin.resolve("/api/profiles")))
                .header("Accept", "application/json")
                .post(OneShotRequestBody(json.toString().encodeToByteArray(), "application/json".toMediaType()))
                .tag(NativeWriteGuard::class.java, NativeWriteGuard { check(api.identity == owner) })
                .build()
        return try {
            awaitReceipt(request, spec.id)
        } catch (failure: ApiException) {
            if (failure.httpCode in listOf(403, 404, 405)) denied = true
            throw failure
        }
    }

    private suspend fun awaitReceipt(
        request: Request,
        id: String,
    ): BotCreationReceipt =
        suspendCancellableCoroutine { continuation ->
            val call = http.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(
                object : Callback {
                    override fun onFailure(
                        call: Call,
                        e: IOException,
                    ) = continuation.resumeWith(Result.failure(uncertain()))

                    override fun onResponse(
                        call: Call,
                        response: Response,
                    ) {
                        val receipt =
                            runCatching {
                                response.use {
                                    when (it.code) {
                                        401 -> throw ApiException("请重新登录。", 401)
                                        403 -> throw ApiException("当前账号不能创建 Bot。", 403)
                                        404, 405 -> throw ApiException("此服务器不支持创建 Bot。", it.code)
                                        400, 409, 422 -> throw ApiException("未创建，请核对 ID 是否保留或已被使用。", it.code)
                                    }
                                    if (!it.isSuccessful || owner != api.identity) throw uncertain()
                                    val data =
                                        try {
                                            it.readCapabilityJson() as? JSONObject
                                        } catch (_: Exception) {
                                            null
                                        } ?: throw uncertain()
                                    if (data.opt("ok") != true || data.opt("name") != id) throw uncertain()
                                    // The receipt may contain host paths and unrestricted warnings. Keep only their count.
                                    BotCreationReceipt(data.optJSONArray("warnings")?.length() ?: 0)
                                }
                            }
                        continuation.resumeWith(receipt)
                    }
                },
            )
        }

    private fun uncertain() = ApiException("没有收到可核对的创建回执。", maybeAccepted = true)
}

internal enum class BotSetupPart(
    val label: String,
) {
    Profile("资料"),
    Title("显示名称"),
    Description("简介"),
    Soul("角色设定"),
    Model("默认模型"),
    Approval("审批模式"),
}

internal data class BotCreationResult(
    val spec: BotCreation,
    val receipt: BotCreationReceipt?,
    val visible: Boolean,
    val failures: Set<BotSetupPart> = emptySet(),
    val modelConfirmation: String? = null,
) {
    val confirmed: Boolean get() = receipt != null
}

/** Only a matching success receipt permits follow-up changes. Retrying never calls create again. */
internal class BotProvisioner(
    private val store: BotProfileStore,
    private val prefs: BotProfilePreferences,
    private val submit: suspend (BotCreation) -> BotCreationReceipt,
) {
    private var busy = false
    private var latest: BotCreationResult? = null
    private var baseline: BotProfileDetails? = null
    private var creationGrant: Long? = null

    private suspend fun runOnce(operation: suspend () -> BotCreationResult): BotCreationResult {
        if (busy) throw BotProfileProblem("正在核对创建结果。")
        busy = true
        try {
            return operation().also { latest = it }
        } finally {
            busy = false
        }
    }

    suspend fun clearUnresolvedAfterReview(id: String) {
        if (busy) throw BotProfileProblem("正在核对创建结果。")
        if (!prefs.hasUnconfirmedCreation(id)) return
        busy = true
        try {
            if (id in store.freshDirectory().profiles) throw BotProfileProblem("名单里已有 @$id，请前往 Bot 管理核对资料。")
            prefs.markBotCreation(id, false)
            latest = null
        } finally {
            busy = false
        }
    }

    suspend fun create(spec: BotCreation): BotCreationResult =
        runOnce {
            spec.problem(store.freshDirectory())?.let { throw BotProfileProblem(it) }
            if (prefs.hasUnconfirmedCreation(spec.id)) throw BotProfileProblem("上次创建结果尚未核对，请先刷新 Bot 名单。")
            if (spec.follow && prefs.approvalDefaults().mode != spec.approval) throw BotProfileProblem("默认审批模式已更改，请重新确认。")
            prefs.markBotCreation(spec.id, true)
            val receipt =
                try {
                    submit(spec)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: ApiException) {
                    if (!error.maybeAccepted) {
                        prefs.markBotCreation(spec.id, false)
                        throw error
                    }
                    null
                } catch (_: Exception) {
                    null
                }
            baseline = null
            creationGrant = null
            val result = BotCreationResult(spec, receipt, visible = false, failures = setOf(BotSetupPart.Profile))
            complete(result, false)
        }

    suspend fun retry(result: BotCreationResult): BotCreationResult =
        runOnce {
            require(result === latest)
            complete(result, false)
        }

    suspend fun confirmModel(result: BotCreationResult): BotCreationResult =
        runOnce {
            require(result === latest && result.confirmed && result.modelConfirmation != null)
            complete(result, true)
        }

    private suspend fun complete(
        result: BotCreationResult,
        confirmModelOnly: Boolean,
    ): BotCreationResult {
        val spec = result.spec
        val id = spec.id
        val visible =
            try {
                id in store.freshDirectory().profiles
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                false
            }
        if (!result.confirmed) return result.copy(visible = visible)
        if (!visible) return result.copy(visible = false)
        prefs.markBotCreation(id, false)
        val grant = store.profileGrant(id)
        if (creationGrant != null && creationGrant != grant) throw BotProfileProblem("此 ID 的可用状态已变化，请到资料页核对。")
        creationGrant = grant
        val all = BotSetupPart.Profile in result.failures
        val pending = result.failures.toMutableSet()
        var confirmation = result.modelConfirmation
        if (baseline == null) {
            try {
                baseline = store.reload(id)
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                return result.copy(visible = true)
            }
        }
        val original = checkNotNull(baseline)
        pending.remove(BotSetupPart.Profile)

        suspend fun apply(
            part: BotSetupPart,
            write: suspend () -> Unit,
        ) {
            if (confirmModelOnly && part != BotSetupPart.Model) return
            if (!confirmModelOnly && !all && part !in pending) return
            try {
                if (store.profileGrant(id) != grant) throw BotProfileProblem("授权已变更。")
                write()
                pending.remove(part)
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                pending.add(part)
            }
        }
        apply(BotSetupPart.Title) {
            store.save(id, original, BotProfileField.Title, spec.title, "", false)
        }
        if (spec.description.isNotBlank()) {
            apply(BotSetupPart.Description) {
                if (original.description != spec.description && all) throw BotProfileProblem("简介尚未核对。")
                if (!all) store.save(id, original, BotProfileField.Description, spec.description, "", false)
            }
        }
        if (spec.soul.isNotBlank()) {
            apply(BotSetupPart.Soul) {
                if (original.soul != spec.soul && all) throw BotProfileProblem("角色设定尚未核对。")
                if (!all) store.save(id, original, BotProfileField.Soul, spec.soul, "", false)
            }
        }
        if (spec.model.isNotBlank()) {
            apply(BotSetupPart.Model) {
                if (all) {
                    // A successful create may have a rejected model. Check the saved
                    // pair before offering a separate, explicitly requested retry.
                    if (original.model != spec.model.trim() || original.provider != spec.provider.trim()) {
                        throw BotProfileProblem("默认模型尚未核对。")
                    }
                } else {
                    confirmation = store.save(id, original, BotProfileField.Model, spec.model, spec.provider, confirmModelOnly)
                }
            }
        }
        if (spec.approval != null) {
            apply(BotSetupPart.Approval) {
                if (spec.follow && prefs.approvalDefaults().mode != spec.approval) throw BotProfileProblem("默认审批模式已改变。")
                val actual = store.approvalMode(id, spec.approval, spec.follow, grant)
                if (actual != spec.approval) throw BotProfileProblem("审批模式尚未核实。")
                prefs.setApprovalFollow(id, spec.follow, actual)
            }
        }
        return result.copy(visible = true, failures = pending, modelConfirmation = confirmation)
    }
}
