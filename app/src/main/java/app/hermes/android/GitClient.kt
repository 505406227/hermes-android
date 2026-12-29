package app.hermes.android

import androidx.compose.runtime.Immutable
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.UnknownHostException
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException

private const val MAX_GIT_HTTP_BYTES: Long = 4L * 1024L * 1024L
private val gitJsonMediaType = "application/json; charset=utf-8".toMediaType()

internal enum class GitReviewScope(
    val wireValue: String,
    val label: String,
) {
    LAST_TURN("lastTurn", "本轮变更"),
    UNCOMMITTED("uncommitted", "工作区"),
    BRANCH("branch", "分支对比"),
}

internal enum class GitEditOrigin(
    val label: String,
) {
    AGENT_TURN("本轮 Agent"),
    USER_PREEXISTING("用户原有"),
    MIXED_USER_AND_AGENT("用户 + Agent"),
}

@Immutable
internal data class GitStatusFile(
    val path: String,
    val staged: Boolean,
    val unstaged: Boolean,
    val untracked: Boolean,
    val conflicted: Boolean,
)

@Immutable
internal data class GitRepoStatus(
    val branch: String?,
    val defaultBranch: String?,
    val detached: Boolean,
    val ahead: Int,
    val behind: Int,
    val staged: Int,
    val unstaged: Int,
    val untracked: Int,
    val conflicted: Int,
    val changed: Int,
    val added: Int,
    val removed: Int,
    val files: List<GitStatusFile>,
)

@Immutable
internal data class GitGhAuthStatus(
    val available: Boolean,
    val authenticated: Boolean,
)

@Immutable
internal data class GitWorktreeEntry(
    val path: String,
    val branch: String?,
    val isMain: Boolean,
    val detached: Boolean,
    val locked: Boolean,
)

@Immutable
internal data class GitBranchInfo(
    val name: String,
    val checkedOut: Boolean,
    val isDefault: Boolean,
    val isRemote: Boolean,
    val worktreePath: String?,
)

@Immutable
internal data class GitBaseBranchInfo(
    val name: String,
    val isRemote: Boolean,
    val isDefault: Boolean,
)

@Immutable
internal data class GitReviewFile(
    val path: String,
    val added: Int,
    val removed: Int,
    val status: String,
    val staged: Boolean,
)

@Immutable
internal data class GitReviewFileList(
    val files: List<GitReviewFile>,
    val base: String?,
)

@Immutable
internal data class GitCommitContext(
    val diff: String,
    val recent: String,
)

@Immutable
internal data class GitBranchPrSummary(
    val url: String,
    val state: String,
    val number: Int,
    val branch: String = "",
    val title: String = "",
    val draft: Boolean = false,
)

@Immutable
internal data class GitShipInfo(
    val ghReady: Boolean,
    val pr: GitBranchPrSummary?,
)

@Immutable
internal data class GitPrListResult(
    val ghReady: Boolean,
    val prs: List<GitBranchPrSummary>,
)

@Immutable
internal data class GitCreatedPr(
    val url: String,
)

@Immutable
internal data class GitWorkspaceDefault(
    val cwd: String,
    val branch: String?,
)

@Immutable
internal data class GitDiscoveredRepo(
    val root: String,
    val label: String,
    val sessions: Int = 0,
    val lastActiveSeconds: Double = 0.0,
)

@Immutable
internal data class GitRepoDiscoveryPolicy(
    val enabled: Boolean,
    val roots: List<String>,
    val excludePaths: List<String>,
)

@Immutable
internal data class GitDiscoveredReposPayload(
    val repos: List<GitDiscoveredRepo>,
    val policy: GitRepoDiscoveryPolicy?,
)

internal sealed interface GitWorktreeAddResult {
    @Immutable
    data class Created(
        val path: String,
        val branch: String,
        val repoRoot: String,
    ) : GitWorktreeAddResult

    @Immutable
    data class LowDisk(
        val message: String,
        val freeBytes: Long?,
        val requiredBytes: Long?,
    ) : GitWorktreeAddResult
}

@Immutable
internal data class GitTurnFileBaseline(
    val path: String,
    val added: Int,
    val removed: Int,
    val status: String,
    val staged: Boolean,
)

@Immutable
internal data class GitTurnSnapshot(
    val baseSha: String?,
    val capturedAtMs: Long,
    val preTurnFiles: Map<String, GitTurnFileBaseline>,
    val repoPath: String = "",
    val ownerKey: String = "",
    val sessionKey: String? = null,
    val turnStartedAt: Long? = null,
    val preTurnEntries: Map<String, GitTurnFileBaseline> = emptyMap(),
)

@Immutable
internal data class GitTurnClassifiedFile(
    val file: GitReviewFile,
    val origin: GitEditOrigin,
    val turnAddedDelta: Int,
    val turnRemovedDelta: Int,
)

internal enum class GitUnifiedLineType {
    FILE_HEADER,
    HUNK_HEADER,
    CONTEXT,
    ADDED,
    REMOVED,
    META,
}

@Immutable
internal data class GitUnifiedDiffLine(
    val type: GitUnifiedLineType,
    val oldLineNumber: Int?,
    val newLineNumber: Int?,
    val text: String,
)

@Immutable
internal data class GitDiffFileSection(
    val displayPath: String,
    val addedCount: Int,
    val removedCount: Int,
    val isBinary: Boolean,
    val lines: List<GitUnifiedDiffLine>,
    val truncated: Boolean = false,
)

internal class GitOperationException(
    message: String,
    httpCode: Int,
    val errorCode: String? = null,
    retryable: Boolean = false,
    maybeAccepted: Boolean = false,
    retryAfterHeader: String? = null,
) : ApiException(
        message = message,
        httpCode = httpCode,
        retryable = retryable,
        maybeAccepted = maybeAccepted,
        retryAfterHeader = retryAfterHeader,
    )

