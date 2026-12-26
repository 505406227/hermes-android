package app.hermes.android

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.util.concurrent.TimeUnit

private const val MAX_CAPABILITY_MGMT_BYTES = 2L * 1024L * 1024L

private class CapabilityGuardAbortedException(
    val originalCause: Throwable,
) : IOException("capability guard aborted", originalCause)

internal fun interface CapabilityRpcCaller {
    suspend fun call(
        profile: String,
        method: String,
        params: JSONObject,
    ): JSONObject

    suspend fun callGuarded(
        profile: String,
        method: String,
        params: JSONObject,
        beforeSend: () -> Unit,
    ): JSONObject {
        beforeSend()
        return call(profile, method, params)
    }
}

internal fun guardedCapabilityRpcCaller(
    block: suspend (profile: String, method: String, params: JSONObject, beforeSend: () -> Unit) -> JSONObject,
): CapabilityRpcCaller =
    object : CapabilityRpcCaller {
        override suspend fun call(
            profile: String,
            method: String,
            params: JSONObject,
        ): JSONObject = block(profile, method, params) {}

        override suspend fun callGuarded(
            profile: String,
            method: String,
            params: JSONObject,
            beforeSend: () -> Unit,
        ): JSONObject = block(profile, method, params, beforeSend)
    }

internal enum class CapabilityOperationKind(
    val isWrite: Boolean,
    val isServerPrimaryScoped: Boolean,
) {
    PROFILE_READ(isWrite = false, isServerPrimaryScoped = false),
    PROFILE_WRITE(isWrite = true, isServerPrimaryScoped = false),
    SERVER_PRIMARY_READ(isWrite = false, isServerPrimaryScoped = true),
    SERVER_PRIMARY_WRITE(isWrite = true, isServerPrimaryScoped = true),
}

internal interface CapabilityAuthorizationLease {
    val effectiveProfile: String?

    fun verifyBeforeSend()

    fun verifyAfterRead()
}

internal interface CapabilityAccess {
    fun serverPrimaryProfile(): String? = null

    fun isServerPrimaryProfile(profile: String): Boolean {
        val primary = serverPrimaryProfile() ?: return false
        return nativeProfileName.matches(profile) && profile !in setOf("current", "all") && profile == primary
    }

    fun captureLease(
        requestedProfile: String?,
        kind: CapabilityOperationKind,
        endpoint: String,
        method: String,
    ): CapabilityAuthorizationLease
}

