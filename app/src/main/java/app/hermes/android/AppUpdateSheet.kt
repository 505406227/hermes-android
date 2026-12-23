package app.hermes.android

import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.withResumed
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun rememberAppUpdates(): AppUpdates? {
    val context = LocalContext.current.applicationContext
    return remember(context) { AndroidUpdates.get(context) }
}

@Composable
internal fun AboutClientLabel() {
    Text("关于 Hermes")
    UpdateDot(Modifier.padding(start = 6.dp))
}

@Composable
internal fun UpdateDot(
    modifier: Modifier = Modifier,
    updates: AppUpdates? = rememberAppUpdates(),
) {
    if (updates == null) return
    val state by updates.state.collectAsState()
    val visible = state.release != null
    val dot: @Composable () -> Unit = {
        Box(
            Modifier
                .size(7.dp)
                .background(MaterialTheme.colorScheme.primary, CircleShape)
                .testTag("update-dot")
                .semantics { contentDescription = "有新版本" },
        )
    }
    if (rememberReducedMotion()) {
        if (visible) Box(modifier) { dot() }
    } else {
        AnimatedVisibility(visible, modifier, enter = fadeIn() + scaleIn(), exit = fadeOut()) { dot() }
    }
}

private enum class CheckStatus { Current, Unavailable }

internal fun updateAccessHint(
    route: NetworkEnvironment,
    state: ServiceState,
    action: String,
): String? =
    when {
        route.accessIssue == ServiceIssue.APP_RESTRICTED -> "此应用联网受限。请检查系统联网设置。"
        route.kind == RouteKind.NONE -> "手机离线。联网后重试。"
        route.captive -> "请先完成网络登录。"
        route.internet == false -> "当前网络无法访问互联网。请切换网络。"
        state.issue == ServiceIssue.RATE_LIMITED -> "GitHub ${action}请求已达上限。${serverRetryHint(state.retryAtMs) ?: "请稍后重试"}。"
        state.issue == ServiceIssue.SERVER -> "GitHub ${action}暂时无法响应。${serverRetryHint(state.retryAtMs) ?: "请稍后重试"}。"
        state.issue == ServiceIssue.DNS -> "无法解析 GitHub 地址。请检查网络。"
        state.issue == ServiceIssue.TLS -> "无法安全连接 GitHub。请检查网络和系统时间。"
        state.issue == ServiceIssue.TIMEOUT -> "连接 GitHub 超时。请重试。"
        state.issue == ServiceIssue.INTERRUPTED -> "连接中断。请重试。"
        state.issue == ServiceIssue.CONNECTION -> "无法连接 GitHub。请检查网络。"
        else -> null
    }

internal const val UPDATE_DOWNLOAD_POLICY =
    "仅在非计费网络自动下载，安装前由你确认。关闭「自动下载更新」后仍会向 GitHub 检查新版本。"

