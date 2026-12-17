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
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Text
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.withResumed
import kotlinx.coroutines.delay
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
internal fun UpdateDot(modifier: Modifier = Modifier, updates: AppUpdates? = rememberAppUpdates()) {
    if (updates == null) return
    val state by updates.state.collectAsState()
    val visible = state.release != null
    val dot: @Composable () -> Unit = {
        Box(
            Modifier.size(7.dp).background(MaterialTheme.colorScheme.primary, CircleShape)
                .testTag("update-dot").semantics { contentDescription = "有新版本" },
        )
    }
    if (rememberReducedMotion()) {
        if (visible) Box(modifier) { dot() }
    } else {
        AnimatedVisibility(visible, modifier, enter = fadeIn() + scaleIn(), exit = fadeOut()) { dot() }
    }
}

private enum class CheckStatus(val label: String) {
    Current("已是最新版本"), Unavailable("GitHub ↗"),
}

@Composable
internal fun AppUpdateEntry(updates: AppUpdates, home: Boolean) {
    val state by updates.state.collectAsState()
    val target = state.release
    var show by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    if (target == null) {
        LaunchedEffect(Unit) { show = false }
        if (!home) {
            var feedback by remember { mutableStateOf<CheckStatus?>(null) }
            var checking by remember { mutableStateOf(false) }
            val browser = LocalUriHandler.current
            ProfileSettingsRow(
                "检查更新", index = 2, count = 3, showChevron = false,
                trailing = {
                    if (checking) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                    else feedback?.let { Text(it.label, style = MaterialTheme.typography.bodyMedium) }
                },
                onClick = {
                    if (feedback == CheckStatus.Unavailable) {
                        runCatching { browser.openUri("$ClientProject/releases/latest") }
                        feedback = null
                    } else if (!checking) {
                        checking = true
                        scope.launch {
                            val success = updates.check().await()
                            checking = false
                            if (updates.state.value.release != null) show = true
                            else feedback = if (success) CheckStatus.Current else CheckStatus.Unavailable
                        }
                    }
                },
            )
            LaunchedEffect(feedback) {
                if (feedback != null) {
                    delay(4000)
                    feedback = null
                }
            }
        }
        return
    }

    val label = when (state.stage) {
        UpdateStage.Ready -> "更新已就绪"
        UpdateStage.Downloading -> "下载更新"
        else -> "有新版本"
    }
    val value = if (state.stage == UpdateStage.Downloading) "${state.progress}%" else "${target.version} · ${target.code}"
    if (home) {
        SettingsHomeRow(label, R.drawable.ic_download, value = value) { show = true }
    } else {
        ProfileSettingsRow(label, index = 2, count = 3, trailing = {
            Text(value, color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.bodyMedium)
        }) { show = true }
    }
    if (show) key(target.fileId) {
        AppUpdateSheet(updates, target, state) { show = false }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AppUpdateSheet(
    updates: AppUpdates,
    target: ClientRelease,
    state: AppUpdateState,
    dismiss: () -> Unit,
) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val revision = rememberNetworkRevision(context, lifecycle)
    val online = rememberNetworkOnline(context, lifecycle)
    val unmetered = remember(online, revision, state.stage) { online && updates.unmetered() }
    val scope = rememberCoroutineScope()
    val browser = LocalUriHandler.current
    var busy by remember { mutableStateOf(false) }
    var fallback by remember { mutableStateOf(false) }

    fun openInstaller() {
        scope.launch {
            busy = true
            try {
                val file = updates.forInstaller(target) ?: return@launch
                lifecycle.withResumed {
                    if (updates.state.value.release?.fileId == target.fileId && file.exists()) {
                        context.startActivity(AndroidUpdates.installation(context, file))
                    }
                }
            } catch (_: RuntimeException) {
                fallback = true
            } finally {
                busy = false
            }
        }
    }

    val permission = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (context.packageManager.canRequestPackageInstalls()) openInstaller()
    }
    fun install() {
        try {
            if (context.packageManager.canRequestPackageInstalls()) {
                openInstaller()
            } else {
                permission.launch(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}")))
            }
        } catch (_: RuntimeException) {
            fallback = true
        }
    }

    val scheme = MaterialTheme.colorScheme
    ModalBottomSheet(
        onDismissRequest = dismiss,
        sheetState = rememberBottomSheetState(
            initialValue = SheetValue.Hidden,
            enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
        ),
        containerColor = scheme.surface,
        dragHandle = { HermesBottomSheetHandle() },
    ) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(start = 24.dp, top = 10.dp, end = 24.dp, bottom = 22.dp)
                .testTag("update-sheet"),
            verticalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.CenterVertically) {
                LauncherArtwork(50.dp)
                Column {
                    Text("Hermes Android", style = MaterialTheme.typography.titleLarge)
                    Text(
                        "${target.version}  ·  构建 ${target.code}",
                        color = scheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }
            if (target.notes.isNotBlank()) {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    target.notes.lines().forEach { line ->
                        Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.Top) {
                            Box(Modifier.padding(top = 9.dp).size(5.dp).background(scheme.primary, CircleShape))
                            Text(line, style = MaterialTheme.typography.bodyLarge)
                        }
                    }
                }
            }
            if (state.stage == UpdateStage.Downloading) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                    LinearProgressIndicator(progress = { state.progress / 100f }, modifier = Modifier.weight(1f))
                    Text(if (state.progress == 100) "正在检查安装包" else "${state.progress}%", style = MaterialTheme.typography.labelLarge, color = scheme.primary)
                }
            } else {
                val size = "${(target.bytes + 999999L) / 1000000L} MB"
                val ready = state.stage == UpdateStage.Ready
                val action = when {
                    fallback -> "在 GitHub 下载 ↗"
                    ready -> "立即安装"
                    state.stage == UpdateStage.Recheck -> "重新检查安装包"
                    state.stage == UpdateStage.LowSpace && unmetered -> "腾出空间后重试"
                    state.stage == UpdateStage.Retry && state.progress in 1..99 ->
                        (if (online && !unmetered) "用流量继续下载" else "继续下载") + " · ${state.progress}%"
                    online && !unmetered -> "用流量下载并安装 · $size"
                    state.stage == UpdateStage.Retry -> "重新下载 · $size"
                    else -> "下载并安装 · $size"
                }
                if (state.stage == UpdateStage.LowSpace) Text("手机存储空间不足", color = scheme.onSurfaceVariant)
                HermesButton(
                    action,
                    onClick = {
                        when {
                            fallback -> runCatching { browser.openUri(target.page) }
                            ready -> install()
                            else -> {
                                busy = true
                                scope.launch {
                                    try {
                                        val done = updates.request(target, allowMetered = !unmetered).await()
                                        if (done && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) install()
                                    } finally {
                                        busy = false
                                    }
                                }
                            }
                        }
                    },
                    modifier = Modifier.fillMaxWidth().testTag("update-install"),
                    leadingIcon = if (ready || fallback || state.stage == UpdateStage.Recheck) null else AppIconName.Download,
                    enabled = !busy && (ready || online || state.stage == UpdateStage.Recheck),
                )
                if (!fallback && state.stage in setOf(UpdateStage.Retry, UpdateStage.Recheck)) {
                    androidx.compose.material3.TextButton(
                        onClick = { runCatching { browser.openUri(target.page) } },
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("在 GitHub 打开 ↗") }
                }
            }
        }
    }
}