internal class IdentityCapabilityAccess(
    private val identity: () -> NativeAccountIdentity?,
    private val authenticationGeneration: () -> Long = { 0L },
    private val allowedProfile: (String) -> Boolean = { true },
    private val profileGrant: (String) -> Any? = { Unit },
    private val serverPrimary: () -> String? = { null },
    private val enforceServerPrimary: Boolean = false,
    private val activeTargetProfile: () -> String? = { null },
    private val activeTargetToken: () -> Any? = { null },
    private val routeEpoch: () -> Long = { 0L },
    private val isDisconnected: () -> Boolean = { false },
) : CapabilityAccess {
    override fun serverPrimaryProfile(): String? =
        serverPrimary()?.takeIf { primary ->
            nativeProfileName.matches(primary) && primary !in setOf("current", "all")
        }

    override fun isServerPrimaryProfile(profile: String): Boolean {
        val primary = serverPrimaryProfile() ?: return false
        return profile == primary && allowedProfile(primary) && profileGrant(primary) != null
    }

    override fun captureLease(
        requestedProfile: String?,
        kind: CapabilityOperationKind,
        endpoint: String,
        method: String,
    ): CapabilityAuthorizationLease {
        if (requestedProfile != null) {
            validateCapabilityProfile(requestedProfile)
        }
        val capturedIdentity = identity() ?: throw ApiException(LOGIN_EXPIRED_MESSAGE, 401)
        val capturedAuthGen = authenticationGeneration()
        val capturedRouteEpoch = routeEpoch()
        val capturedPrimary = if (kind.isServerPrimaryScoped) serverPrimaryProfile() else null
        val capturedActiveProfile = activeTargetProfile()
        val capturedTargetToken = activeTargetToken()

        val effectiveProfile: String? =
            when (kind) {
                CapabilityOperationKind.PROFILE_READ,
                CapabilityOperationKind.PROFILE_WRITE,
                -> requireNotNull(requestedProfile) { "Bot 名称不能为空" }

                CapabilityOperationKind.SERVER_PRIMARY_READ -> {
                    if (enforceServerPrimary && capturedPrimary == null) {
                        throw ApiException("当前无法确认服务主 Bot 权限，暂时无法读取服务器级插件信息", 403)
                    }
                    capturedPrimary
                }

                CapabilityOperationKind.SERVER_PRIMARY_WRITE -> {
                    if (enforceServerPrimary && capturedPrimary == null) {
                        throw ApiException("当前无法确认服务主 Bot 权限，已阻止服务器级插件写操作", 403)
                    }
                    val callerTarget = requestedProfile ?: capturedActiveProfile
                    if (capturedPrimary != null && callerTarget != null && callerTarget != capturedPrimary) {
                        throw ApiException(
                            "此插件操作属于服务器级配置，仅限在服务主 Bot（$capturedPrimary）中执行，无法作用于 $callerTarget",
                            403,
                        )
                    }
                    capturedPrimary
                }
            }

        if (kind == CapabilityOperationKind.PROFILE_WRITE &&
            capturedActiveProfile != null &&
            capturedActiveProfile != effectiveProfile
        ) {
            throw ApiException("目标 Bot 已切换，已取消本次写入操作", 409)
        }

        val capturedGrant =
            if (effectiveProfile != null) {
                if (!allowedProfile(effectiveProfile)) {
                    throw ApiException("当前 Bot 已不在可用名单中", 403)
                }
                profileGrant(effectiveProfile) ?: throw ApiException("当前 Bot 已无访问权限，请重新核对", 403)
            } else {
                null
            }

        val capturedRequestedGrant =
            if (requestedProfile != null && requestedProfile != effectiveProfile) {
                if (!allowedProfile(requestedProfile)) {
                    throw ApiException("当前 Bot 已不在可用名单中", 403)
                }
                profileGrant(requestedProfile) ?: throw ApiException("当前 Bot 已无访问权限，请重新核对", 403)
            } else {
                null
            }

        val pinToken =
            capturedTargetToken != null &&
                (kind.isServerPrimaryScoped || capturedActiveProfile == null || capturedActiveProfile == effectiveProfile)

        fun verifyShared() {
            if (identity() != capturedIdentity || authenticationGeneration() != capturedAuthGen) {
                throw ApiException("登录状态已更改", 401)
            }
            if (effectiveProfile != null) {
                if (!allowedProfile(effectiveProfile) || profileGrant(effectiveProfile) != capturedGrant) {
                    throw ApiException("当前 Bot 的访问权限已变化", 403)
                }
            }
            if (requestedProfile != null && requestedProfile != effectiveProfile) {
                if (!allowedProfile(requestedProfile) || profileGrant(requestedProfile) != capturedRequestedGrant) {
                    throw ApiException("当前 Bot 的访问权限已变化", 403)
                }
            }
            if (kind.isServerPrimaryScoped && (enforceServerPrimary || capturedPrimary != null)) {
                if (serverPrimaryProfile() != capturedPrimary) {
                    throw ApiException("服务主 Bot 已变化，操作已取消", 409)
                }
            }
            if (pinToken && activeTargetToken() != capturedTargetToken) {
                throw ApiException("目标页面或 Bot 已变化，操作已取消", 409)
            }
            val currentActiveProfile = activeTargetProfile()
            if (kind == CapabilityOperationKind.SERVER_PRIMARY_WRITE && capturedPrimary != null) {
                val curTarget = requestedProfile ?: currentActiveProfile
                if (curTarget != null && curTarget != capturedPrimary) {
                    throw ApiException(
                        "此插件操作属于服务器级配置，仅限在服务主 Bot（$capturedPrimary）中执行，无法作用于 $curTarget",
                        403,
                    )
                }
            } else if (kind == CapabilityOperationKind.PROFILE_WRITE &&
                currentActiveProfile != null &&
                currentActiveProfile != effectiveProfile
            ) {
                throw ApiException("目标 Bot 已切换，操作已取消", 409)
            }
        }

        return object : CapabilityAuthorizationLease {
            override val effectiveProfile: String? = effectiveProfile

            override fun verifyBeforeSend() {
                verifyShared()
                if (kind.isWrite) {
                    if (isDisconnected()) {
                        throw ApiException("当前网络已断开，无法执行写操作；网络恢复后不会自动重发", 503, retryable = true)
                    }
                    if (routeEpoch() != capturedRouteEpoch) {
                        throw ApiException("网络状态已变化，操作未发送；网络恢复后不会自动重发", 503, retryable = true)
                    }
                }
            }

            override fun verifyAfterRead() {
                verifyShared()
            }
        }
    }
}