/**
 * Full client for Hermes v1.0.8 `/api/git/{op}` (all 22 endpoints) plus repo discovery
 * (`/api/fs/git-root`, `/api/fs/default-cwd`).
 */
internal class GitClient(
    private val origin: HttpUrl,
    client: OkHttpClient,
    private val writeGuard: NativeWriteGuard? = null,
    private val readGuard: NativeWriteGuard? = null,
    private val services: ServiceAvailability? = null,
) {
    init {
        require(origin.isHttps && origin.encodedPath == "/" && origin.query == null && origin.fragment == null)
        require(origin.username.isEmpty() && origin.password.isEmpty())
    }

    private val http =
        client
            .newBuilder()
            .cache(null)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .callTimeout(35, TimeUnit.SECONDS)
            .build()

    // 1. GET /api/git/status
    suspend fun getStatus(path: String): GitRepoStatus? {
        requireNonBlankPath(path, "path")
        val url = endpoint("/api/git/status").newBuilder().addQueryParameter("path", path).build()
        val raw = executeRequest(getScoped(url, path))
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed == "null") return null
        val obj = parseStrictObject(trimmed)
        return parseGitRepoStatus(obj)
    }

    // 2. GET /api/git/gh-auth
    suspend fun getGhAuthStatus(refresh: Boolean = false): GitGhAuthStatus {
        val url =
            endpoint("/api/git/gh-auth")
                .newBuilder()
                .addQueryParameter("refresh", refresh.toString())
                .build()
        val obj = parseStrictObject(executeRequest(Request.Builder().url(url).get()))
        return GitGhAuthStatus(
            available = obj.optBoolean("available", false),
            authenticated = obj.optBoolean("authenticated", false),
        )
    }

    // 3. GET /api/git/github-pr
    suspend fun getGitHubPrPreview(
        owner: String,
        repo: String,
        number: Int,
        profile: String? = null,
    ): GitHubPrPreview? {
        val cleanOwner = owner.trim()
        val cleanRepo = repo.trim()
        require(isValidGitHubPrParams(cleanOwner, cleanRepo, number)) { "无效的 GitHub PR 参数" }
        val urlBuilder =
            endpoint("/api/git/github-pr")
                .newBuilder()
                .addQueryParameter("owner", cleanOwner)
                .addQueryParameter("repo", cleanRepo)
                .addQueryParameter("number", number.toString())
        if (!profile.isNullOrBlank()) {
            urlBuilder.addQueryParameter("profile", profile.trim())
        }
        val obj = parseStrictObject(executeRequest(Request.Builder().url(urlBuilder.build()).get()))
        return projectGitHubPrPreview(obj, cleanOwner, cleanRepo, number)
    }

    // 4. GET /api/git/worktrees
    suspend fun listWorktrees(path: String): List<GitWorktreeEntry> {
        requireNonBlankPath(path, "path")
        val url = endpoint("/api/git/worktrees").newBuilder().addQueryParameter("path", path).build()
        val obj = parseStrictObject(executeRequest(getScoped(url, path)))
        return parseWorktreesArray(obj.optJSONArray("worktrees"))
    }

    // 5. GET /api/git/branches
    suspend fun listBranches(path: String): List<GitBranchInfo> {
        requireNonBlankPath(path, "path")
        val url = endpoint("/api/git/branches").newBuilder().addQueryParameter("path", path).build()
        val obj = parseStrictObject(executeRequest(getScoped(url, path)))
        return parseBranchesArray(obj.optJSONArray("branches"))
    }

    // 6. GET /api/git/base-branches
    suspend fun listBaseBranches(path: String): List<GitBaseBranchInfo> {
        requireNonBlankPath(path, "path")
        val url = endpoint("/api/git/base-branches").newBuilder().addQueryParameter("path", path).build()
        val obj = parseStrictObject(executeRequest(getScoped(url, path)))
        val arr = obj.optJSONArray("branches") ?: return emptyList()
        return buildList {
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                val name = item.optNonEmptyString("name") ?: continue
                add(
                    GitBaseBranchInfo(
                        name = name,
                        isRemote = item.optBoolean("isRemote", false),
                        isDefault = item.optBoolean("isDefault", false),
                    ),
                )
            }
        }
    }

    // 7. GET /api/git/review/list
    suspend fun listReviewFiles(
        path: String,
        scope: GitReviewScope = GitReviewScope.UNCOMMITTED,
        base: String? = null,
    ): GitReviewFileList {
        requireNonBlankPath(path, "path")
        val builder =
            endpoint("/api/git/review/list")
                .newBuilder()
                .addQueryParameter("path", path)
                .addQueryParameter("scope", scope.wireValue)
        if (!base.isNullOrBlank()) {
            builder.addQueryParameter("base", base.trim())
        }
        val obj = parseStrictObject(executeRequest(getScoped(builder.build(), path)))
        return parseReviewFileList(obj)
    }

    // 8. GET /api/git/review/diff
    suspend fun getReviewDiff(
        path: String,
        file: String,
        scope: GitReviewScope = GitReviewScope.UNCOMMITTED,
        base: String? = null,
        staged: Boolean = false,
    ): String {
        requireNonBlankPath(path, "path")
        requireNonBlankPath(file, "file")
        val builder =
            endpoint("/api/git/review/diff")
                .newBuilder()
                .addQueryParameter("path", path)
                .addQueryParameter("file", file)
                .addQueryParameter("scope", scope.wireValue)
                .addQueryParameter("staged", staged.toString())
        if (!base.isNullOrBlank()) {
            builder.addQueryParameter("base", base.trim())
        }
        val obj = parseStrictObject(executeRequest(getScoped(builder.build(), path, file)))
        return (obj.opt("diff") as? String).orEmpty()
    }

    // 9. GET /api/git/file-diff
    suspend fun getFileDiffVsHead(
        path: String,
        file: String,
    ): String {
        requireNonBlankPath(path, "path")
        requireNonBlankPath(file, "file")
        val url =
            endpoint("/api/git/file-diff")
                .newBuilder()
                .addQueryParameter("path", path)
                .addQueryParameter("file", file)
                .build()
        val obj = parseStrictObject(executeRequest(getScoped(url, path, file)))
        return (obj.opt("diff") as? String).orEmpty()
    }

    // 10. GET /api/git/review/commit-context
    suspend fun getCommitContext(path: String): GitCommitContext {
        requireNonBlankPath(path, "path")
        val url = endpoint("/api/git/review/commit-context").newBuilder().addQueryParameter("path", path).build()
        val obj = parseStrictObject(executeRequest(getScoped(url, path)))
        return GitCommitContext(
            diff = (obj.opt("diff") as? String).orEmpty(),
            recent = (obj.opt("recent") as? String).orEmpty(),
        )
    }

    // 11. GET /api/git/review/rev-parse
    suspend fun revParse(
        path: String,
        ref: String? = null,
    ): String? {
        requireNonBlankPath(path, "path")
        val builder = endpoint("/api/git/review/rev-parse").newBuilder().addQueryParameter("path", path)
        if (!ref.isNullOrBlank()) {
            builder.addQueryParameter("ref", ref.trim())
        }
        val obj = parseStrictObject(executeRequest(getScoped(builder.build(), path)))
        return obj.optNonEmptyString("sha")
    }

    // 12. GET /api/git/review/ship-info
    suspend fun getShipInfo(path: String): GitShipInfo {
        requireNonBlankPath(path, "path")
        val url = endpoint("/api/git/review/ship-info").newBuilder().addQueryParameter("path", path).build()
        val obj = parseStrictObject(executeRequest(getScoped(url, path)))
        val prObj = obj.optJSONObject("pr")
        val pr =
            prObj?.let { row ->
                val prUrl = row.optNonEmptyString("url") ?: return@let null
                GitBranchPrSummary(
                    url = prUrl,
                    state = (row.opt("state") as? String)?.trim()?.lowercase().orEmpty(),
                    number = row.nativeInteger("number")?.toInt() ?: 0,
                )
            }
        return GitShipInfo(
            ghReady = obj.optBoolean("ghReady", false),
            pr = pr,
        )
    }

    // 13. POST /api/git/review/pr-list
    suspend fun listPrs(
        path: String,
        branches: List<String> = emptyList(),
        numbers: List<Int> = emptyList(),
    ): GitPrListResult {
        requireNonBlankPath(path, "path")
        val payload =
            JSONObject()
                .put("path", path)
                .put("branches", JSONArray(branches.filter { it.isNotBlank() }))
                .put("numbers", JSONArray(numbers.filter { it > 0 }))
        val obj = postJsonObject("/api/git/review/pr-list", payload, path = path)
        val arr = obj.optJSONArray("prs")
        val prs =
            buildList {
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        val row = arr.optJSONObject(i) ?: continue
                        val prUrl = row.optNonEmptyString("url") ?: continue
                        add(
                            GitBranchPrSummary(
                                url = prUrl,
                                state = (row.opt("state") as? String)?.trim()?.lowercase().orEmpty(),
                                number = row.nativeInteger("number")?.toInt() ?: 0,
                                branch = (row.opt("branch") as? String).orEmpty(),
                                title = (row.opt("title") as? String).orEmpty(),
                                draft = row.optBoolean("draft", false),
                            ),
                        )
                    }
                }
            }
        return GitPrListResult(
            ghReady = obj.optBoolean("ghReady", false),
            prs = prs,
        )
    }

    // 14. POST /api/git/review/stage
    suspend fun stage(
        path: String,
        file: String? = null,
    ): Boolean {
        requireNonBlankPath(path, "path")
        val payload = JSONObject().put("path", path)
        if (!file.isNullOrBlank()) payload.put("file", file)
        val obj = postJsonObject("/api/git/review/stage", payload, path = path, file = file)
        return obj.opt("ok") == true
    }

    // 15. POST /api/git/review/unstage
    suspend fun unstage(
        path: String,
        file: String? = null,
    ): Boolean {
        requireNonBlankPath(path, "path")
        val payload = JSONObject().put("path", path)
        if (!file.isNullOrBlank()) payload.put("file", file)
        val obj = postJsonObject("/api/git/review/unstage", payload, path = path, file = file)
        return obj.opt("ok") == true
    }

    // 16. POST /api/git/review/revert
    suspend fun revert(
        path: String,
        file: String? = null,
    ): Boolean {
        requireNonBlankPath(path, "path")
        val payload = JSONObject().put("path", path)
        if (!file.isNullOrBlank()) payload.put("file", file)
        val obj = postJsonObject("/api/git/review/revert", payload, path = path, file = file)
        return obj.opt("ok") == true
    }

    // 17. POST /api/git/review/commit
    suspend fun commit(
        path: String,
        message: String,
        push: Boolean = false,
    ): Boolean {
        requireNonBlankPath(path, "path")
        val trimmed = message.trim()
        if (trimmed.isEmpty()) throw GitOperationException("提交信息不能为空", 400)
        val payload =
            JSONObject()
                .put("path", path)
                .put("message", trimmed)
                .put("push", push)
        val obj = postJsonObject("/api/git/review/commit", payload, path = path)
        return obj.opt("ok") == true
    }

    // 18. POST /api/git/review/push
    suspend fun push(path: String): Boolean {
        requireNonBlankPath(path, "path")
        val payload = JSONObject().put("path", path)
        val obj = postJsonObject("/api/git/review/push", payload, path = path)
        return obj.opt("ok") == true
    }

    // 19. POST /api/git/review/create-pr
    suspend fun createPr(path: String): GitCreatedPr {
        requireNonBlankPath(path, "path")
        val payload = JSONObject().put("path", path)
        val obj = postJsonObject("/api/git/review/create-pr", payload, path = path)
        return GitCreatedPr(url = (obj.opt("url") as? String).orEmpty())
    }

    // 20. POST /api/git/worktree/add
    suspend fun addWorktree(
        path: String,
        name: String? = null,
        branch: String? = null,
        base: String? = null,
        existingBranch: String? = null,
        ignoreDiskSpace: Boolean = false,
    ): GitWorktreeAddResult {
        requireNonBlankPath(path, "path")
        val payload = JSONObject().put("path", path).put("ignoreDiskSpace", ignoreDiskSpace)
        if (!name.isNullOrBlank()) payload.put("name", name.trim())
        if (!branch.isNullOrBlank()) payload.put("branch", branch.trim())
        if (!base.isNullOrBlank()) payload.put("base", base.trim())
        if (!existingBranch.isNullOrBlank()) payload.put("existingBranch", existingBranch.trim())
        val req =
            Request
                .Builder()
                .url(endpoint("/api/git/worktree/add"))
                .tagGitServiceScope(path)
                .post(OneShotRequestBody(payload.toString().toByteArray(Charsets.UTF_8), gitJsonMediaType))
        val raw = executeRawRequest(req, isWrite = true)
        if (raw.code == 507) {
            val detail = runCatching { parseStrictObject(raw.body).optJSONObject("detail") }.getOrNull()
            val rawMessage = detail?.optNonEmptyString("message") ?: "磁盘可用空间不足，无法创建工作树"
            return GitWorktreeAddResult.LowDisk(
                message = sanitizeGitErrorText(rawMessage),
                freeBytes = detail?.nativeInteger("free_bytes") ?: detail?.nativeInteger("freeBytes"),
                requiredBytes =
                    detail?.nativeInteger("need_bytes")
                        ?: detail?.nativeInteger("required_bytes")
                        ?: detail?.nativeInteger("requiredBytes"),
            )
        }
        if (raw.code !in 200..299) {
            throw buildGitError(
                code = raw.code,
                body = raw.body,
                isWrite = true,
                retryAfterHeader = raw.retryAfterHeader,
                dateHeader = raw.dateHeader,
            )
        }
        val obj = parseStrictObject(raw.body, isWrite = true)
        return GitWorktreeAddResult.Created(
            path = (obj.opt("path") as? String).orEmpty(),
            branch = (obj.opt("branch") as? String).orEmpty(),
            repoRoot = (obj.opt("repoRoot") as? String).orEmpty(),
        )
    }

    // 21. POST /api/git/worktree/remove
    suspend fun removeWorktree(
        path: String,
        worktreePath: String,
        force: Boolean = false,
    ): String {
        requireNonBlankPath(path, "path")
        requireNonBlankPath(worktreePath, "worktreePath")
        val payload =
            JSONObject()
                .put("path", path)
                .put("worktreePath", worktreePath)
                .put("force", force)
        val obj = postJsonObject("/api/git/worktree/remove", payload, path = path, file = worktreePath)
        return (obj.opt("removed") as? String).orEmpty()
    }

    // 22. POST /api/git/branch/switch
    suspend fun switchBranch(
        path: String,
        branch: String,
    ): String {
        requireNonBlankPath(path, "path")
        val trimmedBranch = branch.trim()
        if (trimmedBranch.isEmpty()) throw GitOperationException("分支名不能为空", 400)
        val payload =
            JSONObject()
                .put("path", path)
                .put("branch", trimmedBranch)
        val obj = postJsonObject("/api/git/branch/switch", payload, path = path)
        return (obj.opt("branch") as? String).orEmpty()
    }

    // Repo discovery helpers: GET /api/fs/git-root & GET /api/fs/default-cwd
    suspend fun discoverGitRoot(
        path: String,
        profile: String? = null,
    ): String? {
        requireNonBlankPath(path, "path")
        val builder = endpoint("/api/fs/git-root").newBuilder().addQueryParameter("path", path)
        if (!profile.isNullOrBlank()) builder.addQueryParameter("profile", profile.trim())
        val obj = parseStrictObject(executeRequest(Request.Builder().url(builder.build()).get()))
        return obj.optNonEmptyString("root")
    }

    suspend fun getDefaultWorkspace(profile: String? = null): GitWorkspaceDefault {
        val builder = endpoint("/api/fs/default-cwd").newBuilder()
        if (!profile.isNullOrBlank()) builder.addQueryParameter("profile", profile.trim())
        val obj = parseStrictObject(executeRequest(Request.Builder().url(builder.build()).get()))
        return GitWorkspaceDefault(
            cwd = (obj.opt("cwd") as? String).orEmpty(),
            branch = obj.optNonEmptyString("branch"),
        )
    }

    suspend fun captureTurnSnapshot(
        path: String,
        nowMs: Long = System.currentTimeMillis(),
        ownerKey: String = "",
        sessionKey: String? = null,
        turnStartedAt: Long? = null,
    ): GitTurnSnapshot {
        val baseSha = revParse(path, "HEAD")
        val uncommitted = listReviewFiles(path, GitReviewScope.UNCOMMITTED)
        val baselines = LinkedHashMap<String, GitTurnFileBaseline>()
        val entries = LinkedHashMap<String, GitTurnFileBaseline>()
        uncommitted.files.forEach { f ->
            val baseline =
                GitTurnFileBaseline(
                    path = f.path,
                    added = f.added,
                    removed = f.removed,
                    status = f.status,
                    staged = f.staged,
                )
            baselines[f.path] = baseline
            entries[gitTurnBaselineKey(f.path, f.staged)] = baseline
        }
        return GitTurnSnapshot(
            baseSha = baseSha,
            capturedAtMs = nowMs,
            preTurnFiles = baselines,
            repoPath = normalizeGitRepoPath(path),
            ownerKey = ownerKey,
            sessionKey = sessionKey,
            turnStartedAt = turnStartedAt,
            preTurnEntries = entries,
        )
    }

    private fun endpoint(route: String): HttpUrl = requireNotNull(origin.resolve(route))

    private fun requireNonBlankPath(
        value: String,
        field: String,
    ) {
        if (value.isBlank()) throw GitOperationException("$field 不能为空", 400)
    }

    private fun Request.Builder.tagGitServiceScope(
        path: String,
        file: String? = null,
    ): Request.Builder {
        val normPath = normalizeGitRepoPath(path)
        val normFile = file?.trim()?.takeIf(String::isNotEmpty)?.let(::normalizeGitFilePath)
        return if (normFile != null) forServiceObject(normPath, normFile) else forServiceObject(normPath)
    }

    private fun getScoped(
        url: HttpUrl,
        path: String,
        file: String? = null,
    ): Request.Builder =
        Request
            .Builder()
            .url(url)
            .tagGitServiceScope(path, file)
            .get()

    private suspend fun postJsonObject(
        route: String,
        payload: JSONObject,
        path: String? = null,
        file: String? = null,
        isWrite: Boolean = route != "/api/git/review/pr-list",
    ): JSONObject {
        val body =
            OneShotRequestBody(
                payload.toString().toByteArray(Charsets.UTF_8),
                gitJsonMediaType,
            )
        val req =
            Request
                .Builder()
                .url(endpoint(route))
                .apply { if (!path.isNullOrBlank()) tagGitServiceScope(path, file) }
                .post(body)
        return parseStrictObject(executeRequest(req, isWrite = isWrite), isWrite = isWrite)
    }

    private data class RawGitResponse(
        val code: Int,
        val body: String,
        val retryAfterHeader: String? = null,
        val dateHeader: String? = null,
    )

    private suspend fun executeRequest(
        builder: Request.Builder,
        isWrite: Boolean = false,
    ): String {
        val raw = executeRawRequest(builder, isWrite = isWrite)
        if (raw.code !in 200..299) {
            throw buildGitError(
                code = raw.code,
                body = raw.body,
                isWrite = isWrite,
                retryAfterHeader = raw.retryAfterHeader,
                dateHeader = raw.dateHeader,
            )
        }
        return raw.body
    }

    private suspend fun executeRawRequest(
        builder: Request.Builder,
        isWrite: Boolean = false,
    ): RawGitResponse {
        val guard = if (isWrite) writeGuard else readGuard
        guard?.verify?.invoke()
        val reqBuilder =
            builder
                .header("Accept", "application/json")
                .header("Cache-Control", "no-store")
        if (guard != null) {
            reqBuilder.tag(NativeWriteGuard::class.java, guard)
        }
        val request = reqBuilder.build()
        services?.let { it.requireRead(it.requestTarget(request), manual = true) }
        return http.newCall(request).awaitResponse(
            onFailure = { error ->
                if (error is AuthRefreshBackoffException) {
                    AuthRefreshBackoffApiException(error)
                } else {
                    classifyGitTransportFailure(error, isWrite)
                }
            },
        ) { resp ->
            try {
                val unconfirmedWrite = isWrite && resp.code in 200..299
                val source = resp.body.source()
                val tooLarge =
                    resp.body.contentLength() > MAX_GIT_HTTP_BYTES ||
                        source.request(MAX_GIT_HTTP_BYTES + 1)
                if (tooLarge) {
                    throw ApiException(
                        "Git 响应体积超过 4 MiB 上限",
                        503,
                        retryable = !isWrite,
                        maybeAccepted = unconfirmedWrite,
                    )
                }
                val text =
                    Charsets.UTF_8
                        .newDecoder()
                        .decode(ByteBuffer.wrap(source.readByteArray()))
                        .toString()
                RawGitResponse(
                    code = resp.code,
                    body = text,
                    retryAfterHeader = resp.header("Retry-After"),
                    dateHeader = resp.header("Date"),
                )
            } catch (err: Exception) {
                when (err) {
                    is ApiException -> throw err
                    is CharacterCodingException ->
                        throw ApiException(
                            "Git 返回内容编码无效",
                            502,
                            maybeAccepted = isWrite && resp.code in 200..299,
                        )
                    is IOException ->
                        throw ApiException(
                            "读取 Git 响应失败",
                            503,
                            retryable = !isWrite,
                            maybeAccepted = isWrite,
                        )
                    else -> throw err
                }
            }
        }
    }

    private fun parseStrictObject(
        raw: String,
        isWrite: Boolean = false,
    ): JSONObject =
        try {
            StrictJsonReader(raw).read() as? JSONObject
                ?: throw ApiException("Git 返回数据格式无效", 502, maybeAccepted = isWrite)
        } catch (err: ApiException) {
            throw err
        } catch (_: JSONException) {
            throw ApiException("Git 返回数据格式无效", 502, maybeAccepted = isWrite)
        } catch (_: IllegalArgumentException) {
            throw ApiException("Git 返回数据格式无效", 502, maybeAccepted = isWrite)
        }

    private fun buildGitError(
        code: Int,
        body: String,
        isWrite: Boolean = false,
        retryAfterHeader: String? = null,
        dateHeader: String? = null,
    ): GitOperationException {
        var detailMsg: String? = null
        var errorCode: String? = null
        runCatching {
            val obj = StrictJsonReader(body).read() as? JSONObject
            val detail = obj?.opt("detail")
            when (detail) {
                is String -> detailMsg = detail.trim().takeIf { it.isNotEmpty() }
                is JSONObject -> {
                    detailMsg = detail.optNonEmptyString("message")
                    errorCode = detail.optNonEmptyString("code")
                }
            }
        }
        val effectiveRetryAfter =
            retryAfterHeader?.trim()?.takeIf(String::isNotEmpty)?.let { raw ->
                if (raw.all { it in '0'..'9' }) {
                    raw
                } else {
                    retryAfterMillis(raw, dateHeader)?.let { ms -> ((ms + 999L) / 1000L).toString() }
                }
            }
        val safeMessage = detailMsg?.let(::sanitizeGitErrorText)?.takeIf { it.isNotBlank() }
        val uncertainStatus = code in setOf(408, 500, 502, 503, 504)
        return GitOperationException(
            message = safeMessage ?: httpMessage(code),
            httpCode = code,
            errorCode = errorCode,
            retryable = !isWrite && (code == 429 || uncertainStatus || (code in 500..599 && code != 501)),
            maybeAccepted = isWrite && uncertainStatus,
            retryAfterHeader = effectiveRetryAfter,
        )
    }

    private fun sanitizeGitErrorText(raw: String): String {
        val pathCleaned = sanitizeFreeTextHostPaths(raw)
        return runCatching { LocalLogRedactor.redactFailClosed(pathCleaned, maxBytes = 4096) }
            .getOrDefault(pathCleaned)
            .take(500)
    }
}

