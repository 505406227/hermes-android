package app.hermes.android

import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

private const val LIVE_LOG_POLL_INTERVAL_MS: Long = 3_000L
private const val LOG_SEARCH_DEBOUNCE_MS: Long = 250L

internal fun filterLogEntriesLocally(
    entries: List<ParsedLogEntry>,
    level: LogLevelFilter,
    component: String?,
    search: String,
): List<ParsedLogEntry> {
    val cleanComp = component?.trim()?.takeIf { it.isNotEmpty() && !it.equals("all", ignoreCase = true) }
    val needle = search.trim()
    return entries.filter { entry ->
        val matchesLevel = level == LogLevelFilter.ALL || entry.level == level
        val matchesComponent = cleanComp == null || entry.component.equals(cleanComp, ignoreCase = true)
        val matchesSearch =
            needle.isEmpty() ||
                entry.rawLine.contains(needle, ignoreCase = true) ||
                entry.message.contains(needle, ignoreCase = true)
        matchesLevel && matchesComponent && matchesSearch
    }
}

internal sealed interface LogTaskRefTarget {
    data class OpenSession(
        val profile: String,
        val sessionId: String,
    ) : LogTaskRefTarget

    data object OpenRoutinesInbox : LogTaskRefTarget

    data class AnalyzeWithAi(
        val prompt: String,
    ) : LogTaskRefTarget
}

internal fun resolveLogTaskReference(
    taskRef: String,
    directorySessions: List<DirectorySession>,
    activeProfile: String,
): LogTaskRefTarget {
    val clean = taskRef.trim()
    if (clean.isEmpty()) {
        return LogTaskRefTarget.AnalyzeWithAi("请协助分析当前运行日志中的失败原因与排查建议。")
    }
    val matched = directorySessions.firstOrNull { it.sessionId == clean }
    if (matched != null) {
        val targetProfile = matched.sessionId.sessionProfile() ?: activeProfile
        return LogTaskRefTarget.OpenSession(profile = targetProfile, sessionId = matched.sessionId)
    }
    val lower = clean.lowercase(Locale.ROOT)
    if (lower.startsWith("cron") || lower.startsWith("job") || lower.startsWith("routine")) {
        return LogTaskRefTarget.OpenRoutinesInbox
    }
    val strippedSession =
        when {
            lower.startsWith("session:") -> clean.substringAfter(':').trim()
            lower.startsWith("sid:") -> clean.substringAfter(':').trim()
            else -> clean
        }
    if (strippedSession.length in 6..128 &&
        Regex("^[A-Za-z0-9._:-]+$").matches(strippedSession) &&
        (lower.startsWith("sess") || lower.startsWith("session:") || lower.startsWith("sid:") || ':' in strippedSession)
    ) {
        val targetProfile = strippedSession.sessionProfile() ?: activeProfile
        return LogTaskRefTarget.OpenSession(profile = targetProfile, sessionId = strippedSession)
    }
    return LogTaskRefTarget.AnalyzeWithAi("请排查日志中关联任务 `$clean` 的失败原因并给出修复步骤。")
}