internal fun parityCapabilityAccess(
    api: Api,
    ownerForBot: (String) -> TaskOwner?,
    activePage: () -> NavigationOverlay.Page? = { null },
): CapabilityAccess =
    object : CapabilityAccess {
        override fun serverPrimaryProfile(): String? =
            api.nativeGateway.currentProfile?.takeIf { primary ->
                nativeProfileName.matches(primary) && primary !in setOf("current", "all")
            }

        override fun isServerPrimaryProfile(profile: String): Boolean {
            val primary = serverPrimaryProfile() ?: return false
            if (profile != primary) return false
            val owner = ownerForBot(primary) ?: return false
            return owner.matches(api) && owner.profile == primary
        }

        override fun captureLease(
            requestedProfile: String?,
            kind: CapabilityOperationKind,
            endpoint: String,
            method: String,
        ): CapabilityAuthorizationLease {
            if (requestedProfile != null) {
                validateCapabilityProfile(requestedProfile)
            }
            val capturedIdentity = api.identity ?: throw ApiException(LOGIN_EXPIRED_MESSAGE, 401)
            val capturedAuthGen = api.nativeGateway.authenticationGeneration
            val services = api.services
            val isLoopback = services.instancePath == ServicePath.LOOPBACK
            val capturedRouteEpoch = if (isLoopback) 0L else services.routeEpoch
            val capturedPage = activePage()
            val capturedPageProfile = capturedPage?.let { it.owner?.profile ?: it.profile }
            val capturedPrimary = if (kind.isServerPrimaryScoped) serverPrimaryProfile() else null

            val effectiveProfile: String =
                when (kind) {
                    CapabilityOperationKind.PROFILE_READ,
                    CapabilityOperationKind.PROFILE_WRITE,
                    -> requireNotNull(requestedProfile) { "Bot 名称不能为空" }

                    CapabilityOperationKind.SERVER_PRIMARY_READ ->
                        capturedPrimary
                            ?: throw ApiException("当前无法确认服务主 Bot 权限，暂时无法读取服务器级插件信息", 403)

                    CapabilityOperationKind.SERVER_PRIMARY_WRITE -> {
                        val primary =
                            capturedPrimary
                                ?: throw ApiException("当前无法确认服务主 Bot 权限，已阻止服务器级插件写操作", 403)
                        val callerTarget = requestedProfile ?: capturedPageProfile
                        if (callerTarget != null && callerTarget != primary) {
                            throw ApiException(
                                "此插件操作属于服务器级配置，仅限在服务主 Bot（$primary）中执行，无法作用于 $callerTarget",
                                403,
                            )
                        }
                        primary
                    }
                }

            if (kind == CapabilityOperationKind.PROFILE_WRITE &&
                capturedPageProfile != null &&
                capturedPageProfile != effectiveProfile
            ) {
                throw ApiException("当前页面已切换到其他 Bot，已取消本次写入操作", 409)
            }

            fun serviceTargetFor(profileForTarget: String?): ServiceTarget =
                if (method == "RPC") {
                    services.rpc(endpoint, requireNotNull(profileForTarget))
                } else {
                    services.rest(endpoint, method, profileForTarget)
                }

            val primaryTarget = serviceTargetFor(if (kind.isServerPrimaryScoped) null else effectiveProfile)
            val profileTarget = serviceTargetFor(effectiveProfile)
            val requestedTarget = requestedProfile?.takeIf { it != effectiveProfile }?.let(::serviceTargetFor)

            fun verifyAuthorizedOwner(
                prof: String,
                target: ServiceTarget,
            ): TaskOwner {
                if (!services.isCurrent(target)) {
                    throw ApiException("当前 Bot 的访问权限已失效，请重新核对", 403)
                }
                val known = api.nativeGateway.knownDirectory
                if (known != null && prof !in known.profiles) {
                    throw ApiException("当前 Bot 已不在可用名单中", 403)
                }
                val owner = ownerForBot(prof) ?: throw ApiException("当前 Bot 已无访问权限，请重新核对", 403)
                if (!owner.matches(api) || owner.profile != prof) {
                    throw ApiException("登录或 Bot 归属已变化，请重新核对", 401)
                }
                return owner
            }

            if (!services.isCurrent(primaryTarget)) {
                throw ApiException(LOGIN_EXPIRED_MESSAGE, 401)
            }
            val capturedOwner = verifyAuthorizedOwner(effectiveProfile, profileTarget)
            val capturedRequestedOwner =
                if (requestedProfile != null && requestedProfile != effectiveProfile && requestedTarget != null) {
                    verifyAuthorizedOwner(requestedProfile, requestedTarget)
                } else {
                    null
                }
            val pinPage =
                capturedPage != null &&
                    (kind.isServerPrimaryScoped || capturedPageProfile == null || capturedPageProfile == effectiveProfile)

            fun verifyShared() {
                if (api.identity != capturedIdentity || api.nativeGateway.authenticationGeneration != capturedAuthGen) {
                    throw ApiException("登录状态已更改", 401)
                }
                if (!services.isCurrent(primaryTarget) || !services.isCurrent(profileTarget)) {
                    throw ApiException("当前 Bot 的访问权限已变化", 403)
                }
                val known = api.nativeGateway.knownDirectory
                if (known != null && effectiveProfile !in known.profiles) {
                    throw ApiException("当前 Bot 已不在可用名单中", 403)
                }
                val currentOwner = ownerForBot(effectiveProfile)
                if (currentOwner == null || currentOwner != capturedOwner || !currentOwner.matches(api)) {
                    throw ApiException("当前 Bot 的访问权限已变化", 403)
                }
                if (capturedRequestedOwner != null && requestedProfile != null && requestedTarget != null) {
                    if (!services.isCurrent(requestedTarget) ||
                        (known != null && requestedProfile !in known.profiles) ||
                        ownerForBot(requestedProfile) != capturedRequestedOwner
                    ) {
                        throw ApiException("当前 Bot 的访问权限已变化", 403)
                    }
                }
                if (kind.isServerPrimaryScoped && serverPrimaryProfile() != capturedPrimary) {
                    throw ApiException("服务主 Bot 已变化，操作已取消", 409)
                }
                val currentPage = activePage()
                if (pinPage && currentPage !== capturedPage) {
                    throw ApiException("目标页面或 Bot 已变化，操作已取消", 409)
                }
                val currentPageProfile = currentPage?.let { it.owner?.profile ?: it.profile }
                if (kind == CapabilityOperationKind.SERVER_PRIMARY_WRITE) {
                    val curTarget = requestedProfile ?: currentPageProfile
                    if (curTarget != null && curTarget != capturedPrimary) {
                        throw ApiException(
                            "此插件操作属于服务器级配置，仅限在服务主 Bot（$capturedPrimary）中执行，无法作用于 $curTarget",
                            403,
                        )
                    }
                } else if (kind == CapabilityOperationKind.PROFILE_WRITE &&
                    currentPageProfile != null &&
                    currentPageProfile != effectiveProfile
                ) {
                    throw ApiException("当前页面已切换到其他 Bot，操作已取消", 409)
                }
            }

            return object : CapabilityAuthorizationLease {
                override val effectiveProfile: String = effectiveProfile

                override fun verifyBeforeSend() {
                    verifyShared()
                    val admission =
                        services.evaluateTargets(
                            targets = listOf(primaryTarget),
                            manual = true,
                            expectedEpoch = if (kind.isWrite) capturedRouteEpoch else null,
                        )
                    if (!admission.allowed) {
                        if (admission.revoked) {
                            val code = if (admission.issue == ServiceIssue.AUTHENTICATION) 401 else 403
                            throw ApiException(
                                if (code == 401) LOGIN_EXPIRED_MESSAGE else "当前 Bot 的访问权限已变化",
                                code,
                            )
                        }
                        if (admission.epochChanged) {
                            throw ApiException("网络状态已变化，操作未发送；网络恢复后不会自动重发", 503, retryable = true)
                        }
                        when (admission.issue) {
                            ServiceIssue.OFFLINE ->
                                throw ApiException(
                                    if (kind.isWrite) "当前离线，无法执行写操作；网络恢复后不会自动重发" else "当前离线，暂时无法读取",
                                    503,
                                    retryable = true,
                                )
                            ServiceIssue.APP_RESTRICTED ->
                                throw ApiException("系统限制了应用网络访问，操作未发送", 503, retryable = false)
                            ServiceIssue.AUTHENTICATION ->
                                throw ApiException(LOGIN_EXPIRED_MESSAGE, 401)
                            ServiceIssue.PERMISSION ->
                                throw ApiException("当前账号无权执行此操作", 403)
                            ServiceIssue.RATE_LIMITED ->
                                throw ApiException(
                                    serverRetryHint(admission.retryAtMs)?.let { "请求过于频繁。$it。" }
                                        ?: "请求过于频繁，请稍后再试",
                                    429,
                                    retryable = false,
                                )
                            ServiceIssue.UNSUPPORTED ->
                                throw ApiException("当前服务器暂不支持此功能", 501)
                            else ->
                                if (kind.isWrite) {
                                    throw ApiException(
                                        serverRetryHint(admission.retryAtMs)?.let { "暂缓执行。$it。" }
                                            ?: "当前网络或服务不可用，操作未发送；恢复后不会自动重发",
                                        503,
                                        retryable = true,
                                    )
                                } else if (admission.retryAtMs != null) {
                                    throw ServiceReadDeferred(admission.issue ?: ServiceIssue.SERVER, admission.retryAtMs)
                                }
                        }
                    }
                }

                override fun verifyAfterRead() {
                    verifyShared()
                }
            }
        }
    }