internal fun parseGitRepoStatus(obj: JSONObject): GitRepoStatus {
    val filesArr = obj.optJSONArray("files")
    val files =
        buildList {
            if (filesArr != null) {
                for (i in 0 until filesArr.length()) {
                    val row = filesArr.optJSONObject(i) ?: continue
                    val path = row.optNonEmptyString("path") ?: continue
                    add(
                        GitStatusFile(
                            path = path,
                            staged = row.optBoolean("staged", false),
                            unstaged = row.optBoolean("unstaged", false),
                            untracked = row.optBoolean("untracked", false),
                            conflicted = row.optBoolean("conflicted", false),
                        ),
                    )
                }
            }
        }
    return GitRepoStatus(
        branch = obj.optNonEmptyString("branch"),
        defaultBranch = obj.optNonEmptyString("defaultBranch"),
        detached = obj.optBoolean("detached", false),
        ahead = obj.nonNegIntOrZero("ahead"),
        behind = obj.nonNegIntOrZero("behind"),
        staged = obj.nonNegIntOrZero("staged"),
        unstaged = obj.nonNegIntOrZero("unstaged"),
        untracked = obj.nonNegIntOrZero("untracked"),
        conflicted = obj.nonNegIntOrZero("conflicted"),
        changed = obj.nonNegIntOrZero("changed"),
        added = obj.nonNegIntOrZero("added"),
        removed = obj.nonNegIntOrZero("removed"),
        files = files,
    )
}