@Composable
internal fun ParityLogsViewerRoute(
    api: Api,
    profile: String,
    directorySessions: List<DirectorySession>,
    onCopyText: (String) -> Unit,
    onAnalyzeWithAi: (String) -> Unit,
    onOpenSession: (profile: String, sessionId: String) -> Unit,
    onOpenRoutinesInbox: () -> Unit,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val client =
        remember(api) {
            runCatching {
                SystemOpsClient(
                    origin = api.origin,
                    client = api.authenticatedHttpClient,
                    services = api.services,
                    termuxEndpoint = api.termuxEndpoint,
                )
            }.getOrNull()
        }
    if (client == null) {
        ParityOriginNoticeScreen("运行日志查看器", onBack)
        return
    }
    var uiState by remember(client, profile) { mutableStateOf(LogsViewerUiState(loading = true)) }
    var pendingExportLogContent by remember(client, profile) { mutableStateOf<String?>(null) }

    suspend fun fetchFilteredLogs(
        query: LogsViewerUiState,
        silent: Boolean,
    ) {
        if (uiState.queryRevision != query.queryRevision || (silent && (!uiState.liveFollow || uiState.loading))) return
        val result =
            try {
                if (!query.selectedFile.isLocal) {
                    val cleanProfile = profile.trim().takeIf(String::isNotEmpty)
                    api.services.requireRead(api.services.rest("/api/logs", "GET", cleanProfile), manual = !silent)
                }
                Result.success(
                    client.fetchLogs(
                        file = query.selectedFile,
                        lines = 300,
                        level = query.levelFilter,
                        component = query.componentFilter,
                        search = query.searchQuery.takeIf(String::isNotBlank),
                        profile = profile,
                    ),
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                Result.failure(failure)
            }
        currentCoroutineContext().ensureActive()
        if (result.deniedLogAccess()) pendingExportLogContent = null
        uiState = uiState.acceptLogResult(query, result, silent)
    }

    val exportLogLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
            val content = pendingExportLogContent
            pendingExportLogContent = null
            if (uri == null || content == null) return@rememberLauncherForActivityResult
            scope.launch {
                cancellableRunCatching {
                    val safeText = LocalLogRedactor.redactFailClosed(content, includeBanner = false)
                    withContext(Dispatchers.IO) {
                        context.contentResolver.openOutputStream(uri)?.use { out ->
                            out.write(safeText.encodeToByteArray())
                            out.flush()
                        } ?: throw IllegalStateException("无法写入日志文件")
                    }
                }.onSuccess {
                    Toast.makeText(context, "脱敏日志已导出保存", Toast.LENGTH_SHORT).show()
                }.onFailure { err ->
                    uiState = uiState.copy(error = err.message ?: "导出日志失败")
                }
            }
        }

    val query = uiState
    LaunchedEffect(client, profile, query.queryRevision) {
        if (query.searchQuery.isNotBlank()) delay(LOG_SEARCH_DEBOUNCE_MS)
        fetchFilteredLogs(query, silent = false)
    }

    LaunchedEffect(client, profile, query.liveFollow, query.queryRevision) {
        if (!query.liveFollow) return@LaunchedEffect
        while (isActive) {
            delay(LIVE_LOG_POLL_INTERVAL_MS)
            fetchFilteredLogs(query, silent = true)
        }
    }

    LogsViewerScreen(
        state = uiState,
        onSelectFile = {
            if (uiState.selectedFile != it) pendingExportLogContent = null
            uiState = uiState.changeLogFilter(file = it)
        },
        onSelectLevel = { uiState = uiState.changeLogFilter(level = it) },
        onSelectComponent = { uiState = uiState.changeLogFilter(component = it) },
        onSearchChange = { uiState = uiState.changeLogFilter(search = it) },
        onToggleLiveFollow = { follow -> uiState = uiState.copy(liveFollow = follow) },
        onRefresh = { uiState = uiState.changeLogFilter(refresh = true) },
        onCopyRedacted = onCopyText,
        onShareRedacted = { redacted ->
            shareRedactedLogText(context, redacted, fallbackCopy = onCopyText)
        },
        onExportRedacted = { filename, content ->
            pendingExportLogContent = content
            safeLaunchActivityContract(
                onLaunch = { exportLogLauncher.launch(filename.ifBlank { "hermes-redacted.log" }) },
                onUnavailable = {
                    pendingExportLogContent = null
                    uiState = uiState.copy(error = "当前设备无法打开系统文件保存选择器")
                },
            )
        },
        onAnalyzeWithAi = onAnalyzeWithAi,
        onOpenFailedTask = { taskRef ->
            when (val target = resolveLogTaskReference(taskRef, directorySessions, profile)) {
                is LogTaskRefTarget.OpenSession -> onOpenSession(target.profile, target.sessionId)
                LogTaskRefTarget.OpenRoutinesInbox -> onOpenRoutinesInbox()
                is LogTaskRefTarget.AnalyzeWithAi -> onAnalyzeWithAi(target.prompt)
            }
        },
        onBack = onBack,
    )
}