internal val LocalCapabilityManagementClient = staticCompositionLocalOf<CapabilityManagementClient?> { null }

@Immutable
internal data class BackgroundActionReceipt(
    val ok: Boolean,
    val pid: Long? = null,
    val name: String = "",
    val key: String? = null,
)

/**
 * Core Section M capability management transport & authorization guard for Hermes `v1.0.8`.
 * Domain APIs live as same-package extensions on this client:
 * - [SkillsApi.kt]: Skills CRUD, Skill Hub, write approval & Skill Curator
 * - [McpToolsApi.kt]: Remote MCP CRUD/OAuth/catalog, Toolsets & Terminal Backends
 * - [PluginsApi.kt]: Per-profile & server-primary Plugins + Managed OAuth Connectors
 */
internal class CapabilityManagementClient(
    private val origin: HttpUrl,
    client: OkHttpClient,
    private val identity: () -> NativeAccountIdentity?,
    private val rpcCaller: CapabilityRpcCaller? = null,
    private val access: CapabilityAccess = IdentityCapabilityAccess(identity = identity),
) {
    private val jsonMedia = "application/json; charset=utf-8".toMediaType()

    private val guardInterceptor =
        Interceptor { chain ->
            val req = chain.request()
            val reqGuard = req.tag(NativeWriteGuard::class.java)
            if (reqGuard != null) {
                try {
                    reqGuard.verify()
                } catch (error: Exception) {
                    throw CapabilityGuardAbortedException(error)
                }
            }
            chain.proceed(req)
        }

    private val readHttp =
        client
            .newBuilder()
            .cache(null)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(true)
            .callTimeout(20, TimeUnit.SECONDS)
            .addInterceptor(guardInterceptor)
            .addNetworkInterceptor(guardInterceptor)
            .build()

    private val writeHttp =
        client
            .newBuilder()
            .cache(null)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .callTimeout(30, TimeUnit.SECONDS)
            .addInterceptor(guardInterceptor)
            .addNetworkInterceptor(guardInterceptor)
            .build()

    val supportsConnectorsRpc: Boolean get() = rpcCaller != null

    fun serverPrimaryProfile(): String? = access.serverPrimaryProfile()

    fun isServerPrimaryProfile(profile: String): Boolean = access.isServerPrimaryProfile(profile)

    // ── Shared Strict RPC & HTTP Execution (package-internal for domain APIs) ─

    internal suspend fun executeRpc(
        profile: String,
        method: String,
        params: JSONObject = JSONObject(),
        isWrite: Boolean,
        missingRpcMessage: String = "当前连接未开启实时网关",
    ): JSONObject {
        validateCapabilityProfile(profile)
        val caller = rpcCaller ?: throw ApiException(missingRpcMessage, 405)
        val lease =
            access.captureLease(
                requestedProfile = profile,
                kind = if (isWrite) CapabilityOperationKind.PROFILE_WRITE else CapabilityOperationKind.PROFILE_READ,
                endpoint = method,
                method = "RPC",
            )
        lease.verifyBeforeSend()
        val wireParams = JSONObject(params.toString()).put("profile", profile)
        val reply =
            caller.callGuarded(profile, method, wireParams) {
                lease.verifyBeforeSend()
            }
        lease.verifyAfterRead()
        if (reply.has("profile") && !reply.isNull("profile") && reply.opt("profile") != profile) {
            throw ApiException("返回的能力数据与所选 Bot 不一致", 502)
        }
        return reply
    }

    internal suspend fun executeJson(
        method: String,
        path: String,
        profile: String?,
        query: Map<String, String> = emptyMap(),
        body: JSONObject? = null,
        operationKind: CapabilityOperationKind? = null,
        requestedProfile: String? = profile,
    ): Any {
        val resolvedKind =
            operationKind ?: if (profile != null) {
                if (method != "GET") CapabilityOperationKind.PROFILE_WRITE else CapabilityOperationKind.PROFILE_READ
            } else {
                if (method != "GET") CapabilityOperationKind.SERVER_PRIMARY_WRITE else CapabilityOperationKind.SERVER_PRIMARY_READ
            }
        val lease =
            access.captureLease(
                requestedProfile = requestedProfile,
                kind = resolvedKind,
                endpoint = path,
                method = method,
            )
        lease.verifyBeforeSend()
        val urlBuilder = buildOriginUrlBuilder(origin, path)
        if (profile != null) {
            urlBuilder.addQueryParameter("profile", profile)
        }
        query.forEach { (k, v) -> urlBuilder.addQueryParameter(k, v) }
        val isWrite = resolvedKind.isWrite
        val requestBody =
            if (isWrite && body != null) {
                OneShotRequestBody(body.toString().encodeToByteArray(), jsonMedia)
            } else if (isWrite && method != "DELETE") {
                OneShotRequestBody("{}".encodeToByteArray(), jsonMedia)
            } else {
                null
            }
        val guard = NativeWriteGuard { lease.verifyBeforeSend() }
        val request =
            Request
                .Builder()
                .url(urlBuilder.build())
                .header("Accept", "application/json")
                .header("Cache-Control", "no-store")
                .method(method, requestBody)
                .tag(NativeWriteGuard::class.java, guard)
                .build()
        guard.verify()
        val transport = if (isWrite) writeHttp else readHttp
        return suspendCancellableCoroutine { continuation ->
            val call = transport.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(
                object : Callback {
                    override fun onFailure(
                        call: Call,
                        e: IOException,
                    ) {
                        if (e is NativeWriteGuardAbortedException) {
                            continuation.resumeWith(Result.failure(e.originalCause))
                            return
                        }
                        if (e is CapabilityGuardAbortedException) {
                            continuation.resumeWith(Result.failure(e.originalCause))
                            return
                        }
                        continuation.resumeWith(
                            Result.failure(ApiException("网络或服务器暂不可用，请稍后重试", 503, retryable = true, maybeAccepted = isWrite)),
                        )
                    }

                    override fun onResponse(
                        call: Call,
                        response: Response,
                    ) {
                        val result =
                            runCatching {
                                response.use { res ->
                                    val rawBytes = readBoundedResponseBytes(res, MAX_CAPABILITY_MGMT_BYTES)
                                    val rawText =
                                        Charsets.UTF_8
                                            .newDecoder()
                                            .decode(ByteBuffer.wrap(rawBytes))
                                            .toString()
                                    if (!res.isSuccessful) {
                                        if (res.code != 401 && res.code != 403) {
                                            lease.verifyAfterRead()
                                        }
                                        val detail = extractServerErrorDetail(rawText)
                                        throw capabilityManagementHttpError(res.code, detail)
                                    }
                                    lease.verifyAfterRead()
                                    val parsed =
                                        if (rawText.isBlank()) {
                                            JSONObject().put("ok", true)
                                        } else {
                                            StrictJsonReader(rawText).read()
                                        }
                                    if (profile != null &&
                                        parsed is JSONObject &&
                                        parsed.has("profile") &&
                                        !parsed.isNull("profile") &&
                                        parsed.opt("profile") != profile
                                    ) {
                                        throw ApiException("返回的能力数据与所选 Bot 不一致", 502)
                                    }
                                    parsed
                                }
                            }.recoverCatching { error ->
                                when (error) {
                                    is ApiException -> throw error
                                    is JSONException,
                                    is IllegalArgumentException,
                                    is CharacterCodingException,
                                    -> throw invalidCapabilityPayload()
                                    is IOException ->
                                        throw ApiException("读取服务器响应失败，请稍后重试", 503, retryable = true, maybeAccepted = isWrite)
                                    else -> throw error
                                }
                            }
                        continuation.resumeWith(result)
                    }
                },
            )
        }
    }
}