internal fun parseWorktreesArray(arr: JSONArray?): List<GitWorktreeEntry> {
    if (arr == null) return emptyList()
    return buildList {
        for (i in 0 until arr.length()) {
            val row = arr.optJSONObject(i) ?: continue
            val path = row.optNonEmptyString("path") ?: continue
            add(
                GitWorktreeEntry(
                    path = path,
                    branch = row.optNonEmptyString("branch"),
                    isMain = row.optBoolean("isMain", i == 0),
                    detached = row.optBoolean("detached", false),
                    locked = row.optBoolean("locked", false),
                ),
            )
        }
    }
}

internal fun parseBranchesArray(arr: JSONArray?): List<GitBranchInfo> {
    if (arr == null) return emptyList()
    return buildList {
        for (i in 0 until arr.length()) {
            val row = arr.optJSONObject(i) ?: continue
            val name = row.optNonEmptyString("name") ?: continue
            add(
                GitBranchInfo(
                    name = name,
                    checkedOut = row.optBoolean("checkedOut", false),
                    isDefault = row.optBoolean("isDefault", false),
                    isRemote = row.optBoolean("isRemote", false),
                    worktreePath = row.optNonEmptyString("worktreePath"),
                ),
            )
        }
    }
}

internal fun parseReviewFileList(obj: JSONObject): GitReviewFileList {
    val arr = obj.optJSONArray("files")
    val files =
        buildList {
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val row = arr.optJSONObject(i) ?: continue
                    val path = row.optNonEmptyString("path") ?: continue
                    add(
                        GitReviewFile(
                            path = path,
                            added = row.nonNegIntOrZero("added"),
                            removed = row.nonNegIntOrZero("removed"),
                            status = (row.opt("status") as? String)?.trim().orEmpty().ifEmpty { "M" },
                            staged = row.optBoolean("staged", false),
                        ),
                    )
                }
            }
        }
    return GitReviewFileList(files = files, base = obj.optNonEmptyString("base"))
}