@Composable
internal fun AppUpdateEntry(
    updates: AppUpdates,
    home: Boolean,
) {
    val state by updates.state.collectAsState()
    val automatic by updates.automatic.collectAsState()
    val target = state.release
    var show by rememberSaveable { mutableStateOf(false) }
    if (!home) {
        ProfileSettingsRow("应用更新", index = 2, count = 3, trailing = {
            val text =
                when {
                    state.stage == UpdateStage.Ready -> "待安装"
                    state.stage == UpdateStage.Downloading -> if (state.progress == 100) "检查安装包" else "${state.progress}%"
                    target != null -> "${target.version}（${target.code}）"
                    else -> null
                }
            if (text != null) Text(text, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
        }) { show = true }
    } else if (target != null) {
        val label =
            when (state.stage) {
                UpdateStage.Ready -> "更新已就绪"
                UpdateStage.Downloading -> if (state.progress == 100) "检查安装包" else "下载更新"
                else -> "有新版本"
            }
        val value =
            if (state.stage == UpdateStage.Downloading &&
                state.progress < 100
            ) {
                "${state.progress}%"
            } else {
                "${target.version}（${target.code}）"
            }
        SettingsHomeRow(label, R.drawable.ic_download, value = value) { show = true }
    }
    // Keep the sheet alive when the offer changes or its home shortcut disappears.
    if (show) AppUpdateSheet(updates, state, automatic) { show = false }
}

/** Search only opens this sheet. The manual check and any download remain separate actions. */
@Composable
internal fun AppUpdateSheet(
    updates: AppUpdates,
    dismiss: () -> Unit,
) {
    val state by updates.state.collectAsState()
    val automatic by updates.automatic.collectAsState()
    AppUpdateSheet(updates, state, automatic, dismiss)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AppUpdateSheet(
    updates: AppUpdates,
    state: AppUpdateState,
    automatic: Boolean,
    dismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val browser = LocalUriHandler.current
    val scheme = MaterialTheme.colorScheme
    val target = state.release
    val export = rememberDiagnosticExport(updates = updates)
    var feedback by rememberSaveable { mutableStateOf<CheckStatus?>(null) }
    var installProblem by rememberSaveable(target?.fileId) { mutableStateOf<String?>(null) }
    var manualCheck by remember { mutableStateOf(false) }
    val checking = state.checking || manualCheck
    val downloading = state.stage == UpdateStage.Downloading
    val routes = remember(updates.services, context) { updates.services.watchNetwork(context) }
    val route by routes.collectAsStateWithLifecycle(initialValue = updates.services.network)
    val metadata = rememberServiceState(updates.services, UpdateTargets.metadata)

    fun checkNow() {
        installProblem = null
        feedback = null
        if (manualCheck) return
        manualCheck = true
        scope.launch {
            try {
                feedback =
                    when {
                        !updates.check().await() -> CheckStatus.Unavailable
                        updates.state.value.release == null -> CheckStatus.Current
                        else -> null
                    }
            } finally {
                manualCheck = false
            }
        }
    }

    ModalBottomSheet(
        onDismissRequest = dismiss,
        sheetState =
            rememberBottomSheetState(
                initialValue = SheetValue.Hidden,
                enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
            ),
        containerColor = scheme.surface,
        dragHandle = { HermesBottomSheetHandle() },
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(start = 24.dp, top = 8.dp, end = 24.dp, bottom = 20.dp)
                .testTag("update-sheet"),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.CenterVertically) {
                LauncherArtwork(46.dp)
                Column(Modifier.weight(1f)) {
                    Text("应用更新", style = MaterialTheme.typography.titleLarge)
                    Text(
                        "当前 ${BuildConfig.VERSION_NAME}（${BuildConfig.VERSION_CODE}）",
                        color = scheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }
            ProfileSettingSwitch("自动下载更新", automatic, {
                feedback = null
                updates.setAutomatic(it)
            })
            Text(UPDATE_DOWNLOAD_POLICY, style = MaterialTheme.typography.bodyMedium, color = scheme.onSurfaceVariant)
            val checkLabel = if (manualCheck) "检查中" else "检查更新"
            if (feedback != null) {
                val message =
                    when {
                        feedback == CheckStatus.Unavailable -> updateAccessHint(route, metadata, "版本接口") ?: "暂时无法检查更新。请稍后重试。"
                        target == null -> "已是最新版本"
                        else -> null
                    }
                if (message != null) Text(message, color = scheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
            }
            if (target == null) {
                HermesButton(checkLabel, ::checkNow, Modifier.fillMaxWidth(), enabled = !manualCheck)
            } else {
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                    Text("${target.version}（${target.code}）", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                    TextButton(onClick = ::checkNow, enabled = !manualCheck && !downloading) { Text(checkLabel) }
                }
                if (target.notes.isNotBlank()) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        target.notes.lines().forEach { line ->
                            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                Box(Modifier.padding(top = 9.dp).size(5.dp).background(scheme.primary, CircleShape))
                                Text(line, style = MaterialTheme.typography.bodyLarge)
                            }
                        }
                    }
                }
                if (state.stage == UpdateStage.Blocked) {
                    val reason =
                        when (state.issue) {
                            UpdateIssue.Signer, UpdateIssue.InstalledSigner -> "签名不匹配，无法安装"
                            UpdateIssue.Sdk -> "此版本需要更新的 Android 系统"
                            else -> "安装包与当前应用不匹配"
                        }
                    Text(reason, color = scheme.onSurfaceVariant)
                } else {
                    key(target.fileId) {
                        UpdatePackageActions(updates, target, state, route, checking, installProblem) { message ->
                            feedback = null
                            installProblem = message
                        }
                    }
                }
            }
            val failed = state.issue != null || state.stage == UpdateStage.Recheck
            if ((feedback == CheckStatus.Unavailable && !checking) ||
                failed ||
                (state.stage == UpdateStage.Ready && installProblem != null)
            ) {
                Text(DIAGNOSTIC_EXPORT_NOTICE, style = MaterialTheme.typography.bodyMedium, color = scheme.onSurfaceVariant)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    TextButton(onClick = export) { Text("导出诊断日志") }
                    TextButton(onClick = {
                        runCatching { browser.openUri(target?.page ?: "$ClientProject/releases/latest") }
                            .onFailure {
                                android.widget.Toast
                                    .makeText(context, "无法打开浏览器", android.widget.Toast.LENGTH_SHORT)
                                    .show()
                            }
                    }) { Text("GitHub ↗") }
                }
            }
        }
    }
}