// ── Shared Parsing & Validation Helpers (package-internal for domain APIs & MemoryEditorClient) ─

internal fun validateCapabilityProfile(profile: String) {
    require(nativeProfileName.matches(profile)) { "Bot 名称格式无效" }
    if (profile == "current") {
        throw ApiException("服务器将 current 视为当前 Bot 别名，请指定明确的 Bot 名称", 400)
    }
    if (profile == "all") {
        throw ApiException("请指定明确的 Bot 名称，不能使用 all", 400)
    }
}

internal fun buildOriginUrlBuilder(
    origin: HttpUrl,
    path: String,
): HttpUrl.Builder {
    val builder = origin.newBuilder()
    val segments = path.trimStart('/').split('/').filter { it.isNotEmpty() }
    for (segment in segments) {
        builder.addPathSegment(segment)
    }
    return builder
}

internal fun requireNonBlankField(
    raw: String,
    label: String,
): String {
    val clean = raw.trim()
    require(clean.isNotEmpty()) { "${label}不能为空" }
    return clean
}

internal fun validatePathSegment(
    raw: String,
    label: String,
): String {
    val clean = requireNonBlankField(raw, label)
    require(".." !in clean && "/" !in clean && "\\" !in clean && clean.none(Char::isISOControl)) {
        "${label}包含非法字符"
    }
    return clean
}