internal fun parseDiscoveredReposPayload(obj: JSONObject): GitDiscoveredReposPayload {
    val reposArr = obj.optJSONArray("repos")
    val repos =
        buildList {
            if (reposArr != null) {
                for (i in 0 until reposArr.length()) {
                    val row = reposArr.optJSONObject(i) ?: continue
                    val root = row.optNonEmptyString("root") ?: continue
                    val label = row.optNonEmptyString("label") ?: root.substringAfterLast('/').substringAfterLast('\\')
                    val sessions = row.nonNegIntOrZero("sessions")
                    val lastActive = (row.opt("last_active") as? Number)?.toDouble()?.takeIf { it.isFinite() } ?: 0.0
                    add(GitDiscoveredRepo(root = root, label = label, sessions = sessions, lastActiveSeconds = lastActive))
                }
            }
        }
    val policyObj = obj.optJSONObject("discovery_policy")
    val policy =
        policyObj?.let { p ->
            GitRepoDiscoveryPolicy(
                enabled = p.optBoolean("enabled", false),
                roots = p.optJSONArray("roots").toNonBlankStringList(),
                excludePaths = p.optJSONArray("exclude_paths").toNonBlankStringList(),
            )
        }
    return GitDiscoveredReposPayload(repos = repos, policy = policy)
}