@Composable
private fun UpdatePackageActions(
    updates: AppUpdates,
    target: ClientRelease,
    state: AppUpdateState,
    route: NetworkEnvironment,
    checking: Boolean,
    problem: String?,
    onProblem: (String?) -> Unit,
) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val online = route.mayHaveInternet
    val asset = remember(target.fileId) { UpdateTargets.asset(target.apkUrl) }
    val observed = rememberServiceState(updates.services, asset)
    val mayDownload = online && updates.services.mayRead(asset, manual = true)
    var refresh by remember { mutableStateOf(0) }
    val unmetered = remember(route, state.stage, refresh) { online && updates.unmetered() }
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }

    fun report(
        step: UpdateStep,
        failure: Exception,
        message: String,
    ) {
        updates.installEvent(step, target, failure)
        onProblem(message)
    }

    fun openInstaller() {
        scope.launch {
            busy = true
            try {
                val file = updates.forInstaller(target) ?: return@launch
                lifecycle.withResumed {
                    if (updates.state.value.release
                            ?.fileId == target.fileId &&
                        file.exists()
                    ) {
                        context.startActivity(AndroidUpdates.installation(context, file))
                        updates.installEvent(UpdateStep.Installer, target)
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: RuntimeException) {
                report(UpdateStep.Installer, failure, "未能打开安装器")
            } finally {
                busy = false
            }
        }
    }

    val permission =
        rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            if (updates.state.value.release
                    ?.fileId != target.fileId
            ) {
                return@rememberLauncherForActivityResult
            }
            try {
                if (context.packageManager.canRequestPackageInstalls()) {
                    openInstaller()
                } else {
                    report(UpdateStep.Permission, UpdateFailure(UpdateIssue.Permission), "安装包已保留，允许安装后可继续")
                }
            } catch (failure: RuntimeException) {
                report(UpdateStep.Permission, failure, "未能检查安装权限")
            }
        }

    fun install() {
        try {
            if (context.packageManager.canRequestPackageInstalls()) {
                openInstaller()
            } else {
                permission.launch(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}")))
            }
        } catch (failure: RuntimeException) {
            report(UpdateStep.Permission, failure, "未能打开安装权限设置")
        }
    }

    if (state.stage == UpdateStage.Downloading) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            LinearProgressIndicator(progress = { state.progress / 100f }, modifier = Modifier.weight(1f))
            Text(
                if (state.progress == 100) "正在检查安装包" else "${state.progress}%",
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary,
            )
        }
        return
    }

    val ready = state.stage == UpdateStage.Ready
    val recheck = state.stage == UpdateStage.Recheck
    val resume = state.progress in 1..99
    val size = "${(target.bytes + 999999L) / 1000000L} MB"
    val action =
        when {
            ready -> "立即安装"
            recheck -> "重新检查安装包"
            else ->
                (if (online && !unmetered) "用流量" else "") +
                    when {
                        resume -> "继续下载 · ${state.progress}%"
                        state.stage == UpdateStage.Retry -> "重新下载 · $size"
                        else -> "下载更新 · $size"
                    }
        }
    val detail =
        when {
            ready -> problem
            state.stage == UpdateStage.LowSpace -> "手机存储空间不足"
            state.issue == UpdateIssue.Digest -> "安装包校验未通过，请重新下载"
            state.issue == UpdateIssue.Missing -> "找不到安装包，请重新下载"
            state.issue == UpdateIssue.Move -> "未能保存安装包"
            recheck -> "未能确认安装包是否完整"
            !mayDownload -> updateAccessHint(route, observed, "下载") ?: "暂时无法下载。请稍后重试。"
            state.stage == UpdateStage.Retry -> updateAccessHint(route, observed, "下载") ?: if (resume) null else "下载未完成"
            else -> null
        }
    if (detail != null) Text(detail, color = MaterialTheme.colorScheme.onSurfaceVariant)
    HermesButton(
        action,
        onClick = {
            onProblem(null)
            when {
                ready -> install()
                !recheck && unmetered != updates.unmetered() -> refresh++
                else -> {
                    busy = true
                    scope.launch {
                        try {
                            updates.request(target, allowMetered = !recheck && !unmetered).await()
                        } finally {
                            refresh++
                            busy = false
                        }
                    }
                }
            }
        },
        modifier = Modifier.fillMaxWidth().testTag("update-install"),
        leadingIcon = if (ready || recheck) null else AppIconName.Download,
        // Local verification and installation don't need an answer from GitHub.
        enabled = !busy && (ready || recheck || (mayDownload && !checking)),
    )
}