internal fun readBoundedResponseBytes(
    response: Response,
    maxBytes: Long,
): ByteArray {
    val source = response.body.source()
    if (response.body.contentLength() > maxBytes || source.request(maxBytes + 1)) {
        throw ApiException("服务器返回数据超过大小上限", 503, retryable = true)
    }
    return source.readByteArray()
}

internal fun extractServerErrorDetail(rawText: String): String? {
    val trimmed = rawText.trim()
    if (trimmed.isEmpty() || trimmed.length > 8192) return null
    val parsed = runCatching { StrictJsonReader(trimmed).read() as? JSONObject }.getOrNull() ?: return null
    val detail =
        (parsed.opt("detail") as? String)?.trim()?.takeIf { it.isNotEmpty() }
            ?: (parsed.opt("error") as? String)?.trim()?.takeIf { it.isNotEmpty() }
            ?: (parsed.opt("message") as? String)?.trim()?.takeIf { it.isNotEmpty() }
            ?: return null
    return boundedSanitize(detail, 240, ::sanitizeApprovalFreeText)
}

internal fun capabilityManagementHttpError(
    code: Int,
    detail: String?,
): ApiException {
    val message =
        when (code) {
            401 -> LOGIN_EXPIRED_MESSAGE
            403 -> detail?.ifBlank { null } ?: "当前账号无权执行此操作"
            404 -> detail?.ifBlank { null } ?: "未找到对应项目或服务器暂不支持此项"
            405, 501 -> "当前服务器暂不支持此功能"
            409 -> detail?.ifBlank { null } ?: "操作冲突或该设置由管理员锁定"
            410 -> detail?.ifBlank { null } ?: "此接口已被服务器移除"
            429 -> detail?.ifBlank { null } ?: "请求过于频繁，请稍后重试"
            in 400..499 -> detail?.ifBlank { null } ?: "请求参数无效"
            else -> detail?.ifBlank { null } ?: "服务器暂不可用，请稍后重试"
        }
    return ApiException(
        message = message,
        httpCode = code,
        retryable = code == 429 || (code in 500..599 && code != 501),
    )
}