internal fun classifyGitTransportFailure(
    error: IOException,
    isWrite: Boolean,
): ApiException {
    val msg = error.message.orEmpty()
    if (msg == "登录状态已更改") {
        return ApiException(msg, httpCode = 401, retryable = false, maybeAccepted = false)
    }
    if (msg == "登录已续期，请重试刚才的操作" || msg == "登录请求的服务地址不匹配") {
        return ApiException(msg, retryable = false, maybeAccepted = false)
    }
    val beforeRequestSent =
        error is UnknownHostException ||
            error is ConnectException ||
            error is NoRouteToHostException ||
            error is SSLException
    return ApiException(
        message = if (beforeRequestSent) "无法连接到 Git 服务，操作未发送" else "Git 服务暂不可用",
        retryable = !isWrite,
        maybeAccepted = isWrite && !beforeRequestSent,
    )
}

internal fun sanitizeGitBranchInput(name: String): String {
    var value = name
    value = Regex("\\s+").replace(value, "-")
    value = Regex("[^\\w./-]").replace(value, "")
    value = Regex("-{2,}").replace(value, "-")
    value = Regex("/{2,}").replace(value, "/")
    value = Regex("\\.{2,}").replace(value, ".")
    return Regex("^[-./]+|[-./]+$").replace(value, "")
}

