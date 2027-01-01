package app.hermes.android

import android.content.res.Resources
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.isActive

internal enum class ForeignSessionAction { ListPage, Preview, Import }

/** The upstream handle identifies a file, not its contents. Check the page and preview again before import. */
internal fun ForeignSessionListPage.retains(original: ForeignSessionItem): Boolean =
    original.modifiedAt > 0 && original.turnCount > 0 && items.singleOrNull { it.id == original.id } == original

internal class ForeignSessionReader(
    private val api: Api,
    private val client: SessionControlClient,
    private val authority: TaskAccess,
    val owner: TaskOwner,
    private val scope: CoroutineScope,
    private val unauthorized: (Int) -> Unit,
    private val resources: (() -> Resources)? = null,
) {
    val current: Boolean get() = scope.isActive && authority.retains(owner)
    var page by mutableStateOf<ForeignSessionListPage?>(null)
        private set
    var offset by mutableStateOf(0)
        private set
    var source by mutableStateOf<String?>(null)
        private set
    var previous by mutableStateOf<List<Int>>(emptyList())
        private set
    var selected by mutableStateOf<ForeignSessionItem?>(null)
        private set
    var preview by mutableStateOf<ForeignSessionPreviewData?>(null)
        private set
    var busy by mutableStateOf<ForeignSessionAction?>(null)
        private set
    var error by mutableStateOf<String?>(null)
        private set
    private var action = 0L

    fun dismissPreview() {
        if (busy == ForeignSessionAction.Import) return
        action++
        busy = null
        selected = null
        preview = null
        error = null
    }

    private fun <T> read(value: CachedProbeResult<T>): T =
        when (value) {
            is CachedProbeResult.Available -> value.value
            CachedProbeResult.Unsupported -> throw ApiException("服务未提供外部会话导入。", 501)
            is CachedProbeResult.Denied -> throw ApiException("无权访问该来源。", 403)
            is CachedProbeResult.ResourceUnavailable -> throw ApiException("未找到外部会话。请刷新列表。", 404)
            is CachedProbeResult.TransientFailure -> throw value.error
        }

    private inner class Request {
        private val ticket = ++action
        private val services = api.services
        private val route = services.epochFor(services.rpc("session.foreign.list", owner.profile))
        val active get() = current && action == ticket

        fun check(method: String) {
            if (!active || api.services !== services) throw CancellationException("预览来源已变化")
            val target = services.rpc(method, owner.profile)
            if (services.epochFor(target) != route) throw ApiException("网络已变化。请重新核对。", 412)
            services.requireRead(target, manual = true)
        }

        suspend fun fetchPage(
            source: String?,
            offset: Int,
        ): ForeignSessionListPage =
            read(client.listForeignSessions(owner.profile, source, offset, guard = { check("session.foreign.list") }))

        suspend fun fetchPreview(row: ForeignSessionItem): ForeignSessionPreviewData {
            val value = read(client.previewForeignSession(owner.profile, row.id, guard = { check("session.foreign.preview") }))
            if (value.total != row.turnCount || value.id != row.id) throw ApiException("外部对话已变化。请刷新列表。", 412)
            if (value.existingSessionId?.let { !authority.retains(owner, it) } == true) throw ApiException("无权打开该对话。", 403)
            return value
        }
    }

    private suspend fun run(
        kind: ForeignSessionAction,
        block: suspend Request.() -> Unit,
    ) {
        if (busy != null || !current) return
        val request = Request()
        busy = kind
        error = null
        try {
            request.block()
        } catch (cancelled: CancellationException) {
            if (request.active) error = if (kind == ForeignSessionAction.Import) UNCONFIRMED else "已停止读取。请重试。"
            throw cancelled
        } catch (failure: Exception) {
            if (!request.active) return
            val code = (failure as? ApiException)?.httpCode
            if (code == 401) unauthorized(owner.login)
            if (code == 403) {
                page = null
                preview = null
                selected = null
            }
            error =
                when {
                    code == 401 -> "请重新登录。"
                    code == 403 -> "没有权限读取该来源。请核对 Bot。"
                    code == 429 -> "请求过多。请稍后重试。"
                    code == 501 -> "此服务未提供外部会话导入。"
                    code == 412 -> "来源或连接已变化。请刷新列表并重新预览。"
                    code == 404 -> "未找到对话。请刷新列表。"
                    kind == ForeignSessionAction.Import -> UNCONFIRMED
                    failure is ServiceReadDeferred ->
                        resources?.invoke()?.let { failure.localizedMessage(it) } ?: failure.message
                    else -> "无法读取。请检查连接后重试。"
                }
        } finally {
            if (request.active) busy = null
        }
    }

    suspend fun load(
        filter: String?,
        at: Int = 0,
    ) = run(ForeignSessionAction.ListPage) {
        if (filter != source) {
            source = filter
            previous = emptyList()
            page = null
            offset = 0
        }
        val result = fetchPage(filter, at)
        if (!active) return@run
        previous =
            when {
                at == 0 -> emptyList()
                at == previous.lastOrNull() -> previous.dropLast(1)
                at == offset -> previous
                else -> previous + offset
            }
        source = filter
        offset = at
        page = result
    }

    suspend fun inspect(row: ForeignSessionItem) =
        run(ForeignSessionAction.Preview) {
            if (page?.items?.none { it === row } != false) return@run
            selected = row
            preview = null
            val result = fetchPreview(row)
            if (active && selected === row) preview = result
        }

    suspend fun importOrOpen(open: (String) -> Unit) =
        run(ForeignSessionAction.Import) {
            val row = selected ?: return@run
            val reviewed = preview ?: return@run
            val existing = reviewed.existingSessionId
            if (existing != null) {
                if (active && authority.retains(owner, existing)) open(existing)
                return@run
            }
            preview = null
            if (!fetchPage(source, offset).retains(row) || fetchPreview(row) != reviewed) {
                throw ApiException("内容已变化。", 412)
            }
            val outcome =
                client.importForeignSession(owner.profile, row.id, beforeSend = {
                    check("session.foreign.import")
                    if (selected !== row || page?.retains(row) != true) throw CancellationException("导入来源已变化")
                })
            if (outcome is SessionMutationOutcome.Unavailable) throw ApiException("不支持导入。", 501)
            val receipt = (outcome as? SessionMutationOutcome.Applied)?.value ?: throw ApiException(UNCONFIRMED)
            if (!active || !authority.retains(owner, receipt.sessionId)) throw ApiException(UNCONFIRMED)
            preview = reviewed.copy(alreadyImported = true, existingSessionId = receipt.sessionId)
            open(receipt.sessionId)
        }

    private companion object {
        const val UNCONFIRMED = "未确认导入结果。请重新预览，核对是否已导入。"
    }
}