internal fun invalidCapabilityPayload(): ApiException = ApiException("服务器返回的数据格式无效，暂时无法读取", 502, retryable = true)

internal fun JSONObject.optStringTrim(key: String): String = if (isNull(key)) "" else (opt(key) as? String)?.trim().orEmpty()

internal fun JSONObject.optNullableString(key: String): String? = optStringTrim(key).takeIf { it.isNotEmpty() }

internal fun JSONObject.optNonNegInt(key: String): Int =
    when (val v = opt(key)) {
        is Int -> v.coerceAtLeast(0)
        is Long -> v.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
        is Double -> if (v.isFinite() && v >= 0.0) v.toLong().coerceAtMost(Int.MAX_VALUE.toLong()).toInt() else 0
        else -> 0
    }

internal fun JSONObject.optNullableInt(key: String): Int? =
    when (val v = opt(key)) {
        is Int -> v
        is Long -> v.coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong()).toInt()
        is Double -> if (v.isFinite()) v.toInt() else null
        else -> null
    }

internal fun JSONObject.optNullableDouble(key: String): Double? =
    when (val v = opt(key)) {
        is Double -> if (v.isFinite()) v else null
        is Number -> v.toDouble().takeIf { it.isFinite() }
        else -> null
    }

internal fun JSONArray?.toTrimmedStringList(): List<String> {
    if (this == null) return emptyList()
    return buildList {
        for (i in 0 until length()) {
            (opt(i) as? String)?.trim()?.takeIf { it.isNotEmpty() }?.let(::add)
        }
    }
}

internal inline fun <T> JSONArray?.mapObjects(transform: (JSONObject) -> T): List<T> {
    if (this == null) return emptyList()
    return buildList {
        for (i in 0 until length()) {
            val row = optJSONObject(i) ?: continue
            add(transform(row))
        }
    }
}

internal fun parseBackgroundActionReceipt(json: JSONObject): BackgroundActionReceipt =
    BackgroundActionReceipt(
        ok = json.opt("ok") as? Boolean ?: true,
        pid =
            when (val pid = json.opt("pid")) {
                is Long -> pid
                is Int -> pid.toLong()
                else -> null
            },
        name = json.optStringTrim("name"),
        key = json.optNullableString("key"),
    )