internal fun normalizeGitRepoPath(path: String): String {
    val unified = path.trim().replace('\\', '/')
    if (unified == "/") return "/"
    return unified.trimEnd('/')
}

internal fun normalizeGitFilePath(path: String): String = path.trim().replace('\\', '/').removePrefix("./")

internal fun gitRepoDisplayLabel(path: String): String {
    val normalized = normalizeGitRepoPath(path)
    if (normalized.isEmpty() || normalized == "/") return normalized
    return normalized.substringAfterLast('/').ifBlank { normalized }
}

internal fun gitTurnBaselineKey(
    path: String,
    staged: Boolean,
): String = "${if (staged) "staged" else "unstaged"}:${normalizeGitFilePath(path)}"

/**
 * Separates user pre-existing dirty edits from Agent turn edits so portrait code review
 * highlights "What changed this turn" accurately without conflating earlier local edits.
 */
internal fun classifyLastTurnChanges(
    preTurn: GitTurnSnapshot?,
    postUncommitted: List<GitReviewFile>,
    postLastTurn: List<GitReviewFile> = emptyList(),
    agentTouchedPaths: Set<String> = emptySet(),
): List<GitTurnClassifiedFile> {
    val mergedByKey = LinkedHashMap<String, GitReviewFile>()
    postUncommitted.forEach { mergedByKey[gitTurnBaselineKey(it.path, it.staged)] = it }
    postLastTurn.forEach { file ->
        val key = gitTurnBaselineKey(file.path, file.staged)
        if (key !in mergedByKey) mergedByKey[key] = file
    }
    val normalizedTouched = agentTouchedPaths.map(::normalizeGitFilePath).toSet()
    if (preTurn == null) {
        return mergedByKey.values.map { file ->
            val normPath = normalizeGitFilePath(file.path)
            val origin =
                if (normPath in normalizedTouched) {
                    GitEditOrigin.AGENT_TURN
                } else {
                    GitEditOrigin.USER_PREEXISTING
                }
            GitTurnClassifiedFile(
                file = file,
                origin = origin,
                turnAddedDelta = if (origin == GitEditOrigin.USER_PREEXISTING) 0 else file.added,
                turnRemovedDelta = if (origin == GitEditOrigin.USER_PREEXISTING) 0 else file.removed,
            )
        }
    }
    return mergedByKey.values
        .map { file ->
            val normPath = normalizeGitFilePath(file.path)
            val entryKey = gitTurnBaselineKey(file.path, file.staged)
            val before =
                preTurn.preTurnEntries[entryKey]
                    ?: preTurn.preTurnFiles[file.path]?.takeIf { it.staged == file.staged }
                    ?: preTurn.preTurnFiles[normPath]?.takeIf { it.staged == file.staged }
            val touchedByAgent = normPath in normalizedTouched
            when {
                before == null ->
                    GitTurnClassifiedFile(
                        file = file,
                        origin = GitEditOrigin.AGENT_TURN,
                        turnAddedDelta = file.added,
                        turnRemovedDelta = file.removed,
                    )
                touchedByAgent || before.added != file.added || before.removed != file.removed || before.status != file.status ->
                    GitTurnClassifiedFile(
                        file = file,
                        origin = GitEditOrigin.MIXED_USER_AND_AGENT,
                        turnAddedDelta = (file.added - before.added).coerceAtLeast(0),
                        turnRemovedDelta = (file.removed - before.removed).coerceAtLeast(0),
                    )
                else ->
                    GitTurnClassifiedFile(
                        file = file,
                        origin = GitEditOrigin.USER_PREEXISTING,
                        turnAddedDelta = 0,
                        turnRemovedDelta = 0,
                    )
            }
        }.sortedWith(
            compareBy<GitTurnClassifiedFile> {
                when (it.origin) {
                    GitEditOrigin.AGENT_TURN -> 0
                    GitEditOrigin.MIXED_USER_AND_AGENT -> 1
                    GitEditOrigin.USER_PREEXISTING -> 2
                }
            }.thenBy { it.file.path }.thenBy { if (it.file.staged) 0 else 1 },
        )
}

internal fun buildCommitMessagePrompt(context: GitCommitContext): String =
    buildString {
        appendLine("Generate a concise Git commit message matching the repository's recent style.")
        if (context.recent.isNotBlank()) {
            appendLine("\nRecent commit subjects:")
            appendLine(context.recent.trim())
        }
        appendLine("\nDiff to commit:")
        appendLine(context.diff.take(24_000))
    }

internal fun generateDraftCommitMessage(
    context: GitCommitContext,
    files: List<GitReviewFile>,
): String {
    val usesConventional =
        context.recent
            .lineSequence()
            .any { line -> Regex("^(feat|fix|chore|docs|refactor|test|perf|build|ci)(\\([^)]+\\))?!?:\\s").containsMatchIn(line.trim()) }
    val primary = files.firstOrNull()?.path?.substringAfterLast('/') ?: "changes"
    val prefix =
        when {
            !usesConventional -> ""
            files.isNotEmpty() && files.all { it.path.contains("test", ignoreCase = true) } -> "test: "
            files.isNotEmpty() && files.all { it.path.endsWith(".md", ignoreCase = true) } -> "docs: "
            files.any { it.status == "?" || it.status == "A" } -> "feat: "
            else -> "chore: "
        }
    return when {
        files.isEmpty() -> "${prefix}update workspace"
        files.size == 1 -> "${prefix}update $primary"
        else -> "${prefix}update $primary and ${files.size - 1} more files"
    }
}

private val hunkRangeRegex = Regex("""^@@ -(\d+)(?:,\d+)? \+(\d+)(?:,\d+)? @@(.*)$""")

internal fun parseGitUnifiedDiff(
    rawDiff: String,
    fallbackPath: String = "",
    maxLines: Int = 2000,
): List<GitDiffFileSection> {
    if (rawDiff.isBlank()) return emptyList()
    val sections = ArrayList<GitDiffFileSection>()
    var currentPath = fallbackPath
    var currentLines = ArrayList<GitUnifiedDiffLine>()
    var added = 0
    var removed = 0
    var isBinary = false
    var oldLine = 0
    var newLine = 0
    var emitted = 0
    var truncated = false

    fun flush(sectionTruncated: Boolean = false) {
        if (currentLines.isEmpty() && !isBinary) return
        sections.add(
            GitDiffFileSection(
                displayPath = currentPath.ifBlank { fallbackPath.ifBlank { "diff" } },
                addedCount = added,
                removedCount = removed,
                isBinary = isBinary,
                lines = currentLines,
                truncated = sectionTruncated,
            ),
        )
        currentLines = ArrayList()
        added = 0
        removed = 0
        isBinary = false
    }

    for (rawLine in rawDiff.replace("\r\n", "\n").split('\n')) {
        if (emitted >= maxLines) {
            truncated = true
            break
        }
        when {
            rawLine.startsWith("diff --git ") -> {
                flush()
                val parsed = parseDiffGitHeader(rawLine)
                currentPath =
                    when (parsed) {
                        is DiffGitHeaderParseResult.Safe ->
                            if (parsed.newPath != "/dev/null") parsed.newPath else parsed.oldPath
                        else -> fallbackPath.ifBlank { rawLine.removePrefix("diff --git ").substringAfter(" b/", "") }
                    }
                currentLines.add(GitUnifiedDiffLine(GitUnifiedLineType.FILE_HEADER, null, null, currentPath))
                emitted++
            }
            rawLine.startsWith("Binary files ") || rawLine == "GIT binary patch" -> {
                isBinary = true
                currentLines.add(GitUnifiedDiffLine(GitUnifiedLineType.META, null, null, rawLine))
                emitted++
            }
            rawLine.startsWith("rename from ") ||
                rawLine.startsWith("rename to ") ||
                rawLine.startsWith("similarity index ") ||
                rawLine.startsWith("copy from ") ||
                rawLine.startsWith("copy to ") ||
                rawLine.startsWith("new file mode") ||
                rawLine.startsWith("deleted file mode") -> {
                currentLines.add(GitUnifiedDiffLine(GitUnifiedLineType.META, null, null, rawLine))
                emitted++
            }
            rawLine.startsWith("@@ ") -> {
                val match = hunkRangeRegex.matchEntire(rawLine)
                if (match != null) {
                    oldLine = match.groupValues[1].toIntOrNull() ?: 1
                    newLine = match.groupValues[2].toIntOrNull() ?: 1
                }
                currentLines.add(GitUnifiedDiffLine(GitUnifiedLineType.HUNK_HEADER, null, null, rawLine))
                emitted++
            }
            rawLine.startsWith("+++ ") || rawLine.startsWith("--- ") || rawLine.startsWith("index ") -> {
                // Header metadata already summarized by file card; keep concise.
            }
            rawLine.startsWith("+") -> {
                added++
                currentLines.add(GitUnifiedDiffLine(GitUnifiedLineType.ADDED, null, newLine++, rawLine.substring(1)))
                emitted++
            }
            rawLine.startsWith("-") -> {
                removed++
                currentLines.add(GitUnifiedDiffLine(GitUnifiedLineType.REMOVED, oldLine++, null, rawLine.substring(1)))
                emitted++
            }
            rawLine.startsWith(" ") -> {
                currentLines.add(GitUnifiedDiffLine(GitUnifiedLineType.CONTEXT, oldLine++, newLine++, rawLine.substring(1)))
                emitted++
            }
            rawLine.startsWith("\\ No newline") -> {
                currentLines.add(GitUnifiedDiffLine(GitUnifiedLineType.META, null, null, rawLine))
                emitted++
            }
        }
    }
    if (truncated) {
        currentLines.add(
            GitUnifiedDiffLine(
                GitUnifiedLineType.META,
                null,
                null,
                "… 补丁超过 $maxLines 行，已截断剩余内容",
            ),
        )
    }
    flush(sectionTruncated = truncated)
    return sections
}

private fun JSONObject.optNonEmptyString(key: String): String? = (opt(key) as? String)?.trim()?.takeIf { it.isNotEmpty() }

private fun JSONObject.nonNegIntOrZero(key: String): Int = nativeInteger(key)?.coerceIn(0L, Int.MAX_VALUE.toLong())?.toInt() ?: 0

private fun JSONArray?.toNonBlankStringList(): List<String> {
    if (this == null) return emptyList()
    return buildList {
        for (i in 0 until length()) {
            val s = (opt(i) as? String)?.trim()
            if (!s.isNullOrEmpty()) add(s)
        }
    }
}
